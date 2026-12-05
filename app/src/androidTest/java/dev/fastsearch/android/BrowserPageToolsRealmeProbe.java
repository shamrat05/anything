package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Safe Realme checks of a synthetic WebView page and its explicit source and sign-in reviews. */
@android.annotation.TargetApi(31)
public final class BrowserPageToolsRealmeProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String ORIGIN = "https://example.org/";
    private static final String URL = ORIGIN + "local-browser-fixture";
    private static final String SENTENCE = "The blue bird is sitting in the garden.";
    private static final String MARKER = "TEST-FORM-MARKER-DO-NOT-SEND";
    private static final String TITLE = "Anything page tools synthetic fixture";
    private BrowserActivity browser;
    private boolean optedIn;
    private int checks;
    private String translationCoverage = "not run";

    @Override public void onCreate(Bundle opts) {
        super.onCreate(opts);
        optedIn = opts != null && "synthetic-page-tools".equals(opts.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle report = new Bundle();
        Throwable failure = null;
        try {
            check(optedIn && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "exact isolated QA installation");
            String tabs = app.getSharedPreferences("BrowserActivity", Context.MODE_PRIVATE).getString("openTabs", "");
            check(tabs.isEmpty() || URL.equals(tabs), "QA browser starts with no user tabs");
            browser = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            ui(() -> {
                WebView view = (WebView) field(browser, "web");
                view.getSettings().setBlockNetworkLoads(true);
                view.loadDataWithBaseURL(URL, "<!doctype html><html lang='en'><title>" + TITLE + "</title>"
                        + "<main><p>" + SENTENCE + "</p><form><input value='" + MARKER + "'></form></main></html>",
                        "text/html", "UTF-8", URL);
                return null;
            });
            waitFor(() -> ui(() -> {
                WebView view = (WebView) field(browser, "web");
                return URL.equals(view.getUrl()) && TITLE.equals(view.getTitle()) && view.getProgress() == 100
                        && URI.create(URL).equals(field(field(browser, "active"), "site"));
            }), 8_000, "synthetic page committed without WebView network requests");
            openTool(R.string.browser_interface_view_source);
            waitFor(() -> approvalContains("<p>" + SENTENCE + "</p>"), 4_000, "current source contains original DOM");
            check(approvalContains(browser.getString(R.string.browser_interface_current_markup)),
                    "current markup is labeled separately from a fresh response");
            sheetClick("approval", R.string.browser_workspace_done);
            openTool(R.string.browser_fresh_source);
            check(approvalContains(URL) && approvalContains(browser.getString(R.string.browser_fresh_source_detail)),
                    "fresh source asks for review of the exact URL and discloses anonymous request");
            check(!approvalContains(SENTENCE), "fresh request review does not present existing DOM as a response");
            sheetClick("approval", R.string.browser_workspace_cancel);
            check(ui(() -> field(browser, "approval") == null), "cancel closes without starting fresh source");

            AtomicReference<Intent> captured = new AtomicReference<>();
            ActivityMonitor monitor = new ActivityMonitor() {
                @Override public ActivityResult onStartActivity(Intent launched) {
                    captured.set(new Intent(launched));
                    return new ActivityResult(Activity.RESULT_CANCELED, null);
                }
            };
            addMonitor(monitor);
            try {
                openTool(R.string.browser_external_password_manager);
                check(approvalContains(ORIGIN) && !approvalContains(URL) && !approvalContains(MARKER),
                        "password-manager review only shows the origin, not path or form data");
                sheetClick("approval", R.string.browser_workspace_cancel);
                check(captured.get() == null, "cancel launches no provider");
                List<ResolveInfo> providers = BrowserExternalLink.signInBrowsers(browser, ORIGIN);
                if (!providers.isEmpty()) {
                    ResolveInfo first = providers.get(0);
                    openTool(R.string.browser_external_password_manager);
                    sheetClick("approval", first.loadLabel(browser.getPackageManager()).toString());
                    Intent intent = captured.get();
                    Bundle extras = intent == null ? null : intent.getExtras();
                    check(intent != null && Intent.ACTION_VIEW.equals(intent.getAction())
                            && ORIGIN.equals(intent.getDataString()) && intent.hasCategory(Intent.CATEGORY_BROWSABLE)
                            && first.activityInfo.packageName.equals(intent.getPackage()) && extras != null
                            && extras.size() == 1 && extras.containsKey(BrowserExternalLink.CUSTOM_TAB_SESSION)
                            && extras.getBinder(BrowserExternalLink.CUSTOM_TAB_SESSION) == null
                            && intent.getClipData() == null && intent.getFlags() == 0,
                            "only the approved origin and selected browser leave Anything");
                } else {
                    report.putString("password_provider", "No eligible external browser installed");
                }
            } finally { removeMonitor(monitor); }

            List<BrowserPageTranslation.Pair> installed = BrowserPageTranslation.installed(app);
            openTool(R.string.browser_page_translate);
            if (installed.isEmpty()) {
                waitFor(() -> approvalContains(browser.getString(R.string.browser_page_translate_unavailable)),
                        5_000, "shows no installed on-device pair instead of falling back");
                check(ui(() -> !nodeEnabled("approval", browser.getString(R.string.browser_page_translate_start))),
                        "translation action stays disabled without a local model");
                translationCoverage = "No installed on-device language pair; unavailable behavior verified";
                sheetClick("approval", R.string.browser_workspace_cancel);
            } else {
                Locale uiLocale = browser.getResources().getConfiguration().getLocales().get(0);
                BrowserPageTranslation.Pair english = null;
                for (BrowserPageTranslation.Pair pair : installed) {
                    if ("en".equals(pair.from.getLanguage())) { english = pair; break; }
                }
                waitFor(() -> ui(() -> spinner(sheet("approval")) != null), 5_000, "installed pairs are shown");
                if (english != null) {
                    String label = browser.getString(R.string.browser_page_translate_pair,
                            english.from.getDisplayName(uiLocale), english.to.getDisplayName(uiLocale));
                    check(ui(() -> {
                        Spinner chooser = spinner(sheet("approval"));
                        for (int i = 1; i < chooser.getCount(); i++) {
                            if (label.contentEquals(String.valueOf(chooser.getItemAtPosition(i)))) {
                                chooser.setSelection(i);
                                return true;
                            }
                        }
                        return false;
                    }), "English-to-installed-language pair can be selected");
                    waitFor(() -> ui(() -> nodeEnabled("approval", browser.getString(R.string.browser_page_translate_start))),
                            3_000, "translation enabled only after explicit selection");
                    sheetClick("approval", R.string.browser_page_translate_start);
                    waitFor(() -> ui(() -> nodeEnabled("approval", browser.getString(R.string.browser_page_translate_original))),
                            35_000, "on-device result can switch back to original");
                    check(!approvalContains(SENTENCE) && !approvalContains(MARKER), "translated view differs and omits form marker");
                    sheetClick("approval", R.string.browser_page_translate_original);
                    check(approvalContains(SENTENCE) && !approvalContains(MARKER), "original readable text returns without form value");
                    sheetClick("approval", R.string.browser_page_translate_result);
                    check(!approvalContains(SENTENCE) && !approvalContains(MARKER), "translated view restores without form value");
                    translationCoverage = "Installed on-device language pair translated and restored the fixture";
                    sheetClick("approval", R.string.browser_workspace_done);
                } else {
                    translationCoverage = "Installed pairs found but none starts from English; checked local pair selector";
                    sheetClick("approval", R.string.browser_workspace_cancel);
                }
            }
            check(ui(() -> URL.equals(((WebView) field(browser, "web")).getUrl())),
                    "all reviews leave the original browser tab in place");
        } catch (Throwable error) {
            failure = error;
        } finally {
            if (browser != null) {
                try {
                    runOnMainSync(browser::finish);
                    waitFor(() -> ui(browser::isDestroyed), 3_000, "isolated browser closed");
                    SharedPreferences prefs = app.getSharedPreferences("BrowserActivity", Context.MODE_PRIVATE);
                    SharedPreferences.Editor edit = prefs.edit();
                    if (URL.equals(prefs.getString("openTabs", ""))) edit.remove("openTabs").remove("selectedTab");
                    List<URI> visited = new java.util.ArrayList<>(BrowserBookmarks.decode(prefs.getString("visitedPages", "")));
                    if (visited.remove(URI.create(URL))) edit.putString("visitedPages", BrowserBookmarks.encode(visited));
                    check(edit.commit(), "cleaned up only the synthetic tab and visit");
                }
                catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
        }
        if (failure == null) report.putString("stream", "\nPASS " + checks
                + " Android page-tool scope and review checks\n");
        else {
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            report.putString("stream", "\nFAIL after " + checks + " Android page-tool checks\n" + trace);
        }
        report.putString("translation", translationCoverage);
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }

    private void openTool(int label) {
        ui(() -> {
            click(browser.getWindow().getDecorView(), browser.getString(R.string.browser_workspace_page_actions));
            click(sheet("pagePicker"), browser.getString(R.string.browser_workspace_page_tools));
            click(sheet("pagePicker"), browser.getString(label));
            return null;
        });
    }

    private void sheetClick(String field, int label) { sheetClick(field, browser.getString(label)); }
    private void sheetClick(String field, String label) {
        ui(() -> { click(sheet(field), label); return null; });
    }

    private View sheet(String name) {
        AppSheet sheet = (AppSheet) field(browser, name);
        return sheet == null || !sheet.isShowing() ? null : sheet.getWindow().getDecorView();
    }

    private boolean approvalContains(String text) {
        return ui(() -> contains(sheet("approval"), text));
    }

    private static boolean contains(View node, String text) {
        if (node == null || node.getVisibility() != View.VISIBLE) return false;
        if (node instanceof TextView && ((TextView) node).getText().toString().contains(text)) return true;
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int i = 0; i < group.getChildCount(); i++) if (contains(group.getChildAt(i), text)) return true;
        }
        return false;
    }

    private boolean nodeEnabled(String field, String label) {
        View node = node(sheet(field), label);
        return node != null && node.isEnabled();
    }

    private static Spinner spinner(View node) {
        if (node instanceof Spinner) return (Spinner) node;
        if (node instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) node;
            for (int index = 0; index < group.getChildCount(); index++) {
                Spinner found = spinner(group.getChildAt(index));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void click(View root, String label) {
        View candidate = node(root, label);
        check(candidate != null && candidate.isEnabled() && candidate.performClick(), "tap exact QA control: " + label);
    }

    private static View node(View view, String label) {
        if (view == null || view.getVisibility() != View.VISIBLE) return null;
        if (view.isClickable() && (label.equals(String.valueOf(view.getContentDescription()))
                || view instanceof TextView && label.contentEquals(((TextView) view).getText()))) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = node(group.getChildAt(i), label);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Object field(Object owner, String name) {
        try {
            Field field = owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private <T> T ui(Supplier<T> task) {
        AtomicReference<T> chosen = new AtomicReference<>();
        AtomicReference<Throwable> problem = new AtomicReference<>();
        runOnMainSync(() -> {
            try { chosen.set(task.get()); }
            catch (Throwable error) { problem.set(error); }
        });
        if (problem.get() != null) throw new AssertionError(problem.get());
        return chosen.get();
    }

    private void waitFor(BooleanSupplier valid, long timeout, String label) {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        do {
            if (valid.getAsBoolean()) { check(true, label); return; }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(label);
    }

    private void check(boolean pass, String text) {
        if (!pass) throw new AssertionError(text);
        checks++;
    }
}
