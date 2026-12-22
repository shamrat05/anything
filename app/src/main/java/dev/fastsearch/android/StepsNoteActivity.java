package dev.fastsearch.android;

import android.app.Activity;
import android.os.Bundle;

/** Health Connect opens this when someone asks why the app wants to read steps. */
public final class StepsNoteActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        AppSheet sheet = new AppSheet(this, getString(R.string.today_steps));
        ToolScreenStyle ui = new ToolScreenStyle(this, sheet.theme);
        ui.add(sheet.content, ui.text(getString(R.string.steps_note), 16, sheet.theme.ink), 4);
        sheet.setOnDismissListener(closed -> finish());
        sheet.show();
    }
}
