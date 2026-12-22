package dev.fastsearch.android;

import android.content.Context;
import android.os.SystemClock;
import android.text.format.DateUtils;
import android.text.format.Formatter;

import java.util.HashMap;
import java.util.Map;

/** Speed and time left, smoothed so the numbers stay readable. Main thread only. */
final class TransferPace {
    private static final class Sample { long at, bytes; double rate; }
    private final Map<String, Sample> samples = new HashMap<>();

    /** Returns an empty string until there is enough to say. Total below zero means unknown. */
    String describe(Context context, String id, long bytes, long total, boolean moving) {
        if (!moving) { samples.remove(id); return ""; }
        long now = SystemClock.elapsedRealtime();
        Sample sample = samples.get(id);
        if (sample == null || bytes < sample.bytes) {
            sample = new Sample();
            sample.at = now;
            sample.bytes = bytes;
            samples.put(id, sample);
            return "";
        }
        long elapsed = now - sample.at;
        if (elapsed >= 900) {
            double current = (bytes - sample.bytes) * 1000.0 / elapsed;
            sample.rate = sample.rate == 0 ? current : sample.rate * .65 + current * .35;
            sample.at = now;
            sample.bytes = bytes;
        }
        if (sample.rate < 1) return "";
        String speed = context.getString(R.string.download_speed, Formatter.formatShortFileSize(context, (long) sample.rate));
        if (total <= bytes) return speed;
        long seconds = (long) Math.ceil((total - bytes) / sample.rate);
        return seconds > 86_400 ? speed : context.getString(R.string.download_speed_left, speed, DateUtils.formatElapsedTime(seconds));
    }
}
