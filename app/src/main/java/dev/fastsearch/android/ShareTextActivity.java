package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.GridLayout;
import android.widget.TextView;

/** Words that another app shares, or that were marked there. An invitation becomes a meeting; anything else gets what can be done with it. */
public final class ShareTextActivity extends Activity {
    static final String INSIDE = "dev.fastsearch.android.SHARED_TEXT";
    static Intent intent(Context context, String text) { return new Intent(context, ShareTextActivity.class).setAction(INSIDE).putExtra(Intent.EXTRA_TEXT, text); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent given = getIntent();
        CharSequence marked = Intent.ACTION_PROCESS_TEXT.equals(given.getAction()) ? given.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT) : given.getCharSequenceExtra(Intent.EXTRA_TEXT);
        String subject = given.getStringExtra(Intent.EXTRA_SUBJECT), text = marked == null ? "" : marked.toString().trim();
        if (text.isEmpty() && subject != null) text = subject;
        if (text.isEmpty()) { finish(); return; }
        SmartText read = SmartText.read(text, System.currentTimeMillis());
        if (subject != null && !subject.trim().isEmpty() && !text.startsWith(subject)) read.title = subject.trim();
        if (read.meeting) {
            Reminders.Item item = PlanSheet.draft(read, true);
            // An invitation without a time still needs one from its reader, so nothing is saved by itself.
            PlanSheet.open(this, item, saved -> {}).setOnDismissListener(closed -> leave());
            return;
        }
        AppSheet sheet = new AppSheet(this, getString(R.string.find_shared));
        ToolScreenStyle ui = new ToolScreenStyle(this, sheet.theme);
        TextView words = ui.text(text, 15, sheet.theme.ink);
        words.setMaxLines(4);
        words.setEllipsize(TextUtils.TruncateAt.END);
        words.setBackground(AppSheet.shape(sheet.theme.card, ui.dp(22)));
        ui.inset(words, 16, 14);
        ui.add(sheet.content, words, 0);
        GridLayout grid = new GridLayout(this);
        grid.setColumnCount(4);
        for (SmartActions.Act act : new SmartActions(this, sheet.theme, () -> {}).of(read, false)) {
            GridLayout.LayoutParams at = new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f));
            at.width = 0;
            at.setMargins(0, ui.dp(6), 0, ui.dp(6));
            boolean stays = act.id.equals("remind") || act.id.equals("meeting");
            grid.addView(SmartActions.cell(this, ui, sheet.theme, act.icon, act.label, () -> {
                act.run.run();
                if (stays) sheet.hide(); else sheet.dismiss();
            }), at);
        }
        ui.add(sheet.content, grid, 10);
        sheet.setOnDismissListener(closed -> leave());
        sheet.show();
        over = sheet;
    }
    private AppSheet over;
    /** The question for notifications is put to this window, so it stays until that is answered. */
    void leave() { if (!asking) finish(); }
    private boolean asking;
    void ask() { asking = true; }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) { super.onRequestPermissionsResult(request, permissions, grants); finish(); }
    @Override protected void onDestroy() { if (over != null) { over.setOnDismissListener(null); over.dismiss(); } super.onDestroy(); }
}
