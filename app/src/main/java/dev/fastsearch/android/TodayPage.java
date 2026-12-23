package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** The day on one page: things to do here, not only links to them. The owner decides which cards there are and in what order. */
final class TodayPage {
    interface Host { void recent(); void cleaner(); String free(); }
    private static final String[] CARDS = {"tasks", "steps", "calendar", "pins", "notes", "handy", "news", "phone"};
    private static final String ORDER = "todayCards", HIDDEN = "todayHidden", PINS = "todayPins", NEWS = "todayNews", AUTO = "todayNewsAuto";
    private static final long STALE = 30 * DateUtils.MINUTE_IN_MILLIS;

    final AppSheet sheet;
    private final Activity activity;
    private final Host host;
    private final SharedPreferences prefs;
    private final UiTheme theme;
    private final ToolScreenStyle ui;
    private final NoteStore notes;
    private final LinearLayout page;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private Runnable stopSteps = () -> {};
    private boolean torch, closed;
    private int moreNews = 5;
    private final NewsPictures pictures;

    TodayPage(Activity activity, SharedPreferences prefs, Host host) {
        this.activity = activity; this.prefs = prefs; this.host = host;
        notes = new NoteStore(activity);
        pictures = new NewsPictures(activity);
        sheet = new AppSheet(activity, DateUtils.formatDateTime(activity, System.currentTimeMillis(), DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_NO_YEAR), true);
        theme = sheet.theme;
        ui = new ToolScreenStyle(activity, theme);
        sheet.headerAction(ui.icon(R.drawable.ic_options, activity.getString(R.string.today_edit), this::edit));
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        page = ui.column();
        page.setPadding(0, 0, 0, dp(16));
        scroll.addView(page);
        sheet.content.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        build();
    }
    void close() { closed = true; stopSteps.run(); pictures.close(); if (torch) light(false, null); worker.shutdownNow(); main.removeCallbacksAndMessages(null); }

    private List<String> order() {
        List<String> order = new ArrayList<>();
        for (String id : prefs.getString(ORDER, "").split(",")) if (Arrays.asList(CARDS).contains(id) && !order.contains(id)) order.add(id);
        for (String id : CARDS) if (!order.contains(id)) order.add(id);
        return order;
    }
    private boolean hidden(String id) { return Arrays.asList(prefs.getString(HIDDEN, "").split(",")).contains(id); }

    void build() {
        stopSteps.run();
        stopSteps = () -> {};
        page.removeAllViews();
        notesSeen = notesStamp();
        for (String id : order()) {
            if (hidden(id)) continue;
            switch (id) {
                case "tasks": tasks(card(R.drawable.ic_check, R.string.today_tasks, R.drawable.ic_open_full, R.string.notes_title, () -> activity.startActivity(NotesActivity.home(activity)))); break;
                case "steps": if (StepCounter.exists(activity) || HealthSteps.exists(activity)) steps(card(R.drawable.ic_steps, R.string.today_steps, R.drawable.ic_options, R.string.today_goal, this::goal)); break;
                case "calendar": calendar(card(R.drawable.ic_calendar, R.string.today_calendar, R.drawable.ic_plus, R.string.today_new_event, () -> open(new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)))); break;
                case "pins": pins(card(R.drawable.ic_navigation_globe, R.string.today_pins, R.drawable.ic_plus, R.string.today_pin_add, this::addPin)); break;
                case "notes": notes(card(R.drawable.ic_note, R.string.notes_title, R.drawable.ic_plus, R.string.notes_new, () -> activity.startActivity(NotesActivity.create(activity, false)))); break;
                case "handy": handy(card(R.drawable.ic_widgets, R.string.today_handy, 0, 0, null)); break;
                case "news": news(card(R.drawable.ic_news, R.string.today_news, R.drawable.ic_options, R.string.today_news_choose, this::chooseNews)); break;
                case "phone": phone(card(R.drawable.ic_storage_map, R.string.today_phone, 0, 0, null)); break;
                default:
            }
        }
        if (page.getChildCount() == 0) page.addView(ui.button(activity.getString(R.string.today_edit), true, this::edit));
    }
    private LinearLayout card(int icon, int title, int action, int actionName, Runnable run) {
        LinearLayout card = ui.column();
        card.setBackground(AppSheet.shape(theme.card, dp(28)));
        ui.inset(card, 14, 12);
        LinearLayout head = ui.row();
        LinearLayout.LayoutParams mark = new LinearLayout.LayoutParams(dp(34), dp(34));
        mark.setMarginEnd(dp(10));
        head.addView(ui.shape(IconShape.of(activity, theme, icon, 34)), mark);
        head.addView(ui.title(activity.getString(title), 16), new LinearLayout.LayoutParams(0, -2, 1));
        head.setMinimumHeight(dp(44));
        if (run != null) head.addView(ui.icon(action, activity.getString(actionName), run), new LinearLayout.LayoutParams(dp(44), dp(44)));
        card.addView(head, new LinearLayout.LayoutParams(-1, -2));
        ui.add(page, card, 8);
        return card;
    }
    private long notesSeen;
    /** Notes may have changed on their own screen meanwhile; nothing else here needs a rebuild. */
    void resume() {
        long now = notesStamp();
        if (now == notesSeen) return;
        int y = ((ScrollView) page.getParent()).getScrollY();
        build();
        page.post(() -> ((ScrollView) page.getParent()).scrollTo(0, y));
    }
    private static long notesStamp() {
        java.io.File[] files = NoteStore.folder().listFiles();
        long newest = NoteStore.folder().lastModified();
        if (files != null) for (java.io.File file : files) newest = Math.max(newest, file.lastModified());
        return newest;
    }
    private void work(Runnable task) { try { worker.execute(task); } catch (RejectedExecutionException gone) { /* Closed. */ } }
    private void show(Runnable result) { main.post(() -> { if (!closed && !activity.isDestroyed()) result.run(); }); }

    // ---- to do

    private void tasks(LinearLayout card) {
        EditText add = new Controls.Field(activity);
        add.setHint(R.string.today_task_add);
        add.setSingleLine();
        add.setTextSize(16);
        add.setTextColor(theme.ink);
        add.setHintTextColor(theme.muted);
        add.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        add.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        add.setBackground(AppSheet.shape(theme.expressive ? theme.container : theme.surface, dp(22)));
        add.setPadding(dp(16), 0, dp(16), 0);
        LinearLayout list = ui.column();
        add.setOnEditorActionListener((view, action, event) -> {
            String text = add.getText().toString().trim();
            if (text.isEmpty()) return false;
            add.setText("");
            work(() -> {
                try { notes.addTask(text); }
                catch (java.io.IOException failed) { show(() -> { add.setText(text); say(activity.getString(R.string.notes_not_saved)); }); }
                List<NoteStore.Task> open = NoteStore.tasks(notes.list(), 6);
                show(() -> fillTasks(list, open));
            });
            return true;
        });
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-1, dp(46));
        at.topMargin = dp(6);
        card.addView(add, at);
        work(() -> { List<NoteStore.Task> open = NoteStore.tasks(notes.list(), 6); show(() -> fillTasks(list, open)); });
    }
    private void fillTasks(LinearLayout list, List<NoteStore.Task> open) {
        list.removeAllViews();
        for (NoteStore.Task task : open) {
            android.widget.CheckBox box = new Controls.Tick(activity);
            box.setText(task.text);
            box.setTextSize(16);
            box.setTextColor(theme.ink);
            box.setTypeface(activity.getResources().getFont(R.font.inter));
            box.setButtonTintList(android.content.res.ColorStateList.valueOf(IconShape.solid(theme, IconShape.GREEN)));
            box.setMinHeight(dp(46));
            box.setPadding(dp(8), 0, 0, 0);
            box.setMaxLines(3);
            box.setEllipsize(TextUtils.TruncateAt.END);
            box.setOnCheckedChangeListener((view, done) -> {
                TouchFeedback.play(view, done ? TouchFeedback.Cue.DONE : TouchFeedback.Cue.TAP);
                box.setPaintFlags(done ? box.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG : box.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
                box.setTextColor(done ? theme.muted : theme.ink);
                // It stays for this visit, so a wrong tap can be taken back.
                work(() -> { try { notes.tick(task, done); } catch (java.io.IOException failed) { show(() -> say(activity.getString(R.string.notes_not_saved))); } });
            });
            box.setOnLongClickListener(view -> { activity.startActivity(NotesActivity.note(activity, task.file)); return true; });
            list.addView(box, new LinearLayout.LayoutParams(-1, -2));
        }
    }

    // ---- steps

    private void steps(LinearLayout card) {
        boolean sensor = StepCounter.exists(activity), counts = sensor && StepCounter.allowed(activity);
        boolean health = HealthSteps.exists(activity), linked = health && HealthSteps.allowed(activity);
        if (sensor && !counts) ui.add(card, ui.button(activity.getString(R.string.today_steps_ask), false, () -> StepCounter.ask(activity)), 8);
        if (!counts && !linked) {
            if (health) ui.add(card, ui.button(activity.getString(R.string.steps_watch), false, () -> HealthSteps.ask(activity)), 8);
            return;
        }
        LinearLayout row = ui.row();
        TextView count = ui.title("0", 34);
        count.setFontFeatureSettings("tnum");
        TextView goal = ui.text(activity.getString(R.string.today_of_goal, number(StepCounter.goal(activity))), 13, theme.muted);
        LinearLayout words = ui.column();
        words.addView(count); words.addView(goal);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        int[] week = StepCounter.week(activity), watch = new int[7];
        Days days = new Days(activity, theme, week, StepCounter.goal(activity));
        row.addView(days, new LinearLayout.LayoutParams(dp(150), dp(64)));
        ui.add(card, row, 4);
        TextView from = ui.text("", 12, theme.muted);
        from.setVisibility(View.GONE);
        ui.add(card, from, 6);
        int[] phone = {week[6]};
        // A phone and a watch count the same walk, so the larger number is taken and never the sum.
        Runnable fill = () -> { int now = Math.max(phone[0], watch[6]); count.setText(number(now)); days.today(now); };
        fill.run();
        boolean first = Arrays.stream(week, 0, 6).sum() == 0;
        if (counts) stopSteps = StepCounter.follow(activity, now -> {
            phone[0] = now;
            fill.run();
            if (first && Arrays.stream(watch).sum() == 0) {
                from.setText(activity.getString(R.string.steps_restart, number(StepCounter.sinceRestart(activity)),
                        DateUtils.formatDateTime(activity, System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime(), DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH)));
                from.setVisibility(View.VISIBLE);
            }
        });
        if (linked) HealthSteps.week(activity, found -> show(() -> {
            if (Arrays.stream(found).sum() == 0) return;
            System.arraycopy(found, 0, watch, 0, 7);
            for (int i = 0; i < 6; i++) week[i] = Math.max(week[i], found[i]);
            fill.run();
            from.setText(R.string.steps_linked);
            from.setVisibility(View.VISIBLE);
        }));
        else if (health) ui.add(card, ui.button(activity.getString(R.string.steps_watch), false, () -> HealthSteps.ask(activity)), 8);
    }
    private void goal() {
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.today_goal));
        int[] goals = {3000, 6000, 8000, 10000, 12000};
        for (int i = 0; i < goals.length; i++) {
            int goal = goals[i];
            ui.add(ask.content, ui.row(StepCounter.goal(activity) == goal ? R.drawable.ic_check : R.drawable.ic_steps, number(goal), null, () -> { ask.dismiss(); StepCounter.goal(activity, goal); build(); }), i == 0 ? 0 : 6);
        }
        ask.show();
    }
    private static final class Days extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] days;
        private final int goal, full, part, none;
        Days(Activity context, UiTheme theme, int[] days, int goal) {
            super(context);
            this.days = days; this.goal = goal;
            full = IconShape.solid(theme, IconShape.GREEN); part = IconShape.container(theme, IconShape.GREEN); none = theme.expressive ? theme.container : theme.line;
            describe();
        }
        void today(int steps) { days[6] = steps; describe(); invalidate(); }
        private void describe() { setContentDescription(getContext().getString(R.string.progress_week) + ": " + Arrays.toString(days)); }
        @Override protected void onDraw(Canvas canvas) {
            float slot = getWidth() / 7f, wide = slot * .52f, density = getResources().getDisplayMetrics().density;
            for (int i = 0; i < 7; i++) {
                float x = slot * ((getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 6 - i : i) + .5f), high = Math.max(4 * density, getHeight() * Math.min(1, days[i] / (float) goal));
                paint.setColor(none);
                canvas.drawRoundRect(x - wide / 2, 0, x + wide / 2, getHeight(), wide / 2, wide / 2, paint);
                if (days[i] == 0) continue;
                paint.setColor(days[i] >= goal || i == 6 ? full : part);
                canvas.drawRoundRect(x - wide / 2, getHeight() - Math.max(high, wide), x + wide / 2, getHeight(), wide / 2, wide / 2, paint);
            }
        }
    }

    // ---- calendar

    private void calendar(LinearLayout card) {
        LinearLayout list = ui.column();
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        work(() -> {
            List<TodayFeed.Item> items = new ArrayList<>();
            if (!television()) TodayFeed.alarm(activity, items);
            TodayFeed.calendar(activity, items, System.currentTimeMillis());
            show(() -> { for (TodayFeed.Item item : items) line(list, item.icon, item.title, item.detail, item.open); });
        });
    }
    private void line(LinearLayout into, int icon, String title, String detail, Runnable action) {
        LinearLayout row = ui.row(icon, title, detail, action);
        row.setMinimumHeight(dp(56));
        row.setBackground(null);
        ui.inset(row, 0, 6);
        into.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    // ---- pinned pages

    private JSONArray pinned() { try { return new JSONArray(prefs.getString(PINS, "[]")); } catch (JSONException damaged) { return new JSONArray(); } }
    private void pins(LinearLayout card) {
        JSONArray saved = pinned();
        if (saved.length() == 0) {
            TextView none = ui.text(activity.getString(R.string.today_pins_none), 14, theme.muted);
            ui.add(card, none, 2);
            return;
        }
        HorizontalScrollView strip = new HorizontalScrollView(activity);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        int[] tones = {IconShape.BLUE, IconShape.GREEN, IconShape.PINK, IconShape.AMBER, IconShape.VIOLET, IconShape.TEAL, IconShape.ORANGE};
        for (int i = 0; i < saved.length(); i++) {
            JSONObject pin = saved.optJSONObject(i);
            URI address = pin == null ? null : NewsReader.address(pin.optString("url"));
            if (address == null) continue;
            String name = pin.optString("name", address.getHost());
            int tone = tones[Math.floorMod(address.getHost().hashCode(), tones.length)], at = i;
            LinearLayout cell = ui.column();
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView letter = ui.title(name.substring(0, 1).toUpperCase(java.util.Locale.getDefault()), 22);
            letter.setGravity(Gravity.CENTER);
            letter.setTextColor(IconShape.glyph(theme, tone));
            letter.setBackground(new CookieShape(IconShape.container(theme, tone), 8));
            cell.addView(letter, new LinearLayout.LayoutParams(dp(54), dp(54)));
            TextView label = ui.text(name, 12, theme.ink);
            label.setSingleLine();
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setGravity(Gravity.CENTER);
            ui.add(cell, label, 6);
            cell.setFocusable(true);
            cell.setContentDescription(name);
            IconShape.springy(cell);
            cell.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); activity.startActivity(BrowserActivity.openAddress(activity, address)); });
            cell.setOnLongClickListener(view -> { unpin(name, at); return true; });
            row.addView(cell, new LinearLayout.LayoutParams(dp(76), -2));
        }
        strip.addView(row);
        ui.add(card, strip, 6);
    }
    private void unpin(String name, int at) {
        AppSheet ask = new AppSheet(activity, name);
        ui.add(ask.content, ui.row(R.drawable.ic_delete, activity.getString(R.string.today_pin_remove), null, () -> {
            ask.dismiss();
            JSONArray next = pinned();
            next.remove(at);
            prefs.edit().putString(PINS, next.toString()).apply();
            build();
        }), 0);
        ask.show();
    }
    private void addPin() {
        askAddress(R.string.today_pin_add, R.string.today_pin_hint, (address, typed) -> {
            if (address == null) { say(activity.getString(R.string.today_bad_address)); return; }
            try { prefs.edit().putString(PINS, pinned().put(new JSONObject().put("url", address.toASCIIString()).put("name", address.getHost().replaceFirst("^www\\.", ""))).toString()).apply(); }
            catch (JSONException impossible) { return; }
            build();
        });
    }
    private interface Typed { void done(URI address, String text); }
    private void askAddress(int title, int hint, Typed typed) {
        AppSheet ask = new AppSheet(activity, activity.getString(title));
        EditText field = new Controls.Field(activity);
        field.setSingleLine();
        field.setHint(hint);
        field.setTextColor(theme.ink);
        field.setHintTextColor(theme.muted);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setBackground(AppSheet.shape(theme.card, dp(24)));
        field.setPadding(dp(18), 0, dp(18), 0);
        ask.content.addView(field, new LinearLayout.LayoutParams(-1, dp(54)));
        ask.action(activity.getString(R.string.study_cancel), false, false, null);
        ask.action(activity.getString(R.string.today_add), true, false, () -> { String text = field.getText().toString().trim(); if (!text.isEmpty()) typed.done(NewsReader.address(text), text); });
        ask.show();
        field.requestFocus();
    }

    // ---- notes

    private void notes(LinearLayout card) {
        LinearLayout list = ui.column();
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        work(() -> {
            List<NoteStore.Note> all = notes.list();
            show(() -> {
                if (all.isEmpty()) ui.add(list, ui.text(activity.getString(R.string.notes_none), 14, theme.muted), 2);
                for (NoteStore.Note note : all.subList(0, Math.min(3, all.size()))) {
                    String first = note.text.trim().split("\n", 2)[0].replaceFirst(NoteEditor.LINE.pattern(), "");
                    line(list, note.pinned ? R.drawable.ic_bookmark : R.drawable.ic_note, note.untitled() ? first : note.title, note.untitled() ? note.notebook : first,
                            () -> activity.startActivity(NotesActivity.note(activity, note.file)));
                }
            });
        });
    }

    // ---- handy

    private void handy(LinearLayout card) {
        GridLayout grid = new GridLayout(activity);
        grid.setColumnCount(3);
        String lamp = lamp();
        if (lamp != null) cell(grid, ui.tile(R.drawable.ic_torch, activity.getString(R.string.handy_torch), () -> light(!torch, lamp)));
        // A television has no clock app that could count.
        if (!television()) cell(grid, ui.tile(R.drawable.ic_alarm, activity.getString(R.string.handy_timer), this::timer));
        cell(grid, ui.tile(R.drawable.ic_calculator, activity.getString(R.string.handy_calculator), () -> CalculatorSheet.show(activity)));
        cell(grid, ui.tile(R.drawable.ic_type_book, activity.getString(R.string.widget_tools_study_label), () -> activity.startActivity(new Intent(activity, StudyActivity.class))));
        cell(grid, ui.tile(R.drawable.ic_place, activity.getString(R.string.today_map), this::map));
        cell(grid, ui.tile(R.drawable.ic_type_pdf, activity.getString(R.string.pdf_from_photos), () -> activity.startActivity(PdfToWordActivity.fromPhotos(activity))));
        ui.add(card, grid, 6);
    }
    private void cell(GridLayout grid, View tile) {
        GridLayout.LayoutParams at = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED, GridLayout.FILL), GridLayout.spec(GridLayout.UNDEFINED, 1f));
        at.width = 0;
        at.setMargins(dp(3), dp(3), dp(3), dp(3));
        grid.addView(tile, at);
    }
    private String lamp() {
        CameraManager cameras = activity.getSystemService(CameraManager.class);
        try {
            if (cameras != null) for (String id : cameras.getCameraIdList())
                if (Boolean.TRUE.equals(cameras.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) return id;
        } catch (CameraAccessException | RuntimeException busy) { /* No light then. */ }
        return null;
    }
    private void light(boolean on, String id) {
        try { activity.getSystemService(CameraManager.class).setTorchMode(id == null ? lamp() : id, on); torch = on; }
        catch (CameraAccessException | RuntimeException busy) { if (on) say(activity.getString(R.string.handy_torch_busy)); }
    }
    private boolean television() { return activity.getPackageManager().hasSystemFeature("android.software.leanback"); }
    /** The map app when there is one, else a map in the browser of this app. */
    private void map() {
        try { activity.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0"))); }
        catch (RuntimeException missing) { activity.startActivity(BrowserActivity.openAddress(activity, java.net.URI.create("https://www.openstreetmap.org/"))); }
    }
    private void timer() {
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.handy_timer));
        int[] minutes = {1, 3, 5, 10, 15, 20, 30, 45, 60};
        GridLayout grid = new GridLayout(activity);
        grid.setColumnCount(3);
        for (int length : minutes) cell(grid, ui.button(activity.getString(R.string.focus_minutes, length), false, () -> {
            ask.dismiss();
            open(new Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, length * 60).putExtra(AlarmClock.EXTRA_SKIP_UI, true));
        }));
        ask.content.addView(grid, new LinearLayout.LayoutParams(-1, -2));
        ask.show();
    }

    // ---- news

    private void news(LinearLayout card) {
        String address = prefs.getString(NEWS, "");
        if (address.isEmpty()) {
            line(card, R.drawable.ic_news, activity.getString(R.string.today_news_choose), activity.getString(R.string.today_news_off), this::chooseNews);
            return;
        }
        LinearLayout list = ui.column();
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        TextView state = ui.text("", 13, theme.muted);
        LinearLayout foot = ui.row();
        foot.addView(state, new LinearLayout.LayoutParams(0, -2, 1));
        foot.addView(ui.icon(R.drawable.ic_refresh, activity.getString(R.string.root_reload), () -> load(address, list, state, true)), new LinearLayout.LayoutParams(dp(44), dp(44)));
        ui.add(card, foot, 4);
        load(address, list, state, false);
    }
    private void load(String address, LinearLayout list, TextView state, boolean asked) {
        state.setText(R.string.today_news_loading);
        work(() -> {
            List<NewsReader.Story> old = new ArrayList<>();
            try { old = NewsReader.kept(activity, address, 30); } catch (java.io.IOException damaged) { /* Fetched again. */ }
            List<NewsReader.Story> before = old;
            if (!old.isEmpty() && !asked) show(() -> stories(list, before));
            boolean automatic = prefs.getBoolean(AUTO, true);
            if (!asked && !old.isEmpty() && (!automatic || NewsReader.age(activity, address) < STALE)) { show(() -> updated(state, address)); return; }
            try {
                List<NewsReader.Story> fresh = NewsReader.fetch(activity, address, 30);
                show(() -> { stories(list, fresh); updated(state, address); });
            } catch (java.io.IOException failed) {
                show(() -> state.setText(before.isEmpty() ? R.string.today_news_failed : R.string.today_news_old));
            }
        });
    }
    private void updated(TextView state, String address) {
        state.setText(activity.getString(R.string.today_news_updated, MainActivity.ago(activity, System.currentTimeMillis() - NewsReader.age(activity, address))));
    }
    private void stories(LinearLayout list, List<NewsReader.Story> stories) {
        list.removeAllViews();
        for (NewsReader.Story story : stories.subList(0, Math.min(moreNews, stories.size()))) {
            // The first story leads with its picture when that is large enough; the others keep it beside the headline.
            boolean lead = list.getChildCount() == 0 && story.picture != null && story.width >= 400;
            LinearLayout row = lead || story.picture == null ? ui.column() : ui.row(), words = ui.column();
            row.setPadding(0, dp(9), 0, dp(9));
            TextView title = ui.text(story.title, 16, theme.ink);
            title.setMaxLines(3);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setLineSpacing(dp(2), 1);
            words.addView(title);
            String when = story.time == 0 ? "" : " \u00b7 " + MainActivity.ago(activity, story.time);
            TextView source = ui.text(story.source + when, 12, IconShape.glyph(theme, IconShape.BLUE));
            source.setPadding(0, dp(3), 0, 0);
            words.addView(source);
            ImageView picture = story.picture == null ? null : new ImageView(activity);
            if (picture != null) {
                picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
                picture.setBackground(AppSheet.shape(theme.expressive ? theme.container : theme.line, dp(lead ? 20 : 16)));
                picture.setClipToOutline(true);
                picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                pictures.show(picture, story.picture, lead ? activity.getResources().getDisplayMetrics().widthPixels : dp(88), () -> picture.setVisibility(View.GONE));
            }
            if (lead) {
                LinearLayout.LayoutParams top = new LinearLayout.LayoutParams(-1, dp(184));
                top.bottomMargin = dp(10);
                row.addView(picture, top);
                title.setTextSize(19);
            }
            row.addView(words, row.getOrientation() == LinearLayout.VERTICAL ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -2, 1));
            if (picture != null && !lead) {
                LinearLayout.LayoutParams side = new LinearLayout.LayoutParams(dp(88), dp(72));
                side.setMarginStart(dp(12));
                row.addView(picture, side);
            }
            row.setFocusable(true);
            IconShape.springy(row);
            row.setOnClickListener(view -> {
                URI address = NewsReader.address(story.link);
                if (address != null) activity.startActivity(BrowserActivity.openAddress(activity, address));
            });
            row.setOnLongClickListener(view -> { share(story); return true; });
            list.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        if (stories.size() > moreNews) ui.add(list, ui.button(activity.getString(R.string.today_news_more), false, () -> { moreNews += 10; stories(list, stories); }), 4);
    }
    private void share(NewsReader.Story story) {
        open(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, story.title + "\n" + story.link), null));
    }
    private void chooseNews() {
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.today_news_choose));
        String now = prefs.getString(NEWS, "");
        String[] topics = {"", "NATION", "WORLD", "BUSINESS", "TECHNOLOGY", "SCIENCE", "SPORTS", "ENTERTAINMENT", "HEALTH"};
        int[] names = {R.string.news_top, R.string.news_nation, R.string.news_world, R.string.news_business, R.string.news_technology, R.string.news_science, R.string.news_sports, R.string.news_fun, R.string.news_health};
        ask.content.addView(ui.text(activity.getString(R.string.news_pictured), 13, theme.muted));
        GridLayout papers = new GridLayout(activity);
        papers.setColumnCount(2);
        for (String[] feed : NewsReader.pictured()) cell(papers, ui.button(feed[0], feed[1].equals(now), () -> { ask.dismiss(); setNews(feed[1]); }));
        ui.add(ask.content, papers, 4);
        ui.add(ask.content, ui.text(activity.getString(R.string.news_plain), 13, theme.muted), 12);
        GridLayout grid = new GridLayout(activity);
        grid.setColumnCount(3);
        for (int i = 0; i < topics.length; i++) {
            String address = NewsReader.google(topics[i]);
            cell(grid, ui.button(activity.getString(names[i]), address.equals(now), () -> { ask.dismiss(); setNews(address); }));
        }
        ui.add(ask.content, grid, 4);
        ui.add(ask.content, ui.row(R.drawable.ic_search, activity.getString(R.string.today_news_topic), null, () -> { ask.dismiss(); askAddress(R.string.today_news_topic, R.string.today_news_topic_hint, (address, text) -> {
            try { setNews(NewsReader.googleSearch(text)); } catch (java.io.IOException impossible) { /* UTF-8 always exists. */ }
        }); }), 10);
        ui.add(ask.content, ui.row(R.drawable.ic_news, activity.getString(R.string.today_news_own), null, () -> { ask.dismiss(); askAddress(R.string.today_news_own, R.string.today_news_own_hint, (address, text) -> {
            if (address == null) say(activity.getString(R.string.today_bad_address)); else setNews(address.toASCIIString());
        }); }), 6);
        android.widget.Switch auto = new Controls.Toggle(activity);
        auto.setText(R.string.today_news_auto);
        auto.setTextColor(theme.ink);
        auto.setTextSize(15);
        auto.setMinHeight(dp(52));
        auto.setPadding(dp(8), 0, dp(8), 0);
        auto.setChecked(prefs.getBoolean(AUTO, true));
        auto.setOnCheckedChangeListener((view, on) -> prefs.edit().putBoolean(AUTO, on).apply());
        ui.add(ask.content, auto, 6);
        if (!now.isEmpty()) ask.action(activity.getString(R.string.today_news_stop), false, false, () -> setNews(""));
        ask.show();
    }
    private void setNews(String address) { moreNews = 5; prefs.edit().putString(NEWS, address).apply(); build(); }

    // ---- phone

    private void phone(LinearLayout card) {
        LinearLayout list = ui.column();
        card.addView(list, new LinearLayout.LayoutParams(-1, -2));
        String free = host.free();
        line(list, R.drawable.ic_cleaner, activity.getString(R.string.home_cleaner), free == null ? null : activity.getString(R.string.drawer_free, free), host::cleaner);
        work(() -> {
            int fresh = TodayFeed.newFiles(activity);
            show(() -> { if (fresh > 0) line(list, R.drawable.ic_history, activity.getString(R.string.today_files), number(fresh), host::recent); });
        });
    }

    // ---- which cards

    private void edit() {
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.today_edit));
        int[] names = {R.string.today_tasks, R.string.today_steps, R.string.today_calendar, R.string.today_pins, R.string.notes_title, R.string.today_handy, R.string.today_news, R.string.today_phone};
        List<String> order = order();
        LinearLayout list = ui.column();
        ask.content.addView(list, new LinearLayout.LayoutParams(-1, -2));
        Runnable[] fill = {null};
        fill[0] = () -> {
            list.removeAllViews();
            for (int i = 0; i < order.size(); i++) {
                String id = order.get(i);
                int at = i;
                String name = activity.getString(names[Arrays.asList(CARDS).indexOf(id)]);
                LinearLayout row = ui.row();
                android.widget.ImageButton up = ui.icon(R.drawable.ic_menu_ascending, activity.getString(R.string.today_move_up, name), () -> { order.remove(at); order.add(at - 1, id); prefs.edit().putString(ORDER, TextUtils.join(",", order)).apply(); fill[0].run(); });
                up.setEnabled(i > 0);
                up.setAlpha(i > 0 ? 1 : .25f);
                row.addView(up, new LinearLayout.LayoutParams(dp(48), dp(48)));
                android.widget.Switch on = new Controls.Toggle(activity);
                on.setText(name);
                on.setTextSize(16);
                on.setTextColor(theme.ink);
                on.setChecked(!hidden(id));
                on.setMinHeight(dp(52));
                on.setOnCheckedChangeListener((view, show) -> {
                    List<String> off = new ArrayList<>(Arrays.asList(prefs.getString(HIDDEN, "").split(",")));
                    off.remove("");
                    if (show) off.remove(id); else if (!off.contains(id)) off.add(id);
                    prefs.edit().putString(HIDDEN, TextUtils.join(",", off)).apply();
                });
                row.addView(on, new LinearLayout.LayoutParams(0, -2, 1));
                list.addView(row, new LinearLayout.LayoutParams(-1, -2));
            }
        };
        fill[0].run();
        android.widget.Switch start = new Controls.Toggle(activity);
        start.setText(R.string.today_start);
        start.setTextSize(16);
        start.setTextColor(theme.ink);
        start.setMinHeight(dp(56));
        start.setPadding(dp(8), 0, 0, 0);
        start.setChecked(prefs.getBoolean("startToday", false));
        start.setOnCheckedChangeListener((view, on) -> prefs.edit().putBoolean("startToday", on).apply());
        ui.add(ask.content, start, 8);
        ask.action(activity.getString(R.string.notes_done), true, false, null);
        ask.setOnDismissListener(gone -> { if (!closed) build(); });
        ask.show();
    }

    private void open(Intent intent) { TodayFeed.open(activity, intent); }
    private String number(int value) { return NumberFormat.getIntegerInstance().format(value); }
    private void say(String words) { Toast.makeText(activity, words, Toast.LENGTH_SHORT).show(); }
    private int dp(int value) { return ui.dp(value); }
}
