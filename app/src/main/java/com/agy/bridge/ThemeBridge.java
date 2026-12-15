package com.agy.bridge;

import com.agy.theme.ThemeManager;

/** Theme get/set exposed to the Web UI. */
public final class ThemeBridge {

    private final ThemeManager theme;

    public ThemeBridge(ThemeManager theme) {
        this.theme = theme;
    }

    /**
     * Persist and apply the theme chosen in the Web UI, and switch the launcher
     * icon to match. Returns true when the mode was recognized.
     */
    public boolean setTheme(String mode) {
        return theme != null && theme.setTheme(mode);
    }

    public boolean setThemeByUser(String mode) {
        return theme != null && theme.setThemeByUser(mode);
    }

    public void onVisualThemeChanged(String visual) {
        if (theme != null) {
            theme.onVisualThemeChanged(visual);
        }
    }

    /** Effective persisted theme as "light"/"dark" (system mode resolved). */
    public String getTheme() {
        return theme != null ? theme.getTheme() : "dark";
    }

    public boolean isOledBlack() {
        return theme != null && theme.isOledBlack();
    }

    public boolean setOledBlack(boolean enabled) {
        if (theme != null) {
            theme.setOledBlack(enabled);
            return theme.isOledBlack();
        }
        return enabled;
    }

    public boolean isM3Expressive() {
        return theme != null && theme.isM3Expressive();
    }

    public boolean setM3Expressive(boolean enabled) {
        if (theme != null) {
            theme.setM3Expressive(enabled);
            return theme.isM3Expressive();
        }
        return enabled;
    }

    public boolean isM3DynamicColor() {
        return theme == null || theme.isM3DynamicColor();
    }

    public boolean setM3DynamicColor(boolean enabled) {
        if (theme != null) {
            theme.setM3DynamicColor(enabled);
            return theme.isM3DynamicColor();
        }
        return enabled;
    }

    public String getM3PaletteJson() {
        return theme != null ? theme.getM3PaletteJson() : "{}";
    }
}
