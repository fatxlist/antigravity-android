package com.agy.ui.webview;

import android.content.Context;
import android.util.Log;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.ThemeManager;
import com.agy.util.AssetReader;

/**
 * Loads our asset UI (assets/web/index.html) with the app config injected ahead
 * of every app script, based at the core's https origin so relative assets and
 * ConnectRPC are same-origin.
 */
public final class AppLoader {

    private static final String TAG = "WebViewHost";
    private static final String APP_ASSET = "web/index.html";
    private static volatile long cachedLastUpdateTime = -1L;
    private static volatile String cachedRawIndexHtml;
    private static volatile String cachedHtmlKey;
    private static volatile String cachedInjectedHtml;

    private AppLoader() {
    }

    public static void load(Context context, WebView webView, ThemeManager theme,
                            AndroidBridge bridge) {
        load(context, webView, theme, bridge, null, false);
    }

    public static void load(Context context, WebView webView, ThemeManager theme,
                            AndroidBridge bridge, EdgeToEdge.InsetsRect initialInsets,
                            boolean extraKeysVisible) {
        String html = cachedRawIndexHtml;
        if (html == null) {
            html = AssetReader.readString(context, APP_ASSET);
            if (html == null) {
                Log.e(TAG, "cannot read " + APP_ASSET + "; UI not loaded");
                return;
            }
            cachedRawIndexHtml = html;
        }
        int port = bridge.getEnginePort();
        // Paint the WebView in the persisted theme BEFORE loading so any frame
        // shown under the fading splash matches the in-app background (no
        // white/dark mismatch flash).
        if (theme != null) {
            theme.applyToWebView(webView);
        }
        String hostTheme;
        if (theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_DARK) {
            hostTheme = "dark";
        } else if (theme != null && theme.mode() == com.agy.theme.ThemeColors.MODE_LIGHT) {
            hostTheme = "light";
        } else {
            hostTheme = "system";
        }
        int topDp = 0;
        int bottomDp = 0;
        int leftDp = 0;
        int rightDp = 0;
        if (initialInsets != null && context != null) {
            float density = context.getResources().getDisplayMetrics().density;
            if (density <= 0f) {
                density = 1f;
            }
            topDp = (int) Math.ceil(initialInsets.top / density);
            bottomDp = extraKeysVisible ? 0 : (int) Math.ceil(initialInsets.navBottom / density);
            leftDp = (int) Math.ceil(initialInsets.left / density);
            rightDp = (int) Math.ceil(initialInsets.right / density);
        }
        String origin = "https://127.0.0.1:" + port + "/";
        String historyUrl = origin + "?hostTheme=" + hostTheme + "&useWebSocket=false";
        String assetVersion = resolveAssetVersion(context);
        int gwPort = (com.agy.gateway.SystemGatewayServer.isServerRunning()
                && com.agy.gateway.SystemGatewayServer.getActivePort() > 0)
                ? com.agy.gateway.SystemGatewayServer.getActivePort()
                : 0;
        String resolvedTheme = theme != null ? theme.getTheme() : "light";
        String tok = bridge.getBlobBridgeToken();
        String key = buildCacheKey(port, gwPort, hostTheme, resolvedTheme,
                topDp, bottomDp, leftDp, rightDp, extraKeysVisible, assetVersion, bridge, tok);
        String injectedHtml = cachedInjectedHtml;
        if (injectedHtml == null || !key.equals(cachedHtmlKey)) {
            injectedHtml = AppHtmlInjector.inject(html, bridge, theme, topDp, bottomDp, leftDp, rightDp,
                    extraKeysVisible, assetVersion);
            if (gwPort > 0) {
                injectedHtml = AppHtmlInjector.rewriteLocalAssetsToGateway(injectedHtml, gwPort);
            }
            cachedHtmlKey = key;
            cachedInjectedHtml = injectedHtml;
        }
        webView.loadDataWithBaseURL(origin, injectedHtml, "text/html", "UTF-8", historyUrl);
    }

    private static String buildCacheKey(int port, int gwPort, String hostTheme, String resolvedTheme,
                                        int topDp, int bottomDp, int leftDp, int rightDp,
                                        boolean extraKeysVisible, String assetVersion,
                                        AndroidBridge bridge, String tok) {
        return port + "|" + gwPort + "|" + hostTheme + "|" + resolvedTheme + "|"
                + topDp + "," + bottomDp + "," + leftDp + "," + rightDp + "|"
                + extraKeysVisible + "|" + assetVersion + "|"
                + bridge.getEngineBaseUrl() + "|" + bridge.getCsrfToken() + "|"
                + tok + "|" + bridge.getConfig() + "|"
                + bridge.isDesktopMode() + "|" + bridge.isExtraKeysVisible() + "|"
                + bridge.isOledBlack(tok) + "|" + bridge.isM3Expressive(tok) + "|" + bridge.isM3DynamicColor(tok) + "|" + bridge.isSidecarsEnabled(tok) + "|"
                + bridge.getCoreIdleStopTimeoutMs(tok) + "|"
                + bridge.isVoiceServiceActive(tok) + "|" + bridge.isVoiceMuted(tok) + "|"
                + bridge.isVoiceDictating(tok);
    }

    public static void clearCache() {
        cachedRawIndexHtml = null;
        cachedHtmlKey = null;
        cachedInjectedHtml = null;
    }

    private static String resolveAssetVersion(Context context) {
        String base = com.agy.BuildConfig.APP_VERSION_CODE + "_" + com.agy.BuildConfig.CORE_VERSION;
        if (context == null) {
            return base;
        }
        long cached = cachedLastUpdateTime;
        if (cached >= 0L) {
            return base + "_" + cached;
        }
        try {
            long lastUpdate = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
            cachedLastUpdateTime = lastUpdate;
            return base + "_" + lastUpdate;
        } catch (Exception ignored) {
            return base;
        }
    }
}
