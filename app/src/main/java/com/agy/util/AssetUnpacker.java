package com.agy.util;

import android.content.res.AssetManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

import org.json.JSONObject;

/** Recursively copies an asset tree onto the filesystem. */
public final class AssetUnpacker {

    private AssetUnpacker() {
    }

    private static final class ManifestEntry {
        final String rel;
        final File target;
        final String expectedSha;
        final long sizeHint;

        ManifestEntry(String rel, File target, String expectedSha, long sizeHint) {
            this.rel = rel;
            this.target = target;
            this.expectedSha = expectedSha;
            this.sizeHint = sizeHint;
        }
    }

    public static boolean isSafeRelativeAssetPath(String rel) {
        if (rel == null || rel.isEmpty() || rel.startsWith("/") || rel.startsWith("\\") || rel.indexOf('\\') >= 0) {
            return false;
        }
        for (String seg : rel.split("/")) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                return false;
            }
        }
        return true;
    }

    public static boolean unpackByManifest(
            AssetManager assets, String assetDir, String manifestAssetPath, File destDir)
            throws IOException {
        return unpackByManifest(assets, assetDir, manifestAssetPath, destDir, false);
    }

    public static boolean unpackByManifest(
            final AssetManager assets, final String assetDir, String manifestAssetPath, File destDir,
            final boolean verifySha256)
            throws IOException {
        if (assets == null || assetDir == null || manifestAssetPath == null || destDir == null) {
            return false;
        }
        String manifestText;
        try (InputStream raw = assets.open(manifestAssetPath)) {
            manifestText = IoUtil.readAll(raw, "UTF-8");
        } catch (IOException missing) {
            return false;
        }
        if (manifestText == null || manifestText.trim().isEmpty()) {
            return false;
        }
        JSONObject files;
        try {
            JSONObject root = new JSONObject(manifestText);
            files = root.optJSONObject("files");
            if (files == null) {
                files = root;
            }
        } catch (Exception badJson) {
            return false;
        }
        if (!destDir.isDirectory() && !destDir.mkdirs() && !destDir.isDirectory()) {
            throw new IOException("cannot create " + destDir);
        }
        String destCanonical = destDir.getCanonicalPath() + File.separator;
        List<ManifestEntry> entries = new ArrayList<>();
        boolean copiedManifest = false;
        Iterator<String> keys = files.keys();
        while (keys.hasNext()) {
            String rel = keys.next();
            if (!isSafeRelativeAssetPath(rel)) {
                throw new IOException("invalid manifest path: " + rel);
            }
            File target = new File(destDir, rel);
            if (!target.getCanonicalPath().startsWith(destCanonical)) {
                throw new IOException("invalid manifest path: " + rel);
            }
            String expected = verifySha256 ? files.optString(rel, null) : null;
            long sizeHint = verifySha256
                    ? (rel.endsWith("liblanguage_server.so") ? Long.MAX_VALUE : 0L)
                    : files.optLong(rel, 0L);
            entries.add(new ManifestEntry(rel, target, expected, sizeHint));
            if ("manifest.json".equals(rel)) {
                copiedManifest = true;
            }
        }
        if (entries.isEmpty()) {
            return false;
        }
        java.util.Collections.sort(entries, new java.util.Comparator<ManifestEntry>() {
            @Override
            public int compare(ManifestEntry a, ManifestEntry b) {
                return Long.compare(b.sizeHint, a.sizeHint);
            }
        });

        int workers = Math.min(6, Math.max(1, Math.min(entries.size(),
                Math.max(2, Runtime.getRuntime().availableProcessors() - 2))));
        if (workers <= 1) {
            for (ManifestEntry entry : entries) {
                copyManifestEntry(assets, assetDir, entry, verifySha256);
            }
        } else {
            ExecutorService pool = Executors.newFixedThreadPool(workers, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "AgyAssetUnpack");
                    t.setDaemon(true);
                    return t;
                }
            });
            try {
                List<Future<Void>> futures = new ArrayList<>(entries.size());
                for (final ManifestEntry entry : entries) {
                    futures.add(pool.submit(new Callable<Void>() {
                        @Override
                        public Void call() throws Exception {
                            copyManifestEntry(assets, assetDir, entry, verifySha256);
                            return null;
                        }
                    }));
                }
                for (Future<Void> fut : futures) {
                    try {
                        fut.get();
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted unpacking " + assetDir, ie);
                    } catch (ExecutionException ee) {
                        Throwable cause = ee.getCause();
                        if (cause instanceof IOException) {
                            throw (IOException) cause;
                        }
                        throw new IOException("failed unpacking " + assetDir + ": "
                                + (cause != null ? cause.getMessage() : ee.getMessage()), cause);
                    }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        if (!copiedManifest) {
            File manifestOut = new File(destDir, "manifest.json");
            try (FileOutputStream out = new FileOutputStream(manifestOut)) {
                out.write(manifestText.getBytes(StandardCharsets.UTF_8));
            }
        }
        return true;
    }

    private static void copyManifestEntry(AssetManager assets, String assetDir,
                                          ManifestEntry entry, boolean verifySha256) throws IOException {
        String assetPath = assetDir + "/" + entry.rel;
        if (!verifySha256 || entry.rel.endsWith("manifest.json")) {
            copyFile(assets, assetPath, entry.target);
            return;
        }
        copyFileAndVerify(assets, assetPath, entry.target, entry.rel, entry.expectedSha);
    }

    private static void copyFileAndVerify(AssetManager assets, String assetPath, File dest,
                                          String rel, String expectedSha) throws IOException {
        ensureParentDir(dest);
        boolean checkEmptyOnly = rel.endsWith("liblanguage_server.so");
        if (!checkEmptyOnly && (expectedSha == null || expectedSha.isEmpty())) {
            throw new IOException("missing runtime hash for " + rel);
        }
        MessageDigest digest = null;
        if (!checkEmptyOnly) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
        }
        long written = 0L;
        byte[] buf = IoUtil.pipeBuffer();
        try (InputStream in = assets.open(assetPath);
             FileOutputStream out = new FileOutputStream(dest)) {
            int read;
            while ((read = in.read(buf)) > 0) {
                out.write(buf, 0, read);
                if (digest != null) {
                    digest.update(buf, 0, read);
                }
                written += read;
            }
        }
        if (checkEmptyOnly) {
            if (written <= 0L) {
                throw new IOException("empty runtime file: " + rel);
            }
            return;
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        String actual = sb.toString();
        if (!expectedSha.equalsIgnoreCase(actual)) {
            throw new IOException("hash mismatch for " + rel
                    + " (expected=" + expectedSha + " actual=" + actual + ")");
        }
    }

    private static void ensureParentDir(File dest) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create " + parent);
        }
    }

    /**
     * Copies {@code assetDir} into {@code dest}. A leaf asset (no children) is
     * written as a file; a directory is created and recursed. Mirrors the
     * structure-driven walk used by both the runtime and env installers.
     */
    public static void copyTree(AssetManager assets, String assetDir, File dest) throws IOException {
        String[] children = assets.list(assetDir);
        if (children == null || children.length == 0) {
            copyFile(assets, assetDir, dest);
            return;
        }
        if (!dest.isDirectory() && !dest.mkdirs() && !dest.isDirectory()) {
            throw new IOException("cannot create " + dest);
        }
        for (String child : children) {
            copyTree(assets, assetDir + "/" + child, new File(dest, child));
        }
    }

    /**
     * Top-level unpack: refuses an empty/missing asset tree (fail-closed), then
     * delegates to {@link #copyTree}.
     */
    public static void unpackTree(AssetManager assets, String assetDir, File destDir)
            throws IOException {
        String[] children = assets.list(assetDir);
        if (children == null || children.length == 0) {
            throw new IOException("asset tree missing or empty: " + assetDir);
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new IOException("cannot create " + destDir);
        }
        copyTree(assets, assetDir, destDir);
    }

    public static void copyFile(AssetManager assets, String assetPath, File dest)
            throws IOException {
        ensureParentDir(dest);
        File parent = dest.getParentFile();
        int existingMode = -1;
        boolean wasSymlink = false;
        try {
            StructStat st = Os.lstat(dest.getAbsolutePath());
            wasSymlink = OsConstants.S_ISLNK(st.st_mode);
            if (!wasSymlink) {
                existingMode = st.st_mode & 0777;
            }
        } catch (ErrnoException ignored) {
            // Destination does not exist yet.
        }

        // Write via sibling temp file + atomic rename so read-only files (e.g. 0400
        // rish_shizuku.dex required by Android 14+ DexClassLoader) and existing symlinks
        // never fail with EACCES or corrupt symlink targets.
        File tmp = new File(parent, "." + dest.getName() + ".agy-tmp-" + UUID.randomUUID());
        try {
            try (InputStream in = assets.open(assetPath);
                 OutputStream out = new FileOutputStream(tmp)) {
                IoUtil.pipe(in, out);
            }
            if (dest.getName().endsWith(".dex")) {
                chmodQuietly(tmp, 0400);
            } else if (existingMode >= 0) {
                chmodQuietly(tmp, existingMode);
            } else if (dest.getName().endsWith(".so")) {
                chmodQuietly(tmp, 0755);
            }
            try {
                Os.rename(tmp.getAbsolutePath(), dest.getAbsolutePath());
            } catch (ErrnoException e) {
                if (wasSymlink || dest.exists()) {
                    try {
                        Os.remove(dest.getAbsolutePath());
                    } catch (ErrnoException ignored) {
                        dest.delete();
                    }
                }
                if (!tmp.renameTo(dest)) {
                    throw new IOException("cannot replace " + dest + ": " + e.getMessage(), e);
                }
            }
        } catch (IOException | RuntimeException e) {
            tmp.delete();
            throw e;
        }
    }

    private static void chmodQuietly(File file, int mode) {
        try {
            Os.chmod(file.getAbsolutePath(), mode);
        } catch (ErrnoException ignored) {
        }
    }
}
