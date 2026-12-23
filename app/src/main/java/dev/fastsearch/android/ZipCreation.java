package dev.fastsearch.android;

import android.app.Activity;
import android.os.ParcelFileDescriptor;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.RenameRules;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Puts the selected files and folders into a new ZIP beside them. Sources are only read. */
final class ZipCreation {
    private static final int MAX_DEPTH = 64;

    static AppSheet show(Activity activity, List<FileEntry> chosen, boolean root, ExecutorService worker, Consumer<File> finished) {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.zip_create_title));
        FileEntry first = chosen.get(0);
        String base = chosen.size() == 1 ? first.name : new File(first.parent).getName();
        int dot = first.directory || chosen.size() > 1 ? -1 : base.lastIndexOf('.');
        String folder = first.parent.startsWith("/data/media/") ? "/storage/emulated/" + first.parent.substring(12) : first.parent;
        EditText name = new Controls.Field(activity);
        name.setSingleLine();
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setText(activity.getString(R.string.zip_create_name, dot > 0 ? base.substring(0, dot) : base));
        name.setContentDescription(activity.getString(R.string.zip_create_title));
        sheet.content.addView(name, new LinearLayout.LayoutParams(-1, -2));
        TextView note = sheet.text(activity.getString(R.string.zip_create_where, folder), 13, sheet.theme.muted);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(note);
        AtomicBoolean stopped = new AtomicBoolean();
        sheet.setOnDismissListener(dialog -> stopped.set(true));
        sheet.action(activity.getString(R.string.home_cancel), false, false, null);
        android.widget.Button create = sheet.action(activity.getString(R.string.zip_create_action), true, false, null);
        create.setOnClickListener(view -> {
            String wanted = name.getText().toString().trim();
            if (!wanted.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) wanted += ".zip";
            try { RenameRules.validate(wanted); }
            catch (IllegalArgumentException invalid) { name.setError(FailureText.display(activity, invalid.getMessage())); return; }
            File target = new File(folder, wanted);
            create.setEnabled(false);
            name.setEnabled(false);
            worker.execute(() -> {
                String failure = null;
                try { write(activity, chosen, root, target, stopped, done -> activity.runOnUiThread(() ->
                        note.setText(activity.getString(R.string.zip_create_progress, android.text.format.Formatter.formatShortFileSize(activity, done))))); }
                catch (Exception unavailable) {
                    failure = unavailable instanceof IOException && unavailable.getMessage() != null ? unavailable.getMessage() : "";
                }
                String problem = failure;
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    if (problem == null) { sheet.dismiss(); finished.accept(target); return; }
                    note.setText(activity.getString(R.string.zip_create_failed, problem));
                    create.setEnabled(true);
                    name.setEnabled(true);
                });
            });
        });
        sheet.show();
        return sheet;
    }

    interface Progress { void done(long bytes); }

    private static final class Copy {
        final Activity activity; final boolean root; final AtomicBoolean stopped; final Progress progress;
        final String output; final Set<String> names = new HashSet<>(); final byte[] buffer = new byte[128 * 1024];
        long bytes, reported;
        Copy(Activity activity, boolean root, AtomicBoolean stopped, Progress progress, String output) {
            this.activity = activity; this.root = root; this.stopped = stopped; this.progress = progress; this.output = output;
        }
    }

    static void write(Activity activity, List<FileEntry> chosen, boolean root, File target, AtomicBoolean stopped, Progress progress) throws Exception {
        if (target.exists()) throw new IOException(activity.getString(R.string.zip_create_exists));
        File partial = new File(target.getParentFile(), "." + target.getName() + ".part");
        boolean complete = false;
        try (FileOutputStream file = new FileOutputStream(partial);
             ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(file, 1 << 18))) {
            zip.setLevel(5);
            Copy copy = new Copy(activity, root, stopped, progress, partial.getName());
            for (FileEntry entry : chosen) add(copy, zip, entry.path(), entry.name, entry.directory, 0);
            zip.finish();
            zip.flush();
            file.getFD().sync();
            complete = true;
        } finally { if (!complete) partial.delete(); }
        if (stopped.get() || target.exists() || !partial.renameTo(target)) {
            partial.delete();
            throw new IOException(activity.getString(stopped.get() ? R.string.zip_create_stopped : R.string.zip_create_exists));
        }
    }

    private static void add(Copy copy, ZipOutputStream zip, String path, String name, boolean directory, int depth) throws Exception {
        if (copy.stopped.get() || Thread.currentThread().isInterrupted()) throw new IOException(copy.activity.getString(R.string.zip_create_stopped));
        if (depth > MAX_DEPTH) throw new IOException(copy.activity.getString(R.string.zip_create_deep));
        String unique = name;
        for (int i = 2; !copy.names.add(unique); i++) unique = name + " (" + i + ")";
        if (directory) {
            String readable = path.startsWith("/data/media/") ? "/storage/emulated/" + path.substring(12) : path;
            File folder = new File(readable);
            File[] children = folder.listFiles();
            // Leaving part of a folder out silently would make the ZIP look complete when it is not.
            if (children == null) throw new IOException(copy.activity.getString(R.string.zip_create_unreadable, new File(path).getName()));
            zip.putNextEntry(new ZipEntry(unique + "/"));
            zip.closeEntry();
            java.util.Arrays.sort(children);
            for (File child : children) {
                if (child.getName().equals(copy.output) || java.nio.file.Files.isSymbolicLink(child.toPath())) continue;
                add(copy, zip, path + "/" + child.getName(), unique + "/" + child.getName(), child.isDirectory(), depth + 1);
            }
            return;
        }
        try (ParcelFileDescriptor source = SafeFileAccess.open(copy.activity, path, copy.root);
             InputStream input = new FileInputStream(source.getFileDescriptor())) {
            ZipEntry item = new ZipEntry(unique);
            item.setTime(new File(path).lastModified());
            zip.putNextEntry(item);
            for (int count; (count = input.read(copy.buffer)) > 0; ) {
                if (copy.stopped.get()) throw new IOException(copy.activity.getString(R.string.zip_create_stopped));
                zip.write(copy.buffer, 0, count);
                copy.bytes += count;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - copy.reported > 200) { copy.reported = now; copy.progress.done(copy.bytes); }
            }
            zip.closeEntry();
        }
    }

    private ZipCreation() { }
}
