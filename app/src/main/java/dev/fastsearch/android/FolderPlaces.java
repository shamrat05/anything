package dev.fastsearch.android;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** One-tap folders above the file list. Only folders that exist on this device are offered. */
final class FolderPlaces extends HorizontalScrollView {
    static final class Place {
        final String label, path;
        final int icon;
        Place(String label, String path, int icon) { this.label = label; this.path = path; this.icon = icon; }
    }

    private static final String[][] KNOWN = {
            {"Download"}, {"DCIM/Camera", "DCIM"}, {"Pictures/Screenshots", "DCIM/Screenshots"}, {"Documents"},
            {"Pictures"}, {"Movies"}, {"Music"},
            {"Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp/Media"}, {"Telegram", "Pictures/Telegram", "Download/Telegram"},
            {"Recordings", "Music/Recordings"}};
    private static final int[] LABELS = {R.string.home_downloads, R.string.places_camera, R.string.places_screenshots,
            R.string.home_documents, R.string.home_pictures, R.string.places_videos, R.string.places_music,
            R.string.places_whatsapp, R.string.places_telegram, R.string.places_recordings};
    private static final int[] ICONS = {R.drawable.ic_download, R.drawable.ic_photo, R.drawable.ic_photo,
            R.drawable.ic_document, R.drawable.ic_photo, R.drawable.ic_video, R.drawable.ic_audio,
            R.drawable.ic_message, R.drawable.ic_message, R.drawable.ic_audio};

    /** Touches storage, so callers run it off the main thread. */
    static List<Place> find(Activity activity, File shared, String base) {
        List<Place> places = new ArrayList<>();
        for (int i = 0; i < KNOWN.length; i++) for (String candidate : KNOWN[i]) if (new File(shared, candidate).isDirectory()) {
            places.add(new Place(activity.getString(LABELS[i]), base + "/" + candidate, ICONS[i]));
            break;
        }
        return places;
    }

    private final Activity activity;
    private final UiTheme theme;
    private final LinearLayout strip;
    private final Consumer<String> open;

    FolderPlaces(Activity activity, UiTheme theme, Consumer<String> open) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.open = open;
        setHorizontalScrollBarEnabled(false);
        setClipToPadding(false);
        setPadding(dp(8), dp(2), dp(8), dp(8));
        strip = new LinearLayout(activity);
        addView(strip, new LayoutParams(-2, -2));
        setVisibility(GONE);
    }

    boolean isEmpty() { return strip.getChildCount() == 0; }

    void show(List<Place> places) {
        strip.removeAllViews();
        for (Place place : places) {
            LinearLayout tile = new LinearLayout(activity);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setPadding(dp(12), dp(10), dp(12), dp(10));
            tile.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(theme.line), AppSheet.shape(theme.card, dp(18)), null));
            ImageView icon = new ImageView(activity);
            icon.setImageResource(place.icon);
            icon.setImageTintList(android.content.res.ColorStateList.valueOf(theme.glyphInk()));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            tile.addView(icon, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView label = new TextView(activity);
            label.setText(place.label);
            label.setTextSize(13);
            label.setTextColor(theme.ink);
            label.setSingleLine();
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setPadding(0, dp(8), 0, 0);
            tile.addView(label, new LinearLayout.LayoutParams(-1, -2));
            tile.setGravity(Gravity.START);
            tile.setFocusable(true);
            tile.setContentDescription(place.label);
            tile.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); open.accept(place.path); });
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(dp(112), -2);
            if (strip.getChildCount() > 0) size.setMarginStart(dp(6));
            strip.addView(tile, size);
        }
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
