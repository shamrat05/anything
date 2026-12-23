package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Notes and checklists. Saved while you write, as files that can be opened anywhere. */
public final class NotesActivity extends Activity {
    private static final String OPEN = "note_to_open", NEW = "note_new";
    private static final int[] COLORS = {IconShape.BLUE, IconShape.GREEN, IconShape.AMBER, IconShape.PINK, IconShape.VIOLET, IconShape.TEAL};
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private ToolScreenStyle ui;
    private NoteStore store;
    private LinearLayout root, body, chips, left, right;
    private HorizontalScrollView chipStrip;
    private ScrollView scroll;
    private TextView title;
    private ToolDock dock;
    private EditText search, name;
    private NoteEditor editor;
    private TextView place;
    private List<NoteStore.Note> notes = new ArrayList<>();
    private String notebook = "", wanted = "";
    private boolean bin, tasksOnly, fresh, dirty, started;
    private File open;
    private android.window.OnBackInvokedCallback backCallback;
    private final Runnable autosave = this::save;

    static Intent home(Context context) { return new Intent(context, NotesActivity.class); }
    static Intent note(Context context, File file) { return home(context).putExtra(OPEN, file.getPath()); }
    /** With a checklist, the first line is already a box to fill in. */
    static Intent create(Context context, boolean checklist) { return home(context).putExtra(NEW, checklist ? 2 : 1); }

    @Override protected void onCreate(Bundle state) {
        theme = UiTheme.apply(this);
        super.onCreate(state);
        theme.bars(this);
        store = new NoteStore(this);
        ui = new ToolScreenStyle(this, theme);
        root = ui.column();
        root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(), insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        title = ui.title("", 20);
        ui.header(root, ui.back(this::goBack), title);
        body = ui.column();
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        dock = new ToolDock(this, theme);
        root.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        String asked = state != null ? state.getString(OPEN) : getIntent().getStringExtra(OPEN);
        int making = state == null ? getIntent().getIntExtra(NEW, 0) : 0;
        if (!ToolOutput.available(this)) {
            title.setText(R.string.notes_title);
            ui.add(body, ui.hero(R.drawable.ic_note, ui.title(getString(R.string.pdf_needs_access), 20), ui.text("", 14, theme.muted)), 40);
        } else if (making > 0) write(null, making == 2);
        else if (asked != null) openFile(new File(asked));
        else showList();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (open != null) state.putString(OPEN, open.getPath());
    }

    // ---- list

    private void showList() {
        open = null; editor = null;
        hideKeyboard();
        body.removeAllViews();
        title.setText(bin ? R.string.notes_deleted : R.string.notes_title);
        search = new Controls.Field(this);
        search.setHint(R.string.notes_search);
        search.setText(wanted);
        search.setSingleLine();
        search.setTextSize(16);
        search.setTextColor(theme.ink);
        search.setHintTextColor(theme.muted);
        search.setBackground(AppSheet.shape(theme.card, dp(26)));
        search.setPaddingRelative(dp(18), 0, dp(18), 0);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { wanted = s.toString().trim().toLowerCase(Locale.getDefault()); fill(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(-1, dp(52));
        bar.setMargins(dp(16), dp(6), dp(16), 0);
        body.addView(search, bar);
        chipStrip = new HorizontalScrollView(this);
        chipStrip.setHorizontalScrollBarEnabled(false);
        chipStrip.setClipToPadding(false);
        chipStrip.setPadding(dp(16), dp(10), dp(16), dp(4));
        chips = ui.row();
        chipStrip.addView(chips);
        body.addView(chipStrip);
        scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout columns = new LinearLayout(this);
        columns.setPadding(dp(12), dp(4), dp(12), dp(12));
        left = ui.column(); right = ui.column();
        columns.addView(left, new LinearLayout.LayoutParams(0, -2, 1));
        columns.addView(right, new LinearLayout.LayoutParams(0, -2, 1));
        scroll.addView(columns);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        listDock();
        load();
    }
    private void listDock() {
        List<ToolDock.Item> steps = new ArrayList<>();
        steps.add(new ToolDock.Item(R.drawable.ic_note, getString(R.string.notes_title), !bin && !tasksOnly, () -> { bin = tasksOnly = false; showList(); }));
        steps.add(new ToolDock.Item(R.drawable.ic_check, getString(R.string.notes_tasks), tasksOnly && !bin, () -> { bin = false; tasksOnly = true; showList(); }));
        steps.add(new ToolDock.Item(R.drawable.ic_select, getString(R.string.notes_checklist), () -> { bin = false; write(null, true); }));
        steps.add(new ToolDock.Item(R.drawable.ic_delete, getString(R.string.notes_deleted), bin, () -> { bin = true; tasksOnly = false; showList(); }));
        dock.show(new ToolDock.Item(R.drawable.ic_pencil, getString(R.string.notes_new), () -> { bin = false; write(null, false); }), steps);
    }
    private void load() {
        boolean deleted = bin;
        worker.execute(() -> {
            List<NoteStore.Note> next = deleted ? store.deleted() : store.list();
            List<String> books = store.notebooks();
            runOnUiThread(() -> { if (!isDestroyed() && open == null && editor == null && bin == deleted) { notes = next; books(books); fill(); } });
        });
    }
    private void books(List<String> books) {
        chipStrip.setVisibility(bin ? View.GONE : View.VISIBLE);
        chips.removeAllViews();
        if (!notebook.isEmpty() && !books.contains(notebook)) notebook = "";
        chip(getString(R.string.notes_all), notebook.isEmpty(), () -> { notebook = ""; books(books); fill(); });
        for (String book : books) chip(book, notebook.equals(book), () -> { notebook = book; books(books); fill(); });
        chip("+ " + getString(R.string.notes_notebook), false, () -> askNotebook(made -> { notebook = made; load(); }));
    }
    private void chip(String label, boolean on, Runnable action) {
        TextView chip = ui.text(label, 14, on ? theme.keyActionInk() : theme.ink);
        chip.setTypeface(getResources().getFont(R.font.inter_medium));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(16), 0, dp(16), 0);
        chip.setBackground(AppSheet.shape(on ? theme.keyActionFill() : theme.card, dp(20)));
        chip.setSelected(on);
        chip.setFocusable(true);
        IconShape.springy(chip);
        chip.setOnClickListener(v -> { TouchFeedback.play(v, TouchFeedback.Cue.TAP); action.run(); });
        LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-2, dp(40));
        at.setMarginEnd(dp(8));
        chips.addView(chip, at);
    }
    private void fill() {
        if (left == null) return;
        left.removeAllViews(); right.removeAllViews();
        int[] tall = {0, 0};
        int shown = 0;
        for (NoteStore.Note note : notes) {
            if (!bin && !notebook.isEmpty() && !note.notebook.equals(notebook)) continue;
            if (tasksOnly && !bin && !note.text.contains(NoteEditor.TASK)) continue;
            if (!wanted.isEmpty() && !(note.title + "\n" + note.text).toLowerCase(Locale.getDefault()).contains(wanted)) continue;
            View card = card(note);
            LinearLayout.LayoutParams at = new LinearLayout.LayoutParams(-1, -2);
            at.setMargins(dp(4), dp(4), dp(4), dp(4));
            // Each card goes under the shorter column.
            int size = 3 + Math.min(9, note.text.split("\n", 10).length + note.text.length() / 60), into = tall[0] <= tall[1] ? 0 : 1;
            tall[into] += size;
            (into == 0 ? left : right).addView(card, at);
            shown++;
        }
        boolean nothing = shown == 0;
        View old = scroll.findViewWithTag("empty");
        if (old != null) ((LinearLayout) old.getParent()).removeView(old);
        if (!nothing) { right.setVisibility(View.VISIBLE); return; }
        right.setVisibility(View.GONE);
        LinearLayout empty = ui.hero(wanted.isEmpty() ? bin ? R.drawable.ic_delete : R.drawable.ic_note : R.drawable.ic_search,
                ui.title(getString(!wanted.isEmpty() ? R.string.notes_none_found : bin ? R.string.notes_none_deleted : tasksOnly ? R.string.notes_none_tasks : R.string.notes_none), 20),
                ui.text(wanted.isEmpty() && !bin ? "Documents/Notes" : "", 14, theme.muted));
        empty.setTag("empty");
        ui.add(left, empty, 0);
    }
    private View card(NoteStore.Note note) {
        LinearLayout card = ui.column();
        ui.inset(card, 16, 14);
        card.setBackground(AppSheet.shape(note.color < 0 ? theme.card : IconShape.card(theme, note.color), dp(24)));
        if (!note.untitled()) {
            TextView name = ui.title(note.title, 16);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(name);
        }
        String[] lines = note.text.trim().split("\n", 11);
        StringBuilder start = new StringBuilder();
        for (int i = 0; i < Math.min(10, lines.length); i++) start.append(i == 0 ? "" : "\n").append(lines[i], 0, Math.min(160, lines[i].length()));
        if (start.length() > 0) {
            SpannableString text = new SpannableString(start);
            NoteEditor.style(text, theme, getResources().getDisplayMetrics().density * .82f, false);
            TextView words = ui.text(text, 14, note.untitled() ? theme.ink : theme.muted);
            words.setMaxLines(10);
            words.setEllipsize(TextUtils.TruncateAt.END);
            words.setLineSpacing(dp(2), 1);
            ui.add(card, words, 6);
        }
        LinearLayout foot = ui.row();
        TextView when = ui.text(MainActivity.ago(this, note.time), 12, theme.muted);
        when.setSingleLine();
        foot.addView(when, new LinearLayout.LayoutParams(0, -2, 1));
        if (note.pinned) foot.addView(ui.shape(IconShape.of(this, theme, R.drawable.ic_bookmark, 22)), new LinearLayout.LayoutParams(dp(22), dp(22)));
        ui.add(card, foot, 10);
        card.setFocusable(true);
        IconShape.springy(card);
        card.setContentDescription(note.untitled() ? start : note.title);
        card.setOnClickListener(v -> { TouchFeedback.play(v, TouchFeedback.Cue.TAP); if (bin) menu(note); else openFile(note.file); });
        card.setOnLongClickListener(v -> { menu(note); return true; });
        return card;
    }

    private void menu(NoteStore.Note note) {
        AppSheet sheet = new AppSheet(this, note.untitled() ? getString(R.string.notes_note) : note.title);
        if (bin) {
            ui.add(sheet.content, ui.row(R.drawable.ic_history, getString(R.string.notes_restore), null, () -> { sheet.dismiss(); change(() -> store.restore(note.file)); }), 0);
            ui.add(sheet.content, ui.row(R.drawable.ic_delete, getString(R.string.notes_erase), null, () -> { sheet.dismiss(); change(() -> store.erase(note.file)); }), 6);
        } else {
            ui.add(sheet.content, colors(note.color, tone -> { sheet.dismiss(); change(() -> store.color(note.file, tone)); }), 0);
            ui.add(sheet.content, ui.row(R.drawable.ic_bookmark, getString(note.pinned ? R.string.notes_unpin : R.string.notes_pin), null, () -> { sheet.dismiss(); change(() -> store.pin(note.file, !note.pinned)); }), 10);
            ui.add(sheet.content, ui.row(R.drawable.ic_folder, getString(R.string.notes_move), note.notebook, () -> { sheet.dismiss(); chooseBook(note.notebook, book -> change(() -> store.move(note.file, book))); }), 6);
            ui.add(sheet.content, ui.row(R.drawable.ic_share, getString(R.string.notes_share), null, () -> { sheet.dismiss(); share(note.untitled() ? "" : note.title, note.text); }), 6);
            ui.add(sheet.content, ui.row(R.drawable.ic_open_full, getString(R.string.tool_show_folder), null, () -> { sheet.dismiss(); startActivity(MainActivity.folderIntent(this, note.file.getParent())); }), 6);
            ui.add(sheet.content, ui.row(R.drawable.ic_delete, getString(R.string.menu_delete), null, () -> { sheet.dismiss(); change(() -> store.delete(note.file)); }), 6);
        }
        sheet.show();
    }
    private interface Change { void make() throws Exception; }
    private void change(Change change) {
        worker.execute(() -> {
            try { change.make(); }
            catch (Exception failed) { runOnUiThread(() -> say(getString(R.string.pdf_save_failed))); }
            runOnUiThread(() -> { if (!isDestroyed() && editor == null) load(); });
        });
    }
    private View colors(int current, java.util.function.IntConsumer chosen) {
        LinearLayout row = ui.row();
        for (int i = -1; i < COLORS.length; i++) {
            int tone = i < 0 ? -1 : COLORS[i];
            android.graphics.drawable.GradientDrawable dot = AppSheet.shape(tone < 0 ? theme.card : IconShape.container(theme, tone), dp(20));
            if (tone == current) dot.setStroke(dp(3), theme.accent);
            else if (tone < 0) dot.setStroke(dp(2), theme.line);
            View view = new View(this);
            view.setBackground(new android.graphics.drawable.InsetDrawable(dot, dp(4)));
            view.setFocusable(true);
            view.setSelected(tone == current);
            view.setContentDescription(getString(R.string.notes_color, i + 2));
            IconShape.springy(view);
            view.setOnClickListener(v -> { TouchFeedback.play(v, TouchFeedback.Cue.TAP); chosen.accept(tone); });
            row.addView(view, new LinearLayout.LayoutParams(0, dp(48), 1));
        }
        return row;
    }
    private void chooseBook(String current, java.util.function.Consumer<String> chosen) {
        AppSheet sheet = new AppSheet(this, getString(R.string.notes_move));
        List<String> books = store.notebooks();
        ui.add(sheet.content, ui.row(current.isEmpty() ? R.drawable.ic_check : R.drawable.ic_folder, "Notes", null, () -> { sheet.dismiss(); chosen.accept(""); }), 0);
        for (String book : books) ui.add(sheet.content, ui.row(book.equals(current) ? R.drawable.ic_check : R.drawable.ic_folder, book, null, () -> { sheet.dismiss(); chosen.accept(book); }), 6);
        ui.add(sheet.content, ui.row(R.drawable.ic_new_folder, getString(R.string.notes_notebook), null, () -> { sheet.dismiss(); askNotebook(chosen); }), 6);
        sheet.show();
    }
    private void askNotebook(java.util.function.Consumer<String> made) {
        AppSheet sheet = new AppSheet(this, getString(R.string.notes_notebook));
        EditText field = new Controls.Field(this);
        field.setSingleLine();
        field.setHint(R.string.notes_notebook_name);
        field.setTextColor(theme.ink);
        field.setHintTextColor(theme.muted);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setBackground(AppSheet.shape(theme.card, dp(24)));
        field.setPadding(dp(18), 0, dp(18), 0);
        sheet.content.addView(field, new LinearLayout.LayoutParams(-1, dp(54)));
        sheet.action(getString(R.string.study_cancel), false, false, null);
        sheet.action(getString(R.string.study_create), true, false, () -> {
            String value = field.getText().toString().trim();
            if (store.addNotebook(value)) made.accept(store.notebooks().stream().filter(book -> book.equalsIgnoreCase(value)).findFirst().orElse(""));
            else say(getString(R.string.notes_notebook_failed));
        });
        sheet.show();
        field.requestFocus();
    }

    // ---- writing

    private void openFile(File file) {
        worker.execute(() -> {
            String text = null;
            try { if (file.length() <= NoteStore.MAX_BYTES) text = NoteStore.text(file); } catch (java.io.IOException gone) { /* Said below. */ }
            String found = text;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                if (found == null) { say(getString(R.string.notes_gone)); showList(); return; }
                write(file, false);
                editor.open(found);
                dirty = false;
                steps();
            });
        });
    }
    private void write(File file, boolean checklist) {
        fresh = file == null;
        open = fresh ? store.create(notebook) : file;
        dirty = false;
        body.removeAllViews();
        title.setText("");
        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        LinearLayout sheet = ui.column();
        ui.inset(sheet, 22, 4);
        String now = ToolOutput.base(open.getName());
        name = new Controls.Field(this);
        name.setBackground(null);
        name.setPadding(0, dp(8), 0, dp(4));
        name.setHint(R.string.notes_name);
        name.setText(new NoteStore.Note(open, "", "", false, -1).untitled() ? "" : now);
        name.setTextSize(26);
        name.setTypeface(getResources().getFont(R.font.inter_semibold));
        name.setTextColor(theme.ink);
        name.setHintTextColor(theme.muted);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_NEXT);
        name.setSaveEnabled(false);
        sheet.addView(name, new LinearLayout.LayoutParams(-1, -2));
        place = ui.text("", 13, theme.muted);
        place.setPadding(0, dp(4), 0, dp(10));
        place.setFocusable(true);
        place.setOnClickListener(v -> chooseBook(bookOf(open), book -> { flush(); moveOpen(book); }));
        showPlace();
        sheet.addView(place, new LinearLayout.LayoutParams(-2, -2));
        editor = new NoteEditor(this, theme) ;
        editor.setHint(R.string.notes_write);
        editor.setPadding(0, 0, 0, dp(80));
        editor.setMinHeight(dp(300));
        sheet.addView(editor, new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(sheet, new ScrollView.LayoutParams(-1, -1));
        body.addView(page, new LinearLayout.LayoutParams(-1, -1));
        if (checklist) editor.open(NoteEditor.TASK);
        editor.onChanged(() -> { later(); steps(); });
        name.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { later(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        steps();
        if (!fresh) return;
        editor.requestFocus();
        editor.setSelection(editor.length());
        editor.postDelayed(() -> { InputMethodManager keyboard = getSystemService(InputMethodManager.class); if (editor != null && keyboard != null) keyboard.showSoftInput(editor, 0); }, 250);
    }
    private String bookOf(File file) { return file.getParentFile().equals(NoteStore.folder()) ? "" : file.getParentFile().getName(); }
    private void showPlace() { String book = bookOf(open); place.setText(getString(R.string.notes_place, "Notes" + (book.isEmpty() ? "" : " / " + book))); }

    private void steps() {
        NoteEditor text = editor;
        List<ToolDock.Item> steps = new ArrayList<>();
        steps.add(new ToolDock.Item(R.drawable.ic_select, getString(R.string.notes_checklist), text.lineIs(NoteEditor.TASK), () -> text.line(NoteEditor.TASK)));
        steps.add(new ToolDock.Item(R.drawable.ic_edit_text, getString(R.string.pdf_step_heading), text.lineMark().startsWith("#"), text::heading));
        steps.add(new ToolDock.Item(R.drawable.ic_bold, getString(R.string.notes_bold), () -> text.mark("**")));
        steps.add(new ToolDock.Item(R.drawable.ic_list, getString(R.string.notes_list), text.lineIs(NoteEditor.LIST), () -> text.line(NoteEditor.LIST)));
        if (text.canUndo()) steps.add(new ToolDock.Item(R.drawable.ic_undo, getString(R.string.study_dock_undo), text::undo));
        if (text.canRedo()) steps.add(new ToolDock.Item(R.drawable.ic_redo, getString(R.string.notes_redo), text::redo));
        steps.add(new ToolDock.Item(R.drawable.ic_italic, getString(R.string.notes_italic), () -> text.mark("*")));
        steps.add(new ToolDock.Item(R.drawable.ic_strike, getString(R.string.notes_strike), () -> text.mark("~~")));
        steps.add(new ToolDock.Item(R.drawable.ic_sort, getString(R.string.notes_numbers), text.lineIs("1. "), () -> text.line("1. ")));
        steps.add(new ToolDock.Item(R.drawable.ic_message, getString(R.string.notes_quote), text.lineIs(NoteEditor.QUOTE), () -> text.line(NoteEditor.QUOTE)));
        steps.add(new ToolDock.Item(R.drawable.ic_alarm, getString(R.string.notes_remind), this::remind));
        steps.add(new ToolDock.Item(R.drawable.ic_share, getString(R.string.notes_share), () -> share(name.getText().toString(), text.getText().toString())));
        dock.show(new ToolDock.Item(R.drawable.ic_check, getString(R.string.notes_done), this::goBack), steps);
    }
    private void later() { dirty = true; root.removeCallbacks(autosave); root.postDelayed(autosave, 900); }
    /** Runs in order on one thread, so the newest text always wins. */
    private void save() {
        root.removeCallbacks(autosave);
        if (editor == null || !dirty) return;
        dirty = false;
        String text = editor.getText().toString(), wantedName = name.getText().toString();
        boolean nothing = text.replace(NoteEditor.TASK, "").trim().isEmpty() && wantedName.trim().isEmpty();
        File file = open;
        if (fresh && nothing) return;
        fresh = false;
        worker.execute(() -> {
            File from = current == null || !file.equals(first) ? file : current;
            first = file;
            try {
                store.save(from, text);
                current = wantedName.trim().isEmpty() ? from : store.rename(from, wantedName);
            } catch (Exception failed) {
                current = from;
                runOnUiThread(() -> { dirty = true; say(getString(R.string.notes_not_saved)); });
            }
        });
    }
    /** Only used on the worker: where the open note is after its title changed the file's name. */
    private File first, current;
    private void flush() { save(); }
    private void moveOpen(String book) {
        File file = open;
        worker.execute(() -> {
            File from = current != null && file.equals(first) ? current : file, to;
            try { to = from.exists() ? store.move(from, book) : store.create(book); }
            catch (Exception failed) { runOnUiThread(() -> say(getString(R.string.pdf_save_failed))); return; }
            first = current = to;
            runOnUiThread(() -> { if (!isDestroyed() && editor != null) { open = to; showPlace(); } });
        });
    }
    private void remind() {
        String label = name.getText().toString().trim();
        String text = editor.getText().toString().trim();
        if (label.isEmpty() && text.isEmpty()) return;
        save();
        String first = label.isEmpty() ? text.split("\n", 2)[0].replaceFirst(NoteEditor.LINE.pattern(), "") : label;
        // The file is known once the note was written, which happens beside the screen.
        worker.execute(() -> { File kept = open == null ? null : current != null && open.equals(first) ? current : open; runOnUiThread(() -> {
            if (isDestroyed()) return;
            Reminders.Item plan = null;
            if (kept != null) for (Reminders.Item each : Reminders.list(this)) if (!each.done && each.note.equals(kept.getPath())) plan = each;
            if (plan == null) {
                // A time in the note itself is the first suggestion.
                plan = PlanSheet.draft(SmartText.read(first + "\n" + text, System.currentTimeMillis()), false);
                plan.title = first; plan.meeting = false; plan.before = 0;
                if (kept != null) plan.note = kept.getPath();
            }
            PlanSheet.show(this, plan, saved -> {});
        }); });
    }
    private void share(String label, String text) {
        try {
            startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, label)
                    .putExtra(Intent.EXTRA_TEXT, label.isEmpty() ? text : label + "\n\n" + text), null));
        } catch (RuntimeException tooLong) { say(getString(R.string.pdf_save_failed)); }
    }

    private void goBack() {
        if (editor != null) { save(); showList(); return; }
        if (bin || tasksOnly || !wanted.isEmpty() || !notebook.isEmpty()) { bin = tasksOnly = false; wanted = notebook = ""; showList(); return; }
        finish();
    }
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() { goBack(); }
    @Override protected void onStart() {
        super.onStart();
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::goBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        // Files may have been changed elsewhere in the meantime.
        if (started && editor == null && left != null) load();
        started = true;
    }
    @Override protected void onStop() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) { getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback); backCallback = null; }
        save();
        super.onStop();
    }
    @Override protected void onDestroy() { root.removeCallbacks(autosave); worker.shutdown(); super.onDestroy(); }
    private void hideKeyboard() {
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(root.getWindowToken(), 0);
    }
    private void say(String words) { if (!isDestroyed()) Toast.makeText(this, words, Toast.LENGTH_SHORT).show(); }
    private int dp(int value) { return ui.dp(value); }
}
