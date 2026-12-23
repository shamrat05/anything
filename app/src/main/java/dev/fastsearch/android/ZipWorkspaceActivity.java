package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import dev.fastsearch.core.FileEntry;

/** Archives in one place: pack files, open, extract or test an archive, and edit text inside a private copy of a ZIP. */
public final class ZipWorkspaceActivity extends Activity {
    private static final int PICK_ARCHIVE = 922, PICK_FILES = 921, PAGE_SIZE = 50;
    private final ExecutorService jobs = Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private ToolScreenStyle ui;
    private ToolDock dock;
    private TextView heading, status;
    private ProgressBar spinner;
    private LinearLayout feedback, results, body;
    private ScrollView scroll;
    private EditText input;
    private ZipWorkspaceStore store;
    private ZipWorkspaceStore.View displayed;
    private ZipWorkspaceStore.Draft draft;
    private List<ZipWorkspaceStore.Project> projects = Collections.emptyList();
    private List<File> recent = Collections.emptyList();
    private boolean busy, backups;
    private int page;
    private AtomicBoolean stop = new AtomicBoolean();
    private android.window.OnBackInvokedCallback back;

    @Override protected void onCreate(Bundle saved) {
        theme = UiTheme.apply(this);
        super.onCreate(saved);
        theme.bars(this);
        ui = new ToolScreenStyle(this, theme);
        store = new ZipWorkspaceStore(getNoBackupFilesDir().toPath(), ZipWorkspaceActivity::syncDirectory);
        LinearLayout root = ui.column();
        root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        heading = ui.title("ZIP", 20);
        heading.setSingleLine();
        heading.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        ui.header(root, ui.back(this::goBack), heading);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout content = ui.column();
        ui.inset(content, 16, 12);
        results = ui.column();
        ui.add(content, results, 0);
        body = ui.column();
        ui.add(content, body, 0);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        feedback = ui.row();
        ui.inset(feedback, 20, 6);
        spinner = ui.spinner();
        LinearLayout.LayoutParams turning = new LinearLayout.LayoutParams(ui.dp(20), ui.dp(20));
        turning.setMarginEnd(ui.dp(10));
        feedback.addView(spinner, turning);
        status = ui.text("", 13, theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(feedback);
        dock = new ToolDock(this, theme);
        root.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        setContentView(root);
        say("");
        if (Build.VERSION.SDK_INT >= 33) {
            back = this::goBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
        String id = saved == null ? null : saved.getString("zip");
        if (id == null) showHome("");
        else if (saved.getString("member") != null) loadDraft(id, saved.getString("member"), saved.getString("revision"), saved.getString("draft"));
        else {
            backups = saved.getBoolean("backups");
            page = saved.getInt("page", 0);
            open(id, "");
        }
    }

    // Start

    private static final class Start {
        final List<ZipWorkspaceStore.Project> projects;
        final List<File> files;
        Start(List<ZipWorkspaceStore.Project> projects, List<File> files) { this.projects = projects; this.files = files; }
    }
    private void showHome(String message) {
        draft = null; input = null; displayed = null; backups = false; page = 0;
        renderHome();
        execute("", () -> new Start(store.projects(), archives()), start -> {
            projects = start.projects;
            recent = start.files;
            renderHome();
        }, message);
    }
    private List<File> archives() {
        List<File> found = new ArrayList<>();
        if (!ToolOutput.available(this)) return found;
        String name = MediaStore.Files.FileColumns.DATA;
        String[] kinds = {"zip", "7z", "tar", "gz", "bz2", "xz", "cbz"};
        StringBuilder where = new StringBuilder();
        String[] ends = new String[kinds.length];
        for (int i = 0; i < kinds.length; i++) { where.append(i == 0 ? "" : " OR ").append(name).append(" LIKE ?"); ends[i] = "%." + kinds[i]; }
        try (Cursor files = getContentResolver().query(MediaStore.Files.getContentUri("external"), new String[]{name}, where.toString(), ends, "date_modified DESC")) {
            while (files != null && found.size() < 12 && files.moveToNext()) {
                File file = new File(files.getString(0));
                if (file.isFile() && file.canRead() && ToolInputPicker.offer(this, file.getPath(), ToolInputPicker.Profile.ARCHIVE)) found.add(file);
            }
        } catch (RuntimeException unavailable) { /* Browse still finds every archive. */ }
        return found;
    }
    private void renderHome() {
        heading.setText("ZIP");
        body.removeAllViews();
        if (projects.isEmpty() && recent.isEmpty()) ui.add(body, ui.hero(R.drawable.ic_type_archive,
                ui.title(getString(R.string.zip_empty_title), 20), ui.text(getString(R.string.zip_empty), 14, theme.muted)), 0);
        if (!projects.isEmpty()) section(R.string.zip_copies);
        for (ZipWorkspaceStore.Project project : projects)
            ui.add(body, ui.row(R.drawable.ic_edit_text, project.label, null, () -> open(project.id, "")), 6);
        if (!recent.isEmpty()) section(R.string.zip_recent);
        for (File file : recent) ui.add(body, ui.row(R.drawable.ic_type_archive, file.getName(),
                MainActivity.size(file.length()) + " · " + MainActivity.ago(this, file.lastModified()), () -> choose(file)), 6);
        List<ToolDock.Item> steps = new ArrayList<>();
        steps.add(step(R.drawable.ic_folder, R.string.zip_browse, () -> pick(PICK_ARCHIVE)));
        dock.show(step(R.drawable.ic_plus, R.string.zip_new, () -> pick(PICK_FILES)), steps);
    }
    private void section(int title) {
        TextView label = ui.title(getString(title), 14);
        label.setTextColor(theme.muted);
        ui.inset(label, 6, 8);
        ui.add(body, label, 6);
    }
    private ToolDock.Item step(int icon, int label, Runnable action) {
        return new ToolDock.Item(icon, getString(label), () -> { if (!busy) action.run(); });
    }
    private ToolDock.Item step(int icon, int label, boolean on, Runnable action) {
        return new ToolDock.Item(icon, getString(label), on, () -> { if (!busy) action.run(); });
    }

    // One archive

    private void choose(File file) {
        if (busy) return;
        AppSheet sheet = new AppSheet(this, file.getName());
        String extension = extension(file.getName());
        option(sheet, R.drawable.ic_open_full, R.string.zip_open, () -> startActivity(FileViewerActivity.intent(this, null, file.getName(), file.getPath(), file.length())));
        option(sheet, R.drawable.ic_folder, R.string.zip_extract, () -> extract(file));
        if (ArchiveIntegrity.supports(file.getName())) option(sheet, R.drawable.ic_check, R.string.zip_test, () -> test(file));
        if (extension.equals("zip")) option(sheet, R.drawable.ic_edit_text, R.string.zip_edit_inside, () -> edit(file));
        option(sheet, R.drawable.ic_type_app, R.string.tool_show_folder, () -> startActivity(MainActivity.folderIntent(this, file.getParent())));
        sheet.show();
    }
    private void option(AppSheet sheet, int icon, int label, Runnable action) {
        ui.add(sheet.content, ui.row(icon, getString(label), null, () -> { sheet.dismiss(); action.run(); }), 6);
    }
    private static String extension(String name) { return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT); }

    private void extract(File file) {
        String name = file.getName();
        execute(getString(R.string.zip_extracting, name), () -> {
            ToolInputPicker.Selection source = capture(file);
            File target = ToolOutput.newFolder(ToolOutput.base(name.toLowerCase(Locale.ROOT).endsWith(".tar.gz") ? ToolOutput.base(name) : name));
            boolean done = false;
            try (ParcelFileDescriptor descriptor = opened(source);
                 ParcelFileDescriptor.AutoCloseInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()))) {
                FileChannel channel = stream.getChannel();
                StreamArchiveExtraction.Format format = StreamArchiveExtraction.format(name);
                if (extension(name).equals("7z")) SevenZipArchive.extract(channel, target.toPath());
                else if (format != null) StreamArchiveExtraction.extract(channel, name, format, target.toPath());
                else ArchiveExtraction.extract(channel, target.toPath());
                done = true;
            } finally { if (!done) ArchiveExtraction.removeStaging(target.toPath()); }
            android.media.MediaScannerConnection.scanFile(this, new String[]{target.getPath()}, null, null);
            return target;
        }, this::made, "");
    }
    private void test(File file) {
        execute("", () -> capture(file), source -> ArchiveIntegrityDialog.open(this, jobs, null, source.path, false, source.identity, source.name, closed -> { }), "");
    }
    private void edit(File file) {
        execute(getString(R.string.zip_workspace_ui_importing_and_checking_a_private_copy), () -> {
            try (InputStream source = new ParcelFileDescriptor.AutoCloseInputStream(opened(capture(file)))) { return store.importCopy(source, file.getName()); }
        }, project -> open(project.id, ""), "");
    }
    private ToolInputPicker.Selection capture(File file) throws IOException {
        try { return ToolInputPicker.capture(this, file.getPath(), ToolInputPicker.Profile.ARCHIVE, null); }
        catch (IOException known) { throw known; }
        catch (Exception unavailable) { throw new IOException("The selected file could not be read."); }
    }
    private static ParcelFileDescriptor opened(ToolInputPicker.Selection file) throws IOException {
        try { return file.open(); }
        catch (IOException known) { throw known; }
        catch (Exception unavailable) { throw new IOException("The selected file could not be read."); }
    }
    private void made(File file) {
        results.removeAllViews();
        ui.add(results, ToolOutput.card(this, theme, file), 0);
        ui.inset(results, 0, 6);
        scroll.smoothScrollTo(0, 0);
    }

    // Pack files

    private void pick(int request) {
        if (!ToolOutput.available(this)) { say(getString(R.string.zip_need_access)); return; }
        startActivityForResult(ToolInputPicker.pick(this, request == PICK_FILES ? ToolInputPicker.Profile.ANY_FILE : ToolInputPicker.Profile.ARCHIVE,
                request == PICK_FILES ? ToolInputPicker.MAX_SELECTION : 1, null), request);
    }
    @Override protected void onActivityResult(int request, int result, Intent returned) {
        super.onActivityResult(request, result, returned);
        if (request != PICK_ARCHIVE && request != PICK_FILES || result != RESULT_OK) return;
        try {
            List<ToolInputPicker.Selection> files = request == PICK_FILES
                    ? ToolInputPicker.readResult(returned, ToolInputPicker.Profile.ANY_FILE, ToolInputPicker.MAX_SELECTION)
                    : ToolInputPicker.readResult(returned, ToolInputPicker.Profile.ARCHIVE, 1);
            if (files.isEmpty()) return;
            if (request == PICK_ARCHIVE) choose(new File(files.get(0).path));
            else name(files);
        } catch (IOException changed) { say(FailureText.display(this, changed.getMessage())); }
    }
    private void name(List<ToolInputPicker.Selection> files) {
        List<FileEntry> chosen = new ArrayList<>();
        long bytes = 0;
        for (ToolInputPicker.Selection file : files) {
            long size = new File(file.path).length();
            bytes += size;
            chosen.add(new FileEntry(file.path, false, size, new File(file.path).lastModified()));
        }
        AppSheet ask = new AppSheet(this, getString(R.string.zip_new));
        ask.content.addView(ask.text(getString(R.string.zip_make_count, files.size(), MainActivity.size(bytes)), 14, theme.muted));
        EditText wanted = new Controls.Field(this);
        wanted.setSingleLine();
        wanted.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        wanted.setText(files.size() == 1 ? ToolOutput.base(files.get(0).name) : new File(files.get(0).path).getParentFile().getName());
        wanted.setSelectAllOnFocus(true);
        wanted.setTextColor(theme.ink);
        wanted.setHint(R.string.zip_name);
        wanted.setBackground(theme.searchFieldBackground(ui.dp(24), ui.dp(1)));
        wanted.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        ask.content.addView(wanted, new LinearLayout.LayoutParams(-1, ui.dp(52)));
        ask.action(getString(R.string.zip_workspace_cancel), false, false, null);
        ask.action(getString(R.string.zip_create_action), true, false, null).setOnClickListener(view -> {
            String name = wanted.getText().toString().trim();
            if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) name = name.substring(0, name.length() - 4);
            try { ArchiveExtraction.validateLeaf(name + ".zip"); }
            catch (java.io.IOException invalid) { wanted.setError(FailureText.display(this, invalid.getMessage())); return; }
            ask.dismiss();
            pack(chosen, name);
        });
        ask.show();
    }
    private void pack(List<FileEntry> files, String name) {
        AtomicBoolean stopped = stop = new AtomicBoolean();
        execute(getString(R.string.zip_tools_making), () -> {
            File folder = ToolOutput.folder();
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Could not write to this folder.");
            File target = new File(folder, name + ".zip");
            for (int i = 2; target.exists(); i++) target = new File(folder, name + " (" + i + ").zip");
            try {
                ZipCreation.write(this, files, false, target, stopped, done -> runOnUiThread(() -> {
                    if (busy && !isDestroyed()) status.setText(getString(R.string.zip_create_progress, MainActivity.size(done)));
                }));
            } catch (IOException known) { throw known; }
            catch (Exception unavailable) { throw new IOException("The selected file could not be read."); }
            android.media.MediaScannerConnection.scanFile(this, new String[]{target.getPath()}, null, null);
            return target;
        }, file -> { made(file); showHome(""); }, "");
        dock.show(new ToolDock.Item(R.drawable.ic_stop, getString(R.string.zip_workspace_cancel), () -> stopped.set(true)), Collections.emptyList());
    }

    // Text inside a private copy

    private void open(String id, String message) {
        draft = null; input = null;
        execute(getString(R.string.zip_workspace_ui_opening_verified_zip), () -> store.open(id), opened -> { displayed = opened; renderProject(); }, message);
    }
    private void renderProject() {
        ZipWorkspaceStore.View current = displayed;
        heading.setText(current.project.label);
        results.removeAllViews();
        body.removeAllViews();
        if (backups) {
            if (current.backups.isEmpty()) note(R.string.zip_no_versions);
            for (ZipWorkspaceStore.Backup version : current.backups) ui.add(body, ui.row(R.drawable.ic_history,
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(version.time)), null, () -> version(current, version)), 6);
        } else {
            int count = current.members.size(), start = Math.min(Math.max(0, page) * PAGE_SIZE, Math.max(0, count - 1));
            if (count == 0) note(R.string.zip_workspace_no_supported_text_files_you_can_still_export);
            for (int i = start; i < Math.min(count, start + PAGE_SIZE); i++) {
                String member = current.members.get(i), shown = ZipDirectory.safeLabel(member);
                int slash = shown.lastIndexOf('/');
                ui.add(body, ui.row(R.drawable.ic_type_text, shown.substring(slash + 1), slash < 0 ? null : shown.substring(0, slash),
                        () -> loadDraft(current.project.id, member, current.revision, null)), 6);
            }
            if (start > 0) ui.add(body, ui.button(getString(R.string.zip_workspace_previous_files), false, () -> { page--; renderProject(); }), 10);
            if (start + PAGE_SIZE < count) ui.add(body, ui.button(getString(R.string.zip_workspace_more_files), false, () -> { page++; renderProject(); }), 10);
        }
        scroll.scrollTo(0, 0);
        List<ToolDock.Item> steps = new ArrayList<>();
        steps.add(step(R.drawable.ic_type_text, R.string.zip_files, !backups, () -> { backups = false; renderProject(); }));
        steps.add(step(R.drawable.ic_history, R.string.zip_history, backups, () -> { backups = true; renderProject(); }));
        steps.add(step(R.drawable.ic_delete, R.string.zip_delete, () -> confirm(getString(R.string.zip_delete), getString(R.string.zip_delete_ask), getString(R.string.zip_delete), true,
                () -> execute("", () -> { store.delete(current.project.id); return true; }, gone -> showHome(""), ""))));
        dock.show(Build.VERSION.SDK_INT < 29 ? null : step(R.drawable.ic_download, R.string.zip_export, () -> execute(getString(R.string.zip_workspace_ui_writing_and_verifying_a_new_downloads_copy),
                () -> ZipWorkspaceExport.export(getApplicationContext(), store, current), this::exported, "")), steps);
    }
    private void version(ZipWorkspaceStore.View current, ZipWorkspaceStore.Backup version) {
        AppSheet sheet = new AppSheet(this, getString(R.string.zip_earlier, DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(version.time))));
        sheet.content.addView(sheet.text(getString(R.string.zip_restore_ask), 14, theme.muted));
        option(sheet, R.drawable.ic_history, R.string.zip_workspace_restore_2, () -> execute(getString(R.string.zip_workspace_ui_opening_verified_zip),
                () -> store.restore(current.project.id, current.revision, version.name), changed -> { backups = false; open(current.project.id, ""); }, ""));
        if (Build.VERSION.SDK_INT >= 29) option(sheet, R.drawable.ic_download, R.string.zip_export, () -> execute(getString(R.string.zip_workspace_ui_writing_and_verifying_a_new_downloads_copy),
                () -> ZipWorkspaceExport.exportBackup(getApplicationContext(), store, current.project, version), this::exported, ""));
        sheet.show();
    }
    private void exported(String name) {
        File file = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name);
        if (file.isFile()) made(file);
        say(getString(R.string.release_zip_export_saved, name));
    }
    private void note(int message) {
        TextView text = ui.text(getString(message), 14, theme.muted);
        ui.inset(text, 8, 12);
        ui.add(body, text, 0);
    }

    private void loadDraft(String id, String member, String revision, String recoverText) {
        execute(getString(R.string.zip_workspace_ui_checking_text), () -> store.edit(id, member, revision), result -> { draft = result; renderEditor(recoverText); }, "");
    }
    private void renderEditor(String recoverText) {
        ZipWorkspaceStore.Draft shown = draft;
        String label = ZipDirectory.safeLabel(shown.member);
        heading.setText(label.substring(label.lastIndexOf('/') + 1));
        results.removeAllViews();
        body.removeAllViews();
        input = new Controls.Field(this);
        input.setGravity(Gravity.START | Gravity.TOP);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(14);
        input.setTextColor(theme.ink);
        input.setBackground(AppSheet.shape(theme.card, ui.dp(24)));
        ui.inset(input, 16, 16);
        input.setContentDescription(getString(R.string.zip_workspace_workspace_zip_text));
        input.setMinHeight(Math.max(ui.dp(200), ui.dp(getResources().getConfiguration().screenHeightDp - 190)));
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ZipTextEditStage.MAX_TEXT_BYTES)});
        input.setText(recoverText == null ? shown.text : recoverText);
        ui.add(body, input, 0);
        List<ToolDock.Item> steps = new ArrayList<>();
        steps.add(step(R.drawable.ic_undo, R.string.zip_workspace_discard, () -> input.setText(shown.text)));
        dock.show(step(R.drawable.ic_check, R.string.zip_save, () -> {
            String value = input.getText().toString();
            if (value.equals(shown.text)) { say(getString(R.string.ui_no_changes_to_save)); return; }
            // The version before this save stays in Versions, so saving needs no second question.
            execute(getString(R.string.zip_workspace_ui_checking_text), () -> store.save(shown, value),
                    saved -> open(shown.id, getString(R.string.workspace_workspace_zip_saved_a_verified_backup_is_available)), "");
        }), steps);
    }

    // Moving around

    private void goBack() {
        if (busy) { say(getString(R.string.ui_wait_for_the_current_zip_operation_to_finish)); return; }
        if (draft != null) {
            String id = draft.id;
            if (input != null && !input.getText().toString().equals(draft.text))
                confirm(getString(R.string.zip_workspace_discard_unsaved_text), "", getString(R.string.zip_workspace_discard), true, () -> open(id, ""));
            else open(id, "");
        } else if (displayed != null) showHome("");
        else finish();
    }
    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() { goBack(); }

    private void confirm(String title, String detail, String action, boolean destructive, Runnable task) {
        AppSheet dialog = new AppSheet(this, title);
        if (!detail.isEmpty()) dialog.content.addView(dialog.text(detail, 15, dialog.theme.ink));
        dialog.action(getString(R.string.zip_workspace_cancel), false, false, null);
        dialog.action(action, true, destructive, task);
        dialog.show();
    }
    private void say(String message) {
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        status.setText(message);
        feedback.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private interface Task<T> { T run() throws IOException; }
    private <T> void execute(String starting, Task<T> task, Consumer<T> completed, String message) {
        if (busy || isDestroyed()) return;
        busy = true;
        say(starting);
        jobs.execute(() -> {
            try {
                T result = task.run();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    say(message);
                    completed.accept(result);
                });
            } catch (IOException | RuntimeException error) {
                String explanation = error instanceof IOException && !(error instanceof java.nio.file.FileSystemException) && error.getMessage() != null
                        ? FailureText.display(this, error.getMessage()) : getString(R.string.zip_failed);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    if (error instanceof ZipWorkspaceStore.CommitUncertain && draft != null) open(draft.id, explanation);
                    else if (draft == null && displayed == null) renderHome();
                    else if (draft == null) renderProject();
                    say(explanation);
                });
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (displayed != null) out.putString("zip", displayed.project.id);
        if (draft != null && input != null) {
            out.putString("zip", draft.id); out.putString("member", draft.member); out.putString("revision", draft.revision);
            out.putString("draft", input.getText().toString());
        }
        out.putBoolean("backups", backups);
        out.putInt("page", page);
    }

    @Override protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && back != null) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        if (isFinishing()) stop.set(true);
        jobs.shutdown();
        super.onDestroy(); // A save that was started can finish; nothing calls this screen afterwards.
    }

    private static void syncDirectory(Path folder) throws IOException {
        FileDescriptor fd;
        int flags=OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK;
        if (Build.VERSION.SDK_INT >= 27) flags |= OsConstants.O_CLOEXEC;
        try { fd=Os.open(folder.toString(),flags,0); }
        catch (ErrnoException error) { throw new IOException("The private ZIP directory could not be opened safely.",error); }
        try {
            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
                throw new IOException("The managed ZIP directory changed.");
            Os.fsync(fd);
        }
        catch (ErrnoException error) { throw new IOException("This filesystem cannot safely sync the ZIP workspace.",error); }
        finally {
            try { Os.close(fd); } catch (ErrnoException ignored) { /* The sync outcome above is authoritative. */ }
        }
    }
}
