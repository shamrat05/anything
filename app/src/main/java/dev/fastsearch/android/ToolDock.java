package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/** What a tool can do right now, as one floating bar of icons with the main step on its own at the end. */
@SuppressLint("ViewConstructor")
final class ToolDock extends LinearLayout {
    static final class Item {
        final int icon;
        final String label;
        final Runnable action;
        final boolean on;
        Item(int icon, String label, boolean on, Runnable action) { this.icon = icon; this.label = label; this.on = on; this.action = action; }
        Item(int icon, String label, Runnable action) { this(icon, label, false, action); }
        boolean same(Item other) { return other != null && icon == other.icon && label.equals(other.label) && on == other.on; }
    }

    private final UiTheme theme;
    private final LinearLayout row;
    private final HorizontalScrollView strip;
    private final FrameLayout end;
    private List<Item> items = new ArrayList<>();
    private Item main;

    ToolDock(Context context, UiTheme theme) {
        super(context);
        this.theme = theme;
        setGravity(Gravity.CENTER);
        setPadding(dp(12), dp(6), dp(12), dp(10));
        setClipToPadding(false);
        setClipChildren(false);
        strip = new HorizontalScrollView(context);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFillViewport(true);
        strip.setBackground(AppSheet.shape(theme.expressive ? theme.container : theme.card, dp(34)));
        strip.setClipToOutline(true);
        row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), 0, dp(10), 0);
        strip.setHorizontalFadingEdgeEnabled(true);
        strip.setFadingEdgeLength(dp(18));
        strip.addView(row, new FrameLayout.LayoutParams(-2, -1));
        addView(strip, new LayoutParams(-2, dp(68)));
        end = new FrameLayout(context);
        end.setClipChildren(false);
        addView(end, new LayoutParams(-2, -2));
    }

    /**
     * The icons share the room there is: a few stand together in the middle, a full row uses the whole width, and names get
     * a little smaller before one would be cut. When there are too many, half an icon at the edge shows that the row moves.
     */
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int count = row.getChildCount(), width = MeasureSpec.getSize(widthSpec);
        if (count > 0 && MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
            int room = width - getPaddingLeft() - getPaddingRight() - (end.getChildCount() > 0 ? dp(78) : 0);
            float inside = room - row.getPaddingLeft() - row.getPaddingRight(), each = inside / count;
            float widest = 0;
            android.text.TextPaint pen = new android.text.TextPaint();
            for (int i = 0; i < count; i++) {
                pen.set(name(i).getPaint());
                pen.setTextSize(sp(11));
                widest = Math.max(widest, pen.measureText(name(i).getText().toString()));
            }
            int cell;
            if (each < dp(44)) cell = Math.round(inside / (Math.max(1, (int) (inside / dp(58) - .5f)) + .5f));
            else cell = Math.round(Math.min(each, Math.max(count > 3 ? dp(100) : dp(82), Math.min(dp(120), widest + dp(14)))));
            for (int i = 0; i < count; i++) {
                View view = row.getChildAt(i);
                TextView name = name(i);
                pen.set(name.getPaint());
                pen.setTextSize(sp(11));
                float needed = pen.measureText(name.getText().toString()), fits = cell - dp(4);
                float size = needed <= fits ? sp(11) : Math.max(sp(8.5f), sp(11) * fits / needed);
                if (Math.abs(size - name.getTextSize()) > .5f) name.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, size);
                view.getLayoutParams().width = cell;
                view.forceLayout();
            }
            strip.getLayoutParams().width = Math.min(room, cell * count + row.getPaddingLeft() + row.getPaddingRight());
            row.forceLayout();
            strip.forceLayout();
        }
        super.onMeasure(widthSpec, heightSpec);
    }
    private TextView name(int at) { return (TextView) ((LinearLayout) row.getChildAt(at)).getChildAt(1); }
    private float sp(float value) { return android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, value, getResources().getDisplayMetrics()); }

    /** Actions always run the newest version; the icons are only rebuilt when they changed. */
    void show(Item primary, List<Item> next) {
        boolean unchanged = next.size() == items.size() && (primary == null ? main == null : primary.same(main));
        for (int i = 0; unchanged && i < next.size(); i++) unchanged = next.get(i).same(items.get(i));

        items = new ArrayList<>(next);
        main = primary;
        if (unchanged) return;
        // Only icons that were not there before come in; a step that turns on or off stays still.
        java.util.Set<String> before = new java.util.HashSet<>();
        for (int i = 0; i < row.getChildCount(); i++) before.add(String.valueOf(row.getChildAt(i).getContentDescription()));
        if (end.getChildCount() > 0) before.add(String.valueOf(end.getChildAt(0).getContentDescription()));
        row.removeAllViews();
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            int at = i;
            LinearLayout cell = new LinearLayout(getContext());
            cell.setOrientation(VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, dp(5), 0, dp(4));
            ImageView icon = mark(item.icon, 36);
            cell.addView(icon, new LayoutParams(dp(36), dp(36)));
            TextView name = new TextView(getContext());
            name.setText(item.label);
            name.setTextSize(11);
            name.setSingleLine();
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setGravity(Gravity.CENTER);
            name.setTextColor(item.on ? theme.ink : theme.muted);
            name.setTypeface(getResources().getFont(R.font.inter_medium));
            name.setPadding(0, dp(2), 0, 0);
            cell.addView(name, new LayoutParams(-2, -2));
            cell.setSelected(item.on);
            press(cell, item.label, () -> items.get(at).action.run());
            row.addView(cell, new LayoutParams(dp(64), -1));
            if (!before.contains(item.label)) enter(cell, i);
        }
        strip.setVisibility(items.isEmpty() ? GONE : VISIBLE);
        end.removeAllViews();
        if (main == null) return;
        ImageView button = new ImageView(getContext());
        int tone = IconShape.tone(getContext(), main.icon);
        button.setImageResource(main.icon);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(IconShape.onSolid(theme, tone)));
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(dp(21), dp(21), dp(21), dp(21));
        button.setBackground(new CookieShape(IconShape.solid(theme, tone), 8));
        button.setTooltipText(main.label);
        press(button, main.label, () -> { if (main != null) main.action.run(); });
        FrameLayout.LayoutParams place = new FrameLayout.LayoutParams(dp(70), dp(70));
        place.setMarginStart(dp(8));
        end.addView(button, place);
        if (!before.contains(main.label)) enter(button, items.size());
    }

    private ImageView mark(int icon, int size) {
        ImageView view = new ImageView(getContext());
        view.setImageDrawable(IconShape.of(getContext(), theme, icon, size));
        view.setDuplicateParentStateEnabled(true);
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }
    private void press(View view, String label, Runnable action) {
        view.setFocusable(true);
        view.setContentDescription(label);
        IconShape.springy(view);
        view.setOnClickListener(pressed -> { TouchFeedback.play(pressed, TouchFeedback.Cue.TAP); action.run(); });
    }
    private void enter(View view, int order) {
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        view.setAlpha(0);
        view.setTranslationY(dp(14));
        view.animate().alpha(1).translationY(0).setStartDelay(28L * Math.min(order, 7)).setDuration(260).setInterpolator(new OvershootInterpolator(1.4f));
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
