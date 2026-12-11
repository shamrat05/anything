package dev.fastsearch.android;

import android.content.Context;
import android.text.Layout;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.TextView;

/** Reflows actual reader text; keeps its selection and the rest of the viewer unscaled. */
@android.annotation.SuppressLint("ViewConstructor") // Created only with a bound reader and resize listener.
final class TextZoomScroll extends EdgeFastScroll.Document {
    static final float MIN_SP = 12f, MAX_SP = 26f;

    interface Resize {
        void apply(int sizeSp);
    }

    private final ScaleGestureDetector scale;
    private final TextView[] text;
    private final int[] position = new int[2], targetPosition = new int[2];
    private final Resize resize;
    private final Runnable persist;
    private boolean pinching;
    private float gestureSize;
    private int size, pinchStart;
    private Anchor pending;

    TextZoomScroll(Context context, int size, Resize resize, Runnable persist, TextView... text) {
        super(context);
        this.size = size;
        this.resize = resize;
        this.persist = persist;
        this.text = text;
        scale = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                gestureSize = TextZoomScroll.this.size;
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                if (Float.isFinite(factor) && factor > 0) {
                    gestureSize = Math.max(MIN_SP, Math.min(MAX_SP, gestureSize * factor));
                    change(Math.round(gestureSize), detector.getFocusX(), detector.getFocusY());
                }
                return true;
            }
        });
        scale.setQuickScaleEnabled(false);
        scale.setStylusScaleEnabled(false);
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) pinching = false;
        if (action == MotionEvent.ACTION_POINTER_DOWN && !pinching) {
            pinching = true;
            pinchStart = size;
            // Stop in-flight selections, link presses, scroll and edge thumb drag.
            MotionEvent cancelled = MotionEvent.obtain(event);
            cancelled.setAction(MotionEvent.ACTION_CANCEL);
            try { super.dispatchTouchEvent(cancelled); } finally { cancelled.recycle(); }
            requestDisallowInterceptTouchEvent(true);
        }
        scale.onTouchEvent(event);
        if (!pinching) return super.dispatchTouchEvent(event);
        // Swallow the rest of this stream, including the final one-finger lift.
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            pinching = false;
            if (size != pinchStart) persist.run();
        }
        return true;
    }

    void step(int delta) {
        if (change(size + delta, getWidth() / 2f, getPaddingTop() + 1)) persist.run();
    }

    private boolean change(int requested, float focusX, float focusY) {
        int next = Math.max((int) MIN_SP, Math.min((int) MAX_SP, requested));
        if (next == size) return false;
        if (pending == null) pending = anchor(focusX, focusY);
        size = next;
        resize.apply(next);
        return true;
    }

    private Anchor anchor(float focusX, float focusY) {
        getLocationInWindow(position);
        float best = Float.POSITIVE_INFINITY;
        Anchor nearest = null;
        for (TextView view : text) {
            Layout layout = view.getLayout();
            if (layout == null || layout.getLineCount() == 0) continue;
            view.getLocationInWindow(targetPosition);
            int top = targetPosition[1] - position[1] + view.getTotalPaddingTop();
            float localY = focusY - top;
            float distance = Math.max(-localY, localY - layout.getHeight());
            if (distance >= best) continue;
            int line = layout.getLineForVertical((int) localY);
            int x = Math.round(focusX - (targetPosition[0] - position[0]) - view.getTotalPaddingLeft());
            int offset = layout.getOffsetForHorizontal(line, x);
            // End-of-line offset can belong to the following wrapped line.
            offset = Math.min(offset, Math.max(layout.getLineStart(line), layout.getLineEnd(line) - 1));
            float boundedY = Math.max(layout.getLineTop(line), Math.min(layout.getLineBottom(line), localY));
            nearest = new Anchor(view, offset, top + layout.getLineTop(line), top + boundedY);
            best = distance;
        }
        return nearest;
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        Anchor anchor = pending;
        pending = null;
        if (anchor == null) return;
        Layout layout = anchor.view.getLayout();
        if (layout == null || layout.getLineCount() == 0) return;
        getLocationInWindow(position);
        anchor.view.getLocationInWindow(targetPosition);
        int line = layout.getLineForOffset(Math.min(anchor.offset, layout.getText().length()));
        float visibleY = targetPosition[1] - position[1] + anchor.view.getTotalPaddingTop()
                + layout.getLineTop(line) + (anchor.focusY - anchor.lineTop);
        scrollTo(getScrollX(), getScrollY() + Math.round(visibleY - anchor.focusY));
    }

    @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        if (size < MAX_SP) info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                R.id.accessibility_zoom_text_in, "Larger text"));
        if (size > MIN_SP) info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(
                R.id.accessibility_zoom_text_out, "Smaller text"));
    }

    @Override public boolean performAccessibilityAction(int action, android.os.Bundle arguments) {
        if (action == R.id.accessibility_zoom_text_in && size < MAX_SP) { step(2); return true; }
        if (action == R.id.accessibility_zoom_text_out && size > MIN_SP) { step(-2); return true; }
        return super.performAccessibilityAction(action, arguments);
    }

    private static final class Anchor {
        final TextView view;
        final int offset;
        final float lineTop, focusY;

        Anchor(TextView view, int offset, float lineTop, float focusY) {
            this.view = view;
            this.offset = offset;
            this.lineTop = lineTop;
            this.focusY = focusY;
        }
    }
}
