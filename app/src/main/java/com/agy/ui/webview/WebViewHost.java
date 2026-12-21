package com.agy.ui.webview;

import android.content.Context;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;
import com.agy.core.CoreReadyProbe;
import com.agy.oauth.OAuthManager;
import com.agy.theme.EdgeToEdge;
import com.agy.theme.ThemeManager;
import com.agy.util.CoreUrl;

/**
 * Builds and configures the single WebView that hosts *our* patched UI
 * (assets/web/index.html). The HTML is injected inline but based at the core's
 * https origin. The native object is exposed as `Android`.
 */
public final class WebViewHost {

    public static final String DESKTOP_UA = WebSettingsFactory.DESKTOP_UA;

    public interface Listener {
        void onPageFinished(String url);

        void onTlsPageError(String url);

        default void onRenderProcessGone(boolean didCrash) {
        }
    }

    private final Context context;
    private final ThemeManager theme;
    private final OAuthManager oauth;
    private final AndroidBridge bridge;
    private final WebView webView;
    private final NativeHttpBridge nativeHttpBridge;
    private final AgyWebChromeClient chromeClient;
    private final LocalAssetServer assetServer = new LocalAssetServer();
    private Listener listener;
    static final String TLS_PATH = "/agy-tls.html";
    private String pendingTlsUrl;
    private Runnable pendingAppLoad;

    public WebViewHost(Context context, ThemeManager theme, OAuthManager oauth,
                       AndroidBridge bridge, AgyWebChromeClient.FileChooserCallback fileChooserCallback,
                       AgyWebChromeClient.AudioPermissionCallback audioPermissionCallback) {
        this.context = context;
        this.theme = theme;
        this.oauth = oauth;
        this.bridge = bridge;
        this.webView = WebViewFactory.create(context, bridge, theme);
        this.nativeHttpBridge = new NativeHttpBridge(webView, bridge.getBlobBridgeToken());
        this.webView.addJavascriptInterface(nativeHttpBridge, "AgyNativeHttp");
        this.chromeClient = new AgyWebChromeClient(
                context, bridge, new PopupWindowHandler(context, oauth),
                fileChooserCallback, audioPermissionCallback);
        this.webView.setWebChromeClient(this.chromeClient);
        this.webView.setWebViewClient(new AgyWebViewClient(
                context, oauth, assetServer, bridge, new Listener() {
            @Override
            public void onTlsPageError(String url) {
                if (url == null || !url.equals(pendingTlsUrl)) return;
                pendingAppLoad = null;
                if (WebViewHost.this.listener != null) {
                    WebViewHost.this.listener.onTlsPageError(url);
                }
            }

            @Override
            public void onPageFinished(String url) {
                if (pendingTlsUrl != null) {
                    if (!pendingTlsUrl.equals(url)) return;
                    Runnable load = pendingAppLoad;
                    pendingAppLoad = null;
                    pendingTlsUrl = null;
                    if (load != null) load.run();
                    return;
                }
                if (WebViewHost.this.listener != null) {
                    WebViewHost.this.listener.onPageFinished(url);
                }
            }

            @Override
            public void onRenderProcessGone(boolean didCrash) {
                if (WebViewHost.this.listener != null) {
                    WebViewHost.this.listener.onRenderProcessGone(didCrash);
                }
            }
        }));
        this.webView.setDownloadListener(new android.webkit.DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                if (com.agy.ui.MainActivity.activeActivity != null) {
                    com.agy.ui.download.FileDownloader.handleDownload(
                            com.agy.ui.MainActivity.activeActivity, webView, url,
                            userAgent, contentDisposition, mimetype, contentLength);
                }
            }
        });
    }

    public WebViewHost(Context context, ThemeManager theme, OAuthManager oauth,
                       AndroidBridge bridge, AgyWebChromeClient.FileChooserCallback fileChooserCallback) {
        this(context, theme, oauth, bridge, fileChooserCallback, null);
    }

    public WebViewHost(Context context, ThemeManager theme, OAuthManager oauth,
                       AndroidBridge bridge) {
        this(context, theme, oauth, bridge, null, null);
    }

    public void onRecordAudioPermissionResult(boolean granted) {
        chromeClient.onRecordAudioPermissionResult(granted);
    }

    public void cancelPendingPermissions() {
        chromeClient.cancelPendingPermissions();
    }

    public boolean hasPendingAudioPermissionRequest() {
        return chromeClient != null && chromeClient.hasPendingAudioPermissionRequest();
    }

    public WebView getWebView() {
        return webView;
    }

    /** Releases WebView renderer caches; safe to call repeatedly. */
    public void freeMemory() {
        WebViewLifecycle.freeMemory(webView);
    }

    /** Clears the in-memory static asset LRU cache. */
    public void clearAssetCache() {
        assetServer.clearCache();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public static String startUrl(int port) {
        return CoreUrl.startUrl(port);
    }

    public static String startUrl(int port, String csrfToken) {
        return CoreUrl.startUrl(port, csrfToken);
    }

    public boolean isDesktopMode() {
        return DesktopModePrefs.isDesktopMode(context);
    }

    public void setDesktopMode(boolean enabled) {
        DesktopModePrefs.setDesktopMode(context, enabled);
        webView.post(new Runnable() {
            @Override
            public void run() {
                WebSettingsFactory.applyDesktopMode(webView, enabled);
                webView.reload();
            }
        });
    }

    public int getTextZoom() {
        return TextZoomPrefs.getTextZoom(context);
    }

    public void setTextZoom(final int zoom) {
        final int clamped = TextZoomPrefs.clamp(zoom);
        TextZoomPrefs.setTextZoom(context, clamped);
        webView.post(new Runnable() {
            @Override
            public void run() {
                WebSettingsFactory.applyTextZoom(webView, clamped);
            }
        });
    }

    /** Loads our asset UI with the app config injected ahead of every app script. */
    public void loadApp() {
        loadApp(null, false);
    }

    /** Loads our asset UI with initial safe-area insets and extra-keys state pre-seeded. */
    public void loadApp(EdgeToEdge.InsetsRect initialInsets, boolean extraKeysVisible) {
        // Chromium may reject fetch/XHR without reporting subresource SSL errors.
        // Navigate first so AgyWebViewClient can validate the current leaf on a
        // main-frame request before the injected UI starts its streaming RPCs.
        Runnable load = () -> AppLoader.load(context, webView, theme, bridge, initialInsets, extraKeysVisible);
        pendingAppLoad = null;
        pendingTlsUrl = null;
        if (!CoreReadyProbe.hasSessionPin()) {
            load.run();
            return;
        }
        pendingAppLoad = load;
        pendingTlsUrl = CoreUrl.baseUrl(bridge.getEnginePort()) + TLS_PATH + "?boot=" + System.nanoTime();
        webView.loadUrl(pendingTlsUrl);
    }

    /** Attaches a WebMessagePort fast-path for NativeHttpBridge on the trusted origin. */
    public void attachNativeHttpMessageChannel() {
        nativeHttpBridge.attachWebMessageChannel();
    }

    /** Must run before the owning activity destroys the WebView. */
    public void destroy() {
        pendingAppLoad = null;
        pendingTlsUrl = null;
        nativeHttpBridge.shutdown();
        webView.removeJavascriptInterface("AgyNativeHttp");
    }
}
