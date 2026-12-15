package com.agy.core;

import com.agy.bridge.AgentTaskTracker;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM per-conversation incremental progress state for Dynamic Island ({@code agy.island.* v1}).
 * Merges {@code stepsUpdate} deltas by step index, tracks turn duration and stable {@code active_id},
 * cleans noisy markdown, enforces length/byte caps, and formats up to 4 recent completed entries.
 */
public final class AgentProgressSnapshot {

    public static final String PHASE_THINKING = "THINKING";
    public static final String PHASE_TOOLS = "TOOLS";
    public static final String PHASE_RESPONSE = "RESPONSE";
    public static final String PHASE_WAITING_APPROVAL = "WAITING_APPROVAL";
    public static final String PHASE_COMPACTING = "COMPACTING";
    public static final String PHASE_DONE = "DONE";

    public static final int MAX_THINKING_CHARS = 600;
    public static final int MAX_RESPONSE_CHARS = 1400;
    public static final int MAX_ENTRIES = 4;
    public static final int MAX_ENTRIES_JSON_BYTES = 4096;
    private static final int MAX_ENTRY_TEXT_CHARS = 240;
    private static final int MAX_ENTRY_LABEL_CHARS = 64;

    private static final Pattern FENCE_OPEN_RE = Pattern.compile("(?m)^[ \\t]*```[A-Za-z0-9_+.-]*[ \\t]*$");
    private static final Pattern FENCE_CLOSE_RE = Pattern.compile("(?m)^[ \\t]*```[ \\t]*$");
    private static final Pattern HEADING_RE = Pattern.compile("(?m)^[ \\t]{0,3}#{1,6}[ \\t]+");
    private static final Pattern BLOCKQUOTE_RE = Pattern.compile("(?m)^[ \\t]*>[ \\t]?");
    private static final Pattern HR_RE = Pattern.compile("(?m)^[ \\t]*(?:[-*_][ \\t]*){3,}$");
    private static final Pattern BULLET_RE = Pattern.compile("(?m)^[ \\t]*[-*+][ \\t]+");
    private static final Pattern IMAGE_RE = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]*\\)");
    private static final Pattern LINK_RE = Pattern.compile("\\[([^\\]]+)\\]\\([^)]*\\)");
    private static final Pattern INLINE_CODE_RE = Pattern.compile("`([^`]+)`");
    private static final Pattern BOLD_STAR_RE = Pattern.compile("\\*\\*([^*\\n]+?)\\*\\*");
    private static final Pattern STRIKE_RE = Pattern.compile("~~([^~\\n]+?)~~");
    private static final Pattern ITALIC_STAR_RE = Pattern.compile("(?<![\\w*])\\*([^\\s*][^*\\n]*?[^\\s*]|[^\\s*])\\*(?![\\w*])");
    private static final Pattern EMPH_UNDER_RE = Pattern.compile("(?<![\\w_])_{1,2}([^\\s_][^_\\n]*?[^\\s_]|[^\\s_])_{1,2}(?![\\w_])");
    private static final Pattern MULTI_NEWLINE_RE = Pattern.compile("\\n{3,}");
    private static final Pattern MULTI_SPACE_RE = Pattern.compile("[ \\t]{2,}");

    /** One completed step/status entry serialized into {@code agy.island.entries_json}. */
    public static final class CompletedEntry {
        public final String id;
        public final String kind;
        public final String label;
        public final String text;

        public CompletedEntry(String id, String kind, String label, String text) {
            this.id = nonNull(id);
            this.kind = nonNull(kind);
            this.label = nonNull(label);
            this.text = nonNull(text);
        }
    }

    /** Immutable snapshot projection consumed by {@code AgentNotifications}. */
    public static final class View {
        public final String conversationId;
        public final String phase;
        public final String stage;
        public final long startedAtMs;
        public final long seq;
        public final String activeId;
        public final String thinking;
        public final String response;
        public final boolean truncated;
        public final String entriesJson;
        public final List<CompletedEntry> entries;
        public final boolean nativeRich;

        public View(String conversationId, String phase, String stage, long startedAtMs,
                    long seq, String activeId, String thinking, String response,
                    boolean truncated, String entriesJson, List<CompletedEntry> entries,
                    boolean nativeRich) {
            this.conversationId = nonNull(conversationId);
            this.phase = nonNull(phase);
            this.stage = nonNull(stage);
            this.startedAtMs = startedAtMs;
            this.seq = seq;
            this.activeId = nonNull(activeId);
            this.thinking = nonNull(thinking);
            this.response = nonNull(response);
            this.truncated = truncated;
            this.entriesJson = entriesJson != null ? entriesJson : "[]";
            this.entries = (entries == null || entries.isEmpty())
                    ? Collections.<CompletedEntry>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(entries));
            this.nativeRich = nativeRich;
        }
    }

    private static final class StepState {
        final int index;
        String type = "";
        String status = "";
        long createdAtMs = 0L;
        long startedAtMs = 0L;
        long completedAtMs = 0L;
        long observedCompletedAtMs = 0L;
        String toolAction = "";
        String toolSummary = "";
        String toolCallName = "";
        String focusTitle = "";
        String thinking = "";
        boolean thinkingTruncated = false;
        String rawThinking = "";
        boolean rawThinkingTruncated = false;
        String response = "";
        boolean responseTruncated = false;
        int toolCallCount = 0;
        String firstPlannerToolName = "";
        boolean hasRequestedInteraction = false;

        StepState(int index) {
            this.index = index;
        }
    }

    private final String conversationId;
    private final TreeMap<Integer, StepState> steps = new TreeMap<>();
    private long seq = 0L;
    private int lastRunStatus = 0;
    private boolean lastFullyIdle = false;
    private int currentTurnStartIndex = 0;
    private int lastSeenUserInputIndex = -1;
    private long turnWallStartMs = 0L;
    private boolean hasActiveHook = false;
    private String activeHookName = "";
    private boolean hasExecutionStatus = false;
    private String executionStatusKind = "";
    private String executionStatusMessage = "";
    private int modelAttempt = 0;
    private int modelMaxAttempts = 0;
    private long modelRetryAtMs = 0L;
    private boolean hasWaitingSteps = false;
    private boolean externalWaitingApproval = false;
    private String externalApprovalStage = "";
    private int nextSyntheticIndex = 0;

    public AgentProgressSnapshot(String conversationId) {
        this.conversationId = nonNull(conversationId);
    }

    public String getConversationId() {
        return conversationId;
    }

    public synchronized View applyUpdate(NativeAgentStreamClient.ParsedUpdate update, long nowMs) {
        seq++;
        if (update == null) {
            return computeView(nowMs);
        }

        boolean wasIdle = (lastRunStatus == AgentTaskTracker.IDLE && lastFullyIdle);
        int nextStatus = update.status != 0 ? update.status : lastRunStatus;
        boolean nextIdle = update.status != 0 ? update.fullyIdle : false;
        boolean startingNewTurnFromDone = wasIdle
                && (nextStatus == AgentTaskTracker.RUNNING || nextStatus == AgentTaskTracker.BUSY);

        if (update.totalStepsLength >= 0) {
            while (!steps.isEmpty() && steps.lastKey().intValue() >= update.totalStepsLength) {
                steps.pollLastEntry();
            }
        }

        boolean meaningfulStepAdvance = false;
        boolean updateHasWaitingStep = update.hasWaitingSteps;

        for (NativeAgentStreamClient.StepUpdate delta : update.steps) {
            int idx = delta.index >= 0 ? delta.index : nextSyntheticIndex++;
            if (delta.index >= nextSyntheticIndex) {
                nextSyntheticIndex = delta.index + 1;
            }
            StepState existing = steps.get(Integer.valueOf(idx));
            boolean isNew = (existing == null);
            if (existing == null) {
                existing = new StepState(idx);
                steps.put(Integer.valueOf(idx), existing);
            }

            String prevStatus = existing.status;
            String prevThinking = existing.thinking;
            String prevRawThinking = existing.rawThinking;
            String prevResponse = existing.response;
            String prevFocus = existing.focusTitle;

            if (!delta.type.isEmpty()) existing.type = delta.type;
            if (!delta.status.isEmpty()) existing.status = delta.status;
            if (delta.createdAtMs > 0L) existing.createdAtMs = delta.createdAtMs;
            if (delta.startedAtMs > 0L) existing.startedAtMs = delta.startedAtMs;
            if (delta.completedAtMs > 0L) existing.completedAtMs = delta.completedAtMs;
            if (isStepFinished(existing.status) && existing.observedCompletedAtMs == 0L) {
                existing.observedCompletedAtMs = existing.completedAtMs > 0L ? existing.completedAtMs : nowMs;
            }
            if (!delta.toolAction.isEmpty()) existing.toolAction = delta.toolAction;
            if (!delta.toolSummary.isEmpty()) existing.toolSummary = delta.toolSummary;
            if (!delta.toolCallName.isEmpty()) existing.toolCallName = delta.toolCallName;
            if (!delta.focusTitle.isEmpty()) existing.focusTitle = delta.focusTitle;
            if (!delta.thinking.isEmpty()) {
                existing.thinking = delta.thinking;
                existing.thinkingTruncated = delta.thinkingTruncated;
            }
            if (!delta.rawThinking.isEmpty()) {
                existing.rawThinking = delta.rawThinking;
                existing.rawThinkingTruncated = delta.rawThinkingTruncated;
            }
            if (!delta.response.isEmpty()) {
                existing.response = delta.response;
                existing.responseTruncated = delta.responseTruncated;
            }
            if (delta.toolCallCount > 0) {
                existing.toolCallCount = delta.toolCallCount;
            }
            if (!delta.firstPlannerToolName.isEmpty()) {
                existing.firstPlannerToolName = delta.firstPlannerToolName;
            }
            existing.hasRequestedInteraction = delta.hasRequestedInteraction
                    || isStepWaiting(existing.status);

            if (existing.hasRequestedInteraction || isStepWaiting(existing.status)) {
                updateHasWaitingStep = true;
            } else {
                boolean statusAdvanced = !existing.status.equals(prevStatus)
                        && (isStepRunningOrGenerating(existing.status) || isStepDone(existing.status));
                boolean contentAdvanced = !existing.thinking.equals(prevThinking)
                        || !existing.rawThinking.equals(prevRawThinking)
                        || !existing.response.equals(prevResponse)
                        || !existing.focusTitle.equals(prevFocus);
                if (isNew || statusAdvanced || contentAdvanced) {
                    meaningfulStepAdvance = true;
                }
            }
        }

        // Recompute current turn boundary from the latest USER_INPUT step.
        int latestUserInput = -1;
        for (Map.Entry<Integer, StepState> entry : steps.entrySet()) {
            if (isUserInputStep(entry.getValue())) {
                latestUserInput = entry.getKey().intValue();
            }
        }
        if (latestUserInput >= 0 && latestUserInput > lastSeenUserInputIndex) {
            lastSeenUserInputIndex = latestUserInput;
            currentTurnStartIndex = latestUserInput + 1;
            turnWallStartMs = nowMs;
            externalWaitingApproval = false;
            externalApprovalStage = "";
        } else if (startingNewTurnFromDone) {
            if (!steps.isEmpty()) {
                currentTurnStartIndex = steps.lastKey().intValue() + 1;
            }
            turnWallStartMs = nowMs;
            externalWaitingApproval = false;
            externalApprovalStage = "";
        } else if (turnWallStartMs == 0L) {
            turnWallStartMs = nowMs;
        }

        lastRunStatus = nextStatus;
        lastFullyIdle = nextIdle;

        hasActiveHook = update.hasActiveHook;
        activeHookName = update.activeHookName;
        hasExecutionStatus = update.hasExecutionStatus;
        executionStatusKind = update.executionStatusKind;
        executionStatusMessage = update.executionStatusMessage;
        modelAttempt = update.modelAttempt;
        modelMaxAttempts = update.modelMaxAttempts;
        modelRetryAtMs = update.modelRetryAtMs;
        hasWaitingSteps = update.hasWaitingSteps;

        if ((lastRunStatus == AgentTaskTracker.IDLE && lastFullyIdle)
                || (meaningfulStepAdvance && !updateHasWaitingStep)) {
            externalWaitingApproval = false;
            externalApprovalStage = "";
        }

        return computeView(nowMs);
    }

    public synchronized View markWaitingApproval(boolean waiting, String summary, long nowMs) {
        seq++;
        this.externalWaitingApproval = waiting;
        this.externalApprovalStage = waiting ? cleanOneLine(summary, 120) : "";
        if (turnWallStartMs == 0L) {
            turnWallStartMs = nowMs;
        }
        return computeView(nowMs);
    }

    public synchronized View snapshotView(long nowMs) {
        return computeView(nowMs);
    }

    /** Creates a fallback view when WebView reports state before native stream updates arrive. */
    public static View fallbackView(String conversationId, int status, boolean fullyIdle,
                                    String rawStage, long startedAtMs, long seq) {
        String phase = (status == AgentTaskTracker.IDLE && fullyIdle) ? PHASE_DONE : PHASE_THINKING;
        String stage = cleanOneLine(rawStage, 120);
        if (stage.isEmpty()) {
            stage = PHASE_DONE.equals(phase) ? "Done" : "Agent is working";
        }
        return new View(
                conversationId,
                phase,
                stage,
                startedAtMs,
                seq,
                "",
                "",
                "",
                false,
                "[]",
                Collections.<CompletedEntry>emptyList(),
                false);
    }

    private View computeView(long nowMs) {
        long turnStartedAt = resolveTurnStartedAtMs(nowMs);
        String activeFocusTitle = "";
        StepState latestPlanner = null;
        StepState latestWorkStep = null;
        StepState waitingStep = null;
        long lastCompletedAt = 0L;

        for (Map.Entry<Integer, StepState> entry : steps.tailMap(Integer.valueOf(currentTurnStartIndex), true).entrySet()) {
            StepState st = entry.getValue();
            if (st.completedAtMs > lastCompletedAt) {
                lastCompletedAt = st.completedAtMs;
            } else if (st.observedCompletedAtMs > lastCompletedAt) {
                lastCompletedAt = st.observedCompletedAtMs;
            }
            if (isUpdateFocusStep(st) && !st.focusTitle.isEmpty()) {
                activeFocusTitle = cleanOneLine(st.focusTitle, 120);
            }
            if (st.hasRequestedInteraction || isStepWaiting(st.status)) {
                waitingStep = st;
            }
            if (isPlannerResponseStep(st)) {
                latestPlanner = st;
                latestWorkStep = st;
            } else if (!isUserInputStep(st) && !isNoiseStep(st)) {
                latestWorkStep = st;
            }
        }

        String activeId = latestPlanner != null ? ("step-" + latestPlanner.index) : "";
        String rawThink = latestPlanner != null
                ? (!latestPlanner.thinking.isEmpty() ? latestPlanner.thinking : latestPlanner.rawThinking)
                : "";
        boolean scannerThinkTrunc = latestPlanner != null
                && (!latestPlanner.thinking.isEmpty() ? latestPlanner.thinkingTruncated : latestPlanner.rawThinkingTruncated);
        String rawResp = latestPlanner != null ? latestPlanner.response : "";
        boolean scannerRespTrunc = latestPlanner != null && latestPlanner.responseTruncated;

        TruncatedText cleanThink = cleanAndTruncate(rawThink, MAX_THINKING_CHARS, scannerThinkTrunc);
        TruncatedText cleanResp = cleanAndTruncate(rawResp, MAX_RESPONSE_CHARS, scannerRespTrunc);

        boolean done = (lastRunStatus == AgentTaskTracker.IDLE && lastFullyIdle);
        String phase;
        String stage;

        if (done) {
            phase = PHASE_DONE;
            if (activeId.isEmpty()) {
                activeId = "turn-" + currentTurnStartIndex;
            }
            long endMs = lastCompletedAt > turnStartedAt ? lastCompletedAt : nowMs;
            long turnDur = Math.max(0L, endMs - turnStartedAt);
            String worked = formatWorkedFor(turnDur);
            stage = !worked.isEmpty() ? worked : "Done";
        } else if (externalWaitingApproval || hasWaitingSteps || waitingStep != null) {
            phase = PHASE_WAITING_APPROVAL;
            String waitLabel = waitingStep != null ? bestStepLabel(waitingStep) : "";
            stage = firstNonEmpty(externalApprovalStage, waitLabel, "Waiting for approval");
        } else if (isCompactingHook()) {
            phase = PHASE_COMPACTING;
            stage = "Compacting";
        } else if (latestWorkStep != null && !isPlannerResponseStep(latestWorkStep)
                && (isStepActive(latestWorkStep.status) || latestPlanner == null
                || latestWorkStep.index > latestPlanner.index)) {
            phase = PHASE_TOOLS;
            stage = firstNonEmpty(bestStepLabel(latestWorkStep), activeFocusTitle, "Working");
        } else if (latestPlanner != null) {
            if (!cleanResp.text.isEmpty()
                    && (latestPlanner.toolCallCount == 0 || isStepDone(latestPlanner.status))) {
                phase = PHASE_RESPONSE;
                stage = firstNonEmpty(activeFocusTitle, "Responding");
            } else if (!cleanThink.text.isEmpty()) {
                phase = PHASE_THINKING;
                stage = firstNonEmpty(activeFocusTitle, "Thinking");
            } else if (latestPlanner.toolCallCount > 0) {
                phase = PHASE_TOOLS;
                stage = firstNonEmpty(
                        humanizeToolName(latestPlanner.firstPlannerToolName),
                        activeFocusTitle,
                        "Running tools");
            } else {
                phase = PHASE_THINKING;
                stage = firstNonEmpty(executionStatusLabel(nowMs), activeFocusTitle, "Thinking");
            }
        } else {
            phase = PHASE_THINKING;
            stage = firstNonEmpty(executionStatusLabel(nowMs), activeFocusTitle, "Working");
        }

        boolean activeTruncated;
        if (PHASE_RESPONSE.equals(phase) || PHASE_DONE.equals(phase)) {
            activeTruncated = !cleanResp.text.isEmpty() ? cleanResp.truncated : cleanThink.truncated;
        } else if (PHASE_THINKING.equals(phase)) {
            activeTruncated = cleanThink.truncated || cleanResp.truncated;
        } else {
            activeTruncated = (!cleanResp.text.isEmpty() && cleanResp.truncated)
                    || (cleanResp.text.isEmpty() && cleanThink.truncated);
        }

        long endForTurn = done ? (lastCompletedAt > turnStartedAt ? lastCompletedAt : nowMs) : 0L;
        long turnDurForEntry = done ? Math.max(0L, endForTurn - turnStartedAt) : 0L;
        List<CompletedEntry> completed = buildCompletedEntries(activeId, done, turnDurForEntry);
        String entriesJson = serializeEntriesJson(completed);

        return new View(
                conversationId,
                phase,
                cleanOneLine(stage, 120),
                turnStartedAt,
                seq,
                activeId,
                cleanThink.text,
                cleanResp.text,
                activeTruncated,
                entriesJson,
                completed,
                true);
    }

    private long resolveTurnStartedAtMs(long nowMs) {
        long earliestStepMs = 0L;
        for (Map.Entry<Integer, StepState> entry : steps.tailMap(Integer.valueOf(currentTurnStartIndex), true).entrySet()) {
            StepState st = entry.getValue();
            long ts = st.startedAtMs > 0L ? st.startedAtMs : st.createdAtMs;
            if (ts > 0L && (earliestStepMs == 0L || ts < earliestStepMs)) {
                earliestStepMs = ts;
            }
        }
        if (earliestStepMs > 0L) {
            return earliestStepMs;
        }
        if (lastSeenUserInputIndex >= 0) {
            StepState ui = steps.get(Integer.valueOf(lastSeenUserInputIndex));
            if (ui != null && ui.createdAtMs > 0L) {
                return ui.createdAtMs;
            }
        }
        if (turnWallStartMs > 0L) {
            return turnWallStartMs;
        }
        return nowMs;
    }

    private List<CompletedEntry> buildCompletedEntries(String activeId, boolean turnDone, long turnDurationMs) {
        List<CompletedEntry> all = new ArrayList<>();
        for (Map.Entry<Integer, StepState> entry : steps.tailMap(Integer.valueOf(currentTurnStartIndex), true).entrySet()) {
            StepState st = entry.getValue();
            if (!isStepFinished(st.status) || isUserInputStep(st) || isNoiseStep(st)) {
                continue;
            }
            String stepId = "step-" + st.index;
            long durMs = stepDurationMs(st);
            String durLabel = formatWorkedFor(durMs);

            if (isUpdateFocusStep(st)) {
                String txt = cleanOneLine(firstNonEmpty(st.focusTitle, st.toolSummary), MAX_ENTRY_TEXT_CHARS);
                if (!txt.isEmpty()) {
                    all.add(new CompletedEntry(stepId, "status",
                            clipChars(firstNonEmpty(durLabel, "Status"), MAX_ENTRY_LABEL_CHARS), txt));
                }
            } else if (isPlannerResponseStep(st)) {
                if (!stepId.equals(activeId)) {
                    String cleaned = cleanMarkdown(st.response);
                    if (!cleaned.isEmpty()) {
                        all.add(new CompletedEntry(stepId, "response",
                                clipChars(firstNonEmpty(durLabel, "Response"), MAX_ENTRY_LABEL_CHARS),
                                clipChars(cleaned, MAX_ENTRY_TEXT_CHARS)));
                    }
                }
            } else {
                String txt = cleanOneLine(bestStepLabel(st), MAX_ENTRY_TEXT_CHARS);
                if (!txt.isEmpty()) {
                    String fallbackLabel = isStepError(st.status) ? "Error"
                            : firstNonEmpty(cleanOneLine(st.toolAction, MAX_ENTRY_LABEL_CHARS), "Tool");
                    all.add(new CompletedEntry(stepId, "tool",
                            clipChars(firstNonEmpty(durLabel, fallbackLabel), MAX_ENTRY_LABEL_CHARS), txt));
                }
            }
        }

        if (turnDone && all.isEmpty() && turnDurationMs > 0L) {
            String worked = formatWorkedFor(turnDurationMs);
            if (!worked.isEmpty()) {
                all.add(new CompletedEntry(
                        "turn-" + currentTurnStartIndex,
                        "status",
                        worked,
                        "Completed"));
            }
        }

        if (all.size() <= MAX_ENTRIES) {
            return all;
        }
        return new ArrayList<>(all.subList(all.size() - MAX_ENTRIES, all.size()));
    }

    private static String serializeEntriesJson(List<CompletedEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return "[]";
        }
        List<CompletedEntry> trimmed = new ArrayList<>(entries);
        String json = toJsonArray(trimmed);
        if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRIES_JSON_BYTES) {
            return json;
        }
        // First shrink entry texts proportionally if UTF-8 bytes exceed 4096.
        for (int limit = 120; limit >= 40; limit -= 40) {
            List<CompletedEntry> shrunk = new ArrayList<>(trimmed.size());
            for (CompletedEntry e : trimmed) {
                shrunk.add(new CompletedEntry(e.id, e.kind, e.label, clipChars(e.text, limit)));
            }
            json = toJsonArray(shrunk);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRIES_JSON_BYTES) {
                return json;
            }
        }
        // Drop oldest entries from front until guaranteed <= 4096 UTF-8 bytes.
        while (trimmed.size() > 1) {
            trimmed.remove(0);
            json = toJsonArray(trimmed);
            if (json.getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRIES_JSON_BYTES) {
                return json;
            }
        }
        CompletedEntry last = trimmed.get(0);
        String single = toJsonArray(Collections.singletonList(
                new CompletedEntry(last.id, last.kind, clipChars(last.label, 32), clipChars(last.text, 64))));
        return single.getBytes(StandardCharsets.UTF_8).length <= MAX_ENTRIES_JSON_BYTES ? single : "[]";
    }

    private static String toJsonArray(List<CompletedEntry> entries) {
        JSONArray arr = new JSONArray();
        try {
            for (CompletedEntry e : entries) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("kind", e.kind);
                o.put("label", e.label);
                o.put("text", e.text);
                arr.put(o);
            }
        } catch (Exception ignored) {
            return "[]";
        }
        return arr.toString();
    }

    /** Formats duration in Antigravity style: {@code "Worked for 31s"} or {@code "Worked for Xm Ys"}. */
    public static String formatWorkedFor(long durationMs) {
        if (durationMs <= 0L) {
            return "";
        }
        long sec = Math.max(1L, (durationMs + 500L) / 1000L);
        if (sec < 60L) {
            return "Worked for " + sec + "s";
        }
        return "Worked for " + (sec / 60L) + "m " + (sec % 60L) + "s";
    }

    private static long stepDurationMs(StepState st) {
        long start = st.startedAtMs > 0L ? st.startedAtMs : st.createdAtMs;
        long end = st.completedAtMs > 0L ? st.completedAtMs : st.observedCompletedAtMs;
        if (start > 0L && end >= start) {
            return end - start;
        }
        return 0L;
    }

    private boolean isCompactingHook() {
        if (!hasActiveHook || activeHookName.isEmpty()) {
            return false;
        }
        String lower = activeHookName.toLowerCase(Locale.US);
        return "context_summary".equals(lower) || lower.contains("compact");
    }

    private String executionStatusLabel(long nowMs) {
        if (!hasExecutionStatus) {
            return "";
        }
        if ("initialization".equals(executionStatusKind)) {
            return !executionStatusMessage.isEmpty() ? executionStatusMessage : "Initializing";
        }
        if ("modelRequest".equals(executionStatusKind)) {
            if (modelRetryAtMs > nowMs) {
                long sec = Math.max(1L, (modelRetryAtMs - nowMs + 999L) / 1000L);
                return "Retrying in " + sec + "s";
            }
            if (modelAttempt > 0 && modelMaxAttempts > 0) {
                return "Retrying (" + modelAttempt + "/" + modelMaxAttempts + ")";
            }
            return "Model retrying";
        }
        return executionStatusMessage;
    }

    private static String bestStepLabel(StepState st) {
        if (!st.toolSummary.isEmpty()) {
            return st.toolSummary;
        }
        if (!st.focusTitle.isEmpty()) {
            return st.focusTitle;
        }
        if (!st.toolAction.isEmpty()) {
            return st.toolAction;
        }
        if (!st.toolCallName.isEmpty()) {
            return humanizeToolName(st.toolCallName);
        }
        return humanizeStepType(st.type);
    }

    private static String humanizeToolName(String name) {
        if (name == null || name.trim().isEmpty()) {
            return "";
        }
        String clean = name.trim().replace('_', ' ');
        if (clean.isEmpty()) {
            return "";
        }
        return Character.toUpperCase(clean.charAt(0)) + clean.substring(1);
    }

    private static String humanizeStepType(String type) {
        if (type == null || type.isEmpty()) {
            return "";
        }
        String s = type.startsWith("CORTEX_STEP_TYPE_")
                ? type.substring("CORTEX_STEP_TYPE_".length())
                : type;
        if ("UNSPECIFIED".equals(s) || "DUMMY".equals(s) || "GENERIC".equals(s)
                || "PLANNER_RESPONSE".equals(s) || "USER_INPUT".equals(s)) {
            return "";
        }
        String[] parts = s.toLowerCase(Locale.US).split("_");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
        }
        return sb.toString();
    }

    /** Strips noisy markdown syntax while keeping readable prose, identifiers, and bullets. */
    public static String cleanMarkdown(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        s = FENCE_OPEN_RE.matcher(s).replaceAll("");
        s = FENCE_CLOSE_RE.matcher(s).replaceAll("");
        s = IMAGE_RE.matcher(s).replaceAll("$1");
        s = LINK_RE.matcher(s).replaceAll("$1");
        s = HEADING_RE.matcher(s).replaceAll("");
        s = BLOCKQUOTE_RE.matcher(s).replaceAll("");
        s = HR_RE.matcher(s).replaceAll("");
        s = BULLET_RE.matcher(s).replaceAll("• ");
        s = INLINE_CODE_RE.matcher(s).replaceAll("$1");
        s = BOLD_STAR_RE.matcher(s).replaceAll("$1");
        s = STRIKE_RE.matcher(s).replaceAll("$1");
        s = ITALIC_STAR_RE.matcher(s).replaceAll("$1");
        s = EMPH_UNDER_RE.matcher(s).replaceAll("$1");
        s = MULTI_SPACE_RE.matcher(s).replaceAll(" ");
        s = MULTI_NEWLINE_RE.matcher(s).replaceAll("\n\n");
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < lines.length; i++) {
            String trimmedLine = lines[i].trim();
            if (i > 0) {
                out.append('\n');
            }
            out.append(trimmedLine);
        }
        return MULTI_NEWLINE_RE.matcher(out.toString()).replaceAll("\n\n").trim();
    }

    private static final class TruncatedText {
        final String text;
        final boolean truncated;

        TruncatedText(String text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }
    }

    private static TruncatedText cleanAndTruncate(String raw, int maxChars, boolean alreadyTruncated) {
        String cleaned = cleanMarkdown(raw);
        if (cleaned.isEmpty()) {
            return new TruncatedText("", alreadyTruncated);
        }
        if (cleaned.length() <= maxChars) {
            return new TruncatedText(cleaned, alreadyTruncated);
        }
        return new TruncatedText(clipChars(cleaned, maxChars), true);
    }

    private static String clipChars(String s, int maxChars) {
        if (s == null || s.isEmpty() || maxChars <= 0) {
            return "";
        }
        if (s.length() <= maxChars) {
            return s;
        }
        if (maxChars == 1) {
            return "…";
        }
        int end = maxChars - 1;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end).trim() + "…";
    }

    private static String cleanOneLine(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        String collapsed = s.replaceAll("\\s+", " ").trim();
        return clipChars(collapsed, maxChars);
    }

    private static String firstNonEmpty(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String nonNull(String s) {
        return s != null ? s : "";
    }

    private static boolean isPlannerResponseStep(StepState st) {
        if ("15".equals(st.type) || st.type.endsWith("PLANNER_RESPONSE")) {
            return true;
        }
        return st.type.isEmpty() && (!st.thinking.isEmpty() || !st.rawThinking.isEmpty()
                || !st.response.isEmpty() || st.toolCallCount > 0);
    }

    private static boolean isUserInputStep(StepState st) {
        return "14".equals(st.type) || st.type.endsWith("USER_INPUT");
    }

    private static boolean isUpdateFocusStep(StepState st) {
        return "update_focus".equals(st.toolCallName) || "updateFocus".equals(st.toolCallName)
                || (!st.focusTitle.isEmpty() && st.toolSummary.isEmpty() && st.toolAction.isEmpty());
    }

    private static boolean isNoiseStep(StepState st) {
        return "1".equals(st.type) || "23".equals(st.type) || "90".equals(st.type)
                || "101".equals(st.type) || "98".equals(st.type)
                || st.type.endsWith("DUMMY") || st.type.endsWith("CHECKPOINT")
                || st.type.endsWith("EPHEMERAL_MESSAGE") || st.type.endsWith("SYSTEM_MESSAGE")
                || st.type.endsWith("CONVERSATION_HISTORY") || st.type.endsWith("DIRECTORY_RULES")
                || st.type.endsWith("CONFIG");
    }

    private static boolean isStepWaiting(String status) {
        return "9".equals(status) || status.endsWith("WAITING");
    }

    private static boolean isStepRunningOrGenerating(String status) {
        return "2".equals(status) || "8".equals(status)
                || status.endsWith("RUNNING") || status.endsWith("GENERATING");
    }

    private static boolean isStepActive(String status) {
        return isStepRunningOrGenerating(status)
                || "1".equals(status) || "11".equals(status)
                || status.endsWith("PENDING") || status.endsWith("QUEUED");
    }

    private static boolean isStepDone(String status) {
        return "3".equals(status) || status.endsWith("DONE");
    }

    private static boolean isStepError(String status) {
        return "7".equals(status) || status.endsWith("ERROR");
    }

    private static boolean isStepFinished(String status) {
        return isStepDone(status) || isStepError(status)
                || "6".equals(status) || "12".equals(status) || "5".equals(status)
                || status.endsWith("CANCELED") || status.endsWith("INTERRUPTED")
                || status.endsWith("CLEARED");
    }
}
