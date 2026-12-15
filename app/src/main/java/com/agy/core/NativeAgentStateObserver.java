package com.agy.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.agy.bridge.AgentNotifications;
import com.agy.bridge.AgentTaskTracker;
import com.agy.ui.MainActivity;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Service-owned agent state watchers running independently of the WebView.
 * Uses {@link NativeAgentStreamClient} to observe real Core completions over
 * pinned loopback ConnectRPC even when the Activity is paused or killed.
 */
public final class NativeAgentStateObserver {

    /** Listener notified on main or background thread when active watched agents transition empty <-> non-empty. */
    public interface ActiveStateListener {
        void onActiveStateChanged(boolean hasActiveAgents);
    }

    private static final String TAG = "NativeAgentObserver";
    public static final int MAX_WATCHES = 4;
    private static final long RECENT_NATIVE_FINISH_MS = 4000L;
    private static final String PREFS = "agy_native_task_observer";
    private static final String ACTIVE = "active_conversations";
    private static final String FINISHED_PREFIX = "native_completed_at:";
    private static final long FINISHED_VALID_MS = 6L * 60 * 60 * 1000L;
    private static final int MAX_FINISHED_RETAINED = 64;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private static volatile NativeAgentStateObserver instance;
    private static final Object LISTENER_LOCK = new Object();
    private static volatile ActiveStateListener activeStateListener;
    private static boolean lastNotifiedActive = false;

    private final Context context;
    private final ExecutorService pool;
    private final Map<String, Watch> watches = new LinkedHashMap<>();
    private volatile int activeWatchCount = 0;
    private final Map<String, Long> recentNativeFinish = new ConcurrentHashMap<>();
    private final AgentNotifications notifications;
    private volatile boolean stopped = false;
    private static final long PERSIST_DEBOUNCE_MS = 300L;
    private final Handler persistHandler = new Handler(Looper.getMainLooper());
    private final Runnable persistRunnable = new Runnable() {
        @Override
        public void run() {
            persistNow();
        }
    };

    private static final class Watch {
        final String id;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AgentProgressSnapshot snapshot;
        volatile NativeAgentStreamClient client;

        Watch(String id) {
            this.id = id;
            this.snapshot = new AgentProgressSnapshot(id);
        }

        void cancel() {
            cancelled.set(true);
            NativeAgentStreamClient current = client;
            if (current != null) {
                current.cancel();
            }
        }
    }

    public NativeAgentStateObserver(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.notifications = new AgentNotifications(this.context);
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                MAX_WATCHES, MAX_WATCHES, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    private int serial;

                    @Override
                    public synchronized Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "AGYNativeObserver-" + (++serial));
                        thread.setDaemon(true);
                        return thread;
                    }
                });
        executor.allowCoreThreadTimeOut(true);
        this.pool = executor;
    }

    public synchronized void start() {
        if (instance != null) {
            return;
        }
        instance = this;
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Set<String> pending = prefs.getStringSet(ACTIVE, new HashSet<String>());
        pruneFinishedPrefs(prefs, System.currentTimeMillis());
        for (String id : new HashSet<String>(pending)) {
            watch(id);
        }
        Log.i(TAG, "native observer started; restored=" + pending.size());
    }

    public void stop() {
        synchronized (this) {
            flushPersist();
            stopped = true;
            if (instance == this) {
                instance = null;
            }
            for (Watch watch : watches.values()) {
                watch.cancel();
            }
            watches.clear();
            activeWatchCount = 0;
        }
        pool.shutdownNow();
        notifyActiveStateChanged();
        Log.i(TAG, "native observer stopped");
    }

    /** Registers a listener for transitions between 0 and >=1 actively watched agents. */
    public static void setActiveStateListener(ActiveStateListener listener) {
        boolean current = hasActiveAgents();
        synchronized (LISTENER_LOCK) {
            activeStateListener = listener;
            lastNotifiedActive = current;
        }
    }

    /** Returns true while any agent conversation stream is actively being observed. */
    public static boolean hasActiveAgents() {
        NativeAgentStateObserver observer = instance;
        return observer != null && !observer.stopped && observer.activeWatchCount > 0;
    }

    private static void notifyActiveStateChanged() {
        boolean nowActive = hasActiveAgents();
        ActiveStateListener target = null;
        synchronized (LISTENER_LOCK) {
            if (activeStateListener != null && nowActive != lastNotifiedActive) {
                lastNotifiedActive = nowActive;
                target = activeStateListener;
            } else if (activeStateListener == null) {
                lastNotifiedActive = nowActive;
            }
        }
        NativeAgentStateObserver observer = instance;
        WakeLockHolder.getShared().setTagHeld(observer != null ? observer.context : null,
                "native_agent_running", nowActive);
        CoreIdleController.getShared().setNativeAgentActive(nowActive);
        if (target != null) {
            target.onActiveStateChanged(nowActive);
        }
    }

    /**
     * Pure-JVM testable FIFO/LRU eviction helper for bounded watch maps.
     * Evicts the oldest entry when {@code map.size() >= maxSize} and returns its key.
     */
    public static <V> String evictOldestIfAtCapacity(Map<String, V> map, int maxSize) {
        if (map == null || maxSize <= 0 || map.size() < maxSize) {
            return null;
        }
        Iterator<String> it = map.keySet().iterator();
        if (!it.hasNext()) {
            return null;
        }
        String oldestKey = it.next();
        it.remove();
        return oldestKey;
    }

    /** Called when WebView reports agent state transitions. */
    public static void onUiState(String id, int status, boolean fullyIdle) {
        NativeAgentStateObserver observer = instance;
        if (observer == null || !valid(id)) {
            return;
        }
        if (status == AgentTaskTracker.RUNNING || status == AgentTaskTracker.BUSY) {
            Long finishedAt = observer.recentNativeFinish.get(id);
            long now = System.currentTimeMillis();
            if (finishedAt != null && now >= finishedAt
                    && (now - finishedAt) < RECENT_NATIVE_FINISH_MS) {
                return;
            }
            observer.setNativeFinished(id, false);
            observer.watch(id);
        } else if (status == AgentTaskTracker.IDLE && fullyIdle) {
            observer.unwatch(id);
        }
    }

    /** Marks an active watched conversation as waiting for user approval from CoreEventWatcher. */
    public static void onApprovalRequested(String cascadeId, String summary) {
        NativeAgentStateObserver observer = instance;
        if (observer == null || observer.stopped) {
            return;
        }
        Watch target = null;
        synchronized (observer) {
            if (observer.stopped || observer.watches.isEmpty()) {
                return;
            }
            if (cascadeId != null && !cascadeId.trim().isEmpty()) {
                target = observer.watches.get(cascadeId.trim());
            } else if (observer.watches.size() == 1) {
                target = observer.watches.values().iterator().next();
            }
        }
        if (target != null && !target.cancelled.get()) {
            AgentProgressSnapshot.View view = target.snapshot.markWaitingApproval(
                    true, summary, System.currentTimeMillis());
            observer.notifications.observeNative(target.id, AgentTaskTracker.BUSY, false, view);
        }
    }

    /** Synchronous query used by sidebar reconciliation after resume/reload. */
    public static boolean wasRecentlyFinished(Context app, String id) {
        if (app == null || !valid(id)) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (CoreIpc.wasUiRecentlyFinished(id, now, FINISHED_VALID_MS)) {
            return true;
        }
        long storeWhen = CorePrefsStore.getFinishedTimestamp(app, id);
        if (storeWhen > 0L && now >= storeWhen && (now - storeWhen) <= FINISHED_VALID_MS) {
            return true;
        }
        long when = app.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(FINISHED_PREFIX + id, 0L);
        return when > 0L && now >= when && (now - when) <= FINISHED_VALID_MS;
    }

    private void setNativeFinished(String id, boolean finished) {
        long now = System.currentTimeMillis();
        if (finished) {
            CorePrefsStore.putFinishedTimestamp(context, id, now, FINISHED_VALID_MS, MAX_FINISHED_RETAINED);
        } else {
            CorePrefsStore.removeFinishedTimestamp(context, id);
        }
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        if (finished) {
            editor.putLong(FINISHED_PREFIX + id, now);
            for (String staleKey : collectExpiredFinishedKeys(prefs.getAll(), now, FINISHED_VALID_MS, MAX_FINISHED_RETAINED - 1)) {
                if (!(FINISHED_PREFIX + id).equals(staleKey)) {
                    editor.remove(staleKey);
                }
            }
        } else {
            editor.remove(FINISHED_PREFIX + id);
        }
        editor.apply();
        CoreIpc.broadcastNativeAgentState(context, id, finished);
        if (!com.agy.AgyApplication.isCoreProcess(context)) {
            MainActivity.dispatchNativeAgentState(id, finished);
        }
    }

    private static void pruneFinishedPrefs(SharedPreferences prefs, long nowMs) {
        if (prefs == null) {
            return;
        }
        java.util.List<String> stale = collectExpiredFinishedKeys(
                prefs.getAll(), nowMs, FINISHED_VALID_MS, MAX_FINISHED_RETAINED);
        if (stale.isEmpty()) {
            return;
        }
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : stale) {
            editor.remove(key);
        }
        editor.apply();
    }

    public static java.util.List<String> collectExpiredFinishedKeys(
            Map<String, ?> entries, long nowMs, long validMs, int maxRetained) {
        java.util.List<String> toRemove = new java.util.ArrayList<>();
        if (entries == null || entries.isEmpty()) {
            return toRemove;
        }
        java.util.List<Map.Entry<String, Long>> validEntries = new java.util.ArrayList<>();
        for (Map.Entry<String, ?> entry : entries.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith(FINISHED_PREFIX)) {
                continue;
            }
            Object rawVal = entry.getValue();
            if (!(rawVal instanceof Number)) {
                toRemove.add(key);
                continue;
            }
            long ts = ((Number) rawVal).longValue();
            if (ts <= 0L || (nowMs - ts) > validMs || ts > nowMs + 60_000L) {
                toRemove.add(key);
            } else {
                validEntries.add(new java.util.AbstractMap.SimpleEntry<>(key, ts));
            }
        }
        int limit = Math.max(0, maxRetained);
        if (validEntries.size() > limit) {
            java.util.Collections.sort(validEntries, new java.util.Comparator<Map.Entry<String, Long>>() {
                @Override
                public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                    return Long.compare(a.getValue(), b.getValue());
                }
            });
            int overflow = validEntries.size() - limit;
            for (int i = 0; i < overflow; i++) {
                toRemove.add(validEntries.get(i).getKey());
            }
        }
        return toRemove;
    }

    public static boolean valid(String id) {
        return id != null && UUID_PATTERN.matcher(id).matches();
    }

    private void watch(final String id) {
        synchronized (this) {
            if (stopped || !valid(id)) {
                return;
            }
            if (watches.containsKey(id)) {
                Watch existing = watches.remove(id);
                if (existing != null) {
                    watches.put(id, existing);
                }
                return;
            }
            if (watches.size() >= MAX_WATCHES) {
                Iterator<Map.Entry<String, Watch>> it = watches.entrySet().iterator();
                if (it.hasNext()) {
                    Map.Entry<String, Watch> oldest = it.next();
                    it.remove();
                    oldest.getValue().cancel();
                    Log.i(TAG, "evicted oldest watch due to MAX_WATCHES=" + MAX_WATCHES);
                }
            }
            if (recentNativeFinish.size() > 32) {
                long now = System.currentTimeMillis();
                for (Map.Entry<String, Long> item : recentNativeFinish.entrySet()) {
                    if ((now - item.getValue()) >= RECENT_NATIVE_FINISH_MS) {
                        recentNativeFinish.remove(item.getKey(), item.getValue());
                    }
                }
            }
            final Watch watch = new Watch(id);
            watches.put(id, watch);
            activeWatchCount = watches.size();
            persist();
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    observe(watch);
                }
            });
        }
        notifyActiveStateChanged();
    }

    private void unwatch(String id) {
        synchronized (this) {
            Watch watch = watches.remove(id);
            if (watch == null) {
                return;
            }
            watch.cancel();
            activeWatchCount = watches.size();
            persist();
        }
        notifyActiveStateChanged();
    }

    private void persist() {
        persistHandler.removeCallbacks(persistRunnable);
        persistHandler.postDelayed(persistRunnable, PERSIST_DEBOUNCE_MS);
    }

    private synchronized void flushPersist() {
        persistHandler.removeCallbacks(persistRunnable);
        persistNow();
    }

    private synchronized void persistNow() {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putStringSet(ACTIVE, new HashSet<String>(watches.keySet()))
                    .apply();
        } catch (Exception ignored) {
        }
    }

    private void observe(final Watch watch) {
        final int[] retries = new int[]{0};
        final boolean[] sawRunning = new boolean[]{false};
        final AtomicBoolean gotStatus = new AtomicBoolean(false);
        while (!stopped && !watch.cancelled.get()) {
            try {
                gotStatus.set(false);
                NativeAgentStreamClient client = new NativeAgentStreamClient(context);
                watch.client = client;
                client.subscribe(watch.id, new NativeAgentStreamClient.Listener() {
                    @Override
                    public boolean onUpdate(NativeAgentStreamClient.ParsedUpdate parsed) {
                        gotStatus.set(true);
                        retries[0] = 0;
                        if (stopped || watch.cancelled.get()) {
                            return false;
                        }
                        int status = parsed.status;
                        boolean fullyIdle = parsed.fullyIdle;
                        AgentProgressSnapshot.View view = watch.snapshot.applyUpdate(
                                parsed, System.currentTimeMillis());
                        if (status == AgentTaskTracker.RUNNING || status == AgentTaskTracker.BUSY
                                || (status == 0 && sawRunning[0])) {
                            sawRunning[0] = true;
                            int activeStatus = status != 0 ? status : AgentTaskTracker.RUNNING;
                            notifications.observeNative(watch.id, activeStatus, false, view);
                            return true;
                        }
                        if (status == AgentTaskTracker.IDLE && fullyIdle) {
                            recentNativeFinish.put(watch.id, System.currentTimeMillis());
                            setNativeFinished(watch.id, true);
                            if (sawRunning[0]) {
                                notifications.observeNative(watch.id, status, true, view);
                            }
                            unwatch(watch.id);
                            return false;
                        }
                        return true;
                    }
                });
                if (watch.cancelled.get() || stopped) {
                    break;
                }
                if (gotStatus.get()) {
                    Thread.sleep(1000L);
                } else {
                    retries[0]++;
                    long backoff = Math.min(15000L, 1000L * Math.min(15, retries[0]));
                    Thread.sleep(backoff);
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Exception e) {
                if (watch.cancelled.get() || stopped) {
                    break;
                }
                String msg = e.getMessage() != null ? e.getMessage() : "";
                if (msg.contains("CONNECT_unknown") || msg.contains("CONNECT_not_found")) {
                    unwatch(watch.id);
                    break;
                }
                retries[0]++;
                long backoff = Math.min(15000L, 1000L * Math.min(15, retries[0]));
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    break;
                }
            } finally {
                watch.client = null;
            }
        }
    }
}
