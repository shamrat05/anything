package dev.fastsearch.android;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.MotionEvent;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.window.OnBackInvokedCallback;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Isolated browser chrome probe: accepted submissions are attempted only with WebView networking blocked. */
public final class BrowserOfflineProbe extends Instrumentation {
    private static final String DEVICE="Android/sdk_phone64_x86_64/emu64x:15/AE3A.240806.019/12368160:userdebug/test-keys";
    private static final String PACKAGE="com.callcraftstudio.anything.browser.fresh";
    private boolean disposable, sealedPhysical;
    private int checks;
    private Activity browser;
    @Override public void onCreate(Bundle options){
        super.onCreate(options);
        disposable=options!=null&&"true".equals(options.getString("emulatorShared"));
        sealedPhysical=options!=null&&"synthetic-browser-offline".equals(options.getString("guard"));
        start();
    }
    @Override public void onStart(){
        Bundle report=new Bundle();
        try{
            Context app=getTargetContext();
            String appId=app.getPackageName();
            boolean emulator=disposable&&"ranchu".equals(Build.HARDWARE)
                    &&DEVICE.equals(Build.FINGERPRINT)&&PACKAGE.equals(appId);
            boolean testPhone=sealedPhysical&&!"ranchu".equals(Build.HARDWARE)
                    &&"com.callcraftstudio.anything.maphotfix.fresh".equals(appId);
            require((emulator||testPhone)&&BuildConfig.DEBUG&&Build.VERSION.SDK_INT==35
                    &&(appId+".test").equals(getContext().getPackageName())
                    &&android.os.Process.myUid()==app.getApplicationInfo().uid,
                    "pinned disposable fresh debug package");
            require(!android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(),"cleartext disabled by app policy");
            Set<Long> before=jobs(app);
            require(before.isEmpty(),"isolated app has no preexisting download jobs");
            browser=startActivitySync(new Intent(app,BrowserActivity.class)
                    .setData(android.net.Uri.parse("https://example.com/never-load"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            waitForIdleSync();
            runOnMainSync(()->{
                WebView web=(WebView)field("web");
                require(web!=null&&web.getUrl()==null,"no default homepage or intent URL loaded");
                WebSettings s=web.getSettings();
                require(!s.getAllowFileAccess()&&!s.getAllowContentAccess()
                        &&!s.getAllowFileAccessFromFileURLs()&&!s.getAllowUniversalAccessFromFileURLs(),
                        "WebView local file and content access disabled");
                require(!s.supportMultipleWindows()&&!s.getJavaScriptCanOpenWindowsAutomatically()
                        &&s.getMixedContentMode()==WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        &&s.getMediaPlaybackRequiresUserGesture()&&s.getSafeBrowsingEnabled(),
                        "restricted web settings active");
                require(!CookieManager.getInstance().acceptThirdPartyCookies(web),"third-party cookies disabled");
                EditText address=(EditText)field("address");
                require(button(browser.getWindow().getDecorView(),"Page actions")!=null,"browser toolbar present");
                for(String refused:Arrays.asList("file:///sdcard/test", "content://example.com/", "http://example.com/",
                        "intent://example.com/", "https://127.0.0.1/", "name@example.com", "example.com/secret file")){
                    address.setText(refused);address.onEditorAction(EditorInfo.IME_ACTION_GO);
                    require(web.getUrl()==null,"unsupported address rejected without navigation");
                }
                require(field("browserBack")==null,"empty browser leaves system Back unclaimed");
                openDownloads();
                require((boolean)field("showingQueue"),"Downloads is visible before Back");
                OnBackInvokedCallback back=(OnBackInvokedCallback)field("browserBack");
                require(back!=null,"Downloads installed native Back handling");
                if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.TIRAMISU)back.onBackInvoked();
                require(!(boolean)field("showingQueue")&&field("browserBack")==null&&!browser.isFinishing(),
                        "Downloads Back restores browser and releases native callback");
                openDownloads();
                require(menuAction("Back to browser")&&!(boolean)field("showingQueue")
                        && !browser.isFinishing(),"overflow action restores browser without leaving");

                require(button(browser.getWindow().getDecorView(),"Add link")==null,
                        "browser toolbar does not waste a row on the download form");
                openDownloads();
                View add=button(browser.getWindow().getDecorView(),"Add link");
                require(add!=null&&add.performClick(),"add-download affordance is on Downloads only");
                AppSheet enter=(AppSheet)field("approval");
                require(enter!=null&&enter.isShowing(),"branded link review appears");
                EditText link=edit(enter.getWindow().getDecorView());
                require(link!=null,"manual download address field present");
                link.setText("file:///sdcard/private");
                button(enter.getWindow().getDecorView(),"Review").performClick();
                require(enter==field("approval")&&link.getError()!=null,"non-HTTPS queue address blocked");
                link.setText("https://example.com:8443/private");
                button(enter.getWindow().getDecorView(),"Review").performClick();
                require(enter==field("approval")&&link.getError()!=null,"custom browser port does not widen downloads");
                link.setText("https://example.com/not-downloaded.bin");
                button(enter.getWindow().getDecorView(),"Review").performClick();
                AppSheet confirm=(AppSheet)field("approval");
                require(confirm!=null&&confirm!=enter&&confirm.isShowing(),"public link remains unqueued until confirmation");
                button(confirm.getWindow().getDecorView(),"Cancel").performClick();
                require(menuAction("Back to browser")&&!(boolean)field("showingQueue"),"return to browser");
            });
            waitForIdleSync();
            require(jobs(app).equals(before),"cancel left system queue unchanged");
            runOnMainSync(this::searchAndTabs);
            runOnMainSync(this::checkBookmarks);
            scrollAndFind();
            waitForIdleSync();
            require(jobs(app).equals(before),"search and tab controls left download queue unchanged");
            report.putString("stream","PASS "+checks+" offline browser chrome/reveal, synthetic fullscreen host and assistance, on-page find, HTTPS chooser envelope and tab reopen, Google submission, tab isolation, bookmarks and download cancel assertions; WebView network blocked before synthetic URL submissions.\n");
            finish(Activity.RESULT_OK,report);
        }catch(Throwable error){
            java.io.StringWriter trace=new java.io.StringWriter();error.printStackTrace(new java.io.PrintWriter(trace));
            report.putString("stream","FAIL after "+checks+" assertions.\n"+trace);
            finish(Activity.RESULT_CANCELED,report);
        }finally{if(browser!=null)runOnMainSync(()->browser.finish());}
    }
    private void openDownloads(){
        View toolbar=browser.getWindow().getDecorView();
        require(button(toolbar,"Page actions").performClick(),"open branded browser actions");
        AppSheet actions=(AppSheet)field("pagePicker");
        require(button(actions.getWindow().getDecorView(),"Downloads").performClick(),"open Downloads from browser actions");
    }

    private boolean menuAction(String action){
        View toolbar=browser.getWindow().getDecorView();
        View overflow=button(toolbar,"Page actions");
        if(overflow==null||!overflow.performClick())return false;
        AppSheet sheet=(AppSheet)field("pagePicker");
        if(sheet==null||!sheet.isShowing())return false;
        View row=button(sheet.getWindow().getDecorView(),action);
        if(row!=null&&row.isEnabled())return row.performClick();
        sheet.dismiss();return false;
    }

    private void searchAndTabs(){
        View toolbar=browser.getWindow().getDecorView();
        EditText address=(EditText)field("address");
        WebView first=(WebView)field("web");
        first.getSettings().setBlockNetworkLoads(true);
        require("Search Google or enter a URL".contentEquals(address.getHint()),"combined address bar advertises Google");
        require(address.requestFocus(),"address bar accepts a typed query");
        address.setText("Android Developers WebView");
        require(first.getUrl()==null,"typing alone neither opens a page nor submits Google");
        address.onEditorAction(EditorInfo.IME_ACTION_GO);
        require(!address.hasFocus()
                &&"https://www.google.com/search?q=Android+Developers+WebView".contentEquals(address.getText()),
                "Go submits the actual omnibox query and releases editing focus");
        require(menuAction("Browser tabs, 1 open"),"compact Tabs control opens");
        AppSheet picker=(AppSheet)field("tabPicker");
        require(picker!=null&&picker.isShowing(),"real tab picker visible");
        require(button(picker.getWindow().getDecorView(),"New tab").performClick(),"new tab chosen");
        WebView second=(WebView)field("web");
        require(second!=first&&first.getVisibility()==View.GONE&&second.getUrl()==null
                &&address.length()==0,"new tab uses a separate blank WebView and address");
        require(button(toolbar,"Page actions").performClick(),"background actions are grouped in the overflow");
        AppSheet menu=(AppSheet)field("pagePicker");
        View panel=menu.getWindow().getDecorView();
        require(button(panel,"Forward")==null&&button(panel,"Reload")==null&&button(panel,"Video downloads")==null
                &&button(panel,"New tab")!=null&&button(panel,"Bookmarks")!=null&&button(panel,"Downloads")!=null,
                "blank tab keeps browser tools in overflow and hides unavailable page actions");
        menu.dismiss();
        int dp=Math.round(browser.getResources().getDisplayMetrics().density*48);
        android.view.ViewGroup top=(android.view.ViewGroup)field("addressChrome");
        require(top.getChildCount()==2&&top.getHeight()<=Math.round(browser.getResources().getDisplayMetrics().density*52)
                &&address.getWidth()>=top.getWidth()*.70f&&button(toolbar,"Page actions").getWidth()>=dp,
                "single 52dp omnibox row has only address input and 48dp menu");
        second.getSettings().setBlockNetworkLoads(true);
        require(address.requestFocus(),"second tab address accepts focus");
        address.setText("example.com:8443/browser-test");
        address.onEditorAction(EditorInfo.IME_ACTION_GO);
        String secondUrl="https://example.com:8443/browser-test";
        require(secondUrl.contentEquals(address.getText()),"IME Go opens direct HTTPS with no Google fallback");
        first.getWebViewClient().onPageStarted(first,"https://www.google.com/search?q=isolated+background+notice",null);
        require(secondUrl.contentEquals(address.getText()),"inactive owner callback cannot replace front address");
        require(address.requestFocus(),"second tab can hold a draft");
        address.setText("unsent tab draft");
        switchFirst(toolbar);
        require(field("web")==first&&second.getVisibility()==View.GONE
                &&"https://www.google.com/search?q=isolated+background+notice".contentEquals(address.getText()),
                "switch restores independent first tab address and WebView");
        require(menuAction("Browser tabs, 2 open"),"open switcher again");
        picker=(AppSheet)field("tabPicker");
        require(button(picker.getWindow().getDecorView(),"Close current").performClick(),"close current tab from switcher");
        require(field("web")==second&&first.getParent()==null&&second.getVisibility()==View.VISIBLE
                &&"unsent tab draft".contentEquals(address.getText()),
                "closing removes previous WebView and restores remaining tab draft");
        require(menuAction("Browser tabs, 1 open"),"menu count follows the switcher after closing");
        ((AppSheet)field("tabPicker")).dismiss();
    }

    private void checkBookmarks(){
        View toolbar=browser.getWindow().getDecorView();
        EditText address=(EditText)field("address");
        WebView current=(WebView)field("web");
        current.getSettings().setBlockNetworkLoads(true);
        String key="pages";
        android.content.SharedPreferences prefs=browser.getSharedPreferences("browser-bookmarks",Context.MODE_PRIVATE);
        require(prefs.getString(key,"").isEmpty(),"fresh synthetic bookmark test has no previous saved URLs");
        require(menuAction("Bookmarks"),"icon opens the branded bookmark sheet");
        AppSheet bookmarks=(AppSheet)field("bookmarkPicker");
        require(!button(bookmarks.getWindow().getDecorView(),"Save page").isEnabled()
                &&prefs.getString(key,"").isEmpty(),"drafts cannot be bookmarked or persisted");
        bookmarks.dismiss();
        String target="https://example.com/browser-bookmark-fixture";
        EditText editor=(EditText)field("address");
        editor.setText(target);
        address.onEditorAction(EditorInfo.IME_ACTION_GO);
        // Simulate the success callback exactly for our own synthetic URL. No network/cache claims.
        current.getWebViewClient().onPageCommitVisible(current,target);
        require(prefs.getString(key,"").isEmpty(),"page commit alone does not save a bookmark");
        require(menuAction("Bookmarks"),"bookmark control still works after a commit");
        bookmarks=(AppSheet)field("bookmarkPicker");
        require(button(bookmarks.getWindow().getDecorView(),"Save page").isEnabled()
                &&button(bookmarks.getWindow().getDecorView(),"Save page").performClick()
                &&prefs.getString(key,"").contains(target),"explicit Save page persisted the committed URL");
        require(menuAction("Bookmarks"),"reopen stored bookmarks");
        bookmarks=(AppSheet)field("bookmarkPicker");
        String title="example.com/browser-bookmark-fixture";
        require(button(bookmarks.getWindow().getDecorView(),title).performClick()&&target.contentEquals(address.getText()),
                "open an exact saved bookmark in the active WebView");
        require(menuAction("Bookmarks"),"open bookmarks before removing sentinel");
        bookmarks=(AppSheet)field("bookmarkPicker");
        require(button(bookmarks.getWindow().getDecorView(),"Remove bookmark: "+title).performClick()
                &&prefs.getString(key,"").isEmpty(),"explicit remove restores the empty bookmark store");
        ((AppSheet)field("bookmarkPicker")).dismiss();
    }

    private void scrollAndFind(){
        final String target="https://example.com/browser-layout-fixture";
        runOnMainSync(()->{
            WebView current=(WebView)field("web");
            current.getSettings().setBlockNetworkLoads(true);
            current.loadDataWithBaseURL(target,"<!doctype html><meta name='viewport' content='width=device-width'>"
                    +"<p>orchid one</p><p>orchid two</p><div style='height:3000px'>scroll fixture</div>","text/html","UTF-8",target);
        });
        try{
            await(()->{
                WebView view=(WebView)field("web");
                return target.equals(view.getUrl()) && view.getProgress()==100
                        && ((View)field("notice")).getVisibility()!=View.VISIBLE && view.canScrollVertically(1);
            },"synthetic WebView page loaded with network blocked");
        }catch(AssertionError failure){
            java.util.concurrent.atomic.AtomicReference<String> diagnostic=new java.util.concurrent.atomic.AtomicReference<>();
            runOnMainSync(()->{
                WebView view=(WebView)field("web");
                diagnostic.set(" url="+view.getUrl()+" progress="+view.getProgress()
                        +" viewport="+view.getHeight()+" content="+view.getContentHeight()
                        +" notice="+((android.widget.TextView)field("notice")).getText());
            });
            throw new AssertionError(failure.getMessage()+diagnostic.get(),failure);
        }
        runOnMainSync(this::checkFullscreenHost);
        checkFullscreenAssistance();
        runOnMainSync(()->{
            WebView view=(WebView)field("web");
            int delta=Math.round(view.getResources().getDisplayMetrics().density*110);
            view.scrollTo(0,delta);
            require(!(boolean)field("controlsHidden"),"unowned programmatic movement did not hide controls");
            long time=SystemClock.uptimeMillis();float x=40,y=120;
            touch(view,time,MotionEvent.ACTION_DOWN,x,y);
            touch(view,time,MotionEvent.ACTION_MOVE,x,y-70);
            view.scrollTo(0,delta*2);
            touch(view,time,MotionEvent.ACTION_UP,x,y-70);
        });
        await(()->(boolean)field("controlsHidden"),"actual compact bar after controlled vertical scroll");
        runOnMainSync(()->{
            View top=(View)field("addressChrome"),reveal=(View)field("revealChrome");
            int expected=Math.round(reveal.getResources().getDisplayMetrics().density*48);
            require(top.getVisibility()==View.GONE&&reveal.isShown()&&reveal.getHeight()>=expected
                    &&reveal.getContentDescription().toString().contains("example.com"),
                    "minimum 48dp native host reveal remains visible");
            require(reveal.performClick()&&!(boolean)field("controlsHidden"),"tap reveal returns ordinary controls");
            View decor=browser.getWindow().getDecorView();
            require(button(decor,"Page actions").performClick(),"open page tools after reveal");
            AppSheet sheet=(AppSheet)field("pagePicker");
            require(button(sheet.getWindow().getDecorView(),"Find in page").performClick(),"open real current-page find");
            ((EditText)field("findText")).setText("orchid");
        });
        await(()->{
            TextView count=(TextView)field("matchStatus");
            return count.getText().toString().endsWith("/2");
        },"platform WebView reports two local matches");
        runOnMainSync(()->{
            View decor=browser.getWindow().getDecorView();
            require(button(decor,"Next match").isEnabled()&&button(decor,"Previous match").isEnabled(),"match controls enabled");
            require(button(decor,"Close find").performClick()&&field("findPage")==null
                    &&((EditText)field("findText")).length()==0,"closing find clears the private query");
            require(button(decor,"Page actions").performClick(),"open reviewed page link action");
            AppSheet sheet=(AppSheet)field("pagePicker");
            require(button(sheet.getWindow().getDecorView(),"Copy link").performClick(),"explicit link review");
            AppSheet review=(AppSheet)field("approval");
            require(review!=null&&button(review.getWindow().getDecorView(),"Cancel").performClick(),
                    "cancel link review with no copy or share");
            checkHandoffAndReopen(decor,target);
        });
    }

    @SuppressWarnings("unchecked")
    private void checkFullscreenHost(){
        WebView web=(WebView)field("web");
        View source=(View)field("root");
        WebChromeClient chrome=web.getWebChromeClient();
        int baselineFlags=browser.getWindow().getAttributes().flags;
        int baselineA11y=source.getImportantForAccessibility();
        java.util.concurrent.atomic.AtomicInteger rejected=new java.util.concurrent.atomic.AtomicInteger();
        WebChromeClient.CustomViewCallback reject=rejected::incrementAndGet;
        chrome.onShowCustomView(new View(browser),reject);
        chrome.onShowCustomView(new View(browser),reject);
        require(rejected.get()==1&&field("fullscreen")==null,"unprompted fullscreen rejected; callback only once");
        BrowserFullscreenGesture<Object> trigger=(BrowserFullscreenGesture<Object>)field("fullscreenGesture");
        Object page=invokeNoArgs("currentPage");
        require(page!=null&&browser.hasWindowFocus(),"eligible synthetic browser activity is focused");
        // Test only: inject the validated activity page token to exercise native hosting without
        // pretending an instrumentation event is a genuine hardware gesture; no test bypass in app.
        trigger.key(page,SystemClock.uptimeMillis());
        java.util.concurrent.atomic.AtomicInteger callbacks=new java.util.concurrent.atomic.AtomicInteger();
        WebChromeClient.CustomViewCallback completion=callbacks::incrementAndGet;
        View custom=new View(browser);
        chrome.onShowCustomView(custom,completion);
        chrome.onShowCustomView(custom,completion);
        View decor=browser.getWindow().getDecorView();
        require(field("fullscreen")!=null&&custom.getParent()!=null&&field("web")==web&&callbacks.get()==0
                &&button(decor,"Exit fullscreen")!=null&&visibleText(decor,"HTTPS · example.com")
                &&source.getImportantForAccessibility()==View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                "native safe origin and exit remain visible while WebView custom content is hosted");
        OnBackInvokedCallback back=(OnBackInvokedCallback)field("browserBack");
        require(back!=null,"fullscreen installed Android predictive Back handler");
        back.onBackInvoked();
        chrome.onHideCustomView();
        require(field("fullscreen")==null&&callbacks.get()==1&&custom.getParent()==null&&field("web")==web
                &&source.getImportantForAccessibility()==baselineA11y
                &&((browser.getWindow().getAttributes().flags^baselineFlags)&android.view.WindowManager.LayoutParams.FLAG_FULLSCREEN)==0,
                "Back releases custom view once and restores browser a11y and status-bar state");
        chrome.onShowCustomView(new View(browser),completion);
        require(callbacks.get()==1&&field("fullscreen")==null,"completed fullscreen callback cannot be reused");
        trigger.key(invokeNoArgs("currentPage"),SystemClock.uptimeMillis());
        java.util.concurrent.atomic.AtomicInteger renderer=new java.util.concurrent.atomic.AtomicInteger();
        chrome.onShowCustomView(new View(browser),renderer::incrementAndGet);
        require(field("fullscreen")!=null,"second eligible fullscreen accepted");
        chrome.onHideCustomView();
        require(field("fullscreen")==null&&renderer.get()==0,"renderer-initiated exit cleans up without echoing exit callback");
    }

    private void checkFullscreenAssistance(){
        startFullscreenAssistance();
        java.util.concurrent.atomic.AtomicInteger canceled=new java.util.concurrent.atomic.AtomicInteger();
        runOnMainSync(()->{
            WebChromeClient chrome=((WebView)field("web")).getWebChromeClient();
            View custom=new View(browser);
            WebChromeClient.CustomViewCallback first=canceled::incrementAndGet;
            chrome.onShowCustomView(custom,first); // synthetic WebView callback, no injected hardware token
            Object pending=field("fullscreenConsent");
            AppSheet review=fullscreenReview(pending);
            require(pending!=null&&review!=null&&review.isShowing()&&custom.getParent()==null&&field("fullscreen")==null
                    &&visibleText(review.getWindow().getDecorView(),"HTTPS · example.com"),
                    "assistance offers bounded native origin review, does not attach unapproved content");
            chrome.onShowCustomView(custom,first);
            require(canceled.get()==0&&field("fullscreenConsent")==pending,"same renderer callback cannot reopen or complete review");
            require(button(review.getWindow().getDecorView(),"Cancel").performClick(),"explicit Cancel declines assistance");
        });
        await(()->field("fullscreenConsent")==null&&canceled.get()==1&&browser.hasWindowFocus(),
                "canceled callback completed once and Activity regained its window");
        runOnMainSync(()->{
            java.util.concurrent.atomic.AtomicInteger extra=new java.util.concurrent.atomic.AtomicInteger();
            ((WebView)field("web")).getWebChromeClient().onShowCustomView(new View(browser),extra::incrementAndGet);
            require(extra.get()==1&&field("fullscreenConsent")==null,"spent assistance cannot produce repeated prompts");
        });
        startFullscreenAssistance();
        java.util.concurrent.atomic.AtomicInteger approved=new java.util.concurrent.atomic.AtomicInteger();
        runOnMainSync(()->{
            WebChromeClient chrome=((WebView)field("web")).getWebChromeClient();
            chrome.onShowCustomView(new View(browser),approved::incrementAndGet);
            AppSheet review=fullscreenReview(field("fullscreenConsent"));
            require(review!=null&&field("fullscreen")==null,"second opt-in prompts but does not silently grant");
            require(button(review.getWindow().getDecorView(),"Enter fullscreen").performClick(),"explicit native approval tapped");
        });
        await(()->field("fullscreenConsent")==null&&field("fullscreen")!=null&&browser.hasWindowFocus(),
                "approved exact current request attaches after native dialog dismissal");
        runOnMainSync(()->{
            View exit=button(browser.getWindow().getDecorView(),"Exit fullscreen");
            require(exit!=null&&exit.performClick()&&approved.get()==1&&field("fullscreen")==null,
                    "assisted fullscreen preserves native exit and callback cleanup");
        });
    }

    private void startFullscreenAssistance(){
        await(browser::hasWindowFocus,"Browser owns native input before opt-in");
        runOnMainSync(()->{
            View decor=browser.getWindow().getDecorView();
            require(button(decor,"Page actions").performClick(),"open native fullscreen assistance menu");
            AppSheet menu=(AppSheet)field("pagePicker");
            require(button(menu.getWindow().getDecorView(),"Fullscreen assistance").performClick()
                    &&((View)field("fullscreenAssistHint")).isShown()&&field("fullscreenConsent")==null,
                    "explicit opt-in displays guidance without entering fullscreen");
        });
        await(browser::hasWindowFocus,"Activity returns focus before synthetic WebView callback");
    }

    private static AppSheet fullscreenReview(Object request){
        if(request==null)return null;
        try{
            java.lang.reflect.Field field=request.getClass().getDeclaredField("sheet");
            field.setAccessible(true);return (AppSheet)field.get(request);
        }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }

    private Object invokeNoArgs(String name){
        try{
            java.lang.reflect.Method method=BrowserActivity.class.getDeclaredMethod(name);
            method.setAccessible(true);return method.invoke(browser);
        }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }

    private static boolean visibleText(View view,String label){
        if(!view.isShown())return false;
        if(view instanceof TextView&&label.contentEquals(((TextView)view).getText()))return true;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)if(visibleText(group.getChildAt(i),label))return true;
        }
        return false;
    }

    private void checkHandoffAndReopen(View decor,String target){
        Intent chooser=BrowserExternalLink.chooser(target);
        require(chooser!=null&&Intent.ACTION_CHOOSER.equals(chooser.getAction()),"external UI uses Android chooser");
        Intent outgoing=chooser.getParcelableExtra(Intent.EXTRA_INTENT,Intent.class);
        require(outgoing!=null&&Intent.ACTION_VIEW.equals(outgoing.getAction())
                &&target.equals(outgoing.getDataString())&&outgoing.hasCategory(Intent.CATEGORY_BROWSABLE)
                &&outgoing.getExtras()==null&&outgoing.getClipData()==null&&outgoing.getFlags()==0
                &&outgoing.getComponent()==null&&outgoing.getPackage()==null&&outgoing.getSelector()==null,
                "chooser passes exact HTTPS address only, no grants, extras, cookies, headers or target package");
        for(String rejected:Arrays.asList("file:///sdcard/private","https://127.0.0.1/private","http://example.com/",
                "https://user:pwd@example.com/","content://example.com/doc","javascript:alert(1)"))
            require(BrowserExternalLink.chooser(rejected)==null,"non-public or non-HTTPS external target refused");
        require(button(decor,"Page actions").performClick(),"open external fallback from page menu");
        AppSheet menu=(AppSheet)field("pagePicker");
        String action=browser.getString(R.string.browser_open_site_app);
        require(button(menu.getWindow().getDecorView(),action).performClick(),"open reviewed external fallback");
        AppSheet review=(AppSheet)field("approval");
        require(review!=null&&button(review.getWindow().getDecorView(),browser.getString(R.string.browser_open_site_app_choose))!=null
                &&button(review.getWindow().getDecorView(),"Cancel").performClick(),"cancel the reviewed handoff without launching Android");

        WebView old=(WebView)field("web");
        old.getWebViewClient().onReceivedError(old,new android.webkit.WebResourceRequest(){
            @Override public android.net.Uri getUrl(){return android.net.Uri.parse(target);}
            @Override public boolean isForMainFrame(){return true;}
            @Override public boolean isRedirect(){return false;}
            @Override public boolean hasGesture(){return false;}
            @Override public String getMethod(){return "GET";}
            @Override public java.util.Map<String,String> getRequestHeaders(){return java.util.Collections.emptyMap();}
        },null);
        old.getWebViewClient().onPageCommitVisible(old,target); // synthetic, intentionally late display callback
        require(button(decor,"Page actions").performClick(),"open page menu after simulated failure");
        menu=(AppSheet)field("pagePicker");
        require(button(menu.getWindow().getDecorView(),action)==null,
                "late commit cannot make a failed attempt eligible for the external fallback");
        menu.dismiss();
        // Model a new successful navigation, without giving the WebView network access.
        old.getWebViewClient().onPageStarted(old,target+"/reset-fixture",null);
        old.getWebViewClient().onPageStarted(old,target,null);
        old.getWebViewClient().onPageCommitVisible(old,target);
        require(menuAction("Browser tabs, 1 open"),"open tab controls");
        AppSheet tabs=(AppSheet)field("tabPicker");
        require(button(tabs.getWindow().getDecorView(),"Close current").performClick(),"close committed fixture tab");
        WebView blank=(WebView)field("web");
        require(blank!=old&&old.getParent()==null&&blank.getUrl()==null,"closed WebView was destroyed, clean tab not restored automatically");
        // Reopening the last tab reuses this now-blocked blank view. Never permit an external request.
        blank.getSettings().setBlockNetworkLoads(true);
        require(menuAction("Browser tabs, 1 open"),"open tabs after close");
        tabs=(AppSheet)field("tabPicker");
        require(button(tabs.getWindow().getDecorView(),"Reopen closed tab…").performClick(),"intentional reopen asks for review");
        review=(AppSheet)field("approval");
        require(review!=null&&button(review.getWindow().getDecorView(),"Cancel").performClick()
                &&blank.getUrl()==null,"cancel does not consume or load address");
        require(menuAction("Browser tabs, 1 open"),"reopen review remains available after cancel");
        tabs=(AppSheet)field("tabPicker");
        button(tabs.getWindow().getDecorView(),"Reopen closed tab…").performClick();
        review=(AppSheet)field("approval");
        require(blank.getSettings().getBlockNetworkLoads()&&button(review.getWindow().getDecorView(),"Reopen page").performClick()
                &&target.contentEquals(((EditText)field("address")).getText())&&field("web")==blank,
                "only explicit review reopens exact latest address as a new page in the clean tab");
        require(menuAction("Browser tabs, 1 open"),"check closed queue after restore");
        tabs=(AppSheet)field("tabPicker");
        require(button(tabs.getWindow().getDecorView(),"Reopen closed tab…")==null,"single remembered entry was consumed");
        tabs.dismiss();
    }

    private void touch(WebView view,long time,int action,float x,float y){
        MotionEvent event=MotionEvent.obtain(time,SystemClock.uptimeMillis(),action,x,y,0);
        try{view.dispatchTouchEvent(event);}finally{event.recycle();}
    }

    private void await(BooleanSupplier condition,String label){
        long end=SystemClock.elapsedRealtime()+8_000;
        AtomicBoolean observed=new AtomicBoolean();
        do{
            runOnMainSync(()->observed.set(condition.getAsBoolean()));
            if(observed.get()){require(true,label);return;}
            SystemClock.sleep(40);
        }while(SystemClock.elapsedRealtime()<end);
        require(false,label);
    }

    private void switchFirst(View toolbar){
        require(menuAction("Browser tabs, 2 open"),"open tabs with two sessions");
        AppSheet picker=(AppSheet)field("tabPicker");
        require(button(picker.getWindow().getDecorView(),"1. www.google.com").performClick(),"choose first tab");
    }

    private Object field(String name){
        try{
            java.lang.reflect.Field f=BrowserActivity.class.getDeclaredField(name);
            f.setAccessible(true);return f.get(browser);
        }catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }
    private static Set<Long> jobs(Context app){
        DownloadManager manager=app.getSystemService(DownloadManager.class);
        if(manager==null)throw new AssertionError("System queue unavailable");
        Set<Long> ids=new HashSet<>();
        try(Cursor c=manager.query(new DownloadManager.Query())){
            if(c==null)throw new AssertionError("System queue not readable");
            int index=c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID);
            while(c.moveToNext()&&ids.size()<64)ids.add(c.getLong(index));
        }
        return ids;
    }
    private static View button(View view,String label){
        if(!view.isShown())return null;
        if(view instanceof Button&&label.contentEquals(((Button)view).getText()))return view;
        if(view instanceof android.widget.ImageButton&&view.getContentDescription()!=null
                &&label.contentEquals(view.getContentDescription()))return view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){View item=button(group.getChildAt(i),label);if(item!=null)return item;}
        }
        return null;
    }
    private static EditText edit(View view){
        if(view instanceof EditText)return (EditText)view;
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++){EditText item=edit(group.getChildAt(i));if(item!=null)return item;}
        }
        return null;
    }
    private void require(boolean assertion,String description){if(!assertion)throw new AssertionError(description);checks++;}
}
