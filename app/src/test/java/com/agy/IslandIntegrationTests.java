package com.agy;

import com.agy.bridge.AgentNotifications;
import com.agy.bridge.AgentTaskTracker;
import com.agy.core.AgentProgressSnapshot;
import com.agy.core.NativeAgentStreamClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static com.agy.TestSupport.*;

/**
 * Pure JVM unit tests for Dynamic Island ({@code agy.island.* v1}) streaming parser,
 * incremental progress snapshot, tracker throttling, and foreground/background publishing.
 */
final class IslandIntegrationTests {

    private IslandIntegrationTests() {
    }

    static void runAll() throws Exception {
        testStreamScannerStepsHookAndExecutionStatus();
        testStreamScannerOversizedDiffSkipped();
        testSnapshotIncrementalThinkingResponseDoneAndActiveId();
        testSnapshotMarkdownCleanupTruncationAndEntriesCap();
        testSnapshotCompactingAndWaitingApproval();
        testTrackerThrottleAndPhaseBypass();
        testAgentNotificationsForegroundSwitchAndExtras();
    }

    private static NativeAgentStreamClient.ParsedUpdate parse(String json) throws Exception {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        return NativeAgentStreamClient.parseUpdateStream(new ByteArrayInputStream(bytes), bytes.length);
    }

    private static void testStreamScannerStepsHookAndExecutionStatus() throws Exception {
        // 1. stepsUpdate with steps[] BEFORE indices[], activeHook, executionStatus, update_focus
        String json = "{\"update\":{"
                + "\"conversationId\":\"conv-uuid-1\","
                + "\"status\":\"CASCADE_RUN_STATUS_RUNNING\","
                + "\"fullyIdle\":false,"
                + "\"activeHook\":{\"hookName\":\"context_summary\",\"hookType\":\"HOOK_TYPE_PRE_INVOCATION\",\"startedAt\":\"2026-12-15T09:00:00Z\"},"
                + "\"executionStatus\":{\"modelRequest\":{\"attempt\":2,\"maxAttempts\":3,\"retryAt\":\"2026-12-15T09:01:00Z\"}},"
                + "\"mainTrajectoryUpdate\":{"
                + "  \"stepsUpdate\":{"
                + "    \"totalLength\":5,"
                + "    \"steps\":["
                + "      {\"type\":\"CORTEX_STEP_TYPE_GENERIC\",\"status\":\"CORTEX_STEP_STATUS_DONE\","
                + "       \"metadata\":{\"createdAt\":\"2026-12-15T09:00:01Z\",\"completedAt\":\"2026-12-15T09:00:32Z\",\"toolAction\":\"Explored\",\"toolSummary\":\"Explored files, ran commands\",\"toolCall\":{\"name\":\"update_focus\",\"argumentsJson\":\"{\\\"huge\\\":\\\"ignored\\\"}\"}},"
                + "       \"generic\":{\"result\":{\"stepRenderInfo\":{\"title\":\"Inspecting stream parser\",\"markdown\":\"HUGE_MARKDOWN_IGNORED\"}}}},"
                + "      {\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\","
                + "       \"metadata\":{\"createdAt\":\"2026-12-15T09:00:33Z\"},"
                + "       \"plannerResponse\":{\"thinking\":\"Analyzing **stream**\",\"rawThinking\":\"Raw thoughts\",\"response\":\"\",\"toolCalls\":[{\"name\":\"read_file\",\"argumentsJson\":\"{}\"}]}}"
                + "    ],"
                + "    \"indices\":[2,3]"
                + "  }"
                + "}"
                + "}}";

        NativeAgentStreamClient.ParsedUpdate upd = parse(json);
        checkEquals("parsed conversationId", "conv-uuid-1", upd.conversationId);
        check("parsed status RUNNING", upd.status == AgentTaskTracker.RUNNING && !upd.fullyIdle);
        check("parsed activeHook context_summary", upd.hasActiveHook && "context_summary".equals(upd.activeHookName));
        check("parsed executionStatus modelRequest",
                upd.hasExecutionStatus && "modelRequest".equals(upd.executionStatusKind)
                        && upd.modelAttempt == 2 && upd.modelMaxAttempts == 3 && upd.modelRetryAtMs > 0L);
        check("parsed totalStepsLength", upd.totalStepsLength == 5);
        check("parsed 2 steps", upd.steps.size() == 2);

        NativeAgentStreamClient.StepUpdate s0 = upd.steps.get(0);
        check("step 0 paired index=2", s0.index == 2);
        checkEquals("step 0 toolCallName", "update_focus", s0.toolCallName);
        checkEquals("step 0 focusTitle from stepRenderInfo", "Inspecting stream parser", s0.focusTitle);
        checkEquals("step 0 toolAction", "Explored", s0.toolAction);
        checkEquals("step 0 toolSummary", "Explored files, ran commands", s0.toolSummary);
        check("step 0 createdAt/completedAt parsed",
                s0.createdAtMs > 0L && (s0.completedAtMs - s0.createdAtMs) == 31_000L);

        NativeAgentStreamClient.StepUpdate s1 = upd.steps.get(1);
        check("step 1 paired index=3", s1.index == 3);
        checkEquals("step 1 thinking", "Analyzing **stream**", s1.thinking);
        checkEquals("step 1 rawThinking", "Raw thoughts", s1.rawThinking);
        check("step 1 toolCallCount", s1.toolCallCount == 1 && "read_file".equals(s1.firstPlannerToolName));

        // 2. Direct update_focus + executionStatus initialization + waitingSteps
        String initJson = "{\"update\":{"
                + "\"conversationId\":\"conv-uuid-2\","
                + "\"status\":2,"
                + "\"executionStatus\":{\"initialization\":\"Warming up workspace\"},"
                + "\"mainTrajectoryUpdate\":{\"waitingSteps\":[{\"index\":1}],\"stepsUpdate\":{\"indices\":[0],\"steps\":[{\"update_focus\":{\"title\":\"Focus label\"}}]}}"
                + "}}";
        NativeAgentStreamClient.ParsedUpdate initUpd = parse(initJson);
        check("parsed initialization status",
                initUpd.hasExecutionStatus && "initialization".equals(initUpd.executionStatusKind)
                        && "Warming up workspace".equals(initUpd.executionStatusMessage));
        check("parsed waitingSteps", initUpd.hasWaitingSteps);
        check("parsed direct update_focus",
                initUpd.steps.size() == 1 && "Focus label".equals(initUpd.steps.get(0).focusTitle));
    }

    private static void testStreamScannerOversizedDiffSkipped() throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"update\":{\"conversationId\":\"conv-heavy\",\"status\":\"CASCADE_RUN_STATUS_RUNNING\",\"mainTrajectoryUpdate\":{\"stepsUpdate\":{\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_CODE_ACTION\",\"status\":\"CORTEX_STEP_STATUS_DONE\",\"metadata\":{\"toolAction\":\"Edited\",\"toolSummary\":\"Edited big file\",\"toolCall\":{\"name\":\"write_to_file\",\"argumentsJson\":\"");
        for (int i = 0; i < 65000; i++) {
            sb.append("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        }
        sb.append("\"}},\"codeAction\":{\"diff\":\"HUGE_DIFF_IGNORED\"}}]}}}}");

        NativeAgentStreamClient.ParsedUpdate upd = parse(sb.toString());
        checkEquals("oversized frame conversationId", "conv-heavy", upd.conversationId);
        check("oversized frame status RUNNING", upd.status == AgentTaskTracker.RUNNING);
        check("oversized frame extracts step metadata without buffering diff",
                upd.steps.size() == 1
                        && "write_to_file".equals(upd.steps.get(0).toolCallName)
                        && "Edited big file".equals(upd.steps.get(0).toolSummary));
    }

    private static void testSnapshotIncrementalThinkingResponseDoneAndActiveId() throws Exception {
        AgentProgressSnapshot snap = new AgentProgressSnapshot("conv-1");

        // Delta 1: USER_INPUT + tool (index 0, 1) + plannerResponse THINKING (index 2)
        NativeAgentStreamClient.ParsedUpdate d1 = parse("{\"update\":{\"conversationId\":\"conv-1\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0,1,2],\"steps\":["
                + "{\"type\":\"CORTEX_STEP_TYPE_USER_INPUT\",\"status\":\"CORTEX_STEP_STATUS_DONE\",\"metadata\":{\"createdAt\":\"2026-12-15T09:00:00Z\"}},"
                + "{\"type\":\"CORTEX_STEP_TYPE_VIEW_FILE\",\"status\":\"CORTEX_STEP_STATUS_DONE\",\"metadata\":{\"createdAt\":\"2026-12-15T09:00:01Z\",\"completedAt\":\"2026-12-15T09:00:32Z\",\"toolAction\":\"Reading\",\"toolSummary\":\"Read MainActivity.java\",\"toolCall\":{\"name\":\"read_file\"}}},"
                + "{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\",\"metadata\":{\"createdAt\":\"2026-12-15T09:00:33Z\"},\"plannerResponse\":{\"thinking\":\"Checking **lifecycle** in `MainActivity`\"}}"
                + "]}}}}");
        AgentProgressSnapshot.View v1 = snap.applyUpdate(d1, 10_000L);
        checkEquals("phase THINKING", AgentProgressSnapshot.PHASE_THINKING, v1.phase);
        check("active_id non-empty in THINKING", !v1.activeId.isEmpty());
        checkEquals("thinking cleaned", "Checking lifecycle in MainActivity", v1.thinking);
        checkEquals("response empty in THINKING", "", v1.response);
        check("seq increments", v1.seq == 1L);

        // Delta 2: same step index 2 transitions to RESPONSE
        NativeAgentStreamClient.ParsedUpdate d2 = parse("{\"update\":{\"conversationId\":\"conv-1\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[2],\"steps\":["
                + "{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\",\"plannerResponse\":{\"thinking\":\"Checking **lifecycle** in `MainActivity`\",\"response\":\"### Result\\nUpdated [MainActivity.java](file:///a/b/MainActivity.java#L10).\"}}"
                + "]}}}}");
        AgentProgressSnapshot.View v2 = snap.applyUpdate(d2, 11_000L);
        checkEquals("phase RESPONSE", AgentProgressSnapshot.PHASE_RESPONSE, v2.phase);
        checkEquals("active_id MUST stay identical THINKING -> RESPONSE", v1.activeId, v2.activeId);
        checkEquals("response cleaned", "Result\nUpdated MainActivity.java.", v2.response);
        check("seq strictly increases", v2.seq > v1.seq);

        // Delta 3: turn completes -> DONE
        NativeAgentStreamClient.ParsedUpdate d3 = parse("{\"update\":{\"conversationId\":\"conv-1\",\"status\":1,\"fullyIdle\":true,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[2],\"steps\":["
                + "{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_DONE\",\"metadata\":{\"completedAt\":\"2026-12-15T09:01:05Z\"},\"plannerResponse\":{\"response\":\"### Result\\nUpdated [MainActivity.java](file:///a/b/MainActivity.java#L10).\"}}"
                + "]}}}}");
        AgentProgressSnapshot.View v3 = snap.applyUpdate(d3, 12_000L);
        checkEquals("phase DONE", AgentProgressSnapshot.PHASE_DONE, v3.phase);
        checkEquals("active_id MUST stay identical RESPONSE -> DONE", v2.activeId, v3.activeId);
        checkEquals("duration label on DONE", "Worked for 1m 4s", v3.stage);
        JSONArray entries = new JSONArray(v3.entriesJson);
        check("entries_json contains completed tool entry", entries.length() == 1);
        checkEquals("entry kind tool", "tool", entries.getJSONObject(0).optString("kind", ""));
        checkEquals("entry label Worked for 31s", "Worked for 31s", entries.getJSONObject(0).optString("label", ""));
    }

    private static void testSnapshotMarkdownCleanupTruncationAndEntriesCap() throws Exception {
        AgentProgressSnapshot snap = new AgentProgressSnapshot("conv-trunc");
        StringBuilder longThinking = new StringBuilder();
        for (int i = 0; i < 80; i++) longThinking.append("thinking-token-");
        StringBuilder longResponse = new StringBuilder();
        for (int i = 0; i < 200; i++) longResponse.append("response-word-");

        NativeAgentStreamClient.ParsedUpdate d1 = parse("{\"update\":{\"conversationId\":\"conv-trunc\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\","
                + "\"plannerResponse\":{\"rawThinking\":\"" + longThinking + "\"}}]}}}}");
        AgentProgressSnapshot.View v1 = snap.applyUpdate(d1, 1000L);
        check("thinking capped at 600 chars", v1.thinking.length() == 600 && v1.thinking.endsWith("…"));
        check("truncated true when thinking > 600", v1.truncated);

        // Active response fits within 1400 chars -> truncated must be false for active response
        NativeAgentStreamClient.ParsedUpdate d2 = parse("{\"update\":{\"conversationId\":\"conv-trunc\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\","
                + "\"plannerResponse\":{\"response\":\"Short clean answer.\"}}]}}}}");
        AgentProgressSnapshot.View v2 = snap.applyUpdate(d2, 2000L);
        checkEquals("phase RESPONSE on short response", AgentProgressSnapshot.PHASE_RESPONSE, v2.phase);
        check("truncated false when active response fits", !v2.truncated);

        // Active response > 1400 chars -> capped at 1400 + truncated = true
        NativeAgentStreamClient.ParsedUpdate d3 = parse("{\"update\":{\"conversationId\":\"conv-trunc\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\","
                + "\"plannerResponse\":{\"response\":\"" + longResponse + "\"}}]}}}}");
        AgentProgressSnapshot.View v3 = snap.applyUpdate(d3, 3000L);
        check("response capped at 1400 chars", v3.response.length() == 1400 && v3.response.endsWith("…"));
        check("truncated true when response > 1400", v3.truncated);

        // Max 4 entries and <= 4096 UTF-8 bytes even with 6 completed multibyte steps
        AgentProgressSnapshot snapEntries = new AgentProgressSnapshot("conv-entries");
        StringBuilder stepsJson = new StringBuilder();
        StringBuilder idxJson = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) { stepsJson.append(','); idxJson.append(','); }
            idxJson.append(i);
            StringBuilder multi = new StringBuilder();
            for (int k = 0; k < 150; k++) multi.append("Я");
            stepsJson.append("{\"type\":\"CORTEX_STEP_TYPE_RUN_COMMAND\",\"status\":\"CORTEX_STEP_STATUS_DONE\","
                    + "\"metadata\":{\"createdAt\":\"2026-12-15T09:00:00Z\",\"completedAt\":\"2026-12-15T09:00:0" + (i + 1) + "Z\","
                    + "\"toolAction\":\"Ran\",\"toolSummary\":\"Step " + i + " " + multi + "\"}}");
        }
        NativeAgentStreamClient.ParsedUpdate d4 = parse("{\"update\":{\"conversationId\":\"conv-entries\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{\"indices\":["
                + idxJson + "],\"steps\":[" + stepsJson + "]}}}}");
        AgentProgressSnapshot.View v4 = snapEntries.applyUpdate(d4, 4000L);
        JSONArray arr = new JSONArray(v4.entriesJson);
        check("entries_json keeps max 4 most recent entries", arr.length() == 4);
        checkEquals("entries_json retains step 2..5 (first is step-2)", "step-2", arr.getJSONObject(0).optString("id", ""));
        checkEquals("entries_json retains step 2..5 (last is step-5)", "step-5", arr.getJSONObject(3).optString("id", ""));
        check("entries_json <= 4096 UTF-8 bytes",
                v4.entriesJson.getBytes(StandardCharsets.UTF_8).length <= 4096);
    }

    private static void testSnapshotCompactingAndWaitingApproval() throws Exception {
        AgentProgressSnapshot snap = new AgentProgressSnapshot("conv-hook");
        NativeAgentStreamClient.ParsedUpdate compact = parse("{\"update\":{\"conversationId\":\"conv-hook\",\"status\":2,"
                + "\"activeHook\":{\"hookName\":\"context_summary\"}}}");
        AgentProgressSnapshot.View vCompact = snap.applyUpdate(compact, 1000L);
        checkEquals("COMPACTING phase from context_summary hook", AgentProgressSnapshot.PHASE_COMPACTING, vCompact.phase);
        checkEquals("Compacting stage", "Compacting", vCompact.stage);

        // Waiting approval from CoreEventWatcher
        AgentProgressSnapshot.View vWait = snap.markWaitingApproval(true, "Run rm -rf /tmp/test", 2000L);
        checkEquals("WAITING_APPROVAL phase", AgentProgressSnapshot.PHASE_WAITING_APPROVAL, vWait.phase);
        checkEquals("WAITING_APPROVAL stage", "Run rm -rf /tmp/test", vWait.stage);

        // Empty keepalive update without step advances must NOT clear WAITING_APPROVAL
        NativeAgentStreamClient.ParsedUpdate keepAlive = parse("{\"update\":{\"conversationId\":\"conv-hook\",\"status\":2}}");
        AgentProgressSnapshot.View vStillWaiting = snap.applyUpdate(keepAlive, 2500L);
        checkEquals("keepalive preserves WAITING_APPROVAL", AgentProgressSnapshot.PHASE_WAITING_APPROVAL, vStillWaiting.phase);

        // Resuming with a new active step clears WAITING_APPROVAL
        NativeAgentStreamClient.ParsedUpdate resumed = parse("{\"update\":{\"conversationId\":\"conv-hook\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[1],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_RUN_COMMAND\",\"status\":\"CORTEX_STEP_STATUS_RUNNING\",\"metadata\":{\"toolSummary\":\"Running build\"}}]}}}}");
        AgentProgressSnapshot.View vResumed = snap.applyUpdate(resumed, 3000L);
        checkEquals("resumed step clears WAITING_APPROVAL to TOOLS", AgentProgressSnapshot.PHASE_TOOLS, vResumed.phase);
    }

    private static void testTrackerThrottleAndPhaseBypass() {
        AgentTaskTracker tracker = new AgentTaskTracker(650L);
        check("STARTED emitted immediately",
                tracker.observe("c1", AgentTaskTracker.RUNNING, false, "Thinking", "THINKING", true, 1000L, true).event
                        == AgentTaskTracker.Event.STARTED);
        // Same phase within 650ms -> throttled (NONE)
        check("same phase within 650ms throttled",
                tracker.observe("c1", AgentTaskTracker.RUNNING, false, "Still thinking", "THINKING", true, 1400L, true).event
                        == AgentTaskTracker.Event.NONE);
        // Phase change within 650ms -> immediate bypass (PROGRESS)
        check("phase change bypasses 650ms throttle",
                tracker.observe("c1", AgentTaskTracker.RUNNING, false, "Reading file", "TOOLS", true, 1450L, true).event
                        == AgentTaskTracker.Event.PROGRESS);
        // Same phase after >= 650ms -> PROGRESS
        check("same phase after 650ms emits PROGRESS",
                tracker.observe("c1", AgentTaskTracker.RUNNING, false, "Running tests", "TOOLS", true, 2100L, true).event
                        == AgentTaskTracker.Event.PROGRESS);

        // Multi-task active & other_count
        tracker.observe("c2", AgentTaskTracker.RUNNING, false, "Working", "THINKING", true, 2200L, true);
        check("runningCount is 2", tracker.getRunningCount() == 2);
        check("otherCount is 1", tracker.getOtherCount() == 1);
        checkEquals("getActiveTask picks most recently updated", "c2", tracker.getActiveTask().conversationId);
    }

    private static void testAgentNotificationsForegroundSwitchAndExtras() throws Exception {
        final List<AgentNotifications.IslandPayload> posted = new ArrayList<>();
        final List<String> cancelled = new ArrayList<>();
        AgentNotifications.resetForTest(new AgentNotifications.NotificationSink() {
            @Override
            public void post(AgentNotifications.IslandPayload payload) {
                posted.add(payload);
            }

            @Override
            public void cancel(String tag, int notificationId) {
                cancelled.add(tag + ":" + notificationId);
            }
        });

        AgentNotifications.rememberTitle("conv-a", "Fix Dynamic Island");
        AgentNotifications.setForegroundState(true);

        AgentProgressSnapshot snapA = new AgentProgressSnapshot("conv-a");
        AgentProgressSnapshot.View vThink = snapA.applyUpdate(parse("{\"update\":{\"conversationId\":\"conv-a\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\",\"metadata\":{\"createdAt\":\"2026-12-15T09:00:00Z\"},\"plannerResponse\":{\"thinking\":\"Planning change\"}}]}}}}"), 1000L);
        AgentNotifications.observeForTest("conv-a", AgentTaskTracker.RUNNING, false, vThink, 1000L, true);
        check("no notification posted while app in foreground", posted.isEmpty());

        // Start second concurrent task while in foreground -> other_count = 1
        AgentProgressSnapshot snapB = new AgentProgressSnapshot("conv-b");
        AgentProgressSnapshot.View vToolB = snapB.applyUpdate(parse("{\"update\":{\"conversationId\":\"conv-b\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_RUN_COMMAND\",\"status\":\"CORTEX_STEP_STATUS_RUNNING\",\"metadata\":{\"toolSummary\":\"Running checks\"}}]}}}}"), 1100L);
        AgentNotifications.observeForTest("conv-b", AgentTaskTracker.RUNNING, false, vToolB, 1100L, true);
        check("still no notification posted while app in foreground", posted.isEmpty());

        // Minimize app -> setForegroundState(false) MUST immediately republish active task
        AgentNotifications.setForegroundState(false);
        check("setForegroundState(false) immediately posts working notification", posted.size() == 1);
        AgentNotifications.IslandPayload pWork = posted.get(0);
        checkEquals("working channel", AgentNotifications.CHANNEL_WORKING, pWork.channelId);
        check("version == 1", pWork.version == 1);
        checkEquals("conv_id", "conv-b", pWork.convId);
        checkEquals("title fallback Antigravity for untitled conv-b", "Antigravity", pWork.islandTitle);
        checkEquals("phase TOOLS", "TOOLS", pWork.phase);
        check("other_count == 1 for 2 running tasks", pWork.otherCount == 1);
        check("seq >= 1", pWork.seq >= 1L);

        // Returning to foreground immediately cancels working notification
        AgentNotifications.setForegroundState(true);
        check("setForegroundState(true) immediately cancels working notification",
                cancelled.contains(AgentNotifications.RUNNING_TAG + ":" + AgentNotifications.RUNNING_ID));

        // Minimize again and update conv-a through THINKING -> RESPONSE -> DONE
        AgentNotifications.setForegroundState(false);
        AgentProgressSnapshot.View vRespA = snapA.applyUpdate(parse("{\"update\":{\"conversationId\":\"conv-a\",\"status\":2,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_GENERATING\",\"plannerResponse\":{\"thinking\":\"Planning change\",\"response\":\"Final **clean** answer\"}}]}}}}"), 2000L);
        AgentNotifications.observeForTest("conv-a", AgentTaskTracker.RUNNING, false, vRespA, 2000L, true);
        AgentNotifications.IslandPayload pRespA = posted.get(posted.size() - 1);
        checkEquals("conv-a title remembered", "Fix Dynamic Island", pRespA.islandTitle);
        checkEquals("conv-a phase RESPONSE", "RESPONSE", pRespA.phase);
        checkEquals("conv-a active_id", "step-0", pRespA.activeId);
        checkEquals("conv-a cleaned response", "Final clean answer", pRespA.response);
        check("seq strictly monotonic", pRespA.seq > pWork.seq);

        AgentProgressSnapshot.View vDoneA = snapA.applyUpdate(parse("{\"update\":{\"conversationId\":\"conv-a\",\"status\":1,\"fullyIdle\":true,\"mainTrajectoryUpdate\":{\"stepsUpdate\":{"
                + "\"indices\":[0],\"steps\":[{\"type\":\"CORTEX_STEP_TYPE_PLANNER_RESPONSE\",\"status\":\"CORTEX_STEP_STATUS_DONE\",\"metadata\":{\"completedAt\":\"2026-12-15T09:00:31Z\"},\"plannerResponse\":{\"response\":\"Final **clean** answer\"}}]}}}}"), 3000L);
        AgentNotifications.observeForTest("conv-a", AgentTaskTracker.IDLE, true, vDoneA, 3000L, true);

        AgentNotifications.IslandPayload pDone = posted.get(posted.size() - 1);
        checkEquals("finished channel", AgentNotifications.CHANNEL_FINISHED, pDone.channelId);
        checkEquals("finished phase DONE", "DONE", pDone.phase);
        checkEquals("finished active_id preserved", pRespA.activeId, pDone.activeId);
        checkEquals("finished response populated", "Final clean answer", pDone.response);
        check("finished seq strictly monotonic", pDone.seq > pRespA.seq);
        JSONObject firstEntry = new JSONArray(pDone.entriesJson).getJSONObject(0);
        checkEquals("finished entry duration label", "Worked for 31s", firstEntry.optString("label", ""));
    }
}
