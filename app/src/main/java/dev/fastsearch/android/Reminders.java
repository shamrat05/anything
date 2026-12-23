package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.text.format.DateUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** Reminders and meetings. They are kept on the phone, and one alarm at a time waits for the next of them. */
public final class Reminders extends BroadcastReceiver {
    static final int REQUEST = 35;
    static final int ONCE = 0, DAILY = 1, WEEKLY = 2, MONTHLY = 3;
    static final String TODAY = "dev.fastsearch.android.OPEN_TODAY";
    private static final String CHANNEL = "reminders", LIST = "list", ID = "id", RING = "ring", DONE = "done", LATER = "later";
    static final class Item {
        long id, time, end, told, snooze;
        String title = "", link = "", place = "", note = "";
        boolean meeting, done;
        int before, repeat;
        /** The next moment to say something, 0 for never again. */
        long next() {
            if (done) return 0;
            long first = time - before * DateUtils.MINUTE_IN_MILLIS, next = Long.MAX_VALUE;
            if (snooze > told) next = snooze;
            if (first > told) next = Math.min(next, first);
            if (time > told) next = Math.min(next, time);
            return next == Long.MAX_VALUE ? 0 : next;
        }
        private JSONObject write() throws JSONException {
            return new JSONObject().put("id", id).put("time", time).put("end", end).put("told", told).put("snooze", snooze).put("title", title).put("link", link)
                    .put("place", place).put("note", note).put("meeting", meeting).put("done", done).put("before", before).put("repeat", repeat);
        }
        private static Item read(JSONObject from) {
            Item item = new Item();
            item.id = from.optLong("id"); item.time = from.optLong("time"); item.end = from.optLong("end"); item.told = from.optLong("told"); item.snooze = from.optLong("snooze");
            item.title = from.optString("title"); item.link = from.optString("link"); item.place = from.optString("place"); item.note = from.optString("note");
            item.meeting = from.optBoolean("meeting"); item.done = from.optBoolean("done"); item.before = from.optInt("before"); item.repeat = from.optInt("repeat");
            return item;
        }
    }

    private static SharedPreferences prefs(Context context) { return context.getSharedPreferences("reminders", Context.MODE_PRIVATE); }
    static synchronized List<Item> list(Context context) {
        List<Item> items = new ArrayList<>();
        try {
            JSONArray saved = new JSONArray(prefs(context).getString(LIST, "[]"));
            for (int i = 0; i < saved.length(); i++) items.add(Item.read(saved.getJSONObject(i)));
        } catch (JSONException damaged) { /* What could be read stays. */ }
        items.sort((a, b) -> Long.compare(a.time, b.time));
        return items;
    }
    private static synchronized void write(Context context, List<Item> items) {
        JSONArray all = new JSONArray();
        long old = System.currentTimeMillis() - 30 * DateUtils.DAY_IN_MILLIS;
        // What is long over does not have to be kept.
        try { for (Item item : items) if (item.time > old || item.repeat != ONCE && !item.done) all.put(item.write()); } catch (JSONException impossible) { return; }
        prefs(context).edit().putString(LIST, all.toString()).commit();
    }
    static synchronized Item find(Context context, long id) { for (Item item : list(context)) if (item.id == id) return item; return null; }
    /** Not over yet, or missed today. */
    static List<Item> open(Context context, long until) {
        List<Item> open = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (Item item : list(context)) {
            if (item.done || item.time >= until) continue;
            if (item.meeting ? Math.max(item.end, item.time) > now : item.time > now - DateUtils.DAY_IN_MILLIS) open.add(item);
        }
        return open;
    }
    static synchronized void save(Context context, Item item) {
        List<Item> items = list(context);
        items.removeIf(old -> old.id == item.id);
        if (item.id == 0) item.id = System.currentTimeMillis();
        items.add(item);
        write(context, items);
        schedule(context);
    }
    static synchronized void remove(Context context, long id) {
        List<Item> items = list(context);
        items.removeIf(old -> old.id == id);
        write(context, items);
        quiet(context, id);
        schedule(context);
    }
    static synchronized void finish(Context context, Item item) {
        if (item.repeat == ONCE) item.done = true;
        else again(item);
        item.snooze = 0;
        save(context, item);
        quiet(context, item.id);
    }
    /** A note that was renamed or moved keeps its reminder; a deleted one loses it. */
    static synchronized void carried(Context context, File from, File to) {
        List<Item> items = list(context);
        boolean changed = false;
        for (Item item : items) if (item.note.equals(from.getPath())) { item.note = to.getPath(); changed = true; }
        if (changed) write(context, items);
    }
    /** The first time still ahead, on the same day of the week or month. */
    private static void again(Item item) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(item.time);
        int number = day.get(Calendar.DAY_OF_MONTH);
        long length = item.end - item.time, now = System.currentTimeMillis();
        do {
            if (item.repeat == MONTHLY) { day.set(Calendar.DAY_OF_MONTH, 1); day.add(Calendar.MONTH, 1); day.set(Calendar.DAY_OF_MONTH, Math.min(number, day.getActualMaximum(Calendar.DAY_OF_MONTH))); }
            else day.add(Calendar.DAY_OF_MONTH, item.repeat == WEEKLY ? 7 : 1);
        } while (day.getTimeInMillis() <= now);
        item.time = day.getTimeInMillis();
        item.end = item.time + length;
    }

    // ---- alarms

    static synchronized void schedule(Context context) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        long next = Long.MAX_VALUE;
        for (Item item : list(context)) { long at = item.next(); if (at > 0) next = Math.min(next, at); }
        PendingIntent ring = PendingIntent.getBroadcast(context, 0, new Intent(context, Reminders.class).setAction(RING), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        if (next == Long.MAX_VALUE) { alarms.cancel(ring); return; }
        next = Math.max(next, System.currentTimeMillis() + 500);
        try {
            if (exact(context)) { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, ring); return; }
        } catch (SecurityException withdrawn) { /* A few minutes late is better than never. */ }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, ring);
    }
    static boolean exact(Context context) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        return Build.VERSION.SDK_INT < 31 || alarms != null && alarms.canScheduleExactAlarms();
    }
    static boolean heard(Context context) { return Build.VERSION.SDK_INT < 33 || context.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED; }
    static void ask(Activity activity) {
        if (heard(activity)) return;
        if (activity instanceof ShareTextActivity) ((ShareTextActivity) activity).ask();
        activity.requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQUEST);
    }
    /** Changes whenever the list does. */
    static int stamp(Context context) { return prefs(context).getString(LIST, "").hashCode(); }

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (DONE.equals(action) || LATER.equals(action)) {
            Item item = find(context, intent.getLongExtra(ID, 0));
            if (item == null) return;
            if (DONE.equals(action)) {
                // One that repeats has already moved on to its next time.
                if (item.repeat == ONCE) finish(context, item); else { item.snooze = 0; save(context, item); quiet(context, item.id); }
                return;
            }
            item.snooze = System.currentTimeMillis() + 10 * DateUtils.MINUTE_IN_MILLIS;
            save(context, item);
            quiet(context, item.id);
            return;
        }
        // The phone was started, its clock was moved, or the time has come: the same look at the list does for all.
        long now = System.currentTimeMillis();
        List<Item> items = list(context);
        for (Item item : items) {
            long at = item.next();
            if (at == 0 || at > now + 1000) continue;
            boolean begun = item.time <= now + 1000;
            item.told = Math.max(now, at);
            if (now - at < DateUtils.DAY_IN_MILLIS) tell(context, item);
            if (begun && item.repeat != ONCE) again(item);
        }
        write(context, items);
        schedule(context);
    }

    private static int number(long id) { return 0x40000000 | (int) (id & 0x3FFFFFFF); }
    private static void quiet(Context context, long id) { context.getSystemService(NotificationManager.class).cancel(number(id)); }
    private static PendingIntent press(Context context, String action, Item item) {
        return PendingIntent.getBroadcast(context, number(item.id), new Intent(context, Reminders.class).setAction(action).setData(Uri.parse("reminder:" + item.id)).putExtra(ID, item.id),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
    private static void tell(Context context, Item item) {
        NotificationManager notices = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, context.getString(R.string.plan_channel), NotificationManager.IMPORTANCE_HIGH);
        channel.enableVibration(true);
        notices.createNotificationChannel(channel);
        Intent open = !item.note.isEmpty() && new File(item.note).exists() ? NotesActivity.note(context, new File(item.note)) : new Intent(context, MainActivity.class).setAction(TODAY);
        PendingIntent show = PendingIntent.getActivity(context, number(item.id), open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder notice = new Notification.Builder(context, CHANNEL).setSmallIcon(item.meeting ? R.drawable.ic_calendar : R.drawable.ic_alarm)
                .setContentTitle(item.title.isEmpty() ? context.getString(item.meeting ? R.string.plan_meeting : R.string.plan_reminder) : item.title)
                .setContentText(time(context, item.time) + (item.place.isEmpty() ? "" : " \u00b7 " + item.place))
                .setCategory(item.meeting ? Notification.CATEGORY_EVENT : Notification.CATEGORY_REMINDER).setColor(0xFF2F6FED)
                .setContentIntent(show).setAutoCancel(true).setWhen(item.time).setShowWhen(true);
        if (item.time > System.currentTimeMillis()) notice.setUsesChronometer(true).setChronometerCountDown(true);
        if (!item.link.isEmpty()) notice.addAction(new Notification.Action.Builder(null, context.getString(R.string.plan_join),
                PendingIntent.getActivity(context, number(item.id), link(item.link).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)).build());
        notice.addAction(new Notification.Action.Builder(null, context.getString(R.string.plan_later), press(context, LATER, item)).build());
        notice.addAction(new Notification.Action.Builder(null, context.getString(R.string.notes_done), press(context, DONE, item)).build());
        try { notices.notify(number(item.id), notice.build()); } catch (SecurityException refused) { /* It still stands on the Today page. */ }
    }
    /** The app of the meeting takes its own link; else the phone's browser does. */
    static Intent link(String address) { return new Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE); }
    static String time(Context context, long time) {
        long now = System.currentTimeMillis();
        String clock = DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_TIME);
        if (DateUtils.isToday(time)) return clock;
        if (DateUtils.isToday(time - DateUtils.DAY_IN_MILLIS)) return context.getString(R.string.plan_tomorrow) + " " + clock;
        boolean near = time > now && time - now < 6 * DateUtils.DAY_IN_MILLIS;
        return DateUtils.formatDateTime(context, time, DateUtils.FORMAT_SHOW_TIME | DateUtils.FORMAT_SHOW_WEEKDAY | DateUtils.FORMAT_ABBREV_ALL | (near ? 0 : DateUtils.FORMAT_SHOW_DATE));
    }
}
