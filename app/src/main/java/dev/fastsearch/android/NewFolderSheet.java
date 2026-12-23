package dev.fastsearch.android;

import android.app.Activity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.io.File;
import java.util.concurrent.Executor;
import org.json.JSONObject;

/** Asks for a name and makes one folder, with root only where the app itself may not write. */
final class NewFolderSheet {
    private NewFolderSheet() {}

    static AppSheet show(Activity activity, String parent, String shownParent, boolean root, Executor worker, Runnable created) {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.home_new_folder));
        sheet.content.addView(sheet.text(shownParent, 13, sheet.theme.muted));
        EditText name = new Controls.Field(activity);
        name.setSingleLine();
        name.setHint(R.string.home_new_folder);
        name.setContentDescription(activity.getString(R.string.home_new_folder));
        sheet.content.addView(name, new LinearLayout.LayoutParams(-1, -2));
        sheet.action(activity.getString(R.string.home_cancel), false, false, null);
        Button create = sheet.action(activity.getString(R.string.home_new_folder), true, false, null);
        create.setOnClickListener(view -> {
            String value = name.getText().toString().trim();
            try {
                dev.fastsearch.core.RenameRules.validate(value);
            } catch (IllegalArgumentException invalid) {
                name.setError(FailureText.display(activity, invalid.getMessage()));
                return;
            }
            create.setEnabled(false);
            try {
                worker.execute(() -> {
                    File folder = new File(parent, value);
                    boolean exists = folder.exists(), made = !exists && folder.mkdir();
                    if (!exists && !made && root) try (FileOperationProcess process = new FileOperationProcess(activity.getApplicationContext(),
                            new JSONObject().put("mode", "mkdir").put("path", folder.getPath()), true, null)) {
                        JSONObject result = process.run();
                        made = result.optBoolean("ok");
                        exists = result.optBoolean("exists");
                    } catch (Exception refused) { /* Reported below. */ }
                    boolean done = made, taken = exists;
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        if (!done) {
                            name.setError(activity.getString(taken ? R.string.home_new_folder_exists : R.string.home_new_folder_failed));
                            create.setEnabled(true);
                            return;
                        }
                        sheet.dismiss();
                        created.run();
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException busy) {
                name.setError(activity.getString(R.string.home_file_access_is_busy));
                create.setEnabled(true);
            }
        });
        sheet.show();
        name.requestFocus();
        if (sheet.getWindow() != null) sheet.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        return sheet;
    }
}
