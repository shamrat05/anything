package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;
import android.widget.TextView;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Offline app-level acceptance of the local text import and explicit Save actions. */
public final class BrowserAdFilterRulesProbe extends Instrumentation {
    private static final String PACKAGE = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String PREF = "adHostRules";
    private static final String GUARD = "synthetic-browser-ad-filter";
    private static final String RULES = "! Offline Android fixture\n"
            + "/[.]example[.]net\\/fixture-banner[0-9]+[.]png$/$domain=example.com|~login.example.com\n"
            + "@@/[.]example[.]net\\/fixture-banner42[.]png$/$from=example.com\n"
            + "/fixture-global[.]gif/\n"
            + "/fixture-unsupported[.]gif/$domain=example.com,redirect=fixture\n"
            + "/fixture-lookahead(?=off)/$domain=example.com\n";
    private boolean optedIn;
    private int checks;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        optedIn = arguments != null && GUARD.equals(arguments.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        BrowserActivity browser = null;
        BrowserActivity reopened = null;
        SharedPreferences prefs = null;
        String oldRules = null;
        File fixture = null;
        int status = Activity.RESULT_CANCELED;
        try {
            Context app = getTargetContext();
            require(optedIn && BuildConfig.DEBUG && PACKAGE.equals(app.getPackageName())
                    && (PACKAGE + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "opted-in isolated debug package");
            browser = startBrowser(app);
            BrowserActivity first = browser;
            blockNetwork(first);
            prefs = onUi(() -> first.getPreferences(Context.MODE_PRIVATE));
            oldRules = prefs.getString(PREF, null);
            BrowserAdFilter original = onUi(() -> field(first, "adFilter", BrowserAdFilter.class));

            // Use a single same-UID, exact temporary content URI, mirroring the workspace import probe.
            Uri uri = ScanCaptureProvider.create(app);
            fixture = ScanCaptureProvider.slot(app, uri);
            Files.write(fixture.toPath(), RULES.getBytes(StandardCharsets.UTF_8));
            openRuleEditor(first);
            IntentFilter picker = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.addDataType("text/plain");
            ActivityMonitor monitor = addMonitor(picker, new ActivityResult(Activity.RESULT_OK, new Intent().setData(uri)), true);
            try {
                clickLabel(first.getString(R.string.browser_workspace_import_ad_rules));
                try (Node reviewed = awaitNode(RULES, true, false)) {
                    require(reviewed.value.isEditable(), "selected text file is visible in the review editor");
                }
                require(monitor.getHits() == 1, "import selected exactly one text document");
                require(java.util.Objects.equals(oldRules, prefs.getString(PREF, null))
                                && original == onUi(() -> field(first, "adFilter", BrowserAdFilter.class)),
                        "preview alone does not replace saved rules or the live filter");
                clickLabel(first.getString(R.string.browser_workspace_save_ad_rules));
            } finally {
                removeMonitor(monitor);
            }
            SharedPreferences saved = prefs;
            await(() -> RULES.equals(saved.getString(PREF, null)), "Save persists the reviewed list verbatim");
            verifyFilter(onUi(() -> field(first, "adFilter", BrowserAdFilter.class)));
            onUi(() -> { first.finish(); return null; });
            await(() -> onUi(first::isDestroyed), "the first browser activity closed");
            reopened = startBrowser(app);
            BrowserActivity fresh = reopened;
            blockNetwork(fresh);
            require(RULES.equals(onUi(() -> fresh.getPreferences(Context.MODE_PRIVATE).getString(PREF, null))),
                    "a newly opened browser reads the saved filter text");
            verifyFilter(onUi(() -> field(fresh, "adFilter", BrowserAdFilter.class)));
            result.putString("stream", "PASS " + checks + " Android ad-filter import, save and reopen checks\n");
            status = Activity.RESULT_OK;
        } catch (Throwable failure) {
            StringWriter stack = new StringWriter();
            failure.printStackTrace(new PrintWriter(stack));
            result.putString("stream", "FAIL Android ad-filter rules after " + checks + " checks\n" + stack);
        } finally {
            try {
                if (prefs != null) {
                    SharedPreferences.Editor editor = prefs.edit();
                    if (oldRules == null) editor.remove(PREF); else editor.putString(PREF, oldRules);
                    if (!editor.commit()) throw new AssertionError("could not restore the isolated rule preference");
                }
            } catch (Throwable failure) {
                result.putString("preference_cleanup", failure.toString());
                status = Activity.RESULT_CANCELED;
            }
            boolean firstClosed = finishBrowser(browser);
            boolean reopenedClosed = finishBrowser(reopened);
            if (!firstClosed || !reopenedClosed) {
                result.putString("activity_cleanup", "could not finish an isolated browser activity");
                status = Activity.RESULT_CANCELED;
            }
            if (fixture != null && !fixture.delete()) {
                result.putString("fixture_cleanup", "could not remove the isolated text fixture");
                status = Activity.RESULT_CANCELED;
            }
        }
        finish(status, result);
    }

    private BrowserActivity startBrowser(Context app) {
        return (BrowserActivity) startActivitySync(
                new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void blockNetwork(BrowserActivity browser) {
        onUi(() -> {
            field(browser, "web", WebView.class).getSettings().setBlockNetworkLoads(true);
            return null;
        });
    }

    private boolean finishBrowser(BrowserActivity browser) {
        if (browser == null) return true;
        try {
            onUi(() -> { if (!browser.isFinishing() && !browser.isDestroyed()) browser.finish(); return null; });
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void openRuleEditor(BrowserActivity browser) {
        onUi(() -> {
            View pageActions = selectButton(browser.getWindow().getDecorView(),
                    browser.getString(R.string.browser_workspace_page_actions));
            require(pageActions != null && pageActions.performClick(), "open the browser actions menu");
            AppSheet pagePicker = field(browser, "pagePicker", AppSheet.class);
            require(pagePicker.isShowing(), "browser actions menu opened");
            String label = browser.getString(R.string.browser_workspace_browser_settings);
            View settings = selectButton(pagePicker.getWindow().getDecorView(), label);
            require(settings != null && settings.performClick(), "open browser settings");
            return null;
        });
        String search = browser.getString(R.string.browser_workspace_settings_search);
        String label = browser.getString(R.string.browser_workspace_ad_rules);
        try (Node node = awaitNode(search, true, false)) {
            Bundle value = new Bundle();
            value.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, label);
            require(node.value.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, value), "search the settings for ad filters");
        }
        clickLabel(label);
    }

    private static View selectButton(View view, String label) {
        if (view.getVisibility() != View.VISIBLE || !view.isEnabled()) return null;
        if (view.isClickable() && (label.contentEquals(String.valueOf(view.getContentDescription()))
                || view instanceof TextView && label.contentEquals(((TextView) view).getText()))) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = selectButton(group.getChildAt(i), label);
                if (child != null) return child;
            }
        }
        return null;
    }

    private void verifyFilter(BrowserAdFilter filter) {
        URI included = URI.create("https://example.com/article");
        URI excluded = URI.create("https://a.login.example.com/article");
        URI other = URI.create("https://example.org/article");
        URI matched = URI.create("https://cdn.example.net/FIXTURE-banner17.png");
        require(filter.blocks(matched, included), "bounded raw rule matches with default case folding");
        require(!filter.blocks(matched, excluded) && !filter.blocks(matched, other),
                "excluded and unrelated pages remain unaffected");
        require(!filter.blocks(URI.create("https://cdn.example.net/fixture-banner42.png"), included),
                "an exact raw exception overrides the scoped block");
        require(!filter.blocks(URI.create(matched + "?v=1"), included), "anchor remains exact for the full URL");
        require(!filter.blocks(URI.create("https://cdn.example.net/fixture-global.gif"), included),
                "raw regex without included scope stays inert");
        require(!filter.blocks(URI.create("https://cdn.example.net/fixture-unsupported.gif"), included)
                        && !filter.blocks(URI.create("https://cdn.example.net/fixture-lookaheadoff"), included),
                "unsupported redirect and syntax do not broaden the filter");
    }

    private void clickLabel(String label) {
        try (Node node = awaitNode(label, false, true)) {
            require(node.value.performAction(AccessibilityNodeInfo.ACTION_CLICK), "click " + label);
        }
    }

    private Node awaitNode(String label, boolean editable, boolean clickable) {
        Node[] result = new Node[1];
        await(() -> {
            try (Node root = new Node(getUiAutomation().getRootInActiveWindow())) {
                result[0] = findNode(root.value, label, editable, clickable);
                return result[0] != null;
            }
        }, "visible app control: " + (editable && label.equals(RULES) ? "fixture preview" : label));
        return result[0];
    }

    @SuppressWarnings("deprecation")
    private Node findNode(AccessibilityNodeInfo node, String label, boolean editable, boolean clickable) {
        if (node == null || !PACKAGE.equals(String.valueOf(node.getPackageName()))) return null;
        if (node.isVisibleToUser() && node.isEditable() == editable && (!clickable || node.isClickable())
                && (label.equals(String.valueOf(node.getText())) || label.equals(String.valueOf(node.getContentDescription()))
                || label.equals(String.valueOf(node.getHintText())))) return new Node(AccessibilityNodeInfo.obtain(node));
        for (int i = 0; i < node.getChildCount(); i++) {
            try (Node child = new Node(node.getChild(i))) {
                Node matched = findNode(child.value, label, editable, clickable);
                if (matched != null) return matched;
            }
        }
        return null;
    }

    private static final class Node implements AutoCloseable {
        final AccessibilityNodeInfo value;
        Node(AccessibilityNodeInfo value) { this.value = value; }
        @SuppressWarnings("deprecation")
        @Override public void close() { if (value != null) value.recycle(); }
    }

    private static <T> T field(BrowserActivity browser, String name, Class<T> type) {
        try {
            Field field = BrowserActivity.class.getDeclaredField(name);
            field.setAccessible(true);
            return type.cast(field.get(browser));
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private <T> T onUi(Supplier<T> work) {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { result.set(work.get()); } catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
        return result.get();
    }

    private void await(BooleanSupplier condition, String label) {
        long until = SystemClock.uptimeMillis() + 8000;
        do {
            if (condition.getAsBoolean()) { require(true, label); return; }
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < until);
        require(false, label);
    }

    private void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
