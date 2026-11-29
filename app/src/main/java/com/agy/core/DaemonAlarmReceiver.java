package com.agy.core;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import com.agy.util.AtomicFileWriter;

import java.io.File;

/**
 * Wakes the core foreground service from Android Doze idle windows when scheduled
 * {@code agy-daemon} tasks approach their next due timestamp, and tracks opt-in
 * boot autostart preferences.
 */
public final class DaemonAlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "DaemonAlarmReceiver";
    public static final String ACTION_DAEMON_WAKEUP = "com.agy.action.DAEMON_WAKEUP";
    private static final int ALARM_REQUEST_CODE = 45161;
    private static final long WAKE_LOCK_TIMEOUT_MS = 15_000L;
    private static final String PREFS_NAME = "agy_daemon_autonomy";
    private static final String KEY_BOOT_AUTOSTART = "boot_autostart_enabled";
    private static final String KEY_LAST_SCHEDULED_AT = "last_scheduled_at_ms";

    @Override
    @SuppressLint("WakelockTimeout")
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_DAEMON_WAKEUP.equals(intent.getAction())) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        PowerManager.WakeLock wakeLock = null;
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "agy:daemon_wakeup");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock acquire skipped: " + t.getMessage());
        }

        try {
            recordWakeupTrigger(appCtx.getFilesDir(), System.currentTimeMillis());
            CoreServiceLauncher.start(appCtx);
            Log.i(TAG, "Triggered Doze daemon wakeup");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to start CoreServerService from Doze alarm: " + t.getMessage());
        } finally {
            if (wakeLock != null) {
                try {
                    if (wakeLock.isHeld()) {
                        wakeLock.release();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Records last wakeup timestamp under {@code .gemini/antigravity-app/daemon/wakeup.trigger}. */
    static void recordWakeupTrigger(File filesDir, long nowMs) {
        if (filesDir == null) {
            return;
        }
        try {
            File daemonDir = new File(filesDir, ".gemini/antigravity-app/daemon");
            if (!daemonDir.exists() && !daemonDir.mkdirs()) {
                return;
            }
            AtomicFileWriter.writeText(new File(daemonDir, "wakeup.trigger"), nowMs + "\n");
        } catch (Throwable ignored) {
        }
    }

    /**
     * Schedules a single Doze-capable wakeup alarm for {@code triggerAtMs} (epoch ms),
     * or cancels any pending alarm if {@code triggerAtMs <= 0}.
     */
    public static boolean scheduleWakeup(Context context, long triggerAtMs) {
        if (context == null) {
            return false;
        }
        Context appCtx = context.getApplicationContext();
        if (triggerAtMs <= 0L) {
            cancelWakeup(appCtx);
            return true;
        }
        long minTrigger = System.currentTimeMillis() + 500L;
        long targetAt = Math.max(minTrigger, triggerAtMs);
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) {
                return false;
            }
            PendingIntent pi = buildWakeupPendingIntent(appCtx, PendingIntent.FLAG_UPDATE_CURRENT);
            if (pi == null) {
                return false;
            }
            boolean useExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || canScheduleExact(am);
            if (useExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAt, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAt, pi);
            }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_SCHEDULED_AT, targetAt)
                    .apply();
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "scheduleWakeup failed: " + t.getMessage());
            return false;
        }
    }

    /** Cancels any pending Doze wakeup alarm. */
    public static void cancelWakeup(Context context) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = buildWakeupPendingIntent(appCtx, PendingIntent.FLAG_NO_CREATE);
            if (am != null && pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_SCHEDULED_AT, 0L)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    public static boolean isBootAutostartEnabled(Context context) {
        if (context == null) {
            return false;
        }
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getBoolean(KEY_BOOT_AUTOSTART, false);
    }

    public static void setBootAutostartEnabled(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_BOOT_AUTOSTART, enabled)
                .apply();
    }

    private static PendingIntent buildWakeupPendingIntent(Context appCtx, int flags) {
        Intent intent = new Intent(appCtx, DaemonAlarmReceiver.class);
        intent.setAction(ACTION_DAEMON_WAKEUP);
        int immutableFlags = flags | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(appCtx, ALARM_REQUEST_CODE, intent, immutableFlags);
    }

    private static boolean canScheduleExact(AlarmManager am) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                return am.canScheduleExactAlarms();
            } catch (Throwable ignored) {
                return false;
            }
        }
        return true;
    }
}
