package com.agy.ui.extra;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.agy.theme.MaterialExpressivePalette;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure Android-SDK extra-keys bar for terminal and chat shortcuts.
 * Docked above the IME keyboard when visible; every child is non-focusable so
 * tapping keys never steals focus from the WebView or dismisses the keyboard.
 */
public final class ExtraKeysBarView extends LinearLayout {

    private static final String PREFS = "agy_prefs";
    private static final String KEY_EXTRA_KEYS_VISIBLE = "extra_keys_visible";

    public interface Listener {
        void onKeyPressed(String key, boolean ctrlActive);
        void onHideRequested();
    }

    private final View topDivider;
    private final LinearLayout rowContainer;
    private final LinearLayout keysContainer;
    private final LinearLayout ctrlShortcutsContainer;
    private final TextView ctrlButton;
    private final TextView hideButton;
    private final List<TextView> normalKeyButtons = new ArrayList<>();
    private final List<TextView> ctrlShortcutButtons = new ArrayList<>();

    private Listener listener;
    private boolean darkTheme = true;
    private boolean themeApplied = false;
    private boolean m3Active = false;
    private MaterialExpressivePalette.Scheme m3Scheme = null;
    private boolean ctrlActive = false;
    private int bottomInsetPx = 0;

    public ExtraKeysBarView(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setFocusable(false);
        setFocusableInTouchMode(false);

        int padH = dp(6);
        int padV = dp(4);

        topDivider = new View(context);
        topDivider.setFocusable(false);
        topDivider.setFocusableInTouchMode(false);
        addView(topDivider, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        rowContainer = new LinearLayout(context);
        rowContainer.setOrientation(HORIZONTAL);
        rowContainer.setGravity(Gravity.CENTER_VERTICAL);
        rowContainer.setPadding(padH, padV, padH, padV);
        rowContainer.setFocusable(false);
        rowContainer.setFocusableInTouchMode(false);
        addView(rowContainer, new LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        HorizontalScrollView scrollView = new HorizontalScrollView(context);
        scrollView.setHorizontalScrollBarEnabled(false);
        scrollView.setFillViewport(false);
        scrollView.setFocusable(false);
        scrollView.setFocusableInTouchMode(false);
        LayoutParams scrollParams = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f);
        rowContainer.addView(scrollView, scrollParams);

        keysContainer = new LinearLayout(context);
        keysContainer.setOrientation(HORIZONTAL);
        keysContainer.setGravity(Gravity.CENTER_VERTICAL);
        keysContainer.setFocusable(false);
        keysContainer.setFocusableInTouchMode(false);
        scrollView.addView(keysContainer, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addKeyButton("ESC", "ESC");
        addKeyButton("TAB", "TAB");

        ctrlButton = createKeyCap(context, "CTRL");
        ctrlButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                hapticTap(v);
                setCtrlActive(!ctrlActive);
            }
        });
        keysContainer.addView(ctrlButton, keyLayoutParams());

        // Contextual Ctrl+letter shortcuts revealed while sticky CTRL is toggled on.
        ctrlShortcutsContainer = new LinearLayout(context);
        ctrlShortcutsContainer.setOrientation(HORIZONTAL);
        ctrlShortcutsContainer.setGravity(Gravity.CENTER_VERTICAL);
        ctrlShortcutsContainer.setFocusable(false);
        ctrlShortcutsContainer.setFocusableInTouchMode(false);
        ctrlShortcutsContainer.setVisibility(GONE);
        addCtrlShortcut("^C", "c");
        addCtrlShortcut("^D", "d");
        addCtrlShortcut("^Z", "z");
        addCtrlShortcut("^L", "l");
        keysContainer.addView(ctrlShortcutsContainer, new LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addKeyButton("\u2191", "ArrowUp");
        addKeyButton("\u2193", "ArrowDown");
        addKeyButton("\u2190", "ArrowLeft");
        addKeyButton("\u2192", "ArrowRight");
        addKeyButton("/", "/");
        addKeyButton("@", "@");
        addKeyButton("|", "|");
        addKeyButton("~", "~");

        hideButton = createKeyCap(context, "\u2715");
        hideButton.setContentDescription("Hide extra keys");
        hideButton.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                hapticTap(v);
                setCtrlActive(false);
                if (listener != null) {
                    listener.onHideRequested();
                }
            }
        });
        LayoutParams hideParams = new LayoutParams(dp(34), dp(32));
        hideParams.leftMargin = dp(6);
        rowContainer.addView(hideButton, hideParams);

        applyTheme(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Extends the bar background behind bottom navigation/gesture bars when IME is closed. */
    public void setBottomInset(int bottomPx) {
        int clamped = Math.max(0, bottomPx);
        if (clamped == bottomInsetPx) {
            return;
        }
        bottomInsetPx = clamped;
        setPadding(0, 0, 0, clamped);
    }

    public void applyTheme(boolean dark) {
        applyTheme(dark, null);
    }

    public void applyTheme(boolean dark, MaterialExpressivePalette.Scheme m3) {
        boolean nextM3 = m3 != null;
        if (themeApplied && this.darkTheme == dark && this.m3Active == nextM3
                && (!nextM3 || (this.m3Scheme != null
                        && this.m3Scheme.primary == m3.primary
                        && this.m3Scheme.surfaceContainer == m3.surfaceContainer
                        && this.m3Scheme.isDark == m3.isDark))) {
            return;
        }
        themeApplied = true;
        this.darkTheme = dark;
        this.m3Active = nextM3;
        this.m3Scheme = m3;
        int radiusDp = nextM3 ? 12 : 6;
        int barBg = nextM3 ? m3.surfaceContainerLow : (dark ? 0xFF161616 : 0xFFF3F4F6);
        int dividerColor = nextM3
                ? MaterialExpressivePalette.blend(barBg, m3.outlineVariant, 0.45f)
                : (dark ? 0xFF2B2B2B : 0xFFD4D4D8);
        int keyBg = nextM3
                ? (dark ? m3.surfaceContainerHigh : m3.surfaceContainerLowest)
                : (dark ? 0xFF262626 : 0xFFFFFFFF);
        int keyPressed = nextM3
                ? MaterialExpressivePalette.blend(keyBg, m3.onSurface, 0.10f)
                : (dark ? 0xFF3A3A3A : 0xFFE4E4E7);
        int keyBorder = nextM3 ? 0 : (dark ? 0xFF383838 : 0xFFD4D4D8);
        int keyText = nextM3 ? m3.onSurface : (dark ? 0xFFF2F2F2 : 0xFF18181B);
        int hideBg = nextM3 ? m3.surfaceContainer : (dark ? 0xFF222222 : 0xFFE4E4E7);
        int hideText = nextM3 ? m3.onSurfaceVariant : (dark ? 0xFFA1A1AA : 0xFF52525B);

        setBackgroundColor(barBg);
        topDivider.setBackgroundColor(dividerColor);

        for (TextView btn : normalKeyButtons) {
            btn.setBackground(makeKeyBackground(keyBg, keyPressed, keyBorder, radiusDp));
            btn.setTextColor(keyText);
        }
        int shortcutBg = nextM3 ? m3.primaryContainer : (dark ? 0xFF1E3A5F : 0xFFDBEAFE);
        int shortcutPressed = nextM3
                ? MaterialExpressivePalette.blend(m3.primaryContainer, m3.onPrimaryContainer, 0.12f)
                : (dark ? 0xFF2563EB : 0xFFBFDBFE);
        int shortcutBorder = nextM3 ? 0 : (dark ? 0xFF3B82F6 : 0xFF93C5FD);
        int shortcutText = nextM3 ? m3.onPrimaryContainer : (dark ? 0xFFEFF6FF : 0xFF1D4ED8);
        for (TextView btn : ctrlShortcutButtons) {
            btn.setBackground(makeKeyBackground(shortcutBg, shortcutPressed, shortcutBorder, radiusDp));
            btn.setTextColor(shortcutText);
        }
        hideButton.setBackground(makeKeyBackground(hideBg, keyPressed, keyBorder, radiusDp));
        hideButton.setTextColor(hideText);

        updateCtrlButtonStyle();
    }

    public void resetStickyModifiers() {
        setCtrlActive(false);
    }

    private void setCtrlActive(boolean active) {
        this.ctrlActive = active;
        ctrlShortcutsContainer.setVisibility(active ? VISIBLE : GONE);
        updateCtrlButtonStyle();
    }

    private void updateCtrlButtonStyle() {
        int radiusDp = m3Active ? 12 : 6;
        if (ctrlActive) {
            if (m3Active && m3Scheme != null) {
                int pressed = MaterialExpressivePalette.blend(m3Scheme.primary, m3Scheme.onPrimary, 0.14f);
                ctrlButton.setBackground(makeKeyBackground(m3Scheme.primary, pressed, 0, radiusDp));
                ctrlButton.setTextColor(m3Scheme.onPrimary);
            } else {
                ctrlButton.setBackground(makeKeyBackground(0xFF2563EB, 0xFF1D4ED8, 0xFF60A5FA, radiusDp));
                ctrlButton.setTextColor(Color.WHITE);
            }
        } else {
            int keyBg = (m3Active && m3Scheme != null)
                    ? (darkTheme ? m3Scheme.surfaceContainerHigh : m3Scheme.surfaceContainerLowest)
                    : (darkTheme ? 0xFF262626 : 0xFFFFFFFF);
            int keyPressed = (m3Active && m3Scheme != null)
                    ? MaterialExpressivePalette.blend(keyBg, m3Scheme.onSurface, 0.10f)
                    : (darkTheme ? 0xFF3A3A3A : 0xFFE4E4E7);
            int keyBorder = (m3Active && m3Scheme != null) ? 0 : (darkTheme ? 0xFF383838 : 0xFFD4D4D8);
            int keyText = (m3Active && m3Scheme != null) ? m3Scheme.onSurface : (darkTheme ? 0xFFF2F2F2 : 0xFF18181B);
            ctrlButton.setBackground(makeKeyBackground(keyBg, keyPressed, keyBorder, radiusDp));
            ctrlButton.setTextColor(keyText);
        }
    }

    private void addKeyButton(String label, final String keyValue) {
        TextView btn = createKeyCap(getContext(), label);
        btn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                hapticTap(v);
                boolean withCtrl = ctrlActive;
                if (withCtrl) {
                    setCtrlActive(false);
                }
                if (listener != null) {
                    listener.onKeyPressed(keyValue, withCtrl);
                }
            }
        });
        normalKeyButtons.add(btn);
        keysContainer.addView(btn, keyLayoutParams());
    }

    private void addCtrlShortcut(String label, final String keyValue) {
        TextView btn = createKeyCap(getContext(), label);
        btn.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                hapticTap(v);
                setCtrlActive(false);
                if (listener != null) {
                    listener.onKeyPressed(keyValue, true);
                }
            }
        });
        ctrlShortcutButtons.add(btn);
        ctrlShortcutsContainer.addView(btn, keyLayoutParams());
    }

    private TextView createKeyCap(Context context, String label) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setMinWidth(dp(36));
        tv.setPadding(dp(8), 0, dp(8), 0);
        tv.setClickable(true);
        tv.setFocusable(false);
        tv.setFocusableInTouchMode(false);
        return tv;
    }

    private LayoutParams keyLayoutParams() {
        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        lp.rightMargin = dp(4);
        return lp;
    }

    private StateListDrawable makeKeyBackground(int normalColor, int pressedColor, int strokeColor, int radiusDp) {
        float radius = dp(radiusDp);
        int stroke = strokeColor != 0 ? dp(1) : 0;

        GradientDrawable normal = new GradientDrawable();
        normal.setShape(GradientDrawable.RECTANGLE);
        normal.setCornerRadius(radius);
        normal.setColor(normalColor);
        if (stroke > 0) {
            normal.setStroke(stroke, strokeColor);
        }

        GradientDrawable pressed = new GradientDrawable();
        pressed.setShape(GradientDrawable.RECTANGLE);
        pressed.setCornerRadius(radius);
        pressed.setColor(pressedColor);
        if (stroke > 0) {
            pressed.setStroke(stroke, strokeColor);
        }

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, normal);
        return states;
    }

    private void hapticTap(View v) {
        try {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } catch (Throwable ignored) {
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    public static boolean isVisiblePref(Context context) {
        if (context == null) {
            return false;
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_EXTRA_KEYS_VISIBLE, false);
    }

    public static void setVisiblePref(Context context, boolean visible) {
        if (context == null) {
            return;
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_EXTRA_KEYS_VISIBLE, visible)
                .apply();
    }
}
