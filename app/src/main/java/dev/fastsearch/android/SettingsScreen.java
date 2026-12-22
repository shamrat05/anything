package dev.fastsearch.android;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** Every setting on one searchable screen. Values change in place; the screen never has to be left to see the result. */
final class SettingsScreen {
    private static final int SWITCH = 0, CHOICE = 1, SLIDER = 2, OPEN = 3;

    static final class Row {
        final int kind, icon;
        final String heading, label;
        BooleanSupplier on;
        Consumer<Boolean> turn;
        String[] options;
        IntSupplier current;
        IntConsumer choose;
        int least, most, step;
        IntFunction<String> name;
        Supplier<String> value;
        Runnable open;
        Row(int kind, String heading, int icon, String label) {
            this.kind = kind;
            this.heading = heading;
            this.icon = icon;
            this.label = label;
        }
    }

    static final class Page {
        final String id, title;
        final int icon;
        final List<Row> rows = new ArrayList<>();
        /** The heading over this page's card on the first page. */
        final String section;
        final Supplier<String> summary;
        private String heading = "";

        Page(String id, String section, int icon, String title, Supplier<String> summary) {
            this.id = id;
            this.section = section;
            this.icon = icon;
            this.title = title;
            this.summary = summary;
        }
        Page group(String title) { heading = title; return this; }
        private Row add(int kind, int icon, String label) {
            Row row = new Row(kind, heading, icon, label);
            rows.add(row);
            return row;
        }
        Page toggle(int icon, String label, BooleanSupplier on, Consumer<Boolean> turn) {
            Row row = add(SWITCH, icon, label);
            row.on = on;
            row.turn = turn;
            return this;
        }
        Page choose(int icon, String label, String[] options, IntSupplier current, IntConsumer choose) {
            Row row = add(CHOICE, icon, label);
            row.options = options;
            row.current = current;
            row.choose = choose;
            return this;
        }
        Page slide(int icon, String label, int least, int most, int step, IntSupplier current, IntConsumer choose, IntFunction<String> name) {
            Row row = add(SLIDER, icon, label);
            row.least = least;
            row.most = most;
            row.step = step;
            row.current = current;
            row.choose = choose;
            row.name = name;
            return this;
        }
        Page open(int icon, String label, Supplier<String> value, Runnable open) {
            Row row = add(OPEN, icon, label);
            row.value = value;
            row.open = open;
            return this;
        }
    }

    private final Activity activity;
    private final UiTheme theme;
    private final AppSheet sheet;
    private final List<Page> pages;
    private final ScrollView scroll;
    private final LinearLayout list;
    private final EditText search;
    private final ImageButton back;
    private Page page;
    private Row wanted;
    private int homeScroll;

    SettingsScreen(Activity activity, List<Page> pages, String opened, int offset) {
        this.activity = activity;
        this.pages = pages;
        sheet = new AppSheet(activity, activity.getString(R.string.anything_settings_title), true);
        theme = sheet.theme;
        back = new ImageButton(activity);
        back.setBackground(DesignSystem.iconSurface(activity, theme, false));
        back.setImageResource(R.drawable.ic_back);
        IconShape.quiet(back, theme, R.drawable.ic_back, theme.glyphInk());
        back.setContentDescription(activity.getString(R.string.settings_back));
        back.setOnClickListener(view -> home());
        sheet.headerLead(back);

        search = new EditText(activity);
        search.setHint(R.string.browser_workspace_settings_search);
        search.setSingleLine();
        search.setTextSize(16);
        search.setTextColor(theme.ink);
        search.setHintTextColor(theme.muted);
        search.setBackground(AppSheet.shape(theme.card, dp(26)));
        search.setPaddingRelative(dp(18), 0, dp(18), 0);
        search.setCompoundDrawablePadding(dp(12));
        android.graphics.drawable.Drawable glass = activity.getDrawable(R.drawable.ic_search).mutate();
        glass.setTint(theme.muted);
        glass.setBounds(0, 0, dp(20), dp(20));
        search.setCompoundDrawablesRelative(glass, null, null, null);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        LinearLayout.LayoutParams field = new LinearLayout.LayoutParams(-1, dp(52));
        field.setMargins(dp(4), dp(2), dp(4), dp(6));
        sheet.content.addView(search, field);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { if (page == null) fill(); }
        });

        list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(4), 0, dp(4), dp(28));
        scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list);
        sheet.content.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        sheet.setBackNavigation(() -> {
            if (page != null) { home(); return true; }
            if (search.length() > 0) { search.setText(""); return true; }
            return false;
        });
        for (Page candidate : pages) if (candidate.id.equals(opened)) page = candidate;
        fill();
        scroll.post(() -> scroll.scrollTo(0, offset));
    }

    AppSheet sheet() { return sheet; }
    String opened() { return page == null ? "" : page.id; }
    int offset() { return scroll.getScrollY(); }
    /** Values can change outside this screen, for example in the system's own settings. */
    void refresh() { fill(); }

    private void home() {
        page = null;
        turn(false);
        scroll.post(() -> scroll.scrollTo(0, homeScroll));
    }
    private void open(Page next, Row row) {
        homeScroll = scroll.getScrollY();
        page = next;
        wanted = row;
        android.view.inputmethod.InputMethodManager keyboard = activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(search.getWindowToken(), 0);
        turn(true);
    }
    /** The new page moves in a short way from the side it belongs to; nothing else on the screen moves. */
    private void turn(boolean deeper) {
        fill();
        scroll.scrollTo(0, 0);
        boolean mirrored = list.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
        list.setAlpha(0);
        list.setTranslationX(dp(28) * (deeper != mirrored ? 1 : -1));
        list.animate().alpha(1).translationX(0).setDuration(200).setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f)).start();
    }

    private void fill() {
        list.removeAllViews();
        boolean top = page == null;
        back.setVisibility(top ? View.GONE : View.VISIBLE);
        search.setVisibility(top ? View.VISIBLE : View.GONE);
        sheet.retitle(top ? activity.getString(R.string.anything_settings_title) : page.title);
        if (!top) { fillPage(page.rows); return; }
        String text = search.getText().toString().trim().toLowerCase(Locale.getDefault());
        if (text.isEmpty()) fillHome(); else fillMatches(text);
    }

    private void fillHome() {
        for (int i = 0; i < pages.size(); i++) {
            Page next = pages.get(i);
            boolean first = i == 0 || !pages.get(i - 1).section.equals(next.section);
            boolean last = i == pages.size() - 1 || !pages.get(i + 1).section.equals(next.section);
            if (first) heading(next.section, i == 0);
            card(link(next.icon, next.title, next.summary.get(), () -> open(next, null)), edges(first, last), first);
        }
    }
    private void fillMatches(String text) {
        int shown = 0;
        for (Page next : pages) for (Row row : next.rows) {
            if (!row.label.toLowerCase(Locale.getDefault()).contains(text) && !next.title.toLowerCase(Locale.getDefault()).contains(text)
                    && !row.heading.toLowerCase(Locale.getDefault()).contains(text)) continue;
            card(link(row.icon, row.label, next.title, () -> open(next, row)), GroupedSurface.SINGLE, shown == 0);
            shown++;
        }
        if (shown > 0) return;
        TextView nothing = text(activity.getString(R.string.browser_workspace_settings_empty), 15, theme.muted);
        nothing.setGravity(Gravity.CENTER);
        nothing.setPadding(0, dp(48), 0, 0);
        list.addView(nothing, new LinearLayout.LayoutParams(-1, -2));
    }
    private void fillPage(List<Row> rows) {
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            boolean first = i == 0 || !rows.get(i - 1).heading.equals(row.heading);
            boolean last = i == rows.size() - 1 || !rows.get(i + 1).heading.equals(row.heading);
            if (first && !row.heading.isEmpty()) heading(row.heading, i == 0);
            View built = row.kind == SWITCH ? toggle(row) : row.kind == CHOICE ? choice(row) : row.kind == SLIDER ? slider(row)
                    : link(row.icon, row.label, row.value == null ? null : row.value.get(), row.open);
            card(built, edges(first, last), first);
            if (row == wanted) {
                wanted = null;
                built.post(() -> {
                    scroll.smoothScrollTo(0, Math.max(0, built.getTop() - dp(90)));
                    ValueAnimator pulse = ValueAnimator.ofFloat(1, 1.03f, 1);
                    pulse.setStartDelay(180);
                    pulse.setDuration(420);
                    pulse.addUpdateListener(step -> { float at = (float) step.getAnimatedValue(); built.setScaleX(at); built.setScaleY(at); });
                    pulse.start();
                });
            }
        }
    }

    private static int edges(boolean first, boolean last) { return (first ? GroupedSurface.START : 0) | (last ? GroupedSurface.END : 0); }
    private void heading(String title, boolean top) {
        if (title.isEmpty()) return;
        TextView label = text(title, 14, theme.muted);
        label.setPaddingRelative(dp(14), top ? dp(8) : dp(22), dp(14), dp(8));
        if (Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
        list.addView(label);
    }
    private void card(View row, int edges, boolean first) {
        GroupedSurface.bind(row, theme, edges, false);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        if (!first) place.topMargin = dp(3);
        list.addView(row, place);
    }

    private LinearLayout line(int icon, String label, String value) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPaddingRelative(dp(14), dp(8), dp(14), dp(8));
        ImageView shape = new ImageView(activity);
        shape.setImageDrawable(IconShape.of(activity, theme, icon, 40));
        shape.setDuplicateParentStateEnabled(true);
        shape.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(shape, new LinearLayout.LayoutParams(dp(40), dp(40)));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPaddingRelative(dp(14), 0, dp(8), 0);
        words.addView(text(label, 16, theme.ink));
        TextView detail = text(value, 13, theme.muted);
        detail.setTag("detail");
        detail.setMaxLines(1);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        detail.setVisibility(TextUtils.isEmpty(value) ? View.GONE : View.VISIBLE);
        words.addView(detail);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        return row;
    }
    private View link(int icon, String label, String value, Runnable open) {
        LinearLayout row = line(icon, label, value);
        ImageView arrow = new ImageView(activity);
        arrow.setImageResource(R.drawable.ic_chevron_right);
        arrow.setImageTintList(ColorStateList.valueOf(theme.muted));
        row.addView(arrow, new LinearLayout.LayoutParams(dp(18), dp(18)));
        row.setFocusable(true);
        row.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); open.run(); });
        return row;
    }
    private View toggle(Row model) {
        LinearLayout row = line(model.icon, model.label, null);
        Switch control = new Switch(activity);
        control.setChecked(model.on.getAsBoolean());
        control.setClickable(false);
        control.setFocusable(false);
        control.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int tone = IconShape.tone(activity, model.icon);
        int[][] states = {{android.R.attr.state_checked}, {}};
        control.setThumbTintList(new ColorStateList(states, new int[]{IconShape.solid(theme, tone), theme.muted}));
        control.setTrackTintList(new ColorStateList(states, new int[]{IconShape.solid(theme, tone), theme.muted}));
        row.addView(control);
        row.setFocusable(true);
        describe(row, model.label, control);
        row.setOnClickListener(view -> {
            boolean next = !model.on.getAsBoolean();
            TouchFeedback.play(view, TouchFeedback.Cue.TAP);
            model.turn.accept(next);
            control.setChecked(model.on.getAsBoolean());
        });
        return row;
    }
    private static void describe(View row, String label, Switch control) {
        row.setContentDescription(label);
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(control.isChecked());
            }
        });
    }
    private View slider(Row model) {
        LinearLayout box = column();
        LinearLayout top = line(model.icon, model.label, model.name.apply(model.current.getAsInt()));
        TextView detail = top.findViewWithTag("detail");
        SeekBar bar = new SeekBar(activity);
        bar.setContentDescription(model.label);
        bar.setMax((model.most - model.least) / model.step);
        bar.setProgress((model.current.getAsInt() - model.least) / model.step);
        int color = IconShape.solid(theme, IconShape.tone(activity, model.icon));
        bar.setProgressTintList(ColorStateList.valueOf(color));
        bar.setThumbTintList(ColorStateList.valueOf(color));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(theme.muted));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seek, int at, boolean user) {
                detail.setText(model.name.apply(model.least + at * model.step));
                if (user) TouchFeedback.play(seek, TouchFeedback.Cue.TAP);
                // Keys and accessibility actions change the value without a tracking gesture.
                if (user && !seek.isPressed()) model.choose.accept(model.least + at * model.step);
            }
            @Override public void onStartTrackingTouch(SeekBar seek) {}
            @Override public void onStopTrackingTouch(SeekBar seek) { model.choose.accept(model.least + seek.getProgress() * model.step); }
        });
        box.addView(top);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, dp(44));
        place.setMargins(dp(6), 0, dp(6), dp(6));
        box.addView(bar, place);
        return box;
    }
    private View choice(Row model) {
        boolean brief = model.options.length <= 4;
        for (String option : model.options) brief &= option.length() <= (model.options.length > 3 ? 8 : 12);
        return brief ? segments(model) : menu(model);
    }
    private View segments(Row model) {
        LinearLayout box = column();
        box.addView(line(model.icon, model.label, null));
        LinearLayout track = new LinearLayout(activity);
        track.setPadding(dp(4), dp(4), dp(4), dp(4));
        track.setBackground(AppSheet.shape(theme.surface, dp(24)));
        int tone = IconShape.tone(activity, model.icon), chosen = IconShape.solid(theme, tone);
        TextView[] parts = new TextView[model.options.length];
        for (int i = 0; i < parts.length; i++) {
            int index = i;
            TextView part = parts[i] = text(model.options[i], 14, theme.ink);
            part.setGravity(Gravity.CENTER);
            part.setSingleLine();
            part.setEllipsize(TextUtils.TruncateAt.END);
            part.setFocusable(true);
            GradientDrawable fill = AppSheet.shape(chosen, dp(20));
            part.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), fill, AppSheet.shape(-1, dp(20))));
            part.setTag(fill);
            part.setOnClickListener(view -> {
                int before = model.current.getAsInt();
                if (before == index) return;
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
                model.choose.accept(index);
                mark(parts, model.current.getAsInt(), tone, before);
            });
            LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(0, dp(40), 1);
            track.addView(part, place);
        }
        mark(parts, model.current.getAsInt(), tone, -1);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.setMargins(dp(14), 0, dp(14), dp(14));
        box.addView(track, place);
        return box;
    }
    private void mark(TextView[] parts, int current, int tone, int before) {
        int full = IconShape.solid(theme, tone), none = full & 0xFFFFFF;
        for (int i = 0; i < parts.length; i++) {
            GradientDrawable fill = (GradientDrawable) parts[i].getTag();
            boolean on = i == current;
            parts[i].setSelected(on);
            parts[i].setTextColor(on ? IconShape.onSolid(theme, tone) : theme.muted);
            if (before < 0 || i != current && i != before) { fill.setColor(on ? full : none); continue; }
            ValueAnimator change = ValueAnimator.ofObject(new ArgbEvaluator(), on ? none : full, on ? full : none);
            change.setDuration(180);
            change.addUpdateListener(step -> fill.setColor((int) step.getAnimatedValue()));
            change.start();
        }
    }
    /** Longer lists open below their own row. */
    private View menu(Row model) {
        LinearLayout box = column();
        LinearLayout top = line(model.icon, model.label, name(model));
        TextView detail = top.findViewWithTag("detail");
        ImageView arrow = new ImageView(activity);
        arrow.setImageResource(R.drawable.ic_chevron_right);
        arrow.setImageTintList(ColorStateList.valueOf(theme.muted));
        arrow.setRotation(90);
        top.addView(arrow, new LinearLayout.LayoutParams(dp(18), dp(18)));
        LinearLayout options = column();
        options.setPaddingRelative(dp(60), 0, dp(8), dp(8));
        options.setVisibility(View.GONE);
        int tone = IconShape.tone(activity, model.icon);
        TextView[] parts = new TextView[model.options.length];
        for (int i = 0; i < parts.length; i++) {
            int index = i;
            TextView part = parts[i] = text(model.options[i], 15, theme.ink);
            part.setMinHeight(dp(46));
            part.setPaddingRelative(dp(14), 0, dp(14), 0);
            part.setFocusable(true);
            GradientDrawable fill = AppSheet.shape(0, dp(20));
            part.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), fill, AppSheet.shape(-1, dp(20))));
            part.setTag(fill);
            part.setOnClickListener(view -> {
                int before = model.current.getAsInt();
                if (before == index) return;
                TouchFeedback.play(view, TouchFeedback.Cue.TAP);
                model.choose.accept(index);
                mark(parts, model.current.getAsInt(), tone, before);
                detail.setText(name(model));
            });
            options.addView(part, new LinearLayout.LayoutParams(-1, -2));
        }
        mark(parts, model.current.getAsInt(), tone, -1);
        top.setFocusable(true);
        top.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line), null, AppSheet.shape(-1, dp(20))));
        top.setOnClickListener(view -> {
            boolean show = options.getVisibility() != View.VISIBLE;
            TouchFeedback.play(view, TouchFeedback.Cue.TAP);
            android.transition.AutoTransition change = new android.transition.AutoTransition();
            change.setOrdering(android.transition.TransitionSet.ORDERING_TOGETHER);
            change.setDuration(180);
            android.transition.TransitionManager.beginDelayedTransition(list, change);
            options.setVisibility(show ? View.VISIBLE : View.GONE);
            arrow.animate().rotation(show ? 270 : 90).setDuration(180).start();
        });
        box.addView(top);
        box.addView(options);
        return box;
    }
    private static String name(Row model) {
        int at = model.current.getAsInt();
        return at < 0 || at >= model.options.length ? "" : model.options[at];
    }

    private LinearLayout column() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }
    private TextView text(String value, int size, int color) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }
    private int dp(float value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
}
