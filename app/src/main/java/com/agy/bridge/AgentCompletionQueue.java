package com.agy.bridge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Pure-JVM FIFO queue for agent completion alerts with dedup, 5-second spacing
 * between heads-up banners, and immediate silent/non-banner delivery when visible.
 */
public final class AgentCompletionQueue {

    public static final long ALERT_INTERVAL_MS = 15_000L;
    public static final int MAX_PENDING = 128;

    public static final class Entry {
        public final String id;
        public final long completedAt;
        public final boolean nativeSource;

        public Entry(String id, long completedAt, boolean nativeSource) {
            this.id = id;
            this.completedAt = completedAt;
            this.nativeSource = nativeSource;
        }
    }

    public interface Clock {
        long now();
    }

    public interface Scheduler {
        void schedule(Runnable task, long delayMs);
        void cancel(Runnable task);
    }

    public interface Output {
        boolean isVisible(String id);
        boolean post(Entry entry, boolean headsUp);
        void save(List<Entry> pending);
    }

    private final Clock clock;
    private final Scheduler scheduler;
    private final Output output;
    private final LinkedHashMap<String, Entry> pending = new LinkedHashMap<>();
    private final Runnable drainTask = new Runnable() {
        @Override
        public void run() {
            drain();
        }
    };
    private long lastAlert;
    private boolean hasAlert;

    public AgentCompletionQueue(Clock clock, Scheduler scheduler, Output output, List<Entry> restored) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.output = output;
        if (restored != null) {
            for (Entry entry : restored) {
                if (valid(entry) && pending.size() < MAX_PENDING) {
                    pending.put(entry.id, entry);
                }
            }
        }
    }

    private static boolean valid(Entry e) {
        return e != null
                && e.id != null
                && e.id.matches("[A-Za-z0-9_+:-]{1,128}")
                && e.completedAt > 0L;
    }

    public long remainingAlertDelay() {
        return hasAlert ? Math.max(0L, ALERT_INTERVAL_MS - (clock.now() - lastAlert)) : 0L;
    }

    public void restoreAlertDelay(long remaining) {
        long clamped = Math.max(0L, Math.min(ALERT_INTERVAL_MS, remaining));
        if (clamped > 0L) {
            hasAlert = true;
            lastAlert = clock.now() - ALERT_INTERVAL_MS + clamped;
        }
    }

    public void enqueue(Entry entry) {
        if (!valid(entry)) {
            return;
        }
        if (!pending.containsKey(entry.id) && pending.size() >= MAX_PENDING) {
            // Evict oldest to stay bounded without throwing on long-running sessions
            String oldest = pending.keySet().iterator().next();
            pending.remove(oldest);
        }
        pending.put(entry.id, entry);
        save();
        contextChanged();
    }

    public void cancel(String id) {
        if (id != null && pending.remove(id) != null) {
            save();
            contextChanged();
        }
    }

    public void contextChanged() {
        scheduler.cancel(drainTask);
        scheduler.schedule(drainTask, 0L);
    }

    public int pendingCount() {
        return pending.size();
    }

    private void save() {
        output.save(new ArrayList<>(pending.values()));
    }

    private void drain() {
        for (Entry entry : new ArrayList<>(pending.values())) {
            if (output.isVisible(entry.id)) {
                if (output.post(entry, false)) {
                    pending.remove(entry.id);
                    save();
                }
            }
        }
        if (pending.isEmpty()) {
            return;
        }
        long remaining = remainingAlertDelay();
        if (remaining > 0L) {
            scheduler.schedule(drainTask, remaining);
            return;
        }
        Entry entry = pending.values().iterator().next();
        boolean headsUp = !output.isVisible(entry.id);
        if (!output.post(entry, headsUp)) {
            scheduler.schedule(drainTask, ALERT_INTERVAL_MS);
            return;
        }
        pending.remove(entry.id);
        if (headsUp) {
            hasAlert = true;
            lastAlert = clock.now();
        }
        save();
        if (!pending.isEmpty()) {
            scheduler.schedule(drainTask, headsUp ? ALERT_INTERVAL_MS : 0L);
        }
    }
}
