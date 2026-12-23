package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tabs on a curve. The one in the middle is where you are; slide and it settles on the nearest.
 * A place opens when the rail stops on it. Anything that acts on files waits for a tap.
 */
final class CurveTabs extends ViewGroup {
    static final class Tab {
        final String id, label;
        final int icon;
        final boolean place, suggested;
        String spoken;
        /** Opens another app window: a swipe only stops at it, and it opens with a tap. */
        boolean leaves;
        final Runnable open;
        Tab(String id, String label, int icon, boolean place, boolean suggested, Runnable open) {
            this.id = id; this.label = label; this.icon = icon;
            this.place = place; this.suggested = suggested; this.open = open;
        }
        boolean same(Tab other) {
            return id.equals(other.id) && label.equals(other.label) && suggested == other.suggested;
        }
    }

    private static final float STIFFNESS = 260, DAMPING = 26, GLIDE = .16f;
    private final UiTheme theme;
    private final List<Tab> tabs = new ArrayList<>();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path curve = new Path();
    private final int slop, maxFling;
    private String current = "";
    private float offset, velocity, target;
    private float downX, downY, downOffset;
    private boolean dragging, settling, openAtRest;
    private long lastFrame;
    private int nearest = -1;
    private VelocityTracker tracker;

    CurveTabs(Context context, UiTheme theme) {
        super(context);
        this.theme = theme;
        setWillNotDraw(false);
        setClipChildren(true);
        ViewConfiguration touch = ViewConfiguration.get(context);
        slop = touch.getScaledTouchSlop();
        maxFling = touch.getScaledMaximumFlingVelocity();
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(3));
        line.setStrokeCap(Paint.Cap.ROUND);
        glow.setColor(theme.keyActionFill());
    }

    private float used = -1, usedShown;
    private int usedColor;
    private ValueAnimator filling;

    /** The curve doubles as the storage gauge: it fills from the start as the phone fills up. */
    void storage(float part, int color) {
        if (Math.abs(part - used) < .002f && color == usedColor) return;
        used = part;
        usedColor = color;
        if (filling != null) filling.cancel();
        if (!moves()) { usedShown = part; invalidate(); return; }
        filling = ValueAnimator.ofFloat(usedShown, part);
        filling.setDuration(700);
        filling.setInterpolator(new android.view.animation.DecelerateInterpolator(2));
        filling.addUpdateListener(value -> { usedShown = (float) value.getAnimatedValue(); invalidate(); });
        filling.start();
    }

    /** Tabs that stay are moved, not rebuilt, so a suggestion slides in beside the current one. */
    void show(List<Tab> next, String selected) {
        boolean unchanged = next.size() == tabs.size() && selected.equals(current);
        for (int i = 0; unchanged && i < next.size(); i++) unchanged = next.get(i).same(tabs.get(i));
        if (unchanged) { tabs.clear(); tabs.addAll(next); bindActions(); return; }
        if (dragging) return;
        Map<String, Float> before = new HashMap<>();
        for (int i = 0; i < tabs.size(); i++) before.put(tabs.get(i).id, getChildAt(i).getX());
        boolean first = tabs.isEmpty();
        String middle = first ? selected : tabs.get(clamp(Math.round(offset))).id;
        tabs.clear();
        tabs.addAll(next);
        removeAllViews();
        for (Tab tab : tabs) addView(face(tab));
        bindActions();
        current = selected;
        int at = indexOf(selected), kept = indexOf(middle);
        nearest = -1;
        openAtRest = false;
        if (first || getWidth() == 0) { stop(); offset = target = Math.max(0, at); requestLayout(); return; }
        if (kept >= 0) offset = kept;
        requestLayout();
        settleTo(Math.max(0, at), false);
        if (!moves()) return;
        for (int i = 0; i < tabs.size(); i++) {
            if (before.containsKey(tabs.get(i).id)) continue;
            View fresh = ((ViewGroup) getChildAt(i)).getChildAt(0);
            fresh.setScaleX(.3f); fresh.setScaleY(.3f);
            fresh.animate().scaleX(1).scaleY(1).setStartDelay(90).setDuration(320)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(2.4f)).start();
        }
    }

    private void bindActions() {
        for (int i = 0; i < getChildCount(); i++) {
            final int at = i;
            getChildAt(i).setOnClickListener(view -> {
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
                Tab tab = tabs.get(at);
                if (tab.place) settleTo(at, false);
                tab.open.run();
            });
        }
    }

    private View face(Tab tab) {
        LinearLayout face = new LinearLayout(getContext());
        face.setOrientation(LinearLayout.VERTICAL);
        face.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView icon = new ImageView(getContext());
        icon.setImageResource(tab.icon);
        icon.setPadding(dp(8), dp(8), dp(8), dp(8));
        if (tab.suggested) {
            icon.setPadding(0, 0, 0, 0);
            icon.setImageDrawable(IconShape.of(getContext(), theme, tab.icon, 38));
            icon.setDuplicateParentStateEnabled(true);
        }
        face.addView(icon, new LinearLayout.LayoutParams(dp(38), dp(38)));
        TextView label = new TextView(getContext());
        label.setText(tab.label);
        label.setTextSize(11);
        label.setTypeface(getResources().getFont(R.font.inter_semibold));
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        label.setIncludeFontPadding(false);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = dp(2);
        face.addView(label, place);
        face.setFocusable(true);
        face.setContentDescription(tab.spoken != null ? tab.spoken : tab.suggested ? getContext().getString(R.string.rail_suggested, tab.label) : tab.label);
        return face;
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = dp(71);
        for (int i = 0; i < getChildCount(); i++)
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(Math.round(gap(width)), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(dp(56), MeasureSpec.EXACTLY));
        setMeasuredDimension(width, height);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            child.layout(0, 0, child.getMeasuredWidth(), child.getMeasuredHeight());
        }
        place();
    }

    /** Five tabs across a phone; a tablet shows more instead of spreading them out. */
    private float gap(int width) { return Math.min(width / 5f, dp(92)); }
    private boolean rtl() { return getLayoutDirection() == LAYOUT_DIRECTION_RTL; }
    /** The drop below the top of the arc, for a distance from the middle. */
    private float sag(float distance) {
        float half = Math.max(1, getWidth() / 2f), part = Math.min(1.2f, Math.abs(distance) / half);
        return dp(10) * (1 - (float) Math.cos(part * Math.PI / 2));
    }

    private void place() {
        if (getWidth() == 0) return;
        float gap = gap(getWidth()), center = getWidth() / 2f;
        for (int i = 0; i < getChildCount(); i++) {
            ViewGroup face = (ViewGroup) getChildAt(i);
            float away = (i - offset) * (rtl() ? -1 : 1), x = away * gap, near = Math.max(0, 1 - Math.abs(away));
            face.setTranslationX(center + x - face.getMeasuredWidth() / 2f);
            face.setTranslationY(dp(9) + sag(x));
            float scale = .88f + .12f * near;
            face.setScaleX(scale); face.setScaleY(scale);
            // A tab that does not fit at the edge fades out instead of being cut through its name.
            float over = Math.max(0, Math.abs(x) + face.getMeasuredWidth() / 2f - center - dp(1)) / (face.getMeasuredWidth() * .3f);
            face.setAlpha((1 - .14f * Math.min(3, Math.abs(away))) * Math.max(0, 1 - over));
            face.setVisibility(Math.abs(x) > center + gap ? INVISIBLE : VISIBLE);
            int ink = near > .5f ? theme.ink : theme.muted;
            boolean suggested = tabs.get(i).suggested;
            ((ImageView) face.getChildAt(0)).setImageTintList(ColorStateList.valueOf(
                    near > .5f && filled() ? IconShape.onSolid(theme, tone(i)) : near > .5f || suggested ? IconShape.glyph(theme, tone(i)) : theme.glyphInk()));
            ((TextView) face.getChildAt(1)).setTextColor(ink);
            face.setSelected(tabs.get(i).id.equals(current));
        }
        int now = clamp(Math.round(offset));
        if (now != nearest) {
            if (nearest >= 0 && dragging) TouchFeedback.play(this, TouchFeedback.Cue.TAP);
            nearest = now;
        }
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float center = getWidth() / 2f;
        line.setColor(theme.line);
        arc(canvas, 1);
        if (used >= 0) { line.setColor(usedColor); arc(canvas, Math.max(.01f, usedShown)); }
        if (tabs.isEmpty()) return;
        // The filled middle shrinks between two tabs and is whole again when the rail rests on one.
        float between = Math.abs(offset - Math.round(offset)), radius = dp(19) * (1 - .35f * Math.min(1, between * 2));
        boolean filled = filled();
        glow.setStyle(filled ? Paint.Style.FILL : Paint.Style.STROKE);
        glow.setStrokeWidth(dp(2));
        // It rolls along with the rail, from one tab's shape and colour into the next.
        int from = clamp((int) Math.floor(offset)), to = clamp(from + 1);
        float mix = Math.max(0, Math.min(1, offset - from));
        glow.setColor((int) new android.animation.ArgbEvaluator().evaluate(mix, IconShape.solid(theme, tone(from)), IconShape.solid(theme, tone(to))));
        canvas.drawPath(IconShape.path(blob, IconShape.shape(tone(from)), IconShape.shape(tone(to)), mix, center, dp(9) + dp(19),
                (filled ? radius : radius - dp(1)) * 1.12f, (offset - from) * 90), glow);
    }
    private final android.graphics.Path blob = new android.graphics.Path();
    private int tone(int tab) { return IconShape.tone(getContext(), tabs.get(tab).icon); }

    private void arc(Canvas canvas, float part) {
        float edge = dp(8), wide = getWidth() - 2 * edge, center = getWidth() / 2f;
        curve.rewind();
        for (int i = 0; i <= 48; i++) {
            float x = edge + wide * part * i / 48, y = dp(2) + sag(x - center);
            if (rtl()) x = getWidth() - x;
            if (i == 0) curve.moveTo(x, y); else curve.lineTo(x, y);
        }
        canvas.drawPath(curve, line);
    }

    /** Solid for the place that is open; a ring for a tool the rail only stopped at. */
    private boolean filled() {
        int at = clamp(Math.round(offset));
        return at < tabs.size() && !tabs.get(at).leaves && (dragging || settling) || at < tabs.size() && tabs.get(at).id.equals(current);
    }

    private final Runnable home = () -> { if (!dragging && !settling && indexOf(current) >= 0) settleTo(indexOf(current), false); };

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                begin(event);
                return false;
            case MotionEvent.ACTION_MOVE:
                return drag(event);
            default:
                return dragging;
        }
    }

    private void begin(MotionEvent event) {
        stop();
        removeCallbacks(home);
        openAtRest = false;
        dragging = false;
        downX = event.getX(); downY = event.getY(); downOffset = offset;
        if (tracker != null) tracker.recycle();
        tracker = VelocityTracker.obtain();
        tracker.addMovement(event);
    }

    private boolean drag(MotionEvent event) {
        if (tracker == null) return false;
        tracker.addMovement(event);
        float dx = event.getX() - downX;
        if (!dragging) {
            if (Math.abs(dx) < slop || Math.abs(dx) < Math.abs(event.getY() - downY)) return false;
            dragging = true;
            downX = event.getX();
            getParent().requestDisallowInterceptTouchEvent(true);
            return true;
        }
        float next = downOffset - dx * (rtl() ? -1 : 1) / gap(getWidth()), last = tabs.size() - 1;
        offset = next < 0 ? next * .3f : next > last ? last + (next - last) * .3f : next;
        place();
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: return true;
            case MotionEvent.ACTION_MOVE: drag(event); return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                float speed = 0;
                if (tracker != null) {
                    tracker.addMovement(event);
                    tracker.computeCurrentVelocity(1000, maxFling);
                    speed = -tracker.getXVelocity() * (rtl() ? -1 : 1) / gap(getWidth());
                    tracker.recycle(); tracker = null;
                }
                boolean moved = dragging, released = event.getActionMasked() == MotionEvent.ACTION_UP;
                dragging = false;
                velocity = released && moved ? speed : 0;
                // Where the finger's speed would have carried it, then the nearest whole tab.
                settleTo(released && moved ? landing(offset + speed * GLIDE)
                        : released ? clamp(Math.round(offset)) : Math.max(0, indexOf(current)), released && moved);
                return true;
        }
        return true;
    }

    /** A long swipe runs out before a tab that leaves the app; only a finger that let go on it stops there. */
    private int landing(float thrown) {
        int at = clamp(Math.round(thrown)), under = clamp(Math.round(offset));
        if (!tabs.isEmpty() && tabs.get(at).leaves && (at != under || Math.abs(thrown - offset) > .35f || offset < -.05f))
            at = clamp(at + (at == 0 ? 1 : at == tabs.size() - 1 || downOffset < at ? -1 : 1));
        return at;
    }

    private void settleTo(int position, boolean open) {
        target = clamp(position);
        openAtRest = open;
        if (!moves()) { offset = target; velocity = 0; place(); rest(); return; }
        if (settling) return;
        settling = true;
        lastFrame = 0;
        postOnAnimation(frame);
    }

    private final Runnable frame = new Runnable() {
        @Override public void run() {
            if (!settling) return;
            long now = System.nanoTime();
            float left = lastFrame == 0 ? 1 / 120f : Math.min(.05f, (now - lastFrame) / 1e9f);
            lastFrame = now;
            // Short fixed steps keep the spring the same at every refresh rate.
            while (left > 0) {
                float step = Math.min(left, 1 / 240f);
                velocity += (STIFFNESS * (target - offset) - DAMPING * velocity) * step;
                offset += velocity * step;
                left -= step;
            }
            if (Math.abs(target - offset) < .004f && Math.abs(velocity) < .06f) {
                offset = target; velocity = 0; settling = false;
                place(); rest();
                return;
            }
            place();
            postOnAnimation(this);
        }
    };

    private void rest() {
        if (!openAtRest || tabs.isEmpty()) return;
        openAtRest = false;
        Tab tab = tabs.get(clamp(Math.round(offset)));
        if (!tab.place || tab.leaves) { postDelayed(home, tab.leaves ? 2500 : 5000); return; }
        if (!tab.id.equals(current)) tab.open.run();
    }

    /** Back to the tab that is open, after another page came and went. */
    void recentre() {
        removeCallbacks(home);
        if (!dragging && indexOf(current) >= 0) settleTo(indexOf(current), false);
    }

    private void stop() { settling = false; removeCallbacks(frame); }
    private boolean moves() { return isAttachedToWindow() && ValueAnimator.areAnimatorsEnabled(); }
    private int clamp(int position) { return Math.max(0, Math.min(tabs.size() - 1, position)); }
    private int indexOf(String id) {
        for (int i = 0; i < tabs.size(); i++) if (tabs.get(i).id.equals(id)) return i;
        return -1;
    }
    @Override protected void onDetachedFromWindow() { stop(); removeCallbacks(home); if (filling != null) filling.cancel(); super.onDetachedFromWindow(); }
    @Override public boolean shouldDelayChildPressedState() { return true; }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
