package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Requires a real Android on-device language pair; never installs a model or uses cloud translation. */
@TargetApi(31)
public final class BrowserOfflineTranslationAcceptanceProbe extends Instrumentation {
    private static final String TARGET = "com.callcraftstudio.anything.translationqa.fresh";
    private static final String PAGE = "https://translation-fixture.example.org/offline";
    private static final String ORIGINAL = "The apple is red.";
    private static final String TITLE = "Offline translation fixture";
    private boolean authorized;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        authorized = args != null && "offline-page-translation-acceptance".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        BrowserActivity browser = null;
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            check(authorized && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 31
                    && TARGET.equals(app.getPackageName()) && (TARGET + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "exact fresh offline QA target");
            BrowserPageTranslation.Pair pair = eligiblePair(BrowserPageTranslation.installed(app));
            if (pair == null) throw new MissingPair();
            browser = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            BrowserActivity screen = browser;
            runOnMainSync(() -> {
                WebView view = web(screen);
                view.getSettings().setBlockNetworkLoads(true);
                view.loadDataWithBaseURL(PAGE, "<!doctype html><title>" + TITLE + "</title><p>"
                        + ORIGINAL + "</p>", "text/html", "UTF-8", PAGE);
            });
            await(() -> TITLE.equals(web(screen).getTitle()) && PAGE.equals(web(screen).getUrl())
                    && web(screen).getProgress() == 100 && web(screen).getSettings().getBlockNetworkLoads()
                    && URI.create(PAGE).equals(field(field(screen, "active"), "site")),
                    5_000, "fixed synthetic page loaded offline");
            openTranslation(screen);
            AtomicReference<String> translated = new AtomicReference<>();
            AtomicReference<Spinner> selector = new AtomicReference<>();
            await(() -> {
                Spinner found = first(root(screen), Spinner.class);
                selector.set(found);
                return found != null && found.getCount() > 1;
            }, 5_000, "actual available-language selector appeared");
            runOnMainSync(() -> {
                Locale locale = screen.getResources().getConfiguration().getLocales().get(0);
                String pairLabel = screen.getString(R.string.browser_page_translate_pair,
                        pair.from.getDisplayName(locale), pair.to.getDisplayName(locale));
                Spinner available = selector.get();
                for (int item = 1; item < available.getCount(); item++) {
                    if (pairLabel.equals(String.valueOf(available.getItemAtPosition(item)))) {
                        available.setSelection(item);
                        return;
                    }
                }
                throw new AssertionError("confirmed installed pair was not offered by the UI");
            });
            // Programmatic click of the retained production Button; the dropdown UI is not mocked.
            press(screen, R.string.browser_page_translate_start, "selected pair enables actual Translate");
            await(() -> {
                View root = root(screen);
                TextView body = body(root);
                Button original = button(root, screen.getString(R.string.browser_page_translate_original));
                if (body == null || original == null || !original.isShown()) return false;
                String value = body.getText().toString();
                if (!expectedTranslation(value, pair.to.getLanguage()))
                    throw new AssertionError("provider result does not contain the expected translated phrase");
                translated.set(value);
                return true;
            }, 32_000, "system provider returned a visible translation in the expected language");
            press(screen, R.string.browser_page_translate_original, "Show original tapped");
            await(() -> body(root(screen)) != null && ORIGINAL.equals(body(root(screen)).getText().toString().trim()),
                    2_000, "Show original restores the exact text");
            press(screen, R.string.browser_page_translate_result, "Show translation tapped");
            await(() -> body(root(screen)) != null
                    && translated.get().contentEquals(body(root(screen)).getText()), 2_000, "same result restored");
            press(screen, R.string.browser_workspace_done, "close translated preview");
            await(() -> root(screen) == null && PAGE.equals(web(screen).getUrl()),
                    2_000, "returns to the same page");
            AtomicReference<String> dom = new AtomicReference<>();
            runOnMainSync(() -> web(screen).evaluateJavascript("document.body.innerText.trim()", dom::set));
            await(() -> ("\"" + ORIGINAL + "\"").equals(dom.get()), 2_000, "page DOM is unchanged");
            result.putString("stream", "PASS " + checks + " Android on-device page translation checks ("
                    + pair.from.toLanguageTag() + " -> " + pair.to.toLanguageTag() + "; no cloud fallback)");
            code = Activity.RESULT_OK;
        } catch (MissingPair blocked) {
            result.putString("blocked", "missing_on_device_language_pair");
            result.putString("stream", "BLOCKED: Android advertises no installed English to Spanish/French/German text pair");
        } catch (Exception | AssertionError unexpected) {
            result.putString("stream", "FAIL offline translation after " + checks + " checks: " + unexpected);
        } finally {
            if (browser != null) {
                BrowserActivity screen = browser;
                runOnMainSync(screen::finish);
            }
        }
        finish(code, result);
    }

    private static BrowserPageTranslation.Pair eligiblePair(List<BrowserPageTranslation.Pair> pairs) {
        for (String target : new String[]{"es", "fr", "de"})
            for (BrowserPageTranslation.Pair pair : pairs)
                if ("en".equals(pair.from.getLanguage()) && target.equals(pair.to.getLanguage())) return pair;
        return null;
    }

    private static boolean expectedTranslation(String text, String language) {
        String lower = text.toLowerCase(Locale.ROOT);
        if ("es".equals(language)) return lower.contains("manzana") && lower.contains("roj");
        if ("fr".equals(language)) return lower.contains("pomme") && lower.contains("rouge");
        return "de".equals(language) && lower.contains("apfel") && lower.contains("rot");
    }

    private void openTranslation(BrowserActivity screen) {
        click(screen.getString(R.string.browser_workspace_page_actions));
        click(screen.getString(R.string.browser_workspace_page_tools));
        click(screen.getString(R.string.browser_page_translate));
    }

    private void click(String label) {
        long deadline = SystemClock.elapsedRealtime() + 4_000;
        do {
            AccessibilityNodeInfo node = getUiAutomation().getRootInActiveWindow();
            try {
                if (click(node, label)) { check(true, "clicked " + label); return; }
            } finally { recycle(node); }
            SystemClock.sleep(30);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("missing exact QA control: " + label);
    }

    private boolean click(AccessibilityNodeInfo node, String label) {
        if (node == null || !TARGET.contentEquals(String.valueOf(node.getPackageName()))) return false;
        if (node.isClickable() && node.isVisibleToUser()
                && (label.contentEquals(String.valueOf(node.getText()))
                || label.contentEquals(String.valueOf(node.getContentDescription()))))
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            try { if (click(child, label)) return true; }
            finally { recycle(child); }
        }
        return false;
    }

    @SuppressWarnings("deprecation")
    private static void recycle(AccessibilityNodeInfo node) { if (node != null) node.recycle(); }

    private void press(BrowserActivity screen, int label, String detail) {
        AtomicReference<Button> action = new AtomicReference<>();
        await(() -> {
            Button hit = button(root(screen), screen.getString(label));
            action.set(hit);
            return hit != null && hit.isShown() && hit.isEnabled();
        }, 3_000, detail);
        runOnMainSync(() -> {
            if (!action.get().performClick()) throw new AssertionError(detail);
        });
    }

    private void await(BooleanSupplier query, long duration, String detail) {
        long deadline = SystemClock.elapsedRealtime() + duration;
        do {
            boolean[] hit = new boolean[1];
            runOnMainSync(() -> hit[0] = query.getAsBoolean());
            if (hit[0]) { check(true, detail); return; }
            SystemClock.sleep(35);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError(detail);
    }

    private static <T extends View> T first(View view, Class<T> cls) {
        if (view == null) return null;
        if (cls.isInstance(view)) return cls.cast(view);
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup)view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                T found = first(parent.getChildAt(i), cls);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static TextView body(View view) {
        if (view instanceof TextView && ((TextView)view).isTextSelectable()) return (TextView)view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup)view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                TextView found = body(parent.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Button button(View view, String text) {
        if (view instanceof Button && text.contentEquals(((Button)view).getText())) return (Button)view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup)view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                Button found = button(parent.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View root(BrowserActivity activity) {
        AppSheet sheet = (AppSheet) field(activity, "pageTranslationSheet");
        return sheet == null || !sheet.isShowing() ? null : sheet.getWindow().getDecorView();
    }

    private static WebView web(BrowserActivity activity) { return (WebView) field(activity, "web"); }
    private static Object field(Object owner, String key) {
        if (owner == null) return null;
        try {
            Field declared = owner.getClass().getDeclaredField(key);
            declared.setAccessible(true);
            return declared.get(owner);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private void check(boolean pass, String detail) {
        if (!pass) throw new AssertionError(detail);
        checks++;
    }

    private static final class MissingPair extends Exception {}
}