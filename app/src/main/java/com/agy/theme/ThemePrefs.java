package com.agy.theme;

import android.content.Context;

/** Persists the user's theme mode. */
public final class ThemePrefs {

    private static final String PREFS = "agy_prefs";
    private static final String KEY_MODE = "theme_mode_v3";
    private static final String KEY_OLED_BLACK = "oled_black_v1";
    private static final String KEY_M3_EXPRESSIVE = "m3_expressive_v1";
    private static final String KEY_M3_DYNAMIC_COLOR = "m3_dynamic_color_v1";

    private ThemePrefs() {
    }

    public static int load(Context appContext) {
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_MODE, ThemeColors.MODE_SYSTEM);
    }

    public static void save(Context appContext, int mode) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_MODE, mode).apply();
    }

    public static boolean loadOledBlack(Context appContext) {
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_OLED_BLACK, false);
    }

    public static void saveOledBlack(Context appContext, boolean enabled) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_OLED_BLACK, enabled).apply();
    }

    public static boolean loadM3Expressive(Context appContext) {
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_M3_EXPRESSIVE, false);
    }

    public static void saveM3Expressive(Context appContext, boolean enabled) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_M3_EXPRESSIVE, enabled).apply();
    }

    public static boolean loadM3DynamicColor(Context appContext) {
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_M3_DYNAMIC_COLOR, true);
    }

    public static void saveM3DynamicColor(Context appContext, boolean enabled) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_M3_DYNAMIC_COLOR, enabled).apply();
    }
}
