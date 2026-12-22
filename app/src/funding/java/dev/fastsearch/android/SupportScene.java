package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** A beating heart with everything the app looks after circling around it. A tap sends the circle outwards. */
@SuppressLint("ViewConstructor")
final class SupportScene extends View {
    private static final int[] AROUND = {R.drawable.ic_photo, R.drawable.ic_audio, R.drawable.ic_folder, R.drawable.ic_document,
            R.drawable.ic_archive, R.drawable.ic_storage_map, R.drawable.ic_navigation_globe};
    private final Drawable heart;
    private final Drawable[] around = new Drawable[AROUND.length];
    private final ValueAnimator clock = ValueAnimator.ofFloat(0, 1);
    private float turn, beat, burst;
    private ValueAnimator bursting;

    SupportScene(Activity activity, UiTheme theme) {
        super(activity);
        heart = IconShape.of(activity, theme, R.drawable.ic_support_heart, 96);
        for (int i = 0; i < AROUND.length; i++) around[i] = IconShape.of(activity, theme, AROUND[i], 44);
        clock.setDuration(24_000);
        clock.setRepeatCount(ValueAnimator.INFINITE);
        clock.setInterpolator(new LinearInterpolator());
        clock.addUpdateListener(frame -> {
            turn = (float) frame.getAnimatedValue();
            // Two quick beats and a rest, twenty times a turn.
            float at = turn * 20 % 1;
            beat = pulse(at, .12f) + .6f * pulse(at, .34f);
            invalidate();
        });
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setOnClickListener(view -> celebrate());
    }
    private static float pulse(float at, float middle) {
        float away = Math.abs(at - middle) / .11f;
        return away >= 1 ? 0 : (float) (.5 + .5 * Math.cos(Math.PI * away));
    }
    void celebrate() {
        TouchFeedback.play(this, TouchFeedback.Cue.DONE);
        if (!ValueAnimator.areAnimatorsEnabled() || bursting != null && bursting.isRunning()) return;
        bursting = ValueAnimator.ofFloat(0, 1);
        bursting.setDuration(900);
        bursting.addUpdateListener(frame -> { burst = (float) Math.sin(Math.PI * (float) frame.getAnimatedValue()); invalidate(); });
        bursting.start();
    }
    @Override protected void onVisibilityChanged(View changed, int visibility) { super.onVisibilityChanged(changed, visibility); run(); }
    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); run(); }
    @Override protected void onDetachedFromWindow() { clock.cancel(); if (bursting != null) bursting.cancel(); super.onDetachedFromWindow(); }
    private void run() {
        if (clock == null) return;
        if (isAttachedToWindow() && isShown() && ValueAnimator.areAnimatorsEnabled()) { if (!clock.isStarted()) clock.start(); }
        else clock.cancel();
    }

    @Override protected void onMeasure(int width, int height) { setMeasuredDimension(MeasureSpec.getSize(width), dp(236)); }
    @Override protected void onDraw(Canvas canvas) {
        float x = getWidth() / 2f, y = getHeight() / 2f, high = dp(88), wide = Math.min(x - dp(30), dp(140));
        for (int i = 0; i < around.length; i++) {
            double angle = 2 * Math.PI * (turn + i / (float) around.length) - Math.PI / 2;
            float far = 1 + .16f * burst;
            float px = x + (float) Math.cos(angle) * wide * far, py = y + (float) Math.sin(angle) * high * far;
            // The lower half of the circle is nearer.
            float size = dp(44) * (.86f + .14f * (float) Math.sin(angle)) * (1 + .25f * burst);
            draw(canvas, around[i], px, py, size);
        }
        draw(canvas, heart, x, y, dp(96) * (1 + .07f * beat + .18f * burst));
    }
    private static void draw(Canvas canvas, Drawable drawable, float x, float y, float size) {
        drawable.setBounds(Math.round(x - size / 2), Math.round(y - size / 2), Math.round(x + size / 2), Math.round(y + size / 2));
        drawable.draw(canvas);
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
