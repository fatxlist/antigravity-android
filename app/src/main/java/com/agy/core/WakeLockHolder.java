package com.agy.core;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Partial wake lock driven by reference counts and time-bounded leases instead of
 * being held for the core's whole lifetime.
 *
 * <p>The lock is only physically held while the service is active AND at least one
 * reference (gateway RPC in flight, native agent working, UI foreground) or lease
 * (boot grace, pause grace, JS-requested turn) is outstanding. Every physical
 * acquire is bounded by an OS timeout and refreshed by a main-thread tick, so a
 * leak degrades to a bounded drain rather than a 24/7 CPU lock.
 *
 * <p>The state machine avoids Android calls outside the physical acquire/release
 * pair so it can be unit tested on a plain JVM.
 */
public final class WakeLockHolder {

    private static final String TAG = "WakeLockHolder";
    private static final String LOCK_TAG = "agy::core";
    private static final String WIFI_LOCK_TAG = "agy::core-wifi";
    private static final int WIFI_MODE_FULL_LOW_LATENCY = 4;

    public static final long BOOT_LEASE_MS = 90_000L;
    public static final long POST_BOOT_GRACE_MS = 10_000L;
    public static final long ACTIVITY_LEASE_MS = 60_000L;
    public static final long RPC_LEASE_MS = 45_000L;
    public static final long PAUSE_GRACE_LEASE_MS = 15_000L;
    public static final long MAX_LEASE_MS = 300_000L;
    public static final long MAX_TAG_HOLD_MS = 600_000L;
    public static final long MIN_LEASE_MS = 1_000L;
    static final long TAG_REFRESH_INTERVAL_MS = MAX_TAG_HOLD_MS - 15_000L;
    static final long REFRESH_SLACK_MS = 5_000L;
    static final int MAX_REFS = 64;

    /** Injectable monotonic clock so the lease state machine is testable off-device. */
    public interface Clock {
        long nowMs();
    }

    private static final Clock SYSTEM_CLOCK = new Clock() {
        @Override
        public long nowMs() {
            return System.nanoTime() / 1_000_000L;
        }
    };

    private static final Object WAKEUP_BRIDGE_LOCK = new Object();
    private static PowerManager.WakeLock wakeupBridgeLock;

    private static volatile WakeLockHolder shared;

    private final Clock clock;
    private final Map<String, Integer> refCounts = new HashMap<>();
    private final Map<String, Long> tagHoldUntil = new LinkedHashMap<>();

    private boolean serviceActive;
    private boolean bootLeaseActive;
    private long leaseUntilMs;
    private long lastThrottledRenewMs;
    private boolean hardwareHeld;
    private long hardwareHeldUntilMs;
    private boolean refreshScheduled;
    private long nextRefreshAtMs;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean wifiHeld;
    private Context serviceContext;
    private Handler refreshHandler;
    private Runnable refreshRunnable;

    public WakeLockHolder() {
        this(SYSTEM_CLOCK);
    }

    public WakeLockHolder(Clock clock) {
        this.clock = clock != null ? clock : SYSTEM_CLOCK;
    }

    public static WakeLockHolder getShared() {
        WakeLockHolder local = shared;
        if (local == null) {
            synchronized (WakeLockHolder.class) {
                local = shared;
                if (local == null) {
                    local = new WakeLockHolder();
                    shared = local;
                }
            }
        }
        return local;
    }

    public void setServiceActive(Context context, boolean active) {
        synchronized (this) {
            if (active) {
                bindContextLocked(context);
                serviceActive = true;
                if (leaseUntilMs <= now() && refCounts.isEmpty() && tagHoldUntil.isEmpty()) {
                    leaseUntilMs = now() + BOOT_LEASE_MS;
                    bootLeaseActive = true;
                }
            } else {
                serviceActive = false;
            }
            syncHardwareWakeLockLocked();
        }
    }

    public void endBootLease(Context context) {
        synchronized (this) {
            bindContextLocked(context);
            if (bootLeaseActive) {
                leaseUntilMs = Math.min(leaseUntilMs, now() + POST_BOOT_GRACE_MS);
                bootLeaseActive = false;
            }
            syncHardwareWakeLockLocked();
        }
    }

    public void setTagHeld(Context context, String tag, boolean held) {
        if (tag == null) {
            return;
        }
        synchronized (this) {
            bindContextLocked(context);
            if (held) {
                tagHoldUntil.put(tag, now() + MAX_TAG_HOLD_MS);
                bootLeaseActive = false;
            } else {
                tagHoldUntil.remove(tag);
            }
            syncHardwareWakeLockLocked();
        }
    }

    public void acquireRef(Context context, String name) {
        if (name == null) {
            return;
        }
        synchronized (this) {
            bindContextLocked(context);
            Integer held = refCounts.get(name);
            if (held == null) {
                if (refCounts.size() >= MAX_REFS) {
                    return;
                }
                refCounts.put(name, 1);
            } else {
                refCounts.put(name, held + 1);
            }
            bootLeaseActive = false;
            syncHardwareWakeLockLocked();
        }
    }

    public void releaseRef(String name) {
        if (name == null) {
            return;
        }
        synchronized (this) {
            Integer held = refCounts.get(name);
            if (held == null) {
                return;
            }
            if (held <= 1) {
                refCounts.remove(name);
            } else {
                refCounts.put(name, held - 1);
            }
            syncHardwareWakeLockLocked();
        }
    }

    public int getRefCount(String name) {
        synchronized (this) {
            Integer held = name == null ? null : refCounts.get(name);
            return held == null ? 0 : held;
        }
    }

    public void renewLease(Context context, long durationMs) {
        synchronized (this) {
            bindContextLocked(context);
            bootLeaseActive = false;
            renewLeaseLocked(durationMs);
            syncHardwareWakeLockLocked();
        }
    }

    public void renewLeaseThrottled(Context context, long durationMs, long throttleMs) {
        synchronized (this) {
            long now = now();
            if (lastThrottledRenewMs > 0 && now - lastThrottledRenewMs < Math.max(0L, throttleMs)) {
                return;
            }
            lastThrottledRenewMs = now;
            bindContextLocked(context);
            bootLeaseActive = false;
            renewLeaseLocked(durationMs);
            syncHardwareWakeLockLocked();
        }
    }

    public void acquire(Context context) {
        setServiceActive(context, true);
    }

    public void release() {
        synchronized (this) {
            refCounts.clear();
            tagHoldUntil.clear();
            leaseUntilMs = 0L;
            bootLeaseActive = false;
            lastThrottledRenewMs = 0L;
            serviceActive = false;
            syncHardwareWakeLockLocked();
        }
    }

    public boolean isHeld() {
        synchronized (this) {
            return hardwareHeld;
        }
    }

    public long getLeaseUntilMs() {
        synchronized (this) {
            return leaseUntilMs;
        }
    }

    public boolean shouldHold() {
        synchronized (this) {
            return shouldHoldLocked();
        }
    }

    public static boolean shouldHold(boolean serviceActive, boolean hasRefs, long tagHoldUntilMs,
                                     long leaseUntilMs, long nowMs) {
        if (!serviceActive) {
            return false;
        }
        return hasRefs || tagHoldUntilMs > nowMs || leaseUntilMs > nowMs;
    }

    public static long clampLeaseMs(long durationMs) {
        return Math.max(MIN_LEASE_MS, Math.min(durationMs, MAX_LEASE_MS));
    }

    private boolean shouldHoldLocked() {
        long tagMax = 0L;
        for (Long until : tagHoldUntil.values()) {
            if (until != null && until > tagMax) {
                tagMax = until;
            }
        }
        return shouldHold(serviceActive, !refCounts.isEmpty(), tagMax, leaseUntilMs, now());
    }

    private void bindContextLocked(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        serviceContext = app != null ? app : context;
    }

    private void renewLeaseLocked(long durationMs) {
        long until = now() + clampLeaseMs(durationMs);
        if (until > leaseUntilMs) {
            leaseUntilMs = until;
        }
    }

    private void syncHardwareWakeLockLocked() {
        if (shouldHoldLocked()) {
            if (wakeLock == null || !hardwareHeld) {
                hardwareAcquire(serviceContext);
            } else if (hardwareHeldUntilMs - now() < REFRESH_SLACK_MS) {
                hardwareRefresh();
            }
            scheduleRefreshLocked();
        } else {
            hardwareRelease();
            cancelRefreshLocked();
        }
    }

    private void hardwareAcquire(Context context) {
        if (context == null) {
            return;
        }
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (pm == null) {
                    return;
                }
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG);
                wakeLock.setReferenceCounted(false);
            }
            long timeout = MAX_TAG_HOLD_MS;
            wakeLock.acquire(timeout);
            hardwareHeld = true;
            hardwareHeldUntilMs = now() + timeout;
            acquireWifiLock(context);
            Log.i(TAG, "partial wakelock acquired, timeoutMs=" + timeout);
        } catch (Exception e) {
            Log.w(TAG, "wakelock acquire failed", e);
        }
    }

    @SuppressWarnings("deprecation")
    private void acquireWifiLock(Context context) {
        if (context == null || wifiHeld) {
            return;
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) context.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm == null) {
                    return;
                }
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WIFI_MODE_FULL_LOW_LATENCY
                        : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, WIFI_LOCK_TAG);
                wifiLock.setReferenceCounted(false);
            }
            wifiLock.acquire();
            wifiHeld = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "wifilock acquire failed", e);
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiHeld && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "wifilock release failed", e);
        }
        wifiHeld = false;
    }

    private void hardwareRefresh() {
        try {
            if (wakeLock != null && hardwareHeld && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
            // The re-acquire below sets the authoritative state.
        }
        hardwareHeld = false;
        hardwareHeldUntilMs = 0L;
        hardwareAcquire(serviceContext);
    }

    private void hardwareRelease() {
        try {
            if (wakeLock != null && hardwareHeld && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception e) {
            Log.w(TAG, "wakelock release failed", e);
        }
        hardwareHeld = false;
        hardwareHeldUntilMs = 0L;
        releaseWifiLock();
    }

    private long nextDeadlineLocked() {
        long now = now();
        long deadline = leaseUntilMs > now ? leaseUntilMs : Long.MAX_VALUE;
        for (Long until : tagHoldUntil.values()) {
            if (until != null && until > now && until < deadline) {
                deadline = until;
            }
        }
        long hardwareRenewAt = hardwareHeld ? hardwareHeldUntilMs - REFRESH_SLACK_MS : Long.MAX_VALUE;
        if (hardwareRenewAt > now && hardwareRenewAt < deadline) {
            deadline = hardwareRenewAt;
        }
        return deadline;
    }

    private void scheduleRefreshLocked() {
        long deadline = nextDeadlineLocked();
        if (deadline == Long.MAX_VALUE) {
            cancelRefreshLocked();
            return;
        }
        long delay = Math.max(MIN_LEASE_MS, Math.min(ACTIVITY_LEASE_MS, deadline - now() + 250L));
        long fireAt = now() + delay;
        if (refreshScheduled && nextRefreshAtMs <= fireAt) {
            return;
        }
        Handler handler = refreshHandler;
        if (handler == null) {
            try {
                Looper looper = Looper.getMainLooper();
                if (looper == null) {
                    return;
                }
                handler = new Handler(looper);
                refreshHandler = handler;
            } catch (Throwable t) {
                return;
            }
        }
        if (refreshRunnable == null) {
            refreshRunnable = new Runnable() {
                @Override
                public void run() {
                    synchronized (WakeLockHolder.this) {
                        refreshScheduled = false;
                        nextRefreshAtMs = 0L;
                        syncHardwareWakeLockLocked();
                    }
                }
            };
        }
        try {
            if (refreshScheduled && refreshRunnable != null) {
                handler.removeCallbacks(refreshRunnable);
            }
            handler.postDelayed(refreshRunnable, delay);
            refreshScheduled = true;
            nextRefreshAtMs = fireAt;
        } catch (Throwable t) {
            refreshScheduled = false;
            nextRefreshAtMs = 0L;
        }
    }

    private void cancelRefreshLocked() {
        if (!refreshScheduled) {
            return;
        }
        refreshScheduled = false;
        nextRefreshAtMs = 0L;
        try {
            if (refreshHandler != null && refreshRunnable != null) {
                refreshHandler.removeCallbacks(refreshRunnable);
            }
        } catch (Throwable ignored) {
            // Nothing to cancel.
        }
    }

    public static void acquireWakeupBridge(Context context, long timeoutMs) {
        if (context == null) {
            return;
        }
        long bounded = Math.max(MIN_LEASE_MS, Math.min(timeoutMs, 60_000L));
        synchronized (WAKEUP_BRIDGE_LOCK) {
            try {
                if (wakeupBridgeLock == null) {
                    PowerManager pm = (PowerManager) context.getApplicationContext()
                            .getSystemService(Context.POWER_SERVICE);
                    if (pm == null) {
                        return;
                    }
                    wakeupBridgeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agy:daemon_wakeup");
                    wakeupBridgeLock.setReferenceCounted(false);
                }
                wakeupBridgeLock.acquire(bounded);
            } catch (Throwable t) {
                Log.w(TAG, "acquireWakeupBridge skipped: " + t.getMessage());
            }
        }
    }

    public static void releaseWakeupBridge() {
        synchronized (WAKEUP_BRIDGE_LOCK) {
            if (wakeupBridgeLock != null) {
                try {
                    if (wakeupBridgeLock.isHeld()) {
                        wakeupBridgeLock.release();
                    }
                } catch (Throwable ignored) {
                }
                wakeupBridgeLock = null;
            }
        }
    }

    private long now() {
        return clock.nowMs();
    }
}
