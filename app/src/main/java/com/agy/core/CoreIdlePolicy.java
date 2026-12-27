package com.agy.core;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Iterator;
import java.util.Locale;

/**
 * Pure-JVM testable policy helpers for automatic complete-idle shutdown of
 * {@link CoreServerService}. Every external-state check fails closed (returns
 * busy/blocking) when state cannot be read or parsed safely.
 */
public final class CoreIdlePolicy {

    public static final String PREFS = "agy_prefs";
    public static final String KEY_IDLE_TIMEOUT_MS = "core_idle_stop_timeout_ms";

    public static final long DEFAULT_IDLE_TIMEOUT_MS = 5L * 60L * 1000L;
    public static final long MIN_IDLE_TIMEOUT_MS = 60_000L;
    public static final long MAX_IDLE_TIMEOUT_MS = 60L * 60L * 1000L;
    public static final long DAEMON_WAKEUP_GRACE_MS = 90_000L;
    public static final long IMMINENT_TASK_WINDOW_MS = 60_000L;
    public static final long RECENT_TASKS_EDIT_GRACE_MS = 60_000L;
    public static final long RECENT_PENDING_APPROVAL_MS = 10L * 60L * 1000L;

    private static final long MAX_TASKS_BYTES = 2L * 1024L * 1024L;
    private static final String DAEMON_REL_DIR = ".gemini/antigravity-app/daemon";

    private CoreIdlePolicy() {
    }

    public static long normalizeIdleTimeoutMs(long rawMs) {
        if (rawMs <= 0L) {
            return 0L;
        }
        return Math.max(MIN_IDLE_TIMEOUT_MS, Math.min(rawMs, MAX_IDLE_TIMEOUT_MS));
    }

    public static long getIdleTimeoutMs(Context context) {
        if (context == null) {
            return DEFAULT_IDLE_TIMEOUT_MS;
        }
        try {
            Long stored = CorePrefsStore.getOptionalLong(
                    context, CorePrefsStore.KEY_IDLE_TIMEOUT_MS);
            if (stored != null) {
                return normalizeIdleTimeoutMs(stored.longValue());
            }
            long raw = context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getLong(KEY_IDLE_TIMEOUT_MS, DEFAULT_IDLE_TIMEOUT_MS);
            return normalizeIdleTimeoutMs(raw);
        } catch (Throwable ignored) {
            return DEFAULT_IDLE_TIMEOUT_MS;
        }
    }

    public static long setIdleTimeoutMs(Context context, long rawMs) {
        long normalized = normalizeIdleTimeoutMs(rawMs);
        if (context == null) {
            return normalized;
        }
        CorePrefsStore.putLong(context, CorePrefsStore.KEY_IDLE_TIMEOUT_MS, normalized);
        try {
            context.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_IDLE_TIMEOUT_MS, normalized)
                    .apply();
        } catch (Throwable ignored) {
        }
        return normalized;
    }

    public static long computeRemainingIdleMs(long timeoutMs, boolean anyBusy,
                                              long nowMs, long lastActivityMs,
                                              long minStopAfterMs) {
        if (timeoutMs <= 0L || anyBusy) {
            return -1L;
        }
        long target = Math.max(lastActivityMs + timeoutMs, minStopAfterMs);
        return Math.max(0L, target - nowMs);
    }

    /**
     * Parses {@code GetAllCascadeTrajectories} JSON and returns {@code true} if any
     * non-killed conversation is active/running/busy/canceling/waiting, or on any error.
     */
    public static boolean hasActiveTrajectoriesJson(String jsonBody) {
        if (jsonBody == null || jsonBody.trim().isEmpty()) {
            return true;
        }
        try {
            JSONObject root = new JSONObject(jsonBody);
            if (root.has("error") || root.has("code")) {
                return true;
            }
            JSONObject summaries = root.optJSONObject("trajectorySummaries");
            if (summaries == null) {
                return false;
            }
            Iterator<String> keys = summaries.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject item = summaries.optJSONObject(k);
                if (item == null || item.optBoolean("killed", false)) {
                    continue;
                }
                if (item.optBoolean("notFullyIdle", false)) {
                    return true;
                }
                JSONArray waiting = item.optJSONArray("waitingSteps");
                if (waiting != null && waiting.length() > 0) {
                    return true;
                }
                if (isActiveStatus(item.opt("status"))) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean isActiveStatus(Object raw) {
        if (raw == null || raw == JSONObject.NULL) {
            return false;
        }
        if (raw instanceof Number) {
            int v = ((Number) raw).intValue();
            return v == 2 || v == 3 || v == 4;
        }
        String s = String.valueOf(raw).trim().toUpperCase(Locale.US);
        return "2".equals(s) || "3".equals(s) || "4".equals(s)
                || s.endsWith("RUNNING")
                || s.endsWith("BUSY")
                || s.endsWith("CANCELING");
    }

    /**
     * Checks whether {@code filesDir/.gemini/antigravity-app/daemon/tasks.json}
     * contains any continuous watcher/webhook task or an imminent scheduled task.
     * Fails closed ({@code true}) on unreadable or malformed task state.
     */
    public static boolean hasBlockingDaemonTasks(File filesDir, long nowWallMs) {
        if (filesDir == null) {
            return false;
        }
        File tasksFile = new File(filesDir, DAEMON_REL_DIR + "/tasks.json");
        if (!tasksFile.isFile() || tasksFile.length() <= 2L) {
            return false;
        }
        if (tasksFile.length() > MAX_TASKS_BYTES) {
            return true;
        }
        long lm = tasksFile.lastModified();
        if (lm > 0L && nowWallMs >= lm && (nowWallMs - lm) < RECENT_TASKS_EDIT_GRACE_MS) {
            return true;
        }
        try {
            String raw = readSmallUtf8(tasksFile, (int) MAX_TASKS_BYTES).trim();
            if (raw.isEmpty()) {
                return false;
            }
            JSONArray list;
            if (raw.startsWith("[")) {
                list = new JSONArray(raw);
            } else if (raw.startsWith("{")) {
                list = new JSONObject(raw).optJSONArray("tasks");
                if (list == null) {
                    return false;
                }
            } else {
                return true;
            }
            for (int i = 0; i < list.length(); i++) {
                JSONObject task = list.optJSONObject(i);
                if (task == null) {
                    continue;
                }
                if (task.optBoolean("paused", false) || !task.optBoolean("enabled", true)) {
                    continue;
                }
                String status = task.optString("status", "").trim().toLowerCase(Locale.US);
                if ("completed".equals(status) || "done".equals(status)) {
                    continue;
                }
                if (isTaskBlocking(task, nowWallMs)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private static boolean isTaskBlocking(JSONObject task, long nowWallMs) {
        JSONObject trig = task.optJSONObject("trigger");
        String ttype = (trig != null ? trig.optString("type", "delay") : "delay")
                .trim().toLowerCase(Locale.US);
        if ("once".equals(ttype) || "delay".equals(ttype)) {
            if (task.optBoolean("executed", false)) {
                return false;
            }
            double runAtSec = trig != null ? readDouble(trig, "run_at", 0.0) : 0.0;
            return runAtSec <= 0.0 || (long) (runAtSec * 1000.0) <= nowWallMs + IMMINENT_TASK_WINDOW_MS;
        }
        if ("interval".equals(ttype)) {
            double ivSec = Math.max(5.0, trig != null ? readDouble(trig, "interval_sec", 300.0) : 300.0);
            double lastRunSec = trig != null ? readDouble(trig, "last_run", 0.0) : 0.0;
            return lastRunSec <= 0.0
                    || (long) ((lastRunSec + ivSec) * 1000.0) <= nowWallMs + IMMINENT_TASK_WINDOW_MS;
        }
        if ("cron".equals(ttype)) {
            String expr = trig != null ? trig.optString("cron", "").trim() : "";
            if (expr.isEmpty()) {
                return true;
            }
            long curMin = nowWallMs / 60_000L;
            long lastCronMin = trig != null ? trig.optLong("last_cron_min", 0L) : 0L;
            if (!isValidCronExpr(expr)) {
                return true;
            }
            if (curMin > lastCronMin && matchesCronEpochMinute(expr, curMin)) {
                return true;
            }
            return matchesCronEpochMinute(expr, curMin + 1L);
        }
        // webhook, watch_file, github_pr, github_issue, battery, or unknown continuous triggers.
        return true;
    }

    private static double readDouble(JSONObject obj, String key, double fallback) {
        if (obj == null || key == null) {
            return fallback;
        }
        Object v = obj.opt(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? fallback : d;
        }
        if (v instanceof String) {
            try {
                double d = Double.parseDouble(((String) v).trim());
                return Double.isNaN(d) || Double.isInfinite(d) ? fallback : d;
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static boolean isValidCronExpr(String expr) {
        if (expr == null) {
            return false;
        }
        int count = 0;
        boolean inTok = false;
        for (int i = 0; i < expr.length(); i++) {
            boolean ws = Character.isWhitespace(expr.charAt(i));
            if (!ws && !inTok) {
                count++;
                inTok = true;
            } else if (ws) {
                inTok = false;
            }
        }
        return count == 5;
    }

    private static boolean matchesCronEpochMinute(String expr, long epochMinute) {
        String[] fields = expr.trim().split("\\s+");
        if (fields.length != 5) {
            return true;
        }
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(epochMinute * 60_000L);
        int min = cal.get(Calendar.MINUTE);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        int dom = cal.get(Calendar.DAY_OF_MONTH);
        int mon = cal.get(Calendar.MONTH) + 1;
        int dow = cal.get(Calendar.DAY_OF_WEEK) - 1; // Sun=0..Sat=6
        return matchCronField(min, fields[0], 0)
                && matchCronField(hour, fields[1], 0)
                && matchCronField(dom, fields[2], 1)
                && matchCronField(mon, fields[3], 1)
                && matchCronField(dow, fields[4], 0);
    }

    private static boolean matchCronField(int val, String pattern, int minVal) {
        String pat = pattern.trim();
        if ("*".equals(pat)) {
            return true;
        }
        String[] parts = pat.split(",");
        for (String rawPart : parts) {
            String part = rawPart.trim();
            if (part.isEmpty()) {
                continue;
            }
            int slash = part.indexOf('/');
            if (slash >= 0) {
                String lhs = part.substring(0, slash).trim();
                String rhs = part.substring(slash + 1).trim();
                int step;
                try {
                    step = Integer.parseInt(rhs);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (step <= 0) {
                    continue;
                }
                if ("*".equals(lhs)) {
                    if (val >= minVal && (val - minVal) % step == 0) {
                        return true;
                    }
                } else {
                    try {
                        int start = Integer.parseInt(lhs);
                        if (val >= start && (val - start) % step == 0) {
                            return true;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            } else {
                int dash = part.indexOf('-');
                if (dash >= 0) {
                    try {
                        int start = Integer.parseInt(part.substring(0, dash).trim());
                        int end = Integer.parseInt(part.substring(dash + 1).trim());
                        if (val >= start && val <= end) {
                            return true;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                } else {
                    try {
                        if (val == Integer.parseInt(part)) {
                            return true;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return false;
    }

    /**
     * Checks {@code /proc} for any live child process spawned by {@code agy-daemon}
     * using {@code daemon.pid}.
     */
    public static boolean hasActiveDaemonWorkerChild(File filesDir) {
        if (filesDir == null) {
            return false;
        }
        File pidFile = new File(filesDir, DAEMON_REL_DIR + "/daemon.pid");
        if (!pidFile.isFile() || pidFile.length() <= 0L || pidFile.length() > 64L) {
            return false;
        }
        long daemonPid;
        try {
            String txt = readSmallUtf8(pidFile, 64).trim();
            daemonPid = Long.parseLong(txt);
        } catch (Exception ignored) {
            return false;
        }
        if (daemonPid <= 1L) {
            return false;
        }
        if (!new File("/proc/" + daemonPid + "/stat").isFile()) {
            return false;
        }
        File[] entries = new File("/proc").listFiles();
        if (entries == null) {
            return false;
        }
        byte[] buf = new byte[256];
        for (File entry : entries) {
            String name = entry.getName();
            if (!name.matches("\\d+")) {
                continue;
            }
            try (FileInputStream in = new FileInputStream(new File(entry, "stat"))) {
                int n = in.read(buf);
                if (n <= 0) {
                    continue;
                }
                String stat = new String(buf, 0, n, StandardCharsets.US_ASCII);
                int rparen = stat.lastIndexOf(')');
                if (rparen <= 0 || rparen + 2 >= stat.length()) {
                    continue;
                }
                String[] rest = stat.substring(rparen + 2).trim().split("\\s+");
                if (rest.length >= 2 && Long.parseLong(rest[1]) == daemonPid) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String readSmallUtf8(File file, int maxBytes) throws Exception {
        int len = (int) Math.min(file.length(), maxBytes);
        byte[] data = new byte[len];
        int off = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (off < len) {
                int n = in.read(data, off, len - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
        }
        return new String(data, 0, off, StandardCharsets.UTF_8);
    }
}
