package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.text.InputType;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Setting up sync and looking after it. The person chooses the place; the place never learns what is in there. */
final class SyncSheet {
    private final Activity activity;
    private final SyncVault vault;
    private final Runnable back;
    /** @param back where the back arrow leads, or null */
    SyncSheet(Activity activity, Runnable back) { this.activity = activity; this.back = back; vault = new SyncVault(activity); }

    private String text(int id, Object... values) { return activity.getString(id, values); }
    private String problem(String message) { return FailureText.display(activity, message); }
    private AppSheet sheet(int title, Runnable to) {
        AppSheet sheet = new AppSheet(activity, text(title));
        if (to != null) {
            sheet.headerLead(new ToolScreenStyle(activity, sheet.theme).back(() -> { sheet.dismiss(); to.run(); }));
            sheet.setBackNavigation(() -> { sheet.dismiss(); to.run(); return true; });
        }
        return sheet;
    }
    private boolean gone() { return activity.isFinishing() || activity.isDestroyed(); }

    void show() { if (vault.on()) status(); else choose(); }

    private void choose() {
        AppSheet sheet = sheet(R.string.sync_title, back);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.hero(R.drawable.ic_connected_folder, ui.title(text(R.string.sync_hero), 18), ui.text(text(R.string.sync_hero_detail), 14, sheet.theme.muted)), 0);
        ui.add(sheet.content, ui.row(R.drawable.ic_connected_folder, "Nextcloud", text(R.string.sync_nextcloud), () -> { sheet.dismiss(); nextcloud(""); }), 14);
        ui.add(sheet.content, ui.row(R.drawable.ic_navigation_globe, "WebDAV", text(R.string.sync_webdav), () -> { sheet.dismiss(); webdav(); }), 6);
        ui.add(sheet.content, ui.row(R.drawable.ic_folder, text(R.string.sync_folder), text(R.string.sync_folder_detail), () -> { sheet.dismiss(); folder(); }), 6);
        ui.add(sheet.content, ui.row(R.drawable.ic_help_center, text(R.string.sync_find), text(R.string.sync_find_detail), () -> { sheet.dismiss(); page(URI.create("https://nextcloud.com/sign-up/")); }), 14);
        sheet.show();
    }
    private void page(URI address) { activity.startActivity(BrowserActivity.openAddress(activity, address)); }

    private EditText field(AppSheet sheet, int hint, int type) {
        EditText field = new Controls.Field(activity);
        field.setSingleLine(); field.setSaveEnabled(false); field.setHint(text(hint));
        field.setInputType(InputType.TYPE_CLASS_TEXT | type);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(-1, sheet.dp(54));
        place.topMargin = sheet.dp(8);
        sheet.content.addView(field, place);
        return field;
    }

    private interface Job<T> { T run() throws Exception; }
    private interface Done<T> { void with(T result); }
    /** Runs off the screen while a sheet says so. Closing the sheet gives up. */
    private <T> void wait(int title, Job<T> job, Done<T> done, Runnable again) {
        AppSheet sheet = sheet(title, null);
        LinearLayout middle = new LinearLayout(activity);
        middle.setGravity(Gravity.CENTER);
        middle.addView(new Controls.Busy(activity), new LinearLayout.LayoutParams(sheet.dp(44), sheet.dp(44)));
        middle.setPadding(0, sheet.dp(18), 0, sheet.dp(26));
        sheet.content.addView(middle);
        AtomicBoolean over = new AtomicBoolean();
        Thread thread = new Thread(() -> {
            T result = null; String failed = null;
            try { result = job.run(); } catch (Exception problem) { failed = SyncVault.explain(problem); }
            T value = result; String message = failed;
            activity.runOnUiThread(() -> {
                if (!over.compareAndSet(false, true) || gone()) return;
                sheet.dismiss();
                if (message == null) done.with(value); else failed(message, again);
            });
        }, "sync-setup");
        sheet.setOnDismissListener(closed -> { if (over.compareAndSet(false, true)) thread.interrupt(); });
        sheet.show();
        thread.start();
    }
    private void failed(String message, Runnable again) {
        AppSheet sheet = sheet(R.string.sync_title, this::show);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(problem(message), 15, sheet.theme.ink), 4);
        sheet.action(text(R.string.sync_again), true, false, again);
        sheet.show();
    }

    private void nextcloud(String before) {
        AppSheet sheet = sheet(R.string.sync_server, this::choose);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(R.string.sync_server_detail), 14, sheet.theme.muted), 0);
        EditText address = field(sheet, R.string.sync_server_hint, InputType.TYPE_TEXT_VARIATION_URI);
        address.setText(before);
        sheet.action(text(R.string.sync_next), true, false, null).setOnClickListener(view -> {
            String typed = address.getText().toString();
            URI server = SyncPlace.WebDav.address(typed);
            if (server == null) { address.setError(text(R.string.sync_server_wrong)); return; }
            sheet.dismiss();
            wait(R.string.sync_connecting, () -> SyncPlace.WebDav.approval(server), approval -> approve(approval, () -> nextcloud(typed)), () -> nextcloud(typed));
        });
        sheet.show();
    }
    /** The sign-in itself happens on the server's own page, here or on any phone that scans the code. */
    private void approve(SyncPlace.WebDav.Approval approval, Runnable again) {
        AppSheet sheet = sheet(R.string.sync_approve, null);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(R.string.sync_approve_detail), 14, sheet.theme.muted), 0);
        ImageView code = new ImageView(activity);
        code.setImageBitmap(qr(approval.page.toASCIIString()));
        code.setScaleType(ImageView.ScaleType.FIT_CENTER);
        code.setContentDescription(text(R.string.sync_approve_code));
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(ui.dp(190), ui.dp(190));
        place.gravity = Gravity.CENTER_HORIZONTAL; place.topMargin = ui.dp(14);
        sheet.content.addView(code, place);
        ui.add(sheet.content, ui.row(R.drawable.ic_browser_external, text(R.string.sync_approve_here), approval.page.getHost(), () -> { sheet.setOnDismissListener(null); sheet.dismiss(); page(approval.page); }), 14);
        AtomicBoolean over = new AtomicBoolean();
        sheet.setOnDismissListener(closed -> over.set(true));
        sheet.show();
        new Thread(() -> {
            long until = System.currentTimeMillis() + 19 * 60_000L;
            while (!over.get() && !gone() && System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(2_000);
                    String[] account = SyncPlace.WebDav.approved(approval);
                    if (account == null) continue;
                    activity.runOnUiThread(() -> {
                        if (over.getAndSet(true) || gone()) return;
                        if (sheet.isShowing()) sheet.dismiss();
                        activity.startActivity(new Intent(activity, activity.getClass()).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                        connect(account[0], account[1], account[2], again);
                    });
                    return;
                } catch (InterruptedException stopped) { return; }
                catch (IOException refused) {
                    if (SyncVault.dropped(refused)) continue; // Asked again in a moment.
                    activity.runOnUiThread(() -> { if (over.getAndSet(true) || gone()) return; if (sheet.isShowing()) sheet.dismiss(); failed(refused.getMessage(), again); });
                    return;
                }
            }
        }, "sync-approval").start();
    }
    private static Bitmap qr(String text) {
        try {
            BitMatrix dots = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0);
            int size = dots.getWidth(), scale = Math.max(1, 720 / size);
            Bitmap small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) small.setPixel(x, y, dots.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
            return Bitmap.createScaledBitmap(small, size * scale, size * scale, false);
        } catch (com.google.zxing.WriterException | IllegalArgumentException tooLong) { return null; }
    }

    private void webdav() {
        AppSheet sheet = sheet(R.string.sync_webdav_title, this::choose);
        EditText address = field(sheet, R.string.sync_webdav_address, InputType.TYPE_TEXT_VARIATION_URI), user = field(sheet, R.string.sync_user, InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS), password = field(sheet, R.string.sync_password, InputType.TYPE_TEXT_VARIATION_PASSWORD);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(R.string.sync_webdav_note), 13, sheet.theme.muted), 10);
        sheet.action(text(R.string.sync_next), true, false, null).setOnClickListener(view -> {
            URI server = SyncPlace.WebDav.address(address.getText().toString());
            if (server == null) { address.setError(text(R.string.sync_server_wrong)); return; }
            sheet.dismiss();
            connect(server.toASCIIString(), user.getText().toString().trim(), password.getText().toString(), this::webdav);
        });
        sheet.show();
    }
    private void folder() {
        File folder = new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "AnythingSync");
        AppSheet sheet = sheet(R.string.sync_folder, this::choose);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(R.string.sync_folder_note), 14, sheet.theme.muted), 0);
        EditText path = field(sheet, R.string.sync_folder, InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        path.setText(folder.getPath());
        // A vault that another app already copied here is what this device should join.
        new Thread(() -> {
            File found = present(android.os.Environment.getExternalStorageDirectory(), 3);
            if (found != null) activity.runOnUiThread(() -> { if (path.getText().toString().equals(folder.getPath())) path.setText(found.getPath()); });
        }, "sync-folder").start();
        sheet.action(text(R.string.sync_next), true, false, null).setOnClickListener(view -> {
            String chosen = path.getText().toString().trim();
            if (!chosen.startsWith("/storage/") && !chosen.startsWith("/sdcard/")) { path.setError(text(R.string.sync_folder_wrong)); return; }
            sheet.dismiss();
            connect(chosen, "", "", this::folder);
        });
        sheet.show();
    }

    private static File present(File folder, int depth) {
        if (depth < 3 && new File(folder, "vault.json").isFile()) return folder;
        File[] inside = depth == 0 ? null : folder.listFiles();
        if (inside != null) for (File next : inside) if (next.isDirectory() && !next.getName().startsWith(".") && !next.getName().equals("Android")) {
            File found = present(next, depth - 1);
            if (found != null) return found;
        }
        return null;
    }
    private void connect(String address, String user, String password, Runnable again) {
        wait(R.string.sync_connecting, () -> SyncVault.exists(SyncVault.place(address, user, password)), exists -> passphrase(address, user, password, exists), again);
    }
    private void passphrase(String address, String user, String password, boolean exists) {
        AppSheet sheet = sheet(exists ? R.string.sync_unlock : R.string.sync_passphrase, this::choose);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(exists ? R.string.sync_unlock_detail : R.string.sync_passphrase_detail), 14, sheet.theme.muted), 0);
        // Shown while it is typed: a hidden mistake would lock everything for good.
        EditText phrase = field(sheet, R.string.sync_passphrase_hint, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (!exists) ui.add(sheet.content, ui.row(R.drawable.ic_menu_auto, text(R.string.sync_suggest), text(R.string.sync_suggest_detail), () -> phrase.setText(suggestion())), 10);
        Controls.Tick kept = new Controls.Tick(activity);
        kept.setText(R.string.sync_kept); kept.setTextSize(14); kept.setTextColor(sheet.theme.ink); kept.setMinHeight(ui.dp(52));
        if (!exists) ui.add(sheet.content, kept, 6);
        sheet.action(text(exists ? R.string.sync_unlock_action : R.string.sync_start), true, false, null).setOnClickListener(view -> {
            String typed = phrase.getText().toString().trim();
            if (typed.length() < 10) { phrase.setError(text(R.string.sync_passphrase_short)); return; }
            if (!exists && !kept.isChecked()) { kept.setTextColor(IconShape.solid(sheet.theme, IconShape.RED)); kept.requestFocus(); return; }
            sheet.dismiss();
            wait(R.string.sync_locking, () -> { vault.start(address, user, password, typed.toCharArray()); return true; }, done -> { vault.run(null); status(); }, () -> passphrase(address, user, password, exists));
        });
        sheet.show();
    }
    /** A hundred random bits, without letters and digits that look alike. */
    private static String suggestion() {
        String letters = "abcdefghjkmnpqrstuvwxyz23456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder phrase = new StringBuilder();
        for (int i = 0; i < 20; i++) { if (i > 0 && i % 5 == 0) phrase.append('-'); phrase.append(letters.charAt(random.nextInt(letters.length()))); }
        return phrase.toString();
    }

    private String ago(long time) {
        long now = System.currentTimeMillis();
        return now - time < DateUtils.MINUTE_IN_MILLIS ? text(R.string.sync_just_now) : DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString();
    }
    private void status() {
        AppSheet sheet = sheet(R.string.sync_title, back);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        TextView state = ui.title("", 17), detail = ui.text("", 13, sheet.theme.muted);
        LinearLayout hero = ui.hero(R.drawable.ic_check, state, detail);
        ui.add(sheet.content, hero, 0);
        LinearLayout others = ui.column();
        Runnable[] refresh = new Runnable[1];
        LinearLayout now = ui.row(R.drawable.ic_refresh, text(R.string.sync_now), vault.where(), () -> { if (SyncVault.busy()) return; vault.run(problem -> { if (sheet.isShowing()) refresh[0].run(); }); refresh[0].run(); });
        refresh[0] = () -> {
            boolean busy = SyncVault.busy();
            String problem = vault.problem();
            state.setText(text(busy ? R.string.sync_running : !problem.isEmpty() ? R.string.sync_stopped : vault.last() == 0 ? R.string.sync_ready : R.string.sync_done));
            detail.setText(busy ? text(R.string.sync_locked_note) : !problem.isEmpty() ? problem(problem) : vault.last() == 0 ? text(R.string.sync_locked_note) : ago(vault.last()));
            others.removeAllViews();
            List<SyncVault.Device> devices = vault.devices();
            for (SyncVault.Device device : devices) ui.add(others, ui.row(R.drawable.ic_device_info, device.name, ago(device.time), () -> device(device, sheet)), 6);
            if (devices.isEmpty()) ui.add(others, ui.text(text(R.string.sync_first_device), 13, sheet.theme.muted), 6);
            if (busy) sheet.content.postDelayed(() -> { if (sheet.isShowing()) refresh[0].run(); }, 700);
        };
        ui.add(sheet.content, now, 12);
        int[] parts = {SyncVault.PAGES, SyncVault.NOTES, SyncVault.STUDY, SyncVault.SETTINGS}, names = {R.string.sync_pages, R.string.sync_notes, R.string.sync_study, R.string.sync_settings};
        int[] icons = {R.drawable.ic_bookmark, R.drawable.ic_note, R.drawable.ic_type_book, R.drawable.ic_drawer_settings};
        ui.add(sheet.content, ui.title(text(R.string.sync_what), 14), 16);
        for (int i = 0; i < parts.length; i++) {
            int part = parts[i];
            Controls.Toggle toggle = new Controls.Toggle(activity);
            toggle.setText(names[i]); toggle.setTextSize(14);
            android.graphics.drawable.Drawable mark = IconShape.of(activity, sheet.theme, icons[i], 34);
            mark.setBounds(0, 0, ui.dp(34), ui.dp(34));
            toggle.setCompoundDrawablesRelative(mark, null, null, null); toggle.setCompoundDrawablePadding(ui.dp(12));
            toggle.setChecked((vault.parts() & part) != 0);
            toggle.setOnCheckedChangeListener((view, on) -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); vault.parts(on ? vault.parts() | part : vault.parts() & ~part); });
            ui.add(sheet.content, toggle, 2);
        }
        ui.add(sheet.content, ui.title(text(R.string.sync_devices), 14), 16);
        ui.add(sheet.content, others, 0);
        ui.add(sheet.content, ui.row(R.drawable.ic_close, text(R.string.sync_off), text(R.string.sync_off_detail), () -> { sheet.dismiss(); off(); }), 16);
        refresh[0].run();
        sheet.show();
    }
    private void device(SyncVault.Device device, AppSheet from) {
        AppSheet sheet = sheet(R.string.sync_devices, null);
        sheet.retitle(device.name);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        for (String tab : device.tabs) {
            URI uri = BrowserRules.browsingHttps(tab);
            String site = uri.getHost().startsWith("www.") ? uri.getHost().substring(4) : uri.getHost();
            ui.add(sheet.content, ui.row(new BrowserStart.Letter(activity, sheet.theme, site, 40), site, uri.getPath().length() > 1 ? uri.getPath() : null, null, () -> { sheet.dismiss(); from.dismiss(); page(uri); }), 6);
        }
        if (device.tabs.isEmpty()) ui.add(sheet.content, ui.text(text(R.string.sync_no_tabs), 14, sheet.theme.muted), 0);
        ui.add(sheet.content, ui.row(R.drawable.ic_delete, text(R.string.sync_remove_device), text(R.string.sync_remove_device_detail), () -> { sheet.dismiss(); vault.remove(device, problem -> { if (gone()) return; from.dismiss(); if (problem.isEmpty()) status(); else failed(problem, this::status); }); }), 16);
        sheet.show();
    }
    private void off() {
        AppSheet sheet = sheet(R.string.sync_off, this::status);
        ToolScreenStyle ui = new ToolScreenStyle(activity, sheet.theme);
        ui.add(sheet.content, ui.text(text(R.string.sync_off_note), 14, sheet.theme.muted), 0);
        Controls.Tick all = new Controls.Tick(activity);
        all.setText(R.string.sync_erase); all.setTextSize(14); all.setTextColor(sheet.theme.ink); all.setMinHeight(ui.dp(52));
        ui.add(sheet.content, all, 8);
        sheet.action(text(R.string.browser_workspace_cancel), false, false, this::status);
        sheet.action(text(R.string.sync_off), true, true, () -> {
            if (!all.isChecked()) { vault.stop(); return; }
            wait(R.string.sync_erasing, () -> { vault.erase(); return true; }, done -> vault.stop(), this::off);
        });
        sheet.show();
    }
}
