package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.animation.PathInterpolator;

/** A soft scalloped badge that can settle into a rounded square. */
final class CookieShape extends Drawable {
    private static final int STEPS = 144;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final int petals;
    private int alpha = 255, color;
    private float square;
    private ValueAnimator morph;

    CookieShape(int color, int petals) {
        this.color = color; this.petals = petals; paint.setColor(color);
    }

    /** 0 is scalloped, 1 is a rounded square. */
    void morphTo(float target, boolean animate) {
        if (morph != null) { morph.cancel(); morph = null; }
        if (!animate || square == target || !ValueAnimator.areAnimatorsEnabled()) { settle(target); return; }
        ValueAnimator next = ValueAnimator.ofFloat(square, target);
        next.setDuration(260L);
        next.setInterpolator(new PathInterpolator(.2f, 0f, 0f, 1f));
        next.addUpdateListener(frame -> settle((float) frame.getAnimatedValue()));
        morph = next;
        next.start();
    }

    private void settle(float value) { square = value; rebuild(getBounds()); invalidateSelf(); }

    @Override protected void onBoundsChange(Rect bounds) { rebuild(bounds); }

    private void rebuild(Rect bounds) { trace(path, bounds, petals, square); }

    static void trace(Path path, Rect bounds, int petals, float square) {
        path.rewind();
        float radius = Math.min(bounds.width(), bounds.height()) / 2f;
        if (radius <= 0) return;
        float x = bounds.exactCenterX(), y = bounds.exactCenterY();
        for (int i = 0; i < STEPS; i++) {
            double turn = Math.PI * 2 * i / STEPS;
            double cos = Math.cos(turn), sin = Math.sin(turn);
            double scallop = .935 + .065 * Math.cos(petals * turn);
            // A superellipse keeps the pressed-in state smooth, without a visible corner join.
            double box = .92 / Math.pow(Math.pow(Math.abs(cos), 5) + Math.pow(Math.abs(sin), 5), .2);
            double reach = radius * (scallop * (1 - square) + Math.min(box, 1.12) * square);
            float px = x + (float) (cos * reach), py = y + (float) (sin * reach);
            if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
        }
        path.close();
    }

    @Override public void draw(Canvas canvas) { canvas.drawPath(path, paint); }
    @Override public void getOutline(Outline outline) { outline.setEmpty(); }
    @Override public void setAlpha(int value) {
        alpha = value; paint.setColor(color); paint.setAlpha((color >>> 24) * alpha / 255); invalidateSelf();
    }
    @Override public int getAlpha() { return alpha; }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
