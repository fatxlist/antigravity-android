package com.agy.ui.splash;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.agy.theme.ThemeColors;
import com.agy.theme.ThemeManager;

/**
 * Owns the splash overlay: renders the lightweight native Canvas
 * {@link NativeSplashDotsView} during startup to avoid eager WebView
 * allocation, and lazily creates a WebView only for transient restart status or
 * fail-closed error overlays.
 */
public final class SplashController {

    public static final int MODE_LOADING = 0;
    public static final int MODE_TRANSIENT = 1;
    public static final int MODE_ERROR = 2;

    private final Context context;
    private final ThemeManager theme;
    private final FrameLayout root;
    private final FrameLayout container;
    private final NativeSplashDotsView nativeDotsView;

    private View errorOverlayView;
    private TextView errorTitleView;
    private TextView errorMessageView;
    private Button errorRetryButton;
    private SplashRetryListener retryListener;
    private boolean dismissed = false;
    private boolean destroyed = false;
    private boolean fatalShown = false;
    private int mode = MODE_LOADING;
    private String lastTitle;
    private String lastMessage;
    private boolean lastRetryable = false;

    public SplashController(Context context, ThemeManager theme, FrameLayout root) {
        this.context = context;
        this.theme = theme;
        this.root = root;

        this.container = new FrameLayout(context);
        this.container.setBackgroundColor(backgroundInt());

        this.nativeDotsView = new NativeSplashDotsView(context);
        this.nativeDotsView.setDark(isDark());
        this.nativeDotsView.setAccentColor(splashAccentColor());
        FrameLayout.LayoutParams dotsParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        this.container.addView(this.nativeDotsView, dotsParams);
    }

    public View view() {
        return container;
    }

    public int mode() {
        return mode;
    }

    public boolean isFatalShown() {
        return fatalShown;
    }

    public void setRetryListener(SplashRetryListener listener) {
        this.retryListener = listener;
        if (errorRetryButton != null) {
            errorRetryButton.setVisibility(listener != null && lastRetryable ? View.VISIBLE : View.GONE);
        }
    }

    /** First render of the loading splash (before any show* call). */
    public void loadInitial() {
        if (destroyed) {
            return;
        }
        mode = MODE_LOADING;
        showNativeDots();
    }

    /** Show the animated loading splash again (startup or post-restart ready). */
    public void showLoading() {
        if (destroyed) {
            return;
        }
        setVisible();
        mode = MODE_LOADING;
        showNativeDots();
    }

    /** Non-fatal status (auto-restart running): overlay without a Retry button. */
    public void showTransient(String message) {
        if (destroyed || fatalShown) {
            return;
        }
        setVisible();
        boolean sameState = mode == MODE_TRANSIENT && safeEquals(lastMessage, message);
        mode = MODE_TRANSIENT;
        if (!sameState) {
            lastTitle = "Restarting Antigravity";
            lastMessage = message;
            lastRetryable = false;
            showErrorOverlay();
        }
    }

    /** Fail-closed startup failure: readable message with a Retry action. */
    public void showFatalError(String message) {
        if (destroyed || fatalShown) {
            return;
        }
        fatalShown = true;
        mode = MODE_ERROR;
        setVisible();
        lastTitle = "Antigravity failed to start";
        lastMessage = message;
        lastRetryable = retryListener != null;
        showErrorOverlay();
    }

    /** Called when a fresh ready generation begins; errors can be shown again. */
    public void clearFatal() {
        fatalShown = false;
    }

    public void setVisible() {
        if (destroyed) {
            return;
        }
        dismissed = false;
        container.animate().cancel();
        container.setAlpha(1f);
        if (container.getVisibility() != View.VISIBLE) {
            container.setVisibility(View.VISIBLE);
        }
        if (root != null) {
            root.bringChildToFront(container);
        }
    }

    /** Idempotent; called by AndroidBridge.onUiReady() on the main thread. */
    public void dismiss() {
        if (dismissed || destroyed) {
            return;
        }
        dismissed = true;
        container.animate()
                .alpha(0f)
                .setDuration(120)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!dismissed || destroyed) {
                            return;
                        }
                        container.setVisibility(View.GONE);
                        nativeDotsView.releaseResources();
                        destroyErrorWebView();
                    }
                })
                .start();
    }

    /** Re-render the splash after a theme/configuration change. */
    public void refresh() {
        if (destroyed) {
            return;
        }
        container.setBackgroundColor(backgroundInt());
        nativeDotsView.setDark(isDark());
        nativeDotsView.setAccentColor(splashAccentColor());
        if (errorOverlayView != null && !dismissed && (mode == MODE_TRANSIENT || mode == MODE_ERROR)) {
            updateErrorOverlayStyle();
        }
    }

    /** Idempotent teardown releasing animations and any lazily allocated WebView. */
    public void destroy() {
        if (destroyed) {
            return;
        }
        destroyed = true;
        dismissed = true;
        try {
            container.animate().cancel();
        } catch (Throwable ignored) {
        }
        try {
            nativeDotsView.releaseResources();
        } catch (Throwable ignored) {
        }
        destroyErrorWebView();
        try {
            ViewGroup parent = (ViewGroup) container.getParent();
            if (parent != null) {
                parent.removeView(container);
            }
        } catch (Throwable ignored) {
        }
    }

    /** API31+: cross-fade the system splash into this overlay. */
    public void installExitAnimation(Activity activity) {
        SplashExitInstaller.install(activity, container);
    }

    private void showNativeDots() {
        container.setBackgroundColor(backgroundInt());
        nativeDotsView.setDark(isDark());
        nativeDotsView.setAccentColor(splashAccentColor());
        nativeDotsView.setVisibility(View.VISIBLE);
        nativeDotsView.startAnimation();
        if (errorOverlayView != null) {
            errorOverlayView.setVisibility(View.GONE);
        }
    }

    private void showErrorOverlay() {
        nativeDotsView.stopAnimation();
        nativeDotsView.setVisibility(View.GONE);
        View overlay = ensureErrorOverlay();
        overlay.setVisibility(View.VISIBLE);
        if (errorTitleView != null) {
            errorTitleView.setText(lastTitle != null ? lastTitle : "");
        }
        if (errorMessageView != null) {
            errorMessageView.setText(lastMessage != null ? lastMessage : "");
        }
        if (errorRetryButton != null) {
            errorRetryButton.setVisibility(lastRetryable && retryListener != null ? View.VISIBLE : View.GONE);
        }
        updateErrorOverlayStyle();
    }

    private View ensureErrorOverlay() {
        if (errorOverlayView != null) {
            return errorOverlayView;
        }
        float d = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(24 * d);
        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(pad, pad, pad, pad);

        errorTitleView = new TextView(context);
        errorTitleView.setTextSize(18f);
        errorTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        errorTitleView.setGravity(Gravity.CENTER);
        card.addView(errorTitleView);

        errorMessageView = new TextView(context);
        errorMessageView.setTextSize(13f);
        errorMessageView.setTypeface(Typeface.MONOSPACE);
        errorMessageView.setPadding(0, Math.round(12 * d), 0, Math.round(18 * d));
        errorMessageView.setTextIsSelectable(true);
        card.addView(errorMessageView);

        errorRetryButton = new Button(context);
        errorRetryButton.setText("Retry");
        errorRetryButton.setAllCaps(false);
        GradientDrawable btnBg = new GradientDrawable();
        btnBg.setCornerRadius(10 * d);
        btnBg.setColor(0xFF0284C7);
        errorRetryButton.setBackground(btnBg);
        errorRetryButton.setTextColor(Color.WHITE);
        errorRetryButton.setPadding(Math.round(24 * d), Math.round(10 * d), Math.round(24 * d), Math.round(10 * d));
        errorRetryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                SplashRetryListener l = retryListener;
                if (l != null) {
                    l.onRetry();
                }
            }
        });
        card.addView(errorRetryButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        FrameLayout centerWrap = new FrameLayout(context);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        centerWrap.addView(card, lp);
        scroll.addView(centerWrap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        errorOverlayView = scroll;
        container.addView(errorOverlayView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return errorOverlayView;
    }

    private void updateErrorOverlayStyle() {
        int bg = backgroundInt();
        int fg = isDark() ? 0xFFF4F4F5 : 0xFF18181B;
        int subFg = isDark() ? 0xFFA1A1AA : 0xFF52525B;
        if (errorOverlayView != null) {
            errorOverlayView.setBackgroundColor(bg);
        }
        if (errorTitleView != null) {
            errorTitleView.setTextColor(fg);
        }
        if (errorMessageView != null) {
            errorMessageView.setTextColor(subFg);
        }
    }

    private void destroyErrorWebView() {
        View v = errorOverlayView;
        errorOverlayView = null;
        errorTitleView = null;
        errorMessageView = null;
        errorRetryButton = null;
        if (v != null) {
            try {
                container.removeView(v);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean isDark() {
        return theme == null || theme.isDark();
    }

    private Integer splashAccentColor() {
        if (theme != null && theme.isM3Expressive()) {
            com.agy.theme.MaterialExpressivePalette.Scheme s = theme.getM3Scheme();
            if (s != null) {
                return Integer.valueOf(s.primary);
            }
        }
        return null;
    }

    private int backgroundInt() {
        return theme != null ? theme.getBackgroundColor() : ThemeColors.COLOR_DARK;
    }

    private String foreground() {
        return theme != null ? theme.getForegroundHex() : ThemeColors.FG_DARK_HEX;
    }

    private String background() {
        return theme != null ? theme.getBackgroundHex() : ThemeColors.BG_DARK_HEX;
    }

    private static boolean safeEquals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
