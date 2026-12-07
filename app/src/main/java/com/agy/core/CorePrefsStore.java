package com.agy.core;

import android.content.Context;
import android.system.Os;
import android.system.StructStat;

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
import java.util.LinkedHashMap;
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
    private static final int MAX_CACHE_ENTRIES = 8;
    private static final Object LOCK = new Object();
    private static final Object CACHE_LOCK = new Object();

    private static final class CachedSnapshot {
        final long inode;
        final long mtimeMs;
        final long mtimeNsec;
        final long size;
        final JSONObject root;

        CachedSnapshot(long inode, long mtimeMs, long mtimeNsec, long size, JSONObject root) {
            this.inode = inode;
            this.mtimeMs = mtimeMs;
            this.mtimeNsec = mtimeNsec;
            this.size = size;
            this.root = root;
        }
    }

    private static final Map<String, CachedSnapshot> SNAPSHOT_CACHE =
            new LinkedHashMap<String, CachedSnapshot>(MAX_CACHE_ENTRIES, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CachedSnapshot> eldest) {
                    return size() > MAX_CACHE_ENTRIES;
                }
            };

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
        return readSnapshotCached(prefsFile).has(key);
    }

    public static Long getOptionalLong(Context context, String key) {
        return getOptionalLong(prefsFile(context), key);
    }

    public static Long getOptionalLong(final File prefsFile, final String key) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return null;
        }
        JSONObject root = readSnapshotCached(prefsFile);
        if (!root.has(key)) {
            return null;
        }
        Object raw = root.opt(key);
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static long getLong(Context context, String key, long defaultValue) {
        return getLong(prefsFile(context), key, defaultValue);
    }

    public static long getLong(final File prefsFile, final String key, final long defaultValue) {
        Long val = getOptionalLong(prefsFile, key);
        return val != null ? val.longValue() : defaultValue;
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
        JSONObject root = readSnapshotCached(prefsFile);
        if (!root.has(key) || root.isNull(key)) {
            return defaultValue;
        }
        String val = root.optString(key, defaultValue);
        return val != null ? val : defaultValue;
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

    public static Boolean getOptionalBoolean(Context context, String key) {
        return getOptionalBoolean(prefsFile(context), key);
    }

    public static Boolean getOptionalBoolean(final File prefsFile, final String key) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return null;
        }
        JSONObject root = readSnapshotCached(prefsFile);
        if (!root.has(key) || root.isNull(key)) {
            return null;
        }
        return root.optBoolean(key);
    }

    public static boolean getBoolean(Context context, String key, boolean defaultValue) {
        return getBoolean(prefsFile(context), key, defaultValue);
    }

    public static boolean getBoolean(final File prefsFile, final String key, final boolean defaultValue) {
        if (prefsFile == null || key == null || key.isEmpty()) {
            return defaultValue;
        }
        JSONObject root = readSnapshotCached(prefsFile);
        if (!root.has(key)) {
            return defaultValue;
        }
        return root.optBoolean(key, defaultValue);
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
        JSONObject root = readSnapshotCached(prefsFile);
        JSONObject map = root.optJSONObject(FIELD_NATIVE_FINISHED);
        if (map == null) {
            return 0L;
        }
        return map.optLong(conversationId, 0L);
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

    private static long[] statFile(File prefsFile) {
        try {
            StructStat st = Os.stat(prefsFile.getPath());
            if (st != null) {
                long mtimeNsec = 0L;
                try {
                    mtimeNsec = st.st_mtim.tv_nsec;
                } catch (Throwable ignored) {
                }
                return new long[]{st.st_ino, st.st_mtime, mtimeNsec, st.st_size};
            }
        } catch (Throwable ignored) {
        }
        if (!prefsFile.isFile()) {
            return null;
        }
        return new long[]{-1L, prefsFile.lastModified(), 0L, prefsFile.length()};
    }

    private static JSONObject readSnapshotCached(File prefsFile) {
        if (prefsFile == null) {
            return new JSONObject();
        }
        String key = prefsFile.getAbsolutePath();
        long[] sig = statFile(prefsFile);
        if (sig == null || sig[3] <= 0L || sig[3] > MAX_PREFS_BYTES) {
            synchronized (CACHE_LOCK) {
                SNAPSHOT_CACHE.remove(key);
            }
            return new JSONObject();
        }
        synchronized (CACHE_LOCK) {
            CachedSnapshot cached = SNAPSHOT_CACHE.get(key);
            if (cached != null
                    && cached.inode == sig[0]
                    && cached.mtimeMs == sig[1]
                    && cached.mtimeNsec == sig[2]
                    && cached.size == sig[3]) {
                return cached.root;
            }
        }
        JSONObject fresh = readJson(prefsFile);
        long[] afterSig = statFile(prefsFile);
        if (afterSig != null && afterSig[3] > 0L && afterSig[3] <= MAX_PREFS_BYTES) {
            synchronized (CACHE_LOCK) {
                SNAPSHOT_CACHE.put(key, new CachedSnapshot(
                        afterSig[0], afterSig[1], afterSig[2], afterSig[3], fresh));
            }
        }
        return fresh;
    }

    private static void writeJson(File prefsFile, JSONObject root) {
        try {
            AtomicFileWriter.writePrivateText(prefsFile, root.toString(2) + "\n");
            long[] sig = statFile(prefsFile);
            if (sig != null) {
                synchronized (CACHE_LOCK) {
                    SNAPSHOT_CACHE.put(prefsFile.getAbsolutePath(),
                            new CachedSnapshot(sig[0], sig[1], sig[2], sig[3], root));
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
