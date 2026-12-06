package com.agy.theme;

import android.app.Activity;
import android.content.Context;

import com.agy.util.MainThreadPost;

/** Owns the persisted theme mode and resolved current context. */
public final class ThemeController {

    /** Notified on the main thread whenever the effective dark/light theme changes. */
    public interface ThemeChangeListener {
        void onThemeApplied(boolean dark);
    }

    private final Context appContext;
    private Context currentContext;
    private int mode;
    private boolean oledBlack;
    private ThemeChangeListener themeChangeListener;

    public ThemeController(Context context) {
        this.appContext = context.getApplicationContext();
        this.currentContext = context;
        this.mode = ThemePrefs.load(this.appContext);
        this.oledBlack = ThemePrefs.loadOledBlack(this.appContext);
    }

    public void setThemeChangeListener(ThemeChangeListener listener) {
        this.themeChangeListener = listener;
    }

    public void updateContext(Context context) {
        if (context != null) {
            this.currentContext = context;
        }
    }

    public int mode() {
        return mode;
    }

    public boolean isOledBlack() {
        return oledBlack;
    }

    public void setOledBlack(boolean enabled) {
        this.oledBlack = enabled;
        ThemePrefs.saveOledBlack(appContext, enabled);
        applyThemeOnMainThread(isDark());
    }

    public int getDarkBackgroundColor() {
        return oledBlack ? ThemeColors.COLOR_OLED_BLACK : ThemeColors.COLOR_DARK;
    }

    public void setMode(int newMode) {
        if (newMode < ThemeColors.MODE_SYSTEM || newMode > ThemeColors.MODE_LIGHT) {
            return;
        }
        this.mode = newMode;
        ThemePrefs.save(appContext, newMode);
    }

    /**
     * Persist and apply an explicit "light"/"dark" choice (from the Web UI).
     * Returns false for any other value. Also keeps the launcher in sync.
     */
    public boolean setTheme(String theme) {
        if (ThemeColors.THEME_LIGHT.equalsIgnoreCase(theme)) {
            setMode(ThemeColors.MODE_LIGHT);
        } else if (ThemeColors.THEME_DARK.equalsIgnoreCase(theme)) {
            setMode(ThemeColors.MODE_DARK);
        } else if ("system".equalsIgnoreCase(theme) || "default".equalsIgnoreCase(theme)) {
            setMode(ThemeColors.MODE_SYSTEM);
        } else {
            return false;
        }
        // The bridge calls this on a WebView thread; window/bars must change on
        // the main thread. Apply right away so status/nav bars and the window
        // background track the Web UI without waiting for a resume.
        LauncherIconSwitcher.scheduleSwitch(isDark());
        applyThemeOnMainThread(isDark());
        return true;
    }

    /**
     * User explicitly selected a theme mode in Settings.
     * Updates theme and schedules the launcher icon update without abruptly closing the app.
     */
    public boolean setThemeByUser(String theme) {
        boolean changed = setTheme(theme);
        LauncherIconSwitcher.scheduleSwitch(isDark());
        return changed;
    }

    /** Called when the Web UI paints a visual theme, without altering user mode preference. */
    public void onVisualThemeChanged(final String visual) {
        final boolean dark = "dark".equalsIgnoreCase(visual);
        LauncherIconSwitcher.scheduleSwitch(dark);
        applyThemeOnMainThread(dark);
    }

    private void applyThemeOnMainThread(final boolean dark) {
        final Activity activity = currentContext instanceof Activity
                ? (Activity) currentContext : null;
        final ThemeChangeListener listener = themeChangeListener;
        if (activity == null && listener == null) {
            return;
        }
        MainThreadPost.post(new Runnable() {
            @Override
            public void run() {
                if (activity != null) {
                    ActivityPainter.applySurfaceColor(activity,
                            dark ? getDarkBackgroundColor() : ThemeColors.COLOR_LIGHT);
                }
                if (listener != null) {
                    listener.onThemeApplied(dark);
                }
            }
        });
    }

    /** Effective theme as a "light"/"dark" string (system mode is resolved). */
    public String getTheme() {
        return isDark() ? ThemeColors.THEME_DARK : ThemeColors.THEME_LIGHT;
    }

    public boolean isDark() {
        return isDark(currentContext != null ? currentContext : appContext);
    }

    public boolean isDark(Context context) {
        Context ctx = context != null ? context
                : (currentContext != null ? currentContext : appContext);
        return ThemeResolver.isDark(mode, ctx);
    }

    public int getBackgroundColor() {
        return isDark() ? getDarkBackgroundColor() : ThemeColors.COLOR_LIGHT;
    }

    public String getBackgroundHex() {
        if (!isDark()) {
            return ThemeColors.BG_LIGHT_HEX;
        }
        return oledBlack ? ThemeColors.BG_OLED_BLACK_HEX : ThemeColors.BG_DARK_HEX;
    }

    public String getForegroundHex() {
        return isDark() ? ThemeColors.FG_DARK_HEX : ThemeColors.FG_LIGHT_HEX;
    }

    public boolean isLauncherDark() {
        return isDark();
    }

    public void applyLauncherIcon() {
        LauncherIconSwitcher.apply(currentContext != null ? currentContext : appContext, isLauncherDark());
    }
}
