package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;

import dev.fastsearch.core.StudyText;

/** The parts of Study around the cards themselves: a quiz, progress, and a focus timer. */
final class StudyExtras {
    static final int QUIZ_CARDS = 4;

    /** Ten questions from one deck. Every wrong answer on offer is the right answer to another card. */
    @SuppressLint("ViewConstructor")
    static final class Quiz extends LinearLayout {
        private final UiTheme theme;
        private final ToolScreenStyle ui;
        private final List<StudyText.Card> cards, asked;
        private final Random chance = new Random();
        private final Runnable leave;
        private int at, right;
        private boolean answered;

        Quiz(Context context, UiTheme theme, List<StudyText.Card> cards, Runnable leave) {
            super(context);
            this.theme = theme;
            this.cards = cards;
            this.leave = leave;
            ui = new ToolScreenStyle(context, theme);
            setOrientation(VERTICAL);
            asked = new ArrayList<>(cards);
            Collections.shuffle(asked, chance);
            if (asked.size() > 10) asked.subList(10, asked.size()).clear();
            ask();
        }

        private void ask() {
            removeAllViews();
            answered = false;
            if (at >= asked.size()) { result(); return; }
            StudyText.Card card = asked.get(at);
            Steps steps = new Steps(getContext(), theme, asked.size(), at);
            addView(steps, new LayoutParams(-1, ui.dp(8)));
            TextView question = ui.title(card.front, 24);
            question.setGravity(Gravity.CENTER);
            LinearLayout face = ui.column();
            face.setGravity(Gravity.CENTER);
            face.setMinimumHeight(ui.dp(180));
            face.setBackground(AppSheet.shape(IconShape.card(theme, IconShape.VIOLET), ui.dp(32)));
            ui.inset(face, 22, 24);
            face.addView(question, new LayoutParams(-1, -2));
            ui.add(this, face, 14);
            LinkedHashSet<String> options = new LinkedHashSet<>();
            options.add(card.back);
            List<StudyText.Card> others = new ArrayList<>(cards);
            Collections.shuffle(others, chance);
            // A card with the same front is another right answer, so it is not offered as a wrong one.
            for (StudyText.Card other : others) if (options.size() < QUIZ_CARDS && !other.front.equals(card.front)) options.add(other.back);
            List<String> shown = new ArrayList<>(options);
            Collections.shuffle(shown, chance);
            List<View> rows = new ArrayList<>();
            for (int i = 0; i < shown.size(); i++) {
                String option = shown.get(i);
                LinearLayout[] row = new LinearLayout[1];
                row[0] = ui.row(new Letter(getContext(), theme, (char) ('A' + i)), option, null, null, () -> choose(card, option, row[0], rows, shown));
                ((TextView) ((LinearLayout) row[0].getChildAt(1)).getChildAt(0)).setSingleLine(false);
                ((TextView) ((LinearLayout) row[0].getChildAt(1)).getChildAt(0)).setMaxLines(4);
                rows.add(row[0]);
                ui.add(this, row[0], i == 0 ? 14 : 6);
            }
        }
        private void choose(StudyText.Card card, String option, View picked, List<View> rows, List<String> shown) {
            if (answered) return;
            answered = true;
            boolean good = option.equals(card.back);
            if (good) right++;
            for (int i = 0; i < rows.size(); i++) if (shown.get(i).equals(card.back)) mark(rows.get(i), IconShape.GREEN);
            if (!good) mark(picked, IconShape.RED);
            TouchFeedback.play(this, good ? TouchFeedback.Cue.DONE : TouchFeedback.Cue.CANCEL);
            // A mistake needs a moment longer to be read.
            postDelayed(() -> { if (isAttachedToWindow()) { at++; ask(); } }, good ? 700 : 1800);
        }
        private void mark(View row, int tone) {
            row.setBackground(AppSheet.shape(IconShape.container(theme, tone), ui.dp(24)));
        }
        private void result() {
            TextView score = ui.title(NumberFormat.getIntegerInstance().format(right) + " / " + NumberFormat.getIntegerInstance().format(asked.size()), 40);
            TextView words = ui.text(getContext().getString(right == asked.size() ? R.string.quiz_all : right * 2 >= asked.size() ? R.string.quiz_good : R.string.quiz_more), 16, theme.muted);
            ui.add(this, ui.hero(right * 2 >= asked.size() ? R.drawable.ic_check : R.drawable.ic_type_book, score, words), 24);
            ui.add(this, ui.button(getContext().getString(R.string.quiz_again), true, () -> { at = right = 0; Collections.shuffle(asked, chance); ask(); }), 8);
            ui.add(this, ui.button(getContext().getString(R.string.study_back_to_cards), false, leave), 8);
        }
    }

    /** An answer's letter in a tonal circle. */
    private static final class Letter extends android.graphics.drawable.Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String letter;
        Letter(Context context, UiTheme theme, char letter) {
            this.letter = String.valueOf(letter);
            fill.setColor(IconShape.container(theme, IconShape.VIOLET));
            ink.setColor(IconShape.glyph(theme, IconShape.VIOLET));
            ink.setTextAlign(Paint.Align.CENTER);
            ink.setTypeface(context.getResources().getFont(R.font.inter_semibold));
        }
        @Override public void draw(Canvas canvas) {
            android.graphics.Rect box = getBounds();
            canvas.drawCircle(box.exactCenterX(), box.exactCenterY(), box.width() / 2f, fill);
            ink.setTextSize(box.height() * .42f);
            canvas.drawText(letter, box.exactCenterX(), box.exactCenterY() - (ink.ascent() + ink.descent()) / 2, ink);
        }
        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(android.graphics.ColorFilter filter) {}
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** One short bar for every question. */
    private static final class Steps extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int count, done, on, off;
        Steps(Context context, UiTheme theme, int count, int done) {
            super(context);
            this.count = count; this.done = done;
            on = IconShape.solid(theme, IconShape.VIOLET); off = theme.expressive ? theme.container : theme.line;
            setContentDescription(done + 1 + " / " + count);
        }
        @Override protected void onDraw(Canvas canvas) {
            float gap = getHeight() * .6f, wide = (getWidth() - gap * (count - 1)) / count, round = getHeight() / 2f;
            for (int i = 0; i < count; i++) {
                paint.setColor(i <= done ? on : off);
                int place = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? count - 1 - i : i;
                canvas.drawRoundRect(place * (wide + gap), 0, place * (wide + gap) + wide, getHeight(), round, round, paint);
            }
        }
    }

    /** How far away a review is, in as few letters as possible. */
    static String until(long due) {
        long days = Math.round((StudyStore.day(due, 0) - StudyStore.day(System.currentTimeMillis(), 0)) / 86_400_000d);
        return days <= 0 ? null : days < 31 ? days + "d" : days < 365 ? Math.round(days / 30.44) + "mo" : Math.round(days / 365.25) + "y";
    }
    /** Reviews on each of the last seven days, newest last. */
    static final class Progress {
        int cards, due, learned, streak, kept = -1;
        /** Reviews waiting on each of the next seven days; today includes what was missed. */
        final int[] coming = new int[7];
        final int[] days = new int[7];
    }
    static View progress(Context context, UiTheme theme, Progress progress) {
        ToolScreenStyle ui = new ToolScreenStyle(context, theme);
        LinearLayout page = ui.column();
        int[] icons = {R.drawable.ic_alarm, R.drawable.ic_type_book, R.drawable.ic_check, R.drawable.ic_history};
        int[] names = {R.string.progress_streak, R.string.progress_cards, R.string.progress_learned, R.string.progress_due};
        int[] values = {progress.streak, progress.cards, progress.learned, progress.due};
        for (int i = 0; i < 4; i += 2) {
            LinearLayout pair = ui.row();
            for (int j = i; j < i + 2; j++) {
                LinearLayout card = ui.column();
                card.setBackground(AppSheet.shape(IconShape.card(theme, IconShape.tone(context, icons[j])), ui.dp(26)));
                ui.inset(card, 16, 16);
                android.widget.ImageView mark = new android.widget.ImageView(context);
                mark.setImageDrawable(IconShape.of(context, theme, icons[j], 40));
                card.addView(mark, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
                ui.add(card, ui.title(NumberFormat.getIntegerInstance().format(values[j]), 30), 10);
                ui.add(card, ui.text(context.getString(names[j]), 13, theme.muted), 0);
                ui.weight(pair, card);
            }
            ui.add(page, pair, 8);
        }
        LinearLayout week = ui.column();
        week.setBackground(ui.panel());
        ui.inset(week, 18, 18);
        week.addView(ui.title(context.getString(R.string.progress_week), 15));
        week.addView(new Week(context, theme, progress.days, false), new LinearLayout.LayoutParams(-1, ui.dp(150)));
        ui.add(page, week, 8);
        LinearLayout next = ui.column();
        next.setBackground(ui.panel());
        ui.inset(next, 18, 18);
        next.addView(ui.title(context.getString(R.string.progress_next_week), 15));
        next.addView(new Week(context, theme, progress.coming, true), new LinearLayout.LayoutParams(-1, ui.dp(150)));
        ui.add(page, next, 8);
        if (progress.kept >= 0) ui.add(page, ui.notice(context.getString(R.string.progress_kept, progress.kept), context.getString(R.string.progress_kept_detail)), 8);
        return page;
    }
    private static final class Week extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] days;
        private final String[] names = new String[7];
        private final int bar, quiet, ink, muted;
        private float grown = 1;
        Week(Context context, UiTheme theme, int[] days, boolean ahead) {
            super(context);
            this.days = days;
            bar = IconShape.solid(theme, ahead ? IconShape.GREEN : IconShape.BLUE); quiet = theme.expressive ? theme.container : theme.line; ink = theme.ink; muted = theme.muted;
            paint.setTypeface(context.getResources().getFont(R.font.inter_medium));
            java.util.Calendar day = java.util.Calendar.getInstance();
            if (!ahead) day.add(java.util.Calendar.DAY_OF_YEAR, -6);
            java.text.SimpleDateFormat name = new java.text.SimpleDateFormat("EEEEE", java.util.Locale.getDefault());
            StringBuilder said = new StringBuilder();
            for (int i = 0; i < 7; i++) {
                names[i] = name.format(day.getTime());
                said.append(new java.text.SimpleDateFormat("EEEE", java.util.Locale.getDefault()).format(day.getTime())).append(": ").append(days[i]).append(". ");
                day.add(java.util.Calendar.DAY_OF_YEAR, 1);
            }
            setContentDescription(said);
            if (!ValueAnimator.areAnimatorsEnabled()) return;
            ValueAnimator grow = ValueAnimator.ofFloat(0, 1);
            grow.setDuration(520);
            grow.setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f));
            grow.addUpdateListener(frame -> { grown = (float) frame.getAnimatedValue(); invalidate(); });
            grow.start();
        }
        @Override protected void onDraw(Canvas canvas) {
            float density = getResources().getDisplayMetrics().density, slot = getWidth() / 7f, wide = Math.min(slot * .5f, 26 * density);
            float top = 26 * density, floor = getHeight() - 24 * density;
            int most = 1;
            for (int day : days) most = Math.max(most, day);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTextSize(12 * getResources().getDisplayMetrics().scaledDensity);
            for (int i = 0; i < 7; i++) {
                float x = slot * ((getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 6 - i : i) + .5f);
                float high = days[i] == 0 ? 4 * density : Math.max(4 * density, (floor - top) * days[i] / most * grown);
                float round = Math.min(4 * density, high / 2);
                paint.setColor(days[i] == 0 ? quiet : bar);
                canvas.drawRoundRect(x - wide / 2, floor - high, x + wide / 2, floor, round, round, paint);
                paint.setColor(muted);
                canvas.drawText(names[i], x, getHeight() - 4 * density, paint);
                if (days[i] == 0) continue;
                paint.setColor(ink);
                canvas.drawText(NumberFormat.getIntegerInstance().format(days[i]), x, floor - high - 6 * density, paint);
            }
        }
    }

    /** Counts down on a ring. The end time is saved, so leaving the screen does not stop it. */
    @SuppressLint("ViewConstructor")
    static final class Focus extends LinearLayout {
        private static final String END = "studyFocusEnd", LENGTH = "studyFocusMinutes";
        private final SharedPreferences prefs;
        private final UiTheme theme;
        private final Ring ring;
        private final TextView time;
        private final LinearLayout lengths;
        private final Runnable changed, tick = this::tick;
        private final ToolScreenStyle ui;

        Focus(Context context, UiTheme theme, SharedPreferences prefs, Runnable changed) {
            super(context);
            this.theme = theme; this.prefs = prefs; this.changed = changed;
            ui = new ToolScreenStyle(context, theme);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            android.widget.FrameLayout dial = new android.widget.FrameLayout(context);
            ring = new Ring(context, theme);
            dial.addView(ring, new android.widget.FrameLayout.LayoutParams(-1, -1));
            time = ui.title("", 52);
            time.setTypeface(getResources().getFont(R.font.inter_semibold));
            time.setFontFeatureSettings("tnum");
            time.setGravity(Gravity.CENTER);
            dial.addView(time, new android.widget.FrameLayout.LayoutParams(-1, -1));
            int wide = ui.dp(Math.min(264, Math.max(170, getResources().getConfiguration().screenHeightDp - 320)));
            LayoutParams place = new LayoutParams(wide, wide);
            place.topMargin = ui.dp(20);
            addView(dial, place);
            lengths = ui.row();
            LayoutParams under = new LayoutParams(-1, -2);
            under.topMargin = ui.dp(28);
            addView(lengths, under);
            for (int minutes : new int[]{15, 25, 45, 60}) {
                android.widget.Button choice = ui.button(getContext().getString(R.string.focus_minutes, minutes), minutes == length(), () -> {
                    prefs.edit().putInt(LENGTH, minutes).apply();
                    changed.run();
                });
                ui.weight(lengths, choice);
            }
            tick();
        }
        private int length() { return prefs.getInt(LENGTH, 25); }
        boolean running() { return prefs.getLong(END, 0) > System.currentTimeMillis(); }
        void toggle() {
            if (running()) prefs.edit().remove(END).apply();
            else prefs.edit().putLong(END, System.currentTimeMillis() + length() * 60_000L).apply();
            changed.run();
        }
        private void tick() {
            removeCallbacks(tick);
            long end = prefs.getLong(END, 0), left = end - System.currentTimeMillis();
            boolean running = left > 0;
            if (end != 0 && !running) {
                prefs.edit().remove(END).apply();
                TouchFeedback.play(this, TouchFeedback.Cue.DONE);
                changed.run();
                return;
            }
            long shown = running ? left : length() * 60_000L;
            time.setText(android.text.format.DateUtils.formatElapsedTime((shown + 999) / 1000));
            ring.set(running ? left / (length() * 60_000f) : 1, running);
            lengths.setVisibility(running ? INVISIBLE : VISIBLE);
            setKeepScreenOn(running);
            if (running) postDelayed(tick, 250);
        }
        @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); post(tick); }
        @Override protected void onDetachedFromWindow() { removeCallbacks(tick); super.onDetachedFromWindow(); }
    }
    private static final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int track, on;
        private float part = 1;
        Ring(Context context, UiTheme theme) {
            super(context);
            track = theme.expressive ? theme.container : theme.line; on = IconShape.solid(theme, IconShape.GREEN);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        void set(float value, boolean running) { part = running ? Math.max(0, Math.min(1, value)) : 1; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            float stroke = 16 * getResources().getDisplayMetrics().density, edge = stroke / 2 + 1;
            paint.setStrokeWidth(stroke);
            paint.setColor(track);
            canvas.drawOval(edge, edge, getWidth() - edge, getHeight() - edge, paint);
            paint.setColor(on);
            canvas.drawArc(edge, edge, getWidth() - edge, getHeight() - edge, -90, 360 * part, false, paint);
        }
    }

    /** Lines like "word - meaning", "word: meaning" or two columns copied from a table. */
    static List<StudyText.Card> parse(String text) throws java.io.IOException {
        List<StudyText.Card> cards = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.trim().isEmpty()) continue;
            String[] sides = null;
            for (String mark : new String[]{"\t", " = ", " - ", " \u2013 ", " \u2014 ", ": ", ";"}) {
                int cut = line.indexOf(mark);
                if (cut <= 0 || cut + mark.length() >= line.length()) continue;
                sides = new String[]{line.substring(0, cut).trim(), line.substring(cut + mark.length()).trim()};
                break;
            }
            if (sides != null && !sides[0].isEmpty() && !sides[1].isEmpty()) cards.add(new StudyText.Card(sides[0], sides[1]));
        }
        return cards;
    }
    private StudyExtras() {}
}
