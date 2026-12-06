package com.agy.ui.webview;

import android.content.Context;

/** Persists the user's WebView text zoom percentage preference. */
public final class TextZoomPrefs {

    public static final int MIN_ZOOM = 50;
    public static final int MAX_ZOOM = 200;
    public static final int DEFAULT_ZOOM = 100;

    private static final String PREFS = "agy_prefs";
    private static final String KEY_TEXT_ZOOM = "text_zoom";

    private TextZoomPrefs() {
    }

    public static int clamp(int zoom) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
    }

    public static int getTextZoom(Context context) {
        int raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_TEXT_ZOOM, DEFAULT_ZOOM);
        return clamp(raw);
    }

    public static void setTextZoom(Context context, int zoom) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_TEXT_ZOOM, clamp(zoom)).apply();
    }
}
