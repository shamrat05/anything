package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** QA-only local metadata review. No file publication, peer traffic, tracker handoff, or jobs. */
final class BrowserTorrentReviewSheet {
    private static final String QA_PACKAGE = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final int FILES_PER_PAGE = 16;
    private static final long READ_TIMEOUT_MS = 15_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor READER = new ThreadPoolExecutor(
            0, 1, 15, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "anything-qa-torrent-review");
                thread.setDaemon(true);
                return thread;
            });

    private BrowserTorrentReviewSheet() {}

    static boolean available(Context context) {
        return BuildConfig.DEBUG && context != null && QA_PACKAGE.equals(context.getPackageName());
    }

    private static boolean canShow(Activity activity) {
        return Looper.myLooper() == Looper.getMainLooper()
                && activity instanceof BrowserActivity
                && ((BrowserActivity) activity).torrentReviewEnabled()
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    /** Called only after the user selects a standalone local document using the SAF picker. */
    static boolean showTorrent(Activity activity, Uri approved) {
        if (!canShow(activity)) return false;
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.browser_torrent_review_title));
        sheet.action(activity.getString(R.string.browser_torrent_review_done), true, false, null);
        if (!localDocument(activity, approved)) {
            add(sheet, activity.getString(R.string.browser_torrent_review_local_only), true);
            sheet.show();
            return true;
        }
        Review review = new Review(activity, sheet);
        sheet.setOnDismissListener(dialog -> review.cancel());
        add(sheet, activity.getString(R.string.browser_torrent_review_loading), true);
        sheet.show();
        review.start(approved);
        return true;
    }

    static boolean showMagnetEditor(Activity activity) {
        if (!canShow(activity)) return false;
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.browser_torrent_review_magnet_title));
        add(sheet, activity.getString(R.string.browser_torrent_review_only), true);
        EditText edit = new Controls.Field(activity);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setHint(R.string.browser_torrent_review_magnet_hint);
        edit.setSingleLine(true);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(BrowserTorrentIntake.MAX_MAGNET_CHARS + 1)});
        edit.setTextColor(sheet.theme.ink);
        sheet.content.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        sheet.action(activity.getString(R.string.browser_torrent_review_done), false, false, null);
        sheet.action(activity.getString(R.string.browser_torrent_review_inspect), true, false,
                () -> reviewMagnet(activity, edit.getText().toString()));
        sheet.show();
        return true;
    }

    private static void reviewMagnet(Activity activity, String supplied) {
        if (!canShow(activity)) return;
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.browser_torrent_review_magnet_title));
        add(sheet, activity.getString(R.string.browser_torrent_review_only), true);
        try {
            BrowserTorrentIntake.Magnet magnet = BrowserTorrentIntake.readMagnet(supplied);
            if (magnet.displayName != null) add(sheet,
                    activity.getString(R.string.browser_torrent_review_magnet_unverified_name, magnet.displayName), false);
            showHash(sheet, magnet.infoHashHex);
            add(sheet, activity.getString(R.string.browser_torrent_review_magnet_no_files), true);
            if (magnet.ignoredOptions) add(sheet,
                    activity.getString(R.string.browser_torrent_review_magnet_ignored), true);
        } catch (BrowserTorrentIntake.Rejected invalid) {
            add(sheet, activity.getString(invalid.reason == BrowserTorrentIntake.Why.LIMIT
                    ? R.string.browser_torrent_review_invalid_size : R.string.browser_torrent_review_invalid), true);
        }
        sheet.action(activity.getString(R.string.browser_torrent_review_done), true, false, null);
        sheet.show();
    }

    private static boolean localDocument(Context context, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getQuery() != null || uri.getFragment() != null) return false;
        String authority = uri.getEncodedAuthority();
        if (!"com.android.externalstorage.documents".equals(authority)
                && !"com.android.providers.downloads.documents".equals(authority)) return false;
        try {
            // A single picker document only. Do not enumerate a directory or accept arbitrary providers.
            List<String> path = uri.getPathSegments();
            return path.size() == 2 && "document".equals(path.get(0)) && DocumentsContract.isDocumentUri(context, uri);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static Model readDocument(Context context, Uri approved) throws IOException, BrowserTorrentIntake.Rejected {
        ParcelFileDescriptor file = context.getContentResolver().openFileDescriptor(approved, "r");
        if (file == null) throw new IOException("Missing local document.");
        try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(file)) {
            int limit = BrowserTorrentIntake.MAX_METADATA_BYTES;
            StructStat stat;
            try { stat = Os.fstat(file.getFileDescriptor()); }
            catch (ErrnoException failure) { throw new IOException("Could not inspect the selected file.", failure); }
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size <= 0) throw new IOException("Expected a local regular file.");
            if (stat.st_size > limit) throw new BrowserTorrentIntake.Rejected(BrowserTorrentIntake.Why.LIMIT);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
            byte[] part = new byte[8192];
            for (;;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Review closed.");
                int n = input.read(part, 0, Math.min(part.length, limit - bytes.size() + 1));
                if (n < 0) break;
                if (n == 0) throw new IOException("The document stopped responding.");
                if (n > limit - bytes.size()) throw new BrowserTorrentIntake.Rejected(BrowserTorrentIntake.Why.LIMIT);
                bytes.write(part, 0, n);
            }
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Review closed.");
            if (stat.st_size != bytes.size()) throw new IOException("The selected file changed during review.");
            return new Model(BrowserTorrentIntake.readTorrent(bytes.toByteArray()));
        }
    }

    private static final class Folder {
        final Folder parent;
        final String name;
        final LinkedHashMap<String, Folder> folders = new LinkedHashMap<>();
        final ArrayList<Integer> files = new ArrayList<>();

        Folder(Folder parent, String name) {
            this.parent = parent;
            this.name = name;
        }

        Folder child(String name) {
            Folder result = folders.get(name);
            if (result == null) {
                result = new Folder(this, name);
                folders.put(name, result);
            }
            return result;
        }

        boolean contains(Folder candidate) {
            for (Folder cursor = candidate; cursor != null; cursor = cursor.parent) {
                if (cursor == this) return true;
            }
            return false;
        }

        String displayPath() {
            List<String> names = new ArrayList<>();
            for (Folder cursor = this; cursor != null; cursor = cursor.parent) names.add(cursor.name);
            java.util.Collections.reverse(names);
            return String.join("/", names);
        }
    }

    private static final class Model {
        final BrowserTorrentIntake.Torrent torrent;
        final Folder root;
        final Folder[] owner;

        Model(BrowserTorrentIntake.Torrent torrent) {
            this.torrent = torrent;
            root = new Folder(null, torrent.name);
            owner = new Folder[torrent.files.size()];
            for (int i = 0; i < torrent.files.size(); i++) {
                List<String> path = torrent.files.get(i).path;
                Folder folder = root;
                for (int j = 1; j < path.size() - 1; j++) folder = folder.child(path.get(j));
                owner[i] = folder;
                folder.files.add(i);
            }
        }
    }

    private static final class Review {
        private final Activity activity;
        private final AppSheet sheet;
        private final NumberFormat number;
        private final Runnable timeout = this::timedOut;
        private FutureTask<Void> reading;
        private Model model;
        private Folder folder;
        private final BitSet selected = new BitSet();
        private long selectedBytes;
        private int page;
        private TextView summary;
        private boolean readingFinished;

        Review(Activity activity, AppSheet sheet) {
            this.activity = activity;
            this.sheet = sheet;
            number = NumberFormat.getIntegerInstance(activity.getResources().getConfiguration().getLocales().get(0));
        }

        void start(Uri approved) {
            Context app = activity.getApplicationContext();
            WeakReference<Review> self = new WeakReference<>(this);
            reading = new FutureTask<>(() -> {
                Model result = null;
                int error = R.string.browser_torrent_review_invalid;
                try {
                    result = readDocument(app, approved);
                } catch (BrowserTorrentIntake.Rejected invalid) {
                    if (invalid.reason == BrowserTorrentIntake.Why.LIMIT) error = R.string.browser_torrent_review_invalid_size;
                } catch (IOException | RuntimeException unavailable) {
                    error = R.string.browser_torrent_review_read_failed;
                }
                Model model = result;
                int notice = error;
                MAIN.post(() -> {
                    Review review = self.get();
                    if (review != null) review.complete(model, notice);
                });
                return null;
            });
            try {
                READER.execute(reading);
                MAIN.postDelayed(timeout, READ_TIMEOUT_MS);
            } catch (RejectedExecutionException busy) {
                complete(null, R.string.browser_torrent_review_busy);
            }
        }

        void cancel() {
            readingFinished = true;
            MAIN.removeCallbacks(timeout);
            if (reading != null) reading.cancel(true);
            reading = null;
        }

        private void timedOut() {
            if (readingFinished) return;
            cancel();
            if (showing()) showError(R.string.browser_torrent_review_read_failed);
            else dismissIfRevoked();
        }

        private void complete(Model result, int error) {
            if (readingFinished) return;
            readingFinished = true;
            reading = null;
            MAIN.removeCallbacks(timeout);
            if (!showing()) { dismissIfRevoked(); return; }
            if (result == null) { showError(error); return; }
            model = result;
            folder = model.root;
            render();
        }

        private boolean showing() {
            return canShow(activity) && sheet.isShowing();
        }

        private void dismissIfRevoked() {
            if (!activity.isFinishing() && !activity.isDestroyed() && sheet.isShowing()) sheet.dismiss();
        }

        private void showError(int text) {
            sheet.content.removeAllViews();
            add(sheet, activity.getString(text), true);
        }

        private void open(Folder destination) {
            if (!showing()) { dismissIfRevoked(); return; }
            if (destination == null) return;
            folder = destination;
            page = 0;
            render();
        }

        private void render() {
            if (!showing()) { dismissIfRevoked(); return; }
            sheet.content.removeAllViews();
            add(sheet, activity.getString(R.string.browser_torrent_review_only), true);
            if (model.torrent.privateTorrent) add(sheet, activity.getString(R.string.browser_torrent_review_private), true);
            showHash(sheet, model.torrent.infoHashHex);
            add(sheet, activity.getString(R.string.browser_torrent_review_torrent_location, folder.displayPath()), false);
            summary = add(sheet, "", false);
            refreshSelection();

            Button up = button(activity, R.string.browser_torrent_review_parent, () -> open(folder.parent));
            up.setEnabled(folder.parent != null);
            sheet.content.addView(up);
            LinearLayout choose = buttons();
            choose.addView(button(activity, R.string.browser_torrent_review_select_folder, () -> selectFolder(true)), fill());
            choose.addView(button(activity, R.string.browser_torrent_review_clear_folder, () -> selectFolder(false)), fill());
            sheet.content.addView(choose);

            List<Folder> folders = new ArrayList<>(folder.folders.values());
            int size = folders.size() + folder.files.size();
            int pages = Math.max(1, (size + FILES_PER_PAGE - 1) / FILES_PER_PAGE);
            add(sheet, activity.getString(R.string.browser_torrent_review_page, number.format(page + 1), number.format(pages)), true);
            LinearLayout pager = buttons();
            Button back = button(activity, R.string.browser_torrent_review_prev, () -> { if (page > 0) --page; render(); });
            Button next = button(activity, R.string.browser_torrent_review_next, () -> { if (page + 1 < pages) ++page; render(); });
            back.setEnabled(page > 0);
            next.setEnabled(page + 1 < pages);
            pager.addView(back, fill());
            pager.addView(next, fill());
            sheet.content.addView(pager);

            int first = page * FILES_PER_PAGE;
            for (int i = first; i < Math.min(size, first + FILES_PER_PAGE); i++) {
                if (i < folders.size()) {
                    Folder child = folders.get(i);
                    Button row = button(activity, activity.getString(R.string.browser_torrent_review_open_folder, child.name),
                            () -> open(child));
                    sheet.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
                    continue;
                }
                int id = folder.files.get(i - folders.size());
                BrowserTorrentIntake.FileEntry file = model.torrent.files.get(id);
                CheckBox box = new Controls.Tick(activity);
                box.setTextColor(sheet.theme.ink);
                box.setMinHeight(sheet.dp(48));
                box.setText(activity.getString(R.string.browser_torrent_review_file,
                        file.path.get(file.path.size() - 1), Formatter.formatFileSize(activity, file.length)));
                box.setChecked(selected.get(id));
                box.setOnCheckedChangeListener((row, checked) -> {
                    if (!showing()) { dismissIfRevoked(); return; }
                    setSelected(id, checked);
                    refreshSelection();
                });
                sheet.content.addView(box, new LinearLayout.LayoutParams(-1, -2));
            }
        }

        private LinearLayout buttons() {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            return row;
        }

        private void setSelected(int id, boolean checked) {
            if (selected.get(id) == checked) return;
            selected.set(id, checked);
            long bytes = model.torrent.files.get(id).length;
            selectedBytes = checked ? selectedBytes + bytes : selectedBytes - bytes;
        }

        private void selectFolder(boolean checked) {
            if (!showing()) { dismissIfRevoked(); return; }
            for (int i = 0; i < model.owner.length; i++) if (folder.contains(model.owner[i])) setSelected(i, checked);
            render();
        }

        private void refreshSelection() {
            summary.setText(activity.getString(R.string.browser_torrent_review_summary,
                    number.format(selected.cardinality()), number.format(model.torrent.files.size()),
                    Formatter.formatFileSize(activity, selectedBytes), number.format(selectedBytes)));
        }
    }

    private static Button button(Activity activity, int label, Runnable click) {
        return button(activity, activity.getString(label), click);
    }

    private static Button button(Activity activity, String label, Runnable click) {
        Button result = new Controls.Key(activity);
        result.setAllCaps(false);
        result.setText(label);
        result.setOnClickListener(view -> click.run());
        return result;
    }

    private static LinearLayout.LayoutParams fill() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private static TextView add(AppSheet sheet, String value, boolean muted) {
        TextView row = sheet.text(value, 14, muted ? sheet.theme.muted : sheet.theme.ink);
        sheet.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private static void showHash(AppSheet sheet, String hash) {
        add(sheet, sheet.getContext().getString(R.string.browser_torrent_review_hash), true);
        TextView code = add(sheet, hash, false);
        code.setTextDirection(View.TEXT_DIRECTION_LTR);
        code.setTextIsSelectable(true);
    }
}
