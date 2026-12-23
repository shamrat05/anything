package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.StatFs;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The cleaner's first screen: every kind of file worth reviewing, the biggest at the top. */
final class CleanerOverview extends ScrollView {
    /** Comparing contents takes longest, so duplicates are filled in last. */
    static final CleanerSheet.Mode[] ORDER = {CleanerSheet.Mode.LARGE, CleanerSheet.Mode.TEMP_CACHE,
            CleanerSheet.Mode.DOWNLOADS, CleanerSheet.Mode.SCREENSHOTS, CleanerSheet.Mode.SOCIAL,
            CleanerSheet.Mode.THUMBNAILS, CleanerSheet.Mode.ARCHIVES, CleanerSheet.Mode.BACKUPS,
            CleanerSheet.Mode.DUPLICATES};

    private final class Line {
        LinearLayout view;
        TextView size, count;
        ProgressBar busy;
        Share share;
        long bytes = -1;
    }

    private final Activity activity;
    private final UiTheme theme;
    private final Map<CleanerSheet.Mode, Line> lines = new EnumMap<>(CleanerSheet.Mode.class);
    private final LinearLayout list;
    private final TextView free, detail;
    private final Share used;
    private final Button again;

    CleanerOverview(Activity activity, AppSheet sheet, Consumer<CleanerSheet.Mode> open, Runnable refresh, Runnable settings) {
        super(activity);
        this.activity = activity;
        theme = sheet.theme;
        setClipToPadding(false);
        setVerticalScrollBarEnabled(false);
        LinearLayout page = column();
        page.setPadding(0, dp(4), 0, dp(16));
        addView(page, new LayoutParams(-1, -2));

        free = text("", 40, theme.ink, R.font.inter_semibold);
        free.setLetterSpacing(-.035f);
        free.setPadding(dp(8), 0, dp(8), 0);
        page.addView(free);
        used = new Share(10);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, dp(10));
        bar.setMargins(dp(8), dp(10), dp(8), dp(9));
        page.addView(used, bar);
        detail = text("", 13, theme.muted, R.font.inter);
        detail.setPadding(dp(8), 0, dp(8), dp(18));
        page.addView(detail);

        list = column();
        for (CleanerSheet.Mode mode : ORDER) list.addView(line(mode, open));
        list.addView(line(CleanerSheet.Mode.CUSTOM, open));
        page.addView(list, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout foot = new LinearLayout(activity);
        again = DesignSystem.action(activity, theme, false);
        again.setText(R.string.cleaner_refresh);
        again.setOnClickListener(view -> refresh.run());
        foot.addView(again, new LinearLayout.LayoutParams(0, -2, 1));
        Button system = DesignSystem.action(activity, theme, false);
        system.setText(R.string.cleaner_android_storage);
        system.setOnClickListener(view -> settings.run());
        LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, -2, 1);
        second.setMarginStart(dp(8));
        foot.addView(system, second);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = dp(16);
        page.addView(foot, place);
        showSpace();
    }

    private View line(CleanerSheet.Mode mode, Consumer<CleanerSheet.Mode> open) {
        Line line = new Line();
        LinearLayout view = line.view = new LinearLayout(activity);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setMinimumHeight(dp(64));
        view.setPaddingRelative(dp(8), dp(9), dp(8), dp(9));
        view.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(theme.ink & 0x00FFFFFF | 0x1F000000), null, AppSheet.shape(-1, dp(14))));
        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(IconShape.of(activity, theme, mode.icon, 44));
        icon.setDuplicateParentStateEnabled(true);
        IconShape.springy(view);
        view.addView(icon, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout words = column();
        words.setPaddingRelative(dp(14), 0, dp(12), 0);
        words.addView(text(activity.getString(mode.label), 15, theme.ink, R.font.inter_medium));
        line.count = text(mode == CleanerSheet.Mode.CUSTOM ? activity.getString(mode.hint) : "", 13, theme.muted, R.font.inter);
        line.count.setPadding(0, dp(2), 0, 0);
        words.addView(line.count);
        line.share = new Share(3);
        line.share.setVisibility(GONE);
        LinearLayout.LayoutParams share = new LinearLayout.LayoutParams(-1, dp(3));
        share.topMargin = dp(8);
        words.addView(line.share, share);
        view.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        line.busy = new Controls.Busy(activity, null, android.R.attr.progressBarStyleSmall);
        line.busy.setIndeterminateTintList(ColorStateList.valueOf(theme.accent));
        line.busy.setVisibility(GONE);
        view.addView(line.busy, new LinearLayout.LayoutParams(dp(18), dp(18)));
        line.size = text("", 16, theme.ink, R.font.inter_semibold);
        view.addView(line.size);
        view.setOnClickListener(v -> { TouchFeedback.play(v, TouchFeedback.Cue.TAP); open.accept(mode); });
        lines.put(mode, line);
        return view;
    }

    void showSpace() {
        try {
            StatFs disk = new StatFs(android.os.Environment.getExternalStorageDirectory().getPath());
            long total = disk.getTotalBytes(), available = disk.getAvailableBytes();
            free.setText(activity.getString(R.string.drawer_free, MainActivity.size(available)));
            detail.setText(activity.getString(R.string.drawer_used_of, MainActivity.size(total - available), MainActivity.size(total)));
            used.set(total <= 0 ? 0 : (total - available) / (float) total);
        } catch (RuntimeException unavailable) { free.setText(R.string.cleaner_sheet_smart_cleaner); }
    }

    void busy(boolean running) {
        again.setEnabled(!running);
        again.setText(running ? R.string.cleaner_refreshing : R.string.cleaner_refresh);
        if (running) return;
        for (Line line : lines.values()) line.busy.setVisibility(GONE);
        arrange();
    }

    void checking(CleanerSheet.Mode mode) {
        for (Map.Entry<CleanerSheet.Mode, Line> item : lines.entrySet()) {
            boolean now = item.getKey() == mode;
            item.getValue().busy.setVisibility(now ? VISIBLE : GONE);
            if (now) item.getValue().size.setText("");
        }
        if (mode == CleanerSheet.Mode.DUPLICATES) {
            lines.get(mode).count.setText(R.string.cleaner_comparing_copies);
            arrange();
        }
    }

    void found(CleanerSheet.Mode mode, int count, long bytes, boolean limited) {
        Line line = lines.get(mode);
        if (line == null) return;
        line.busy.setVisibility(GONE);
        line.bytes = count == 0 ? -1 : bytes;
        line.size.setText(count == 0 ? "" : MainActivity.size(bytes));
        String files = activity.getResources().getQuantityString(R.plurals.cleaner_file_count, count,
                NumberFormat.getIntegerInstance().format(count));
        line.count.setText(count == 0 ? activity.getString(R.string.cleaner_overview_clear)
                : limited ? activity.getString(R.string.cleaner_overview_more, files) : files);
    }

    /** Biggest first, once the sizes are known, with each bar measured against the biggest. */
    private void arrange() {
        List<Line> order = new ArrayList<>();
        for (CleanerSheet.Mode mode : ORDER) order.add(lines.get(mode));
        order.sort((a, b) -> Long.compare(b.bytes, a.bytes));
        long most = Math.max(1, order.get(0).bytes);
        boolean moved = false;
        for (int i = 0; i < order.size(); i++) {
            Line line = order.get(i);
            line.share.setVisibility(line.bytes > 0 ? VISIBLE : GONE);
            line.share.set(Math.max(0, line.bytes) / (float) most);
            moved |= list.indexOfChild(line.view) != i;
        }
        if (!moved) return;
        if (isLaidOut() && android.animation.ValueAnimator.areAnimatorsEnabled())
            android.transition.TransitionManager.beginDelayedTransition(list,
                    new android.transition.ChangeBounds().setDuration(260));
        for (int i = 0; i < order.size(); i++) {
            list.removeView(order.get(i).view);
            list.addView(order.get(i).view, i);
        }
    }

    /** One solid bar: how much of the whole this is. */
    private final class Share extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean track;
        private float part;
        Share(int height) {
            super(activity);
            track = height > 4;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        void set(float value) { part = value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            float width = getWidth(), height = getHeight(), length = part <= 0 ? 0 : Math.max(height, width * part);
            if (track) {
                paint.setColor(theme.container);
                canvas.drawRoundRect(0, 0, width, height, height / 2, height / 2, paint);
            }
            paint.setColor(theme.accent);
            float left = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? width - length : 0;
            canvas.drawRoundRect(left, 0, left + length, height, height / 2, height / 2, paint);
        }
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(activity);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }
    private TextView text(String value, int size, int color, int font) {
        TextView view = new TextView(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(getResources().getFont(font));
        return view;
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
