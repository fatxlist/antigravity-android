package com.agy.install;

import android.content.res.AssetManager;
import android.util.Log;

import com.agy.util.IoUtil;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;

/** Stages and extracts the pinned bootstrap; fallback extraction must preserve its symlinks. */
public final class BootstrapExtractor {

    private static final String TAG = "BootstrapExtractor";

    private BootstrapExtractor() {
    }

    public static void extract(AssetManager assets, String asset, File prefix) {
        extract(assets, asset, prefix, null, 0);
    }

    public static void extract(AssetManager assets, String asset, File prefix,
                               String expectedSha256, int expectedSymlinkCount) {
        if (tryStreamExtract(assets, asset, prefix, expectedSha256, expectedSymlinkCount)) {
            return;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile("bootstrap", ".tar", prefix);
            String actual = copyAndHash(assets, asset, tmp, expectedSha256 != null);
            if (expectedSha256 != null && !expectedSha256.equals(actual)) {
                throw new IOException("bootstrap sha256 mismatch: got " + actual
                        + " want " + expectedSha256);
            }
        } catch (Exception e) {
            IoUtil.deleteQuietly(tmp);
            throw new IllegalStateException("cannot stage/verify " + asset + ": " + e.getMessage(), e);
        }

        boolean gzip = isGzip(tmp);
        Log.i(TAG, "bootstrap " + asset + " format=" + (gzip ? "gzip" : "plain-tar"));

        try {
            if (TarRunner.runToyboxTar(tmp, prefix, gzip)
                    && new File(prefix, "bin").isDirectory()
                    && countSymlinks(prefix) >= expectedSymlinkCount) {
                verifyRequiredFiles(prefix, expectedSymlinkCount);
                Log.i(TAG, "bootstrap extracted with system tar");
                return;
            }
            Log.w(TAG, "system tar unavailable/incomplete; using path-safe Java fallback");
            cleanPrefixExcept(prefix, tmp);
            int extractedLinks;
            try (InputStream in = new FileInputStream(tmp)) {
                extractedLinks = gzip
                        ? TarExtractor.untarGz(in, prefix)
                        : TarExtractor.untar(in, prefix);
            }
            if (extractedLinks < expectedSymlinkCount) {
                throw new IOException("bootstrap symlink count mismatch: extracted "
                        + extractedLinks + " expected at least " + expectedSymlinkCount);
            }
            verifyRequiredFiles(prefix, expectedSymlinkCount);
            Log.i(TAG, "bootstrap extracted with Java fallback; symlinks=" + extractedLinks);
        } catch (IOException e) {
            throw new IllegalStateException("bootstrap extraction failed: " + e.getMessage(), e);
        } finally {
            IoUtil.deleteQuietly(tmp);
        }
    }

    /** Clears partial files/directories left by a failed system tar run while keeping stagedArchive. */
    public static void cleanPrefixExcept(File prefix, File stagedArchive) {
        if (prefix == null || !prefix.isDirectory()) {
            return;
        }
        File[] children = prefix.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (stagedArchive != null && child.equals(stagedArchive)) {
                continue;
            }
            deleteRecursively(child);
        }
    }

    private static void deleteRecursively(File target) {
        if (target == null) {
            return;
        }
        boolean isLink = false;
        try {
            isLink = TextFileDetector.isSymlink(target);
        } catch (Throwable ignored) {
            try {
                File parent = target.getParentFile();
                if (parent != null) {
                    File canonInParent = new File(parent.getCanonicalFile(), target.getName());
                    isLink = !canonInParent.getCanonicalPath().equals(canonInParent.getAbsolutePath());
                }
            } catch (IOException ignoredIo) {
            }
        }
        if (target.isDirectory() && !isLink) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    private static void verifyRequiredFiles(File prefix, int expectedSymlinkCount) throws IOException {
        File bin = new File(prefix, "bin");
        File bash = new File(bin, "bash");
        File sh = new File(bin, "sh");
        if (!bin.isDirectory() || !bash.isFile() || !sh.isFile()) {
            throw new IOException("bootstrap is missing required shell files under " + bin);
        }
        if (expectedSymlinkCount > 0 && !TextFileDetector.isSymlink(sh)) {
            throw new IOException("bootstrap bin/sh symlink was not preserved");
        }
    }

    private static int countSymlinks(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int count = 0;
        for (File child : children) {
            if (TextFileDetector.isSymlink(child)) {
                count++;
            } else if (child.isDirectory()) {
                count += countSymlinks(child);
            }
        }
        return count;
    }

    private static String copyAndHash(AssetManager assets, String assetPath, File dest, boolean computeHash)
            throws Exception {
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        MessageDigest digest = computeHash ? MessageDigest.getInstance("SHA-256") : null;
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = assets.open(assetPath);
             OutputStream out = new FileOutputStream(dest)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (digest != null) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        if (digest == null) {
            return null;
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static boolean tryStreamExtract(AssetManager assets, String asset, File prefix,
                                            String expectedSha256, int expectedSymlinkCount) {
        if (!new File(EnvPaths.TOYBOX).isFile()) {
            return false;
        }
        try {
            MessageDigest digest = expectedSha256 != null ? MessageDigest.getInstance("SHA-256") : null;
            try (InputStream raw = assets.open(asset);
                 java.io.PushbackInputStream pb = new java.io.PushbackInputStream(raw, 2)) {
                byte[] magic = new byte[2];
                int n = IoUtil.readFully(pb, magic);
                boolean gzip = n == 2 && (magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b;
                if (n > 0) {
                    pb.unread(magic, 0, n);
                }
                InputStream stream = digest != null ? new java.security.DigestInputStream(pb, digest) : pb;
                if (!TarRunner.streamToyboxTar(stream, prefix, gzip)) {
                    cleanPrefixExcept(prefix, null);
                    return false;
                }
            }
            if (digest != null) {
                byte[] hash = digest.digest();
                StringBuilder sb = new StringBuilder(hash.length * 2);
                for (byte b : hash) {
                    sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                    sb.append(Character.forDigit(b & 0xF, 16));
                }
                String actual = sb.toString();
                if (!expectedSha256.equals(actual)) {
                    cleanPrefixExcept(prefix, null);
                    throw new IllegalStateException("bootstrap sha256 mismatch: got " + actual
                            + " want " + expectedSha256);
                }
            }
            if (new File(prefix, "bin").isDirectory() && countSymlinks(prefix) >= expectedSymlinkCount) {
                verifyRequiredFiles(prefix, expectedSymlinkCount);
                Log.i(TAG, "bootstrap stream-extracted with toybox tar");
                return true;
            }
            cleanPrefixExcept(prefix, null);
        } catch (IllegalStateException ise) {
            throw ise;
        } catch (Exception e) {
            Log.w(TAG, "stream bootstrap extract fallback to temp file: " + e.getMessage());
            cleanPrefixExcept(prefix, null);
        }
        return false;
    }

    private static boolean isGzip(File file) {
        if (file == null || !file.isFile() || file.length() < 2) {
            return false;
        }
        try (InputStream in = new FileInputStream(file)) {
            int b0 = in.read();
            int b1 = in.read();
            return b0 == 0x1f && b1 == 0x8b;
        } catch (IOException e) {
            Log.w(TAG, "cannot read magic of " + file + ": " + e);
            return false;
        }
    }
}
