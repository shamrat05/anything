package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;
import android.widget.ProgressBar;

/** The one progress line of the app: a wave that travels while something is being done, on a quiet rounded track. */
final class WaveBar extends Drawable implements Animatable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float density;
    private final boolean endless;
    private int color;
    private boolean running;
    private float shown = -1;
    private long started, last;

    static ProgressBar create(Context context) {
        ProgressBar bar = new ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        int color = UiTheme.resolve(context).accent;
        float density = context.getResources().getDisplayMetrics().density;
        bar.setProgressDrawable(new WaveBar(color, density, false));
        bar.setIndeterminateDrawable(new WaveBar(color, density, true));
        bar.setMinimumHeight(0);
        return bar;
    }
    /** Follows a track or a video: it travels while playing and lies flat while paused. */
    static WaveBar scrubber(int color, float density) { WaveBar bar = new WaveBar(color, density, false); bar.scrub = true; return bar; }
    private boolean scrub, moving;
    private float lift;
    void moving(boolean on) { if (moving == on) return; moving = on; invalidateSelf(); }
    private WaveBar(int color, float density, boolean endless) {
        this.color = color; this.density = density; this.endless = endless;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }
    private static boolean moves() { return ValueAnimator.areAnimatorsEnabled(); }

    @Override public void draw(Canvas canvas) {
        Rect box = getBounds();
        float high = box.height(), line = Math.max(1.5f * density, Math.min(4 * density, high * .5f)), wide = box.width() - line;
        if (wide <= 0) return;
        float left = box.left + line / 2, middle = box.exactCenterY(), swing = Math.max(0, (high - line) / 2);
        long now = SystemClock.uptimeMillis();
        paint.setStrokeWidth(line);
        paint.setColor(color & 0xFFFFFF | 0x33000000);
        if (endless) {
            canvas.drawLine(left, middle, left + wide, middle, paint);
            paint.setColor(color);
            float part = moves() ? (now - started) % 1500 / 1500f : .35f, head = ease(Math.min(1, part * 1.45f)), tail = ease(Math.max(0, part * 1.45f - .45f));
            wave(canvas, left + wide * tail, left + wide * head, middle, swing, now);
            if (running && moves()) invalidateSelf();
            return;
        }
        float wanted = getLevel() / 10_000f;
        if (shown < 0 || scrub || !moves()) shown = wanted;
        shown += (wanted - shown) * Math.min(1, Math.max(1, now - last) / 140f);
        if (scrub) {
            float aim = moving ? 1 : 0, step = Math.min(1, Math.max(1, now - last) / 260f);
            lift = moves() ? lift + Math.max(-step, Math.min(step, aim - lift)) : aim;
            swing *= lift;
        }
        last = now;
        boolean arriving = scrub ? moves() && (moving || lift > 0) : Math.abs(wanted - shown) > .002f;
        if (!arriving || scrub) shown = wanted;
        float end = left + wide * shown;
        float gap = scrub ? line * 2.4f : line * 1.8f;
        if (end + gap < left + wide) canvas.drawLine(end + gap, middle, left + wide, middle, paint);
        if (scrub && (end -= gap) < left + line) return;
        paint.setColor(color);
        if (shown > 0) wave(canvas, left, end, middle, shown >= 1 ? 0 : swing, now);
        if (arriving) invalidateSelf();
    }
    private static float ease(float part) { return part * part * (3 - 2 * part); }
    private void wave(Canvas canvas, float from, float to, float middle, float swing, long now) {
        if (to <= from) return;
        if (swing < density) { canvas.drawLine(from, middle, to, middle, paint); return; }
        float length = 26 * density, shift = moves() ? now % 1000 / 1000f : 0;
        path.rewind();
        for (float x = from; ; x = Math.min(to, x + 2 * density)) {
            // Flat where it begins and ends, so the round caps stay on the line.
            float edge = Math.min(1, Math.min(x - from, to - x) / (8 * density));
            float y = middle + swing * edge * (float) Math.sin((x / length - shift) * 2 * Math.PI);
            if (x == from) path.moveTo(x, y); else path.lineTo(x, y);
            if (x >= to) break;
        }
        canvas.drawPath(path, paint);
    }

    @Override protected boolean onLevelChange(int level) { invalidateSelf(); return true; }
    @Override public boolean isStateful() { return true; }
    @Override public void setTintList(ColorStateList tint) { if (tint != null) { color = tint.getDefaultColor(); invalidateSelf(); } }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(android.graphics.ColorFilter filter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public void start() { if (running) return; running = true; started = SystemClock.uptimeMillis(); invalidateSelf(); }
    @Override public void stop() { running = false; }
    @Override public boolean isRunning() { return running; }
}
