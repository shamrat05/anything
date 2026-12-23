package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

/**
 * The app's own switch, tick, choice, slider, picker, field, button and spinner. Every screen uses these;
 * the platform's versions are not created anywhere else, so no screen can fall back to another look.
 */
final class Controls {
    private static final int GROUP = 0x7E000001;
    private Controls() {}

    private static int dp(View view, float value) { return Math.round(value * view.getResources().getDisplayMetrics().density); }
    private static int mix(int from, int to, float part) { return androidx.core.graphics.ColorUtils.blendARGB(from, to, part); }
    private static int pressed(int ink) { return ink & 0x00FFFFFF | 0x24000000; }

    /** Something that is off or on and moves between the two. */
    private abstract static class Mark extends Drawable {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final float density;
        int on, onInk, rest;
        float part;
        private boolean checked;
        private ValueAnimator change;
        private int alpha = 255;
        Mark(Context context, UiTheme theme) {
            density = context.getResources().getDisplayMetrics().density;
            on = theme.keyActionFill(); onInk = theme.keyActionInk(); rest = theme.muted;
        }
        void color(int fill) { on = fill; onInk = Color.luminance(fill) > .3f ? 0xFF14171C : 0xFFFFFFFF; invalidateSelf(); }
        int fade(int color) { return color & 0x00FFFFFF | Math.round(Color.alpha(color) * alpha / 255f) << 24; }
        @Override public boolean isStateful() { return true; }
        @Override protected boolean onStateChange(int[] state) {
            boolean next = false, enabled = false;
            for (int one : state) { next |= one == android.R.attr.state_checked; enabled |= one == android.R.attr.state_enabled; }
            int shade = enabled ? 255 : 110;
            boolean dimmed = shade != alpha;
            alpha = shade;
            if (next == checked) { if (dimmed) invalidateSelf(); return dimmed; }
            checked = next;
            if (change != null) change.cancel();
            if (!isVisible() || getCallback() == null || getBounds().isEmpty() || !ValueAnimator.areAnimatorsEnabled()) { part = next ? 1 : 0; invalidateSelf(); return true; }
            change = ValueAnimator.ofFloat(part, next ? 1 : 0);
            change.setDuration(200);
            change.addUpdateListener(step -> { part = (float) step.getAnimatedValue(); invalidateSelf(); });
            change.start();
            return true;
        }
        @Override public void jumpToCurrentState() { if (change != null) change.cancel(); part = checked ? 1 : 0; invalidateSelf(); }
        @Override public void setAlpha(int value) {}
        @Override public void setColorFilter(ColorFilter filter) {}
        @Override public void setTintList(ColorStateList tint) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        void tick(Canvas canvas, float x, float y, float size, int color, float shown) {
            if (shown <= 0) return;
            paint.setStyle(Paint.Style.STROKE); paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(size * .24f); paint.setColor(fade(color));
            float ax = x - size * .46f, ay = y + size * .02f, bx = x - size * .12f, by = y + size * .36f, cx = x + size * .5f, cy = y - size * .32f;
            float first = Math.min(1, shown / .4f), second = Math.max(0, (shown - .4f) / .6f);
            canvas.drawLine(ax, ay, ax + (bx - ax) * first, ay + (by - ay) * first, paint);
            if (second > 0) canvas.drawLine(bx, by, bx + (cx - bx) * second, by + (cy - by) * second, paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }

    private static final class Track extends Mark {
        private final int fill;
        Track(Context context, UiTheme theme) { super(context, theme); fill = theme.expressive ? theme.container : theme.skeleton; }
        @Override public int getIntrinsicWidth() { return Math.round(54 * density); }
        @Override public int getIntrinsicHeight() { return Math.round(32 * density); }
        @Override public void draw(Canvas canvas) {
            Rect box = getBounds();
            float high = Math.min(box.height(), 32 * density), top = box.exactCenterY() - high / 2;
            paint.setColor(fade(mix(fill, on, part)));
            canvas.drawRoundRect(box.left, top, box.right, top + high, high / 2, high / 2, paint);
        }
    }
    private static final class Knob extends Mark {
        private final int off;
        Knob(Context context, UiTheme theme) { super(context, theme); off = theme.muted; }
        @Override public int getIntrinsicWidth() { return Math.round(27 * density); }
        @Override public int getIntrinsicHeight() { return Math.round(32 * density); }
        @Override public void draw(Canvas canvas) {
            Rect box = getBounds();
            float x = box.exactCenterX() + (1 - 2 * part) * density, y = box.exactCenterY(), radius = (8 + 3.5f * part) * density;
            paint.setColor(fade(mix(off, onInk, part)));
            canvas.drawCircle(x, y, radius, paint);
            tick(canvas, x, y, 11 * density, on, part);
        }
    }

    static final class Toggle extends Switch {
        private Track track;
        private Knob knob;
        Toggle(Context context) {
            super(context);
            UiTheme theme = UiTheme.resolve(context);
            track = new Track(context, theme); knob = new Knob(context, theme);
            setShowText(false); setThumbTextPadding(0); setSplitTrack(false);
            setSwitchMinWidth(dp(this, 54)); setSwitchPadding(dp(this, 14));
            setTrackDrawable(track); setThumbDrawable(knob);
            setBackground(null); words(this, theme);
        }
        /** One look for every switch: no screen brings its own artwork. */
        @Override public void setTrackDrawable(Drawable look) { if (track == null || look == track) super.setTrackDrawable(look); }
        @Override public void setThumbDrawable(Drawable look) { if (knob == null || look == knob) super.setThumbDrawable(look); }
        @Override public void setSwitchMinWidth(int width) { super.setSwitchMinWidth(dp(this, 54)); }
        /** The colour of what the switch is about. */
        @Override public void setTrackTintList(ColorStateList tint) {
            if (track == null || tint == null) return;
            int fill = tint.getColorForState(new int[]{android.R.attr.state_checked}, tint.getDefaultColor());
            track.color(fill); knob.color(fill);
        }
        @Override public void setThumbTintList(ColorStateList tint) {}
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); asRow(this); }
    }

    private static final class Box extends Mark {
        private final boolean round;
        private final Path path = new Path();
        private int wide;
        Box(Context context, UiTheme theme, boolean round) { super(context, theme); this.round = round; }
        void wide(int width) { if (wide != width) { wide = width; invalidateSelf(); } }
        @Override public int getIntrinsicWidth() { return wide > 0 ? wide : Math.round(38 * density); }
        @Override public int getIntrinsicHeight() { return Math.round(38 * density); }
        @Override public void draw(Canvas canvas) {
            float x = getBounds().exactCenterX(), y = getBounds().exactCenterY(), radius = 11.5f * density;
            if (part < 1) {
                paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(2 * density);
                paint.setColor(fade(mix(rest, on, part)));
                if (round) canvas.drawCircle(x, y, radius - density, paint);
                else canvas.drawPath(IconShape.path(path, 1, 2, part, x, y, radius, 0), paint);
                paint.setStyle(Paint.Style.FILL);
            }
            if (part <= 0) return;
            paint.setColor(fade(on));
            if (round) canvas.drawCircle(x, y, radius * (.5f + .5f * part), paint);
            else canvas.drawPath(IconShape.path(path, 1, 2, part, x, y, (radius + density) * (.5f + .5f * part), 40 * part), paint);
            tick(canvas, x, y, 11 * density, onInk, part);
        }
    }
    static Drawable choiceMark(Context context, UiTheme theme) { return new Box(context, theme, true); }
    static Drawable tickMark(Context context, UiTheme theme) { return new Box(context, theme, false); }

    private static void tint(Box box, ColorStateList tint) {
        if (box == null || tint == null) return;
        int fill = tint.getColorForState(new int[]{android.R.attr.state_checked, android.R.attr.state_enabled}, tint.getDefaultColor());
        box.color(fill);
        if (tint.getDefaultColor() != fill) box.rest = tint.getDefaultColor();
    }

    static final class Tick extends CheckBox {
        private Box box;
        Tick(Context context) {
            super(context);
            UiTheme theme = UiTheme.resolve(context);
            box = new Box(context, theme, false);
            setButtonDrawable(box); setBackground(null); words(this, theme);
        }
        @Override public void setButtonTintList(ColorStateList tint) { tint(box, tint); }
        @Override public void setButtonDrawable(Drawable look) { if (box == null || look == box) super.setButtonDrawable(look); }
        @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) { super.onSizeChanged(w, h, oldW, oldH); if (TextUtils.isEmpty(getText())) box.wide(w); }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); asRow(this); }
    }
    static final class Choice extends RadioButton {
        private Box box;
        Choice(Context context) {
            super(context);
            UiTheme theme = UiTheme.resolve(context);
            box = new Box(context, theme, true);
            setButtonDrawable(box); setBackground(null); words(this, theme);
        }
        @Override public void setButtonTintList(ColorStateList tint) { tint(box, tint); }
        @Override public void setButtonDrawable(Drawable look) { if (box == null || look == box) super.setButtonDrawable(look); }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); asRow(this); }
    }

    private static void words(CompoundButton view, UiTheme theme) {
        view.setTextColor(theme.ink); view.setTextSize(15);
        view.setTypeface(view.getResources().getFont(R.font.inter));
    }
    /** A control with its own words is a whole row, joined to the rows around it. */
    private static void asRow(CompoundButton view) {
        if (TextUtils.isEmpty(view.getText()) || !(view.getParent() instanceof LinearLayout)) return;
        LinearLayout parent = (LinearLayout) view.getParent();
        if (parent.getOrientation() != LinearLayout.VERTICAL) return;
        if (view.getBackground() == null) {
            ViewGroup.MarginLayoutParams place = (ViewGroup.MarginLayoutParams) view.getLayoutParams();
            place.width = -1; place.bottomMargin = Math.max(place.bottomMargin, dp(view, 2));
            view.setMinHeight(dp(view, 56)); view.setMinimumHeight(dp(view, 56));
            view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            boolean lead = !(view instanceof Switch);
            // The mark and the words stand where the icon and the words of the rows above and below stand.
            if (view instanceof Tick) ((Tick) view).box.wide(dp(view, 60));
            else if (view instanceof Choice) ((Choice) view).box.wide(dp(view, 60));
            view.setPaddingRelative(lead && view.getLayoutDirection() == View.LAYOUT_DIRECTION_LTR || view.getCompoundDrawablesRelative()[0] != null ? dp(view, 12) : dp(view, 16), dp(view, 8), dp(view, 14), dp(view, 8));
            GroupedSurface.bind(view, UiTheme.resolve(view.getContext()), GroupedSurface.SINGLE, false);
        }
        parent.removeCallbacks((Runnable) parent.getTag(GROUP));
        Runnable join = () -> join(parent);
        parent.setTag(GROUP, join);
        parent.post(join);
    }
    /** Rows next to each other share one card: round at both ends, quiet corners between. */
    static void join(LinearLayout parent) {
        int count = parent.getChildCount();
        for (int i = 0; i < count; i++) {
            View row = parent.getChildAt(i);
            if (!joined(row)) continue;
            View before = beside(parent, i, -1), after = beside(parent, i, 1);
            GroupedSurface.edges(row, (joined(before) ? 0 : GroupedSurface.START) | (joined(after) ? 0 : GroupedSurface.END));
        }
    }
    private static View beside(LinearLayout parent, int from, int step) {
        for (int i = from + step; i >= 0 && i < parent.getChildCount(); i += step) if (parent.getChildAt(i).getVisibility() != View.GONE) return parent.getChildAt(i);
        return null;
    }
    private static boolean joined(View view) { return view != null && view.getVisibility() != View.GONE && GroupedSurface.isRow(view); }

    /** A thick rounded track with an upright handle. */
    static final class Slider extends SeekBar {
        Slider(Context context) {
            super(context);
            new MediaStyle(UiTheme.resolve(context), false).slider(this, getResources().getDisplayMetrics().density);
        }
    }

    static final class Picker extends Spinner {
        Picker(Context context) {
            super(context);
            UiTheme theme = UiTheme.resolve(context);
            GradientDrawable pill = AppSheet.shape(theme.expressive ? theme.container : theme.card, dp(this, 22));
            Drawable arrow = context.getDrawable(R.drawable.ic_chevron_right).mutate();
            arrow.setTint(theme.muted);
            android.graphics.drawable.RotateDrawable down = new android.graphics.drawable.RotateDrawable();
            down.setDrawable(arrow); down.setFromDegrees(90); down.setToDegrees(90); down.setLevel(1);
            LayerDrawable face = new LayerDrawable(new Drawable[]{pill, down});
            face.setLayerSize(1, dp(this, 20), dp(this, 20));
            face.setLayerGravity(1, Gravity.END | Gravity.CENTER_VERTICAL);
            face.setLayerInsetEnd(1, dp(this, 14));
            setBackground(new RippleDrawable(ColorStateList.valueOf(pressed(theme.ink)), face, AppSheet.shape(-1, dp(this, 22))));
            setPaddingRelative(dp(this, 8), 0, dp(this, 38), 0);
            setPopupBackgroundDrawable(AppSheet.shape(theme.sheet, dp(this, 22)));
        }
    }

    /** One shape that turns into the next while something is being prepared. */
    static final class Busy extends ProgressBar {
        Busy(Context context) { this(context, null, android.R.attr.progressBarStyle); }
        Busy(Context context, AttributeSet none, int style) {
            super(context, none, style);
            setIndeterminateDrawable(new Turning(getResources().getDisplayMetrics().density * (style == android.R.attr.progressBarStyleSmall ? 22 : 44), UiTheme.resolve(context).accent));
        }
    }
    private static final class Turning extends Drawable implements Animatable {
        private static final int[] ORDER = {2, 5, 4, 3, 1};
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float size;
        private boolean running;
        private long started;
        Turning(float size, int color) { this.size = size; paint.setColor(color); }
        @Override public int getIntrinsicWidth() { return Math.round(size); }
        @Override public int getIntrinsicHeight() { return Math.round(size); }
        @Override public void draw(Canvas canvas) {
            float at = ValueAnimator.areAnimatorsEnabled() ? (SystemClock.uptimeMillis() - started) / 650f : 0;
            int step = (int) at;
            float part = at - step, eased = part * part * (3 - 2 * part);
            canvas.drawPath(IconShape.path(path, ORDER[step % ORDER.length], ORDER[(step + 1) % ORDER.length], eased, getBounds().exactCenterX(), getBounds().exactCenterY(),
                    Math.min(getBounds().width(), getBounds().height()) * .46f, (step + eased) * 90 % 360), paint);
            if (running && ValueAnimator.areAnimatorsEnabled()) invalidateSelf();
        }
        @Override public boolean isStateful() { return true; }
        @Override public void setTintList(ColorStateList tint) { if (tint != null) { paint.setColor(tint.getDefaultColor()); invalidateSelf(); } }
        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter filter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        @Override public void start() { if (running) return; running = true; started = SystemClock.uptimeMillis(); invalidateSelf(); }
        @Override public void stop() { running = false; }
        @Override public boolean isRunning() { return running; }
    }

    /** The words of a Picker, on the pill and in its open list. */
    static android.widget.ArrayAdapter<String> options(Context context, String... values) {
        return new android.widget.ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, values) {
            private final UiTheme theme = UiTheme.resolve(context);
            @Override public View getView(int at, View old, ViewGroup parent) { return word(at, old, parent, false); }
            @Override public View getDropDownView(int at, View old, ViewGroup parent) { return word(at, old, parent, true); }
            private View word(int at, View old, ViewGroup parent, boolean open) {
                TextView word = old instanceof TextView ? (TextView) old : new TextView(context);
                boolean chosen = open && parent instanceof android.widget.AbsListView && at == ((android.widget.AbsListView) parent).getCheckedItemPosition();
                word.setTypeface(context.getResources().getFont(chosen ? R.font.inter_semibold : R.font.inter));
                word.setTextSize(15); word.setTextColor(chosen ? theme.accent : theme.ink);
                word.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                word.setSingleLine(!open); word.setEllipsize(TextUtils.TruncateAt.END);
                word.setMinHeight(dp(word, 48));
                word.setPaddingRelative(dp(word, open ? 20 : 10), 0, dp(word, open ? 20 : 4), 0);
                word.setText(getItem(at));
                return word;
            }
        };
    }

    /** An action as its picture in its shape. Words without a clear picture stay a pill as wide as they are. */
    static class Key extends Button {
        private final UiTheme theme;
        private final boolean ready;
        private IconShape face;
        private Drawable plain;
        private int shown;
        private String amount = "";
        private boolean strong, worded, clash;

        /** The main action of its place, filled from the start. */
        Key strong() { strong = true; shown = 0; dress(); return this; }
        /** Keeps the words: names of places, and anything that cannot be undone. */
        Key worded() { worded = true; dress(); return this; }

        private int wanted() {
            if (worded || GroupedSurface.isRow(this) || (getGravity() & Gravity.HORIZONTAL_GRAVITY_MASK) != Gravity.CENTER_HORIZONTAL) return 0;
            for (Drawable mark : getCompoundDrawablesRelative()) if (mark != null) return 0;
            for (Drawable mark : getCompoundDrawables()) if (mark != null) return 0;
            return ActionIcon.of(getText());
        }
        private void dress() {
            if (!ready || !isAttachedToWindow()) return;
            int icon = clash ? 0 : wanted();
            amount = icon == 0 ? "" : ActionIcon.amount(getText());
            if (icon != 0) setTooltipText(getText());
            if (icon == shown && (face != null) == (icon != 0)) { requestLayout(); invalidate(); return; }
            shown = icon;
            if (icon == 0) {
                if (face == null) return;
                face.setCallback(null); face = null;
                setTooltipText(null);
                super.setBackgroundDrawable(plain);
            } else {
                if (face == null) plain = getBackground(); else face.setCallback(null);
                face = null;
                super.setBackgroundDrawable(null);
                face = IconShape.act(getContext(), theme, icon, strong);
                face.setCallback(this);
                face.setState(getDrawableState());
            }
            requestLayout(); invalidate();
        }
        /** Two buttons side by side with the same picture would not say which is which. */
        private void compare() {
            if (!(getParent() instanceof ViewGroup)) return;
            ViewGroup parent = (ViewGroup) getParent();
            for (int i = 0; i < parent.getChildCount(); i++) {
                if (!(parent.getChildAt(i) instanceof Key)) continue;
                Key one = (Key) parent.getChildAt(i);
                int icon = one.wanted();
                boolean same = false;
                for (int j = 0; icon != 0 && j < parent.getChildCount(); j++)
                    same |= j != i && parent.getChildAt(j) instanceof Key && parent.getChildAt(j).getVisibility() == VISIBLE && ((Key) parent.getChildAt(j)).wanted() == icon;
                if (same != one.clash) { one.clash = same; one.dress(); }
            }
        }
        int wide() {
            if (face == null) return Math.max(dp(this, 96), Math.round(getPaint().measureText(getText().toString())) + dp(this, 40));
            return dp(this, 56) + (amount.isEmpty() ? 0 : dp(this, 10) + Math.round(getPaint().measureText(amount)));
        }
        boolean pictured() { return face != null; }

        @Override protected void onTextChanged(CharSequence text, int start, int before, int after) {
            super.onTextChanged(text, start, before, after);
            if (!ready) return;
            dress();
            if (isAttachedToWindow()) post(this::compare);
        }
        @Override public void setBackgroundDrawable(Drawable background) {
            if (ready && face != null) { plain = background; return; }
            super.setBackgroundDrawable(background);
        }
        @Override protected boolean verifyDrawable(Drawable who) { return who == face && who != null || super.verifyDrawable(who); }
        @Override protected void drawableStateChanged() {
            super.drawableStateChanged();
            if (ready && face != null) { face.setState(getDrawableState()); invalidate(); }
        }
        @Override protected void onMeasure(int width, int height) {
            if (face == null) { super.onMeasure(width, height); return; }
            setMeasuredDimension(resolveSize(wide(), width), resolveSize(dp(this, 52), height));
        }
        @Override protected void onDraw(Canvas canvas) {
            if (face == null) { super.onDraw(canvas); return; }
            int size = Math.min(dp(this, 46), Math.min(getWidth(), getHeight()));
            float words = amount.isEmpty() ? 0 : getPaint().measureText(amount) + dp(this, 8);
            boolean mirrored = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            int left = Math.round((getWidth() - size - words) / 2f + (mirrored ? words : 0)), top = (getHeight() - size) / 2;
            face.setBounds(left, top, left + size, top + size);
            face.setAlpha(isEnabled() ? 255 : 90);
            face.draw(canvas);
            if (amount.isEmpty()) return;
            Paint ink = getPaint();
            ink.setColor(isEnabled() ? theme.ink : theme.muted);
            canvas.drawText(amount, mirrored ? left - words : left + size + dp(this, 8), getHeight() / 2f - (ink.ascent() + ink.descent()) / 2, ink);
        }

        Key(Context context) {
            super(context);
            theme = UiTheme.resolve(context);
            setAllCaps(false); setTextSize(14); setStateListAnimator(null);
            setTypeface(getResources().getFont(R.font.inter_medium));
            setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}}, new int[]{theme.muted, theme.ink}));
            setMinWidth(0); setMinimumWidth(0); setMinHeight(dp(this, 48)); setMinimumHeight(dp(this, 48));
            int radius = dp(this, 24);
            setBackground(new RippleDrawable(ColorStateList.valueOf(pressed(theme.ink)), AppSheet.shape(theme.expressive ? theme.container : theme.skeleton, radius), AppSheet.shape(-1, radius)));
            setPaddingRelative(dp(this, 18), dp(this, 8), dp(this, 18), dp(this, 8));
            ready = true;
        }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); dress(); fit(this); post(this::compare); }
    }
    /** Words only, for bars and rows that bring their own surface. */
    static final class Plain extends Button {
        Plain(Context context) { super(context, null, android.R.attr.borderlessButtonStyle); setAllCaps(false); }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); fit(this); }
    }
    static void fit(Button view) {
        if (!(view.getParent() instanceof LinearLayout) || !(view.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
        LinearLayout parent = (LinearLayout) view.getParent();
        LinearLayout.LayoutParams place = (LinearLayout.LayoutParams) view.getLayoutParams();
        Drawable[] marks = view.getCompoundDrawablesRelative();
        boolean row = GroupedSurface.isRow(view) || marks[0] != null || (view.getGravity() & Gravity.HORIZONTAL_GRAVITY_MASK) != Gravity.CENTER_HORIZONTAL;
        if (!row && parent.getOrientation() == LinearLayout.HORIZONTAL && place.width == 0 && place.weight > 0) { parent.post(() -> gather(parent)); return; }
        if (row || parent.getOrientation() != LinearLayout.VERTICAL || place.width != ViewGroup.LayoutParams.MATCH_PARENT) return;
        place.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        place.gravity = (parent.getGravity() & Gravity.HORIZONTAL_GRAVITY_MASK) == Gravity.CENTER_HORIZONTAL ? Gravity.CENTER_HORIZONTAL : Gravity.END;
        view.setMinWidth(dp(view, 112));
        if (view.getPaddingStart() < dp(view, 20)) view.setPaddingRelative(dp(view, 20), view.getPaddingTop(), dp(view, 20), view.getPaddingBottom());
        view.setLayoutParams(place);
    }

    /** Two or three buttons that shared a whole line stand together at its end, when their words leave room. */
    private static void gather(LinearLayout line) {
        int count = line.getChildCount(), needed = 0;
        if (count > 3 || line.getWidth() == 0 || "tiles".equals(line.getTag())) return;
        for (int i = 0; i < count; i++) {
            View child = line.getChildAt(i);
            if (!(child instanceof Key) || !(child.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
            LinearLayout.LayoutParams place = (LinearLayout.LayoutParams) child.getLayoutParams();
            if (place.width != 0 || place.weight <= 0) return;
            Key key = (Key) child;
            needed += key.wide() + place.getMarginStart() + place.getMarginEnd();
        }
        if (needed > line.getWidth() - line.getPaddingLeft() - line.getPaddingRight()) return;
        line.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        for (int i = 0; i < count; i++) {
            Key key = (Key) line.getChildAt(i);
            LinearLayout.LayoutParams place = (LinearLayout.LayoutParams) key.getLayoutParams();
            place.width = ViewGroup.LayoutParams.WRAP_CONTENT; place.weight = 0;
            key.setMinWidth(dp(key, 96)); key.setPaddingRelative(dp(key, 20), key.getPaddingTop(), dp(key, 20), key.getPaddingBottom());
            key.setLayoutParams(place);
        }
    }

    static final class Field extends EditText {
        private final UiTheme theme;
        private final GradientDrawable plate;
        private CharSequence wrong;
        private android.widget.TextView reason;
        Field(Context context) {
            super(context);
            theme = UiTheme.resolve(context);
            setTextColor(theme.ink); setHintTextColor(theme.muted); setTextSize(16);
            setTypeface(getResources().getFont(R.font.inter));
            plate = AppSheet.shape(theme.expressive ? theme.container : theme.skeleton, dp(this, 20));
            outline();
            setBackground(plate);
            setPaddingRelative(dp(this, 16), dp(this, 10), dp(this, 16), dp(this, 10));
            setMinimumHeight(dp(this, 50));
        }
        private void outline() { plate.setStroke(dp(this, 2), wrong != null ? ColorStateList.valueOf(IconShape.solid(theme, IconShape.RED)) : new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}}, new int[]{theme.accent, 0})); }
        /** What is wrong stands under the field in words, instead of a badge that has to be opened. It goes as soon as the text changes. */
        @Override public void setError(CharSequence error) { say(error); }
        @Override public void setError(CharSequence error, android.graphics.drawable.Drawable icon) { say(error); }
        @Override public CharSequence getError() { return wrong; }
        private void say(CharSequence error) {
            if (theme == null) return;
            wrong = error == null || error.length() == 0 ? null : error;
            outline();
            if (wrong == null) { if (reason != null) reason.setVisibility(GONE); return; }
            android.view.View near = this;
            while (near.getParent() instanceof ViewGroup && !(near.getParent() instanceof LinearLayout && ((LinearLayout) near.getParent()).getOrientation() == LinearLayout.VERTICAL)) near = (android.view.View) near.getParent();
            if (reason == null && near.getParent() instanceof LinearLayout) {
                LinearLayout column = (LinearLayout) near.getParent();
                reason = new android.widget.TextView(getContext());
                reason.setTextColor(IconShape.solid(theme, IconShape.RED)); reason.setTextSize(13); reason.setTypeface(getResources().getFont(R.font.inter));
                reason.setPaddingRelative(dp(this, 16), dp(this, 6), dp(this, 16), dp(this, 2));
                reason.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
                column.addView(reason, column.indexOfChild(near) + 1, new LinearLayout.LayoutParams(-1, -2));
            }
            if (reason == null) { android.widget.Toast.makeText(getContext(), wrong, android.widget.Toast.LENGTH_LONG).show(); return; }
            reason.setText(wrong); reason.setVisibility(VISIBLE);
            requestFocus();
        }
        @Override protected void onTextChanged(CharSequence text, int start, int before, int count) { super.onTextChanged(text, start, before, count); if (wrong != null) say(null); }
    }
}
