package dev.fastsearch.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** One choice out of a few, all of them in sight; the lines wrap instead of scrolling away. */
final class ChipGroup extends ViewGroup {
    private final UiTheme theme;
    private final IntConsumer chosen;
    private int selected;

    ChipGroup(Context context, UiTheme theme, String[] names, int selected, IntConsumer chosen) {
        super(context);
        this.theme = theme; this.selected = selected; this.chosen = chosen;
        for (int i = 0; i < names.length; i++) {
            int at = i;
            TextView chip = new TextView(context);
            chip.setText(names[i]);
            chip.setTextSize(14);
            chip.setTypeface(context.getResources().getFont(R.font.inter_medium));
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine();
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setMinWidth(dp(48));
            chip.setPadding(dp(16), 0, dp(16), 0);
            chip.setFocusable(true);
            IconShape.springy(chip);
            chip.setOnClickListener(view -> {
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
                this.selected = at;
                paint();
                this.chosen.accept(at);
            });
            addView(chip);
        }
        paint();
    }
    int selected() { return selected; }
    private void paint() {
        for (int i = 0; i < getChildCount(); i++) {
            TextView chip = (TextView) getChildAt(i);
            boolean on = i == selected;
            chip.setSelected(on);
            chip.setTextColor(on ? theme.primaryInk() : theme.ink);
            chip.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.dark ? 0x33FFFFFF : 0x22155CCE),
                    on ? theme.primaryAction(dp(22)) : AppSheet.shape(theme.expressive ? theme.container : theme.card, dp(14)), null));
        }
    }
    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(width, flow(width, false));
    }
    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) { flow(r - l, true); }
    private int flow(int width, boolean place) {
        int x = 0, y = 0, high = dp(44), gap = dp(8);
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        for (int i = 0; i < getChildCount(); i++) {
            View chip = getChildAt(i);
            if (!place) chip.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(high, MeasureSpec.EXACTLY));
            int wide = chip.getMeasuredWidth();
            if (x > 0 && x + wide > width) { x = 0; y += high + gap; }
            if (place) { int left = rtl ? width - x - wide : x; chip.layout(left, y, left + wide, y + high); }
            x += wide + gap;
        }
        return y + high;
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
