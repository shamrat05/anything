package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.ProxyInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.util.Objects;

/** Opens the real browser network status sheet but intercepts Android settings launches. */
@android.annotation.TargetApi(30)
public final class BrowserNetworkStatusProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private boolean optedIn;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        optedIn = args != null && "synthetic-network-status".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        BrowserActivity browser = null;
        Throwable failure = null;
        try {
            require(optedIn && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 30
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "exact isolated test installation");
            browser = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            final BrowserActivity isolated = browser;
            runOnMainSync(() -> {
                try {
                    Field web = BrowserActivity.class.getDeclaredField("web");
                    web.setAccessible(true);
                    ((WebView) web.get(isolated)).getSettings().setBlockNetworkLoads(true);
                } catch (ReflectiveOperationException denied) { throw new AssertionError(denied); }
            });
            ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
            require(cm != null, "Android network status capability present");
            Network route = cm.getActiveNetwork();
            LinkProperties original = route == null ? null : cm.getLinkProperties(route);
            Boolean dns = original == null ? null : original.isPrivateDnsActive();
            ProxyInfo proxy = cm.getDefaultProxy();
            openNetworkSheet(browser);
            checkView(browser, dns, proxy);
            interceptShortcut(browser, R.string.browser_network_open_settings, Settings.ACTION_WIRELESS_SETTINGS);
            openNetworkSheet(browser);
            checkView(browser, dns, proxy);
            interceptShortcut(browser, R.string.browser_network_open_wifi, Settings.ACTION_WIFI_SETTINGS);
            require(Objects.equals(route, cm.getActiveNetwork()), "Android still reports the original network");
            LinkProperties after = route == null ? null : cm.getLinkProperties(route);
            require(Objects.equals(dns, after == null ? null : after.isPrivateDnsActive())
                    && Objects.equals(proxy, cm.getDefaultProxy()), "Private DNS and proxy state were not changed");
        } catch (Throwable problem) {
            failure = problem;
        } finally {
            if (browser != null) {
                BrowserActivity isolated = browser;
                try { runOnMainSync(isolated::finish); }
                catch (Throwable problem) {
                    if (failure == null) failure = problem; else failure.addSuppressed(problem);
                }
            }
        }
        if (failure == null) {
            result.putString("stream", "\nPASS " + checks + " Android Network Settings status and shortcut checks (no setting changed)\n");
        } else {
            StringWriter message = new StringWriter();
            failure.printStackTrace(new PrintWriter(message));
            result.putString("stream", "\nFAIL Network Settings after " + checks + " checks\n" + message);
        }
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void openNetworkSheet(BrowserActivity browser) {
        find(browser.getString(R.string.browser_workspace_page_actions), true);
        find(browser.getString(R.string.browser_workspace_browser_settings), true);
        find(browser.getString(R.string.browser_network_settings), true);
    }

    private void checkView(BrowserActivity browser, Boolean dns, ProxyInfo proxy) {
        find(browser.getString(dns == null ? R.string.browser_private_dns_unavailable
                : dns ? R.string.browser_private_dns_active : R.string.browser_private_dns_inactive), false);
        find(browser.getString(proxy == null ? R.string.browser_system_proxy_inactive
                : R.string.browser_system_proxy_active), false);
        find(browser.getString(R.string.browser_network_settings_detail), false);
    }

    private void interceptShortcut(BrowserActivity browser, int label, String action) {
        ActivityMonitor monitor = addMonitor(new IntentFilter(action), new ActivityResult(Activity.RESULT_CANCELED, null), true);
        try {
            find(browser.getString(label), true);
            long end = SystemClock.elapsedRealtime() + 1_500;
            while (monitor.getHits() == 0 && SystemClock.elapsedRealtime() < end) SystemClock.sleep(25);
            require(monitor.getHits() == 1, "exact Android settings destination intercepted");
        } finally { removeMonitor(monitor); }
    }

    private void find(String label, boolean click) {
        long end = SystemClock.elapsedRealtime() + 4_500;
        do {
            AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
            try {
                if (match(root, label, click)) {
                    require(true, "visible exact QA control");
                    return;
                }
            } finally { recycle(root); }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < end);
        throw new AssertionError("Expected QA control not found: " + label);
    }

    private boolean match(AccessibilityNodeInfo node, String label, boolean click) {
        if (node == null || !QA.equals(String.valueOf(node.getPackageName()))) return false;
        if (node.isVisibleToUser() && (!click || node.isClickable())
                && (label.equals(String.valueOf(node.getText())) || label.equals(String.valueOf(node.getContentDescription()))))
            return !click || node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo child = node.getChild(index);
            try { if (match(child, label, click)) return true; }
            finally { recycle(child); }
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private void recycle(AccessibilityNodeInfo node) { if (node != null) node.recycle(); }

    private void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
        checks++;
    }
}
