package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Direct UTF-8 ZIP member editor; writeback keeps a sibling backup. */
final class ArchiveTextEditor {
    private ArchiveTextEditor() {}

    // The touch observer always returns false: native EditText owns taps, selection
    // and accessibility clicks; it only keeps the parent from stealing text scrolls.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    static AppSheet open(Activity activity, ExecutorService worker, String path, String identity, String member,
                         Consumer<AppSheet> dismissed, Runnable preview, Runnable reloaded) {
        Context context = activity.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.archive_text_editor_edit_zip_text));
        TextView memberLabel = sheet.text(ZipDirectory.safeLabel(member), 14, sheet.theme.ink);
        memberLabel.setMaxLines(2); sheet.content.addView(memberLabel);
        TextView description = sheet.text(activity.getString(R.string.archive_text_editor_saving_keeps_the_previous_zip_as_a_backup), 13, sheet.theme.muted);
        description.setPadding(0, sheet.dp(5), 0, sheet.dp(9)); sheet.content.addView(description);
        TextView status = sheet.text(activity.getString(R.string.archive_text_editor_checking_the_archive), 13, sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        EditText editor = new EditText(activity);
        editor.setContentDescription(activity.getString(R.string.archive_text_editor_zip_text_content));
        editor.setTextColor(sheet.theme.ink);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextSize(14);
        editor.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        editor.setGravity(Gravity.START | Gravity.TOP);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(ZipTextEditStage.MAX_TEXT_BYTES)});
        editor.setMinLines(7); editor.setMaxLines(12);
        editor.setPadding(sheet.dp(12), sheet.dp(8), sheet.dp(12), sheet.dp(8));
        editor.setBackground(AppSheet.shape(sheet.theme.surface, sheet.dp(12)));
        editor.setVisibility(View.GONE);
        // Keep multiline edits scrollable without the sheet stealing a drag from the editor.
        editor.setOnTouchListener((view, motion) -> {
            int action = motion.getActionMasked();
            if (action == android.view.MotionEvent.ACTION_DOWN) view.getParent().requestDisallowInterceptTouchEvent(true);
            else if (action == android.view.MotionEvent.ACTION_CANCEL || action == android.view.MotionEvent.ACTION_UP)
                view.getParent().requestDisallowInterceptTouchEvent(false);
            return false;
        });
        sheet.content.addView(editor, new LinearLayout.LayoutParams(-1, -2));
        sheet.content.setFocusableInTouchMode(true); sheet.content.requestFocus();
        Button previewButton = sheet.action(activity.getString(R.string.archive_text_editor_preview), false, false, null);
        Button save = sheet.action(activity.getString(R.string.archive_text_editor_save_zip), true, false, null);
        save.setEnabled(false);
        sheet.setCanceledOnTouchOutside(false);
        ArchiveEditedCopy.Draft[] current = new ArchiveEditedCopy.Draft[1];
        boolean[] busy = {false};
        Runnable close = () -> leave(activity, sheet, editor, current[0], busy[0], null);
        sheet.setUserCloseAction(close);
        sheet.setBackNavigation(() -> { close.run(); return true; });
        previewButton.setOnClickListener(view -> leave(activity, sheet, editor, current[0], busy[0], preview));
        Window window = sheet.getWindow();
        if (window != null) window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        final Future<?> load;
        try {
            load = worker.submit(() -> {
                try {
                    ArchiveEditedCopy.Draft draft = ArchiveEditedCopy.open(path, identity, member);
                    main.post(() -> {
                        if (!sheet.isShowing() || activity.isDestroyed()) return;
                        current[0] = draft;
                        status.setVisibility(View.GONE);
                        editor.setText(draft.text); editor.setVisibility(View.VISIBLE); save.setEnabled(true);
                        save.setOnClickListener(view -> save(context, worker, main, sheet, editor, status, save, draft, false, busy, reloaded));
                    });
                } catch (Exception failure) {
                    main.post(() -> { if (sheet.isShowing()) status.setText(reason(context,failure, context.getString(R.string.zip_editor_this_zip_text_can_t_be_edited_here))); });
                }
            });
        } catch (RejectedExecutionException unavailable) {
            sheet.setOnDismissListener(dialog -> dismissed.accept(sheet));
            status.setText(R.string.audio_join_busy);
            sheet.show();
            return sheet;
        }
        sheet.setOnDismissListener(dialog -> { load.cancel(true); dismissed.accept(sheet); });
        sheet.show();
        return sheet;
    }

    private static void leave(Activity activity, AppSheet sheet, EditText editor,
                              ArchiveEditedCopy.Draft draft, boolean busy, Runnable next) {
        if (busy) return;
        Runnable commit = () -> {
            sheet.dismiss();
            if (next != null) next.run();
        };
        if (draft != null && !draft.text.contentEquals(editor.getText())) {
            new android.app.AlertDialog.Builder(activity).setTitle(activity.getString(R.string.archive_text_editor_discard_zip_changes))
                    .setNegativeButton(activity.getString(R.string.archive_text_editor_keep_editing), null)
                    .setPositiveButton(activity.getString(R.string.archive_text_editor_discard), (dialog, which) -> commit.run()).show();
        } else commit.run();
    }

    private static void save(Context context, ExecutorService worker, Handler main, AppSheet sheet, EditText editor,
                             TextView status, Button save, ArchiveEditedCopy.Draft draft, boolean copy, boolean[] busy,
                             Runnable reloaded) {
        String text = editor.getText().toString();
        status.setVisibility(View.VISIBLE);
        if (text.equals(draft.text)) { status.setText(R.string.ui_no_changes_to_save); return; }
        status.setText(R.string.ui_writing_and_checking_the_revised_zip);
        busy[0] = true;
        save.setEnabled(false); editor.setEnabled(false);
        try {
            worker.execute(() -> {
                try {
                    ArchiveEditedCopy.Saved replacement = copy ? null : ArchiveEditedCopy.saveWithBackup(context, draft, text);
                    String output = copy ? ArchiveEditedCopy.save(context, draft, text) : replacement.path;
                    try { FileIndex.get(context).reconcilePaths(copy ? Collections.singletonList(output)
                            : java.util.Arrays.asList(output, replacement.backup)); }
                    catch (RuntimeException unavailable) { /* The archive is already saved. */ }
                    String message = copy ? context.getString(R.string.zip_editor_saved,new File(output).getName())
                            : context.getString(R.string.zip_editor_backup,new File(replacement.backup).getName());
                    main.post(() -> {
                        busy[0] = false;
                        Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                        if (sheet.isShowing()) sheet.dismiss();
                        if (!copy) reloaded.run();
                    });
                } catch (Exception failure) {
                    main.post(() -> {
                        busy[0] = false;
                        String message = reason(context,failure, context.getString(R.string.zip_editor_the_zip_save_did_not_finish));
                        if (sheet.isShowing()) {
                            status.setText(message); save.setEnabled(true); editor.setEnabled(true);
                            if (!copy && failure instanceof ArchiveEditedCopy.DirectUnavailable) {
                                save.setText(R.string.release_save_copy);
                                save.setOnClickListener(view -> save(context, worker, main, sheet, editor, status, save, draft,
                                        true, busy, reloaded));
                            }
                        } else Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                    });
                }
            });
        } catch (RejectedExecutionException unavailable) {
            busy[0] = false;
            status.setText(R.string.audio_join_busy);
            save.setEnabled(true); editor.setEnabled(true);
        }
    }

    private static String reason(Context context,Exception failure, String fallback) {
        String message = failure instanceof IOException ? FailureText.display(context, failure.getMessage()) : null;
        return message == null || message.isEmpty() ? fallback : message;
    }
}
