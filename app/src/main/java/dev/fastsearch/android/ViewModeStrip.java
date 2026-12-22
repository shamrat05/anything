package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;

import java.util.function.IntConsumer;

/** The layouts of the list side by side, so a menu can switch them with one tap. */
@SuppressLint("ViewConstructor")
final class ViewModeStrip extends LinearLayout {
    private static final int[] MODES = {1, 2, 3, 4};
    private static final int[] ICONS = {R.drawable.ic_list, R.drawable.ic_compact, R.drawable.ic_grid, R.drawable.ic_storage_map};
    private static final String[] NAMES = {"List", "Compact list", "Grid", "Storage map"};

    ViewModeStrip(Context context, UiTheme theme, int current, IntConsumer chosen) {
        super(context);
        float dp = getResources().getDisplayMetrics().density;
        setBackground(AppSheet.shape(theme.container, 22 * dp));
        setPadding(Math.round(3 * dp), Math.round(3 * dp), Math.round(3 * dp), Math.round(3 * dp));
        for (int i = 0; i < MODES.length; i++) {
            final int mode = MODES[i];
            boolean on = mode == current;
            ImageButton button = new ImageButton(context);
            button.setImageResource(ICONS[i]);
            button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            button.setImageTintList(ColorStateList.valueOf(on ? theme.ink : theme.muted));
            button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                    on ? AppSheet.shape(theme.selected, 19 * dp) : null, AppSheet.shape(-1, 19 * dp)));
            CharSequence name = MenuLabels.display(context, NAMES[i]);
            button.setContentDescription(name);
            button.setTooltipText(name);
            button.setSelected(on);
            button.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); chosen.accept(mode); });
            addView(button, new LayoutParams(0, Math.round(44 * dp), 1));
        }
    }
}
