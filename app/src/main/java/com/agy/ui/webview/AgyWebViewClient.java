package com.agy.ui.webview;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.util.Log;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.agy.bridge.AndroidBridge;
import com.agy.oauth.OAuthManager;
import com.agy.util.SensitiveDataRedactor;
import com.agy.util.TrustedCoreOrigin;

/** WebView client: OAuth interception, loopback TLS, and static asset serving. */
public final class AgyWebViewClient extends WebViewClient {

    private static final String TAG = "WebViewHost";

    private final Context context;
    private final OAuthManager oauth;
    private final LocalAssetServer assetServer;
    private final LoopbackSidecarProxy sidecarProxy = new LoopbackSidecarProxy();
    private final AndroidBridge bridge;
    private final WebViewHost.Listener listener;

    public AgyWebViewClient(Context context, OAuthManager oauth, LocalAssetServer assetServer,
                            AndroidBridge bridge, WebViewHost.Listener listener) {
        this.context = context;
        this.oauth = oauth;
        this.assetServer = assetServer;
        this.bridge = bridge;
        this.listener = listener;
    }

    @Override
    public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
        if (req != null && req.getUrl() != null) {
            if (listener != null && req.isForMainFrame()
                    && WebViewHost.TLS_PATH.equals(req.getUrl().getPath())) {
                listener.onTlsPageError(req.getUrl().toString());
            }
            Log.w(TAG, "Resource load error: "
                    + SensitiveDataRedactor.safeUrl(req.getUrl().toString()) + " err="
                    + (err != null ? err.getDescription() : "unknown"));
        }
    }

    @Override
    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) {
            return true;
        }
        Uri uri = request.getUrl();
        Log.i(TAG, "shouldOverrideUrlLoading url="
                + SensitiveDataRedactor.safeUrl(uri.toString()));
        if (!request.isForMainFrame()) {
            // The web UI embeds HTTPS previews, loopback HTTP dev-server/sidecar previews,
            // and inline blob:/data: artifact or chart frames inside subframes.
            // Keep external HTTP and file/javascript/intent schemes blocked.
            String scheme = uri.getScheme();
            if ("blob".equalsIgnoreCase(scheme)
                    || "data".equalsIgnoreCase(scheme)
                    || "about".equalsIgnoreCase(scheme)) {
                return false;
            }
            if ("https".equalsIgnoreCase(scheme)) {
                return false;
            }
            if ("http".equalsIgnoreCase(scheme) && isLoopbackHost(uri)) {
                return false;
            }
            return true;
        }
        return handleNavigation(v, uri.toString());
    }

    private static boolean isLoopbackHost(Uri uri) {
        if (uri == null || uri.getUserInfo() != null) {
            return false;
        }
        String host = uri.getHost();
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
    }

    @Override
    @SuppressWarnings("deprecation")
    public boolean shouldOverrideUrlLoading(WebView v, String url) {
        Log.i(TAG, "shouldOverrideUrlLoading(deprecated) url="
                + SensitiveDataRedactor.safeUrl(url));
        return handleNavigation(v, url);
    }

    private boolean handleNavigation(WebView v, String url) {
        if (url == null || url.isEmpty() || url.equals("about:blank")) {
            return false;
        }
        try {
            Uri uri = Uri.parse(url);
            if (!TrustedCoreOrigin.matches(uri, bridge.getEnginePort())) {
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    // Do not open internal backend API endpoints in external browser
                    if (url.contains("googleapis.com/oauth2/v2/userinfo")
                            || url.contains("googleapis.com/auth")) {
                        return true;
                    }
                    Log.i(TAG, "non-core navigation -> external browser: "
                            + SensitiveDataRedactor.safeUrl(url));
                    oauth.openInBrowser(context, url);
                }
                // Never fall through to render a non-core top-level document in
                // the WebView if no browser handler is installed.
                return true;
            }
        } catch (Exception e) {
            Log.w(TAG, "cannot parse uri: " + SensitiveDataRedactor.safeUrl(url), e);
            return true;
        }
        return oauth.intercept(context, url);
    }

    /**
     * Server-side (3xx) redirects do not always reach shouldOverrideUrlLoading;
     * only the exact core origin may remain in the bridge-enabled WebView.
     */
    @Override
    public void onPageStarted(WebView v, String url, Bitmap favicon) {
        if (url == null || url.isEmpty() || url.equals("about:blank")) {
            return;
        }
        try {
            Uri uri = Uri.parse(url);
            if (!TrustedCoreOrigin.matches(uri, bridge.getEnginePort())) {
                Log.i(TAG, "onPageStarted intercepted non-core url: "
                        + SensitiveDataRedactor.safeUrl(url));
                v.stopLoading();
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    if (!url.contains("googleapis.com/oauth2/v2/userinfo")
                            && !url.contains("googleapis.com/auth")) {
                        oauth.openInBrowser(context, url);
                    }
                }
                return;
            }
        } catch (Exception ignored) {
            v.stopLoading();
            return;
        }
        if (oauth.intercept(context, url)) {
            Log.i(TAG, "onPageStarted stopped auth url="
                    + SensitiveDataRedactor.safeUrl(url));
            v.stopLoading();
        }
    }

    @Override
    public void onReceivedSslError(WebView v, SslErrorHandler handler, SslError error) {
        String rawUrl = (error != null) ? error.getUrl() : null;
        if (rawUrl != null) {
            try {
                Uri uri = Uri.parse(rawUrl);
                int enginePort = bridge.getEnginePort();
                boolean isTrustedHttps = TrustedCoreOrigin.matches(uri, enginePort);
                boolean isTrustedWss = "wss".equalsIgnoreCase(uri.getScheme())
                        && "127.0.0.1".equals(uri.getHost())
                        && uri.getUserInfo() == null
                        && uri.getPort() == enginePort;
                if ((isTrustedHttps || isTrustedWss)
                        && com.agy.core.CoreReadyProbe.matchesCert(context, error.getCertificate())) {
                    handler.proceed();
                    return;
                }
            } catch (Exception ignored) {
            }
        }
        Log.w(TAG, "rejecting TLS error in WebView: "
                + SensitiveDataRedactor.safeUrl(rawUrl));
        // Only the active session certificate is accepted for an ephemeral core.
        // Any remaining TLS error is unexpected and must fail closed.
        handler.cancel();
    }

    @Override
    public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest request) {
        if (request == null || request.getUrl() == null) {
            return null;
        }
        Uri url = request.getUrl();
        WebResourceResponse asset = assetServer.intercept(context, url, request.getMethod(),
                bridge.getEnginePort());
        if (asset != null) {
            return asset;
        }
        if (!"http".equalsIgnoreCase(url.getScheme())) {
            return null;
        }
        return sidecarProxy.intercept(request, bridge.getEnginePort());
    }

    @Override
    @SuppressWarnings("deprecation")
    public WebResourceResponse shouldInterceptRequest(WebView v, String url) {
        if (url == null) {
            return null;
        }
        int enginePort = bridge.getEnginePort();
        try {
            WebResourceResponse asset = assetServer.intercept(context, Uri.parse(url), "GET", enginePort);
            if (asset != null) {
                return asset;
            }
        } catch (Exception ignored) {
        }
        return sidecarProxy.interceptUrl(url, "GET", null, enginePort);
    }

    @Override
    public void onPageFinished(WebView v, String url) {
        if (listener != null) {
            listener.onPageFinished(url);
        }
    }

    @Override
    public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
        boolean didCrash = false;
        int priority = -1;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && detail != null) {
            didCrash = detail.didCrash();
            priority = detail.rendererPriorityAtExit();
        }
        Log.e(TAG, "WebView renderer process gone (didCrash=" + didCrash + ", priority=" + priority + "); recovering");
        if (listener != null) {
            listener.onRenderProcessGone(didCrash);
        }
        return true;
    }
}
