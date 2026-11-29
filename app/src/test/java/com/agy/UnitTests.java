package com.agy;

import com.agy.bridge.AgentCompletionQueue;
import com.agy.bridge.AgentTaskTracker;
import com.agy.core.ConnectFrameReader;
import com.agy.core.CoreEnvironment;
import com.agy.core.CoreEventWatcher;
import com.agy.core.CoreLogWriter;
import com.agy.core.CoreRuntimeState;
import com.agy.core.CoreServerService;
import com.agy.core.VoiceForegroundService;
import com.agy.gateway.SystemGatewayServer;
import com.agy.gateway.handlers.DoctorHandler;
import com.agy.log.CommandHistory;
import com.agy.log.CommandRecord;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;
import com.agy.net.DnsCollector;
import com.agy.oauth.AccountVaultStore;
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
import com.agy.install.BootstrapExtractor;
import com.agy.util.AppFileProvider;
import com.agy.util.BackupRestoreHelper;
import com.agy.util.DocumentsContractHelper;
import com.agy.util.HostActivityResolver;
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
        check("mem limit default 0", CoreEnvironment.computeGoMemLimitMiB(0L) == 512L);
        check("mem limit default negative", CoreEnvironment.computeGoMemLimitMiB(-1024L) == 512L);
        check("mem limit floor 1GiB", CoreEnvironment.computeGoMemLimitMiB(1024L * 1024L * 1024L) == 384L);
        check("mem limit quarter 3GiB", CoreEnvironment.computeGoMemLimitMiB(3L * 1024L * 1024L * 1024L) == 768L);
        check("mem limit cap 8GiB", CoreEnvironment.computeGoMemLimitMiB(8L * 1024L * 1024L * 1024L) == 1024L);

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
            Files.write(new File(filesDir, ".gemini/config/mcp_config.json").toPath(), "{\"mcpServers\":{}}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/antigravity-app/oauth_token.json").toPath(), "{\"secret\":true}".getBytes(StandardCharsets.UTF_8));
            Files.write(new File(filesDir, ".gemini/antigravity-app/brain/conv-uuid-1/.system_generated/logs/transcript.jsonl").toPath(),
                    "{\"role\":\"assistant\",\"text\":\"Fixed the Bionic DNS resolver timeout bug\"}\n".getBytes(StandardCharsets.UTF_8));

            java.io.ByteArrayOutputStream zipBaos = new java.io.ByteArrayOutputStream();
            JSONObject exp = BackupRestoreHelper.exportBackupToStream(filesDir, projDir, zipBaos, "skills,conversations,configs");
            check("backup export ok", exp.optBoolean("ok", false) && exp.optInt("fileCount", 0) >= 3);

            // Inject a zip-slip entry and secret file into a malicious ZIP to verify restore rejects them
            java.io.ByteArrayOutputStream malBaos = new java.io.ByteArrayOutputStream();
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(malBaos)) {
                zos.putNextEntry(new java.util.zip.ZipEntry("skills/config/demo/SKILL.md"));
                zos.write("restored skill".getBytes(StandardCharsets.UTF_8));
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
            check("restore ok and skips unsafe entries", imp.optBoolean("ok", false)
                    && imp.optInt("restoredCount", 0) == 1 && imp.optInt("skippedCount", 0) == 2);
            check("zip-slip did not write evil.txt", !new File(restoreFiles, ".gemini/evil.txt").exists());
            check("restored SKILL.md present", new File(restoreFiles, ".gemini/config/skills/demo/SKILL.md").isFile());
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

            Files.write(new File(binDir, ".agy-bridges").toPath(), "6\n".getBytes(StandardCharsets.UTF_8));
            check("warm fast path true with env when .agy-bridges present",
                    CoreInstaller.isWarmLaunchFastPathReady(appData, binDir, true));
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
        testCoreRuntimeStateCsrfToken();
        System.out.println("[OK] Java unit tests passed (" + passed + " checks).");
    }
}
