package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

/** Two views above each other or side by side, with a handle between them that moves the split. */
final class PaneSplit extends ViewGroup {
    private static final float LEAST = .16f;
    private final View first, second;
    private final Handle handle;
    private final Runnable settled;
    private boolean stacked;
    private float share = .5f;

    PaneSplit(Context context, UiTheme theme, View first, View second, Runnable settled) {
        super(context);
        this.first = first;
        this.second = second;
        this.settled = settled;
        handle = new Handle(context, theme);
        addView(first);
        addView(second);
        addView(handle);
    }

    boolean stacked() { return stacked; }
    float share() { return share; }
    void arrange(boolean stacked, float share) {
        this.stacked = stacked;
        this.share = clamp(share);
        requestLayout();
        handle.invalidate();
    }

    private static float clamp(float value) { return Math.max(LEAST, Math.min(1 - LEAST, value)); }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec), bar = dp(stacked ? 20 : 14);
        int room = Math.max(0, (stacked ? height : width) - bar), one = Math.round(room * share);
        if (stacked) {
            size(first, width, one); size(second, width, room - one); size(handle, width, bar);
        } else {
            size(first, one, height); size(second, room - one, height); size(handle, bar, height);
        }
        setMeasuredDimension(width, height);
    }
    private static void size(View view, int width, int height) {
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int at = 0;
        for (View view : new View[]{first, handle, second}) {
            if (stacked) view.layout(0, at, view.getMeasuredWidth(), at + view.getMeasuredHeight());
            else view.layout(at, 0, at + view.getMeasuredWidth(), view.getMeasuredHeight());
            at += stacked ? view.getMeasuredHeight() : view.getMeasuredWidth();
        }
    }

    private final class Handle extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int quiet, active, slop;
        private float from, fromShare;
        private long tapped;
        private boolean dragging;

        Handle(Context context, UiTheme theme) {
            super(context);
            quiet = theme.muted;
            active = theme.accent;
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            setFocusable(true);
            setContentDescription(context.getString(R.string.pane_resize));
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setColor(dragging ? active : quiet);
            paint.setAlpha(dragging ? 255 : 130);
            float half = dp(dragging ? 26 : 18), thick = dp(2), x = getWidth() / 2f, y = getHeight() / 2f;
            if (stacked) canvas.drawRoundRect(x - half, y - thick, x + half, y + thick, thick, thick, paint);
            else canvas.drawRoundRect(x - thick, y - half, x + thick, y + half, thick, thick, paint);
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouchEvent(MotionEvent event) {
            float at = stacked ? event.getRawY() : event.getRawX();
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    from = at;
                    fromShare = share;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (!dragging && Math.abs(at - from) > slop) {
                        dragging = true;
                        from = at;
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    if (dragging) move(fromShare + (at - from) / Math.max(1, stacked ? PaneSplit.this.getHeight() : PaneSplit.this.getWidth()));
                    return true;
                case MotionEvent.ACTION_UP:
                    if (!dragging) {
                        if (event.getEventTime() - tapped < ViewConfiguration.getDoubleTapTimeout()) move(.5f);
                        tapped = event.getEventTime();
                    }
                    // fall through
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    invalidate();
                    settled.run();
                    return true;
                default:
                    return true;
            }
        }

        private void move(float next) {
            float to = clamp(next);
            // The middle is worth finding again.
            if (Math.abs(to - .5f) < .02f) to = .5f;
            if (to == .5f && share != .5f) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            arrange(stacked, to);
        }

        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
        }
        @Override public boolean performAccessibilityAction(int action, Bundle arguments) {
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                move(share + (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD ? .1f : -.1f));
                settled.run();
                return true;
            }
            return super.performAccessibilityAction(action, arguments);
        }
    }
}
