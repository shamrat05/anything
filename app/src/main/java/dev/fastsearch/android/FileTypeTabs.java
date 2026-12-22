package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/** What a list is made of: one tab per kind of file with the space it takes, the biggest first. */
final class FileTypeTabs extends HorizontalScrollView {
    static final int ALL = -1;
    private final Activity activity;
    private final UiTheme theme;
    private final IntConsumer chosen;
    private final LinearLayout strip;
    private final Map<Integer, Long> sizes = new HashMap<>();

    FileTypeTabs(Activity activity, UiTheme theme, IntConsumer chosen) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.chosen = chosen;
        setHorizontalScrollBarEnabled(false);
        setHorizontalFadingEdgeEnabled(true);
        setFadingEdgeLength(dp(24));
        strip = new LinearLayout(activity);
        addView(strip);
        setVisibility(GONE);
    }

    /** Marks each kind with its colour, so the tabs also explain a coloured picture beside them. */
    void swatches(java.util.function.IntUnaryOperator colors) { this.colors = colors; }
    private java.util.function.IntUnaryOperator colors;

    void clear() { sizes.clear(); }
    void set(Map<Integer, Long> totals) { sizes.clear(); sizes.putAll(totals); }
    void add(FileEntry file) { sizes.merge(FileTypes.category(file), Math.max(0, file.size), DuplicateReview::add); }
    boolean has(int type) { return type == ALL || sizes.containsKey(type); }

    /** One kind only needs no tabs. */
    void show(int current) {
        strip.removeAllViews();
        setVisibility(sizes.size() > 1 ? VISIBLE : GONE);
        if (sizes.size() < 2) return;
        long all = 0;
        for (long size : sizes.values()) all = DuplicateReview.add(all, size);
        strip.addView(tab(ALL, activity.getString(R.string.type_all), all, current == ALL));
        List<Map.Entry<Integer, Long>> order = new ArrayList<>(sizes.entrySet());
        order.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        String[] names = activity.getResources().getStringArray(R.array.home_categories);
        for (Map.Entry<Integer, Long> type : order) {
            int key = type.getKey();
            strip.addView(tab(key, key > 2 && key < names.length ? names[key] : activity.getString(R.string.type_other),
                    type.getValue(), key == current));
        }
    }

    private View tab(int type, String name, long bytes, boolean selected) {
        LinearLayout tab = new LinearLayout(activity);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.setGravity(Gravity.CENTER_HORIZONTAL);
        tab.setPadding(dp(12), dp(5), dp(12), 0);
        tab.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(theme.ink & 0x00FFFFFF | 0x1F000000), null, AppSheet.shape(-1, dp(10))));
        TextView size = text(MainActivity.size(bytes), 15, selected ? theme.ink : theme.muted, R.font.inter_semibold);
        tab.addView(size);
        TextView kind = text(name, 12, selected ? theme.ink : theme.muted, R.font.inter);
        if (colors != null && type != ALL) {
            android.graphics.drawable.GradientDrawable dot = AppSheet.shape(colors.applyAsInt(type), dp(4));
            dot.setBounds(0, 0, dp(8), dp(8));
            kind.setCompoundDrawablesRelative(dot, null, null, null);
            kind.setCompoundDrawablePadding(dp(5));
        }
        tab.addView(kind);
        View mark = new View(activity);
        mark.setBackground(selected ? AppSheet.shape(theme.accent, dp(2)) : null);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, dp(3));
        place.topMargin = dp(5);
        tab.addView(mark, place);
        tab.setMinimumHeight(dp(48));
        tab.setMinimumWidth(dp(56));
        tab.setSelected(selected);
        tab.setFocusable(true);
        tab.setContentDescription(name + ", " + MainActivity.size(bytes));
        tab.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); chosen.accept(type); });
        return tab;
    }

    private TextView text(String value, int size, int color, int font) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setSingleLine();
        view.setIncludeFontPadding(false);
        view.setPadding(0, dp(2), 0, 0);
        view.setTypeface(getResources().getFont(font));
        return view;
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
