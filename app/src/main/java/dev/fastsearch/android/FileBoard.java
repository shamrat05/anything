package dev.fastsearch.android;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/**
 * Files the way the Files screen shows them, for every other screen that lists files: list, compact list or
 * grid, pinch to change the size, the same preview above the list, the same marks. The chosen layout is one
 * setting for the whole app. A screen only says what a tap does.
 */
final class FileBoard extends LinearLayout {
    static final int LIST = 1, COMPACT = 2, GRID = 3;
    private static final int[] WIDTHS = {72, 96, 128, 180, 240};
    private static final int[] ICONS = {0, R.drawable.ic_list, R.drawable.ic_compact, R.drawable.ic_grid};

    static class Host {
        void open(FileEntry entry) { }
        /** A tap on the picture. The same as the row unless a screen selects with it. */
        void picture(FileEntry entry, View view) { open(entry); }
        boolean hold(FileEntry entry, View view, boolean picture) { return false; }
        boolean selected(FileEntry entry) { return false; }
        boolean selectable(FileEntry entry) { return !entry.directory; }
        void select(FileEntry entry) { }
        String title(FileEntry entry) { return entry.name; }
        /** The line under the name, or null for the kind of file. */
        String detail(FileEntry entry) { return null; }
        boolean root() { return false; }
        /** Puts its own picture into the view when the file cannot be read by path. */
        boolean art(FileEntry entry, ImageView view, int edge) { return false; }
        boolean hasMore() { return false; }
        void more(FileEntry entry, View anchor) { }
        /** Mostly pictures or video, so a grid is the better start. */
        boolean visual() { return false; }
        /** The list moved, for marks that load only while visible. */
        void moved() { }
        /** After a row was filled, for marks only one screen has. */
        void bound(FileEntry entry, View row, ImageView corner) { }
    }

    final EdgeFastScroll.Grid grid;
    final ThumbnailLoader thumbnails;
    private final Activity activity;
    private final UiTheme theme;
    private final Host host;
    private final SharedPreferences prefs;
    private final boolean ownThumbnails;
    private final Rows rows = new Rows();
    private final SimpleDateFormat dates = new SimpleDateFormat("dd MMM yy", Locale.getDefault());
    private final List<ImageButton> switches = new ArrayList<>();
    private List<FileEntry> files = Collections.emptyList();
    private LivePreview preview;
    private int mode, tile, width;
    private boolean narrow;

    FileBoard(Activity activity, UiTheme theme, ThumbnailLoader shared, Host host) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.host = host;
        ownThumbnails = shared == null;
        thumbnails = shared == null ? new ThumbnailLoader(activity) : shared;
        prefs = activity.getSharedPreferences("ui", 0);
        setOrientation(VERTICAL);
        grid = new EdgeFastScroll.Grid(activity);
        grid.setClipToPadding(false);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        // FocusRing marks the row a remote or keyboard is on.
        grid.setSelector(new ColorDrawable(0));
        grid.labels = at -> at < files.size() ? host.title(files.get(at)) : "";
        grid.pinch = new ScaleGestureDetector(activity, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float scale;
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) { scale = 1; return true; }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                scale *= detector.getScaleFactor();
                if (scale > 1.2f || scale < .83f) { density(scale > 1 ? 1 : -1, (int) detector.getFocusX(), (int) detector.getFocusY()); scale = 1; }
                return true;
            }
        });
        grid.pinch.setQuickScaleEnabled(false);
        grid.setOnItemClickListener((parent, view, at, id) -> { if (at < files.size()) host.open(files.get(at)); });
        grid.setOnItemLongClickListener((parent, view, at, id) -> at < files.size() && held(files.get(at), view, false));
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {
                thumbnails.setFlinging(state == SCROLL_STATE_FLING);
                // Reading on through the list makes the preview step aside; its name bar brings it back.
                if (state == SCROLL_STATE_FLING && preview != null && view.getFirstVisiblePosition() > 0) preview.finish(Float.MAX_VALUE / 4);
            }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) { thumbnails.viewportChanged(); host.moved(); }
        });
        mode = wanted();
        addView(grid, new LayoutParams(-1, 0, 1));
        grid.setAdapter(rows);
        shape();
    }

    /** Files can be looked at above the list; a long press opens it where the screen has no other use for one. */
    FileBoard preview(ExecutorService worker) {
        preview = new LivePreview(activity, theme, worker, thumbnails, new LivePreview.Host() {
            @Override public FileEntry beside(FileEntry entry, int direction) {
                for (int at = indexOf(entry) + direction; at >= 0 && at < files.size(); at += direction) if (!files.get(at).directory) return files.get(at);
                return null;
            }
            @Override public boolean selectable(FileEntry entry) { return host.selectable(entry); }
            @Override public boolean selected(FileEntry entry) { return host.selected(entry); }
            @Override public void select(FileEntry entry) { host.select(entry); }
            @Override public void shown(FileEntry entry) { int at = indexOf(entry); if (at >= 0) grid.smoothScrollToPosition(at); rows.notifyDataSetChanged(); }
            @Override public void open(FileEntry entry) { activity.startActivity(FileViewerActivity.intent(activity, null, entry.name, entry.path(), entry.size)); }
            @Override public boolean root() { return host.root(); }
            @Override public AbsListView list() { return grid; }
            @Override public boolean holds(int at, FileEntry entry) { return at < files.size() && files.get(at).pathEquals(entry.path()); }
            @Override public void more(FileEntry entry, View anchor) { host.more(entry, anchor); }
            @Override public boolean hasMore() { return host.hasMore(); }
            @Override public int[] place(FileEntry entry) {
                int number = 0, all = 0;
                for (FileEntry file : files) if (!file.directory) { all++; if (file.pathEquals(entry.path())) number = all; }
                return number == 0 ? null : new int[]{number, all};
            }
        });
        LayoutParams place = new LayoutParams(-1, -2);
        place.setMargins(dp(8), 0, dp(8), dp(6));
        addView(preview, 0, place);
        return this;
    }
    boolean closePreview() { if (preview == null || !preview.isOpen()) return false; preview.hide(); rows.notifyDataSetChanged(); return true; }

    /** The button that steps through list, compact list and grid. */
    void switchWith(ImageButton button) {
        switches.add(button);
        button.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); choose(mode == LIST ? COMPACT : mode == COMPACT ? GRID : LIST); });
        face(button);
    }
    private void face(ImageButton button) {
        button.setImageResource(ICONS[mode]);
        CharSequence name = activity.getString(mode == GRID ? R.string.board_grid : mode == COMPACT ? R.string.board_compact : R.string.board_list);
        button.setContentDescription(activity.getString(R.string.board_layout, name));
        button.setTooltipText(name);
    }
    int mode() { return mode; }
    void choose(int next) {
        prefs.edit().putInt("view", next).apply();
        sync();
    }
    /** Takes over a layout chosen on another screen. */
    void sync() {
        int next = wanted();
        if (next == mode && tile == Math.max(72, Math.min(240, prefs.getInt("gridWidth", 112)))) return;
        int at = grid.getFirstVisiblePosition();
        mode = next;
        shape();
        grid.setAdapter(rows);
        grid.setSelection(at);
        for (ImageButton button : switches) face(button);
        if (reshaped != null) reshaped.run();
    }
    /** Told after the layout changed, for a board that is only as tall as its files need. */
    Runnable reshaped;
    private int wanted() {
        int saved = prefs.getInt("view", 0);
        return saved >= LIST && saved <= GRID ? saved : host.visual() ? GRID : LIST;
    }
    private void density(int direction, int x, int y) {
        int level = mode == COMPACT ? 0 : mode == LIST ? 1 : 2;
        if (mode == GRID) for (int i = 0, near = Integer.MAX_VALUE; i < WIDTHS.length; i++) {
            int away = Math.abs(WIDTHS[i] - tile);
            if (away < near) { near = away; level = i + 2; }
        }
        int next = Math.max(0, Math.min(6, level + direction));
        if (next == level) return;
        int at = grid.pointToPosition(x, y);
        SharedPreferences.Editor edit = prefs.edit().putInt("view", next == 0 ? COMPACT : next == 1 ? LIST : GRID);
        if (next >= 2) edit.putInt("gridWidth", WIDTHS[next - 2]);
        edit.apply();
        sync();
        if (at >= 0) grid.setSelection(at);
        TouchFeedback.play(grid, TouchFeedback.Cue.TAP);
    }

    /** As many columns as fit: one on a phone, several rows side by side on a tablet or television. */
    private void shape() {
        tile = Math.max(72, Math.min(240, prefs.getInt("gridWidth", 112)));
        narrow = width > 0 && width < dp(270);
        int columns = 1;
        if (mode == GRID) {
            columns = Math.max(width > 0 && width < dp(150) ? 1 : 2, (Math.max(dp(72), width - dp(16)) + dp(6)) / (dp(tile) + dp(6)));
            grid.setPadding(dp(8), dp(6), dp(8), dp(10));
        } else {
            columns = Math.max(1, width / dp(mode == COMPACT ? 340 : 420));
            grid.setPadding(dp(6), dp(2), dp(6), dp(10));
        }
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(mode == GRID ? dp(6) : 0);
        edge = mode == GRID ? Math.max(dp(56), (Math.max(dp(72), width - dp(16)) - dp(6) * (columns - 1)) / columns) : dp(40);
    }
    private int edge;
    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (w == width) return;
        width = w;
        shape();
        // Tiles take their height from the column, so they are made again for the new width.
        post(() -> { int at = grid.getFirstVisiblePosition(); grid.setAdapter(rows); if (at > 0) grid.setSelection(at); });
    }

    void show(List<FileEntry> next) {
        files = next;
        rows.notifyDataSetChanged();
        if (preview != null && preview.isOpen() && indexOf(preview.current()) < 0) preview.hide();
    }
    private LinearLayout nothing;
    /** Says in the middle of the space why there is nothing to see; null brings the files back. */
    void quiet(String message) {
        boolean show = message != null && !message.isEmpty();
        if (show && nothing == null) {
            nothing = new LinearLayout(activity);
            nothing.setOrientation(VERTICAL); nothing.setGravity(Gravity.CENTER);
            nothing.setPadding(dp(32), 0, dp(32), dp(48));
            ImageView shape = new ImageView(activity);
            shape.setImageDrawable(IconShape.of(activity, theme, R.drawable.ic_folder, 72));
            nothing.addView(shape, new LayoutParams(dp(72), dp(72)));
            TextView words = new TextView(activity);
            words.setTextSize(15); words.setTextColor(theme.muted); words.setGravity(Gravity.CENTER);
            words.setTypeface(getResources().getFont(R.font.inter)); words.setPadding(0, dp(14), 0, 0);
            nothing.addView(words, new LayoutParams(-1, -2));
            addView(nothing, new LayoutParams(-1, 0, 1));
        }
        if (nothing == null) return;
        if (show) ((TextView) nothing.getChildAt(1)).setText(message);
        nothing.setVisibility(show ? VISIBLE : GONE);
        grid.setVisibility(show ? GONE : VISIBLE);
    }
    List<FileEntry> files() { return files; }
    void refresh() { rows.notifyDataSetChanged(); if (preview != null) preview.refresh(); }
    void close() { if (preview != null) preview.release(); if (ownThumbnails) thumbnails.close(); }
    private int indexOf(FileEntry entry) {
        for (int i = 0; i < files.size(); i++) if (files.get(i).pathEquals(entry.path())) return i;
        return -1;
    }
    void look(FileEntry entry) { if (preview != null && !entry.directory) { preview.show(entry); rows.notifyDataSetChanged(); } }
    private boolean held(FileEntry entry, View view, boolean picture) {
        if (host.hold(entry, view, picture)) return true;
        if (preview == null || entry.directory) return false;
        look(entry);
        return true;
    }

    private static final class Cell {
        LinearLayout root;
        FileSelectionMark.Picture frame;
        ImageView image, check, corner;
        TextView name, detail, size, date;
        ImageButton more;
        GradientDrawable card;
        FileEntry entry;
    }
    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return files.size(); }
        @Override public Object getItem(int at) { return files.get(at); }
        @Override public long getItemId(int at) { return at; }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int at) { return mode - 1; }
        @Override public View getView(int at, View old, ViewGroup parent) {
            Cell cell = old == null ? make() : (Cell) old.getTag();
            FileEntry entry = files.get(at);
            cell.entry = entry;
            boolean marked = host.selected(entry);
            String title = host.title(entry), detail = host.detail(entry);
            String size = entry.directory || entry.size < 0 ? "" : MainActivity.size(entry.size), date = entry.modified <= 0 ? "" : dates.format(new Date(entry.modified));
            cell.name.setText(title);
            cell.check.setVisibility(marked ? VISIBLE : INVISIBLE);
            cell.root.setActivated(marked);
            if (mode == GRID) {
                ViewGroup.LayoutParams box = cell.frame.getLayoutParams();
                if (box.height != edge - dp(2)) { box.height = edge - dp(2); cell.frame.setLayoutParams(box); }
                cell.card.setColor(marked ? theme.selected : theme.expressive ? theme.card : theme.chrome);
                cell.card.setStroke(dp(marked ? 2 : 1), marked ? theme.selectionLine() : 0);
                cell.size.setText(size); cell.size.setVisibility(size.isEmpty() ? GONE : VISIBLE);
                cell.date.setText(date); cell.date.setVisibility(!size.isEmpty() && edge < dp(150) ? GONE : VISIBLE);
                cell.date.setGravity((size.isEmpty() ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL);
            } else {
                GroupedSurface.fileRow(cell.root, theme, GroupedSurface.SINGLE, marked);
                String kind = detail != null ? detail : StorageMapView.typeLabel(activity, entry);
                cell.detail.setText(narrow ? join(size, date) : kind);
                cell.detail.setVisibility(mode == COMPACT || cell.detail.length() == 0 ? GONE : VISIBLE);
                ((View) cell.size.getParent()).setVisibility(narrow || size.isEmpty() && date.isEmpty() ? GONE : VISIBLE);
                cell.size.setText(size); cell.size.setVisibility(size.isEmpty() ? GONE : VISIBLE);
                cell.date.setText(date);
                cell.more.setVisibility(host.hasMore() ? VISIBLE : GONE);
                if (host.hasMore()) cell.more.setContentDescription(activity.getString(R.string.menu_more_actions) + ", " + title);
            }
            thumbnailsFor(cell.image, entry);
            cell.root.setContentDescription(title + ", " + join(detail == null ? StorageMapView.typeLabel(activity, entry) : detail, join(size, date))
                    + (marked ? ", " + activity.getString(R.string.board_selected) : ""));
            cell.corner.setImageDrawable(null);
            host.bound(entry, cell.root, cell.corner);
            return cell.root;
        }
    }
    private void thumbnailsFor(ImageView view, FileEntry entry) {
        thumbnails.clearBinding(view);
        view.setTag(R.id.thumbnail_placeholder, null);
        if (!host.art(entry, view, edge)) thumbnails.bind(view, entry, edge, host.root());
    }
    private static String join(String first, String second) { return first.isEmpty() ? second : second.isEmpty() ? first : first + "  ·  " + second; }

    @android.annotation.SuppressLint({"RtlHardcoded", "WrongConstant"})
    private Cell make() {
        Cell cell = new Cell();
        cell.root = new LinearLayout(activity);
        cell.root.setTag(cell);
        cell.frame = new FileSelectionMark.Picture(activity);
        cell.image = new ImageView(activity);
        cell.image.setId(R.id.file_icon);
        cell.image.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        int inset = mode == GRID ? 0 : dp(mode == COMPACT ? 9 : 4);
        cell.frame.setPadding(inset, inset, inset, inset);
        cell.frame.addView(cell.image, new FrameLayout.LayoutParams(-1, -1));
        cell.corner = AppOwnerBadges.overlay(activity);
        int corner = dp(mode == GRID ? 16 : 13);
        cell.frame.addView(cell.corner, new FrameLayout.LayoutParams(corner, corner, Gravity.RIGHT | Gravity.TOP));
        cell.frame.ownerMark(cell.corner);
        cell.check = new ImageView(activity);
        cell.check.setId(R.id.file_selection_mark);
        cell.check.setImageDrawable(FileSelectionMark.create(activity, theme));
        cell.check.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        int badge = dp(mode == GRID ? 22 : 16);
        cell.frame.addView(cell.check, new FrameLayout.LayoutParams(badge, badge, Gravity.END | Gravity.TOP));
        if (mode == GRID) cell.frame.corner(dp(7));
        cell.frame.marks(cell.image, cell.check);
        cell.frame.setOnClickListener(view -> host.picture(cell.entry, view));
        cell.frame.setOnLongClickListener(view -> held(cell.entry, view, true));
        // A focusable child would take the row away from a remote or keyboard.
        cell.frame.setFocusable(false);
        cell.frame.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.name = text(14, theme.ink);
        cell.size = text(11, theme.muted);
        cell.date = text(10.5f, theme.muted);
        cell.detail = text(11, theme.muted);
        cell.name.setSingleLine(); cell.size.setSingleLine(); cell.date.setSingleLine(); cell.detail.setSingleLine();
        cell.detail.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        if (mode == GRID) {
            cell.root.setOrientation(VERTICAL);
            cell.root.setPadding(dp(1), dp(1), dp(1), dp(7));
            cell.card = AppSheet.shape(theme.card, dp(18));
            cell.root.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), cell.card, null));
            cell.root.setClipToOutline(true);
            cell.root.addView(cell.frame, new LayoutParams(-1, edge - dp(2)));
            cell.name.setTextSize(12);
            cell.name.setSingleLine(false); cell.name.setLines(2); cell.name.setEllipsize(TextUtils.TruncateAt.END);
            cell.name.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
            cell.name.setPadding(dp(6), dp(5), dp(6), 0);
            cell.root.addView(cell.name, new LayoutParams(-1, -2));
            LinearLayout facts = new LinearLayout(activity);
            facts.setPadding(dp(6), 0, dp(6), 0);
            facts.addView(cell.size, new LayoutParams(0, -2, 1));
            facts.addView(cell.date, new LayoutParams(0, -2, 1.5f));
            cell.root.addView(facts, new LayoutParams(-1, -2));
            return cell;
        }
        cell.root.setGravity(Gravity.CENTER_VERTICAL);
        cell.root.setPadding(dp(8), dp(2), dp(8), dp(2));
        cell.root.setMinimumHeight(dp(mode == COMPACT ? 44 : 56));
        cell.root.addView(cell.frame, new LayoutParams(dp(mode == COMPACT ? 44 : 50), dp(mode == COMPACT ? 44 : 50)));
        LinearLayout names = new LinearLayout(activity);
        names.setOrientation(VERTICAL);
        names.setPadding(dp(5), 0, dp(6), 0);
        cell.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        names.addView(cell.name); names.addView(cell.detail);
        cell.root.addView(names, new LayoutParams(0, -2, 1));
        LinearLayout facts = new LinearLayout(activity);
        facts.setOrientation(VERTICAL);
        cell.size.setGravity(Gravity.END); cell.date.setGravity(Gravity.END);
        facts.addView(cell.size, new LayoutParams(-1, -2)); facts.addView(cell.date, new LayoutParams(-1, -2));
        cell.root.addView(facts, new LayoutParams(dp(62), -2));
        cell.more = new ImageButton(activity);
        cell.more.setImageResource(R.drawable.ic_more_vertical);
        IconShape.quiet(cell.more, theme, R.drawable.ic_more_vertical, theme.glyphInk());
        cell.more.setPadding(dp(11), dp(12), dp(11), dp(12));
        cell.more.setFocusable(false);
        cell.more.setOnClickListener(view -> host.more(cell.entry, view));
        cell.root.addView(cell.more, new LayoutParams(dp(42), dp(44)));
        return cell;
    }
    private TextView text(float size, int color) {
        TextView view = new TextView(activity);
        view.setTextSize(size); view.setTextColor(color); view.setIncludeFontPadding(false);
        view.setTypeface(getResources().getFont(R.font.inter));
        view.setPadding(0, dp(1), 0, dp(1));
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
