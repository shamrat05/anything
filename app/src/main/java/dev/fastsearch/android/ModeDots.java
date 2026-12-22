package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** Two small marks under the search row: Search and Files. The lit one stretches as a swipe moves across. */
final class ModeDots extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int active, rest;
    private float position;

    ModeDots(Context context, UiTheme theme) {
        super(context);
        active = theme.accent;
        rest = theme.line;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void show(boolean files) { set(files ? 1 : 0); }
    /** Progress runs from 0 to 1 toward the other mode. */
    void drag(float progress, boolean fromFiles) { set(fromFiles ? 1 - progress : progress); }
    private void set(float value) { if (position != value) { position = value; invalidate(); } }

    @Override protected void onDraw(Canvas canvas) {
        float density = getResources().getDisplayMetrics().density, dot = 4 * density, wide = 16 * density, gap = 5 * density;
        float at = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 1 - position : position;
        float first = wide + (dot - wide) * at, second = dot + (wide - dot) * at;
        float left = (getWidth() - first - gap - second) / 2, top = (getHeight() - dot) / 2;
        paint.setColor(blend(active, rest, at));
        canvas.drawRoundRect(left, top, left + first, top + dot, dot / 2, dot / 2, paint);
        paint.setColor(blend(rest, active, at));
        canvas.drawRoundRect(left + first + gap, top, left + first + gap + second, top + dot, dot / 2, dot / 2, paint);
    }

    private static int blend(int from, int to, float amount) {
        return (Integer) new android.animation.ArgbEvaluator().evaluate(amount, from, to);
    }
}
