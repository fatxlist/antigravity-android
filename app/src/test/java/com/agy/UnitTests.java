package com.agy;

import com.agy.bridge.AgentCompletionQueue;
import com.agy.bridge.AgentTaskTracker;
import com.agy.core.ConnectFrameReader;
import com.agy.core.CoreEnvironment;
import com.agy.core.CoreEventWatcher;
import com.agy.core.CoreLogWriter;
import com.agy.core.CoreProcessSupervisor;
import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServerService;
import com.agy.core.OpenUrlWatcher;
import com.agy.core.VoiceForegroundService;
import com.agy.core.WakeLockHolder;
import com.agy.gateway.SystemGatewayServer;
import com.agy.gateway.handlers.DoctorHandler;
import com.agy.gateway.handlers.ExecHandler;
import com.agy.gateway.handlers.PowerHandler;
import com.agy.log.CommandHistory;
import com.agy.log.CommandRecord;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;
import com.agy.net.DnsCollector;
import com.agy.oauth.AccountVaultStore;
import com.agy.oauth.GitHubDeviceAuth;
import com.agy.oauth.GoogleOAuthUrlRewriter;
import com.agy.oauth.OAuthTokenStore;
import com.agy.runtime.CoreInstaller;
import com.agy.runtime.NetworkConfigWriter;
import com.agy.runtime.OnboardingSeeder;
import com.agy.runtime.RuntimeManager;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.ThemeColors;
import com.agy.ui.MainActivity;
import com.agy.ui.UpdateChecker;
import com.agy.ui.download.FileDownloader;
import com.agy.ui.extra.VoiceDictationController;
import com.agy.ui.webview.AppHtmlInjector;
import com.agy.ui.webview.LocalAssetServer;
import com.agy.ui.webview.LoopbackSidecarProxy;
import com.agy.ui.webview.TextZoomPrefs;
import com.agy.install.TermuxPrefixRewriter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import com.agy.install.BootstrapExtractor;
import com.agy.util.AppFileProvider;
import com.agy.util.AtomicFileWriter;
import com.agy.util.BackupRestoreHelper;
import com.agy.util.DocumentsContractHelper;
import com.agy.util.HostActivityResolver;
import com.agy.util.ProcessUtils;
import com.agy.util.SafPathResolver;
import com.agy.util.SensitiveDataRedactor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure JVM unit tests for security helpers and path/token logic that do not
 * depend on live Android framework services.
 */
public final class UnitTests {

    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }

    private static void checkEquals(String name, String expected, String actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " expected=<" + expected + "> actual=<" + actual + ">");
        }
        passed++;
    }

    private static void testGatewayAuth() {
        String expected = "0123456789abcdef0123456789abcdef";

        Map<String, String> direct = new HashMap<>();
        direct.put("x-agy-gateway-token", expected);
        checkEquals("extract direct header", expected, SystemGatewayServer.extractTokenFromHeaders(direct));
        check("authorize direct header", SystemGatewayServer.isAuthorized(expected, direct));

        Map<String, String> mixedHeader = new HashMap<>();
        mixedHeader.put("X-Agy-Gateway-Token", "  " + expected + "  ");
        check("authorize mixed-case header key", SystemGatewayServer.isAuthorized(expected, mixedHeader));

        Map<String, String> bearer = new HashMap<>();
        bearer.put("Authorization", "bEaReR " + expected);
        checkEquals("extract bearer header", expected, SystemGatewayServer.extractTokenFromHeaders(bearer));
        check("authorize bearer header", SystemGatewayServer.isAuthorized(expected, bearer));

        Map<String, String> wrong = new HashMap<>();
        wrong.put("x-agy-gateway-token", "ffffffffffffffffffffffffffffffff");
        check("reject wrong token", !SystemGatewayServer.isAuthorized(expected, wrong));

        check("reject empty headers", !SystemGatewayServer.isAuthorized(expected, Collections.<String, String>emptyMap()));
        check("reject null headers", !SystemGatewayServer.isAuthorized(expected, null));
        check("reject blank expected token", !SystemGatewayServer.isAuthorized("", direct));
        check("reject null expected token", !SystemGatewayServer.isAuthorized(null, direct));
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

    private static void testOnboardingSeederUuid() {
        String tpl = OnboardingSeeder.TEMPLATE_INSTALL_UUID;
        String sample = "agent_onboarding_completed: true\ninstallation_uuid: \"" + tpl + "\"\nother: 1\n";
        String unique = "11111111-2222-4333-8444-555555555555";
        String out = OnboardingSeeder.replaceTemplateUuid(sample, unique);
        check("template uuid replaced", !out.contains(tpl) && out.contains("installation_uuid: \"" + unique + "\""));
        check("unrelated content preserved", out.contains("agent_onboarding_completed: true") && out.contains("other: 1"));
        String custom = "installation_uuid: \"aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee\"\n";
        checkEquals("already-unique uuid untouched", custom, OnboardingSeeder.replaceTemplateUuid(custom, unique));
    }

    private static void testEdgeToEdge() {
        check("API 24 light nav scrim",
                EdgeToEdge.resolveNavigationBarColor(24, false) == EdgeToEdge.LEGACY_LIGHT_SCRIM);
        check("API 24 dark transparent nav",
                EdgeToEdge.resolveNavigationBarColor(24, true) == 0);
        check("API 26 light transparent nav",
                EdgeToEdge.resolveNavigationBarColor(26, false) == 0);
        check("API 30 light transparent nav",
                EdgeToEdge.resolveNavigationBarColor(30, false) == 0);

        EdgeToEdge.InsetsRect imeClosed = EdgeToEdge.computeEffectiveInsets(
                0, 96, 0, 48,
                16, 120, 0, 0,
                0);
        check("effective left max(sys, cutout)", imeClosed.left == 16);
        check("effective top max(sys, cutout)", imeClosed.top == 120);
        check("effective right max(sys, cutout)", imeClosed.right == 0);
        check("effective navBottom", imeClosed.navBottom == 48);
        check("effective bottom when IME closed", imeClosed.bottom == 48);
        check("effective imeBottom when IME closed", imeClosed.imeBottom == 0);

        EdgeToEdge.InsetsRect imeOpen = EdgeToEdge.computeEffectiveInsets(
                0, 96, 0, 48,
                0, 0, 0, 20,
                840);
        check("effective top when IME open", imeOpen.top == 96);
        check("effective navBottom with bottom cutout", imeOpen.navBottom == 48);
        check("effective bottom uses IME when larger", imeOpen.bottom == 840);
        check("effective imeBottom preserved", imeOpen.imeBottom == 840);

        check("ime bottom padding when IME closed",
                EdgeToEdge.computeImeBottomPadding(0, 48) == 0);
        check("ime bottom padding when IME <= navBottom",
                EdgeToEdge.computeImeBottomPadding(40, 48) == 0);
        check("ime bottom padding subtracts navBottom",
                EdgeToEdge.computeImeBottomPadding(840, 48) == 792);
        check("ime bottom padding with zero navBottom",
                EdgeToEdge.computeImeBottomPadding(600, 0) == 600);

        EdgeToEdge.InsetsRect legacyNav = EdgeToEdge.computeLegacyInsets(
                0, 84, 0, 48, 48,
                0, 84, 0, 0,
                300);
        check("legacy nav only sysBottom stays navBottom", legacyNav.navBottom == 48);
        check("legacy nav only imeBottom is zero", legacyNav.imeBottom == 0);

        EdgeToEdge.InsetsRect legacyIme = EdgeToEdge.computeLegacyInsets(
                0, 84, 0, 880, 48,
                0, 84, 0, 0,
                300);
        check("legacy IME preserves stable navBottom", legacyIme.navBottom == 48);
        check("legacy IME exposes full imeBottom", legacyIme.imeBottom == 880);
        check("legacy IME top cutout preserved", legacyIme.top == 84);
    }

    private static void testCoreEventWatcherFatalFilter() {
        check("ignore lse_compat INIT SIGILL handler line",
                !CoreEventWatcher.isFatalErrorLine("[lse_compat] INIT: installing kernel SIGILL handler"));
        check("ignore timestamped lse_compat INIT line",
                !CoreEventWatcher.isFatalErrorLine("2026/11/26 [lse_compat] INIT: installing kernel SIGILL handler"));
        check("ignore lse_compat SUCCESS SIGILL handler line",
                !CoreEventWatcher.isFatalErrorLine("[lse_compat] SUCCESS: SIGILL handler active in Linux kernel"));
        check("flag lse_compat FATAL unhandled SIGILL",
                CoreEventWatcher.isFatalErrorLine("[lse_compat] FATAL: unhandled SIGILL at PC=0x1234"));
        check("flag lse_compat ERROR raw_rt_sigaction",
                CoreEventWatcher.isFatalErrorLine("[lse_compat] ERROR: raw_rt_sigaction failed with code: -22"));
        check("flag panic line",
                CoreEventWatcher.isFatalErrorLine("panic: runtime error: invalid memory address"));
        check("flag fatal error line",
                CoreEventWatcher.isFatalErrorLine("fatal error: all goroutines are asleep - deadlock!"));
        check("flag SIGSEGV crash line",
                CoreEventWatcher.isFatalErrorLine("SIGSEGV: segmentation violation"));
        check("flag bare SIGILL crash line",
                CoreEventWatcher.isFatalErrorLine("Program received signal SIGILL at 0xdeadbeef"));
        check("ignore null or empty",
                !CoreEventWatcher.isFatalErrorLine(null) && !CoreEventWatcher.isFatalErrorLine(""));
    }

    private static void testRequestCodeUniqueness() {
        int[] codes = new int[]{
                VoiceDictationController.REQUEST_RECORD_AUDIO_DICTATION,
                VoiceDictationController.REQUEST_VOICE_DICTATION,
                FileDownloader.REQUEST_STORAGE_DOWNLOAD,
                MainActivity.REQUEST_DIR_CHOOSER,
                MainActivity.REQUEST_POST_NOTIFICATIONS
        };
        Set<Integer> unique = new HashSet<>();
        for (int code : codes) {
            unique.add(code);
        }
        check("all activity/permission request codes are distinct", unique.size() == codes.length);
    }

    private static void testThemeColors() {
        Integer dark = ThemeColors.parseHexColor("#101010");
        check("parse #101010", dark != null && dark.intValue() == 0xFF101010);
        Integer whiteShort = ThemeColors.parseHexColor("#fff");
        check("parse #fff", whiteShort != null && whiteShort.intValue() == 0xFFFFFFFF);
        Integer slate = ThemeColors.parseHexColor(" #0b0e17 ");
        check("parse trimmed #0b0e17", slate != null && slate.intValue() == 0xFF0B0E17);
        check("reject invalid hex", ThemeColors.parseHexColor("invalid") == null);
        check("reject 5-digit hex", ThemeColors.parseHexColor("#12345") == null);
        check("reject null hex", ThemeColors.parseHexColor(null) == null);

        check("#101010 is dark", ThemeColors.isDarkColor(0xFF101010));
        check("#0b0e17 is dark", ThemeColors.isDarkColor(0xFF0B0E17));
        check("#ffffff is light", !ThemeColors.isDarkColor(0xFFFFFFFF));
        check("#f3f4f6 is light", !ThemeColors.isDarkColor(0xFFF3F4F6));
        check("oled black constant is pure black",
                ThemeColors.COLOR_OLED_BLACK == 0xFF000000
                        && "#000000".equals(ThemeColors.BG_OLED_BLACK_HEX)
                        && ThemeColors.isDarkColor(ThemeColors.COLOR_OLED_BLACK));
    }

    private static File createTempTestDir(String prefix) throws Exception {
        String envTmp = System.getenv("TMPDIR");
        File baseTmp = (envTmp != null && !envTmp.isEmpty() && new File(envTmp).isDirectory())
                ? new File(envTmp)
                : new File(System.getProperty("java.io.tmpdir"));
        return Files.createTempDirectory(baseTmp.toPath(), prefix).toFile();
    }

    private static void testCoreServerDaemonEnv() throws Exception {
        File tmpFiles = createTempTestDir("agy_daemon_env_test_");
        try {
            File usrBin = new File(tmpFiles, "usr/bin");
            File usrLib = new File(tmpFiles, "usr/lib");
            File tlsDir = new File(tmpFiles, "usr/etc/tls");
            usrBin.mkdirs();
            usrLib.mkdirs();
            tlsDir.mkdirs();

            File preload = new File(usrLib, "libtermux-exec.so");
            preload.createNewFile();
            File cert = new File(tlsDir, "cert.pem");
            cert.createNewFile();
            File py = new File(usrBin, "python3");
            py.createNewFile();
            py.setExecutable(true, false);

            ProcessBuilder pb = new ProcessBuilder(CoreServerService.buildDaemonCommand(tmpFiles, "start"));
            CoreServerService.configureDaemonProcess(pb, tmpFiles, "com.agy.dev", 45161);
            Map<String, String> env = pb.environment();

            checkEquals("daemon command uses python3 when executable", py.getAbsolutePath(), pb.command().get(0));
            checkEquals("daemon command targets agy-daemon", new File(usrBin, "agy-daemon").getAbsolutePath(), pb.command().get(1));
            checkEquals("daemon action preserved", "start", pb.command().get(2));
            checkEquals("daemon HOME set", tmpFiles.getAbsolutePath(), env.get("HOME"));
            checkEquals("daemon PREFIX set", new File(tmpFiles, "usr").getAbsolutePath(), env.get("PREFIX"));
            checkEquals("daemon TMPDIR set", new File(tmpFiles, "usr/tmp").getAbsolutePath(), env.get("TMPDIR"));
            check("daemon TMPDIR created", new File(tmpFiles, "usr/tmp").isDirectory());
            check("daemon PATH prefixed with usr/bin", env.get("PATH").startsWith(usrBin.getAbsolutePath()));
            check("daemon LD_LIBRARY_PATH includes usr/lib", env.get("LD_LIBRARY_PATH").contains(usrLib.getAbsolutePath()));
            checkEquals("daemon LD_PRELOAD set", preload.getAbsolutePath(), env.get("LD_PRELOAD"));
            checkEquals("daemon SSL_CERT_FILE set", cert.getAbsolutePath(), env.get("SSL_CERT_FILE"));
            checkEquals("daemon AGY_APPLICATION_ID set", "com.agy.dev", env.get("AGY_APPLICATION_ID"));
            checkEquals("daemon AGY_GATEWAY_PORT set", "45161", env.get("AGY_GATEWAY_PORT"));

            File agyBin = new File(usrBin, "agy");
            agyBin.createNewFile();
            agyBin.setExecutable(true, false);
            String[] nativeCmd = CoreServerService.buildDaemonCommand(tmpFiles, "start");
            checkEquals("daemon prefers native agy when executable", agyBin.getAbsolutePath(), nativeCmd[0]);
            checkEquals("daemon subcommand passed to agy", "daemon", nativeCmd[1]);
            checkEquals("daemon action passed to agy", "start", nativeCmd[2]);
        } finally {
            deleteRecursively(tmpFiles);
        }
    }

    private static void testHostActivityResolverCascadeId() {
        checkEquals("sanitizeCascadeId accepts valid id",
                "conv-123_abc.def", HostActivityResolver.sanitizeCascadeId("conv-123_abc.def"));
        checkEquals("sanitizeCascadeId trims whitespace",
                "conv-9", HostActivityResolver.sanitizeCascadeId("  conv-9  "));
        check("sanitizeCascadeId rejects traversal", HostActivityResolver.sanitizeCascadeId("../bad") == null);
        check("sanitizeCascadeId rejects slash", HostActivityResolver.sanitizeCascadeId("a/b") == null);
        check("sanitizeCascadeId rejects empty", HostActivityResolver.sanitizeCascadeId("") == null);
        check("sanitizeCascadeId rejects null", HostActivityResolver.sanitizeCascadeId(null) == null);
        StringBuilder over = new StringBuilder();
        for (int i = 0; i < 129; i++) {
            over.append('a');
        }
        check("sanitizeCascadeId rejects >128 chars", HostActivityResolver.sanitizeCascadeId(over.toString()) == null);
    }

    private static void testVoiceBluetoothDeviceSelection() {
        check("bluetooth selector returns -1 for null",
                VoiceForegroundService.selectPreferredBluetoothDeviceType(null) == -1);
        check("bluetooth selector returns -1 for empty",
                VoiceForegroundService.selectPreferredBluetoothDeviceType(new int[0]) == -1);
        check("bluetooth selector ignores non-BT devices",
                VoiceForegroundService.selectPreferredBluetoothDeviceType(new int[]{1, 2}) == -1);
        check("bluetooth selector chooses SCO when available",
                VoiceForegroundService.selectPreferredBluetoothDeviceType(
                        new int[]{2, VoiceForegroundService.DEVICE_TYPE_BLUETOOTH_SCO})
                        == VoiceForegroundService.DEVICE_TYPE_BLUETOOTH_SCO);
        check("bluetooth selector prefers BLE headset over SCO",
                VoiceForegroundService.selectPreferredBluetoothDeviceType(
                        new int[]{VoiceForegroundService.DEVICE_TYPE_BLUETOOTH_SCO, VoiceForegroundService.DEVICE_TYPE_BLE_HEADSET})
                        == VoiceForegroundService.DEVICE_TYPE_BLE_HEADSET);
    }

    private static void testDoctorDaemonPidCheck() throws Exception {
        File tmp = createTempTestDir("agy_doc_pid_test_");
        try {
            File pidFile = new File(tmp, "daemon.pid");
            File procRoot = new File(tmp, "proc");
            check("missing pidFile yields -1", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == -1L);

            File proc4321 = new File(procRoot, "4321");
            proc4321.mkdirs();
            Files.write(pidFile.toPath(), "4321\n".getBytes("UTF-8"));
            Files.write(new File(proc4321, "cmdline").toPath(),
                    "python3\0/usr/bin/agy-daemon\0start\0".getBytes("UTF-8"));
            check("live agy-daemon pid detected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == 4321L);

            File proc4322 = new File(procRoot, "4322");
            proc4322.mkdirs();
            Files.write(pidFile.toPath(), "{\"pid\":4322}".getBytes("UTF-8"));
            Files.write(new File(proc4322, "cmdline").toPath(),
                    "python3\0/usr/bin/agy-daemon\0".getBytes("UTF-8"));
            check("live JSON agy-daemon pid detected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == 4322L);

            File proc4323 = new File(procRoot, "4323");
            proc4323.mkdirs();
            Files.write(pidFile.toPath(), "4323\n".getBytes("UTF-8"));
            Files.write(new File(proc4323, "cmdline").toPath(),
                    "sleep\00060\0".getBytes("UTF-8"));
            check("non-daemon process cmdline rejected", DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == -1L);
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        f.delete();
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
    }

    private static void testAppHtmlInjectorAssetVersioning() {
        String html = "<head>"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css\">"
                + "<script src=\"./generated/main.js\"></script>"
                + "<script src=\"./cached.js?v=1\"></script>"
                + "<script src=\"https://example.com/ext.js\"></script>"
                + "</head>";
        checkEquals("appendAssetVersion null unchanged", html, AppHtmlInjector.appendAssetVersion(html, null));
        checkEquals("appendAssetVersion empty unchanged", html, AppHtmlInjector.appendAssetVersion(html, ""));
        String versioned = AppHtmlInjector.appendAssetVersion(html, "20502_2.35.2_99");
        String expected = "<head>"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css?v=20502_2.35.2_99\">"
                + "<script src=\"./generated/main.js?v=20502_2.35.2_99\"></script>"
                + "<script src=\"./cached.js?v=1\"></script>"
                + "<script src=\"https://example.com/ext.js\"></script>"
                + "</head>";
        checkEquals("appendAssetVersion local js/css only", expected, versioned);
        String gwRewritten = AppHtmlInjector.rewriteLocalAssetsToGateway(expected, 45160);
        check("rewriteLocalAssetsToGateway rewrites css/js to 127.0.0.1:45160/assets/",
                gwRewritten.contains("href=\"http://127.0.0.1:45160/assets/compiled_tailwind.css?v=20502_2.35.2_99\"")
                        && gwRewritten.contains("src=\"http://127.0.0.1:45160/assets/generated/main.js?v=20502_2.35.2_99\"")
                        && gwRewritten.contains("https://example.com/ext.js"));

        String injected = AppHtmlInjector.injectWithValues(
                "<!doctype html><html><head><script src=\"./generated/main/main-00.js\"></script></head></html>",
                new org.json.JSONObject(),
                new org.json.JSONObject(),
                "csrf-1",
                "dark",
                "dark",
                "tok-1",
                0, 0, 0, 0, false,
                "20700_2.36.0_1");
        check("injectWithValues sets useWebSocket=false default",
                injected.contains("u.searchParams.set('useWebSocket','false')")
                        && injected.contains("window.history.replaceState"));
        check("injectWithValues versions startup_ready and main-00",
                injected.contains("./generated/patches/startup_ready.js?v=20700_2.36.0_1")
                        && injected.contains("./generated/main/main-00.js?v=20700_2.36.0_1"));
    }

    private static void testCoreEnvironmentMobileGoTuning() {
        check("mem limit default 0", CoreEnvironment.computeGoMemLimitMiB(0L) == 384L);
        check("mem limit default negative", CoreEnvironment.computeGoMemLimitMiB(-1024L) == 384L);
        check("mem limit floor 1GiB", CoreEnvironment.computeGoMemLimitMiB(1024L * 1024L * 1024L) == 256L);
        check("mem limit eighth 3GiB", CoreEnvironment.computeGoMemLimitMiB(3L * 1024L * 1024L * 1024L) == 384L);
        check("mem limit 8GiB", CoreEnvironment.computeGoMemLimitMiB(8L * 1024L * 1024L * 1024L) == 1024L);
        check("mem limit cap 12GiB", CoreEnvironment.computeGoMemLimitMiB(12L * 1024L * 1024L * 1024L) == 1536L);
        check("mem limit cap 16GiB", CoreEnvironment.computeGoMemLimitMiB(16L * 1024L * 1024L * 1024L) == 1536L);

        check("gogc 100 on >=8GiB", CoreEnvironment.computeGoGcPercent(12L * 1024L * 1024L * 1024L) == 100);
        check("gogc 50 on 4GiB", CoreEnvironment.computeGoGcPercent(4L * 1024L * 1024L * 1024L) == 50);

        check("gomaxprocs default 0", CoreEnvironment.computeGoMaxProcs(0) == 4);
        check("gomaxprocs floor 1", CoreEnvironment.computeGoMaxProcs(1) == 2);
        check("gomaxprocs mid 4", CoreEnvironment.computeGoMaxProcs(4) == 4);
        check("gomaxprocs cap 8", CoreEnvironment.computeGoMaxProcs(8) == 6);
    }

    private static void testRuntimeManagerCpuFeatures() {
        check("cpuinfo null", !RuntimeManager.cpuSupportsAllEmulatedFeatures(null));
        check("cpuinfo empty", !RuntimeManager.cpuSupportsAllEmulatedFeatures(""));
        String fullCpuInfo = "processor\t: 0\nBogoMIPS\t: 38.40\n"
                + "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp "
                + "cpuid asimdrdm jscvt fcma lrcpc dcpop sha3 sm3 sm4 asimddp sha512 sve "
                + "asimdfhm dit uscat ilrcpc flagm ssbs\n";
        check("cpuinfo all 6 emulated features supported",
                RuntimeManager.cpuSupportsAllEmulatedFeatures(fullCpuInfo));
        String missingIlrcpc = "Features\t: fp asimd atomics asimddp asimdrdm fcma lrcpc\n";
        check("cpuinfo missing ilrcpc rejected",
                !RuntimeManager.cpuSupportsAllEmulatedFeatures(missingIlrcpc));
        String wrongKey = "ProcessorFeatures\t: atomics asimddp asimdrdm fcma lrcpc ilrcpc\n";
        check("cpuinfo non-Features key ignored",
                !RuntimeManager.cpuSupportsAllEmulatedFeatures(wrongKey));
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

    private static void testUpdateCheckerHelpers() throws Exception {
        check("compareSemver newer major/minor", UpdateChecker.compareSemver("v2.6.0", "2.5.2") > 0);
        check("compareSemver equal with v prefix", UpdateChecker.compareSemver("2.5.2", "v2.5.2") == 0);
        check("compareSemver numeric segment 10 > 2", UpdateChecker.compareSemver("2.5.10", "2.5.2") > 0);
        check("compareSemver ignores pre-release suffix", UpdateChecker.compareSemver("2.5.2-beta", "2.5.2") == 0);
        check("compareSemver older", UpdateChecker.compareSemver("2.5.1", "2.6.0") < 0);
        check("compareSemver null < numeric", UpdateChecker.compareSemver(null, "1.0.0") < 0);

        check("pickApkAssetUrl null release falls back to releases page",
                "https://github.com/fatxlist/antigravity-android/releases".equals(UpdateChecker.pickApkAssetUrl(null)));

        JSONObject release = new JSONObject();
        release.put("html_url", "https://github.com/fatxlist/antigravity-android/releases/tag/v2.6.0");
        JSONArray assets = new JSONArray();
        JSONObject debugApk = new JSONObject();
        debugApk.put("name", "antigravity-debug.apk");
        debugApk.put("browser_download_url", "https://example.com/antigravity-debug.apk");
        assets.put(debugApk);
        JSONObject primaryApk = new JSONObject();
        primaryApk.put("name", "antigravity.apk");
        primaryApk.put("browser_download_url", "https://example.com/antigravity.apk");
        assets.put(primaryApk);
        release.put("assets", assets);
        checkEquals("pickApkAssetUrl prefers antigravity.apk",
                "https://example.com/antigravity.apk", UpdateChecker.pickApkAssetUrl(release));

        JSONObject httpRelease = new JSONObject();
        JSONObject insecureAsset = new JSONObject();
        insecureAsset.put("name", "antigravity.apk");
        insecureAsset.put("browser_download_url", "http://example.com/antigravity.apk");
        httpRelease.put("assets", new JSONArray().put(insecureAsset));
        httpRelease.put("html_url", "https://github.com/fatxlist/antigravity-android/releases/tag/v2.6.0");
        checkEquals("pickApkAssetUrl rejects non-https asset url",
                "https://github.com/fatxlist/antigravity-android/releases/tag/v2.6.0",
                UpdateChecker.pickApkAssetUrl(httpRelease));

        // Changelog preview + SHA-256 checksum extraction
        String md = "<!-- hidden -->\n## Highlights\n- **Faster** [OTA](https://example.com) sync\n"
                + "```bash\necho ok\n```\n`v2.7.0` ready\n\n\nExtra details";
        String preview = UpdateChecker.extractChangelogPreview(md, 120);
        check("extractChangelogPreview strips comments and links",
                !preview.contains("hidden") && !preview.contains("https://example.com")
                        && !preview.contains("```") && preview.contains("Highlights")
                        && preview.contains("Faster OTA sync"));
        check("extractChangelogPreview honors maxChars",
                UpdateChecker.extractChangelogPreview(md, 20).length() <= 20);

        String validHex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        JSONObject digestRel = new JSONObject();
        JSONObject digestApk = new JSONObject();
        digestApk.put("name", "antigravity.apk");
        digestApk.put("browser_download_url", "https://example.com/antigravity.apk");
        digestApk.put("digest", "sha256:" + validHex.toUpperCase(java.util.Locale.US));
        digestRel.put("assets", new JSONArray().put(digestApk));
        checkEquals("extractAssetSha256 reads GitHub asset digest",
                validHex, UpdateChecker.extractAssetSha256(digestRel, "antigravity.apk"));

        JSONObject bodyRel = new JSONObject();
        JSONObject bodyApk = new JSONObject();
        bodyApk.put("name", "antigravity.apk");
        bodyApk.put("browser_download_url", "https://example.com/antigravity.apk");
        JSONObject shaAsset = new JSONObject();
        shaAsset.put("name", "antigravity.apk.sha256");
        shaAsset.put("browser_download_url", "https://example.com/antigravity.apk.sha256");
        bodyRel.put("assets", new JSONArray().put(bodyApk).put(shaAsset));
        bodyRel.put("body", "Checksum:\n" + validHex + "  antigravity.apk\n");
        checkEquals("extractAssetSha256 parses body checksum",
                validHex, UpdateChecker.extractAssetSha256(bodyRel, "antigravity.apk"));
        checkEquals("pickChecksumAssetUrl finds .sha256 sidecar asset",
                "https://example.com/antigravity.apk.sha256",
                UpdateChecker.pickChecksumAssetUrl(bodyRel, "antigravity.apk"));
        check("extractAssetSha256 returns null when absent",
                UpdateChecker.extractAssetSha256(release, "antigravity.apk") == null);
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

    private static void testCoreEnvironmentCpuAndSidecars() {
        CoreEnvironment.CpuFeatures midRange = CoreEnvironment.parseCpuFeatures(
                "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32\n", true, "qcom", "kona");
        check("midRange keeps aes/sha1/sha2", midRange.hasAes && midRange.hasSha1 && midRange.hasSha2 && !midRange.hasAtomics);
        checkEquals("midRange disables only atomics", "arm64.atomics=off", CoreEnvironment.buildArmGodebugFlags(midRange));

        CoreEnvironment.CpuFeatures mt676x = CoreEnvironment.parseCpuFeatures(
                "Features\t: fp asimd aes\n", true, "mt6765", "k65v1");
        check("mt676x detected", mt676x.isMt676x);
        check("mt676x disables cpu.all", CoreEnvironment.buildArmGodebugFlags(mt676x).contains("cpu.all=off"));
        check("mt676x disables sidecars", !CoreEnvironment.isSidecarsSupported(mt676x, false, 8L * 1024 * 1024 * 1024));

        CoreEnvironment.CpuFeatures flagship = new CoreEnvironment.CpuFeatures(true, true, true, true, true, false, true);
        check("flagship 6GB enables sidecars", CoreEnvironment.isSidecarsSupported(flagship, false, 5600L * 1024 * 1024));
        check("4GB device disables sidecars", !CoreEnvironment.isSidecarsSupported(flagship, false, 3800L * 1024 * 1024));
        check("isLowRamDevice disables sidecars", !CoreEnvironment.isSidecarsSupported(flagship, true, 8L * 1024 * 1024 * 1024));
    }

    private static void testCoreLogWriterRotation() throws Exception {
        File tmpDir = createTempTestDir("agy_log_rot_");
        try {
            CoreLogWriter.RotatingWriter writer = CoreLogWriter.open(tmpDir, "core.log", 1024L);
            String chunk = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
            for (int i = 0; i < 30; i++) {
                CoreLogWriter.writeRedactedLine(writer, i + ":" + chunk, false);
            }
            CoreLogWriter.closeQuietly(writer);

            File cur = new File(tmpDir, "logs/core.log");
            File prev = new File(tmpDir, "logs/core.prev.log");
            check("core.log exists after rotation", cur.isFile());
            check("core.prev.log created by in-session rotation", prev.isFile());
            check("current core.log bounded <= maxBytes", cur.length() <= 1024L);
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCommandHistoryAndLogRingBuffer() {
        CommandHistory hist = new CommandHistory(10);
        for (int i = 0; i < 15; i++) {
            hist.record(new CommandRecord("id-" + i, 1000L + i, "echo " + i, 0, 1L, "", "", "SUCCESS", "test"));
        }
        List<CommandRecord> recentCmds = hist.getRecent(3);
        check("CommandHistory getRecent count == 3", recentCmds.size() == 3);
        checkEquals("CommandHistory oldest retained in window", "id-12", recentCmds.get(0).id);
        checkEquals("CommandHistory newest retained", "id-14", recentCmds.get(2).id);

        LogRingBuffer buf = new LogRingBuffer(50);
        for (int i = 0; i < 65; i++) {
            buf.append("core", "INFO", "line-" + i);
        }
        List<LogRingBuffer.LogEntry> recentLogs = buf.getRecent(4);
        check("LogRingBuffer getRecent count == 4", recentLogs.size() == 4);
        checkEquals("LogRingBuffer oldest retained in window", "line-61", recentLogs.get(0).text);
        checkEquals("LogRingBuffer newest retained", "line-64", recentLogs.get(3).text);
    }

    private static void testExpandFileChooserMimeTypes() {
        check("empty acceptTypes returns empty", MainActivity.expandFileChooserMimeTypes(new String[0]).length == 0);
        List<String> expanded = Arrays.asList(MainActivity.expandFileChooserMimeTypes(new String[]{"image/*", ".md"}));
        check("keeps image/*", expanded.contains("image/*"));
        check("adds text/* for skills/docs", expanded.contains("text/*"));
        check("adds application/json", expanded.contains("application/json"));
        check("adds application/octet-stream", expanded.contains("application/octet-stream"));

        List<String> wildcard = Arrays.asList(MainActivity.expandFileChooserMimeTypes(new String[]{"*/*"}));
        check("wildcard keeps */* without redundant extras", wildcard.size() == 1 && "*/*".equals(wildcard.get(0)));
    }

    private static void testVpnSafeDnsAndNetworkWriter() {
        List<String> ordered = DnsCollector.filterAndOrderDns(
                Arrays.asList("0.0.0.0", "127.0.0.1", "fe80::1%wlan0", "2001:4860:4860::8888", "100.100.100.100", "100.100.100.100"));
        check("DnsCollector puts IPv4 before IPv6 and dedupes", ordered.size() == 2 && "100.100.100.100".equals(ordered.get(0)) && "2001:4860:4860::8888".equals(ordered.get(1)));
        List<String> fallback = DnsCollector.filterAndOrderDns(Arrays.asList("0.0.0.0", "::1"));
        check("DnsCollector fallback has 1.1.1.1", !fallback.isEmpty() && "1.1.1.1".equals(fallback.get(0)));

        String resolv = NetworkConfigWriter.formatResolvConf(ordered);
        check("resolv.conf omits rotate", !resolv.contains("rotate"));
        check("resolv.conf contains primary VPN DNS", resolv.contains("nameserver 100.100.100.100\n"));
    }

    private static void testManagedDocRefreshAndBootstrapCleanup() throws Exception {
        File tmpDir = createTempTestDir("agy_p2_test_");
        try {
            File doc = new File(tmpDir, "AGENTS.md");
            check("initial seed writes file", OnboardingSeeder.refreshManagedDocText("v1-doc", doc));
            checkEquals("initial doc content", "v1-doc", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            check("same bundled doc is no-op", !OnboardingSeeder.refreshManagedDocText("v1-doc", doc));
            check("unmodified doc refreshes on upgrade", OnboardingSeeder.refreshManagedDocText("v2-doc", doc));
            checkEquals("upgraded doc content", "v2-doc", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            Files.write(doc.toPath(), "user-custom-rules".getBytes(StandardCharsets.UTF_8));
            check("user-modified doc is preserved on upgrade", !OnboardingSeeder.refreshManagedDocText("v3-doc", doc));
            checkEquals("preserved custom doc", "user-custom-rules", new String(Files.readAllBytes(doc.toPath()), StandardCharsets.UTF_8));

            File prefix = new File(tmpDir, "prefix");
            File binDir = new File(prefix, "bin");
            check("mkdirs prefix/bin", binDir.mkdirs());
            File stale = new File(binDir, "stale");
            Files.write(stale.toPath(), "x".getBytes(StandardCharsets.UTF_8));
            File staged = new File(prefix, "bootstrap123.tar");
            Files.write(staged.toPath(), "tar".getBytes(StandardCharsets.UTF_8));
            BootstrapExtractor.cleanPrefixExcept(prefix, staged);
            check("partial bin dir cleaned before fallback", !binDir.exists());
            check("staged archive preserved", staged.isFile());
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testNativeObserverComponents() throws Exception {
        // 1. ConnectFrameReader normal + oversized drain + EOF
        java.io.ByteArrayOutputStream reqOut = new java.io.ByteArrayOutputStream();
        byte[] samplePayload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        ConnectFrameReader.writeRequest(reqOut, samplePayload);
        java.io.ByteArrayInputStream reqIn = new java.io.ByteArrayInputStream(reqOut.toByteArray());
        ConnectFrameReader.Frame frame = ConnectFrameReader.next(reqIn);
        check("ConnectFrameReader reads written frame", frame != null && !frame.truncated && !frame.isEndStream());
        checkEquals("ConnectFrameReader payload roundtrip", "{\"ok\":true}",
                new String(frame.payload, StandardCharsets.UTF_8));
        check("ConnectFrameReader clean EOF returns null", ConnectFrameReader.next(reqIn) == null);

        // Oversized frame (> MAX_MESSAGE_BYTES) drains cleanly and stays synchronized for next frame
        int overSize = ConnectFrameReader.MAX_MESSAGE_BYTES + 128;
        java.io.ByteArrayOutputStream multiOut = new java.io.ByteArrayOutputStream();
        multiOut.write(0);
        multiOut.write((overSize >>> 24) & 255);
        multiOut.write((overSize >>> 16) & 255);
        multiOut.write((overSize >>> 8) & 255);
        multiOut.write(overSize & 255);
        byte[] big = new byte[overSize];
        big[0] = '{';
        big[1] = '}';
        multiOut.write(big);
        ConnectFrameReader.writeRequest(multiOut, "{\"end\":true}".getBytes(StandardCharsets.UTF_8));
        java.io.ByteArrayInputStream multiIn = new java.io.ByteArrayInputStream(multiOut.toByteArray());
        ConnectFrameReader.Frame f1 = ConnectFrameReader.next(multiIn);
        ConnectFrameReader.Frame f2 = ConnectFrameReader.next(multiIn);
        check("ConnectFrameReader marks oversized truncated", f1 != null && f1.truncated && f1.payload.length == ConnectFrameReader.MAX_MESSAGE_BYTES);
        check("ConnectFrameReader stays synchronized after drain", f2 != null && "{\"end\":true}".equals(new String(f2.payload, StandardCharsets.UTF_8)));

        // 2. AgentTaskTracker transition filter
        AgentTaskTracker tracker = new AgentTaskTracker(1000L);
        check("initial IDLE does not emit FINISHED",
                tracker.observe("conv-1", AgentTaskTracker.IDLE, true, "", 100L).event == AgentTaskTracker.Event.NONE);
        check("RUNNING emits STARTED",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "Reading", 200L).event == AgentTaskTracker.Event.STARTED);
        check("IDLE+fullyIdle emits FINISHED",
                tracker.observe("conv-1", AgentTaskTracker.IDLE, true, "", 500L).event == AgentTaskTracker.Event.FINISHED);
        check("stale WebView RUNNING within grace period ignored",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "Reading", 1000L, false).event == AgentTaskTracker.Event.NONE);
        check("native RUNNING overrides grace period",
                tracker.observe("conv-1", AgentTaskTracker.RUNNING, false, "New", 1000L, true).event == AgentTaskTracker.Event.STARTED);

        // 3. AgentCompletionQueue dedup & visible suppression
        final long[] now = new long[]{10_000L};
        final List<String> posted = new java.util.ArrayList<>();
        final String[] visibleId = new String[]{""};
        AgentCompletionQueue q = new AgentCompletionQueue(
                new AgentCompletionQueue.Clock() {
                    @Override public long now() { return now[0]; }
                },
                new AgentCompletionQueue.Scheduler() {
                    @Override public void schedule(Runnable task, long delayMs) {
                        if (delayMs == 0L) {
                            task.run();
                        }
                    }
                    @Override public void cancel(Runnable task) {}
                },
                new AgentCompletionQueue.Output() {
                    @Override public boolean isVisible(String id) { return id.equals(visibleId[0]); }
                    @Override public boolean post(AgentCompletionQueue.Entry entry, boolean headsUp) {
                        posted.add(entry.id + ":" + headsUp);
                        return true;
                    }
                    @Override public void save(List<AgentCompletionQueue.Entry> pending) {}
                },
                Collections.<AgentCompletionQueue.Entry>emptyList());
        visibleId[0] = "chat-open";
        q.enqueue(new AgentCompletionQueue.Entry("chat-open", 1000L, true));
        check("visible chat suppresses headsUp", posted.size() == 1 && "chat-open:false".equals(posted.get(0)));
        q.enqueue(new AgentCompletionQueue.Entry("chat-bg", 2000L, true));
        check("background chat posts headsUp", posted.size() == 2 && "chat-bg:true".equals(posted.get(1)));

        // 4. Cross-source completion deduplication
        com.agy.bridge.AgentNotifications.resetCompletionDedupeForTest();
        check("first completion claim succeeds",
                com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 50_000L));
        check("duplicate completion within 45s suppressed",
                !com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 60_000L));
        check("completion after 45s window allowed",
                com.agy.bridge.AgentNotifications.tryClaimCompletionSlot("conv-dedupe-1", 100_000L));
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

    private static void testCoreInstallerWarmLaunchFastPath() throws Exception {
        File tmpDir = createTempTestDir("agy_warm_fastpath_");
        try {
            File appData = new File(tmpDir, "appData");
            File binDir = new File(tmpDir, "bin");
            appData.mkdirs();
            binDir.mkdirs();

            check("warm fast path false when state/bridge files missing",
                    !CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, false));

            Files.write(new File(appData, "jetski_state.pbtxt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(appData, "antigravity_state.pbtxt").toPath(), "x".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "bash").toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(binDir, "xdg-open").toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));

            check("warm fast path true without env when critical files exist",
                    CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, false));
            check("warm fast path false with env when .agy-bridges missing",
                    !CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, true));

            Files.write(new File(binDir, ".agy-bridges").toPath(), "7\n".getBytes(StandardCharsets.UTF_8));
            check("warm fast path true with env when .agy-bridges present",
                    CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, true));
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCoreInstallerWipeHandlesSymlinks() throws Exception {
        File tmpDir = createTempTestDir("agy_wipe_symlinks_");
        try {
            File filesDir = new File(tmpDir, "files");
            File runtimeDir = new File(filesDir, "runtime");
            File binDir = new File(runtimeDir, "bin");
            File geminiDir = new File(filesDir, ".gemini");
            File externalDir = new File(tmpDir, "external_dir");
            binDir.mkdirs();
            geminiDir.mkdirs();
            externalDir.mkdirs();

            File keepGemini = new File(geminiDir, "keep.txt");
            File keepExternal = new File(externalDir, "keep.txt");
            Files.write(keepGemini.toPath(), "user-data".getBytes(StandardCharsets.UTF_8));
            Files.write(keepExternal.toPath(), "outside".getBytes(StandardCharsets.UTF_8));

            File agyBin = new File(binDir, "agy");
            Files.write(agyBin.toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            Files.createSymbolicLink(new File(binDir, "a_link").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "bash").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "sh").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "z_link").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(binDir, "broken").toPath(), java.nio.file.Paths.get("does_not_exist"));
            Files.createSymbolicLink(new File(binDir, "ext_link").toPath(), externalDir.toPath());
            Files.createSymbolicLink(new File(binDir, "gem_link").toPath(), geminiDir.toPath());

            CoreInstaller.wipeDirectory(filesDir, runtimeDir);
            check("wipeDirectory removed runtime dir with symlinks",
                    !runtimeDir.exists() && !Files.isSymbolicLink(runtimeDir.toPath()));
            check("wipeDirectory preserved .gemini data", keepGemini.isFile());
            check("wipeDirectory preserved external dir via symlink", keepExternal.isFile());

            File stuckDir = new File(filesDir, "stuck_runtime/bin");
            stuckDir.mkdirs();
            Files.createSymbolicLink(new File(stuckDir, "bash").toPath(), java.nio.file.Paths.get("agy"));
            Files.createSymbolicLink(new File(stuckDir, "git").toPath(), java.nio.file.Paths.get("agy"));
            CoreInstaller.wipeDirectory(filesDir, new File(filesDir, "stuck_runtime"));
            check("wipeDirectory removed directory containing only dangling symlinks",
                    !new File(filesDir, "stuck_runtime").exists());

            CoreInstaller.wipeDirectory(filesDir, new File(filesDir, "nonexistent"));
            check("wipeDirectory missing dir is no-op", !new File(filesDir, "nonexistent").exists());

            boolean rejectedGemini = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, geminiDir);
            } catch (java.io.IOException expected) {
                rejectedGemini = true;
            }
            check("wipeDirectory refuses .gemini", rejectedGemini && keepGemini.isFile());

            boolean rejectedExternal = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, externalDir);
            } catch (java.io.IOException expected) {
                rejectedExternal = true;
            }
            check("wipeDirectory refuses outside filesDir", rejectedExternal && keepExternal.isFile());

            boolean rejectedFilesDir = false;
            try {
                CoreInstaller.wipeDirectory(filesDir, filesDir);
            } catch (java.io.IOException expected) {
                rejectedFilesDir = true;
            }
            check("wipeDirectory refuses filesDir root", rejectedFilesDir && filesDir.isDirectory());
        } finally {
            deleteRecursively(tmpDir);
        }
    }

    private static void testCoreRuntimeStateCsrfToken() {
        CoreRuntimeState.resetCsrfToken();
        String first = CoreRuntimeState.getOrCreateCsrfToken();
        check("getOrCreateCsrfToken non-empty", first != null && first.length() >= 32);
        String second = CoreRuntimeState.getOrCreateCsrfToken();
        check("getOrCreateCsrfToken returns identical token within session", first.equals(second));

        CoreRuntimeState.resetCsrfToken();
        String rotated = CoreRuntimeState.getOrCreateCsrfToken();
        check("resetCsrfToken rotates to new non-empty token",
                rotated != null && rotated.length() >= 32 && !rotated.equals(first));
        CoreRuntimeState.resetCsrfToken();
    }

    public static void main(String[] args) throws Exception {
        testGatewayAuth();
        testOAuthTokenStore();
        testAppFileProviderDenyList();
        testDocumentsContractHelper();
        testOnboardingSeederUuid();
        testEdgeToEdge();
        testCoreEventWatcherFatalFilter();
        testRequestCodeUniqueness();
        testThemeColors();
        testCoreServerDaemonEnv();
        testHostActivityResolverCascadeId();
        testVoiceBluetoothDeviceSelection();
        testDoctorDaemonPidCheck();
        testDoctorTerminalAndGithubMcpMigration();
        testSensitiveDataRedactor();
        testAppHtmlInjectorAssetVersioning();
        testCoreEnvironmentMobileGoTuning();
        testRuntimeManagerCpuFeatures();
        testCrashRecorderPrune();
        testUpdateCheckerHelpers();
        testAccountVaultStore();
        testSafPathResolver();
        testCoreEnvironmentCpuAndSidecars();
        testCoreLogWriterRotation();
        testCommandHistoryAndLogRingBuffer();
        testExpandFileChooserMimeTypes();
        testVpnSafeDnsAndNetworkWriter();
        testManagedDocRefreshAndBootstrapCleanup();
        testNativeObserverComponents();
        testPhase5MultiAccountAndBackup();
        testCoreInstallerWarmLaunchFastPath();
        testCoreInstallerWipeHandlesSymlinks();
        testCoreRuntimeStateCsrfToken();
        testLoopbackSidecarProxyAndCsp();
        testPhase2OAuthAndUrlFilters();
        testNativeObserverCapacityAndEviction();
        testPhase4QuotaDashboardAndSafeDelete();
        testExternalModelStoreAndSecurity();
        testWakeLockHolderLeases();
        testCoreEnvironmentSigillFallback();
        testLocalAssetServerCache();
        testPhase1ProcessDrainAndPowerTimeout();
        testPhase2RuntimeHardening();
        testPhase3StartupAndUnpackOptimizations();
        testPhase4EnvAgySync();
        testCoreIdleShutdownPolicyAndController();
        testResourceOptimizations();
        testTier1ForkPortAdditions();
        testMultiProcessCoreIpcAndReclaim();
        System.out.println("[OK] Java unit tests passed (" + passed + " checks).");
    }

    private static void testTier1ForkPortAdditions() throws Exception {
        check("TextZoomPrefs clamps low", TextZoomPrefs.clamp(30) == TextZoomPrefs.MIN_ZOOM);
        check("TextZoomPrefs keeps mid", TextZoomPrefs.clamp(125) == 125);
        check("TextZoomPrefs clamps high", TextZoomPrefs.clamp(250) == TextZoomPrefs.MAX_ZOOM);

        File tmpRoot = createTempTestDir("agy_tier1_test_");
        try {
            File daemonDir = new File(tmpRoot, "daemon");
            check("daemon dir created", daemonDir.mkdirs());
            File staleHub = new File(daemonDir, "hub_9999999.json");
            File otherFile = new File(daemonDir, "keep.json");
            AtomicFileWriter.writeText(staleHub, "{\"pid\":9999999}\n");
            AtomicFileWriter.writeText(otherFile, "{\"ok\":true}\n");
            int pruned = CoreServerService.pruneStaleHubFiles(daemonDir);
            check("pruned stale hub file", pruned == 1 && !staleHub.exists() && otherFile.exists());

            checkEquals("extractPackageName com.agy", "com.agy",
                    TermuxPrefixRewriter.extractPackageName("/data/data/com.agy/files/usr"));

            byte[] tData = "/data/data/com.termux".getBytes(StandardCharsets.ISO_8859_1);
            byte[] rData = "/data/data/com.agy///".getBytes(StandardCharsets.ISO_8859_1);
            File elfFile = new File(tmpRoot, "sample_elf");
            byte[] elfBytes = new byte[64];
            elfBytes[0] = 0x7f;
            elfBytes[1] = 'E';
            elfBytes[2] = 'L';
            elfBytes[3] = 'F';
            System.arraycopy(tData, 0, elfBytes, 24, tData.length);
            AtomicFileWriter.writeBytes(elfFile, elfBytes);
            check("patchElfFile rewrites termux prefix", TermuxPrefixRewriter.patchElfFile(elfFile, tData, rData));
            String patchedElfStr = new String(Files.readAllBytes(elfFile.toPath()), StandardCharsets.ISO_8859_1);
            check("patched ELF contains com.agy///", patchedElfStr.contains("/data/data/com.agy///"));

            File nonElf = new File(tmpRoot, "plain.txt");
            AtomicFileWriter.writeText(nonElf, "hello /data/data/com.termux world");
            check("patchElfFile skips non-ELF", !TermuxPrefixRewriter.patchElfFile(nonElf, tData, rData));

            File bashFile = new File(tmpRoot, "bash");
            byte[] p1 = "/data/data/com.termux/files/usr/etc/profile\0".getBytes(StandardCharsets.ISO_8859_1);
            byte[] bashBytes = new byte[80];
            System.arraycopy(p1, 0, bashBytes, 10, p1.length);
            AtomicFileWriter.writeBytes(bashFile, bashBytes);
            TermuxPrefixRewriter.patchBashBinary(bashFile);
            String bashStr = new String(Files.readAllBytes(bashFile.toPath()), StandardCharsets.ISO_8859_1);
            check("patchBashBinary removes termux profile path",
                    !bashStr.contains("com.termux") && bashStr.contains("/etc/profile\0"));
        } finally {
            deleteRecursively(tmpRoot);
        }
    }

    private static void testLoopbackSidecarProxyAndCsp() throws Exception {
        // 1. Verify AppHtmlInjector CSP allows loopback images for sidecar assets
        String injected = AppHtmlInjector.injectWithValues(
                "<!doctype html><html><head></head><body></body></html>",
                new JSONObject(),
                new JSONObject(),
                "csrf-tok",
                "dark",
                "dark",
                "bridge-tok",
                0, 0, 0, 0, false, "1");
        check("CSP img-src permits 127.0.0.1 & localhost",
                injected.contains("img-src 'self' https: data: blob: http://127.0.0.1:* http://localhost:*"));

        // 2. Verify LoopbackSidecarProxy captures ?token= & Set-Cookie and replays X-Sidecar-Token
        final java.util.List<String> seenTokens = new java.util.ArrayList<>();
        final java.util.List<String> seenCookies = new java.util.ArrayList<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = srv.getAddress().getPort();
        srv.createContext("/", new HttpHandler() {
            @Override
            public void handle(HttpExchange ex) throws java.io.IOException {
                seenTokens.add(ex.getRequestHeaders().getFirst("X-Sidecar-Token"));
                seenCookies.add(ex.getRequestHeaders().getFirst("Cookie"));
                if ("/".equals(ex.getRequestURI().getPath())) {
                    ex.getResponseHeaders().add("Set-Cookie", "sid=cookie42; Path=/; HttpOnly");
                }
                byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, body.length);
                try (java.io.OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            }
        });
        srv.start();
        try {
            LoopbackSidecarProxy proxy = new LoopbackSidecarProxy();
            checkEquals("query token extraction", "sec_tok_1",
                    LoopbackSidecarProxy.extractSidecarTokenFromQuery("a=1&token=sec_tok_1&b=2"));

            // Non-loopback host rejected
            check("non-loopback rejected",
                    proxy.fetchUpstream("https://example.com:" + port + "/", "GET", null, 45157) == null);
            // Core engine port excluded
            check("core engine port excluded",
                    proxy.fetchUpstream("http://127.0.0.1:" + port + "/", "GET", null, port) == null);

            // First request with ?token=... captures token & Set-Cookie
            LoopbackSidecarProxy.ProxyOutcome out1 = proxy.fetchUpstream(
                    "http://127.0.0.1:" + port + "/?token=sidecar_abc", "GET", null, 45157);
            check("first proxied request succeeds", out1 != null && out1.status == 200);
            if (out1 != null && out1.bodyStream != null) {
                out1.bodyStream.close();
            }

            // Follow-up subresource request without ?token= receives X-Sidecar-Token + Cookie
            LoopbackSidecarProxy.ProxyOutcome out2 = proxy.fetchUpstream(
                    "http://127.0.0.1:" + port + "/app.js", "GET", null, 45157);
            check("second proxied request succeeds", out2 != null && out2.status == 200);
            if (out2 != null && out2.bodyStream != null) {
                out2.bodyStream.close();
            }

            check("two upstream requests observed", seenTokens.size() == 2);
            checkEquals("first request sends X-Sidecar-Token", "sidecar_abc", seenTokens.get(0));
            checkEquals("second request replays X-Sidecar-Token", "sidecar_abc", seenTokens.get(1));
            check("second request replays cookie",
                    seenCookies.get(1) != null && seenCookies.get(1).contains("sid=cookie42"));

            // Explicit X-Sidecar-Token header overrides cached port token
            Map<String, String> customHdr = new HashMap<>();
            customHdr.put("x-sidecar-token", "override_xyz");
            LoopbackSidecarProxy.ProxyOutcome out3 = proxy.fetchUpstream(
                    "http://localhost:" + port + "/api/data", "GET", customHdr, 45157);
            check("third request succeeds", out3 != null && out3.status == 200);
            if (out3 != null && out3.bodyStream != null) {
                out3.bodyStream.close();
            }
            checkEquals("explicit X-Sidecar-Token preserved", "override_xyz", seenTokens.get(2));

            proxy.reset();
        } finally {
            srv.stop(0);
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

    private static void testNativeObserverCapacityAndEviction() {
        check("NativeAgentStateObserver MAX_WATCHES optimized to 4",
                com.agy.core.NativeAgentStateObserver.MAX_WATCHES == 4);
        java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
        map.put("c1", "w1");
        map.put("c2", "w2");
        map.put("c3", "w3");
        check("does not evict below capacity",
                com.agy.core.NativeAgentStateObserver.evictOldestIfAtCapacity(
                        map, com.agy.core.NativeAgentStateObserver.MAX_WATCHES) == null);
        map.put("c4", "w4");
        String evicted = com.agy.core.NativeAgentStateObserver.evictOldestIfAtCapacity(
                map, com.agy.core.NativeAgentStateObserver.MAX_WATCHES);
        checkEquals("evicts oldest watch when at MAX_WATCHES", "c1", evicted);
        check("evicted entry removed cleanly", map.size() == 3 && !map.containsKey("c1"));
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

    private static final class FakeClock implements WakeLockHolder.Clock {
        long nowMs;

        FakeClock(long start) {
            this.nowMs = start;
        }

        @Override
        public long nowMs() {
            return nowMs;
        }
    }

    private static void testWakeLockHolderLeases() {
        FakeClock clock = new FakeClock(1_000_000L);
        WakeLockHolder holder = new WakeLockHolder(clock);

        check("inactive service never holds", !holder.shouldHold());
        check("clampLeaseMs floor", WakeLockHolder.clampLeaseMs(0L) == WakeLockHolder.MIN_LEASE_MS);
        check("clampLeaseMs ceiling", WakeLockHolder.clampLeaseMs(Long.MAX_VALUE) == WakeLockHolder.MAX_LEASE_MS);

        holder.setServiceActive(null, true);
        check("boot lease holds", holder.shouldHold());
        check("boot lease deadline",
                holder.getLeaseUntilMs() == 1_000_000L + WakeLockHolder.BOOT_LEASE_MS);

        holder.endBootLease(null);
        check("boot lease shrinks to the post-boot grace",
                holder.getLeaseUntilMs() == 1_000_000L + WakeLockHolder.POST_BOOT_GRACE_MS);
        clock.nowMs += WakeLockHolder.POST_BOOT_GRACE_MS + 1L;
        check("grace expiry drops the lock", !holder.shouldHold());
        check("expired lease releases the OS lock", !holder.isHeld());

        holder.acquireRef(null, "gateway");
        holder.acquireRef(null, "gateway");
        check("nested acquireRef counts twice", holder.getRefCount("gateway") == 2);
        check("outstanding ref holds", holder.shouldHold());
        holder.releaseRef("gateway");
        check("first release keeps one ref", holder.getRefCount("gateway") == 1 && holder.shouldHold());
        holder.releaseRef("gateway");
        check("last release clears the ref", holder.getRefCount("gateway") == 0);
        check("refs alone do not extend the lease", !holder.shouldHold());
        holder.releaseRef("gateway");
        check("release without a ref is a no-op", holder.getRefCount("gateway") == 0);

        holder.setTagHeld(null, "agent", true);
        check("tag hold keeps the lock", holder.shouldHold());
        holder.setTagHeld(null, "agent", false);
        check("tag release drops the lock", !holder.shouldHold());

        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        long firstRenew = holder.getLeaseUntilMs();
        check("throttled renew extends the lease",
                firstRenew == clock.nowMs + WakeLockHolder.ACTIVITY_LEASE_MS);
        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        check("renew inside the throttle window is ignored", holder.getLeaseUntilMs() == firstRenew);
        clock.nowMs += 5_001L;
        holder.renewLeaseThrottled(null, WakeLockHolder.ACTIVITY_LEASE_MS, 5_000L);
        check("renew after the throttle window applies", holder.getLeaseUntilMs() > firstRenew);

        holder.release();
        check("release() clears the service state", !holder.shouldHold());
    }

    private static void testCoreEnvironmentSigillFallback() {
        CoreEnvironment.CpuFeatures reliable =
                new CoreEnvironment.CpuFeatures(true, true, true, true, true, false, true);
        checkEquals("detected CPU keeps its flags", "", CoreEnvironment.buildArmGodebugFlags(reliable, false));
        check("forced safe flags disable every arm64 extension",
                CoreEnvironment.buildArmGodebugFlags(reliable, true).startsWith("cpu.all=off,"));

        try {
            check("safe fallback starts disabled", !CoreEnvironment.isSafeArmGodebugFallbackEnabled());
            CoreEnvironment.enableSafeArmGodebugFallback();
            check("safe fallback reports enabled", CoreEnvironment.isSafeArmGodebugFallbackEnabled());
            check("one-arg builder honours the fallback",
                    CoreEnvironment.buildArmGodebugFlags(reliable).startsWith("cpu.all=off,"));
        } finally {
            CoreEnvironment.resetSafeArmGodebugFallbackForTests();
        }
        check("reset restores detection-based flags", !CoreEnvironment.isSafeArmGodebugFallbackEnabled());
    }

    private static void testLocalAssetServerCache() throws Exception {
        File webDir = createTempTestDir("agy_asset_cache_");
        try {
            LocalAssetServer server = new LocalAssetServer();
            File small = new File(webDir, "a.js");
            Files.write(small.toPath(), "alert(1);".getBytes("UTF-8"));

            LocalAssetServer.ResolvedAsset first = server.resolveAsset(webDir, "a.js");
            check("small asset resolves", first != null && first.cachedBytes != null && !first.fromCache);
            checkEquals("js asset mime", "application/javascript", first.mime);
            LocalAssetServer.ResolvedAsset second = server.resolveAsset(webDir, "a.js");
            check("repeat resolve is a cache hit", second != null && second.fromCache);
            check("cache reports one entry", server.cachedEntryCount() == 1);

            Files.write(small.toPath(), "alert(12345);".getBytes("UTF-8"));
            small.setLastModified(small.lastModified() + 2_000L);
            LocalAssetServer.ResolvedAsset changed = server.resolveAsset(webDir, "a.js");
            check("modified file misses the cache", changed != null && !changed.fromCache);

            File big = new File(webDir, "big.js");
            byte[] bigBytes = new byte[LocalAssetServer.MAX_CACHED_FILE_BYTES + 1];
            java.util.Arrays.fill(bigBytes, (byte) 'x');
            Files.write(big.toPath(), bigBytes);
            LocalAssetServer.ResolvedAsset streamed = server.resolveAsset(webDir, "big.js");
            check("oversized asset streams from disk",
                    streamed != null && !streamed.fromCache && streamed.cachedBytes == null
                            && streamed.streamFile != null);

            for (int i = 0; i < LocalAssetServer.MAX_CACHED_ENTRIES + 5; i++) {
                Files.write(new File(webDir, "f" + i + ".js").toPath(), ("/*" + i + "*/").getBytes("UTF-8"));
                server.resolveAsset(webDir, "f" + i + ".js");
            }
            check("cache entry count stays bounded",
                    server.cachedEntryCount() <= LocalAssetServer.MAX_CACHED_ENTRIES);

            check("parent traversal is rejected", server.resolveAsset(webDir, "../etc/passwd") == null);
            check("absolute path is rejected", server.resolveAsset(webDir, "/etc/passwd") == null);
            check("missing asset is rejected", server.resolveAsset(webDir, "nope.js") == null);

            server.clearCache();
            check("clearCache empties the cache",
                    server.cachedEntryCount() == 0 && server.cachedTotalBytes() == 0L);
        } finally {
            deleteRecursively(webDir);
        }
    }

    private static void testDoctorTerminalAndGithubMcpMigration() throws Exception {
        File tmp = createTempTestDir("agy_doc_mcp_test_");
        try {
            File rtBash = new File(tmp, "rt/bash");
            File pfxBash = new File(tmp, "pfx/bash");
            File ptmx = new File(tmp, "ptmx");
            rtBash.getParentFile().mkdirs();
            pfxBash.getParentFile().mkdirs();

            checkEquals("missing both shells -> error_no_shell", "error_no_shell",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(rtBash.toPath(), "#!/system/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            checkEquals("missing prefix bash -> warn_fallback_sh", "warn_fallback_sh",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(pfxBash.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            checkEquals("missing ptmx -> warn_ptmx", "warn_ptmx",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            Files.write(ptmx.toPath(), new byte[0]);
            checkEquals("all present -> ok", "ok",
                    DoctorHandler.probeTerminalShell(rtBash, pfxBash, ptmx));

            File freshCfg = new File(tmp, "fresh/mcp_config.json");
            OnboardingSeeder.mergeBundledMcpServers(freshCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject freshServers = new JSONObject(new String(Files.readAllBytes(freshCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers");
            check("fresh config seeds android-device", freshServers.has("android-device"));
            check("fresh config seeds chrome_devtools", freshServers.has("chrome_devtools"));
            checkEquals("fresh config seeds github command", "/rt/github",
                    freshServers.getJSONObject("github").optString("command"));
            check("fresh config seeds empty github args",
                    freshServers.getJSONObject("github").getJSONArray("args").length() == 0);

            File dockerCfg = new File(tmp, "docker/mcp_config.json");
            dockerCfg.getParentFile().mkdirs();
            JSONObject dockerRoot = new JSONObject().put("mcpServers", new JSONObject()
                    .put("github", new JSONObject()
                            .put("command", "docker")
                            .put("args", new JSONArray().put("run").put("-i").put("ghcr.io/github/github-mcp-server"))));
            Files.write(dockerCfg.toPath(), dockerRoot.toString().getBytes(StandardCharsets.UTF_8));
            OnboardingSeeder.mergeBundledMcpServers(dockerCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject migrated = new JSONObject(new String(Files.readAllBytes(dockerCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers").getJSONObject("github");
            checkEquals("docker github migrates command", "/rt/github", migrated.optString("command"));
            check("docker github clears args", migrated.getJSONArray("args").length() == 0);

            File customCfg = new File(tmp, "custom/mcp_config.json");
            customCfg.getParentFile().mkdirs();
            JSONObject customRoot = new JSONObject().put("mcpServers", new JSONObject()
                    .put("github", new JSONObject()
                            .put("command", "/opt/custom/github-mcp")
                            .put("args", new JSONArray().put("--stdio"))));
            Files.write(customCfg.toPath(), customRoot.toString().getBytes(StandardCharsets.UTF_8));
            OnboardingSeeder.mergeBundledMcpServers(customCfg, "/rt/android", "/rt/browser", "/rt/github",
                    "/home", "/pfx", "/rt");
            JSONObject customAfter = new JSONObject(new String(Files.readAllBytes(customCfg.toPath()), StandardCharsets.UTF_8))
                    .getJSONObject("mcpServers").getJSONObject("github");
            checkEquals("custom github command preserved", "/opt/custom/github-mcp", customAfter.optString("command"));
            checkEquals("custom github args preserved", "--stdio", customAfter.getJSONArray("args").optString(0));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testPhase1ProcessDrainAndPowerTimeout() throws Exception {
        long t0 = System.nanoTime();
        String shell = new File("/system/bin/sh").canExecute() ? "/system/bin/sh" : "/bin/sh";
        Process proc = new ProcessBuilder(shell, "-c", "sleep 5").start();
        boolean finished = ProcessUtils.drainAndWait(proc, 150, java.util.concurrent.TimeUnit.MILLISECONDS);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        check("drainAndWait must time out on silent process", !finished);
        check("drainAndWait timeout must return promptly", elapsedMs < 1500L);

        check("PowerHandler <=0 clamps to DEFAULT_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(0L) == PowerHandler.DEFAULT_TIMEOUT_MS);
        check("PowerHandler negative clamps to DEFAULT_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(-5L) == PowerHandler.DEFAULT_TIMEOUT_MS);
        check("PowerHandler >MAX clamps to MAX_TIMEOUT_MS",
                PowerHandler.normalizeTimeoutMs(PowerHandler.MAX_TIMEOUT_MS * 2L) == PowerHandler.MAX_TIMEOUT_MS);
        check("PowerHandler valid timeout preserved",
                PowerHandler.normalizeTimeoutMs(30_000L) == 30_000L);
    }

    private static void testPhase2RuntimeHardening() throws Exception {
        File tmp = createTempTestDir("agy_phase2_");
        try {
            File txt = new File(tmp, "sample.txt");
            check("AtomicFileWriter.writeText returns true", AtomicFileWriter.writeText(txt, "hello\n"));
            checkEquals("AtomicFileWriter.writeText content", "hello\n",
                    new String(Files.readAllBytes(txt.toPath()), StandardCharsets.UTF_8));
            File priv = new File(tmp, "secret.token");
            check("AtomicFileWriter.writePrivateText returns true",
                    AtomicFileWriter.writePrivateText(priv, "tok123\n"));
            check("AtomicFileWriter.writeBytes returns true",
                    AtomicFileWriter.writeBytes(txt, "bytes-ok".getBytes(StandardCharsets.UTF_8)));
            checkEquals("AtomicFileWriter.writeBytes content", "bytes-ok",
                    new String(Files.readAllBytes(txt.toPath()), StandardCharsets.UTF_8));

            check("ExecHandler <=0 clamps to default",
                    ExecHandler.clampTimeoutMs(0L) == ExecHandler.DEFAULT_TIMEOUT_MS);
            check("ExecHandler <MIN clamps to MIN",
                    ExecHandler.clampTimeoutMs(10L) == ExecHandler.MIN_TIMEOUT_MS);
            check("ExecHandler >MAX clamps to MAX",
                    ExecHandler.clampTimeoutMs(ExecHandler.MAX_TIMEOUT_MS * 2L) == ExecHandler.MAX_TIMEOUT_MS);

            String prev = "options timeout:2 attempts:3\nnameserver 9.9.9.9\n";
            checkEquals("NetworkConfigWriter preserves previous valid DNS on empty list", prev,
                    NetworkConfigWriter.resolveResolvContent(Collections.<String>emptyList(), prev));
            String fb = NetworkConfigWriter.resolveResolvContent(Collections.<String>emptyList(), null);
            check("NetworkConfigWriter falls back to 1.1.1.1 when no previous valid DNS",
                    fb.contains("nameserver 1.1.1.1\n"));

            File bigLog = new File(tmp, "core.log");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 2000; i++) {
                sb.append("line-").append(i).append("-padding-0123456789abcdef0123456789abcdef0123456789abcdef\n");
            }
            sb.append("tail-token-secret Bearer abcdef1234567890abcdef\n");
            sb.append("tail-last-line\n");
            Files.write(bigLog.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            String tail = CoreProcessSupervisor.readTailLines(bigLog, 2, 4096);
            check("readTailLines skips head lines", !tail.contains("line-0-"));
            check("readTailLines redacts tail secrets", !tail.contains("abcdef1234567890abcdef"));
            check("readTailLines keeps final line", tail.contains("tail-last-line"));

            LoopbackSidecarProxy lruProxy = new LoopbackSidecarProxy();
            for (int p = 10001; p <= 10065; p++) {
                lruProxy.fetchUpstream("http://127.0.0.1:" + p + "/?token=t" + p, "GET", null, 45157);
            }
            check("LoopbackSidecarProxy LRU caps tracked ports at 64",
                    lruProxy.getTrackedPortCount() == 64);
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testPhase3StartupAndUnpackOptimizations() throws Exception {
        check("RuntimeConfig.httpsPort(null) returns DEFAULT_HTTPS_PORT",
                com.agy.runtime.RuntimeConfig.httpsPort(null) == com.agy.runtime.RuntimeConfig.DEFAULT_HTTPS_PORT);

        check("isSafeRelativeAssetPath accepts bin/agy",
                com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("bin/agy"));
        check("isSafeRelativeAssetPath accepts nested skill path",
                com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("seed/skills/android-device/SKILL.md"));
        check("isSafeRelativeAssetPath rejects empty",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath(""));
        check("isSafeRelativeAssetPath rejects leading slash",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("/etc/passwd"));
        check("isSafeRelativeAssetPath rejects parent traversal",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("../escape"));
        check("isSafeRelativeAssetPath rejects embedded traversal",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("a/../b"));
        check("isSafeRelativeAssetPath rejects backslash",
                !com.agy.util.AssetUnpacker.isSafeRelativeAssetPath("a\\b"));

        File tmp = createTempTestDir("agy_phase3_");
        try {
            File appData = new File(tmp, "appData");
            File configDir = new File(tmp, "config");
            File projects = new File(configDir, "projects");
            appData.mkdirs();
            projects.mkdirs();
            new File(configDir, "skills").mkdirs();
            new File(configDir, "plugins/github").mkdirs();

            String ver0 = "100:2.11.0:env0";
            check("isSeedUpToDate false when marker missing",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));

            AtomicFileWriter.writeText(new File(appData, ".agy-seed-ver"), ver0 + "\n");
            AtomicFileWriter.writeText(new File(appData, "jetski_state.pbtxt"), "x");
            AtomicFileWriter.writeText(new File(appData, "antigravity_state.pbtxt"), "x");
            AtomicFileWriter.writeText(new File(appData, "mcp_config.json"), "{}");
            AtomicFileWriter.writeText(new File(configDir, "AGENTS.md"), "#");
            AtomicFileWriter.writeText(new File(configDir, "mcp_config.json"), "{}");
            check("isSeedUpToDate false when outside-of-project.json missing",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));

            AtomicFileWriter.writeText(new File(projects, "outside-of-project.json"), "{}\n");
            check("isSeedUpToDate true when all files and marker match",
                    com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, ver0));
            check("isSeedUpToDate false when env version changes",
                    !com.agy.runtime.OnboardingSeeder.isSeedUpToDate(appData, configDir, projects, "100:2.11.0:env1"));

            File swarmDir = new File(tmp, "swarm");
            File appJs = new File(swarmDir, "sidecars/swarm_board/app.js");
            appJs.getParentFile().mkdirs();
            AtomicFileWriter.writeText(appJs, "// js\n");
            check("isOverlayUpToDate false when marker missing",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));

            File overlayMarker = new File(swarmDir, ".agy-overlay-ver");
            AtomicFileWriter.writeText(overlayMarker, "100:2.11.0\n");
            check("isOverlayUpToDate true when marker and sentinel match",
                    com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));
            check("isOverlayUpToDate false on version mismatch",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "101:2.11.0"));

            appJs.setLastModified(overlayMarker.lastModified() + 5000L);
            check("isOverlayUpToDate false when app.js is newer than marker",
                    !com.agy.runtime.CoreInstaller.isOverlayUpToDate(swarmDir, "100:2.11.0"));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testPhase4EnvAgySync() throws Exception {
        File tmp = createTempTestDir("agy_phase4_");
        try {
            File src = new File(tmp, "runtime/bin/agy");
            File dst = new File(tmp, "usr/bin/agy");
            src.getParentFile().mkdirs();
            Files.write(src.toPath(), "elf-v1".getBytes(StandardCharsets.UTF_8));
            check("syncBinaryFile copies missing dst and returns true",
                    com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            checkEquals("syncBinaryFile dst content v1", "elf-v1",
                    new String(Files.readAllBytes(dst.toPath()), StandardCharsets.UTF_8));
            check("syncBinaryFile skips identical dst and returns false",
                    !com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            Files.write(src.toPath(), "elf-v2-longer".getBytes(StandardCharsets.UTF_8));
            check("syncBinaryFile updates changed src and returns true",
                    com.agy.install.EnvInstaller.syncBinaryFile(src, dst));
            checkEquals("syncBinaryFile dst content v2", "elf-v2-longer",
                    new String(Files.readAllBytes(dst.toPath()), StandardCharsets.UTF_8));
        } finally {
            deleteRecursively(tmp);
        }
    }

    private static void testCoreIdleShutdownPolicyAndController() throws Exception {
        check("normalizeIdleTimeoutMs <=0 disables",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(0L) == 0L);
        check("normalizeIdleTimeoutMs negative disables",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(-100L) == 0L);
        check("normalizeIdleTimeoutMs clamps min",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(5_000L) == com.agy.core.CoreIdlePolicy.MIN_IDLE_TIMEOUT_MS);
        check("normalizeIdleTimeoutMs clamps max",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(999_999_999L) == com.agy.core.CoreIdlePolicy.MAX_IDLE_TIMEOUT_MS);
        check("normalizeIdleTimeoutMs preserves valid",
                com.agy.core.CoreIdlePolicy.normalizeIdleTimeoutMs(300_000L) == 300_000L);

        check("hasActiveTrajectoriesJson fail-closed on null",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(null));
        check("hasActiveTrajectoriesJson fail-closed on malformed",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{bad"));
        check("hasActiveTrajectoriesJson fail-closed on error field",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{\"error\":\"boom\"}"));
        check("hasActiveTrajectoriesJson empty object is idle",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson("{}"));
        check("hasActiveTrajectoriesJson all idle",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\"}}}"));
        check("hasActiveTrajectoriesJson detects RUNNING",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_RUNNING\"}}}"));
        check("hasActiveTrajectoriesJson detects numeric BUSY",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":4}}}"));
        check("hasActiveTrajectoriesJson detects notFullyIdle",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\",\"notFullyIdle\":true}}}"));
        check("hasActiveTrajectoriesJson detects waitingSteps",
                com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_IDLE\",\"waitingSteps\":[{\"id\":\"1\"}]}}}"));
        check("hasActiveTrajectoriesJson ignores killed",
                !com.agy.core.CoreIdlePolicy.hasActiveTrajectoriesJson(
                        "{\"trajectorySummaries\":{\"a\":{\"status\":\"CASCADE_RUN_STATUS_RUNNING\",\"killed\":true}}}"));

        File tmp = createTempTestDir("agy_idle_");
        try {
            check("hasBlockingDaemonTasks false when missing",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, 2_000_000_000L));
            File daemonDir = new File(tmp, ".gemini/antigravity-app/daemon");
            daemonDir.mkdirs();
            File tasksFile = new File(daemonDir, "tasks.json");

            Files.write(tasksFile.toPath(), "[{\"id\":\"w1\",\"enabled\":true,\"trigger\":{\"type\":\"webhook\"}}]".getBytes(StandardCharsets.UTF_8));
            long postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks true for enabled webhook",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            Files.write(tasksFile.toPath(), "[{\"id\":\"w1\",\"enabled\":false,\"trigger\":{\"type\":\"webhook\"}}]".getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks false for disabled webhook",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            long farSec = (postGraceNow + 600_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d1\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + farSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            farSec = (postGraceNow + 600_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d1\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + farSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks false for far once task",
                    !com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));
            check("hasBlockingDaemonTasks true during recent edit grace",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, tasksFile.lastModified() + 5_000L));

            long soonSec = (postGraceNow + 20_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d2\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + soonSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            soonSec = (postGraceNow + 20_000L) / 1000L;
            Files.write(tasksFile.toPath(), ("[{\"id\":\"d2\",\"enabled\":true,\"trigger\":{\"type\":\"once\",\"run_at\":" + soonSec + "}}]").getBytes(StandardCharsets.UTF_8));
            postGraceNow = tasksFile.lastModified() + 120_000L;
            check("hasBlockingDaemonTasks true for imminent once task",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, postGraceNow));

            Files.write(tasksFile.toPath(), "{corrupt".getBytes(StandardCharsets.UTF_8));
            check("hasBlockingDaemonTasks fail-closed on corrupt json",
                    com.agy.core.CoreIdlePolicy.hasBlockingDaemonTasks(tmp, tasksFile.lastModified() + 120_000L));
        } finally {
            deleteRecursively(tmp);
        }

        final long[] fakeNow = new long[]{1_000_000L};
        final com.agy.core.CoreIdleController ctrl = new com.agy.core.CoreIdleController(
                new com.agy.core.CoreIdleController.Clock() {
                    @Override
                    public long nowMs() {
                        return fakeNow[0];
                    }
                });
        final boolean[] localBusy = new boolean[]{false};
        final boolean[] offThreadBusy = new boolean[]{false};
        final Runnable[] midProbeAction = new Runnable[]{null};
        final int[] stopCalls = new int[]{0};

        com.agy.core.CoreIdleController.Host host = new com.agy.core.CoreIdleController.Host() {
            @Override
            public boolean isLocalSubsystemBusy() {
                return localBusy[0];
            }

            @Override
            public boolean checkOffThreadBusy() {
                if (midProbeAction[0] != null) {
                    Runnable r = midProbeAction[0];
                    midProbeAction[0] = null;
                    r.run();
                }
                return offThreadBusy[0];
            }

            @Override
            public void requestIdleStop() {
                stopCalls[0]++;
            }
        };

        ctrl.attachService(host, 120_000L);
        ctrl.setUiForeground(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while UI foreground", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setUiForeground(false);
        ctrl.setNativeAgentActive(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while native agent active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setNativeAgentActive(false);
        ctrl.setJsAgentActive(true);
        fakeNow[0] += 200_000L;
        check("controller does not stop while JS agent active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.setJsAgentActive(false);
        ctrl.onGatewayRequestStart();
        fakeNow[0] += 200_000L;
        check("controller does not stop while gateway RPC active", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        ctrl.onGatewayRequestEnd();

        localBusy[0] = true;
        fakeNow[0] += 200_000L;
        check("controller does not stop while local subsystem busy", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        localBusy[0] = false;

        offThreadBusy[0] = true;
        fakeNow[0] += 200_000L;
        check("controller does not stop while off-thread busy", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);
        offThreadBusy[0] = false;
        check("off-thread busy resets idle window", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        ctrl.noteDaemonWakeup();
        fakeNow[0] += 60_000L;
        check("daemon wakeup grace blocks early stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        fakeNow[0] += 70_000L;
        midProbeAction[0] = new Runnable() {
            @Override
            public void run() {
                ctrl.noteActivity("mid_probe_race");
            }
        };
        check("mid-probe activity aborts stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 0);

        fakeNow[0] += 125_000L;
        check("complete idle fires stop once", ctrl.evaluateTickSyncForTest() && stopCalls[0] == 1);

        ctrl.onTimeoutSettingChanged(0L);
        fakeNow[0] += 200_000L;
        check("timeout=0 disables stop", !ctrl.evaluateTickSyncForTest() && stopCalls[0] == 1);
        ctrl.detachService(host);
    }

    private static void testResourceOptimizations() throws Exception {
        check("shouldKeepWebViewAliveForState false when idle",
                !MainActivity.shouldKeepWebViewAliveForState(false, false));
        check("shouldKeepWebViewAliveForState true for voice",
                MainActivity.shouldKeepWebViewAliveForState(true, false));
        check("shouldKeepWebViewAliveForState true for audio permission",
                MainActivity.shouldKeepWebViewAliveForState(false, true));

        check("shouldLaunchSidecars false when user disabled",
                !CoreEnvironment.shouldLaunchSidecars(true, false));
        check("shouldLaunchSidecars true when supported and enabled",
                CoreEnvironment.shouldLaunchSidecars(true, true));
        check("shouldLaunchSidecars false when hardware unsupported",
                !CoreEnvironment.shouldLaunchSidecars(false, true));

        check("glog W-line does not flush immediately",
                !CoreProcessSupervisor.shouldFlushLogLineImmediately(
                        "ERROR: logging before google.Init: W1206 14:32:28 plugins.go:439]"));
        check("glog E-line flushes immediately",
                CoreProcessSupervisor.shouldFlushLogLineImmediately(
                        "ERROR: logging before google.Init: E1206 14:32:28 boom"));
        check("panic flushes immediately",
                CoreProcessSupervisor.shouldFlushLogLineImmediately("panic: nil"));
        check("normal info does not flush immediately",
                !CoreProcessSupervisor.shouldFlushLogLineImmediately("SIGN_IN ok"));

        long now = 1_000_000_000L;
        long validMs = 6L * 60L * 60L * 1000L;
        Map<String, Object> entries = new HashMap<>();
        entries.put("native_completed_at:expired", now - validMs - 1000L);
        entries.put("native_completed_at:zero", 0L);
        entries.put("native_completed_at:old1", now - 100_000L);
        entries.put("native_completed_at:keep1", now - 20_000L);
        entries.put("native_completed_at:keep2", now - 10_000L);
        entries.put("active_conversations", new HashSet<String>());
        List<String> pruned = com.agy.core.NativeAgentStateObserver.collectExpiredFinishedKeys(entries, now, validMs, 2);
        check("pruned contains expired", pruned.contains("native_completed_at:expired"));
        check("pruned contains zero", pruned.contains("native_completed_at:zero"));
        check("pruned contains overflow old1", pruned.contains("native_completed_at:old1"));
        check("pruned retains keep1 and keep2",
                !pruned.contains("native_completed_at:keep1") && !pruned.contains("native_completed_at:keep2"));
        check("pruned ignores non-finished keys", !pruned.contains("active_conversations"));

        check("frame rate normal touching=0",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(true, 0) == 0f);
        check("frame rate normal idle=20",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, 0) == 20f);
        check("frame rate moderate touching=60",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(true, 2) == 60f);
        check("frame rate moderate idle=20",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, 2) == 20f);
        check("frame rate severe=30/20",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(true, 3) == 30f
                        && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, 4) == 20f);
        check("UiReclaimPolicy.BG_TRIM_DELAY_MS == 5000",
                com.agy.ui.lifecycle.UiReclaimPolicy.BG_TRIM_DELAY_MS == 5_000L);

        // Wave 1 checks: native agy daemon detection, streaming Connect update parser, CommandRecord cap
        File w1Tmp = createTempTestDir("agy_wave1_");
        try {
            File procRoot = new File(w1Tmp, "proc");
            File pidDir = new File(procRoot, "7777");
            pidDir.mkdirs();
            Files.write(new File(pidDir, "cmdline").toPath(),
                    "/data/user/0/com.agy/files/runtime/bin/agy\0daemon\0start\0".getBytes(StandardCharsets.UTF_8));
            File pidFile = new File(w1Tmp, "daemon.pid");
            Files.write(pidFile.toPath(), "7777\n".getBytes(StandardCharsets.UTF_8));
            check("DoctorHandler detects native agy daemon cmdline",
                    DoctorHandler.readLiveDaemonPid(pidFile, procRoot) == 7777L);

            File rtAgy = new File(w1Tmp, "files/runtime/bin/agy");
            rtAgy.getParentFile().mkdirs();
            Files.write(rtAgy.toPath(), "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            rtAgy.setExecutable(true);
            check("CoreServerService.hasDaemonExecutable detects runtime/bin/agy",
                    CoreServerService.hasDaemonExecutable(new File(w1Tmp, "files")));
        } finally {
            deleteRecursively(w1Tmp);
        }

        byte[] smallFrame = "{\"update\":{\"conversationId\":\"conv-1\",\"status\":\"CASCADE_RUN_STATUS_IDLE\",\"fullyIdle\":true}}"
                .getBytes(StandardCharsets.UTF_8);
        com.agy.core.NativeAgentStreamClient.ParsedUpdate smallParsed =
                com.agy.core.NativeAgentStreamClient.parseUpdateStream(
                        new java.io.ByteArrayInputStream(smallFrame), smallFrame.length);
        check("parseUpdateStream normal frame",
                "conv-1".equals(smallParsed.conversationId) && smallParsed.status == 1 && smallParsed.fullyIdle);

        StringBuilder bigSb = new StringBuilder("{\"update\":{\"conversationId\":\"conv-big\",\"steps\":[");
        for (int i = 0; i < 65000; i++) {
            if (i > 0) bigSb.append(',');
            bigSb.append("{\"text\":\"step-padding-0123456789abcdef0123456789abcdef0123456789abcdef\"}");
        }
        bigSb.append("],\"status\":\"CASCADE_RUN_STATUS_RUNNING\",\"fullyIdle\":false}}");
        byte[] bigFrame = bigSb.toString().getBytes(StandardCharsets.UTF_8);
        check("oversized frame > 4 MiB", bigFrame.length > ConnectFrameReader.MAX_MESSAGE_BYTES);
        com.agy.core.NativeAgentStreamClient.ParsedUpdate bigParsed =
                com.agy.core.NativeAgentStreamClient.parseUpdateStream(
                        new java.io.ByteArrayInputStream(bigFrame), bigFrame.length);
        check("parseUpdateStream oversized frame skips steps and reads trailing status",
                "conv-big".equals(bigParsed.conversationId) && bigParsed.status == 2 && !bigParsed.fullyIdle);

        StringBuilder longOut = new StringBuilder();
        for (int i = 0; i < CommandRecord.MAX_STORED_STREAM_CHARS + 500; i++) longOut.append('a');
        CommandRecord cappedRec = new CommandRecord("c1", 1L, "echo", 0, 1L, longOut.toString(), "", "SUCCESS", "test");
        check("CommandRecord caps stored stdout",
                cappedRec.stdout.length() <= CommandRecord.MAX_STORED_STREAM_CHARS + 32
                        && cappedRec.stdout.endsWith("...[truncated]"));

        // Wave 3 checks: IoUtil.readFileBytes, AtomicFileWriter.writeBytesNoSync, TermuxPrefixRewriter 4-byte non-ELF & dual-prefix
        File w3Tmp = createTempTestDir("agy_wave3_");
        try {
            File f1 = new File(w3Tmp, "sample.bin");
            byte[] payload = "wave3-data\nline2".getBytes(StandardCharsets.UTF_8);
            check("AtomicFileWriter.writeBytesNoSync returns true",
                    AtomicFileWriter.writeBytesNoSync(f1, payload));
            check("IoUtil.readFileBytes exact match",
                    java.util.Arrays.equals(payload, com.agy.util.IoUtil.readFileBytes(f1)));

            File nonElf = new File(w3Tmp, "not_elf.bin");
            byte[] nonElfBytes = "NOPE/data/data/com.termux/files/usr".getBytes(StandardCharsets.ISO_8859_1);
            AtomicFileWriter.writeBytesNoSync(nonElf, nonElfBytes);
            byte[] tData = "/data/data/com.termux".getBytes(StandardCharsets.ISO_8859_1);
            byte[] rData = "/data/data/com.agy///".getBytes(StandardCharsets.ISO_8859_1);
            check("patchElfFile skips non-ELF via 4-byte magic",
                    !TermuxPrefixRewriter.patchElfFile(nonElf, tData, rData));

            File elfDual = new File(w3Tmp, "tool");
            byte[] dualBytes = "\u007fELF\u0002\u0001\u0001\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000/data/data/com.termux:/data/user/0/com.termux"
                    .getBytes(StandardCharsets.ISO_8859_1);
            AtomicFileWriter.writeBytesNoSync(elfDual, dualBytes);
            byte[] tUser = "/data/user/0/com.termux".getBytes(StandardCharsets.ISO_8859_1);
            byte[] rUser = "/data/user/0/com.agy///".getBytes(StandardCharsets.ISO_8859_1);
            check("patchElfFile rewrites /data/data",
                    TermuxPrefixRewriter.patchElfFile(elfDual, tData, rData));
            check("patchElfFile rewrites /data/user/0",
                    TermuxPrefixRewriter.patchElfFile(elfDual, tUser, rUser));
            String patchedStr = new String(com.agy.util.IoUtil.readFileBytes(elfDual), StandardCharsets.ISO_8859_1);
            check("patchElfFile replaced both prefixes",
                    patchedStr.contains("/data/data/com.agy///")
                            && patchedStr.contains("/data/user/0/com.agy///")
                            && !patchedStr.contains("com.termux"));
        } finally {
            deleteRecursively(w3Tmp);
        }
    }

    private static void testMultiProcessCoreIpcAndReclaim() throws Exception {
        File tmp = createTempTestDir("agy_multiprocess_test");
        try {
            File prefsFile = new File(tmp, "core_prefs.json");
            com.agy.core.CorePrefsStore.putLong(prefsFile, "idle_ms", 120_000L);
            check("CorePrefsStore.hasKey long", com.agy.core.CorePrefsStore.hasKey(prefsFile, "idle_ms"));
            check("CorePrefsStore.getLong",
                    com.agy.core.CorePrefsStore.getLong(prefsFile, "idle_ms", -1L) == 120_000L);
            com.agy.core.CorePrefsStore.putBoolean(prefsFile, "keep_alive", true);
            check("CorePrefsStore.getBoolean",
                    com.agy.core.CorePrefsStore.getBoolean(prefsFile, "keep_alive", false));

            long now = System.currentTimeMillis();
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-old", now - 20_000L, 5_000L, 2);
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-1", now - 1_000L, 5_000L, 2);
            com.agy.core.CorePrefsStore.putFinishedTimestamp(prefsFile, "conv-2", now, 5_000L, 2);
            check("CorePrefsStore prunes expired finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-old") == 0L);
            check("CorePrefsStore retains active finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-2") == now);
            com.agy.core.CorePrefsStore.removeFinishedTimestamp(prefsFile, "conv-1");
            check("CorePrefsStore removes finished timestamp",
                    com.agy.core.CorePrefsStore.getFinishedTimestamp(prefsFile, "conv-1") == 0L);

            com.agy.core.CoreRuntimeState.resetCsrfToken();
            String seeded = com.agy.core.CoreRuntimeState.adoptSeedCsrfToken("seed-csrf-token-123");
            checkEquals("adoptSeedCsrfToken adopts seed", "seed-csrf-token-123", seeded);
            checkEquals("getOrCreateCsrfToken returns adopted seed",
                    "seed-csrf-token-123", com.agy.core.CoreRuntimeState.getOrCreateCsrfToken());
            com.agy.core.CoreRuntimeState.applyIpcSnapshot(
                    "https://127.0.0.1:41234", 41234, "ipc-csrf-456", 4242, "", false, 3, true, false);
            checkEquals("applyIpcSnapshot updates serverUrl",
                    "https://127.0.0.1:41234", com.agy.core.CoreRuntimeState.serverUrl);
            check("applyIpcSnapshot updates httpsPort and corePid",
                    com.agy.core.CoreRuntimeState.httpsPort == 41234
                            && com.agy.core.CoreRuntimeState.corePid == 4242
                            && com.agy.core.CoreRuntimeState.readyGeneration == 3);
            com.agy.core.CoreRuntimeState.resetForRestart();
            check("resetForRestart clears mirrored state and csrfToken",
                    com.agy.core.CoreRuntimeState.serverUrl == null
                            && com.agy.core.CoreRuntimeState.corePid == -1
                            && !com.agy.core.CoreRuntimeState.restarting
                            && !com.agy.core.CoreRuntimeState.serviceActive
                            && com.agy.core.CoreRuntimeState.csrfToken == null);

            com.agy.core.CoreIpc.DiskCoreState diskState = com.agy.core.CoreIpc.parseCoreStateJson(
                    "{\"ready\":true,\"https_port\":42100,\"csrf_token\":\"tok-abc\","
                            + "\"base_url\":\"https://127.0.0.1:42100\",\"gateway_port\":45158,\"pid\":9001}");
            check("CoreIpc.parseCoreStateJson parses fields",
                    diskState != null && diskState.ready && diskState.httpsPort == 42100
                            && "tok-abc".equals(diskState.csrfToken)
                            && diskState.gatewayPort == 45158 && diskState.pid == 9001);
            com.agy.core.CoreIpc.recordUiFinished("conv-ui", true);
            check("CoreIpc.wasUiRecentlyFinished true within window",
                    com.agy.core.CoreIpc.wasUiRecentlyFinished("conv-ui", System.currentTimeMillis(), 10_000L));
            com.agy.core.CoreIpc.recordUiFinished("conv-ui", false);
            check("CoreIpc.wasUiRecentlyFinished false after clear",
                    !com.agy.core.CoreIpc.wasUiRecentlyFinished("conv-ui", System.currentTimeMillis(), 10_000L));

            check("UiReclaimPolicy.normalizeTimeoutMs <= 0 disables",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(0L) == 0L);
            check("UiReclaimPolicy.normalizeTimeoutMs clamps min",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(5_000L)
                            == com.agy.ui.lifecycle.UiReclaimPolicy.MIN_RECLAIM_TIMEOUT_MS);
            check("UiReclaimPolicy.normalizeTimeoutMs clamps max",
                    com.agy.ui.lifecycle.UiReclaimPolicy.normalizeTimeoutMs(9_999_999L)
                            == com.agy.ui.lifecycle.UiReclaimPolicy.MAX_RECLAIM_TIMEOUT_MS);
            check("UiReclaimPolicy.shouldReclaimUi true when backgrounded and enabled",
                    com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, false, false, 180_000L));
            check("UiReclaimPolicy.shouldReclaimUi false when resumed or keepAlive or disabled",
                    !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(true, false, false, false, 180_000L)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, true, false, 180_000L)
                            && !com.agy.ui.lifecycle.UiReclaimPolicy.shouldReclaimUi(false, false, false, false, 0L));

            File tokenFile = new File(tmp, "oauth_token.json");
            File vaultFile = new File(tmp, "account_vault.json");
            java.nio.file.Files.write(tokenFile.toPath(),
                    "{\"token\":{\"access_token\":\"tok-1\",\"refresh_token\":\"ref-1\"}}"
                            .getBytes(StandardCharsets.UTF_8));
            com.agy.oauth.AccountVaultStore.syncCurrentAccount(
                    tokenFile, vaultFile, "{\"email\":\"dev@example.com\",\"name\":\"Dev\"}");
            String accountsJson = com.agy.oauth.AccountVaultStore.listAccountsJson(tokenFile, vaultFile);
            check("AccountVaultStore file-locked sync and list",
                    accountsJson.contains("dev@example.com") && new File(tmp, "account_vault.json.lock").exists());
        } finally {
            deleteRecursively(tmp);
        }
    }

}
