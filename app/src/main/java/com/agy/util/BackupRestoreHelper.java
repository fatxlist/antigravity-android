package com.agy.util;

import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.util.Base64;
import android.util.Base64OutputStream;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Scoped ZIP backup/restore for Skills, Conversations, Projects, and non-secret Configs,
 * plus optional GitHub Contents API sync. Strictly excludes credentials and enforces
 * canonical path-traversal checks on extraction.
 */
public final class BackupRestoreHelper {

    private static final int BUFFER_SIZE = 32 * 1024;
    private static final long MAX_PROJECT_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_RESTORE_ENTRIES = 10_000;
    private static final long MAX_RESTORE_ENTRY_BYTES = 64L * 1024L * 1024L;
    private static final long MAX_RESTORE_TOTAL_BYTES = MAX_PROJECT_BYTES;
    private static final long MAX_GITHUB_SYNC_BYTES = 24L * 1024L * 1024L;
    private static final String GITHUB_SYNC_FILE = "sync-github.json";

    private static final Set<String> EXCLUDED_SECRET_NAMES = new HashSet<>(Arrays.asList(
            "oauth_token.json",
            "oauth_creds.json",
            "jetski-standalone-oauth-token",
            "jetski-standalone-oauth-token-unified",
            "jetski-standalone-oauth-token-unified-session",
            "agy-account-vault.json",
            ".agy_external_models.json",
            ".agy_external_slots.json",
            "gateway.token",
            "core.state.json",
            "approvals.json",
            "sync-github.json",
            "plugin-secrets.json",
            "plugin_secrets.json",
            "credentials.json",
            "credential-user-scope",
            ".env",
            ".env.local",
            ".npmrc",
            ".netrc"
    ));

    private BackupRestoreHelper() {
    }

    public static JSONObject getInventory(Context context) {
        return getInventory(context != null ? context.getFilesDir() : null, defaultProjectsDir(context));
    }

    public static JSONObject getInventory(File filesDir, File projectsDir) {
        JSONObject res = new JSONObject();
        try {
            int skillsCount = countSkills(filesDir);
            int convCount = countConversations(filesDir);
            int projCount = countFiles(projectsDir, 2000);
            res.put("ok", true);
            res.put("skillsCount", skillsCount);
            res.put("conversationsCount", convCount);
            res.put("projectsCount", projCount);
            res.put("projectsDir", projectsDir != null ? projectsDir.getAbsolutePath() : "");
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return res;
    }

    public static JSONObject exportBackup(Context context, Uri destUri, String scopesCsv) {
        if (context == null || destUri == null) {
            return errorJson("missing_destination");
        }
        try (OutputStream os = context.getContentResolver().openOutputStream(destUri)) {
            if (os == null) {
                return errorJson("cannot_open_output_stream");
            }
            return exportBackupToStream(context.getFilesDir(), defaultProjectsDir(context), os, scopesCsv);
        } catch (Exception e) {
            return errorJson("export_failed: " + e.getMessage());
        }
    }

    /** Pure-JVM testable scoped ZIP exporter. Never writes secret token files. */
    public static JSONObject exportBackupToStream(File filesDir, File projectsDir,
                                                  OutputStream os, String scopesCsv) {
        if (filesDir == null || os == null) {
            return errorJson("invalid_arguments");
        }
        Set<String> scopes = parseScopes(scopesCsv);
        int[] fileCount = new int[]{0};
        long[] totalBytes = new long[]{0L};
        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(os, BUFFER_SIZE))) {
            zos.setLevel(Deflater.DEFAULT_COMPRESSION);

            if (scopes.contains("skills")) {
                addTree(zos, new File(filesDir, ".gemini/config/skills"), "skills/config/", fileCount, totalBytes, MAX_PROJECT_BYTES);
                addTree(zos, new File(filesDir, ".gemini/skills"), "skills/user/", fileCount, totalBytes, MAX_PROJECT_BYTES);
                addTree(zos, new File(filesDir, ".agents/skills"), "skills/agents/", fileCount, totalBytes, MAX_PROJECT_BYTES);
            }
            if (scopes.contains("conversations")) {
                addTree(zos, new File(filesDir, ".gemini/antigravity-app/conversations"), "conversations/db/", fileCount, totalBytes, MAX_PROJECT_BYTES);
                addTree(zos, new File(filesDir, ".gemini/antigravity-app/brain"), "conversations/brain/", fileCount, totalBytes, MAX_PROJECT_BYTES);
            }
            if (scopes.contains("configs")) {
                addSingleIfSafe(zos, new File(filesDir, ".gemini/config/mcp_config.json"), "configs/mcp_config.json", fileCount, totalBytes);
                addSingleIfSafe(zos, new File(filesDir, ".gemini/config/AGENTS.md"), "configs/AGENTS.md", fileCount, totalBytes);
                addSingleIfSafe(zos, new File(filesDir, ".gemini/antigravity-app/mcp_config.json"), "configs/app_mcp_config.json", fileCount, totalBytes);
                addTree(zos, new File(filesDir, ".gemini/config/plugins"), "configs/plugins/", fileCount, totalBytes, MAX_PROJECT_BYTES);
            }
            if (scopes.contains("projects") && projectsDir != null && projectsDir.isDirectory()) {
                addTree(zos, projectsDir, "projects/", fileCount, totalBytes, MAX_PROJECT_BYTES);
            }

            JSONObject meta = new JSONObject();
            meta.put("format", 1);
            meta.put("createdAtMs", System.currentTimeMillis());
            meta.put("fileCount", fileCount[0]);
            meta.put("scopes", scopesCsv != null ? scopesCsv : "");
            ZipEntry metaEntry = new ZipEntry("backup_manifest.json");
            zos.putNextEntry(metaEntry);
            zos.write(meta.toString(2).getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.finish();

            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("fileCount", fileCount[0]);
            ok.put("bytes", totalBytes[0]);
            return ok;
        } catch (Exception e) {
            return errorJson("backup_write_failed: " + e.getMessage());
        }
    }

    public static JSONObject importBackup(Context context, Uri srcUri) {
        if (context == null || srcUri == null) {
            return errorJson("missing_source");
        }
        try (InputStream is = context.getContentResolver().openInputStream(srcUri)) {
            if (is == null) {
                return errorJson("cannot_open_input_stream");
            }
            return importBackupFromStream(context.getFilesDir(), defaultProjectsDir(context), is);
        } catch (Exception e) {
            return errorJson("import_failed: " + e.getMessage());
        }
    }

    /** Pure-JVM testable ZIP importer with strict Zip-Slip & secret-exclusion guards. */
    public static JSONObject importBackupFromStream(File filesDir, File projectsDir, InputStream is) {
        if (filesDir == null || is == null) {
            return errorJson("invalid_arguments");
        }
        int restored = 0;
        int skipped = 0;
        int entryCount = 0;
        long totalRestoredBytes = 0L;
        byte[] buf = new byte[BUFFER_SIZE];
        try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(is, BUFFER_SIZE))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entryCount > MAX_RESTORE_ENTRIES) {
                    return errorJson("backup_too_many_entries");
                }
                String name = entry.getName();
                if (entry.isDirectory() || name == null || name.isEmpty() || "backup_manifest.json".equals(name)) {
                    zis.closeEntry();
                    continue;
                }
                String norm = name.replace('\\', '/');
                if (norm.startsWith("/") || norm.contains("..") || norm.indexOf('\0') >= 0) {
                    skipped++;
                    zis.closeEntry();
                    continue;
                }
                File target = resolveRestoreTarget(filesDir, projectsDir, norm);
                if (target == null || isExcludedSecret(target.getName())) {
                    skipped++;
                    zis.closeEntry();
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("cannot create dir " + parent);
                }
                File tmp = new File(parent, target.getName() + ".restore.tmp");
                long entryBytes = 0L;
                boolean committed = false;
                try {
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            entryBytes += n;
                            if (entryBytes > MAX_RESTORE_ENTRY_BYTES) {
                                return errorJson("backup_entry_too_large");
                            }
                            totalRestoredBytes += n;
                            if (totalRestoredBytes > MAX_RESTORE_TOTAL_BYTES) {
                                return errorJson("backup_size_limit_exceeded");
                            }
                            fos.write(buf, 0, n);
                        }
                        fos.flush();
                    }
                    if (!tmp.renameTo(target)) {
                        //noinspection ResultOfMethodCallIgnored
                        target.delete();
                        if (!tmp.renameTo(target)) {
                            throw new IOException("cannot commit " + target);
                        }
                    }
                    committed = true;
                } finally {
                    if (!committed) {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                }
                restored++;
                zis.closeEntry();
            }
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("restoredCount", restored);
            ok.put("skippedCount", skipped);
            return ok;
        } catch (Exception e) {
            return errorJson("restore_failed: " + e.getMessage());
        }
    }

    private static File resolveRestoreTarget(File filesDir, File projectsDir, String entryName) throws IOException {
        File root;
        String rel;
        if (entryName.startsWith("skills/config/")) {
            root = new File(filesDir, ".gemini/config/skills");
            rel = entryName.substring("skills/config/".length());
        } else if (entryName.startsWith("skills/user/")) {
            root = new File(filesDir, ".gemini/skills");
            rel = entryName.substring("skills/user/".length());
        } else if (entryName.startsWith("skills/agents/")) {
            root = new File(filesDir, ".agents/skills");
            rel = entryName.substring("skills/agents/".length());
        } else if (entryName.startsWith("conversations/db/")) {
            root = new File(filesDir, ".gemini/antigravity-app/conversations");
            rel = entryName.substring("conversations/db/".length());
        } else if (entryName.startsWith("conversations/brain/")) {
            root = new File(filesDir, ".gemini/antigravity-app/brain");
            rel = entryName.substring("conversations/brain/".length());
        } else if ("configs/mcp_config.json".equals(entryName)) {
            root = new File(filesDir, ".gemini/config");
            rel = "mcp_config.json";
        } else if ("configs/AGENTS.md".equals(entryName)) {
            root = new File(filesDir, ".gemini/config");
            rel = "AGENTS.md";
        } else if ("configs/app_mcp_config.json".equals(entryName)) {
            root = new File(filesDir, ".gemini/antigravity-app");
            rel = "mcp_config.json";
        } else if (entryName.startsWith("configs/plugins/")) {
            root = new File(filesDir, ".gemini/config/plugins");
            rel = entryName.substring("configs/plugins/".length());
        } else if (entryName.startsWith("projects/") && projectsDir != null) {
            root = projectsDir;
            rel = entryName.substring("projects/".length());
        } else {
            return null;
        }
        if (rel.isEmpty()) {
            return null;
        }
        String canonicalRoot = root.getCanonicalPath();
        File candidate = new File(root, rel);
        String canonicalCandidate = candidate.getCanonicalPath();
        if (!canonicalCandidate.startsWith(canonicalRoot + File.separator)) {
            return null;
        }
        return new File(canonicalCandidate);
    }

    public static boolean isExcludedSecret(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return true;
        }
        String lower = fileName.toLowerCase(Locale.US);
        if (EXCLUDED_SECRET_NAMES.contains(lower)) {
            return true;
        }
        if (lower.startsWith(".env.")) {
            return true;
        }
        if (lower.endsWith(".key") || lower.endsWith(".pem") || lower.endsWith(".p12")
                || lower.endsWith(".jks") || lower.endsWith(".keystore")) {
            return true;
        }
        return lower.contains("secret") || lower.contains("token");
    }

    private static void addSingleIfSafe(ZipOutputStream zos, File src, String zipPath,
                                        int[] fileCount, long[] totalBytes) throws IOException {
        if (src == null || !src.isFile() || isExcludedSecret(src.getName())) {
            return;
        }
        writeZipFile(zos, src, zipPath, fileCount, totalBytes);
    }

    private static void addTree(ZipOutputStream zos, File root, String prefix,
                                int[] fileCount, long[] totalBytes, long maxBytes) throws IOException {
        if (root == null || !root.isDirectory()) {
            return;
        }
        addTreeWalk(zos, root, root.getCanonicalPath(), prefix, fileCount, totalBytes, maxBytes);
    }

    private static void addTreeWalk(ZipOutputStream zos, File dir, String rootCanonical, String prefix,
                                    int[] fileCount, long[] totalBytes, long maxBytes) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (totalBytes[0] >= maxBytes) {
                return;
            }
            String name = child.getName();
            if (".git".equals(name) || "node_modules".equals(name) || "__pycache__".equals(name)
                    || ".gradle".equals(name) || isExcludedSecret(name)) {
                continue;
            }
            String canon = child.getCanonicalPath();
            if (!canon.startsWith(rootCanonical + File.separator)) {
                continue;
            }
            String rel = canon.substring(rootCanonical.length() + 1).replace(File.separatorChar, '/');
            if (child.isDirectory()) {
                addTreeWalk(zos, child, rootCanonical, prefix, fileCount, totalBytes, maxBytes);
            } else if (child.isFile()) {
                if (totalBytes[0] + child.length() > maxBytes) {
                    continue;
                }
                writeZipFile(zos, child, prefix + rel, fileCount, totalBytes);
            }
        }
    }

    private static void writeZipFile(ZipOutputStream zos, File file, String entryName,
                                     int[] fileCount, long[] totalBytes) throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        entry.setTime(file.lastModified());
        zos.putNextEntry(entry);
        byte[] buf = new byte[BUFFER_SIZE];
        try (FileInputStream fis = new FileInputStream(file)) {
            int n;
            while ((n = fis.read(buf)) > 0) {
                zos.write(buf, 0, n);
                totalBytes[0] += n;
            }
        }
        zos.closeEntry();
        fileCount[0]++;
    }

    // -------------------------------------------------------------------------
    // Optional GitHub Contents API Sync (PAT stored in 0600, never exposed to JS)
    // -------------------------------------------------------------------------

    private static File githubConfigFile(Context context) {
        return new File(context.getFilesDir(), ".gemini/" + GITHUB_SYNC_FILE);
    }

    public static JSONObject getGitHubSyncStatus(Context context) {
        JSONObject out = new JSONObject();
        try {
            File cfg = githubConfigFile(context);
            if (!cfg.isFile()) {
                out.put("ok", true);
                out.put("configured", false);
                return out;
            }
            JSONObject raw = readJsonFile(cfg);
            String repo = raw.optString("repo", "");
            String tok = raw.optString("token", "");
            out.put("ok", true);
            out.put("configured", !repo.isEmpty() && !tok.isEmpty());
            out.put("repo", repo);
            out.put("branch", raw.optString("branch", "main"));
            out.put("path", raw.optString("path", "antigravity-sync.zip"));
            out.put("lastSyncAtMs", raw.optLong("lastSyncAtMs", 0L));
        } catch (Exception e) {
            return errorJson("sync_status_failed: " + e.getMessage());
        }
        return out;
    }

    public static JSONObject configureGitHubSync(Context context, String repo, String branch,
                                                 String path, String pat) {
        if (context == null) {
            return errorJson("missing_context");
        }
        String cleanRepo = repo != null ? repo.trim() : "";
        if (!cleanRepo.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
            return errorJson("invalid_repo_format");
        }
        String cleanBranch = (branch != null && !branch.trim().isEmpty()) ? branch.trim() : "main";
        String cleanPath = (path != null && !path.trim().isEmpty())
                ? path.trim().replaceAll("^/+", "") : "antigravity-sync.zip";
        String cleanPat = pat != null ? pat.trim() : "";

        try {
            File cfgFile = githubConfigFile(context);
            JSONObject existing = cfgFile.isFile() ? readJsonFile(cfgFile) : new JSONObject();
            if (cleanPat.isEmpty()) {
                cleanPat = existing.optString("token", "");
            }
            if (cleanPat.isEmpty()) {
                return errorJson("missing_token");
            }
            JSONObject next = new JSONObject();
            next.put("repo", cleanRepo);
            next.put("branch", cleanBranch);
            next.put("path", cleanPath);
            next.put("token", cleanPat);
            next.put("lastSyncAtMs", existing.optLong("lastSyncAtMs", 0L));
            writePrivateJson(cfgFile, next);
            return getGitHubSyncStatus(context);
        } catch (Exception e) {
            return errorJson("configure_sync_failed: " + e.getMessage());
        }
    }

    public static JSONObject pushGitHubSync(Context context, String scopesCsv) {
        if (context == null) {
            return errorJson("missing_context");
        }
        try {
            File cfgFile = githubConfigFile(context);
            if (!cfgFile.isFile()) {
                return errorJson("sync_not_configured");
            }
            JSONObject cfg = readJsonFile(cfgFile);
            String repo = cfg.optString("repo", "");
            String branch = cfg.optString("branch", "main");
            String path = cfg.optString("path", "antigravity-sync.zip");
            String tok = cfg.optString("token", "");
            if (repo.isEmpty() || tok.isEmpty()) {
                return errorJson("sync_not_configured");
            }

            File tmpZip = File.createTempFile("agy_gh_sync_", ".zip", context.getCacheDir());
            try {
                JSONObject exp;
                try (FileOutputStream fos = new FileOutputStream(tmpZip)) {
                    exp = exportBackupToStream(
                            context.getFilesDir(), defaultProjectsDir(context), fos,
                            (scopesCsv == null || scopesCsv.trim().isEmpty()) ? "skills,conversations,configs" : scopesCsv);
                }
                if (!exp.optBoolean("ok", false)) {
                    return exp;
                }
                long zipLen = tmpZip.length();
                if (zipLen > MAX_GITHUB_SYNC_BYTES) {
                    return errorJson("sync_payload_too_large");
                }

                String apiUrl = "https://api.github.com/repos/" + repo + "/contents/" + path;
                String existingSha = fetchRemoteSha(apiUrl + "?ref=" + branch, tok);

                StringBuilder header = new StringBuilder();
                header.append("{\"message\":\"chore(sync): update Antigravity backup\",\"branch\":")
                        .append(JSONObject.quote(branch));
                if (existingSha != null && !existingSha.isEmpty()) {
                    header.append(",\"sha\":").append(JSONObject.quote(existingSha));
                }
                header.append(",\"content\":\"");

                HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl).openConnection();
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestMethod("PUT");
                conn.setRequestProperty("Authorization", "Bearer " + tok);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("User-Agent", "Antigravity-Android");
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(BUFFER_SIZE);
                try (OutputStream out = new BufferedOutputStream(conn.getOutputStream(), BUFFER_SIZE);
                     InputStream fis = new BufferedInputStream(new FileInputStream(tmpZip), BUFFER_SIZE)) {
                    out.write(header.toString().getBytes(StandardCharsets.UTF_8));
                    Base64OutputStream b64 = new Base64OutputStream(out, Base64.NO_WRAP | Base64.NO_CLOSE);
                    byte[] buf = new byte[BUFFER_SIZE];
                    int n;
                    while ((n = fis.read(buf)) != -1) {
                        b64.write(buf, 0, n);
                    }
                    b64.flush();
                    out.write("\"}".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                int code = conn.getResponseCode();
                try (InputStream respIn = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream()) {
                    if (respIn != null) {
                        byte[] drain = new byte[4096];
                        while (respIn.read(drain) != -1) {
                        }
                    }
                } catch (Exception ignored) {
                }
                conn.disconnect();
                if (code < 200 || code >= 300) {
                    return errorJson("github_push_http_" + code);
                }

                cfg.put("lastSyncAtMs", System.currentTimeMillis());
                writePrivateJson(cfgFile, cfg);

                JSONObject res = new JSONObject();
                res.put("ok", true);
                res.put("bytes", zipLen);
                res.put("fileCount", exp.optInt("fileCount", 0));
                res.put("lastSyncAtMs", cfg.optLong("lastSyncAtMs", 0L));
                return res;
            } finally {
                tmpZip.delete();
            }
        } catch (Exception e) {
            return errorJson("github_push_failed: " + e.getMessage());
        }
    }

    public static JSONObject pullGitHubSync(Context context) {
        if (context == null) {
            return errorJson("missing_context");
        }
        try {
            File cfgFile = githubConfigFile(context);
            if (!cfgFile.isFile()) {
                return errorJson("sync_not_configured");
            }
            JSONObject cfg = readJsonFile(cfgFile);
            String repo = cfg.optString("repo", "");
            String branch = cfg.optString("branch", "main");
            String path = cfg.optString("path", "antigravity-sync.zip");
            String tok = cfg.optString("token", "");
            if (repo.isEmpty() || tok.isEmpty()) {
                return errorJson("sync_not_configured");
            }

            String apiUrl = "https://api.github.com/repos/" + repo + "/contents/" + path + "?ref=" + branch;
            HttpURLConnection conn = (HttpURLConnection) new URL(apiUrl).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", "Bearer " + tok);
            conn.setRequestProperty("Accept", "application/vnd.github.raw");
            conn.setRequestProperty("User-Agent", "Antigravity-Android");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                conn.disconnect();
                return errorJson("github_pull_http_" + code);
            }
            JSONObject res;
            try (InputStream is = conn.getInputStream()) {
                res = importBackupFromStream(context.getFilesDir(), defaultProjectsDir(context), is);
            } finally {
                conn.disconnect();
            }
            if (res.optBoolean("ok", false)) {
                cfg.put("lastSyncAtMs", System.currentTimeMillis());
                writePrivateJson(cfgFile, cfg);
                res.put("lastSyncAtMs", cfg.optLong("lastSyncAtMs", 0L));
            }
            return res;
        } catch (Exception e) {
            return errorJson("github_pull_failed: " + e.getMessage());
        }
    }

    private static String fetchRemoteSha(String urlStr, String token) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "Antigravity-Android");
            if (conn.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = conn.getInputStream()) {
                String body = IoUtil.readAll(in, "UTF-8");
                return new JSONObject(body).optString("sha", null);
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static JSONObject readJsonFile(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            return new JSONObject(IoUtil.readAll(in, "UTF-8"));
        }
    }

    private static void writePrivateJson(File file, JSONObject obj) throws Exception {
        if (!AtomicFileWriter.writePrivateText(file, obj.toString(2) + "\n")) {
            throw new IOException("cannot write " + file);
        }
    }

    private static Set<String> parseScopes(String scopesCsv) {
        Set<String> set = new HashSet<>();
        if (scopesCsv == null || scopesCsv.trim().isEmpty()) {
            Collections.addAll(set, "skills", "conversations", "configs");
            return set;
        }
        for (String s : scopesCsv.split(",")) {
            String t = s.trim().toLowerCase(Locale.US);
            if (!t.isEmpty()) {
                set.add(t);
            }
        }
        return set;
    }

    private static File defaultProjectsDir(Context context) {
        if (context == null) {
            return null;
        }
        File docs = new File(Environment.getExternalStorageDirectory(), "Documents/Antigravity");
        return docs.isDirectory() ? docs : new File(context.getFilesDir(), "projects");
    }

    private static int countSkills(File filesDir) {
        if (filesDir == null) {
            return 0;
        }
        Set<String> names = new HashSet<>();
        for (String rel : new String[]{".gemini/config/skills", ".gemini/skills", ".agents/skills"}) {
            File d = new File(filesDir, rel);
            File[] list = d.listFiles();
            if (list != null) {
                for (File f : list) {
                    if (f.isDirectory() && !f.getName().startsWith(".")) {
                        names.add(f.getName());
                    }
                }
            }
        }
        return names.size();
    }

    private static int countConversations(File filesDir) {
        if (filesDir == null) {
            return 0;
        }
        File brain = new File(filesDir, ".gemini/antigravity-app/brain");
        File[] list = brain.listFiles();
        if (list == null) {
            return 0;
        }
        int count = 0;
        for (File f : list) {
            if (f.isDirectory() && !f.getName().startsWith(".")) {
                count++;
            }
        }
        return count;
    }

    private static int countFiles(File dir, int cap) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        int[] c = new int[]{0};
        countFilesWalk(dir, c, cap);
        return c[0];
    }

    private static void countFilesWalk(File dir, int[] c, int cap) {
        File[] children = dir.listFiles();
        if (children == null || c[0] >= cap) {
            return;
        }
        for (File f : children) {
            if (c[0] >= cap) {
                return;
            }
            String n = f.getName();
            if (".git".equals(n) || "node_modules".equals(n) || "__pycache__".equals(n)) {
                continue;
            }
            if (f.isDirectory()) {
                countFilesWalk(f, c, cap);
            } else if (f.isFile()) {
                c[0]++;
            }
        }
    }

    private static JSONObject errorJson(String msg) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("ok", false);
            obj.put("error", msg != null ? msg : "unknown_error");
        } catch (Exception ignored) {
        }
        return obj;
    }
}
