package dev.fastsearch.android;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.time.LocalDate;
import java.util.function.IntConsumer;

/** The phone counts steps by itself, from its last restart. This only remembers where each day began; nothing runs in between. */
public final class StepCounter extends BroadcastReceiver {
    static final int REQUEST = 34;
    private static final String PERMISSION = "android.permission.ACTIVITY_RECOGNITION";

    static boolean exists(Context context) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        return sensors != null && sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null && (allowed(context) || TodayFeed.declared(context, PERMISSION));
    }
    static boolean allowed(Context context) { return Build.VERSION.SDK_INT < 29 || context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED; }
    static void ask(android.app.Activity activity) { activity.requestPermissions(new String[]{PERMISSION}, REQUEST); }
    private static SharedPreferences prefs(Context context) { return context.getSharedPreferences("steps", Context.MODE_PRIVATE); }

    /** Everything the sensor counted since the phone was last switched on. */
    static int sinceRestart(Context context) { return prefs(context).getInt("last", 0); }
    static int goal(Context context) { return prefs(context).getInt("goal", 6000); }
    static void goal(Context context, int steps) { prefs(context).edit().putInt("goal", steps).apply(); }

    /** Steps of the last seven days, today last. */
    static int[] week(Context context) {
        SharedPreferences saved = prefs(context);
        long today = LocalDate.now().toEpochDay();
        int[] days = new int[7];
        for (int i = 0; i < 6; i++) days[i] = saved.getInt("day" + (today - 6 + i), 0);
        if (saved.getLong("day", 0) == today) days[6] = saved.getInt("carry", 0) + saved.getInt("last", 0) - saved.getInt("base", 0);
        return days;
    }

    /** Listens until the caller stops it. The first value arrives at once. */
    static Runnable follow(Context context, IntConsumer today) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        Sensor steps = sensors == null || !allowed(context) ? null : sensors.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
        if (steps == null) return () -> {};
        Context app = context.getApplicationContext();
        SensorEventListener listener = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) { today.accept(record(app, Math.round(event.values[0]))); }
            @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };
        sensors.registerListener(listener, steps, SensorManager.SENSOR_DELAY_UI);
        midnight(app);
        return () -> sensors.unregisterListener(listener);
    }

    private static synchronized int record(Context context, int count) {
        SharedPreferences saved = prefs(context);
        SharedPreferences.Editor next = saved.edit();
        long day = LocalDate.now().toEpochDay(), old = saved.getLong("day", 0);
        boolean restartedToday = java.time.Instant.ofEpochMilli(System.currentTimeMillis() - SystemClock.elapsedRealtime())
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toEpochDay() == day;
        int base = saved.getInt("base", 0), carry = saved.getInt("carry", 0), last = saved.getInt("last", 0);
        boolean restarted = count < last;
        if (day != old) {
            if (old != 0) next.putInt("day" + old, carry + last - base).remove("day" + (old - 40));
            // Without a reading from yesterday, steps before now cannot be told apart from older ones.
            base = restartedToday ? 0 : old == day - 1 && !restarted ? last : count;
            carry = 0;
        } else if (restarted) { carry += last - base; base = 0; }
        next.putLong("day", day).putInt("base", base).putInt("carry", carry).putInt("last", count).apply();
        return Math.max(0, carry + count - base);
    }

    /** One reading around midnight, so that a day ends where the next begins. */
    private static void midnight(Context context) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        long at = LocalDate.now().plusDays(1).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() + 5_000;
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, PendingIntent.getBroadcast(context, REQUEST, new Intent(context, StepCounter.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
    }
    @Override public void onReceive(Context context, Intent intent) {
        PendingResult result = goAsync();
        Handler main = new Handler(Looper.getMainLooper());
        Runnable[] stop = {null};
        boolean[] over = {false};
        Runnable end = () -> { if (over[0]) return; over[0] = true; if (stop[0] != null) stop[0].run(); result.finish(); };
        stop[0] = follow(context, steps -> main.post(end));
        main.postDelayed(end, 4000);
    }
}
