package com.agy.oauth;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import com.agy.util.HostActivityResolver;

import java.io.File;
import java.util.List;

/**
 * Schedules background {@link AlarmManager} wakeups for exhausted accounts in
 * {@link AccountVaultStore} and posts a single notification when quota refreshes.
 */
public final class QuotaResetNotifier {

    private static final String TAG = "QuotaResetNotifier";
    public static final String ACTION_QUOTA_RESET_CHECK = "com.agy.action.QUOTA_RESET_CHECK";
    public static final String CHANNEL_QUOTA_RESET = "agy_quota_reset_v1";
    private static final String PREFS = "agy_quota_reset_prefs";
    private static final String KEY_ENABLED = "quota_reset_notify_enabled";
    private static final int ALARM_REQUEST_CODE = 45162;
    private static final int NOTIF_BASE_ID = 21500;

    private QuotaResetNotifier() {
    }

    public static boolean isEnabled(Context context) {
        if (context == null) {
            return true;
        }
        if (com.agy.core.CorePrefsStore.hasKey(
                context, com.agy.core.CorePrefsStore.KEY_QUOTA_RESET_NOTIFY_ENABLED)) {
            return com.agy.core.CorePrefsStore.getBoolean(
                    context, com.agy.core.CorePrefsStore.KEY_QUOTA_RESET_NOTIFY_ENABLED, true);
        }
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true);
    }

    public static boolean setEnabled(Context context, boolean enabled) {
        if (context == null) {
            return enabled;
        }
        Context appCtx = context.getApplicationContext();
        com.agy.core.CorePrefsStore.putBoolean(
                appCtx, com.agy.core.CorePrefsStore.KEY_QUOTA_RESET_NOTIFY_ENABLED, enabled);
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .apply();
        scheduleNext(appCtx);
        return enabled;
    }

    public static void scheduleNext(Context context) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        if (!isEnabled(appCtx)) {
            cancelAlarm(appCtx);
            return;
        }
        File vaultFile = AccountVaultStore.vaultFile(appCtx);
        long nextAt = AccountVaultStore.findNextQuotaResetAtMs(vaultFile, System.currentTimeMillis());
        if (nextAt <= 0L) {
            cancelAlarm(appCtx);
            return;
        }
        long targetAt = Math.max(System.currentTimeMillis() + 1000L, nextAt);
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = buildPendingIntent(appCtx, PendingIntent.FLAG_UPDATE_CURRENT);
            if (am == null || pi == null) {
                return;
            }
            boolean useExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || canScheduleExact(am);
            if (useExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAt, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAt, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "scheduleNext failed: " + t.getMessage());
        }
    }

    public static void checkAndNotify(Context context) {
        if (context == null) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        File vaultFile = AccountVaultStore.vaultFile(appCtx);
        List<AccountVaultStore.ResetDue> dueList =
                AccountVaultStore.collectDueQuotaResets(vaultFile, System.currentTimeMillis());
        if (!dueList.isEmpty() && isEnabled(appCtx)) {
            NotificationManager mgr =
                    (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null) {
                ensureChannel(mgr);
                for (AccountVaultStore.ResetDue due : dueList) {
                    postNotification(appCtx, mgr, due);
                }
            }
        }
        scheduleNext(appCtx);
    }

    private static void cancelAlarm(Context appCtx) {
        try {
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = buildPendingIntent(appCtx, PendingIntent.FLAG_NO_CREATE);
            if (am != null && pi != null) {
                am.cancel(pi);
                pi.cancel();
            }
        } catch (Throwable ignored) {
        }
    }

    private static PendingIntent buildPendingIntent(Context appCtx, int flags) {
        Intent intent = new Intent(appCtx, QuotaResetAlarmReceiver.class);
        intent.setAction(ACTION_QUOTA_RESET_CHECK);
        int piFlags = flags;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(appCtx, ALARM_REQUEST_CODE, intent, piFlags);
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

    private static void ensureChannel(NotificationManager mgr) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_QUOTA_RESET, "Quota reset alerts", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("Notifications when a quota-limited account refreshes");
        mgr.createNotificationChannel(ch);
    }

    private static void postNotification(Context appCtx, NotificationManager mgr, AccountVaultStore.ResetDue due) {
        try {
            String display = !due.email.isEmpty() ? due.email : (!due.name.isEmpty() ? due.name : due.accountId);
            String title = "Quota reset: " + display;
            String label = !due.label.isEmpty() ? due.label : "Quota";
            String body = "Quota (" + label + ") has refreshed — tap to open";

            int icon = appCtx.getResources().getIdentifier("ic_notification", "drawable", appCtx.getPackageName());
            if (icon == 0) {
                icon = android.R.drawable.stat_notify_more;
            }
            Intent openIntent = HostActivityResolver.createOpenIntent(appCtx);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            int id = NOTIF_BASE_ID + Math.abs(due.accountId.hashCode() % 400);
            PendingIntent pi = PendingIntent.getActivity(appCtx, id, openIntent, piFlags);

            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(appCtx, CHANNEL_QUOTA_RESET)
                    : new Notification.Builder(appCtx);
            builder.setSmallIcon(icon)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(pi);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                builder.setStyle(new Notification.BigTextStyle().bigText(body));
            }
            String tag = "agy_quota_reset_" + sanitizeTag(due.accountId);
            mgr.notify(tag, id, builder.build());
        } catch (Throwable t) {
            Log.w(TAG, "postNotification failed: " + t.getMessage());
        }
    }

    private static String sanitizeTag(String raw) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 40; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() > 0 ? sb.toString() : "account";
    }
}
