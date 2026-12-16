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
        panel.setFitsSystemWindows(true);
        panel.setPadding(dp(18), dp(14), dp(18), dp(8));
        TextView title = text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_zip_workspace), 24, theme.ink);
        title.setTypeface(getResources().getFont(R.font.inter_medium)); panel.addView(title);
        status = text("", 14, theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); panel.addView(status);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        body = new LinearLayout(this); body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1,0,1));
        setContentView(panel);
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
        body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_import_a_separate_working_copy_the_original_stays), 15, theme.ink));
        action(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_import_zip_copy), true, this::chooseZip);
        if (projects == null || projects.isEmpty()) body.addView(text(ZipWorkspaceActivity.this.getString(R.string.zip_workspace_no_working_copies_yet), 14, theme.muted));
        else for (ZipWorkspaceStore.Project project : projects) action(project.label, false, () -> {
            page = 0; backups = false; open(project.id, "");
        });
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
        if (request != OPEN_ZIP) return;
        picker = false;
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
        b.setBackground(primary ? theme.primaryAction(dp(12)) : AppSheet.shape(theme.chrome,dp(12)));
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
