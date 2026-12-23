package dev.fastsearch.android;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.AbsListView;
import android.widget.GridView;

/**
 * Shows in a list which file is in the preview above it: a light tint, quieter than a selection. A swipe that runs toward that
 * file slows down and comes to rest on it; the next swipe goes on as always.
 */
final class PreviewGuide {
    /** The rest of a swipe within this time ends on the file. */
    private static final float REACH = .35f;
    private final AbsListView list;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final int slop, slowest;
    private LivePreview preview;
    private Object shown;
    private long since, reached;
    private VelocityTracker speed;
    private float downX, downY;
    private boolean caught;
    // Of the swipe that is running out by itself.
    private boolean running;
    private int first, top;
    private long moment;
    private float pace;
    // Of the way to the file.
    private boolean landing;
    private long until, last, giveUp;
    private float rest;

    PreviewGuide(AbsListView list) {
        this.list = list;
        density = list.getResources().getDisplayMetrics().density;
        slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
        slowest = ViewConfiguration.get(list.getContext()).getScaledMinimumFlingVelocity();
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(density);
    }
    static PreviewGuide of(View list) {
        return list instanceof EdgeFastScroll.List ? ((EdgeFastScroll.List) list).guide : list instanceof EdgeFastScroll.Grid ? ((EdgeFastScroll.Grid) list).guide : null;
    }
    void follow(LivePreview preview, int accent) {
        this.preview = preview;
        fill.setColor(accent);
        line.setColor(accent);
        list.invalidate();
    }

    /** Drawn over the row, so every kind of row and tile shows it alike. */
    void draw(Canvas canvas) {
        if (preview == null) return;
        Object now = preview.current();
        long time = SystemClock.uptimeMillis();
        if (now != shown) { shown = now; since = time; reached = 0; }
        int at = now == null ? -1 : preview.position();
        View row = at < 0 ? null : list.getChildAt(at - list.getFirstVisiblePosition());
        if (row == null) return;
        View cell = preview.cell(row);
        float x = row.getLeft(), y = row.getTop();
        if (cell != row) { x += cell.getLeft(); y += cell.getTop(); }
        float in = Math.min(1, (time - since) / 180f), glow = reached == 0 ? 0 : Math.max(0, 1 - (time - reached) / 600f), half = density / 2, round = 14 * density;
        fill.setAlpha(Math.round(255 * in * (.09f + .10f * glow)));
        line.setAlpha(Math.round(255 * in * (.30f + .35f * glow)));
        canvas.drawRoundRect(x + half, y + half, x + cell.getWidth() - half, y + cell.getHeight() - half, round, round, fill);
        canvas.drawRoundRect(x + half, y + half, x + cell.getWidth() - half, y + cell.getHeight() - half, round, round, line);
        if (in < 1 || glow > 0) list.postInvalidateOnAnimation();
    }

    /** True when this touch only stopped the movement, and so must not open what lies under it. */
    boolean touch(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            caught = landing;
            stop();
            downX = event.getX(); downY = event.getY();
            if (speed != null) speed.recycle();
            speed = preview == null || !preview.isOpen() ? null : VelocityTracker.obtain();
        }
        if (Math.abs(event.getY() - downY) > slop || Math.abs(event.getX() - downX) > slop) caught = false;
        if (speed != null) speed.addMovement(event);
        if (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return false;
        if (speed != null) {
            speed.computeCurrentVelocity(1000);
            float pace = -speed.getYVelocity();
            speed.recycle();
            speed = null;
            // A file that is on the screen already needs no guiding, or the list could not be moved past it.
            if (action == MotionEvent.ACTION_UP && Math.abs(event.getY() - downY) > slop && Math.abs(pace) > slowest && !visible()) begin(pace);
        }
        boolean only = caught;
        caught = false;
        return only && action == MotionEvent.ACTION_UP;
    }
    private boolean visible() {
        int at = preview.position() - list.getFirstVisiblePosition();
        return at >= 0 && at < list.getChildCount();
    }
    private void begin(float pace) {
        this.pace = pace;
        running = list.getChildCount() > 0;
        if (running) mark();
    }
    private void mark() { first = list.getFirstVisiblePosition(); top = list.getChildAt(0).getTop(); moment = SystemClock.uptimeMillis(); }
    void stop() { running = landing = false; list.removeCallbacks(step); }

    private int columns() { return list instanceof GridView ? Math.max(1, ((GridView) list).getNumColumns()) : 1; }
    private float rowHeight() {
        int columns = columns(), count = list.getChildCount(), lines = (count - 1) / columns;
        return lines > 0 ? (list.getChildAt(lines * columns).getTop() - list.getChildAt(0).getTop()) / (float) lines : list.getChildAt(0).getHeight();
    }
    /** How far the file is from the middle of the list; exact once its row exists. */
    private float distance() {
        int at = preview == null || !preview.isOpen() ? -1 : preview.position();
        if (at < 0 || list.getChildCount() == 0) return Float.NaN;
        float middle = (list.getPaddingTop() + list.getHeight() - list.getPaddingBottom()) / 2f;
        View row = list.getChildAt(at - list.getFirstVisiblePosition());
        if (row != null) return row.getTop() + row.getHeight() / 2f - middle;
        float height = rowHeight();
        return list.getChildAt(0).getTop() + (at / columns() - list.getFirstVisiblePosition() / columns()) * height + height / 2 - middle;
    }

    /** Called for every step of the list. */
    void moved() {
        if (!running || landing || list.getChildCount() == 0) return;
        long now = SystemClock.uptimeMillis();
        if (now - moment > 150) { running = false; return; }
        if (now - moment >= 8) {
            int columns = columns();
            float went = (list.getFirstVisiblePosition() / columns - first / columns) * rowHeight() + top - list.getChildAt(0).getTop();
            pace += (went * 1000 / (now - moment) - pace) * .5f;
            mark();
        }
        float left = distance();
        if (Float.isNaN(left)) { running = false; return; }
        if (Math.signum(left) != Math.signum(pace) || !list.canScrollVertically(pace > 0 ? 1 : -1)) return;
        if (Math.abs(left) > Math.max(Math.abs(pace) * REACH, list.getHeight() * .55f)) return;
        running = false;
        landing = true;
        long needed = (long) Math.max(320, Math.min(850, 2000 * Math.abs(left) / Math.max(1, Math.abs(pace))));
        until = now + needed;
        giveUp = until + 700;
        last = now;
        rest = 0;
        // Ends the list's own movement; from here on the steps below move it, starting at the same pace.
        list.post(() -> { if (landing) { list.smoothScrollBy(0, 0); list.postOnAnimation(step); } });
    }
    private final Runnable step = this::step;
    private void step() {
        if (!landing) return;
        long now = SystemClock.uptimeMillis();
        float left = distance(), time = Math.min(.034f, (now - last) / 1000f);
        last = now;
        if (Float.isNaN(left) || now > giveUp || !list.isShown()) { landing = false; return; }
        if (Math.abs(left) < 1 || !list.canScrollVertically(left > 0 ? 1 : -1)) { land(now); return; }
        float wanted = 2 * left / Math.max(.12f, (until - now) / 1000f), most = 9000 * density * time;
        pace += Math.max(-most, Math.min(most, wanted - pace));
        float by = pace * time + rest;
        if (Math.abs(by) > Math.abs(left)) by = left;
        int whole = Math.round(by);
        rest = by - whole;
        if (whole != 0) list.scrollListBy(whole);
        list.postOnAnimation(step);
    }
    private void land(long now) {
        landing = false;
        reached = now;
        TouchFeedback.play(list, TouchFeedback.Cue.TAP);
        list.invalidate();
    }
}
