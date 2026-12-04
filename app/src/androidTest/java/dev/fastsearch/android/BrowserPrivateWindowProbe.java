package dev.fastsearch.android;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.Bundle;
import android.os.SystemClock;
import android.webkit.WebView;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Disposable no-network WebView acceptance checks for the private-window lifecycle. */
public final class BrowserPrivateWindowProbe extends Instrumentation {
    private static final String PACKAGE = "com.callcraftstudio.anything.browserprivate.fresh";
    private static final String ORIGIN = "https://example.org/";
    private static final String NORMAL = ORIGIN + "normal-fixture";
    private static final String PRIVATE = ORIGIN + "private-fixture";
    private static final String ORPHAN = "AnythingPrivate-e680bc83-ac41-48ac-a3d1-91fdae6ed330";
    private boolean authorized;
    private String orphanMode;
    private int checks;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        authorized = arguments != null && "synthetic-private-browser".equals(arguments.getString("guard"));
        orphanMode = arguments == null ? null : arguments.getString("orphan");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Activity regular = null;
        Activity privateWindow = null;
        Activity reopened = null;
        int status = Activity.RESULT_CANCELED;
        try {
            Context app = getTargetContext();
            require(authorized && BuildConfig.DEBUG && PACKAGE.equals(app.getPackageName())
                    && (PACKAGE + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated fixture package");
            if (orphanMode != null) {
                checkOrphan(result);
                return;
            }
            require(onUi(BrowserPrivateProfile::available), "WebView supports isolation and full browsing-data deletion");
            regular = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            WebView normalView = view(regular);
            load(normalView, NORMAL);
            Profile normal = onUi(() -> WebViewCompat.getProfile(normalView));
            setCookie(normal, "ordinary-value");
            require("\"ordinary-value\"".equals(script(normalView,
                    "localStorage.setItem('private_qa','ordinary-value'); localStorage.getItem('private_qa')")),
                    "ordinary WebView saves its fixture storage");
            Activity regularActivity = regular;
            SharedPreferences regularPrefs = onUi(() -> regularActivity.getPreferences(Context.MODE_PRIVATE));
            Map<String, ?> savedRegular = regularPrefs.getAll();
            int downloadCount = downloads(app);

            privateWindow = startActivitySync(new Intent(app, BrowserPrivateActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Activity firstPrivate = privateWindow;
            WebView firstView = view(firstPrivate);
            load(firstView, PRIVATE);
            Profile first = onUi(() -> WebViewCompat.getProfile(firstView));
            require(!profileName(normal).equals(profileName(first)), "regular and private use separate WebView profiles");
            require(noCookie(first), "ordinary cookies are absent in private");
            require("null".equals(script(firstView, "localStorage.getItem('private_qa')")),
                    "ordinary site storage is absent in private");
            setCookie(first, "private-value");
            require("\"private-value\"".equals(script(firstView,
                    "localStorage.setItem('private_qa','private-value'); localStorage.getItem('private_qa')")),
                    "private WebView saves its own session storage");
            onUi(() -> { invoke(firstPrivate, "newTab"); return null; });
            WebView secondView = view(firstPrivate);
            load(secondView, PRIVATE + "-second-tab");
            Profile second = onUi(() -> WebViewCompat.getProfile(secondView));
            require(profileName(first).equals(profileName(second)), "tabs in one private window share one private profile");
            require("private_qa=private-value".equals(cookie(second)), "second private tab sees its session cookie");
            require("\"private-value\"".equals(script(secondView, "localStorage.getItem('private_qa')")),
                    "second private tab sees private site storage");
            BrowserDownloadService.Job original = onUi(BrowserDownloadService::current);
            onUi(() -> {
                invoke(firstPrivate, "offer",
                        new Class<?>[]{String.class, String.class, String.class, long.class},
                        PRIVATE + ".mp4", null, "video/mp4", 1024L);
                require(field(firstPrivate, "approval") == null, "private download cannot reach the transfer approval");
                require(BrowserDownloadService.current() == original, "private download cannot start an Anything job");
                invoke(firstPrivate, "setQueue", new Class<?>[]{boolean.class}, true);
                require(Boolean.FALSE.equals(field(firstPrivate, "showingQueue")), "private window cannot show the shared queue");
                require(firstPrivate.getPreferences(Context.MODE_PRIVATE).getAll().isEmpty(), "private tabs and visits leave no activity preferences");
                return null;
            });
            require(downloads(app) == downloadCount, "private link added no Android download row");
            require(regularPrefs.getAll().equals(savedRegular), "private navigation changed no ordinary tabs or history");
            onUi(() -> { invoke(firstPrivate, "closeCurrentTab"); invoke(firstPrivate, "closeCurrentTab"); return null; });
            await(() -> onUi(firstPrivate::isDestroyed), "closing the last private tab destroys the private window");
            await(() -> noCookie(first), "closing the private window clears its cookie");
            require("private_qa=ordinary-value".equals(cookie(normal)), "private cleanup preserves the ordinary cookie");
            reopened = startActivitySync(new Intent(app, BrowserPrivateActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            WebView reopenedView = view(reopened);
            load(reopenedView, PRIVATE);
            Profile fresh = onUi(() -> WebViewCompat.getProfile(reopenedView));
            require(!profileName(first).equals(profileName(fresh)), "reopened private window uses a new profile");
            require(noCookie(fresh), "reopened private window has no prior private cookie");
            require("null".equals(script(reopenedView, "localStorage.getItem('private_qa')")),
                    "reopened private window has no prior private storage");
            result.putString("stream", "PASS " + checks + " Android private-window assertions\n");
            status = Activity.RESULT_OK;
        } catch (Throwable failure) {
            StringWriter detail = new StringWriter();
            failure.printStackTrace(new PrintWriter(detail));
            result.putString("stream", "FAIL private-window probe after " + checks + " assertions\n" + detail);
        } finally {
            close(reopened);
            close(privateWindow);
            close(regular);
        }
        finish(status, result);
    }

    private void checkOrphan(Bundle result) throws Exception {
        require(onUi(() -> WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)),
                "system WebView supports separate profiles");
        if ("prepare".equals(orphanMode)) {
            Profile orphan = onUi(() -> ProfileStore.getInstance().getOrCreateProfile(ORPHAN));
            setCookie(orphan, "interrupted-session");
            onUi(() -> { orphan.getCookieManager().flush(); return null; });
            File metadata = new File(getTargetContext().getDataDir(), "app_webview/pref_store");
            await(() -> recordedOrphan(metadata), 20_000, "the fixture is in WebView's durable profile index");
            result.putString("stream", "PASS isolated orphan seeded for the next browser process\n");
        } else if ("verify".equals(orphanMode)) {
            require(onUi(() -> ProfileStore.getInstance().getAllProfileNames().contains(ORPHAN)),
                    "the interrupted private profile existed before browser startup");
            require(onUi(BrowserPrivateProfile::cleanOrphans), "startup cleaned interrupted profiles");
            require(onUi(() -> !ProfileStore.getInstance().getAllProfileNames().contains(ORPHAN)
                            && ProfileStore.getInstance().getAllProfileNames().contains(Profile.DEFAULT_PROFILE_NAME)),
                    "the orphan was removed and the default profile stayed");
            result.putString("stream", "PASS startup deleted the interrupted private profile\n");
        } else {
            throw new AssertionError("Unexpected orphan fixture mode");
        }
        finish(Activity.RESULT_OK, result);
    }

    private WebView view(Activity activity) {
        await(() -> onUi(() -> field(activity, "web") instanceof WebView), "Browser WebView is ready");
        return onUi(() -> (WebView) field(activity, "web"));
    }

    private boolean recordedOrphan(File metadata) {
        try { return new String(Files.readAllBytes(metadata.toPath()), StandardCharsets.UTF_8).contains(ORPHAN); }
        catch (IOException pending) { return false; }
    }

    private void load(WebView web, String address) throws Exception {
        onUi(() -> {
            web.getSettings().setBlockNetworkLoads(true);
            web.loadDataWithBaseURL(address, "<!doctype html><title>Private window fixture</title><p>Fixture</p>",
                    "text/html", "UTF-8", address);
            return null;
        });
        await(() -> onUi(() -> address.equals(web.getUrl()) && "Private window fixture".equals(web.getTitle())
                && web.getProgress() == 100), "synthetic page loaded with network blocked");
    }

    private void setCookie(Profile profile, String value) throws Exception {
        CountDownLatch callback = new CountDownLatch(1);
        onUi(() -> {
            profile.getCookieManager().setCookie(ORIGIN, "private_qa=" + value + "; Secure",
                    applied -> { if (Boolean.TRUE.equals(applied)) callback.countDown(); });
            return null;
        });
        require(callback.await(6, TimeUnit.SECONDS) && ("private_qa=" + value).equals(cookie(profile)),
                "the synthetic profile accepted its cookie");
    }

    private String cookie(Profile profile) {
        return onUi(() -> profile.getCookieManager().getCookie(ORIGIN));
    }

    private boolean noCookie(Profile profile) {
        String value = cookie(profile);
        return value == null || value.isEmpty();
    }

    private String profileName(Profile profile) {
        return onUi(profile::getName);
    }

    private String script(WebView view, String javascript) throws Exception {
        CountDownLatch callback = new CountDownLatch(1);
        AtomicReference<String> value = new AtomicReference<>();
        onUi(() -> {
            view.evaluateJavascript(javascript, answer -> { value.set(answer); callback.countDown(); });
            return null;
        });
        if (!callback.await(6, TimeUnit.SECONDS)) throw new AssertionError("WebView script timed out");
        return value.get();
    }

    private int downloads(Context context) {
        DownloadManager manager = context.getSystemService(DownloadManager.class);
        try (Cursor cursor = manager.query(new DownloadManager.Query())) {
            if (cursor == null) throw new AssertionError("Android Downloads query unavailable");
            return cursor.getCount();
        }
    }

    private void close(Activity activity) {
        if (activity != null) onUi(() -> { if (!activity.isDestroyed()) activity.finish(); return null; });
    }

    private void await(BooleanSupplier condition, String label) {
        await(condition, 8_000, label);
    }

    private void await(BooleanSupplier condition, long timeout, String label) {
        long deadline = SystemClock.uptimeMillis() + timeout;
        while (!condition.getAsBoolean()) {
            if (SystemClock.uptimeMillis() >= deadline) throw new AssertionError(label);
            SystemClock.sleep(80);
        }
        checks++;
    }

    private <T> T onUi(Supplier<T> action) {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { value.set(action.get()); }
            catch (Throwable problem) { failure.set(problem); }
        });
        if (failure.get() != null) throw new AssertionError("Private fixture UI operation failed", failure.get());
        return value.get();
    }

    private Object field(Activity activity, String name) {
        try {
            Field field = BrowserActivity.class.getDeclaredField(name);
            field.setAccessible(true);
            return field.get(activity);
        } catch (ReflectiveOperationException failed) {
            throw new AssertionError(name, failed);
        }
    }

    private void invoke(Activity activity, String name) {
        invoke(activity, name, new Class<?>[0]);
    }

    private void invoke(Activity activity, String name, Class<?>[] types, Object... arguments) {
        try {
            Method method = BrowserActivity.class.getDeclaredMethod(name, types);
            method.setAccessible(true);
            method.invoke(activity, arguments);
        } catch (ReflectiveOperationException failed) {
            throw new AssertionError(name, failed);
        }
    }

    private void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
