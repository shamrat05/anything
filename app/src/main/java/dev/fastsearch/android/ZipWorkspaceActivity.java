package dev.fastsearch.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Android file workflow: import a private copy, edit with retained backups, restore, export a new copy. */
public final class ZipWorkspaceActivity extends Activity {
    private static final int OPEN_ZIP = 610, PAGE_SIZE = 50;
    private final ExecutorService jobs = Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private LinearLayout panel, body;
    private TextView status;
    private EditText input;
    private ZipWorkspaceStore store;
    private ZipWorkspaceStore.View displayed;
    private ZipWorkspaceStore.Draft draft;
    private List<ZipWorkspaceStore.Project> projects;
    private boolean busy, picker, backups;
    private int page;
    private android.window.OnBackInvokedCallback back;
    private final Runnable navigate = this::goBack;

    @Override protected void onCreate(Bundle saved) {
        theme = UiTheme.apply(this);
        super.onCreate(saved);
        store = new ZipWorkspaceStore(getNoBackupFilesDir().toPath(), ZipWorkspaceActivity::syncDirectory);
        panel = new LinearLayout(this); panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(theme.surface);
        panel.setPadding(dp(18), dp(14), dp(18), dp(8));
        TextView title = text(getString(R.string.zip_tools_title), 24, theme.ink);
        title.setTypeface(getResources().getFont(R.font.inter_medium)); panel.addView(title);
        status = text("", 14, theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); panel.addView(status);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        // Fitting the system bars replaces a view's own padding, so a plain parent takes them.
        android.widget.FrameLayout screen = new android.widget.FrameLayout(this);
        screen.setBackgroundColor(theme.surface);
        screen.setFitsSystemWindows(true);
        screen.addView(panel, new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(screen);
        if (Build.VERSION.SDK_INT >= 33) {
            back = navigate::run;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        }
        picker = saved != null && saved.getBoolean("picker");
        String id = saved == null ? null : saved.getString("zip");
        if (picker) renderProjects();
        else if (id == null) showProjects("");
        else if (saved.getString("member") != null)
            loadDraft(id, saved.getString("member"), saved.getString("revision"), saved.getString("draft"));
        else {
            backups = saved.getBoolean("backups");
            page = saved.getInt("page", 0);
            open(id, "");
        }
    }

    private void showProjects(String message) {
        draft = null; input = null; displayed = null; backups = false; page = 0;
        execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_opening_workspace), store::projects, result -> {
            projects = result;
            renderProjects();
        }, message);
    }

    private void renderProjects() {
        body.removeAllViews();
        choice(R.drawable.ic_archive, R.string.zip_tools_make, R.string.zip_tools_make_detail, GroupedSurface.START, () -> pick(MAKE_ZIP));
        choice(R.drawable.ic_folder, R.string.zip_tools_open, R.string.zip_tools_open_detail, GroupedSurface.SOFT, () -> pick(VIEW_ZIP));
        choice(R.drawable.ic_rename, R.string.zip_tools_edit, R.string.zip_tools_edit_detail, GroupedSurface.END, this::chooseZip);
        if (projects == null || projects.isEmpty()) return;
        TextView saved = text(getString(R.string.zip_tools_copies), 13, theme.muted);
        saved.setPadding(dp(4), dp(18), 0, dp(4));
        body.addView(saved);
        for (ZipWorkspaceStore.Project project : projects) action(project.label, false, () -> {
            page = 0; backups = false; open(project.id, "");
        });
    }

    private static final int MAKE_ZIP = 921, VIEW_ZIP = 922;

    private void choice(int icon, int title, int detail, int edges, Runnable callback) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(68));
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageResource(icon);
        mark.setImageTintList(android.content.res.ColorStateList.valueOf(theme.accent));
        mark.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(mark, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.setPaddingRelative(dp(16), 0, 0, 0);
        TextView name = text(getString(title), 16, theme.ink), about = text(getString(detail), 13, theme.muted);
        name.setPadding(0, 0, 0, dp(2));
        about.setPadding(0, 0, 0, 0);
        words.addView(name);
        words.addView(about);
        row.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
        row.setFocusable(true);
        row.setOnClickListener(view -> { if (!busy) { TouchFeedback.play(view, TouchFeedback.Cue.TAP); callback.run(); } });
        GroupedSurface.bind(row, theme, edges, false);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, -2);
        place.topMargin = dp(2);
        body.addView(row, place);
    }

    private void pick(int request) {
        if (busy || picker) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (request == MAKE_ZIP) intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        else intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed",
                "application/x-7z-compressed", "application/x-tar", "application/gzip", "application/octet-stream"});
        try { picker = true; startActivityForResult(intent, request); }
        catch (ActivityNotFoundException unavailable) { picker = false; status.setText(R.string.ui_android_files_is_unavailable); }
    }

    private String nameOf(Uri uri) {
        try (Cursor row = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && row.getString(0) != null) return row.getString(0).replace('/', '_');
        } catch (RuntimeException unavailable) { /* A plain name still works. */ }
        return "file";
    }

    private void view(Uri uri) {
        String name = nameOf(uri);
        long size = -1;
        try (Cursor row = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (row != null && row.moveToFirst() && !row.isNull(0)) size = row.getLong(0);
        } catch (RuntimeException unavailable) { /* Unknown size. */ }
        startActivity(FileViewerActivity.intent(this, uri, name, null, size).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }

    private void make(java.util.List<Uri> files) {
        execute(getString(R.string.zip_tools_making), () -> {
            java.io.File folder = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
            String first = nameOf(files.get(0));
            int dot = first.lastIndexOf('.');
            String base = files.size() == 1 && dot > 0 ? first.substring(0, dot) : "Archive";
            java.io.File target = new java.io.File(folder, base + ".zip");
            for (int i = 2; target.exists(); i++) target = new java.io.File(folder, base + " (" + i + ").zip");
            java.io.File partial = new java.io.File(folder, "." + target.getName() + ".part");
            boolean done = false;
            try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                    new java.io.BufferedOutputStream(new java.io.FileOutputStream(partial), 1 << 18))) {
                java.util.Set<String> used = new java.util.HashSet<>();
                byte[] buffer = new byte[128 * 1024];
                for (Uri file : files) {
                    String name = nameOf(file), unique = name;
                    for (int i = 2; !used.add(unique); i++) unique = i + " " + name;
                    try (InputStream input = getContentResolver().openInputStream(file)) {
                        if (input == null) throw new IOException("The selected file could not be read.");
                        zip.putNextEntry(new java.util.zip.ZipEntry(unique));
                        for (int count; (count = input.read(buffer)) > 0; ) zip.write(buffer, 0, count);
                        zip.closeEntry();
                    }
                }
                done = true;
            } finally { if (!done) partial.delete(); }
            if (!partial.renameTo(target)) { partial.delete(); throw new IOException("The ZIP could not be saved in Downloads."); }
            android.media.MediaScannerConnection.scanFile(this, new String[]{target.getPath()}, null, null);
            return target.getName();
        }, name -> status.setText(getString(R.string.zip_tools_made, name)), "");
    }

    private void chooseZip() {
        if (busy || picker) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        intent.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/zip","application/x-zip-compressed","application/octet-stream"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { picker = true; startActivityForResult(intent, OPEN_ZIP); }
        catch (ActivityNotFoundException unavailable) { picker = false; status.setText(R.string.ui_android_files_is_unavailable); }
    }

    @Override protected void onActivityResult(int request,int result,Intent returned) {
        super.onActivityResult(request,result,returned);
        if (request != OPEN_ZIP && request != MAKE_ZIP && request != VIEW_ZIP) return;
        picker = false;
        if (request != OPEN_ZIP) {
            if (result != RESULT_OK || returned == null) return;
            java.util.List<Uri> files = new java.util.ArrayList<>();
            if (returned.getClipData() != null) for (int i = 0; i < returned.getClipData().getItemCount(); i++) files.add(returned.getClipData().getItemAt(i).getUri());
            else if (returned.getData() != null) files.add(returned.getData());
            if (files.isEmpty()) return;
            if (request == VIEW_ZIP) view(files.get(0)); else make(files);
            return;
        }
        Uri uri = returned == null ? null : returned.getData();
        if (result != RESULT_OK) { showProjects(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_activity_detail_import_canceled)); return; }
        if (uri == null || !"content".equals(uri.getScheme())
                || (returned.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) {
            status.setText(R.string.ui_android_did_not_return_a_readable_zip); return;
        }
        execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_importing_and_checking_a_private_copy), () -> {
            String label = "Imported.zip";
            try (Cursor c = getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
                if (c != null && c.moveToFirst()) label = c.getString(0);
            } catch (RuntimeException ignored) { /* The label never determines the path or what gets imported. */ }
            try (InputStream source = getContentResolver().openInputStream(uri)) {
                if (source == null) throw new IOException("The selected file could not be read.");
                return store.importCopy(source, label);
            }
        }, project -> { backups = false; page=0; open(project.id, ZipWorkspaceActivity.this.getString(R.string.zip_workspace_activity_detail_imported_a_separate_copy_the_original_wasn_t_changed)); }, "");
    }

    private void open(String id, String message) {
        draft = null; input = null;
        execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_opening_verified_zip), () -> store.open(id), page -> {
            displayed = page; renderProject();
        }, message);
    }

    private void renderProject() {
        body.removeAllViews();
        ZipWorkspaceStore.View current = displayed;
        body.addView(text(current.project.label,18,theme.ink));
        action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_back_to_workspace), false, () -> showProjects(""));
        if (Build.VERSION.SDK_INT >= 29) action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_copy_to_downloads), false, () -> confirm(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_zip_copy),
                ZipWorkspaceActivity.this.getString(R.string.zip_workspace_save_a_new_independently_verified_zip_in_downloads),
                ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_copy), () -> execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_writing_and_verifying_a_new_downloads_copy),
                        () -> ZipWorkspaceExport.export(getApplicationContext(),store,current), name ->
                                status.setText(getString(R.string.release_zip_export_saved,name)), "")));
        else body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_to_downloads_requires_android_10_or_newer),13,theme.muted));
        action(backups ? ZipWorkspaceActivity.this.getString(R.string.zip_workspace_editable_files) : ZipWorkspaceActivity.this.getString(R.string.zip_workspace_backups, current.backups.size()), false, () -> {
            backups = !backups; renderProject();
        });
        if (backups) {
            if (current.backups.isEmpty()) body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_the_first_save_creates_a_byte_for_byte),14,theme.muted));
            for (int i = 0; i < current.backups.size(); i++) {
                ZipWorkspaceStore.Backup s = current.backups.get(i);
                String version = DateFormat.getDateTimeInstance().format(new Date(s.time)) + " · " + s.digest.substring(0,8);
                action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_restore, version), false, () -> confirm(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_restore_this_backup),
                        ZipWorkspaceActivity.this.getString(R.string.zip_workspace_this_changes_only_the_workspace_zip_its_current, version),
                        ZipWorkspaceActivity.this.getString(R.string.zip_workspace_restore_2), () -> execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_checking_backup_and_restoring),
                                () -> store.restore(current.project.id,current.revision,s.name),
                                changed -> open(current.project.id,ZipWorkspaceActivity.this.getString(R.string.zip_workspace_activity_detail_backup_restored_the_previous_revision_was_preserved)), "")));
                if (Build.VERSION.SDK_INT >= 29) action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_backup, version),false,() -> confirm(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_backup_copy),
                        ZipWorkspaceActivity.this.getString(R.string.zip_workspace_create_a_new_downloads_zip_from_this_backup),
                        ZipWorkspaceActivity.this.getString(R.string.zip_workspace_export_copy), () -> execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_writing_and_verifying_a_backup_copy),
                                () -> ZipWorkspaceExport.exportBackup(getApplicationContext(),store,current.project,s),
                                name -> status.setText(getString(R.string.release_zip_export_saved,name)), "")));
            }
        } else {
            int count = current.members.size(), start = Math.min(Math.max(0,page) * PAGE_SIZE, Math.max(0,count-1));
            if (count == 0) body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_no_supported_text_files_you_can_still_export),14,theme.muted));
            for (int i = start; i < Math.min(count,start+PAGE_SIZE); i++) {
                String member = current.members.get(i);
                action(ZipDirectory.safeLabel(member),false,() -> loadDraft(current.project.id,member,current.revision,null));
            }
            if (start>0) action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_previous_files),false,() -> {page--; renderProject();});
            if (start+PAGE_SIZE<count) action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_more_files),false,() -> {page++; renderProject();});
        }
    }

    private void loadDraft(String id, String member, String revision, String recoverText) {
        execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_checking_text), () -> store.edit(id,member,revision), result -> {
            draft = result; renderEditor(recoverText);
        }, "");
    }

    private void renderEditor(String recoverText) {
        body.removeAllViews();
        ZipWorkspaceStore.Draft shown = draft;
        body.addView(text(ZipDirectory.safeLabel(shown.member),18,theme.ink));
        body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_saving_replaces_this_workspace_zip_only_the_previous),14,theme.muted));
        input = new EditText(this);
        input.setGravity(Gravity.START|Gravity.TOP);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextColor(theme.ink);
        input.setContentDescription(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_workspace_zip_text));
        input.setMinLines(6);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ZipTextEditStage.MAX_TEXT_BYTES)});
        input.setText(recoverText == null ? shown.text : recoverText);
        body.addView(input,new LinearLayout.LayoutParams(-1,-2));
        action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_save_with_backup),true,() -> {
            String value = input.getText().toString();
            if (value.equals(shown.text)) {status.setText(R.string.ui_no_changes_to_save); return;}
            confirm(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_save_changes_in_workspace), ZipWorkspaceActivity.this.getString(R.string.zip_workspace_a_verified_backup_will_be_kept_before_replacing),
                    ZipWorkspaceActivity.this.getString(R.string.zip_workspace_save), () -> execute(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_ui_saving_workspace_zip_and_verifying_its_backup), () -> store.save(shown,value),
                            saved -> open(shown.id,ZipWorkspaceActivity.this.getString(R.string.workspace_workspace_zip_saved_a_verified_backup_is_available)),""));
        });
        action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_back_to_zip),false,this::goBack);
    }

    private void goBack() {
        if (busy) { status.setText(R.string.ui_wait_for_the_current_zip_operation_to_finish); return; }
        if (draft != null) {
            final String id = draft.id;
            if (input != null && !input.getText().toString().equals(draft.text))
                confirm(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_discard_unsaved_text), ZipWorkspaceActivity.this.getString(R.string.zip_workspace_the_current_workspace_zip_and_its_backups_will),
                        ZipWorkspaceActivity.this.getString(R.string.zip_workspace_discard), () -> open(id,""));
            else open(id,"");
        } else if (displayed != null) showProjects("");
        else finish();
    }

    @SuppressWarnings("deprecation")
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() { goBack(); }

    private void confirm(String title,String detail,String action,Runnable task) {
        AppSheet dialog = new AppSheet(this,title);
        dialog.content.addView(dialog.text(detail,15,dialog.theme.ink));
        dialog.action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_cancel),false,false,null);
        dialog.action(action,true,false,task);
        dialog.show();
    }

    private interface Task<T> { T run() throws IOException; }
    private <T> void execute(String starting, Task<T> task, Consumer<T> completed, String message) {
        if (busy || isDestroyed()) return;
        busy=true; status.setText(starting); enable(false);
        jobs.execute(() -> {
            try {
                T result=task.run();
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy=false; enable(true); status.setText(message); completed.accept(result);
                });
            } catch (IOException | RuntimeException error) {
                String explanation=error instanceof IOException && error.getMessage()!=null
                        ? FailureText.display(ZipWorkspaceActivity.this, error.getMessage()) : ZipWorkspaceActivity.this.getString(R.string.zip_workspace_activity_detail_this_zip_workspace_operation_could_not_be_verified);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    busy=false; enable(true); status.setText(explanation);
                    if (error instanceof ZipWorkspaceStore.CommitUncertain && draft!=null) open(draft.id,explanation);
                });
            }
        });
    }

    private TextView text(String content,int size,int color) {
        TextView text = new TextView(this); text.setText(content); text.setTextSize(size); text.setTextColor(color);
        text.setPadding(0,dp(7),0,dp(7)); text.setTypeface(getResources().getFont(R.font.inter));
        return text;
    }
    private int dp(float value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    private void action(String name,boolean primary,Runnable callback) {
        Button b = new Button(this); b.setText(name); b.setAllCaps(false); b.setMinHeight(dp(48));
        b.setTextColor(primary ? theme.primaryInk() : theme.ink);
        b.setBackground(primary ? theme.primaryAction(dp(12)) : AppSheet.shape(theme.card,dp(12)));
        b.setOnClickListener(v -> { if (!busy) callback.run(); });
        LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1,-2); row.topMargin=dp(5); body.addView(b,row);
    }
    private void enable(boolean on) {
        for (int i=0;i<body.getChildCount();i++) body.getChildAt(i).setEnabled(on);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putBoolean("picker",picker);
        if (displayed != null) out.putString("zip",displayed.project.id);
        if (draft != null && input != null && !busy) {
            out.putString("zip",draft.id); out.putString("member",draft.member); out.putString("revision",draft.revision);
            out.putString("draft",input.getText().toString());
        }
        out.putBoolean("backups",backups); out.putInt("page",page);
    }

    @Override protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && back != null) getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        jobs.shutdown(); super.onDestroy(); // An explicitly confirmed save can finish; no Activity callbacks after destroy.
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
