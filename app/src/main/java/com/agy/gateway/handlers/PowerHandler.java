package com.agy.gateway.handlers;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages tagged Android Partial WakeLocks for long-running autonomous tasks.
 */
public final class PowerHandler {

    private static final String TAG = "PowerHandler";
    public static final long DEFAULT_TIMEOUT_MS = 10L * 60L * 1000L;
    public static final long MAX_TIMEOUT_MS = 60L * 60L * 1000L;
    private final Context context;
    private final PowerManager powerManager;
    private final Object lockGuard = new Object();
    private final ConcurrentHashMap<String, PowerManager.WakeLock> locks = new ConcurrentHashMap<>();

    public PowerHandler(Context context) {
        this.context = context.getApplicationContext();
        this.powerManager = (PowerManager) this.context.getSystemService(Context.POWER_SERVICE);
    }

    public static long normalizeTimeoutMs(long requestedMs) {
        return requestedMs <= 0L ? DEFAULT_TIMEOUT_MS : Math.min(requestedMs, MAX_TIMEOUT_MS);
    }

    public JSONObject handle(JSONObject payload) {
        JSONObject resp = new JSONObject();
        try {
            String action = payload.optString("action", "acquire");
            String tag = payload.optString("tag", "agy_task");
            long boundedTimeoutMs = normalizeTimeoutMs(payload.optLong("timeout_ms", 0));

            if (powerManager == null) {
                resp.put("ok", false);
                resp.put("error", "PowerManager unavailable");
                return resp;
            }

            synchronized (lockGuard) {
                cleanupUnheldLocked();

                if ("release".equalsIgnoreCase(action)) {
                    PowerManager.WakeLock lock = locks.remove(tag);
                    if (lock != null && lock.isHeld()) {
                        lock.release();
                        Log.d(TAG, "Released wakelock: " + tag);
                    }
                    resp.put("ok", true);
                    resp.put("held", false);
                    return resp;
                }

                if ("status".equalsIgnoreCase(action)) {
                    PowerManager.WakeLock lock = locks.get(tag);
                    boolean held = lock != null && lock.isHeld();
                    if (lock != null && !held) {
                        locks.remove(tag, lock);
                    }
                    resp.put("ok", true);
                    resp.put("held", held);
                    resp.put("tag", tag);
                    return resp;
                }

                PowerManager.WakeLock lock = locks.get(tag);
                if (lock == null || !lock.isHeld()) {
                    lock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "com.agy:wakelock:" + tag);
                    lock.setReferenceCounted(false);
                    locks.put(tag, lock);
                }

                lock.acquire(boundedTimeoutMs);
                Log.d(TAG, "Acquired wakelock: " + tag + " timeout=" + boundedTimeoutMs + "ms");

                boolean isHeld = lock.isHeld();
                if (!isHeld) {
                    locks.remove(tag, lock);
                }

                resp.put("ok", true);
                resp.put("held", isHeld);
                resp.put("tag", tag);
            }
        } catch (Exception e) {
            Log.w(TAG, "wakelock error: " + e.getMessage());
            try {
                resp.put("ok", false);
                resp.put("error", e.getMessage());
            } catch (Exception ignored) {}
        }
        return resp;
    }

    private void cleanupUnheldLocked() {
        for (java.util.Iterator<java.util.Map.Entry<String, PowerManager.WakeLock>> it = locks.entrySet().iterator(); it.hasNext(); ) {
            java.util.Map.Entry<String, PowerManager.WakeLock> entry = it.next();
            PowerManager.WakeLock lock = entry.getValue();
            if (lock == null || !lock.isHeld()) {
                it.remove();
            }
        }
    }

    public boolean hasActiveLocks() {
        synchronized (lockGuard) {
            cleanupUnheldLocked();
            return !locks.isEmpty();
        }
    }

    public void releaseAll() {
        synchronized (lockGuard) {
            for (String tag : locks.keySet()) {
                PowerManager.WakeLock lock = locks.remove(tag);
                if (lock != null && lock.isHeld()) {
                    try {
                        lock.release();
                    } catch (Exception ignored) {}
                }
            }
            locks.clear();
        }
    }
}
