package dev.fastsearch.android;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.function.BooleanSupplier;

/** Real BrowserActivity handoff into the exact, separate, test-only provider package. */
public final class BrowserPasswordProviderProbe extends Instrumentation {
    private static final String PAGE = PasswordProviderFixtureActivity.ORIGIN
            + "synthetic-login?marker=not-a-credential#fixture-fragment";
    private static final String TITLE = "Synthetic provider isolation fixture";
    private boolean authorized;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        authorized = args != null && "offline-password-provider".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        String target = PasswordProviderFixtureActivity.TARGET, provider = PasswordProviderFixtureActivity.PROVIDER;
        Bundle result = new Bundle();
        BrowserActivity browser = null;
        boolean openedFixture = false;
        int status = Activity.RESULT_CANCELED;
        try {
            check(authorized && BuildConfig.DEBUG && android.os.Build.VERSION.SDK_INT >= 29
                    && target.equals(app.getPackageName()) && provider.equals(getContext().getPackageName()),
                    "exact offline fixture target and runner");
            ApplicationInfo providerInfo = getContext().getApplicationInfo();
            check(app.getApplicationInfo().uid == android.os.Process.myUid()
                    && providerInfo.uid != android.os.Process.myUid(), "Android assigns distinct app and provider UIDs");
            browser = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            BrowserActivity screen = browser;
            runOnMainSync(() -> {
                WebView web = web(screen);
                web.getSettings().setBlockNetworkLoads(true);
                web.loadDataWithBaseURL(PAGE, "<!doctype html><title>" + TITLE
                        + "</title><p>Not a credential.</p>"
                        + "<form><input value='not-a-credential-username'>"
                        + "<input type='password' value='not-a-credential-value'></form>",
                        "text/html", "UTF-8", PAGE);
            });
            await(() -> {
                Object active = field(screen, "active");
                return active != null && PAGE.equals(web(screen).getUrl()) && TITLE.equals(web(screen).getTitle())
                        && URI.create(PAGE).equals(field(active, "site")) && web(screen).getProgress() == 100;
            }, "owned fixture page ready on the main thread");
            openReview(screen);
            String reviewedOrigin = findText(target, PasswordProviderFixtureActivity.ORIGIN);
            find(target, screen.getString(R.string.browser_workspace_cancel), true);
            await(() -> screen.hasWindowFocus() && PAGE.equals(web(screen).getUrl())
                    && field(screen, "approval") == null, "cancel returns to the original page");
            check(!node(provider, PasswordProviderFixtureActivity.READY, false), "cancel did not launch the provider");
            // No generic browser registration: use the production handoff on the exact reviewed
            // origin after testing the actual preview/cancel. This does not retest picker eligibility.
            Intent handoff = BrowserExternalLink.signInTab(reviewedOrigin, provider);
            check(handoff != null && provider.equals(handoff.getPackage()), "explicit handoff to synthetic package only");
            runOnMainSync(() -> screen.startActivity(handoff));
            openedFixture = true;
            find(provider, PasswordProviderFixtureActivity.READY, false);
            File otherCanary = new File(new File(providerInfo.dataDir, "no_backup"), PasswordProviderFixtureActivity.CANARY_NAME);
            try (FileInputStream readable = new FileInputStream(otherCanary)) {
                throw new AssertionError("Anything could access the provider's private canary");
            } catch (FileNotFoundException | SecurityException expected) {
                check(true, "the provider-owner-readable private canary cannot be opened by Anything");
            }
            check(getUiAutomation().performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK), "leave exact provider");
            openedFixture = false;
            await(() -> screen.hasWindowFocus() && PAGE.equals(web(screen).getUrl())
                    && web(screen).getSettings().getBlockNetworkLoads(), "original page comes back unchanged and offline");
            result.putString("stream", "PASS " + checks
                    + " synthetic password-provider handoff checks (actual second UID; no network or account)");
            status = Activity.RESULT_OK;
        } catch (Exception | AssertionError failure) {
            result.putString("stream", "FAIL password-provider after " + checks + " checks: " + failure);
        } finally {
            if (openedFixture && node(provider, PasswordProviderFixtureActivity.READY, false))
                getUiAutomation().performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK);
            if (browser != null) {
                BrowserActivity screen = browser;
                runOnMainSync(screen::finish);
            }
        }
        finish(status, result);
    }

    private void openReview(BrowserActivity screen) {
        String target = PasswordProviderFixtureActivity.TARGET;
        find(target, screen.getString(R.string.browser_workspace_page_actions), true);
        find(target, screen.getString(R.string.browser_workspace_page_tools), true);
        find(target, screen.getString(R.string.browser_external_password_manager), true);
    }

    private String findText(String pkg, String expected) {
        long deadline = SystemClock.elapsedRealtime() + 4_000;
        do {
            AccessibilityNodeInfo node = getUiAutomation().getRootInActiveWindow();
            try {
                String read = readText(node, pkg, expected);
                if (read != null) {
                    check(true, "exact origin read from the actual browser review");
                    return read;
                }
            } finally { recycle(node); }
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("missing exact reviewed origin");
    }

    private String readText(AccessibilityNodeInfo node, String pkg, String expected) {
        if (node == null || !pkg.contentEquals(String.valueOf(node.getPackageName()))) return null;
        CharSequence value = node.getText();
        if (node.isVisibleToUser() && value != null && expected.contentEquals(value)) return value.toString();
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            try {
                String found = readText(child, pkg, expected);
                if (found != null) return found;
            } finally { recycle(child); }
        }
        return null;
    }

    private void find(String pkg, String label, boolean click) {
        long deadline = SystemClock.elapsedRealtime() + 4_000;
        do {
            if (node(pkg, label, click)) { check(true, "exact label from authorized package: " + label); return; }
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("missing expected label: " + label);
    }

    private boolean node(String pkg, String label, boolean click) {
        AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
        try { return node(root, pkg, label, click); }
        finally { recycle(root); }
    }

    private boolean node(AccessibilityNodeInfo item, String pkg, String label, boolean click) {
        if (item == null || !pkg.contentEquals(String.valueOf(item.getPackageName()))) return false;
        if (item.isVisibleToUser() && (!click || item.isClickable())
                && (label.contentEquals(String.valueOf(item.getText()))
                || label.contentEquals(String.valueOf(item.getContentDescription()))))
            return !click || item.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        for (int index = 0; index < item.getChildCount(); index++) {
            AccessibilityNodeInfo child = item.getChild(index);
            try { if (node(child, pkg, label, click)) return true; }
            finally { recycle(child); }
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private void recycle(AccessibilityNodeInfo item) { if (item != null) item.recycle(); }

    private void await(BooleanSupplier condition, String detail) {
        long deadline = SystemClock.elapsedRealtime() + 5_000;
        do {
            boolean[] okay = new boolean[1];
            runOnMainSync(() -> okay[0] = condition.getAsBoolean());
            if (okay[0]) { check(true, detail); return; }
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(detail);
    }

    private static WebView web(BrowserActivity browser) { return (WebView) field(browser, "web"); }
    private static Object field(Object owner, String name) {
        try {
            Field field = owner.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(owner);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private void check(boolean pass, String detail) {
        if (!pass) throw new AssertionError(detail);
        checks++;
    }
}
