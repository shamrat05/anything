package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.inputmethod.EditorInfo;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** A worker-generated playlist with no independently observed network request. */
public final class BrowserServiceWorkerProbe extends Instrumentation {
    private static final String PACKAGE = "com.callcraftstudio.anything.browserchecklist.fresh";
    private static final String ORIGIN = "https://example.org/anything-media-worker/";
    private static final String PAGE = ORIGIN + "page";
    private static final String SCRIPT = ORIGIN + "worker.js";
    private static final String PLAYLIST = ORIGIN + "worker-playlist";
    private static final String HLS = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nsegment.ts\n#EXT-X-ENDLIST\n";
    private boolean allowed;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        allowed = args != null && "owned-sw-webview".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        AtomicReference<BrowserActivity> browser = new AtomicReference<>();
        AtomicReference<Boolean> oldBlock = new AtomicReference<>();
        int code = Activity.RESULT_CANCELED;
        try {
            require(allowed && BuildConfig.DEBUG && PACKAGE.equals(app.getPackageName())
                    && (PACKAGE + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated browser test package");
            runOnMainSync(() -> {
                ServiceWorkerController controller = ServiceWorkerController.getInstance();
                oldBlock.set(controller.getServiceWorkerWebSettings().getBlockNetworkLoads());
                controller.getServiceWorkerWebSettings().setBlockNetworkLoads(false);
                controller.setServiceWorkerClient(new ServiceWorkerClient() {
                    @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                        return fixture(request.getUrl().toString());
                    }
                });
            });
            BrowserActivity activity = (BrowserActivity) startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            browser.set(activity);
            openFixture(activity);
            waitForWorkerResponse(activity);
            AtomicReference<Boolean> scoped = new AtomicReference<>();
            runOnMainSync(() -> {
                Object tab = value(activity, "active");
                BrowserMediaEvidence evidence = (BrowserMediaEvidence) value(tab, "mediaEvidence");
                long generation = (long) value(tab, "mediaGeneration");
                List<URI> requests = evidence.observedResources(generation);
                List<BrowserMediaEvidence.Row> rows = evidence.reviewRows(generation);
                scoped.set(!requests.contains(URI.create(PLAYLIST))
                        && rows.stream().noneMatch(row -> PLAYLIST.equals(row.address.toASCIIString())));
            });
            require(Boolean.TRUE.equals(scoped.get()), "the worker response cannot become a replayable download without a browser-observed GET");
            result.putString("stream", "PASS worker-generated HLS reached the page and stayed out of the download picker\n");
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("stream", "FAIL service-worker fixture\n" + trace);
        } finally {
            runOnMainSync(() -> {
                if (browser.get() != null) browser.get().finish();
                if (oldBlock.get() != null) {
                    ServiceWorkerController controller = ServiceWorkerController.getInstance();
                    controller.setServiceWorkerClient(null);
                    controller.getServiceWorkerWebSettings().setBlockNetworkLoads(oldBlock.get());
                }
            });
        }
        finish(code, result);
    }

    private void openFixture(BrowserActivity activity) {
        runOnMainSync(() -> {
            WebView web = (WebView) value(activity, "web");
            WebViewClient original = web.getWebViewClient();
            web.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView view, String url, Bitmap icon) {
                    original.onPageStarted(view, url, icon);
                }
                @Override public void onPageCommitVisible(WebView view, String url) {
                    original.onPageCommitVisible(view, url);
                }
                @Override public void onPageFinished(WebView view, String url) {
                    original.onPageFinished(view, url);
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                    WebResourceResponse blocked = original.shouldInterceptRequest(view, request);
                    return blocked != null ? blocked : fixture(request.getUrl().toString());
                }
            });
            EditText address = (EditText) value(activity, "address");
            address.setText(PAGE);
            address.onEditorAction(EditorInfo.IME_ACTION_GO);
        });
    }

    private void waitForWorkerResponse(BrowserActivity activity) {
        AtomicReference<String> pageResult = new AtomicReference<>();
        long end = SystemClock.uptimeMillis() + 15_000;
        while (SystemClock.uptimeMillis() < end) {
            if ("\"yes:HLS\"".equals(pageResult.get())) return;
            runOnMainSync(() -> {
                WebView view = (WebView) value(activity, "web");
                if (PAGE.equals(view.getUrl())) view.evaluateJavascript("window.fixtureWorkerResult", pageResult::set);
            });
            SystemClock.sleep(100);
        }
        throw new AssertionError("the controlled page did not retrieve the worker response: " + pageResult.get());
    }

    private static WebResourceResponse fixture(String url) {
        if (PAGE.equals(url)) {
            String html = "<!doctype html><title>Owned worker fixture</title><script>"
                    + "window.fixtureWorkerResult='registering';"
                    + "async function ownedTest(){try {const answer=await fetch('" + PLAYLIST + "');"
                    + "const text=await answer.text();window.fixtureWorkerResult=answer.headers.get('X-Anything-Worker')"
                    + "+':'+(text.startsWith('#EXTM3U')?'HLS':'invalid');}catch(e){window.fixtureWorkerResult=String(e);}}"
                    + "navigator.serviceWorker.addEventListener('controllerchange',ownedTest,{once:true});"
                    + "navigator.serviceWorker.register('" + SCRIPT + "').then(()=>{"
                    + "if(navigator.serviceWorker.controller) ownedTest();}).catch(e=>window.fixtureWorkerResult=String(e));</script>";
            return reply("text/html", html);
        }
        if (SCRIPT.equals(url)) {
            String script = "self.addEventListener('install', e=>e.waitUntil(self.skipWaiting()));"
                    + "self.addEventListener('activate', e=>e.waitUntil(self.clients.claim()));"
                    + "self.addEventListener('fetch', e=>{if(e.request.url==='" + PLAYLIST + "')"
                    + "e.respondWith(new Response(" + JSONObject.quote(HLS) + ", {headers:{"
                    + "'Content-Type':'application/vnd.apple.mpegurl','X-Anything-Worker':'yes'}}));});";
            return reply("application/javascript", script);
        }
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Fixture only",
                Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse reply(String mime, String body) {
        return new WebResourceResponse(mime, "UTF-8", 200, "OK", Collections.emptyMap(),
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static Object value(Object target, String name) {
        try {
            Field field = target.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(target);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
