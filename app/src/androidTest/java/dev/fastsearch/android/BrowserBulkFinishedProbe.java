package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/** Exercises the real finished-entries picker with three disposable, owned local files. */
public final class BrowserBulkFinishedProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String GUARD = "synthetic-bulk-finished";
    private static final String DIRECTORY = "Download/Anything-Bulk-QA/";
    private static final String HISTORY = "browser-download-history";
    private static final String[] IDENTITY = {MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE};

    private boolean authorized;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Context app;
    private ContentResolver resolver;
    private SharedPreferences history;
    private Activity browser;
    private List<Fixture> fixtures;
    private int checks;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        authorized = options != null && GUARD.equals(options.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Throwable failure = null;
        try {
            app = getTargetContext().getApplicationContext();
            require(authorized && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated exact QA identity and guard");
            requireOffline();
            resolver = app.getContentResolver();
            history = app.getSharedPreferences(HISTORY, Context.MODE_PRIVATE);
            String token = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            fixtures = Arrays.asList(new Fixture(token, "A"), new Fixture(token, "B"), new Fixture(token, "C"));
            for (Fixture fixture : fixtures) publish(fixture);
            stage("three exact synthetic files published and read back; launching browser");
            browser = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            stage("browser launched on instrumentation thread");
            runPicker();
            for (Fixture fixture : fixtures) verifyFile(fixture);
            requireOffline();
        } catch (Throwable problem) {
            failure = problem;
        } finally {
            try {
                cleanup();
            } catch (Throwable cleanupFailure) {
                if (failure == null) failure = cleanupFailure; else failure.addSuppressed(cleanupFailure);
            }
        }
        Bundle result = new Bundle();
        result.putString("stream", failure == null ? "\nPASS " + checks + " offline bulk finished checks; selected two rows, "
                + "kept the unselected row, and verified all three original files before fixture cleanup.\n"
                : "\nFAIL bulk finished probe: " + failure.getClass().getSimpleName()
                + (failure instanceof AssertionError ? ": " + failure.getMessage() : "")
                + (failure.getSuppressed().length == 0 ? "" : "; cleanup also needs review") + "\n");
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void requireOffline() {
        ConnectivityManager connection = app.getSystemService(ConnectivityManager.class);
        require(connection != null && connection.getActiveNetwork() == null,
                "disconnect this QA phone from Wi-Fi and cellular for the offline probe");
    }

    private void publish(Fixture fixture) throws Exception {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, fixture.name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, DIRECTORY);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        fixture.uri = resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        require(fixture.uri != null && ownsExact(fixture, true), "fixture insert returned the exact owned pending row");
        require(!history.contains(fixture.uri.toString()), "no preexisting history key for a new fixture URI");
        fixture.ownsHistoryKey = true;
        try (OutputStream output = resolver.openOutputStream(fixture.uri, "w")) {
            require(output != null, "open only our owned fixture for writing");
            output.write(fixture.bytes);
        }
        values.clear();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        require(resolver.update(fixture.uri, values, null, null) == 1, "publish only the exact owned fixture row");
        verifyFile(fixture);
    }

    private void runPicker() {
        clickInBrowser(R.string.browser_workspace_downloads, "open Downloads");
        awaitUi("all three original queue rows", () -> fixtures.stream().allMatch(this::inBrowser));
        stage("all three original rows visible in Downloads");
        openPicker();
        String remove = browser.getString(R.string.browser_interface_remove);
        Fixture first = fixtures.get(0), second = fixtures.get(1), keep = fixtures.get(2);
        onMain(() -> {
            View picker = picker();
            Button action = exact(picker, Button.class, remove);
            require(action != null && !action.isEnabled(), "Remove is disabled without selections");
            CheckBox a = exact(picker, CheckBox.class, first.name), b = exact(picker, CheckBox.class, second.name);
            CheckBox c = exact(picker, CheckBox.class, keep.name);
            require(a != null && b != null && c != null && !a.isChecked() && !b.isChecked() && !c.isChecked(),
                    "all three synthetic rows initially unchecked");
            // CompoundButton toggles even without an OnClickListener, so assert state, not return value.
            require(a.isEnabled() && b.isEnabled(), "synthetic rows are enabled");
            a.performClick();
            b.performClick();
            require(a.isChecked() && b.isChecked() && !c.isChecked() && action.isEnabled(),
                    "two selected and comparator stays unchecked");
            return null;
        });
        require(!hidden(first) && !hidden(second) && !hidden(keep), "toggling checkboxes does not hide entries");
        onMain(() -> { click(exact(picker(), Button.class, remove), "apply actual Remove button"); return null; });
        stage("submitted only the two selected rows to the real picker");
        awaitUi("refreshed queue removes the selected rows and keeps the comparator",
                () -> !inBrowser(first) && !inBrowser(second) && inBrowser(keep));
        require(hidden(first) && hidden(second) && !hidden(keep), "only selected URI keys were hidden");
        openPicker();
        onMain(() -> {
            View picker = picker();
            CheckBox comparator = exact(picker, CheckBox.class, keep.name);
            require(comparator != null && !comparator.isChecked() && exact(picker, CheckBox.class, first.name) == null
                    && exact(picker, CheckBox.class, second.name) == null,
                    "reopened picker offers the comparator, not the hidden rows");
            click(exact(picker, Button.class, browser.getString(R.string.browser_workspace_done)),
                    "close the picker without changing other rows");
            return null;
        });
        stage("verified refreshed queue and reopened picker, about to read back all originals");
    }

    private void openPicker() {
        clickInBrowser(R.string.browser_workspace_download_menu, "open Download menu");
        String settings = browser.getString(R.string.browser_workspace_download_settings);
        String remove = browser.getString(R.string.browser_download_remove_finished);
        String searchLabel = browser.getString(R.string.browser_workspace_settings_search);
        awaitUi("Download settings sheet", () -> ownsDialog(settings) != null);
        onMain(() -> {
            View sheet = ownsDialog(settings);
            View candidate = find(sheet, view -> view instanceof EditText && searchLabel.contentEquals(
                    ((EditText) view).getHint() == null ? "" : ((EditText) view).getHint()));
            require(candidate instanceof EditText, "found the app's exact settings search field");
            ((EditText) candidate).setText(remove);
            click(exact(sheet, Button.class, remove), "open real Remove finished entries picker");
            return null;
        });
        awaitUi("Remove finished entries sheet", () -> picker() != null);
        stage("real Remove finished entries picker open");
    }

    private boolean hidden(Fixture fixture) {
        return BrowserDownloadDestination.hiddenFromQueue(app, fixture.uri.toString());
    }

    private void verifyFile(Fixture fixture) throws Exception {
        require(ownsExact(fixture, false), "fixture remains published with original URI, owner, name, folder, and size");
        byte[] readback = new byte[fixture.bytes.length];
        try (InputStream input = resolver.openInputStream(fixture.uri)) {
            require(input != null, "open the original fixture URI for readback");
            int offset = 0;
            while (offset < readback.length) {
                int count = input.read(readback, offset, readback.length - offset);
                require(count > 0, "fixture readback has all expected bytes");
                offset += count;
            }
            require(input.read() == -1 && Arrays.equals(fixture.bytes, readback), "original bytes are unchanged");
        }
    }

    private boolean ownsExact(Fixture fixture, boolean allowPending) {
        try (Cursor row = resolver.query(fixture.uri, IDENTITY, null, null, null)) {
            return row != null && row.moveToFirst() && fixture.name.equals(row.getString(0))
                    && QA.equals(row.getString(1)) && DIRECTORY.equals(row.getString(2))
                    && (allowPending ? row.getInt(3) == 0 || row.getInt(3) == 1
                    : row.getInt(3) == 0 && row.getLong(4) == fixture.bytes.length)
                    && !row.moveToNext();
        }
    }

    private void cleanup() throws Throwable {
        Throwable failure = null;
        if (browser != null) {
            try { onMain(() -> { browser.finish(); return null; }); }
            catch (Throwable problem) { failure = problem; }
        }
        if (fixtures != null) for (Fixture fixture : fixtures) {
            if (fixture.uri == null) continue;
            try {
                if (fixture.ownsHistoryKey)
                    require(history.edit().remove(fixture.uri.toString()).commit(), "remove only this fixture's initially absent history key");
                require(ownsExact(fixture, true), "recheck exact synthetic identity before deletion");
                require(resolver.delete(fixture.uri, null, null) == 1, "clean up only this owned synthetic fixture URI");
            } catch (Throwable problem) {
                if (failure == null) failure = problem; else failure.addSuppressed(problem);
            }
        }
        if (failure != null) throw failure;
    }

    private void clickInBrowser(int resource, String step) {
        onMain(() -> {
            String label = browser.getString(resource);
            click(find(browser.getWindow().getDecorView(), view -> view.isClickable() && matches(view, label)), step);
            return null;
        });
    }

    private boolean inBrowser(Fixture fixture) {
        return exact(browser.getWindow().getDecorView(), TextView.class, fixture.name) != null;
    }

    private View picker() { return ownsDialog(browser.getString(R.string.browser_download_remove_finished)); }

    /** WindowInspector returns only this process' windows. Restrict the lookup to this BrowserActivity. */
    private View ownsDialog(String title) {
        View activityDecor = browser.getWindow().getDecorView();
        for (View candidate : WindowInspector.getGlobalWindowViews()) {
            if (candidate == activityDecor || !candidate.isShown() || !candidate.isAttachedToWindow()) continue;
            TextView heading = exact(candidate, TextView.class, title);
            if (heading != null && ownedByBrowser(heading.getContext())) return candidate;
        }
        return null;
    }

    private boolean ownedByBrowser(Context context) {
        for (int depth = 0; depth < 12; depth++) {
            if (context == browser) return true;
            if (!(context instanceof ContextWrapper)) return false;
            context = ((ContextWrapper) context).getBaseContext();
        }
        return false;
    }

    private static <T extends View> T exact(View root, Class<T> type, String label) {
        return type.cast(find(root, view -> type.isInstance(view) && matches(view, label)));
    }

    private static boolean matches(View view, String label) {
        return label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                || view instanceof TextView && label.contentEquals(((TextView) view).getText());
    }

    private static View find(View view, Predicate<View> predicate) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View match = find(group.getChildAt(i), predicate);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void awaitUi(String detail, Callable<Boolean> ready) {
        long deadline = SystemClock.elapsedRealtime() + 8_000;
        do {
            if (onMain(ready)) { checks++; return; }
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("timed out waiting for " + detail);
    }

    private <T> T onMain(Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        if (!main.post(task)) throw new AssertionError("browser main thread rejected the probe action");
        try {
            return task.get(4, TimeUnit.SECONDS);
        } catch (TimeoutException stalled) {
            task.cancel(false);
            throw new AssertionError("browser main thread did not complete the probe action", stalled);
        } catch (InterruptedException interrupted) {
            task.cancel(false);
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while waiting for the browser main thread", interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof AssertionError) throw (AssertionError) failed.getCause();
            throw new AssertionError("browser main thread probe action failed", failed.getCause());
        }
    }

    private void click(View node, String step) {
        require(node != null && node.isEnabled() && node.performClick(), step);
    }

    private void stage(String description) {
        Bundle progress = new Bundle();
        progress.putString("bulk_stage", description);
        progress.putString("stream", "\n" + description + "\n");
        sendStatus(1, progress);
    }

    private void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }

    private static final class Fixture {
        final String name;
        final byte[] bytes;
        Uri uri;
        boolean ownsHistoryKey;

        Fixture(String token, String marker) {
            name = "Bulk-" + token + "-" + marker + ".txt";
            bytes = ("Anything synthetic bulk QA " + token + " " + marker + "\n").getBytes(StandardCharsets.UTF_8);
        }
    }
}
