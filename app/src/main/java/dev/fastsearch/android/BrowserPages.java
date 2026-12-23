package dev.fastsearch.android;

import android.app.Activity;
import android.text.Editable;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.net.URI;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.function.Consumer;

/** History, bookmarks and clearing them, as sheets over the page. */
final class BrowserPages {
    interface Host {
        void open(URI page);
        void openNew(URI page);
        void menu();
        void settings();
        void notice(int message);
        void changed();
        /** Things only the browser itself can clear. */
        void clear(boolean cookies, boolean cache, boolean tabs);
    }
    private static final int PART = 100;
    private final Activity activity;
    private final UiTheme theme;
    private final BrowserLibrary library;
    private final Host host;
    BrowserPages(Activity activity, UiTheme theme, Host host) { this.activity = activity; this.theme = theme; this.host = host; library = BrowserLibrary.get(activity); }

    private String text(int id) { return activity.getString(id); }
    private void back(AppSheet sheet, Runnable to) {
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        sheet.headerLead(ui.back(() -> { sheet.dismiss(); to.run(); }));
        sheet.setBackNavigation(() -> { sheet.dismiss(); to.run(); return true; });
    }
    private static void typed(EditText field, Runnable changed) {
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { field.removeCallbacks(changed); field.postDelayed(changed, 120); }
        });
    }

    void history() { list(false); }
    void bookmarks() { list(true); }

    private void list(boolean marks) {
        AppSheet sheet = new AppSheet(activity, text(marks ? R.string.browser_interface_bookmarks : R.string.browser_interface_history));
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        back(sheet, host::menu);
        if (!marks) {
            ImageButton clear = ui.icon(R.drawable.ic_cleaner, text(R.string.browser_interface_clear_history), () -> { sheet.dismiss(); clear(this::history); });
            sheet.headerAction(clear);
        }
        EditText search = new Controls.Field(activity);
        search.setSingleLine(); search.setSaveEnabled(false);
        search.setHint(text(marks ? R.string.browser_search_bookmarks : R.string.browser_interface_search_history));
        sheet.content.addView(search, new LinearLayout.LayoutParams(-1, ui.dp(48)));
        LinearLayout entries = ui.column();
        sheet.content.addView(entries, new LinearLayout.LayoutParams(-1, -2));
        Runnable render = () -> { entries.removeAllViews(); fill(sheet, ui, entries, marks, search.getText().toString(), Long.MAX_VALUE, ""); };
        typed(search, render);
        render.run();
        search.setVisibility(entries.getChildCount() > 7 ? View.VISIBLE : View.GONE);
        sheet.show();
    }

    private void fill(AppSheet sheet, ToolScreenStyle ui, LinearLayout entries, boolean marks, String query, long before, String day) {
        List<BrowserLibrary.Page> pages = marks ? library.bookmarks(query) : library.history(query, before, PART + 1);
        if (pages.isEmpty() && entries.getChildCount() == 0) {
            ui.add(entries, ui.hero(marks ? R.drawable.ic_bookmark : R.drawable.ic_history, ui.title(text(!query.trim().isEmpty() ? R.string.browser_interface_history_no_match : marks ? R.string.browser_bookmarks_none : R.string.browser_interface_history_empty), 17), ui.text("", 13, sheet.theme.muted)), 10);
            return;
        }
        int shown = marks ? pages.size() : Math.min(PART, pages.size());
        for (int i = 0; i < shown; i++) {
            BrowserLibrary.Page page = pages.get(i);
            if (!marks) {
                String when = day(page.time);
                if (!when.equals(day)) { TextView heading = ui.title(when, 13); heading.setTextColor(sheet.theme.muted); ui.inset(heading, 8, 0); ui.add(entries, heading, 14); day = when; }
            }
            URI uri = page.uri();
            if (uri == null) continue;
            String detail = marks || page.title.isEmpty() ? page.address.replaceFirst("^https://(www\\.)?", "") : page.site();
            LinearLayout row = ui.row(new BrowserStart.Letter(activity, sheet.theme, page.site(), 40), page.name(), detail, marks ? null : DateUtils.formatDateTime(activity, page.time, DateUtils.FORMAT_SHOW_TIME), () -> { sheet.dismiss(); host.open(uri); });
            row.setOnLongClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.OPEN); options(page, marks, () -> { entries.removeAllViews(); fill(sheet, ui, entries, marks, query, Long.MAX_VALUE, ""); host.changed(); }, sheet); return true; });
            ui.add(entries, row, 6);
        }
        if (pages.size() > shown) {
            long last = pages.get(shown - 1).time;
            String same = day;
            View[] more = new View[1];
            more[0] = ui.row(R.drawable.ic_history, text(R.string.browser_history_older), null, () -> { entries.removeView(more[0]); fill(sheet, ui, entries, false, query, last, same); });
            ui.add(entries, more[0], 12);
        }
    }
    private String day(long time) {
        Calendar then = Calendar.getInstance(), now = Calendar.getInstance();
        then.setTimeInMillis(time);
        return DateUtils.isToday(time) || now.getTimeInMillis() - time < 6L * 86_400_000 && time < now.getTimeInMillis()
                ? DateUtils.getRelativeTimeSpanString(time, now.getTimeInMillis(), DateUtils.DAY_IN_MILLIS, DateUtils.FORMAT_SHOW_WEEKDAY).toString()
                : DateUtils.formatDateTime(activity, time, DateUtils.FORMAT_SHOW_DATE | (then.get(Calendar.YEAR) == now.get(Calendar.YEAR) ? DateUtils.FORMAT_NO_YEAR : DateUtils.FORMAT_SHOW_YEAR));
    }

    private void options(BrowserLibrary.Page page, boolean marks, Runnable refresh, AppSheet list) {
        AppSheet sheet = new AppSheet(activity, page.name());
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        URI uri = page.uri();
        ui.add(sheet.content, ui.row(R.drawable.ic_tab_add, text(R.string.browser_open_new_tab), null, () -> { sheet.dismiss(); list.dismiss(); host.openNew(uri); }), 0);
        ui.add(sheet.content, ui.row(R.drawable.ic_copy, text(R.string.browser_interface_copy_link), null, () -> {
            sheet.dismiss();
            android.content.ClipboardManager clipboard = activity.getSystemService(android.content.ClipboardManager.class);
            if (clipboard != null) clipboard.setPrimaryClip(android.content.ClipData.newPlainText(page.name(), page.address));
        }), 6);
        if (marks) ui.add(sheet.content, ui.row(R.drawable.ic_rename, text(R.string.browser_bookmark_rename), null, () -> { sheet.dismiss(); rename(page, refresh); }), 6);
        else if (!library.bookmarked(page.address)) ui.add(sheet.content, ui.row(R.drawable.ic_bookmark_add, text(R.string.browser_interface_bookmark_save), null, () -> { sheet.dismiss(); library.bookmark(page.address, page.title, true); refresh.run(); }), 6);
        ui.add(sheet.content, ui.row(R.drawable.ic_delete, text(marks ? R.string.browser_bookmark_remove : R.string.browser_history_remove), null, () -> {
            sheet.dismiss();
            if (marks) library.bookmark(page.address, "", false); else library.forget(page.address);
            refresh.run();
        }), 6);
        sheet.show();
    }
    private void rename(BrowserLibrary.Page page, Runnable refresh) {
        AppSheet sheet = new AppSheet(activity, text(R.string.browser_bookmark_rename));
        EditText name = new Controls.Field(activity);
        name.setSingleLine(); name.setText(page.name()); name.selectAll();
        sheet.content.addView(name, new LinearLayout.LayoutParams(-1, sheet.dp(52)));
        sheet.action(text(R.string.browser_workspace_cancel), false, false, null);
        sheet.action(text(R.string.browser_bookmark_rename), true, false, () -> { library.rename(page.address, name.getText().toString()); refresh.run(); });
        sheet.show();
    }

    /** Choose how far back and what; everything that is ticked is gone at once. */
    void clear(Runnable to) {
        AppSheet sheet = new AppSheet(activity, text(R.string.browser_workspace_clear_browsing_data));
        back(sheet, to);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        long[] spans = {3_600_000, 86_400_000, 7L * 86_400_000, 28L * 86_400_000, 0};
        Controls.Picker range = new Controls.Picker(activity);
        range.setAdapter(Controls.options(activity, text(R.string.browser_clear_hour), text(R.string.browser_clear_day), text(R.string.browser_clear_week), text(R.string.browser_clear_month), text(R.string.browser_clear_all)));
        range.setSelection(4);
        range.setContentDescription(text(R.string.browser_clear_range));
        sheet.content.addView(range, new LinearLayout.LayoutParams(-1, ui.dp(52)));
        int[] names = {R.string.browser_clear_history, R.string.browser_clear_places, R.string.browser_clear_cookies, R.string.browser_clear_cache, R.string.browser_clear_tabs};
        List<Controls.Tick> ticks = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            Controls.Tick tick = new Controls.Tick(activity);
            tick.setText(names[i]); tick.setTextSize(15); tick.setTextColor(sheet.theme.ink); tick.setMinHeight(ui.dp(52)); tick.setChecked(i < 4);
            ticks.add(tick); ui.add(sheet.content, tick, i == 0 ? 10 : 2);
        }
        ui.add(sheet.content, ui.text(text(R.string.browser_clear_note), 13, sheet.theme.muted), 8);
        sheet.action(text(R.string.browser_workspace_cancel), false, false, to);
        sheet.action(text(R.string.browser_workspace_clear_data), true, true, () -> {
            long span = spans[Math.max(0, range.getSelectedItemPosition())];
            if (ticks.get(0).isChecked()) library.forgetSince(span == 0 ? 0 : System.currentTimeMillis() - span);
            if (ticks.get(1).isChecked()) StreamTuning.forget(activity, span);
            host.clear(ticks.get(2).isChecked(), ticks.get(3).isChecked(), ticks.get(4).isChecked());
            host.changed();
            host.notice(R.string.browser_workspace_browsing_cleared);
        });
        sheet.show();
    }
}
