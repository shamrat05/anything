package dev.fastsearch.android;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Exercises browser entry points on synthetic pages in a dedicated debug installation. */
public final class BrowserChecklistProbe extends Instrumentation {
    private static final String TEST_PACKAGE = "com.callcraftstudio.anything.browserchecklist.fresh";
    private static final String PRIVATE_TEST_PACKAGE = "com.callcraftstudio.anything.browserprivate.fresh";
    private static final String MEDIA_TEST_PACKAGE = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String FIRST = "https://example.com/checklist-alpha";
    private static final String SECOND = "https://example.org/checklist-beta";
    private static final String QR_TARGET = "https://example.net/checklist-qr";

    private boolean fixtureAllowed;
    private boolean mediaRepairFixture;
    private boolean multipleSiteFixture;
    private boolean clipboardAllowed;
    private String signInProvider;
    private Activity home;
    private Activity browser;
    private String targetPackage;
    private int checks;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        fixtureAllowed = options != null && "synthetic-browser-checklist".equals(options.getString("guard"));
        mediaRepairFixture = options != null && "synthetic-browser-media-and-file".equals(options.getString("guard"));
        multipleSiteFixture = options != null && "public-multiple-site-files".equals(options.getString("guard"));
        clipboardAllowed = options != null && "true".equals(options.getString("disposableClipboard"));
        signInProvider = options == null ? null : options.getString("signInProvider");
        start();
    }

    @Override public void onStart() {
        if(multipleSiteFixture){
            checkMultipleSites();
            return;
        }
        if (mediaRepairFixture) {
            checkMediaAndPageFiles();
            return;
        }
        Bundle result = new Bundle();
        Throwable failure = null;
        try {
            Context app = getTargetContext();
            targetPackage = app.getPackageName();
            require(fixtureAllowed && BuildConfig.DEBUG
                    && (TEST_PACKAGE.equals(targetPackage) || PRIVATE_TEST_PACKAGE.equals(targetPackage))
                    && (targetPackage + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated browser fixture");
            home = startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            browser = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));

            loadFixture(FIRST, "Checklist Alpha");
            AtomicReference<WebView> firstView = new AtomicReference<>();
            onUi(() -> {
                firstView.set(web());
                if (Build.VERSION.SDK_INT >= 29) observePageResource(FIRST + "/first-only.zip");
                click(tabs(1), "New tab");
            });
            loadFixture(SECOND, "Checklist Beta");
            checkHelpAndSharing();
            checkSuggestionsAndFind();
            checkAbout();
            checkPageTools();
            checkSavedLayout();
            if (Build.VERSION.SDK_INT >= 29) checkPageAppearance();
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                checkAdFiltering();
                checkImportedAdRules();
                checkUserscripts();
                result.putString("userscripts", "PASS Android userscript installation, origin scope, disable and removal");
            }
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.WEB_MESSAGE_LISTENER)
                    && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
                checkCapturedMediaTypes();
            }
            checkPullToRefresh();
            checkExternalAppLaunch();
            checkPopups();
            if (clipboardAllowed && "ranchu".equals(Build.HARDWARE)) checkClipboard();
            onUi(() -> {
                WebView secondView = web();
                click(browser.getWindow().getDecorView(), "Downloads");
                require(Boolean.TRUE.equals(field("showingQueue")), "browser toolbar opens Downloads");
                click(browser.getWindow().getDecorView(), "Back to browser");
                require(web() == secondView && SECOND.equals(web().getUrl()), "Downloads returns to its original tab");

                View tabList = tabs(2);
                EditText filter = (EditText) find(tabList, view -> view instanceof EditText
                        && "Search tabs".equals(String.valueOf(((EditText) view).getHint())));
                require(filter != null && labeled(tabList, "Checklist Alpha") != null
                        && labeled(tabList, "Checklist Beta") != null, "tab picker lists both pages");
                filter.setText("example.org");
                require(labeled(tabList, "Checklist Alpha") == null && labeled(tabList, "Checklist Beta") != null,
                        "tab search filters by domain");
                filter.setText("checklist alpha");
                require(labeled(tabList, "Checklist Beta") == null && labeled(tabList, "Checklist Alpha") != null,
                        "tab search filters by title");
                filter.setText("no-such-checklist-tab");
                require(labeled(tabList, "No matching tabs.") != null, "tab search shows an empty result");
                filter.setText("checklist alpha");
                click(tabList, "Checklist Alpha");
                require(web() == firstView.get() && FIRST.equals(web().getUrl()), "selecting a tab restores its page");

                click(browser.getWindow().getDecorView(), "Page actions");
                click(sheet("pagePicker"), "Bookmarks");
                click(sheet("bookmarkPicker"), "Bookmark all open pages");
                click(sheet("bookmarkPicker"), "Bookmark all open pages");
                String saved = browser.getSharedPreferences("browser-bookmarks", Context.MODE_PRIVATE)
                        .getString("pages", "");
                List<URI> pages = BrowserBookmarks.decode(saved);
                require(pages.size() == 2 && pages.contains(URI.create(FIRST)) && pages.contains(URI.create(SECOND)),
                        "bookmark all preserves both eligible pages without duplicates");
                click(sheet("bookmarkPicker"), "Done");

                click(tabs(2), "Close current");
                require(web() == secondView && firstView.get().getParent() == null && SECOND.equals(web().getUrl()),
                        "close current removes the selected tab and restores its neighbor");
            });
            checkWorkspaceBackup();
            checkQr();
            onUi(() -> {
                click(tabs(1), "New tab");
                web().getSettings().setBlockNetworkLoads(true);
                EditText address = (EditText) field("address");
                require(address.requestFocus(), "the address field accepts a search phrase");
                address.setText("Anything Browser Checklist");
                address.onEditorAction(EditorInfo.IME_ACTION_GO);
                require("https://www.google.com/search?q=Anything+Browser+Checklist".contentEquals(address.getText()),
                        "the WebView was given a Google search URL for the typed phrase");
                click(tabs(2), "Exit and keep tabs");
            });
            await(() -> browser.isDestroyed() && home.hasWindowFocus(), "browser exits to Anything home");
            browser = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            checkClearBrowsingData();
        } catch (Throwable error) {
            failure = error;
        } finally {
            if (browser != null || home != null) onUi(() -> {
                if (browser != null && !browser.isFinishing()) browser.finish();
                if (home != null && !home.isFinishing()) home.finish();
            });
        }

        if (failure == null) {
            result.putString("stream", "PASS " + checks + " browser checklist assertions.\n");
        } else {
            StringWriter trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            result.putString("stream", "FAIL after " + checks + " assertions.\n" + trace);
        }
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void checkMediaAndPageFiles() {
        Bundle result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        try {
            Context app = getTargetContext();
            targetPackage = app.getPackageName();
            require(BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                    && MEDIA_TEST_PACKAGE.equals(targetPackage)
                    && (MEDIA_TEST_PACKAGE + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated media fixture");
            browser = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            checkCapturedMediaTypes();
            result.putString("stream", "PASS " + checks + " browser media and page-generated file assertions.\n");
            status = Activity.RESULT_OK;
        } catch (Throwable error) {
            StringWriter trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            result.putString("stream", "FAIL after " + checks + " assertions.\n" + trace);
        } finally {
            if (browser != null) onUi(() -> browser.finish());
        }
        finish(status,result);
    }

    private void checkMultipleSites(){
        Bundle result=new Bundle();
        int status=Activity.RESULT_CANCELED;
        BrowserDownloadService.Job[] jobs=new BrowserDownloadService.Job[2];
        SharedPreferences limits=null;
        Map<String,?> previousLimits=null;
        try{
            Context app=getTargetContext();
            require(BuildConfig.DEBUG&&Build.VERSION.SDK_INT>=29&&MEDIA_TEST_PACKAGE.equals(app.getPackageName())
                    &&(MEDIA_TEST_PACKAGE+".test").equals(getContext().getPackageName())
                    &&android.os.Process.myUid()==app.getApplicationInfo().uid,"isolated public file fixture");
            browser=startActivitySync(new Intent(app,BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            limits=app.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
            previousLimits=limits.getAll();
            BrowserTransferRate.configure(app,1024,false);
            URI first=URI.create("https://samplelib.com/mp4/sample-15s.mp4");
            URI second=URI.create("https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4");
            String token=java.util.UUID.randomUUID().toString();
            onUi(()->{
                require(BrowserDownloadService.managedPreviewReady(app)&&BrowserDownloadService.managedLimit(app)>=2,
                        "managed queue is available for two simultaneous jobs");
                require(BrowserDownloadService.start(browser,new BrowserDirectDownload(app,first,"parallel-a-"+token+".mp4"),null,first),
                        "first website admitted");
                jobs[0]=BrowserDownloadService.current();
                require(BrowserDownloadService.start(browser,new BrowserDirectDownload(app,second,"parallel-b-"+token+".mp4"),null,second),
                        "second website admitted before the first finishes");
                jobs[1]=BrowserDownloadService.current();
                require(!jobs[0].id.equals(jobs[1].id)&&BrowserDownloadService.managedJobs().containsAll(Arrays.asList(jobs)),
                        "both sites have independent queue rows");
            });
            boolean overlap=false;
            long until=SystemClock.uptimeMillis()+90_000;
            while(SystemClock.uptimeMillis()<until&&!jobs[0].finished()&&!jobs[1].finished()){
                overlap|=BrowserManagedDownloadDispatch.isReserved(jobs[0].id)&&BrowserManagedDownloadDispatch.isReserved(jobs[1].id);
                if(overlap)break;
                SystemClock.sleep(30);
            }
            require(overlap,"both sites acquired worker slots at the same time");
            BrowserDownloadService.Job resumed=jobs[0];
            while(SystemClock.uptimeMillis()<until&&!resumed.finished()&&!resumed.paused()
                    &&(resumed.total()<=0||resumed.bytes()<resumed.total()/2)){
                SystemClock.sleep(25);
            }
            require(resumed.total()==11_916_526L&&resumed.bytes()>=resumed.total()/2&&resumed.pausable(),
                    "the first site reached halfway with an unfinished transfer");
            onUi(()->require(BrowserDownloadService.pause(browser,resumed),"pause after halfway requested"));
            while(SystemClock.uptimeMillis()<until&&!resumed.finished()&&!resumed.paused())SystemClock.sleep(25);
            long saved=resumed.bytes();
            require(resumed.paused()&&!resumed.needsLink()&&saved>=resumed.total()/2&&saved<resumed.total(),
                    "pause kept the existing bytes and the original source");
            onUi(()->require(BrowserDownloadService.resume(browser,resumed),"resume with the same job ID requested"));
            boolean retained=true;
            while(SystemClock.uptimeMillis()<until&&(!jobs[0].finished()||!jobs[1].finished())){
                retained&=resumed.bytes()>=saved;
                if(jobs[1].paused())break;
                SystemClock.sleep(25);
            }
            require(retained,"the first site's byte count never reset during resume");
            require(jobs[0].complete()&&jobs[1].complete(),"both HTTPS transfers published. "
                    +jobs[0].message()+" | "+jobs[1].message());
            require(jobs[0].completedFile().size==11_916_526L&&jobs[1].completedFile().size==1_128_375L,
                    "both published file sizes match their source");
            result.putString("stream","PASS "+checks+" two-site managed-download assertions.\n");
            status=Activity.RESULT_OK;
        }catch(Throwable error){
            StringWriter trace=new StringWriter();error.printStackTrace(new PrintWriter(trace));
            result.putString("stream","FAIL after "+checks+" assertions.\n"+trace);
        }finally{
            if(previousLimits!=null){
                SharedPreferences.Editor restore=limits.edit();
                if(previousLimits.get("speedLimitKiB") instanceof Integer)
                    restore.putInt("speedLimitKiB",(Integer)previousLimits.get("speedLimitKiB"));
                else restore.remove("speedLimitKiB");
                if(previousLimits.get("sharedSpeedLimit") instanceof Boolean)
                    restore.putBoolean("sharedSpeedLimit",(Boolean)previousLimits.get("sharedSpeedLimit"));
                else restore.remove("sharedSpeedLimit");
                restore.apply();
            }
            for(BrowserDownloadService.Job job:jobs)if(job!=null){
                if(!job.finished())onUi(()->BrowserDownloadService.cancel(browser,job));
                Uri saved=job.complete()?BrowserDownloadDestination.verifiedSavedUri(getTargetContext(),job.completedFile()):null;
                if(saved!=null){
                    getTargetContext().getContentResolver().delete(saved,null,null);
                    getTargetContext().getSharedPreferences("browser-download-sources",Context.MODE_PRIVATE).edit()
                            .remove(saved.toString()).apply();
                }
            }
            if(browser!=null)onUi(()->browser.finish());
        }
        finish(status,result);
    }

    private void loadFixture(String url, String title) {
        loadFixture(url, "<!doctype html><title>" + title + "</title>"
                + "<p>Fixture needle one</p><p>Fixture needle two</p>"
                + "<a href='https://example.com/anything-archive.zip'>Fixture archive</a>"
                + "<a href='https://example.org/anything-subtitle.vtt'>Fixture subtitle</a>"
                + "<a href='https://example.com/anything-archive.zip'>Repeated archive</a>", title);
    }

    private void loadFixture(String url, String html, String title) {
        URI site = URI.create(url);
        onUi(() -> {
            WebView view = web();
            view.getSettings().setBlockNetworkLoads(true);
            view.loadDataWithBaseURL(url, html, "text/html", "UTF-8", url);
        });
        await(() -> url.equals(web().getUrl()) && title.equals(web().getTitle()) && web().getProgress() == 100
                        && site.equals(field(field("active"), "site")),
                "synthetic page loaded: " + title);
    }

    private void checkSuggestionsAndFind() {
        onUi(() -> {
            pageAction("Pin this site");
            EditText address = (EditText) field("address");
            require(address.requestFocus(), "tap the address bar to see site suggestions");
            View suggestions = (View) field("addressSuggestions");
            require(labeled(suggestions, "example.org · Pinned") != null
                    && labeled(suggestions, "example.com/checklist-alpha · History") != null,
                    "address suggestions list both pins and recent visits");
            address.setText("checklist-alpha");
            require(labeled(suggestions, "example.org · Pinned") == null
                    && labeled(suggestions, "example.com/checklist-alpha · History") != null,
                    "address suggestions filter as the user types");
            pageAction("Pinned sites");
        });
        clickActive("Unpin example.org");
        waitForNode("Pin a site from Page actions to find it here.", false);
        clickActive("Done");

        onUi(() -> {
            pageAction("Page tools");
            click(sheet("pagePicker"), "Find in page");
            ((EditText) field("findText")).setText("fixture needle");
        });
        await(() -> "1/2".contentEquals(((TextView) field("matchStatus")).getText()), "find shows the first match");
        onUi(() -> click(browser.getWindow().getDecorView(), "Next match"));
        await(() -> "2/2".contentEquals(((TextView) field("matchStatus")).getText()), "find moves to the next match");
        onUi(() -> click(browser.getWindow().getDecorView(), "Previous match"));
        await(() -> "1/2".contentEquals(((TextView) field("matchStatus")).getText()), "find moves to the previous match");
        onUi(() -> click(browser.getWindow().getDecorView(), "Close find"));
    }

    private void checkAbout() {
        PackageInfo provider = WebView.getCurrentWebViewPackage();
        require(provider != null, "device has a WebView provider");
        String title = browser.getString(R.string.browser_workspace_about);
        String version = browser.getString(R.string.browser_workspace_about_app,
                BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE);
        String webView = browser.getString(R.string.browser_workspace_about_webview, provider.versionName);

        onUi(() -> pageAction("Browser settings"));
        openAbout(title, version, webView);

        onUi(() -> {
            click(browser.getWindow().getDecorView(), "Downloads");
            click(browser.getWindow().getDecorView(), "Download menu");
        });
        openAbout(title, version, webView);
        onUi(() -> click(browser.getWindow().getDecorView(), "Back to browser"));
    }

    private void checkHelpAndSharing() {
        String help = browser.getString(R.string.browser_workspace_help);
        String tips = browser.getString(R.string.browser_workspace_tips);
        String feedback = browser.getString(R.string.browser_workspace_feedback);
        String share = browser.getString(R.string.browser_workspace_share);
        String shareReport = browser.getString(R.string.browser_workspace_share_report);

        onUi(() -> pageAction(help));
        clickActive(tips);
        waitForNode(browser.getResources().getStringArray(R.array.browser_workspace_tips)[0], false);
        clickActive("Back to menu");
        waitForNode(feedback, true);
        clickActive("Back to menu");
        onUi(() -> click(sheet("pagePicker"), "Close"));

        onUi(() -> {
            click(browser.getWindow().getDecorView(), "Downloads");
            click(browser.getWindow().getDecorView(), "Download menu");
        });
        filterSettings(help);
        clickActive(help);
        waitForNode(feedback, true);
        assertShare(share, "https://github.com/shamrat05/anything/releases/latest");

        clickActive(feedback);
        String draft = "Synthetic report from Anything QA";
        setNodeText(browser.getString(R.string.browser_workspace_feedback_hint), draft);
        PackageInfo engine = WebView.getCurrentWebViewPackage();
        String versions = browser.getString(R.string.browser_workspace_diagnostics,
                BuildConfig.VERSION_NAME, android.os.Build.VERSION.RELEASE, engine.versionName);
        waitForNode(versions, false);
        assertShare(shareReport, draft + "\n\n" + versions);
        clickActive("Back to menu");
        waitForNode(feedback, true);
        clickActive("Back to menu");
        waitForNode("Download settings", false);
        clickActive("Done");
        onUi(() -> click(browser.getWindow().getDecorView(), "Back to browser"));

        onUi(() -> pageAction(help));
        clickActive(browser.getString(R.string.browser_workspace_community));
        await(() -> "https://github.com/shamrat05/anything".contentEquals(((EditText) field("address")).getText()),
                "the community action opens the official Anything repository");
        onUi(() -> click(tabs(3), "Close current"));
        await(() -> SECOND.equals(web().getUrl()), "closing the community tab restores the original page");
    }

    private void checkClearBrowsingData() {
        loadFixture(FIRST, "Checklist Alpha");
        CookieManager cookies = CookieManager.getInstance();
        AtomicBoolean stored = new AtomicBoolean();
        AtomicReference<String> storage = new AtomicReference<>();
        onUi(() -> {
            cookies.setCookie(FIRST, "anything_fixture=clear-data; Secure", stored::set);
            web().evaluateJavascript("localStorage.setItem('anything_fixture','clear-data');"
                    + "localStorage.getItem('anything_fixture')", storage::set);
        });
        await(() -> stored.get() && "\"clear-data\"".equals(storage.get()), "fixture has a cookie and site storage");
        onUi(() -> pageAction("Browser settings"));
        filterSettings("Clear browsing data");
        clickActive("Clear browsing data");
        waitForNode("Clear browsing data?", false);
        clickActive("Clear data");
        await(() -> web().getUrl() == null && labeled(browser.getWindow().getDecorView(), "Browser tabs, 1 open") != null,
                "clearing browsing data closes the open pages and leaves one blank tab");
        await(() -> cookies.getCookie(FIRST) == null, "the fixture cookie was removed");
        onUi(() -> pageAction("History"));
        waitForNode("No browsing history yet.", false);
        clickActive("Close");

        loadFixture(FIRST, "Checklist Alpha");
        storage.set(null);
        onUi(() -> web().evaluateJavascript("localStorage.getItem('anything_fixture')", storage::set));
        await(() -> "null".equals(storage.get()), "the fixture site storage was cleared");
    }

    private void checkPageTools() {
        if (Build.VERSION.SDK_INT >= 29) checkPageResources();
        onUi(() -> pageTool("Reader mode"));
        waitForNode("Reader mode", false);
        await(() -> find(sheet("approval"), view -> view instanceof TextView
                        && ((TextView) view).getText().toString().contains("Fixture needle one")
                        && ((TextView) view).getText().toString().contains("Fixture needle two")) != null,
                "the reader displays both passages from the selected page");
        clickActive("Done");
        await(() -> SECOND.equals(web().getUrl()) && web().isShown(), "reader closes to the same page");

        onUi(() -> pageTool("View page source"));
        waitForNode("Current page markup", false);
        AtomicReference<String> markup = new AtomicReference<>();
        onUi(() -> {
            TextView content = (TextView) find(sheet("approval"), view -> view instanceof TextView
                    && ((TextView) view).getText().toString().startsWith("<html"));
            require(content != null && content.getText().toString().contains("<p>Fixture needle one</p>"),
                    "source view shows the fixture DOM markup");
            markup.set(content.getText().toString());
        });
        assertShare("Share source", markup.get());

        onUi(() -> pageTool("Share link"));
        waitForNode("Share this link?", false);
        waitForNode(SECOND, false);
        assertShare("Choose app", SECOND);

        onUi(() -> pageTool("Share link"));
        waitForNode(SECOND, false);
        Intent browserLink = clickChooser(browser.getString(R.string.browser_share_open_in_browser));
        require(Intent.ACTION_VIEW.equals(browserLink.getAction()) && browserLink.hasCategory(Intent.CATEGORY_BROWSABLE)
                && SECOND.equals(browserLink.getDataString()) && browserLink.getExtras() == null
                && browserLink.getClipData() == null && browserLink.getFlags() == 0,
                "browser handoff contains only the reviewed HTTPS link");
        await(() -> SECOND.equals(web().getUrl()) && browser.hasWindowFocus(),
                "returning from browser handoff preserves the current tab");

        String openInApp = browser.getString(R.string.browser_open_site_app);
        onUi(() -> pageTool(openInApp));
        waitForNode(browser.getString(R.string.browser_open_site_app_review), false);
        waitForNode(SECOND, false);
        clickActive("Cancel");
        await(() -> SECOND.equals(web().getUrl()) && browser.hasWindowFocus(), "cancelling app handoff leaves the tab visible");
        onUi(() -> pageTool(openInApp));
        Intent siteLink = clickChooser(browser.getString(R.string.browser_open_site_app_choose));
        require(Intent.ACTION_VIEW.equals(siteLink.getAction()) && SECOND.equals(siteLink.getDataString())
                        && siteLink.hasCategory(Intent.CATEGORY_BROWSABLE) && siteLink.getPackage() == null && siteLink.getComponent() == null
                        && siteLink.getExtras() == null && siteLink.getClipData() == null && siteLink.getFlags() == 0,
                "Android can select an app for the exact reviewed address without attached data");

        String signIn = browser.getString(R.string.browser_sign_in_external);
        onUi(() -> pageTool(signIn));
        waitForNode(browser.getString(R.string.browser_sign_in_title), false);
        waitForNode(SECOND, false);
        if (signInProvider != null) {
            onUi(() -> require(BrowserExternalLink.signInBrowsers(browser, SECOND).stream()
                    .anyMatch(candidate -> signInProvider.equals(candidate.activityInfo.packageName)),
                    "the installed Custom Tabs provider is offered independently of the default browser"));
        }
        clickActive("Cancel");
        await(() -> SECOND.equals(web().getUrl()) && browser.hasWindowFocus(),
                "cancelling external sign-in keeps the original WebView tab");
        Intent signInTab = BrowserExternalLink.signInTab(
                "https://example.org/login%2Fstart?code=sensitive#access_token=sensitive", "browser.fixture");
        Bundle signInExtras = signInTab == null ? null : signInTab.getExtras();
        require(signInTab != null && Intent.ACTION_VIEW.equals(signInTab.getAction())
                        && signInTab.hasCategory(Intent.CATEGORY_BROWSABLE)
                        && "https://example.org/login%2Fstart".equals(signInTab.getDataString())
                        && "browser.fixture".equals(signInTab.getPackage()) && signInTab.getComponent() == null
                        && signInTab.getFlags() == 0 && signInTab.getClipData() == null
                        && signInExtras != null && signInExtras.size() == 1
                        && signInExtras.containsKey(BrowserExternalLink.CUSTOM_TAB_SESSION)
                        && signInExtras.getBinder(BrowserExternalLink.CUSTOM_TAB_SESSION) == null,
                "external sign-in uses an in-task Custom Tab without query, fragment, grants or credentials");
        require(BrowserExternalLink.signInTab("https://127.0.0.1/login", "browser.fixture") == null
                        && BrowserExternalLink.signInTab("https://user@example.org/login", "browser.fixture") == null
                        && BrowserExternalLink.signInTab("intent://example.org/login", "browser.fixture") == null,
                "unsafe or credential-bearing sign-in authorities are refused");

        onUi(() -> pageTool("Collect page links"));
        waitForNode("Review download links", false);
        waitForNode("example.com · /anything-archive.zip", false);
        waitForNode("example.org · /anything-subtitle.vtt", false);
        clickActive("Cancel");
        await(() -> SECOND.equals(web().getUrl()) && !Boolean.TRUE.equals(field("showingQueue")),
                "cancelling link review returns to the original page");

        String html = "<!doctype html><title>Fixture script off</title>"
                + "<script>document.title = 'Fixture script ran';</script><p>Fixture</p>";
        onUi(() -> pageAction("Browser settings"));
        filterSettings("Enable JavaScript");
        clickActive("Enable JavaScript");
        clickActive("Done");
        loadFixture(SECOND, html, "Fixture script off");
        onUi(() -> require(!Boolean.TRUE.equals(field("javaScriptEnabled")), "the browser reports JavaScript disabled"));
        onUi(() -> pageAction("Browser settings"));
        filterSettings("Enable JavaScript");
        clickActive("Enable JavaScript");
        clickActive("Done");
        loadFixture(SECOND, html, "Fixture script ran");
        loadFixture(SECOND, "Checklist Beta");
    }

    private void checkPageResources() {
        String first = "example.org/checklist-beta/first/video.ts";
        String second = "example.org/checklist-beta/second/video.ts";
        String signed = "example.org/checklist-beta/signed/video.ts";
        onUi(() -> {
            observePageResource("https://" + first);
            observePageResource("https://" + second);
            observePageResource("https://" + signed + "?session=fixture-one");
            observePageResource("https://" + signed + "?session=fixture-two");
            pageTool("Page resources");
        });
        AccessibilityNodeInfo signedRow = waitForNode(signed, false);
        require(!signedRow.isClickable(), "a signed resource is displayed without its query and cannot be replayed");
        require(findAccessibility(getUiAutomation().getRootInActiveWindow(),
                "example.com/checklist-alpha/first-only.zip", false) == null,
                "resources from the other tab are absent");
        waitForNode(first, true);
        clickActive(second);
        waitForNode("Link actions", false);
        waitForNode("https://" + second, false);
        require(getUiAutomation().performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK),
                "dismiss the resource link review");
        await(() -> field("linkPicker") == null && browser.hasWindowFocus(),
                "link review closes to the browser");
    }

    private void observePageResource(String url) {
        WebView view = web();
        view.getWebViewClient().shouldInterceptRequest(view, fixtureRequest(url));
    }

    private void checkSavedLayout() {
        int pictureColor = Color.rgb(9, 77, 226);
        int cssColor = Color.rgb(203, 92, 24);
        Bitmap original = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        original.eraseColor(pictureColor);
        require(original.compress(Bitmap.CompressFormat.PNG, 100, encoded), "created the fixture image");
        original.recycle();
        String image = android.util.Base64.encodeToString(encoded.toByteArray(), android.util.Base64.NO_WRAP);
        String title = "Saved layout fixture";
        String content = "<!doctype html><title>" + title + "</title>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<style>body{margin:0}.fixture{width:200px;height:100px;background:rgb(203,92,24)}</style>"
                + "<div class='fixture'><img src='data:image/png;base64," + image + "' width='64' height='64'></div>"
                + "<p>A saved layout keeps this text.</p>";
        loadFixture(SECOND, content, title);
        onUi(() -> pageTool(browser.getString(R.string.browser_save_page_archive)));
        BrowserSavedPages store = new BrowserSavedPages(getTargetContext());
        AtomicReference<BrowserSavedPages.Page> snapshot = new AtomicReference<>();
        await(() -> {
            snapshot.set(store.list().stream().filter(item -> title.equals(item.title) && item.archive != null)
                    .findFirst().orElse(null));
            return snapshot.get() != null;
        }, "saved page includes offline text and the captured layout");
        BrowserSavedPages.Page page = snapshot.get();
        require(page.text.contains("A saved layout keeps this text.") && store.archive(page.archive) != null,
                "the private store retained the text and archive");
        onUi(() -> pageAction("Saved pages"));
        String entry = title + "\nexample.org";
        await(() -> {
            AppSheet dialog = (AppSheet) field("approval");
            return dialog != null && labeled(dialog.content, entry) != null;
        }, "the saved page is listed");
        onUi(() -> click(sheet("approval"), entry));
        clickActive(browser.getString(R.string.browser_open_saved_layout));
        AtomicReference<WebView> preview = new AtomicReference<>();
        await(() -> {
            AppSheet dialog = (AppSheet) field("approval");
            if (dialog == null) return false;
            WebView view = (WebView) find(dialog.content, item -> item instanceof WebView);
            preview.set(view);
            return view != null && title.equals(view.getTitle()) && view.getProgress() == 100 && view.getWidth() > 0;
        }, "the saved page opens in its isolated WebView");
        int[] origin = new int[2];
        int[] width = new int[1];
        onUi(() -> {
            WebView view = preview.get();
            view.getLocationOnScreen(origin);
            width[0] = view.getWidth();
            require(!view.getSettings().getJavaScriptEnabled() && view.getSettings().getBlockNetworkLoads()
                    && !view.getSettings().getAllowFileAccess(), "the archived page cannot run scripts, open files or use the network");
        });
        require(archivedColors(origin, width[0], pictureColor, cssColor), "the offline layout renders its saved image and CSS");
        clickActive("Close");
        require(store.remove(page) && store.archive(page.archive) == null, "removing the snapshot also removes its archive");
        loadFixture(SECOND, "Checklist Beta");
    }

    private boolean archivedColors(int[] origin, int width, int pictureColor, int cssColor) {
        long until = SystemClock.uptimeMillis() + 5000;
        do {
            Bitmap screenshot = getUiAutomation().takeScreenshot();
            if (screenshot == null) continue;
            try {
                boolean picture = false, style = false;
                for (int y = origin[1] + 8; y < Math.min(origin[1] + 280, screenshot.getHeight()); y += 7) {
                    for (int x = origin[0] + 8; x < Math.min(origin[0] + width, screenshot.getWidth()); x += 7) {
                        int color = screenshot.getPixel(x, y);
                        picture |= color == pictureColor;
                        style |= color == cssColor;
                    }
                }
                if (picture && style) return true;
            } finally { screenshot.recycle(); }
            SystemClock.sleep(150);
        } while (SystemClock.uptimeMillis() < until);
        return false;
    }

    private void checkCapturedMediaTypes() {
        String page = SECOND + "/media-fixture";
        URI signed = URI.create(page + "/signed?sig=fixture%2Bvalue&v=4");
        URI playlist = URI.create(page + "/playlist");
        URI subtitles = URI.create(page + "/subtitles?sig=fixture-captions");
        String id = java.util.UUID.randomUUID().toString();
        String worker = SECOND + "/worker-" + id + ".js";
        String workerFile = "Anything-Worker-QA-" + id + ".txt";
        String workerUrl = SECOND + "/" + workerFile;
        String attachmentFile="Anything-Attachment-QA-"+id+".txt";
        String attachmentUrl=SECOND+"/"+attachmentFile;
        String attachmentBody="Anything attachment fixture";
        AtomicBoolean attachmentExpired=new AtomicBoolean();
        AtomicBoolean expiryObserved=new AtomicBoolean();
        String script = "self.addEventListener('install',()=>self.skipWaiting());"
                + "self.addEventListener('activate',e=>e.waitUntil(self.clients.claim()));"
                + "self.addEventListener('fetch',e=>{if(e.request.url==='"
                + workerUrl + "')e.respondWith(new Response('Anything worker fixture',{headers:{"
                + "'Content-Type':'text/plain','Content-Disposition':'attachment; filename=" + workerFile + "'}}));});";
        String manifest = "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nsegment.ts\n#EXT-X-ENDLIST\n";
        String html = "<!doctype html><title>Captured MIME fixture</title><p>Owned fixture</p>";
        java.util.Set<String> intercepted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        AtomicReference<WebViewClient> original = new AtomicReference<>();
        AtomicReference<String> browserResponse = new AtomicReference<>();
        AtomicReference<String> rowDiagnostics = new AtomicReference<>();
        androidx.webkit.ServiceWorkerControllerCompat serviceWorkers=mediaRepairFixture
                ?androidx.webkit.ServiceWorkerControllerCompat.getInstance():null;
        if(serviceWorkers!=null)serviceWorkers.setServiceWorkerClient(new androidx.webkit.ServiceWorkerClientCompat(){
            @Override public WebResourceResponse shouldInterceptRequest(WebResourceRequest request){
                return worker.equals(request.getUrl().toString())?mediaFixture("application/javascript",script):null;
            }
        });
        onUi(() -> {
            WebView view = web();
            original.set(view.getWebViewClient());
            view.setWebViewClient(new WebViewClient() {
                @Override public void onPageStarted(WebView source, String address, Bitmap icon) {
                    original.get().onPageStarted(source, address, icon);
                }
                @Override public void onPageCommitVisible(WebView source, String address) {
                    original.get().onPageCommitVisible(source, address);
                }
                @Override public void onPageFinished(WebView source, String address) {
                    original.get().onPageFinished(source, address);
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView source, WebResourceRequest request) {
                    WebResourceResponse rejected = original.get().shouldInterceptRequest(source, request);
                    if (rejected != null) return rejected;
                    String address = request.getUrl().toString();
                    intercepted.add(address);
                    if (page.equals(address)) return mediaFixture("text/html", html);
                    if(worker.equals(address))return mediaFixture("application/javascript",script);
                    if(attachmentUrl.equals(address)){
                        if(attachmentExpired.get()){
                            expiryObserved.set(true);
                            return new WebResourceResponse("text/html","UTF-8",403,"Forbidden",
                                    Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
                        }
                        byte[] bytes=attachmentBody.getBytes(StandardCharsets.UTF_8);
                        Map<String,String> headers=new java.util.HashMap<>();
                        headers.put("Content-Disposition","attachment; filename=\""+attachmentFile+"\"");
                        headers.put("Content-Length",Integer.toString(bytes.length));
                        return new WebResourceResponse("text/plain","UTF-8",200,"OK",
                                headers,new ByteArrayInputStream(bytes));
                    }
                    if (signed.toASCIIString().equals(address)) {
                        return mediaFixture("application/vnd.apple.mpegurl", manifest);
                    }
                    if (playlist.toASCIIString().equals(address)) return mediaFixture("image/jpeg",manifest);
                    if (subtitles.toASCIIString().equals(address)) return mediaFixture("text/vtt", "WEBVTT\n\n");
                    return new WebResourceResponse("text/plain", "UTF-8", 404, "Fixture only",
                            Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
                }
            });
            view.getSettings().setBlockNetworkLoads(false);
            EditText address = (EditText) field("address");
            address.setText(page);
            address.onEditorAction(EditorInfo.IME_ACTION_GO);
        });
        try {
            await(() -> page.equals(web().getUrl()) && "Captured MIME fixture".equals(web().getTitle())
                    && web().getProgress() == 100, "signed media fixture document commits");
            String requests = "window.fixtureMedia = [typeof window.AnythingMediaCapture, "
                    + "Boolean(window[Symbol.for('anything.media.capture.installed')])];"
                    + "fetch('" + signed + "').then(async r => {fixtureMedia.push([r.url,r.status,r.headers.get('Content-Type'),"
                    + "(await r.text()).length]);}).catch(e => fixtureMedia.push(e.message));"
                    + "const blobRequest=new XMLHttpRequest();blobRequest.open('GET','" + playlist + "');"
                    + "blobRequest.responseType='blob';blobRequest.send();"
                    + "const fixtureRequest = new XMLHttpRequest();"
                    + "fixtureRequest.addEventListener('loadend', () => fixtureMedia.push([fixtureRequest.responseURL,"
                    + "fixtureRequest.status,fixtureRequest.getResponseHeader('Content-Type')]));"
                    + "fixtureRequest.open('GET', '" + subtitles + "');fixtureRequest.send();";
            onUi(() -> web().evaluateJavascript(requests, null));
            await(() -> intercepted.contains(signed.toASCIIString()) && intercepted.contains(playlist.toASCIIString())
                    && intercepted.contains(subtitles.toASCIIString()), "WebView requested all fixture resources");
            try {
                await(() -> {
                    Object active = field("active");
                    BrowserMediaEvidence evidence = (BrowserMediaEvidence) field(active, "mediaEvidence");
                    long generation = (long) field(active, "mediaGeneration");
                    List<BrowserMediaEvidence.Row> rows = evidence.reviewRows(generation);
                    rowDiagnostics.set(rows.stream().map(row -> row.kind + " " + row.address)
                            .collect(java.util.stream.Collectors.joining(", ")));
                    web().evaluateJavascript("window.fixtureMedia", browserResponse::set);
                    return rows.size() == 3
                            && hasCaptured(rows, signed, BrowserMediaEvidence.Kind.HLS)
                            && hasCaptured(rows, playlist, BrowserMediaEvidence.Kind.HLS)
                            && hasCaptured(rows, subtitles, BrowserMediaEvidence.Kind.SUBTITLE);
                }, "WebView captures a JPEG-labelled HLS body and keeps the exact signed addresses");
            } catch (AssertionError error) {
                throw new AssertionError("Observed fixture responses " + browserResponse.get()
                        + " with capture rows [" + rowDiagnostics.get() + "]", error);
            }
            await(() -> labeled(browser.getWindow().getDecorView(), "3 captured media items") != null,
                    "the browser toolbar counts the media responses");
            if (mediaRepairFixture) {
                checkPageBlob();
                checkInlineDownload();
                String attachmentLabel="Download attachment fixture";
                appendFixtureDownload(attachmentLabel,attachmentFile,attachmentUrl);
                checkPageFileReview(attachmentLabel,attachmentFile,R.string.browser_page_save_worker,attachmentBody);
                tapPageLink(attachmentLabel);
                String saveFromPage=browser.getString(R.string.browser_page_save_worker);
                await(()->field("approval")!=null&&isVisibleLabel(sheet("approval"),saveFromPage),
                        "the attachment can be reviewed a second time");
                attachmentExpired.set(true);
                onUi(()->click(sheet("approval"),saveFromPage));
                await(()->expiryObserved.get()&&field("approval")==null&&field("workerFileReview")==null,
                        "an expired attachment response ends the page transfer");
                require(blobFixtureUri(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        attachmentFile)==null,"HTTP 403 publishes no file");
                checkWorkerDownload(worker,workerFile,workerUrl);
            }
        } finally {
            if(serviceWorkers!=null)serviceWorkers.setServiceWorkerClient(null);
            onUi(() -> {
                web().getSettings().setBlockNetworkLoads(true);
                web().setWebViewClient(original.get());
            });
        }
        loadFixture(SECOND, "Checklist Beta");
    }

    private void checkInlineDownload(){
        String name="Anything-Inline-QA-"+java.util.UUID.randomUUID()+".txt";
        appendFixtureDownload("Download inline fixture",name,"data:text/plain;base64,QStCJTI1");
        checkPageFileReview("Download inline fixture",name,R.string.browser_download_method_use_anything,"A+B%25");
    }

    private void checkWorkerDownload(String script,String name,String url){
        AtomicReference<String> state=new AtomicReference<>();
        onUi(()->web().evaluateJavascript("navigator.serviceWorker.register("+org.json.JSONObject.quote(script)
                +").catch(e=>window.workerFixtureError=String(e))",null));
        try{
            await(()->{
                web().evaluateJavascript("navigator.serviceWorker.controller?'ready':window.workerFixtureError",state::set);
                return "\"ready\"".equals(state.get());
            },"the synthetic worker controls the WebView document");
            appendFixtureDownload("Download worker fixture",name,url);
            checkPageFileReview("Download worker fixture",name,R.string.browser_page_save_worker,"Anything worker fixture");
        }catch(AssertionError error){throw new AssertionError("Worker initialization: "+state.get(),error);}
        finally{
            onUi(()->web().evaluateJavascript("navigator.serviceWorker.getRegistrations().then(list=>"
                    +"list.filter(r=>r.active?.scriptURL==="+org.json.JSONObject.quote(script)
                    +").forEach(r=>r.unregister()))",null));
        }
    }

    private void appendFixtureDownload(String label,String name,String address){
        onUi(()->web().evaluateJavascript("(()=>{const link=document.createElement('a');link.textContent="
                +org.json.JSONObject.quote(label)+";link.download="+org.json.JSONObject.quote(name)
                +";link.href="+org.json.JSONObject.quote(address)+";document.body.appendChild(document.createElement('p'))"
                +".appendChild(link);})()",null));
    }

    private void checkPageFileReview(String label,String name,int action,String expected){
        Uri collection=MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        try{
            tapPageLink(label);
            await(()->field("approval")!=null&&labeled(sheet("approval"),name)!=null
                    &&isVisibleLabel(sheet("approval"),browser.getString(action)),"explicit page-file review for "+label);
            onUi(()->click(sheet("approval"),browser.getString(action)));
            await(()->Boolean.TRUE.equals(field("showingQueue")),"page-file publication for "+label);
            Uri saved=blobFixtureUri(collection,name);
            require(saved!=null,"owned Downloads file for "+label);
            try(java.io.InputStream input=browser.getContentResolver().openInputStream(saved)){
                ByteArrayOutputStream read=new ByteArrayOutputStream();
                for(int value;(value=input.read())!=-1;){
                    if(read.size()>=128)throw new AssertionError("Unexpectedly large page-file fixture");
                    read.write(value);
                }
                require(expected.equals(new String(read.toByteArray(),StandardCharsets.UTF_8)),"exact page-file bytes for "+label);
            }catch(java.io.IOException failure){throw new AssertionError(failure);}
        }finally{
            Uri saved=blobFixtureUri(collection,name);
            if(saved!=null)browser.getContentResolver().delete(saved,null,null);
            onUi(()->{
                if(Boolean.TRUE.equals(field("showingQueue")))click(browser.getWindow().getDecorView(),
                        browser.getString(R.string.browser_workspace_back_to_browser));
            });
        }
    }

    private static boolean isVisibleLabel(View root,String label){
        View view=labeled(root,label);
        return view!=null&&view.isShown();
    }

    private void checkPageBlob() {
        String name = "Anything-Blob-QA-" + java.util.UUID.randomUUID() + ".txt";
        String label = "Download generated fixture";
        int size = 300_123;
        onUi(() -> web().evaluateJavascript("const fixtureLink=document.createElement('a');"
                + "fixtureLink.textContent='" + label + "';fixtureLink.download='" + name + "';"
                + "fixtureLink.href=URL.createObjectURL(new File(['A'.repeat(" + size + ")],'" + name
                + "',{type:'text/plain'}));document.body.append(fixtureLink);", null));
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        try {
            tapPageLink(label);
            await(() -> field("approval") != null && labeled(sheet("approval"), name) != null,
                    "a real WebView download tap opens the generated file review");
            onUi(() -> click(sheet("approval"), browser.getString(R.string.browser_workspace_cancel)));
            require(blobFixtureUri(collection,name)==null,"cancelling does not create a public file");
            tapPageLink(label);
            await(() -> field("approval") != null && labeled(sheet("approval"), name) != null,
                    "the generated link can be reviewed again");
            onUi(() -> click(sheet("approval"), browser.getString(R.string.browser_download_method_use_anything)));
            await(() -> Boolean.TRUE.equals(field("showingQueue")),"confirmed Blob completes through Anything Downloads");
            Uri saved=blobFixtureUri(collection,name);
            require(saved!=null,"published exactly the owned generated fixture");
            try(java.io.InputStream input=browser.getContentResolver().openInputStream(saved)){
                require(input!=null,"reopened the generated file");
                int count=0;
                for(int value;(value=input.read())!=-1;count++)if(value!='A')throw new AssertionError("Blob byte mismatch");
                require(count==size,"exact multichunk Blob bytes matched");
            }catch(java.io.IOException failure){throw new AssertionError(failure);}
        } finally {
            Uri saved=blobFixtureUri(collection,name);
            if(saved!=null)browser.getContentResolver().delete(saved,null,null);
            onUi(()->{
                if(Boolean.TRUE.equals(field("showingQueue")))
                    click(browser.getWindow().getDecorView(),browser.getString(R.string.browser_workspace_back_to_browser));
            });
        }
    }

    private Uri blobFixtureUri(Uri collection,String name){
        try(android.database.Cursor rows=browser.getContentResolver().query(collection,new String[]{"_id"},
                "owner_package_name=? AND _display_name=? AND is_pending=0",new String[]{MEDIA_TEST_PACKAGE,name},null)){
            return rows!=null&&rows.moveToFirst()?android.content.ContentUris.withAppendedId(collection,rows.getLong(0)):null;
        }
    }

    private static boolean hasCaptured(List<BrowserMediaEvidence.Row> rows, URI address, BrowserMediaEvidence.Kind kind) {
        return rows.stream().anyMatch(row -> row.kind == kind && address.equals(row.address));
    }

    private static WebResourceResponse mediaFixture(String mime, String text) {
        return new WebResourceResponse(mime, "UTF-8", 200, "OK", Collections.emptyMap(),
                new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }

    private WebResourceRequest fixtureRequest(String url) {
        return new WebResourceRequest() {
            @Override public Uri getUrl() { return Uri.parse(url); }
            @Override public boolean isForMainFrame() { return false; }
            @Override public boolean isRedirect() { return false; }
            @Override public boolean hasGesture() { return false; }
            @Override public String getMethod() { return "GET"; }
            @Override public Map<String, String> getRequestHeaders() { return Collections.emptyMap(); }
        };
    }

    private void checkAdFiltering() {
        String fixture = "<!doctype html><title>Ad filter fixture</title>"
                + "<main id='content'>Ordinary fixture content</main>"
                + "<div id='slot' data-ad-slot='fixture'>Advertisement fixture</div>";
        String siteSettings = browser.getString(R.string.browser_workspace_site_settings);
        String allow = browser.getString(R.string.browser_workspace_allow_ads, "example.org");
        String remove = browser.getString(R.string.browser_workspace_remove_ad_exception, "example.org");
        loadFixture(SECOND, fixture, "Ad filter fixture");
        assertAdFiltering(true);

        onUi(() -> pageAction("Browser settings"));
        filterSettings(siteSettings);
        clickActive(siteSettings);
        clickActive(allow);
        waitForNode(remove, true);
        clickActive("Done");
        loadFixture(SECOND, fixture, "Ad filter fixture");
        assertAdFiltering(false);

        onUi(() -> pageAction("Browser settings"));
        filterSettings(siteSettings);
        clickActive(siteSettings);
        clickActive(remove);
        waitForNode(allow, true);
        clickActive("Done");
        loadFixture(SECOND, fixture, "Ad filter fixture");
        assertAdFiltering(true);
        loadFixture(SECOND, "Checklist Beta");
    }

    private void checkUserscripts() {
        String name = "Fixture userscript";
        String origin = "https://example.org";
        String source = "document.addEventListener('DOMContentLoaded', () => "
                + "document.documentElement.setAttribute('data-fixture-userscript','ran'));";
        require(BrowserUserscripts.create(name, "https://*.example.org", source, true) == null
                && BrowserUserscripts.create(name, origin + "/a-page", source, true) == null
                && BrowserUserscripts.create(name, "http://example.org", source, true) == null,
                "script scope rejects wildcards, page paths, and HTTP");
        openUserscripts();
        clickActive(browser.getString(R.string.browser_userscripts_add));
        onUi(() -> {
            View root = sheet("approval");
            fillUserscriptField(root, R.string.browser_userscripts_name, name);
            fillUserscriptField(root, R.string.browser_userscripts_origin, "https://Example.org:443/");
            fillUserscriptField(root, R.string.browser_userscripts_source, source);
        });
        clickActive(browser.getString(R.string.browser_userscripts_install));
        String installed = browser.getString(R.string.browser_userscripts_list_entry, name,
                browser.getString(R.string.browser_userscripts_off), origin);
        String enabled = browser.getString(R.string.browser_userscripts_list_entry, name,
                browser.getString(R.string.browser_userscripts_on), origin);
        waitForNode(installed, true);
        assertPersistedUserscripts(origin, false);
        clickActive("Done");
        assertUserscriptRun(SECOND, "Before userscript review", false);

        openUserscripts();
        clickActive(installed);
        waitForNode(browser.getString(R.string.browser_userscripts_access, origin), false);
        clickActive(browser.getString(R.string.browser_userscripts_enable));
        assertPersistedUserscripts(origin, true);
        clickActive("Done");
        assertUserscriptRun(SECOND, "Enabled userscript", true);
        assertUserscriptRun(FIRST, "Different origin", false);
        assertUserscriptRun("https://example.org:8443/checklist-beta", "Different port", false);
        assertUserscriptRun(SECOND, "Back to the chosen origin", true);

        openUserscripts();
        clickActive(enabled);
        clickActive(browser.getString(R.string.browser_userscripts_disable));
        assertPersistedUserscripts(origin, false);
        clickActive("Done");
        assertUserscriptRun(SECOND, "Disabled again", false);
        openUserscripts();
        clickActive(installed);
        clickActive(browser.getString(R.string.browser_userscripts_remove));
        waitForNode(browser.getString(R.string.browser_userscripts_confirm_remove, name), false);
        clickActive(browser.getString(R.string.browser_userscripts_remove));
        waitForNode(browser.getString(R.string.browser_userscripts_empty), false);
        assertPersistedUserscripts(origin, null);
        clickActive("Done");
        assertUserscriptRun(SECOND, "Removed userscript", false);
        loadFixture(SECOND, "Checklist Beta");
    }

    private void checkImportedAdRules() throws Exception {
        String blocks = "https://metrics.example.net/ad/slot.js";
        String allowed = "https://metrics.example.net/ad/player.js";
        String rules = "[Adblock Plus 2.0]\n||metrics.example.net/ad/*$domain=example.org\n"
                + "@@||metrics.example.net/ad/player.js|$domain=example.org\nexample.org##.fixture-promoted\n";
        String title = "Imported ad filter fixture";
        String html = "<!doctype html><title>" + title + "</title>"
                + "<main id='content'>Fixture content</main><div class='fixture-promoted'>Fixture placement</div>";
        loadFixture(SECOND, html, title);
        Uri uri = ScanCaptureProvider.create(browser);
        File source = ScanCaptureProvider.slot(browser, uri);
        IntentFilter open = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
        open.addCategory(Intent.CATEGORY_OPENABLE);
        open.addDataType("text/plain");
        ActivityMonitor monitor = addMonitor(open, new ActivityResult(Activity.RESULT_OK, new Intent().setData(uri)), true);
        try {
            try (FileOutputStream output = new FileOutputStream(source)) {
                output.write(rules.getBytes(StandardCharsets.UTF_8));
            }
            openAdRules();
            clickActive(browser.getString(R.string.browser_workspace_import_ad_rules));
            await(() -> monitor.getHits() == 1, "read the selected rule file once");
            waitForNode(rules, false);
            onUi(() -> require(web().getWebViewClient().shouldInterceptRequest(web(), fixtureRequest(blocks)) == null,
                    "showing imported rules does not activate them"));
            clickActive(browser.getString(R.string.browser_workspace_save_ad_rules));
            clickActive("Done");
            loadFixture(SECOND, html, title);
            assertImportedAdRules(blocks, allowed, true);
            loadFixture(FIRST, html, title);
            assertImportedAdRules(blocks, allowed, false);
        } finally {
            removeMonitor(monitor);
            require(source.delete(), "remove the synthetic ad filter file");
        }
        loadFixture(SECOND, "Checklist Beta");
    }

    private void openAdRules() {
        onUi(() -> pageAction("Browser settings"));
        String label = browser.getString(R.string.browser_workspace_ad_rules);
        filterSettings(label);
        clickActive(label);
    }

    private void assertImportedAdRules(String blocked, String exception, boolean applies) {
        onUi(() -> {
            WebView view = web();
            WebViewClient client = view.getWebViewClient();
            require((client.shouldInterceptRequest(view, fixtureRequest(blocked)) != null) == applies,
                    "the imported URL rule is confined to the selected site");
            require(client.shouldInterceptRequest(view, fixtureRequest(exception)) == null,
                    "the imported path exception preserves the player request");
        });
        AtomicReference<String> actual = new AtomicReference<>();
        String expected = applies ? "\"none:block\"" : "\"block:block\"";
        await(() -> {
            if (expected.equals(actual.get())) return true;
            web().evaluateJavascript("getComputedStyle(document.querySelector('.fixture-promoted')).display + ':' + "
                    + "getComputedStyle(document.querySelector('#content')).display", actual::set);
            return false;
        }, "the imported CSS rule hides only the scoped placement");
    }

    private void openUserscripts() {
        onUi(() -> pageAction("Browser settings"));
        String label = browser.getString(R.string.browser_userscripts_title);
        filterSettings(label);
        clickActive(label);
    }

    private void fillUserscriptField(View root, int hint, String value) {
        String label = browser.getString(hint);
        EditText field = (EditText) find(root, view -> view instanceof EditText
                && label.contentEquals(((EditText) view).getHint()));
        require(field != null, "editable userscript field: " + label);
        field.setText(value);
    }

    private void assertPersistedUserscripts(String origin, Boolean enabled) {
        List<BrowserUserscripts.Entry> entries = BrowserUserscripts.decode(browser.getPreferences(Context.MODE_PRIVATE)
                .getString(BrowserUserscripts.KEY, "[]"));
        require(enabled == null ? entries.isEmpty()
                : entries.size() == 1 && origin.equals(entries.get(0).origin) && enabled == entries.get(0).enabled,
                "userscript origin and enabled state survive preference serialization");
    }

    private void assertUserscriptRun(String address, String title, boolean expected) {
        loadFixture(address, title);
        AtomicReference<String> flag = new AtomicReference<>();
        String wanted = expected ? "\"ran\"" : "null";
        await(() -> {
            if (wanted.equals(flag.get())) return true;
            web().evaluateJavascript("document.documentElement.getAttribute('data-fixture-userscript')", flag::set);
            return false;
        }, "expected userscript execution for " + title);
    }

    private void assertAdFiltering(boolean enabled) {
        AtomicReference<String> display = new AtomicReference<>();
        String expected = enabled ? "\"none:block\"" : "\"block:block\"";
        await(() -> {
            if (expected.equals(display.get())) return true;
            web().evaluateJavascript("getComputedStyle(document.querySelector('#slot')).display + ':' + "
                    + "getComputedStyle(document.querySelector('#content')).display", display::set);
            return false;
        }, enabled ? "ad slot is hidden while ordinary content stays visible"
                : "the page exception keeps both the ad slot and ordinary content visible");
        onUi(() -> {
            WebView view = web();
            android.webkit.WebViewClient client = view.getWebViewClient();
            require((client.shouldInterceptRequest(view, fixtureRequest("https://ads.example.net/banner.js")) != null) == enabled,
                    "the page rule controls a third-party advertising host");
            require(client.shouldInterceptRequest(view, fixtureRequest("https://example.net/ordinary.css")) == null,
                    "an unrelated ordinary resource still follows the web request path");
        });
    }

    private void checkPageAppearance() {
        loadFixture(SECOND, "<!doctype html><title>Page appearance fixture</title>"
                + "<meta name='color-scheme' content='light dark'>"
                + "<style>body{color:rgb(15,16,17)}"
                + "@media(prefers-color-scheme:dark){body{color:rgb(218,219,220)}}</style>"
                + "<body>Fixture appearance</body>", "Page appearance fixture");
        AtomicReference<WebView> originalView = new AtomicReference<>();
        AtomicReference<Boolean> originalChrome = new AtomicReference<>();
        onUi(() -> {
            originalView.set(web());
            originalChrome.set(((UiTheme) field("theme")).dark);
            web().evaluateJavascript("window.anythingAppearanceFixture = true", null);
        });
        assertPageAppearance(originalChrome.get());
        setPageAppearance(BrowserPageAppearance.LIGHT);
        assertPageAppearance(false);
        setPageAppearance(BrowserPageAppearance.DARK);
        assertPageAppearance(true);
        onUi(() -> require(web() == originalView.get() && originalChrome.get() == ((UiTheme) field("theme")).dark
                && SECOND.equals(web().getUrl()), "changing page appearance preserves native chrome and the web tab"));
        setPageAppearance(BrowserPageAppearance.FOLLOW_APP);
        assertPageAppearance(originalChrome.get());
        loadFixture(SECOND, "Checklist Beta");
    }

    private void setPageAppearance(BrowserPageAppearance appearance) {
        String label = browser.getString(R.string.browser_page_theme);
        onUi(() -> pageAction("Browser settings"));
        filterSettings(label);
        clickActive(label);
        clickActive(browser.getString(appearance.label));
        clickActive(browser.getString(R.string.browser_page_theme_apply));
        await(() -> appearance.name().equals(browser.getPreferences(Context.MODE_PRIVATE)
                .getString(BrowserPageAppearance.PREFERENCE, null)), "page appearance choice is saved");
    }

    private void assertPageAppearance(boolean dark) {
        AtomicReference<String> actual = new AtomicReference<>();
        String expected = dark ? "\"true:rgb(218, 219, 220):true\"" : "\"false:rgb(15, 16, 17):true\"";
        await(() -> {
            if (expected.equals(actual.get())) return true;
            web().evaluateJavascript("matchMedia('(prefers-color-scheme: dark)').matches + ':' + "
                    + "getComputedStyle(document.body).color + ':' + window.anythingAppearanceFixture", actual::set);
            return false;
        }, "the loaded page uses the selected color scheme and retains its live DOM");
    }

    private void checkPullToRefresh() {
        loadFixture(SECOND, "<!doctype html><title>Scrollable fixture</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<main style='min-height:400vh'>Scroll fixture</main>", "Scrollable fixture");
        AtomicReference<Long> initial = new AtomicReference<>();
        onUi(() -> {
            web().scrollTo(0, 0);
            initial.set((Long) field(field("active"), "navigationGeneration"));
        });

        swipePage(.25f, .35f, .8f, .35f);
        await(() -> web().getScrollY() == 0 && initial.get().equals(field(field("active"), "navigationGeneration")),
                "a horizontal gesture at the top leaves the current page in place");
        swipePage(.5f, .75f, .5f, .3f);
        await(() -> web().getScrollY() > 0 && initial.get().equals(field(field("active"), "navigationGeneration")),
                "an upward scroll moves the page without reloading");
        onUi(() -> {
            web().flingScroll(0, 0);
            web().scrollTo(0, 0);
        });
        swipePage(.5f, .27f, .5f, .75f);
        await(() -> (Long) field(field("active"), "navigationGeneration") > initial.get()
                        && SECOND.equals(web().getUrl()) && web().getProgress() == 100,
                "pulling down from the top reloads the same URL");
        loadFixture(SECOND, "Checklist Beta");
    }

    private void swipePage(float fromX, float fromY, float toX, float toY) {
        int[] bounds = new int[4];
        onUi(() -> {
            web().getLocationOnScreen(bounds);
            bounds[2] = web().getWidth();
            bounds[3] = web().getHeight();
        });
        long start = SystemClock.uptimeMillis();
        for (int index = 0; index <= 12; index++) {
            int action = index == 0 ? MotionEvent.ACTION_DOWN : index == 12 ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
            float fraction = index / 12f;
            float x = bounds[0] + bounds[2] * (fromX + fraction * (toX - fromX));
            float y = bounds[1] + bounds[3] * (fromY + fraction * (toY - fromY));
            injectTouch(start, action, x, y);
            SystemClock.sleep(24);
        }
    }

    private void checkExternalAppLaunch() {
        String address = "mailto:browser-fixture@example.com";
        String label = "Open the mail fixture";
        loadFixture(SECOND, "<!doctype html><title>App link fixture</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<a href='" + address + "'>" + label + "</a>", "App link fixture");
        AtomicBoolean opened = new AtomicBoolean();
        ActivityMonitor guard = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                opened.set(true);
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        addMonitor(guard);
        try {
            tapPageLink(label);
            SystemClock.sleep(400);
            onUi(() -> require(!opened.get() && field("approval") == null && SECOND.equals(web().getUrl()),
                    "the default browser policy blocks opening an external app"));
        } finally {
            removeMonitor(guard);
        }

        onUi(() -> pageAction("Browser settings"));
        filterSettings("Block app launches");
        clickActive("Block app launches");
        clickActive("Done");
        tapPageLink(label);
        waitForNode("Open an external app?", false);
        Intent target = clickChooser("Choose app");
        require(Intent.ACTION_VIEW.equals(target.getAction()) && address.equals(target.getDataString()),
                "the confirmed link is delivered to the Android chooser");
        await(() -> SECOND.equals(web().getUrl()) && browser.hasWindowFocus(),
                "the external app chooser preserves the original tab");
        onUi(() -> pageAction("Browser settings"));
        filterSettings("Block app launches");
        clickActive("Block app launches");
        clickActive("Done");
        loadFixture(SECOND, "Checklist Beta");
    }

    private void checkPopups() {
        String label = "Open the intentional tab";
        String destination = "https://example.net/";
        loadFixture(SECOND, "<!doctype html><title>Popup fixture</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1'>"
                + "<a target='_blank' href='" + destination + "'>" + label + "</a>", "Popup fixture");
        onUi(() -> web().evaluateJavascript("setTimeout(() => { window.open('" + destination + "');"
                + "document.title = 'Popup attempted'; }, 0)", null));
        await(() -> "Popup attempted".equals(web().getTitle()) && SECOND.equals(web().getUrl())
                && labeled(browser.getWindow().getDecorView(), "Browser tabs, 2 open") != null,
                "the unsolicited popup leaves the current page and tab count unchanged");
        tapPageLink(label);
        await(() -> labeled(browser.getWindow().getDecorView(), "Browser tabs, 3 open") != null
                        && destination.contentEquals(((EditText) field("address")).getText()),
                "an intentional target-blank link opens its destination in a new Anything tab");
        onUi(() -> click(tabs(3), "Close current"));
        loadFixture(SECOND, "Checklist Beta");
    }

    private void tapPageLink(String label) {
        Rect bounds = new Rect();
        waitForNode(label, false).getBoundsInScreen(bounds);
        long start = SystemClock.uptimeMillis();
        injectTouch(start, MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY());
        SystemClock.sleep(35);
        injectTouch(start, MotionEvent.ACTION_UP, bounds.exactCenterX(), bounds.exactCenterY());
    }

    private void injectTouch(long start, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        boolean delivered = getUiAutomation().injectInputEvent(event, true);
        event.recycle();
        if (!delivered) throw new AssertionError("WebView gesture could not be delivered");
    }

    private void checkClipboard() {
        ClipboardManager clipboard = browser.getSystemService(ClipboardManager.class);
        require(clipboard != null, "disposable emulator's clipboard is available");
        try {
            onUi(() -> pageTool("Copy link"));
            waitForNode("Copy this link?", false);
            waitForNode(SECOND, false);
            clickActive("Copy link");
            await(() -> clipboardText(clipboard).equals(SECOND), "copied the exact selected tab address");

            onUi(() -> pageTool("Copy tab links"));
            await(() -> clipboardText(clipboard).equals(FIRST + "\n" + SECOND),
                    "copied open tab addresses once in tab order");

            String input = "https://example.net/fixture-one\nhttps://example.edu/fixture-two\n"
                    + "https://example.net/fixture-one\nftp://example.com/fixture-excluded";
            onUi(() -> {
                clipboard.setPrimaryClip(ClipData.newPlainText("Synthetic tab links", input));
                pageTool("Open clipboard links");
            });
            waitForNode("Open links in tabs", false);
            waitForNode("example.net · /fixture-one", false);
            waitForNode("example.edu · /fixture-two", false);
            clickActive("Cancel");
            await(() -> labeled(browser.getWindow().getDecorView(), "Browser tabs, 2 open") != null,
                    "cancelling review leaves the existing tabs alone");

            onUi(() -> pageTool("Open clipboard links"));
            clickActive("Open tabs");
            onUi(() -> {
                View picker = sheet("tabPicker");
                require(labeled(picker, "example.net") != null && labeled(picker, "example.edu") != null,
                        "both reviewed destinations are added");
                require(labeled(browser.getWindow().getDecorView(), "Browser tabs, 4 open") != null,
                        "duplicate and unsupported links did not add tabs");
                click(picker, "Close tab example.net");
                click(sheet("tabPicker"), "Close tab example.edu");
                click(sheet("tabPicker"), "Back to menu");
                click(sheet("pagePicker"), "Close");
            });
        } finally {
            onUi(clipboard::clearPrimaryClip);
        }
    }

    private String clipboardText(ClipboardManager clipboard) {
        ClipData data = clipboard.getPrimaryClip();
        return data == null ? "" : String.valueOf(data.getItemAt(0).getText());
    }

    private void assertShare(String action, String expected) {
        Intent payload = clickChooser(action);
        require(Intent.ACTION_SEND.equals(payload.getAction()) && "text/plain".equals(payload.getType())
                && expected.equals(payload.getStringExtra(Intent.EXTRA_TEXT)), "the chooser contains the exact expected text");
    }

    private Intent clickChooser(String action) {
        AtomicReference<Intent> chooser = new AtomicReference<>();
        ActivityMonitor monitor = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                if (!Intent.ACTION_CHOOSER.equals(intent.getAction())) return null;
                chooser.set(intent);
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        addMonitor(monitor);
        try {
            clickActive(action);
            await(() -> chooser.get() != null, "an Android chooser was requested");
            Intent payload = chooser.get().getParcelableExtra(Intent.EXTRA_INTENT);
            require(payload != null, "the chooser contains a target intent");
            return payload;
        } finally {
            removeMonitor(monitor);
        }
    }

    private void openAbout(String title, String version, String webView) {
        filterSettings(title);
        clickActive(title);
        waitForNode(version, false);
        waitForNode(webView, false);
        clickActive("Done");
    }

    private void filterSettings(String query) {
        setNodeText(browser.getString(R.string.browser_workspace_settings_search), query);
    }

    private void setNodeText(String hint, String value) {
        AccessibilityNodeInfo entry = waitForNode(hint, false);
        Bundle input = new Bundle();
        input.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        require(entry.isEditable() && entry.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input),
                "enter text in " + hint);
    }

    private void checkQr() throws Exception {
        int side = 360;
        BitMatrix qr = new QRCodeWriter().encode(QR_TARGET, BarcodeFormat.QR_CODE, side, side);
        int[] pixels = new int[side * side];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) pixels[y * side + x] = qr.get(x, y) ? Color.BLACK : Color.WHITE;
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888);
        Uri uri = ScanCaptureProvider.create(browser);
        File fixture = ScanCaptureProvider.slot(browser, uri);
        try {
            try (FileOutputStream file = new FileOutputStream(fixture)) {
                require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, file), "write the synthetic QR image");
            }
            IntentFilter picker = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
            picker.addDataType("image/*");
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            confirmQr(picker, new Intent().setData(uri), R.string.browser_qr_image, false);

            if (ScanDocuments.camera(browser) != null) {
                confirmQr(new IntentFilter(MediaStore.ACTION_IMAGE_CAPTURE),
                        new Intent().putExtra("data", bitmap), R.string.browser_qr_camera, true);
            } else {
                confirmQr(picker, new Intent().setData(uri), R.string.browser_qr_image, true);
            }
        } finally {
            bitmap.recycle();
            require(fixture.delete(), "remove the synthetic QR image");
        }
    }

    private void checkWorkspaceBackup() throws Exception {
        URI existingPin = URI.create("https://example.org/");
        URI addedBookmark = URI.create("https://example.net/checklist-restored");
        URI addedPin = URI.create("https://example.edu/");
        List<URI> originalBookmarks = Arrays.asList(URI.create(FIRST), URI.create(SECOND));
        onUi(() -> pageAction("Pin this site"));
        SharedPreferences destination = browser.getSharedPreferences("browser-download-options", Context.MODE_PRIVATE);
        SharedPreferences fixture = browser.getSharedPreferences("checklist-backup-fixture", Context.MODE_PRIVATE);
        String originalFolder = destination.getString("folder", "");
        fixture.edit().putString("folder", "Imported QA folder").commit();
        String document = BrowserWorkspaceBackup.export(Arrays.asList(URI.create(SECOND), addedBookmark),
                Arrays.asList(existingPin, addedPin), fixture);
        Uri uri = ScanCaptureProvider.create(browser);
        File file = ScanCaptureProvider.slot(browser, uri);
        try {
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(document.getBytes(StandardCharsets.UTF_8));
            }
            openWorkspaceRestore(uri);
            clickActive("Cancel");
            require(originalBookmarks.size() == savedBookmarks().size()
                    && savedBookmarks().containsAll(originalBookmarks) && savedPins().equals(Collections.singletonList(existingPin)),
                    "cancelling an import preserves the populated workspace");

            openWorkspaceRestore(uri);
            clickActive(browser.getString(R.string.browser_workspace_backup_downloads));
            clickActive("Restore");
            await(() -> savedBookmarks().size() == 3 && savedBookmarks().containsAll(originalBookmarks)
                        && savedBookmarks().contains(addedBookmark)
                        && savedPins().size() == 2 && savedPins().containsAll(Arrays.asList(existingPin, addedPin)),
                    "approved restore merges books and pins without duplicates");
            require(originalFolder.equals(destination.getString("folder", "")),
                    "unchecking download settings keeps the selected folder");
            onUi(() -> pageAction("Bookmarks"));
            waitForNode("example.net/checklist-restored", false);
            clickActive("Done");
            onUi(() -> pageAction("Pinned sites"));
            waitForNode("example.edu", false);
            clickActive("Done");
        } finally {
            require(file.delete(), "remove the synthetic workspace backup");
            fixture.edit().clear().apply();
        }
    }

    private void openWorkspaceRestore(Uri uri) throws Exception {
        IntentFilter filter = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT);
        filter.addCategory(Intent.CATEGORY_OPENABLE);
        filter.addDataType("application/json");
        ActivityMonitor monitor = addMonitor(filter, new ActivityResult(Activity.RESULT_OK, new Intent().setData(uri)), true);
        try {
            onUi(() -> pageAction("Browser settings"));
            String backup = browser.getString(R.string.browser_workspace_backup);
            filterSettings(backup);
            clickActive(backup);
            clickActive(browser.getString(R.string.browser_workspace_backup_restore));
            await(() -> monitor.getHits() == 1, "one document was selected for review");
            String pages = browser.getResources().getQuantityString(R.plurals.browser_workspace_backup_pages, 1, 1);
            String pins = browser.getResources().getQuantityString(R.plurals.browser_workspace_backup_pins, 1, 1);
            waitForNode(pages + "\n" + pins, false);
        } finally {
            removeMonitor(monitor);
        }
    }

    private List<URI> savedBookmarks() {
        return BrowserBookmarks.decode(browser.getSharedPreferences("browser-bookmarks", Context.MODE_PRIVATE)
                .getString("pages", ""));
    }

    private List<URI> savedPins() {
        return BrowserBookmarks.decode(browser.getPreferences(Context.MODE_PRIVATE).getString("pinnedPages", ""));
    }

    private void confirmQr(IntentFilter filter, Intent result, int choice, boolean open) {
        ActivityMonitor monitor = addMonitor(filter, new ActivityResult(Activity.RESULT_OK, result), true);
        try {
            onUi(() -> pageAction(browser.getString(R.string.browser_qr_scan)));
            clickActive(browser.getString(choice));
            waitForNode(browser.getString(R.string.browser_qr_review), false);
            waitForNode(QR_TARGET, false);
            require(monitor.getHits() == 1, "the selected QR source returned one result");
            onUi(() -> require(SECOND.equals(web().getUrl()), "decoding the QR image leaves the current page open"));
            clickActive(open ? browser.getString(R.string.browser_qr_open) : "Cancel");
            onUi(() -> {
                EditText address = (EditText) field("address");
                require(open ? QR_TARGET.contentEquals(address.getText()) : SECOND.equals(web().getUrl()),
                        open ? "opening the link submits the decoded address" : "cancel preserves the open page");
            });
        } finally {
            removeMonitor(monitor);
        }
    }

    private void pageAction(String label) {
        click(browser.getWindow().getDecorView(), "Page actions");
        click(sheet("pagePicker"), label);
    }

    private void pageTool(String label) {
        pageAction("Page tools");
        click(sheet("pagePicker"), label);
    }

    private void clickActive(String label) {
        AccessibilityNodeInfo entry = waitForNode(label, true);
        require(entry.performAction(AccessibilityNodeInfo.ACTION_CLICK), "click " + label);
    }

    private AccessibilityNodeInfo waitForNode(String label, boolean clickable) {
        long end = SystemClock.uptimeMillis() + 5000;
        do {
            AccessibilityNodeInfo root = getUiAutomation().getRootInActiveWindow();
            AccessibilityNodeInfo match = findAccessibility(root, label, clickable);
            if (match != null) {
                require(true, "visible " + label);
                return match;
            }
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < end);
        throw new AssertionError("Missing visible node: " + label);
    }

    private AccessibilityNodeInfo findAccessibility(AccessibilityNodeInfo node, String label, boolean clickable) {
        if (node == null || !targetPackage.equals(String.valueOf(node.getPackageName()))) return null;
        if (node.isVisibleToUser() && (!clickable || node.isClickable() && !node.isEditable())
                && (label.equals(String.valueOf(node.getText())) || label.equals(String.valueOf(node.getContentDescription()))
                || label.equals(String.valueOf(node.getHintText())))) return node;
        for (int index = 0; index < node.getChildCount(); index++) {
            AccessibilityNodeInfo child = findAccessibility(node.getChild(index), label, clickable);
            if (child != null) return child;
        }
        return null;
    }

    private View tabs(int count) {
        click(browser.getWindow().getDecorView(), "Browser tabs, " + count + " open");
        return sheet("tabPicker");
    }

    private WebView web() {
        return (WebView) field("web");
    }

    private View sheet(String name) {
        AppSheet sheet = (AppSheet) field(name);
        require(sheet != null && sheet.isShowing(), name + " opens");
        return sheet.getWindow().getDecorView();
    }

    private Object field(String name) {
        return field(browser, name);
    }

    private Object field(Object object, String name) {
        try {
            Field field = object.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(object);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private void await(BooleanSupplier condition, String label) {
        AtomicBoolean ready = new AtomicBoolean();
        long end = SystemClock.uptimeMillis() + 8000;
        do {
            onUi(() -> ready.set(condition.getAsBoolean()));
            if (ready.get()) {
                require(true, label);
                return;
            }
            SystemClock.sleep(100);
        } while (SystemClock.uptimeMillis() < end);
        require(false, label);
    }

    private void onUi(Runnable action) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try {
                action.run();
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private void click(View root, String label) {
        View match = find(root, view -> view.isClickable() && hasLabel(view, label));
        require(match != null && match.isEnabled() && match.performClick(), "click " + label);
    }

    private static View labeled(View root, String label) {
        return find(root, view -> hasLabel(view, label));
    }

    private static boolean hasLabel(View view, String label) {
        return label.equals(String.valueOf(view.getContentDescription()))
                || (view instanceof TextView && label.contentEquals(((TextView) view).getText()));
    }

    private static View find(View root, Predicate<View> match) {
        if (root.getVisibility() != View.VISIBLE) return null;
        if (match.test(root)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int index = 0; index < group.getChildCount(); index++) {
                View child = find(group.getChildAt(index), match);
                if (child != null) return child;
            }
        }
        return null;
    }

    private void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
