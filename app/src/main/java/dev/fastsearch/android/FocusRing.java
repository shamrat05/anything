package dev.fastsearch.android;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.ScrollView;

/** Shows what a TV remote, keyboard or game pad is on. Touch never brings it up. */
final class FocusRing extends Drawable implements ViewTreeObserver.OnPreDrawListener {
    private static final int TAG = 0x7E000002;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ViewGroup decor;
    private final float density;
    private final Rect at = new Rect(), next = new Rect();
    private final int[] origin = new int[2], place = new int[2];

    static void install(Window window, UiTheme theme) {
        if (window == null || !(window.getDecorView() instanceof ViewGroup)) return;
        ViewGroup decor = (ViewGroup) window.getDecorView();
        if (decor.getTag(TAG) != null) return;
        FocusRing ring = new FocusRing(decor, theme.accent);
        decor.setTag(TAG, ring);
        decor.getOverlay().add(ring);
        // The observer of a detached view is replaced when it is attached.
        decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { view.getViewTreeObserver().addOnPreDrawListener(ring); }
            @Override public void onViewDetachedFromWindow(View view) { view.getViewTreeObserver().removeOnPreDrawListener(ring); }
        });
        if (decor.isAttachedToWindow()) decor.getViewTreeObserver().addOnPreDrawListener(ring);
    }
    private FocusRing(ViewGroup decor, int color) {
        this.decor = decor;
        density = decor.getResources().getDisplayMetrics().density;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3 * density);
    }
    @Override public boolean onPreDraw() {
        next.setEmpty();
        if (!decor.isInTouchMode()) {
            View focus = decor.findFocus();
            if (holder(focus) && focus != stuck) { stuck = focus; decor.post(() -> enter(stuck)); }
            else if (!holder(focus)) stuck = null;
            if (focus instanceof AdapterView && ((AdapterView<?>) focus).getSelectedView() != null) focus = ((AdapterView<?>) focus).getSelectedView();
            if (focus != null && focus.isShown() && !(focus instanceof ScrollView) && !(focus instanceof EditText) && !(focus instanceof AdapterView)
                    && focus.getHeight() < decor.getHeight() * .8f) {
                decor.getLocationInWindow(origin); focus.getLocationInWindow(place);
                int x = place[0] - origin[0], y = place[1] - origin[1], gap = Math.round(density);
                next.set(x - gap, y - gap, x + focus.getWidth() + gap, y + focus.getHeight() + gap);
            }
        }
        if (!next.equals(at)) { at.set(next); setBounds(0, 0, decor.getWidth(), decor.getHeight()); invalidateSelf(); }
        return true;
    }
    private View stuck;
    /** A page that only holds other things. It can get the focus before its content is there, and arrows find no way out of it. */
    private static boolean holder(View view) {
        return view instanceof ViewGroup && !view.isClickable() && !(view instanceof AdapterView) && !(view instanceof android.webkit.WebView) && view.getHeight() > 0;
    }
    private void enter(View page) {
        if (page == null || page != decor.findFocus() || decor.isInTouchMode()) return;
        // On a web page the page itself is what the remote moves on.
        View first = web((ViewGroup) page) ? null : first((ViewGroup) page);
        if (first != null) first.requestFocus();
    }
    private static boolean web(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() == View.VISIBLE && (child instanceof android.webkit.WebView || child instanceof ViewGroup && web((ViewGroup) child))) return true;
        }
        return false;
    }
    private static View first(ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child instanceof android.webkit.WebView) continue;
            if (child.isFocusable() && child.isEnabled() && !(child instanceof EditText) && (!holder(child))) return child;
            View inside = child instanceof ViewGroup && !(child instanceof AdapterView) ? first((ViewGroup) child) : null;
            if (inside != null) return inside;
        }
        return null;
    }
    @Override public void draw(Canvas canvas) {
        if (at.isEmpty()) return;
        float round = Math.min(18 * density, Math.min(at.width(), at.height()) / 2f);
        canvas.drawRoundRect(at.left, at.top, at.right, at.bottom, round, round, paint);
    }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter filter) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
