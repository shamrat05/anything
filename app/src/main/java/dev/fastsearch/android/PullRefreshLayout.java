package dev.fastsearch.android;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/** Results container with a springy pull. Children keep every gesture that is not a pull from the top. */
// Programmatic-only: the host callbacks are required.
@android.annotation.SuppressLint("ViewConstructor")
final class PullRefreshLayout extends FrameLayout {
    interface Host {
        /** The view that moves, or null when this screen cannot be refreshed by pulling. */
        View target();
        void refresh();
        boolean busy();
    }
    private static final long SHORTEST_MS = 700, LONGEST_MS = 8_000, CHECK_MS = 120;
    private final Host host;
    private final CookieShape plate, mark;
    private final int slop;
    private final float density, trigger, rest;
    private float downX, downY, pull, turn;
    private int pointer = -1;
    private boolean candidate, pulling, armed, refreshing;
    private long began, lastFrame;
    private ValueAnimator settle;
    private final Runnable check = this::checkFinished;

    PullRefreshLayout(Context context, UiTheme theme, Host host) {
        super(context);
        this.host = host;
        density = getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        trigger = 76 * density; rest = 62 * density;
        plate = new CookieShape(theme.expressive ? theme.container : theme.dark ? 0xFF2A2B2E : 0xFFE9E9EC, 8);
        mark = new CookieShape(theme.keyActionFill(), 5);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                View target = host.target();
                boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
                float edge = rtl ? event.getX() : getWidth() - event.getX();
                // The end edge belongs to the fast scroller.
                candidate = !refreshing && target != null && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
                        && !target.canScrollVertically(-1) && edge > 32 * density;
                pulling = armed = false;
                pointer = event.getPointerId(0); downX = event.getX(); downY = event.getY();
                return false;
            case MotionEvent.ACTION_MOVE:
                if (!candidate) return false;
                int index = event.findPointerIndex(pointer);
                if (index < 0 || event.getPointerCount() > 1) { candidate = false; return false; }
                float x = event.getX(index) - downX, y = event.getY(index) - downY;
                if (y < -slop || Math.abs(x) > slop && Math.abs(x) > y) { candidate = false; return false; }
                View moving = host.target();
                if (y > slop && y > Math.abs(x) * 1.4f && moving != null && !moving.canScrollVertically(-1)) {
                    pulling = true; downY += slop;
                    stopSettle();
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                candidate = false;
                return false;
            default: return false;
        }
    }

    // A pull is a drag, never a click; the refresh button is the accessible equivalent.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!pulling) return super.onTouchEvent(event);
        int index = event.findPointerIndex(pointer);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                if (index < 0) return true;
                float drag = Math.max(0, event.getY(index) - downY);
                // Resistance grows with distance, so the list never detaches from the finger abruptly.
                move(170 * density * (1 - (float) Math.exp(-drag / (300 * density))));
                boolean now = pull >= trigger;
                if (now != armed) {
                    armed = now;
                    TouchFeedback.play(this, now ? TouchFeedback.Cue.READY : TouchFeedback.Cue.CANCEL);
                }
                return true;
            case MotionEvent.ACTION_UP:
                finishPull(armed);
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerId(event.getActionIndex()) == pointer) finishPull(false);
                return true;
            case MotionEvent.ACTION_CANCEL:
                finishPull(false);
                return true;
            default: return true;
        }
    }

    private void finishPull(boolean refresh) {
        pulling = candidate = armed = false;
        if (!refresh) { settleTo(0, null); return; }
        refreshing = true;
        began = lastFrame = SystemClock.uptimeMillis();
        TouchFeedback.play(this, TouchFeedback.Cue.REFRESH);
        settleTo(rest, null);
        host.refresh();
        removeCallbacks(check);
        postDelayed(check, SHORTEST_MS);
    }

    private void checkFinished() {
        if (!refreshing) return;
        boolean busy = host.busy();
        if (busy && SystemClock.uptimeMillis() - began < LONGEST_MS) { postDelayed(check, CHECK_MS); return; }
        refreshing = false;
        // A long index scan continues under its own progress bar and is not announced as finished.
        if (!busy && isShown()) TouchFeedback.play(this, TouchFeedback.Cue.DONE);
        settleTo(0, null);
    }

    private void settleTo(float end, Runnable after) {
        stopSettle();
        if (!ValueAnimator.areAnimatorsEnabled()) { move(end); return; }
        ValueAnimator next = ValueAnimator.ofFloat(pull, end);
        next.setDuration(end == 0 ? 320 : 260);
        next.setInterpolator(new PathInterpolator(.2f, end == 0 ? 0f : .9f, .1f, 1f));
        next.addUpdateListener(frame -> move((float) frame.getAnimatedValue()));
        next.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator done) { if (settle == done) settle = null; }
        });
        settle = next;
        next.start();
    }

    private void stopSettle() {
        ValueAnimator current = settle;
        settle = null;
        if (current != null) current.cancel();
    }

    private void move(float distance) {
        pull = distance;
        View target = host.target();
        if (target != null) target.setTranslationY(distance);
        invalidate();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (pull < 1) return;
        float ready = Math.min(1, pull / trigger);
        long now = SystemClock.uptimeMillis();
        if (refreshing) turn += Math.min(48, now - lastFrame) * .22f;
        lastFrame = now;
        float scale = (.4f + .6f * ready) * (armed ? 1.08f : 1);
        float size = 42 * density, y = Math.min(pull * .5f, trigger);
        int half = Math.round(size / 2), inner = Math.round(size * .29f);
        plate.setBounds(-half, -half, half, half);
        mark.setBounds(-inner, -inner, inner, inner);
        plate.setAlpha(Math.round(255 * Math.min(1, ready * 1.6f)));
        mark.setAlpha(Math.round(255 * ready));
        canvas.save();
        canvas.translate(getWidth() / 2f, y);
        canvas.scale(scale, scale);
        canvas.save(); canvas.rotate(refreshing ? turn * .35f : ready * 60); plate.draw(canvas); canvas.restore();
        canvas.rotate(refreshing ? -turn : ready * -200);
        mark.draw(canvas);
        canvas.restore();
        if (refreshing && ValueAnimator.areAnimatorsEnabled()) postInvalidateOnAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(check); stopSettle();
        refreshing = pulling = false; pull = 0;
        super.onDetachedFromWindow();
    }
}
