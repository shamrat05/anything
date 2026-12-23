package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** What an empty tab shows: somewhere to type, the page left open last time, and saved or recent sites. */
final class BrowserStart extends ScrollView {
    static final int GOOGLE = 0, START = 1;
    static final URI HOME = URI.create("https://www.google.com/");
    private static final int ROWS = 3;
    /** As many tiles side by side as the screen has room for, from four on a phone to ten on a television. */
    private int columns = 4;

    private final Activity activity;
    private final UiTheme theme;
    private final LinearLayout page;
    private final Consumer<URI> open;
    private final Runnable type;

    BrowserStart(Activity activity, UiTheme theme, Consumer<URI> open, Runnable type) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.open = open;
        this.type = type;
        setFillViewport(true);
        setBackgroundColor(theme.chrome);
        page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(36), dp(18), dp(24));
        addView(page, new LayoutParams(-1, -2));
    }

    /** Google adds its own query to its home address, so only the host and path count. */
    static boolean home(String address) {
        try {
            URI page = address == null ? null : URI.create(address);
            return page != null && page.getHost() != null && page.getHost().matches("(www\\.)?google\\.[a-z.]{2,6}")
                    && (page.getPath() == null || page.getPath().isEmpty() || page.getPath().equals("/"));
        } catch (IllegalArgumentException unusual) { return false; }
    }

    void show(boolean privateWindow, URI pending, List<URI> bookmarks, List<URI> visited) {
        page.removeAllViews();
        columns = Math.max(4, Math.min(10, (activity.getResources().getConfiguration().screenWidthDp - 36) / 96));
        TextView title = text(activity.getString(privateWindow ? R.string.browser_private_title : R.string.browser_start_title), 26, theme.ink);
        title.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        page.addView(title);
        if (privateWindow) {
            TextView note = text(activity.getString(R.string.browser_start_private), 14, theme.muted);
            note.setPadding(0, dp(8), 0, 0);
            page.addView(note);
        }
        page.addView(card(R.drawable.ic_web_search, activity.getString(R.string.browser_start_search), null, type), space(18));
        if (pending != null) page.addView(card(R.drawable.ic_refresh, activity.getString(R.string.browser_start_continue),
                label(pending), () -> open.accept(pending)), space(8));
        if (privateWindow) return;
        sites(R.string.browser_interface_bookmarks, bookmarks);
        sites(R.string.browser_start_recent, visited);
    }

    private void sites(int heading, List<URI> pages) {
        Set<String> hosts = new LinkedHashSet<>();
        LinearLayout row = null;
        for (URI site : pages) {
            if (site.getHost() == null || home(site.toString()) || hosts.size() >= columns * (columns > 6 ? 2 : ROWS) || !hosts.add(site.getHost())) continue;
            if (hosts.size() == 1) {
                TextView label = text(activity.getString(heading), 13, theme.muted);
                label.setPadding(dp(4), dp(26), 0, dp(10));
                if (android.os.Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
                page.addView(label);
            }
            if ((hosts.size() - 1) % columns == 0) page.addView(row = new LinearLayout(activity), space(row == null ? 0 : 6));
            row.addView(site(site), new LinearLayout.LayoutParams(0, -2, 1));
        }
        for (int i = hosts.size(); row != null && i % columns != 0; i++) row.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
    }

    /** A letter tile: site icons would mean contacting every saved site just to draw this page. */
    private View site(URI site) {
        String host = label(site);
        LinearLayout tile = new LinearLayout(activity);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(4), dp(8), dp(4), dp(8));
        tile.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), null, AppSheet.shape(-1, dp(18))));
        int tone = 1 + Math.floorMod(host.hashCode(), 9);
        TextView letter = text(shorter(host).substring(0, 1).toUpperCase(java.util.Locale.ROOT), 20, IconShape.glyph(theme, tone));
        letter.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        letter.setGravity(Gravity.CENTER);
        letter.setBackground(new Blob(IconShape.shape(tone), IconShape.container(theme, tone)));
        letter.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        IconShape.springy(tile);
        tile.addView(letter, new LinearLayout.LayoutParams(dp(52), dp(52)));
        TextView name = text(shorter(host), 12, theme.ink);
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setGravity(Gravity.CENTER);
        name.setPadding(0, dp(6), 0, 0);
        tile.addView(name, new LinearLayout.LayoutParams(-1, -2));
        tile.setContentDescription(host);
        tile.setFocusable(true);
        tile.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.OPEN); open.accept(site); });
        return tile;
    }

    /** One of the app's icon shapes, filled, behind a letter. */
    static final class Blob extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();
        private final int shape;
        Blob(int shape, int color) { this.shape = shape; paint.setColor(color); }
        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect box = getBounds();
            canvas.drawPath(IconShape.path(path, shape, shape, 0, box.exactCenterX(), box.exactCenterY(), Math.min(box.width(), box.height()) / 2f, 0), paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** The same tile as a picture for rows in a list. */
    static final class Letter extends android.graphics.drawable.Drawable {
        private final Blob blob;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final String letter;
        private final int size;
        Letter(Activity activity, UiTheme theme, String site, float sizeDp) {
            int tone = 1 + Math.floorMod(site.hashCode(), 9);
            blob = new Blob(IconShape.shape(tone), IconShape.container(theme, tone));
            letter = site.isEmpty() ? "" : site.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
            size = Math.round(sizeDp * activity.getResources().getDisplayMetrics().density);
            paint.setColor(IconShape.glyph(theme, tone)); paint.setTextAlign(android.graphics.Paint.Align.CENTER);
            paint.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        }
        @Override public void draw(android.graphics.Canvas canvas) {
            android.graphics.Rect box = getBounds();
            blob.setBounds(box); blob.draw(canvas);
            paint.setTextSize(box.height() * .4f);
            canvas.drawText(letter, box.exactCenterX(), box.exactCenterY() - (paint.ascent() + paint.descent()) / 2, paint);
        }
        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override public void setAlpha(int alpha) { blob.setAlpha(alpha); paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { blob.setColorFilter(filter); paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private View card(int icon, String title, String detail, Runnable action) {
        LinearLayout card = new LinearLayout(activity);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setMinimumHeight(dp(56));
        card.setPadding(dp(12), dp(10), dp(18), dp(10));
        IconShape.springy(card);
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), AppSheet.shape(theme.card, dp(28)), null));
        ImageView mark = new ImageView(activity);
        mark.setImageDrawable(IconShape.of(activity, theme, icon, 36));
        mark.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        card.addView(mark, new LinearLayout.LayoutParams(dp(36), dp(36)));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPaddingRelative(dp(14), 0, 0, 0);
        words.addView(text(title, 15, detail == null ? theme.muted : theme.ink));
        if (detail != null) {
            TextView small = text(detail, 12, theme.muted);
            small.setSingleLine();
            small.setEllipsize(TextUtils.TruncateAt.END);
            words.addView(small);
        }
        card.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        card.setFocusable(true);
        card.setContentDescription(detail == null ? title : title + ", " + detail);
        card.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); action.run(); });
        return card;
    }

    private static String label(URI site) {
        return label(site.getHost() == null ? site.toString() : site.getHost());
    }
    /** Under a tile a long address is shown by its own name: en.wikipedia.org is wikipedia. */
    private static String shorter(String host) {
        if (host.length() <= 10 || !host.matches("[\\p{L}\\p{N}.-]+\\.\\p{L}{2,}")) return host;
        String[] parts = host.split("\\.");
        int name = parts.length - 2;
        if (name > 0 && parts[name].matches("co|com|org|net|ac|gov|edu") && parts[name + 1].length() == 2) name--;
        return parts[name];
    }
    private static String label(String host) {
        return host.startsWith("www.") && host.length() > 4 ? host.substring(4) : host;
    }

    private LinearLayout.LayoutParams space(int top) {
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = dp(top);
        return place;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(activity.getResources().getFont(R.font.inter));
        return view;
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
