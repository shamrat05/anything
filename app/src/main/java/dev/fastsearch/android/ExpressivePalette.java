package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Build;

import androidx.core.graphics.ColorUtils;

/** Tonal color roles for the optional expressive styles. The classic graphite look never reads these. */
final class ExpressivePalette {
    static final String PREFERENCE = "themeStyle";
    static final int CLASSIC = 0, EXPRESSIVE = 1, WALLPAPER = 2;
    /** Set whenever a theme is resolved. All windows share one preference, so one flag is enough. */
    private static volatile boolean soft;

    final int surface, sheet, card, container, ink, muted, line, accent, onAccent, glyph;

    private ExpressivePalette(int surface, int sheet, int card, int container, int ink, int muted,
            int line, int accent, int onAccent, int glyph) {
        this.surface = surface; this.sheet = sheet; this.card = card; this.container = container;
        this.ink = ink; this.muted = muted; this.line = line;
        this.accent = accent; this.onAccent = onAccent; this.glyph = glyph;
    }

    static int style(SharedPreferences preferences) {
        int value = preferences.getInt(PREFERENCE, EXPRESSIVE);
        return value == EXPRESSIVE || value == WALLPAPER ? value : CLASSIC;
    }

    /** Null keeps the classic look. */
    static ExpressivePalette resolve(Context context, int style, boolean dark) {
        soft = style != CLASSIC;
        if (style == CLASSIC) return null;
        if (style == WALLPAPER && Build.VERSION.SDK_INT >= 31) {
            try { return wallpaper(context, dark); }
            catch (Resources.NotFoundException noTonalPalette) { /* Use the built-in tones below. */ }
        }
        return dark
                ? new ExpressivePalette(0xFF0E1012, 0xFF16191C, 0xFF1C2024, 0xFF282D32, 0xFFF3F5F7, 0xFFA3ABB3,
                        0xFF2C3237, 0xFF6D93FF, 0xFF061230, 0xFFE1E5E9)
                : new ExpressivePalette(0xFFFFFFFF, 0xFFFAFBFC, 0xFFF1F3F5, 0xFFE4E8EC, 0xFF0F1316, 0xFF58616A,
                        0xFFDDE2E6, 0xFF1F44FF, 0xFFFFFFFF, 0xFF272E34);
    }

    @androidx.annotation.RequiresApi(31)
    private static ExpressivePalette wallpaper(Context context, boolean dark) {
        if (dark) {
            int base = context.getColor(android.R.color.system_neutral1_900);
            int raised = context.getColor(android.R.color.system_neutral1_800);
            return new ExpressivePalette(base, ColorUtils.blendARGB(base, raised, .32f),
                    ColorUtils.blendARGB(base, raised, .7f),
                    context.getColor(android.R.color.system_accent2_700),
                    context.getColor(android.R.color.system_neutral1_100),
                    context.getColor(android.R.color.system_neutral2_200),
                    context.getColor(android.R.color.system_neutral2_700),
                    context.getColor(android.R.color.system_accent1_200),
                    context.getColor(android.R.color.system_accent1_800),
                    context.getColor(android.R.color.system_accent2_100));
        }
        int base = context.getColor(android.R.color.system_neutral1_10);
        int raised = context.getColor(android.R.color.system_neutral1_100);
        return new ExpressivePalette(base, ColorUtils.blendARGB(base, raised, .4f),
                ColorUtils.blendARGB(base, raised, .8f),
                context.getColor(android.R.color.system_accent2_100),
                context.getColor(android.R.color.system_neutral1_900),
                context.getColor(android.R.color.system_neutral2_700),
                context.getColor(android.R.color.system_neutral2_200),
                context.getColor(android.R.color.system_accent1_600),
                context.getColor(android.R.color.system_accent1_0),
                context.getColor(android.R.color.system_accent2_700));
    }

    /** Rounds small shared shapes further; hairline bars and shapes that are already round are kept. */
    static float corner(float pixels) {
        if (!soft) return pixels;
        float density = Resources.getSystem().getDisplayMetrics().density;
        if (pixels < 5 * density || pixels >= 24 * density) return pixels;
        return Math.min(pixels * 1.7f, 26 * density);
    }
}
