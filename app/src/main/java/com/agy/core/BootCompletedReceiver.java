package com.agy.core;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Opt-in boot/upgrade receiver that restarts {@link CoreServerService} only when the
 * user has explicitly enabled daemon boot autostart AND at least one active scheduled
 * task exists in {@code .gemini/antigravity-app/daemon/tasks.json}.
 */
public final class BootCompletedReceiver extends BroadcastReceiver {

    private static final String TAG = "BootCompletedReceiver";
    private static final int MAX_TASKS_BYTES = 2 * 1024 * 1024;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        com.agy.oauth.QuotaResetNotifier.scheduleNext(appCtx);
        try {
            ProactiveAlarmReceiver.restorePersistedAlarms(appCtx);
        } catch (Throwable t) {
            Log.w(TAG, "restorePersistedAlarms failed: " + t.getMessage());
        }
        if (!DaemonAlarmReceiver.isBootAutostartEnabled(appCtx)) {
            return;
        }
        if (!hasPendingTasks(appCtx.getFilesDir())) {
            Log.i(TAG, "Skipping boot autostart: no active daemon tasks");
            return;
        }
        try {
            CoreServiceLauncher.start(appCtx);
            Log.i(TAG, "Started CoreServerService after " + action);
        } catch (Throwable t) {
            Log.w(TAG, "Boot autostart failed: " + t.getMessage());
        }
    }

    /** Pure-JVM check whether {@code filesDir/.gemini/antigravity-app/daemon/tasks.json} holds >= 1 enabled task. */
    public static boolean hasPendingTasks(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        File tasksFile = new File(filesDir, ".gemini/antigravity-app/daemon/tasks.json");
        if (!tasksFile.isFile() || tasksFile.length() <= 2L || tasksFile.length() > MAX_TASKS_BYTES) {
            return false;
        }
        try (FileInputStream in = new FileInputStream(tasksFile)) {
            byte[] data = new byte[(int) tasksFile.length()];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            String raw = new String(data, 0, off, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) {
                return false;
            }
            JSONArray list = null;
            if (raw.startsWith("[")) {
                list = new JSONArray(raw);
            } else if (raw.startsWith("{")) {
                list = new JSONObject(raw).optJSONArray("tasks");
            }
            if (list == null || list.length() == 0) {
                return false;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject task = list.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                if (task.optBoolean("paused", false) || !task.optBoolean("enabled", true)) {
                    continue;
                }
                String status = task.optString("status", "").toLowerCase();
                if ("completed".equals(status) || "done".equals(status)) {
                    continue;
                }
                return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }
}
