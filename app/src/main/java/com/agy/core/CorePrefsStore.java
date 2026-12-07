package com.agy.core;

import android.content.Context;

import com.agy.util.AtomicFileWriter;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.AbstractMap;

/**
 * Cross-process-safe atomic JSON preferences stored at {@code files/logs/core_prefs.json},
 * guarded by an in-process monitor and a sibling {@code FileLock} so {@code :core} and UI
 * never overwrite each other's updates.
 */
public final class CorePrefsStore {

    public static final String KEY_IDLE_TIMEOUT_MS = "core_idle_stop_timeout_ms";
    public static final String KEY_SIDECARS_ENABLED = "sidecars_enabled";
    public static final String KEY_QUOTA_RESET_NOTIFY_ENABLED = "quota_reset_notify_enabled";
    public static final String KEY_UI_RECLAIM_TIMEOUT_MS = "ui_reclaim_timeout_ms";

    private static final String REL_PREFS_PATH = "logs/core_prefs.json";
    private static final String FIELD_NATIVE_FINISHED = "native_finished";
    private static final int MAX_PREFS_BYTES = 512 * 1024;
    private static final Object LOCK = new Object();

    private interface LockedAction<T> {
        T run();
    }

    private CorePrefsStore() {
    }

    public static File prefsFile(Context context) {
        if (context == null) {
            return null;
        }
        Context app = context.getApplicationContext();
        File base = app != null ? app.getFilesDir() : context.getFilesDir();
        return base != null ? new File(base, REL_PREFS_PATH) : null;
    }

    public static boolean hasKey(Context context, String key) {
        return hasKey(prefsFile(context), key);
    }

    public static boolean hasKey(File prefsFile, String key) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return false;
        }
        return withFileLock(prefsFile, new LockedAction<Boolean>() {
            @Override
            public Boolean run() {
                JSONObject root = readJson(prefsFile);
                return root.has(key);
            }
        });
    }

    public static long getLong(Context context, String key, long defaultValue) {
        return getLong(prefsFile(context), key, defaultValue);
    }

    public static long getLong(final File prefsFile, final String key, final long defaultValue) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return defaultValue;
        }
        return withFileLock(prefsFile, new LockedAction<Long>() {
            @Override
            public Long run() {
                JSONObject root = readJson(prefsFile);
                if (!root.has(key)) {
                    return defaultValue;
                }
                Object raw = root.opt(key);
                if (raw instanceof Number) {
                    return ((Number) raw).longValue();
                }
                try {
                    return Long.parseLong(String.valueOf(raw).trim());
                } catch (Throwable ignored) {
                    return defaultValue;
                }
            }
        });
    }

    public static void putLong(Context context, String key, long value) {
        putLong(prefsFile(context), key, value);
    }

    public static void putLong(final File prefsFile, final String key, final long value) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return;
        }
        withFileLock(prefsFile, new LockedAction<Void>() {
            @Override
            public Void run() {
                JSONObject root = readJson(prefsFile);
                try {
                    root.put(key, value);
                    writeJson(prefsFile, root);
                } catch (org.json.JSONException ignored) {
                }
                return null;
            }
        });
    }

    public static String getString(Context context, String key, String defaultValue) {
        return getString(prefsFile(context), key, defaultValue);
    }

    public static String getString(final File prefsFile, final String key, final String defaultValue) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return defaultValue;
        }
        return withFileLock(prefsFile, new LockedAction<String>() {
            @Override
            public String run() {
                JSONObject root = readJson(prefsFile);
                if (!root.has(key) || root.isNull(key)) {
                    return defaultValue;
                }
                String val = root.optString(key, defaultValue);
                return val != null ? val : defaultValue;
            }
        });
    }

    public static void putString(Context context, String key, String value) {
        putString(prefsFile(context), key, value);
    }

    public static void putString(final File prefsFile, final String key, final String value) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return;
        }
        withFileLock(prefsFile, new LockedAction<Void>() {
            @Override
            public Void run() {
                JSONObject root = readJson(prefsFile);
                try {
                    root.put(key, value != null ? value : JSONObject.NULL);
                    writeJson(prefsFile, root);
                } catch (org.json.JSONException ignored) {
                }
                return null;
            }
        });
    }

    public static boolean getBoolean(Context context, String key, boolean defaultValue) {
        return getBoolean(prefsFile(context), key, defaultValue);
    }

    public static boolean getBoolean(final File prefsFile, final String key, final boolean defaultValue) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return defaultValue;
        }
        return withFileLock(prefsFile, new LockedAction<Boolean>() {
            @Override
            public Boolean run() {
                JSONObject root = readJson(prefsFile);
                if (!root.has(key)) {
                    return defaultValue;
                }
                return root.optBoolean(key, defaultValue);
            }
        });
    }

    public static void putBoolean(Context context, String key, boolean value) {
        putBoolean(prefsFile(context), key, value);
    }

    public static void putBoolean(final File prefsFile, final String key, final boolean value) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return;
        }
        withFileLock(prefsFile, new LockedAction<Void>() {
            @Override
            public Void run() {
                JSONObject root = readJson(prefsFile);
                try {
                    root.put(key, value);
                    writeJson(prefsFile, root);
                } catch (org.json.JSONException ignored) {
                }
                return null;
            }
        });
    }

    public static void putFinishedTimestamp(Context context, String conversationId, long epochMs,
                                              long validMs, int maxRetained) {
        putFinishedTimestamp(prefsFile(context), conversationId, epochMs, validMs, maxRetained);
    }

    public static void putFinishedTimestamp(final File prefsFile, final String conversationId,
                                              final long epochMs, final long validMs, final int maxRetained) {
        if (prefsFile == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        withFileLock(prefsFile, new LockedAction<Void>() {
            @Override
            public Void run() {
                JSONObject root = readJson(prefsFile);
                try {
                    JSONObject map = root.optJSONObject(FIELD_NATIVE_FINISHED);
                    if (map == null) {
                        map = new JSONObject();
                    }
                    map.put(conversationId, epochMs);
                    root.put(FIELD_NATIVE_FINISHED, pruneFinishedObject(map, epochMs, validMs, maxRetained));
                    writeJson(prefsFile, root);
                } catch (org.json.JSONException ignored) {
                }
                return null;
            }
        });
    }

    public static void removeFinishedTimestamp(Context context, String conversationId) {
        removeFinishedTimestamp(prefsFile(context), conversationId);
    }

    public static void removeFinishedTimestamp(final File prefsFile, final String conversationId) {
        if (prefsFile == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        withFileLock(prefsFile, new LockedAction<Void>() {
            @Override
            public Void run() {
                JSONObject root = readJson(prefsFile);
                JSONObject map = root.optJSONObject(FIELD_NATIVE_FINISHED);
                if (map == null || !map.has(conversationId)) {
                    return null;
                }
                try {
                    JSONObject rebuilt = new JSONObject();
                    Iterator<String> keys = map.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        if (!conversationId.equals(key)) {
                            rebuilt.put(key, map.optLong(key, 0L));
                        }
                    }
                    root.put(FIELD_NATIVE_FINISHED, rebuilt);
                    writeJson(prefsFile, root);
                } catch (org.json.JSONException ignored) {
                }
                return null;
            }
        });
    }

    public static long getFinishedTimestamp(Context context, String conversationId) {
        return getFinishedTimestamp(prefsFile(context), conversationId);
    }

    public static long getFinishedTimestamp(final File prefsFile, final String conversationId) {
        if (prefsFile == null || conversationId == null || conversationId.isEmpty()) {
            return 0L;
        }
        return withFileLock(prefsFile, new LockedAction<Long>() {
            @Override
            public Long run() {
                JSONObject root = readJson(prefsFile);
                JSONObject map = root.optJSONObject(FIELD_NATIVE_FINISHED);
                if (map == null) {
                    return 0L;
                }
                return map.optLong(conversationId, 0L);
            }
        });
    }

    private static JSONObject pruneFinishedObject(JSONObject map, long nowMs, long validMs, int maxRetained)
            throws org.json.JSONException {
        List<Map.Entry<String, Long>> valid = new ArrayList<>();
        Iterator<String> keys = map.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            long ts = map.optLong(key, 0L);
            if (ts > 0L && (nowMs - ts) <= validMs && ts <= nowMs + 60_000L) {
                valid.add(new AbstractMap.SimpleEntry<>(key, ts));
            }
        }
        int limit = Math.max(0, maxRetained);
        int start = 0;
        if (valid.size() > limit) {
            Collections.sort(valid, new Comparator<Map.Entry<String, Long>>() {
                @Override
                public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                    return Long.compare(a.getValue(), b.getValue());
                }
            });
            start = valid.size() - limit;
        }
        JSONObject pruned = new JSONObject();
        for (int i = start; i < valid.size(); i++) {
            Map.Entry<String, Long> entry = valid.get(i);
            pruned.put(entry.getKey(), entry.getValue());
        }
        return pruned;
    }

    private static <T> T withFileLock(File prefsFile, LockedAction<T> action) {
        synchronized (LOCK) {
            File dir = prefsFile.getParentFile();
            if (dir != null && !dir.exists()) {
                dir.mkdirs();
            }
            File lockFile = new File(prefsFile.getAbsolutePath() + ".lock");
            RandomAccessFile raf = null;
            FileChannel channel = null;
            FileLock lock = null;
            try {
                raf = new RandomAccessFile(lockFile, "rw");
                channel = raf.getChannel();
                lock = channel.lock();
            } catch (Throwable ignored) {
                closeQuietly(lock);
                closeQuietly(channel);
                closeQuietly(raf);
                return action.run();
            }
            try {
                return action.run();
            } finally {
                closeQuietly(lock);
                closeQuietly(channel);
                closeQuietly(raf);
            }
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static JSONObject readJson(File prefsFile) {
        if (prefsFile == null || !prefsFile.isFile()
                || prefsFile.length() <= 0L || prefsFile.length() > MAX_PREFS_BYTES) {
            return new JSONObject();
        }
        try (FileInputStream in = new FileInputStream(prefsFile)) {
            int len = (int) prefsFile.length();
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            String raw = new String(buf, 0, off, StandardCharsets.UTF_8).trim();
            return raw.startsWith("{") ? new JSONObject(raw) : new JSONObject();
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void writeJson(File prefsFile, JSONObject root) {
        try {
            AtomicFileWriter.writePrivateText(prefsFile, root.toString(2) + "\n");
        } catch (Throwable ignored) {
        }
    }
}
