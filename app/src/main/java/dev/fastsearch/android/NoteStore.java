package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.text.TextUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Every note is a text file in Documents/Notes. A folder in there is a notebook. The phone is the only place they are kept. */
final class NoteStore {
    static final int MAX_BYTES = 1024 * 1024;
    private static final String PINNED = "notesPinned", COLOR = "noteColor:", TODO = "To-do";
    static final class Note {
        final File file;
        final String title, text, notebook;
        final long time;
        final boolean pinned;
        final int color;
        Note(File file, String text, String notebook, boolean pinned, int color) {
            this.file = file; this.text = text; this.notebook = notebook; this.pinned = pinned; this.color = color;
            title = ToolOutput.base(file.getName());
            time = file.lastModified();
        }
        /** The date is only a file name; nobody chose it as a title. */
        boolean untitled() { return title.matches("Note \\d{4}-\\d\\d-\\d\\d \\d\\d-\\d\\d-\\d\\d.*"); }
    }
    static final class Task {
        final File file;
        final String text;
        final int line;
        Task(File file, String text, int line) { this.file = file; this.text = text; this.line = line; }
    }

    private final Context context;
    private final SharedPreferences prefs;
    NoteStore(Context context) {
        this.context = context.getApplicationContext();
        prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE);
    }

    static File folder() { return new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Notes"); }
    private File bin() { return new File(context.getFilesDir(), "deleted-notes"); }

    List<Note> list() {
        bringOldNote();
        List<Note> notes = new ArrayList<>();
        Set<String> pinned = prefs.getStringSet(PINNED, Collections.emptySet());
        read(folder(), "", pinned, notes);
        for (String book : notebooks()) read(new File(folder(), book), book, pinned, notes);
        notes.sort((a, b) -> a.pinned != b.pinned ? a.pinned ? -1 : 1 : Long.compare(b.time, a.time));
        return notes;
    }
    List<Note> deleted() {
        List<Note> notes = new ArrayList<>();
        read(bin(), "", Collections.emptySet(), notes);
        notes.sort((a, b) -> Long.compare(b.time, a.time));
        return notes;
    }
    private void read(File folder, String book, Set<String> pinned, List<Note> into) {
        File[] files = folder.listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (!file.isFile() || name.startsWith(".") || !name.endsWith(".md") && !name.endsWith(".txt") || file.length() > MAX_BYTES) continue;
            try { into.add(new Note(file, text(file), book, pinned.contains(file.getPath()), prefs.getInt(COLOR + file.getPath(), -1))); }
            catch (IOException unreadable) { /* Someone else's file, or gone meanwhile. */ }
        }
    }
    List<String> notebooks() {
        List<String> books = new ArrayList<>();
        File[] files = folder().listFiles();
        if (files != null) for (File file : files) if (file.isDirectory() && !file.getName().startsWith(".")) books.add(file.getName());
        books.sort(String.CASE_INSENSITIVE_ORDER);
        return books;
    }
    boolean addNotebook(String name) {
        name = clean(name);
        return !name.isEmpty() && new File(folder(), name).mkdirs();
    }
    static String text(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    File create(String notebook) {
        String name = "Note " + new java.text.SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.ROOT).format(new java.util.Date());
        return free(notebook.isEmpty() ? folder() : new File(folder(), notebook), name, ".md");
    }
    /** Written beside the old file first, so a full phone or a flat battery never leaves half a note. */
    void save(File file, String text) throws IOException {
        Files.createDirectories(file.getParentFile().toPath());
        Path part = new File(file.getParentFile(), "." + file.getName() + ".part").toPath();
        try {
            Files.write(part, text.getBytes(StandardCharsets.UTF_8));
            try { Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException plain) { Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(part); }
        scan(file);
    }
    /** Pin and colour go with the note. Returns where it is now. */
    File rename(File file, String title) throws IOException {
        title = clean(title);
        if (title.isEmpty() || title.equals(ToolOutput.base(file.getName()))) return file;
        return carry(file, free(file.getParentFile(), title, extension(file)));
    }
    File move(File file, String notebook) throws IOException {
        File to = notebook.isEmpty() ? folder() : new File(folder(), notebook);
        return to.equals(file.getParentFile()) ? file : carry(file, free(to, ToolOutput.base(file.getName()), extension(file)));
    }
    File delete(File file) throws IOException { return carry(file, free(bin(), ToolOutput.base(file.getName()), extension(file))); }
    File restore(File file) throws IOException { return carry(file, free(folder(), ToolOutput.base(file.getName()), extension(file))); }
    void erase(File file) throws IOException { Files.deleteIfExists(file.toPath()); prefs.edit().remove(COLOR + file.getPath()).apply(); }

    private File carry(File from, File to) throws IOException {
        Files.createDirectories(to.getParentFile().toPath());
        long time = from.lastModified();
        Files.move(from.toPath(), to.toPath());
        to.setLastModified(time);
        boolean pinned = prefs.getStringSet(PINNED, Collections.emptySet()).contains(from.getPath());
        int color = prefs.getInt(COLOR + from.getPath(), -1);
        pin(from, false); color(from, -1);
        pin(to, pinned); color(to, color);
        scan(from); scan(to);
        Reminders.carried(context, from, to);
        return to;
    }
    void pin(File file, boolean on) {
        Set<String> next = new HashSet<>(prefs.getStringSet(PINNED, Collections.emptySet()));
        if (on ? next.add(file.getPath()) : next.remove(file.getPath())) prefs.edit().putStringSet(PINNED, next).apply();
    }
    void color(File file, int color) {
        if (color < 0) prefs.edit().remove(COLOR + file.getPath()).apply();
        else prefs.edit().putInt(COLOR + file.getPath(), color).apply();
    }

    /** What is still open in all notes, the newest note first. */
    static List<Task> tasks(List<Note> notes, int most) {
        List<Task> open = new ArrayList<>();
        for (Note note : notes) {
            String[] lines = note.text.split("\n", -1);
            for (int i = 0; i < lines.length && open.size() < most; i++)
                if (lines[i].startsWith(NoteEditor.TASK) && lines[i].length() > NoteEditor.TASK.length()) open.add(new Task(note.file, lines[i].substring(NoteEditor.TASK.length()), i));
        }
        return open;
    }
    /** False when the line is not there any more. */
    boolean tick(Task task, boolean done) throws IOException {
        String[] lines = text(task.file).split("\n", -1);
        String from = (done ? NoteEditor.TASK : NoteEditor.DONE) + task.text, to = (done ? NoteEditor.DONE : NoteEditor.TASK) + task.text;
        int at = task.line < lines.length && lines[task.line].equals(from) ? task.line : java.util.Arrays.asList(lines).indexOf(from);
        if (at < 0) return false;
        lines[at] = to;
        save(task.file, TextUtils.join("\n", lines));
        return true;
    }
    void addTask(String text) throws IOException {
        File file = new File(folder(), TODO + ".md");
        String now = file.exists() ? text(file) : "";
        save(file, NoteEditor.TASK + text.replace('\n', ' ').trim() + (now.isEmpty() ? "" : "\n" + now));
    }

    /** Text from the single quick note of earlier versions becomes a real one. */
    private void bringOldNote() {
        String old = prefs.getString("quickNote", "").trim();
        if (old.isEmpty()) return;
        try { save(create(""), old); prefs.edit().remove("quickNote").apply(); }
        catch (IOException later) { /* Kept until there is access. */ }
    }
    private static String extension(File file) { return file.getName().toLowerCase(Locale.ROOT).endsWith(".txt") ? ".txt" : ".md"; }
    private static String clean(String name) {
        String safe = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").replaceAll("\\s+", " ").trim();
        while (safe.startsWith(".")) safe = safe.substring(1);
        return safe.length() > 60 ? safe.substring(0, 60).trim() : safe;
    }
    /** A free name next to a note, for a second version of it. */
    static File beside(File file) { return free(file.getParentFile(), ToolOutput.base(file.getName()), extension(file)); }
    private static File free(File folder, String name, String extension) {
        File file = new File(folder, name + extension);
        for (int copy = 2; file.exists(); copy++) file = new File(folder, name + " (" + copy + ")" + extension);
        return file;
    }
    private void scan(File file) { MediaScannerConnection.scanFile(context, new String[]{file.getPath()}, null, null); }
}
