package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.database.Cursor;
import android.graphics.Rect;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.text.format.Formatter;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.NumberFormat;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;

/** Offline exact-package checks: real SAF mode or explicitly separate in-memory renderer mode. */
@android.annotation.TargetApi(29)
public final class BrowserTorrentReviewProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String TAG = "TorrentReviewProbe";
    private static final String OPTIONS = "browser-download-options", TOGGLE = "torrentReviewPreview";
    private static final String ROOT = "qa-review-root", MIME = "application/x-bittorrent";
    private static final Uri DOWNLOADS_DIRECTORY = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:Download");
    private static final long WAIT_MS = 12_000L, MAIN_MS = 4_000L, RPC_MS = 3_000L;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService platform = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "torrent-review-ui-probe");
        thread.setDaemon(true);
        return thread;
    });
    private final ThreadPoolExecutor status = new ThreadPoolExecutor(0, 1, 5, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "torrent-review-status");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardOldestPolicy());
    private UiAutomation automation;
    private boolean optedIn, folderOnly, resetKnownProbeSwitch;
    private int checks;
    private BrowserActivity browser;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        String guard = arguments == null ? null : arguments.getString("guard");
        folderOnly = "synthetic-torrent-folder-ui-offline".equals(guard);
        optedIn = folderOnly || "synthetic-torrent-review-offline".equals(guard);
        resetKnownProbeSwitch = arguments != null && "true".equals(arguments.getString("resetKnownProbeSwitch"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Context app = getTargetContext();
        ContentResolver store = app.getContentResolver();
        SharedPreferences prefs = null;
        boolean hadToggle = false, oldToggle = false;
        Uri fixture = null;
        Throwable failure = null;
        ActivityMonitor monitor = null;
        try {
            check(optedIn && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                    && QA.equals(BuildConfig.APPLICATION_ID) && QA.equals(app.getPackageName())
                    && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "exact isolated synthetic debug app");
            requireOffline(app);
            check(app.getSharedPreferences("BrowserActivity", Context.MODE_PRIVATE)
                    .getString("openTabs", "").trim().isEmpty(),
                    "test starts from a fresh or blank browser workspace");
            prefs = app.getSharedPreferences(OPTIONS, Context.MODE_PRIVATE);
            hadToggle = prefs.contains(TOGGLE);
            oldToggle = prefs.getBoolean(TOGGLE, false);
            if (!folderOnly && resetKnownProbeSwitch && oldToggle) {
                // Explicit recovery of our own test switch after a host-interrupted run.
                SharedPreferences.Editor reset = prefs.edit().putBoolean(TOGGLE, false);
                check(callCleanup(reset::commit, "restore initial synthetic probe switch"), "restored the known test switch to off");
                oldToggle = false;
            }
            if (!folderOnly) check(!oldToggle, "review initially disabled in disposable test profile");
            if (folderOnly) {
                stage("folder-only renderer mode; no picker or storage fixture");
                browser = (BrowserActivity) startActivitySync(
                        new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                stage("folder-only browser started on instrumentation thread");
                onMain(() -> {});
                stage("folder-only main thread ready; testing renderer views");
                exerciseFolderOnly(app, prefs);
                result.putString("review", "PASS Android folder renderer only: nested selection, pagination,"
                        + " and switch-off action revocation. SAF not exercised.");
            } else {

                String token = UUID.randomUUID().toString().replace("-", "");
                String file = "trq-" + token + ".torrent";
                String reviewedRoot = ROOT + "-" + token;
                byte[] bytes = fixtureBytes(false, reviewedRoot);
                BrowserTorrentIntake.Torrent parsed = BrowserTorrentIntake.readTorrent(bytes);
                check(parsed.files.size() == 3 && parsed.totalLength == 23 && !parsed.privateTorrent,
                        "synthetic file has three ordinary v1 entries and no tracker destination");

                ContentValues row = new ContentValues();
                row.put(MediaStore.MediaColumns.DISPLAY_NAME, file);
                row.put(MediaStore.MediaColumns.MIME_TYPE, MIME);
                row.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
                row.put(MediaStore.MediaColumns.IS_PENDING, 1);
                fixture = store.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row);
                check(fixture != null, "Android reserved one exact synthetic Downloads fixture");
                try (OutputStream output = store.openOutputStream(fixture, "w")) {
                    if (output == null) throw new IOException("Can't write the owned synthetic fixture");
                    output.write(bytes);
                }
                ContentValues published = new ContentValues();
                published.put(MediaStore.MediaColumns.IS_PENDING, 0);
                check(store.update(fixture, published, null, null) == 1, "synthetic fixture available to local picker");
                requireOwnedFixture(store, fixture, file);
                stage("fixture exact MIME and published visibility verified: " + file);

                stage("fixture available; opening isolated browser");
                openBrowser(app);
                AtomicInteger picks = new AtomicInteger();
                monitor = new ActivityMonitor() {
                    @Override public ActivityResult onStartActivity(Intent intent) {
                        if (Intent.ACTION_OPEN_DOCUMENT.equals(intent.getAction())
                                && intent.hasCategory(Intent.CATEGORY_OPENABLE)
                                && intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false)) {
                            picks.incrementAndGet();
                            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DOWNLOADS_DIRECTORY);
                        }
                        return null; // The real framework picker and its real URI grant still run.
                    }
                };
                addMonitor(monitor);

                stage("checking disabled entry and real settings switch");
                invokeBrowser("pickLocalTorrent");
                onMain(() -> {});
                check(picks.get() == 0 && !browser.torrentReviewEnabled(), "off switch prevents launching a picker");
                invokeBrowser("showDownloadSettings");
                click(QA, browser.getString(R.string.browser_torrent_review_toggle));
                check(prefs.getBoolean(TOGGLE, false), "real settings switch enables metadata review");
                click(QA, browser.getString(R.string.browser_workspace_done));
                requireOffline(app);

                stage("opening first real picker");
                invokeBrowser("pickLocalTorrent");
                stage("waiting for exact fixture in first picker: " + file);
                requireOwnedFixture(store, fixture, file);
                clickPickerFile(file);
                stage("first fixture selected; waiting for root folder");
                requireOffline(app);
                check(picks.get() == 1, "one real local picker result was chosen");
                waitForText(QA, location(reviewedRoot));
                waitForText(QA, parsed.infoHashHex);
                selection(0, 0);
                click(QA, browser.getString(R.string.browser_torrent_review_select_folder));
                selection(3, 23);
                click(QA, browser.getString(R.string.browser_torrent_review_open_folder, "sub"));
                waitForText(QA, location(reviewedRoot + "/sub"));
                click(QA, browser.getString(R.string.browser_torrent_review_clear_folder));
                selection(1, 5);
                click(QA, browser.getString(R.string.browser_torrent_review_file,
                        "a.bin", Formatter.formatFileSize(browser, 7)));
                selection(2, 12);
                click(QA, browser.getString(R.string.browser_torrent_review_open_folder, "deep"));
                waitForText(QA, location(reviewedRoot + "/sub/deep"));
                click(QA, browser.getString(R.string.browser_torrent_review_file,
                        "b.bin", Formatter.formatFileSize(browser, 11)));
                selection(3, 23);
                click(QA, browser.getString(R.string.browser_torrent_review_parent));
                waitForText(QA, location(reviewedRoot + "/sub"));
                click(QA, browser.getString(R.string.browser_torrent_review_done));

                stage("folder selection complete; opening second real picker");
                invokeBrowser("pickLocalTorrent");
                awaitPickerFile(file); // The second real SAF picker is open before we change the setting.
                check(picks.get() == 2, "second local picker launched while enabled");
                SharedPreferences pendingPickerPrefs = prefs;
                onMain(() -> pendingPickerPrefs.edit().putBoolean(TOGGLE, false).apply());
                check(!prefs.getBoolean(TOGGLE, true), "switch backing state is off before delivery");
                stage("switch off; delivering second real picker result: " + file);
                requireOwnedFixture(store, fixture, file);
                clickPickerFile(file);
                waitForBrowserWithoutReview(reviewedRoot);
                requireOffline(app);
                invokeBrowser("pickLocalTorrent");
                onMain(() -> {});
                check(picks.get() == 2 && !browser.torrentReviewEnabled(), "disabled picker result and later launch refused");
                result.putString("review", "PASS real SAF and folder selection, including stale picker result after switch-off");
            }
        } catch (Throwable error) {
            failure = error;
        } finally {
            stage("cleanup");
            try {
                ActivityMonitor installed = monitor;
                if (installed != null) callCleanup(() -> { removeMonitor(installed); return true; },
                        "remove exact ActivityMonitor");
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            try {
                Uri ownedFixture = fixture;
                if (ownedFixture != null && callCleanup(() -> store.delete(ownedFixture, null, null),
                        "remove exact synthetic fixture") != 1)
                    throw new IOException("Could not remove the exact synthetic Downloads fixture");
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            try {
                if (browser != null) onMain(() -> browser.finish());
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            try {
                if (prefs != null) {
                    SharedPreferences.Editor restore = prefs.edit();
                    if (hadToggle) restore.putBoolean(TOGGLE, oldToggle); else restore.remove(TOGGLE);
                    if (!callCleanup(restore::commit, "restore QA preference")) throw new IOException("Could not restore the QA preference");
                }
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            platform.shutdownNow();
            status.shutdown();
        }
        result.putInt("checks", checks);
        if (failure != null) {
            StringWriter stack = new StringWriter();
            failure.printStackTrace(new PrintWriter(stack));
            result.putString("stream", stack.toString());
        }
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void openBrowser(Context app) {
        browser = (BrowserActivity) callPlatform(() -> startActivitySync(
                new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)),
                WAIT_MS, "start isolated browser");
        onMain(() -> {});
        automation = callPlatform(() -> {
            UiAutomation access = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            AccessibilityServiceInfo info = access.getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                access.setServiceInfo(info);
            }
            return access;
        }, WAIT_MS, "connect accessibility");
    }

    private void exerciseFolderOnly(Context app, SharedPreferences prefs) throws Exception {
        BrowserTorrentIntake.Torrent parsed = BrowserTorrentIntake.readTorrent(fixtureBytes(true));
        check(parsed.files.size() == 21 && parsed.totalLength == 41 && !parsed.privateTorrent,
                "folder renderer uses only exact in-memory v1 fixture");
        if (!prefs.getBoolean(TOGGLE, false)) {
            onMain(() -> prefs.edit().putBoolean(TOGGLE, true).apply());
        }
        onMain(() -> check(browser.torrentReviewEnabled(), "live offline review switch is enabled"));
        AppSheet sheet = showFolderRenderer(parsed);
        stage("folder-only real renderer opened");
        try {
            folderText(sheet, location(ROOT));
            folderSelection(sheet, 0, 21, 0);
            folderText(sheet, page(1, 2));
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_next));
            folderText(sheet, page(2, 2));
            folderClick(sheet, fileLabel("page-17.bin", 1));
            folderSelection(sheet, 1, 21, 1);
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_prev));
            folderText(sheet, page(1, 2));
            folderSelection(sheet, 1, 21, 1);
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_select_folder));
            folderSelection(sheet, 21, 21, 41);
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_open_folder, "sub"));
            folderText(sheet, location(ROOT + "/sub"));
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_clear_folder));
            folderSelection(sheet, 19, 21, 23);
            folderClick(sheet, fileLabel("a.bin", 7));
            folderSelection(sheet, 20, 21, 30);
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_open_folder, "deep"));
            folderText(sheet, location(ROOT + "/sub/deep"));
            folderClick(sheet, fileLabel("b.bin", 11));
            folderSelection(sheet, 21, 21, 41);
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_parent));
            folderText(sheet, location(ROOT + "/sub"));
            stage("folder-only selections verified; revoking open renderer");
            requireOffline(app);
            onMain(() -> {
                prefs.edit().putBoolean(TOGGLE, false).apply();
                check(!browser.torrentReviewEnabled(), "switch backing state revoked the live sheet");
            });
            folderClick(sheet, browser.getString(R.string.browser_torrent_review_parent));
            onMain(() -> check(!sheet.isShowing(), "revoked sheet dismisses without opening another folder"));
        } finally {
            onMain(() -> { if (sheet.isShowing()) sheet.dismiss(); });
        }
    }

    private void folderSelection(AppSheet sheet, int count, int total, long bytes) {
        folderText(sheet, selectionLabel(count, total, bytes));
    }

    private void folderText(AppSheet sheet, String label) {
        onMain(() -> check(sheet.isShowing() && findFolderView(sheet.content, label, false) != null,
                "renderer contains " + label));
    }

    private void folderClick(AppSheet sheet, String label) {
        onMain(() -> {
            View button = sheet.isShowing() ? findFolderView(sheet.content, label, true) : null;
            if (button == null || !button.isEnabled()) throw new AssertionError("No enabled renderer button " + label);
            if (button instanceof CompoundButton) {
                CompoundButton checkable = (CompoundButton) button;
                boolean before = checkable.isChecked();
                // CompoundButton toggles even when View.performClick reports no OnClickListener.
                checkable.performClick();
                check(before != checkable.isChecked(), "renderer toggled " + label);
            } else {
                check(button.performClick(), "renderer clicked " + label);
            }
        });
    }

    private static View findFolderView(View node, String label, boolean buttonOnly) {
        if (node.getVisibility() != View.VISIBLE) return null;
        if (node instanceof TextView && (!buttonOnly || node instanceof Button)
                && label.contentEquals(((TextView) node).getText())) return node;
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) {
                View exact = findFolderView(group.getChildAt(i), label, buttonOnly);
                if (exact != null) return exact;
            }
        }
        return null;
    }

    /** Private class seam only: same renderer and UI actions, no SAF call or document grant. */
    private AppSheet showFolderRenderer(BrowserTorrentIntake.Torrent torrent) throws Exception {
        Class<?> renderer = BrowserTorrentReviewSheet.class;
        ClassLoader loader = renderer.getClassLoader();
        Class<?> modelType = Class.forName(renderer.getName() + "$Model", false, loader);
        Class<?> reviewType = Class.forName(renderer.getName() + "$Review", false, loader);
        Constructor<?> modelConstructor = modelType.getDeclaredConstructor(BrowserTorrentIntake.Torrent.class);
        Constructor<?> reviewConstructor = reviewType.getDeclaredConstructor(Activity.class, AppSheet.class);
        Method completed = reviewType.getDeclaredMethod("complete", modelType, int.class);
        modelConstructor.setAccessible(true);
        reviewConstructor.setAccessible(true);
        completed.setAccessible(true);
        java.util.concurrent.atomic.AtomicReference<AppSheet> shown = new java.util.concurrent.atomic.AtomicReference<>();
        onMain(() -> {
            AppSheet sheet = new AppSheet(browser, browser.getString(R.string.browser_torrent_review_title));
            try {
                Object model = modelConstructor.newInstance(torrent);
                Object review = reviewConstructor.newInstance(browser, sheet);
                sheet.action(browser.getString(R.string.browser_torrent_review_done), true, false, null);
                sheet.show();
                completed.invoke(review, model, R.string.browser_torrent_review_invalid);
                if (!sheet.isShowing()) throw new AssertionError("The original review renderer refused the live sheet.");
                shown.set(sheet);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                if (sheet.isShowing()) sheet.dismiss();
                throw new AssertionError("Could not open the existing folder renderer.", failure);
            }
        });
        return shown.get();
    }

    private String page(int current, int total) {
        NumberFormat number = NumberFormat.getIntegerInstance(browser.getResources().getConfiguration().getLocales().get(0));
        return browser.getString(R.string.browser_torrent_review_page, number.format(current), number.format(total));
    }

    private String fileLabel(String name, long bytes) {
        return browser.getString(R.string.browser_torrent_review_file, name, Formatter.formatFileSize(browser, bytes));
    }

    private void requireOwnedFixture(ContentResolver store, Uri fixture, String file) {
        check(file != null && file.matches("trq-[0-9a-f]{32}[.]torrent") && fixture != null,
                "review uses only this run's unpredictable local fixture token");
        boolean owned = callCleanup(() -> {
            try (Cursor exact = store.query(fixture, new String[]{MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING,
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.RELATIVE_PATH},
                    null, null, null)) {
                return exact != null && exact.moveToFirst() && file.equals(exact.getString(0))
                        && MIME.equals(exact.getString(1)) && !exact.isNull(2) && exact.getInt(2) == 0
                        && QA.equals(exact.getString(3)) && "Download/".equals(exact.getString(4))
                        && !exact.moveToNext();
            }
        }, "validate exact local MIME/path token before selection");
        check(owned, "published exact owned local torrent MIME, path and token");
    }

    private void requireOffline(Context app) {
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        check(manager != null && manager.getActiveNetwork() == null,
                "the test requires an already offline Android device");
    }

    private void invokeBrowser(String action) throws Exception {
        Method method = BrowserActivity.class.getDeclaredMethod(action);
        method.setAccessible(true);
        java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        onMain(() -> {
            try { method.invoke(browser); }
            catch (Exception failure) { error.set(failure); }
        });
        if (error.get() != null) throw new AssertionError(action, error.get());
    }

    private String location(String path) {
        return browser.getString(R.string.browser_torrent_review_torrent_location, path);
    }

    private void selection(int count, long bytes) { selection(count, 3, bytes); }

    private void selection(int count, int total, long bytes) {
        waitForText(QA, selectionLabel(count, total, bytes));
    }

    private String selectionLabel(int count, int total, long bytes) {
        NumberFormat number = NumberFormat.getIntegerInstance(browser.getResources().getConfiguration().getLocales().get(0));
        return browser.getString(R.string.browser_torrent_review_summary, number.format(count),
                number.format(total), Formatter.formatFileSize(browser, bytes), number.format(bytes));
    }

    private void awaitPickerFile(String filename) { reviewedPickerFile(filename); }

    private void clickPickerFile(String filename) {
        AccessibilityNodeInfo fixture = reviewedPickerFile(filename);
        boolean clicked = callPlatform(() -> clickExactPickerItem(fixture, filename),
                RPC_MS, "tap exact picker fixture");
        check(clicked, "DocumentsUI chose exact synthetic fixture " + filename);
    }

    private AccessibilityNodeInfo reviewedPickerFile(String filename) {
        long until = SystemClock.elapsedRealtime() + WAIT_MS;
        AccessibilityNodeInfo exact = pickerFixture(filename, Math.min(until, SystemClock.elapsedRealtime() + 2_000L));
        if (exact != null) return exact;
        stage("initial picker directory did not list exact fixture; opening Downloads root");
        boolean drawer = pickerStep(until, "open local DocumentsUI roots", root -> {
            String pkg = String.valueOf(root.getPackageName());
            if (shownRoots(root) != null) return true;
            AccessibilityNodeInfo open = findPickerControl(root,
                    systemLabel(pkg, "drawer_open", "Show roots"), false, new int[]{120});
            return open != null && clickPickerNode(open);
        });
        check(drawer, "DocumentsUI roots drawer opened");
        boolean downloads = pickerStep(until, "select exact Downloads root", root -> {
            AccessibilityNodeInfo roots = shownRoots(root);
            if (roots == null) return false;
            String label = downloadsLabel(root);
            AccessibilityNodeInfo destination = indexedPickerText(roots, label);
            return destination != null && clickExactPickerItem(destination, label);
        });
        check(downloads, "local Android Downloads root was selected");
        exact = pickerFixture(filename, Math.min(until, SystemClock.elapsedRealtime() + 1_500L));
        if (exact != null) return exact;

        boolean confirmedDownloads = pickerStep(until, "confirm current local Downloads directory", root -> {
            if (shownRoots(root) != null) return false;
            String label = downloadsLabel(root);
            String pkg = String.valueOf(root.getPackageName());
            for (String id : new String[]{"toolbar", "horizontal_breadcrumb", "dropdown_breadcrumb"}) {
                AccessibilityNodeInfo toolbar = visibleViewId(root, pkg + ":id/" + id);
                if (toolbar != null && matchingLabel(toolbar, label, new int[]{64}) != null) return true;
            }
            return false;
        });
        check(confirmedDownloads, "confirmed local Downloads before searching");
        stage("searching only the confirmed Downloads root for " + filename);
        boolean search = pickerStep(until, "open local Downloads search", root -> {
            String pkg = String.valueOf(root.getPackageName());
            AccessibilityNodeInfo action = findPickerControl(root,
                    systemLabel(pkg, "menu_search", "Search"), false, new int[]{120});
            return action != null && clickPickerNode(action);
        });
        check(search, "local Downloads search opened");
        boolean entered = pickerStep(until, "enter exact synthetic filename in Downloads", root -> {
            AccessibilityNodeInfo input = findPickerControl(root, "", true, new int[]{120});
            if (input == null) return false;
            Bundle value = new Bundle();
            value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, filename);
            return input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value);
        });
        check(entered, "searched only for the exact synthetic filename");
        exact = pickerFixture(filename, until);
        if (exact == null) throw new AssertionError("The exact synthetic fixture was not visible in local Downloads.");
        return exact;
    }

    private AccessibilityNodeInfo pickerFixture(String filename, long until) {
        while (SystemClock.elapsedRealtime() < until) {
            long left = until - SystemClock.elapsedRealtime();
            AccessibilityNodeInfo found = callPlatform(() -> {
                AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                return scopeMatches(null, root) ? indexedPickerText(root, filename) : null;
            }, Math.max(1L, Math.min(RPC_MS, left)), "indexed lookup of exact picker fixture");
            if (found != null) return found;
            SystemClock.sleep(100);
        }
        return null;
    }

    private interface PickerStep { boolean perform(AccessibilityNodeInfo root); }

    private boolean pickerStep(long until, String label, PickerStep step) {
        while (SystemClock.elapsedRealtime() < until) {
            long left = until - SystemClock.elapsedRealtime();
            boolean progressed = callPlatform(() -> {
                AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                return scopeMatches(null, root) && step.perform(root);
            }, Math.max(1L, Math.min(RPC_MS, left)), label);
            if (progressed) return true;
            SystemClock.sleep(100);
        }
        return false;
    }

    private static AccessibilityNodeInfo indexedPickerText(AccessibilityNodeInfo root, String expected) {
        AccessibilityNodeInfo exact = null;
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(expected)) {
            if (!scopeMatches(null, node) || !node.isVisibleToUser() || !node.isEnabled()
                    || node.isEditable() || !hasExactLabel(node, expected)) continue;
            if (exact != null && !exact.equals(node))
                throw new AssertionError("Multiple exact DocumentsUI matches for the reviewed item");
            exact = node;
        }
        return exact;
    }

    private String downloadsLabel(AccessibilityNodeInfo root) {
        String pkg = String.valueOf(root.getPackageName());
        return systemLabel("com.android.providers.downloads", "root_downloads",
                systemLabel(pkg, "downloads_label", "Downloads"));
    }

    private static AccessibilityNodeInfo shownRoots(AccessibilityNodeInfo root) {
        String pkg = String.valueOf(root.getPackageName());
        AccessibilityNodeInfo list = visibleViewId(root, pkg + ":id/roots_list");
        if (list != null) return list;
        AccessibilityNodeInfo container = visibleViewId(root, pkg + ":id/container_roots");
        if (container == null) return null;
        AccessibilityNodeInfo legacyList = visibleViewId(container, "android:id/list");
        return legacyList == null ? container : legacyList;
    }

    private static AccessibilityNodeInfo visibleViewId(AccessibilityNodeInfo from, String id) {
        for (AccessibilityNodeInfo node : from.findAccessibilityNodeInfosByViewId(id))
            if (scopeMatches(null, node) && node.isVisibleToUser()) return node;
        return null;
    }

    private static boolean hasExactLabel(AccessibilityNodeInfo node, String expected) {
        return expected.equals(String.valueOf(node.getText()))
                || expected.equals(String.valueOf(node.getContentDescription()));
    }

    private static AccessibilityNodeInfo matchingLabel(AccessibilityNodeInfo node, String exact,
            int[] remaining) {
        if (--remaining[0] < 0 || !scopeMatches(null, node) || !node.isVisibleToUser()) return null;
        if (hasExactLabel(node, exact)) return node;
        for (int i = 0; i < node.getChildCount() && remaining[0] > 0; i++) {
            AccessibilityNodeInfo found = matchingLabel(node.getChild(i), exact, remaining);
            if (found != null) return found;
        }
        return null;
    }

    /** OEM lists do not all expose ACTION_CLICK on their row. Use only the exact live item's bounds. */
    private boolean clickExactPickerItem(AccessibilityNodeInfo exact, String label) {
        if (exact == null || !exact.refresh() || !scopeMatches(null, exact) || !exact.isVisibleToUser()
                || !exact.isEnabled() || exact.isEditable() || !hasExactLabel(exact, label)) return false;
        AccessibilityNodeInfo root = automation.getRootInActiveWindow();
        if (!scopeMatches(null, root) || root.getWindowId() != exact.getWindowId()) return false;
        if (clickPickerNode(exact)) return true;
        if (!exact.refresh() || !exact.isVisibleToUser() || !hasExactLabel(exact, label)) return false;
        root = automation.getRootInActiveWindow();
        if (!scopeMatches(null, root) || root.getWindowId() != exact.getWindowId()) return false;
        Rect item = new Rect(), window = new Rect();
        exact.getBoundsInScreen(item);
        root.getBoundsInScreen(window);
        if (item.isEmpty() || window.isEmpty() || !window.contains(item)) return false;
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, item.centerX(), item.centerY(), 0);
        MotionEvent up = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, item.centerX(), item.centerY(), 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            return automation.injectInputEvent(down, true) && automation.injectInputEvent(up, true);
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    private static AccessibilityNodeInfo findPickerControl(AccessibilityNodeInfo node, String exactDesc,
            boolean editable, int[] remaining) {
        if (--remaining[0] < 0 || !scopeMatches(null, node)) return null;
        if (node.isVisibleToUser() && node.isEnabled()
                && (editable ? node.isEditable() && node.isFocused()
                        : exactDesc.equals(String.valueOf(node.getContentDescription())))) return node;
        for (int i = 0; i < node.getChildCount() && remaining[0] > 0; i++) {
            AccessibilityNodeInfo found = findPickerControl(node.getChild(i), exactDesc, editable, remaining);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean clickPickerNode(AccessibilityNodeInfo node) {
        for (int parent = 0; node != null && parent < 5; parent++, node = node.getParent()) {
            if (!scopeMatches(null, node) || !node.isVisibleToUser() || !node.isEnabled()) return false;
            if (node.isClickable() && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        return false;
    }

    private String systemLabel(String pkg, String name, String fallback) {
        try {
            Resources local = browser.getPackageManager().getResourcesForApplication(pkg);
            int id = local.getIdentifier(name, "string", pkg);
            return id == 0 ? fallback : local.getString(id);
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException unavailable) {
            return fallback;
        }
    }
    private void waitForText(String scope, String label) { findWithScroll(scope, label); }

    private void click(String scope, String label) {
        AccessibilityNodeInfo node = findWithScroll(scope, label);
        boolean clicked = callPlatform(() -> {
            AccessibilityNodeInfo current = node;
            for (int parent = 0; current != null && parent < 5; parent++, current = current.getParent()) {
                if (scopeMatches(scope, current) && current.isEnabled() && current.isClickable()
                        && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
            }
            return false;
        }, RPC_MS, "click exact " + label);
        check(clicked, "clicked exact label " + label);
    }

    private AccessibilityNodeInfo findWithScroll(String scope, String label) {
        long start = SystemClock.uptimeMillis(), end = start + WAIT_MS;
        int scrolls = 0;
        do {
            long now = SystemClock.uptimeMillis();
            boolean shouldScroll = now - start >= 800L + 375L * scrolls && scrolls < 12;
            int direction = scrolls < 2 || scrolls >= 8
                    ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
            AccessibilityNodeInfo exact = callPlatform(() -> {
                AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                if (!scopeMatches(scope, root)) return null;
                AccessibilityNodeInfo match = find(root, scope, label);
                if (match == null && shouldScroll) scroll(root, scope, direction);
                return match;
            }, Math.min(RPC_MS, Math.max(1L, end - now)), "locate exact " + label);
            if (exact != null) { check(true, "visible " + label); return exact; }
            if (shouldScroll) scrolls++;
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Missing exact visible label " + label);
    }

    private void waitForBrowserWithoutReview(String checkedRoot) {
        long end = SystemClock.uptimeMillis() + WAIT_MS;
        long quietSince = 0;
        String sheet = browser.getString(R.string.browser_torrent_review_title);
        String folder = location(checkedRoot);
        do {
            int observed = callPlatform(() -> {
                AccessibilityNodeInfo root = automation.getRootInActiveWindow();
                if (!scopeMatches(QA, root)) return 0;
                return find(root, QA, sheet) != null || find(root, QA, folder) != null ? 2 : 1;
            }, Math.min(RPC_MS, Math.max(1L, end - SystemClock.uptimeMillis())), "check picker result was revoked");
            if (observed == 2) throw new AssertionError("Revoked picker result opened the metadata review");
            if (observed == 1) {
                if (quietSince == 0) quietSince = SystemClock.uptimeMillis();
                if (SystemClock.uptimeMillis() - quietSince >= 1_250L) {
                    check(true, "real picker returned to browser without opening review");
                    return;
                }
            } else quietSince = 0;
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Local picker did not return to the isolated browser");
    }

    private void stage(String name) {
        Bundle progress = new Bundle();
        progress.putString("torrent_review_stage", name);
        progress.putInt("torrent_review_checks", checks);
        Log.i(TAG, name + " (checks=" + checks + ")");
        status.execute(() -> sendStatus(1, progress));
    }

    private void onMain(Runnable action) {
        FutureTask<Void> task = new FutureTask<>(action, null);
        if (!main.post(task)) throw new AssertionError("Android main thread is unavailable");
        try { await(task, MAIN_MS, "Android main-thread action"); }
        finally { main.removeCallbacks(task); }
    }

    private <T> T callPlatform(Callable<T> task, long timeout, String label) {
        return await(platform.submit(task), timeout, label);
    }

    private static <T> T callCleanup(Callable<T> work, String label) {
        FutureTask<T> task = new FutureTask<>(work);
        Thread cleanup = new Thread(task, "torrent-review-probe-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
        return await(task, MAIN_MS, label);
    }

    private static <T> T await(Future<T> future, long timeout, String label) {
        try { return future.get(timeout, TimeUnit.MILLISECONDS); }
        catch (TimeoutException timeoutError) {
            future.cancel(false);
            throw new AssertionError(label + " timed out", timeoutError);
        } catch (InterruptedException interrupted) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            throw new AssertionError(label + " interrupted", interrupted);
        } catch (ExecutionException failure) {
            throw new AssertionError(label + " failed", failure.getCause());
        }
    }

    private static boolean scopeMatches(String scope, AccessibilityNodeInfo node) {
        if (node == null) return false;
        String pkg = String.valueOf(node.getPackageName());
        if (scope != null) return scope.equals(pkg);
        return "com.android.documentsui".equals(pkg) || "com.google.android.documentsui".equals(pkg);
    }

    private static AccessibilityNodeInfo find(AccessibilityNodeInfo node, String scope, String text) {
        if (!scopeMatches(scope, node)) return null;
        if (node.isVisibleToUser() && (text.equals(String.valueOf(node.getText()))
                || text.equals(String.valueOf(node.getContentDescription())))) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = find(node.getChild(i), scope, text);
            if (found != null) return found;
        }
        return null;
    }

    private static boolean scroll(AccessibilityNodeInfo node, String scope, int action) {
        if (!scopeMatches(scope, node)) return false;
        if (node.isScrollable() && node.performAction(action)) return true;
        for (int i = 0; i < node.getChildCount(); i++) if (scroll(node.getChild(i), scope, action)) return true;
        return false;
    }

    private static byte[] fixtureBytes(boolean paginated) throws Exception { return fixtureBytes(paginated, ROOT); }

    private static byte[] fixtureBytes(boolean paginated, String rootName) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        literal(out, "d4:infod5:filesl");
        file(out, 5, "root.bin");
        file(out, 7, "sub", "a.bin");
        file(out, 11, "sub", "deep", "b.bin");
        if (paginated) for (int i = 0; i < 18; i++) {
            file(out, 1, String.format(java.util.Locale.ROOT, "page-%02d.bin", i));
        }
        literal(out, "e4:name" + rootName.length() + ":" + rootName + "12:piece lengthi"
                + (paginated ? 64 : 32) + "e6:pieces20:");
        out.write(MessageDigest.getInstance("SHA-1").digest(new byte[paginated ? 41 : 23]));
        literal(out, "ee");
        return out.toByteArray();
    }

    private static void file(ByteArrayOutputStream out, int size, String... path) {
        literal(out, "d6:lengthi" + size + "e4:pathl");
        for (String name : path) literal(out, name.length() + ":" + name);
        literal(out, "ee");
    }

    private static void literal(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        out.write(bytes, 0, bytes.length);
    }

    private void check(boolean passed, String step) {
        if (!passed) throw new AssertionError(step);
        checks++;
    }
}
