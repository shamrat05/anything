package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * Playing inside a preview. Tap to pause, tap twice at a side to jump ten seconds, twice in the middle to fill or
 * fit, hold for double speed. The bar below seeks.
 */
@SuppressLint("ViewConstructor")
final class PreviewControls extends FrameLayout {
    private static final int JUMP = 10_000;
    private final FilePreviewPlayer player;
    private final MediaStyle style;
    private final ImageButton toggle;
    private final SeekBar seek;
    private final TextView time, bubble;
    private final WaveBar wave;
    private final Runnable tick = this::update, quiet = this::hideBubble;
    private final GestureDetector touches;
    private final BooleanSupplier fill;
    private boolean playing, seeking, fast, closed;

    /** @param fill switches between fitting and filling and says which it is now; null for sound */
    PreviewControls(Context context, UiTheme theme, FilePreviewPlayer player, boolean video, Runnable toggled, BooleanSupplier fill) {
        super(context);
        this.player = player;
        this.fill = fill;
        style = new MediaStyle(theme, video);
        float density = getResources().getDisplayMetrics().density;
        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPaddingRelative(dp(2), 0, dp(fill == null ? 14 : 2), 0);
        bar.setBackground(MediaStyle.shape(style.panel, 22 * density));
        toggle = key(R.drawable.ic_pause, R.string.quick_preview_card_pause_quick_preview, toggled);
        bar.addView(toggle, new LinearLayout.LayoutParams(dp(44), dp(44)));
        seek = new Controls.Slider(context);
        wave = style.scrubber(seek, density);
        seek.setMax(Math.max(1, player.getDuration()));
        seek.setContentDescription(context.getString(R.string.preview_seek));
        seek.setKeyProgressIncrement(JUMP);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { seeking = true; getParent().requestDisallowInterceptTouchEvent(true); }
            @Override public void onStopTrackingTouch(SeekBar bar) { seeking = false; go(bar.getProgress()); }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean mine) { if (mine) { say(0, clock(value)); if (!seeking) go(value); } }
        });
        bar.addView(seek, new LinearLayout.LayoutParams(0, dp(44), 1));
        time = new TextView(context);
        time.setTextSize(11); time.setTextColor(style.muted); time.setFontFeatureSettings("tnum");
        time.setPaddingRelative(dp(8), 0, dp(4), 0);
        bar.addView(time);
        if (fill != null) {
            ImageButton[] fit = new ImageButton[1];
            fit[0] = key(R.drawable.ic_media_fill, R.string.preview_fill, () -> fit(fit[0]));
            fitKey = fit[0];
            bar.addView(fit[0], new LinearLayout.LayoutParams(dp(44), dp(44)));
        }
        LayoutParams low = new LayoutParams(-1, dp(44), video ? Gravity.BOTTOM : Gravity.CENTER);
        low.setMargins(dp(8), dp(6), dp(8), dp(8));
        addView(bar, low);

        bubble = new TextView(context);
        bubble.setTextSize(15); bubble.setTextColor(style.ink); bubble.setGravity(Gravity.CENTER);
        bubble.setTypeface(getResources().getFont(R.font.inter_semibold));
        bubble.setBackground(MediaStyle.shape(style.panel, 20 * density));
        bubble.setPadding(dp(16), dp(8), dp(16), dp(8));
        bubble.setVisibility(GONE);
        LayoutParams high = new LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        high.topMargin = dp(12);
        addView(bubble, high);

        touches = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) { TouchFeedback.play(PreviewControls.this, TouchFeedback.Cue.TAP); toggled.run(); return true; }
            @Override public boolean onDoubleTap(MotionEvent event) {
                float at = event.getX() / Math.max(1, getWidth());
                if (at > .35f && at < .65f && fill != null) fit(fitKey);
                else jump(at < .5f ? -JUMP : JUMP);
                return true;
            }
            @Override public void onLongPress(MotionEvent event) {
                if (!playing) return;
                fast = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                speed(2);
                TouchFeedback.play(PreviewControls.this, TouchFeedback.Cue.TAP);
                removeCallbacks(quiet);
                show(R.drawable.ic_media_speed, "");
            }
        });
        setContentDescription(context.getString(R.string.preview_gestures));
        update();
    }
    private ImageButton fitKey;

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        touches.onTouchEvent(event);
        int action = event.getActionMasked();
        if (fast && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) { fast = false; speed(1); hideBubble(); }
        return true;
    }
    void playing(boolean now) {
        playing = now;
        wave.moving(now);
        toggle.setImageResource(now ? R.drawable.ic_pause : R.drawable.ic_play);
        String name = getContext().getString(now ? R.string.quick_preview_card_pause_quick_preview : R.string.quick_preview_card_play_quick_preview);
        toggle.setContentDescription(name); toggle.setTooltipText(name);
        update();
    }
    private void update() {
        removeCallbacks(tick);
        if (closed) return;
        try {
            int all = player.getDuration(), at = player.getCurrentPosition();
            if (all > 0 && seek.getMax() != all) seek.setMax(all);
            if (!seeking) seek.setProgress(at);
            time.setText(clock(seeking ? seek.getProgress() : at) + " / " + clock(all));
        } catch (RuntimeException released) { return; }
        if (playing) postDelayed(tick, 250);
    }
    private void jump(int by) {
        try { go(Math.max(0, Math.min(player.getDuration(), player.getCurrentPosition() + by))); } catch (RuntimeException released) { return; }
        say(by < 0 ? R.drawable.ic_viewer_replay10 : R.drawable.ic_viewer_forward10, "");
        TouchFeedback.play(this, TouchFeedback.Cue.TAP);
    }
    private void go(int to) {
        try { player.seekTo(to); } catch (RuntimeException released) { return; }
        seek.setProgress(to);
        update();
    }
    private void speed(float value) { try { player.setSpeed(value); } catch (RuntimeException unsupported) { /* It keeps its own pace. */ } }
    private void fit(ImageButton key) {
        boolean filled = fill.getAsBoolean();
        key.setImageResource(filled ? R.drawable.ic_viewer_fit : R.drawable.ic_media_fill);
        String name = getContext().getString(filled ? R.string.preview_fit : R.string.preview_fill);
        key.setContentDescription(name); key.setTooltipText(name);
        say(filled ? R.drawable.ic_media_fill : R.drawable.ic_viewer_fit, "");
    }
    private void say(int icon, String text) {
        show(icon, text);
        postDelayed(quiet, 650);
    }
    /** What just happened, as a picture; only a time is written. */
    private void show(int icon, String text) {
        removeCallbacks(quiet);
        bubble.animate().cancel();
        android.graphics.drawable.Drawable mark = icon == 0 ? null : getContext().getDrawable(icon).mutate();
        if (mark != null) { mark.setTint(style.ink); mark.setBounds(0, 0, dp(26), dp(26)); }
        bubble.setCompoundDrawablesRelative(mark, null, null, null);
        bubble.setPadding(dp(icon == 0 ? 16 : 12), dp(icon == 0 ? 8 : 11), dp(icon == 0 ? 16 : 12), dp(icon == 0 ? 8 : 11));
        bubble.setBackground(MediaStyle.shape(style.panel, dp(24)));
        bubble.setText(text); bubble.setAlpha(1); bubble.setVisibility(VISIBLE);
    }
    private void hideBubble() { bubble.animate().alpha(0).setDuration(140).withEndAction(() -> bubble.setVisibility(GONE)).start(); }
    void close() { closed = true; removeCallbacks(tick); removeCallbacks(quiet); }

    private ImageButton key(int icon, int name, Runnable action) {
        ImageButton key = new ImageButton(getContext());
        key.setImageResource(icon);
        key.setImageTintList(ColorStateList.valueOf(style.ink));
        key.setBackground(new RippleDrawable(ColorStateList.valueOf(style.ink & 0x00FFFFFF | 0x33000000), null, MediaStyle.shape(-1, dp(22))));
        key.setPadding(dp(11), dp(11), dp(11), dp(11));
        key.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        key.setContentDescription(getContext().getString(name)); key.setTooltipText(getContext().getString(name));
        key.setOnClickListener((View view) -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); action.run(); });
        return key;
    }
    static String clock(int millis) {
        int all = Math.max(0, millis) / 1000;
        return all >= 3600 ? String.format(Locale.getDefault(), "%d:%02d:%02d", all / 3600, all / 60 % 60, all % 60) : String.format(Locale.getDefault(), "%d:%02d", all / 60, all % 60);
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
