package dev.fastsearch.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

/** Presentation only: chat bubbles, contact cards and avatars. Callers own all provider data. */
final class ConversationViews {
    static final class Message {
        final String body, status;
        final long date;
        final boolean mine, failed, opened;
        /** @param status shown beside the time for anything other than plain sent or received text. */
        Message(String body, String status, long date, boolean mine, boolean failed, boolean opened) {
            this.body = body; this.status = status; this.date = date;
            this.mine = mine; this.failed = failed; this.opened = opened;
        }
    }

    private static final long GROUP_MS = 5 * 60_000L;
    private static final int[] TONES = {0xFF7C83FF, 0xFF3FA796, 0xFFCF7A45, 0xFFC25F8F, 0xFF4F94D4, 0xFF8AA046, 0xFF9B6FD0};
    private final Context context;
    private final UiTheme theme;

    ConversationViews(Context context, UiTheme theme) { this.context = context; this.theme = theme; }

    /** Fills the column and returns the view of the opened message, if it is present. */
    View messages(LinearLayout column, java.util.List<Message> messages) {
        View opened = null;
        for (int i = 0; i < messages.size(); i++) {
            Message message = messages.get(i);
            Message before = i == 0 ? null : messages.get(i - 1), after = i == messages.size() - 1 ? null : messages.get(i + 1);
            if (message.date > 0 && (before == null || !sameDay(before.date, message.date))) column.addView(day(message.date));
            View bubble = bubble(message, joined(before, message), joined(message, after));
            column.addView(bubble);
            if (message.opened) opened = bubble;
        }
        return opened;
    }

    private static boolean joined(Message first, Message second) {
        return first != null && second != null && first.mine == second.mine
                && sameDay(first.date, second.date) && second.date - first.date < GROUP_MS;
    }

    private static boolean sameDay(long first, long second) {
        java.util.Calendar a = java.util.Calendar.getInstance(), b = java.util.Calendar.getInstance();
        a.setTimeInMillis(first); b.setTimeInMillis(second);
        return a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR) == b.get(java.util.Calendar.DAY_OF_YEAR);
    }

    private View day(long date) {
        CharSequence label = DateUtils.isToday(date) || DateUtils.isToday(date + DateUtils.DAY_IN_MILLIS)
                ? DateUtils.getRelativeTimeSpanString(date, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS)
                : DateUtils.formatDateTime(context, date, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_WEEKDAY
                        | DateUtils.FORMAT_ABBREV_WEEKDAY | DateUtils.FORMAT_ABBREV_MONTH);
        TextView chip = text(label, 12, theme.muted, R.font.inter_medium);
        chip.setPadding(dp(12), dp(5), dp(12), dp(5));
        chip.setBackground(AppSheet.shape(cardFill(), dp(14)));
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-2, -2);
        place.gravity = Gravity.CENTER_HORIZONTAL; place.topMargin = dp(16); place.bottomMargin = dp(10);
        chip.setLayoutParams(place);
        return chip;
    }

    private View bubble(Message message, boolean joinedBefore, boolean joinedAfter) {
        int fill = message.failed ? ColorUtils.blendARGB(theme.surface, 0xFFE0435C, theme.dark ? .34f : .18f)
                : message.mine ? mineFill() : cardFill();
        int ink = message.mine && !message.failed ? mineInk() : theme.ink;
        TextView body = new TextView(context) {
            @Override protected void onMeasure(int width, int height) {
                // Leave the opposite side open so the sender is clear without reading a label.
                int widest = Math.min(Math.round(MeasureSpec.getSize(width) * .82f), dp(460));
                super.onMeasure(MeasureSpec.makeMeasureSpec(widest, MeasureSpec.AT_MOST), height);
            }
        };
        body.setText(message.body); body.setTextSize(16); body.setTextColor(ink);
        body.setTypeface(context.getResources().getFont(R.font.inter));
        body.setLineSpacing(0, 1.12f); body.setTextIsSelectable(true);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setPadding(dp(15), dp(10), dp(15), dp(11));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        float round = dp(21), tight = dp(6), top = joinedBefore ? tight : round, bottom = joinedAfter ? tight : round;
        boolean right = message.mine != (context.getResources().getConfiguration().getLayoutDirection() == View.LAYOUT_DIRECTION_RTL);
        // Only the sender's own edge tightens, which visually ties consecutive messages together.
        shape.setCornerRadii(right ? new float[]{round, round, top, top, bottom, bottom, round, round}
                : new float[]{top, top, round, round, round, round, bottom, bottom});
        if (message.opened) shape.setStroke(dp(2), theme.selectionLine());
        body.setBackground(shape);

        LinearLayout group = new LinearLayout(context);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setGravity(message.mine ? Gravity.END : Gravity.START);
        group.addView(body, new LinearLayout.LayoutParams(-2, -2));
        String time = message.date > 0 ? DateUtils.formatDateTime(context, message.date, DateUtils.FORMAT_SHOW_TIME) : "";
        String note = message.status == null ? time : time.isEmpty() ? message.status : time + " · " + message.status;
        if (!note.isEmpty() && (!joinedAfter || message.status != null || message.opened)) {
            TextView meta = text(note, 11, message.failed ? (theme.dark ? 0xFFFFA5A5 : 0xFF9C2424) : theme.muted, R.font.inter);
            meta.setPadding(dp(8), dp(4), dp(8), 0);
            group.addView(meta, new LinearLayout.LayoutParams(-2, -2));
        }
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = dp(joinedBefore ? 3 : 10);
        group.setLayoutParams(place);
        return group;
    }

    /** Large avatar and name, used above a conversation or contact. */
    LinearLayout header(String name, String detail, boolean large) {
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(large ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER);
        header.setPadding(dp(8), dp(large ? 12 : 4), dp(8), dp(large ? 14 : 10));
        ImageView avatar = new ImageView(context);
        avatar.setImageDrawable(new Avatar(context, name, large ? 8 : 0));
        avatar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int edge = dp(large ? 112 : 46);
        header.addView(avatar, new LinearLayout.LayoutParams(edge, edge));
        LinearLayout words = new LinearLayout(context);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(name, large ? 26 : 18, theme.ink, R.font.inter_semibold);
        title.setMaxLines(large ? 3 : 1); title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView caption = text(detail, 13, theme.muted, R.font.inter);
        if (large) { title.setGravity(Gravity.CENTER); caption.setGravity(Gravity.CENTER); }
        words.addView(title, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams below = new LinearLayout.LayoutParams(-1, -2); below.topMargin = dp(large ? 5 : 1);
        words.addView(caption, below);
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(large ? -1 : 0, -2, large ? 0 : 1);
        if (large) beside.topMargin = dp(14); else beside.setMarginStart(dp(12));
        header.addView(words, beside);
        return header;
    }

    /** A round tonal button with its label underneath. */
    View quickAction(int icon, String label, boolean primary, Runnable action) {
        LinearLayout cell = new LinearLayout(context);
        cell.setOrientation(LinearLayout.VERTICAL); cell.setGravity(Gravity.CENTER);
        cell.setPadding(0, dp(12), 0, dp(12));
        int fill = primary ? theme.keyActionFill() : theme.expressive ? theme.container : cardFill();
        int ink = primary ? theme.keyActionInk() : theme.glyphInk();
        cell.setBackground(new RippleDrawable(ColorStateList.valueOf(ink & 0x00FFFFFF | 0x2B000000),
                AppSheet.shape(fill, dp(26)), AppSheet.shape(Color.WHITE, dp(26))));
        ImageView glyph = new ImageView(context);
        glyph.setImageResource(icon); glyph.setImageTintList(ColorStateList.valueOf(ink));
        cell.addView(glyph, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView name = text(label, 13, ink, R.font.inter_medium);
        name.setGravity(Gravity.CENTER); name.setPadding(dp(4), dp(6), dp(4), 0); name.setSingleLine(true);
        cell.addView(name, new LinearLayout.LayoutParams(-1, -2));
        cell.setContentDescription(label); cell.setFocusable(true);
        cell.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); action.run(); });
        return cell;
    }

    /** One connected detail row. A tap runs the action and a long press copies the value. */
    View detail(String value, String label, int icon, int index, int count, Runnable tap, Runnable copy) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPaddingRelative(dp(16), dp(12), dp(16), dp(12)); row.setMinimumHeight(dp(68));
        ImageView glyph = new ImageView(context);
        glyph.setImageResource(icon); glyph.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        glyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(glyph, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = new LinearLayout(context); words.setOrientation(LinearLayout.VERTICAL);
        TextView main = text(value, 16, theme.ink, R.font.inter); main.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        words.addView(main, new LinearLayout.LayoutParams(-1, -2));
        words.addView(text(label, 12, theme.muted, R.font.inter), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -2, 1); beside.setMarginStart(dp(16));
        row.addView(words, beside);
        GroupedSurface.bind(row, theme, GroupedSurface.position(index, count), false);
        row.setFocusable(true);
        row.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); (tap == null ? copy : tap).run(); });
        row.setOnLongClickListener(view -> { copy.run(); return true; });
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        if (index > 0) place.topMargin = dp(3);
        row.setLayoutParams(place);
        return row;
    }

    private int cardFill() { return theme.expressive ? theme.card : theme.dark ? 0xFF1E1F22 : 0xFFEDEDF0; }
    private int mineFill() { return theme.expressive ? theme.keyActionFill() : theme.dark ? 0xFFE5E5E5 : 0xFF2B2B2E; }
    private int mineInk() { return theme.expressive ? theme.keyActionInk() : theme.dark ? 0xFF101012 : Color.WHITE; }

    private TextView text(CharSequence value, float size, int color, int font) {
        TextView view = new TextView(context);
        view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setTypeface(context.getResources().getFont(font));
        return view;
    }
    private int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    /** Initial on a stable color, so the same person looks the same in lists and details. */
    static final class Avatar extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), letter = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path shape = new android.graphics.Path();
        private final Drawable person;
        private final String initial;
        private final int petals;

        Avatar(Context context, String name, int petals) {
            this.petals = petals;
            String key = name == null ? "" : name.trim();
            boolean dark = UiTheme.resolve(context).dark;
            int tone = TONES[Math.floorMod(key.toLowerCase(java.util.Locale.ROOT).hashCode(), TONES.length)];
            fill.setColor(ColorUtils.blendARGB(tone, dark ? 0xFF16161C : Color.WHITE, dark ? .5f : .72f));
            letter.setColor(ColorUtils.blendARGB(tone, dark ? Color.WHITE : 0xFF101014, dark ? .72f : .58f));
            letter.setTypeface(context.getResources().getFont(R.font.inter_semibold));
            letter.setTextAlign(Paint.Align.CENTER);
            int first = key.isEmpty() ? 0 : key.codePointAt(0);
            // Numbers and short codes have no meaningful initial.
            initial = Character.isLetter(first) ? new String(Character.toChars(Character.toUpperCase(first))) : null;
            person = initial == null ? context.getDrawable(R.drawable.ic_type_contact).mutate() : null;
            if (person != null) person.setTint(letter.getColor());
        }

        @Override protected void onBoundsChange(Rect bounds) {
            if (petals > 0) CookieShape.trace(shape, bounds, petals, 0);
            letter.setTextSize(bounds.height() * .42f);
            if (person != null) { Rect inner = new Rect(bounds); inner.inset(bounds.width() / 4, bounds.height() / 4); person.setBounds(inner); }
        }
        @Override public void draw(Canvas canvas) {
            Rect box = getBounds();
            if (petals > 0) canvas.drawPath(shape, fill);
            else canvas.drawCircle(box.exactCenterX(), box.exactCenterY(), Math.min(box.width(), box.height()) / 2f, fill);
            if (person != null) person.draw(canvas);
            else canvas.drawText(initial, box.exactCenterX(), box.exactCenterY() - (letter.ascent() + letter.descent()) / 2f, letter);
        }
        @Override public void setAlpha(int alpha) { fill.setAlpha(alpha); letter.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { fill.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
