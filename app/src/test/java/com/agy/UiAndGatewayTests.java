package com.agy;

import com.agy.core.ConnectFrameReader;
import com.agy.core.CoreEnvironment;
import com.agy.core.CoreProcessSupervisor;
import com.agy.core.CoreServerService;
import com.agy.core.VoiceForegroundService;
import com.agy.gateway.SystemGatewayServer;
import com.agy.gateway.handlers.DoctorHandler;
import com.agy.log.CommandRecord;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.MaterialExpressivePalette;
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
import com.agy.util.AtomicFileWriter;
import com.agy.util.HostActivityResolver;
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
import com.agy.ui.extra.ActivityResultCoordinator;
import static com.agy.TestSupport.*;

/** Pure JVM unit tests (UiAndGatewayTests). */
final class UiAndGatewayTests {

    private UiAndGatewayTests() {
    }

    static void runAll() throws Exception {
        testGatewayAuth();
        testEdgeToEdge();
        testRequestCodeUniqueness();
        testThemeColors();
        testHostActivityResolverCascadeId();
        testVoiceBluetoothDeviceSelection();
        testAppHtmlInjectorAssetVersioning();
        testUpdateCheckerHelpers();
        testExpandFileChooserMimeTypes();
        testLoopbackSidecarProxyAndCsp();
        testLocalAssetServerCache();
        testTier1ForkPortAdditions();
        testResourceOptimizations();
        testGatewayNioHelpers();
        testLaunchActionValidation();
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

        checkEquals("allow exact loopback https origin", "https://127.0.0.1:45157",
                SystemGatewayServer.resolveAllowedAssetOrigin("https://127.0.0.1:45157", 45157));
        checkEquals("allow exact localhost https origin", "https://localhost:45157",
                SystemGatewayServer.resolveAllowedAssetOrigin("https://localhost:45157", 45157));
        check("reject wrong port asset origin",
                SystemGatewayServer.resolveAllowedAssetOrigin("https://127.0.0.1:9999", 45157) == null);
        check("reject external asset origin",
                SystemGatewayServer.resolveAllowedAssetOrigin("https://evil.com", 45157) == null);
        check("reject null asset origin",
                SystemGatewayServer.resolveAllowedAssetOrigin(null, 45157) == null);
        check("WebBrowserAutomationHandler idle close delay configured",
                com.agy.gateway.handlers.WebBrowserAutomationHandler.IDLE_CLOSE_DELAY_MS >= 30_000L);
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

    private static void testRequestCodeUniqueness() {
        int[] codes = new int[]{
                VoiceDictationController.REQUEST_RECORD_AUDIO_DICTATION,
                VoiceDictationController.REQUEST_VOICE_DICTATION,
                FileDownloader.REQUEST_STORAGE_DOWNLOAD,
                MainActivity.REQUEST_DIR_CHOOSER,
                MainActivity.REQUEST_POST_NOTIFICATIONS,
                MainActivity.REQUEST_BACKUP_EXPORT,
                MainActivity.REQUEST_BACKUP_IMPORT,
                ActivityResultCoordinator.REQUEST_FILE_CHOOSER
        };
        Set<Integer> unique = new HashSet<>();
        for (int code : codes) {
            unique.add(code);
        }
        check("all activity/permission request codes are distinct", unique.size() == codes.length);
    }

    private static void testThemeColors() throws Exception {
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

        check("M3 Expressive fallback light/dark surfaces & primary",
                MaterialExpressivePalette.DEFAULT_LIGHT.surface == 0xFFFAF8FF
                        && MaterialExpressivePalette.DEFAULT_DARK.surface == 0xFF141218
                        && "#5d53b4".equals(MaterialExpressivePalette.toHex(MaterialExpressivePalette.DEFAULT_LIGHT.primary))
                        && "#c9bfff".equals(MaterialExpressivePalette.toHex(MaterialExpressivePalette.DEFAULT_DARK.primary)));
        check("M3 Expressive blend clamps and interpolates",
                MaterialExpressivePalette.blend(0xFF000000, 0xFFFFFFFF, -0.5f) == 0xFF000000
                        && MaterialExpressivePalette.blend(0xFF000000, 0xFFFFFFFF, 1.5f) == 0xFFFFFFFF
                        && MaterialExpressivePalette.blend(0xFF000000, 0xFFFEFEFE, 0.5f) == 0xFF7F7F7F);
        String dualJson = MaterialExpressivePalette.toDualJsonString(null, true);
        JSONObject dualObj = new JSONObject(dualJson);
        check("M3 Expressive dualJson contains light/dark tokens",
                !dualObj.optBoolean("dynamic", true)
                        && "#5d53b4".equals(dualObj.getJSONObject("light").optString("--md-sys-color-primary"))
                        && "#141218".equals(dualObj.getJSONObject("dark").optString("--md-sys-color-surface")));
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

    private static void testAppHtmlInjectorAssetVersioning() {
        String html = "<head>"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css\">"
                + "<link rel=\"stylesheet\" href=\"./m3_expressive.css\">"
                + "<script src=\"./generated/main.js\"></script>"
                + "<script src=\"./cached.js?v=1\"></script>"
                + "<script src=\"https://example.com/ext.js\"></script>"
                + "</head>";
        checkEquals("appendAssetVersion null unchanged", html, AppHtmlInjector.appendAssetVersion(html, null));
        checkEquals("appendAssetVersion empty unchanged", html, AppHtmlInjector.appendAssetVersion(html, ""));
        String versioned = AppHtmlInjector.appendAssetVersion(html, "20502_2.35.2_99");
        String expected = "<head>"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css?v=20502_2.35.2_99\">"
                + "<link rel=\"stylesheet\" href=\"./m3_expressive.css?v=20502_2.35.2_99\">"
                + "<script src=\"./generated/main.js?v=20502_2.35.2_99\"></script>"
                + "<script src=\"./cached.js?v=1\"></script>"
                + "<script src=\"https://example.com/ext.js\"></script>"
                + "</head>";
        checkEquals("appendAssetVersion local js/css only", expected, versioned);
        String gwRewritten = AppHtmlInjector.rewriteLocalAssetsToGateway(expected, 45160);
        check("rewriteLocalAssetsToGateway rewrites css/js to 127.0.0.1:45160/assets/",
                gwRewritten.contains("href=\"http://127.0.0.1:45160/assets/compiled_tailwind.css?v=20502_2.35.2_99\"")
                        && gwRewritten.contains("href=\"http://127.0.0.1:45160/assets/m3_expressive.css?v=20502_2.35.2_99\"")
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

            File imm = new File(webDir, "imm.js");
            Files.write(imm.toPath(), "window.v=1;".getBytes("UTF-8"));
            String canonicalWeb = webDir.getCanonicalPath();
            LocalAssetServer.ResolvedAsset immFirst = server.resolveAsset(webDir, canonicalWeb, "imm.js", true);
            check("immutable first load misses cache", immFirst != null && !immFirst.fromCache);
            Files.write(imm.toPath(), "window.v=2;".getBytes("UTF-8"));
            imm.setLastModified(imm.lastModified() + 5_000L);
            LocalAssetServer.ResolvedAsset immSecond = server.resolveAsset(webDir, canonicalWeb, "imm.js", true);
            check("immutable hit skips disk stat check", immSecond != null && immSecond.fromCache);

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
        check("frame rate imeAnimating=0/20",
                com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, true, 0) == 0f
                        && com.agy.ui.AdaptiveFrameRateController.computeTargetFrameRate(false, false, 0) == 20f);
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

        com.agy.log.LogRingBuffer trimBuf = new com.agy.log.LogRingBuffer(64);
        for (int i = 0; i < 15; i++) {
            trimBuf.append("core", "INFO", "l" + i);
        }
        trimBuf.trimTo(5);
        java.util.List<com.agy.log.LogRingBuffer.LogEntry> kept = trimBuf.getRecent(20);
        check("LogRingBuffer.trimTo keeps newest 5", kept.size() == 5 && "l14".equals(kept.get(4).text));
        trimBuf.trimTo(0);
        check("LogRingBuffer.trimTo(0) clears", trimBuf.getRecent(10).isEmpty());
        check("LocalAssetServer bounded cache constants",
                LocalAssetServer.MAX_CACHED_FILE_BYTES == 256 * 1024
                        && LocalAssetServer.MAX_CACHE_TOTAL_BYTES == 3L * 1024L * 1024L);
    }

    private static void testGatewayNioHelpers() throws Exception {
        SystemGatewayServer.RequestLine rl = SystemGatewayServer.parseRequestLine("post /gateway?a=1 HTTP/1.1");
        check("parseRequestLine parses method/path/version",
                rl != null && "POST".equals(rl.method)
                        && "/gateway?a=1".equals(rl.path)
                        && "HTTP/1.1".equals(rl.version));
        check("parseRequestLine rejects empty", SystemGatewayServer.parseRequestLine("") == null);
        check("parseRequestLine rejects missing path", SystemGatewayServer.parseRequestLine("GET ") == null);

        Map<String, String> hdrs = SystemGatewayServer.parseHeaders(Arrays.asList(
                "Host: 127.0.0.1:45160",
                "X-Agy-Gateway-Token: abc123",
                "Connection: keep-alive"));
        checkEquals("parseHeaders lowercases keys", "abc123", hdrs.get("x-agy-gateway-token"));
        check("isKeepAlive true for HTTP/1.1", SystemGatewayServer.isKeepAlive("HTTP/1.1", Collections.<String, String>emptyMap()));
        check("isKeepAlive false on HTTP/1.1 Connection: close",
                !SystemGatewayServer.isKeepAlive("HTTP/1.1", Collections.singletonMap("connection", "close")));
        check("isKeepAlive false for HTTP/1.0 default",
                !SystemGatewayServer.isKeepAlive("HTTP/1.0", Collections.<String, String>emptyMap()));
        check("isKeepAlive true for HTTP/1.0 Connection: keep-alive",
                SystemGatewayServer.isKeepAlive("HTTP/1.0", Collections.singletonMap("connection", "Keep-Alive")));

        List<String> tooMany = new java.util.ArrayList<>();
        for (int i = 0; i < 65; i++) {
            tooMany.add("X-H-" + i + ": v");
        }
        boolean threw = false;
        try {
            SystemGatewayServer.parseHeaders(tooMany);
        } catch (java.io.IOException expected) {
            threw = true;
        }
        check("parseHeaders rejects >64 headers", threw);
    }

    private static void testLaunchActionValidation() {
        checkEquals("sanitizeLaunchAction accepts new_run",
                HostActivityResolver.ACTION_NEW_RUN,
                HostActivityResolver.sanitizeLaunchAction("new_run"));
        checkEquals("sanitizeLaunchAction accepts voice_run with whitespace",
                HostActivityResolver.ACTION_VOICE_RUN,
                HostActivityResolver.sanitizeLaunchAction("  voice_run  "));
        check("sanitizeLaunchAction rejects null",
                HostActivityResolver.sanitizeLaunchAction(null) == null);
        check("sanitizeLaunchAction rejects empty",
                HostActivityResolver.sanitizeLaunchAction("   ") == null);
        check("sanitizeLaunchAction rejects unknown",
                HostActivityResolver.sanitizeLaunchAction("delete_all") == null);
        check("SharePayloadExtractor.isShareIntent handles null",
                !com.agy.ui.extra.SharePayloadExtractor.isShareIntent(null));
    }
}
