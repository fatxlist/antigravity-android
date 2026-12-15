package com.agy.theme;

import android.content.Context;
import android.os.Build;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Material 3 Expressive color schemes (WCAG-verified Indigo/Violet fallback
 * and Android 12+ Material You dynamic wallpaper tonal mapping).
 */
public final class MaterialExpressivePalette {

    public static final class Scheme {
        public final boolean isDark;
        public final boolean isDynamic;
        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;
        public final int secondary;
        public final int onSecondary;
        public final int secondaryContainer;
        public final int onSecondaryContainer;
        public final int tertiary;
        public final int onTertiary;
        public final int tertiaryContainer;
        public final int onTertiaryContainer;
        public final int surface;
        public final int surfaceDim;
        public final int surfaceBright;
        public final int surfaceContainerLowest;
        public final int surfaceContainerLow;
        public final int surfaceContainer;
        public final int surfaceContainerHigh;
        public final int surfaceContainerHighest;
        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;
        public final int error;
        public final int onError;
        public final int errorContainer;
        public final int onErrorContainer;
        public final int inverseSurface;
        public final int inverseOnSurface;
        public final int inversePrimary;
        public final int success;
        public final int warning;

        public Scheme(
                boolean isDark, boolean isDynamic,
                int primary, int onPrimary, int primaryContainer, int onPrimaryContainer,
                int secondary, int onSecondary, int secondaryContainer, int onSecondaryContainer,
                int tertiary, int onTertiary, int tertiaryContainer, int onTertiaryContainer,
                int surface, int surfaceDim, int surfaceBright,
                int surfaceContainerLowest, int surfaceContainerLow, int surfaceContainer,
                int surfaceContainerHigh, int surfaceContainerHighest,
                int onSurface, int onSurfaceVariant, int outline, int outlineVariant,
                int error, int onError, int errorContainer, int onErrorContainer,
                int inverseSurface, int inverseOnSurface, int inversePrimary,
                int success, int warning) {
            this.isDark = isDark;
            this.isDynamic = isDynamic;
            this.primary = primary;
            this.onPrimary = onPrimary;
            this.primaryContainer = primaryContainer;
            this.onPrimaryContainer = onPrimaryContainer;
            this.secondary = secondary;
            this.onSecondary = onSecondary;
            this.secondaryContainer = secondaryContainer;
            this.onSecondaryContainer = onSecondaryContainer;
            this.tertiary = tertiary;
            this.onTertiary = onTertiary;
            this.tertiaryContainer = tertiaryContainer;
            this.onTertiaryContainer = onTertiaryContainer;
            this.surface = surface;
            this.surfaceDim = surfaceDim;
            this.surfaceBright = surfaceBright;
            this.surfaceContainerLowest = surfaceContainerLowest;
            this.surfaceContainerLow = surfaceContainerLow;
            this.surfaceContainer = surfaceContainer;
            this.surfaceContainerHigh = surfaceContainerHigh;
            this.surfaceContainerHighest = surfaceContainerHighest;
            this.onSurface = onSurface;
            this.onSurfaceVariant = onSurfaceVariant;
            this.outline = outline;
            this.outlineVariant = outlineVariant;
            this.error = error;
            this.onError = onError;
            this.errorContainer = errorContainer;
            this.onErrorContainer = onErrorContainer;
            this.inverseSurface = inverseSurface;
            this.inverseOnSurface = inverseOnSurface;
            this.inversePrimary = inversePrimary;
            this.success = success;
            this.warning = warning;
        }
    }

    public static final Scheme DEFAULT_LIGHT = new Scheme(
            false, false,
            0xFF5D53B4, 0xFFFFFFFF, 0xFFE5DEFF, 0xFF190A66,
            0xFF5F5C71, 0xFFFFFFFF, 0xFFE5E0F9, 0xFF1C192B,
            0xFF7C5267, 0xFFFFFFFF, 0xFFFFD8E9, 0xFF301122,
            0xFFFAF8FF, 0xFFDAD7E2, 0xFFFAF8FF,
            0xFFFFFFFF, 0xFFF4F2FA, 0xFFEEEBF4, 0xFFE8E5EE, 0xFFE2DFE9,
            0xFF1C1B20, 0xFF49454F, 0xFF7A757F, 0xFFCAC4D0,
            0xFFBA1A1A, 0xFFFFFFFF, 0xFFFFDAD6, 0xFF410002,
            0xFF313036, 0xFFF3EFFA, 0xFFC9BFFF,
            0xFF2E6C3E, 0xFF8A5300);

    public static final Scheme DEFAULT_DARK = new Scheme(
            true, false,
            0xFFC9BFFF, 0xFF2E2283, 0xFF453A9B, 0xFFE5DEFF,
            0xFFC9C4DC, 0xFF312E41, 0xFF474459, 0xFFE5E0F9,
            0xFFECB8CF, 0xFF482538, 0xFF613B4F, 0xFFFFD8E9,
            0xFF141218, 0xFF141218, 0xFF3B383E,
            0xFF0F0D13, 0xFF1D1B20, 0xFF211F26, 0xFF2B2930, 0xFF36343B,
            0xFFE6E0E9, 0xFFCAC4D0, 0xFF938F99, 0xFF49454F,
            0xFFFFB4AB, 0xFF690005, 0xFF93000A, 0xFFFFDAD6,
            0xFFE6E0E9, 0xFF313036, 0xFF5D53B4,
            0xFF8BD69B, 0xFFF5BC6F);

    private MaterialExpressivePalette() {
    }

    /** Linearly blends two ARGB colors, returning an opaque color (ratio clamped to [0, 1]). */
    public static int blend(int colorA, int colorB, float ratio) {
        float t = ratio < 0f ? 0f : (ratio > 1f ? 1f : ratio);
        float inv = 1f - t;
        int r = Math.round(((colorA >> 16) & 0xFF) * inv + ((colorB >> 16) & 0xFF) * t);
        int g = Math.round(((colorA >> 8) & 0xFF) * inv + ((colorB >> 8) & 0xFF) * t);
        int b = Math.round((colorA & 0xFF) * inv + (colorB & 0xFF) * t);
        return 0xFF000000
                | (Math.max(0, Math.min(255, r)) << 16)
                | (Math.max(0, Math.min(255, g)) << 8)
                | Math.max(0, Math.min(255, b));
    }

    /** Formats an ARGB integer as lowercase {@code #rrggbb}. */
    public static String toHex(int argb) {
        return String.format("#%06x", argb & 0xFFFFFF);
    }

    public static Scheme resolve(Context context, boolean dark, boolean useDynamic) {
        if (useDynamic && context != null && Build.VERSION.SDK_INT >= 31) {
            try {
                return resolveDynamic(context, dark);
            } catch (Throwable ignored) {
                // Fall back to curated M3 Expressive scheme on devices without Monet resources
            }
        }
        return dark ? DEFAULT_DARK : DEFAULT_LIGHT;
    }

    @SuppressWarnings("deprecation")
    private static int sysColor(Context context, int resId) {
        return 0xFF000000 | context.getResources().getColor(resId, context.getTheme());
    }

    private static int sysRoleId(Context context, String role, String suffix) {
        return context.getResources().getIdentifier("system_" + role + "_" + suffix, "color", "android");
    }

    private static int sysRoleOrFallback(Context context, String role, String suffix, int fallback) {
        int id = sysRoleId(context, role, suffix);
        return id != 0 ? sysColor(context, id) : fallback;
    }

    private static Scheme resolveDynamicApi34(Context context, boolean dark) {
        String suffix = dark ? "dark" : "light";
        String opp = dark ? "light" : "dark";
        String[] reqRoles = {
            "primary", "on_primary", "primary_container", "on_primary_container",
            "secondary", "on_secondary", "secondary_container", "on_secondary_container",
            "tertiary", "on_tertiary", "tertiary_container", "on_tertiary_container",
            "surface", "surface_dim", "surface_bright",
            "surface_container_lowest", "surface_container_low", "surface_container",
            "surface_container_high", "surface_container_highest",
            "on_surface", "on_surface_variant", "outline", "outline_variant"
        };
        int[] c = new int[reqRoles.length];
        for (int i = 0; i < reqRoles.length; i++) {
            int id = sysRoleId(context, reqRoles[i], suffix);
            if (id == 0) {
                return null;
            }
            c[i] = sysColor(context, id);
        }
        Scheme def = dark ? DEFAULT_DARK : DEFAULT_LIGHT;
        int error = sysRoleOrFallback(context, "error", suffix, def.error);
        int onError = sysRoleOrFallback(context, "on_error", suffix, def.onError);
        int errorContainer = sysRoleOrFallback(context, "error_container", suffix, def.errorContainer);
        int onErrorContainer = sysRoleOrFallback(context, "on_error_container", suffix, def.onErrorContainer);

        int invSurfaceFallback = sysColor(context, dark
                ? android.R.color.system_neutral1_100 : android.R.color.system_neutral1_800);
        int invOnSurfaceFallback = sysColor(context, dark
                ? android.R.color.system_neutral1_800 : android.R.color.system_neutral1_50);
        int invPrimaryFallback = sysColor(context, dark
                ? android.R.color.system_accent1_600 : android.R.color.system_accent1_200);

        int inverseSurface = sysRoleOrFallback(context, "surface", opp, invSurfaceFallback);
        int inverseOnSurface = sysRoleOrFallback(context, "on_surface", opp, invOnSurfaceFallback);
        int inversePrimary = sysRoleOrFallback(context, "primary", opp, invPrimaryFallback);

        return new Scheme(
                dark, true,
                c[0], c[1], c[2], c[3],
                c[4], c[5], c[6], c[7],
                c[8], c[9], c[10], c[11],
                c[12], c[13], c[14],
                c[15], c[16], c[17], c[18], c[19],
                c[20], c[21], c[22], c[23],
                error, onError, errorContainer, onErrorContainer,
                inverseSurface, inverseOnSurface, inversePrimary,
                def.success, def.warning);
    }

    private static Scheme resolveDynamic(Context context, boolean dark) {
        if (Build.VERSION.SDK_INT >= 34) {
            Scheme api34 = resolveDynamicApi34(context, dark);
            if (api34 != null) {
                return api34;
            }
        }
        int a1_100 = sysColor(context, android.R.color.system_accent1_100);
        int a1_200 = sysColor(context, android.R.color.system_accent1_200);
        int a1_600 = sysColor(context, android.R.color.system_accent1_600);
        int a1_700 = sysColor(context, android.R.color.system_accent1_700);
        int a1_800 = sysColor(context, android.R.color.system_accent1_800);
        int a1_900 = sysColor(context, android.R.color.system_accent1_900);

        int a2_100 = sysColor(context, android.R.color.system_accent2_100);
        int a2_200 = sysColor(context, android.R.color.system_accent2_200);
        int a2_600 = sysColor(context, android.R.color.system_accent2_600);
        int a2_700 = sysColor(context, android.R.color.system_accent2_700);
        int a2_800 = sysColor(context, android.R.color.system_accent2_800);
        int a2_900 = sysColor(context, android.R.color.system_accent2_900);

        int a3_100 = sysColor(context, android.R.color.system_accent3_100);
        int a3_200 = sysColor(context, android.R.color.system_accent3_200);
        int a3_600 = sysColor(context, android.R.color.system_accent3_600);
        int a3_700 = sysColor(context, android.R.color.system_accent3_700);
        int a3_800 = sysColor(context, android.R.color.system_accent3_800);
        int a3_900 = sysColor(context, android.R.color.system_accent3_900);

        int n1_0 = sysColor(context, android.R.color.system_neutral1_0);
        int n1_10 = sysColor(context, android.R.color.system_neutral1_10);
        int n1_50 = sysColor(context, android.R.color.system_neutral1_50);
        int n1_100 = sysColor(context, android.R.color.system_neutral1_100);
        int n1_200 = sysColor(context, android.R.color.system_neutral1_200);
        int n1_700 = sysColor(context, android.R.color.system_neutral1_700);
        int n1_800 = sysColor(context, android.R.color.system_neutral1_800);
        int n1_900 = sysColor(context, android.R.color.system_neutral1_900);
        int n1_1000 = sysColor(context, android.R.color.system_neutral1_1000);

        int n2_200 = sysColor(context, android.R.color.system_neutral2_200);
        int n2_400 = sysColor(context, android.R.color.system_neutral2_400);
        int n2_500 = sysColor(context, android.R.color.system_neutral2_500);
        int n2_700 = sysColor(context, android.R.color.system_neutral2_700);

        if (!dark) {
            int surface = blend(n1_10, n1_50, 0.25f);
            int surfaceDim = blend(n1_100, n1_200, 0.30f);
            int surfaceBright = surface;
            int surfaceContainerLowest = n1_0;
            int surfaceContainerLow = blend(n1_10, n1_50, 0.75f);
            int surfaceContainer = blend(n1_50, n1_100, 0.20f);
            int surfaceContainerHigh = blend(n1_50, n1_100, 0.60f);
            int surfaceContainerHighest = n1_100;
            return new Scheme(
                    false, true,
                    a1_600, n1_0, a1_100, a1_900,
                    a2_600, n1_0, a2_100, a2_900,
                    a3_600, n1_0, a3_100, a3_900,
                    surface, surfaceDim, surfaceBright,
                    surfaceContainerLowest, surfaceContainerLow, surfaceContainer,
                    surfaceContainerHigh, surfaceContainerHighest,
                    n1_900, n2_700, n2_500, n2_200,
                    DEFAULT_LIGHT.error, DEFAULT_LIGHT.onError,
                    DEFAULT_LIGHT.errorContainer, DEFAULT_LIGHT.onErrorContainer,
                    n1_800, n1_50, a1_200,
                    DEFAULT_LIGHT.success, DEFAULT_LIGHT.warning);
        }

        int surface = blend(n1_900, n1_1000, 0.40f);
        int surfaceDim = surface;
        int surfaceBright = blend(n1_800, n1_700, 0.40f);
        int surfaceContainerLowest = blend(n1_900, n1_1000, 0.60f);
        int surfaceContainerLow = n1_900;
        int surfaceContainer = blend(n1_900, n1_800, 0.20f);
        int surfaceContainerHigh = blend(n1_900, n1_800, 0.70f);
        int surfaceContainerHighest = blend(n1_800, n1_700, 0.20f);
        return new Scheme(
                true, true,
                a1_200, a1_800, a1_700, a1_100,
                a2_200, a2_800, a2_700, a2_100,
                a3_200, a3_800, a3_700, a3_100,
                surface, surfaceDim, surfaceBright,
                surfaceContainerLowest, surfaceContainerLow, surfaceContainer,
                surfaceContainerHigh, surfaceContainerHighest,
                n1_100, n2_200, n2_400, n2_700,
                DEFAULT_DARK.error, DEFAULT_DARK.onError,
                DEFAULT_DARK.errorContainer, DEFAULT_DARK.onErrorContainer,
                n1_100, n1_800, a1_600,
                DEFAULT_DARK.success, DEFAULT_DARK.warning);
    }

    public static JSONObject schemeToCssVars(Scheme s) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("--md-sys-color-primary", toHex(s.primary));
        obj.put("--md-sys-color-on-primary", toHex(s.onPrimary));
        obj.put("--md-sys-color-primary-container", toHex(s.primaryContainer));
        obj.put("--md-sys-color-on-primary-container", toHex(s.onPrimaryContainer));
        obj.put("--md-sys-color-secondary", toHex(s.secondary));
        obj.put("--md-sys-color-on-secondary", toHex(s.onSecondary));
        obj.put("--md-sys-color-secondary-container", toHex(s.secondaryContainer));
        obj.put("--md-sys-color-on-secondary-container", toHex(s.onSecondaryContainer));
        obj.put("--md-sys-color-tertiary", toHex(s.tertiary));
        obj.put("--md-sys-color-on-tertiary", toHex(s.onTertiary));
        obj.put("--md-sys-color-tertiary-container", toHex(s.tertiaryContainer));
        obj.put("--md-sys-color-on-tertiary-container", toHex(s.onTertiaryContainer));
        obj.put("--md-sys-color-surface", toHex(s.surface));
        obj.put("--md-sys-color-surface-dim", toHex(s.surfaceDim));
        obj.put("--md-sys-color-surface-bright", toHex(s.surfaceBright));
        obj.put("--md-sys-color-surface-container-lowest", toHex(s.surfaceContainerLowest));
        obj.put("--md-sys-color-surface-container-low", toHex(s.surfaceContainerLow));
        obj.put("--md-sys-color-surface-container", toHex(s.surfaceContainer));
        obj.put("--md-sys-color-surface-container-high", toHex(s.surfaceContainerHigh));
        obj.put("--md-sys-color-surface-container-highest", toHex(s.surfaceContainerHighest));
        obj.put("--md-sys-color-on-surface", toHex(s.onSurface));
        obj.put("--md-sys-color-on-surface-variant", toHex(s.onSurfaceVariant));
        obj.put("--md-sys-color-outline", toHex(s.outline));
        obj.put("--md-sys-color-outline-variant", toHex(s.outlineVariant));
        obj.put("--md-sys-color-error", toHex(s.error));
        obj.put("--md-sys-color-on-error", toHex(s.onError));
        obj.put("--md-sys-color-error-container", toHex(s.errorContainer));
        obj.put("--md-sys-color-on-error-container", toHex(s.onErrorContainer));
        obj.put("--md-sys-color-inverse-surface", toHex(s.inverseSurface));
        obj.put("--md-sys-color-inverse-on-surface", toHex(s.inverseOnSurface));
        obj.put("--md-sys-color-inverse-primary", toHex(s.inversePrimary));
        obj.put("--md-sys-color-success", toHex(s.success));
        obj.put("--md-sys-color-warning", toHex(s.warning));
        return obj;
    }

    public static JSONObject toDualJson(Context context, boolean useDynamic) throws JSONException {
        Scheme light = resolve(context, false, useDynamic);
        Scheme dark = resolve(context, true, useDynamic);
        JSONObject root = new JSONObject();
        root.put("dynamic", light.isDynamic || dark.isDynamic);
        root.put("light", schemeToCssVars(light));
        root.put("dark", schemeToCssVars(dark));
        return root;
    }

    public static String toDualJsonString(Context context, boolean useDynamic) {
        try {
            return toDualJson(context, useDynamic).toString();
        } catch (Throwable ignored) {
            return "{}";
        }
    }
}
