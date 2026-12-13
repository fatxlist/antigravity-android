package com.agy.util;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Imports and exports Antigravity chats (conversations/, brain/, annotations/),
 * skills, MCP configs, rules, GEMINI.md, MEMORY.md, and settings.json.
 */
public final class ChatTransferManager {

    private static final String TAG = "ChatTransferManager";
    public static final String SHARED_SYNC_DIR = "/storage/emulated/0/AntigravitySync";
    private static final String[] CORE_SUBDIRS = {
            "conversations", "brain", "annotations", "mcp", "skills", "rules", "knowledge", "workflows"
    };
    private static final String[] AGENT_MIRROR_SUBDIRS = {"skills", "rules"};
    private static final String[] CORE_FILES = {
            "settings.json", "mcp_config.json", "conversation_summaries.db", "jetbox_summaries_proto.pb"
    };
    private static final String[] GEMINI_ROOT_FILES = {"GEMINI.md", "MEMORY.md"};

    private ChatTransferManager() {
    }

    public static File getChatRoot(Context context) {
        return new File(context.getFilesDir(), ".gemini/antigravity-app");
    }

    public static String autoSyncFromTermuxBridge(Context context) {
        File syncDir = new File(SHARED_SYNC_DIR);
        if (!syncDir.isDirectory()) {
            try {
                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("imported", 0);
                res.put("skipped", 0);
                res.put("mode", "termux-sync");
                res.put("missing", true);
                return res.toString();
            } catch (Throwable t) {
                return "{\"ok\":true,\"imported\":0,\"mode\":\"termux-sync\",\"missing\":true}";
            }
        }
        String raw = importFromFolder(context, syncDir);
        try {
            JSONObject obj = new JSONObject(raw);
            obj.put("mode", "termux-sync");
            return obj.toString();
        } catch (Throwable t) {
            return raw;
        }
    }

    public static String importFromFolder(Context context, File srcDir) {
        JSONObject res = new JSONObject();
        try {
            if (srcDir == null || !srcDir.isDirectory()) {
                res.put("ok", false);
                res.put("error", "Unable to read the selected folder.");
                return res.toString();
            }
            File targetRoot = getChatRoot(context);
            if (!targetRoot.exists()) {
                targetRoot.mkdirs();
            }
            File geminiRoot = new File(context.getFilesDir(), ".gemini");
            File agentsRoot = new File(context.getFilesDir(), ".agents");
            int[] counts = new int[]{0, 0}; // [imported, skipped]

            for (String sub : CORE_SUBDIRS) {
                File subSrc = new File(srcDir, sub);
                if (subSrc.isDirectory()) {
                    copyDirMerge(subSrc, new File(targetRoot, sub), counts);
                }
            }

            // Mirror skills/ and rules/ into .agents/ as well for global discovery.
            for (String sub : AGENT_MIRROR_SUBDIRS) {
                File subSrc = new File(srcDir, sub);
                if (subSrc.isDirectory()) {
                    copyDirMerge(subSrc, new File(agentsRoot, sub), new int[]{0, 0});
                }
            }

            for (String fname : CORE_FILES) {
                File f = new File(srcDir, fname);
                if (f.isFile()) {
                    if ("conversation_summaries.db".equals(fname)) {
                        new File(targetRoot, "conversation_summaries.db-wal").delete();
                        new File(targetRoot, "conversation_summaries.db-shm").delete();
                    }
                    copyFileIfNewer(f, new File(targetRoot, fname), counts);
                }
            }

            for (String fname : GEMINI_ROOT_FILES) {
                File f = new File(srcDir, fname);
                if (f.isFile()) {
                    copyFileIfNewer(f, new File(geminiRoot, fname), counts);
                }
            }

            // Support picking a conversations/ folder directly containing .db / .pb files.
            File[] directFiles = srcDir.listFiles();
            if (directFiles != null) {
                File convDest = new File(targetRoot, "conversations");
                for (File f : directFiles) {
                    if (f.isFile() && isChatFile(f.getName())) {
                        if (!convDest.exists()) {
                            convDest.mkdirs();
                        }
                        copyFileSkipExisting(f, new File(convDest, f.getName()), counts);
                    }
                }
            }

            res.put("ok", true);
            res.put("imported", counts[0]);
            res.put("skipped", counts[1]);
            res.put("mode", "folder");
            return res.toString();
        } catch (Throwable t) {
            Log.e(TAG, "importFromFolder failed", t);
            return errorJson(t.getMessage());
        }
    }

    public static String importFromUri(Context context, Uri uri) {
        JSONObject res = new JSONObject();
        try {
            if (uri == null) {
                return errorJson("No file selected.");
            }
            String name = resolveDisplayName(context.getContentResolver(), uri);
            if (name == null || name.trim().isEmpty()) {
                name = "imported_chat.db";
            }
            String lower = name.toLowerCase(Locale.US);
            File targetRoot = getChatRoot(context);
            File geminiRoot = new File(context.getFilesDir(), ".gemini");
            if (!targetRoot.exists()) {
                targetRoot.mkdirs();
            }
            int[] counts = new int[]{0, 0};

            if (lower.endsWith(".zip")) {
                String canonicalTarget = targetRoot.getCanonicalPath() + File.separator;
                String canonicalGemini = geminiRoot.getCanonicalPath() + File.separator;
                try (InputStream raw = context.getContentResolver().openInputStream(uri);
                     ZipInputStream zis = new ZipInputStream(new BufferedInputStream(raw))) {
                    ZipEntry entry;
                    byte[] buf = new byte[16384];
                    while ((entry = zis.getNextEntry()) != null) {
                        if (entry.isDirectory()) {
                            continue;
                        }
                        String rel = entry.getName().replace('\\', '/');
                        while (rel.startsWith("/")) {
                            rel = rel.substring(1);
                        }
                        if (rel.isEmpty()) {
                            continue;
                        }
                        File dest;
                        String expectedPrefix = canonicalTarget;
                        if (startsWithCoreSubdir(rel) || isCoreRootFile(rel)) {
                            dest = new File(targetRoot, rel);
                        } else if (isGeminiRootFile(rel)) {
                            dest = new File(geminiRoot, rel);
                            expectedPrefix = canonicalGemini;
                        } else if (!rel.contains("/") && isChatFile(rel)) {
                            dest = new File(new File(targetRoot, "conversations"), rel);
                        } else {
                            continue;
                        }
                        String canonicalDest = dest.getCanonicalPath();
                        if (!canonicalDest.startsWith(expectedPrefix)) {
                            Log.w(TAG, "Blocked zip-slip entry: " + rel);
                            continue;
                        }
                        if (dest.exists() && dest.length() > 0) {
                            counts[1]++;
                            continue;
                        }
                        File parent = dest.getParentFile();
                        if (parent != null && !parent.exists()) {
                            parent.mkdirs();
                        }
                        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                            int len;
                            while ((len = zis.read(buf)) > 0) {
                                out.write(buf, 0, len);
                            }
                        }
                        counts[0]++;
                    }
                }
            } else if (isChatFile(lower)) {
                String safeName = new File(name).getName();
                File convDest = new File(targetRoot, "conversations");
                if (!convDest.exists()) {
                    convDest.mkdirs();
                }
                File dest = new File(convDest, safeName);
                if (dest.exists() && dest.length() > 0) {
                    counts[1]++;
                } else {
                    try (InputStream in = context.getContentResolver().openInputStream(uri);
                         OutputStream out = new BufferedOutputStream(new FileOutputStream(dest))) {
                        byte[] buf = new byte[16384];
                        int len;
                        while ((len = in.read(buf)) > 0) {
                            out.write(buf, 0, len);
                        }
                    }
                    counts[0]++;
                }
            } else {
                return errorJson("Unsupported file type (choose .zip, .db, or .pb).");
            }

            res.put("ok", true);
            res.put("imported", counts[0]);
            res.put("skipped", counts[1]);
            res.put("mode", "file");
            return res.toString();
        } catch (Throwable t) {
            Log.e(TAG, "importFromUri failed", t);
            return errorJson(t.getMessage());
        }
    }

    public static String exportToZip(Context context) {
        JSONObject res = new JSONObject();
        try {
            File targetRoot = getChatRoot(context);
            File geminiRoot = new File(context.getFilesDir(), ".gemini");
            File dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            if (dlDir == null || (!dlDir.exists() && !dlDir.mkdirs())) {
                dlDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            }
            if (dlDir == null) {
                return errorJson("Unable to access Downloads folder.");
            }
            if (!dlDir.exists()) {
                dlDir.mkdirs();
            }
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File outZip = new File(dlDir, "antigravity-chats-" + stamp + ".zip");
            int[] fileCount = new int[]{0};

            try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outZip)))) {
                for (String sub : CORE_SUBDIRS) {
                    File subDir = new File(targetRoot, sub);
                    if (subDir.isDirectory()) {
                        zipDir(subDir, sub, zos, fileCount);
                    }
                }
                for (String fname : CORE_FILES) {
                    File f = new File(targetRoot, fname);
                    if (f.isFile()) {
                        zipSingleFile(f, fname, zos, fileCount);
                    }
                }
                for (String fname : GEMINI_ROOT_FILES) {
                    File f = new File(geminiRoot, fname);
                    if (f.isFile()) {
                        zipSingleFile(f, fname, zos, fileCount);
                    }
                }
            }

            res.put("ok", true);
            res.put("path", outZip.getAbsolutePath());
            res.put("files", fileCount[0]);
            res.put("mode", "export");
            return res.toString();
        } catch (Throwable t) {
            Log.e(TAG, "exportToZip failed", t);
            return errorJson(t.getMessage());
        }
    }

    private static boolean startsWithCoreSubdir(String rel) {
        for (String sub : CORE_SUBDIRS) {
            if (rel.startsWith(sub + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCoreRootFile(String rel) {
        for (String f : CORE_FILES) {
            if (f.equals(rel)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGeminiRootFile(String rel) {
        for (String f : GEMINI_ROOT_FILES) {
            if (f.equals(rel)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isChatFile(String name) {
        String lower = name.toLowerCase(Locale.US);
        return lower.endsWith(".db") || lower.endsWith(".pb");
    }

    private static void copyDirMerge(File src, File dst, int[] counts) throws Exception {
        if (!dst.exists()) {
            dst.mkdirs();
        }
        File[] children = src.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            File target = new File(dst, child.getName());
            if (child.isDirectory()) {
                copyDirMerge(child, target, counts);
            } else if (child.isFile()) {
                copyFileSkipExisting(child, target, counts);
            }
        }
    }

    private static void copyFileSkipExisting(File src, File dst, int[] counts) throws Exception {
        if (dst.exists() && dst.length() > 0) {
            counts[1]++;
            return;
        }
        copyRaw(src, dst);
        counts[0]++;
    }

    private static void copyFileIfNewer(File src, File dst, int[] counts) throws Exception {
        if (dst.exists() && dst.length() == src.length() && dst.lastModified() >= src.lastModified()) {
            counts[1]++;
            return;
        }
        copyRaw(src, dst);
        counts[0]++;
    }

    private static void copyRaw(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
            byte[] buf = new byte[16384];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
        }
    }

    private static void zipDir(File dir, String base, ZipOutputStream zos, int[] count) throws Exception {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            String entryName = base + "/" + f.getName();
            if (f.isDirectory()) {
                zipDir(f, entryName, zos, count);
            } else if (f.isFile()) {
                zipSingleFile(f, entryName, zos, count);
            }
        }
    }

    private static void zipSingleFile(File f, String entryName, ZipOutputStream zos, int[] count) throws Exception {
        byte[] buf = new byte[16384];
        zos.putNextEntry(new ZipEntry(entryName));
        try (InputStream in = new BufferedInputStream(new FileInputStream(f))) {
            int len;
            while ((len = in.read(buf)) > 0) {
                zos.write(buf, 0, len);
            }
        }
        zos.closeEntry();
        count[0]++;
    }

    private static String resolveDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Throwable ignored) {
        }
        return uri.getLastPathSegment();
    }

    private static String errorJson(String msg) {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", false);
            obj.put("error", msg == null ? "Unknown error" : msg);
            return obj.toString();
        } catch (Throwable ignored) {
            return "{\"ok\":false,\"error\":\"error\"}";
        }
    }
}
