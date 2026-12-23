package dev.fastsearch.android;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;

import java.util.concurrent.ExecutorService;

/**
 * Shows the current file above its own list, so files can be looked at, swiped through and
 * selected without leaving the list. The list stays usable underneath.
 */
final class LivePreview extends LinearLayout {
    interface Host {
        /** The file beside this one in list order, or null at either end. */
        FileEntry beside(FileEntry entry, int direction);
        boolean selectable(FileEntry entry);
        boolean selected(FileEntry entry);
        void select(FileEntry entry);
        /** Keep the list row of the shown file in view. */
        void shown(FileEntry entry);
        void open(FileEntry entry);
        boolean root();
        /** What else can be done with the shown file. */
        default void more(FileEntry entry, View anchor) { }
        default boolean hasMore() { return false; }
        /** The list under the preview, so its rows can stay where they are while the preview opens and closes. */
        default android.widget.AbsListView list() { return null; }
        /** Whether the row at this place of the list is, or contains, the file. */
        default boolean holds(int position, FileEntry entry) { return false; }
        /** The part of that row that is the file's own. */
        default View cell(View row, FileEntry entry) { return row; }
        /** The file's number and how many there are, or null when that is not known. */
        default int[] place(FileEntry entry) { return null; }
    }

    private final Activity activity;
    private final UiTheme theme;
    private final ExecutorService worker;
    private final ThumbnailLoader thumbnails;
    private final Host host;
    private final FrameLayout stage;
    private final TextView name, detail;
    private final CheckBox check;
    private final int height;
    private QuickPreviewCard card;
    private FileEntry entry;

    LivePreview(Activity activity, UiTheme theme, ExecutorService worker, ThumbnailLoader thumbnails, Host host) {
        super(activity);
        this.activity = activity;
        this.theme = theme;
        this.worker = worker;
        this.thumbnails = thumbnails;
        this.host = host;
        setOrientation(VERTICAL);
        setBackground(AppSheet.shape(theme.card, ExpressivePalette.corner(dp(18))));
        setClipToOutline(true);
        setVisibility(GONE);
        int screen = getResources().getDisplayMetrics().heightPixels;
        height = Math.max(dp(150), Math.min(dp(330), Math.round(screen * .32f)));
        stage = new FrameLayout(activity);
        addView(stage, new LayoutParams(-1, height));

        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        check = new Controls.Tick(activity);
        check.setButtonTintList(new android.content.res.ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[0]}, new int[]{theme.accent, theme.muted}));
        check.setOnClickListener(view -> {
            if (entry == null) return;
            host.select(entry);
            refresh();
            TouchFeedback.play(view, TouchFeedback.Cue.TAP);
        });
        bar.addView(check, new LayoutParams(dp(48), dp(48)));
        LinearLayout words = new LinearLayout(activity);
        words.setOrientation(VERTICAL);
        name = line(14, theme.ink, TextUtils.TruncateAt.MIDDLE);
        detail = line(12, theme.muted, TextUtils.TruncateAt.END);
        words.addView(name);
        words.addView(detail);
        mini = new android.widget.ImageView(activity);
        mini.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        mini.setBackground(AppSheet.shape(theme.container, dp(9)));
        mini.setClipToOutline(true);
        mini.setVisibility(GONE);
        mini.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams small = new LayoutParams(dp(38), dp(38));
        small.setMarginEnd(dp(6));
        bar.addView(mini, small);
        words.setGravity(Gravity.CENTER_VERTICAL);
        words.setOnTouchListener(new Resize());
        words.setOnClickListener(view -> { int end = shown < tall / 2 ? tall : 0; settle(end); choose(end); });
        words.setOnLongClickListener(view -> { if (entry != null) QuickPreviewCard.copyText(activity, activity.getString(R.string.file_properties_ui_file_path), entry.path()); return true; });
        bar.addView(words, new LayoutParams(0, -1, 1));
        if (host.hasMore()) {
            ImageButton[] more = new ImageButton[1];
            more[0] = icon(R.drawable.ic_more_vertical, R.string.live_preview_more, () -> { if (entry != null) host.more(entry, more[0]); });
            bar.addView(more[0]);
        }
        bar.addView(icon(R.drawable.ic_open_full, R.string.live_preview_open, () -> { if (entry != null) host.open(entry); }));
        bar.addView(icon(R.drawable.ic_close, R.string.live_preview_close, this::hide));
        addView(bar, new LayoutParams(-1, dp(52)));
    }

    private final android.widget.ImageView mini;
    private int tall, shown;
    private android.animation.ValueAnimator settling;
    private static final String PART = "livePreviewPart";
    /** The size was set by hand: neither the list nor another file changes it. */
    private boolean pinned;

    /** Remembers a size set by hand, for every list. Full size goes back to following the list. */
    private void choose(int size) {
        pinned = size < tall;
        activity.getSharedPreferences("ui", 0).edit().putFloat(PART, pinned ? size / (float) tall : 1).apply();
    }
    private void dropped(float upward) {
        int end = Math.abs(upward) > 700 * getResources().getDisplayMetrics().density ? upward > 0 ? 0 : tall : shown < dp(56) ? 0 : shown;
        if (end != shown) settle(end);
        choose(end);
    }

    /** The preview takes its room from above: the rows on screen stay under the finger. */
    private void keepRows(Runnable change, FileEntry visible) {
        android.widget.AbsListView list = host.list();
        if (list == null || !list.isShown()) { change.run(); if (visible != null) host.shown(visible); return; }
        int[] at = new int[2];
        list.getLocationInWindow(at);
        int before = at[1];
        change.run();
        list.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                android.view.ViewTreeObserver watch = list.getViewTreeObserver();
                if (watch.isAlive()) watch.removeOnPreDrawListener(this);
                list.getLocationInWindow(at);
                if (at[1] != before) list.scrollListBy(at[1] - before);
                if (visible != null && entry == visible) host.shown(visible);
                return true;
            }
        });
    }

    /** Dragging the name bar sets any size; a tap switches between small and full. */
    private final class Resize implements OnTouchListener {
        private final int slop = android.view.ViewConfiguration.get(activity).getScaledTouchSlop();
        private float last, start;
        private boolean moving;
        private android.view.VelocityTracker speed;
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        @Override public boolean onTouch(View view, android.view.MotionEvent event) {
            float y = event.getRawY();
            android.view.MotionEvent whole = android.view.MotionEvent.obtain(event);
            whole.setLocation(event.getRawX(), y);
            if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                start = last = y; moving = false;
                if (speed != null) speed.recycle();
                speed = android.view.VelocityTracker.obtain();
            }
            if (speed != null) speed.addMovement(whole);
            whole.recycle();
            switch (event.getActionMasked()) {
                case android.view.MotionEvent.ACTION_MOVE:
                    if (!moving && Math.abs(y - start) > slop) { moving = true; last = y; view.setPressed(false); getParent().requestDisallowInterceptTouchEvent(true); }
                    if (moving) { stopSettling(); size(shown + Math.round(y - last)); last = y; }
                    return moving;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    if (speed != null) {
                        speed.computeCurrentVelocity(1000);
                        float v = speed.getYVelocity();
                        speed.recycle(); speed = null;
                        if (moving) dropped(-v);
                    }
                    return moving;
                default: return false;
            }
        }
    }

    boolean whole() { return entry == null || pinned || shown >= tall; }

    /** Takes what it can of a list scroll: up makes the preview smaller, down gives it back. */
    int scroll(int dy) {
        if (entry == null || pinned || dy == 0) return 0;
        stopSettling();
        int before = shown;
        size(shown - dy);
        return before - shown;
    }

    /** After a fling go all the way; a slow release stays exactly where it was left. */
    boolean finish(float upward) {
        if (entry == null || pinned) return false;
        if (Math.abs(upward) > 700 * getResources().getDisplayMetrics().density / 2) {
            boolean moved = upward > 0 ? shown > 0 : shown < tall;
            if (moved) settle(upward > 0 ? 0 : tall);
            return moved;
        }
        if (shown > 0 && shown < dp(56)) settle(0);
        return false;
    }

    private void size(int next) {
        next = Math.max(0, Math.min(tall, next));
        if (next == shown && stage.getLayoutParams().height == next) return;
        shown = next;
        stage.getLayoutParams().height = next;
        stage.requestLayout();
        fit();
    }

    /** The picture keeps its layout and is only drawn smaller, so it follows the finger smoothly. */
    private void fit() {
        float part = tall == 0 ? 1 : shown / (float) tall;
        // Pictures shrink as a whole; words keep their size and simply show fewer lines.
        FileViewerActivity.QuickKind kind = entry == null ? null : FileViewerActivity.quickKind(entry.name);
        if (kind != FileViewerActivity.QuickKind.IMAGE && kind != FileViewerActivity.QuickKind.VIDEO) part = 1;
        if (card != null) {
            card.setPivotX((stage.getWidth() > 0 ? stage.getWidth() : getResources().getDisplayMetrics().widthPixels) / 2f);
            card.setPivotY(0);
            card.setScaleX(Math.max(.01f, part)); card.setScaleY(Math.max(.01f, part));
            card.setAlpha(Math.min(1, shown / (float) dp(56)));
        }
        boolean small = shown < dp(56);
        if (small == (mini.getVisibility() == VISIBLE)) return;
        mini.setVisibility(small ? VISIBLE : GONE);
        if (small && entry != null) thumbnails.bind(mini, entry, dp(38), host.root());
    }

    private void settle(int end) {
        stopSettling();
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) { size(end); return; }
        settling = android.animation.ValueAnimator.ofInt(shown, end);
        settling.setDuration(220);
        settling.setInterpolator(new DecelerateInterpolator(1.8f));
        settling.addUpdateListener(value -> size((int) value.getAnimatedValue()));
        settling.start();
    }
    private void stopSettling() { if (settling != null) { settling.cancel(); settling = null; } }

    private TextView line(int size, int color, TextUtils.TruncateAt cut) {
        TextView view = new TextView(activity);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setSingleLine();
        view.setEllipsize(cut);
        view.setIncludeFontPadding(false);
        view.setPaddingRelative(dp(4), dp(1), dp(4), dp(1));
        return view;
    }

    private ImageButton icon(int resource, int label, Runnable action) {
        ImageButton button = new ImageButton(activity);
        button.setImageResource(resource);
        IconShape.tonal(button, theme, resource);
        button.setPadding(dp(14), dp(14), dp(14), dp(14));
        button.setContentDescription(activity.getString(label));
        button.setTooltipText(activity.getString(label));
        button.setOnClickListener(view -> action.run());
        button.setLayoutParams(new LayoutParams(dp(48), dp(48)));
        return button;
    }

    boolean isOpen() { return entry != null; }
    FileEntry current() { return entry; }
    private FileEntry found;
    private int foundAt = -1;
    private long looked;
    /** Where the shown file is in the list, or -1. Looked up again only when the list no longer has it there. */
    int position() {
        if (entry == null) return -1;
        boolean same = found == entry;
        if (same && foundAt >= 0 && host.holds(foundAt, entry)) return foundAt;
        long now = android.os.SystemClock.uptimeMillis();
        if (same && foundAt < 0 && now - looked < 400) return -1;
        found = entry; looked = now; foundAt = -1;
        android.widget.AbsListView list = host.list();
        for (int i = 0, count = list == null ? 0 : list.getCount(); i < count; i++) if (host.holds(i, entry)) { foundAt = i; break; }
        return foundAt;
    }
    View cell(View row) { return host.cell(row, entry); }
    /** Lets the list show which of its files is up here. */
    void guide() { PreviewGuide guide = PreviewGuide.of(host.list()); if (guide != null) guide.follow(this, theme.accent); }

    void show(FileEntry next) { show(next, 0); }

    private void show(FileEntry next, int direction) {
        if (next == null || next.directory) return;
        if (entry != null && entry.pathEquals(next.path())) { refresh(); return; }
        boolean opening = entry == null;
        entry = next;
        QuickPreviewCard previous = card;
        FileEntry before = host.beside(next, -1), after = host.beside(next, 1);
        // Every file gets the same room, so the list under it never jumps.
        tall = height;
        stopSettling();
        mini.setVisibility(GONE);
        if (opening) {
            // The keyboard would leave no room for the list below.
            android.view.inputmethod.InputMethodManager keys = activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if (keys != null) keys.hideSoftInputFromWindow(getWindowToken(), 0);
            float part = activity.getSharedPreferences("ui", 0).getFloat(PART, 1);
            pinned = part < 1;
            size(Math.round(tall * Math.max(0, Math.min(1, part))));
        }
        card = QuickPreviewCard.docked(activity, theme, next, host.root(), worker, thumbnails,
                getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels, tall,
                before == null ? null : () -> step(before, -1), after == null ? null : () -> step(after, 1));
        stage.addView(card, new FrameLayout.LayoutParams(-1, tall));
        fit();
        if (previous != null) { previous.close(); stage.removeView(previous); }
        name.setText(next.name);
        tell();
        if (opening) {
            keepRows(() -> setVisibility(VISIBLE), next);
            setAlpha(0);
            setTranslationY(-dp(24));
            animate().alpha(1).translationY(0).setDuration(180).setInterpolator(new DecelerateInterpolator()).start();
        } else if (direction != 0 && shown >= dp(56)) {
            card.setTranslationX(direction * dp(56));
            card.setAlpha(.2f);
            card.animate().translationX(0).alpha(1).setDuration(170).setInterpolator(new DecelerateInterpolator()).start();
        }
        card.start();
        refresh();
        guide();
    }

    private static String number(int value) { return java.text.NumberFormat.getInstance().format(value); }

    private void step(FileEntry next, int direction) {
        TouchFeedback.play(this, TouchFeedback.Cue.TAP);
        show(next, direction);
        host.shown(next);
    }

    private void tell() {
        String facts = activity.getString(R.string.ui_pair_inline, StorageMapView.typeLabel(activity, entry), entry.size < 0 ? "–"
                : MainActivity.size(entry.size));
        int[] place = host.place(entry);
        detail.setText(place == null ? facts : activity.getString(R.string.ui_pair_inline,
                activity.getString(R.string.live_preview_place, number(place[0]), number(place[1])), facts));
    }

    /** Selection can change from the list as well as here. */
    void refresh() {
        if (entry == null) return;
        tell();
        boolean can = host.selectable(entry);
        check.setVisibility(can ? VISIBLE : INVISIBLE);
        check.setChecked(can && host.selected(entry));
        check.setContentDescription(activity.getString(check.isChecked()
                ? R.string.cleaner_review_deselect_item : R.string.cleaner_review_select_item, entry.name));
    }

    /** Follows a list change: moves on when the shown file is gone. */
    void removed(java.util.Set<String> paths, FileEntry replacement) {
        if (entry == null || !paths.contains(entry.path())) return;
        if (replacement == null) hide(); else show(replacement, 1);
    }

    void hide() {
        if (entry == null) return;
        entry = null;
        guide();
        stopSettling();
        release();
        animate().cancel();
        keepRows(() -> setVisibility(GONE), null);
    }

    void release() {
        QuickPreviewCard old = card;
        card = null;
        if (old != null) { old.close(); stage.removeView(old); }
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
