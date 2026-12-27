package com.agy.core;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * Tracks complete-idle eligibility for {@link CoreServerService} and triggers
 * {@link Host#requestIdleStop()} only after all in-memory, local subsystem,
 * daemon, and ConnectRPC trajectory checks report idle for the configured window.
 */
public final class CoreIdleController {

    private static final String TAG = "CoreIdleController";
    private static final long MAX_TICK_DELAY_MS = 60_000L;
    private static final long MIN_TICK_DELAY_MS = 1_000L;

    public interface Clock {
        long nowMs();
    }

    public interface Host {
        boolean isLocalSubsystemBusy();

        boolean checkOffThreadBusy();

        void requestIdleStop();
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long nowMs() {
            try {
                return SystemClock.elapsedRealtime();
            } catch (Throwable ignored) {
                return System.nanoTime() / 1_000_000L;
            }
        }
    };

    private static volatile CoreIdleController shared;

    private final Clock clock;

    private boolean serviceActive;
    private long idleTimeoutMs;
    private boolean uiForeground;
    private boolean nativeAgentActive;
    private boolean jsAgentActive;
    private int activeGatewayRequests;
    private long lastActivityMs;
    private long minStopAfterMs;
    private long activityEpoch;
    private boolean probeInFlight;
    private Host host;
    private Handler mainHandler;
    private Runnable checkRunnable;
    private boolean tickScheduled;

    public CoreIdleController() {
        this(SYSTEM_CLOCK);
    }

    public CoreIdleController(Clock clock) {
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
    }

    public static CoreIdleController getShared() {
        CoreIdleController local = shared;
        if (local == null) {
            synchronized (CoreIdleController.class) {
                local = shared;
                if (local == null) {
                    local = new CoreIdleController();
                    shared = local;
                }
            }
        }
        return local;
    }

    public void attachService(Host host, long rawIdleTimeoutMs) {
        synchronized (this) {
            long now = clock.nowMs();
            this.host = host;
            this.serviceActive = true;
            this.idleTimeoutMs = CoreIdlePolicy.normalizeIdleTimeoutMs(rawIdleTimeoutMs);
            this.lastActivityMs = now;
            this.minStopAfterMs = Math.max(this.minStopAfterMs, now + CoreIdlePolicy.MIN_IDLE_TIMEOUT_MS);
            this.activityEpoch++;
            this.probeInFlight = false;
            scheduleLocked();
        }
    }

    public void detachService(Host host) {
        synchronized (this) {
            if (this.host != host) {
                return;
            }
            this.serviceActive = false;
            this.host = null;
            this.probeInFlight = false;
            cancelScheduleLocked();
        }
    }

    public void onTimeoutSettingChanged(long rawTimeoutMs) {
        synchronized (this) {
            this.idleTimeoutMs = CoreIdlePolicy.normalizeIdleTimeoutMs(rawTimeoutMs);
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public void setUiForeground(boolean foreground) {
        synchronized (this) {
            this.uiForeground = foreground;
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public synchronized boolean isUiForeground() {
        return uiForeground;
    }

    public void setNativeAgentActive(boolean active) {
        synchronized (this) {
            this.nativeAgentActive = active;
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public void setJsAgentActive(boolean active) {
        synchronized (this) {
            this.jsAgentActive = active;
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public void onGatewayRequestStart() {
        synchronized (this) {
            this.activeGatewayRequests++;
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public void onGatewayRequestEnd() {
        synchronized (this) {
            if (this.activeGatewayRequests > 0) {
                this.activeGatewayRequests--;
            }
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public void noteActivity(String reason) {
        synchronized (this) {
            this.lastActivityMs = clock.nowMs();
            this.activityEpoch++;
            if (serviceActive && idleTimeoutMs > 0L && !isInMemoryBusyLocked()) {
                scheduleLocked();
            }
        }
    }

    public void noteDaemonWakeup() {
        synchronized (this) {
            long now = clock.nowMs();
            this.minStopAfterMs = Math.max(this.minStopAfterMs, now + CoreIdlePolicy.DAEMON_WAKEUP_GRACE_MS);
            this.lastActivityMs = now;
            this.activityEpoch++;
            scheduleLocked();
        }
    }

    public synchronized long computeNextCheckDelayMs() {
        if (!serviceActive || idleTimeoutMs <= 0L || probeInFlight) {
            return -1L;
        }
        return CoreIdlePolicy.computeRemainingIdleMs(
                idleTimeoutMs, isInMemoryBusyLocked(), clock.nowMs(), lastActivityMs, minStopAfterMs);
    }

    /** Pure-JVM testable synchronous evaluation pass. */
    public boolean evaluateTickSyncForTest() {
        return evaluateTick(false);
    }

    private boolean evaluateTick(boolean asyncProbe) {
        final Host targetHost;
        final long snapshotEpoch;
        synchronized (this) {
            tickScheduled = false;
            if (!serviceActive || idleTimeoutMs <= 0L || host == null || probeInFlight) {
                return false;
            }
            long remaining = CoreIdlePolicy.computeRemainingIdleMs(
                    idleTimeoutMs, isInMemoryBusyLocked(), clock.nowMs(), lastActivityMs, minStopAfterMs);
            if (remaining != 0L) {
                scheduleLocked();
                return false;
            }
            targetHost = host;
            snapshotEpoch = activityEpoch;
            if (targetHost.isLocalSubsystemBusy()) {
                scheduleRetryAfterBusyLocked();
                return false;
            }
            probeInFlight = true;
        }

        if (!asyncProbe) {
            boolean offThreadBusy = true;
            try {
                offThreadBusy = targetHost.checkOffThreadBusy();
            } catch (Throwable ignored) {
                offThreadBusy = true;
            }
            return finishOffThreadEvaluation(targetHost, snapshotEpoch, offThreadBusy);
        }

        idleProbeExecutor.execute(new Runnable() {
            @Override
            public void run() {
                boolean offThreadBusy = true;
                try {
                    offThreadBusy = targetHost.checkOffThreadBusy();
                } catch (Throwable ignored) {
                    offThreadBusy = true;
                }
                finishOffThreadEvaluation(targetHost, snapshotEpoch, offThreadBusy);
            }
        });
        return false;
    }

    private static final java.util.concurrent.ExecutorService idleProbeExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "CoreIdleCheck");
                t.setDaemon(true);
                return t;
            });

    private boolean finishOffThreadEvaluation(Host targetHost, long snapshotEpoch, boolean offThreadBusy) {
        boolean shouldStop = false;
        synchronized (this) {
            probeInFlight = false;
            if (!serviceActive || idleTimeoutMs <= 0L || host != targetHost) {
                return false;
            }
            if (offThreadBusy) {
                lastActivityMs = clock.nowMs();
                activityEpoch++;
                scheduleLocked();
                return false;
            }
            if (activityEpoch != snapshotEpoch || isInMemoryBusyLocked()) {
                scheduleLocked();
                return false;
            }
            if (targetHost.isLocalSubsystemBusy()) {
                scheduleRetryAfterBusyLocked();
                return false;
            }
            long remaining = CoreIdlePolicy.computeRemainingIdleMs(
                    idleTimeoutMs, false, clock.nowMs(), lastActivityMs, minStopAfterMs);
            if (remaining != 0L) {
                scheduleLocked();
                return false;
            }
            shouldStop = true;
        }
        if (shouldStop) {
            Log.i(TAG, "complete idle confirmed; requesting service stop");
            targetHost.requestIdleStop();
        }
        return shouldStop;
    }

    private boolean isInMemoryBusyLocked() {
        return uiForeground || nativeAgentActive || jsAgentActive || activeGatewayRequests > 0;
    }

    private void scheduleRetryAfterBusyLocked() {
        if (!serviceActive || idleTimeoutMs <= 0L || isInMemoryBusyLocked()) {
            return;
        }
        postDelayLocked(Math.max(MIN_TICK_DELAY_MS, Math.min(idleTimeoutMs, MAX_TICK_DELAY_MS)));
    }

    private void scheduleLocked() {
        long remaining = computeNextCheckDelayMs();
        if (remaining < 0L) {
            cancelScheduleLocked();
            return;
        }
        long delay = remaining == 0L
                ? MIN_TICK_DELAY_MS
                : Math.max(MIN_TICK_DELAY_MS, Math.min(remaining, MAX_TICK_DELAY_MS));
        postDelayLocked(delay);
    }

    private void postDelayLocked(long delayMs) {
        Handler handler = ensureMainHandler();
        if (handler == null) {
            return;
        }
        if (checkRunnable == null) {
            checkRunnable = new Runnable() {
                @Override
                public void run() {
                    evaluateTick(true);
                }
            };
        }
        try {
            if (tickScheduled) {
                handler.removeCallbacks(checkRunnable);
            }
            handler.postDelayed(checkRunnable, delayMs);
            tickScheduled = true;
        } catch (Throwable ignored) {
            tickScheduled = false;
        }
    }

    private void cancelScheduleLocked() {
        if (!tickScheduled) {
            return;
        }
        tickScheduled = false;
        try {
            if (mainHandler != null && checkRunnable != null) {
                mainHandler.removeCallbacks(checkRunnable);
            }
        } catch (Throwable ignored) {
        }
    }

    private Handler ensureMainHandler() {
        if (mainHandler != null) {
            return mainHandler;
        }
        try {
            Looper looper = Looper.getMainLooper();
            if (looper == null) {
                return null;
            }
            mainHandler = new Handler(looper);
            return mainHandler;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
