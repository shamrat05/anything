package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.View;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Short, quiet interface cues. Tones are generated in memory, follow the ringer and
 * Do Not Disturb like any system sound, and stay out of the way while media is playing.
 */
final class TouchFeedback {
    static final String HAPTICS = "haptics", SOUNDS = "sounds";
    private static final int RATE = 44_100;

    enum Cue {
        TAP(null),
        OPEN(new float[][]{{392, .0f, .085f, .16f}, {587, .035f, .12f, .13f}}),
        CLOSE(new float[][]{{587, .0f, .07f, .12f}, {392, .035f, .1f, .13f}}),
        /** The pull has gone far enough; releasing now refreshes. */
        READY(new float[][]{{880, .0f, .05f, .15f}}),
        CANCEL(null),
        REFRESH(new float[][]{{523, .0f, .09f, .14f}, {698, .05f, .13f, .13f}}),
        DONE(new float[][]{{659, .0f, .13f, .14f}, {988, .075f, .26f, .15f}}),
        ERROR(new float[][]{{294, .0f, .12f, .18f}, {220, .09f, .2f, .18f}});
        /** Frequency, start, length and level of each note. */
        final float[][] notes;
        private AudioTrack track;
        Cue(float[][] notes) { this.notes = notes; }
    }

    private static final ExecutorService PLAYER = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "interface-cues");
        thread.setDaemon(true);
        return thread;
    });

    private TouchFeedback() {}

    static void play(View source, Cue cue) {
        if (source == null) return;
        Context context = source.getContext();
        SharedPreferences preferences = context.getSharedPreferences("ui", 0);
        if (preferences.getBoolean(HAPTICS, true)) source.performHapticFeedback(haptic(cue));
        if (cue.notes != null && preferences.getBoolean(SOUNDS, true)) sound(context.getApplicationContext(), cue);
    }

    private static int haptic(Cue cue) {
        switch (cue) {
            case READY: return Build.VERSION.SDK_INT >= 34 ? HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
                    : HapticFeedbackConstants.CONTEXT_CLICK;
            case CANCEL: return Build.VERSION.SDK_INT >= 34 ? HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
                    : HapticFeedbackConstants.CLOCK_TICK;
            case OPEN: return Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.GESTURE_START
                    : HapticFeedbackConstants.CONTEXT_CLICK;
            case CLOSE: return Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.GESTURE_END
                    : HapticFeedbackConstants.CLOCK_TICK;
            case DONE: return Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.VIRTUAL_KEY;
            case ERROR: return Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.REJECT
                    : HapticFeedbackConstants.LONG_PRESS;
            default: return HapticFeedbackConstants.CONTEXT_CLICK;
        }
    }

    private static void sound(Context app, Cue cue) {
        AudioManager audio = app.getSystemService(AudioManager.class);
        if (audio == null || audio.isMusicActive() || audio.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) return;
        PLAYER.execute(() -> {
            try {
                AudioTrack track = cue.track;
                if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
                    if (track != null) track.release();
                    track = cue.track = create(render(cue.notes));
                    if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
                } else {
                    track.stop();
                    track.reloadStaticData();
                }
                track.play();
            } catch (RuntimeException unavailable) { /* A cue is never worth interrupting an action. */ }
        });
    }

    private static AudioTrack create(short[] wave) {
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(wave.length * 2).build();
        track.write(wave, 0, wave.length);
        return track;
    }

    /** Soft marimba-like notes: a fast fade in, two quiet overtones and an exponential tail. */
    static short[] render(float[][] notes) {
        float length = 0;
        for (float[] note : notes) length = Math.max(length, note[1] + note[2]);
        float[] mix = new float[(int) (length * RATE) + 1];
        for (float[] note : notes) {
            int start = (int) (note[1] * RATE), count = (int) (note[2] * RATE);
            for (int i = 0; i < count && start + i < mix.length; i++) {
                double t = i / (double) RATE, left = 1 - i / (double) count;
                double envelope = Math.min(1, t / .004) * Math.exp(-5 * i / (double) count) * Math.min(1, left * 8);
                double phase = 2 * Math.PI * note[0] * t;
                mix[start + i] += (float) (note[3] * envelope * (Math.sin(phase)
                        + .22 * Math.sin(phase * 2) * Math.exp(-30 * t) + .1 * Math.sin(phase * 4) * Math.exp(-70 * t)));
            }
        }
        short[] wave = new short[mix.length];
        for (int i = 0; i < mix.length; i++) wave[i] = (short) (Math.max(-1, Math.min(1, mix[i])) * 32767);
        return wave;
    }
}
