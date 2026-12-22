package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.InputType;
import android.text.Layout;
import android.text.Spannable;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.ReplacementSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.MotionEvent;
import android.widget.EditText;

import java.util.ArrayDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Writes Markdown but shows the result: headings are large, list marks are dots and boxes, and the marks themselves are hidden.
 * The text underneath stays plain, so every other app can read the file.
 */
@SuppressLint({"ViewConstructor", "AppCompatCustomView"})
final class NoteEditor extends EditText {
    static final String TASK = "- [ ] ", DONE = "- [x] ", LIST = "- ", QUOTE = "> ";
    static final Pattern LINE = Pattern.compile("^(#{1,3} |- \\[[ xX]] |[-*] |> |\\d{1,3}\\. )");
    private static final Pattern MARKS = Pattern.compile("(\\*\\*)(?=\\S)(.+?)(?<=\\S)\\1|(~~)(?=\\S)(.+?)(?<=\\S)\\3|(`)([^`\\n]+)\\5|(?<![*\\w])(\\*)(?=[^\\s*])([^*\\n]+?)(?<=[^\\s*])\\7(?![*\\w])");
    private interface Drawn {}

    private final UiTheme theme;
    private Runnable changed = () -> {};
    private boolean own;
    private int brokenMark = -1, brokenAt;
    private String broken;
    private int prefixAt = -1, prefixLeft;
    private boolean enter;
    private final ArrayDeque<Object[]> past = new ArrayDeque<>(), future = new ArrayDeque<>();
    private long lastKept;
    private String shown = "";
    private int shownAt;

    NoteEditor(Context context, UiTheme theme) {
        super(context);
        this.theme = theme;
        setBackground(null);
        setTextColor(theme.ink);
        setHintTextColor(theme.muted);
        setTextSize(17);
        setLineSpacing(dp(4), 1.05f);
        setTypeface(getResources().getFont(R.font.inter));
        setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
        setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        setSaveEnabled(false);
        addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {
                if (own) return;
                prefixAt = brokenMark = -1;
                if (count != 1 || after != 0) return;
                int line = lineStart(text, start);
                Matcher mark = LINE.matcher(text.subSequence(line, lineEnd(text, start)));
                if (mark.find() && start < line + mark.end()) { prefixAt = line; prefixLeft = mark.end() - 1; return; }
                Hidden[] hidden = getText().getSpans(start, start + 1, Hidden.class);
                if (hidden.length == 0) return;
                brokenMark = getText().getSpanStart(hidden[0]);
                brokenAt = start;
                broken = String.valueOf(text.charAt(start));
            }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                enter = !own && before == 0 && count == 1 && text.charAt(start) == '\n';
            }
            @Override public void afterTextChanged(Editable text) {
                if (own) return;
                own = true;
                if (prefixAt >= 0) text.delete(prefixAt, Math.min(text.length(), prefixAt + prefixLeft));
                else if (brokenMark >= 0) {
                    // Deleting an invisible mark would surprise; the letter before it goes instead.
                    text.insert(brokenAt, broken);
                    if (brokenMark > 0) text.delete(brokenMark - 1, brokenMark);
                } else if (enter) carryOn(text);
                own = false;
                draw();
                keep();
                changed.run();
            }
        });
    }
    void onChanged(Runnable action) { changed = action; }

    /** Replaces everything without a step to undo. */
    void open(String text) {
        own = true;
        setText(text);
        own = false;
        past.clear(); future.clear();
        shown = text; shownAt = 0; lastKept = 0;
        draw();
    }

    // ---- writing

    /** Enter goes on with the list, and leaves it when the line is still empty. */
    private void carryOn(Editable text) {
        int at = getSelectionStart();
        if (at < 1 || text.charAt(at - 1) != '\n') return;
        int line = lineStart(text, at - 1);
        String before = text.subSequence(line, at - 1).toString();
        Matcher mark = LINE.matcher(before);
        if (!mark.find() || mark.group().startsWith("#")) return;
        if (mark.end() == before.length()) { text.delete(line, at); return; }
        String next = mark.group();
        if (next.startsWith("- [")) next = TASK;
        else if (Character.isDigit(next.charAt(0))) next = Integer.parseInt(next.substring(0, next.indexOf('.'))) + 1 + ". ";
        text.insert(at, next);
    }

    /** Gives every selected line this mark, or takes it away when all of them have it. */
    void line(String wanted) {
        Editable text = getText();
        int from = lineStart(text, Math.max(0, getSelectionStart())), to = Math.max(0, getSelectionEnd());
        boolean all = true;
        for (int at = from; at <= to && at <= text.length(); at = lineEnd(text, at) + 1) all &= same(markAt(text, at), wanted);
        own = true;
        int number = 1;
        for (int at = from; at <= to && at <= text.length(); at = lineEnd(text, at) + 1) {
            int length = markAt(text, at).length();
            String put = all ? "" : wanted.equals("1. ") ? number++ + ". " : wanted;
            text.replace(at, at + length, put);
            to += put.length() - length;
        }
        own = false;
        draw(); keep(); changed.run();
    }
    private static boolean same(String mark, String wanted) {
        if (wanted.equals(TASK)) return mark.startsWith("- [");
        if (wanted.equals("1. ")) return !mark.isEmpty() && Character.isDigit(mark.charAt(0));
        return mark.equals(wanted);
    }
    String lineMark() { return markAt(getText(), lineStart(getText(), Math.max(0, getSelectionStart()))); }
    boolean lineIs(String wanted) { return same(lineMark(), wanted); }
    /** Large, medium, small, then plain again. */
    void heading() {
        String now = lineMark();
        line(now.equals("# ") ? "## " : now.equals("## ") ? "### " : now.equals("### ") ? "### " : "# ");
    }

    /** Wraps the selection or the word at the cursor, and unwraps it when it is wrapped. */
    void mark(String mark) {
        Editable text = getText();
        int from = Math.max(0, Math.min(getSelectionStart(), getSelectionEnd())), to = Math.max(from, Math.max(getSelectionStart(), getSelectionEnd()));
        if (from == to) {
            while (from > 0 && Character.isLetterOrDigit(text.charAt(from - 1))) from--;
            while (to < text.length() && Character.isLetterOrDigit(text.charAt(to))) to++;
        }
        while (from < to && Character.isWhitespace(text.charAt(from))) from++;
        while (to > from && Character.isWhitespace(text.charAt(to - 1))) to--;
        int size = mark.length();
        if (from == to || text.subSequence(from, to).toString().indexOf('\n') >= 0) return;
        own = true;
        String all = text.toString();
        boolean around = all.startsWith(mark, to) && from >= size && all.startsWith(mark, from - size) && (size > 1 || !all.startsWith("**", to) || all.startsWith("***", to));
        if (around) { text.delete(to, to + size); text.delete(from - size, from); setSelection(from - size, to - size); }
        else { text.insert(to, mark); text.insert(from, mark); setSelection(from + size, to + size); }
        own = false;
        draw(); keep(); changed.run();
    }

    // ---- undo

    /** Letters typed in one go are one step. */
    private void keep() {
        long now = System.currentTimeMillis();
        String text = getText().toString();
        if (text.equals(shown)) return;
        if (now - lastKept > 700) {
            past.push(new Object[]{shown, shownAt});
            if (past.size() > 200) past.removeLast();
        }
        future.clear();
        lastKept = now;
        shown = text; shownAt = Math.max(0, getSelectionStart());
    }
    boolean canUndo() { return !past.isEmpty(); }
    boolean canRedo() { return !future.isEmpty(); }
    void undo() { step(past, future); }
    void redo() { step(future, past); }
    private void step(ArrayDeque<Object[]> from, ArrayDeque<Object[]> to) {
        if (from.isEmpty()) return;
        to.push(new Object[]{shown, shownAt});
        Object[] state = from.pop();
        own = true;
        setText((String) state[0]);
        own = false;
        shown = (String) state[0]; shownAt = (int) state[1]; lastKept = 0;
        setSelection(Math.min(shownAt, getText().length()));
        draw(); changed.run();
    }

    // ---- showing

    private void draw() { style(getText(), theme, getResources().getDisplayMetrics().density, true); }

    /** Also used for the cards in the list, where the text cannot be edited. */
    static void style(Spannable text, UiTheme theme, float density, boolean large) {
        for (Drawn old : text.getSpans(0, text.length(), Drawn.class)) text.removeSpan(old);
        int length = text.length(), limit = Math.min(length, 60_000);
        for (int at = 0; at < limit; ) {
            int end = lineEnd(text, at);
            Matcher mark = LINE.matcher(text.subSequence(at, end));
            if (mark.find()) {
                String kind = mark.group();
                int body = at + kind.length();
                if (kind.startsWith("#")) {
                    put(text, new Hidden(), at, body);
                    int level = kind.length() - 1;
                    if (large) put(text, new Size(level == 1 ? 1.55f : level == 2 ? 1.3f : 1.12f), at, end);
                    put(text, new Weight(Typeface.BOLD), body, end);
                } else if (kind.startsWith("- [")) {
                    boolean done = kind.charAt(3) != ' ';
                    put(text, new Box(theme, done, density), at, body);
                    put(text, new Wrap(Math.round(30 * density)), at, end);
                    if (done) { put(text, new Gone(), body, end); put(text, new Ink(theme.muted), body, end); }
                } else if (kind.equals(QUOTE)) {
                    put(text, new Hidden(), at, body);
                    put(text, new Bar(IconShape.solid(theme, IconShape.VIOLET), density), at, end);
                    put(text, new Weight(Typeface.ITALIC), body, end);
                } else if (Character.isDigit(kind.charAt(0))) {
                    put(text, new Ink(IconShape.glyph(theme, IconShape.BLUE)), at, body);
                    put(text, new Wrap(Math.round(24 * density)), at, end);
                } else {
                    put(text, new Dot(IconShape.solid(theme, IconShape.BLUE), density), at, body);
                    put(text, new Wrap(Math.round(24 * density)), at, end);
                }
            }
            at = end + 1;
        }
        Matcher inline = MARKS.matcher(text.subSequence(0, limit));
        while (inline.find()) {
            int group = inline.group(1) != null ? 1 : inline.group(3) != null ? 3 : inline.group(5) != null ? 5 : 7;
            put(text, new Hidden(), inline.start(group), inline.end(group));
            int from = inline.start(group + 1), to = inline.end(group + 1);
            put(text, new Hidden(), to, to + inline.group(group).length());
            if (group == 5) { put(text, new Code(), from, to); put(text, new Ink(IconShape.glyph(theme, IconShape.TEAL)), from, to); }
            else put(text, group == 1 ? new Weight(Typeface.BOLD) : group == 3 ? new Gone() : new Weight(Typeface.ITALIC), from, to);
        }
    }
    private static void put(Spannable text, Object span, int from, int to) { if (from < to) text.setSpan(span, from, to, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE); }

    private static final class Size extends RelativeSizeSpan implements Drawn { Size(float part) { super(part); } }
    private static final class Weight extends StyleSpan implements Drawn { Weight(int style) { super(style); } }
    private static final class Gone extends StrikethroughSpan implements Drawn {}
    private static final class Ink extends ForegroundColorSpan implements Drawn { Ink(int color) { super(color); } }
    private static final class Code extends TypefaceSpan implements Drawn { Code() { super("monospace"); } }
    private static final class Wrap extends LeadingMarginSpan.Standard implements Drawn { Wrap(int rest) { super(0, rest); } }
    private static final class Hidden extends ReplacementSpan implements Drawn {
        @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt metrics) {
            if (metrics != null) paint.getFontMetricsInt(metrics);
            return 0;
        }
        @Override public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {}
    }
    private static final class Bar implements LeadingMarginSpan, Drawn {
        private final int color;
        private final float density;
        Bar(int color, float density) { this.color = color; this.density = density; }
        @Override public int getLeadingMargin(boolean first) { return Math.round(16 * density); }
        @Override public void drawLeadingMargin(Canvas canvas, Paint paint, int x, int dir, int top, int base, int bottom, CharSequence text, int start, int end, boolean first, Layout layout) {
            int before = paint.getColor();
            paint.setColor(color);
            float at = x + dir * 3 * density;
            canvas.drawRoundRect(Math.min(at, at + dir * 4 * density), top, Math.max(at, at + dir * 4 * density), bottom, 2 * density, 2 * density, paint);
            paint.setColor(before);
        }
    }
    private static final class Dot extends ReplacementSpan implements Drawn {
        private final int color;
        private final float density;
        Dot(int color, float density) { this.color = color; this.density = density; }
        @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt metrics) {
            if (metrics != null) paint.getFontMetricsInt(metrics);
            return Math.round(24 * density);
        }
        @Override public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
            int before = paint.getColor();
            paint.setColor(color);
            canvas.drawCircle(x + 10 * density, y + (paint.ascent() + paint.descent()) / 2, 3.5f * density, paint);
            paint.setColor(before);
        }
    }
    private static final class Box extends ReplacementSpan implements Drawn {
        private final UiTheme theme;
        private final boolean done;
        private final float density;
        Box(UiTheme theme, boolean done, float density) { this.theme = theme; this.done = done; this.density = density; }
        @Override public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt metrics) {
            if (metrics != null) paint.getFontMetricsInt(metrics);
            return Math.round(30 * density);
        }
        @Override public void draw(Canvas canvas, CharSequence text, int start, int end, float x, int top, int y, int bottom, Paint paint) {
            Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
            float side = 20 * density, middle = y + (paint.ascent() + paint.descent()) / 2, left = x + density;
            RectF box = new RectF(left, middle - side / 2, left + side, middle + side / 2);
            pen.setColor(done ? IconShape.solid(theme, IconShape.GREEN) : theme.muted);
            pen.setStrokeWidth(2 * density);
            pen.setStyle(done ? Paint.Style.FILL : Paint.Style.STROKE);
            if (!done) box.inset(density, density);
            canvas.drawRoundRect(box, 7 * density, 7 * density, pen);
            if (!done) return;
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
            pen.setColor(IconShape.onSolid(theme, IconShape.GREEN));
            Path tick = new Path();
            tick.moveTo(left + side * .27f, middle + side * .02f);
            tick.lineTo(left + side * .43f, middle + side * .18f);
            tick.lineTo(left + side * .74f, middle - side * .17f);
            canvas.drawPath(tick, pen);
        }
    }

    /** A tap on a box ticks it and does not bring up the keyboard. */
    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event) {
        int box = boxAt(event);
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN && box >= 0) { pressed = box; return true; }
        if (pressed >= 0) {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) { if (box == pressed) toggle(box); pressed = -1; }
            else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) pressed = -1;
            return true;
        }
        return super.onTouchEvent(event);
    }
    private int pressed = -1;
    private int boxAt(MotionEvent event) {
        Layout layout = getLayout();
        if (layout == null) return -1;
        float y = event.getY() - getTotalPaddingTop() + getScrollY();
        if (y < 0 || y > layout.getHeight()) return -1;
        int row = layout.getLineForVertical((int) y), start = layout.getLineStart(row);
        if (start > 0 && getText().charAt(start - 1) != '\n' || !markAt(getText(), start).startsWith("- [")) return -1;
        float x = event.getX() - getTotalPaddingLeft(), edge = layout.getPrimaryHorizontal(start);
        return Math.abs(x - edge - (layout.isRtlCharAt(start) ? -dp(12) : dp(12))) < dp(20) ? start : -1;
    }
    private void toggle(int line) {
        Editable text = getText();
        boolean done = text.charAt(line + 3) != ' ';
        own = true;
        int at = getSelectionStart();
        text.replace(line + 3, line + 4, done ? " " : "x");
        if (at >= 0) setSelection(Math.min(at, text.length()));
        own = false;
        TouchFeedback.play(this, done ? TouchFeedback.Cue.TAP : TouchFeedback.Cue.DONE);
        draw(); keep(); changed.run();
    }

    private static String markAt(CharSequence text, int line) {
        Matcher mark = LINE.matcher(text.subSequence(line, lineEnd(text, line)));
        return mark.find() ? mark.group() : "";
    }
    private static int lineStart(CharSequence text, int at) { while (at > 0 && text.charAt(at - 1) != '\n') at--; return at; }
    private static int lineEnd(CharSequence text, int at) { while (at < text.length() && text.charAt(at) != '\n') at++; return at; }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
