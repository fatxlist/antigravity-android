package com.agy.util;

import android.system.Os;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Writes files atomically (sibling temp file + rename) so readers see all or nothing. */
public final class AtomicFileWriter {

    private AtomicFileWriter() {
    }

    /** Text write via a unique sibling temp file then atomic rename. */
    public static boolean writeText(File target, String content) {
        return writeTextInternal(target, content, false);
    }

    /** Text write enforcing 0600 permissions on the temp file before writing sensitive data. */
    public static boolean writePrivateText(File target, String content) {
        return writeTextInternal(target, content, true);
    }

    private static boolean writeTextInternal(File target, String content, boolean privateOnly) {
        if (target == null || content == null) {
            return false;
        }
        File dir = target.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile(target.getName() + ".", ".tmp", dir);
            if (privateOnly) {
                enforcePrivatePermissions(tmp);
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(content.getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (!atomicReplace(tmp, target)) {
                IoUtil.deleteQuietly(tmp);
                return false;
            }
            if (privateOnly) {
                enforcePrivatePermissions(target);
            }
            return true;
        } catch (Exception e) {
            IoUtil.deleteQuietly(tmp);
            return false;
        }
    }

    /**
     * Byte write used by the prefix rewriters: temp file, preserve permissions,
     * atomic rename over. Returns true when the bytes landed.
     */
    public static boolean writeBytes(File file, byte[] data) {
        return writeBytesInternal(file, data, true);
    }

    public static boolean writeBytesNoSync(File file, byte[] data) {
        return writeBytesInternal(file, data, false);
    }

    private static boolean writeBytesInternal(File file, byte[] data, boolean sync) {
        if (file == null || data == null) {
            return false;
        }
        File dir = file.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File tmp = null;
        try {
            tmp = File.createTempFile(file.getName() + ".", ".tmp", dir);
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.flush();
                if (sync) {
                    out.getFD().sync();
                }
            }
            try {
                FileModeUtil.copyPermissions(file, tmp);
            } catch (Throwable ignored) {
            }
            if (!atomicReplace(tmp, file)) {
                IoUtil.deleteQuietly(tmp);
                return false;
            }
            return true;
        } catch (Exception e) {
            IoUtil.deleteQuietly(tmp);
            return false;
        }
    }

    private static boolean atomicReplace(File tmp, File target) {
        if (tmp.renameTo(target)) {
            return true;
        }
        try {
            Os.rename(tmp.getAbsolutePath(), target.getAbsolutePath());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void enforcePrivatePermissions(File file) {
        try {
            Os.chmod(file.getAbsolutePath(), 0600);
            return;
        } catch (Throwable ignored) {
        }
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
    }
}
