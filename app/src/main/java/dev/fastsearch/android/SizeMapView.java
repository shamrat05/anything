package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import dev.fastsearch.core.FileEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/** Every area is the true share of the open folder, folders drawn around what they hold, coloured by kind. */
@SuppressLint("ViewConstructor")
final class SizeMapView extends View {
    interface Host {
        void open(Object item);
        void hold(Object item, View anchor);
    }
    private static final int[] DARK = {0xFF338CED, 0xFFE76624, 0xFF00A888, 0xFFD28E05, 0xFFE24D8B, 0xFF0AAC23};
    private static final int[] LIGHT = {0xFF257DE0, 0xFFF47230, 0xFF00B894, 0xFFF2A600, 0xFFEE7FAC, 0xFF008A17};
    private static final int CELL_LIMIT = 2500;

    /** The same colour for a kind of file wherever it is shown. */
    static int color(UiTheme theme, int category) {
        int slot;
        switch (category) {
            case 7: slot = 0; break;
            case 6: slot = 1; break;
            case 3: slot = 2; break;
            case 8: slot = 3; break;
            case 5: case 9: slot = 4; break;
            case 4: slot = 5; break;
            default: return theme.dark ? 0xFF6F747B : 0xFF80868E;
        }
        return (theme.dark ? DARK : LIGHT)[slot];
    }

    private static final class Cell {
        final RectF box;
        final Object item, top;
        final int fill;
        final boolean frame;
        Cell(RectF box, Object item, Object top, int fill, boolean frame) {
            this.box = box; this.item = item; this.top = top; this.fill = fill; this.frame = frame;
        }
    }

    private final UiTheme theme;
    private final Host host;
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final List<Cell> cells = new ArrayList<>();
    private final GestureDetector touch;
    private final float dp;
    private SizeTree.Folder folder;
    private Predicate<Object> selected = item -> false;
    private RectF from;
    private float progress = 1;
    private Cell pressed;
    private android.animation.ValueAnimator zoom;

    SizeMapView(Context context, UiTheme theme, Host host) {
        super(context);
        this.theme = theme;
        this.host = host;
        dp = getResources().getDisplayMetrics().density;
        text.setTypeface(getResources().getFont(R.font.inter_medium));
        touch = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { pressed = at(event.getX(), event.getY()); invalidate(); return true; }
            @Override public boolean onSingleTapUp(MotionEvent event) {
                Cell cell = at(event.getX(), event.getY());
                if (cell == null) return false;
                from = topBox(cell.top);
                performClick();
                host.open(target(cell));
                return true;
            }
            @Override public void onLongPress(MotionEvent event) {
                Cell cell = at(event.getX(), event.getY());
                if (cell == null) return;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                host.hold(target(cell), SizeMapView.this);
            }
        });
    }

    void selection(Predicate<Object> selected) { this.selected = selected; invalidate(); }

    /** Going into a tapped area grows it to the full map. */
    void show(SizeTree.Folder next, boolean animate) {
        folder = next;
        RectF start = animate ? from : null;
        from = null;
        rebuild();
        if (zoom != null) zoom.cancel();
        progress = 1;
        if (start == null || !android.animation.ValueAnimator.areAnimatorsEnabled()) { invalidate(); return; }
        zoom = android.animation.ValueAnimator.ofFloat(0, 1);
        zoom.setDuration(210);
        zoom.setInterpolator(new DecelerateInterpolator(1.6f));
        zoom.addUpdateListener(step -> { progress = (float) step.getAnimatedValue(); origin = start; invalidate(); });
        zoom.start();
    }
    private RectF origin = new RectF();

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) { rebuild(); }
    @Override protected void onDetachedFromWindow() { if (zoom != null) zoom.cancel(); super.onDetachedFromWindow(); }

    private void rebuild() {
        cells.clear();
        pressed = null;
        if (folder == null || getWidth() == 0 || getHeight() == 0) return;
        place(folder, new RectF(0, 0, getWidth(), getHeight()), 0, null);
        setContentDescription(getContext().getString(R.string.explorer_map_label, folder.name, MainActivity.size(folder.bytes)));
    }

    /** Squarified layout: rows are filled while that keeps their boxes closer to square. */
    private void place(SizeTree.Folder holder, RectF space, int depth, Object top) {
        List<Object> items = holder.items;
        double left = holder.bytes;
        if (left <= 0) return;
        RectF area = new RectF(space);
        int at = 0, count = items.size();
        while (at < count && left > 0 && cells.size() < CELL_LIMIT) {
            double unit = area.width() * (double) area.height() / left;
            float side = Math.min(area.width(), area.height());
            long first = SizeTree.bytes(items.get(at));
            // What remains is too small to tell apart, so it is one quiet area.
            if (first <= 0 || first * unit < 10 * dp * dp || side < 2 * dp) {
                if (area.width() > 1 && area.height() > 1)
                    cells.add(new Cell(area, null, top == null ? holder : top, color(theme, 1), false));
                return;
            }
            double row = 0, best = Double.MAX_VALUE;
            int end = at;
            while (end < count) {
                double size = SizeTree.bytes(items.get(end)) * unit;
                if (size <= 0) break;
                double total = row + size, thick = total / side;
                double worst = Math.max(first * unit / (thick * thick), thick * thick / size);
                if (worst > best) break;
                best = worst;
                row = total;
                end++;
            }
            boolean across = area.width() >= area.height();
            float thick = (float) (row / side), along = across ? area.top : area.left;
            for (int i = at; i < end; i++) {
                Object item = items.get(i);
                float length = (float) (SizeTree.bytes(item) * unit / thick);
                RectF box = across ? new RectF(area.left, along, area.left + thick, along + length)
                        : new RectF(along, area.top, along + length, area.top + thick);
                along += length;
                add(item, box, depth, top == null ? item : top);
                left -= SizeTree.bytes(item);
            }
            if (across) area.left += thick; else area.top += thick;
            at = end;
        }
    }

    private void add(Object item, RectF box, int depth, Object top) {
        if (!(item instanceof SizeTree.Folder)) {
            cells.add(new Cell(box, item, top, color(theme, FileTypes.category((FileEntry) item)), false));
            return;
        }
        SizeTree.Folder child = (SizeTree.Folder) item;
        boolean titled = box.width() > 46 * dp && box.height() > 40 * dp && depth < 4;
        if (titled) {
            cells.add(new Cell(box, item, top, depth % 2 == 0 ? theme.container : theme.card, true));
            float edge = 2 * dp;
            place(child, new RectF(box.left + edge, box.top + 17 * dp, box.right - edge, box.bottom - edge), depth + 1, top);
        } else if (box.width() > 7 * dp && box.height() > 7 * dp && depth < 12) place(child, box, depth + 1, top);
        else {
            Object biggest = child;
            while (biggest instanceof SizeTree.Folder && !((SizeTree.Folder) biggest).items.isEmpty())
                biggest = ((SizeTree.Folder) biggest).items.get(0);
            cells.add(new Cell(box, item, top, color(theme, biggest instanceof FileEntry
                    ? FileTypes.category((FileEntry) biggest) : 1), false));
        }
    }

    private RectF topBox(Object top) {
        RectF all = null;
        for (Cell cell : cells) if (cell.top == top) { if (all == null) all = new RectF(cell.box); else all.union(cell.box); }
        return all;
    }

    private Cell at(float x, float y) {
        for (int i = cells.size() - 1; i >= 0; i--) if (cells.get(i).box.contains(x, y)) return cells.get(i);
        return null;
    }

    /** A file big enough to aim at is that file; anything smaller means the folder around it. */
    private Object target(Cell cell) {
        if (cell.item instanceof FileEntry && (cell.top == cell.item || cell.box.width() >= 44 * dp && cell.box.height() >= 34 * dp))
            return cell.item;
        return cell.top;
    }

    @Override protected void onDraw(Canvas canvas) {
        int width = getWidth(), height = getHeight();
        clip.reset();
        float round = 8 * dp;
        clip.addRoundRect(0, 0, width, height, round, round, Path.Direction.CW);
        canvas.clipPath(clip);
        if (progress < 1) {
            float l = origin.left * (1 - progress), t = origin.top * (1 - progress);
            float r = origin.right + (width - origin.right) * progress, b = origin.bottom + (height - origin.bottom) * progress;
            canvas.translate(l, t);
            canvas.scale(Math.max(.01f, (r - l) / width), Math.max(.01f, (b - t) / height));
        }
        float gap = Math.max(1, .75f * dp);
        for (Cell cell : cells) {
            RectF box = cell.box;
            float inset = Math.min(gap, Math.min(box.width(), box.height()) / 4), corner = Math.min(4 * dp, Math.min(box.width(), box.height()) / 4);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(cell.fill);
            canvas.drawRoundRect(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset, corner, corner, fill);
            if (cell == pressed) {
                fill.setColor(0x33FFFFFF);
                canvas.drawRoundRect(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset, corner, corner, fill);
            }
            label(canvas, cell);
            if (cell.item != null && selected.test(cell.item)) {
                fill.setStyle(Paint.Style.STROKE);
                fill.setStrokeWidth(2.5f * dp);
                fill.setColor(theme.ink);
                float edge = 2 * dp;
                canvas.drawRoundRect(box.left + edge, box.top + edge, box.right - edge, box.bottom - edge, corner, corner, fill);
            }
        }
    }

    private void label(Canvas canvas, Cell cell) {
        RectF box = cell.box;
        float room = box.width() - 10 * dp;
        if (cell.item == null || room < 26 * dp) return;
        String size = MainActivity.size(SizeTree.bytes(cell.item));
        text.setTextSize(10.5f * getResources().getDisplayMetrics().scaledDensity);
        if (cell.frame) {
            text.setColor(theme.ink);
            float base = box.top + 12.5f * dp, sizeWidth = text.measureText(size);
            boolean both = room > sizeWidth + 40 * dp;
            canvas.drawText(TextUtils.ellipsize(SizeTree.name(cell.item), text, both ? room - sizeWidth - 6 * dp : room,
                    TextUtils.TruncateAt.END).toString(), box.left + 5 * dp, base, text);
            if (both) {
                text.setColor(theme.muted);
                canvas.drawText(size, box.right - 5 * dp - sizeWidth, base, text);
            }
            return;
        }
        if (box.height() < 20 * dp) return;
        text.setColor(cell.fill == DARK[3] || cell.fill == LIGHT[3] || !theme.dark && (cell.fill == LIGHT[2] || cell.fill == LIGHT[4])
                ? 0xFF0B0B0B : 0xFFFFFFFF);
        canvas.drawText(TextUtils.ellipsize(SizeTree.name(cell.item), text, room, TextUtils.TruncateAt.MIDDLE).toString(),
                box.left + 5 * dp, box.top + 13.5f * dp, text);
        if (box.height() > 34 * dp && text.measureText(size) < room) canvas.drawText(size, box.left + 5 * dp, box.top + 27 * dp, text);
    }

    @SuppressLint("ClickableViewAccessibility") // The detector calls performClick for a tap.
    @Override public boolean onTouchEvent(MotionEvent event) {
        boolean used = touch.onTouchEvent(event);
        int action = event.getActionMasked();
        if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && pressed != null) { pressed = null; invalidate(); }
        return used || super.onTouchEvent(event);
    }
    @Override public boolean performClick() { super.performClick(); return true; }
}
