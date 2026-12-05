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

/** User-confirmed, non-overwriting text edit of an existing UTF-8 ZIP member. */
final class ArchiveTextEditor {
    private ArchiveTextEditor() {}

    static AppSheet open(Activity activity, ExecutorService worker, String path, String identity, String member,
                         Consumer<AppSheet> dismissed) {
        Context context = activity.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        AppSheet sheet = new AppSheet(activity, "Edit ZIP text");
        TextView memberLabel = sheet.text(ZipDirectory.safeLabel(member), 14, sheet.theme.ink);
        memberLabel.setMaxLines(2); sheet.content.addView(memberLabel);
        TextView description = sheet.text("Save a revised ZIP beside the original. The original stays unchanged.", 13, sheet.theme.muted);
        description.setPadding(0, sheet.dp(5), 0, sheet.dp(9)); sheet.content.addView(description);
        TextView status = sheet.text("Checking the archive…", 13, sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        EditText editor = new EditText(activity);
        editor.setContentDescription("ZIP text content");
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
        sheet.action("Close", false, false, null);
        Button save = sheet.action("Save revised copy", true, false, null);
        save.setEnabled(false);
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
                        status.setText("");
                        editor.setText(draft.text); editor.setVisibility(View.VISIBLE); save.setEnabled(true);
                        save.setOnClickListener(view -> save(context, worker, main, sheet, editor, status, save, draft));
                    });
                } catch (Exception failure) {
                    main.post(() -> { if (sheet.isShowing()) status.setText(reason(failure, "This ZIP text can't be edited here.")); });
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

    private static void save(Context context, ExecutorService worker, Handler main, AppSheet sheet, EditText editor,
                             TextView status, Button save, ArchiveEditedCopy.Draft draft) {
        String text = editor.getText().toString();
        if (text.equals(draft.text)) { status.setText(R.string.ui_no_changes_to_save); return; }
        status.setText(R.string.ui_writing_and_checking_the_revised_zip);
        save.setEnabled(false); editor.setEnabled(false);
        try {
            worker.execute(() -> {
                try {
                    String output = ArchiveEditedCopy.save(context, draft, text);
                    try { FileIndex.get(context).reconcilePaths(Collections.singletonList(output)); }
                    catch (RuntimeException unavailable) { /* A saved copy is not undone by an unavailable index. */ }
                    String name = new File(output).getName();
                    main.post(() -> {
                        Toast.makeText(context, "Saved " + name + " beside the original.", Toast.LENGTH_LONG).show();
                        if (sheet.isShowing()) sheet.dismiss();
                    });
                } catch (Exception failure) {
                    main.post(() -> {
                        String message = reason(failure, "The revised copy wasn't saved. The original wasn't changed.");
                        if (sheet.isShowing()) { status.setText(message); save.setEnabled(true); editor.setEnabled(true); }
                        else Toast.makeText(context, message, Toast.LENGTH_LONG).show();
                    });
                }
            });
        } catch (RejectedExecutionException unavailable) {
            status.setText(R.string.audio_join_busy);
            save.setEnabled(true); editor.setEnabled(true);
        }
    }

    private static String reason(Exception failure, String fallback) {
        String message = failure instanceof IOException ? failure.getMessage() : null;
        return message == null || message.isEmpty() ? fallback : message;
    }
}
