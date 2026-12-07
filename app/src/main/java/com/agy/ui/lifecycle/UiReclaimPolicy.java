package com.agy.ui.lifecycle;

import android.content.Context;

import com.agy.core.CorePrefsStore;

/**
 * Pure-JVM testable background UI process reclaim policy.
 * After the UI remains hidden in the background for {@link #DEFAULT_RECLAIM_TIMEOUT_MS},
 * {@code MainActivity} finishes and allows the {@code com.agy} UI process to exit while
 * {@code :core} continues running headlessly.
 */
public final class UiReclaimPolicy {

    public static final long BG_TRIM_DELAY_MS = 5_000L;
    public static final long DEFAULT_RECLAIM_TIMEOUT_MS = 180_000L;
    public static final long MIN_RECLAIM_TIMEOUT_MS = 30_000L;
    public static final long MAX_RECLAIM_TIMEOUT_MS = 3_600_000L;
    public static final long RECLAIM_CONFIRM_DELAY_MS = 500L;
    public static final int MIN_CACHED_IMPORTANCE = 400;

    private UiReclaimPolicy() {
    }

    public static long normalizeTimeoutMs(long rawMs) {
        if (rawMs <= 0L) {
            return 0L;
        }
        return Math.max(MIN_RECLAIM_TIMEOUT_MS, Math.min(rawMs, MAX_RECLAIM_TIMEOUT_MS));
    }

    public static long getTimeoutMs(Context context) {
        if (context == null) {
            return DEFAULT_RECLAIM_TIMEOUT_MS;
        }
        long raw = CorePrefsStore.getLong(
                context, CorePrefsStore.KEY_UI_RECLAIM_TIMEOUT_MS, DEFAULT_RECLAIM_TIMEOUT_MS);
        return normalizeTimeoutMs(raw);
    }

    public static long setTimeoutMs(Context context, long rawMs) {
        long normalized = normalizeTimeoutMs(rawMs);
        if (context != null) {
            CorePrefsStore.putLong(context, CorePrefsStore.KEY_UI_RECLAIM_TIMEOUT_MS, normalized);
        }
        return normalized;
    }

    public static boolean isProcessCachedForReclaim(int importance) {
        return importance >= MIN_CACHED_IMPORTANCE;
    }

    public static boolean shouldReclaimUi(boolean activityResumed, boolean destroying,
                                         boolean keepWebViewAlive, boolean changingConfigs,
                                         long timeoutMs) {
        return !activityResumed
                && !destroying
                && !keepWebViewAlive
                && !changingConfigs
                && timeoutMs > 0L;
    }

    public static boolean shouldReclaimUi(boolean activityResumed, boolean activityStarted,
                                         boolean destroying, boolean keepWebViewAlive,
                                         boolean changingConfigs, long timeoutMs,
                                         boolean processCached) {
        return !activityStarted
                && processCached
                && shouldReclaimUi(activityResumed, destroying, keepWebViewAlive, changingConfigs, timeoutMs);
    }
}
