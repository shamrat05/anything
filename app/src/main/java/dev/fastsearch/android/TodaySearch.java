package dev.fastsearch.android;

import android.Manifest;
import android.app.Activity;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.SearchQuery;

import java.net.URI;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** One field for everything on the phone. Files come from the index the app already holds, so nothing is scanned while typing. */
final class TodaySearch {
    interface Host {
        List<FileEntry> files();
        boolean root();
        void open(FileEntry entry, List<FileEntry> among);
        void more(FileEntry entry, View anchor);
        ThumbnailLoader thumbnails();
        DeviceSearch device();
        void show(DeviceSearch.Result result);
        /** Every tool, page and setting of the app. */
        List<Find> places();
        void everywhere(String words);
        void changed();
    }
    static final class Find {
        final int icon;
        final String title, detail;
        final Runnable run;
        Find(int icon, String title, String detail, Runnable run) { this.icon = icon; this.title = title; this.detail = detail; this.run = run; }
    }
    private static final class Group {
        final int name;
        int score;
        long more;
        final List<java.util.function.Supplier<View>> rows = new ArrayList<>();
        Group(int name) { this.name = name; }
    }
    private static final int FILES = 6, FEW = 4, SOURCES = 8;

    final LinearLayout view;
    private final Activity activity;
    private final Host host;
    private final UiTheme theme;
    private final ToolScreenStyle ui;
    private final SmartActions actions;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(4);
    private final Group[] found = new Group[SOURCES];
    private volatile int ticket;
    private CancellationSignal cancel = new CancellationSignal();
    private SmartText text = SmartText.read("", 0);
    private List<Find> places;
    private volatile List<NoteStore.Note> notes;
    private volatile long notesAt;
    private int waiting;
    private final Runnable draw = this::draw;

    TodaySearch(Activity activity, UiTheme theme, Host host) {
        this.activity = activity; this.theme = theme; this.host = host;
        ui = new ToolScreenStyle(activity, theme);
        actions = new SmartActions(activity, theme, host::changed);
        view = ui.column();
        view.setPadding(0, 0, 0, ui.dp(24));
    }
    void close() { ticket++; cancel.cancel(); worker.shutdownNow(); main.removeCallbacksAndMessages(null); }
    boolean active() { return !text.text.isEmpty(); }
    /** The files changed underneath; the same words may find something else now. */
    void again() { if (active()) { main.removeCallbacks(repeat); main.postDelayed(repeat, 400); } }
    private final Runnable repeat = () -> look(text.text);

    void look(String typed) {
        int now = ++ticket;
        cancel.cancel();
        CancellationSignal signal = cancel = new CancellationSignal();
        text = SmartText.read(typed, System.currentTimeMillis());
        main.removeCallbacks(draw);
        if (text.text.isEmpty()) { view.removeAllViews(); return; }
        if (places == null) places = host.places();
        String words = text.text;
        List<Find> known = places;
        List<FileEntry> files = host.files();
        boolean root = host.root();
        waiting = SOURCES;
        run(now, 0, () -> files(now, words, files, root));
        run(now, 1, () -> device(DeviceSearch.CONTACTS, R.string.find_contacts, words, signal));
        run(now, 2, () -> device(DeviceSearch.APPS, R.string.rail_apps, words, signal));
        run(now, 3, () -> notes(words));
        run(now, 4, () -> plans(words));
        run(now, 5, () -> places(words, known));
        run(now, 6, () -> pages(words));
        run(now, 7, () -> DeviceSearch.hasSms(activity) ? device(DeviceSearch.SMS, R.string.find_messages, words, signal) : null);
        // What the words themselves offer does not wait for any search.
        main.postDelayed(draw, 90);
    }
    private interface Source { Group look() throws Exception; }
    private void run(int now, int place, Source source) {
        try {
            worker.execute(() -> {
                if (ticket != now) return;
                Group group = null;
                try { group = source.look(); } catch (Exception unavailable) { /* The other places still answer. */ }
                Group result = group;
                main.post(() -> {
                    if (ticket != now || activity.isDestroyed()) return;
                    found[place] = result == null || result.rows.isEmpty() ? null : result;
                    if (--waiting == 0) { main.removeCallbacks(draw); draw(); }
                    else { main.removeCallbacks(draw); main.postDelayed(draw, 60); }
                });
            });
        } catch (RejectedExecutionException closed) { /* The page is gone. */ }
    }
    /** Nothing at all was found on the phone, so the web is meant. */
    void enter() {
        if (text.onlyLink) { URI address = NewsReader.address(text.link); if (address != null) { activity.startActivity(BrowserActivity.openAddress(activity, address)); return; } }
        if (waiting > 0) return;
        for (Group group : found) if (group != null) return;
        actions.search(text.text);
    }

    // ---- what is shown

    private void draw() {
        view.removeAllViews();
        String sum = sum(text.text);
        if (sum != null) {
            LinearLayout answer = card();
            TextView result = ui.title("= " + sum, 30);
            result.setFontFeatureSettings("tnum");
            result.setPadding(0, ui.dp(6), 0, ui.dp(6));
            result.setFocusable(true);
            result.setOnClickListener(tapped -> { TouchFeedback.play(tapped, TouchFeedback.Cue.TAP); SmartActions.copy(activity, sum); });
            result.setContentDescription(sum + ", " + activity.getString(R.string.menu_copy));
            answer.addView(result);
        }
        HorizontalScrollView strip = new HorizontalScrollView(activity);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setClipToPadding(false);
        LinearLayout row = ui.row();
        row.setGravity(Gravity.TOP);
        for (SmartActions.Act act : actions.of(text, found[1] != null))
            row.addView(SmartActions.cell(activity, ui, theme, act.icon, act.label, act.run), new LinearLayout.LayoutParams(ui.dp(76), -2));
        strip.addView(row);
        ui.add(view, strip, 8);
        List<Group> groups = new ArrayList<>();
        for (Group group : found) if (group != null) groups.add(group);
        groups.sort((a, b) -> Integer.compare(b.score, a.score));
        for (Group group : groups) {
            LinearLayout card = card();
            LinearLayout head = ui.row();
            head.setMinimumHeight(ui.dp(32));
            head.addView(ui.text(activity.getString(group.name), 13, theme.muted), new LinearLayout.LayoutParams(0, -2, 1));
            if (group.more > 0) {
                TextView all = ui.text(activity.getString(R.string.find_all, NumberFormat.getIntegerInstance().format(group.more)), 13, IconShape.glyph(theme, IconShape.BLUE));
                all.setPadding(ui.dp(12), ui.dp(8), ui.dp(4), ui.dp(8));
                all.setFocusable(true);
                all.setOnClickListener(tapped -> { TouchFeedback.play(tapped, TouchFeedback.Cue.TAP); host.everywhere(text.text); });
                head.addView(all);
            }
            card.addView(head);
            for (java.util.function.Supplier<View> each : group.rows) card.addView(each.get(), new LinearLayout.LayoutParams(-1, -2));
        }
        if (groups.isEmpty() && waiting <= 0) {
            TextView none = ui.text(activity.getString(R.string.find_nothing), 14, theme.muted);
            none.setPadding(ui.dp(8), ui.dp(18), 0, 0);
            view.addView(none);
        }
        if (activity.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED && waiting <= 0 && !text.question && text.text.length() > 1)
            ui.add(view, ui.row(R.drawable.ic_type_contact, activity.getString(R.string.find_allow_contacts), null, () -> activity.requestPermissions(new String[]{Manifest.permission.READ_CONTACTS}, 30)), 10);
    }
    private LinearLayout card() {
        LinearLayout card = ui.column();
        card.setBackground(AppSheet.shape(theme.card, ui.dp(26)));
        ui.inset(card, 14, 8);
        ui.add(view, card, 10);
        return card;
    }
    private View row(View mark, String title, String detail, Runnable run, Runnable hold, View... tail) {
        LinearLayout row = ui.row();
        row.setMinimumHeight(ui.dp(58));
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(ui.dp(42), ui.dp(42));
        at.setMarginEnd(ui.dp(12));
        row.addView(mark, at);
        LinearLayout words = ui.column();
        TextView name = ui.text(title, 15, theme.ink);
        name.setSingleLine(); name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        words.addView(name);
        if (detail != null && !detail.isEmpty()) {
            TextView more = ui.text(detail, 12, theme.muted);
            more.setSingleLine(); more.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            words.addView(more);
        }
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        for (View each : tail) row.addView(each, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        row.setFocusable(true);
        row.setContentDescription(detail == null ? title : title + ", " + detail);
        IconShape.springy(row);
        row.setOnClickListener(tapped -> { TouchFeedback.play(tapped, TouchFeedback.Cue.TAP); run.run(); });
        if (hold != null) row.setOnLongClickListener(held -> { hold.run(); return true; });
        return row;
    }
    private View mark(int icon) { return ui.shape(IconShape.of(activity, theme, icon, 42)); }

    // ---- where it looks

    /** 0 when a word is missing; the start of the name counts most. */
    static int score(String name, String[] words) {
        int score = 0;
        for (int i = 0; i < words.length; i++) {
            int at = find(name, words[i], 0);
            if (at < 0) return 0;
            int part = at == 0 ? 60 : 0;
            for (int next = at; part == 0 && next >= 0; next = find(name, words[i], next + 1)) if (!Character.isLetterOrDigit(name.charAt(next - 1))) part = 40;
            score += part == 0 ? 20 : part;
        }
        score /= words.length;
        int typed = 0;
        for (String word : words) typed += word.length();
        return score + 30 * Math.min(typed, name.length()) / Math.max(1, name.length());
    }
    private static int find(String text, String word, int from) {
        char low = word.charAt(0), high = Character.toUpperCase(low);
        for (int i = from, end = text.length() - word.length(); i <= end; i++) {
            char c = text.charAt(i);
            if ((c == low || c == high || Character.toLowerCase(c) == low) && text.regionMatches(true, i, word, 0, word.length())) return i;
        }
        return -1;
    }
    private static String[] words(String typed) { return typed.toLowerCase(Locale.getDefault()).split("\\s+"); }

    private Group files(int now, String typed, List<FileEntry> files, boolean root) {
        SmartText.Files asked = SmartText.files(typed, System.currentTimeMillis());
        String[] words = asked == null ? words(typed) : asked.name.isEmpty() ? new String[0] : words(asked.name);
        FileEntry[] best = new FileEntry[FILES];
        long[] rank = new long[FILES];
        long total = 0, today = System.currentTimeMillis();
        int top = 0;
        for (int i = 0, size = files.size(); i < size; i++) {
            if ((i & 1023) == 0 && ticket != now) return null;
            FileEntry entry = files.get(i);
            if (entry.hidden || entry.generatedThumbnail()) continue;
            int score = 1;
            if (asked != null && (entry.directory || !asked.fits(entry.name, entry.parent, entry.size, entry.modified))) continue;
            if (words.length > 0 && (score = score(entry.name, words)) == 0) continue;
            total++;
            long days = Math.max(0, (today - entry.modified) / DateUtils.DAY_IN_MILLIS);
            // The app's own data folders hold names nobody is looking for.
            long worth = asked != null ? asked.largest ? entry.size : entry.modified
                    : (score + (days < 2 ? 14 : days < 14 ? 9 : days < 90 ? 4 : 0) - (entry.parent.contains("/Android/") ? 25 : 0)) * 1_000_000L - Math.min(999_999, days);
            if (best[FILES - 1] != null && worth <= rank[FILES - 1]) continue;
            int at = FILES - 1;
            while (at > 0 && (best[at - 1] == null || rank[at - 1] < worth)) { best[at] = best[at - 1]; rank[at] = rank[at - 1]; at--; }
            best[at] = entry; rank[at] = worth;
            top = Math.max(top, score);
        }
        if (total == 0 && asked == null && typed.length() > 3) {
            SearchQuery.Options near = new SearchQuery.Options();
            near.tolerateTypos = true;
            SearchQuery matcher = SearchQuery.compile(typed, near);
            if (matcher.hasTypoFallback()) for (int i = 0; i < files.size() && total < FILES; i++) {
                if ((i & 1023) == 0 && ticket != now) return null;
                FileEntry entry = files.get(i);
                if (!entry.hidden && !entry.generatedThumbnail() && matcher.matchesTypo(entry)) best[(int) total++] = entry;
            }
            if (total > 0) { top = 15; total = Math.min(total, FILES); }
        }
        Group group = new Group(R.string.home_files);
        List<FileEntry> shown = new ArrayList<>();
        for (FileEntry entry : best) if (entry != null) shown.add(entry);
        for (FileEntry entry : shown) group.rows.add(() -> {
            ImageView picture = new ImageView(activity);
            picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
            if (entry.directory) picture.setImageDrawable(IconShape.of(activity, theme, R.drawable.ic_folder, 42));
            else {
                int category = FileTypes.category(entry);
                boolean pictured = category == 6 || category == 7;
                if (pictured) { picture.setBackground(AppSheet.shape(theme.container, ui.dp(12))); picture.setClipToOutline(true); host.thumbnails().bind(picture, entry, ui.dp(42), root); }
                else picture.setImageDrawable(IconShape.of(activity, theme, FileTypes.icon(category, FileSubtypes.extension(entry)), 42));
            }
            android.widget.ImageButton more = ui.icon(R.drawable.ic_more_vertical, activity.getString(R.string.viewer_more_file_actions), () -> {});
            IconShape.quiet(more, theme, R.drawable.ic_more_vertical, theme.muted);
            View[] line = new View[1];
            Runnable menu = () -> host.more(entry, line[0]);
            more.setOnClickListener(tapped -> menu.run());
            String size = entry.directory ? "" : Formatter.formatShortFileSize(activity, entry.size) + " \u00b7 ";
            line[0] = row(picture, entry.name, size + new java.io.File(entry.parent).getName() + " \u00b7 " + MainActivity.ago(activity, entry.modified), () -> host.open(entry, shown), menu, more);
            return line[0];
        });
        group.score = asked != null ? 200 : top;
        // Kinds and days are only understood here; the search page looks for names.
        group.more = asked == null && total > shown.size() ? total : 0;
        return group;
    }

    private Group device(int domain, int name, String typed, CancellationSignal signal) throws Exception {
        String term = domain == DeviceSearch.CONTACTS && text.onlyPhone ? tail(text.phone) : typed;
        if (term.length() < 2 && domain != DeviceSearch.APPS || term.length() > 100) return null;
        Group group = new Group(name);
        String[] words = words(term);
        List<DeviceSearch.Result> results = new ArrayList<>(host.device().search(term, domain, signal));
        if (domain != DeviceSearch.SMS) results.sort((a, b) -> Integer.compare(score(b.title, words), score(a.title, words)));
        for (DeviceSearch.Result result : results) {
            // An app is looked for by its name; packages of the system would only be in the way.
            if (domain == DeviceSearch.APPS && (score(result.title, words) == 0 || activity.getPackageManager().getLaunchIntentForPackage(result.packageName) == null)) continue;
            group.rows.add(() -> show(domain, result));
            if (group.rows.size() == FEW) break;
        }
        if (!results.isEmpty()) group.score = domain == DeviceSearch.SMS ? 10 : domain == DeviceSearch.CONTACTS && text.onlyPhone ? 300 : score(results.get(0).title, words) + 12;
        return group;
    }
    /** The country and the leading zero differ between a typed and a saved number; the end does not. */
    private static String tail(String number) { String digits = number.replaceAll("\\D", ""); return digits.length() > 9 ? digits.substring(digits.length() - 9) : digits; }
    private View show(int domain, DeviceSearch.Result result) {
        if (domain == DeviceSearch.APPS) {
            ImageView icon = new ImageView(activity);
            try { icon.setImageDrawable(activity.getPackageManager().getApplicationIcon(result.packageName)); } catch (PackageManager.NameNotFoundException removed) { icon.setImageResource(R.drawable.ic_app); }
            Runnable about = () -> TodayFeed.open(activity, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + result.packageName)));
            return row(icon, result.title, null, () -> host.show(result), about, small(R.drawable.ic_options, R.string.find_app_info, about));
        }
        if (domain == DeviceSearch.SMS) return row(mark(R.drawable.ic_type_message), result.title, result.subtitle, () -> host.show(result), null);
        String number = result.detail;
        if (number.isEmpty()) return row(mark(R.drawable.ic_type_contact), result.title, null, () -> host.show(result), null);
        return row(mark(R.drawable.ic_type_contact), result.title, number, () -> host.show(result), () -> SmartActions.copy(activity, number),
                small(R.drawable.ic_call, R.string.device_details_call, () -> SmartActions.call(activity, number)),
                whatsapp(number), small(R.drawable.ic_message, R.string.device_details_message, () -> SmartActions.message(activity, number)));
    }
    private View small(int icon, int name, Runnable run) { return ui.icon(icon, activity.getString(name), run); }
    private View whatsapp(String number) {
        ImageView chat = new ImageView(activity);
        try { chat.setImageDrawable(activity.getPackageManager().getApplicationIcon("com.whatsapp")); } catch (PackageManager.NameNotFoundException missing) { return small(R.drawable.ic_type_message, R.string.find_whatsapp, () -> SmartActions.whatsapp(activity, number)); }
        chat.setPadding(ui.dp(5), ui.dp(5), ui.dp(5), ui.dp(5));
        chat.setFocusable(true);
        chat.setContentDescription(activity.getString(R.string.find_whatsapp));
        chat.setOnClickListener(tapped -> { TouchFeedback.play(tapped, TouchFeedback.Cue.TAP); SmartActions.whatsapp(activity, number); });
        return chat;
    }

    private Group notes(String typed) {
        if (notes == null || System.currentTimeMillis() - notesAt > 5000) { notes = new NoteStore(activity).list(); notesAt = System.currentTimeMillis(); }
        String[] words = words(typed);
        Group group = new Group(R.string.notes_title);
        for (NoteStore.Note note : notes) {
            int inTitle = note.untitled() ? 0 : score(note.title, words);
            if (inTitle == 0 && score(note.text, words) == 0) continue;
            int at = Math.max(0, find(note.text, words[0], 0));
            String around = note.text.substring(Math.max(0, at - 24), Math.min(note.text.length(), at + 90)).replace('\n', ' ').trim();
            group.rows.add(() -> row(mark(R.drawable.ic_note), note.untitled() ? around : note.title, note.untitled() ? note.notebook : around, () -> activity.startActivity(NotesActivity.note(activity, note.file)), null,
                    small(R.drawable.ic_alarm, R.string.plan_remind, () -> remind(note))));
            group.score = Math.max(group.score, inTitle > 0 ? inTitle + 5 : 25);
            if (group.rows.size() == FEW) break;
        }
        return group;
    }
    private void remind(NoteStore.Note note) {
        Reminders.Item item = new Reminders.Item();
        item.title = note.untitled() ? note.text.trim().split("\n", 2)[0] : note.title;
        item.note = note.file.getPath();
        PlanSheet.show(activity, item, saved -> host.changed());
    }

    private Group plans(String typed) {
        String[] words = words(typed);
        Group group = new Group(R.string.today_calendar);
        for (Reminders.Item item : Reminders.list(activity)) {
            if (score(item.title + " " + item.place, words) == 0 || item.done || group.rows.size() == FEW) continue;
            group.score = 45;
            group.rows.add(() -> plan(item));
        }
        if (activity.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED || typed.length() < 2) return group;
        long now = System.currentTimeMillis();
        Uri range = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(Long.toString(now - 30 * DateUtils.DAY_IN_MILLIS)).appendPath(Long.toString(now + 365 * DateUtils.DAY_IN_MILLIS)).build();
        String like = "%" + typed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        java.util.Set<Long> once = new java.util.HashSet<>();
        try (Cursor events = activity.getContentResolver().query(range, TodayFeed.EVENT, "visible=1 AND (title LIKE ? ESCAPE '\\' OR eventLocation LIKE ? ESCAPE '\\')", new String[]{like, like}, "end<" + now + ", begin ASC")) {
            while (events != null && group.rows.size() < FEW && events.moveToNext()) {
                if (!once.add(events.getLong(0))) continue;
                TodayFeed.Item event = TodayFeed.event(activity, events);
                group.score = Math.max(group.score, 42);
                group.rows.add(() -> event.link == null ? row(mark(event.icon), event.title, event.detail, event.open, null)
                        : row(mark(event.icon), event.title, event.detail, event.open, null, small(R.drawable.ic_video, R.string.plan_join, () -> TodayFeed.open(activity, Reminders.link(event.link)))));
            }
        } catch (RuntimeException unavailable) { /* No calendar here. */ }
        return group;
    }
    private View plan(Reminders.Item item) {
        Runnable edit = () -> PlanSheet.show(activity, item, saved -> host.changed());
        View mark = mark(item.meeting ? R.drawable.ic_calendar : R.drawable.ic_alarm);
        String when = Reminders.time(activity, item.time);
        return item.link.isEmpty() ? row(mark, item.title, when, edit, null)
                : row(mark, item.title, when, edit, null, small(R.drawable.ic_video, R.string.plan_join, () -> TodayFeed.open(activity, Reminders.link(item.link))));
    }

    private Group places(String typed, List<Find> known) {
        String[] words = words(typed);
        Group group = new Group(R.string.find_places);
        List<Find> fit = new ArrayList<>();
        List<Integer> rank = new ArrayList<>();
        List<Find> all = new ArrayList<>(known);
        phone(all);
        for (Find each : all) {
            int score = score(each.title, words);
            if (score == 0 && (score = score(each.title + " " + each.detail, words) / 2) == 0) continue;
            // Letters in the middle of a word are chance.
            if (score < 25 && typed.length() < 4) continue;
            int at = 0;
            while (at < rank.size() && rank.get(at) >= score) at++;
            fit.add(at, each); rank.add(at, score);
        }
        for (Find each : fit.subList(0, Math.min(FEW, fit.size()))) group.rows.add(() -> row(mark(each.icon), each.title, each.detail, each.run, null));
        if (!rank.isEmpty()) group.score = rank.get(0) + 2;
        return group;
    }
    /** The phone's own settings that are wanted most. */
    private void phone(List<Find> into) {
        String[] names = activity.getString(R.string.find_phone_settings).split("\\|");
        String[] screens = {Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS, "android.settings.TETHER_SETTINGS", "android.intent.action.POWER_USAGE_SUMMARY", Settings.ACTION_DISPLAY_SETTINGS, Settings.ACTION_SOUND_SETTINGS,
                Settings.ACTION_INTERNAL_STORAGE_SETTINGS, Settings.ACTION_APPLICATION_SETTINGS, Settings.ACTION_LOCATION_SOURCE_SETTINGS, "android.settings.NOTIFICATION_SETTINGS", Settings.ACTION_SECURITY_SETTINGS, Settings.ACTION_DATE_SETTINGS, Settings.ACTION_LOCALE_SETTINGS,
                Settings.ACTION_ACCESSIBILITY_SETTINGS, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, Settings.ACTION_DEVICE_INFO_SETTINGS};
        String detail = activity.getString(R.string.find_phone);
        for (int i = 0; i < Math.min(names.length, screens.length); i++) { String screen = screens[i]; into.add(new Find(R.drawable.ic_drawer_settings, names[i], detail, () -> TodayFeed.open(activity, new Intent(screen)))); }
    }

    private Group pages(String typed) {
        if (typed.length() < 2 || typed.length() > 200) return null;
        Group group = new Group(R.string.find_pages);
        for (BrowserLibrary.Page page : BrowserLibrary.get(activity).suggest(typed, 3)) {
            URI address = page.uri();
            if (address == null) continue;
            group.rows.add(() -> row(mark(page.bookmark ? R.drawable.ic_bookmark : R.drawable.ic_type_web), page.name(), page.site(), () -> activity.startActivity(BrowserActivity.openAddress(activity, address)), () -> SmartActions.copy(activity, page.address)));
            group.score = 22;
        }
        return group;
    }

    /** Null unless the text is a sum with a result of its own. */
    static String sum(String typed) {
        String text = typed.replaceAll("\\s+", "").replace('*', '\u00d7').replace('x', '\u00d7').replace('/', '\u00f7').replace('-', '\u2212');
        if (text.length() > 60 || !text.matches("[\\d.,()+\u00d7\u00f7\u2212%]+") || !text.matches(".*\\d.*[+\u00d7\u00f7\u2212%].*") || typed.trim().matches("\\+?[\\d()\\s.-]{7,}") && !typed.contains(" - ")) return null;
        String result = CalculatorSheet.solve(text.replace(",", ""));
        return result.isEmpty() || result.equals(text) ? null : result;
    }
}
