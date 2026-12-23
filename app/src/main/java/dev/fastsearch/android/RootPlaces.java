package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** The folders people root a phone for: every app's own data, Termux, containers, and the system. Only what exists is offered. */
final class RootPlaces {
    static final String TERMUX = "/data/data/com.termux/files";
    static final String SHARED = Environment.getExternalStorageDirectory().getAbsolutePath();
    private static final String DISTROS = TERMUX + "/usr/var/lib/proot-distro/installed-rootfs";

    private final Activity activity;
    private final Consumer<String> open;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(2, task -> { Thread t = new Thread(task, "root-places"); t.setDaemon(true); return t; });

    /** Coming back from a folder shows the page where it was left. */
    static boolean back;
    private static int leftAt;

    private RootPlaces(Activity activity, Consumer<String> open) { this.activity = activity; this.open = open; }

    static AppSheet page(Activity activity, Runnable again, Consumer<String> open) {
        RootPlaces places = new RootPlaces(activity, open);
        places.again = again;
        return places.home();
    }
    private Runnable again = () -> {};

    void ask(String command, Consumer<List<String>> answer) {
        run(() -> { List<String> lines = root(command); ui.post(() -> { if (!activity.isDestroyed()) answer.accept(lines); }); });
    }
    void work(Runnable task) { run(task); }
    static EditText search(Activity activity, AppSheet sheet, ToolScreenStyle style, int hint) {
        EditText search = new Controls.Field(activity);
        search.setHint(hint);
        search.setSingleLine();
        search.setTextSize(16);
        search.setTextColor(sheet.theme.ink);
        search.setHintTextColor(sheet.theme.muted);
        search.setBackground(AppSheet.shape(sheet.theme.card, style.dp(26)));
        search.setPaddingRelative(style.dp(18), 0, style.dp(18), 0);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, style.dp(52));
        bar.bottomMargin = style.dp(8);
        sheet.content.addView(search, bar);
        return search;
    }

    private AppSheet home() {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.home_root), true);
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        RootWorkspace workspace = new RootWorkspace(activity, this);
        LinearLayout page = style.column();
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(page);
        int wanted = back ? leftAt : 0;
        back = false;
        leftAt = 0;
        scroll.setOnScrollChangeListener((view, x, y, oldX, oldY) -> leftAt = y);
        sheet.content.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout state0 = style.row();
        style.inset(state0, 18, 18);
        state0.setBackground(AppSheet.shape(IconShape.card(sheet.theme, IconShape.tone(activity, R.drawable.ic_root)), style.dp(30)));
        LinearLayout.LayoutParams markPlace = new LinearLayout.LayoutParams(style.dp(60), style.dp(60));
        markPlace.setMarginEnd(style.dp(16));
        state0.addView(style.shape(IconShape.of(activity, sheet.theme, R.drawable.ic_root, 60)), markPlace);
        LinearLayout words = style.column();
        TextView name = style.title(activity.getString(R.string.root_looking), 20), detail = style.text("", 13, sheet.theme.muted);
        name.setMaxLines(2);
        words.addView(name);
        words.addView(detail);
        state0.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(state0, new LinearLayout.LayoutParams(-1, -2));
        workspace.state(name, detail);
        GridLayout work = group(style, sheet.theme, page, R.string.root_group_work);
        add(work, style.tile(R.drawable.ic_app, activity.getString(R.string.root_apps), this::apps));
        add(work, style.tile(R.drawable.ic_terminal_prompt, activity.getString(R.string.term_title), () -> activity.startActivity(TerminalWorkbenchActivity.at(activity, "/"))));
        add(work, style.tile(R.drawable.ic_widgets, activity.getString(R.string.root_modules), workspace::modules));
        add(work, style.tile(R.drawable.ic_document, activity.getString(R.string.root_logs), () -> workspace.lines(R.string.root_logs, "logcat -d -v threadtime -t 1500 '*:I'", true)));
        add(work, style.tile(R.drawable.ic_options, activity.getString(R.string.root_properties), () -> workspace.lines(R.string.root_properties, "getprop | sort", false)));
        add(work, style.tile(R.drawable.ic_refresh, activity.getString(R.string.root_restart), workspace::restart));
        LinearLayout found = style.column();
        page.addView(found, new LinearLayout.LayoutParams(-1, -2));
        TextView state = style.text(activity.getString(R.string.root_looking), 13, sheet.theme.muted);
        style.inset(state, 8, 14);
        found.addView(state);
        String[][] known = {
                {"/data/data", "/data/app", SHARED + "/Android/data", SHARED + "/Android/media", SHARED + "/Android/obb"},
                {TERMUX + "/home", TERMUX + "/usr"},
                {"/", "/system", "/vendor", "/data/adb/modules", "/data/local/tmp", "/system/etc/hosts"}};
        int[][] names = {
                {R.string.root_data, R.string.root_installed, R.string.root_files, R.string.root_media, R.string.root_obb},
                {R.string.root_home, R.string.root_packages},
                {R.string.home_device_root, R.string.root_system, R.string.root_vendor, R.string.root_modules, R.string.root_temp, R.string.root_hosts}};
        int[][] icons = {
                {R.drawable.ic_container, R.drawable.ic_type_apk, R.drawable.ic_folder, R.drawable.ic_photo, R.drawable.ic_archive},
                {R.drawable.ic_terminal_prompt, R.drawable.ic_type_code},
                {R.drawable.ic_root, R.drawable.ic_device_info, R.drawable.ic_settings_index, R.drawable.ic_widgets, R.drawable.ic_history, R.drawable.ic_navigation_globe}};
        int[] groups = {R.string.root_group_apps, R.string.root_group_termux, R.string.root_group_system};
        run(() -> {
            StringBuilder ask = new StringBuilder("for p in");
            for (String[] group : known) for (String path : group) ask.append(' ').append(ShellSession.quote(path));
            // Work profiles and cloned apps live beside user 0; Linux systems live inside Termux or beside the app data.
            ask.append(" /data/user/[1-9]* ").append(DISTROS).append("/* /data/local/nhsystem/*; do [ -e \"$p\" ] && echo \"$p\"; done");
            List<String> lines = root(ask.toString());
            ui.post(() -> {
                if (!sheet.isShowing()) return;
                found.removeAllViews();
                if (lines == null) {
                    // Without root only the terminal can do anything, so nothing else is offered.
                    for (int i = work.getChildCount() - 1; i >= 0; i--) if (i != 1) work.removeViewAt(i);
                    style.add(found, style.button(activity.getString(R.string.root_try_again), true, () -> { sheet.dismiss(); again.run(); }), 14);
                    return;
                }
                Set<String> there = new LinkedHashSet<>(lines);
                for (int g = 0; g < known.length; g++) {
                    GridLayout grid = null;
                    for (int i = 0; i < known[g].length; i++) {
                        if (!there.remove(known[g][i])) continue;
                        if (grid == null) grid = group(style, sheet.theme, found, groups[g]);
                        String path = known[g][i];
                        add(grid, style.tile(icons[g][i], activity.getString(names[g][i]), () -> go(sheet, path)));
                    }
                    if (g == 1 && grid != null) add(grid, style.tile(R.drawable.ic_play, activity.getString(R.string.term_title), () -> {
                        activity.startActivity(TerminalWorkbenchActivity.at(activity, TERMUX + "/home"));
                    }));
                }
                GridLayout grid = null;
                for (String path : there) {
                    if (!path.startsWith("/")) continue;
                    if (grid == null) grid = group(style, sheet.theme, found, R.string.root_group_containers);
                    String box = new File(path).getName();
                    add(grid, style.tile(R.drawable.ic_container, path.startsWith("/data/user/") ? activity.getString(R.string.root_profile, box) : box, () -> go(sheet, path)));
                }
                if (wanted > 0) scroll.post(() -> scroll.scrollTo(0, wanted));
            });
        });
        homeSheet = sheet;
        return sheet;
    }

    GridLayout group(ToolScreenStyle style, UiTheme theme, LinearLayout into, int title) {
        TextView heading = style.title(activity.getString(title), 13);
        heading.setTextColor(theme.muted);
        heading.setPaddingRelative(style.dp(6), style.dp(16), 0, style.dp(4));
        into.addView(heading);
        GridLayout grid = new GridLayout(activity);
        grid.setColumnCount(Math.max(3, activity.getResources().getConfiguration().screenWidthDp / 130));
        into.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        return grid;
    }
    void add(GridLayout grid, View tile) {
        GridLayout.LayoutParams cell = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        int gap = Math.round(4 * activity.getResources().getDisplayMetrics().density);
        cell.width = 0;
        cell.setMargins(gap, gap, gap, gap);
        grid.addView(tile, cell);
    }
    private void go(AppSheet sheet, String path) {
        File file = new File(path);
        // A single file opens over this page; only folders have a list to show.
        if (file.isFile()) { activity.startActivity(FileViewerActivity.intent(activity, null, file.getName(), path, file.length())); return; }
        // The folder is up before this page goes, so nothing else shows between them.
        open.accept(path);
        ui.postDelayed(() -> { if (!activity.isDestroyed()) sheet.dismiss(); }, 80);
    }

    /** Every installed app by name, so nobody has to know its package to find its folder. */
    private void apps() {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.root_apps), true);
        appList = sheet;
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        EditText search = search(activity, sheet, style, R.string.root_find_app);
        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setDividerHeight(style.dp(6));
        list.setSelector(android.R.color.transparent);
        list.setVerticalScrollBarEnabled(false);
        Apps rows = new Apps(sheet, style);
        list.setAdapter(rows);
        sheet.content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { rows.filter(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        sheet.show();
        run(() -> {
            PackageManager packages = activity.getPackageManager();
            List<App> all = new ArrayList<>();
            for (ApplicationInfo info : packages.getInstalledApplications(0)) all.add(new App(info, info.loadLabel(packages).toString()));
            Collator order = Collator.getInstance();
            // Apps the owner installed come first; the system's own packages follow.
            Collections.sort(all, (a, b) -> a.system != b.system ? a.system ? 1 : -1 : order.compare(a.name, b.name));
            ui.post(() -> rows.set(all));
        });
    }

    private static final class App {
        final ApplicationInfo info;
        final String name;
        final boolean system;
        App(ApplicationInfo info, String name) {
            this.info = info;
            this.name = name;
            system = (info.flags & (ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) == ApplicationInfo.FLAG_SYSTEM;
        }
    }

    private final class Apps extends BaseAdapter {
        private final AppSheet sheet;
        private final ToolScreenStyle style;
        private final LruCache<String, Drawable> icons = new LruCache<>(120);
        private List<App> all = Collections.emptyList(), shown = all;
        private String wanted = "";
        Apps(AppSheet sheet, ToolScreenStyle style) { this.sheet = sheet; this.style = style; }
        void set(List<App> next) { all = next; filter(wanted); }
        void filter(String text) {
            wanted = text.trim().toLowerCase(Locale.getDefault());
            List<App> next = new ArrayList<>();
            for (App app : all) if (app.name.toLowerCase(Locale.getDefault()).contains(wanted) || app.info.packageName.contains(wanted)) next.add(app);
            shown = next;
            notifyDataSetChanged();
        }
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int at) { return shown.get(at); }
        @Override public long getItemId(int at) { return shown.get(at).info.packageName.hashCode(); }
        @Override public View getView(int at, View old, ViewGroup parent) {
            App app = shown.get(at);
            LinearLayout row = old instanceof LinearLayout ? (LinearLayout) old
                    : style.row(IconShape.of(activity, sheet.theme, R.drawable.ic_app, 44), " ", " ", null, () -> {});
            ImageView icon = (ImageView) row.getChildAt(0);
            LinearLayout words = (LinearLayout) row.getChildAt(1);
            ((TextView) words.getChildAt(0)).setText(app.name);
            ((TextView) words.getChildAt(1)).setText(app.info.packageName);
            row.setContentDescription(app.name);
            row.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); folders(app); });
            String key = app.info.packageName;
            icon.setTag(key);
            Drawable ready = icons.get(key);
            icon.setImageDrawable(ready);
            if (ready == null) run(() -> {
                Drawable loaded = app.info.loadIcon(activity.getPackageManager());
                ui.post(() -> { icons.put(key, loaded); if (key.equals(icon.getTag())) icon.setImageDrawable(loaded); });
            });
            return row;
        }
    }

    /** One app's folders, without the ones it never created. */
    private void folders(App app) {
        String id = app.info.packageName, install = new File(app.info.sourceDir).getParent();
        AppSheet sheet = new AppSheet(activity, app.name);
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        String[] paths = {"/data/data/" + id, SHARED + "/Android/data/" + id, SHARED + "/Android/media/" + id, SHARED + "/Android/obb/" + id, "/data/user_de/0/" + id, install};
        int[] names = {R.string.root_data, R.string.root_files, R.string.root_media, R.string.root_obb, R.string.root_device_data, R.string.root_install};
        int[] icons = {R.drawable.ic_container, R.drawable.ic_folder, R.drawable.ic_photo, R.drawable.ic_archive, R.drawable.ic_settings_index, R.drawable.ic_type_apk};
        LinearLayout list = style.column();
        sheet.content.addView(list, new LinearLayout.LayoutParams(-1, -2));
        TextView state = style.text(activity.getString(R.string.root_looking), 13, sheet.theme.muted);
        style.inset(state, 8, 14);
        list.addView(state);
        run(() -> {
            StringBuilder ask = new StringBuilder("for p in");
            for (String path : paths) ask.append(' ').append(ShellSession.quote(path));
            List<String> there = root(ask.append("; do [ -d \"$p\" ] && du -skx \"$p\"; done").toString());
            ui.post(() -> {
                if (!sheet.isShowing()) return;
                if (there == null) { state.setText(R.string.root_denied); return; }
                list.removeAllViews();
                for (int i = 0; i < paths.length; i++) for (String line : there) {
                    String[] parts = line.split("\t", 2);
                    if (parts.length < 2 || !parts[1].equals(paths[i])) continue;
                    String path = paths[i];
                    String size = MainActivity.size(Long.parseLong(parts[0].trim()) * 1024);
                    style.add(list, style.row(icons[i], activity.getString(names[i]), size, () -> { closeAll(); sheet.dismiss(); open.accept(path); }), 6);
                }
                List<String> apks = new ArrayList<>();
                apks.add(app.info.sourceDir);
                if (app.info.splitSourceDirs != null) Collections.addAll(apks, app.info.splitSourceDirs);
                new RootWorkspace(activity, this).appActions(sheet, style, list, id, app.name, app.system, app.info.enabled, apks);
                Intent details = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", id, null));
                style.add(list, style.row(R.drawable.ic_options, activity.getString(R.string.root_app_settings), null, () -> {
                    try { activity.startActivity(details); } catch (RuntimeException unavailable) { /* No settings app. */ }
                }), 6);
            });
        });
        sheet.show();
    }
    private AppSheet appList, homeSheet;
    private void closeAll() { if (appList != null) appList.dismiss(); if (homeSheet != null) homeSheet.dismiss(); }

    private void run(Runnable task) { try { worker.execute(task); } catch (RejectedExecutionException ended) { /* Closed. */ } }

    /** Null when root was refused or took too long. */
    private static List<String> root(String command) {
        Process process = null;
        try {
            process = IndexRootScanner.rootCommand(IndexRootScanner.suBinary(), command + "; echo ok").redirectErrorStream(false).start();
            process.getOutputStream().close();
            Process running = process;
            Thread limit = new Thread(() -> {
                try { if (!running.waitFor(20, TimeUnit.SECONDS)) running.destroy(); } catch (InterruptedException ended) { running.destroy(); }
            }, "root-places-limit");
            limit.setDaemon(true);
            limit.start();
            List<String> lines = new ArrayList<>();
            try (BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = output.readLine()) != null; ) lines.add(line);
            }
            return lines.remove("ok") ? lines : null;
        } catch (java.io.IOException refused) {
            return null;
        } finally {
            if (process != null) process.destroy();
        }
    }
}
