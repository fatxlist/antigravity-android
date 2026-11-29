package com.agy.fs;

import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Safely deletes a local project directory on Android storage with strict
 * allowlist/denylist enforcement and no-follow symlink semantics (Java 8 / API 24).
 */
public final class ProjectFolderDeleter {

    private static final String TAG = "ProjectFolderDeleter";
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final int MAX_DELETE_DEPTH = 128;

    private static final Set<String> FORBIDDEN_FILES_SUBTREES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    ".gemini", ".config", ".local", ".cache", ".tmp", ".ssh", ".npm", ".android",
                    "usr", "runtime", "web", "logs", "etc", "cache", "home", "tmp",
                    "bin", "lib", "share", "var", "opt"
            ))
    );

    private static final Set<String> PROTECTED_FILES_CONTAINERS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("projects"))
    );

    private static final Set<String> PROTECTED_EXTERNAL_TOP_LEVEL = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "documents", "download", "downloads", "dcim", "pictures",
                    "music", "movies", "android", "alarms", "notifications",
                    "ringtones", "podcasts", "audiobooks", "recordings", "lost.dir"
            ))
    );

    private ProjectFolderDeleter() {
    }

    /** Result of validating a candidate project folder path before deletion. */
    public static final class ValidationResult {
        public final boolean ok;
        public final File canonicalDir;
        public final String canonicalPath;
        public final String error;

        private ValidationResult(boolean ok, File canonicalDir, String canonicalPath, String error) {
            this.ok = ok;
            this.canonicalDir = canonicalDir;
            this.canonicalPath = canonicalPath != null ? canonicalPath : "";
            this.error = error != null ? error : "";
        }

        static ValidationResult success(File dir, String path) {
            return new ValidationResult(true, dir, path, "");
        }

        static ValidationResult failure(String path, String error) {
            return new ValidationResult(false, null, path, error);
        }
    }

    public static ValidationResult validateTarget(Context context, String rawPath) {
        if (context == null) {
            return ValidationResult.failure("", "Missing application context");
        }
        return validateTarget(context.getFilesDir(), resolveExternalRoots(), rawPath);
    }

    /** Pure-JVM testable validation overload using explicit root directories. */
    public static ValidationResult validateTarget(File filesDir, File externalRoot, String rawPath) {
        String[] extRoots = externalRoot != null
                ? new String[]{safeCanonicalPath(externalRoot)}
                : new String[0];
        return validateTarget(filesDir, extRoots, rawPath);
    }

    private static ValidationResult validateTarget(File filesDir, String[] externalRoots, String rawPath) {
        String normalized = normalizeLocalPath(rawPath);
        if (normalized == null) {
            return ValidationResult.failure("", "Invalid or non-local project path");
        }

        File rawFile = new File(normalized);
        if (isSymlink(rawFile)) {
            return ValidationResult.failure(normalized, "Refusing to delete symbolic link");
        }
        if (!rawFile.exists()) {
            return ValidationResult.failure(normalized, "Project folder does not exist");
        }
        if (!rawFile.isDirectory()) {
            return ValidationResult.failure(normalized, "Target path is not a directory");
        }

        final File canonicalDir;
        final String canonicalPath;
        try {
            canonicalDir = rawFile.getCanonicalFile();
            canonicalPath = canonicalDir.getPath();
        } catch (IOException e) {
            return ValidationResult.failure(normalized, "Failed to canonicalize path");
        }

        if (!canonicalDir.exists() || !canonicalDir.isDirectory()) {
            return ValidationResult.failure(canonicalPath, "Canonical target is not an existing directory");
        }
        if (isSymlink(canonicalDir)) {
            return ValidationResult.failure(canonicalPath, "Refusing to delete symbolic link");
        }

        if (isAllowedInFilesDir(filesDir, canonicalPath)) {
            return ValidationResult.success(canonicalDir, canonicalPath);
        }
        if (isAllowedInExternalStorage(externalRoots, canonicalPath)) {
            return ValidationResult.success(canonicalDir, canonicalPath);
        }
        return ValidationResult.failure(canonicalPath, "Refusing to delete protected or out-of-scope directory");
    }

    public static String deleteProjectFolder(Context context, String rawPath) {
        ValidationResult validation = validateTarget(context, rawPath);
        if (!validation.ok) {
            return buildJson(false, validation.canonicalPath, validation.error);
        }
        return deleteValidatedDirectory(validation.canonicalDir, validation.canonicalPath);
    }

    /** Pure-JVM testable deletion overload using explicit root directories. */
    public static String deleteProjectFolder(File filesDir, File externalRoot, String rawPath) {
        ValidationResult validation = validateTarget(filesDir, externalRoot, rawPath);
        if (!validation.ok) {
            return buildJson(false, validation.canonicalPath, validation.error);
        }
        return deleteValidatedDirectory(validation.canonicalDir, validation.canonicalPath);
    }

    public static String deleteValidatedDirectory(File canonicalDir, String canonicalPath) {
        if (canonicalDir == null) {
            return buildJson(false, canonicalPath, "Missing target directory");
        }
        try {
            boolean deleted = deleteRecursivelyNoFollow(canonicalDir, 0);
            if (!deleted && canonicalDir.exists()) {
                return buildJson(false, canonicalPath, "Failed to delete project folder completely");
            }
            return buildJson(true, canonicalPath, "");
        } catch (Throwable t) {
            Log.e(TAG, "Error deleting project folder: " + canonicalPath, t);
            return buildJson(false, canonicalPath, "Error deleting project folder: " + t.getMessage());
        }
    }

    /** Builds a consistent JSON response string {@code {ok, path, error}}. */
    public static String buildJson(boolean ok, String path, String error) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", ok);
            obj.put("path", path != null ? path : "");
            obj.put("error", error != null ? error : "");
        } catch (Exception ignored) {
            return "{\"ok\":false,\"path\":\"\",\"error\":\"JSON serialization error\"}";
        }
        return obj.toString();
    }

    static String normalizeLocalPath(String rawPath) {
        if (rawPath == null) {
            return null;
        }
        String s = rawPath.trim();
        if (s.isEmpty() || s.indexOf('\0') >= 0) {
            return null;
        }

        int schemeIdx = s.indexOf("://");
        if (schemeIdx >= 0) {
            String scheme = s.substring(0, schemeIdx).toLowerCase(Locale.US);
            if (!"file".equals(scheme)) {
                return null;
            }
            s = s.substring(schemeIdx + 3);
            if (s.regionMatches(true, 0, "localhost/", 0, 10)) {
                s = s.substring(9);
            }
            if (!s.startsWith("/")) {
                return null;
            }
            int q = s.indexOf('?');
            if (q >= 0) {
                s = s.substring(0, q);
            }
            int hash = s.indexOf('#');
            if (hash >= 0) {
                s = s.substring(0, hash);
            }
            s = decodePercentUtf8(s);
            if (s == null || s.indexOf('\0') >= 0) {
                return null;
            }
        }

        if (!s.startsWith("/")) {
            return null;
        }
        String[] segs = s.split("/");
        for (int i = 0; i < segs.length; i++) {
            if ("..".equals(segs[i]) || ".".equals(segs[i])) {
                return null;
            }
        }
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String decodePercentUtf8(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%') {
                if (i + 2 >= len) {
                    return null;
                }
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    return null;
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] bytes = String.valueOf(c).getBytes(UTF_8);
                out.write(bytes, 0, bytes.length);
            }
        }
        return new String(out.toByteArray(), UTF_8);
    }

    private static boolean isAllowedInFilesDir(File filesDir, String canonicalPath) {
        if (filesDir == null) {
            return false;
        }
        String rootPath = safeCanonicalPath(filesDir);
        if (rootPath == null || rootPath.isEmpty()) {
            return false;
        }
        String prefix = rootPath.endsWith("/") ? rootPath : (rootPath + "/");
        if (!canonicalPath.startsWith(prefix)) {
            return false;
        }
        String rel = canonicalPath.substring(prefix.length());
        if (rel.isEmpty()) {
            return false;
        }
        String[] segments = rel.split("/");
        if (segments.length == 0 || segments[0].isEmpty()) {
            return false;
        }
        String first = segments[0];
        String firstLower = first.toLowerCase(Locale.US);
        if (first.startsWith(".") || FORBIDDEN_FILES_SUBTREES.contains(firstLower)) {
            return false;
        }
        if (PROTECTED_FILES_CONTAINERS.contains(firstLower) && segments.length < 2) {
            return false;
        }
        return true;
    }

    private static boolean isAllowedInExternalStorage(String[] candidates, String canonicalPath) {
        if (candidates == null) {
            return false;
        }
        for (int i = 0; i < candidates.length; i++) {
            String rootPath = candidates[i];
            if (rootPath == null || rootPath.isEmpty()) {
                continue;
            }
            String prefix = rootPath.endsWith("/") ? rootPath : (rootPath + "/");
            if (!canonicalPath.startsWith(prefix)) {
                continue;
            }
            String rel = canonicalPath.substring(prefix.length());
            if (rel.isEmpty()) {
                return false;
            }
            String[] segments = rel.split("/");
            if (segments.length == 0 || segments[0].isEmpty()) {
                return false;
            }
            String first = segments[0];
            String firstLower = first.toLowerCase(Locale.US);
            if (first.startsWith(".") || "android".equals(firstLower)) {
                return false;
            }
            if (segments.length == 1 && PROTECTED_EXTERNAL_TOP_LEVEL.contains(firstLower)) {
                return false;
            }
            return true;
        }
        return false;
    }

    private static String[] resolveExternalRoots() {
        String extDir = null;
        try {
            File dir = Environment.getExternalStorageDirectory();
            if (dir != null) {
                extDir = dir.getCanonicalPath();
            }
        } catch (Throwable ignored) {
        }
        String emulated = safeCanonicalPath(new File("/storage/emulated/0"));
        if (extDir != null && !extDir.equals(emulated)) {
            return new String[]{extDir, emulated};
        }
        return emulated != null ? new String[]{emulated} : new String[0];
    }

    private static String safeCanonicalPath(File file) {
        if (file == null) {
            return null;
        }
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    /**
     * Checks whether {@code file} is a POSIX symbolic link without following it.
     * Uses {@link Os#lstat(String)}, falling back to NIO {@link Files#isSymbolicLink}.
     */
    static boolean isSymlink(File file) {
        if (file == null) {
            return false;
        }
        try {
            StructStat st = Os.lstat(file.getAbsolutePath());
            if (st != null) {
                return OsConstants.S_ISLNK(st.st_mode);
            }
        } catch (Throwable ignored) {
        }
        try {
            return Files.isSymbolicLink(file.toPath());
        } catch (Throwable ignored) {
        }
        try {
            File parent = file.getParentFile();
            File canonParent = parent != null ? parent.getCanonicalFile() : null;
            File expected = canonParent != null ? new File(canonParent, file.getName()) : file;
            return !expected.getCanonicalFile().equals(expected.getAbsoluteFile());
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean deleteRecursivelyNoFollow(File node, int depth) {
        if (node == null || depth > MAX_DELETE_DEPTH) {
            return false;
        }
        if (isSymlink(node)) {
            return node.delete();
        }
        if (node.isDirectory()) {
            File[] children = node.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    if (!deleteRecursivelyNoFollow(children[i], depth + 1)) {
                        return false;
                    }
                }
            }
        }
        return node.delete();
    }
}
