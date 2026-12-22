package dev.fastsearch.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** What root is good for besides folders: the state of the phone, modules, logs, properties and restarting. */
final class RootWorkspace {
    private static final String MODULES = "/data/adb/modules";
    private final Activity activity;
    private final RootPlaces places;
    RootWorkspace(Activity activity, RootPlaces places) { this.activity = activity; this.places = places; }

    /** Who grants root, and whether the system still guards itself. */
    void state(TextView title, TextView detail) {
        places.ask("echo \"$( (magisk -V >/dev/null 2>&1 && echo Magisk $(magisk -v)) || (ksud -V 2>/dev/null) || (apd -V 2>/dev/null) || echo su)\"; getenforce; uname -r; ls " + MODULES + " 2>/dev/null | wc -l", lines -> {
            if (lines == null || lines.size() < 3) { title.setText(R.string.root_off); detail.setText(R.string.root_denied); return; }
            title.setText(lines.get(0));
            detail.setText("Android " + Build.VERSION.RELEASE + " · SELinux " + lines.get(1) + "\nLinux " + lines.get(2));
        });
    }

    void modules() {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.root_modules), true);
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        LinearLayout list = style.column();
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list);
        sheet.content.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        list.addView(style.text(activity.getString(R.string.root_looking), 14, sheet.theme.muted));
        sheet.show();
        places.ask("cd " + MODULES + " && for m in *; do [ -f \"$m/module.prop\" ] || continue; [ -e \"$m/remove\" ] && s=remove || { [ -e \"$m/disable\" ] && s=off || s=on; }; "
                + "echo \"$m|$s|$(sed -n 's/^version=//p' $m/module.prop | head -1 | tr -d '|')|$(sed -n 's/^name=//p' $m/module.prop | head -1)\"; done", lines -> {
            list.removeAllViews();
            if (lines == null || lines.isEmpty()) {
                list.addView(style.hero(R.drawable.ic_widgets, style.title(activity.getString(lines == null ? R.string.root_denied : R.string.root_no_modules), 20), style.text("", 14, sheet.theme.muted)));
                return;
            }
            TextView note = style.text(activity.getString(R.string.root_modules_note), 13, sheet.theme.muted);
            style.inset(note, 8, 6);
            list.addView(note);
            for (String line : lines) {
                String[] parts = line.split("\\|", 4);
                if (parts.length < 4) continue;
                android.widget.Switch on = new android.widget.Switch(activity);
                on.setChecked(parts[1].equals("on"));
                on.setEnabled(!parts[1].equals("remove"));
                on.setContentDescription(parts[3]);
                LinearLayout row = style.row(R.drawable.ic_widgets, parts[3].isEmpty() ? parts[0] : parts[3],
                        parts[1].equals("remove") ? activity.getString(R.string.root_module_removed) : parts[2], () -> { if (on.isEnabled()) on.toggle(); });
                row.addView(on);
                boolean[] quiet = {false};
                on.setOnCheckedChangeListener((view, checked) -> {
                    if (quiet[0]) return;
                    String flag = ShellSession.quote(MODULES + "/" + parts[0] + "/disable");
                    places.ask((checked ? "rm -f " : "touch ") + flag, done -> {
                        if (done != null) { say(activity.getString(R.string.root_after_restart)); return; }
                        quiet[0] = true; on.setChecked(!checked); quiet[0] = false;
                        say(activity.getString(R.string.root_failed));
                    });
                });
                style.add(list, row, 6);
            }
        });
    }

    void restart() {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.root_restart));
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        int[] names = {R.string.root_restart_phone, R.string.root_restart_recovery, R.string.root_restart_bootloader, R.string.root_restart_ui};
        int[] icons = {R.drawable.ic_refresh, R.drawable.ic_settings_index, R.drawable.ic_device_info, R.drawable.ic_windows};
        // The first goes through Android, so open apps are closed properly.
        String[] commands = {"svc power reboot || reboot", "reboot recovery", "reboot bootloader", "setprop ctl.restart zygote"};
        for (int i = 0; i < names.length; i++) {
            String command = commands[i], name = activity.getString(names[i]);
            style.add(sheet.content, style.row(icons[i], name, null, () -> {
                sheet.dismiss();
                AppSheet sure = new AppSheet(activity, name + "?");
                sure.content.addView(sure.text(activity.getString(R.string.root_restart_sure), 15, sure.theme.muted));
                sure.action(activity.getString(R.string.study_cancel), false, false, null);
                sure.action(name, true, true, () -> places.ask(command, done -> { if (done == null) say(activity.getString(R.string.root_failed)); }));
                sure.show();
            }), i == 0 ? 0 : 6);
        }
        sheet.show();
    }

    /** The output of one command as a list that can be searched, copied from and saved. */
    void lines(int title, String command, boolean newestFirst) {
        String name = activity.getString(title);
        AppSheet sheet = new AppSheet(activity, name, true);
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        EditText search = RootPlaces.search(activity, sheet, style, R.string.root_search_lines);
        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setFastScrollEnabled(true);
        Lines rows = new Lines(sheet, style);
        list.setAdapter(rows);
        TextView state = style.text(activity.getString(R.string.root_looking), 14, sheet.theme.muted);
        style.inset(state, 8, 14);
        sheet.content.addView(state);
        sheet.content.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        list.setOnItemClickListener((parent, view, at, id) -> {
            activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(name, rows.shown.get(at)));
            say(activity.getString(R.string.root_line_copied));
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { rows.filter(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        Runnable load = () -> places.ask(command, found -> {
            if (!sheet.isShowing()) return;
            if (found == null || found.isEmpty()) { state.setVisibility(View.VISIBLE); state.setText(found == null ? R.string.root_denied : R.string.root_nothing); }
            else state.setVisibility(View.GONE);
            List<String> all = found == null ? new ArrayList<>() : found;
            if (newestFirst) Collections.reverse(all);
            rows.set(all);
        });
        sheet.headerAction(style.icon(R.drawable.ic_refresh, activity.getString(R.string.root_reload), load));
        sheet.headerAction(style.icon(R.drawable.ic_download, activity.getString(R.string.root_save_lines), () -> {
            List<String> kept = new ArrayList<>(rows.shown);
            if (kept.isEmpty()) return;
            if (newestFirst) Collections.reverse(kept);
            places.work(() -> {
                String said;
                try { said = activity.getString(R.string.root_saved_as, ToolOutput.save(activity, name, ".txt", output -> output.write(String.join("\n", kept).getBytes(StandardCharsets.UTF_8))).getName()); }
                catch (Exception failed) { said = activity.getString(R.string.pdf_save_failed); }
                String words = said;
                activity.runOnUiThread(() -> say(words));
            });
        }));
        sheet.show();
        load.run();
    }
    private final class Lines extends BaseAdapter {
        private final AppSheet sheet;
        private final ToolScreenStyle style;
        private List<String> all = Collections.emptyList();
        List<String> shown = all;
        private String wanted = "";
        Lines(AppSheet sheet, ToolScreenStyle style) { this.sheet = sheet; this.style = style; }
        void set(List<String> next) { all = next; filter(wanted); }
        void filter(String text) {
            wanted = text.toLowerCase(Locale.ROOT);
            if (wanted.isEmpty()) shown = all;
            else {
                shown = new ArrayList<>();
                for (String line : all) if (line.toLowerCase(Locale.ROOT).contains(wanted)) shown.add(line);
            }
            notifyDataSetChanged();
        }
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int at) { return shown.get(at); }
        @Override public long getItemId(int at) { return at; }
        @Override public View getView(int at, View old, ViewGroup parent) {
            TextView line = old instanceof TextView ? (TextView) old : style.text("", 12, sheet.theme.ink);
            line.setTypeface(Typeface.MONOSPACE);
            style.inset(line, 8, 5);
            line.setText(shown.get(at));
            // logcat marks errors with their level after the process numbers.
            line.setTextColor(shown.get(at).matches("^\\d\\d-\\d\\d \\S+ +\\d+ +\\d+ [EF] .*") ? IconShape.glyph(sheet.theme, IconShape.RED) : sheet.theme.ink);
            return line;
        }
    }

    /** What root can do with one app. Each step says what it did. */
    void appActions(AppSheet sheet, ToolScreenStyle style, LinearLayout into, String id, String name, boolean system, boolean enabled, List<String> apks) {
        android.widget.GridLayout grid = places.group(style, sheet.theme, into, R.string.root_app_actions);
        String app = ShellSession.quote(id);
        places.add(grid, style.tile(R.drawable.ic_stop, activity.getString(R.string.root_app_stop), () -> act("am force-stop " + app, R.string.root_app_stopped)));
        places.add(grid, style.tile(R.drawable.ic_cleaner, activity.getString(R.string.root_app_cache), () ->
                act("rm -rf /data/data/" + id + "/cache/* /data/data/" + id + "/code_cache/* " + ShellSession.quote(RootPlaces.SHARED + "/Android/data/" + id + "/cache") + "/*", R.string.root_app_cache_done)));
        places.add(grid, style.tile(R.drawable.ic_type_apk, activity.getString(R.string.root_app_save), () -> {
            say(activity.getString(R.string.pdf_saving));
            places.work(() -> {
                String said;
                try {
                    if (apks.size() == 1) said = ToolOutput.save(activity, name, ".apk", output -> java.nio.file.Files.copy(new File(apks.get(0)).toPath(), output)).getName();
                    else {
                        // An app that came in parts is only complete with all of them.
                        File folder = ToolOutput.newFolder(name);
                        for (String apk : apks) java.nio.file.Files.copy(new File(apk).toPath(), new File(folder, new File(apk).getName()).toPath());
                        said = folder.getName();
                    }
                    said = activity.getString(R.string.root_saved_as, said);
                } catch (Exception failed) { said = activity.getString(R.string.pdf_save_failed); }
                String words = said;
                activity.runOnUiThread(() -> say(words));
            });
        }));
        if (id.equals(activity.getPackageName())) return;
        places.add(grid, style.tile(enabled ? R.drawable.ic_pause : R.drawable.ic_play, activity.getString(enabled ? R.string.root_app_freeze : R.string.root_app_thaw), () -> {
            Runnable go = () -> { act(enabled ? "pm disable-user --user 0 " + app : "pm enable " + app, enabled ? R.string.root_app_frozen : R.string.root_app_thawed); sheet.dismiss(); };
            if (!enabled) { go.run(); return; }
            AppSheet sure = new AppSheet(activity, activity.getString(R.string.root_app_freeze) + " " + name + "?");
            sure.content.addView(sure.text(activity.getString(system ? R.string.root_app_freeze_system : R.string.root_app_freeze_note), 15, sure.theme.muted));
            sure.action(activity.getString(R.string.study_cancel), false, false, null);
            sure.action(activity.getString(R.string.root_app_freeze), true, system, go);
            sure.show();
        }));
    }
    private void act(String command, int done) {
        places.ask(command + " >/dev/null 2>&1 && echo done", lines -> say(activity.getString(lines != null && lines.contains("done") ? done : R.string.root_failed)));
    }
    private void say(String words) { Toast.makeText(activity, words, Toast.LENGTH_SHORT).show(); }
}
