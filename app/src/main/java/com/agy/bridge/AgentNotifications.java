package com.agy.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.agy.core.AgentProgressSnapshot;
import com.agy.util.HostActivityResolver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Native agent lifecycle notification manager backed by {@link AgentTaskTracker},
 * {@link AgentProgressSnapshot}, and {@link AgentCompletionQueue}. Delivers background
 * Dynamic Island ({@code agy.island.* v1}) progress and completion alerts with
 * conversation deep-links even while the WebView renderer is suspended.
 */
public final class AgentNotifications {

    private static final String TAG = "AgentNotifications";
    private static final String PREFS = "agy_agent_completions";
    private static final String KEY_PENDING = "pending_entries";
    private static final String KEY_LAST_ALERT_MS = "last_alert_ms";
    public static final String CHANNEL_WORKING = "agy_agent_working_v1";
    public static final String CHANNEL_FINISHED = "agy_agent_finished_v1";
    private static final String CHANNEL_IN_CHAT = "agy_agent_in_chat_v1";
    public static final String RUNNING_TAG = "agy_running_summary";
    public static final int RUNNING_ID = 21001;
    public static final int FINISHED_ID = 21002;
    private static final int MAX_TITLES = 64;
    private static final long TRACKER_THROTTLE_MS = 650L;
    private static final long COMPLETION_DEDUPE_MS = 45_000L;
    private static final long GLOBAL_COMPLETION_DEDUPE_MS = 10_000L;

    // agy.island.* v1 protocol contract
    public static final int ISLAND_VERSION = 1;
    public static final String DEFAULT_ISLAND_TITLE = "Antigravity";
    public static final String EXTRA_ISLAND_VERSION = "agy.island.version";
    public static final String EXTRA_ISLAND_CONV_ID = "agy.island.conv_id";
    public static final String EXTRA_ISLAND_TITLE = "agy.island.title";
    public static final String EXTRA_ISLAND_PHASE = "agy.island.phase";
    public static final String EXTRA_ISLAND_STAGE = "agy.island.stage";
    public static final String EXTRA_ISLAND_STARTED_AT = "agy.island.started_at";
    public static final String EXTRA_ISLAND_SEQ = "agy.island.seq";
    public static final String EXTRA_ISLAND_ACTIVE_ID = "agy.island.active_id";
    public static final String EXTRA_ISLAND_THINKING = "agy.island.thinking";
    public static final String EXTRA_ISLAND_RESPONSE = "agy.island.response";
    public static final String EXTRA_ISLAND_TRUNCATED = "agy.island.truncated";
    public static final String EXTRA_ISLAND_OTHER_COUNT = "agy.island.other_count";
    public static final String EXTRA_ISLAND_ENTRIES_JSON = "agy.island.entries_json";

    /** Pure-JVM notification payload mirroring the posted notification and {@code agy.island.*} extras. */
    public static final class IslandPayload {
        public final String channelId;
        public final String tag;
        public final int notificationId;
        public final String contentTitle;
        public final String contentBody;
        public final long whenMs;
        public final boolean ongoing;
        public final boolean autoCancel;
        public final int version;
        public final String convId;
        public final String islandTitle;
        public final String phase;
        public final String stage;
        public final long startedAt;
        public final long seq;
        public final String activeId;
        public final String thinking;
        public final String response;
        public final boolean truncated;
        public final int otherCount;
        public final String entriesJson;

        public IslandPayload(String channelId, String tag, int notificationId,
                             String contentTitle, String contentBody, long whenMs,
                             boolean ongoing, boolean autoCancel,
                             int version, String convId, String islandTitle,
                             String phase, String stage, long startedAt, long seq,
                             String activeId, String thinking, String response,
                             boolean truncated, int otherCount, String entriesJson) {
            this.channelId = channelId != null ? channelId : "";
            this.tag = tag != null ? tag : "";
            this.notificationId = notificationId;
            this.contentTitle = contentTitle != null ? contentTitle : DEFAULT_ISLAND_TITLE;
            this.contentBody = contentBody != null ? contentBody : "";
            this.whenMs = whenMs;
            this.ongoing = ongoing;
            this.autoCancel = autoCancel;
            this.version = version;
            this.convId = convId != null ? convId : "";
            this.islandTitle = islandTitle != null && !islandTitle.isEmpty()
                    ? islandTitle : DEFAULT_ISLAND_TITLE;
            this.phase = phase != null ? phase : AgentProgressSnapshot.PHASE_THINKING;
            this.stage = stage != null ? stage : "";
            this.startedAt = startedAt;
            this.seq = seq;
            this.activeId = activeId != null ? activeId : "";
            this.thinking = thinking != null ? thinking : "";
            this.response = response != null ? response : "";
            this.truncated = truncated;
            this.otherCount = Math.max(0, otherCount);
            this.entriesJson = entriesJson != null ? entriesJson : "[]";
        }
    }

    /** Optional sink used by pure-JVM unit tests to observe posted and cancelled notifications. */
    public interface NotificationSink {
        void post(IslandPayload payload);
        void cancel(String tag, int notificationId);
    }

    private static final AgentTaskTracker TRACKER = new AgentTaskTracker(TRACKER_THROTTLE_MS);
    private static final Map<String, String> TITLES = new LinkedHashMap<>();
    private static final Map<String, Long> RECENT_COMPLETIONS = new LinkedHashMap<>();
    private static final Map<String, AgentProgressSnapshot.View> SNAPSHOTS = new LinkedHashMap<>();
    private static final Map<String, String> LAST_FINGERPRINTS = new LinkedHashMap<>();
    private static final AtomicLong ISLAND_SEQ = new AtomicLong(0L);
    private static volatile String visibleConversationId = "";
    private static volatile boolean appInForeground = false;
    private static volatile Context sharedContext;
    private static volatile NotificationManager sharedManager;
    private static volatile NotificationSink testSink;
    private static AgentCompletionQueue sharedQueue;
    private static Handler sharedHandler;

    private final Context context;
    private final NotificationManager notifications;

    public AgentNotifications(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.notifications = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        sharedContext = this.context;
        if (this.notifications != null) {
            sharedManager = this.notifications;
        }
        ensureChannels();
        ensureQueue(this.context, this.notifications);
    }

    public static void setForegroundState(boolean foreground) {
        synchronized (TRACKER) {
            appInForeground = foreground;
            NotificationManager mgr = sharedManager;
            if (foreground) {
                cancelInternal(mgr, RUNNING_TAG, RUNNING_ID);
            } else {
                visibleConversationId = "";
                AgentTaskTracker.ActiveTask active = TRACKER.getActiveTask();
                if (active != null) {
                    AgentProgressSnapshot.View view = SNAPSHOTS.get(active.conversationId);
                    postWorkingLocked(sharedContext, mgr, active.conversationId,
                            view, active.stage, active.startedAt);
                }
            }
        }
        AgentCompletionQueue q = sharedQueue;
        if (q != null) {
            q.contextChanged();
        }
    }

    public static void setVisibleConversation(String conversationId) {
        visibleConversationId = conversationId != null ? conversationId.trim() : "";
        if (!visibleConversationId.isEmpty() && appInForeground) {
            NotificationManager mgr = sharedManager;
            cancelInternal(mgr, visibleConversationId, FINISHED_ID);
            cancelInternal(mgr, visibleConversationId, RUNNING_ID);
        }
        AgentCompletionQueue q = sharedQueue;
        if (q != null) {
            q.contextChanged();
        }
    }

    public static boolean isAppInForeground() {
        return appInForeground;
    }

    public static boolean isConversationVisible(String conversationId) {
        if (!appInForeground) {
            return false;
        }
        if (conversationId == null || conversationId.trim().isEmpty()) {
            return true;
        }
        String vis = visibleConversationId;
        return vis != null && !vis.isEmpty() && vis.equals(conversationId.trim());
    }

    /**
     * Cross-source completion deduplication across WebView, NativeObserver, and agy-daemon.
     * Returns true if this caller should post the completion notification.
     */
    public static boolean tryClaimCompletionSlot(String conversationId, long nowMs) {
        String key = (conversationId != null && !conversationId.trim().isEmpty())
                ? conversationId.trim()
                : "__global__";
        synchronized (RECENT_COMPLETIONS) {
            java.util.Iterator<Map.Entry<String, Long>> it = RECENT_COMPLETIONS.entrySet().iterator();
            long latestAny = 0L;
            while (it.hasNext()) {
                Map.Entry<String, Long> e = it.next();
                long ts = e.getValue() != null ? e.getValue() : 0L;
                if (nowMs - ts > COMPLETION_DEDUPE_MS || ts > nowMs + 60_000L) {
                    it.remove();
                } else if (ts > latestAny) {
                    latestAny = ts;
                }
            }
            if ("__global__".equals(key)) {
                if (latestAny > 0L && (nowMs - latestAny) < GLOBAL_COMPLETION_DEDUPE_MS) {
                    return false;
                }
            } else {
                Long prev = RECENT_COMPLETIONS.get(key);
                if (prev != null && (nowMs - prev) < COMPLETION_DEDUPE_MS) {
                    return false;
                }
            }
            RECENT_COMPLETIONS.put(key, nowMs);
            while (RECENT_COMPLETIONS.size() > MAX_TITLES) {
                RECENT_COMPLETIONS.remove(RECENT_COMPLETIONS.keySet().iterator().next());
            }
            return true;
        }
    }

    public static void resetCompletionDedupeForTest() {
        synchronized (RECENT_COMPLETIONS) {
            RECENT_COMPLETIONS.clear();
        }
    }

    /** Pure-JVM test reset installing a mock {@link NotificationSink} and clearing static state. */
    public static void resetForTest(NotificationSink sink) {
        synchronized (TRACKER) {
            TRACKER.clearForTest();
            SNAPSHOTS.clear();
            LAST_FINGERPRINTS.clear();
            appInForeground = false;
            visibleConversationId = "";
            testSink = sink;
            ISLAND_SEQ.set(0L);
        }
        synchronized (TITLES) {
            TITLES.clear();
        }
        resetCompletionDedupeForTest();
    }

    /** Pure-JVM test entry point bypassing Android {@link Context} / {@link Looper}. */
    public static void observeForTest(String conversationId, int status, boolean fullyIdle,
                                      AgentProgressSnapshot.View snapshot, long nowMs,
                                      boolean nativeSource) {
        emitInternal(null, null, conversationId, status, fullyIdle,
                snapshot != null ? snapshot.stage : "", snapshot, nowMs, nativeSource);
    }

    public static void rememberTitle(String conversationId, String title) {
        if (conversationId == null || conversationId.trim().isEmpty() || title == null) {
            return;
        }
        String cleanTitle = title.replaceAll("\\s+", " ").trim();
        if (cleanTitle.isEmpty()) {
            return;
        }
        if (cleanTitle.length() > 96) {
            cleanTitle = cleanTitle.substring(0, 96);
        }
        synchronized (TITLES) {
            TITLES.remove(conversationId);
            TITLES.put(conversationId, cleanTitle);
            while (TITLES.size() > MAX_TITLES) {
                TITLES.remove(TITLES.keySet().iterator().next());
            }
        }
    }

    public void observe(String conversationId, int status, boolean fullyIdle, String stage) {
        emitInternal(context, notifications, conversationId, status, fullyIdle,
                stage, null, System.currentTimeMillis(), false);
    }

    public void observeNative(String conversationId, int status, boolean fullyIdle, String stage) {
        emitInternal(context, notifications, conversationId, status, fullyIdle,
                stage, null, System.currentTimeMillis(), true);
    }

    public void observeNative(String conversationId, int status, boolean fullyIdle,
                              AgentProgressSnapshot.View snapshot) {
        emitInternal(context, notifications, conversationId, status, fullyIdle,
                snapshot != null ? snapshot.stage : "", snapshot, System.currentTimeMillis(), true);
    }

    private static void emitInternal(Context ctx, NotificationManager mgr,
                                     String conversationId, int status, boolean fullyIdle,
                                     String stage, AgentProgressSnapshot.View providedView,
                                     long detectedAt, boolean nativeSource) {
        synchronized (TRACKER) {
            AgentProgressSnapshot.View effectiveView = resolveEffectiveViewLocked(
                    conversationId, status, fullyIdle, stage, providedView, detectedAt);
            String effectiveStage = effectiveView != null && !effectiveView.stage.isEmpty()
                    ? effectiveView.stage : stage;
            String effectivePhase = effectiveView != null ? effectiveView.phase : "";
            String fingerprint = buildFingerprint(effectiveView, effectiveStage, effectivePhase);
            String prevFingerprint = LAST_FINGERPRINTS.get(conversationId);
            boolean contentChanged = prevFingerprint == null || !prevFingerprint.equals(fingerprint);

            final AgentTaskTracker.Change update = TRACKER.observe(
                    conversationId, status, fullyIdle, effectiveStage, effectivePhase,
                    contentChanged, detectedAt, nativeSource);
            if (update.event == AgentTaskTracker.Event.NONE) {
                return;
            }
            try {
                if (update.event == AgentTaskTracker.Event.FINISHED) {
                    LAST_FINGERPRINTS.remove(update.conversationId);
                    AgentProgressSnapshot.View doneView = promoteViewToDoneLocked(
                            update.conversationId, effectiveView, update.startedAt, detectedAt);
                    if (doneView != null) {
                        putLru(SNAPSHOTS, update.conversationId, doneView);
                    }
                    cancelInternal(mgr, update.conversationId, RUNNING_ID);
                    AgentTaskTracker.ActiveTask nextActive = TRACKER.getActiveTask();
                    if (nextActive != null && !appInForeground && !isVisibleConversation(nextActive.conversationId)) {
                        AgentProgressSnapshot.View nextView = SNAPSHOTS.get(nextActive.conversationId);
                        postWorkingLocked(ctx, mgr, nextActive.conversationId,
                                nextView, nextActive.stage, nextActive.startedAt);
                    } else {
                        cancelInternal(mgr, RUNNING_TAG, RUNNING_ID);
                    }

                    final Handler h = sharedHandler;
                    final AgentCompletionQueue q = sharedQueue;
                    if (h != null && q != null) {
                        h.post(new Runnable() {
                            @Override
                            public void run() {
                                q.enqueue(new AgentCompletionQueue.Entry(
                                        update.conversationId, detectedAt, nativeSource));
                            }
                        });
                    } else if (testSink != null && !appInForeground
                            && !isVisibleConversation(update.conversationId)
                            && tryClaimCompletionSlot(update.conversationId, detectedAt)) {
                        postFinishedLocked(ctx, mgr, update.conversationId, detectedAt);
                    }
                } else if (update.event == AgentTaskTracker.Event.STARTED
                        || update.event == AgentTaskTracker.Event.PROGRESS) {
                    putLru(LAST_FINGERPRINTS, update.conversationId, fingerprint);
                    final Handler h = sharedHandler;
                    final AgentCompletionQueue q = sharedQueue;
                    if (h != null && q != null) {
                        h.post(new Runnable() {
                            @Override
                            public void run() {
                                q.cancel(update.conversationId);
                            }
                        });
                    }
                    postWorkingLocked(ctx, mgr, update.conversationId,
                            effectiveView, update.stage, update.startedAt);
                }
            } catch (Throwable t) {
                Log.w(TAG, "notification emit failed: " + t.getMessage());
            }
        }
    }

    private static AgentProgressSnapshot.View resolveEffectiveViewLocked(
            String conversationId, int status, boolean fullyIdle,
            String rawStage, AgentProgressSnapshot.View providedView, long nowMs) {
        if (conversationId == null || conversationId.isEmpty()) {
            return providedView;
        }
        AgentProgressSnapshot.View existing = SNAPSHOTS.get(conversationId);
        if (providedView != null && (providedView.nativeRich || existing == null || !existing.nativeRich)) {
            putLru(SNAPSHOTS, conversationId, providedView);
            return providedView;
        }
        if (existing != null && existing.nativeRich) {
            if (status == AgentTaskTracker.IDLE && fullyIdle) {
                return promoteViewToDoneLocked(conversationId, existing, existing.startedAtMs, nowMs);
            }
            return existing;
        }
        long existingStart = TRACKER.getTaskStartedAt(conversationId);
        long startedAt = existingStart > 0L ? existingStart : nowMs;
        AgentProgressSnapshot.View fallback = AgentProgressSnapshot.fallbackView(
                conversationId, status, fullyIdle, rawStage, startedAt, 0L);
        putLru(SNAPSHOTS, conversationId, fallback);
        return fallback;
    }

    private static AgentProgressSnapshot.View promoteViewToDoneLocked(
            String conversationId, AgentProgressSnapshot.View base,
            long trackerStartedAt, long nowMs) {
        if (base == null) {
            base = SNAPSHOTS.get(conversationId);
        }
        if (base == null) {
            long started = trackerStartedAt > 0L ? trackerStartedAt : nowMs;
            String worked = AgentProgressSnapshot.formatWorkedFor(Math.max(0L, nowMs - started));
            return new AgentProgressSnapshot.View(
                    conversationId,
                    AgentProgressSnapshot.PHASE_DONE,
                    worked.isEmpty() ? "Done" : worked,
                    started,
                    0L,
                    "",
                    "",
                    "",
                    false,
                    "[]",
                    Collections.<AgentProgressSnapshot.CompletedEntry>emptyList(),
                    false);
        }
        if (AgentProgressSnapshot.PHASE_DONE.equals(base.phase)) {
            return base;
        }
        long started = base.startedAtMs > 0L ? base.startedAtMs
                : (trackerStartedAt > 0L ? trackerStartedAt : nowMs);
        String worked = AgentProgressSnapshot.formatWorkedFor(Math.max(0L, nowMs - started));
        String stage = !worked.isEmpty() ? worked : (!base.stage.isEmpty() ? base.stage : "Done");
        return new AgentProgressSnapshot.View(
                conversationId,
                AgentProgressSnapshot.PHASE_DONE,
                stage,
                started,
                base.seq,
                base.activeId,
                base.thinking,
                base.response,
                base.truncated,
                base.entriesJson,
                base.entries,
                base.nativeRich);
    }

    private static String buildFingerprint(AgentProgressSnapshot.View v, String stage, String phase) {
        if (v == null) {
            return (phase != null ? phase : "") + "|" + (stage != null ? stage : "");
        }
        return v.phase + "|" + v.stage + "|" + v.activeId + "|"
                + v.thinking.length() + ":" + v.thinking.hashCode() + "|"
                + v.response.length() + ":" + v.response.hashCode() + "|"
                + v.truncated + "|" + v.entriesJson.hashCode();
    }

    private static <V> void putLru(Map<String, V> map, String key, V value) {
        map.remove(key);
        map.put(key, value);
        while (map.size() > MAX_TITLES) {
            map.remove(map.keySet().iterator().next());
        }
    }

    private static void postWorkingLocked(Context ctx, NotificationManager mgr,
                                          String conversationId, AgentProgressSnapshot.View view,
                                          String fallbackStage, long trackerStartedAt) {
        if (appInForeground || isVisibleConversation(conversationId)) {
            return;
        }
        if (testSink == null && (ctx == null || mgr == null)) {
            return;
        }
        String islandTitle = resolveTitle(conversationId, DEFAULT_ISLAND_TITLE);
        String phase = (view != null && !view.phase.isEmpty())
                ? view.phase : AgentProgressSnapshot.PHASE_THINKING;
        String stage = (view != null && !view.stage.isEmpty())
                ? view.stage
                : ((fallbackStage != null && !fallbackStage.isEmpty()) ? fallbackStage : "Agent is working");
        long startedAt = (view != null && view.startedAtMs > 0L)
                ? view.startedAtMs
                : (trackerStartedAt > 0L ? trackerStartedAt : System.currentTimeMillis());
        long seq = ISLAND_SEQ.incrementAndGet();
        String activeId = view != null ? view.activeId : "";
        String thinking = view != null ? view.thinking : "";
        String response = view != null ? view.response : "";
        boolean truncated = view != null && view.truncated;
        int otherCount = TRACKER.getOtherCount();
        String entriesJson = view != null ? view.entriesJson : "[]";

        String body = !response.isEmpty() ? previewLine(response, 240)
                : (!thinking.isEmpty() ? previewLine(thinking, 240) : stage);
        IslandPayload payload = new IslandPayload(
                CHANNEL_WORKING, RUNNING_TAG, RUNNING_ID,
                islandTitle, body, startedAt, true, false,
                ISLAND_VERSION, conversationId, islandTitle,
                phase, stage, startedAt, seq, activeId,
                thinking, response, truncated, otherCount, entriesJson);
        deliverPayload(ctx, mgr, payload);
    }

    private static boolean postFinishedLocked(Context ctx, NotificationManager mgr,
                                              String conversationId, long completedAt) {
        AgentProgressSnapshot.View view = SNAPSHOTS.get(conversationId);
        long trackerStart = TRACKER.getTaskStartedAt(conversationId);
        AgentProgressSnapshot.View doneView = promoteViewToDoneLocked(
                conversationId, view, trackerStart, completedAt);
        String islandTitle = resolveTitle(conversationId, DEFAULT_ISLAND_TITLE);
        String time = new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date(completedAt));
        String fallbackBody = "Finished at " + time + " — tap to open";
        String body = !doneView.response.isEmpty()
                ? previewLine(doneView.response, 240) : fallbackBody;
        long startedAt = doneView.startedAtMs > 0L ? doneView.startedAtMs : completedAt;
        long seq = ISLAND_SEQ.incrementAndGet();
        int otherCount = TRACKER.getOtherCount();

        IslandPayload payload = new IslandPayload(
                CHANNEL_FINISHED, conversationId, FINISHED_ID,
                islandTitle, body, completedAt, false, true,
                ISLAND_VERSION, conversationId, islandTitle,
                AgentProgressSnapshot.PHASE_DONE, doneView.stage, startedAt, seq,
                doneView.activeId, doneView.thinking, doneView.response,
                doneView.truncated, otherCount, doneView.entriesJson);
        deliverPayload(ctx, mgr, payload);
        return true;
    }

    private static void deliverPayload(Context ctx, NotificationManager mgr, IslandPayload payload) {
        NotificationSink sink = testSink;
        if (sink != null) {
            sink.post(payload);
            return;
        }
        if (ctx == null || mgr == null) {
            return;
        }
        Notification n = buildStaticNotification(ctx, payload);
        mgr.notify(payload.tag, payload.notificationId, n);
    }

    private static void cancelInternal(NotificationManager mgr, String tag, int id) {
        NotificationSink sink = testSink;
        if (sink != null) {
            sink.cancel(tag, id);
            return;
        }
        if (mgr != null) {
            try {
                mgr.cancel(tag, id);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean isVisibleConversation(String conversationId) {
        if (!appInForeground) {
            return false;
        }
        String vis = visibleConversationId;
        return vis != null && !vis.isEmpty() && vis.equals(conversationId);
    }

    private static String resolveTitle(String conversationId, String fallback) {
        synchronized (TITLES) {
            String title = TITLES.get(conversationId);
            if (title != null && !title.isEmpty()) {
                return title;
            }
        }
        return fallback;
    }

    private static String previewLine(String s, int maxChars) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        if (one.length() <= maxChars) {
            return one;
        }
        return one.substring(0, Math.max(0, maxChars - 1)).trim() + "…";
    }

    private void ensureChannels() {
        if (notifications == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel working = new NotificationChannel(
                CHANNEL_WORKING, "Agent progress", NotificationManager.IMPORTANCE_LOW);
        working.setDescription("Ongoing background AI task status");
        working.setSound(null, null);
        working.enableVibration(false);
        notifications.createNotificationChannel(working);

        NotificationChannel finished = new NotificationChannel(
                CHANNEL_FINISHED, "Agent completed", NotificationManager.IMPORTANCE_HIGH);
        finished.setDescription("Alerts when an AI conversation finishes in the background");
        finished.enableVibration(true);
        notifications.createNotificationChannel(finished);

        NotificationChannel inChat = new NotificationChannel(
                CHANNEL_IN_CHAT, "Agent in-chat updates", NotificationManager.IMPORTANCE_LOW);
        inChat.setDescription("Silent completion updates for the active conversation");
        inChat.setSound(null, null);
        inChat.enableVibration(false);
        notifications.createNotificationChannel(inChat);
    }

    private static synchronized void ensureQueue(final Context appCtx, final NotificationManager mgr) {
        if (sharedQueue != null) {
            return;
        }
        sharedHandler = new Handler(Looper.getMainLooper());
        List<AgentCompletionQueue.Entry> restored = loadPending(appCtx);
        AgentCompletionQueue.Clock clock = new AgentCompletionQueue.Clock() {
            @Override
            public long now() {
                return System.currentTimeMillis();
            }
        };
        AgentCompletionQueue.Scheduler scheduler = new AgentCompletionQueue.Scheduler() {
            @Override
            public void schedule(Runnable task, long delayMs) {
                sharedHandler.postDelayed(task, Math.max(0L, delayMs));
            }

            @Override
            public void cancel(Runnable task) {
                sharedHandler.removeCallbacks(task);
            }
        };
        AgentCompletionQueue.Output output = new AgentCompletionQueue.Output() {
            @Override
            public boolean isVisible(String id) {
                return isVisibleConversation(id);
            }

            @Override
            public boolean post(AgentCompletionQueue.Entry entry, boolean headsUp) {
                if (mgr == null) {
                    return false;
                }
                if (!headsUp || appInForeground) {
                    synchronized (TRACKER) {
                        if (TRACKER.getActiveTask() == null || appInForeground) {
                            cancelInternal(mgr, RUNNING_TAG, RUNNING_ID);
                        }
                        cancelInternal(mgr, entry.id, RUNNING_ID);
                    }
                    return true;
                }
                if (!tryClaimCompletionSlot(entry.id, System.currentTimeMillis())) {
                    return true;
                }
                try {
                    boolean posted;
                    synchronized (TRACKER) {
                        posted = postFinishedLocked(appCtx, mgr, entry.id, entry.completedAt);
                    }
                    if (posted) {
                        saveLastAlertMs(appCtx, System.currentTimeMillis());
                    }
                    return posted;
                } catch (Throwable t) {
                    Log.w(TAG, "post completion notification failed: " + t.getMessage());
                    return false;
                }
            }

            @Override
            public void save(List<AgentCompletionQueue.Entry> pending) {
                savePending(appCtx, pending);
            }
        };
        sharedQueue = new AgentCompletionQueue(clock, scheduler, output, restored);
        long lastAlert = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_ALERT_MS, 0L);
        if (lastAlert > 0L) {
            long elapsed = System.currentTimeMillis() - lastAlert;
            if (elapsed >= 0L && elapsed < AgentCompletionQueue.ALERT_INTERVAL_MS) {
                sharedQueue.restoreAlertDelay(AgentCompletionQueue.ALERT_INTERVAL_MS - elapsed);
            }
        }
        sharedQueue.contextChanged();
    }

    /** Builds the {@code agy.island.*} v1 {@link Bundle} extras for a notification. */
    public static Bundle buildIslandExtras(IslandPayload p) {
        Bundle extras = new Bundle();
        extras.putInt(EXTRA_ISLAND_VERSION, p.version);
        extras.putString(EXTRA_ISLAND_CONV_ID, p.convId);
        extras.putString(EXTRA_ISLAND_TITLE, p.islandTitle);
        extras.putString(EXTRA_ISLAND_PHASE, p.phase);
        extras.putString(EXTRA_ISLAND_STAGE, p.stage);
        extras.putLong(EXTRA_ISLAND_STARTED_AT, p.startedAt);
        extras.putLong(EXTRA_ISLAND_SEQ, p.seq);
        extras.putString(EXTRA_ISLAND_ACTIVE_ID, p.activeId);
        extras.putString(EXTRA_ISLAND_THINKING, p.thinking);
        extras.putString(EXTRA_ISLAND_RESPONSE, p.response);
        extras.putBoolean(EXTRA_ISLAND_TRUNCATED, p.truncated);
        extras.putInt(EXTRA_ISLAND_OTHER_COUNT, p.otherCount);
        extras.putString(EXTRA_ISLAND_ENTRIES_JSON, p.entriesJson);
        return extras;
    }

    private static Notification buildStaticNotification(Context ctx, IslandPayload p) {
        int icon = ctx.getResources().getIdentifier("ic_notification", "drawable", ctx.getPackageName());
        if (icon == 0) {
            icon = android.R.drawable.stat_notify_more;
        }
        Intent openIntent = HostActivityResolver.createOpenIntent(ctx, p.convId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int reqCode = ("agy_island:" + p.convId).hashCode();
        PendingIntent pi = PendingIntent.getActivity(ctx, reqCode, openIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, p.channelId)
                : new Notification.Builder(ctx);
        builder.setSmallIcon(icon)
                .setContentTitle(p.contentTitle)
                .setContentText(p.contentBody)
                .setWhen(p.whenMs)
                .setShowWhen(true)
                .setOngoing(p.ongoing)
                .setAutoCancel(p.autoCancel)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .addExtras(buildIslandExtras(p));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setStyle(new Notification.BigTextStyle().bigText(p.contentBody));
        }
        return builder.build();
    }

    private static List<AgentCompletionQueue.Entry> loadPending(Context ctx) {
        List<AgentCompletionQueue.Entry> list = new ArrayList<>();
        try {
            SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String raw = sp.getString(KEY_PENDING, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    list.add(new AgentCompletionQueue.Entry(
                            o.optString("id", ""),
                            o.optLong("at", 0L),
                            o.optBoolean("nat", true)));
                }
            }
        } catch (Exception ignored) {
        }
        return list;
    }

    private static void savePending(Context ctx, List<AgentCompletionQueue.Entry> entries) {
        try {
            JSONArray arr = new JSONArray();
            for (AgentCompletionQueue.Entry e : entries) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("at", e.completedAt);
                o.put("nat", e.nativeSource);
                arr.put(o);
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_PENDING, arr.toString())
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private static void saveLastAlertMs(Context ctx, long ms) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_ALERT_MS, ms)
                    .apply();
        } catch (Exception ignored) {
        }
    }
}
