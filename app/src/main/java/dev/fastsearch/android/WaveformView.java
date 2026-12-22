package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** A PCM recording as bars. The kept part is coloured and its ends can be dragged. */
final class WaveformView extends View {
    static final int RANGE = 0, POINT = 1, NONE = 2;
    interface Moved { void to(float start, float end, boolean done); }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int kept, left, handle, head;
    private final Moved moved;
    private float[] bars = new float[0];
    private float start, end = 1, playing = -1;
    private int mode, held = -1;

    WaveformView(Context context, UiTheme theme, Moved moved) {
        super(context);
        this.moved = moved;
        kept = IconShape.solid(theme, IconShape.PINK);
        left = IconShape.container(theme, IconShape.SLATE);
        handle = theme.ink;
        head = theme.accent;
        paint.setStrokeCap(Paint.Cap.ROUND);
        setPadding(dp(18), dp(14), dp(18), dp(14));
        setBackground(AppSheet.shape(theme.card, dp(28)));
    }

    void show(float[] bars) { this.bars = bars; invalidate(); }
    void mode(int mode) { this.mode = mode; invalidate(); }
    void select(float start, float end) { this.start = start; this.end = end; invalidate(); }
    /** Where the player is, from 0 to 1; below zero when nothing plays. */
    void playing(float at) { playing = at; invalidate(); }

    /** The loudest value in each slice, read from a few places so that long files stay quick. */
    static float[] read(File file, PcmWavStage.Layout layout, int count) throws IOException {
        float[] result = new float[count];
        float top = .02f;
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long frames = layout.frames();
            byte[] piece = new byte[layout.frameBytes * 256];
            for (int i = 0; i < count; i++) {
                long from = frames * i / count, to = Math.max(from + 1, frames * (i + 1) / count);
                for (int look = 0; look < 6; look++) {
                    long at = from + (to - from) * look / 6;
                    int size = (int) Math.min(piece.length, (frames - at) * layout.frameBytes);
                    if (size <= 0) break;
                    input.seek(layout.offset + at * layout.frameBytes);
                    input.readFully(piece, 0, size);
                    int step = layout.bits / 8;
                    for (int p = 0; p + step <= size; p += step) {
                        float value = step == 1 ? Math.abs((piece[p] & 255) - 128) / 128f
                                : Math.abs((short) (piece[p] & 255 | piece[p + 1] << 8)) / 32768f;
                        if (value > result[i]) result[i] = value;
                    }
                }
                top = Math.max(top, result[i]);
            }
        }
        for (int i = 0; i < count; i++) result[i] /= top;
        return result;
    }

    private float x(float part) { return getPaddingLeft() + part * (getWidth() - getPaddingLeft() - getPaddingRight()); }

    @Override protected void onDraw(Canvas canvas) {
        float middle = getHeight() / 2f, room = middle - getPaddingTop() - dp(4);
        float gap = (x(1) - x(0)) / Math.max(1, bars.length);
        paint.setStrokeWidth(Math.max(dp(1), gap * .55f));
        for (int i = 0; i < bars.length; i++) {
            float part = (i + .5f) / bars.length, half = Math.max(dp(1), bars[i] * room);
            boolean inside = mode == NONE || mode == POINT && part <= start || mode == RANGE && part >= start && part <= end;
            paint.setColor(inside ? kept : left);
            canvas.drawLine(x(part), middle - half, x(part), middle + half, paint);
        }
        if (mode != NONE && bars.length > 0) {
            grip(canvas, start);
            if (mode == RANGE) grip(canvas, end);
        }
        if (playing >= 0) {
            paint.setColor(head);
            paint.setStrokeWidth(dp(2));
            canvas.drawLine(x(playing), getPaddingTop(), x(playing), getHeight() - getPaddingBottom(), paint);
        }
    }
    private void grip(Canvas canvas, float part) {
        paint.setColor(handle);
        paint.setStrokeWidth(dp(3));
        canvas.drawLine(x(part), getPaddingTop(), x(part), getHeight() - getPaddingBottom(), paint);
        canvas.drawCircle(x(part), getHeight() / 2f, dp(held >= 0 ? 10 : 8), paint);
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (mode == NONE || !isEnabled() || bars.length == 0) return false;
        float part = Math.max(0, Math.min(1, (event.getX() - x(0)) / Math.max(1, x(1) - x(0))));
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                held = mode == POINT || Math.abs(part - start) < Math.abs(part - end) ? 0 : 1;
                getParent().requestDisallowInterceptTouchEvent(true);
                TouchFeedback.play(this, TouchFeedback.Cue.TAP);
                // fall through
            case MotionEvent.ACTION_MOVE:
                if (held == 0) start = mode == POINT ? part : Math.min(part, end - .002f);
                else end = Math.max(part, start + .002f);
                start = Math.max(0, start);
                moved.to(start, end, false);
                invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                held = -1;
                moved.to(start, end, true);
                invalidate();
                return true;
            default: return false;
        }
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
