package dev.fastsearch.android;

import android.app.Activity;
import android.text.TextUtils;

import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** One-tap folders above the file list. Only folders that exist on this device are offered. */
final class FolderPlaces extends FrameLayout {
    static final class Place {
        final String label, path;
        final int icon, count;
        Place(String label, String path, int icon, int count) { this.label = label; this.path = path; this.icon = icon; this.count = count; }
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
            String[] inside = new File(shared, candidate).list();
            places.add(new Place(activity.getString(LABELS[i]), base + "/" + candidate, ICONS[i], inside == null ? -1 : inside.length));
            break;
        }
        return places;
    }

    private final Activity activity;
    private final UiTheme theme;
    private final CarouselStrip strip;
    private final Consumer<String> open;

    FolderPlaces(Activity activity, UiTheme theme, Consumer<String> open) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.open = open;
        setPadding(dp(8), dp(2), dp(8), dp(8));
        strip = new CarouselStrip(activity, 124, 48, 6, 24);
        addView(strip, new LayoutParams(-1, -2));
        setVisibility(GONE);
    }

    boolean isEmpty() { return strip.count() == 0; }

    void show(List<Place> places) {
        strip.clear();
        strip.height(-1);
        shown = -1;
        for (Place place : places) {
            Tile tile = new Tile(place);
            tile.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); open.accept(place.path); });
            strip.add(tile);
        }
    }

    private int tall, shown = -1;
    private android.animation.ValueAnimator settling;
    boolean whole() { return getVisibility() != VISIBLE || shown < 0 || shown >= tall; }

    /** Takes what it can of a list scroll: up folds the cards away, down brings them back. */
    int scroll(int dy) {
        if (getVisibility() != VISIBLE || dy == 0 || strip.getHeight() == 0 && shown < 0) return 0;
        if (settling != null) settling.cancel();
        if (shown < 0) shown = tall = strip.getHeight();
        int before = shown;
        size(shown - dy);
        return before - shown;
    }
    /** A slow release stops at the full cards, the row of icons, or nothing; never in between. */
    void finish(float upward) {
        if (getVisibility() != VISIBLE || shown < 0 || settling != null && settling.isRunning()) return;
        int bar = dp(56), to;
        if (Math.abs(upward) > 350 * getResources().getDisplayMetrics().density) to = upward > 0 ? 0 : tall;
        else to = shown < bar / 2 ? 0 : shown < (bar + tall) / 2 ? bar : tall;
        if (to == shown) return;
        settling = android.animation.ValueAnimator.ofInt(shown, to);
        settling.setDuration(200);
        settling.setInterpolator(new android.view.animation.DecelerateInterpolator());
        settling.addUpdateListener(frame -> size((int) frame.getAnimatedValue()));
        settling.start();
    }
    private void size(int next) {
        next = Math.max(0, Math.min(tall, next));
        if (next == shown) return;
        shown = next;
        strip.height(next);
        // The gap around the row leaves together with its last part.
        float edge = Math.min(1, next / (float) dp(24));
        setPadding(dp(8), Math.round(dp(2) * edge), dp(8), Math.round(dp(8) * edge));
        for (int i = 0; i < strip.count(); i++) ((Tile) strip.card(i)).low(next);
    }

    private final class Tile extends LinearLayout implements CarouselStrip.Card {
        private final ImageView icon;
        private final LinearLayout words;

        Tile(Place place) {
            super(activity);
            int tone = IconShape.tone(activity, place.icon);
            setOrientation(VERTICAL);
            setPadding(dp(12), dp(12), dp(12), dp(12));
            setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(theme.line), new android.graphics.drawable.ColorDrawable(IconShape.card(theme, tone)), null));
            icon = new ImageView(activity);
            icon.setImageDrawable(IconShape.of(activity, theme, place.icon, 40));
            icon.setDuplicateParentStateEnabled(true);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(icon, new LayoutParams(dp(40), dp(40)));
            words = new LinearLayout(activity);
            words.setOrientation(VERTICAL);
            words.setPadding(0, dp(10), 0, 0);
            words.addView(text(place.label, 14, theme.ink));
            String count = place.count < 0 ? "" : java.text.NumberFormat.getIntegerInstance().format(place.count);
            words.addView(text(count, 12, theme.muted));
            addView(words, new LayoutParams(-1, -2));
            setFocusable(true);
            setContentDescription(place.count < 0 ? place.label : place.label + ", " + count);
            IconShape.springy(this);
        }
        private TextView text(String value, int size, int color) {
            TextView label = new TextView(activity);
            label.setText(value);
            label.setTextSize(size);
            label.setTextColor(color);
            label.setSingleLine();
            label.setEllipsize(TextUtils.TruncateAt.END);
            return label;
        }
        @Override public void showing(int width, float whole) {
            // Narrow cards keep only the icon, centred.
            float room = Math.min(dp(12), Math.max(0, (width - icon.getLayoutParams().width) / 2f));
            icon.setTranslationX(room - dp(12));
            icon.setAlpha(Math.min(1, width / (float) dp(40)));
            beside = Math.max(0, whole * 1.6f - .6f);
            fade();
        }
        private float beside = 1, below = 1;
        private void fade() { words.setAlpha(beside * below); }
        /** With less height the words go first and the icon then moves up and shrinks into a slim bar. */
        void low(int height) {
            float part = Math.min(1, height / (float) tall), room = Math.min(dp(12), Math.max(0, (height - dp(40)) / 2f));
            below = Math.max(0, part * 2.6f - 1.6f);
            fade();
            icon.setTranslationY(room - dp(12));
            float size = Math.min(1, height / (float) dp(48));
            icon.setPivotY(0);
            icon.setScaleX(size);
            icon.setScaleY(size);
        }
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
