package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.CalendarContract;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.function.Consumer;

/** One small sheet for a reminder or a meeting. The time can be tapped, or simply written into the title. */
final class PlanSheet {
    private static final String BOOKING = "bookingLink";
    private final Activity activity;
    private final AppSheet sheet;
    private final UiTheme theme;
    private final ToolScreenStyle ui;
    private final Reminders.Item item;
    private final Consumer<Reminders.Item> saved;
    private final TextView when;
    private final EditText title, link;
    private final LinearLayout kinds, days, times, rest;
    private HorizontalScrollView clock;

    static Reminders.Item draft(SmartText text, boolean meeting) {
        Reminders.Item item = new Reminders.Item();
        item.title = text.title == null ? "" : text.title;
        item.meeting = meeting || text.meeting;
        if (text.when != null) { item.time = text.when.start; item.end = text.when.end; }
        if (text.meetingLink != null) item.link = text.meetingLink; else if (item.meeting && text.link != null) item.link = text.link;
        if (text.place != null) item.place = text.place;
        item.before = item.meeting ? 10 : 0;
        return item;
    }
    static void show(Activity activity, Reminders.Item item, Consumer<Reminders.Item> saved) { new PlanSheet(activity, item, saved).sheet.show(); }
    /** The sheet for a new one, for screens that close with it. */
    static AppSheet open(Activity activity, Reminders.Item item, Consumer<Reminders.Item> saved) { PlanSheet plan = new PlanSheet(activity, item, saved); plan.sheet.show(); return plan.sheet; }

    private PlanSheet(Activity activity, Reminders.Item item, Consumer<Reminders.Item> saved) {
        this.activity = activity; this.item = item; this.saved = saved;
        if (item.time == 0) {
            Calendar next = Calendar.getInstance();
            next.add(Calendar.HOUR_OF_DAY, 1); next.set(Calendar.MINUTE, 0); next.set(Calendar.SECOND, 0); next.set(Calendar.MILLISECOND, 0);
            item.time = next.getTimeInMillis();
        }
        if (item.end <= item.time) item.end = item.time + DateUtils.MINUTE_IN_MILLIS * 30;
        sheet = new AppSheet(activity, "");
        theme = sheet.theme;
        ui = new ToolScreenStyle(activity, theme);
        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout page = ui.column();
        scroll.addView(page);
        sheet.content.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        kinds = strip(page, 0);
        title = field(R.string.plan_what, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        title.setText(item.title);
        ui.add(page, title, 8);
        when = ui.title("", 22);
        when.setPadding(ui.dp(4), ui.dp(14), 0, ui.dp(2));
        when.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        page.addView(when);
        days = strip(page, 6);
        times = strip(page, 8);
        clock = (HorizontalScrollView) times.getParent();
        link = field(R.string.plan_link, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        link.setText(item.link);
        ui.add(page, link, 12);
        rest = ui.column();
        ui.add(page, rest, 4);
        title.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                SmartText read = SmartText.read(s.toString(), System.currentTimeMillis());
                if (read.when == null) return;
                long length = item.end - item.time;
                item.time = read.when.timed ? read.when.start : at(read.when.start, item.time);
                item.end = read.when.timed && read.when.end - read.when.start != DateUtils.MINUTE_IN_MILLIS * 30 ? read.when.end : item.time + length;
                fillTime();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        fill();
        if (item.id != 0) sheet.action(activity.getString(R.string.menu_delete), false, true, () -> { Reminders.remove(activity, item.id); if (saved != null) saved.accept(null); });
        sheet.action(activity.getString(R.string.study_cancel), false, false, null);
        sheet.action(activity.getString(R.string.plan_save), true, false, this::save);
    }
    private void save() {
        take();
        item.told = Math.min(item.told, System.currentTimeMillis());
        // Moments that are already over when it is saved are not announced.
        if (item.time - item.before * DateUtils.MINUTE_IN_MILLIS <= System.currentTimeMillis()) item.told = System.currentTimeMillis();
        item.snooze = 0; item.done = false;
        Reminders.save(activity, item);
        Reminders.ask(activity);
        if (saved != null) saved.accept(item);
        Toast.makeText(activity, activity.getString(R.string.plan_saved, Reminders.time(activity, item.time)), Toast.LENGTH_SHORT).show();
    }
    private void take() {
        String text = title.getText().toString().trim();
        SmartText read = SmartText.read(text, System.currentTimeMillis());
        item.title = read.when != null || read.asked ? read.title : text;
        String typed = link.getText().toString().trim();
        java.net.URI address = typed.isEmpty() ? null : NewsReader.address(typed);
        item.link = !item.meeting || address == null ? "" : address.toASCIIString();
    }

    private EditText field(int hint, int type) {
        EditText field = new Controls.Field(activity);
        field.setSingleLine(); field.setHint(hint); field.setInputType(type); field.setTextSize(16);
        field.setTextColor(theme.ink); field.setHintTextColor(theme.muted);
        field.setBackground(AppSheet.shape(theme.expressive ? theme.container : theme.card, ui.dp(24)));
        field.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        field.setMinHeight(ui.dp(52));
        return field;
    }
    private LinearLayout strip(LinearLayout into, int gap) {
        HorizontalScrollView scroll = new HorizontalScrollView(activity);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.row();
        scroll.addView(row);
        ui.add(into, scroll, gap);
        return row;
    }
    private void chip(LinearLayout into, String label, boolean on, Runnable run) {
        TextView chip = ui.text(label, 14, on ? theme.keyActionInk() : theme.ink);
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(ui.dp(40)); chip.setMinWidth(ui.dp(52));
        chip.setPadding(ui.dp(14), 0, ui.dp(14), 0);
        chip.setBackground(AppSheet.shape(on ? theme.keyActionFill() : theme.expressive ? theme.container : theme.card, ui.dp(on ? 14 : 20)));
        chip.setFocusable(true); chip.setSelected(on);
        IconShape.springy(chip);
        chip.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); run.run(); });
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-2, ui.dp(40));
        at.setMarginEnd(ui.dp(6));
        into.addView(chip, at);
    }

    private void fill() {
        sheet.retitle(activity.getString(item.meeting ? R.string.plan_meeting : R.string.plan_reminder));
        kinds.removeAllViews();
        chip(kinds, activity.getString(R.string.plan_reminder), !item.meeting, () -> { if (item.meeting) { item.meeting = false; item.before = 0; fill(); } });
        chip(kinds, activity.getString(R.string.plan_meeting), item.meeting, () -> { if (!item.meeting) { item.meeting = true; item.before = 10; item.repeat = Reminders.ONCE; fill(); } });
        link.setVisibility(item.meeting ? View.VISIBLE : View.GONE);
        fillTime();
        fillRest();
    }
    private static long at(long day, long time) {
        Calendar date = Calendar.getInstance(), clock = Calendar.getInstance();
        date.setTimeInMillis(day); clock.setTimeInMillis(time);
        date.set(Calendar.HOUR_OF_DAY, clock.get(Calendar.HOUR_OF_DAY)); date.set(Calendar.MINUTE, clock.get(Calendar.MINUTE)); date.set(Calendar.SECOND, 0); date.set(Calendar.MILLISECOND, 0);
        return date.getTimeInMillis();
    }
    private static boolean same(Calendar a, Calendar b) { return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR); }
    private void set(long time) { long length = item.end - item.time; item.time = time; item.end = time + length; fillTime(); }
    private void fillTime() {
        when.setText(Reminders.time(activity, item.time));
        Calendar chosen = Calendar.getInstance(), day = Calendar.getInstance();
        chosen.setTimeInMillis(item.time);
        days.removeAllViews();
        boolean listed = false;
        for (int i = 0; i < 10; i++) {
            long start = day.getTimeInMillis();
            boolean on = same(day, chosen);
            listed |= on;
            chip(days, i == 0 ? activity.getString(R.string.today) : i == 1 ? activity.getString(R.string.plan_tomorrow)
                    : DateUtils.formatDateTime(activity, start, DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_ALL | DateUtils.FORMAT_NO_YEAR), on, () -> set(at(start, item.time)));
            day.add(Calendar.DAY_OF_MONTH, 1);
        }
        chip(days, listed ? activity.getString(R.string.plan_other_day) : DateUtils.formatDateTime(activity, item.time, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_ALL), !listed, this::pickDay);
        times.removeAllViews();
        int now = chosen.get(Calendar.HOUR_OF_DAY) * 60 + chosen.get(Calendar.MINUTE), at = 0;
        for (int minute = 0; minute < 24 * 60; minute += 30) {
            if (now > minute - 30 && now < minute) { at = times.getChildCount(); chip(times, clock(chosen, now), true, () -> {}); }
            int here = minute;
            if (now == minute) at = times.getChildCount();
            chip(times, clock(chosen, minute), now == minute, () -> { Calendar set = Calendar.getInstance(); set.setTimeInMillis(item.time); set.set(Calendar.HOUR_OF_DAY, here / 60); set.set(Calendar.MINUTE, here % 60); set(set.getTimeInMillis()); });
        }
        if (now > 23 * 60 + 30) { at = times.getChildCount(); chip(times, clock(chosen, now), true, () -> {}); }
        View middle = times.getChildAt(at);
        clock.post(() -> clock.scrollTo(Math.max(0, middle.getLeft() - (clock.getWidth() - middle.getWidth()) / 2), 0));
    }
    private String clock(Calendar day, int minute) {
        Calendar time = (Calendar) day.clone();
        time.set(Calendar.HOUR_OF_DAY, minute / 60); time.set(Calendar.MINUTE, minute % 60);
        return DateUtils.formatDateTime(activity, time.getTimeInMillis(), DateUtils.FORMAT_SHOW_TIME);
    }
    private void pickDay() {
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.plan_other_day));
        android.widget.CalendarView month = new android.widget.CalendarView(activity);
        month.setMinDate(System.currentTimeMillis() - 1000);
        month.setDate(Math.max(item.time, System.currentTimeMillis()));
        month.setOnDateChangeListener((view, year, number, day) -> {
            Calendar set = Calendar.getInstance();
            set.setTimeInMillis(item.time);
            set.set(year, number, day);
            ask.dismiss();
            set(set.getTimeInMillis());
        });
        ask.content.addView(month, new LinearLayout.LayoutParams(-1, -2));
        ask.show();
    }

    private void fillRest() {
        rest.removeAllViews();
        LinearLayout notice = strip(rest, 8);
        if (!item.meeting) {
            int[] names = {R.string.plan_once, R.string.plan_daily, R.string.plan_weekly, R.string.plan_monthly};
            for (int i = 0; i < names.length; i++) { int kind = i; chip(notice, activity.getString(names[i]), item.repeat == i, () -> { item.repeat = kind; fillRest(); }); }
        } else {
            for (int minutes : new int[]{0, 5, 10, 30, 60}) chip(notice, minutes == 0 ? activity.getString(R.string.plan_at_start) : activity.getString(R.string.plan_before, minutes), item.before == minutes, () -> { item.before = minutes; fillRest(); });
            HorizontalScrollView scroll = new HorizontalScrollView(activity);
            scroll.setHorizontalScrollBarEnabled(false);
            LinearLayout row = ui.row();
            scroll.addView(row);
            ui.add(rest, scroll, 14);
            row.setGravity(android.view.Gravity.TOP);
            cell(row, R.drawable.ic_video, R.string.plan_new_meet, () -> go(Reminders.link("https://meet.google.com/new")));
            cell(row, R.drawable.ic_type_contact, R.string.plan_teams, () -> go(Reminders.link(teams())));
            cell(row, R.drawable.ic_calendar, R.string.plan_phone_calendar, () -> go(event()));
            cell(row, R.drawable.ic_type_web, R.string.plan_google, () -> go(Reminders.link(google())));
            cell(row, R.drawable.ic_mail, R.string.plan_outlook, () -> go(Reminders.link(outlook())));
            cell(row, R.drawable.ic_share, R.string.plan_invite, () -> go(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, name()).putExtra(Intent.EXTRA_TEXT, invitation()), null)));
            cell(row, R.drawable.ic_bookmark, R.string.plan_booking, () -> booking(activity, false));
        }
        if (!Reminders.exact(activity)) {
            View allow = ui.row(R.drawable.ic_alarm, activity.getString(R.string.plan_exact), null, () -> go(new Intent("android.settings.REQUEST_SCHEDULE_EXACT_ALARM", Uri.parse("package:" + activity.getPackageName()))));
            ui.add(rest, allow, 10);
        }
    }
    private void cell(LinearLayout into, int icon, int name, Runnable run) {
        into.addView(SmartActions.cell(activity, ui, theme, IconShape.of(activity, theme, icon, 48), activity.getString(name), () -> { take(); run.run(); }), new LinearLayout.LayoutParams(ui.dp(78), -2));
    }
    private void go(Intent intent) { TodayFeed.open(activity, intent); }
    private String name() { return item.title.isEmpty() ? activity.getString(R.string.plan_meeting) : item.title; }
    private String invitation() {
        return name() + "\n" + DateUtils.formatDateRange(activity, item.time, item.end, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_YEAR)
                + "\nTime zone: " + TimeZone.getDefault().getID() + (item.place.isEmpty() ? "" : "\n" + item.place) + (item.link.isEmpty() ? "" : "\n" + item.link);
    }
    private Intent event() {
        return new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).putExtra(CalendarContract.Events.TITLE, name())
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, item.time).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, item.end)
                .putExtra(CalendarContract.Events.EVENT_LOCATION, item.link.isEmpty() ? item.place : item.link).putExtra(CalendarContract.Events.DESCRIPTION, item.link);
    }
    private static String stamp(long time, String pattern) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date(time));
    }
    private String google() {
        String form = "yyyyMMdd'T'HHmmss'Z'";
        return "https://calendar.google.com/calendar/render?action=TEMPLATE&text=" + Uri.encode(name()) + "&dates=" + stamp(item.time, form) + "/" + stamp(item.end, form) + "&location=" + Uri.encode(item.link.isEmpty() ? item.place : item.link);
    }
    private String outlook() {
        String form = "yyyy-MM-dd'T'HH:mm:ss'Z'";
        return "https://outlook.live.com/calendar/0/deeplink/compose?path=/calendar/action/compose&rru=addevent&subject=" + Uri.encode(name()) + "&startdt=" + stamp(item.time, form) + "&enddt=" + stamp(item.end, form) + "&location=" + Uri.encode(item.link.isEmpty() ? item.place : item.link);
    }
    private String teams() {
        String form = "yyyy-MM-dd'T'HH:mm:ss'Z'";
        return "https://teams.microsoft.com/l/meeting/new?subject=" + Uri.encode(name()) + "&startTime=" + stamp(item.time, form) + "&endTime=" + stamp(item.end, form);
    }
    /** The owner's own page at Calendly or the like: written once, then shared with a tap. */
    static void booking(Activity activity, boolean change) {
        android.content.SharedPreferences prefs = activity.getSharedPreferences("ui", Activity.MODE_PRIVATE);
        String address = prefs.getString(BOOKING, "");
        AppSheet ask = new AppSheet(activity, activity.getString(R.string.plan_booking));
        ToolScreenStyle ui = new ToolScreenStyle(activity, ask.theme);
        if (!address.isEmpty() && !change) {
            ui.add(ask.content, ui.row(R.drawable.ic_share, activity.getString(R.string.menu_share), address, () -> { ask.dismiss(); TodayFeed.open(activity, Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, address), null)); }), 0);
            ui.add(ask.content, ui.row(R.drawable.ic_type_web, activity.getString(R.string.menu_open), null, () -> { ask.dismiss(); activity.startActivity(BrowserActivity.openAddress(activity, java.net.URI.create(address))); }), 6);
            ui.add(ask.content, ui.row(R.drawable.ic_edit_text, activity.getString(R.string.viewer_dock_edit), null, () -> { ask.dismiss(); booking(activity, true); }), 6);
            ask.show();
            return;
        }
        EditText field = new Controls.Field(activity);
        field.setSingleLine(); field.setHint("calendly.com/\u2026"); field.setText(address);
        field.setTextColor(ask.theme.ink); field.setHintTextColor(ask.theme.muted);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setBackground(AppSheet.shape(ask.theme.expressive ? ask.theme.container : ask.theme.card, ui.dp(24)));
        field.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        ask.content.addView(field, new LinearLayout.LayoutParams(-1, ui.dp(52)));
        ask.action(activity.getString(R.string.study_cancel), false, false, null);
        ask.action(activity.getString(R.string.plan_save), true, false, () -> {
            java.net.URI typed = NewsReader.address(field.getText().toString());
            if (typed == null && field.length() > 0) { Toast.makeText(activity, R.string.today_bad_address, Toast.LENGTH_SHORT).show(); return; }
            prefs.edit().putString(BOOKING, typed == null ? "" : typed.toASCIIString()).apply();
            if (typed != null) booking(activity, false);
        });
        ask.show();
    }
}
