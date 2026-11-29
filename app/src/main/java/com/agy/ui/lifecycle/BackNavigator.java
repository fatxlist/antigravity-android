package com.agy.ui.lifecycle;

import android.app.Activity;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.webkit.ValueCallback;
import android.webkit.WebView;
import android.widget.Toast;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Step-by-step Back navigation combined with a 2-second double-back-to-exit guard.
 * Dispatches Back to {@code window.__agHandleBack()} first to dismiss overlays, sidebars,
 * and SPA routes cleanly before falling back to WebView history or the double-back guard.
 */
public final class BackNavigator {

    private static final long BACK_EXIT_WINDOW_MS = 2000L;
    private static final long JS_EVAL_TIMEOUT_MS = 600L;
    private static final String JS_HANDLE_BACK =
            "(function(){try{if(typeof window.__agHandleBack!=='function')return '0';"
                    + "var r=window.__agHandleBack();"
                    + "return r==='exit'?'2':(r?'1':'0');}catch(e){return '0';}})()";

    private static long lastRootBackAtMs = 0L;
    private static final AtomicBoolean backInFlight = new AtomicBoolean(false);
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private BackNavigator() {
    }

    private static boolean isActivityAlive(Activity activity) {
        if (activity == null) {
            return true;
        }
        if (activity.isFinishing()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) {
            return false;
        }
        return true;
    }

    /**
     * Dispatches Back asynchronously to {@code window.__agHandleBack()}:
     * <ul>
     *   <li>{@code "1"}: consumed by JS (overlay/sidebar/SPA history); resets exit confirmation timer.</li>
     *   <li>{@code "2"}: clean Home root — triggers 2s double-back toast, then {@code onExitConfirmed}.</li>
     *   <li>{@code "0"} (or timeout/error): walks {@code webView.canGoBack()} if possible, else double-back guard.</li>
     * </ul>
     */
    public static void handleAsync(final Activity activity, final WebView webView, final Runnable onExitConfirmed) {
        if (!isActivityAlive(activity)) {
            return;
        }
        if (webView == null) {
            handleRootExitPress(activity, onExitConfirmed);
            return;
        }
        if (!backInFlight.compareAndSet(false, true)) {
            return;
        }

        final AtomicBoolean completed = new AtomicBoolean(false);
        final Runnable timeoutTask = new Runnable() {
            @Override
            public void run() {
                if (completed.compareAndSet(false, true)) {
                    backInFlight.set(false);
                    if (!isActivityAlive(activity)) {
                        return;
                    }
                    if (webView.canGoBack()) {
                        lastRootBackAtMs = 0L;
                        webView.goBack();
                    } else {
                        handleRootExitPress(activity, onExitConfirmed);
                    }
                }
            }
        };
        MAIN_HANDLER.postDelayed(timeoutTask, JS_EVAL_TIMEOUT_MS);

        try {
            webView.evaluateJavascript(JS_HANDLE_BACK, new ValueCallback<String>() {
                @Override
                public void onReceiveValue(String value) {
                    if (!completed.compareAndSet(false, true)) {
                        return;
                    }
                    MAIN_HANDLER.removeCallbacks(timeoutTask);
                    backInFlight.set(false);
                    if (!isActivityAlive(activity)) {
                        return;
                    }
                    String trimmed = value != null ? value.trim() : "";
                    if ("\"1\"".equals(trimmed) || "1".equals(trimmed)) {
                        lastRootBackAtMs = 0L;
                        return;
                    }
                    if ("\"2\"".equals(trimmed) || "2".equals(trimmed)) {
                        handleRootExitPress(activity, onExitConfirmed);
                        return;
                    }
                    if (webView.canGoBack()) {
                        lastRootBackAtMs = 0L;
                        webView.goBack();
                    } else {
                        handleRootExitPress(activity, onExitConfirmed);
                    }
                }
            });
        } catch (Throwable ignored) {
            if (completed.compareAndSet(false, true)) {
                MAIN_HANDLER.removeCallbacks(timeoutTask);
                backInFlight.set(false);
                if (!isActivityAlive(activity)) {
                    return;
                }
                if (webView.canGoBack()) {
                    lastRootBackAtMs = 0L;
                    webView.goBack();
                } else {
                    handleRootExitPress(activity, onExitConfirmed);
                }
            }
        }
    }

    private static void handleRootExitPress(Context context, Runnable onExitConfirmed) {
        long now = SystemClock.elapsedRealtime();
        if (lastRootBackAtMs > 0L && (now - lastRootBackAtMs) <= BACK_EXIT_WINDOW_MS) {
            lastRootBackAtMs = 0L;
            if (onExitConfirmed != null) {
                onExitConfirmed.run();
            }
            return;
        }
        lastRootBackAtMs = now;
        if (context != null) {
            Toast.makeText(context, "Press back again to exit", Toast.LENGTH_SHORT).show();
        }
    }

    /** Legacy synchronous helper (walks WebView history and requires 2s double-back to exit). */
    public static boolean handle(Context context, WebView webView) {
        if (webView != null && webView.canGoBack()) {
            lastRootBackAtMs = 0L;
            webView.goBack();
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        if (lastRootBackAtMs > 0L && (now - lastRootBackAtMs) <= BACK_EXIT_WINDOW_MS) {
            lastRootBackAtMs = 0L;
            return false;
        }
        lastRootBackAtMs = now;
        if (context != null) {
            Toast.makeText(context, "Press back again to exit", Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    /** Legacy overload without double-back confirmation prompt. */
    public static boolean handle(WebView webView) {
        return handle(null, webView);
    }
}
