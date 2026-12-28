package com.agy.ui.webview;

import android.util.Log;

import com.agy.bridge.AndroidBridge;
import com.agy.theme.ThemeManager;

import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Injects the boot config and the startup_ready script ahead of the app UI. */
public final class AppHtmlInjector {

    private static final String TAG = "WebViewHost";

    /** Web layer generates the ready signal under generated/patches. */
    private static final String READY_SCRIPT = "./generated/patches/startup_ready.js";
    private static final Pattern LOCAL_ASSET_ATTR =
            Pattern.compile("((?:src|href)\\s*=\\s*[\"'])(\\./[^\"'?#]+\\.(?:js|css))([\"'])");
    private static final Pattern GATEWAY_REWRITE_PATTERN =
            Pattern.compile("((?:src|href)\\s*=\\s*[\"'])\\./((?:generated/[^\"'?#]+|prism_bundle\\.js|compiled_tailwind\\.css|jetbox\\.css|compact_layout\\.css|m3_expressive\\.css|custom_provider\\.css)(?:\\?[^\"']*)?)([\"'])");
    private static final String CSP = "default-src 'self' https: data: blob:; "
            + "script-src 'self' 'unsafe-inline' 'unsafe-eval' blob: data: http://127.0.0.1:*; "
            + "style-src 'self' 'unsafe-inline' https: http://127.0.0.1:*; "
            + "img-src 'self' https: data: blob: http://127.0.0.1:* http://localhost:*; "
            + "font-src 'self' https: data:; "
            + "media-src 'self' https: data: blob:; "
            + "connect-src 'self' https: wss: data: blob: http://127.0.0.1:* http://localhost:* ws://127.0.0.1:* ws://localhost:*; "
            + "frame-src https: data: blob: http://127.0.0.1:* http://localhost:*; "
            + "worker-src 'self' blob: data:; object-src 'none'; base-uri 'self'";

    private AppHtmlInjector() {
    }

    /** Appends `?v=<assetVersion>` to local `./...` `.js` and `.css` src/href attributes without touching query-bearing or external URLs. */
    public static String appendAssetVersion(String html, String assetVersion) {
        if (html == null || html.isEmpty() || assetVersion == null || assetVersion.isEmpty()) {
            return html;
        }
        String encodedVersion;
        try {
            encodedVersion = URLEncoder.encode(assetVersion, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            encodedVersion = assetVersion.replaceAll("[^A-Za-z0-9._-]", "_");
        }
        Matcher matcher = LOCAL_ASSET_ATTR.matcher(html);
        StringBuffer out = new StringBuffer(html.length() + 256);
        while (matcher.find()) {
            String replacement = Matcher.quoteReplacement(
                    matcher.group(1) + matcher.group(2) + "?v=" + encodedVersion + matcher.group(3));
            matcher.appendReplacement(out, replacement);
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Rewrites static JS/CSS asset URLs to loopback HTTP so Chromium HttpCache & V8 code cache persist bytecode. */
    public static String rewriteLocalAssetsToGateway(String html, int gatewayPort) {
        if (html == null || html.isEmpty() || gatewayPort <= 0) {
            return html;
        }
        Matcher m = GATEWAY_REWRITE_PATTERN.matcher(html);
        StringBuffer out = new StringBuffer(html.length() + 512);
        String base = "http://127.0.0.1:" + gatewayPort + "/assets/";
        while (m.find()) {
            m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) + base + m.group(2) + m.group(3)));
        }
        m.appendTail(out);
        return out.toString();
    }

    public static String inject(String html, AndroidBridge bridge, ThemeManager theme) {
        return inject(html, bridge, theme, 0, 0, 0, 0, false, null);
    }

    public static String inject(String html, AndroidBridge bridge, ThemeManager theme,
                                int topDp, int bottomDp, int leftDp, int rightDp,
                                boolean extraKeysVisible) {
        return inject(html, bridge, theme, topDp, bottomDp, leftDp, rightDp, extraKeysVisible, null);
    }

    public static String inject(String html, AndroidBridge bridge, ThemeManager theme,
                                int topDp, int bottomDp, int leftDp, int rightDp,
                                boolean extraKeysVisible, String assetVersion) {
        try {
            String hostTheme = theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_DARK ? "dark"
                    : (theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_LIGHT ? "light" : "system");
            String resolvedTheme = theme != null ? theme.getTheme() : "light";
            JSONObject endpoints = new JSONObject();
            String base = bridge.getEngineBaseUrl();
            endpoints.put("core", base);
            endpoints.put("core_http", base);
            endpoints.put("enginePort", bridge.getEnginePort());
            String tok = bridge.getBlobBridgeToken();
            JSONObject hostFlags = new JSONObject();
            hostFlags.put("desktopMode", bridge.isDesktopMode());
            hostFlags.put("extraKeys", bridge.isExtraKeysVisible());
            hostFlags.put("oledBlack", bridge.isOledBlack(tok));
            hostFlags.put("m3Expressive", bridge.isM3Expressive(tok));
            hostFlags.put("m3DynamicColor", bridge.isM3DynamicColor(tok));
            try {
                hostFlags.put("m3Palette", new JSONObject(bridge.getM3PaletteJson(tok)));
            } catch (Exception ignored) {
                hostFlags.put("m3Palette", new JSONObject());
            }
            hostFlags.put("sidecarsEnabled", bridge.isSidecarsEnabled(tok));
            hostFlags.put("coreIdleStopTimeoutMs", bridge.getCoreIdleStopTimeoutMs(tok));
            hostFlags.put("voiceActive", bridge.isVoiceServiceActive(tok));
            hostFlags.put("voiceMuted", bridge.isVoiceMuted(tok));
            hostFlags.put("voiceDictating", bridge.isVoiceDictating(tok));
            String injected = injectWithValues(
                    html,
                    new JSONObject(bridge.getConfig()),
                    endpoints,
                    bridge.getCsrfToken(),
                    hostTheme,
                    resolvedTheme,
                    tok,
                    topDp,
                    bottomDp,
                    leftDp,
                    rightDp,
                    extraKeysVisible,
                    assetVersion);
            int idx = injected.indexOf("window.AndroidBridge=window.Android;");
            if (idx >= 0) {
                return injected.substring(0, idx)
                        + "window.__AG_HOST_FLAGS__=" + hostFlags.toString() + ";"
                        + injected.substring(idx);
            }
            return injected;
        } catch (Exception e) {
            Log.w(TAG, "config injection failed", e);
            return html;
        }
    }

    /** Injects pre-resolved boot config values ahead of the app UI (pure-JVM testable). */
    public static String injectWithValues(String html, JSONObject config, JSONObject endpoints,
                                          String csrfToken, String hostTheme, String resolvedTheme,
                                          String bridgeToken, int topDp, int bottomDp, int leftDp,
                                          int rightDp, boolean extraKeysVisible, String assetVersion) {
        int safeTop = Math.max(0, topDp);
        int safeBottom = extraKeysVisible ? 0 : Math.max(0, bottomDp);
        int safeLeft = Math.max(0, leftDp);
        int safeRight = Math.max(0, rightDp);
        String boot;
        try {
            String insetStyle = (safeTop > 0 || safeBottom > 0 || safeLeft > 0 || safeRight > 0 || extraKeysVisible)
                    ? "<style id=\"ag-initial-insets\">:root{"
                    + "--agy-inset-top:" + safeTop + "px;"
                    + "--agy-inset-bottom:" + safeBottom + "px;"
                    + "--agy-inset-left:" + safeLeft + "px;"
                    + "--agy-inset-right:" + safeRight + "px;"
                    + "}</style>"
                    : "";
            String extraClass = extraKeysVisible
                    ? "document.documentElement.classList.add('agy-extra-keys');"
                    : "";
            boot = "<meta http-equiv=\"Content-Security-Policy\" content=\"" + CSP + "\">"
                    + insetStyle
                    + "<script>(function(){"
                    + extraClass
                    + "window.__APP_CONFIG__=" + (config != null ? config.toString() : "{}") + ";"
                    + "window.__AG_ENDPOINTS__=" + (endpoints != null ? endpoints.toString() : "{}") + ";"
                    + "window.__AG_CSRF__=" + JSONObject.quote(csrfToken != null ? csrfToken : "") + ";"
                    + "window.__AG_HOST_THEME__=" + JSONObject.quote(hostTheme != null ? hostTheme : "system") + ";"
                    + "window.__AG_RESOLVED_THEME__=" + JSONObject.quote(resolvedTheme != null ? resolvedTheme : "light") + ";"
                    + "var _agyTok=" + JSONObject.quote(bridgeToken != null ? bridgeToken : "") + ";"
                    + "window.__AG_NATIVE_BRIDGE_TOKEN__=_agyTok;"
                    + "window.__AG_ASSET_VERSION__=" + JSONObject.quote(assetVersion != null ? assetVersion : "") + ";"
                    + "try{Object.defineProperty(window,'__agCallNative__',{configurable:false,writable:false,enumerable:false,value:function(m){"
                    + "var a=Array.prototype.slice.call(arguments,1);a.unshift(_agyTok);"
                    + "var b=window.Android||window.AndroidBridge;"
                    + "switch(m){"
                    + "case 'startRequest':case 'abortRequest':return (window.AgyNativeHttp&&typeof window.AgyNativeHttp[m]==='function')?window.AgyNativeHttp[m].apply(window.AgyNativeHttp,a):undefined;"
                    + "case 'openDirectoryPicker':case 'saveBlob':case 'onUiReady':case 'onUiError':case 'setSurfaceColor':case 'setTheme':case 'setThemeByUser':case 'onVisualThemeChanged':"
                    + "case 'setDesktopMode':case 'setTextZoom':case 'setExtraKeysVisible':case 'setOledBlack':case 'isOledBlack':case 'setM3Expressive':case 'isM3Expressive':"
                    + "case 'setM3DynamicColor':case 'isM3DynamicColor':case 'getM3PaletteJson':case 'setSidecarsEnabled':case 'isSidecarsEnabled':"
                    + "case 'setCoreIdleStopTimeoutMs':case 'getCoreIdleStopTimeoutMs':case 'setUiReclaimTimeoutMs':case 'getUiReclaimTimeoutMs':"
                    + "case 'setQuotaResetNotifyEnabled':case 'isQuotaResetNotifyEnabled':case 'relaunchApp':case 'onWebScrollState':"
                    + "case 'onAgentState':case 'onConversationSummary':case 'setVisibleConversation':case 'showAgentNotification':case 'wasAgentRecentlyFinished':"
                    + "case 'openLocalPath':case 'openLocalPreview':case 'openRemotePortal':case 'installLocalApk':case 'deleteProjectFolder':"
                    + "case 'hasClipboardImage':case 'readClipboardImage':case 'startVoiceService':case 'stopVoiceService':case 'setVoiceMuted':"
                    + "case 'startVoiceDictation':case 'stopVoiceDictation':case 'getMicrophonePermissionState':"
                    + "case 'acquireWebMicAudioFocus':case 'releaseWebMicAudioFocus':"
                    + "case 'getVoiceDictationLang':case 'setVoiceDictationLang':case 'isVoiceDictationOffline':case 'setVoiceDictationOffline':"
                    + "case 'isKeepScreenOnEnabled':case 'setKeepScreenOnEnabled':case 'setStreamWakeActive':"
                    + "case 'isFlagSecureEnabled':case 'setFlagSecureEnabled':case 'isAppLockEnabled':case 'setAppLockEnabled':"
                    + "case 'tryClaimMcpRefresh':case 'releaseMcpRefresh':case 'markMcpServerReady':case 'resetMcpBackoff':"
                    + "case 'listSavedAccounts':case 'switchSavedAccount':case 'syncCurrentAccount':case 'removeSavedAccount':case 'restartCoreForAccountSwitch':"
                    + "case 'getRecommendedSwitchAccount':case 'markAccountQuotaLimited':case 'markAccountQuotaLimitedWithLabel':case 'saveAccountQuotaSnapshot':"
                    + "case 'startGitHubDeviceAuth':case 'pollGitHubDeviceAuth':case 'copyGitHubDeviceCode':case 'openGitHubDevicePage':"
                    + "case 'configureGitHubSync':case 'getGitHubSyncStatus':case 'runGitHubSyncPull':case 'runGitHubSyncPush':case 'syncFromTermux':"
                    + "case 'getBackupInventory':case 'exportChatsBackup':case 'importChatsFromFile':case 'importChatsFromFolder':case 'startBackupExport':case 'startBackupImport':"
                    + "return (b&&typeof b[m]==='function')?b[m].apply(b,a):undefined;"
                    + "default:return undefined;}"
                    + "}});}catch(e){}"
                    + "window.AndroidBridge=window.Android;"
                    + "try{var u=new URL(window.location.href);if(!u.searchParams.has('useWebSocket')){u.searchParams.set('useWebSocket','false');window.history.replaceState(window.history.state,'',u.pathname+u.search+u.hash);}}catch(e){}"
                    + "window.dialog={showOpenDialog:function(){return new Promise(function(resolve){window.__onDirectoryPicked=function(path){resolve(path);};if(typeof window.__agCallNative__==='function'){window.__agCallNative__('openDirectoryPicker');}else{resolve(null);}});}};"
                    + "})();</script>"
                    // Signals first paint back to native (AndroidBridge.onUiReady)
                    // so the splash is dismissed on real content, not a timer.
                    + "<script src=\"" + READY_SCRIPT + "\"></script>";
        } catch (Exception e) {
            Log.w(TAG, "config injection failed", e);
            return html;
        }
        int head = html.indexOf("<head>");
        String result;
        if (head >= 0) {
            int at = head + "<head>".length();
            result = html.substring(0, at) + "\n" + boot + html.substring(at);
        } else {
            result = boot + html;
        }
        return appendAssetVersion(result, assetVersion);
    }
}
