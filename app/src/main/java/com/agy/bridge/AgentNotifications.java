package com.agy.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.agy.ui.MainActivity;
import com.agy.util.HostActivityResolver;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Native agent lifecycle notification manager backed by {@link AgentTaskTracker}
 * and {@link AgentCompletionQueue}. Delivers background completion alerts with
 * conversation deep-links even while the WebView renderer is suspended.
 */
public final class AgentNotifications {

    private static final String TAG = "AgentNotifications";
    private static final String PREFS = "agy_agent_completions";
    private static final String KEY_PENDING = "pending_entries";
    private static final String KEY_LAST_ALERT_MS = "last_alert_ms";
    private static final String CHANNEL_WORKING = "agy_agent_working_v1";
    private static final String CHANNEL_FINISHED = "agy_agent_finished_v1";
    private static final String CHANNEL_IN_CHAT = "agy_agent_in_chat_v1";
    private static final int RUNNING_ID = 21001;
    private static final int FINISHED_ID = 21002;
    private static final int MAX_TITLES = 64;

    private static final AgentTaskTracker TRACKER = new AgentTaskTracker(5000L);
    private static final Map<String, String> TITLES = new LinkedHashMap<>();
    private static volatile String visibleConversationId = "";
    private static volatile boolean appInForeground = false;
    private static AgentCompletionQueue sharedQueue;
    private static Handler sharedHandler;

    private final Context context;
    private final NotificationManager notifications;

    public AgentNotifications(Context ctx) {
        this.context = ctx.getApplicationContext();
        this.notifications = (NotificationManager) this.context.getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannels();
        ensureQueue(this.context, this.notifications);
    }

    public static void setForegroundState(boolean foreground) {
        appInForeground = foreground;
        if (!foreground) {
            visibleConversationId = "";
        }
        AgentCompletionQueue q = sharedQueue;
        if (q != null) {
            q.contextChanged();
        }
    }

    public static void setVisibleConversation(String conversationId) {
        visibleConversationId = conversationId != null ? conversationId.trim() : "";
        AgentCompletionQueue q = sharedQueue;
        if (q != null) {
            q.contextChanged();
        }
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
        emit(conversationId, status, fullyIdle, stage, false);
    }

    public void observeNative(String conversationId, int status, boolean fullyIdle, String stage) {
        emit(conversationId, status, fullyIdle, stage, true);
    }

    private void emit(String conversationId, int status, boolean fullyIdle,
                      String stage, boolean nativeSource) {
        synchronized (TRACKER) {
            final long detectedAt = System.currentTimeMillis();
            AgentTaskTracker.Change update = TRACKER.observe(
                    conversationId, status, fullyIdle, stage, detectedAt, nativeSource);
            if (update.event == AgentTaskTracker.Event.NONE) {
                return;
            }
            try {
                if (update.event == AgentTaskTracker.Event.FINISHED) {
                    if (notifications != null) {
                        notifications.cancel(update.conversationId, RUNNING_ID);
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
                    }
                } else if (update.event == AgentTaskTracker.Event.STARTED
                        || update.event == AgentTaskTracker.Event.PROGRESS) {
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
                    postWorking(update.conversationId, update.stage, update.startedAt);
                }
            } catch (Throwable t) {
                Log.w(TAG, "notification emit failed: " + t.getMessage());
            }
        }
    }

    private void postWorking(String conversationId, String stage, long startedAt) {
        if (notifications == null || isVisibleConversation(conversationId)) {
            return;
        }
        String title = resolveTitle(conversationId, "Antigravity running");
        String body = (stage != null && !stage.isEmpty()) ? stage : "Agent is working";
        Notification n = buildNotification(CHANNEL_WORKING, title, body, conversationId,
                true, false, startedAt);
        notifications.notify(conversationId, RUNNING_ID, n);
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
                if (!headsUp) {
                    // Conversation is currently open in foreground: clear any working banner silently.
                    mgr.cancel(entry.id, RUNNING_ID);
                    return true;
                }
                try {
                    String title = resolveTitle(entry.id, "Task completed");
                    String time = new SimpleDateFormat("HH:mm", Locale.getDefault())
                            .format(new Date(entry.completedAt));
                    String body = "Agent finished at " + time + " — tap to open";
                    Notification n = buildStaticNotification(
                            appCtx, CHANNEL_FINISHED, title, body, entry.id,
                            false, true, entry.completedAt);
                    mgr.notify(entry.id, FINISHED_ID, n);
                    saveLastAlertMs(appCtx, System.currentTimeMillis());
                    return true;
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

    private Notification buildNotification(String channelId, String title, String body,
                                           String conversationId, boolean ongoing,
                                           boolean autoCancel, long whenMs) {
        return buildStaticNotification(context, channelId, title, body, conversationId,
                ongoing, autoCancel, whenMs);
    }

    private static Notification buildStaticNotification(Context ctx, String channelId,
                                                      String title, String body,
                                                      String conversationId, boolean ongoing,
                                                      boolean autoCancel, long whenMs) {
        int icon = ctx.getResources().getIdentifier("ic_notification", "drawable", ctx.getPackageName());
        if (icon == 0) {
            icon = android.R.drawable.stat_notify_more;
        }
        Intent openIntent = HostActivityResolver.createOpenIntent(ctx, conversationId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        int reqCode = 21100 + Math.abs(conversationId.hashCode() % 1000);
        PendingIntent pi = PendingIntent.getActivity(ctx, reqCode, openIntent, flags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, channelId)
                : new Notification.Builder(ctx);
        builder.setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(body)
                .setWhen(whenMs)
                .setShowWhen(true)
                .setOngoing(ongoing)
                .setAutoCancel(autoCancel)
                .setContentIntent(pi);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            builder.setStyle(new Notification.BigTextStyle().bigText(body));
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
