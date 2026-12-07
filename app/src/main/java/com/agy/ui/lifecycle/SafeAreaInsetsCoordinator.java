package com.agy.ui.lifecycle;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebView;
import android.widget.LinearLayout;

import com.agy.theme.EdgeToEdge;
import com.agy.theme.ImeInsetsAnimator;
import com.agy.ui.extra.ExtraKeysBarView;

/** Coordinates edge-to-edge safe areas, IME bottom padding, and CSS inset sync with the WebView. */
public final class SafeAreaInsetsCoordinator {

    public interface Host {
        LinearLayout getContentColumn();
        ExtraKeysBarView getExtraKeysBar();
        WebView getWebView();
        boolean isReadyForJs();
        void onImeAnimatingChanged(boolean active);
    }

    private final Host host;
    private EdgeToEdge.InsetsRect lastInsets;
    private int appliedImeBottomPadding = 0;
    private String lastPushedSafeAreaKey;

    public SafeAreaInsetsCoordinator(Host host) {
        this.host = host;
    }

    public void install(final Activity activity, View rootLayout) {
        if (activity == null || rootLayout == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ImeInsetsAnimator.install(rootLayout, new ImeInsetsAnimator.Listener() {
                @Override
                public WindowInsets onApplyInsets(WindowInsets rawInsets,
                                                  EdgeToEdge.InsetsRect r,
                                                  boolean deferringIme) {
                    lastInsets = r;
                    ExtraKeysBarView extraKeysBar = host != null ? host.getExtraKeysBar() : null;
                    boolean extraVisible = extraKeysBar != null
                            && extraKeysBar.getVisibility() == View.VISIBLE;
                    if (extraKeysBar != null) {
                        extraKeysBar.setBottomInset(extraVisible ? r.navBottom : 0);
                    }
                    if (!deferringIme) {
                        applyImeBottomPadding(r.imeBottom, r.navBottom);
                    }
                    pushToJs(activity, false);
                    return EdgeToEdge.passSafeAreasConsumeIme(rawInsets, extraVisible);
                }

                @Override
                public void onImeAnimationStart() {
                    if (host != null) {
                        host.onImeAnimatingChanged(true);
                    }
                }

                @Override
                public void onImeAnimationProgress(int imeBottomPx, int navBottomPx) {
                    ExtraKeysBarView extraKeysBar = host != null ? host.getExtraKeysBar() : null;
                    if (extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE) {
                        int targetPad = EdgeToEdge.computeImeBottomPadding(imeBottomPx, navBottomPx);
                        extraKeysBar.setTranslationY(-Math.max(0, targetPad - appliedImeBottomPadding));
                    }
                }

                @Override
                public void onImeAnimationEnd(EdgeToEdge.InsetsRect finalInsets) {
                    ExtraKeysBarView extraKeysBar = host != null ? host.getExtraKeysBar() : null;
                    if (extraKeysBar != null) {
                        extraKeysBar.setTranslationY(0f);
                    }
                    if (finalInsets != null) {
                        lastInsets = finalInsets;
                        applyImeBottomPadding(finalInsets.imeBottom, finalInsets.navBottom);
                    }
                    if (host != null) {
                        host.onImeAnimatingChanged(false);
                    }
                }
            });
        } else {
            final int imeThresholdPx = Math.round(100f * activity.getResources().getDisplayMetrics().density);
            rootLayout.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    EdgeToEdge.InsetsRect r = EdgeToEdge.resolveInsets(insets, imeThresholdPx);
                    lastInsets = r;
                    ExtraKeysBarView extraKeysBar = host != null ? host.getExtraKeysBar() : null;
                    boolean extraVisible = extraKeysBar != null
                            && extraKeysBar.getVisibility() == View.VISIBLE;
                    if (extraKeysBar != null) {
                        extraKeysBar.setBottomInset(extraVisible ? r.navBottom : 0);
                    }
                    applyImeBottomPadding(r.imeBottom, r.navBottom);
                    pushToJs(activity, false);
                    return EdgeToEdge.passSafeAreasConsumeIme(insets, extraVisible);
                }
            });
        }
    }

    public EdgeToEdge.InsetsRect getLastInsets() {
        return lastInsets;
    }

    public void syncViewsWithLastInsets() {
        if (lastInsets == null || host == null) {
            return;
        }
        ExtraKeysBarView extraKeysBar = host.getExtraKeysBar();
        if (extraKeysBar != null) {
            boolean extraVisible = extraKeysBar.getVisibility() == View.VISIBLE;
            extraKeysBar.setBottomInset(extraVisible ? lastInsets.navBottom : 0);
        }
        applyImeBottomPadding(lastInsets.imeBottom, lastInsets.navBottom);
    }

    public void applyImeBottomPadding(int imeBottomPx, int navBottomPx) {
        LinearLayout contentColumn = host != null ? host.getContentColumn() : null;
        if (contentColumn == null) {
            return;
        }
        int pad = EdgeToEdge.computeImeBottomPadding(imeBottomPx, navBottomPx);
        if (pad != appliedImeBottomPadding) {
            appliedImeBottomPadding = pad;
            contentColumn.setPadding(0, 0, 0, pad);
        }
    }

    public void pushToJs(Activity activity, boolean force) {
        if (activity == null || host == null || !host.isReadyForJs() || lastInsets == null) {
            return;
        }
        WebView wv = host.getWebView();
        if (wv == null) {
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;
        if (density <= 0f) {
            density = 1f;
        }
        ExtraKeysBarView extraKeysBar = host.getExtraKeysBar();
        boolean extraVisible = extraKeysBar != null && extraKeysBar.getVisibility() == View.VISIBLE;
        int topDp = (int) Math.ceil(lastInsets.top / density);
        int bottomDp = extraVisible ? 0 : (int) Math.ceil(lastInsets.navBottom / density);
        int leftDp = (int) Math.ceil(lastInsets.left / density);
        int rightDp = (int) Math.ceil(lastInsets.right / density);
        String key = topDp + ":" + bottomDp + ":" + leftDp + ":" + rightDp + ":" + extraVisible;
        if (!force && key.equals(lastPushedSafeAreaKey)) {
            return;
        }
        lastPushedSafeAreaKey = key;
        String js = "(function(d){if(!d)return;var s=d.style;"
                + "s.setProperty('--agy-inset-top','" + topDp + "px');"
                + "s.setProperty('--agy-inset-bottom','" + bottomDp + "px');"
                + "s.setProperty('--agy-inset-left','" + leftDp + "px');"
                + "s.setProperty('--agy-inset-right','" + rightDp + "px');"
                + "d.classList.toggle('agy-extra-keys'," + (extraVisible ? "true" : "false") + ");"
                + "})(document.documentElement);";
        wv.evaluateJavascript(js, null);
    }

    public void onExtraKeysVisibilityChanged(Activity activity, boolean visible) {
        if (host == null) {
            return;
        }
        ExtraKeysBarView extraKeysBar = host.getExtraKeysBar();
        if (extraKeysBar != null) {
            extraKeysBar.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (!visible) {
                extraKeysBar.resetStickyModifiers();
                extraKeysBar.setBottomInset(0);
            } else if (lastInsets != null) {
                extraKeysBar.setBottomInset(lastInsets.navBottom);
            }
        }
        if (lastInsets != null) {
            applyImeBottomPadding(lastInsets.imeBottom, lastInsets.navBottom);
            pushToJs(activity, true);
        }
        LinearLayout contentColumn = host.getContentColumn();
        if (contentColumn != null) {
            contentColumn.requestApplyInsets();
        }
    }

    public void resetPushedKey() {
        lastPushedSafeAreaKey = null;
    }
}
