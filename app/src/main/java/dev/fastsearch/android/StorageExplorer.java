package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Where the space went: a true-to-size map over an expandable folder tree, the largest files and the
 * file types. All of it comes from the index, so it opens at once and never walks storage.
 */
final class StorageExplorer {
    interface Host {
        void open(FileEntry entry);
        void share(List<FileEntry> entries);
        void clip(List<FileEntry> entries, boolean move);
        void openFolder(String path);
        void reveal(String path);
        void properties(FileEntry entry);
        void copyPath(String path);
        void duplicates();
        void cleaner();
        void apps();
    }
    private static final int FREE = 0, TREE = 1, LARGEST = 2, ENDINGS = 3;
    /** What usually can go, in the order of SizeTree.Tip. */
    private static final int[] TIP_NAMES = {R.string.tip_forgotten, R.string.tip_downloads, R.string.tip_installers, R.string.tip_videos,
            R.string.tip_chats, R.string.tip_screens, R.string.tip_archives, R.string.tip_leftovers};
    private static final int[] TIP_ICONS = {R.drawable.ic_history, R.drawable.ic_download, R.drawable.ic_type_app, R.drawable.ic_video,
            R.drawable.ic_share, R.drawable.ic_photo, R.drawable.ic_archive, R.drawable.ic_file};
    private static final Object APPS = new Object(), DUPLICATES = new Object(), CLEANER = new Object();
    private static final int BY_SIZE = 0, BY_NEW = 1, BY_OLD = 2, BY_NAME = 3, BY_COUNT = 4;

    private static final class Row {
        final Object item;
        final int depth;
        final long whole;
        Row(Object item, int depth, long whole) { this.item = item; this.depth = depth; this.whole = whole; }
    }

    private final Activity activity;
    private final FileIndex index;
    private final Host host;
    private final Map<String, String> volumes;
    private final ExecutorService files;
    private final AppSheet sheet;
    private final UiTheme theme;
    private final ThumbnailLoader thumbnails;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(work -> new Thread(work, "storage-explorer"));
    private final PathTrail trail;
    private final TextView total, free, notice;
    private final android.widget.Button build;
    private final android.widget.ProgressBar busy;
    private final FileTypeTabs types;
    private final SizeMapView map;
    private final LivePreview preview;
    private final TextView[] tabs = new TextView[4];
    private final ListView list;
    private final ImageButton mapToggle, refresh;
    private final LinearLayout selectionBar;
    private final TextView selectionLabel;
    private final ImageButton shareButton, everything;
    private final Map<String, Object> selection = new LinkedHashMap<>();
    private final Set<String> expanded = new HashSet<>(), gone = new HashSet<>();
    private final List<Row> rows = new ArrayList<>();
    private final Adapter adapter = new Adapter();

    private String volume, ending;
    private int type = FileTypeTabs.ALL, tab = FREE, tip = -1, order = BY_SIZE, run;
    private boolean closed, mapHidden;
    private SizeTree all, shown;
    private SizeTree.Folder folder;
    private SizeTree.Contents contents;
    private Future<?> task;
    private MenuDialog menu;

    /** One index gives one tree, however often it is opened. */
    private static List<FileEntry> keptFor;
    private static String keptVolume;
    private static java.lang.ref.SoftReference<SizeTree> kept = new java.lang.ref.SoftReference<>(null);

    static AppSheet create(Activity activity, FileIndex index, Map<String, String> volumes, String start,
                           ExecutorService files, Host host) {
        return new StorageExplorer(activity, index, volumes, start, files, host).sheet;
    }

    private StorageExplorer(Activity activity, FileIndex index, Map<String, String> volumes, String start,
                            ExecutorService files, Host host) {
        this.activity = activity;
        this.index = index;
        this.volumes = volumes;
        this.files = files;
        this.host = host;
        sheet = new AppSheet(activity, activity.getString(R.string.explorer_title), true);
        theme = sheet.theme;
        thumbnails = new ThumbnailLoader(activity);
        for (String root : volumes.keySet()) if (volume == null || CleanerIndexedCandidates.inside(start, root)) volume = root;
        openAt = start;
        if (!volume.equals(start)) tab = TREE;

        mapHidden = activity.getSharedPreferences("ui", 0).getBoolean("explorerMapHidden", false);
        mapToggle = icon(R.drawable.ic_storage_map, R.string.explorer_hide_map, this::toggleMap);
        sheet.headerAction(mapToggle);
        sheet.headerAction(icon(R.drawable.ic_sort, R.string.explorer_sort, this::chooseOrder));
        refresh = icon(R.drawable.ic_refresh, R.string.explorer_refresh, this::update);
        sheet.headerAction(refresh);

        trail = new PathTrail(activity, theme, path -> go(path, false), this::chooseVolume);
        sheet.content.addView(trail, new LinearLayout.LayoutParams(-1, dp(40)));
        LinearLayout sums = new LinearLayout(activity);
        sums.setGravity(Gravity.CENTER_VERTICAL);
        sums.setPaddingRelative(dp(7), 0, dp(7), dp(2));
        total = text(14, theme.ink, R.font.inter_semibold);
        free = text(12, theme.muted, R.font.inter);
        sums.addView(total, new LinearLayout.LayoutParams(0, -2, 1));
        sums.addView(free);
        everything = icon(R.drawable.ic_select, R.string.map_select_all, this::selectEverything);
        everything.setVisibility(View.GONE);
        sums.addView(everything, new LinearLayout.LayoutParams(dp(44), dp(44)));
        sheet.content.addView(sums);
        types = new FileTypeTabs(activity, theme, chosen -> { type = chosen; ending = null; tip = -1; if (tab == FREE && chosen != FileTypeTabs.ALL) tab = LARGEST; filter(); });
        types.swatches(kind -> SizeMapView.color(theme, kind));
        sheet.content.addView(types, new LinearLayout.LayoutParams(-1, -2));

        int tall = Math.round(activity.getResources().getDisplayMetrics().heightPixels * .3f);
        map = new SizeMapView(activity, theme, new SizeMapView.Host() {
            @Override public void open(Object item) { activate(item, true); }
            @Override public void hold(Object item, View anchor) { actions(item, anchor); }
        });
        map.selection(this::isSelected);
        LinearLayout.LayoutParams mapPlace = new LinearLayout.LayoutParams(-1, tall);
        mapPlace.topMargin = dp(6);
        sheet.content.addView(map, mapPlace);
        preview = new LivePreview(activity, theme, files, thumbnails, new LivePreview.Host() {
            @Override public FileEntry beside(FileEntry entry, int direction) {
                int at = position(entry);
                if (at >= 0) for (int i = at + direction; i >= 0 && i < rows.size(); i += direction)
                    if (rows.get(i).item instanceof FileEntry) return (FileEntry) rows.get(i).item;
                return null;
            }
            @Override public boolean selectable(FileEntry entry) { return true; }
            @Override public boolean selected(FileEntry entry) { return isSelected(entry); }
            @Override public void select(FileEntry entry) { toggle(entry); }
            @Override public void shown(FileEntry entry) {
                int at = position(entry);
                if (at >= 0 && (at <= list().getFirstVisiblePosition() || at >= list().getLastVisiblePosition())) list().setSelection(at);
                adapter.notifyDataSetChanged();
            }
            @Override public void open(FileEntry entry) { host.open(entry); }
            @Override public boolean root() { return index.isRootEnabled(); }
            @Override public android.widget.AbsListView list() { return StorageExplorer.this.list(); }
            @Override public boolean holds(int at, FileEntry entry) { return at < rows.size() && rows.get(at).item instanceof FileEntry && ((FileEntry) rows.get(at).item).pathEquals(entry.path()); }
            @Override public boolean hasMore() { return true; }
            @Override public void more(FileEntry entry, View anchor) { actions(entry, anchor); }
            @Override public int[] place(FileEntry entry) {
                int at = 0, count = 0;
                for (Row row : rows) if (row.item instanceof FileEntry) { count++; if (row.item == entry) at = count; }
                return at == 0 ? null : new int[]{at, count};
            }
        });
        LinearLayout.LayoutParams previewPlace = new LinearLayout.LayoutParams(-1, -2);
        previewPlace.topMargin = dp(6);
        sheet.content.addView(preview, previewPlace);

        LinearLayout strip = new LinearLayout(activity);
        int[] names = {R.string.map_free, R.string.explorer_tree, R.string.explorer_largest, R.string.explorer_endings};
        for (int i = 0; i < tabs.length; i++) {
            final int which = i;
            TextView label = tabs[i] = text(14, theme.muted, R.font.inter_medium);
            label.setText(names[i]);
            label.setGravity(Gravity.CENTER);
            label.setFocusable(true);
            label.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); tab = which; render(true); });
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(0, dp(44), 1);
            if (i > 0) place.setMarginStart(dp(4));
            strip.addView(label, place);
        }
        LinearLayout.LayoutParams stripPlace = new LinearLayout.LayoutParams(-1, -2);
        stripPlace.topMargin = dp(8);
        sheet.content.addView(strip, stripPlace);

        notice = text(14, theme.muted, R.font.inter);
        notice.setSingleLine(false);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(dp(24), dp(28), dp(24), dp(12));
        sheet.content.addView(notice);
        build = new Controls.Key(activity);
        build.setText(R.string.explorer_build);
        build.setAllCaps(false);
        build.setTextColor(theme.keyActionInk());
        build.setBackground(AppSheet.shape(theme.keyActionFill(), dp(24)));
        build.setStateListAnimator(null);
        build.setVisibility(View.GONE);
        build.setOnClickListener(view -> update());
        LinearLayout.LayoutParams buildPlace = new LinearLayout.LayoutParams(-2, dp(48));
        buildPlace.gravity = Gravity.CENTER_HORIZONTAL;
        sheet.content.addView(build, buildPlace);
        build.setPadding(dp(24), 0, dp(24), 0);
        busy = WaveBar.create(activity);
        busy.setIndeterminate(true);
        busy.setVisibility(View.GONE);
        LinearLayout.LayoutParams busyPlace = new LinearLayout.LayoutParams(-1, dp(14));
        busyPlace.setMargins(dp(40), dp(4), dp(40), 0);
        sheet.content.addView(busy, busyPlace);

        list = new EdgeFastScroll.List(activity);
        list.setDivider(null);
        list.setSelector(new android.graphics.drawable.ColorDrawable(0));
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Object item = rows.get(position).item;
            if (item instanceof SizeTree.Ending) only((SizeTree.Ending) item);
            else if (item instanceof SizeTree.Tip) only((SizeTree.Tip) item);
            else if (item == DUPLICATES || item == CLEANER || item == APPS) {
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
                if (item == CLEANER) host.cleaner(); else if (item == APPS) host.apps(); else host.duplicates();
                sheet.dismiss();
            }
            else if (!selection.isEmpty()) toggle(item);
            else activate(item, false);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            Object item = rows.get(position).item;
            if (!(item instanceof SizeTree.Folder) && !(item instanceof FileEntry)) return false;
            actions(item, view);
            return true;
        });
        sheet.content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        selectionBar = new LinearLayout(activity);
        selectionBar.setGravity(Gravity.CENTER_VERTICAL);
        selectionBar.setBackground(AppSheet.shape(theme.container, dp(24)));
        selectionBar.setPaddingRelative(dp(2), 0, dp(2), 0);
        selectionBar.addView(icon(R.drawable.ic_close, R.string.home_clear_selection, this::clearSelection));
        selectionLabel = text(14, theme.ink, R.font.inter_medium);
        selectionBar.addView(selectionLabel, new LinearLayout.LayoutParams(0, -2, 1));
        shareButton = icon(R.drawable.ic_share, R.string.menu_share, () -> host.share(chosen()));
        selectionBar.addView(shareButton);
        selectionBar.addView(icon(R.drawable.ic_copy, R.string.menu_copy, () -> clip(chosen(), false)));
        selectionBar.addView(icon(R.drawable.ic_cut, R.string.menu_move, () -> clip(chosen(), true)));
        selectionBar.addView(icon(R.drawable.ic_delete, R.string.menu_delete, () -> delete(chosen())));
        selectionBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams barPlace = new LinearLayout.LayoutParams(-1, dp(52));
        barPlace.topMargin = dp(6);
        sheet.content.addView(selectionBar, barPlace);

        sheet.setBackNavigation(this::back);
        sheet.setOnDismissListener(ignored -> close());
        showMap();
        load();
    }
    private String openAt;

    private ListView list() { return list; }
    private int dp(float value) { return sheet.dp(value); }

    // ---- Data ----

    private interface Work { void run(java.util.function.BooleanSupplier cancelled) throws Exception; }
    private void submit(Work work) {
        final int mine = ++run;
        if (task != null) task.cancel(true);
        task = worker.submit(() -> {
            try { work.run(() -> closed || run != mine || Thread.currentThread().isInterrupted()); }
            catch (Exception | OutOfMemoryError stopped) {
                if (!closed && run == mine) ui.post(() -> { if (!closed && run == mine && all == null) missing(); });
            }
        });
    }
    private void post(java.util.function.BooleanSupplier cancelled, Runnable action) {
        ui.post(() -> { if (!cancelled.getAsBoolean()) action.run(); });
    }

    private void load() {
        final String place = volume;
        final Set<String> without = new HashSet<>(gone);
        final int wanted = type;
        final String only = ending;
        final int kind = tip;
        final long now = System.currentTimeMillis();
        submit(cancelled -> {
            List<FileEntry> known = index.reviewFiles(cancelled);
            if (known == null) { post(cancelled, this::missing); return; }
            SizeTree whole;
            synchronized (StorageExplorer.class) {
                whole = keptFor == known && place.equals(keptVolume) && without.isEmpty() ? kept.get() : null;
            }
            if (whole == null) {
                whole = SizeTree.build(known, place, null, without, cancelled);
                if (without.isEmpty()) synchronized (StorageExplorer.class) {
                    keptFor = known; keptVolume = place; kept = new java.lang.ref.SoftReference<>(whole);
                }
            }
            final SizeTree tree = whole;
            final SizeTree part = wanted == FileTypeTabs.ALL && only == null && kind < 0 ? whole
                    : SizeTree.build(known, place, file -> (wanted == FileTypeTabs.ALL || FileTypes.category(file) == wanted)
                            && (only == null || SizeTree.ending(file.name).equals(only)) && (kind < 0 || SizeTree.Tip.fits(kind, file, now)), without, cancelled);
            post(cancelled, () -> {
                all = tree;
                shown = part;
                busy.setVisibility(View.GONE);
                build.setVisibility(View.GONE);
                go(openAt != null ? openAt : folder == null ? place : folder.path, false);
                openAt = null;
            });
        });
    }

    private boolean asked;
    private void missing() {
        // The first look builds it by itself; the button is only for when that did not work.
        if (!asked) {
            asked = true;
            notice.setText(R.string.map_reading);
            notice.setVisibility(View.VISIBLE);
            busy.setVisibility(View.VISIBLE);
            list.setVisibility(View.GONE);
            map.setVisibility(View.GONE);
            if (!index.getState().scanning) index.refresh();
            ui.postDelayed(new Runnable() {
                int quiet;
                @Override public void run() {
                    if (closed || all != null) return;
                    FileIndex.State state = index.getState();
                    quiet = state.scanning ? 0 : quiet + 1;
                    // As soon as there is a list it is shown; what still follows only refines it.
                    if (quiet >= 2 && state.loaded || quiet > 20) { load(); return; }
                    ui.postDelayed(this, 300);
                }
            }, 300);
            return;
        }
        busy.setVisibility(View.GONE);
        notice.setText(R.string.explorer_no_index);
        notice.setVisibility(View.VISIBLE);
        build.setVisibility(View.VISIBLE);
        list.setVisibility(View.GONE);
        map.setVisibility(View.GONE);
    }

    /** Asks the index to catch up, then shows the new sizes. */
    private void update() {
        final List<FileEntry> before = index.getState().entries;
        index.refresh();
        refresh.setEnabled(false);
        refresh.setAlpha(.4f);
        build.setVisibility(View.GONE);
        total.setText(R.string.explorer_updating);
        ui.postDelayed(new Runnable() {
            int quiet, waited;
            @Override public void run() {
                if (closed) return;
                FileIndex.State state = index.getState();
                quiet = state.scanning || state.updating || index.hasPendingWork() && waited++ < 20 ? 0 : quiet + 1;
                if (quiet < 3) { ui.postDelayed(this, 300); return; }
                refresh.setEnabled(true);
                refresh.setAlpha(1);
                // A newer index already leaves out what was removed here.
                if (state.entries != before) gone.clear();
                load();
            }
        }, 500);
    }

    private void filter() {
        preview.hide();
        showMap();
        load();
    }

    private void only(SizeTree.Tip chosen) {
        tip = chosen.kind;
        ending = null;
        type = FileTypeTabs.ALL;
        tab = LARGEST;
        TouchFeedback.play(list, TouchFeedback.Cue.TAP);
        filter();
    }
    /** Takes the whole list, or lets go of it when it is already taken. */
    private void selectEverything() {
        boolean all = true;
        for (Row row : rows) all &= isSelected(row.item);
        for (Row row : rows) if (all) selection.remove(SizeTree.path(row.item)); else if (!isSelected(row.item)) selection.put(SizeTree.path(row.item), row.item);
        TouchFeedback.play(everything, TouchFeedback.Cue.TAP);
        selectionChanged();
    }
    private void leaveFilter() {
        if (tip >= 0) tab = FREE;
        ending = null; tip = -1;
        filter();
    }

    private void only(SizeTree.Ending chosen) {
        ending = chosen.name;
        tip = -1;
        tab = LARGEST;
        filter();
    }

    private void go(String path, boolean animate) {
        if (shown == null) return;
        folder = shown.at(path);
        preview.hide();
        showMap();
        map.show(folder, animate);
        trail.show(volumes.get(volume), volume, folder.path);
        total.setText(activity.getString(R.string.explorer_total, MainActivity.size(folder.bytes), count(folder.files)));
        showFree();
        contents = null;
        final SizeTree.Folder inside = folder, whole = all.at(folder.path);
        render(true);
        submit(cancelled -> {
            SizeTree.Contents found = SizeTree.Contents.of(whole, inside, System.currentTimeMillis(), cancelled);
            post(cancelled, () -> {
                contents = found;
                types.set(found.types);
                types.show(type);
                if (tab != TREE) render(false);
            });
        });
    }

    private void showFree() {
        if (ending != null || tip >= 0) {
            free.setText((tip >= 0 ? activity.getString(TIP_NAMES[tip]) : activity.getString(R.string.explorer_only_ending, ending.isEmpty() ? "–" : ending)) + "  ✕");
            free.setContentDescription(activity.getString(R.string.explorer_clear_filter));
            free.setMinHeight(dp(40));
            free.setGravity(Gravity.CENTER_VERTICAL);
            free.setTextColor(theme.accent);
            free.setOnClickListener(view -> leaveFilter());
            return;
        }
        free.setOnClickListener(null);
        free.setClickable(false);
        free.setMinHeight(0);
        free.setContentDescription(null);
        free.setTextColor(theme.muted);
        try {
            android.os.StatFs space = new android.os.StatFs(volume);
            free.setText(activity.getString(R.string.explorer_free, MainActivity.size(space.getAvailableBytes()),
                    MainActivity.size(space.getTotalBytes())));
        } catch (IllegalArgumentException unavailable) { free.setText(""); }
    }

    // ---- List ----

    private Comparator<Object> comparator() {
        switch (order) {
            case BY_NEW: return (a, b) -> Long.compare(SizeTree.modified(b), SizeTree.modified(a));
            case BY_OLD: return (a, b) -> Long.compare(SizeTree.modified(a), SizeTree.modified(b));
            case BY_NAME: return (a, b) -> SizeTree.name(a).compareToIgnoreCase(SizeTree.name(b));
            case BY_COUNT: return (a, b) -> Integer.compare(files(b), files(a));
            default: return SizeTree.LARGEST;
        }
    }
    private static int files(Object item) { return item instanceof SizeTree.Folder ? ((SizeTree.Folder) item).files : 1; }

    private void render(boolean fromTop) {
        for (int i = 0; i < tabs.length; i++) {
            boolean on = i == tab;
            tabs[i].setSelected(on);
            tabs[i].setTextColor(on ? theme.ink : theme.muted);
            tabs[i].setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),
                    on ? AppSheet.shape(theme.selected, dp(14)) : null, AppSheet.shape(-1, dp(14))));
        }
        rows.clear();
        if (folder != null) {
            if (tab == TREE) add(folder, 0);
            else if (tab == FREE) {
                if (contents != null) {
                    for (SizeTree.Tip kind : contents.tips) rows.add(new Row(kind, 0, folder.bytes));
                    long used = folder.parent == null ? used() : 0;
                    // The index holds files; the rest of what is used belongs to apps and Android itself.
                    if (used > all.root.bytes) rows.add(0, new Row(APPS, 0, used));
                    if (folder.parent == null) { rows.add(new Row(DUPLICATES, 0, 0)); rows.add(new Row(CLEANER, 0, 0)); }
                }
            }
            else if (contents != null && tab == LARGEST) {
                List<Object> found = new ArrayList<>(contents.largest);
                if (order != BY_SIZE) found.sort(comparator());
                for (Object file : found) rows.add(new Row(file, 0, folder.bytes));
            } else if (contents != null) {
                List<SizeTree.Ending> found = new ArrayList<>(contents.endings);
                if (order == BY_NAME) found.sort((a, b) -> a.name.compareTo(b.name));
                if (order == BY_COUNT) found.sort((a, b) -> Integer.compare(b.files, a.files));
                for (SizeTree.Ending kind : found) rows.add(new Row(kind, 0, folder.bytes));
            }
        }
        boolean waiting = tab != TREE && contents == null;
        notice.setText(R.string.explorer_empty);
        notice.setVisibility(rows.isEmpty() && !waiting && folder != null ? View.VISIBLE : View.GONE);
        list.setVisibility(View.VISIBLE);
        everything.setVisibility(tab == LARGEST && (tip >= 0 || ending != null) && !rows.isEmpty() ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
        if (fromTop) list.setSelection(0);
    }

    private long used() {
        if (!volume.equals(android.os.Environment.getExternalStorageDirectory().getAbsolutePath())) return 0;
        try { android.os.StatFs space = new android.os.StatFs(volume); return space.getTotalBytes() - space.getAvailableBytes(); }
        catch (IllegalArgumentException unavailable) { return 0; }
    }
    private void add(SizeTree.Folder holder, int depth) {
        List<Object> items = holder.items;
        if (order != BY_SIZE) { items = new ArrayList<>(items); items.sort(comparator()); }
        for (Object item : items) {
            rows.add(new Row(item, depth, holder.bytes));
            if (item instanceof SizeTree.Folder && expanded.contains(((SizeTree.Folder) item).path)) add((SizeTree.Folder) item, depth + 1);
        }
    }

    private int position(FileEntry entry) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).item == entry) return i;
        return -1;
    }

    private void activate(Object item, boolean fromMap) {
        if (item instanceof SizeTree.Folder) {
            if (item == folder) return;
            TouchFeedback.play(list, TouchFeedback.Cue.TAP);
            go(((SizeTree.Folder) item).path, fromMap);
            return;
        }
        FileEntry file = (FileEntry) item;
        // From the map the file's own row may be elsewhere, so the list follows it.
        if (position(file) < 0) {
            for (String up = file.parent; up.length() > folder.path.length(); up = up.substring(0, up.lastIndexOf('/'))) expanded.add(up);
            tab = TREE;
            render(false);
        }
        map.setVisibility(View.GONE);
        preview.show(file);
        int at = position(file);
        if (at >= 0 && (fromMap || at < list.getFirstVisiblePosition() || at > list.getLastVisiblePosition())) list.setSelection(Math.max(0, at - 1));
        adapter.notifyDataSetChanged();
        list.post(this::restoreMap);
    }

    private void toggleMap() {
        if (preview.isOpen()) { preview.hide(); mapHidden = false; } else mapHidden = !mapHidden;
        activity.getSharedPreferences("ui", 0).edit().putBoolean("explorerMapHidden", mapHidden).apply();
        showMap();
    }
    private void showMap() {
        map.setVisibility(mapHidden || preview.isOpen() ? View.GONE : View.VISIBLE);
        mapToggle.setAlpha(mapHidden ? .55f : 1);
        String label = activity.getString(mapHidden ? R.string.explorer_show_map : R.string.explorer_hide_map);
        mapToggle.setContentDescription(label);
        mapToggle.setTooltipText(label);
    }
    /** The preview takes the map's place, and gives it back when it is closed from its own button. */
    private void restoreMap() {
        preview.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (preview.isOpen()) return;
                preview.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                if (!closed) { showMap(); adapter.notifyDataSetChanged(); }
            }
        });
    }

    private boolean back() {
        if (preview.isOpen()) { preview.hide(); showMap(); adapter.notifyDataSetChanged(); return true; }
        if (!selection.isEmpty()) { clearSelection(); return true; }
        if (tip >= 0 || ending != null) { leaveFilter(); return true; }
        if (folder != null && folder.parent != null) { go(folder.parent.path, false); return true; }
        return false;
    }

    // ---- Selection ----

    private boolean isSelected(Object item) {
        if (selection.isEmpty()) return false;
        String path = SizeTree.path(item);
        return selection.containsKey(path) || coveredBy(path) != null;
    }
    private String coveredBy(String path) {
        for (int slash = path.lastIndexOf('/'); slash > 0; slash = path.lastIndexOf('/', slash - 1)) {
            String up = path.substring(0, slash);
            if (selection.containsKey(up)) return up;
        }
        return null;
    }
    private void toggle(Object item) {
        String path = SizeTree.path(item), cover = coveredBy(path);
        if (cover != null) selection.remove(cover);
        else if (selection.remove(path) == null) {
            if (item instanceof SizeTree.Folder) selection.keySet().removeIf(other -> other.startsWith(path + "/"));
            selection.put(path, item);
        }
        list.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        selectionChanged();
    }
    private void clearSelection() { selection.clear(); selectionChanged(); }
    private void selectionChanged() {
        long bytes = 0;
        boolean folders = false;
        for (Object item : selection.values()) {
            bytes = StorageMapData.sum(bytes, SizeTree.bytes(item));
            folders |= item instanceof SizeTree.Folder;
        }
        selectionBar.setVisibility(selection.isEmpty() ? View.GONE : View.VISIBLE);
        selectionLabel.setText(activity.getString(R.string.explorer_selected,
                java.text.NumberFormat.getInstance().format(selection.size()), MainActivity.size(bytes)));
        shareButton.setVisibility(folders ? View.GONE : View.VISIBLE);
        preview.refresh();
        map.invalidate();
        adapter.notifyDataSetChanged();
    }
    private static FileEntry entry(Object item) {
        return item instanceof SizeTree.Folder ? ((SizeTree.Folder) item).entry() : (FileEntry) item;
    }
    private List<FileEntry> chosen() {
        List<FileEntry> result = new ArrayList<>();
        for (Object item : selection.values()) result.add(entry(item));
        return result;
    }
    private void clip(List<FileEntry> entries, boolean move) {
        host.clip(entries, move);
        sheet.dismiss();
    }

    private void delete(List<FileEntry> entries) {
        FileDeletion.confirm(activity, entries, index.isRootEnabled(), files, () -> {}, () -> !closed, (paths, state) -> ui.post(() -> {
            if (closed || paths.isEmpty()) return;
            gone.addAll(paths);
            for (String path : paths) selection.remove(path);
            if (preview.current() != null && paths.contains(preview.current().path())) preview.hide();
            TouchFeedback.play(list, TouchFeedback.Cue.DONE);
            selectionChanged();
            load();
        }));
    }

    // ---- Menus ----

    private void present(View anchor, Menu model, String title, int columns, java.util.function.Consumer<String> action) {
        if (menu != null) menu.dismiss();
        menu = new MenuDialog(activity, theme, anchor, model, title, columns, action);
        if (columns > 2) menu.tiles();
        menu.show();
    }

    private void actions(Object item, View anchor) {
        if (item == folder && folder.parent == null) return;
        FileEntry entry = entry(item);
        String select = activity.getString(isSelected(item) ? R.string.explorer_deselect : R.string.explorer_select);
        String inFiles = activity.getString(R.string.explorer_open_in_files);
        Menu model = theme.popup(activity, anchor).getMenu();
        model.add("Open").setIcon(entry.directory ? R.drawable.ic_folder : R.drawable.ic_file);
        model.add(select).setIcon(R.drawable.ic_select);
        if (!entry.directory) model.add("Share").setIcon(R.drawable.ic_share);
        model.add(inFiles).setIcon(R.drawable.ic_file_manager_outline);
        model.add("Copy").setIcon(R.drawable.ic_copy);
        model.add("Move").setIcon(R.drawable.ic_cut);
        model.add("Copy path").setIcon(R.drawable.ic_copy);
        model.add("Properties").setIcon(R.drawable.ic_document);
        model.add("Delete").setIcon(R.drawable.ic_delete);
        present(anchor, model, entry.name, 4, value -> {
            List<FileEntry> one = Collections.singletonList(entry);
            if (value.equals(select)) { toggle(item); return; }
            if (value.equals(inFiles)) {
                sheet.dismiss();
                if (entry.directory) host.openFolder(entry.path()); else host.reveal(entry.path());
                return;
            }
            switch (value) {
                case "Open": if (entry.directory) go(entry.path(), false); else host.open(entry); break;
                case "Share": host.share(one); break;
                case "Copy": clip(one, false); break;
                case "Move": clip(one, true); break;
                case "Copy path": host.copyPath(entry.path()); break;
                case "Properties": host.properties(entry); break;
                case "Delete": delete(one); break;
                default: break;
            }
        });
    }

    private void chooseOrder() {
        int[] names = {R.string.explorer_sort_size, R.string.explorer_sort_new, R.string.explorer_sort_old,
                R.string.explorer_sort_name, R.string.explorer_sort_count};
        Menu model = theme.popup(activity, refresh).getMenu();
        for (int i = 0; i < names.length; i++) model.add(activity.getString(names[i])).setIcon(R.drawable.ic_sort).setCheckable(true).setChecked(order == i);
        present(refresh, model, activity.getString(R.string.explorer_sort), 1, value -> {
            for (int i = 0; i < names.length; i++) if (value.equals(activity.getString(names[i]))) order = i;
            render(true);
        });
    }

    private void chooseVolume() {
        if (volumes.size() < 2) return;
        Menu model = theme.popup(activity, trail).getMenu();
        for (Map.Entry<String, String> choice : volumes.entrySet())
            model.add(choice.getValue()).setIcon(R.drawable.ic_widget_storage).setCheckable(true).setChecked(choice.getKey().equals(volume));
        present(trail, model, activity.getString(R.string.explorer_choose_storage), 1, value -> {
            for (Map.Entry<String, String> choice : volumes.entrySet()) if (choice.getValue().equals(value)) volume = choice.getKey();
            clearSelection();
            openAt = volume;
            load();
        });
    }

    private void close() {
        closed = true;
        run++;
        if (menu != null) menu.dismiss();
        preview.release();
        thumbnails.close();
        worker.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }

    // ---- Views ----

    private String count(int files) {
        return activity.getResources().getQuantityString(R.plurals.cleaner_file_count, files, java.text.NumberFormat.getInstance().format(files));
    }
    private TextView text(int size, int color, int font) {
        TextView view = new TextView(activity);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(activity.getResources().getFont(font));
        view.setSingleLine();
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setIncludeFontPadding(false);
        return view;
    }
    private ImageButton icon(int resource, int label, Runnable action) {
        ImageButton button = new ImageButton(activity);
        button.setImageResource(resource);
        IconShape.tonal(button, theme, resource);
        button.setPadding(dp(14), dp(14), dp(14), dp(14));
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setContentDescription(activity.getString(label));
        button.setTooltipText(activity.getString(label));
        button.setOnClickListener(view -> action.run());
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        return button;
    }

    /** The share of the folder around it, in the colour of what it is. */
    private static final class ShareBar extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float share;
        private int color, track;
        ShareBar(Activity activity) { super(activity); setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }
        void set(float share, int color, int track) { this.share = share; this.color = color; this.track = track; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            float height = getHeight(), round = height / 2, width = Math.max(height, getWidth() * Math.min(1, share));
            paint.setColor(track);
            canvas.drawRoundRect(0, 0, getWidth(), height, round, round, paint);
            paint.setColor(color);
            if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) canvas.drawRoundRect(getWidth() - width, 0, getWidth(), height, round, round, paint);
            else canvas.drawRoundRect(0, 0, width, height, round, round, paint);
        }
    }

    private final class Holder {
        final LinearLayout view = new LinearLayout(activity);
        final ImageButton chevron = new ImageButton(activity);
        final ImageView glyph = new ImageView(activity);
        final TextView name = text(15, theme.ink, R.font.inter_medium), size = text(14, theme.ink, R.font.inter_semibold);
        final TextView facts = text(12, theme.muted, R.font.inter), part = text(12, theme.muted, R.font.inter);
        final ShareBar bar = new ShareBar(activity);
        final CheckBox check = new Controls.Tick(activity);

        Holder() {
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setMinimumHeight(dp(62));
            chevron.setImageResource(R.drawable.ic_chevron_right);
            chevron.setImageTintList(ColorStateList.valueOf(theme.muted));
            chevron.setBackground(null);
            chevron.setPadding(dp(8), dp(12), dp(8), dp(12));
            chevron.setScaleType(ImageView.ScaleType.FIT_CENTER);
            chevron.setFocusable(false);
            view.addView(chevron, new LinearLayout.LayoutParams(dp(36), dp(48)));
            glyph.setScaleType(ImageView.ScaleType.CENTER_CROP);
            glyph.setClipToOutline(true);
            view.addView(glyph, new LinearLayout.LayoutParams(dp(30), dp(30)));
            LinearLayout words = new LinearLayout(activity);
            words.setOrientation(LinearLayout.VERTICAL);
            words.setPaddingRelative(dp(10), dp(7), dp(4), dp(7));
            words.addView(line(name, size));
            LinearLayout.LayoutParams barPlace = new LinearLayout.LayoutParams(-1, dp(4));
            barPlace.setMargins(0, dp(6), 0, dp(5));
            words.addView(bar, barPlace);
            words.addView(line(facts, part));
            view.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            check.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked}, new int[0]},
                    new int[]{theme.accent, theme.muted}));
            check.setFocusable(false);
            view.addView(check, new LinearLayout.LayoutParams(dp(44), dp(48)));
        }
        private LinearLayout line(TextView start, TextView end) {
            LinearLayout line = new LinearLayout(activity);
            line.addView(start, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-2, -2);
            place.setMarginStart(dp(8));
            line.addView(end, place);
            return line;
        }

        private void bindTip(Row row, SizeTree.Tip tip) {
            view.setPaddingRelative(dp(8), 0, dp(12), 0);
            chevron.setVisibility(View.GONE);
            check.setVisibility(View.GONE);
            view.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line), null, AppSheet.shape(-1, dp(14))));
            thumbnails.clearBinding(glyph);
            glyph.setImageTintList(null);
            glyph.setOutlineProvider(android.view.ViewOutlineProvider.BOUNDS);
            int icon = tip != null ? TIP_ICONS[tip.kind] : row.item == DUPLICATES ? R.drawable.ic_duplicate_finder : row.item == APPS ? R.drawable.ic_type_app : R.drawable.ic_cleaner;
            glyph.setImageDrawable(IconShape.of(activity, theme, icon, 30));
            if (row.item == APPS) {
                long bytes = row.whole - all.root.bytes;
                name.setText(R.string.map_apps);
                facts.setText(R.string.map_apps_hint);
                size.setText(MainActivity.size(bytes));
                part.setText(String.format(java.util.Locale.getDefault(), "%.1f%%", bytes * 100.0 / row.whole));
                bar.set(bytes / (float) row.whole, IconShape.solid(theme, IconShape.tone(activity, icon)), theme.container);
                for (View shown : new View[]{size, part, bar}) shown.setVisibility(View.VISIBLE);
                return;
            }
            if (tip == null) {
                name.setText(row.item == DUPLICATES ? R.string.home_duplicate_finder : R.string.home_cleaner);
                facts.setText(row.item == DUPLICATES ? R.string.tip_duplicates_hint : R.string.tip_cleaner_hint);
                return;
            }
            name.setText(TIP_NAMES[tip.kind]);
            facts.setText(count(tip.files));
            size.setText(MainActivity.size(tip.bytes));
            double share = row.whole <= 0 ? 0 : tip.bytes / (double) row.whole;
            part.setText(share > 0 && share < .001 ? "<0.1%" : String.format(java.util.Locale.getDefault(), "%.1f%%", share * 100));
            bar.set((float) share, IconShape.solid(theme, IconShape.tone(activity, icon)), theme.container);
        }

        void bind(Row row) {
            Object item = row.item;
            boolean tipped = item instanceof SizeTree.Tip, link = item == DUPLICATES || item == CLEANER || item == APPS;
            size.setVisibility(link ? View.GONE : View.VISIBLE);
            part.setVisibility(link ? View.GONE : View.VISIBLE);
            bar.setVisibility(link ? View.GONE : View.VISIBLE);
            if (tipped || link) { bindTip(row, tipped ? (SizeTree.Tip) item : null); return; }
            boolean kind = item instanceof SizeTree.Ending, holder = item instanceof SizeTree.Folder;
            long bytes = kind ? ((SizeTree.Ending) item).bytes : SizeTree.bytes(item);
            int category = kind ? ((SizeTree.Ending) item).category : holder ? 2 : FileTypes.category((FileEntry) item);
            view.setPaddingRelative(tab == TREE ? Math.min(row.depth, 8) * dp(16) : dp(8), 0, 0, 0);
            chevron.setVisibility(tab != TREE ? View.GONE : holder ? View.VISIBLE : View.INVISIBLE);
            boolean picked = !kind && isSelected(item);
            FileEntry viewing = preview.current();
            view.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),
                    picked || item == viewing ? AppSheet.shape(theme.selected, dp(14)) : null, AppSheet.shape(-1, dp(14))));
            size.setText(MainActivity.size(bytes));
            double share = row.whole <= 0 ? 0 : bytes / (double) row.whole;
            part.setText(share > 0 && share < .001 ? "<0.1%" : String.format(java.util.Locale.getDefault(), "%.1f%%", share * 100));
            bar.set((float) share, holder ? theme.accent : SizeMapView.color(theme, category), theme.container);
            thumbnails.clearBinding(glyph);
            glyph.setImageTintList(null);
            glyph.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View seen, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, seen.getWidth(), seen.getHeight(), dp(6));
                }
            });
            if (kind) {
                SizeTree.Ending ending = (SizeTree.Ending) item;
                name.setText(ending.name.isEmpty() ? activity.getString(R.string.explorer_no_ending)
                        : activity.getString(R.string.explorer_ending, ending.name));
                facts.setText(count(ending.files));
                glyph.setImageResource(FileTypes.icon(category, ending.name));
                glyph.setImageTintList(ColorStateList.valueOf(SizeMapView.color(theme, category)));
            } else {
                name.setText(SizeTree.name(item));
                String when = SizeTree.modified(item) <= 0 ? "" : android.text.format.DateFormat.getMediumDateFormat(activity)
                        .format(new java.util.Date(SizeTree.modified(item)));
                String first = holder ? count(((SizeTree.Folder) item).files) : tab == LARGEST ? place(((FileEntry) item).parent) : when;
                facts.setText(first.equals(when) || when.isEmpty() ? first : activity.getString(R.string.explorer_row, first, when));
                if (holder) {
                    glyph.setImageDrawable(IconShape.of(activity, theme, R.drawable.ic_folder, 30));
                    boolean open = expanded.contains(SizeTree.path(item));
                    chevron.setRotation(open ? 90 : view.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL ? 180 : 0);
                    chevron.setContentDescription(activity.getString(open ? R.string.explorer_collapse : R.string.explorer_expand, SizeTree.name(item)));
                    chevron.setOnClickListener(tapped -> {
                        String path = SizeTree.path(item);
                        if (!expanded.remove(path)) expanded.add(path);
                        TouchFeedback.play(tapped, TouchFeedback.Cue.TAP);
                        render(false);
                    });
                } else {
                    FileEntry file = (FileEntry) item;
                    glyph.setImageResource(FileTypes.icon(category, SizeTree.ending(file.name)));
                    if (category == 6 || category == 7) thumbnails.bind(glyph, file, dp(30), index.isRootEnabled());
                    else glyph.setImageTintList(ColorStateList.valueOf(SizeMapView.color(theme, category)));
                }
            }
            check.setVisibility(kind ? View.GONE : View.VISIBLE);
            if (!kind) {
                check.setOnClickListener(null);
                check.setChecked(picked);
                check.setContentDescription(activity.getString(picked ? R.string.cleaner_review_deselect_item
                        : R.string.cleaner_review_select_item, SizeTree.name(item)));
                check.setOnClickListener(tapped -> toggle(item));
            }
        }
    }

    private String place(String parent) {
        String inside = parent.length() > folder.path.length() ? parent.substring(folder.path.length() + 1) : folder.name;
        return folder.parent == null && parent.equals(folder.path) ? volumes.get(volume) : inside.replace("/", " / ");
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Holder holder = recycled == null ? new Holder() : (Holder) recycled.getTag();
            holder.view.setTag(holder);
            holder.bind(rows.get(position));
            return holder.view;
        }
    }
}
