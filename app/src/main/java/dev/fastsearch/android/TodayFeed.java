package dev.fastsearch.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.MediaStore;
import android.text.format.DateUtils;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** What matters today, under the places in the side panel. Everything is read on the phone and nothing is kept. */
final class TodayFeed {
    static final int CALENDAR_REQUEST = 33;
    static final class Item {
        final int icon;
        final String title, detail;
        final Runnable open;
        Item(int icon, String title, String detail, Runnable open) { this.icon = icon; this.title = title; this.detail = detail; this.open = open; }
    }

    /** Reads other apps' providers, so callers run it off the main thread. */
    static List<Item> read(Activity activity, SharedPreferences prefs, Runnable recent, Runnable changed) {
        List<Item> items = new ArrayList<>();
        long now = System.currentTimeMillis();
        alarm(activity, items);
        calendar(activity, items, now);
        List<NoteStore.Note> notes = new NoteStore(activity).list();
        items.add(new Item(R.drawable.ic_note, activity.getString(R.string.notes_title), notes.isEmpty() ? activity.getString(R.string.today_note_empty)
                : notes.get(0).untitled() ? notes.get(0).text.trim().split("\n", 2)[0].replaceFirst(NoteEditor.LINE.pattern(), "") : notes.get(0).title, () -> activity.startActivity(NotesActivity.home(activity))));
        int fresh = newFiles(activity);
        if (fresh > 0) items.add(new Item(R.drawable.ic_history, activity.getString(R.string.today_files),
                java.text.NumberFormat.getIntegerInstance().format(fresh), recent));
        return items;
    }
    static void alarm(Activity activity, List<Item> items) {
        AlarmManager clock = activity.getSystemService(AlarmManager.class);
        AlarmManager.AlarmClockInfo alarm = clock == null ? null : clock.getNextAlarmClock();
        items.add(new Item(R.drawable.ic_alarm, activity.getString(R.string.today_alarm), alarm == null ? activity.getString(R.string.today_no_alarm)
                : when(activity, alarm.getTriggerTime()), () -> open(activity, new Intent(AlarmClock.ACTION_SHOW_ALARMS))));
    }

    static void calendar(Activity activity, List<Item> items, long now) {
        Intent today = new Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.CONTENT_URI.buildUpon().appendPath("time").build(), now));
        String title = activity.getString(R.string.today_calendar);
        if (activity.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            boolean offered = declared(activity, Manifest.permission.READ_CALENDAR);
            items.add(new Item(R.drawable.ic_calendar, title, activity.getString(offered ? R.string.today_calendar_ask : R.string.today_calendar_open), () -> {
                if (offered) activity.requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, CALENDAR_REQUEST);
                else open(activity, today);
            }));
            return;
        }
        String[] fields = {CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY};
        Uri range = CalendarContract.Instances.CONTENT_URI.buildUpon().appendPath(Long.toString(now)).appendPath(Long.toString(now + 2 * DateUtils.DAY_IN_MILLIS)).build();
        int before = items.size();
        try (Cursor events = activity.getContentResolver().query(range, fields, "visible=1", null, "begin ASC")) {
            while (events != null && items.size() - before < 3 && events.moveToNext()) {
                long id = events.getLong(0), begin = events.getLong(2), end = events.getLong(3);
                boolean whole = events.getInt(4) != 0;
                // Whole-day events are stored in UTC.
                String time = whole ? DateUtils.formatDateRange(activity, new java.util.Formatter(), begin, begin, DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_ALL, "UTC").toString()
                        : when(activity, begin);
                String name = events.getString(1);
                items.add(new Item(R.drawable.ic_calendar, name == null || name.isEmpty() ? title : name, time, () -> open(activity,
                        new Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id))
                                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin).putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end))));
            }
        } catch (RuntimeException unavailable) { /* No calendar on this phone. */ }
        if (items.size() == before) items.add(new Item(R.drawable.ic_calendar, title, activity.getString(R.string.today_calendar_free), () -> open(activity, today)));
    }
    static boolean declared(android.content.Context activity, String permission) {
        try {
            String[] asked = activity.getPackageManager().getPackageInfo(activity.getPackageName(), PackageManager.GET_PERMISSIONS).requestedPermissions;
            return asked != null && java.util.Arrays.asList(asked).contains(permission);
        } catch (PackageManager.NameNotFoundException impossible) { return false; }
    }
    private static String when(Activity activity, long time) {
        return DateUtils.formatDateTime(activity, time, DateUtils.FORMAT_SHOW_TIME | (DateUtils.isToday(time) ? 0 : DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_ABBREV_WEEKDAY));
    }
    static int newFiles(Activity activity) {
        Calendar midnight = Calendar.getInstance();
        midnight.set(Calendar.HOUR_OF_DAY, 0); midnight.set(Calendar.MINUTE, 0); midnight.set(Calendar.SECOND, 0);
        try (Cursor files = activity.getContentResolver().query(MediaStore.Files.getContentUri("external"), new String[]{"_id"},
                "date_added>=? AND mime_type IS NOT NULL", new String[]{Long.toString(midnight.getTimeInMillis() / 1000)}, null)) {
            return files == null ? 0 : files.getCount();
        } catch (RuntimeException unavailable) { return 0; }
    }
    static void open(Activity activity, Intent intent) {
        try { activity.startActivity(intent); }
        catch (RuntimeException missing) { android.widget.Toast.makeText(activity, R.string.today_no_app, android.widget.Toast.LENGTH_SHORT).show(); }
    }

    private TodayFeed() {}
}
