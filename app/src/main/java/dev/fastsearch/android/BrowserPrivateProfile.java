package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.webkit.WebStorage;
import android.webkit.WebView;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebStorageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.util.UUID;
import java.util.regex.Pattern;

/** Owns one named WebView profile per private window. All calls run on the main thread. */
@SuppressLint("RequiresFeature")
final class BrowserPrivateProfile {
    private static final String NAME_PREFIX = "AnythingPrivate-";
    private static final Pattern OWN_NAME = Pattern.compile(
            NAME_PREFIX + "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static boolean startupCleaned;
    private final String name = NAME_PREFIX + UUID.randomUUID();
    private WebStorage storage;
    private boolean ready;

    private BrowserPrivateProfile() {
    }

    static boolean cleanOrphans() {
        if (startupCleaned) return true;
        try {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return false;
            ProfileStore store = ProfileStore.getInstance();
            for (String existing : store.getAllProfileNames()) {
                if (OWN_NAME.matcher(existing).matches()) store.deleteProfile(existing);
            }
            startupCleaned = true;
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static BrowserPrivateProfile open() {
        return available() ? new BrowserPrivateProfile() : null;
    }

    static boolean available() {
        try {
            return cleanOrphans() && WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    void prepare(Runnable onReady, Runnable onFailure) {
        try {
            WebStorage unused = ProfileStore.getInstance().getOrCreateProfile(name).getWebStorage();
            storage = unused;
            // Clear a newly allocated profile before any page can use it, even if WebView
            // reassigned on-disk storage left by an interruption before its metadata was saved.
            WebStorageCompat.deleteBrowsingData(unused, () -> {
                if (storage != unused) return;
                ready = true;
                onReady.run();
            });
        } catch (RuntimeException unavailable) {
            storage = null;
            onFailure.run();
        }
    }

    boolean isReady() { return ready; }

    void attach(WebView view) {
        if (!ready) throw new IllegalStateException("Private WebView profile is not ready");
        WebViewCompat.setProfile(view, name);
        Profile profile = WebViewCompat.getProfile(view);
        if (!name.equals(profile.getName())) throw new IllegalStateException("Private WebView profile unavailable");
        profile.getCookieManager().setAcceptThirdPartyCookies(view, false);
    }

    void close() {
        WebStorage used = storage;
        storage = null;
        if (!ready || used == null) return;
        ready = false;
        try {
            // Destroy every attached WebView first to stop page activity during deletion.
            WebStorageCompat.deleteBrowsingData(used, () -> {});
        } catch (RuntimeException unavailable) {
            // Startup deletes orphan profiles before any private window may open again.
        }
    }
}
