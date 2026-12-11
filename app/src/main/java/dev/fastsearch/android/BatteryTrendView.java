package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import dev.fastsearch.core.BatteryTrend;

/** Decorative visualization. The caller shows the same min/max range as accessible text. */
// Programmatic-only decorative view with caller-supplied colors.
@android.annotation.SuppressLint("ViewConstructor")
final class BatteryTrendView extends View {
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int foreground, baseline;
    private double[] samples = new double[0];
    private double[] range;

    BatteryTrendView(Context context, int foreground, int baseline) {
        super(context);
        this.foreground = foreground;
        this.baseline = baseline;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void show(double[] next) {
        samples = next;
        range = BatteryTrend.range(next);
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (range == null || samples.length == 0) return;
        float size = getResources().getDisplayMetrics().density;
        float inset = 5*size, width = getWidth()-2*inset, height = getHeight()-2*inset;
        if (width <= 0 || height <= 0) return;
        double min = Math.min(0, range[0]), max = Math.max(0, range[1]);
        if (max-min < 1) { min -= .5; max += .5; }
        brush.setColor(baseline);
        brush.setStrokeWidth(size);
        float zero = inset+(float)((max/(max-min))*height);
        canvas.drawLine(inset, zero, inset+width, zero, brush);
        brush.setColor(foreground);
        brush.setStrokeWidth(2*size);
        brush.setStrokeCap(Paint.Cap.ROUND);
        float x0 = 0, y0 = 0;
        boolean connected = false;
        for (int i=0;i<samples.length;i++) {
            double value = samples[i];
            if (!Double.isFinite(value)) { connected = false; continue; }
            float x = inset + width*(BatteryTrend.LIMIT-samples.length+i)/(BatteryTrend.LIMIT-1);
            float y = inset + (float)((max-value)/(max-min))*height;
            if (connected) canvas.drawLine(x0,y0,x,y,brush);
            else canvas.drawCircle(x,y,1.8f*size,brush);
            x0=x; y0=y; connected=true;
        }
    }
}
