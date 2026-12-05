package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** One explicitly enabled public HTTPS fixture fetch from the real page tool in the QA app. */
@android.annotation.TargetApi(31)
public final class BrowserFreshSourceHttpsProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String URL = "https://httpbingo.org/html";
    private static final URI FIXTURE = URI.create(URL);
    private static final String TITLE = "Anything offline-only synthetic source fixture";
    private static final String MARKER = "ANYTHING_OFFLINE_ONLY_DOM_36127";
    private static final Pattern REMOTE_HEADING = Pattern.compile(
            "(?is)<h1\\b[^>]*>[^<]*Herman Melville[^<]*Moby-Dick[^<]*</h1>");
    private BrowserActivity browser;
    private ConnectivityManager connectivity;
    private Context app;
    private Network wifi;
    private boolean optedIn;
    private int checks;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        optedIn = options != null && "public-https-source-httpbingo".equals(options.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Bundle report = new Bundle();
        Throwable failure = null;
        SharedPreferences prefs = null;
        boolean wasVisited = false, hadTabs = false, hadSelection = false;
        int oldSelection = 0;
        try {
            app = getTargetContext();
            check(optedIn && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "explicitly opted into the exact isolated QA app and instrumentation UID");
            connectivity = app.getSystemService(ConnectivityManager.class);
            check(connectivity != null, "Android network state available");
            wifi = connectivity.getActiveNetwork();
            guardRoute();
            check(true, "airplane mode on; validated direct Wi-Fi only, with no cellular or VPN");
            check(FIXTURE.equals(BrowserPublicPageSource.reviewAddress(FIXTURE)),
                    "one hard-coded public HTTPS fixture address");
            checkAnonymousWireBuilder();
            prefs = app.getSharedPreferences("BrowserActivity", Context.MODE_PRIVATE);
            check(prefs.getString("openTabs", "").isEmpty(), "QA browser has no existing tabs to restore");
            hadTabs = prefs.contains("openTabs");
            hadSelection = prefs.contains("selectedTab");
            oldSelection = prefs.getInt("selectedTab", 0);
            wasVisited = BrowserBookmarks.decode(prefs.getString("visitedPages", "")).contains(FIXTURE);
            browser = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

            ui(() -> {
                WebView view = web();
                view.getSettings().setBlockNetworkLoads(true);
                view.loadDataWithBaseURL(URL, "<!doctype html><html lang='en'><head><meta charset='utf-8'>"
                                + "<title>" + TITLE + "</title></head><body><p>" + MARKER + "</p></body></html>",
                        "text/html", "UTF-8", URL);
                return null;
            });
            waitFor(() -> ui(this::localPageLoaded), 8_000, "synthetic same-URL page has loaded with WebView networking blocked");

            openTool(R.string.browser_interface_view_source);
            waitFor(() -> ui(() -> contains(sheet("approval"), "<p>" + MARKER + "</p>")), 4_000,
                    "current markup contains only the intentionally distinct local fixture");
            check(ui(() -> contains(sheet("approval"), browser.getString(R.string.browser_interface_current_markup))
                            && !contains(sheet("approval"), "Moby-Dick")),
                    "current-markup label and no remote fixture heading before fresh request");
            ui(() -> { click(sheet("approval"), R.string.browser_workspace_done); return null; });

            openTool(R.string.browser_fresh_source);
            check(ui(() -> contains(sheet("approval"), URL)
                            && contains(sheet("approval"), browser.getString(R.string.browser_fresh_source_detail))
                            && !contains(sheet("approval"), MARKER)
                            && !contains(sheet("approval"), "Moby-Dick")),
                    "real page tool displays exact URL and explicit request review before fetching");
            ui(() -> {
                guardRoute(); // immediately before the only outbound action
                check(localPageLoaded(), "WebView remains on its offline fixture as fetch begins");
                click(sheet("approval"), R.string.browser_fresh_source_fetch);
                return null;
            });
            waitFor(() -> ui(() -> {
                View result = sheet("approval");
                return contains(result, browser.getString(R.string.browser_fresh_source_result))
                        && hasRemoteMarkup(result);
            }), 23_000, "real fresh-source sheet shows the public HTTPS response's Moby-Dick HTML heading");
            check(ui(() -> localPageLoaded() && !contains(sheet("approval"), MARKER)),
                    "fresh result does not use synthetic DOM; navigation/blocked WebView remain unchanged");
            ui(() -> { click(sheet("approval"), R.string.browser_workspace_done); return null; });
            guardRoute();
            check(true, "same safe route still in place after the result");
        } catch (Throwable error) {
            failure = error;
        } finally {
            if (browser != null) {
                try {
                    ui(() -> {
                        // Dismissal closes an outstanding production request. Never toggle any radio.
                        AppSheet approval = (AppSheet) field(browser, "approval");
                        if (approval != null && approval.isShowing()) approval.dismiss();
                        browser.finish();
                        return null;
                    });
                    long stop = SystemClock.elapsedRealtime() + 3_000;
                    while (!ui(browser::isDestroyed) && SystemClock.elapsedRealtime() < stop) SystemClock.sleep(40);
                    check(ui(browser::isDestroyed), "isolated QA browser closed");
                    SharedPreferences.Editor edit = prefs.edit();
                    if (URL.equals(prefs.getString("openTabs", ""))) {
                        if (hadTabs) edit.putString("openTabs", ""); else edit.remove("openTabs");
                        if (hadSelection) edit.putInt("selectedTab", oldSelection); else edit.remove("selectedTab");
                    }
                    List<URI> visited = new ArrayList<>(BrowserBookmarks.decode(prefs.getString("visitedPages", "")));
                    if (!wasVisited && visited.remove(FIXTURE)) edit.putString("visitedPages", BrowserBookmarks.encode(visited));
                    check(edit.commit(), "cleaned up only the probe-created synthetic QA visit and tab");
                } catch (Throwable cleanup) {
                    if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
                }
            }
        }
        if (failure == null) report.putString("stream", "\nPASS " + checks
                + " real fresh source HTTPS checks (client-side request shape; no server log inspection)\n");
        else {
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            report.putString("stream", "\nFAIL after " + checks + " fresh source HTTPS checks\n" + trace);
        }
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, report);
    }

    private void checkAnonymousWireBuilder() throws java.io.IOException {
        // This is the exact byte builder used by BrowserPublicPageSource.Request.read(), not a packet capture.
        String wire = new String(BrowserDownloadProtocol.request(FIXTURE, 0, null), StandardCharsets.US_ASCII);
        String[] lines = wire.split("\r\n", -1);
        check(lines.length == 8 && "GET /html HTTP/1.1".equals(lines[0])
                        && "Host: httpbingo.org".equals(lines[1]) && lines[6].isEmpty() && lines[7].isEmpty(),
                "request builder emits exact GET path, public host and empty body");
        Set<String> names = new HashSet<>();
        for (int i = 1; i < 6; i++) {
            int colon = lines[i].indexOf(':');
            check(colon > 0 && names.add(lines[i].substring(0, colon).toLowerCase(Locale.ROOT)),
                    "one well-formed wire header");
        }
        check(names.equals(Set.of("host", "user-agent", "accept", "accept-encoding", "connection"))
                        && !wire.contains(MARKER),
                "client wire builder has no Cookie, Authorization, Referer, extra header, or DOM marker");
    }

    private void guardRoute() {
        if (Settings.Global.getInt(app.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 1
                || wifi == null || !wifi.equals(connectivity.getActiveNetwork())
                || connectivity.getDefaultProxy() != null) {
            throw new AssertionError("Keep airplane mode ON with the same direct Wi-Fi route and no proxy");
        }
        NetworkCapabilities active = connectivity.getNetworkCapabilities(wifi);
        if (active == null || !active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || active.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                || active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !active.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            throw new AssertionError("Validated direct Internet Wi-Fi is required");
        }
        for (Network network : connectivity.getAllNetworks()) {
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            if (caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))) {
                throw new AssertionError("Cellular and VPN must be unavailable for the entire QA probe");
            }
        }
    }

    private WebView web() { return (WebView) field(browser, "web"); }

    private boolean localPageLoaded() {
        WebView view = web();
        return view.getSettings().getBlockNetworkLoads() && URL.equals(view.getUrl())
                && TITLE.equals(view.getTitle()) && view.getProgress() == 100
                && FIXTURE.equals(field(field(browser, "active"), "site"));
    }

    private void openTool(int label) {
        ui(() -> {
            click(browser.getWindow().getDecorView(), R.string.browser_workspace_page_actions);
            click(sheet("pagePicker"), R.string.browser_workspace_page_tools);
            click(sheet("pagePicker"), label);
            return null;
        });
    }

    private View sheet(String member) {
        AppSheet dialog = (AppSheet) field(browser, member);
        return dialog == null || !dialog.isShowing() ? null : dialog.getWindow().getDecorView();
    }

    private boolean contains(View root, String text) {
        return find(root, view -> view instanceof TextView
                && ((TextView) view).getText().toString().contains(text)) != null;
    }

    private boolean hasRemoteMarkup(View root) {
        return find(root, view -> view instanceof TextView && ((TextView) view).isTextSelectable()
                && REMOTE_HEADING.matcher(((TextView) view).getText()).find()) != null;
    }

    private void click(View root, int text) {
        String label = browser.getString(text);
        View control = find(root, view -> view.isClickable()
                && (label.equals(String.valueOf(view.getContentDescription()))
                || view instanceof TextView && label.contentEquals(((TextView) view).getText())));
        check(control != null && control.isEnabled() && control.performClick(), "tap exact QA control: " + label);
    }

    private static View find(View root, java.util.function.Predicate<View> match) {
        if (root == null || root.getVisibility() != View.VISIBLE) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), match);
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
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { result.set(task.get()); }
            catch (Throwable error) { failure.set(error); }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
        return result.get();
    }

    private void waitFor(BooleanSupplier condition, long timeout, String label) {
        long deadline = SystemClock.elapsedRealtime() + timeout;
        do {
            guardRoute();
            if (condition.getAsBoolean()) { check(true, label); return; }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(label);
    }

    private void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
