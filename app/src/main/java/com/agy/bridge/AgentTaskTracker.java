package com.agy.bridge;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure-JVM transition filter for agent notifications. Prevents mistaking initial
 * IDLE states for completion and filters stale post-completion WebView echoes.
 */
public final class AgentTaskTracker {

    public static final int IDLE = 1;
    public static final int RUNNING = 2;
    public static final int BUSY = 4;
    public static final int MAX_TASKS = 16;
    private static final long FINISHED_GRACE_MS = 10_000L;
    private static final String DEFAULT_STAGE = "Agent is working";

    public enum Event { NONE, STARTED, PROGRESS, FINISHED }

    public static final class Change {
        public final Event event;
        public final String conversationId;
        public final String stage;
        public final String phase;
        public final long startedAt;

        Change(Event event, String id, String stage, long startedAt) {
            this(event, id, stage, "", startedAt);
        }

        Change(Event event, String id, String stage, String phase, long startedAt) {
            this.event = event;
            this.conversationId = id;
            this.stage = stage;
            this.phase = phase != null ? phase : "";
            this.startedAt = startedAt;
        }
    }

    /** Immutable snapshot of the currently active running task. */
    public static final class ActiveTask {
        public final String conversationId;
        public final String stage;
        public final String phase;
        public final long startedAt;
        public final long updatedAt;

        ActiveTask(String conversationId, String stage, String phase, long startedAt, long updatedAt) {
            this.conversationId = conversationId;
            this.stage = stage;
            this.phase = phase;
            this.startedAt = startedAt;
            this.updatedAt = updatedAt;
        }
    }

    private static final class Task {
        final long startedAt;
        String stage;
        String phase;
        long updatedAt;

        Task(long startedAt, String stage, String phase) {
            this.startedAt = startedAt;
            this.updatedAt = startedAt;
            this.stage = stage;
            this.phase = phase;
        }
    }

    private final Map<String, Task> running = new LinkedHashMap<>();
    private final Map<String, Long> recentlyFinished = new LinkedHashMap<>();
    private final long minUpdateMs;

    public AgentTaskTracker(long minUpdateMs) {
        this.minUpdateMs = Math.max(0L, minUpdateMs);
    }

    public synchronized Change observe(String id, int status, boolean fullyIdle,
                                       String rawStage, long nowMs) {
        return observe(id, status, fullyIdle, rawStage, "", false, nowMs, false);
    }

    public synchronized Change observe(String id, int status, boolean fullyIdle,
                                       String rawStage, long nowMs, boolean nativeSource) {
        return observe(id, status, fullyIdle, rawStage, "", false, nowMs, nativeSource);
    }

    public synchronized Change observe(String id, int status, boolean fullyIdle,
                                       String rawStage, String rawPhase,
                                       boolean contentChanged, long nowMs, boolean nativeSource) {
        if (id == null || id.isEmpty() || id.length() > 128
                || !id.matches("[A-Za-z0-9_+:-]+")) {
            return new Change(Event.NONE, "", "", "", 0L);
        }
        Task existing = running.get(id);
        if (status == IDLE && fullyIdle) {
            if (existing == null) {
                return new Change(Event.NONE, id, "", "", 0L);
            }
            running.remove(id);
            recentlyFinished.put(id, nowMs);
            if (recentlyFinished.size() > MAX_TASKS * 2) {
                recentlyFinished.remove(recentlyFinished.keySet().iterator().next());
            }
            return new Change(Event.FINISHED, id, existing.stage, "DONE", existing.startedAt);
        }
        if (status != RUNNING && status != BUSY) {
            return new Change(Event.NONE, id, "", "", 0L);
        }

        String stage = sanitize(rawStage);
        String phase = sanitizePhase(rawPhase);
        if (existing == null) {
            Long lastFinish = recentlyFinished.get(id);
            if (!nativeSource && lastFinish != null && nowMs >= lastFinish
                    && (nowMs - lastFinish) < FINISHED_GRACE_MS) {
                return new Change(Event.NONE, id, "", "", 0L);
            }
            if (running.size() >= MAX_TASKS) {
                return new Change(Event.NONE, id, "", "", 0L);
            }
            recentlyFinished.remove(id);
            running.put(id, new Task(nowMs, stage, phase));
            return new Change(Event.STARTED, id, stage, phase, nowMs);
        }

        boolean phaseChanged = !phase.isEmpty() && !phase.equals(existing.phase);
        boolean stageChanged = !stage.equals(existing.stage);
        if (phaseChanged) {
            existing.phase = phase;
            existing.stage = stage;
            existing.updatedAt = nowMs;
            return new Change(Event.PROGRESS, id, stage, phase, existing.startedAt);
        }
        if ((stageChanged || contentChanged) && (nowMs - existing.updatedAt) >= minUpdateMs) {
            existing.stage = stage;
            existing.updatedAt = nowMs;
            return new Change(Event.PROGRESS, id, stage, existing.phase, existing.startedAt);
        }
        return new Change(Event.NONE, id, existing.stage, existing.phase, existing.startedAt);
    }

    public synchronized int getRunningCount() {
        return running.size();
    }

    public synchronized int getOtherCount() {
        return Math.max(0, running.size() - 1);
    }

    public synchronized ActiveTask getActiveTask() {
        if (running.isEmpty()) {
            return null;
        }
        String bestId = null;
        Task best = null;
        for (Map.Entry<String, Task> entry : running.entrySet()) {
            Task t = entry.getValue();
            if (best == null || t.updatedAt >= best.updatedAt) {
                bestId = entry.getKey();
                best = t;
            }
        }
        return best != null
                ? new ActiveTask(bestId, best.stage, best.phase, best.startedAt, best.updatedAt)
                : null;
    }

    public synchronized long getTaskStartedAt(String id) {
        Task t = running.get(id);
        return t != null ? t.startedAt : 0L;
    }

    public synchronized void clearForTest() {
        running.clear();
        recentlyFinished.clear();
    }

    private static String sanitizePhase(String p) {
        return p == null ? "" : p.trim();
    }

    private static String sanitize(String s) {
        if (s == null || s.trim().isEmpty()) {
            return DEFAULT_STAGE;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 120; i++) {
            char ch = s.charAt(i);
            sb.append((ch >= 32 && ch != 127) ? ch : ' ');
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? DEFAULT_STAGE : result;
    }
}
