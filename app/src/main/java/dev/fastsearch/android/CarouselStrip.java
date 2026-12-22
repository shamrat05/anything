package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Outline;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.HorizontalScrollView;

/** A row of equal cards. A card reaching either end narrows to a small one and then leaves, instead of being cut by the edge. */
final class CarouselStrip extends HorizontalScrollView {
    /** Lets a card arrange its own contents for the width that is showing; 0 is a small card and 1 a whole one. */
    interface Card { void showing(int width, float whole); }

    private final Track track;
    private final int cardWidth, small, gap;
    private final float radius;
    private final Runnable settle = this::settle;
    private int lastX = -1, tall = -1;

    /** Lower cards keep their width, so a row can give up height while the list under it scrolls. */
    void height(int pixels) { if (tall != pixels) { tall = pixels; track.requestLayout(); } }

    CarouselStrip(Context context, float cardDp, float smallDp, float gapDp, float radiusDp) {
        super(context);
        cardWidth = dp(cardDp);
        small = dp(smallDp);
        gap = dp(gapDp);
        radius = ExpressivePalette.corner(dp(radiusDp));
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        track = new Track(context);
        // Cards keep one order, so the ends below need no mirrored version; each card still follows the language.
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        addView(track, new LayoutParams(-2, -2));
    }

    int count() { return track.getChildCount(); }
    View card(int at) { return track.getChildAt(at); }
    void clear() { track.removeAllViews(); scrollTo(0, 0); }
    void add(View card) {
        card.setLayoutDirection(getResources().getConfiguration().getLayoutDirection());
        card.setClipToOutline(true);
        card.setOutlineProvider(new Edge());
        track.addView(card);
    }
    private final class Edge extends ViewOutlineProvider {
        int width = -1;
        @Override public void getOutline(View view, Outline outline) {
            outline.setRoundRect(0, 0, width < 0 ? view.getWidth() : width, view.getHeight(), radius);
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        arrange();
    }
    @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);
        arrange();
    }

    private void arrange() {
        int view = getWidth() - getPaddingLeft() - getPaddingRight(), pitch = cardWidth + gap, x = getScrollX();
        int end = Math.max(0, track.getWidth() - view);
        // No small card waits at an end that has nothing beyond it.
        float before = Math.min(1f, x / (float) pitch), after = Math.min(1f, (end - x) / (float) pitch);
        float startSlot = (small + gap) * before, endSlot = (small + gap) * after;
        for (int i = 0; i < track.getChildCount(); i++) {
            View card = track.getChildAt(i);
            float at = card.getLeft() - x, width = cardWidth, limit = view - endSlot;
            float past = (at + cardWidth - limit) / pitch, gone = (startSlot - at) / pitch;
            if (past > 0 && end > 0) {
                float least = Math.max(0, endSlot - gap);
                if (past <= 1) { width = cardWidth + (least - cardWidth) * past; at = limit - cardWidth + past * pitch; }
                else { at = limit + gap + (past - 1) * (least + gap); width = Math.max(0, view - at); }
            } else if (gone > 0 && end > 0) {
                float least = Math.max(0, startSlot - gap);
                // The mirror image of the other end: the right side of the card is what stays in place.
                float edge;
                if (gone <= 1) { width = cardWidth + (least - cardWidth) * gone; edge = startSlot + cardWidth - gone * pitch; }
                else { edge = startSlot - gap - (gone - 1) * (least + gap); width = Math.max(0, edge); }
                at = edge - width;
            }
            int shown = Math.round(width);
            card.setTranslationX(at + x - card.getLeft());
            card.setVisibility(shown > 1 ? VISIBLE : INVISIBLE);
            Edge edgeOf = (Edge) card.getOutlineProvider();
            if (edgeOf.width == shown) continue;
            edgeOf.width = shown;
            card.invalidateOutline();
            if (card instanceof Card) ((Card) card).showing(shown, Math.max(0, Math.min(1, (width - small) / (cardWidth - small))));
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        removeCallbacks(settle);
        boolean handled = super.onTouchEvent(event);
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) { lastX = -1; postDelayed(settle, 40); }
        return handled;
    }
    /** Rests on a whole card once a fling has slowed down. */
    private void settle() {
        int x = getScrollX();
        if (Math.abs(x - lastX) > dp(2)) { lastX = x; postDelayed(settle, 40); return; }
        int pitch = cardWidth + gap, end = Math.max(0, track.getWidth() - getWidth() + getPaddingLeft() + getPaddingRight());
        int target = x > end - pitch / 2 ? end : Math.min(end, Math.round(x / (float) pitch) * pitch);
        if (target != x) smoothScrollTo(target, 0);
    }
    @Override protected void onDetachedFromWindow() { removeCallbacks(settle); super.onDetachedFromWindow(); }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private final class Track extends ViewGroup {
        Track(Context context) { super(context); setClipChildren(false); }
        @Override protected void onMeasure(int width, int height) {
            int tall = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View card = getChildAt(i);
                card.measure(MeasureSpec.makeMeasureSpec(cardWidth, MeasureSpec.EXACTLY), CarouselStrip.this.tall < 0
                        ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED) : MeasureSpec.makeMeasureSpec(CarouselStrip.this.tall, MeasureSpec.EXACTLY));
                tall = Math.max(tall, card.getMeasuredHeight());
            }
            setMeasuredDimension(Math.max(0, getChildCount() * (cardWidth + gap) - gap), tall);
        }
        @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            for (int i = 0; i < getChildCount(); i++) {
                int at = i * (cardWidth + gap);
                getChildAt(i).layout(at, 0, at + cardWidth, bottom - top);
            }
        }
        @Override public boolean shouldDelayChildPressedState() { return true; }
    }
}
