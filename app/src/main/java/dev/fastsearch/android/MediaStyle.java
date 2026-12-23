package dev.fastsearch.android;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.widget.SeekBar;

/** Colors and shapes shared by the player, its sheets and the music screen. */
final class MediaStyle {
    /** Players over video stay dark in every theme; everything else follows the app. */
    final int ink, muted, accent, onAccent, panel, tonal, track, edge;
    final boolean dark;

    MediaStyle(UiTheme theme, boolean video) {
        dark = video || theme.dark;
        boolean follows = !video || theme.dark;
        ink = follows ? theme.ink : 0xFFF4F4F6;
        muted = follows ? theme.muted : 0xFFC4C4CA;
        accent = follows ? theme.keyActionFill() : 0xFFF1F1F3;
        onAccent = follows ? theme.keyActionInk() : 0xFF111114;
        int base = follows && theme.expressive ? theme.sheet : dark ? 0xFF141416 : 0xFFF6F6F8;
        panel = base & 0x00FFFFFF | (dark ? 0xB8000000 : 0xC4000000);
        tonal = follows && theme.expressive ? theme.container & 0x00FFFFFF | 0xD9000000 : dark ? 0x26FFFFFF : 0x14000000;
        track = dark ? 0x40FFFFFF : 0x2B000000;
        edge = dark ? 0x2EFFFFFF : 0x66FFFFFF;
    }

    /** A thick rounded track with an upright handle, large enough to grab without looking. */
    void slider(SeekBar bar, float density) {
        GradientDrawable rest = shape(track, 6 * density), filled = shape(accent, 6 * density);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{rest, new ClipDrawable(filled, Gravity.START, ClipDrawable.HORIZONTAL)});
        layers.setId(0, android.R.id.background); layers.setId(1, android.R.id.progress);
        int height = Math.round(12 * density);
        for (int i = 0; i < 2; i++) { layers.setLayerHeight(i, height); layers.setLayerGravity(i, Gravity.CENTER_VERTICAL | Gravity.FILL_HORIZONTAL); }
        GradientDrawable handle = shape(accent, 3 * density);
        handle.setSize(Math.round(5 * density), Math.round(30 * density));
        bar.setProgressDrawable(layers); bar.setThumb(handle);
        bar.setThumbOffset(0); bar.setSplitTrack(false); bar.setMaxHeight(Math.round(48 * density));
        bar.setBackground(null);
        bar.setPadding(Math.round(6 * density), 0, Math.round(6 * density), 0);
    }

    /** The position in a track or video: a slim wave with an upright handle. */
    WaveBar scrubber(SeekBar bar, float density) {
        WaveBar wave = WaveBar.scrubber(accent, density);
        bar.setProgressDrawable(wave);
        GradientDrawable handle = shape(accent, 3 * density);
        handle.setSize(Math.round(5 * density), Math.round(26 * density));
        bar.setThumb(handle);
        bar.setThumbOffset(0); bar.setSplitTrack(false); bar.setMaxHeight(Math.round(13 * density));
        bar.setBackground(null);
        bar.setPadding(Math.round(6 * density), 0, Math.round(6 * density), 0);
        return wave;
    }

    RippleDrawable key(int fill, float radius) {
        return new RippleDrawable(ColorStateList.valueOf(ink & 0x00FFFFFF | 0x33000000), shape(fill, radius), shape(Color.WHITE, radius));
    }

    static GradientDrawable shape(int color, float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color); shape.setCornerRadius(radius);
        return shape;
    }
}
