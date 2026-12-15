package com.agy;

import com.agy.core.OpenUrlWatcher;
import com.agy.log.CrashRecorder;
import com.agy.oauth.AccountVaultStore;
import com.agy.oauth.GitHubDeviceAuth;
import com.agy.oauth.GoogleOAuthUrlRewriter;
import com.agy.oauth.OAuthTokenStore;
import com.agy.runtime.CoreInstaller;
import com.agy.util.AppFileProvider;
import com.agy.util.BackupRestoreHelper;
import com.agy.util.DocumentsContractHelper;
import com.agy.util.SafPathResolver;
import com.agy.util.SensitiveDataRedactor;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import static com.agy.TestSupport.*;

/** Pure JVM unit tests (SecurityAndStorageTests). */
final class SecurityAndStorageTests {

    private SecurityAndStorageTests() {
    }

    static void runAll() throws Exception {
        testOAuthTokenStore();
        testAppFileProviderDenyList();
        testDocumentsContractHelper();
        testSensitiveDataRedactor();
        testAccountVaultStore();
        testSlottedTokenAndEmailIntegrity();
        testSafPathResolver();
        testPhase5MultiAccountAndBackup();
        testPhase2OAuthAndUrlFilters();
        testPhase4QuotaDashboardAndSafeDelete();
        testExternalModelStoreAndSecurity();
        testCrashRecorderPrune();
    }

    private static void testOAuthTokenStore() {
        check("null text is blank", OAuthTokenStore.isNullOrBlankToken(null));
        check("empty text is blank", OAuthTokenStore.isNullOrBlankToken("   "));
        check("missing token field is blank", OAuthTokenStore.isNullOrBlankToken("{\"ok\":true}"));
        check("null json value is blank", OAuthTokenStore.isNullOrBlankToken("{\"token\": null}"));
        check("empty string json value is blank", OAuthTokenStore.isNullOrBlankToken("{\"token\": \"\"}"));
        check("real token is accepted", !OAuthTokenStore.isNullOrBlankToken("{\"token\": \"ya29.abc\"}"));
    }

    private static void testAppFileProviderDenyList() {
        String files = "/data/user/0/com.agy/files";
        String cache = "/data/user/0/com.agy/cache";
        String ext = "/storage/emulated/0";
        String[] roots = new String[]{files, cache, ext};

        check("allow workspace file", AppFileProvider.isAllowedPath(files + "/workspace/app.py", files, roots));
        check("allow cache file", AppFileProvider.isAllowedPath(cache + "/tmp.txt", files, roots));
        check("allow external storage file", AppFileProvider.isAllowedPath(ext + "/Download/report.txt", files, roots));

        check("deny .gemini dir", !AppFileProvider.isAllowedPath(files + "/.gemini", files, roots));
        check("deny .gemini nested", !AppFileProvider.isAllowedPath(files + "/.gemini/antigravity/oauth_creds.json", files, roots));
        check("deny gateway.token", !AppFileProvider.isAllowedPath(files + "/logs/gateway.token", files, roots));
        check("deny core.state.json", !AppFileProvider.isAllowedPath(files + "/logs/core.state.json", files, roots));
        check("deny approvals.json", !AppFileProvider.isAllowedPath(files + "/logs/approvals.json", files, roots));
        check("deny shared_prefs", !AppFileProvider.isAllowedPath("/data/user/0/com.agy/shared_prefs/agy_prefs.xml", files, roots));
        check("deny databases", !AppFileProvider.isAllowedPath("/data/user/0/com.agy/databases/main.db", files, roots));
        check("deny outside root", !AppFileProvider.isAllowedPath("/data/user/0/other.app/files/x", files, roots));
        check("allow non-sensitive log file", AppFileProvider.isAllowedPath(files + "/logs/core.log", files, roots));
    }

    private static void testDocumentsContractHelper() {
        String primary = "/storage/emulated/0";
        checkEquals("primary subfolder",
                "/storage/emulated/0/Documents/proj",
                DocumentsContractHelper.resolveDocumentId("com.android.externalstorage.documents", "primary:Documents/proj", primary));
        checkEquals("primary root",
                "/storage/emulated/0",
                DocumentsContractHelper.resolveDocumentId("com.android.externalstorage.documents", "primary:", primary));
        checkEquals("raw path",
                "/storage/emulated/0/Download/repo",
                DocumentsContractHelper.resolveDocumentId("com.android.providers.downloads.documents", "raw:/storage/emulated/0/Download/repo", primary));
        checkEquals("home volume",
                "/storage/emulated/0/Documents/Notes",
                DocumentsContractHelper.resolveDocumentId("com.android.externalstorage.documents", "home:Notes", primary));
        checkEquals("external sd volume",
                "/storage/1234-5678/Work",
                DocumentsContractHelper.resolveDocumentId("com.android.externalstorage.documents", "1234-5678:Work", primary));
        checkEquals("downloads root",
                "/storage/emulated/0/Download",
                DocumentsContractHelper.resolveDocumentId("com.android.providers.downloads.documents", "downloads", primary));
        check("opaque msd downloads id returns null",
                DocumentsContractHelper.resolveDocumentId("com.android.providers.downloads.documents", "msd:42", primary) == null);
        check("opaque numeric downloads id returns null",
                DocumentsContractHelper.resolveDocumentId("com.android.providers.downloads.documents", "12345", primary) == null);
    }

    private static void testSensitiveDataRedactor() {
        checkEquals("redactLine null", null, SensitiveDataRedactor.redactLine(null));
        checkEquals("redactLine empty", "", SensitiveDataRedactor.redactLine(""));
        String clean = "2026-11-27 INFO core ready on port 45157";
        check("redactLine fast-path returns exact identity on clean log",
                SensitiveDataRedactor.redactLine(clean) == clean);
        checkEquals("redactLine secret field",
                "csrf_token=<redacted>&ok=1",
                SensitiveDataRedactor.redactLine("csrf_token=secret123&ok=1"));
        checkEquals("redactLine sensitive header",
                "Authorization: <redacted>",
                SensitiveDataRedactor.redactLine("Authorization: Bearer abc.def+123="));
        checkEquals("redactLine bearer token",
                "Header Bearer <redacted>",
                SensitiveDataRedactor.redactLine("Header Bearer tok_999+abc="));
        checkEquals("redactLine mixed case field",
                "API_KEY=<redacted>&ok=1",
                SensitiveDataRedactor.redactLine("API_KEY=secret123&ok=1"));
        checkEquals("redactLine lowercase bearer",
                "Header bearer <redacted>",
                SensitiveDataRedactor.redactLine("Header bearer tok_999+abc="));
    }

    private static void testAccountVaultStore() throws Exception {
        File tmpDir = createTempTestDir("agy_vault_test_");
        try {
            File tokenFile = new File(tmpDir, "agy-oauth-token.json");
            File vaultFile = new File(tmpDir, "agy-account-vault.json");

            String aliceToken = "{\"token\":{\"access_token\":\"ya29.alice\",\"refresh_token\":\"1//alice-ref\"}}";
            Files.write(tokenFile.toPath(), aliceToken.getBytes(StandardCharsets.UTF_8));
            String aliceListRaw = AccountVaultStore.syncCurrentAccount(
                    tokenFile, vaultFile, "{\"email\":\"alice@example.com\",\"name\":\"Alice\",\"tier\":\"Pro\"}");
            check("vault json hides refresh_token", !aliceListRaw.contains("alice-ref") && !aliceListRaw.contains("ya29."));

            JSONArray arr1 = new JSONArray(aliceListRaw);
            check("vault has 1 account after alice sync", arr1.length() == 1);
            check("alice marked active", arr1.getJSONObject(0).optBoolean("active"));
            checkEquals("alice email preserved", "alice@example.com", arr1.getJSONObject(0).optString("email"));

            String bobToken = "{\"token\":{\"access_token\":\"ya29.bob\",\"refresh_token\":\"1//bob-ref\"}}";
            Files.write(tokenFile.toPath(), bobToken.getBytes(StandardCharsets.UTF_8));
            String bobListRaw = AccountVaultStore.syncCurrentAccount(
                    tokenFile, vaultFile, "{\"email\":\"bob@example.com\",\"name\":\"Bob\"}");
            JSONArray arr2 = new JSONArray(bobListRaw);
            check("vault has 2 accounts after bob sync", arr2.length() == 2);
            checkEquals("bob is first (active) account", "bob@example.com", arr2.getJSONObject(0).optString("email"));
            check("bob active flag true", arr2.getJSONObject(0).optBoolean("active"));

            String aliceId = "alice@example.com";
            String switchRaw = AccountVaultStore.activateAccount(
                    tokenFile, vaultFile, aliceId, "{\"email\":\"bob@example.com\",\"name\":\"Bob\"}");
            JSONObject switchRes = new JSONObject(switchRaw);
            check("activateAccount ok", switchRes.optBoolean("ok"));
            checkEquals("activateAccount restored email", "alice@example.com", switchRes.optString("email"));
            String activeTokenNow = new String(Files.readAllBytes(tokenFile.toPath()), StandardCharsets.UTF_8);
            check("token file restored to alice", activeTokenNow.contains("ya29.alice") && !activeTokenNow.contains("ya29.bob"));

            // Stale outgoing profile (Bob) while tokenFile already holds Alice must not overwrite Alice or Bob
            String staleSyncRaw = AccountVaultStore.syncCurrentAccount(
                    tokenFile, vaultFile, "{\"email\":\"bob@example.com\",\"name\":\"Bob\"}");
            JSONArray staleArr = new JSONArray(staleSyncRaw);
            check("vault still has 2 accounts after stale sync", staleArr.length() == 2);
            checkEquals("alice stays active after stale sync", "alice@example.com", staleArr.getJSONObject(0).optString("email"));
            checkEquals("alice name preserved after stale sync", "Alice", staleArr.getJSONObject(0).optString("name"));
            checkEquals("bob remains intact after stale sync", "bob@example.com", staleArr.getJSONObject(1).optString("email"));
            checkEquals("bob name preserved after stale sync", "Bob", staleArr.getJSONObject(1).optString("name"));

            String afterRemoveRaw = AccountVaultStore.removeAccount(tokenFile, vaultFile, "bob@example.com");
            JSONArray arr3 = new JSONArray(afterRemoveRaw);
            check("removeAccount removed bob", arr3.length() == 1);
            checkEquals("remaining account is alice", "alice@example.com", arr3.getJSONObject(0).optString("email"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testSafPathResolver() throws Exception {
        check("SafPathResolver numeric", SafPathResolver.isNumericId("359524"));
        check("SafPathResolver non-numeric msd", !SafPathResolver.isNumericId("msd:123"));
        check("SafPathResolver non-numeric empty", !SafPathResolver.isNumericId(""));
        checkEquals("SafPathResolver raw prefix", "/storage/emulated/0/Download/repo",
                SafPathResolver.stripRawPrefix("raw:/storage/emulated/0/Download/repo"));
        check("SafPathResolver empty raw returns null", SafPathResolver.stripRawPrefix("raw:  ") == null);
        checkEquals("SafPathResolver stripLeadingSlashes", "foo/bar",
                SafPathResolver.stripLeadingSlashes("///foo/bar"));

        File base = createTempTestDir("agy_saf_test_");
        try {
            File dlFoo = new File(new File(base, "Download"), "foo");
            check("mkdir Download/foo", dlFoo.mkdirs());
            checkEquals("primary candidate resolves existing", dlFoo.getAbsolutePath(),
                    SafPathResolver.firstExisting(SafPathResolver.candidatesForDocumentId("primary:Download/foo", base)));
            check("numeric candidate does not fabricate root path",
                    SafPathResolver.firstExisting(SafPathResolver.candidatesForDocumentId("359524", base)) == null);
            checkEquals("downloadCandidate with relative path",
                    new File(new File(base, "Download/sub"), "proj").getPath(),
                    SafPathResolver.downloadCandidate(base, "Download/sub/", "proj").getPath());
            checkEquals("downloadCandidate defaults to Download",
                    new File(new File(base, "Download"), "proj").getPath(),
                    SafPathResolver.downloadCandidate(base, null, "proj").getPath());
            check("downloadCandidate rejects traversal",
                    SafPathResolver.downloadCandidate(base, "../etc", "passwd") == null);
            check("downloadCandidate rejects slash in name",
                    SafPathResolver.downloadCandidate(base, "Download", "a/b") == null);
        } finally {
            deleteRecursively(base);
        }
    }

    private static void testPhase5MultiAccountAndBackup() throws Exception {
        File tmpDir = createTempTestDir("agy_p5_test_");
        try {
            // 1. AccountVaultStore quota cooldown + findNextHealthyAccount
            File tokenFile = new File(tmpDir, "oauth_token.json");
            File vaultFile = new File(tmpDir, "agy-account-vault.json");
            Files.write(tokenFile.toPath(), "{\"token\":{\"refresh_token\":\"rt-a\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(tokenFile, vaultFile, "{\"email\":\"a@example.com\",\"name\":\"A\"}");
            Files.write(tokenFile.toPath(), "{\"token\":{\"refresh_token\":\"rt-b\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(tokenFile, vaultFile, "{\"email\":\"b@example.com\",\"name\":\"B\"}");

            long future = System.currentTimeMillis() + 600_000L;
            String afterMark = AccountVaultStore.markAccountQuotaStatus(tokenFile, vaultFile, "", future, "http_429");
            check("active account marked unhealthy", afterMark.contains("\"healthy\":false"));
            JSONObject alt = new JSONObject(AccountVaultStore.findNextHealthyAccount(tokenFile, vaultFile, System.currentTimeMillis()));
            checkEquals("recommends alternate healthy account", "a@example.com", alt.optString("email", ""));

            // 2. BackupRestoreHelper scoped ZIP export/import + secret exclusion + zip-slip guard
            File filesDir = new File(tmpDir, "files");
            File projDir = new File(tmpDir, "projects");
            new File(filesDir, ".gemini/config/skills/demo").mkdirs();
            new File(filesDir, ".gemini/antigravity-app/brain/conv-uuid-1/.system_generated/logs").mkdirs();
            new File(filesDir, ".gemini/antigravity-app").mkdirs();
            projDir.mkdirs();

            Files.write(new File(filesDir, ".gemini/config/skills/demo/SKILL.md").toPath(), "demo skill".getBytes(StandardCharsets.UTF_8));
            new File(filesDir, ".agents/skills/helper").mkdirs();
            Files.write(new File(filesDir, ".agents/skills/helper/SKILL.md").toPath(), "agent skill".getBytes(StandardCharsets.UTF_8));
            new File(filesDir, ".gemini/config/plugins/github/assets").mkdirs();
            Files.write(new File(filesDir, ".gemini/config/plugins/github/plugin.json").toPath(), "{\"name\":\"github\"}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/config/plugins/github/auth.json").toPath(), "{\"providers\":{}}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/config/plugins/github/plugin-secrets.json").toPath(), "{\"secret\":1}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/config/plugins/github/.env").toPath(), "TOKEN=x".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/config/plugins/github/priv.pem").toPath(), "KEY".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/config/mcp_config.json").toPath(), "{\"mcpServers\":{}}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/antigravity-app/oauth_token.json").toPath(), "{\"secret\":true}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/antigravity-app/brain/conv-uuid-1/.system_generated/logs/transcript.jsonl").toPath(),
                    "{\"role\":\"assistant\",\"text\":\"Fixed the Bionic DNS resolver timeout bug\"}\n".getBytes(StandardCharsets.UTF_8));

            JSONObject invBefore = BackupRestoreHelper.getInventory(filesDir, projDir);
            check("inventory counts .agents/skills + config skills", invBefore.optInt("skillsCount", 0) == 2);

            java.io.ByteArrayOutputStream zipBaos = new java.io.ByteArrayOutputStream();
            JSONObject exp = BackupRestoreHelper.exportBackupToStream(filesDir, projDir, zipBaos, "skills,conversations,configs");
            check("backup export ok", exp.optBoolean("ok", false) && exp.optInt("fileCount", 0) >= 6);

            // Verify exported ZIP contains .agents skill & plugin metadata, never secrets
            Set<String> zipNames = new HashSet<>();
            try (java.util.zip.ZipInputStream zis = new java.util.zip.ZipInputStream(
                    new java.io.ByteArrayInputStream(zipBaos.toByteArray()))) {
                java.util.zip.ZipEntry ze;
                while ((ze = zis.getNextEntry()) != null) {
                    zipNames.add(ze.getName());
                }
            }
            check("export includes skills/agents/helper/SKILL.md", zipNames.contains("skills/agents/helper/SKILL.md"));
            check("export includes configs/plugins/github/plugin.json", zipNames.contains("configs/plugins/github/plugin.json"));
            check("export includes configs/plugins/github/auth.json", zipNames.contains("configs/plugins/github/auth.json"));
            check("export excludes plugin-secrets.json", !zipNames.contains("configs/plugins/github/plugin-secrets.json"));
            check("export excludes .env", !zipNames.contains("configs/plugins/github/.env"));
            check("export excludes .pem", !zipNames.contains("configs/plugins/github/priv.pem"));

            // Inject a zip-slip entry and secret file into a malicious ZIP to verify restore rejects them
            java.io.ByteArrayOutputStream malBaos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(malBaos)) {
                zos.putNextEntry(new java.util.zip.ZipEntry("skills/config/demo/SKILL.md"));
                zos.write("restored skill".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("skills/agents/helper/SKILL.md"));
                zos.write("restored agent skill".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("configs/plugins/github/plugin.json"));
                zos.write("{\"name\":\"github\"}".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("configs/plugins/github/my_token.json"));
                zos.write("secret".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("skills/config/../../evil.txt"));
                zos.write("pwn".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("configs/oauth_token.json"));
                zos.write("bad".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            File restoreFiles = new File(tmpDir, "restore_files");
            restoreFiles.mkdirs();
            JSONObject imp = BackupRestoreHelper.importBackupFromStream(restoreFiles, projDir,
                    new java.io.ByteArrayInputStream(malBaos.toByteArray()));
            check("restore ok and skips unsafe/secret entries", imp.optBoolean("ok", false)
                    && imp.optInt("restoredCount", 0) == 3 && imp.optInt("skippedCount", 0) == 3);
            check("zip-slip did not write evil.txt", !new File(restoreFiles, ".gemini/evil.txt").exists());
            check("restored SKILL.md present", new File(restoreFiles, ".gemini/config/skills/demo/SKILL.md").isFile());
            check("restored .agents SKILL.md present", new File(restoreFiles, ".agents/skills/helper/SKILL.md").isFile());
            check("restored plugin.json present", new File(restoreFiles, ".gemini/config/plugins/github/plugin.json").isFile());
            check("skipped my_token.json", !new File(restoreFiles, ".gemini/config/plugins/github/my_token.json").exists());

            java.io.ByteArrayOutputStream bombBaos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(bombBaos)) {
                for (int i = 0; i < 10_005; i++) {
                    zos.putNextEntry(new java.util.zip.ZipEntry("skills/config/demo/f" + i + ".txt"));
                    zos.closeEntry();
                }
            }
            JSONObject bombImp = BackupRestoreHelper.importBackupFromStream(restoreFiles, projDir,
                    new java.io.ByteArrayInputStream(bombBaos.toByteArray()));
            check("reject excessive entry count in backup zip",
                    !bombImp.optBoolean("ok", true) && "backup_too_many_entries".equals(bombImp.optString("error")));

            // 3. CoreInstaller non-destructive builtin plugin overlay
            File srcOverlay = new File(tmpDir, "overlay_src");
            File dstBuiltin = new File(tmpDir, "builtin_swarm");
            new File(srcOverlay, "sidecars/swarm_board").mkdirs();
            new File(dstBuiltin, "sidecars/swarm_board").mkdirs();
            Files.write(new File(srcOverlay, "sidecars/swarm_board/app.js").toPath(), "patched".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dstBuiltin, "sidecars/swarm_board/app.js").toPath(), "orig".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(dstBuiltin, "sidecars/swarm_board/main.mjs").toPath(), "keep-me".getBytes(StandardCharsets.UTF_8));
            int overlaid = CoreInstaller.overlayDirectory(srcOverlay, dstBuiltin);
            check("overlayDirectory copied 1 file", overlaid == 1);
            checkEquals("overlayDirectory updated app.js", "patched",
                    new String(Files.readAllBytes(new File(dstBuiltin, "sidecars/swarm_board/app.js").toPath()), StandardCharsets.UTF_8));
            checkEquals("overlayDirectory preserved untouched main.mjs", "keep-me",
                    new String(Files.readAllBytes(new File(dstBuiltin, "sidecars/swarm_board/main.mjs").toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testPhase2OAuthAndUrlFilters() {
        checkEquals(
                "adds prompt=select_account when missing",
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&prompt=select_account#frag",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc#frag"));
        checkEquals(
                "merges select_account into existing prompt",
                "https://accounts.google.com/signin/oauth/consent?prompt=consent%20select_account",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://accounts.google.com/signin/oauth/consent?prompt=consent"));
        checkEquals(
                "keeps existing select_account idempotently",
                "https://accounts.google.com/o/oauth2/auth?prompt=consent%20select_account",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://accounts.google.com/o/oauth2/auth?prompt=consent%20select_account"));
        checkEquals(
                "leaves non-Google OAuth URLs unchanged",
                "https://github.com/login/oauth/authorize?client_id=1",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://github.com/login/oauth/authorize?client_id=1"));
        checkEquals(
                "strips login_hint, authuser, and prompt=none",
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&prompt=consent%20select_account#h",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://accounts.google.com/o/oauth2/v2/auth?client_id=abc&login_hint=a@b.com&authuser=0&prompt=none%20consent#h"));
        checkEquals(
                "replaces standalone prompt=none with select_account",
                "https://accounts.google.com/o/oauth2/v2/auth?prompt=select_account",
                GoogleOAuthUrlRewriter.ensureAccountChooser(
                        "https://accounts.google.com/o/oauth2/v2/auth?login_hint=x&prompt=none"));

        check("rejects Go Post deadline error log",
                OpenUrlWatcher.extractLaunchableUrl(
                        "ERROR Post \"https://accounts.google.com/o/oauth2/token\": context deadline exceeded") == null);
        check("rejects Go dial tcp error log",
                OpenUrlWatcher.extractLaunchableUrl(
                        "Get \"https://accounts.google.com/o/oauth2/v2/auth\": dial tcp 142.250.1.1:443: i/o timeout") == null);
        check("rejects Go TLS handshake error log",
                OpenUrlWatcher.extractLaunchableUrl(
                        "Get \"https://accounts.google.com/o/oauth2/v2/auth\": net/http: TLS handshake timeout") == null);
        check("rejects Go EOF error log",
                OpenUrlWatcher.extractLaunchableUrl(
                        "Post \"https://accounts.google.com/o/oauth2/token\": EOF") == null);
        check("ignores Google API userinfo endpoint",
                OpenUrlWatcher.extractLaunchableUrl(
                        "fetching https://www.googleapis.com/oauth2/v2/userinfo") == null);
        checkEquals(
                "extracts Google OAuth launch URL",
                "https://accounts.google.com/o/oauth2/v2/auth?client_id=123",
                OpenUrlWatcher.extractLaunchableUrl(
                        "please visit https://accounts.google.com/o/oauth2/v2/auth?client_id=123 to continue"));
        checkEquals(
                "extracts explicit AGY_OPEN_URL",
                "https://github.com/login/device",
                OpenUrlWatcher.extractLaunchableUrl("AGY_OPEN_URL=https://github.com/login/device"));

        checkEquals(
                "allows canonical GitHub device URI",
                "https://github.com/login/device?user_code=ABCD-1234",
                GitHubDeviceAuth.sanitizeVerificationUri("https://github.com/login/device?user_code=ABCD-1234"));
        checkEquals(
                "rejects '@' userinfo spoof in device URI",
                GitHubDeviceAuth.DEFAULT_VERIFICATION_URI,
                GitHubDeviceAuth.sanitizeVerificationUri("https://github.com/login/device?x=@evil.com"));
        checkEquals(
                "rejects untrusted device URI origin",
                GitHubDeviceAuth.DEFAULT_VERIFICATION_URI,
                GitHubDeviceAuth.sanitizeVerificationUri("https://evil.example/login/device"));
    }

    private static void testPhase4QuotaDashboardAndSafeDelete() throws Exception {
        File tmpDir = createTempTestDir("agy_p4_test_");
        try {
            // 1. AccountVaultStore quota snapshot, reset recovery, bestAvailable, ranking
            File tokenFile = new File(tmpDir, "oauth_token.json");
            File vaultFile = new File(tmpDir, "agy-account-vault.json");
            Files.write(tokenFile.toPath(), "{\"token\":{\"refresh_token\":\"rt-1\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(tokenFile, vaultFile, "{\"email\":\"one@example.com\",\"name\":\"One\"}");
            long now = System.currentTimeMillis();
            JSONObject lowSnap = new JSONObject();
            lowSnap.put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "5h limit").put("window", "5h")
                            .put("remainingFraction", 0.15).put("resetAtMs", now + 3600_000L))
                    .put(new JSONObject().put("label", "7d limit").put("window", "7d")
                            .put("remainingFraction", 0.70).put("resetAtMs", now + 86400_000L)));
            check("updateQuotaSnapshot saves for active one@example.com",
                    AccountVaultStore.updateQuotaSnapshot(tokenFile, vaultFile, "", lowSnap.toString()));

            Files.write(tokenFile.toPath(), "{\"token\":{\"refresh_token\":\"rt-2\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(tokenFile, vaultFile, "{\"email\":\"two@example.com\",\"name\":\"Two\"}");
            JSONObject midSnap = new JSONObject();
            midSnap.put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "5h limit").put("window", "5h")
                            .put("remainingFraction", 0.45).put("resetAtMs", now + 3600_000L)));
            check("updateQuotaSnapshot saves for active two@example.com",
                    AccountVaultStore.updateQuotaSnapshot(tokenFile, vaultFile, "", midSnap.toString()));

            Files.write(tokenFile.toPath(), "{\"token\":{\"refresh_token\":\"rt-3\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(tokenFile, vaultFile, "{\"email\":\"three@example.com\",\"name\":\"Three\"}");
            JSONObject highSnap = new JSONObject();
            highSnap.put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "5h limit").put("window", "5h")
                            .put("remainingFraction", 0.90).put("resetAtMs", now + 3600_000L)));
            check("updateQuotaSnapshot saves for active three@example.com",
                    AccountVaultStore.updateQuotaSnapshot(tokenFile, vaultFile, "", highSnap.toString()));

            // Switch back active to one@example.com (15% < 25% threshold) -> three@example.com (90%) should be bestAvailable!
            AccountVaultStore.activateAccount(tokenFile, vaultFile, "one@example.com", "{}");
            JSONArray listed = new JSONArray(AccountVaultStore.listAccountsJson(tokenFile, vaultFile));
            boolean sawBestThree = false;
            boolean sawWrongBest = false;
            for (int i = 0; i < listed.length(); i++) {
                JSONObject a = listed.getJSONObject(i);
                if ("three@example.com".equals(a.optString("email"))) {
                    sawBestThree = a.optBoolean("bestAvailable", false);
                    JSONObject qs = a.optJSONObject("quotaSnapshot");
                    check("three has effectiveRemaining 0.90",
                            qs != null && qs.opt("effectiveRemaining") instanceof Number
                                    && Math.abs(((Number) qs.opt("effectiveRemaining")).doubleValue() - 0.90) < 1e-6);
                } else if (a.optBoolean("bestAvailable", false)) {
                    sawWrongBest = true;
                }
            }
            check("bestAvailable badge strictly on three@example.com", sawBestThree && !sawWrongBest);

            JSONObject bestNext = new JSONObject(AccountVaultStore.findNextHealthyAccount(
                    tokenFile, vaultFile, System.currentTimeMillis()));
            checkEquals("findNextHealthyAccount ranks highest remaining quota first",
                    "three@example.com", bestNext.optString("email", ""));

            // Reset recovery: once resetAtMs is in the past, computeEffectiveRemaining recovers to 1.0
            JSONObject fakeItem = new JSONObject();
            fakeItem.put("quota_snapshot", new JSONObject().put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "5h").put("remainingFraction", 0.0)
                            .put("resetAtMs", now - 1000L))));
            check("expired resetAtMs recovers computeEffectiveRemaining to 1.0",
                    Math.abs(AccountVaultStore.computeEffectiveRemaining(fakeItem, now) - 1.0) < 1e-6);

            // Fresh "summary" snapshot must not be overwritten by "models" snapshot
            File qTok = new File(tmpDir, "q_tok.json");
            File qVault = new File(tmpDir, "q_vault.json");
            Files.write(qTok.toPath(), "{\"token\":{\"refresh_token\":\"rt-q\"}}".getBytes(StandardCharsets.UTF_8));
            AccountVaultStore.syncCurrentAccount(qTok, qVault, "{\"email\":\"q@example.com\",\"name\":\"Q\"}");
            JSONObject sumSnap = new JSONObject().put("source", "summary").put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "5h limit").put("remainingFraction", 0.0)
                            .put("resetAtMs", now + 60_000L)));
            check("summary snapshot saved",
                    AccountVaultStore.updateQuotaSnapshot(qTok, qVault, "", sumSnap.toString()));
            JSONObject modSnap = new JSONObject().put("source", "models").put("buckets", new JSONArray()
                    .put(new JSONObject().put("label", "Models quota").put("remainingFraction", 0.5)
                            .put("resetAtMs", now + 60_000L)));
            check("models snapshot does not overwrite fresh summary",
                    !AccountVaultStore.updateQuotaSnapshot(qTok, qVault, "", modSnap.toString()));
            check("findNextQuotaResetAtMs returns armed reset",
                    AccountVaultStore.findNextQuotaResetAtMs(qVault, now) == now + 60_000L);
            java.util.List<AccountVaultStore.ResetDue> due1 =
                    AccountVaultStore.collectDueQuotaResets(qVault, now + 65_000L);
            check("collectDueQuotaResets emits once", due1.size() == 1 && "q@example.com".equals(due1.get(0).email));
            java.util.List<AccountVaultStore.ResetDue> due2 =
                    AccountVaultStore.collectDueQuotaResets(qVault, now + 70_000L);
            check("collectDueQuotaResets deduplicates", due2.isEmpty());

            // 2. ProjectFolderDeleter allowlist/denylist + no-follow symlink safety
            File filesDir = new File(tmpDir, "app_files");
            File extDir = new File(tmpDir, "ext_storage");
            File outsideDir = new File(tmpDir, "outside_sensitive");
            new File(filesDir, "projects/demo-app/nested").mkdirs();
            new File(filesDir, ".gemini/secret").mkdirs();
            new File(filesDir, "logs").mkdirs();
            new File(extDir, "Documents/my-proj").mkdirs();
            new File(extDir, "Android/data/pkg").mkdirs();
            outsideDir.mkdirs();

            File keepOutside = new File(outsideDir, "keep.txt");
            Files.write(keepOutside.toPath(), "safe".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, "projects/demo-app/nested/a.txt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(new File(filesDir, "projects/demo-app/escape_link").toPath(), outsideDir.toPath());

            JSONObject delOk = new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                    filesDir, extDir, new File(filesDir, "projects/demo-app").getAbsolutePath()));
            check("deletes allowed project in filesDir/projects", delOk.optBoolean("ok", false));
            check("demo-app removed", !new File(filesDir, "projects/demo-app").exists());
            check("symlink target outsideDir preserved untouched", keepOutside.isFile());

            JSONObject extOk = new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                    filesDir, extDir, "file://" + new File(extDir, "Documents/my-proj").getAbsolutePath()));
            check("deletes allowed project via file:// URI in extDir/Documents", extOk.optBoolean("ok", false));
            check("ext my-proj removed", !new File(extDir, "Documents/my-proj").exists());

            check("rejects protected projects container",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, new File(filesDir, "projects").getAbsolutePath())).optBoolean("ok", false));
            check("rejects .gemini hidden dir",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, new File(filesDir, ".gemini/secret").getAbsolutePath())).optBoolean("ok", false));
            check("rejects external Documents root",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, new File(extDir, "Documents").getAbsolutePath())).optBoolean("ok", false));
            check("rejects external Android/data",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, new File(extDir, "Android/data/pkg").getAbsolutePath())).optBoolean("ok", false));
            check("rejects traversal ..",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, new File(extDir, "Documents/../Documents/x").getAbsolutePath())).optBoolean("ok", false));
            check("rejects remote URL",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, "https://github.com/org/repo")).optBoolean("ok", false));

            File topSymlink = new File(filesDir, "projects/sym-proj");
            Files.createSymbolicLink(topSymlink.toPath(), outsideDir.toPath());
            check("rejects top-level symlink project",
                    !new JSONObject(com.agy.fs.ProjectFolderDeleter.deleteProjectFolder(
                            filesDir, extDir, topSymlink.getAbsolutePath())).optBoolean("ok", false));
            check("outsideDir intact after top-level symlink rejection", keepOutside.isFile());

            // 3. BootCompletedReceiver.hasPendingTasks
            File daemonDir = new File(filesDir, ".gemini/antigravity-app/daemon");
            daemonDir.mkdirs();
            check("hasPendingTasks false when tasks.json missing",
                    !com.agy.core.BootCompletedReceiver.hasPendingTasks(filesDir));
            File tasksFile = new File(daemonDir, "tasks.json");
            Files.write(tasksFile.toPath(), "[{\"id\":\"t1\",\"enabled\":false}]".getBytes(StandardCharsets.UTF_8));
            check("hasPendingTasks false when only disabled tasks",
                    !com.agy.core.BootCompletedReceiver.hasPendingTasks(filesDir));
            Files.write(tasksFile.toPath(),
                    "[{\"id\":\"t1\",\"enabled\":true,\"trigger\":{\"type\":\"delay\",\"run_at\":2000000000}}]".getBytes(StandardCharsets.UTF_8));
            check("hasPendingTasks true with active scheduled task",
                    com.agy.core.BootCompletedReceiver.hasPendingTasks(filesDir));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testExternalModelStoreAndSecurity() throws Exception {
        File tmpDir = createTempTestDir("agy-ext-models-test");
        try {
            File filesDir = new File(tmpDir, "files");
            filesDir.mkdirs();
            check("hasActiveExternalModels false initially",
                    !com.agy.ai.ExternalModelStore.hasActiveExternalModels(filesDir));

            String rejectHttp = com.agy.ai.ExternalModelStore.saveConfigJson(filesDir,
                    "{\"enabled\":true,\"connections\":[{\"id\":\"ds\",\"enabled\":true,\"baseUrl\":\"http://api.deepseek.com\",\"apiKey\":\"sk-12345678\",\"model\":\"deepseek-chat\"}]}");
            check("rejects public http baseUrl", !new JSONObject(rejectHttp).optBoolean("ok", false));

            String okSave = com.agy.ai.ExternalModelStore.saveConfigJson(filesDir,
                    "{\"enabled\":true,\"connections\":[{\"id\":\"ds-flash\",\"enabled\":true,\"baseUrl\":\"https://api.deepseek.com\",\"apiKey\":\"sk-secret-987654\",\"model\":\"deepseek-chat\",\"displayModel\":\"deepseek-flash\",\"roles\":[\"executor\",\"orchestrator\"]}]}");
            check("accepts valid DeepSeek config", new JSONObject(okSave).optBoolean("ok", false));
            check("hasActiveExternalModels true after valid save",
                    com.agy.ai.ExternalModelStore.hasActiveExternalModels(filesDir));

            String maskedRaw = com.agy.ai.ExternalModelStore.getMaskedConfigJson(filesDir, true, 45162);
            check("masked config never leaks raw apiKey", !maskedRaw.contains("sk-secret-987654"));
            JSONObject masked = new JSONObject(maskedRaw);
            JSONObject conn0 = masked.getJSONArray("connections").getJSONObject(0);
            check("masked config sets hasApiKey", conn0.optBoolean("hasApiKey", false));

            String keepKeySave = com.agy.ai.ExternalModelStore.saveConfigJson(filesDir,
                    "{\"enabled\":true,\"connections\":[{\"id\":\"ds-flash\",\"enabled\":true,\"baseUrl\":\"https://api.deepseek.com\",\"apiKey\":\"\",\"model\":\"deepseek-chat\"}]}");
            check("blank apiKey preserves existing key", new JSONObject(keepKeySave).optBoolean("ok", false));
            check("hasActiveExternalModels still true after blank-key save",
                    com.agy.ai.ExternalModelStore.hasActiveExternalModels(filesDir));

            String antSave = com.agy.ai.ExternalModelStore.saveConfigJson(filesDir,
                    "{\"enabled\":true,\"connections\":[{\"id\":\"claude-sonnet\",\"enabled\":true,\"baseUrl\":\"https://api.anthropic.com\",\"apiKey\":\"sk-ant-123456\",\"model\":\"claude-sonnet-4-5\",\"protocol\":\"anthropic\",\"supportsImages\":true,\"promptCaching\":true,\"compactThresholdTokens\":60000,\"keepRecentMessages\":12}]}");
            check("accepts Anthropic config with Stage 3 fields", new JSONObject(antSave).optBoolean("ok", false));
            JSONObject antConn = new JSONObject(com.agy.ai.ExternalModelStore.getMaskedConfigJson(filesDir, true, 45162))
                    .getJSONArray("connections").getJSONObject(0);
            check("persists protocol anthropic", "anthropic".equals(antConn.optString("protocol")));
            check("persists supportsImages true", antConn.optBoolean("supportsImages", false));
            check("persists promptCaching true", antConn.optBoolean("promptCaching", false));
            check("persists compactThresholdTokens 60000", antConn.optInt("compactThresholdTokens") == 60000);
            check("persists keepRecentMessages 12", antConn.optInt("keepRecentMessages") == 12);

            String sanitizeSave = com.agy.ai.ExternalModelStore.saveConfigJson(filesDir,
                    "{\"enabled\":true,\"connections\":[{\"id\":\"bad-proto\",\"enabled\":true,\"baseUrl\":\"https://api.openai.com\",\"apiKey\":\"sk-12345678\",\"model\":\"gpt-4o\",\"protocol\":\"grpc\",\"compactThresholdTokens\":500,\"keepRecentMessages\":999}]}");
            check("accepts and sanitizes invalid protocol/bounds", new JSONObject(sanitizeSave).optBoolean("ok", false));
            JSONObject sanConn = new JSONObject(com.agy.ai.ExternalModelStore.getMaskedConfigJson(filesDir, true, 45162))
                    .getJSONArray("connections").getJSONObject(0);
            check("invalid protocol falls back to openai", "openai".equals(sanConn.optString("protocol")));
            check("compactThresholdTokens clamped to >= 4000", sanConn.optInt("compactThresholdTokens") == 4000);
            check("keepRecentMessages clamped to <= 64", sanConn.optInt("keepRecentMessages") == 64);

            String filesCanon = filesDir.getCanonicalPath();
            String[] roots = new String[]{filesCanon};
            check("AppFileProvider blocks .agy_external_models.json",
                    !AppFileProvider.isAllowedPath(filesCanon + File.separator + ".agy_external_models.json", filesCanon, roots));
            check("AppFileProvider blocks .agy_external_slots.json",
                    !AppFileProvider.isAllowedPath(filesCanon + File.separator + ".agy_external_slots.json", filesCanon, roots));
            check("BackupRestoreHelper excludes .agy_external_models.json",
                    BackupRestoreHelper.isExcludedSecret(".agy_external_models.json"));
            check("BackupRestoreHelper excludes .agy_external_slots.json",
                    BackupRestoreHelper.isExcludedSecret(".agy_external_slots.json"));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCrashRecorderPrune() throws Exception {
        check("CrashRecorder MAX_CRASH_REPORTS == 10", CrashRecorder.MAX_CRASH_REPORTS == 10);
        File tmpDir = createTempTestDir("agy_crash_prune_test_");
        try {
            File[] created = new File[14];
            for (int i = 0; i < created.length; i++) {
                created[i] = new File(tmpDir, String.format("crash_%04d.json", i));
                Files.write(created[i].toPath(), ("crash " + i).getBytes(StandardCharsets.UTF_8));
                created[i].setLastModified(1_700_000_000_000L + (i * 1000L));
            }
            File unrelated = new File(tmpDir, "notes.txt");
            Files.write(unrelated.toPath(), "keep".getBytes(StandardCharsets.UTF_8));

            CrashRecorder.pruneOldReports(tmpDir, CrashRecorder.MAX_CRASH_REPORTS);

            for (int i = 0; i < 4; i++) {
                check("oldest crash report pruned: " + i, !created[i].exists());
            }
            for (int i = 4; i < created.length; i++) {
                check("recent crash report retained: " + i, created[i].exists());
            }
            check("non-crash file preserved", unrelated.exists());
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testSlottedTokenAndEmailIntegrity() throws Exception {
        File tmpDir = createTempTestDir("agy_slotted_vault_");
        try {
            File legacyFile = new File(tmpDir, "jetski-standalone-oauth-token");
            File unifiedFile = OAuthTokenStore.unifiedTokenFile(legacyFile);
            File flagFile = OAuthTokenStore.unifiedSessionFlagFile(legacyFile);
            File vaultFile = new File(tmpDir, "agy-account-vault.json");

            String unifiedA = "{\"token\":{\"access_token\":\"ya29.ua\",\"refresh_token\":\"1//ua\"},\"unified\":true,\"id_token_email\":\"ua@example.com\"}";
            String legacyB = "{\"token\":{\"access_token\":\"ya29.lb\",\"refresh_token\":\"1//lb\"},\"id_token_email\":\"lb@example.com\"}";
            String unifiedC = "{\"token\":{\"access_token\":\"ya29.uc\",\"refresh_token\":\"1//uc\"},\"unified\":true,\"id_token_email\":\"uc@example.com\"}";

            Files.write(unifiedFile.toPath(), unifiedA.getBytes(StandardCharsets.UTF_8));
            Files.write(flagFile.toPath(), new byte[0]);
            check("hasToken detects unified token when legacy file absent", OAuthTokenStore.hasToken(legacyFile));

            // Stale profile email (lb@example.com) must not hijack unifiedA's id_token_email (ua@example.com)
            String syncedA = AccountVaultStore.syncCurrentAccount(
                    legacyFile, vaultFile, "{\"email\":\"lb@example.com\",\"name\":\"WrongName\"}");
            JSONArray arrA = new JSONArray(syncedA);
            check("slotted sync captures unified account under id_token_email",
                    arrA.length() == 1 && "ua@example.com".equals(arrA.getJSONObject(0).optString("email")));
            check("stale profile name not written on mismatch",
                    arrA.getJSONObject(0).optString("name", "").isEmpty());

            // Add legacy B and unified C
            Files.write(legacyFile.toPath(), legacyB.getBytes(StandardCharsets.UTF_8));
            flagFile.delete();
            unifiedFile.delete();
            AccountVaultStore.syncCurrentAccount(legacyFile, vaultFile, "{\"email\":\"lb@example.com\",\"name\":\"LegacyB\"}");

            Files.write(unifiedFile.toPath(), unifiedC.getBytes(StandardCharsets.UTF_8));
            Files.write(flagFile.toPath(), new byte[0]);
            legacyFile.delete();
            AccountVaultStore.syncCurrentAccount(legacyFile, vaultFile, "{\"email\":\"uc@example.com\",\"name\":\"UnifiedC\"}");

            // Switch unified C -> legacy B: legacy written, unified + flag removed
            JSONObject toB = new JSONObject(AccountVaultStore.activateAccount(
                    legacyFile, vaultFile, "lb@example.com", "{\"email\":\"uc@example.com\"}"));
            check("switch unified -> legacy ok", toB.optBoolean("ok"));
            check("legacy file exists after switch to legacy", legacyFile.isFile());
            check("unified token removed after switch to legacy", !unifiedFile.exists());
            check("unified flag removed after switch to legacy", !flagFile.exists());

            // Switch legacy B -> unified A: unified + flag written, legacy removed
            JSONObject toA = new JSONObject(AccountVaultStore.activateAccount(
                    legacyFile, vaultFile, "ua@example.com", "{\"email\":\"lb@example.com\"}"));
            check("switch legacy -> unified ok", toA.optBoolean("ok"));
            check("unified file exists after switch to unified", unifiedFile.isFile());
            check("unified flag exists after switch to unified", flagFile.isFile());
            check("legacy file removed after switch to unified", !legacyFile.exists());

            // Switch unified A -> unified C
            JSONObject toC = new JSONObject(AccountVaultStore.activateAccount(
                    legacyFile, vaultFile, "uc@example.com", "{\"email\":\"ua@example.com\"}"));
            check("switch unified -> unified ok", toC.optBoolean("ok"));
            String activeC = new String(Files.readAllBytes(unifiedFile.toPath()), StandardCharsets.UTF_8);
            check("unified file holds uc token", activeC.contains("ya29.uc"));

            // Corrupted vault entry with mismatched id_token_email fails closed
            JSONObject vaultObj = new JSONObject(new String(Files.readAllBytes(vaultFile.toPath()), StandardCharsets.UTF_8));
            JSONObject badEntry = new JSONObject();
            badEntry.put("id", "corrupt@example.com");
            badEntry.put("email", "corrupt@example.com");
            badEntry.put("token_json", unifiedA);
            vaultObj.getJSONArray("accounts").put(badEntry);
            Files.write(vaultFile.toPath(), vaultObj.toString(2).getBytes(StandardCharsets.UTF_8));
            JSONObject mismatch = new JSONObject(AccountVaultStore.activateAccount(
                    legacyFile, vaultFile, "corrupt@example.com", ""));
            check("activateAccount fails closed on token_email_mismatch",
                    !mismatch.optBoolean("ok") && "token_email_mismatch".equals(mismatch.optString("error")));
        } finally {
            deleteRecursively(tmpDir);
        }
    }
}
