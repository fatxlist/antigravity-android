package com.agy.ui.webview;

import android.os.Build;
import android.util.Log;
import android.webkit.WebView;

/** WebView resume/timer/memory lifecycle, kept out of the activity. */
public final class WebViewLifecycle {

    private static final String TAG = "WebViewHost";

    private WebViewLifecycle() {
    }

    /** Unpauses process-global WebView timers without emitting a host-resume event. */
    public static void ensureResumed(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.onResume();
            webView.resumeTimers();
        } catch (Exception e) {
            Log.w(TAG, "failed to ensureResumed webView", e);
        }
    }

    /** Resume the page and tell it the host is back in front. */
    public static void resume(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.onResume();
            webView.resumeTimers();
            webView.evaluateJavascript(
                    "(function(){ try { window.dispatchEvent(new CustomEvent('agy:host-resume')); } catch(e){} })();",
                    null);
        } catch (Exception e) {
            Log.w(TAG, "failed to resume webView", e);
        }
    }

    /**
     * Pauses page callbacks while the UI activity is hidden without calling
     * process-global {@code pauseTimers()}, which can wedge Blink/V8 across
     * Android Cached App Freezer freeze/thaw cycles and renderer recreation.
     */
    public static void pause(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.onPause();
        } catch (Exception e) {
            Log.w(TAG, "failed to pause webView", e);
        }
    }

    /**
     * Adjusts WebView renderer scheduling importance on API 26+ so active agents can
     * continue running cleanly while idle background tabs yield CPU/RAM pressure.
     */
    public static void setRendererPriority(WebView webView, boolean important) {
        if (webView == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            webView.setRendererPriorityPolicy(
                    important ? WebView.RENDERER_PRIORITY_IMPORTANT : WebView.RENDERER_PRIORITY_BOUND,
                    !important);
        } catch (Throwable ignored) {
        }
    }

    public static void freeMemory(WebView webView) {
        if (webView == null) {
            return;
        }
        try {
            webView.freeMemory();
        } catch (Exception e) {
            Log.w(TAG, "freeMemory failed", e);
        }
    }
}
