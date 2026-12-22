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
        check = new CheckBox(activity);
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
        bar.addView(words, new LayoutParams(0, -2, 1));
        bar.addView(icon(R.drawable.ic_open_full, R.string.live_preview_open, () -> { if (entry != null) host.open(entry); }));
        bar.addView(icon(R.drawable.ic_close, R.string.live_preview_close, this::hide));
        addView(bar, new LayoutParams(-1, dp(52)));
    }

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
        button.setImageTintList(android.content.res.ColorStateList.valueOf(theme.glyphInk()));
        button.setBackground(DesignSystem.iconSurface(activity, theme, false));
        button.setPadding(dp(13), dp(13), dp(13), dp(13));
        button.setContentDescription(activity.getString(label));
        button.setTooltipText(activity.getString(label));
        button.setOnClickListener(view -> action.run());
        button.setLayoutParams(new LayoutParams(dp(48), dp(48)));
        return button;
    }

    boolean isOpen() { return entry != null; }
    FileEntry current() { return entry; }

    void show(FileEntry next) { show(next, 0); }

    private void show(FileEntry next, int direction) {
        if (next == null || next.directory) return;
        if (entry != null && entry.pathEquals(next.path())) { refresh(); return; }
        boolean opening = entry == null;
        entry = next;
        QuickPreviewCard previous = card;
        FileEntry before = host.beside(next, -1), after = host.beside(next, 1);
        // Sound has nothing to look at, so the list keeps that room.
        int tall = FileViewerActivity.quickKind(next.name) == FileViewerActivity.QuickKind.AUDIO ? Math.min(height, dp(128)) : height;
        if (stage.getLayoutParams().height != tall) {
            stage.getLayoutParams().height = tall;
            stage.requestLayout();
        }
        card = QuickPreviewCard.docked(activity, theme, next, host.root(), worker, thumbnails,
                getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels, tall,
                before == null ? null : () -> step(before, -1), after == null ? null : () -> step(after, 1));
        stage.addView(card, new FrameLayout.LayoutParams(-1, -1));
        if (previous != null) { previous.close(); stage.removeView(previous); }
        name.setText(next.name);
        detail.setText(activity.getString(R.string.ui_pair_inline, StorageMapView.typeLabel(activity, next), next.size < 0 ? "–"
                : MainActivity.size(next.size)));
        if (opening) {
            setVisibility(VISIBLE);
            setAlpha(0);
            setTranslationY(-dp(24));
            animate().alpha(1).translationY(0).setDuration(180).setInterpolator(new DecelerateInterpolator()).start();
        } else if (direction != 0) {
            card.setTranslationX(direction * dp(56));
            card.setAlpha(.2f);
            card.animate().translationX(0).alpha(1).setDuration(170).setInterpolator(new DecelerateInterpolator()).start();
        }
        card.start();
        refresh();
    }

    private void step(FileEntry next, int direction) {
        TouchFeedback.play(this, TouchFeedback.Cue.TAP);
        show(next, direction);
        host.shown(next);
    }

    /** Selection can change from the list as well as here. */
    void refresh() {
        if (entry == null) return;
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
        release();
        animate().cancel();
        setVisibility(GONE);
    }

    void release() {
        QuickPreviewCard old = card;
        card = null;
        if (old != null) { old.close(); stage.removeView(old); }
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
