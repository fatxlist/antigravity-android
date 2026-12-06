package com.agy.ui.webview;

import android.os.Build;
import android.webkit.CookieManager;
import android.webkit.WebSettings;
import android.webkit.WebView;

import com.agy.runtime.RuntimeConfig;

/** Applies the full WebView settings profile (desktop UA, file access, TLS). */
public final class WebSettingsFactory {

    private static final String TAG = "WebViewHost";

    public static final String DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/130.0.0.0 Safari/537.36 Antigravity/" + RuntimeConfig.CORE_VERSION;

    private WebSettingsFactory() {
    }

    private static String defaultUserAgent = null;

    public static void configure(WebView view) {
        WebSettings settings = view.getSettings();
        if (defaultUserAgent == null) {
            defaultUserAgent = settings.getUserAgentString();
        }
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        settings.setSupportMultipleWindows(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        boolean desktop = DesktopModePrefs.isDesktopMode(view.getContext());
        applyDesktopMode(view, desktop);

        int textZoom = TextZoomPrefs.getTextZoom(view.getContext());
        applyTextZoom(view, textZoom);

        // The app document uses its pinned HTTPS loopback origin; file:// access
        // is disabled, and compatibility mixed-content mode lets loopback HTTP
        // dev-server preview iframes load while AgyWebViewClient, CSP, and
        // network_security_config strictly block arbitrary external HTTP.
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true); // Needed for content:// file-picker results.
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.setSafeBrowsingEnabled(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                settings.setOffscreenPreRaster(false);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void applyDesktopMode(WebView view, boolean desktop) {
        WebSettings settings = view.getSettings();
        if (defaultUserAgent == null) {
            defaultUserAgent = settings.getUserAgentString();
        }
        settings.setUserAgentString(desktop ? DESKTOP_UA : defaultUserAgent);
        // Always honour <meta name="viewport"> so tablet-scale.js can narrow the layout viewport
        // via width + initial-scale on tablets while keeping phones at device-width / 1.0.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
    }

    public static void applyTextZoom(WebView view, int zoom) {
        view.getSettings().setTextZoom(TextZoomPrefs.clamp(zoom));
    }
}
