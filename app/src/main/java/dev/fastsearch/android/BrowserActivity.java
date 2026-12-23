package dev.fastsearch.android;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.WindowManager;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.HttpAuthHandler;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SafeBrowsingResponse;
import android.webkit.SslErrorHandler;
import android.webkit.URLUtil;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Ordinary network browsing only; distinct from the local-file preview and app update flow. */
public class BrowserActivity extends Activity {
    static final String TITLE="Browser and downloads";
    private static final String HOME_ADDRESS="browser_home_address";

    static Intent openAddress(Context context,URI address){
        return openBrowser(context).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(HOME_ADDRESS,address.toASCIIString());
    }
    static Intent openBrowser(Context context){
        return new Intent(context,BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
    }
    private UiTheme theme;
    private BrowserPrivateProfile privateProfile;
    private LinearLayout root, rows, directRows;
    private BrowserDirectDownload direct;
    private final Runnable directPoll=this::pollDirect;
    private BrowserHlsJob hlsJob;
    private String refreshDownloadId;
    private BrowserHlsJob.Request hlsInspection;
    private BrowserBlobDownload blobDownload;
    private WorkerFileReview workerFileReview;
    private java.util.concurrent.Future<?> observedPlaylistReview;
    private AppSheet hlsSheet;
    private LinearLayout hlsRows;
    private TextView hlsStatus;
    private ProgressBar hlsProgress;
    private final Runnable hlsPoll=this::pollHls;
    private FrameLayout body,viewport;
    private BrowserFullscreenGesture<PageContext> fullscreenGesture;
    private FullscreenSession fullscreen;
    private FullscreenConsent fullscreenConsent;
    private LinearLayout fullscreenAssistHint;
    private TextView fullscreenAssistMessage;
    private final BrowserFullscreenAssistance<PageContext> fullscreenAssist=new BrowserFullscreenAssistance<>();
    private final Runnable fullscreenArmTimeout=this::clearFullscreenArm;
    private final Set<WebChromeClient.CustomViewCallback> finishedFullscreenCallbacks=
            Collections.newSetFromMap(new WeakHashMap<>());
    private ScrollView queue;
    static final int MAX_TABS=8;
    static final int ADDRESS_CHROME_DP=52,REVEAL_CHROME_DP=48;
    private BrowserScrollChrome scrollChrome;
    private Button revealChrome;
    private AccessibilityManager accessibility;
    private AccessibilityManager.TouchExplorationStateChangeListener chromeAccessibility;
    private boolean controlsHidden, keepControlsVisible;
    private boolean pullTracking, pullArmed;
    private float pullStartX, pullStartY;
    private static final class BrowserTab {
        volatile WebView view;
        URI site, pendingLink, submittedGoogleSearch;
        URI blockedRedirect;
        long navigationGeneration;
        volatile URI navigationOrigin;
        final BrowserMediaEvidence mediaEvidence=new BrowserMediaEvidence(uri->BrowserRules.https(uri.toASCIIString())!=null);
        final Semaphore mediaInspectionSlots=new Semaphore(32);
        volatile long mediaGeneration;
        String mediaToken;
        boolean mediaNavigationPrepared;
        volatile boolean mediaCaptureEnabled;
        androidx.webkit.ScriptHandler adStyle;
        final List<androidx.webkit.ScriptHandler> userscriptHandlers=new ArrayList<>();
        String loadedAddress="",draft,notice="";
        String mobileAgent,desktopAgent;
        boolean desktop, mobileWide, mobileOverview;
        boolean handoffBlocked;
        /** Opened from another screen, which is where Back leads once this tab has no page left; before is the tab it covered. */
        boolean visitor;
        BrowserTab before;
    }
    private final List<BrowserTab> sessions=new ArrayList<>();
    private List<BrowserUserscripts.Entry> userscripts;
    private final BrowserClosedTabs closedTabs=new BrowserClosedTabs();
    private BrowserTab active;
    private WebView web; // Mirrors only the active tab; downloads never get a separate WebView.
    private TextView notice;
    private LinearLayout addressChrome;
    private LinearLayout downloadChrome;
    private LinearLayout addressSuggestions;
    private Button capturedMedia;
    private Button tabsButton;
    private int downloadStatusFilter,downloadTypeFilter,downloadSort;
    private final java.util.function.Consumer<BrowserDownloadService.Job> downloadResultListener=this::showDownloadResult;
    private BrowserMediaTrace mediaSupportTrace;
    private Object armedMediaSupport;
    private String lastQueueJobState="";
    private String downloadSearch="";
    private volatile boolean captureMedia=true;
    private volatile boolean blockAds;
    private boolean blockPopups;
    private volatile BrowserAdFilter adFilter;
    private boolean javaScriptEnabled;
    private boolean reviewScriptedRedirects;
    private boolean blockAppLaunches;
    private static final int PICK_UPLOAD=171, PICK_UPLOAD_OTHER=172;
    private android.webkit.ValueCallback<Uri[]> uploadReply;
    private Intent uploadOther,importOther;
    private ToolInputPicker.Profile uploadProfile;
    private boolean uploadMany;
    private static final int IMPORT_LINKS=72;
    private static final int IMPORT_AD_RULES=73;
    private static final int EXPORT_WORKSPACE=74, IMPORT_WORKSPACE=75;
    private static final int SCAN_QR_CAMERA=76, SCAN_QR_IMAGE=77;
    private static final int PICK_DOWNLOAD_FOLDER=78;
    private static final int PICK_THEME_PACKAGE=79;
    private static final int PICK_TORRENT_REVIEW=80;
    private static final int PICK_TORRENT_PUBLIC_QA=81;
    private static final int PICK_TORRENT_DIRECT_QA=82;
    private static final int PICK_TORRENT_STANDARD_QA=83;
    private static final String TORRENT_PUBLIC_QA_PREF="torrentPublicFixtureReview";
    private static final String TORRENT_REVIEW_PREF="torrentReviewPreview";
    private EditText address;
    private boolean updatingAddress;
    private AppSheet tabPicker, pagePicker, bookmarkPicker, linkPicker, mediaPicker, historyPicker;
    private long chromeGeneration;
    private static final String BOOKMARKS_PREF="browser-bookmarks";
    private static final String SESSION_URLS="openTabs";
    private static final String SESSION_SELECTED="selectedTab";
    private static final String VISITED_PAGES="visitedPages";
    private static final String PINNED_PAGES="pinnedPages";
    private ProgressBar progress;
    private AppSheet approval, pageTranslationSheet;
    private boolean showingQueue, foreground, queryRunning;
    private boolean updatingDownloadFolder;
    private OnBackInvokedCallback browserBack;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final ExecutorService mediaWorker=Executors.newSingleThreadExecutor();
    private final ExecutorService mediaProbeWorker=new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),new ThreadPoolExecutor.DiscardPolicy());
    private final ExecutorService mediaSizeWorker=Executors.newFixedThreadPool(2);
    private final Runnable poll=this::refreshDownloads;
    private LinearLayout findBar;
    private EditText findText;
    private TextView matchStatus;
    private ImageButton findPrevious,findNext;
    private PageContext findPage;
    private long findGeneration;
    private final Runnable findSoon=this::searchPage;

    private boolean privateWindow(){
        return this instanceof BrowserPrivateActivity;
    }

    @Override public void onCreate(Bundle state){
        theme=UiTheme.apply(this);
        super.onCreate(state);
        if(privateWindow()){
            privateProfile=BrowserPrivateProfile.open();
            if(privateProfile==null){
                hlsNotice(getString(R.string.browser_private_unavailable));
                finish();
                return;
            }
            if(Build.VERSION.SDK_INT>=33)setRecentsScreenshotEnabled(false);
            else getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }else BrowserDownloadService.restore(this);
        android.content.SharedPreferences preferences=getPreferences(MODE_PRIVATE);
        captureMedia=!privateWindow()&&preferences.getBoolean("captureMedia",true);
        keepControlsVisible=preferences.getBoolean("keepBrowserToolbar",true);
        blockAds=preferences.getBoolean("blockAds",true);
        blockPopups=preferences.getBoolean("blockPopups",true);
        adFilter=new BrowserAdFilter(preferences.getString("adHostRules",""));
        userscripts=BrowserUserscripts.decode(preferences.getString(BrowserUserscripts.KEY,"[]"));
        javaScriptEnabled=preferences.getBoolean("browserJavaScript",true);
        reviewScriptedRedirects=preferences.getBoolean("reviewScriptedRedirects",true);
        blockAppLaunches=preferences.getBoolean("blockAppLaunches",true);
        theme.bars(this);
        root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(theme.surface);
        root.setFocusableInTouchMode(true);
        if(privateWindow()){
            root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            if(Build.VERSION.SDK_INT>=30)
                root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        }
        viewport=new FrameLayout(this);
        viewport.setBackgroundColor(theme.surface);
        viewport.setOnApplyWindowInsetsListener((view,insets)->{
            int left=insets.getSystemWindowInsetLeft(),top=insets.getSystemWindowInsetTop();
            int right=insets.getSystemWindowInsetRight(),bottom=insets.getSystemWindowInsetBottom();
            if(Build.VERSION.SDK_INT>=28&&insets.getDisplayCutout()!=null){
                android.view.DisplayCutout cutout=insets.getDisplayCutout();
                left=Math.max(left,cutout.getSafeInsetLeft());top=Math.max(top,cutout.getSafeInsetTop());
                right=Math.max(right,cutout.getSafeInsetRight());bottom=Math.max(bottom,cutout.getSafeInsetBottom());
            }
            view.setPadding(left,top,right,bottom);
            return insets.consumeSystemWindowInsets();
        });
        addressChrome=new LinearLayout(this);
        addressChrome.setPaddingRelative(dp(6),dp(2),dp(6),dp(2));
        addressChrome.setGravity(Gravity.CENTER_VERTICAL);
        addressChrome.setBackgroundColor(theme.chrome);
        scrollChrome=new BrowserScrollChrome(dp(10),dp(60),dp(36),dp(12));
        fullscreenGesture=new BrowserFullscreenGesture<>(dp(14));
        address=new Controls.Field(this);
        address.setOnFocusChangeListener((v,focused)->{
            if(focused&&active!=null&&active.draft==null){displayAddress(shownAddress);address.post(address::selectAll);}
            else if(!focused&&active!=null&&active.draft==null)displayAddress(shownAddress);
            if(focused)showControls();
            updateAddressSuggestions();
            refreshBrowserBack();
        });
        address.setOnClickListener(v->updateAddressSuggestions());
        address.setSingleLine();address.setTextSize(15);
        address.setTypeface(getResources().getFont(R.font.inter));
        address.setTextColor(theme.ink);address.setHintTextColor(theme.muted);
        address.setHint(getString(R.string.browser_interface_search_address));
        address.setSelectAllOnFocus(true);
        address.setSaveEnabled(false);
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if(Build.VERSION.SDK_INT>=30)address.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        address.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence old,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence value,int start,int before,int count){
                if(!updatingAddress&&active!=null&&address.hasFocus()){
                    String typed=value.toString();
                    active.draft=typed.equals(tabAddress(active))?null:typed;
                    updateAddressSuggestions();
                }
            }
            @Override public void afterTextChanged(Editable value){}
        });
        address.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setImeOptions(EditorInfo.IME_ACTION_GO|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setBackground(theme.searchFieldBackground(dp(24),dp(1)));
        address.setPadding(dp(12),0,dp(12),0);
        address.setOnEditorActionListener((field,id,event)->{
            if(event!=null&&(event.getKeyCode()==KeyEvent.KEYCODE_ENTER
                    ||event.getKeyCode()==KeyEvent.KEYCODE_NUMPAD_ENTER)){
                if(event.getAction()==KeyEvent.ACTION_UP&&!event.isCanceled())openAddress();
                return true;
            }
            if(id!=EditorInfo.IME_ACTION_GO)return false;
            openAddress();return true;
        });
        LinearLayout.LayoutParams addressParams=new LinearLayout.LayoutParams(0,dp(48),1);
        addressParams.setMarginStart(dp(4));addressParams.setMarginEnd(dp(5));
        tabsButton=button("1",v->showTabs());
        tabsButton.setMinWidth(0);tabsButton.setMinimumWidth(0);tabsButton.setPadding(0,0,0,0);
        tabsButton.setBackground(new android.graphics.drawable.InsetDrawable(new BrowserStart.Blob(IconShape.shape(IconShape.BLUE),IconShape.container(theme,IconShape.BLUE)),dp(3)));
        IconShape.springy(tabsButton);
        tabsButton.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
                new int[]{theme.muted,theme.glyphInk()}));
        tabsButton.setPadding(0,0,0,0);
        addressChrome.addView(tabsButton,new LinearLayout.LayoutParams(dp(48),dp(48)));
        addressChrome.addView(address,addressParams);
        capturedMedia=button("",v->{
            PageContext page=currentPage();
            if(page!=null&&!chromeSheetShowing())inspectMedia(page);
        });
        capturedMedia.setVisibility(View.GONE);
        android.graphics.drawable.Drawable captureIcon=getDrawable(R.drawable.ic_video).mutate();
        captureIcon.setBounds(0,0,dp(18),dp(18));captureIcon.setTint(theme.primaryInk());
        capturedMedia.setTextColor(theme.primaryInk());
        capturedMedia.setBackground(new android.graphics.drawable.InsetDrawable(new RippleDrawable(ColorStateList.valueOf(theme.line),theme.primaryAction(dp(18)),null),0,dp(6),0,dp(6)));
        IconShape.springy(capturedMedia);
        capturedMedia.setCompoundDrawablesRelative(captureIcon,null,null,null);
        capturedMedia.setCompoundDrawablePadding(dp(2));
        addressChrome.addView(capturedMedia,new LinearLayout.LayoutParams(-2,dp(48)));
        LinearLayout pageControls=new LinearLayout(this);
        pageControls.setGravity(Gravity.CENTER_VERTICAL);
        pageControls.setPadding(0,0,0,0);
        if(!privateWindow()){
            ImageButton downloads=iconButton(getString(R.string.browser_workspace_downloads),R.drawable.ic_download,false,v->setQueue(!showingQueue));
            barIcon(downloads,R.drawable.ic_download);downloadsButton=downloads;
            pageControls.addView(downloads,new LinearLayout.LayoutParams(dp(48),dp(48)));
        }
        ImageButton pageActions=iconButton(getString(R.string.browser_workspace_page_actions),R.drawable.ic_more_vertical,false,v->showPageActions());
        barIcon(pageActions,R.drawable.ic_more_vertical);
        pageControls.addView(pageActions,new LinearLayout.LayoutParams(dp(48),dp(48)));

        addressChrome.addView(pageControls,new LinearLayout.LayoutParams(-2,dp(48)));
        root.addView(addressChrome,new LinearLayout.LayoutParams(-1,dp(ADDRESS_CHROME_DP)));
        if(privateWindow()){
            TextView privateLabel=label(getString(R.string.browser_private_title),theme.muted,13);
            privateLabel.setPaddingRelative(dp(16),dp(4),dp(16),dp(4));
            root.addView(privateLabel,new LinearLayout.LayoutParams(-1,-2));
        }
        addressSuggestions=new LinearLayout(this);
        addressSuggestions.setOrientation(LinearLayout.VERTICAL);
        addressSuggestions.setPaddingRelative(dp(12),0,dp(12),0);
        addressSuggestions.setVisibility(View.GONE);
        root.addView(addressSuggestions,new LinearLayout.LayoutParams(-1,-2));
        revealChrome=button("",v->{
            showControls();
            if(!root.isInTouchMode())address.requestFocus();
        });
        revealChrome.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        revealChrome.setPaddingRelative(dp(16),0,dp(16),0);
        revealChrome.setTooltipText(getString(R.string.browser_interface_show_controls));
        android.graphics.drawable.Drawable revealIcon=getDrawable(R.drawable.ic_options).mutate();
        revealIcon.setTint(theme.glyphInk());
        revealIcon.setBounds(0,0,dp(20),dp(20));
        revealChrome.setCompoundDrawablesRelative(null,null,revealIcon,null);
        revealChrome.setCompoundDrawablePadding(dp(12));
        revealChrome.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                AppSheet.shape(theme.card,0),null));
        revealChrome.setVisibility(View.GONE);
        root.addView(revealChrome,new LinearLayout.LayoutParams(-1,dp(REVEAL_CHROME_DP)));
        accessibility=getSystemService(AccessibilityManager.class);
        chromeAccessibility=on->{if(on)root.post(this::showControls);};
        if(accessibility!=null)accessibility.addTouchExplorationStateChangeListener(chromeAccessibility);
        progress=WaveBar.create(this);
        progress.setProgressTintList(ColorStateList.valueOf(theme.accent));
        progress.setVisibility(View.GONE);
        root.addView(progress,new LinearLayout.LayoutParams(-1,dp(6)));
        notice=label("",theme.muted,13);notice.setVisibility(View.GONE);
        notice.setPadding(dp(16),dp(9),dp(16),dp(9));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(notice);
        createFullscreenAssistHint();
        createFindBar();
        createDownloadChrome();
        body=new FrameLayout(this);
        root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        queue=new ScrollView(this);
        rows=new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(dp(12),0,dp(12),dp(12));
        queue.addView(rows,new ScrollView.LayoutParams(-1,-2));
        queue.setFillViewport(true);queue.setVisibility(View.GONE);
        body.addView(queue,new FrameLayout.LayoutParams(-1,-1));
        startPage=new BrowserStart(this,theme,this::navigate,()->{
            address.requestFocus();
            InputMethodManager keyboard=getSystemService(InputMethodManager.class);
            if(keyboard!=null)keyboard.showSoftInput(address,InputMethodManager.SHOW_IMPLICIT);
        });
        startPage.setVisibility(View.GONE);
        body.addView(startPage,0,new FrameLayout.LayoutParams(-1,-1));
        viewport.addView(root,new FrameLayout.LayoutParams(-1,-1));
        setContentView(viewport);
        root.requestFocus();
        restoreTabs();
        if(privateWindow()){
            address.setEnabled(false);
            tabsButton.setEnabled(false);
            pageActions.setEnabled(false);
            tabMessage(active,getString(R.string.browser_private_preparing));
            privateProfile.prepare(()->{
                if(isDestroyed()||isFinishing())return;
                tabMessage(active,"");
                createWebView();
                displayAddress(tabAddress(active));
                updateStartPage();
                address.setEnabled(web!=null);
                tabsButton.setEnabled(web!=null);
                pageActions.setEnabled(web!=null);
            },()->{
                if(isDestroyed()||isFinishing())return;
                hlsNotice(getString(R.string.browser_private_unavailable));
                finish();
            });
        }else{
            createWebView();
            displayAddress(tabAddress(active));
            updateStartPage();
            if(state!=null&&state.getBoolean("queue"))setQueue(true);
            main.post(BrowserPrivateProfile::cleanOrphans);
        }
        refreshCapturedMedia();
    }

    private boolean compactDownloadChrome(){
        android.content.res.Configuration window=getResources().getConfiguration();
        return window.screenWidthDp<390||window.fontScale>=1.2f;
    }

    private void createDownloadChrome(){
        downloadChrome=new LinearLayout(this);
        downloadChrome.setGravity(Gravity.CENTER_VERTICAL);
        downloadChrome.setPaddingRelative(dp(4),0,dp(8),0);
        downloadChrome.setVisibility(View.GONE);
        downloadChrome.addView(iconButton(getString(R.string.browser_workspace_back_to_browser),R.drawable.ic_back,false,v->setQueue(false)),
                new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView title=label(getString(R.string.browser_workspace_downloads),theme.ink,20);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        title.setSingleLine();title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPaddingRelative(dp(5),0,dp(4),0);
        downloadChrome.addView(title,new LinearLayout.LayoutParams(0,-2,1));


        LinearLayout actions=new LinearLayout(this);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton filter=iconButton(getString(R.string.browser_workspace_filter_downloads),R.drawable.ic_sort,false,v->downloadFilters());
        barIcon(filter,R.drawable.ic_sort);
        actions.addView(filter,new LinearLayout.LayoutParams(dp(48),dp(48)));
        if(!compactDownloadChrome()){
            ImageButton folder=iconButton(getString(R.string.browser_workspace_browse_downloads),R.drawable.ic_folder,false,
                    v->startActivity(MainActivity.browseDownloads(this)));
            barIcon(folder,R.drawable.ic_folder);
            actions.addView(folder,new LinearLayout.LayoutParams(dp(48),dp(48)));
        }
        ImageButton settings=iconButton(getString(R.string.browser_workspace_download_menu),R.drawable.ic_more_vertical,false,v->showDownloadSettings());
        barIcon(settings,R.drawable.ic_more_vertical);
        actions.addView(settings,new LinearLayout.LayoutParams(dp(48),dp(48)));
        downloadChrome.addView(actions,new LinearLayout.LayoutParams(-2,dp(48)));
        ImageButton add=iconButton(getString(R.string.browser_workspace_add_download),R.drawable.ic_plus,true,v->showAddDownload());
        add.setImageDrawable(null);add.setBackground(IconShape.act(this,theme,R.drawable.ic_plus,true));add.setPadding(0,0,0,0);
        downloadChrome.addView(add,new LinearLayout.LayoutParams(dp(48),dp(48)));
        root.addView(downloadChrome,new LinearLayout.LayoutParams(-1,dp(54)));
    }

    private void restoreTabs(){
        if(privateWindow()){
            active=new BrowserTab();
            sessions.add(active);
            return;
        }
        android.content.SharedPreferences preferences=getPreferences(MODE_PRIVATE);
        String[] saved=preferences.getString(SESSION_URLS,"").split("\n",-1);
        for(int i=0;i<Math.min(saved.length,MAX_TABS);i++){
            BrowserTab tab=new BrowserTab();
            tab.pendingLink=BrowserRules.browsingHttps(saved[i]);
            sessions.add(tab);
        }
        int selected=preferences.getInt(SESSION_SELECTED,0);
        active=sessions.get(Math.max(0,Math.min(selected,sessions.size()-1)));
    }

    private void storeTabs(){
        if(privateWindow())return;
        StringBuilder saved=new StringBuilder();
        for(int i=0;i<sessions.size();i++){
            if(i>0)saved.append('\n');
            BrowserTab tab=sessions.get(i);
            URI url=tab.pendingLink!=null?tab.pendingLink:tab.site;
            // Home is not a page to come back to: an unused tab opens fresh next time.
            if(url!=null&&!BrowserStart.home(url.toString())&&!tab.handoffBlocked&&!BrowserRules.googleVerification(url))saved.append(url.toASCIIString());
        }
        getPreferences(MODE_PRIVATE).edit().putString(SESSION_URLS,saved.toString())
                .putInt(SESSION_SELECTED,sessions.indexOf(active)).apply();
    }

    private void rememberVisit(WebView page,URI url){
        if(privateWindow()||BrowserRules.googleVerification(url))return;
        String title=page.getTitle();
        library().visit(url.toASCIIString(),title==null||title.contains(url.getHost()+"/")?"":title);
    }
    /** What was saved before the library existed moves over once. */
    private BrowserLibrary library(){
        BrowserLibrary library=BrowserLibrary.get(this);
        android.content.SharedPreferences preferences=getSharedPreferences(BOOKMARKS_PREF,MODE_PRIVATE);
        if(!privateWindow()&&!preferences.getBoolean("inLibrary",false)){
            library.adopt(BrowserBookmarks.decode(preferences.getString("pages","")),browserPages(VISITED_PAGES));
            preferences.edit().putBoolean("inLibrary",true).remove("pages").apply();
            getPreferences(MODE_PRIVATE).edit().remove(VISITED_PAGES).apply();
        }
        return library;
    }
    private static List<URI> uris(List<BrowserLibrary.Page> pages){
        List<URI> uris=new ArrayList<>();
        for(BrowserLibrary.Page page:pages){URI uri=page.uri();if(uri!=null)uris.add(uri);}
        return uris;
    }
    private BrowserPages pages(){
        library();
        return new BrowserPages(this,theme,new BrowserPages.Host(){
            @Override public void open(URI page){navigate(page,BrowserRules.typedGoogleSearch(page));}
            @Override public void openNew(URI page){if(sessions.size()<MAX_TABS)newTab();navigate(page);}
            @Override public void menu(){showPageActions();}
            @Override public void settings(){showBrowserSettings();}
            @Override public void notice(int message){hlsNotice(getString(message));}
            @Override public void changed(){updateStartPage();}
            @Override public void clear(boolean cookies,boolean cache,boolean tabs){
                if(cache){WebView any=web!=null?web:new WebView(BrowserActivity.this);any.clearCache(true);if(any!=web)any.destroy();}
                if(cookies){
                    android.webkit.WebStorage.getInstance().deleteAllData();
                    android.webkit.CookieManager jar=android.webkit.CookieManager.getInstance();
                    jar.removeAllCookies(removed->jar.flush());
                }
                if(tabs){
                    for(BrowserTab tab:sessions)destroyWeb(tab);
                    sessions.clear();closedTabs.clear();
                    active=new BrowserTab();sessions.add(active);web=null;
                    storeTabs();switchTab(active);
                }else if(cookies&&web!=null&&BrowserRules.browsingHttps(web.getUrl())!=null){beginNavigation(active);web.reload();}
            }
        });
    }

    private void updateAddressSuggestions(){
        if(addressSuggestions==null||address==null||active==null)return;
        addressSuggestions.removeAllViews();
        addressSuggestions.setVisibility(View.GONE);
        if(privateWindow()||!address.hasFocus()||showingQueue)return;
        String input=address.getText().toString().trim();
        String query=input.equals(tabAddress(active))?"":input.toLowerCase(java.util.Locale.ROOT);
        String edited=active.draft==null?"":active.draft.trim();
        if(edited.length()<=256){
            Button files=button(getString(R.string.navigation_search_device_files),
                    view->AnythingNavigation.search(this,edited));
            files.setTextColor(theme.glyphInk());
            files.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            files.setSingleLine();
            android.graphics.drawable.Drawable icon=getDrawable(R.drawable.ic_file_manager_outline);
            if(icon!=null){
                icon=icon.mutate();
                icon.setTint(theme.glyphInk());
                icon.setBounds(0,0,dp(18),dp(18));
                files.setCompoundDrawablesRelative(icon,null,null,null);
                files.setCompoundDrawablePadding(dp(8));
            }
            addressSuggestions.addView(files,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        java.util.LinkedHashMap<String,BrowserLibrary.Page> suggestions=new java.util.LinkedHashMap<>();
        for(URI pin:browserPages(PINNED_PAGES))if(pin.toASCIIString().toLowerCase(java.util.Locale.ROOT).contains(query))
            suggestions.put(pin.toASCIIString(),new BrowserLibrary.Page(pin.toASCIIString(),"",0,0,true));
        for(BrowserLibrary.Page page:library().suggest(query,8))suggestions.putIfAbsent(page.address,page);
        int shown=0;
        for(BrowserLibrary.Page page:suggestions.values()){
            URI url=page.uri();
            if(url==null||shown==5)continue;
            shown++;
            String plain=page.address.replaceFirst("^https://(www\\.)?","");
            android.text.SpannableStringBuilder label=new android.text.SpannableStringBuilder(page.title.isEmpty()?plain:page.title);
            if(!page.title.isEmpty()){
                int at=label.length();label.append("  ").append(page.site());
                label.setSpan(new android.text.style.ForegroundColorSpan(theme.muted),at,label.length(),0);
            }
            Button row=button("",v->navigate(url,BrowserRules.typedGoogleSearch(url)));
            row.setText(label);row.setContentDescription(page.name()+", "+plain);
            row.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);row.setPaddingRelative(dp(12),0,dp(12),0);
            row.setSingleLine();row.setEllipsize(TextUtils.TruncateAt.END);
            android.graphics.drawable.Drawable mark=page.bookmark?IconShape.of(this,theme,R.drawable.ic_bookmark,28):new BrowserStart.Letter(this,theme,page.site(),28);
            mark.setBounds(0,0,dp(28),dp(28));row.setCompoundDrawablesRelative(mark,null,null,null);row.setCompoundDrawablePadding(dp(10));
            addressSuggestions.addView(row,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(addressSuggestions.getChildCount()>0)addressSuggestions.setVisibility(View.VISIBLE);
    }

    private List<URI> browserPages(String key){
        return BrowserBookmarks.decode(getPreferences(MODE_PRIVATE).getString(key,""));
    }

    private void storePinnedPages(List<URI> pages){
        getPreferences(MODE_PRIVATE).edit().putString(PINNED_PAGES,BrowserBookmarks.encode(pages)).apply();
    }

    private void showPinnedSites(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_pinned_sites));
        addMenuBack(sheet,this::showPageActions);
        List<URI> pinned=browserPages(PINNED_PAGES);
        if(pinned.isEmpty())sheet.content.addView(sheet.text(getString(R.string.browser_interface_pinned_empty),14,theme.muted));
        for(URI site:pinned){
            LinearLayout row=new LinearLayout(this);
            Button open=button(site.getHost(),v->{sheet.dismiss();navigate(site);});
            open.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            row.addView(open,new LinearLayout.LayoutParams(0,dp(48),1));
            row.addView(iconButton(getString(R.string.browser_interface_unpin, site.getHost()),R.drawable.ic_close,false,v->{
                storePinnedPages(BrowserBookmarks.remove(browserPages(PINNED_PAGES),site));
                sheet.dismiss();showPinnedSites();
            }),new LinearLayout.LayoutParams(dp(48),dp(48)));
            sheet.content.addView(row);
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        sheet.show();
    }

    @SuppressWarnings("deprecation")
    private void createWebView(){
        if(privateWindow()&&(privateProfile==null||!privateProfile.isReady()))return;
        BrowserTab tab=active;
        try{
            BrowserPageAppearance appearance=browserPageAppearance();
            web=new WebView(appearance.webContext(this,theme.dark)){
                // Observers preserve WebView's native touch/click and link accessibility.
                @android.annotation.SuppressLint("ClickableViewAccessibility")
                @Override public boolean onTouchEvent(MotionEvent event){
                    fullscreenTouch(tab,this,event);
                    pageTouch(tab,this,event);
                    return super.onTouchEvent(event); // No native WebView click or accessibility action is consumed.
                }
                @Override public boolean onKeyUp(int code,KeyEvent event){
                    fullscreenKey(tab,this,code,event);
                    return super.onKeyUp(code,event);
                }
            };
            tab.view=web;
            WebView browserView=web;
            if(privateWindow()){
                // Set the profile before reading or configuring any WebView state.
                privateProfile.attach(web);
                web.setSaveFromParentEnabled(false);
            }
            appearance.configure(web,theme);
            WebSettings settings=web.getSettings();
            tab.mobileAgent=settings.getUserAgentString();
            tab.desktopAgent=BrowserDesktopSite.userAgent(tab.mobileAgent);
            tab.mobileWide=settings.getUseWideViewPort();tab.mobileOverview=settings.getLoadWithOverviewMode();
            if(tab.desktop&&tab.desktopAgent!=null)applySiteMode(tab,settings,true);
            else tab.desktop=false;
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setAllowFileAccessFromFileURLs(false);
            settings.setAllowUniversalAccessFromFileURLs(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(blockPopups);
            settings.setSupportZoom(true);
            // Use the system WebView's pinch behavior, not floating legacy zoom buttons.
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);
            settings.setGeolocationEnabled(false);
            settings.setMediaPlaybackRequiresUserGesture(true);
            settings.setJavaScriptEnabled(javaScriptEnabled);
            settings.setDomStorageEnabled(true);
            settings.setSafeBrowsingEnabled(true);
            if(privateWindow()){
                settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
                settings.setDisabledActionModeMenuItems(WebSettings.MENU_ITEM_SHARE
                        |WebSettings.MENU_ITEM_WEB_SEARCH|WebSettings.MENU_ITEM_PROCESS_TEXT);
            }else CookieManager.getInstance().setAcceptThirdPartyCookies(web,false);
            web.setWebViewClient(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1
                    ? new SafeBrowsingClient(tab) : new BrowserClient(tab));
            if(!privateWindow())installMediaCapture(tab,browserView);
            applyAdStyles(tab);
            if(!privateWindow())applyUserscripts(tab);
            web.setWebChromeClient(new WebChromeClient(){
                @Override public boolean onCreateWindow(WebView view,boolean dialog,boolean gesture,android.os.Message result){
                    if(!blockPopups||!gesture||!isActive(tab,view)||sessions.size()>=MAX_TABS)return false;
                    PageContext page=currentPage();
                    WebView.HitTestResult hit=view.getHitTestResult();
                    if(page==null||hit==null||hit.getType()!=WebView.HitTestResult.SRC_ANCHOR_TYPE)return false;
                    URI destination=BrowserRules.browsingHttps(hit.getExtra());
                    if(destination==null||blockAds&&adFilter.blocks(destination,page.page))return false;
                    main.post(()->{
                        if(page.stillCurrent()&&sessions.size()<MAX_TABS){
                            newTab();
                            navigate(destination);
                        }
                    });
                    return false; // The link opens in our own tab. WebView never creates its popup.
                }
                @Override public void onShowCustomView(View custom,CustomViewCallback callback){
                    showWebFullscreen(tab,browserView,custom,callback);
                }
                @Override public void onReceivedTitle(WebView view,String title){
                    if(!privateWindow()&&tab.view==view&&tab.site!=null&&!tab.handoffBlocked&&tab.site.toASCIIString().equals(view.getUrl()))library().title(view.getUrl(),title);
                }
                @Override public void onHideCustomView(){
                    if(fullscreen!=null&&fullscreen.page.tab==tab&&fullscreen.page.view==browserView
                            ||fullscreenConsent!=null&&fullscreenConsent.page.tab==tab&&fullscreenConsent.page.view==browserView)
                        leaveWebFullscreen(false,true);
                }
                @Override public void onProgressChanged(WebView v,int percent){
                    if(!isActive(tab,v))return;
                    progress.setProgress(percent);
                    progress.setVisibility(!showingQueue&&percent<100?View.VISIBLE:View.GONE);
                    if(percent<100)showControls();
                }
                @Override public void onPermissionRequest(PermissionRequest request){request.deny();}
                @Override public void onGeolocationPermissionsShowPrompt(String origin,GeolocationPermissions.Callback callback){
                    callback.invoke(origin,false,false);
                }
                @Override public boolean onShowFileChooser(WebView view,android.webkit.ValueCallback<Uri[]> reply,FileChooserParams p){
                    return chooseUpload(reply,p);
                }
            });
            web.setOnLongClickListener(v->onPageLongPress(tab,browserView));
            web.setOnScrollChangeListener((v,x,y,oldX,oldY)->{
                if(isActive(tab,browserView))scrollChrome.scrolled(oldY,y);
            });
            web.setDownloadListener((url,agent,disposition,mime,length)->{
                if(!isActive(tab,browserView)||showingQueue)return;
                if(!privateWindow()&&url!=null&&url.startsWith("blob:"))offerBlob(tab,url,disposition);
                else if(!privateWindow()&&url!=null&&url.startsWith("data:"))offerInlineFile(tab,url,disposition);
                else offer(url,disposition,mime,length,null,null,agent,currentPage(),
                        BrowserBlobDownload.isAttachment(disposition));
            });
            web.setVisibility(showingQueue?View.GONE:View.VISIBLE);
            body.addView(web,0,new FrameLayout.LayoutParams(-1,-1));
        }catch(RuntimeException unavailable){
            destroyWeb(tab);
            tabMessage(tab,getString(privateWindow()?R.string.browser_private_unavailable:R.string.browser_interface_webview_unavailable));
        }
    }

    private static URI allowedRequest(WebResourceRequest request,URI origin){
        return BrowserRules.browsingRequest(request.getUrl().toString(),request.isForMainFrame(),origin);
    }

    private void applyAdStyles(BrowserTab tab){
        if(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
            if(tab.adStyle!=null){tab.adStyle.remove();tab.adStyle=null;}
            if(blockAds&&tab.view!=null)try{
                tab.adStyle=WebViewCompat.addDocumentStartJavaScript(tab.view,adFilter.concealAdSlots(notificationOverlayFilter()),
                        Collections.singleton("*"));
            }catch(RuntimeException unsupported){/* Host filtering stays active. */}
        }
    }

    private void applyUserscripts(BrowserTab tab){
        if(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
            for(androidx.webkit.ScriptHandler handler:tab.userscriptHandlers)handler.remove();
            tab.userscriptHandlers.clear();
            if(javaScriptEnabled&&tab.view!=null)for(BrowserUserscripts.Entry entry:userscripts){
                if(entry.enabled)tab.userscriptHandlers.add(WebViewCompat.addDocumentStartJavaScript(tab.view,entry.source,
                        Collections.singleton(entry.origin)));
            }
        }
    }

    private String notificationOverlayScript;
    private String notificationOverlayFilter(){
        if(notificationOverlayScript!=null)return notificationOverlayScript;
        try(InputStream input=getAssets().open("browser-notification-lure.js")){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            byte[] buffer=new byte[4096];
            for(int count;(count=input.read(buffer))>0;)bytes.write(buffer,0,count);
            notificationOverlayScript=new String(bytes.toByteArray(),StandardCharsets.UTF_8);
        }catch(IOException unavailable){notificationOverlayScript="";}
        return notificationOverlayScript;
    }

    private void installMediaCapture(BrowserTab tab,WebView view){
        if(!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
                ||!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))return;
        // The bridge only accepts observations, with public HTTPS and observed-request checks.
        Set<String> origins=Collections.singleton("*");
        try(InputStream input=getAssets().open("browser-media-capture.js")){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            byte[] chunk=new byte[4096];
            for(int count;(count=input.read(chunk))!=-1;)bytes.write(chunk,0,count);
            WebViewCompat.addWebMessageListener(view,"AnythingMediaCapture",origins,
                    (sender,message,origin,isMainFrame,frame)->{
                        if(isDestroyed()||tab.view!=sender||tab.mediaToken==null||origin==null
                                ||message.getType()!=WebMessageCompat.TYPE_STRING
                                ||BrowserRules.browsingHttps(origin.toString())==null)return;
                        String raw=message.getData();
                        if("ready".equals(raw)){frame.postMessage(tab.mediaToken);return;}
                        if(!captureMedia&&!isMainFrame||raw==null
                                ||raw.length()>BrowserMediaEvidence.MAX_BODY_BYTES*2
                                ||!tab.mediaInspectionSlots.tryAcquire())return;
                        long generation=tab.mediaGeneration;
                        String token=tab.mediaToken;
                        URI sourceOrigin=URI.create(origin.toString());
                        mediaWorker.execute(()->{
                            try{
                                JSONObject record=new JSONObject(raw);
                                if(!token.equals(record.optString("documentToken")))return;
                                if(record.optBoolean("inlineFile")){
                                    if(isMainFrame)main.post(()->receiveInlineBlob(sender,generation,sourceOrigin,record));
                                    return;
                                }
                                if(record.has("workerLink")){
                                    if(isMainFrame)main.post(()->receiveWorkerLink(sender,generation,sourceOrigin,record));
                                    return;
                                }
                                if(record.has("workerFile")){
                                    if(isMainFrame)main.post(()->receiveWorkerFile(sender,generation,sourceOrigin,record));
                                    return;
                                }
                                if(record.has("blobJob")){
                                    if(isMainFrame)main.post(()->{
                                        BrowserBlobDownload current=blobDownload;
                                        if(current!=null&&tab.view==sender&&active==tab&&tab.mediaGeneration==generation)
                                            current.receive(record.optString("blobJob"),record.optInt("blobOffset",-1),
                                                    record.optString("blobData"));
                                    });
                                    return;
                                }
                                if(!captureMedia)return;
                                if(record.optBoolean("playing",false)){
                                    tab.mediaEvidence.setActiveFrame(generation,frame,sourceOrigin,record.optInt("seconds"));
                                    tab.mediaEvidence.preferBlobPlaylist(generation,frame,
                                            BrowserRules.https(record.optString("blobPlaylist")));
                                    URI directUrl=BrowserDownloadProtocol.capturedAddress(
                                            BrowserRules.https(record.optString("directUrl")));
                                    if(directUrl!=null){
                                        int height=record.optInt("videoHeight"),seconds=record.optInt("seconds");
                                        boolean audio=record.optBoolean("audio");
                                        if(!audio)tab.mediaEvidence.observeDirectPlayback(generation,frame,directUrl,height,seconds,
                                                record.optBoolean("mp4Response"));
                                        main.postDelayed(()->probeDirectPlayback(tab,sender,generation,frame,sourceOrigin,
                                                directUrl,height,seconds,audio),180);
                                    }
                                }else if(record.has("playlistHint")){
                                    URI hint=BrowserRules.https(record.optString("playlistHint"));
                                    if(BrowserHlsPlan.capturedAddress(hint)!=null)
                                        main.postDelayed(()->probeObservedPlaylist(tab,sender,generation,frame,sourceOrigin,hint),400);
                                    return;
                                }else{
                                    URI request=BrowserRules.https(record.optString("requestUrl"));
                                    URI response=BrowserRules.https(record.optString("responseUrl"));
                                    if(response==null||request==null) return;
                                    if(!response.equals(request)&&(!response.getRawAuthority().equals(request.getRawAuthority())
                                            ||blockAds&&adFilter.blocks(response,tab.navigationOrigin)))return;
                                    if(!tab.mediaEvidence.observeFrameResponse(generation,frame,request,response,
                                            record.optInt("status"),record.optString("mime"),
                                            record.isNull("text")?null:record.optString("text"),sourceOrigin))return;
                                }
                                main.post(()->{
                                    if(tab.view==sender&&tab.mediaGeneration==generation&&active==tab)
                                        refreshCapturedMedia();
                                });
                            }catch(org.json.JSONException malformed){
                                // Page messages are untrusted.
                            }finally{tab.mediaInspectionSlots.release();}
                        });
                    });
            if(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
                WebViewCompat.addDocumentStartJavaScript(view,new String(bytes.toByteArray(),StandardCharsets.UTF_8),origins);
                tab.mediaCaptureEnabled=true;
            }
        }catch(IOException|RuntimeException unavailable){
            WebViewCompat.removeWebMessageListener(view,"AnythingMediaCapture");
        }
    }

    private void probeDirectPlayback(BrowserTab tab,WebView view,long generation,Object frame,URI origin,
            URI address,int height,int seconds,boolean audio){
        if(!captureMedia||tab.view!=view||tab.mediaGeneration!=generation||isDestroyed()
                ||!audio&&(height<1||height>8192)||!tab.mediaEvidence.beginDirectProbe(generation,address))return;
        BrowserDownloadProtocol.PlaybackContext context=new BrowserDownloadProtocol.PlaybackContext(origin,
                view.getSettings().getUserAgentString(),tab.mediaEvidence.observedReferer(generation,address));
        mediaProbeWorker.execute(()->{
            BrowserDownloadProtocol.Gate gate=()->{
                if(!captureMedia||tab.view!=view||tab.mediaGeneration!=generation||Thread.currentThread().isInterrupted())
                    throw new java.io.InterruptedIOException();
            };
            try{
                BrowserDownloadProtocol.Head response=readMediaHead(address,context,gate,true);
                String mime=BrowserDownloadProtocol.mediaMime(response.get("content-type"));
                if(!mime.startsWith(audio?"audio/":"video/"))return;
                long size=response.status==206?BrowserDownloadProtocol.mediaRangeLength(response,false)
                        :BrowserDownloadProtocol.mediaLength(response,false);
                if(size>0&&size<=BrowserDownloadProtocol.MAX_CAPTURED_BYTES
                        &&tab.mediaEvidence.recordDirectProbe(generation,frame,address,origin,height,seconds,mime,size)){
                    main.post(()->{if(isActive(tab,view)&&tab.mediaGeneration==generation)refreshCapturedMedia();});
                }
            }catch(IOException|RuntimeException unavailable){/* Playback is independent of file inspection. */}
        });
    }

    private void probeObservedPlaylist(BrowserTab tab,WebView view,long generation,Object frame,URI origin,URI address){
        if(!captureMedia||tab.view!=view||tab.mediaGeneration!=generation||isDestroyed()
                ||!tab.mediaEvidence.beginPlaylistProbe(generation,frame,address))return;
        BrowserDownloadProtocol.PlaybackContext context=new BrowserDownloadProtocol.PlaybackContext(origin,
                view.getSettings().getUserAgentString());
        mediaProbeWorker.execute(()->{
            try{
                BrowserDownloadProtocol.Gate gate=()->{
                    if(Thread.currentThread().isInterrupted()||!tab.mediaEvidence.isActiveFrame(generation,frame))
                        throw new java.io.InterruptedIOException();
                };
                BrowserHlsTransfer.PlaylistBody result=BrowserHlsTransfer.probePlaylist(address,
                        BrowserHlsTransfer.publicClient(socket->{},context),gate);
                String text=new String(result.bytes,StandardCharsets.UTF_8);
                if(tab.mediaEvidence.observeResponse(generation,frame,address,result.address,200,"application/vnd.apple.mpegurl",text,origin)){
                    main.post(()->{
                        if(tab.view==view&&tab.mediaGeneration==generation&&active==tab)refreshCapturedMedia();
                    });
                }
            }catch(IOException|RuntimeException unavailable){
                // A public probe is optional when WebView cannot expose the response.
            }
        });
    }

    private void verifyObservedPlaylist(BrowserTab tab,WebView view,long generation,URI origin,URI address){
        if(!captureMedia||!foreground||!isActive(tab,view)||tab.mediaGeneration!=generation
                ||!tab.mediaEvidence.beginObservedPlaylistProbe(generation,address))return;
        BrowserDownloadProtocol.PlaybackContext playback=new BrowserDownloadProtocol.PlaybackContext(origin,
                view.getSettings().getUserAgentString());
        mediaProbeWorker.execute(()->{
            try{
                BrowserDownloadProtocol.Gate gate=()->{
                    if(!captureMedia||tab.view!=view||tab.mediaGeneration!=generation||Thread.currentThread().isInterrupted())
                        throw new java.io.InterruptedIOException();
                };
                BrowserHlsTransfer.PlaylistBody response=BrowserHlsTransfer.probePlaylist(address,
                        BrowserHlsTransfer.publicClient(socket->{},playback),gate);
                if(tab.mediaEvidence.addReviewedPlaylist(generation,address,response.address,
                        new String(response.bytes,StandardCharsets.UTF_8),origin)){
                    main.post(()->{if(isActive(tab,view)&&tab.mediaGeneration==generation)refreshCapturedMedia();});
                }
            }catch(IOException|RuntimeException rejected){/* Playback keeps ownership of its request. */}
        });
    }

    private void queuePlaylistObservation(BrowserTab tab,WebView view,long generation,URI url,URI referringPage){
        if(!captureMedia||url.getRawPath()==null||!url.getRawPath().toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8")
                ||BrowserHlsPlan.capturedAddress(url)==null)return;
        main.postDelayed(()->verifyObservedPlaylist(tab,view,generation,referringPage,url),200);
    }

    private void resetMediaCapture(BrowserTab tab){
        if(active==tab&&(blobDownload!=null||workerFileReview!=null)&&approval!=null)approval.dismiss();
        tab.mediaGeneration=tab.mediaEvidence.beginNavigation();
        tab.mediaToken=UUID.randomUUID().toString();
        if(active==tab)refreshCapturedMedia();
    }

    private void refreshCapturedMedia(){
        if(tabsButton!=null){
            tabsButton.setText(java.text.NumberFormat.getIntegerInstance().format(sessions.size()));
            tabsButton.setContentDescription(getString(R.string.browser_interface_tabs_count, sessions.size()));
        }
        if(capturedMedia==null)return;
        int count=!captureMedia||active==null||active.site==null||showingQueue?0:
                bestFirst(active).size();
        boolean arrived=count>0&&capturedMedia.getVisibility()!=View.VISIBLE;
        capturedMedia.setVisibility(count==0?View.GONE:View.VISIBLE);
        if(count==0)return;
        if(arrived&&android.animation.ValueAnimator.areAnimatorsEnabled()){
            capturedMedia.setScaleX(.4f);capturedMedia.setScaleY(.4f);
            capturedMedia.animate().scaleX(1).scaleY(1).setDuration(420).setInterpolator(new android.view.animation.OvershootInterpolator(2.4f));
        }
        capturedMedia.setText(String.valueOf(count));
        capturedMedia.setMinWidth(dp(54));capturedMedia.setMinimumWidth(dp(54));
        capturedMedia.setPaddingRelative(dp(10),0,dp(10),0);
        capturedMedia.setContentDescription(getResources().getQuantityString(R.plurals.browser_captured_media,count,count));
    }

    private boolean isActive(BrowserTab tab,WebView view){
        return active==tab&&web==view&&tab.view==view;
    }

    private boolean allowWebFullscreen(PageContext page){
        return fullscreen==null&&hasWindowFocus()&&!chromeSheetShowing()&&findPage==null&&!address.hasFocus()
                &&reviewablePage(page);
    }

    private void fullscreenTouch(BrowserTab tab,WebView view,MotionEvent event){
        if(!isActive(tab,view))return;
        InputDevice device=event.getDevice();
        int obscured=MotionEvent.FLAG_WINDOW_IS_OBSCURED;
        if(Build.VERSION.SDK_INT>=29)obscured|=MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED;
        if(device==null||device.isVirtual()||device.getId()<=0||event.getPointerCount()!=1
                ||(event.getFlags()&obscured)!=0
                ||!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)&&!event.isFromSource(InputDevice.SOURCE_STYLUS)){
            fullscreenGesture.cancel();return;
        }
        int tool=event.getToolType(0);
        if(tool!=MotionEvent.TOOL_TYPE_FINGER&&tool!=MotionEvent.TOOL_TYPE_STYLUS){
            fullscreenGesture.cancel();return;
        }
        switch(event.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                PageContext page=currentPage();
                fullscreenGesture.down(allowWebFullscreen(page)?page:null,device.getId(),
                        event.getX(),event.getY(),event.getEventTime());
                break;
            case MotionEvent.ACTION_MOVE:fullscreenGesture.move(device.getId(),event.getX(),event.getY());break;
            case MotionEvent.ACTION_UP:fullscreenGesture.up(device.getId(),event.getX(),event.getY(),event.getEventTime());break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:fullscreenGesture.cancel();break;
            default:break;
        }
    }

    private void fullscreenKey(BrowserTab tab,WebView view,int code,KeyEvent event){
        if(!isActive(tab,view))return;
        fullscreenGesture.cancel();
        InputDevice device=event.getDevice();
        if(device==null||device.isVirtual()||device.getId()<=0||event.isCanceled()||event.getRepeatCount()!=0
                ||!event.hasNoModifiers()||!event.isFromSource(InputDevice.SOURCE_KEYBOARD)
                ||(code!=KeyEvent.KEYCODE_ENTER&&code!=KeyEvent.KEYCODE_NUMPAD_ENTER&&code!=KeyEvent.KEYCODE_SPACE
                   &&code!=KeyEvent.KEYCODE_DPAD_CENTER))return;
        PageContext page=currentPage();
        if(allowWebFullscreen(page))fullscreenGesture.key(page,event.getEventTime());
    }

    private final class FullscreenSession {
        final PageContext page;
        final View custom, previousFocus=getCurrentFocus();
        final int accessibility=root.getImportantForAccessibility(),focusability=root.getDescendantFocusability();
        final int scrollX,scrollY;
        final boolean ownedStatusFlag=(getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_FULLSCREEN)==0;
        final WebChromeClient.CustomViewCallback callback;
        final LinearLayout overlay=new LinearLayout(BrowserActivity.this);
        final FrameLayout media=new FrameLayout(BrowserActivity.this);
        FullscreenSession(PageContext page,View custom,WebChromeClient.CustomViewCallback callback){
            this.page=page;this.custom=custom;this.callback=callback;
            scrollX=page.view.getScrollX();scrollY=page.view.getScrollY();
        }
    }

    private void showWebFullscreen(BrowserTab tab,WebView view,View custom,WebChromeClient.CustomViewCallback callback){
        if(callback==null||finishedFullscreenCallbacks.contains(callback)
                ||fullscreen!=null&&fullscreen.callback==callback
                ||fullscreenConsent!=null&&fullscreenConsent.callback==callback)return;
        if(!isActive(tab,view)||custom==null||custom.getParent()!=null){finishCustomCallback(callback,true);return;}
        long now=SystemClock.uptimeMillis();
        PageContext physical=fullscreenGesture.take(now);
        if(allowWebFullscreen(physical)&&physical.tab==tab&&physical.view==view){
            clearFullscreenArm();
            attachWebFullscreen(physical,custom,callback);
            return;
        }
        PageContext assisted=fullscreenAssist.take(now);
        clearFullscreenArm();
        if(!allowWebFullscreen(assisted)||assisted.tab!=tab||assisted.view!=view){
            finishCustomCallback(callback,true);return;
        }
        // An explicit app gesture authorizes this one review, not entry. A webpage cannot arm it.
        reviewFullscreenRequest(assisted,custom,callback);
    }

    private void attachWebFullscreen(PageContext page,View custom,WebChromeClient.CustomViewCallback callback){
        FullscreenSession opening=new FullscreenSession(page,custom,callback);
        fullscreen=opening;
        if(pointer!=null)pointer.fullscreenChanged();
        try{
            opening.overlay.setOrientation(LinearLayout.VERTICAL);
            opening.overlay.setBackgroundColor(Color.BLACK);
            opening.overlay.setClickable(true);
            opening.overlay.setFocusableInTouchMode(true);
            LinearLayout header=new LinearLayout(this);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setBackgroundColor(theme.chrome);
            header.setPaddingRelative(dp(12),0,dp(4),0);
            TextView origin=label(fullscreenOrigin(page),theme.ink,13);
            origin.setSingleLine();origin.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            header.addView(origin,new LinearLayout.LayoutParams(0,-2,1));
            ImageButton exit=iconButton(getString(R.string.browser_fullscreen_exit),R.drawable.ic_preview_exit_focus,false,v->leaveWebFullscreen(true,true));
            barIcon(exit,R.drawable.ic_preview_exit_focus);exit.setFocusableInTouchMode(true);
            header.addView(exit,new LinearLayout.LayoutParams(dp(48),dp(48)));
            opening.overlay.addView(header,new LinearLayout.LayoutParams(-1,dp(48)));
            opening.media.setBackgroundColor(Color.BLACK);
            opening.media.addView(custom,new FrameLayout.LayoutParams(-1,-1));
            opening.overlay.addView(opening.media,new LinearLayout.LayoutParams(-1,0,1));
            root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            viewport.addView(opening.overlay,new FrameLayout.LayoutParams(-1,-1));
            if(opening.ownedStatusFlag)getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
            // Keep the system navigation bar and native origin/exit strip available at all times.
            exit.requestFocus();
            refreshBrowserBack();
        }catch(RuntimeException unavailable){leaveWebFullscreen(true,true);}
    }

    private String fullscreenOrigin(PageContext page){
        String host=page.page.getHost()+(page.page.getPort()>0&&page.page.getPort()!=443?":"+page.page.getPort():"");
        return getString(R.string.browser_fullscreen_origin,host);
    }

    private void createFullscreenAssistHint(){
        fullscreenAssistHint=new LinearLayout(this);
        fullscreenAssistHint.setBackgroundColor(theme.chrome);
        fullscreenAssistHint.setGravity(Gravity.CENTER_VERTICAL);
        fullscreenAssistHint.setPaddingRelative(dp(12),0,dp(4),0);
        TextView help=fullscreenAssistMessage=label("",theme.ink,13);
        help.setPaddingRelative(0,dp(6),dp(4),dp(6));
        help.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        fullscreenAssistHint.addView(help,new LinearLayout.LayoutParams(0,-2,1));
        ImageButton cancel=iconButton(getString(R.string.browser_fullscreen_assist_cancel),R.drawable.ic_close,false,
                v->clearFullscreenArm());
        fullscreenAssistHint.addView(cancel,new LinearLayout.LayoutParams(dp(48),dp(48)));
        fullscreenAssistHint.setVisibility(View.GONE);
        root.addView(fullscreenAssistHint,new LinearLayout.LayoutParams(-1,-2));
    }

    private void armFullscreenAssistance(PageContext page){
        if(!reviewablePage(page)||fullscreen!=null||fullscreenConsent!=null)return;
        closeFind();leaveAddress();showControls();
        clearFullscreenArm();
        fullscreenGesture.cancel();
        fullscreenAssist.arm(page,SystemClock.uptimeMillis());
        fullscreenAssistHint.setVisibility(View.VISIBLE);
        fullscreenAssistMessage.setText(R.string.browser_fullscreen_assist_hint);
        main.postDelayed(fullscreenArmTimeout,BrowserFullscreenAssistance.ARM_MILLIS);
        refreshBrowserBack();
    }

    private void clearFullscreenArm(){
        fullscreenAssist.clear();
        main.removeCallbacks(fullscreenArmTimeout);
        if(fullscreenAssistHint!=null&&fullscreenAssistHint.getVisibility()==View.VISIBLE){
            fullscreenAssistHint.setVisibility(View.GONE);
            fullscreenAssistMessage.setText("");
            refreshBrowserBack();
        }
    }

    private final class FullscreenConsent {
        final PageContext page;
        final View custom;
        final WebChromeClient.CustomViewCallback callback;
        final long started=SystemClock.uptimeMillis();
        final AppSheet sheet=new AppSheet(BrowserActivity.this,getString(R.string.browser_fullscreen_review_title));
        final Runnable timeout=()->{if(fullscreenConsent==this)clearFullscreenConsent(true);};
        boolean accepted;
        FullscreenConsent(PageContext page,View custom,WebChromeClient.CustomViewCallback callback){
            this.page=page;this.custom=custom;this.callback=callback;
        }
    }

    private void reviewFullscreenRequest(PageContext page,View custom,WebChromeClient.CustomViewCallback callback){
        FullscreenConsent request=new FullscreenConsent(page,custom,callback);
        fullscreenConsent=request;
        request.sheet.content.addView(request.sheet.text(fullscreenOrigin(page),15,theme.ink));
        request.sheet.content.addView(request.sheet.text(getString(R.string.browser_fullscreen_review_text),14,theme.muted));
        request.sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        Button allow=request.sheet.action(getString(R.string.browser_fullscreen_review_allow),true,false,null);
        allow.setOnClickListener(v->{
            if(fullscreenConsent!=request||request.accepted)return;
            request.accepted=true;
            request.sheet.dismiss();
            main.post(()->completeFullscreenConsent(request));
        });
        request.sheet.setOnDismissListener(d->{
            if(fullscreenConsent==request&&!request.accepted)clearFullscreenConsent(true);
        });
        main.postDelayed(request.timeout,BrowserFullscreenAssistance.REVIEW_MILLIS);
        try{request.sheet.show();refreshBrowserBack();}
        catch(RuntimeException unavailable){clearFullscreenConsent(true);}
    }

    private void completeFullscreenConsent(FullscreenConsent request){
        if(fullscreenConsent!=request||!request.accepted)return;
        if(SystemClock.uptimeMillis()-request.started>=BrowserFullscreenAssistance.REVIEW_MILLIS
                ||!reviewablePage(request.page)||request.custom.getParent()!=null
                ||finishedFullscreenCallbacks.contains(request.callback)){
            clearFullscreenConsent(true);return;
        }
        // Dismissing the native Dialog is asynchronous. Wait for the Activity's own window.
        if(!hasWindowFocus())return;
        fullscreenConsent=null;
        main.removeCallbacks(request.timeout);
        if(!allowWebFullscreen(request.page)){
            finishCustomCallback(request.callback,true);refreshBrowserBack();return;
        }
        attachWebFullscreen(request.page,request.custom,request.callback);
    }

    private void clearFullscreenConsent(boolean requestExit){
        FullscreenConsent old=fullscreenConsent;
        if(old==null)return;
        fullscreenConsent=null;
        main.removeCallbacks(old.timeout);
        if(old.sheet.isShowing())old.sheet.dismiss();
        finishCustomCallback(old.callback,requestExit);
        refreshBrowserBack();
    }

    private void finishCustomCallback(WebChromeClient.CustomViewCallback callback,boolean requestExit){
        if(!finishedFullscreenCallbacks.add(callback)||!requestExit)return;
        try{callback.onCustomViewHidden();}
        catch(RuntimeException rendererGone){/* Chrome may already have lost the renderer. */}
    }

    private void leaveWebFullscreen(boolean requestExit,boolean restore){
        if(fullscreenGesture!=null)fullscreenGesture.cancel();
        clearFullscreenArm();
        clearFullscreenConsent(requestExit);
        FullscreenSession closing=fullscreen;
        if(closing==null)return;
        fullscreen=null; // Clear ownership before Chromium can synchronously call onHideCustomView.
        if(pointer!=null){pointer.fullscreenChanged();pointer.place(body);}
        if(closing.custom.getParent()==closing.media)closing.media.removeView(closing.custom);
        if(closing.overlay.getParent()==viewport)viewport.removeView(closing.overlay);
        root.setImportantForAccessibility(closing.accessibility);
        root.setDescendantFocusability(closing.focusability);
        if(closing.ownedStatusFlag)getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        finishCustomCallback(closing.callback,requestExit);
        refreshBrowserBack();
        if(restore&&closing.page.stillCurrent()){
            if(closing.previousFocus!=null&&closing.previousFocus.isShown())closing.previousFocus.requestFocus();
            else closing.page.view.requestFocus();
            closing.page.view.postOnAnimation(()->{
                if(fullscreen==null&&closing.page.stillCurrent())
                    closing.page.view.scrollTo(closing.scrollX,closing.scrollY);
            });
        }
    }

    private void pageTouch(BrowserTab tab,WebView view,MotionEvent event){
        if(!isActive(tab,view))return;
        trackPullRefresh(tab,view,event);
        switch(event.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                if(autoChromeAllowed())scrollChrome.begin(event.getX(),event.getY());
                else scrollChrome.cancel();
                break;
            case MotionEvent.ACTION_MOVE:
                if(event.getPointerCount()==1)scrollChrome.move(event.getX(),event.getY());
                else scrollChrome.cancel();
                break;
            case MotionEvent.ACTION_UP:
                BrowserScrollChrome.Change change=scrollChrome.finish(controlsHidden,view.getScrollY());
                if(change!=BrowserScrollChrome.Change.NONE){
                    long navigation=tab.navigationGeneration;
                    view.postOnAnimation(()->{
                        if(isActive(tab,view)&&tab.navigationGeneration==navigation&&autoChromeAllowed()){
                            if(change==BrowserScrollChrome.Change.HIDE)hideControls();
                            else showControls();
                        }
                    });
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL: scrollChrome.cancel();break;
        }
    }

    private void trackPullRefresh(BrowserTab tab,WebView view,MotionEvent event){
        switch(event.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                pullTracking=view.getScrollY()==0&&tab.site!=null&&foreground&&!showingQueue
                        &&fullscreen==null&&!fullscreenAssistShown()&&!address.hasFocus()
                        &&findPage==null&&!chromeSheetShowing()&&view.getProgress()==100
                        &&(accessibility==null||!accessibility.isTouchExplorationEnabled());
                pullArmed=false;
                pullStartX=event.getX();pullStartY=event.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                if(!pullTracking)break;
                float horizontal=Math.abs(event.getX()-pullStartX);
                float vertical=event.getY()-pullStartY;
                if(view.getScrollY()>dp(2)||vertical<-dp(12)||horizontal>dp(48)&&horizontal>vertical){
                    pullTracking=false;pullArmed=false;
                }else pullArmed=vertical>=dp(88)&&vertical>horizontal*1.5f;
                break;
            case MotionEvent.ACTION_UP:
                if(pullTracking&&pullArmed&&view.getScrollY()==0){
                    long navigation=tab.navigationGeneration;
                    view.post(()->{
                        if(isActive(tab,view)&&tab.navigationGeneration==navigation&&foreground
                                &&tab.site!=null&&!showingQueue&&fullscreen==null&&!chromeSheetShowing()){
                            beginNavigation(tab);view.reload();
                        }
                    });
                }
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                pullTracking=false;pullArmed=false;
                break;
            default: break;
        }
    }

    private boolean autoChromeAllowed(){
        return fullscreen==null&&!fullscreenAssistShown()&&foreground&&!keepControlsVisible&&!showingQueue&&!addressChrome.hasFocus()
                &&(accessibility==null||!accessibility.isTouchExplorationEnabled())
                &&findPage==null&&!chromeSheetShowing()&&active!=null&&active.site!=null&&web!=null
                &&progress.getVisibility()!=View.VISIBLE&&notice.getVisibility()!=View.VISIBLE;
    }

    private boolean fullscreenAssistShown(){
        return fullscreenAssistHint!=null&&fullscreenAssistHint.getVisibility()==View.VISIBLE;
    }

    private void hideControls(){
        if(controlsHidden||!autoChromeAllowed())return;
        URI site=active.site;
        String host=site.getHost()+(site.getPort()>0&&site.getPort()!=443?":"+site.getPort():"");
        if(host.isEmpty())return;
        controlsHidden=true;
        revealChrome.setText(getString(R.string.browser_reveal_controls,host));
        revealChrome.setContentDescription(getString(R.string.browser_reveal_controls_accessibility,host));
        addressChrome.setVisibility(View.GONE);
        revealChrome.setVisibility(View.VISIBLE);
    }

    private void showControls(){
        if(scrollChrome!=null)scrollChrome.cancel();
        if(!controlsHidden)return;
        controlsHidden=false;
        revealChrome.setVisibility(View.GONE);
        addressChrome.setVisibility(View.VISIBLE);
    }

    private List<BrowserMediaEvidence.Row> reviewableMedia(BrowserTab tab){
        List<BrowserMediaEvidence.Row> rows=new ArrayList<>(tab.mediaEvidence.reviewRows(tab.mediaGeneration));
        boolean dashAvailable=BrowserDashExportSheet.available(this);
        rows.removeIf(row->row.kind==BrowserMediaEvidence.Kind.DASH
                &&(!dashAvailable||!row.address.equals(BrowserDashPlan.candidate(row.address.toASCIIString()))));
        return rows;
    }

    private class BrowserClient extends WebViewClient {
        final BrowserTab tab;
        BrowserClient(BrowserTab tab){this.tab=tab;}
        @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
            URI url=allowedRequest(request,tab.navigationOrigin);
            if(url!=null){
                if(request.isForMainFrame()&&tab.view==view){
                    if(blockAds&&tab.site!=null&&adFilter.blocks(url,tab.site))return true;
                    if(reviewScriptedRedirects&&tab.site!=null&&!request.isRedirect()&&!request.hasGesture()
                            &&!BrowserRules.relatedSite(tab.site,url)){
                        tab.blockedRedirect=url;
                        return true;
                    }
                    if(isActive(tab,view))leaveWebFullscreen(true,false);
                    tab.navigationOrigin=url;
                }
                return false;
            }
            if(!privateWindow()&&request.isForMainFrame()&&isActive(tab,view)){
                String scheme=request.getUrl().getScheme();
                if("tel".equals(scheme)||"mailto".equals(scheme)||"market".equals(scheme)){
                    PageContext page=currentPage();
                    if(!blockAppLaunches&&request.hasGesture()&&page!=null&&!chromeSheetShowing())
                        reviewAppLaunch(page,request.getUrl());
                    else if(request.hasGesture()&&!blockPopups)hlsNotice(getString(R.string.browser_interface_app_launch_blocked));
                }else if(tab.site==null)blockHandoff(tab,getString(R.string.browser_interface_public_https));
            }
            return true;
        }
        @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest req){
            URI address=allowedRequest(req,tab.navigationOrigin);
            if(address!=null&&(req.isForMainFrame()||!blockAds||!adFilter.blocks(address,tab.navigationOrigin))){
                if(!privateWindow()&&tab.view==view&&!req.isForMainFrame()&&"GET".equals(req.getMethod())){
                    URI initiator=null;
                    boolean media=false;
                    for(java.util.Map.Entry<String,String> header:req.getRequestHeaders().entrySet()){
                        if(header.getKey().equalsIgnoreCase("Referer")){
                            initiator=BrowserRules.browsingHttps(header.getValue());
                        }
                        if(header.getKey().equalsIgnoreCase("Range")
                                ||header.getKey().equalsIgnoreCase("Sec-Fetch-Dest")
                                &&("audio".equals(header.getValue())||"video".equals(header.getValue())))media=true;
                    }
                    long generation=tab.mediaGeneration;
                    tab.mediaEvidence.rememberAllowedGet(generation,address,initiator);
                    if(media)tab.mediaEvidence.rememberMediaGet(generation,address);
                    queuePlaylistObservation(tab,view,generation,address,initiator==null?tab.navigationOrigin:initiator);
                }
                return null;
            }
            return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
        }
        @Override public void onLoadResource(WebView view,String raw){
            if(!captureMedia||!isActive(tab,view)||raw==null)return;
            URI url=BrowserRules.browsingRequest(raw,false,tab.navigationOrigin);
            if(url==null||!url.getRawPath().toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8"))return;
            long generation=tab.mediaGeneration;
            tab.mediaEvidence.rememberAllowedGet(generation,url);
            queuePlaylistObservation(tab,view,generation,url,tab.navigationOrigin);
        }
        @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap favicon){
            if(tab.view!=view)return;
            if(isActive(tab,view)){closeHlsReview();leaveWebFullscreen(true,false);}
            tab.navigationGeneration++;
            if(!tab.mediaNavigationPrepared)resetMediaCapture(tab);
            tab.mediaNavigationPrepared=false;
            URI target=BrowserRules.browsingHttps(url);
            if(target==null){view.stopLoading();blockHandoff(tab,getString(R.string.browser_interface_address_blocked));return;}
            if(!url.equals(tab.loadedAddress))tab.handoffBlocked=false;
            if(!BrowserRules.typedGoogleSearch(target)&&!BrowserRules.googleVerification(target))tab.submittedGoogleSearch=null;
            tab.navigationOrigin=target;tab.site=null;tab.loadedAddress=url;
            if(isActive(tab,view)){closeFind();showControls();updateAddress(url);}
        }
        @Override public void onPageCommitVisible(WebView view,String url){
            if(tab.view!=view)return;
            URI current=BrowserRules.browsingHttps(url);
            if(current==null){view.stopLoading();return;}
            tab.navigationOrigin=current;tab.site=current;tab.loadedAddress=url;
            browserPageAppearance().paper(view);
            if(isActive(tab,view))revealPage();
            if(!tab.handoffBlocked&&!BrowserStart.home(current.toString()))rememberVisit(view,current);
            storeTabs();
            if(BrowserRules.googleVerification(current)){
                boolean retry=!tab.handoffBlocked&&BrowserRules.typedGoogleSearch(tab.submittedGoogleSearch);
                tabMessage(tab,retry?getString(R.string.browser_interface_google_verify_browser)
                        :getString(R.string.browser_interface_google_verify));
            }else tabMessage(tab,"");
            if(isActive(tab,view)){updateAddress(url);refreshBrowserBack();refreshCapturedMedia();}
        }
        @Override public void onReceivedSslError(WebView view,SslErrorHandler action,SslError error){
            action.cancel();
            if(tab.view==view)blockHandoff(tab,getString(R.string.browser_interface_tls_failed));
        }
        @Override public void onReceivedHttpAuthRequest(WebView view,HttpAuthHandler handler,String host,String realm){
            handler.cancel();
            if(tab.view==view)blockHandoff(tab,getString(R.string.browser_interface_network_signin));
        }
        @Override public void onReceivedError(WebView view,WebResourceRequest req,WebResourceError error){
            if(req.isForMainFrame()&&tab.view==view){
                blockHandoff(tab,getString(R.string.browser_interface_page_load_failed));
                // Offline, the start page is more use than an error in place of Google.
                if(!BrowserStart.home(tab.loadedAddress)&&isActive(tab,view))revealPage();
            }
        }
        @Override public void onReceivedHttpError(WebView view,WebResourceRequest req,WebResourceResponse response){
            if(req.isForMainFrame()&&tab.view==view){
                if(isActive(tab,view)){closeHlsReview();leaveWebFullscreen(true,false);}
                // Google may render its interactive verification page with a 429 response.
                if(response.getStatusCode()!=429||!BrowserRules.googleVerification(BrowserRules.browsingHttps(req.getUrl().toString())))
                    tab.handoffBlocked=true;
            }
        }
        @Override public void doUpdateVisitedHistory(WebView view,String url,boolean reload){
            if(tab.view!=view)return;
            URI tracked=BrowserRules.browsingHttps(url);
            if(tracked!=null&&url.equals(view.getUrl())){
                if(!url.equals(tab.loadedAddress)){
                    tab.navigationGeneration++;
                    if(isActive(tab,view)){closeHlsReview();leaveWebFullscreen(true,false);closeFind();}
                }
                tab.loadedAddress=url;
                if(tab.site!=null&&tab.site.getHost().equalsIgnoreCase(tracked.getHost())
                        &&tab.site.getPort()==tracked.getPort()){
                    tab.site=tracked;
                    if(!reload&&!tab.handoffBlocked)rememberVisit(view,tracked);
                    storeTabs();
                }
                if(isActive(tab,view))updateAddress(url);
            }
            if(isActive(tab,view))refreshBrowserBack();
        }
        @Override public void onPageFinished(WebView view,String url){
            URI finished=BrowserRules.browsingHttps(url);
            if(tab.view==view&&!tab.handoffBlocked&&tab.site==null&&finished!=null
                    &&sameWebOrigin(finished,tab.navigationOrigin)&&url.equals(view.getUrl()))
                onPageCommitVisible(view,url);
            if(isActive(tab,view))refreshBrowserBack();
        }
        @Override public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail){
            if(tab.view==view){
                tab.site=null;
                if(isActive(tab,view)){closeHlsReview();leaveWebFullscreen(true,false);closeFind();}
                destroyWeb(tab);
                tabMessage(tab,getString(R.string.browser_interface_renderer_closed));
            }
            return true;
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O_MR1)
    private final class SafeBrowsingClient extends BrowserClient {
        SafeBrowsingClient(BrowserTab tab){super(tab);}
        @Override public void onSafeBrowsingHit(WebView view,WebResourceRequest req,int threat,SafeBrowsingResponse response){
            response.backToSafety(false);
            if(tab.view==view)blockHandoff(tab,getString(R.string.browser_interface_safe_browsing_blocked));
        }
    }

    private void showTabs(){
        if(isFinishing()||chromeSheetShowing())return;
        showControls();
        AppSheet sheet=new AppSheet(this,getString(privateWindow()?R.string.browser_private_title:R.string.browser_interface_tabs));
        addMenuBack(sheet,this::showPageActions);
        EditText filter=new Controls.Field(this);
        filter.setSingleLine();filter.setHint(getString(R.string.browser_interface_search_tabs));filter.setSaveEnabled(false);
        sheet.content.addView(filter,new LinearLayout.LayoutParams(-1,dp(48)));
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(list);
        Runnable redraw=()->renderTabList(sheet,list,filter.getText().toString());
        filter.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence value,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence value,int start,int before,int count){redraw.run();}
            @Override public void afterTextChanged(Editable value){}
        });
        redraw.run();
        PageContext page=currentPage();
        if(page!=null&&sessions.size()<MAX_TABS){
            sheetRow(sheet,getString(R.string.browser_interface_duplicate_tab),R.drawable.ic_copy,GroupedSurface.SINGLE,false,
                    ()->{sheet.dismiss();openLinkInTab(page,page.page,false);});
        }
        BrowserClosedTabs.Entry previous=closedTabs.latest();
        if(previous!=null){
            sheetRow(sheet,getString(R.string.browser_interface_reopen_tab),R.drawable.ic_history,GroupedSurface.START,false,
                    ()->{sheet.dismiss();reviewClosedTab(previous);}).setEnabled(canReopenTab());
            sheetRow(sheet,getString(R.string.browser_interface_clear_closed_tabs),R.drawable.ic_close,GroupedSurface.END,false,
                    ()->{sheet.dismiss();closedTabs.clear();});
        }
        if(!privateWindow()){
            sheetRow(sheet,getString(R.string.browser_private_open),R.drawable.ic_browser_private,GroupedSurface.SINGLE,false,()->{
                sheet.dismiss();
                if(BrowserPrivateProfile.available())
                    startActivity(new Intent(this,BrowserPrivateActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                else hlsNotice(getString(R.string.browser_private_unavailable));
            });
        }
        sheetRow(sheet,getString(privateWindow()?R.string.browser_private_close:R.string.browser_interface_exit_keep_tabs),
                R.drawable.ic_browser_external,GroupedSurface.SINGLE,false,()->{
            sheet.dismiss();
            storeTabs();
            finish();
        });
        sheet.action(getString(R.string.browser_interface_close_current_tab),false,false,this::closeCurrentTab);
        sheet.action(getString(R.string.browser_interface_new_tab),true,false,this::newTab).setEnabled(sessions.size()<MAX_TABS);
        tabPicker=sheet;
        sheet.setOnDismissListener(d->{if(tabPicker==sheet)tabPicker=null;});
        sheet.show();
    }

    private void renderTabList(AppSheet sheet,LinearLayout list,String search){
        list.removeAllViews();
        String filter=search.trim().toLowerCase(java.util.Locale.ROOT);
        for(BrowserTab tab:sessions){
            URI known=tab.pendingLink!=null?tab.pendingLink
                    :tab.site!=null?tab.site:BrowserRules.browsingHttps(tab.loadedAddress);
            String host=known==null?getString(R.string.browser_interface_new_tab):known.getHost();
            String title=tab.view==null?null:tab.view.getTitle();
            if(title==null||title.trim().isEmpty())title=host;
            if(!title.toLowerCase(java.util.Locale.ROOT).contains(filter)
                    &&!host.toLowerCase(java.util.Locale.ROOT).contains(filter))continue;
            Button row=button(title,v->{sheet.dismiss();selectTab(tab);});
            row.setSingleLine();row.setEllipsize(TextUtils.TruncateAt.END);
            row.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            row.setContentDescription(tab==active?getString(R.string.browser_interface_current_tab, title):title);
            GroupedSurface.bind(row,theme,GroupedSurface.SINGLE,tab==active);
            LinearLayout item=new LinearLayout(this);
            item.addView(row,new LinearLayout.LayoutParams(0,dp(48),1));
            item.addView(iconButton(getString(R.string.browser_interface_close_tab, title),R.drawable.ic_close,false,v->{
                sheet.dismiss();
                closeTab(tab);
                showTabs();
            }),new LinearLayout.LayoutParams(dp(48),dp(48)));
            list.addView(item,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(list.getChildCount()==0)list.addView(sheet.text(getString(R.string.browser_interface_no_matching_tabs),13,theme.muted));
    }

    private void showPageActions(){
        showPageActions(false);
    }

    private void showPageActions(boolean tools){
        if(chromeSheetShowing())return;
        showControls();
        leaveAddress();
        if(privateWindow()){
            showPrivatePageActions();
            return;
        }
        AppSheet sheet=new AppSheet(this,getString(tools?R.string.browser_workspace_page_tools:R.string.browser_workspace_page_actions));
        if(tools)addMenuBack(sheet,this::showPageActions);
        PageContext page=currentPage();
        if(!tools&&!showingQueue&&web!=null
                &&(progress.getVisibility()==View.VISIBLE||BrowserRules.browsingHttps(web.getUrl())!=null))
            addPageNavigation(sheet);
        if(page!=null)sheet.retitle(page.page.getHost());
        List<Runnable> actions=new ArrayList<>();
        List<String> titles=new ArrayList<>();
        List<Integer> glyphs=new ArrayList<>();
        if(!tools){
            titles.add(getString(R.string.browser_interface_new_tab));glyphs.add(R.drawable.ic_tab_add);actions.add(this::newTab);
            titles.add(getString(R.string.browser_menu_tabs,sessions.size()));glyphs.add(R.drawable.ic_windows);actions.add(this::showTabs);
            if(page!=null){
                boolean kept=library().bookmarked(page.page.toASCIIString());
                titles.add(getString(kept?R.string.browser_bookmark_remove:R.string.browser_interface_bookmark_save));glyphs.add(kept?R.drawable.ic_check:R.drawable.ic_bookmark_add);actions.add(()->toggleBookmark(page));
            }
            titles.add(getString(R.string.browser_interface_bookmarks));glyphs.add(R.drawable.ic_bookmark);actions.add(this::showBookmarks);
            titles.add(getString(R.string.browser_menu_saved));glyphs.add(R.drawable.ic_type_web);actions.add(this::showSavedPages);
            titles.add(getString(R.string.browser_interface_history));glyphs.add(R.drawable.ic_history);actions.add(this::showBrowsingHistory);
            titles.add(getString(showingQueue?R.string.browser_menu_browser:R.string.browser_workspace_downloads));glyphs.add(showingQueue?R.drawable.ic_navigation_globe:R.drawable.ic_download);
            actions.add(()->setQueue(!showingQueue));
            if(page!=null&&captureMedia){
                titles.add(getString(R.string.browser_menu_videos));glyphs.add(R.drawable.ic_type_video);actions.add(()->inspectMedia(page));
            }
            titles.add(getString(R.string.browser_menu_pins));glyphs.add(R.drawable.ic_place);actions.add(this::showPinnedSites);
            if(page!=null){
                URI site=URI.create("https://"+page.page.getRawAuthority()+"/");
                if(!browserPages(PINNED_PAGES).contains(site)){
                    titles.add(getString(R.string.browser_menu_pin));glyphs.add(R.drawable.ic_bookmark_add);actions.add(()->{
                        if(!page.stillCurrent())return;
                        storePinnedPages(BrowserBookmarks.add(browserPages(PINNED_PAGES),site));
                        hlsNotice(getString(R.string.browser_interface_site_pinned));
                    });
                }
            }
            titles.add(getString(R.string.browser_menu_more));glyphs.add(R.drawable.ic_widgets);actions.add(()->showPageActions(true));
            if(!showingQueue){
                titles.add(getString(R.string.browser_menu_qr));glyphs.add(R.drawable.ic_preview_focus);
                actions.add(this::showQrScan);
            }
            if(page!=null&&page.tab.blockedRedirect!=null){
                URI destination=page.tab.blockedRedirect;
                titles.add(getString(R.string.browser_interface_review_redirect));glyphs.add(R.drawable.ic_browser_external);
                actions.add(()->{if(page.stillCurrent())reviewScriptedRedirect(page,destination);});
            }
            titles.add(getString(R.string.browser_menu_settings));glyphs.add(R.drawable.ic_drawer_settings);
            actions.add(showingQueue?this::showDownloadSettings:this::showBrowserSettings);
            titles.add(getString(R.string.browser_menu_help));glyphs.add(R.drawable.ic_help_center);
            actions.add(()->showWorkspaceHelp(this::showPageActions));
            titles.add(getString(R.string.browser_menu_files));glyphs.add(R.drawable.ic_folder);actions.add(()->AnythingNavigation.home(this));
        }else{
        if(page!=null){
            if(web.canGoBack()||web.canGoForward()){
                titles.add(getString(R.string.browser_interface_tab_pages));glyphs.add(R.drawable.ic_history);actions.add(this::showPageHistory);
            }
            if(reviewablePage(page)){
                titles.add(getString(R.string.browser_fullscreen_assist));glyphs.add(R.drawable.ic_preview_focus);
                actions.add(()->armFullscreenAssistance(page));
            }
            titles.add(getString(R.string.browser_interface_find_on_page));glyphs.add(R.drawable.ic_search);actions.add(()->openFind(page));
            if(page.tab.desktopAgent!=null&&page.view.getProgress()==100){
                titles.add(page.tab.desktop?getString(R.string.browser_interface_mobile_site):getString(R.string.browser_interface_desktop_site));glyphs.add(R.drawable.ic_browser_desktop);
                actions.add(()->reviewSiteMode(page));
            }
            titles.add(getString(R.string.browser_interface_copy_link));glyphs.add(R.drawable.ic_copy);actions.add(()->reviewPageLink(page,false));
            titles.add(getString(R.string.browser_interface_share_link));glyphs.add(R.drawable.ic_share);actions.add(()->reviewPageLink(page,true));
            if(canRetryGoogleSearch(page)){
                titles.add(getString(R.string.browser_interface_search_in_another_browser));glyphs.add(R.drawable.ic_browser_external);
                actions.add(()->reviewGoogleSearch(page));
            }else if(reviewablePage(page)){
                titles.add(getString(R.string.browser_open_site_app));glyphs.add(R.drawable.ic_browser_external);
                actions.add(()->reviewExternalPage(page));
                titles.add(getString(R.string.browser_sign_in_external));glyphs.add(R.drawable.ic_browser_external);
                actions.add(()->reviewExternalSignIn(page));
                titles.add(getString(R.string.browser_external_password_manager));glyphs.add(R.drawable.ic_browser_external);
                actions.add(()->reviewExternalSignIn(page,true));
            }
            if(Build.VERSION.SDK_INT>=29){
                titles.add(getString(R.string.browser_interface_page_resources));glyphs.add(R.drawable.ic_list);actions.add(()->showPageResources(page));
                titles.add(getString(R.string.browser_interface_print_page));glyphs.add(R.drawable.ic_document);actions.add(()->printPage(page));
            }
            if(canPinPageShortcut(page)){
                titles.add(getString(R.string.browser_interface_home_shortcut));glyphs.add(R.drawable.ic_bookmark);actions.add(()->pinPageShortcut(page));
            }
            if(reviewablePage(page)&&BrowserPublicPageSource.reviewAddress(page.page)!=null){
                titles.add(getString(R.string.browser_fresh_source));glyphs.add(R.drawable.ic_document);
                actions.add(()->reviewFreshPageSource(page));
            }
            titles.add(getString(R.string.browser_save_page_archive));glyphs.add(R.drawable.ic_download);
            actions.add(()->savePageArchive(page));
            if(javaScriptEnabled){
                titles.add(getString(R.string.browser_interface_reader_mode));glyphs.add(R.drawable.ic_document);actions.add(()->readPage(page,false));
                if(Build.VERSION.SDK_INT>=31&&reviewablePage(page)){
                    titles.add(getString(R.string.browser_page_translate));glyphs.add(R.drawable.ic_document);
                    actions.add(()->choosePageTranslation(page));
                }
                titles.add(getString(R.string.browser_interface_offline_text));glyphs.add(R.drawable.ic_download);
                actions.add(()->extractPageText(page,false,text->saveOfflinePage(page,text)));
                titles.add(getString(R.string.browser_interface_view_source));glyphs.add(R.drawable.ic_document);actions.add(()->readPage(page,true));
                titles.add(getString(R.string.browser_interface_collect_links));glyphs.add(R.drawable.ic_list);actions.add(()->collectPageLinks(page));
            }
        }
        if(!privateWindow()&&BrowserDashExportSheet.available(this)){
            titles.add(getString(R.string.browser_dash_title));glyphs.add(R.drawable.ic_video);
            actions.add(()->BrowserDashExportSheet.show(this));
        }
        if(torrentReviewEnabled()){
            titles.add(getString(R.string.browser_torrent_review_title));glyphs.add(R.drawable.ic_archive);
            actions.add(this::pickLocalTorrent);
            titles.add(getString(R.string.browser_torrent_review_magnet_title));glyphs.add(R.drawable.ic_list);
            actions.add(()->BrowserTorrentReviewSheet.showMagnetEditor(this));
        }
        if(torrentPublicQaEnabled()){
            titles.add(getString(R.string.browser_torrent_public_qa_title));glyphs.add(R.drawable.ic_archive);
            actions.add(()->pickTorrentDocument(PICK_TORRENT_PUBLIC_QA));
            titles.add(getString(R.string.browser_torrent_direct_qa_title));glyphs.add(R.drawable.ic_download);
            actions.add(()->pickTorrentDocument(PICK_TORRENT_DIRECT_QA));
            if(torrentStandardQaEnabled()){
                titles.add(getString(R.string.browser_torrent_standard_qa_title));glyphs.add(R.drawable.ic_list);
                actions.add(()->pickTorrentDocument(PICK_TORRENT_STANDARD_QA));
            }
            titles.add(getString(R.string.browser_torrent_public_qa_magnet_title));glyphs.add(R.drawable.ic_list);
            actions.add(()->{if(!showTorrentPublicQaMagnet())
                hlsNotice(getString(R.string.browser_torrent_public_qa_unavailable));});
        }
        titles.add(getString(R.string.browser_interface_clipboard_links));glyphs.add(R.drawable.ic_paste);actions.add(()->reviewLinks(readClipboard(),true));
        titles.add(getString(R.string.browser_interface_copy_tab_links));glyphs.add(R.drawable.ic_copy);actions.add(this::copyOpenTabAddresses);
        }
        if(!tools){
            if(page!=null){
                // What people do with the page they are reading comes first and needs no second menu.
                List<Runnable> here=new ArrayList<>();List<String> names=new ArrayList<>();List<Integer> marks=new ArrayList<>();
                names.add(getString(R.string.browser_menu_find));marks.add(R.drawable.ic_search);here.add(()->openFind(page));
                names.add(getString(R.string.browser_menu_share));marks.add(R.drawable.ic_share);here.add(()->reviewPageLink(page,true));
                names.add(getString(R.string.browser_menu_copy));marks.add(R.drawable.ic_copy);here.add(()->reviewPageLink(page,false));
                if(javaScriptEnabled){names.add(getString(R.string.browser_menu_reader));marks.add(R.drawable.ic_type_book);here.add(()->readPage(page,false));}
                if(javaScriptEnabled&&Build.VERSION.SDK_INT>=31&&reviewablePage(page)){
                    names.add(getString(R.string.browser_menu_translate));marks.add(R.drawable.ic_settings_language);here.add(()->choosePageTranslation(page));
                }
                names.add(getString(R.string.browser_menu_offline));marks.add(R.drawable.ic_type_web);here.add(()->savePageArchive(page));
                if(page.tab.desktopAgent!=null&&page.view.getProgress()==100){
                    names.add(getString(page.tab.desktop?R.string.browser_menu_mobile:R.string.browser_menu_desktop));marks.add(R.drawable.ic_browser_desktop);here.add(()->reviewSiteMode(page));
                }
                menuTiles(sheet,names,marks,here,true);
            }
            menuTiles(sheet,titles,glyphs,actions,sessions.size()<MAX_TABS);
        }else for(int i=0;i<actions.size();i++){
            Runnable action=actions.get(i);
            sheetRow(sheet,titles.get(i),glyphs.get(i),GroupedSurface.position(i,actions.size()),false,
                    ()->{sheet.dismiss();action.run();});
        }
        pagePicker=sheet;
        sheet.setOnDismissListener(d->{if(pagePicker==sheet)pagePicker=null;});
        sheet.show();
    }

    /** Four to a row on one quiet card: an icon to find it by and one or two words. */
    private void menuTiles(AppSheet sheet,List<String> titles,List<Integer> glyphs,List<Runnable> actions,boolean firstEnabled){
        LinearLayout card=new LinearLayout(this);card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(AppSheet.shape(sheet.theme.card,dp(26)));card.setPadding(dp(4),dp(6),dp(4),dp(6));
        LinearLayout line=null;
        for(int i=0;i<actions.size();i++){
            if(i%4==0){line=new LinearLayout(this);card.addView(line,new LinearLayout.LayoutParams(-1,-2));}
            Runnable action=actions.get(i);
            LinearLayout tile=new LinearLayout(this);tile.setOrientation(LinearLayout.VERTICAL);tile.setGravity(Gravity.CENTER_HORIZONTAL);
            tile.setPadding(dp(2),dp(8),dp(2),dp(8));
            ImageView mark=new ImageView(this);mark.setImageDrawable(IconShape.of(this,sheet.theme,glyphs.get(i),46));
            mark.setDuplicateParentStateEnabled(true);
            tile.addView(mark,new LinearLayout.LayoutParams(dp(46),dp(46)));
            TextView name=label(titles.get(i),sheet.theme.ink,12);name.setGravity(Gravity.CENTER);name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);name.setPadding(0,dp(6),0,0);
            tile.addView(name,new LinearLayout.LayoutParams(-1,-2));
            tile.setFocusable(true);tile.setContentDescription(titles.get(i));IconShape.springy(tile);
            boolean enabled=i>0||firstEnabled;tile.setEnabled(enabled);tile.setAlpha(enabled?1:.4f);
            tile.setOnClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.TAP);sheet.dismiss();action.run();});
            line.addView(tile,new LinearLayout.LayoutParams(0,-2,1));
        }
        for(int spare=line==null?4:line.getChildCount();spare<4;spare++)line.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);space.bottomMargin=dp(8);
        sheet.content.addView(card,space);
    }

    private void anywhereHomeRow(AppSheet sheet){
        sheetRow(sheet,getString(R.string.navigation_back_to_anything),R.drawable.ic_navigation_home,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();AnythingNavigation.home(this);});
    }

    private void showPrivatePageActions(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_private_title));
        anywhereHomeRow(sheet);
        PageContext page=currentPage();
        if(web!=null&&(progress.getVisibility()==View.VISIBLE||BrowserRules.browsingHttps(web.getUrl())!=null))
            addPageNavigation(sheet);
        if(page!=null){
            sheetRow(sheet,getString(R.string.browser_interface_find_on_page),R.drawable.ic_search,GroupedSurface.SINGLE,false,
                    ()->{sheet.dismiss();openFind(page);});
            if(page.tab.blockedRedirect!=null){
                URI destination=page.tab.blockedRedirect;
                sheetRow(sheet,getString(R.string.browser_interface_review_redirect),R.drawable.ic_browser_external,
                        GroupedSurface.SINGLE,false,()->{sheet.dismiss();if(page.stillCurrent())reviewScriptedRedirect(page,destination);});
            }
        }
        sheetRow(sheet,getString(R.string.browser_interface_tabs_count,sessions.size()),R.drawable.ic_windows,
                GroupedSurface.SINGLE,false,()->{sheet.dismiss();showTabs();});
        sheet.content.addView(sheet.text(getString(R.string.browser_private_download_blocked),13,theme.muted));
        sheet.action(getString(R.string.browser_private_close),false,false,this::finish);
        pagePicker=sheet;
        sheet.setOnDismissListener(d->{if(pagePicker==sheet)pagePicker=null;});
        sheet.show();
    }

    private void addPageNavigation(AppSheet sheet){
        LinearLayout buttons=new LinearLayout(this);buttons.setGravity(Gravity.CENTER_VERTICAL);
        buttons.setPadding(0,0,0,dp(6));
        buttons.addView(iconButton(getString(R.string.browser_interface_back),R.drawable.ic_back,false,v->{
            sheet.dismiss();
            if(web!=null&&web.canGoBack()){leaveAddress();beginNavigation(active);web.goBack();}
        }),new LinearLayout.LayoutParams(dp(48),dp(48)));
        buttons.getChildAt(0).setEnabled(web.canGoBack());
        buttons.addView(iconButton(getString(R.string.browser_interface_forward),R.drawable.ic_chevron_right,false,v->{
            sheet.dismiss();
            if(web!=null&&web.canGoForward()){beginNavigation(active);web.goForward();}
        }),new LinearLayout.LayoutParams(dp(48),dp(48)));
        buttons.getChildAt(1).setEnabled(web.canGoForward());
        boolean loading=progress.getVisibility()==View.VISIBLE;
        buttons.addView(iconButton(loading?getString(R.string.browser_interface_stop_loading):getString(R.string.browser_interface_reload),loading?R.drawable.ic_close:R.drawable.ic_refresh,
                false,v->{
                    sheet.dismiss();
                    if(web==null)return;
                    if(loading){web.stopLoading();progress.setVisibility(View.GONE);}
                    else if(BrowserRules.browsingHttps(web.getUrl())!=null){beginNavigation(active);web.reload();}
                }),new LinearLayout.LayoutParams(dp(48),dp(48)));
        sheet.content.addView(buttons);
    }

    private void addMenuBack(AppSheet sheet,Runnable parent){
        Runnable back=()->{sheet.dismiss();parent.run();};
        sheet.headerLead(iconButton(getString(R.string.browser_workspace_back_to_menu),R.drawable.ic_back,false,v->back.run()));
        sheet.setBackNavigation(()->{back.run();return true;});
    }

    private void reviewScriptedRedirect(PageContext page,URI destination){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_redirect_title));
        sheet.content.addView(sheet.text(getString(R.string.browser_interface_redirect_detail, page.page.getHost(), destination.getHost()),14,theme.ink));
        sheet.action(getString(R.string.browser_interface_stay_here),false,false,null);
        sheet.action(getString(R.string.browser_interface_open_site),true,false,()->{if(page.stillCurrent())navigate(destination);});
        showApproval(sheet);
    }

    private void reviewAppLaunch(PageContext page,Uri target){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_app_launch_title));
        sheet.content.addView(sheet.text(getString(R.string.browser_interface_app_launch_detail, page.page.getHost()),14,theme.ink));
        sheet.action(getString(R.string.browser_interface_stay_here),false,false,null);
        sheet.action(getString(R.string.browser_open_site_app_choose),true,false,()->{
            if(!page.stillCurrent())return;
            try{
                Intent open=new Intent(Intent.ACTION_VIEW,target).addCategory(Intent.CATEGORY_BROWSABLE);
                startActivity(Intent.createChooser(open,getString(R.string.browser_qr_open)));
            }catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_interface_no_link_app));}
        });
        showApproval(sheet);
    }

    private void showBrowsingHistory(){pages().history();}

    private void showBrowserNetworkSettings(){
        if(privateWindow())return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_network_settings));
        addMenuBack(sheet,this::showBrowserSettings);
        int dns=R.string.browser_private_dns_unavailable,proxy=R.string.browser_system_proxy_unavailable;
        android.net.ConnectivityManager network=getSystemService(android.net.ConnectivityManager.class);
        if(network!=null){
            try{
                proxy=network.getDefaultProxy()==null
                        ?R.string.browser_system_proxy_inactive:R.string.browser_system_proxy_active;
                android.net.Network activeNetwork=network.getActiveNetwork();
                if(Build.VERSION.SDK_INT>=28&&activeNetwork!=null){
                    android.net.LinkProperties link=network.getLinkProperties(activeNetwork);
                    if(link!=null)dns=link.isPrivateDnsActive()
                            ?R.string.browser_private_dns_active:R.string.browser_private_dns_inactive;
                }
            }catch(RuntimeException inaccessible){/* Leave unavailable fields as unavailable. */}
        }
        sheet.content.addView(sheet.text(getString(dns),14,theme.ink));
        sheet.content.addView(sheet.text(getString(proxy),14,theme.ink));
        sheet.content.addView(sheet.text(getString(R.string.browser_network_settings_detail),14,theme.muted));
        sheetRow(sheet,getString(R.string.browser_network_open_settings),R.drawable.ic_connected_folder,
                GroupedSurface.SINGLE,false,()->{sheet.dismiss();openBrowserNetworkSystemSettings(
                        android.provider.Settings.ACTION_WIRELESS_SETTINGS);});
        sheetRow(sheet,getString(R.string.browser_network_open_wifi),R.drawable.ic_connected_folder,
                GroupedSurface.SINGLE,false,()->{sheet.dismiss();openBrowserNetworkSystemSettings(
                        android.provider.Settings.ACTION_WIFI_SETTINGS);});
        sheet.action(getString(R.string.browser_workspace_done),true,false,null);
        sheet.show();
    }

    private void openBrowserNetworkSystemSettings(String action){
        try{startActivity(new Intent(action));}
        catch(android.content.ActivityNotFoundException|SecurityException unavailable){
            hlsNotice(getString(R.string.browser_network_settings_unavailable));
        }
    }

    /** A short heading; the rows under it join into one card. It steps aside while searching. */
    private void settingsGroup(AppSheet sheet,int title){
        TextView heading=sheet.text(getString(title),13,sheet.theme.muted);
        heading.setTypeface(getResources().getFont(R.font.inter_medium));heading.setTag(SETTINGS_GROUP);
        heading.setPaddingRelative(dp(14),dp(16),dp(14),dp(7));
        if(Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
        sheet.content.addView(heading,new LinearLayout.LayoutParams(-1,-2));
    }
    private static final String SETTINGS_GROUP="group";
    private void settingsToggle(AppSheet sheet,int title,int icon,boolean on,java.util.function.Consumer<Boolean> changed){
        Controls.Toggle row=new Controls.Toggle(this);
        row.setText(title);row.setTextSize(14);
        android.graphics.drawable.Drawable mark=IconShape.of(this,sheet.theme,icon,34);mark.setBounds(0,0,dp(34),dp(34));
        row.setCompoundDrawablesRelative(mark,null,null,null);row.setCompoundDrawablePadding(dp(12));
        row.setTypeface(getResources().getFont(R.font.inter_medium));
        row.setChecked(on);
        row.setOnCheckedChangeListener((view,enabled)->{TouchFeedback.play(view,TouchFeedback.Cue.TAP);changed.accept(enabled);});
        sheet.content.addView(row,new LinearLayout.LayoutParams(-1,-2));
    }
    private void settingsLink(AppSheet sheet,int title,int icon,Runnable open){
        sheetRow(sheet,getString(title),icon,GroupedSurface.SINGLE,false,()->{sheet.dismiss();open.run();});
    }
    private void saveSwitch(String key,boolean on){getPreferences(MODE_PRIVATE).edit().putBoolean(key,on).apply();}

    private void showBrowserSettings(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_browser_settings));
        addMenuBack(sheet,this::showPageActions);
        EditText search=addSettingsSearch(sheet);
        settingsGroup(sheet,R.string.settings_group_look);
        settingsLink(sheet,R.string.browser_home_setting,R.drawable.ic_navigation_home,this::showHomeChoice);
        settingsLink(sheet,R.string.browser_page_theme,R.drawable.ic_settings_theme,this::showBrowserPageAppearance);
        settingsToggle(sheet,R.string.browser_workspace_keep_toolbar,R.drawable.ic_settings_auto_hide,keepControlsVisible,enabled->{
            keepControlsVisible=enabled;saveSwitch("keepBrowserToolbar",enabled);showControls();
        });
        settingsGroup(sheet,R.string.settings_group_blocking);
        settingsToggle(sheet,R.string.browser_workspace_block_ads,R.drawable.ic_browser_private,blockAds,enabled->{
            blockAds=enabled;saveSwitch("blockAds",enabled);
            for(BrowserTab tab:sessions)applyAdStyles(tab);
            hlsNotice(getString(R.string.browser_workspace_ad_reload));
        });
        settingsLink(sheet,R.string.browser_workspace_ad_rules,R.drawable.ic_list,this::editAdRules);
        settingsToggle(sheet,R.string.browser_workspace_block_popups,R.drawable.ic_windows,blockPopups,enabled->{
            blockPopups=enabled;saveSwitch("blockPopups",enabled);
            for(BrowserTab tab:sessions)if(tab.view!=null)tab.view.getSettings().setSupportMultipleWindows(enabled);
        });
        settingsToggle(sheet,R.string.browser_workspace_review_redirects,R.drawable.ic_swap,reviewScriptedRedirects,enabled->{
            reviewScriptedRedirects=enabled;saveSwitch("reviewScriptedRedirects",enabled);
        });
        settingsToggle(sheet,R.string.browser_workspace_block_app_launches,R.drawable.ic_browser_external,blockAppLaunches,enabled->{
            blockAppLaunches=enabled;saveSwitch("blockAppLaunches",enabled);
        });
        settingsGroup(sheet,R.string.settings_group_pages);
        settingsToggle(sheet,R.string.browser_workspace_capture_media,R.drawable.ic_type_video,captureMedia,enabled->{
            captureMedia=enabled;saveSwitch("captureMedia",enabled);
            refreshCapturedMedia();
            if(enabled&&web!=null&&BrowserRules.browsingHttps(web.getUrl())!=null){
                beginNavigation(active);
                web.reload();
            }
        });
        settingsToggle(sheet,R.string.browser_workspace_enable_javascript,R.drawable.ic_type_code,javaScriptEnabled,enabled->{
            javaScriptEnabled=enabled;saveSwitch("browserJavaScript",enabled);
            for(BrowserTab tab:sessions)if(tab.view!=null){
                tab.view.getSettings().setJavaScriptEnabled(enabled);
                applyUserscripts(tab);
            }
            hlsNotice(getString(R.string.browser_workspace_javascript_reload));
        });
        if(WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT))
            settingsLink(sheet,R.string.browser_userscripts_title,R.drawable.ic_scripts_run,this::showUserscripts);
        settingsLink(sheet,R.string.browser_workspace_site_settings,R.drawable.ic_navigation_globe,this::showSiteSettings);
        settingsLink(sheet,R.string.browser_network_settings,R.drawable.ic_connected_folder,this::showBrowserNetworkSettings);
        settingsGroup(sheet,R.string.settings_group_data);
        settingsLink(sheet,R.string.sync_title,R.drawable.ic_refresh,()->{library();new SyncSheet(this,this::showBrowserSettings).show();});
        settingsLink(sheet,R.string.browser_workspace_clear_browsing_data,R.drawable.ic_cleaner,this::clearBrowsingData);
        settingsLink(sheet,R.string.browser_workspace_backup,R.drawable.ic_archive,()->showWorkspaceBackup(this::showBrowserSettings));
        addAppLanguageSetting(sheet);
        settingsLink(sheet,R.string.browser_workspace_about,R.drawable.ic_device_info,()->showBrowserAbout(this::showBrowserSettings));
        filterSettings(sheet,search);
        sheet.show();
    }

    private void showUserscripts(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_userscripts_title));
        addMenuBack(sheet,this::showBrowserSettings);
        if(userscripts.isEmpty())sheet.content.addView(sheet.text(getString(R.string.browser_userscripts_empty),14,theme.muted));
        for(int i=0;i<userscripts.size();i++){
            BrowserUserscripts.Entry entry=userscripts.get(i);
            int index=i;
            String status=getString(entry.enabled?R.string.browser_userscripts_on:R.string.browser_userscripts_off);
            Button row=sheetRow(sheet,entry.name+"\n"+status+" · "+entry.origin,R.drawable.ic_document,
                    GroupedSurface.position(i,userscripts.size()),false,()->{sheet.dismiss();reviewUserscript(index,entry);});
            row.setSingleLine(false);
            row.setMaxLines(3);
            row.setMinHeight(dp(48));
            row.setPaddingRelative(dp(12),dp(8),dp(12),dp(8));
            row.getLayoutParams().height=ViewGroup.LayoutParams.WRAP_CONTENT;
            row.setContentDescription(getString(R.string.browser_userscripts_list_entry,entry.name,status,entry.origin));
        }
        if(userscripts.size()<BrowserUserscripts.MAX_SCRIPTS)
            sheet.action(getString(R.string.browser_userscripts_add),true,false,this::installUserscript);
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        sheet.show();
    }

    private void installUserscript(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_userscripts_add));
        addMenuBack(sheet,this::showUserscripts);
        EditText name=userscriptField(sheet,R.string.browser_userscripts_name,false,BrowserUserscripts.MAX_NAME);
        EditText origin=userscriptField(sheet,R.string.browser_userscripts_origin,false,512);
        EditText source=userscriptField(sheet,R.string.browser_userscripts_source,true,BrowserUserscripts.MAX_SOURCE);
        Button install=sheet.action(getString(R.string.browser_userscripts_install),true,false,null);
        install.setOnClickListener(view->{
            BrowserUserscripts.Entry entry=BrowserUserscripts.create(name.getText().toString(),origin.getText().toString(),
                    source.getText().toString(),false);
            if(entry==null){
                origin.setError(getString(R.string.browser_userscripts_invalid));
                return;
            }
            if(userscripts.size()<BrowserUserscripts.MAX_SCRIPTS){
                userscripts.add(entry);
                saveUserscripts();
            }
            sheet.dismiss();
            showUserscripts();
        });
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,this::showUserscripts);
        showApproval(sheet);
    }

    private EditText userscriptField(AppSheet sheet,int label,boolean multiline,int length){
        EditText field=new Controls.Field(this);
        field.setHint(label);
        field.setTextColor(theme.ink);
        field.setHintTextColor(theme.muted);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                |(multiline?android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE:0));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(length)});
        if(multiline){
            field.setGravity(Gravity.TOP|Gravity.START);
            field.setTypeface(android.graphics.Typeface.MONOSPACE);
            field.setMinLines(4);
            field.setMaxLines(8);
        }
        sheet.content.addView(field,new LinearLayout.LayoutParams(-1,-2));
        return field;
    }

    private void reviewUserscript(int index,BrowserUserscripts.Entry entry){
        AppSheet sheet=new AppSheet(this,entry.name);
        addMenuBack(sheet,this::showUserscripts);
        sheet.content.addView(sheet.text(getString(R.string.browser_userscripts_access,entry.origin),14,theme.muted));
        TextView source=sheet.text(entry.source,13,theme.ink);
        source.setTypeface(android.graphics.Typeface.MONOSPACE);
        source.setTextIsSelectable(true);
        sheet.content.addView(source);
        sheet.action(getString(entry.enabled?R.string.browser_userscripts_disable:R.string.browser_userscripts_enable),
                true,false,()->updateUserscript(index,entry,entry.enable(!entry.enabled)));
        sheet.action(getString(R.string.browser_userscripts_remove),false,true,()->{
            AppSheet confirm=new AppSheet(this,getString(R.string.browser_userscripts_confirm_remove,entry.name));
            addMenuBack(confirm,()->reviewUserscript(index,entry));
            confirm.action(getString(R.string.browser_workspace_cancel),false,false,()->reviewUserscript(index,entry));
            confirm.action(getString(R.string.browser_userscripts_remove),true,true,()->updateUserscript(index,entry,null));
            confirm.show();
        });
        sheet.show();
    }

    private void updateUserscript(int index,BrowserUserscripts.Entry old,BrowserUserscripts.Entry replacement){
        if(index<userscripts.size()&&userscripts.get(index)==old){
            if(replacement==null)userscripts.remove(index);
            else userscripts.set(index,replacement);
            saveUserscripts();
        }
        showUserscripts();
    }

    private void saveUserscripts(){
        getPreferences(MODE_PRIVATE).edit().putString(BrowserUserscripts.KEY,BrowserUserscripts.encode(userscripts)).apply();
        for(BrowserTab tab:sessions)applyUserscripts(tab);
        hlsNotice(getString(R.string.browser_userscripts_reload));
    }

    private BrowserPageAppearance browserPageAppearance(){
        return BrowserPageAppearance.fromPreference(getPreferences(MODE_PRIVATE)
                .getString(BrowserPageAppearance.PREFERENCE,null));
    }

    private void showBrowserPageAppearance(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_page_theme));
        addMenuBack(sheet,this::showBrowserSettings);
        BrowserPageAppearance current=browserPageAppearance();
        android.widget.RadioGroup choices=new android.widget.RadioGroup(this);
        for(BrowserPageAppearance appearance:BrowserPageAppearance.values()){
            android.widget.RadioButton choice=new Controls.Choice(this);
            choice.setId(View.generateViewId());
            choice.setTag(appearance);
            choice.setText(appearance.label);
            choice.setTextColor(theme.ink);
            choice.setMinHeight(dp(48));
            choices.addView(choice,new android.widget.RadioGroup.LayoutParams(-1,-2));
            if(appearance==current)choices.check(choice.getId());
        }
        sheet.content.addView(choices);
        sheet.action(getString(R.string.browser_page_theme_apply),true,false,()->{
            View selected=choices.findViewById(choices.getCheckedRadioButtonId());
            if(selected==null)return;
            BrowserPageAppearance appearance=(BrowserPageAppearance)selected.getTag();
            if(appearance==current)return;
            getPreferences(MODE_PRIVATE).edit().putString(BrowserPageAppearance.PREFERENCE,appearance.name()).apply();
            for(BrowserTab tab:sessions){
                if(tab.view!=null)appearance.update(tab.view,theme);
            }
        });
        sheet.show();
    }

    private void showSiteSettings(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_site_settings));
        addMenuBack(sheet,this::showBrowserSettings);
        Set<String> exceptions=adFilter.exceptions();
        PageContext page=currentPage();
        if(page!=null&&!exceptions.contains(page.page.getHost())){
            String host=page.page.getHost();
            sheetRow(sheet,getString(R.string.browser_workspace_allow_ads,host),R.drawable.ic_browser_external,GroupedSurface.SINGLE,false,()->{
                if(!page.stillCurrent())return;
                String rules=getPreferences(MODE_PRIVATE).getString("adHostRules","");
                String exception="@@||"+host+"^";
                String next=rules.isEmpty()?exception:rules+"\n"+exception;
                if(next.length()>BrowserAdFilter.MAX_RULE_TEXT){hlsNotice(getString(R.string.browser_workspace_ad_rules_full));return;}
                saveAdRules(next);
                sheet.dismiss();
                showSiteSettings();
            });
        }
        if(exceptions.isEmpty())sheet.content.addView(sheet.text(getString(R.string.browser_workspace_ad_exceptions_empty),13,theme.muted));
        else{
            int index=0;
            for(String host:exceptions){
                sheetRow(sheet,getString(R.string.browser_workspace_remove_ad_exception,host),R.drawable.ic_close,
                        GroupedSurface.position(index++,exceptions.size()),false,()->{
                    String rules=getPreferences(MODE_PRIVATE).getString("adHostRules","");
                    saveAdRules(BrowserAdFilter.removeException(rules,host));
                    sheet.dismiss();
                    showSiteSettings();
                });
            }
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        sheet.show();
    }

    private boolean canPinPageShortcut(PageContext page){
        if(!reviewablePage(page)||page.page.getRawQuery()!=null||page.page.getRawFragment()!=null)return false;
        android.content.pm.ShortcutManager shortcuts=getSystemService(android.content.pm.ShortcutManager.class);
        return shortcuts!=null&&shortcuts.isRequestPinShortcutSupported();
    }

    private void pinPageShortcut(PageContext page){
        if(!canPinPageShortcut(page))return;
        android.content.pm.ShortcutManager shortcuts=getSystemService(android.content.pm.ShortcutManager.class);
        String host=page.page.getHost();
        String id="website-"+UUID.nameUUIDFromBytes(page.page.toASCIIString().getBytes(StandardCharsets.UTF_8));
        android.content.pm.ShortcutInfo shortcut=new android.content.pm.ShortcutInfo.Builder(this,id)
                .setShortLabel(host).setIcon(android.graphics.drawable.Icon.createWithResource(this,R.mipmap.ic_launcher))
                .setIntent(openAddress(this,page.page).setAction(Intent.ACTION_VIEW))
                .build();
        try{
            if(!shortcuts.requestPinShortcut(shortcut,null))hlsNotice(getString(R.string.browser_interface_shortcut_failed));
        }catch(IllegalArgumentException|IllegalStateException unavailable){
            hlsNotice(getString(R.string.browser_interface_shortcut_failed));
        }
    }

    private void clearBrowsingData(){pages().clear(this::showBrowserSettings);}

    private void showManagedQueueSettings(){
        if(privateWindow()||!BrowserDownloadService.managedQueueAvailable(this))return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_managed_queue_title));
        addMenuBack(sheet,this::showDownloadSettings);
        sheet.content.addView(sheet.text(getString(R.string.browser_managed_queue_info),14,theme.muted));
        int configured=BrowserDownloadService.managedLimit(this);
        boolean requested=BrowserDownloadService.managedPreviewRequested(this);
        for(int limit=1;limit<=BrowserDownloadQueuePolicy.MAX_ACTIVE_LIMIT;limit++){
            final int selected=limit;
            String label=getString(R.string.browser_managed_queue_limit,selected);
            sheetRow(sheet,label,R.drawable.ic_list,GroupedSurface.position(limit-1,
                    BrowserDownloadQueuePolicy.MAX_ACTIVE_LIMIT),requested&&limit==configured,()->{
                sheet.dismiss();
                if(!BrowserDownloadService.setManagedPreviewLimit(this,selected))
                    hlsNotice(getString(R.string.browser_managed_queue_unavailable));
                showManagedQueueSettings();
            });
        }
        List<BrowserDownloadService.Job> jobs=BrowserDownloadService.managedJobs();
        if(!jobs.isEmpty()){
            sheetRow(sheet,getString(R.string.browser_managed_queue_pause),R.drawable.ic_pause,GroupedSurface.position(0,2),false,()->{
                if(!BrowserDownloadService.pauseManagedJobs(this))hlsNotice(getString(R.string.browser_managed_queue_unavailable));
                sheet.dismiss();
            });
            sheetRow(sheet,getString(R.string.browser_managed_queue_resume),R.drawable.ic_play,GroupedSurface.position(1,2),false,()->{
                if(!BrowserDownloadService.resumeManagedJobs(this))hlsNotice(getString(R.string.browser_managed_queue_unavailable));
                sheet.dismiss();
            });
            for(int index=0;index<jobs.size();index++){
                BrowserDownloadService.Job job=jobs.get(index);
                int state=BrowserDownloadService.managedJobStatusLabel(job);
                String label=state==0?job.name():getString(R.string.browser_managed_queue_row,job.name(),getString(state));
                sheetRow(sheet,label,R.drawable.ic_download,GroupedSurface.position(index,jobs.size()),false,()->{
                    sheet.dismiss();
                    if(!BrowserDownloadService.selectJob(job)){hlsNotice(getString(R.string.browser_download_unavailable));return;}
                    showDownloadQueue();
                });
            }
        }
        sheet.action(getString(R.string.browser_workspace_done),true,false,null);
        sheet.show();
    }

    private void downloadToggle(AppSheet sheet,int title,int icon,String key){
        android.content.SharedPreferences settings=getSharedPreferences("browser-download-options",MODE_PRIVATE);
        settingsToggle(sheet,title,icon,settings.getBoolean(key,false),enabled->settings.edit().putBoolean(key,enabled).apply());
    }

    private void showDownloadSettings(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_download_settings));
        addMenuBack(sheet,this::showPageActions);
        android.content.SharedPreferences settings=getSharedPreferences("browser-download-options",MODE_PRIVATE);
        EditText search=addSettingsSearch(sheet);
        settingsGroup(sheet,R.string.settings_group_files);
        if(showingQueue&&compactDownloadChrome())
            settingsLink(sheet,R.string.browser_workspace_browse_downloads,R.drawable.ic_folder,()->startActivity(MainActivity.browseDownloads(this)));
        if(Build.VERSION.SDK_INT>=29){
            settingsLink(sheet,R.string.browser_download_location,R.drawable.ic_new_folder,this::showDownloadLocation);
            settingsLink(sheet,R.string.browser_download_method,R.drawable.ic_download,this::showDownloadMethod);
        }
        downloadToggle(sheet,R.string.browser_download_reserve_space,R.drawable.ic_widget_storage,BrowserDownloadDestination.RESERVE_SPACE);
        settingsToggle(sheet,R.string.browser_download_remove_automatically,R.drawable.ic_cleaner,BrowserDownloadDestination.removeOnCompletion(this),
                enabled->BrowserDownloadDestination.setRemoveOnCompletion(this,enabled));
        if(showingQueue)settingsLink(sheet,R.string.browser_download_remove_finished,R.drawable.ic_select,this::selectFinishedEntries);
        settingsGroup(sheet,R.string.settings_group_speed);
        settingsToggle(sheet,R.string.browser_workspace_fast_mode,R.drawable.ic_viewer_next,BrowserDownloadDestination.fastMode(this),
                enabled->settings.edit().putBoolean("fastMode",enabled).apply());
        settingsLink(sheet,R.string.browser_download_speed_limit,R.drawable.ic_media_speed,this::showSpeedLimit);
        settingsLink(sheet,R.string.browser_download_data_limit,R.drawable.ic_type_sheet,this::showDataLimit);
        if(BrowserDownloadService.managedQueueAvailable(this))
            settingsLink(sheet,R.string.browser_managed_queue_title,R.drawable.ic_list,this::showManagedQueueSettings);
        settingsGroup(sheet,R.string.settings_group_when);
        downloadToggle(sheet,R.string.browser_download_wifi_only,R.drawable.ic_connected_folder,BrowserTransferConditions.WIFI_OPTION);
        downloadToggle(sheet,R.string.browser_download_start_on_charger,R.drawable.ic_battery,BrowserTransferConditions.CHARGER_OPTION);
        settingsLink(sheet,R.string.browser_download_battery_floor,R.drawable.ic_battery,this::showBatteryLevel);
        settingsGroup(sheet,R.string.settings_group_finish);
        downloadToggle(sheet,R.string.browser_download_retry,R.drawable.ic_refresh,"retryTransferConnections");
        downloadToggle(sheet,R.string.browser_download_restart_nonresumable,R.drawable.ic_undo,"restartNonResumable");
        downloadToggle(sheet,R.string.browser_download_keep_awake,R.drawable.ic_brightness,"keepDownloadsAwake");
        downloadToggle(sheet,R.string.browser_download_wifi_lock,R.drawable.ic_connected_folder,"downloadWifiLock");
        sheetRow(sheet,getString(R.string.browser_workspace_battery_optimization),R.drawable.ic_battery,GroupedSurface.SINGLE,false,()->{
            try{startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));}
            catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_workspace_battery_unavailable));}
        });
        settingsLink(sheet,R.string.browser_download_notifications,R.drawable.ic_settings_status,this::showDownloadNotificationOptions);
        if(BrowserTorrentReviewSheet.available(this)||torrentPublicQaAvailable()){
            settingsGroup(sheet,R.string.settings_group_torrents);
            if(BrowserTorrentReviewSheet.available(this))settingsToggle(sheet,R.string.browser_torrent_review_toggle,R.drawable.ic_type_file,torrentReviewEnabled(),
                    enabled->settings.edit().putBoolean(TORRENT_REVIEW_PREF,enabled).apply());
            if(torrentPublicQaAvailable())settingsToggle(sheet,R.string.browser_torrent_public_qa_toggle,R.drawable.ic_type_file,torrentPublicQaEnabled(),
                    enabled->settings.edit().putBoolean(TORRENT_PUBLIC_QA_PREF,enabled).apply());
        }
        settingsGroup(sheet,R.string.drawer_more);
        anywhereHomeRow(sheet);
        settingsLink(sheet,R.string.browser_workspace_theme,R.drawable.ic_settings_theme,this::showWorkspaceTheme);
        addAppLanguageSetting(sheet);
        settingsLink(sheet,R.string.browser_workspace_backup,R.drawable.ic_archive,()->showWorkspaceBackup(this::showDownloadSettings));
        settingsLink(sheet,R.string.browser_workspace_help,R.drawable.ic_help_center,()->showWorkspaceHelp(this::showDownloadSettings));
        settingsLink(sheet,R.string.browser_workspace_about,R.drawable.ic_device_info,()->showBrowserAbout(this::showDownloadSettings));
        filterSettings(sheet,search);
        sheet.show();
    }

    private void addAppLanguageSetting(AppSheet sheet){
        if(Build.VERSION.SDK_INT>=33)
            sheetRow(sheet,getString(R.string.app_language_title),R.drawable.ic_settings_language,GroupedSurface.SINGLE,false,
                    ()->{sheet.dismiss();AppLanguage.show(this);});
    }

    private void showDownloadMethod(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_method));
        addMenuBack(sheet,this::showDownloadSettings);
        boolean androidPreferred=BrowserDownloadDestination.preferAndroidDownloads(this);
        sheetRow(sheet,getString(R.string.browser_download_method_anything),R.drawable.ic_download,GroupedSurface.START,
                !androidPreferred,()->saveDownloadMethod(sheet,false)).setSelected(!androidPreferred);
        sheetRow(sheet,getString(R.string.browser_download_method_android),R.drawable.ic_archive,GroupedSurface.END,
                androidPreferred,()->saveDownloadMethod(sheet,true)).setSelected(androidPreferred);
        sheet.content.addView(sheet.text(getString(R.string.browser_download_method_scope),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void saveDownloadMethod(AppSheet sheet,boolean androidPreferred){
        getSharedPreferences("browser-download-options",MODE_PRIVATE).edit()
                .putBoolean(BrowserDownloadDestination.ANDROID_COMPATIBILITY,androidPreferred).apply();
        sheet.dismiss();showDownloadSettings();
    }

    private void showBatteryLevel(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_battery_floor));
        addMenuBack(sheet,this::showDownloadSettings);
        android.content.SharedPreferences settings=getSharedPreferences("browser-download-options",MODE_PRIVATE);
        int minimum=settings.getInt(BrowserTransferConditions.BATTERY_OPTION,0);
        int[] values={0,10,15,20,30};
        for(int i=0;i<values.length;i++){
            int percentage=values[i];
            String label=percentage==0?getString(R.string.browser_download_speed_off)
                    :getString(R.string.browser_download_battery_percent,percentage);
            Button row=sheetRow(sheet,label,R.drawable.ic_battery,GroupedSurface.position(i,values.length),minimum==percentage,
                    ()->{
                        settings.edit().putInt(BrowserTransferConditions.BATTERY_OPTION,percentage).apply();
                        sheet.dismiss();showDownloadSettings();
                    });
            row.setSelected(minimum==percentage);
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private EditText addSettingsSearch(AppSheet sheet){
        EditText search=new Controls.Field(this);
        search.setSingleLine();search.setSaveEnabled(false);
        search.setHint(R.string.browser_workspace_settings_search);
        search.setTextSize(14);
        sheet.content.addView(search,new LinearLayout.LayoutParams(-1,dp(48)));
        sheet.content.setFocusableInTouchMode(true);
        sheet.content.requestFocus();
        return search;
    }

    private void filterSettings(AppSheet sheet,EditText search){
        List<TextView> settings=new ArrayList<>();
        for(int i=sheet.content.indexOfChild(search)+1;i<sheet.content.getChildCount();i++){
            View view=sheet.content.getChildAt(i);
            if(view instanceof TextView)settings.add((TextView)view);
        }
        TextView empty=sheet.text(getString(R.string.browser_workspace_settings_empty),13,theme.muted);
        empty.setVisibility(View.GONE);
        sheet.content.addView(empty,new LinearLayout.LayoutParams(-1,dp(48)));
        search.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){
                String query=s.toString().trim().toLowerCase(java.util.Locale.ROOT);
                boolean found=false;
                for(TextView setting:settings){
                    if(setting.getTag()==SETTINGS_GROUP){setting.setVisibility(query.isEmpty()?View.VISIBLE:View.GONE);continue;}
                    boolean match=setting.getText().toString().toLowerCase(java.util.Locale.ROOT).contains(query);
                    setting.setVisibility(match?View.VISIBLE:View.GONE);
                    found|=match;
                }
                empty.setVisibility(found?View.GONE:View.VISIBLE);
                Controls.join(sheet.content);
            }
            @Override public void afterTextChanged(Editable s){}
        });
    }

    private void showWorkspaceTheme(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_theme));
        addMenuBack(sheet,this::showDownloadSettings);
        android.content.SharedPreferences appearance=getSharedPreferences("ui",MODE_PRIVATE);
        int current=appearance.getInt("theme",UiTheme.DEFAULT_MODE);
        int[] labels={R.string.browser_workspace_theme_system,R.string.browser_workspace_theme_light,
                R.string.browser_workspace_theme_dark};
        for(int i=0;i<labels.length;i++){
            int mode=i;
            Button row=sheetRow(sheet,getString(labels[i]),R.drawable.ic_settings_theme,GroupedSurface.position(i,labels.length),
                    current==i,()->{
                        if(current==mode)return;
                        appearance.edit().putInt("theme",mode).apply();
                        sheet.dismiss();recreate();
                    });
            row.setSelected(current==i);
        }
        AppThemePackage imported=AppThemePackage.selected(appearance);
        if(imported!=null){
            sheet.content.addView(sheet.text(getString(R.string.browser_theme_active,imported.name),14,theme.muted));
            sheetRow(sheet,getString(R.string.browser_theme_remove),R.drawable.ic_close,GroupedSurface.START,false,()->{
                appearance.edit().remove(AppThemePackage.PREFERENCE).apply();
                sheet.dismiss();recreate();
            });
        }
        sheetRow(sheet,getString(R.string.browser_theme_import),R.drawable.ic_document,
                imported==null?GroupedSurface.SINGLE:GroupedSurface.END,false,()->{
            sheet.dismiss();
            pickImport(PICK_THEME_PACKAGE,new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/json","text/plain"}));
        });
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void reviewThemePackage(Uri document){
        worker.execute(()->{
            AppThemePackage imported=null;
            if("content".equals(document.getScheme())){
                try(InputStream stream=getContentResolver().openInputStream(document)){
                    if(stream!=null){
                        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                        byte[] buffer=new byte[512];
                        for(int count;(count=stream.read(buffer))!=-1;){
                            if(count==0||bytes.size()+count>AppThemePackage.MAX_BYTES)throw new IOException("Theme file is too large.");
                            bytes.write(buffer,0,count);
                        }
                        String source=StandardCharsets.UTF_8.newDecoder()
                                .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString();
                        imported=AppThemePackage.parse(source);
                    }
                }catch(IOException|RuntimeException invalid){/* Report an unreadable or invalid palette. */}
            }
            AppThemePackage selected=imported;
            main.post(()->{
                if(isDestroyed()||isFinishing())return;
                if(selected==null){
                    showWorkspaceTheme();
                    hlsNotice(getString(R.string.browser_theme_invalid));
                    return;
                }
                AppSheet review=new AppSheet(this,getString(R.string.browser_theme_review,selected.name));
                TextView light=review.text(getString(R.string.browser_workspace_theme_light),14,selected.lightAccent);
                light.setBackgroundColor(UiTheme.LIGHT_SURFACE);light.setPadding(dp(12),dp(12),dp(12),dp(12));
                review.content.addView(light);
                TextView dark=review.text(getString(R.string.browser_workspace_theme_dark),14,selected.darkAccent);
                dark.setBackgroundColor(UiTheme.AMOLED_BLACK);dark.setPadding(dp(12),dp(12),dp(12),dp(12));
                review.content.addView(dark);
                review.action(getString(R.string.browser_workspace_cancel),false,false,this::showWorkspaceTheme);
                review.action(getString(R.string.browser_theme_apply),true,false,()->{
                    getSharedPreferences("ui",MODE_PRIVATE).edit().putString(AppThemePackage.PREFERENCE,selected.source).apply();
                    recreate();
                });
                showApproval(review);
            });
        });
    }

    private void showWorkspaceHelp(Runnable parent){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_help));
        addMenuBack(sheet,parent);
        Runnable back=()->showWorkspaceHelp(parent);
        sheetRow(sheet,getString(R.string.browser_workspace_tips),R.drawable.ic_document,GroupedSurface.START,false,
                ()->{sheet.dismiss();showWorkspaceInstructions(back,R.string.browser_workspace_tips,R.array.browser_workspace_tips);});
        sheetRow(sheet,getString(R.string.browser_workspace_tutorial),R.drawable.ic_preview_focus,GroupedSurface.SOFT,false,
                ()->{sheet.dismiss();showWorkspaceInstructions(back,R.string.browser_workspace_tutorial,R.array.browser_workspace_tutorial);});
        sheetRow(sheet,getString(R.string.browser_workspace_feedback),R.drawable.ic_document,GroupedSurface.END,false,
                ()->{sheet.dismiss();showWorkspaceFeedback(back);});
        sheetRow(sheet,getString(R.string.browser_workspace_community),R.drawable.ic_browser_external,GroupedSurface.SINGLE,false,()->{
            sheet.dismiss();
            if(sessions.size()>=MAX_TABS){openReviewedAddress(UpdateRoute.GITHUB_PROJECT);return;}
            newTab();
            navigate(URI.create(UpdateRoute.GITHUB_PROJECT));
        });
        sheetRow(sheet,getString(R.string.browser_workspace_share),R.drawable.ic_share,GroupedSurface.SINGLE,false,
                ()->shareWorkspaceText(R.string.browser_workspace_share,UpdateRoute.GITHUB_RELEASE));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void showWorkspaceInstructions(Runnable parent,int title,int items){
        AppSheet sheet=new AppSheet(this,getString(title));
        addMenuBack(sheet,parent);
        for(String item:getResources().getStringArray(items)){
            TextView paragraph=sheet.text(item,14,theme.ink);
            paragraph.setPaddingRelative(dp(8),dp(8),dp(8),dp(8));
            sheet.content.addView(paragraph);
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void showWorkspaceFeedback(Runnable parent){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_feedback));
        addMenuBack(sheet,parent);
        android.content.pm.PackageInfo webView=androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this);
        String build=getString(R.string.browser_workspace_diagnostics,BuildConfig.VERSION_NAME,
                android.os.Build.VERSION.RELEASE,webView==null?"—":webView.versionName);
        sheet.content.addView(sheet.text(build,13,theme.muted));
        EditText feedback=new Controls.Field(this);
        feedback.setHint(R.string.browser_workspace_feedback_hint);feedback.setSaveEnabled(false);
        feedback.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        feedback.setMinLines(3);feedback.setMaxLines(7);
        feedback.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4000)});
        sheet.content.addView(feedback);
        sheet.action(getString(R.string.browser_workspace_share_report),true,false,null).setOnClickListener(v->{
            String description=feedback.getText().toString().trim();
            if(description.isEmpty()){feedback.setError(getString(R.string.browser_workspace_feedback_hint));return;}
            shareWorkspaceText(R.string.browser_workspace_share_report,description+"\n\n"+build);
        });
        sheet.show();
    }

    private void shareWorkspaceText(int title,String content){
        Intent share=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,content);
        try{startActivity(Intent.createChooser(share,getString(title)));}
        catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_workspace_share_failed));}
    }

    private void showWorkspaceBackup(Runnable parent){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_backup));
        addMenuBack(sheet,parent);
        sheet.content.addView(sheet.text(getString(R.string.browser_workspace_backup_scope),14,theme.muted));
        sheetRow(sheet,getString(R.string.browser_workspace_backup_export),R.drawable.ic_document,GroupedSurface.START,false,
                ()->{sheet.dismiss();chooseWorkspaceBackup(true);});
        sheetRow(sheet,getString(R.string.browser_workspace_backup_restore),R.drawable.ic_history,GroupedSurface.END,false,
                ()->{sheet.dismiss();chooseWorkspaceBackup(false);});
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void chooseWorkspaceBackup(boolean export){
        if(export&&ToolOutput.available(this)){handleWorkspaceBackup(EXPORT_WORKSPACE,null);return;}
        if(!export){pickImport(IMPORT_WORKSPACE,new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json"));return;}
        Intent intent=new Intent(export?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/json");
        if(export)intent.putExtra(Intent.EXTRA_TITLE,"anything-browser-backup.json");
        try{startActivityForResult(intent,export?EXPORT_WORKSPACE:IMPORT_WORKSPACE);}
        catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_workspace_backup_picker));}
    }

    private void handleWorkspaceBackup(int request,Uri uri){
        if(uri!=null&&!"content".equals(uri.getScheme()))return;
        if(request==EXPORT_WORKSPACE){
            List<URI> pages=bookmarks(),pins=browserPages(PINNED_PAGES);
            worker.execute(()->{
                boolean saved=false;
                try{
                    byte[] data=BrowserWorkspaceBackup.export(pages,pins,getSharedPreferences("browser-download-options",MODE_PRIVATE))
                            .getBytes(StandardCharsets.UTF_8);
                    if(data.length>BrowserWorkspaceBackup.MAX_BYTES)throw new IOException("Backup is too large.");
                    if(uri==null)ToolOutput.save(getApplicationContext(),"Browser backup",".json",output->output.write(data));
                    else try(java.io.OutputStream out=getContentResolver().openOutputStream(uri,"wt")){
                        if(out==null)throw new IOException("Backup location is unavailable.");
                        out.write(data);
                    }
                    saved=true;
                }catch(Exception unavailable){/* Report the failed export. */}
                int message=saved?uri==null?R.string.browser_backup_in_documents:R.string.browser_workspace_backup_saved:R.string.browser_workspace_backup_write_failed;
                main.post(()->{if(!isDestroyed())hlsNotice(getString(message));});
            });
            return;
        }
        worker.execute(()->{
            BrowserWorkspaceBackup imported=null;
            try(InputStream input=getContentResolver().openInputStream(uri)){
                if(input==null)throw new IOException("Backup is unavailable.");
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                byte[] chunk=new byte[8192];
                for(int count;(count=input.read(chunk))>0;){
                    if(bytes.size()+count>BrowserWorkspaceBackup.MAX_BYTES)throw new IOException("Backup is too large.");
                    bytes.write(chunk,0,count);
                }
                String text=StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())).toString();
                imported=BrowserWorkspaceBackup.parse(text);
            }catch(IOException|org.json.JSONException|RuntimeException|StackOverflowError invalid){
                /* A malformed or excessively nested document stays outside app settings. */
            }
            BrowserWorkspaceBackup backup=imported;
            main.post(()->{
                if(isDestroyed()||isFinishing())return;
                if(backup==null)hlsNotice(getString(R.string.browser_workspace_backup_read_failed));
                else reviewWorkspaceBackup(backup);
            });
        });
    }

    private void reviewWorkspaceBackup(BrowserWorkspaceBackup backup){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_backup_restore));
        List<URI> pages=bookmarks(),pins=browserPages(PINNED_PAGES);
        List<URI> mergedPages=BrowserWorkspaceBackup.merge(pages,backup.bookmarks);
        List<URI> mergedPins=BrowserWorkspaceBackup.merge(pins,backup.pinned);
        int addedPages=mergedPages.size()-pages.size(),addedPins=mergedPins.size()-pins.size();
        String counts=getResources().getQuantityString(R.plurals.browser_workspace_backup_pages,addedPages,addedPages)
                +"\n"+getResources().getQuantityString(R.plurals.browser_workspace_backup_pins,addedPins,addedPins);
        sheet.content.addView(sheet.text(counts,14,theme.ink));
        android.widget.CheckBox options=new Controls.Tick(this);
        options.setText(R.string.browser_workspace_backup_downloads);
        options.setTextColor(theme.ink);options.setMinHeight(dp(48));options.setChecked(true);
        sheet.content.addView(options);
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(getString(R.string.browser_interface_restore),true,false,()->{
            try{
                if(options.isChecked())backup.restoreOptions(getSharedPreferences("browser-download-options",MODE_PRIVATE));
                storeBookmarks(mergedPages);storePinnedPages(mergedPins);
                hlsNotice(getString(R.string.browser_workspace_backup_restored));
            }catch(org.json.JSONException invalid){hlsNotice(getString(R.string.browser_workspace_backup_read_failed));}
        });
        showApproval(sheet);
    }

    private void showDownloadLocation(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_location));
        addMenuBack(sheet,this::showDownloadSettings);
        BrowserDownloadDestination.Location location=BrowserDownloadDestination.Location.current(this);
        EditText folder=new Controls.Field(this);
        folder.setSingleLine();folder.setSaveEnabled(false);
        folder.setHint(R.string.browser_download_folder_hint);
        folder.setText(location.folder);
        sheet.content.addView(sheet.text(getString(R.string.browser_download_subfolder),13,theme.muted));
        sheet.content.addView(folder,new LinearLayout.LayoutParams(-1,dp(52)));
        android.widget.Switch catalog=new Controls.Toggle(this);
        catalog.setText(R.string.browser_download_catalog);catalog.setTextColor(theme.ink);
        catalog.setMinHeight(dp(48));catalog.setChecked(location.catalog);
        sheet.content.addView(catalog);
        String picked=location.pickedFolderLabel();
        if(picked!=null)sheet.content.addView(sheet.text(getString(R.string.browser_download_picked_folder,picked),14,theme.ink));
        sheet.content.addView(sheet.text(getString(R.string.browser_download_picker_scope),13,theme.muted));
        sheetRow(sheet,getString(R.string.browser_download_pick_folder),R.drawable.ic_folder,GroupedSurface.SINGLE,false,()->{
            if(!canChangeDownloadFolder())return;
            try{startActivityForResult(BrowserDownloadFolder.picker(this),PICK_DOWNLOAD_FOLDER);sheet.dismiss();}
            catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_interface_file_picker_unavailable));}
        });
        if(location.usesPickedFolder())sheetRow(sheet,getString(R.string.browser_download_forget_folder),R.drawable.ic_close,
                GroupedSurface.SINGLE,false,()->{if(canChangeDownloadFolder()){sheet.dismiss();changeDownloadFolder(null);}});
        sheetRow(sheet,getString(R.string.browser_download_browse_folder),R.drawable.ic_folder,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();startActivity(MainActivity.browseDownloadLocation(this));});
        sheet.action(getString(R.string.browser_workspace_save),true,false,null).setOnClickListener(v->{
            String name=folder.getText().toString().trim();
            if(!name.isEmpty()&&!BrowserRules.validDownloadName(name)){
                folder.setError(getString(R.string.browser_download_invalid_folder));
                return;
            }
            if(!new BrowserDownloadDestination.Location(name,catalog.isChecked()).save(this)){
                folder.setError(getString(R.string.browser_download_folder_save_failed));
                return;
            }
            sheet.dismiss();showDownloadSettings();
        });
        sheet.show();
    }

    private boolean canChangeDownloadFolder(){
        BrowserDownloadService.Job job=BrowserDownloadService.current();
        if(!updatingDownloadFolder&&(job==null||job.finished()))return true;
        hlsNotice(getString(R.string.browser_download_folder_busy));
        return false;
    }

    private void changeDownloadFolder(Intent selection){
        updatingDownloadFolder=true;
        worker.execute(()->{
            boolean saved;
            try{
                if(selection==null)saved=BrowserDownloadFolder.forget(getApplicationContext());
                else{BrowserDownloadFolder.remember(getApplicationContext(),selection);saved=true;}
            }catch(IOException denied){saved=false;}
            boolean applied=saved;
            main.post(()->{
                updatingDownloadFolder=false;
                if(isDestroyed()||isFinishing())return;
                if(!applied)hlsNotice(getString(R.string.browser_download_picker_failed));
                showDownloadLocation();
            });
        });
    }

    private void showDataLimit(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_data_limit));
        addMenuBack(sheet,this::showDownloadSettings);
        Context app=getApplicationContext();
        BrowserDownloadDataBudget.Limit initial=BrowserDownloadDataSettings.get(app);
        sheet.content.addView(sheet.text(getString(R.string.browser_download_data_scope),13,theme.muted));
        android.widget.RadioGroup scopes=new android.widget.RadioGroup(this);
        scopes.setOrientation(LinearLayout.VERTICAL);
        for(BrowserDownloadDataBudget.Scope scope:BrowserDownloadDataBudget.Scope.values()){
            android.widget.RadioButton choice=new Controls.Choice(this);
            choice.setId(View.generateViewId());choice.setTag(scope);
            switch(scope){
                case EACH_DOWNLOAD: choice.setText(R.string.browser_download_data_per_download);break;
                case DAILY: choice.setText(R.string.browser_download_data_daily);break;
                default: choice.setText(R.string.browser_download_data_off);
            }
            choice.setTextColor(theme.ink);choice.setMinHeight(dp(44));
            scopes.addView(choice,new android.widget.RadioGroup.LayoutParams(-1,-2));
            if(scope==initial.scope)scopes.check(choice.getId());
        }
        sheet.content.addView(scopes);
        EditText size=new Controls.Field(this);
        size.setInputType(InputType.TYPE_CLASS_NUMBER);size.setSingleLine();size.setSaveEnabled(false);
        size.setFilters(new InputFilter[]{new InputFilter.LengthFilter(6)});
        size.setHint(R.string.browser_download_data_size);
        if(initial.bytes>0)size.setText(String.format(Locale.ROOT,"%d",initial.bytes/BrowserDownloadDataSettings.MIB));
        size.setEnabled(initial.scope!=BrowserDownloadDataBudget.Scope.OFF);
        scopes.setOnCheckedChangeListener((group,id)->{
            View selected=group.findViewById(id);
            size.setEnabled(selected!=null&&selected.getTag()!=BrowserDownloadDataBudget.Scope.OFF);
        });
        sheet.content.addView(size,new LinearLayout.LayoutParams(-1,dp(52)));
        TextView usage=sheet.text("",13,theme.muted);
        usage.setVisibility(View.GONE);
        sheet.content.addView(usage);
        Button save=sheet.action(getString(R.string.browser_workspace_save),true,false,null);
        save.setOnClickListener(view->{
            View selected=scopes.findViewById(scopes.getCheckedRadioButtonId());
            if(selected==null)return;
            BrowserDownloadDataBudget.Scope scope=(BrowserDownloadDataBudget.Scope)selected.getTag();
            int amount=(int)(initial.bytes/BrowserDownloadDataSettings.MIB);
            if(scope!=BrowserDownloadDataBudget.Scope.OFF){
                try{amount=Integer.parseInt(size.getText().toString());}
                catch(NumberFormatException invalid){amount=0;}
                if(amount<1||amount>BrowserDownloadDataSettings.MAX_MIB){
                    size.setError(getString(R.string.browser_download_data_invalid,BrowserDownloadDataSettings.MAX_MIB));
                    return;
                }
            }
            int savedAmount=amount;
            save.setEnabled(false);
            worker.execute(()->{
                boolean saved=BrowserDownloadDataSettings.save(app,scope,savedAmount);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    if(saved){sheet.dismiss();showDownloadSettings();}
                    else{
                        save.setEnabled(true);
                        Toast.makeText(this,R.string.browser_download_data_save_failed,Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
        sheet.show();
        worker.execute(()->{
            long counted;
            try{counted=BrowserDownloadDataSettings.budget(app).currentDayBytes();}
            catch(IOException unavailable){counted=-1;}
            long used=counted;
            main.post(()->{
                if(!sheet.isShowing())return;
                usage.setText(used<0?getString(R.string.browser_download_data_usage_unavailable)
                        :getString(R.string.browser_download_data_usage,MainActivity.size(used)));
                usage.setVisibility(View.VISIBLE);
            });
        });
    }

    private void showSpeedLimit(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_speed_limit));
        addMenuBack(sheet,this::showDownloadSettings);
        int initial=BrowserTransferRate.configured(this);
        android.widget.RadioGroup rates=new android.widget.RadioGroup(this);
        rates.setOrientation(LinearLayout.VERTICAL);
        for(int kib:BrowserTransferRate.CHOICES_KIB){
            android.widget.RadioButton choice=new Controls.Choice(this);
            choice.setId(View.generateViewId());choice.setTag(kib);
            choice.setText(kib==0?getString(R.string.browser_download_speed_off)
                    :kib<1024?getString(R.string.browser_download_speed_kib,kib)
                    :getString(R.string.browser_download_speed_mib,kib/1024));
            choice.setTextColor(theme.ink);choice.setMinHeight(dp(44));
            rates.addView(choice,new android.widget.RadioGroup.LayoutParams(-1,-2));
            if(kib==initial)rates.check(choice.getId());
        }
        sheet.content.addView(rates);
        android.widget.Switch all=new Controls.Toggle(this);
        all.setText(R.string.browser_download_speed_apply_all);
        all.setTextColor(theme.ink);all.setMinHeight(dp(48));
        all.setChecked(BrowserTransferRate.shared(this));sheet.content.addView(all);
        sheet.content.addView(sheet.text(getString(R.string.browser_download_speed_scope),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_save),true,false,()->{
            View selected=rates.findViewById(rates.getCheckedRadioButtonId());
            if(selected!=null)BrowserTransferRate.configure(this,(Integer)selected.getTag(),all.isChecked());
            showDownloadSettings();
        });
        sheet.show();
    }

    private void showDownloadNotificationOptions(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_notifications));
        addMenuBack(sheet,this::showDownloadSettings);
        android.widget.Switch results=new Controls.Toggle(this);
        results.setText(R.string.browser_download_results_enabled);
        results.setTextColor(theme.ink);
        results.setChecked(BrowserDownloadService.showResults(this));
        results.setMinHeight(dp(48));
        sheet.content.addView(results);
        downloadToggle(sheet,R.string.browser_download_result_window,R.drawable.ic_windows,"downloadResultWindow");
        sheet.content.addView(sheet.text(getString(R.string.browser_download_wifi_shortcut_title),15,theme.ink));
        sheet.content.addView(sheet.text(getString(R.string.browser_download_wifi_shortcut_scope),13,theme.muted));
        android.widget.RadioGroup wifiChoices=new android.widget.RadioGroup(this);
        BrowserDownloadService.WifiShortcut current=BrowserDownloadService.wifiShortcut(this);
        for(BrowserDownloadService.WifiShortcut mode:BrowserDownloadService.WifiShortcut.values()){
            android.widget.RadioButton choice=new Controls.Choice(this);
            choice.setId(View.generateViewId());
            choice.setText(mode.label);
            choice.setTextColor(theme.ink);
            choice.setMinHeight(dp(48));
            choice.setEnabled(results.isChecked());
            choice.setTag(mode);
            wifiChoices.addView(choice,new android.widget.RadioGroup.LayoutParams(-1,-2));
            if(mode==current)wifiChoices.check(choice.getId());
        }
        wifiChoices.setOnCheckedChangeListener((group,id)->{
            View choice=group.findViewById(id);
            if(choice!=null)BrowserDownloadService.setWifiShortcut(this,(BrowserDownloadService.WifiShortcut)choice.getTag());
        });
        sheet.content.addView(wifiChoices);
        results.setOnCheckedChangeListener((view,enabled)->{
            BrowserDownloadService.setShowResults(this,enabled);
            for(int i=0;i<wifiChoices.getChildCount();i++)wifiChoices.getChildAt(i).setEnabled(enabled);
        });
        sheetRow(sheet,getString(R.string.browser_download_result_alerts),R.drawable.ic_settings_status,GroupedSurface.START,false,
                ()->openDownloadNotificationChannel(true));
        sheetRow(sheet,getString(R.string.browser_download_progress_alerts),R.drawable.ic_settings_status,GroupedSurface.END,false,
                ()->openDownloadNotificationChannel(false));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void openDownloadNotificationChannel(boolean results){
        try{startActivity(BrowserDownloadService.notificationSettings(this,results));}
        catch(android.content.ActivityNotFoundException unavailable){hlsNotice(getString(R.string.browser_workspace_notifications_unavailable));}
    }

    private void showDownloadResult(BrowserDownloadService.Job job){
        if(!foreground||isDestroyed()||isFinishing())return;
        if(!hasWindowFocus()){hlsNotice(job.displayMessage(this));return;}
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_result_title));
        sheet.content.addView(sheet.text(job.name(),15,theme.ink));
        sheet.content.addView(sheet.text(job.displayMessage(this),13,theme.muted));
        if(!showingQueue)sheet.action(getString(R.string.browser_downloads_open),true,false,this::showDownloadQueue);
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        try{showApproval(sheet);}
        catch(android.view.WindowManager.BadTokenException unavailable){/* The Activity was leaving. */}
    }

    private void showBrowserAbout(Runnable parent){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_about));
        addMenuBack(sheet,parent);
        sheet.content.addView(sheet.text(getString(R.string.browser_workspace_about_app,
                BuildConfig.VERSION_NAME,BuildConfig.VERSION_CODE),16,theme.ink));
        android.content.pm.PackageInfo provider=androidx.webkit.WebViewCompat.getCurrentWebViewPackage(this);
        if(provider!=null)sheet.content.addView(sheet.text(getString(R.string.browser_workspace_about_webview,
                provider.versionName),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void editAdRules(){
        editAdRules(getPreferences(MODE_PRIVATE).getString("adHostRules",""));
    }

    private void editAdRules(String rules){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_workspace_ad_rules));
        addMenuBack(sheet,this::showBrowserSettings);
        sheet.content.addView(sheet.text(getString(R.string.browser_workspace_ad_rules_help),13,theme.muted));
        EditText input=new Controls.Field(this);
        input.setGravity(Gravity.TOP);input.setMinLines(4);input.setMaxLines(8);input.setTextColor(theme.ink);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(BrowserAdFilter.MAX_RULE_TEXT)});
        input.setText(rules);
        sheet.content.addView(input,new LinearLayout.LayoutParams(-1,-2));
        sheet.action(getString(R.string.browser_workspace_import_ad_rules),false,false,()->chooseTextFile(IMPORT_AD_RULES));
        sheet.action(getString(R.string.browser_workspace_save_ad_rules),true,false,()->{
            saveAdRules(input.getText().toString());
            showBrowserSettings();
        });
        sheet.show();
    }

    private void saveAdRules(String rules){
        adFilter=new BrowserAdFilter(rules);
        getPreferences(MODE_PRIVATE).edit().putString("adHostRules",rules).apply();
        for(BrowserTab tab:sessions)applyAdStyles(tab);
    }

    private void showPageResources(PageContext page){
        if(!page.stillCurrent())return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_page_resources));
        addMenuBack(sheet,()->showPageActions(true));
        List<URI> requests=page.tab.mediaEvidence.observedResources(page.tab.mediaGeneration);
        if(requests.isEmpty())sheet.content.addView(sheet.text(getString(R.string.browser_interface_no_observed_resources),14,theme.muted));
        java.util.Set<String> informationalPaths=new java.util.HashSet<>();
        for(URI uri:requests){
            String path=uri.getRawPath();
            String title=uri.getRawAuthority()+(path==null||path.isEmpty()?"/":path);
            TextView row;
            if(BrowserRules.publicFileLink(uri.toASCIIString())!=null){
                row=sheetRow(sheet,title,R.drawable.ic_document,GroupedSurface.SINGLE,false,
                        ()->{sheet.dismiss();if(page.stillCurrent())reviewLongLink(page,uri);});
                row.getLayoutParams().height=ViewGroup.LayoutParams.WRAP_CONTENT;
            }else{
                if(!informationalPaths.add(title))continue;
                row=sheet.text(title,14,theme.muted);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinHeight(dp(44));
                row.setPaddingRelative(dp(12),0,dp(12),0);
                sheet.content.addView(row);
            }
            row.setSingleLine(false);
            row.setMaxLines(3);
            row.setEllipsize(TextUtils.TruncateAt.END);
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void reviewFreshPageSource(PageContext page){
        URI target=BrowserPublicPageSource.reviewAddress(page.page);
        if(privateWindow()||target==null||!reviewablePage(page))return;
        AppSheet review=new AppSheet(this,getString(R.string.browser_fresh_source));
        review.content.addView(review.text(getString(R.string.browser_fresh_source_detail),14,theme.muted));
        review.content.addView(review.text(target.toASCIIString(),14,theme.ink));
        review.action(getString(R.string.browser_workspace_cancel),false,false,null);
        review.action(getString(R.string.browser_fresh_source_fetch),true,false,()->{
            review.dismiss();
            if(reviewablePage(page))fetchReviewedPageSource(page,target);
        });
        showApproval(review);
    }

    private void fetchReviewedPageSource(PageContext page,URI target){
        BrowserPublicPageSource.Request request=new BrowserPublicPageSource.Request(target);
        AppSheet busy=new AppSheet(this,getString(R.string.browser_fresh_source));
        busy.content.addView(busy.text(getString(R.string.browser_fresh_source_loading),14,theme.muted));
        busy.action(getString(R.string.browser_workspace_cancel),false,false,null);
        showApproval(busy,request::close);
        try{
            mediaWorker.execute(()->{
                String content;
                try{content=request.read();}
                catch(IOException|RuntimeException unavailable){content=null;}
                String received=content;
                runOnUiThread(()->{
                    if(!busy.isShowing())return;
                    busy.dismiss();
                    if(!reviewablePage(page))return;
                    if(received==null){hlsNotice(getString(R.string.browser_fresh_source_unavailable));return;}
                    AppSheet result=new AppSheet(this,getString(R.string.browser_fresh_source));
                    result.content.addView(result.text(getString(R.string.browser_fresh_source_result),14,theme.muted));
                    TextView body=result.text(received,12,theme.ink);
                    body.setTypeface(android.graphics.Typeface.MONOSPACE);
                    body.setTextIsSelectable(true);
                    result.content.addView(body);
                    result.action(getString(R.string.browser_workspace_done),true,false,null);
                    showApproval(result);
                });
            });
        }catch(java.util.concurrent.RejectedExecutionException unavailable){
            busy.dismiss();
            hlsNotice(getString(R.string.browser_fresh_source_unavailable));
        }
    }

    private void readPage(PageContext page,boolean source){
        extractPageText(page,source,text->{
            AppSheet sheet=new AppSheet(this,source?getString(R.string.browser_interface_page_source):getString(R.string.browser_interface_reader_mode));
            addMenuBack(sheet,()->showPageActions(true));
            if(source)sheet.content.addView(sheet.text(getString(R.string.browser_interface_current_markup),12,theme.muted));
            TextView body=sheet.text(text,source?12:16,theme.ink);
            body.setTextIsSelectable(true);
            if(source)body.setTypeface(android.graphics.Typeface.MONOSPACE);
            sheet.content.addView(body);
            if(text.length()==BrowserSavedPages.TEXT_LIMIT)sheet.content.addView(sheet.text(getString(R.string.browser_interface_source_preview_limit),12,theme.muted));
            if(source)sheet.action(getString(R.string.browser_interface_share_source),false,false,()->{
                Intent send=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,text);
                startActivity(Intent.createChooser(send,getString(R.string.browser_interface_share_page_source)));
            });
            else sheet.action(getString(R.string.browser_interface_offline_text),false,false,()->saveOfflinePage(page,text));
            sheet.action(getString(R.string.browser_workspace_done),true,false,null);
            showApproval(sheet);
        });
    }

    @androidx.annotation.RequiresApi(31)
    private void choosePageTranslation(PageContext page){
        if(!reviewablePage(page)||chromeSheetShowing())return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_page_translate));
        sheet.content.addView(sheet.text(getString(R.string.browser_page_translate_intro),14,theme.muted));
        TextView status=sheet.text(getString(R.string.browser_page_translate_loading),14,theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        Button translate=sheet.action(getString(R.string.browser_page_translate_start),true,false,null);
        translate.setEnabled(false);
        showTranslationApproval(sheet,null);
        Context app=getApplicationContext();
        worker.execute(()->{
            List<BrowserPageTranslation.Pair> installed=BrowserPageTranslation.installed(app);
            main.post(()->{
                if(!sheet.isShowing()||!reviewablePage(page))return;
                if(installed.isEmpty()){
                    status.setText(R.string.browser_page_translate_unavailable);
                    return;
                }
                java.util.Locale locale=getResources().getConfiguration().getLocales().get(0);
                java.text.Collator order=java.text.Collator.getInstance(locale);
                installed.sort((left,right)->{
                    int first=order.compare(left.from.getDisplayName(locale),right.from.getDisplayName(locale));
                    return first!=0?first:order.compare(left.to.getDisplayName(locale),right.to.getDisplayName(locale));
                });
                List<String> labels=new ArrayList<>();
                for(BrowserPageTranslation.Pair pair:installed){
                    labels.add(getString(R.string.browser_page_translate_pair,pair.from.getDisplayName(locale),
                            pair.to.getDisplayName(locale)));
                }
                ChipGroup options=new ChipGroup(this,sheet.theme,labels.toArray(new String[0]),-1,at->translate.setEnabled(true));
                status.setText(R.string.browser_page_translate_select_pair);
                sheet.content.addView(options);
                translate.setOnClickListener(v->{
                    int selected=options.selected();
                    sheet.dismiss();
                    if(selected<0||selected>=installed.size()||!reviewablePage(page))return;
                    extractPageText(page,false,BrowserPageTranslationText.MAX_SOURCE+1,
                            text->showPageTranslation(page,installed.get(selected),text));
                });
            });
        });
    }

    @androidx.annotation.RequiresApi(31)
    private void showPageTranslation(PageContext page,BrowserPageTranslation.Pair pair,String source){
        if(!reviewablePage(page))return;
        BrowserPageTranslationText text=new BrowserPageTranslationText(source);
        BrowserPageTranslation.Session session=new BrowserPageTranslation.Session();
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_page_translate));
        TextView status=sheet.text(getString(R.string.browser_page_translate_progress),13,theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        if(text.limited)sheet.content.addView(sheet.text(getResources().getQuantityString(R.plurals.browser_page_translate_limited,
                BrowserPageTranslationText.MAX_SOURCE,BrowserPageTranslationText.MAX_SOURCE),13,theme.muted));
        TextView body=sheet.text(text.original,16,theme.ink);
        body.setTextIsSelectable(true);
        body.setSaveFromParentEnabled(false);
        body.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        body.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        sheet.content.addView(body);
        Button toggle=sheet.action(getString(R.string.browser_page_translate_original),false,false,null);
        toggle.setVisibility(View.GONE);
        sheet.action(getString(R.string.browser_workspace_done),true,false,null);
        showTranslationApproval(sheet,session::close);
        session.start(getApplicationContext(),pair,text,()->sheet.isShowing()&&page.stillCurrent(),translated->{
            if(!sheet.isShowing()||!page.stillCurrent())return;
            if(translated==null||translated.equals(text.original)){
                status.setText(translated==null?R.string.browser_page_translate_failed:R.string.browser_page_translate_unchanged);
                return;
            }
            status.setVisibility(View.GONE);
            body.setText(translated);
            toggle.setVisibility(View.VISIBLE);
            toggle.setOnClickListener(v->{
                boolean showTranslation=toggle.isSelected();
                toggle.setSelected(!showTranslation);
                body.setText(showTranslation?translated:text.original);
                toggle.setText(showTranslation?R.string.browser_page_translate_original:R.string.browser_page_translate_result);
            });
        });
    }

    private void showTranslationApproval(AppSheet sheet,Runnable onDismiss){
        pageTranslationSheet=sheet;
        showApproval(sheet,()->{
            if(pageTranslationSheet==sheet)pageTranslationSheet=null;
            if(onDismiss!=null)onDismiss.run();
        });
    }

    private void closePageTranslation(){
        if(pageTranslationSheet!=null)pageTranslationSheet.dismiss();
    }

    private void extractPageText(PageContext page,boolean source,java.util.function.Consumer<String> result){
        extractPageText(page,source,BrowserSavedPages.TEXT_LIMIT,result);
    }

    private void extractPageText(PageContext page,boolean source,int limit,java.util.function.Consumer<String> result){
        if(!page.stillCurrent()||!javaScriptEnabled)return;
        String bound=".slice(0,"+limit+")";
        String script=source
                ?"(document.documentElement?.outerHTML || '')"+bound
                :"((document.querySelector('article') || document.querySelector('main') || document.body)?.innerText || '')"+bound;
        page.view.evaluateJavascript(script,value->{
            if(!page.stillCurrent()||chromeSheetShowing())return;
            String text;
            try{
                Object decoded=new org.json.JSONTokener(value).nextValue();
                if(!(decoded instanceof String)||((String)decoded).trim().isEmpty()){
                    hlsNotice(getString(R.string.browser_interface_page_no_text));
                    return;
                }
                text=(String)decoded;
            }catch(org.json.JSONException|NullPointerException unavailable){
                hlsNotice(getString(R.string.browser_interface_page_read_failed));
                return;
            }
            result.accept(text);
        });
    }

    private void saveOfflinePage(PageContext page,String text){
        if(!page.stillCurrent())return;
        String title=savedPageTitle(page);
        BrowserSavedPages saved=new BrowserSavedPages(getApplicationContext());
        worker.execute(()->{
            String result;
            try{saved.save(page.page,title,text);result=getString(R.string.browser_interface_offline_text_saved);}
            catch(IOException problem){result=BrowserDownloadMessages.display(this,problem.getMessage());}
            String message=result;
            main.post(()->{if(foreground&&!isFinishing())hlsNotice(message);});
        });
    }

    private String savedPageTitle(PageContext page){
        String current=page.view.getTitle();
        String display=current==null?"":current.replaceAll("[\\p{Cc}\\p{Cf}]"," ").trim();
        return display.isEmpty()?page.page.getHost():display.substring(0,Math.min(180,display.length()));
    }

    private void savePageArchive(PageContext page){
        if(!page.stillCurrent())return;
        String title=savedPageTitle(page);
        if(!javaScriptEnabled){capturePageArchive(page,title,title);return;}
        String content="((document.querySelector('article') || document.querySelector('main') || document.body)?.innerText || '')"
                +".slice(0,"+BrowserSavedPages.TEXT_LIMIT+")";
        page.view.evaluateJavascript(content,value->{
            String text=title;
            if(value!=null)try{
                Object result=new org.json.JSONTokener(value).nextValue();
                if(result instanceof String&&!((String)result).trim().isEmpty())text=(String)result;
            }catch(org.json.JSONException unreadable){/* The saved layout is still available. */}
            capturePageArchive(page,title,text);
        });
    }

    private void capturePageArchive(PageContext page,String title,String text){
        if(!page.stillCurrent())return;
        BrowserSavedPages saved=new BrowserSavedPages(getApplicationContext());
        File draft;
        try{draft=saved.archiveDraft();}
        catch(IOException unavailable){hlsNotice(getString(R.string.browser_save_page_archive_failed));return;}
        try{
            page.view.saveWebArchive(draft.getAbsolutePath(),false,output->{
                if(!page.stillCurrent()||isDestroyed()||worker.isShutdown()){
                    draft.delete();
                    return;
                }
                if(!draft.getAbsolutePath().equals(output)){
                    draft.delete();
                    hlsNotice(getString(R.string.browser_save_page_archive_failed));
                    return;
                }
                worker.execute(()->{
                    int message=R.string.browser_save_page_archive_success;
                    try{saved.save(page.page,title,text,draft);}
                    catch(IOException problem){draft.delete();message=R.string.browser_save_page_archive_failed;}
                    int result=message;
                    main.post(()->{if(foreground&&!isFinishing())hlsNotice(getString(result));});
                });
            });
        }catch(RuntimeException unavailable){draft.delete();hlsNotice(getString(R.string.browser_save_page_archive_failed));}
    }

    private void showSavedPages(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_saved_pages));
        addMenuBack(sheet,this::showPageActions);
        sheet.content.addView(sheet.text(getString(R.string.browser_interface_saved_loading),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        showApproval(sheet);
        BrowserSavedPages saved=new BrowserSavedPages(getApplicationContext());
        worker.execute(()->{
            List<BrowserSavedPages.Page> pages=saved.list();
            main.post(()->{
                if(!sheet.isShowing()||isFinishing())return;
                sheet.content.removeAllViews();
                if(pages.isEmpty())sheet.content.addView(sheet.text(getString(R.string.browser_interface_saved_empty),14,theme.muted));
                for(int i=0;i<pages.size();i++){
                    BrowserSavedPages.Page page=pages.get(i);
                    sheetRow(sheet,page.title+"\n"+page.address.getHost(),R.drawable.ic_document,
                            GroupedSurface.position(i,pages.size()),false,()->{
                                sheet.dismiss();
                                showSavedPage(saved,page);
                            });
                }
            });
        });
    }

    private void showSavedPage(BrowserSavedPages saved,BrowserSavedPages.Page page){
        AppSheet sheet=new AppSheet(this,page.title);
        addMenuBack(sheet,this::showSavedPages);
        sheet.content.addView(sheet.text(getString(R.string.browser_interface_saved_site, page.address.getHost()),13,theme.muted));
        TextView body=sheet.text(page.text,16,theme.ink);
        body.setTextIsSelectable(true);
        sheet.content.addView(body);
        if(page.archive!=null)sheet.action(getString(R.string.browser_open_saved_layout),true,false,()->showSavedArchive(saved,page));
        sheet.action(getString(R.string.browser_interface_remove),false,true,()->{
            AppSheet review=new AppSheet(this,getString(R.string.browser_interface_remove_saved_title));
            addMenuBack(review,()->showSavedPage(saved,page));
            review.action(getString(R.string.browser_workspace_cancel),false,false,()->showSavedPage(saved,page));
            review.action(getString(R.string.browser_interface_remove),true,true,()->worker.execute(()->{
                boolean removed=saved.remove(page);
                main.post(()->{
                    if(!foreground||isFinishing())return;
                    if(!removed)hlsNotice(getString(R.string.browser_interface_saved_changed));
                    showSavedPages();
                });
            }));
            showApproval(review);
        });
        sheet.action(getString(R.string.browser_workspace_done),true,false,null);
        showApproval(sheet);
    }

    @SuppressWarnings("deprecation")
    private void showSavedArchive(BrowserSavedPages saved,BrowserSavedPages.Page page){
        if(saved.archive(page.archive)==null){
            showSavedPage(saved,page);
            return;
        }
        AppSheet sheet=new AppSheet(this,page.title,true);
        addMenuBack(sheet,()->showSavedPage(saved,page));
        Uri allowed=BrowserSavedArchiveProvider.address(this,page.archive);
        WebView archivedView;
        try{archivedView=new WebView(this);}
        catch(RuntimeException unavailable){showSavedPage(saved,page);return;}
        archivedView.setContentDescription(getString(R.string.browser_saved_layout_description));
        WebSettings settings=archivedView.getSettings();
        settings.setJavaScriptEnabled(false);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setBlockNetworkLoads(true);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        archivedView.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){return true;}
            @Override public boolean shouldOverrideUrlLoading(WebView view,String url){return true;}
            @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                if(request.isForMainFrame()&&allowed.equals(request.getUrl())&&"GET".equals(request.getMethod())
                        &&!request.isRedirect())return null;
                return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onReceivedError(WebView view,WebResourceRequest request,WebResourceError error){
                if(request.isForMainFrame()&&sheet.isShowing()){
                    sheet.content.removeView(view);
                    sheet.content.addView(sheet.text(getString(R.string.browser_open_saved_layout_failed),14,theme.muted));
                }
            }
        });
        sheet.content.addView(archivedView,new LinearLayout.LayoutParams(-1,-1));
        showApproval(sheet);
        sheet.setOnDismissListener(dialog->{
            if(approval==sheet)approval=null;
            sheet.content.removeView(archivedView);
            archivedView.stopLoading();
            archivedView.destroy();
        });
        archivedView.loadUrl(allowed.toString());
    }

    private void collectPageLinks(PageContext page){
        if(!page.stillCurrent()||!javaScriptEnabled)return;
        page.view.evaluateJavascript("Array.prototype.slice.call(document.links,0,250).map(link=>link.href).join('\\n').slice(0,65536)",value->{
            if(!page.stillCurrent()||chromeSheetShowing())return;
            try{
                Object decoded=new org.json.JSONTokener(value).nextValue();
                if(decoded instanceof String)reviewLinks((String)decoded,false);
                else hlsNotice(getString(R.string.browser_interface_no_links_read));
            }catch(org.json.JSONException|NullPointerException invalid){
                hlsNotice(getString(R.string.browser_interface_no_links_read));
            }
        });
    }

    private void printPage(PageContext page){
        if(!page.stillCurrent())return;
        android.print.PrintManager print=getSystemService(android.print.PrintManager.class);
        if(print==null)return;
        try{print.print(page.page.getHost(),page.view.createPrintDocumentAdapter(page.page.getHost()),null);}
        catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_interface_printing_unavailable));}
    }

    private void copyOpenTabAddresses(){
        List<String> addresses=new ArrayList<>();
        for(BrowserTab tab:sessions){
            URI url=tab.pendingLink!=null?tab.pendingLink:BrowserRules.browsingHttps(tab.loadedAddress);
            if(url!=null)addresses.add(url.toASCIIString());
        }
        if(!addresses.isEmpty()){
            ClipboardManager clipboard=getSystemService(ClipboardManager.class);
            if(clipboard!=null)clipboard.setPrimaryClip(ClipData.newPlainText(BrowserActivity.this.getString(R.string.browser_ui_tab_links),String.join("\n",addresses)));
        }
    }

    private static String historyUrl(WebBackForwardList list,int index){
        if(index<0||index>=list.getSize())return null;
        WebHistoryItem item=list.getItemAtIndex(index);
        return item==null?null:item.getUrl();
    }

    private boolean showPageHistory(){
        if(chromeSheetShowing()||findPage!=null||fullscreen!=null)return false;
        PageContext source=currentPage();
        if(source==null||source.tab.handoffBlocked||source.view.getProgress()!=100
                ||(!source.view.canGoBack()&&!source.view.canGoForward()))return false;
        WebBackForwardList stack=source.view.copyBackForwardList();
        if(!source.url.equals(historyUrl(stack,stack.getCurrentIndex())))return false;
        List<BrowserTabHistory.Entry> entries=BrowserTabHistory.snapshot(stack.getCurrentIndex(),stack.getSize(),i->historyUrl(stack,i));
        if(entries.isEmpty())return false;
        showControls();leaveAddress();
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_tab_pages));
        TextView note=sheet.text(getString(R.string.browser_interface_tab_navigation_help),13,theme.muted);
        note.setPaddingRelative(dp(8),0,dp(8),dp(8));sheet.content.addView(note);
        for(boolean back:new boolean[]{true,false}){
            List<BrowserTabHistory.Entry> section=new ArrayList<>();
            for(BrowserTabHistory.Entry entry:entries)if((entry.to<entry.from)==back)section.add(entry);
            if(section.isEmpty())continue;
            TextView heading=sheet.text(back?getString(R.string.browser_interface_earlier):getString(R.string.browser_interface_later),13,theme.muted);
            heading.setPaddingRelative(dp(8),dp(8),dp(8),dp(8));sheet.content.addView(heading);
            for(int i=0;i<section.size();i++){
                BrowserTabHistory.Entry entry=section.get(i);
                Button row=sheetRow(sheet,entry.label,back?R.drawable.ic_back:R.drawable.ic_chevron_right,
                        GroupedSurface.position(i,section.size()),false,()->{
                            sheet.dismiss();
                            if(!source.stillCurrent()||source.tab.handoffBlocked||source.view.getProgress()!=100)return;
                            WebBackForwardList fresh=source.view.copyBackForwardList();
                            if(!source.url.equals(historyUrl(fresh,fresh.getCurrentIndex())))return;
                            int offset=entry.offset(fresh.getCurrentIndex(),fresh.getSize(),j->historyUrl(fresh,j));
                            if(offset==0||!source.view.canGoBackOrForward(offset))return;
                            leaveAddress();beginNavigation(source.tab);source.view.goBackOrForward(offset);
                        });
                row.setSingleLine();
                row.setEllipsize(TextUtils.TruncateAt.END);
            }
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        historyPicker=sheet;
        sheet.setOnDismissListener(d->{if(historyPicker==sheet)historyPicker=null;});
        sheet.show();
        return true;
    }

    private void createFindBar(){
        findBar=new LinearLayout(this);findBar.setGravity(Gravity.CENTER_VERTICAL);
        findBar.setPaddingRelative(dp(6),0,dp(6),0);findBar.setBackgroundColor(theme.chrome);
        findText=new Controls.Field(this);
        findText.setTextSize(14);findText.setSingleLine();findText.setTextColor(theme.ink);
        findText.setTypeface(getResources().getFont(R.font.inter));findText.setHintTextColor(theme.muted);
        findText.setHint(getString(R.string.browser_interface_find_hint));findText.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        findText.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        findText.setSaveEnabled(false);findText.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if(Build.VERSION.SDK_INT>=30)findText.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        findText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        findText.setBackground(theme.searchFieldBackground(dp(22),dp(1)));findText.setPaddingRelative(dp(10),0,dp(10),0);
        findBar.addView(findText,new LinearLayout.LayoutParams(0,dp(48),1));
        findText.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){
                if(findPage==null)return;
                findGeneration++;main.removeCallbacks(findSoon);resetMatches("");
                if(s.length()==0){findPage.view.clearMatches();return;}
                main.postDelayed(findSoon,130);
            }
            @Override public void afterTextChanged(Editable text){}
        });
        findText.setOnEditorActionListener((field,id,event)->{
            if(id!=EditorInfo.IME_ACTION_SEARCH && (event==null||event.getKeyCode()!=KeyEvent.KEYCODE_ENTER))return false;
            if(event==null||event.getAction()==KeyEvent.ACTION_UP){main.removeCallbacks(findSoon);searchPage();}
            return true;
        });
        matchStatus=label("",theme.muted,12);
        matchStatus.setGravity(Gravity.CENTER);matchStatus.setSingleLine();matchStatus.setEllipsize(TextUtils.TruncateAt.END);
        matchStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        findBar.addView(matchStatus,new LinearLayout.LayoutParams(dp(56),dp(48)));
        findPrevious=iconButton(getString(R.string.browser_interface_previous_match),R.drawable.ic_chevron_right,false,v->moveFind(false));
        // Mirror a square glyph while keeping the same 48 dp touch bounds.
        findPrevious.setScaleX(-1f);
        findNext=iconButton(getString(R.string.browser_interface_next_match),R.drawable.ic_chevron_right,false,v->moveFind(true));
        findBar.addView(findPrevious,new LinearLayout.LayoutParams(dp(48),dp(48)));
        findBar.addView(findNext,new LinearLayout.LayoutParams(dp(48),dp(48)));
        findBar.addView(iconButton(getString(R.string.browser_interface_close_find),R.drawable.ic_close,false,v->closeFind()),
                new LinearLayout.LayoutParams(dp(48),dp(48)));
        resetMatches("");findBar.setVisibility(View.GONE);
        root.addView(findBar,new LinearLayout.LayoutParams(-1,dp(48)));
    }

    private void openFind(PageContext page){
        if(!page.stillCurrent())return;
        closeFind();leaveAddress();showControls();
        findPage=page;findBar.setVisibility(View.VISIBLE);findText.requestFocus();
        InputMethodManager keyboard=getSystemService(InputMethodManager.class);
        if(keyboard!=null)findText.post(()->{if(findPage==page)keyboard.showSoftInput(findText,InputMethodManager.SHOW_IMPLICIT);});
        refreshBrowserBack();
    }

    private void resetMatches(String text){
        matchStatus.setText(text);
        matchStatus.setContentDescription(text.isEmpty()?null:text);
        findPrevious.setEnabled(false);findNext.setEnabled(false);
    }

    private void searchPage(){
        PageContext page=findPage;
        if(page==null||!page.stillCurrent()){closeFind();return;}
        String term=findText.getText().toString();
        if(term.isEmpty()){page.view.clearMatches();resetMatches("");return;}
        long token=++findGeneration;
        resetMatches("…");
        page.view.setFindListener((index,total,done)->{
            if(done&&findPage==page&&token==findGeneration&&page.stillCurrent()){
                matchStatus.setText(total>0?(index+1)+"/"+total:"0");
                matchStatus.setContentDescription(total>0?getString(R.string.browser_interface_match_count, index+1, total):getString(R.string.browser_interface_no_matches));
                findPrevious.setEnabled(total>1);findNext.setEnabled(total>1);
            }
        });
        page.view.findAllAsync(term); // WebView's local page search; no new address or request.
    }

    private void moveFind(boolean forward){
        PageContext page=findPage;
        if(page!=null&&page.stillCurrent())page.view.findNext(forward);
        else closeFind();
    }

    private void closeFind(){
        PageContext previous=findPage;
        if(previous==null)return;
        findPage=null;findGeneration++;main.removeCallbacks(findSoon);
        if(previous.tab.view==previous.view){
            previous.view.setFindListener(null);previous.view.clearMatches();
        }
        if(findText.hasFocus()){
            InputMethodManager keyboard=getSystemService(InputMethodManager.class);
            if(keyboard!=null)keyboard.hideSoftInputFromWindow(findText.getWindowToken(),0);
            root.requestFocus();
        }
        findText.setText("");resetMatches("");findBar.setVisibility(View.GONE);
        refreshBrowserBack();
    }

    private void reviewSiteMode(PageContext page){
        if(!page.stillCurrent()||page.tab.desktopAgent==null||page.view.getProgress()!=100)return;
        closeFind();
        boolean desktop=!page.tab.desktop;
        AppSheet dialog=new AppSheet(this,desktop?getString(R.string.browser_interface_desktop_site_review):getString(R.string.browser_interface_mobile_site_review));
        dialog.content.addView(dialog.text(getString(desktop?R.string.browser_interface_desktop_site_detail
                :R.string.browser_interface_mobile_site_detail),14,theme.ink));
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        dialog.action(desktop?getString(R.string.browser_interface_desktop_site_action):getString(R.string.browser_interface_mobile_site_action),true,false,()->{
            if(!page.stillCurrent()||page.view.getProgress()!=100)return;
            // WebView may restart an in-progress load from setUserAgentString; never change it while loading.
            page.view.stopLoading();
            leaveAddress();
            page.tab.desktop=desktop;
            applySiteMode(page.tab,page.view.getSettings(),desktop);
            // Open the checked URL as a fresh navigation; do not replay a past POST.
            navigate(page.page);
        });
        showApproval(dialog);
    }

    private static void applySiteMode(BrowserTab tab,WebSettings settings,boolean desktop){
        settings.setUserAgentString(desktop?tab.desktopAgent:tab.mobileAgent);
        settings.setUseWideViewPort(desktop||tab.mobileWide);
        settings.setLoadWithOverviewMode(desktop||tab.mobileOverview);
    }

    private void reviewPageLink(PageContext page,boolean share){
        if(!page.stillCurrent())return;
        closeFind();
        AppSheet dialog=new AppSheet(this,share?getString(R.string.browser_interface_share_link_review):getString(R.string.browser_interface_copy_link_review));
        dialog.content.addView(dialog.text(getString(R.string.browser_interface_link_privacy),14,theme.muted));
        TextView link=dialog.text(page.url,14,theme.ink);
        dialog.content.addView(link);
        if(share&&reviewablePage(page)){
            sheetRow(dialog,getString(R.string.browser_share_open_in_browser),R.drawable.ic_browser_external,
                    GroupedSurface.SINGLE,false,()->{
                        dialog.dismiss();
                        if(reviewablePage(page))openReviewedAddress(page.url);
                    });
        }
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        dialog.action(share?getString(R.string.browser_open_site_app_choose):getString(R.string.browser_interface_copy_link),true,false,()->{
            if(!page.stillCurrent())return;
            if(share){
                Intent text=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,page.url);
                try{startActivity(Intent.createChooser(text,getString(R.string.browser_interface_share_page_link)));}
                catch(RuntimeException unavailable){Toast.makeText(this,getString(R.string.browser_interface_no_share_app),Toast.LENGTH_SHORT).show();}
            }else{
                ClipboardManager clipboard=getSystemService(ClipboardManager.class);
                if(clipboard==null)return;
                ClipData clip=ClipData.newPlainText(BrowserActivity.this.getString(R.string.browser_ui_page_link),page.url);
                PersistableBundle metadata=new PersistableBundle();
                metadata.putBoolean("android.content.extra.IS_SENSITIVE",true);
                clip.getDescription().setExtras(metadata);
                try{
                    clipboard.setPrimaryClip(clip);
                    if(Build.VERSION.SDK_INT<33)Toast.makeText(this,getString(R.string.browser_interface_link_copied),Toast.LENGTH_SHORT).show();
                }catch(RuntimeException unavailable){Toast.makeText(this,getString(R.string.browser_interface_link_copy_failed),Toast.LENGTH_SHORT).show();}
            }
        });
        showApproval(dialog);
    }

    private boolean reviewablePage(PageContext page){
        return page!=null&&page.stillCurrent()&&!page.tab.handoffBlocked&&page.tab.notice.isEmpty()
                &&notice.getVisibility()!=View.VISIBLE&&page.view.getProgress()==100
                &&page.url.startsWith("https://");
    }

    private boolean canRetryGoogleSearch(PageContext page){
        return page!=null&&page.stillCurrent()&&!page.tab.handoffBlocked&&BrowserRules.googleVerification(page.page)
                &&BrowserRules.typedGoogleSearch(page.tab.submittedGoogleSearch);
    }

    private void reviewGoogleSearch(PageContext page){
        if(!canRetryGoogleSearch(page))return;
        URI query=page.tab.submittedGoogleSearch;
        AppSheet dialog=new AppSheet(this,getString(R.string.browser_interface_search_handoff_review));
        dialog.content.addView(dialog.text(getString(R.string.browser_interface_search_handoff_detail),14,theme.muted));
        dialog.content.addView(dialog.text(query.toASCIIString(),14,theme.ink));
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        dialog.action(getString(R.string.browser_interface_choose_browser),true,false,()->{
            if(canRetryGoogleSearch(page)&&query.equals(page.tab.submittedGoogleSearch))openReviewedAddress(query.toASCIIString());
        });
        showApproval(dialog);
    }

    private void reviewExternalPage(PageContext page){
        if(!reviewablePage(page))return;
        closeFind();leaveAddress();
        AppSheet dialog=new AppSheet(this,getString(R.string.browser_open_site_app_review));
        dialog.content.addView(dialog.text(getString(R.string.browser_open_site_app_scope),14,theme.muted));
        dialog.content.addView(dialog.text(page.url,14,theme.ink));
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        dialog.action(getString(R.string.browser_open_site_app_choose),true,false,()->{
            if(!reviewablePage(page))return;
            openReviewedAddress(page.url);
        });
        showApproval(dialog);
    }

    private void reviewExternalSignIn(PageContext page){
        reviewExternalSignIn(page,false);
    }

    private void reviewExternalSignIn(PageContext page,boolean passwordManager){
        if(privateWindow()||!reviewablePage(page))return;
        String address=passwordManager
                ?BrowserExternalLink.signInAddress("https://"+page.page.getRawAuthority()+"/")
                :BrowserExternalLink.signInAddress(page.url);
        if(address==null)return;
        closeFind();leaveAddress();
        AppSheet dialog=new AppSheet(this,getString(passwordManager?R.string.browser_external_password_manager:R.string.browser_sign_in_title));
        dialog.content.addView(dialog.text(getString(passwordManager?R.string.browser_external_password_detail:R.string.browser_sign_in_detail),14,theme.muted));
        dialog.content.addView(dialog.text(address,14,theme.ink));
        List<android.content.pm.ResolveInfo> browsers=BrowserExternalLink.signInBrowsers(this,address);
        if(browsers.isEmpty()){
            dialog.content.addView(dialog.text(getString(R.string.browser_sign_in_no_browser),14,theme.muted));
        }
        for(int i=0;i<browsers.size();i++){
            android.content.pm.ResolveInfo browser=browsers.get(i);
            String provider=browser.activityInfo.packageName;
            String label=browser.loadLabel(getPackageManager()).toString();
            sheetRow(dialog,label,R.drawable.ic_browser_external,GroupedSurface.position(i,browsers.size()),false,()->{
                dialog.dismiss();
                if(!reviewablePage(page))return;
                Intent tab=BrowserExternalLink.signInTab(address,provider);
                if(tab==null)return;
                try{startActivity(tab);}
                catch(android.content.ActivityNotFoundException|SecurityException unavailable){
                    hlsNotice(getString(R.string.browser_sign_in_no_browser));
                }
            });
        }
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        showApproval(dialog);
    }

    private void openReviewedAddress(String address){
        Intent chooser=BrowserExternalLink.chooser(address);
        if(chooser==null)return;
        try{startActivity(chooser);}
        catch(RuntimeException unavailable){Toast.makeText(this,getString(R.string.browser_interface_no_https_app),Toast.LENGTH_SHORT).show();}
    }

    private boolean chromeSheetShowing(){
        return fullscreenConsent!=null||(hlsSheet!=null&&hlsSheet.isShowing())||(tabPicker!=null&&tabPicker.isShowing())||(pagePicker!=null&&pagePicker.isShowing())
                ||(bookmarkPicker!=null&&bookmarkPicker.isShowing())||(linkPicker!=null&&linkPicker.isShowing())
                ||(mediaPicker!=null&&mediaPicker.isShowing())||(historyPicker!=null&&historyPicker.isShowing())
                ||(approval!=null&&approval.isShowing());
    }

    private List<URI> bookmarks(){return uris(library().bookmarks(""));}

    /** Adds what is new; restoring a backup never removes a bookmark. */
    private void storeBookmarks(List<URI> pages){
        Set<URI> known=new HashSet<>(bookmarks());
        for(int i=pages.size()-1;i>=0;i--)if(!known.contains(pages.get(i)))library().bookmark(pages.get(i).toASCIIString(),"",true);
    }

    private void showBookmarks(){
        if(chromeSheetShowing())return;
        showControls();
        pages().bookmarks();
    }
    /** The star of the page: on when it is saved, and one press changes it. */
    private void toggleBookmark(PageContext page){
        if(!page.stillCurrent())return;
        String address=page.page.toASCIIString();
        boolean on=!library().bookmarked(address);
        if(library().bookmark(address,page.view.getTitle(),on))hlsNotice(getString(on?R.string.browser_interface_bookmark_saved:R.string.browser_bookmark_removed));
    }

    private Button sheetRow(AppSheet sheet,String title,int glyph,int edges,boolean selected,Runnable action){
        Button row=button(title,v->action.run());
        row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        row.setPaddingRelative(dp(12),0,dp(12),0);
        row.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
                new int[]{sheet.theme.muted,sheet.theme.ink}));
        android.graphics.drawable.Drawable icon=IconShape.of(this,sheet.theme,glyph,34);
        icon.setBounds(0,0,dp(34),dp(34));
        row.setCompoundDrawablesRelative(icon,null,null,null);row.setCompoundDrawablePadding(dp(12));
        row.setTextSize(14);
        GroupedSurface.bind(row,sheet.theme,edges,selected);
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,dp(52));space.bottomMargin=dp(2);
        sheet.content.addView(row,space);
        return row;
    }

    private void newTab(){
        if(sessions.size()>=MAX_TABS)return;
        BrowserTab tab=new BrowserTab();
        sessions.add(tab);
        switchTab(tab);
    }

    private void closeCurrentTab(){
        closeTab(active);
    }

    private void closeTab(BrowserTab previous){
        int oldIndex=sessions.indexOf(previous);
        if(oldIndex<0)return;
        if(!privateWindow()&&!previous.handoffBlocked){
            URI url=previous.site!=null?previous.site:previous.pendingLink;
            if(url!=null)closedTabs.remember(url.toASCIIString());
        }
        sessions.remove(oldIndex);
        destroyWeb(previous);
        if(privateWindow()&&sessions.isEmpty()){
            finish();
            return;
        }
        if(sessions.isEmpty())sessions.add(new BrowserTab());
        if(previous==active)switchTab(sessions.get(Math.min(oldIndex,sessions.size()-1)));
        else{storeTabs();refreshCapturedMedia();}
    }

    private BrowserStart startPage;
    private static final String HOME_PREF="newTabPage";
    private int homeMode(){return getPreferences(MODE_PRIVATE).getInt(HOME_PREF,BrowserStart.GOOGLE);}
    private static boolean emptyTab(BrowserTab tab){
        return tab.site==null&&tab.loadedAddress.isEmpty()&&tab.draft==null&&!tab.handoffBlocked;
    }
    /** An empty tab is never a black page: it has the start page, and Google on top once that has drawn. */
    private void updateStartPage(){
        if(startPage==null||active==null)return;
        BrowserTab tab=active;
        boolean empty=emptyTab(tab);
        if(empty)startPage.show(privateWindow(),tab.pendingLink,privateWindow()?Collections.emptyList():bookmarks(),privateWindow()?Collections.emptyList():uris(library().suggest("",60)));
        startPage.setVisibility(empty&&!showingQueue?View.VISIBLE:View.GONE);
        if(!empty||showingQueue||privateWindow()||tab.pendingLink!=null||homeMode()!=BrowserStart.GOOGLE)return;
        // Posted so a link that opened this tab, or a restored address, always goes first.
        main.post(()->{
            if(isDestroyed()||active!=tab||showingQueue||!emptyTab(tab)||tab.pendingLink!=null||address.hasFocus()||web==null)return;
            navigate(BrowserStart.HOME);
            startPage.setVisibility(View.VISIBLE);
        });
    }
    private void revealPage(){
        if(startPage!=null)startPage.setVisibility(View.GONE);
    }
    private void showHomeChoice(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_home_setting));
        addMenuBack(sheet,this::showBrowserSettings);
        int[] labels={R.string.browser_home_google,R.string.browser_home_start};
        for(int i=0;i<labels.length;i++){
            int choice=i;
            sheetRow(sheet,getString(labels[i]),i==0?R.drawable.ic_web_search:R.drawable.ic_navigation_home,
                    i==0?GroupedSurface.START:GroupedSurface.END,homeMode()==i,()->{
                        getPreferences(MODE_PRIVATE).edit().putInt(HOME_PREF,choice).apply();sheet.dismiss();updateStartPage();
                    });
        }
        sheet.show();
    }

    private boolean blankForReopen(){
        boolean home=BrowserStart.home(active.loadedAddress);
        return sessions.size()==1&&web!=null&&(web.getUrl()==null||home)&&!showingQueue
                &&(active.site==null||home)&&(active.loadedAddress.isEmpty()||home)&&active.draft==null&&active.pendingLink==null;
    }

    private boolean canReopenTab(){return sessions.size()<MAX_TABS||blankForReopen();}

    private void reviewClosedTab(BrowserClosedTabs.Entry entry){
        if(!foreground||isFinishing()||closedTabs.latest()!=entry||!canReopenTab())return;
        closeFind();leaveAddress();
        BrowserTab selected=active;
        long navigation=selected.navigationGeneration,chrome=chromeGeneration;
        AppSheet dialog=new AppSheet(this,getString(R.string.browser_interface_reopen_tab_review));
        dialog.content.addView(dialog.text(getString(R.string.browser_interface_reopen_tab_detail),14,theme.muted));
        dialog.content.addView(dialog.text(entry.url.toString(),14,theme.ink));
        dialog.action(getString(R.string.browser_workspace_cancel),false,false,null);
        dialog.action(getString(R.string.browser_interface_reopen_page),true,false,()->{
            if(!foreground||isFinishing()||active!=selected||chromeGeneration!=chrome
                    ||selected.navigationGeneration!=navigation||!canReopenTab())return;
            URI url=closedTabs.take(entry);
            if(url==null)return;
            if(!blankForReopen())newTab();
            if(web!=null)navigate(url);
            else closedTabs.remember(url.toString());
        });
        showApproval(dialog);
    }

    private void selectTab(BrowserTab tab){
        if(!foreground||isFinishing()||!sessions.contains(tab))return;
        switchTab(tab);
        // An explicit tab selection may load its pending link. Cleanup, closing another tab,
        // display recreation and activity restoration never consume the pending address.
        if(active==tab&&web!=null&&tab.pendingLink!=null&&tab.draft==null)navigate(tab.pendingLink);
    }

    private void openLinkInTab(PageContext source,URI url,boolean background){
        if(!reviewablePage(source)||sessions.size()>=MAX_TABS
                ||BrowserRules.publicFileLink(url.toASCIIString())==null)return;
        BrowserTab beside=new BrowserTab();
        beside.pendingLink=url;
        beside.notice=getString(R.string.browser_interface_tab_link_ready);
        sessions.add(sessions.indexOf(source.tab)+1,beside);
        if(background){
            storeTabs();refreshCapturedMedia();
            Toast.makeText(this,getString(R.string.browser_interface_background_link_added),Toast.LENGTH_SHORT).show();
        }else selectTab(beside);
    }

    private void switchTab(BrowserTab tab){
        closePageTranslation();
        closeHlsReview();
        leaveWebFullscreen(true,false);closeFind();showControls();
        if(active!=tab){
            chromeGeneration++;
            leaveAddress();
            if(web!=null){web.onPause();web.setVisibility(View.GONE);}
            active=tab;web=tab.view;
        }else leaveAddress();
        if(showingQueue)setQueue(false);
        if(web==null)createWebView();
        if(web!=null){
            web.setVisibility(View.VISIBLE);
            if(foreground)web.onResume();
            progress.setProgress(web.getProgress());
            progress.setVisibility(web.getUrl()!=null&&web.getProgress()<100?View.VISIBLE:View.GONE);
        }
        displayAddress(tab.draft!=null?tab.draft:tabAddress(tab));
        message(tab.notice);
        updateStartPage();
        storeTabs();
        refreshCapturedMedia();
        refreshBrowserBack();
    }

    private void blockHandoff(BrowserTab tab,String text){
        // A late display/commit callback may clear chrome copy, but cannot make this attempt eligible.
        if(active==tab){closeHlsReview();leaveWebFullscreen(true,false);}
        tab.handoffBlocked=true;tabMessage(tab,text);
    }

    private void tabMessage(BrowserTab tab,String text){
        tab.notice=text;
        if(active==tab&&!showingQueue)message(text);
    }

    private void openAddress(){
        URI uri=BrowserRules.submittedAddress(address.getText().toString());
        if(uri==null){
            if(showingQueue)message(getString(R.string.browser_interface_search_input_unsupported));
            else tabMessage(active,getString(R.string.browser_interface_search_input_unsupported));
            return;
        }
        navigate(uri,BrowserRules.typedGoogleSearch(uri));
    }

    private void beginNavigation(BrowserTab tab){
        if(active==tab)closePageTranslation();
        if(active==tab){
            closeHlsReview();leaveWebFullscreen(true,false);closeFind();showControls();
            // A WebView may wait for response headers before reporting any progress.
            progress.setProgress(0);
            progress.setVisibility(View.VISIBLE);
        }
        tab.navigationGeneration++;
        tab.site=null;tab.draft=null;tab.pendingLink=null;tab.handoffBlocked=false;tab.submittedGoogleSearch=null;tab.blockedRedirect=null;
        resetMediaCapture(tab);
        tab.mediaNavigationPrepared=true;
    }

    private void navigate(URI uri){navigate(uri,false);}

    private void navigate(URI uri,boolean typedSearch){
        if(uri==null||BrowserRules.browsingHttps(uri.toASCIIString())==null)return;
        showControls();
        leaveAddress();
        if(showingQueue)setQueue(false);
        if(web==null)createWebView();
        if(web!=null){
            String target=uri.toASCIIString();
            beginNavigation(active);
            if(typedSearch)active.submittedGoogleSearch=uri;
            active.navigationOrigin=uri;active.loadedAddress=target;
            updateAddress(target);
            tabMessage(active,"");
            revealPage();
            web.loadUrl(target);
        }
    }

    private void leaveAddress(){
        root.requestFocus();
        InputMethodManager keyboard=getSystemService(InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(address.getWindowToken(),0);
    }

    private static String tabAddress(BrowserTab tab){
        // The start page is no page of a site, so the field is empty there and offers its hint.
        if(emptyTab(tab))return "";
        return tab.pendingLink==null?(BrowserStart.home(tab.loadedAddress)?"":tab.loadedAddress):tab.pendingLink.toASCIIString();
    }

    private void updateAddress(String url){
        if(!address.hasFocus()&&active.draft==null)displayAddress(BrowserStart.home(url)?"":url);
    }

    private String shownAddress="";
    /** At rest the field starts with the site name; the whole address is back as soon as it is tapped. */
    private void displayAddress(String text){
        shownAddress=text;updatingAddress=true;
        try{address.setText(!address.hasFocus()&&text.startsWith("https://")?text.substring(8):text);}finally{updatingAddress=false;}
    }

    private final class PageContext {
        final Object mediaReportToken=new Object();
        final BrowserTab tab=active;
        final WebView view=web;
        final URI page;
        final String url;
        final long navigation=tab.navigationGeneration, chrome=chromeGeneration;
        PageContext(URI page,String url){this.page=page;this.url=url;}
        boolean stillCurrent(){
            return foreground&&!isFinishing()&&!showingQueue&&isActive(tab,view)&&chrome==chromeGeneration
                    &&navigation==tab.navigationGeneration&&page.equals(tab.site)&&url.equals(view.getUrl());
        }
    }

    private PageContext currentPage(){
        if(!foreground||showingQueue||web==null||active==null)return null;
        String url=web.getUrl();
        URI validated=BrowserRules.browsingHttps(url);
        if(active.site==null){
            if(active.handoffBlocked||web.getProgress()!=100||!sameWebOrigin(validated,active.navigationOrigin))return null;
            WebHistoryItem entry=web.copyBackForwardList().getCurrentItem();
            if(entry==null||!url.equals(entry.getUrl()))return null;
        }else if(!sameWebOrigin(validated,active.site))return null;
        if(!validated.equals(active.site)){
            active.site=validated;
            active.loadedAddress=url;
            storeTabs();
        }
        return new PageContext(validated,url);
    }

    private static boolean sameWebOrigin(URI first,URI second){
        return first!=null&&second!=null&&first.getRawAuthority().equals(second.getRawAuthority());
    }

    private boolean onPageLongPress(BrowserTab tab,WebView view){
        if(!isActive(tab,view)||chromeSheetShowing())return false;
        PageContext context=currentPage();
        if(context==null)return false;
        showControls();
        WebView.HitTestResult hit=view.getHitTestResult();
        if(hit==null||hit.getType()!=WebView.HitTestResult.SRC_ANCHOR_TYPE)return false;
        URI link=BrowserRules.publicFileLink(hit.getExtra());
        if(link==null)return false;
        return reviewLongLink(context,link);
    }

    private boolean reviewLongLink(PageContext context,URI link){
        if(!context.stillCurrent()||BrowserRules.publicFileLink(link.toASCIIString())==null)return false;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_link_actions));
        TextView destination=sheet.text(link.toString(),13,theme.muted);
        destination.setMaxLines(3);destination.setEllipsize(TextUtils.TruncateAt.END);
        destination.setPaddingRelative(dp(8),0,dp(8),dp(8));sheet.content.addView(destination);
        boolean newTabAvailable=reviewablePage(context);
        sheetRow(sheet,getString(R.string.browser_qr_open),R.drawable.ic_chevron_right,
                privateWindow()&&!newTabAvailable?GroupedSurface.SINGLE:GroupedSurface.START,false,()->{
            sheet.dismiss();if(context.stillCurrent())navigate(link);
        });
        if(newTabAvailable){
            sheetRow(sheet,getString(R.string.browser_interface_open_in_new_tab),R.drawable.ic_tab_add,GroupedSurface.SOFT,false,()->{
                sheet.dismiss();openLinkInTab(context,link,false);
            }).setEnabled(sessions.size()<MAX_TABS);
            sheetRow(sheet,getString(R.string.browser_interface_add_background_tab),R.drawable.ic_tab_background,
                    privateWindow()?GroupedSurface.END:GroupedSurface.SOFT,false,()->{
                sheet.dismiss();openLinkInTab(context,link,true);
            }).setEnabled(sessions.size()<MAX_TABS);
        }
        if(!privateWindow()){
            sheetRow(sheet,getString(R.string.browser_interface_download_link),R.drawable.ic_archive,GroupedSurface.END,false,()->{
                sheet.dismiss();
                if(context.stillCurrent())offer(link.toASCIIString(),null,null,-1,null,null,
                        context.view.getSettings().getUserAgentString(),context,false);
            });
            TextView note=sheet.text(getString(R.string.browser_interface_download_link_hint),12,theme.muted);
            note.setPaddingRelative(dp(8),dp(8),dp(8),0);sheet.content.addView(note);
        }
        linkPicker=sheet;
        sheet.setOnDismissListener(d->{if(linkPicker==sheet)linkPicker=null;});
        sheet.show();
        return true;
    }

    private void discoverHls(PageContext context){
        if(Build.VERSION.SDK_INT<29||!reviewablePage(context)||chromeSheetShowing())return;
        java.util.Map<URI,URI> observed=context.tab.mediaEvidence.pendingPlaylistReview(
                context.tab.mediaGeneration,context.page);
        if(!observed.isEmpty()){
            inspectObservedPlaylists(context,observed);
            return;
        }
        try{
            context.view.evaluateJavascript(BrowserHlsDiscovery.SCRIPT,result->{
                if(!reviewablePage(context)||chromeSheetShowing())return;
                List<URI> candidates=BrowserHlsDiscovery.parse(result);
                BrowserMediaTrace trace=armedMediaSupport(context);
                if(trace!=null)trace.count(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.CANDIDATES,candidates.size());
                AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_hls_video));
                sheet.content.addView(sheet.text(candidates.isEmpty()
                        ?getString(R.string.browser_interface_hls_no_public_playlist)
                        :getString(R.string.browser_interface_hls_choose_inspect),13,theme.muted));
                for(int i=0;i<candidates.size();i++){
                    URI candidate=candidates.get(i);
                    sheetRow(sheet,(i+1)+". "+candidate.getHost()+" · "+hlsFilename(candidate),
                            R.drawable.ic_video,GroupedSurface.position(i,candidates.size()),false,()->{
                                sheet.dismiss();streamWish=1;
                                inspectHls(context,candidate,null,null,null,null,
                                        takeMediaSupport(context,BrowserMediaTrace.Code.HLS_SELECTED));
                            });
                }
                sheet.action(getString(R.string.browser_workspace_done),false,false,null);
                showHlsSheet(sheet);
            });
        }catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_interface_hls_check_failed));}
    }

    private void inspectCapturedHls(PageContext page,BrowserMediaEvidence.Row row,
            BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace){
        if(row.master==null){
            inspectHls(page,row.address,null,null,playback,null,trace);
            return;
        }
        byte[] response=page.tab.mediaEvidence.observedManifest(page.tab.mediaGeneration,row.master,playback.origin);
        BrowserHlsPlan.Playlist master=BrowserHlsPlan.observedMaster(row.master,response,row.address);
        if(master==null){
            inspectHls(page,row.master,null,null,playback,row.address,trace);
            return;
        }
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.INSPECT_MASTER,BrowserMediaTrace.Code.WEBVIEW_PLAYLIST);
        inspectHls(page,row.address,master,master.variantAt(row.address),playback,null,trace);
    }

    private void inspectObservedPlaylists(PageContext page,java.util.Map<URI,URI> observed){
        AppSheet checking=new AppSheet(this,getString(R.string.browser_interface_hls_check_observed));
        checking.action(getString(R.string.browser_workspace_cancel),false,false,null);
        showHlsSheet(checking);
        String userAgent=page.view.getSettings().getUserAgentString();
        long generation=page.tab.mediaGeneration;
        observedPlaylistReview=worker.submit(()->{
            int found=0;
            for(java.util.Map.Entry<URI,URI> candidate:observed.entrySet()){
                if(page.tab.mediaGeneration!=generation||Thread.currentThread().isInterrupted())break;
                BrowserDownloadProtocol.PlaybackContext context=new BrowserDownloadProtocol.PlaybackContext(
                        candidate.getValue(),userAgent);
                try{
                    BrowserHlsTransfer.PlaylistBody body=BrowserHlsTransfer.probePlaylist(candidate.getKey(),
                            BrowserHlsTransfer.publicClient(socket->{},context),()->{
                                if(page.tab.mediaGeneration!=generation||Thread.currentThread().isInterrupted())
                                    throw new java.io.InterruptedIOException();
                            });
                    if(!Thread.currentThread().isInterrupted()
                            &&page.tab.mediaEvidence.addReviewedPlaylist(generation,candidate.getKey(),body.address,
                            new String(body.bytes,StandardCharsets.UTF_8),candidate.getValue()))found++;
                }catch(IOException|RuntimeException unavailable){/* This candidate did not return a public playlist. */}
            }
            int result=found;
            main.post(()->{
                if(hlsSheet!=checking||!page.stillCurrent())return;
                BrowserMediaTrace trace=armedMediaSupport(page);
                if(trace!=null)trace.count(BrowserMediaTrace.Stage.DETECTION,result==0
                        ?BrowserMediaTrace.Code.NO_OBSERVED_PLAYLIST:BrowserMediaTrace.Code.CANDIDATES,result);
                closeHlsReview();
                if(result==0)hlsNotice(getString(R.string.browser_interface_hls_no_observed_playlist));
                else inspectMedia(page);
            });
        });
    }

    private void inspectHls(PageContext context,URI url,BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback){
        inspectHls(context,url,master,variant,playback,null);
    }

    private void inspectHls(PageContext context,URI url,BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback,URI expectedQuality){
        inspectHls(context,url,master,variant,playback,expectedQuality,null);
    }

    private void inspectHls(PageContext context,URI url,BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback,URI expectedQuality,BrowserMediaTrace trace){
        inspectHls(context,url,master,variant,playback,expectedQuality,trace,false);
    }

    private void inspectHls(PageContext context,URI url,BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback,URI expectedQuality,BrowserMediaTrace trace,
            boolean reviewedCapture){
        if(!reviewablePage(context))return;
        AppSheet loading=new AppSheet(this,getString(R.string.browser_interface_hls_check_playlist));
        loading.content.addView(loading.text(getString(R.string.browser_interface_hls_review_notice, url.getHost()),13,theme.muted));
        loading.action(getString(R.string.browser_workspace_cancel),false,false,()->{
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.CANCELLED);
        });
        showHlsSheet(loading);
        long generation=context.tab.mediaGeneration;
        java.util.function.Function<URI,byte[]> observed=reviewedCapture&&playback!=null
                ?address->context.tab.mediaEvidence.observedManifest(generation,address,playback.origin):null;
        hlsInspection=BrowserHlsJob.inspect(url,master,variant,playback,expectedQuality!=null,reviewedCapture,observed,trace,(request,plan,error)->main.post(()->{
            if(hlsInspection!=request)return;
            boolean show=hlsSheet==loading&&loading.isShowing()&&reviewablePage(context);
            closeHlsReview();
            if(!show)return;
            if(plan==null){
                if(!reviewedCapture&&playback!=null
                        &&(BrowserHlsPlan.CAPTURED_FMP4_PUBLIC_ONLY.equals(error)
                        ||BrowserDownloadProtocol.missingFile(error))
                        &&offerReviewedHlsCapture(context,url,master,variant,playback,expectedQuality,trace))return;
                if(playback!=null&&BrowserHlsPlan.CAPTURED_FMP4_PUBLIC_ONLY.equals(error)
                        &&(master!=null||expectedQuality==null||url.equals(expectedQuality))
                        &&offerPublicHlsRetry(context,url,master,variant,trace))return;
                hlsNotice(BrowserDownloadMessages.display(this,error));return;
            }
            if(expectedQuality!=null&&!plan.isMaster()){
                if(trace!=null)trace.note(BrowserMediaTrace.Stage.INSPECT_MASTER,BrowserMediaTrace.Code.NO_EXACT_PUBLIC_QUALITY);
                hlsNotice(getString(R.string.browser_interface_hls_public_quality_missing));return;
            }
            if(plan.isMaster()&&streamWish==2&&playback!=null&&expectedQuality==null&&refreshJob(true)==null){
                // To watch, the whole list goes to the player: it starts at once and changes quality with the connection.
                streamWish=0;
                watch(BrowserPlaybackActivity.intent(this,plan,playback,context.view.getTitle()));return;
            }
            if(plan.isMaster()){
                BrowserHlsPlan.Variant exact=plan.variantAt(expectedQuality);
                if(exact!=null){
                    inspectHls(context,exact.uri,plan,exact,playback,null,trace,reviewedCapture);
                    return;
                }
                if(expectedQuality!=null){
                    if(trace!=null)trace.note(BrowserMediaTrace.Stage.INSPECT_MASTER,BrowserMediaTrace.Code.NO_EXACT_PUBLIC_QUALITY);
                    hlsNotice(getString(R.string.browser_interface_hls_public_quality_missing));return;
                }
                AppSheet variants=new AppSheet(this,getString(R.string.browser_interface_hls_choose_quality));
                List<BrowserHlsPlan.Variant> sharpest=new ArrayList<>(plan.variants);
                sharpest.sort((a,b)->b.height!=a.height?Integer.compare(b.height,a.height):Long.compare((long)b.bandwidth,(long)a.bandwidth));
                for(int i=0;i<sharpest.size();i++){
                    BrowserHlsPlan.Variant option=sharpest.get(i);
                    sheetRow(variants,hlsQuality(option),R.drawable.ic_type_video,GroupedSurface.position(i,sharpest.size()),false,()->{
                        variants.dismiss();inspectHls(context,option.uri,plan,option,playback,null,trace,reviewedCapture);
                    });
                }
                variants.action(getString(R.string.browser_workspace_cancel),false,false,null);
                showHlsSheet(variants);
            }else confirmHls(context,plan,variant,playback,trace);
        }));
    }

    private boolean offerReviewedHlsCapture(PageContext context,URI selected,BrowserHlsPlan.Playlist master,
            BrowserHlsPlan.Variant variant,BrowserDownloadProtocol.PlaybackContext playback,URI expectedQuality,
            BrowserMediaTrace trace){
        long generation=context.tab.mediaGeneration;
        URI observedSource=master==null?selected:master.uri;
        if(privateWindow()||!reviewablePage(context)
                ||!BrowserHlsPlan.reviewedFragmentAddress(selected,playback.origin)
                ||!BrowserHlsPlan.browserOriginAllowsFragment(context.page,selected,playback.origin)
                &&context.tab.mediaEvidence.observedManifest(generation,selected,playback.origin)==null
                &&context.tab.mediaEvidence.observedManifest(generation,observedSource,playback.origin)==null
                ||master!=null&&(!BrowserHlsPlan.sameCanonicalPlaylistOrigin(master.uri,selected)
                        ||variant==null||!master.variants.contains(variant)||!selected.equals(variant.uri))
                ||expectedQuality!=null&&!BrowserHlsPlan.sameCanonicalPlaylistOrigin(selected,expectedQuality))return false;
        AppSheet review=new AppSheet(this,getString(R.string.browser_interface_hls_check_capture));
        review.content.addView(review.text(getString(R.string.browser_interface_hls_check_capture_detail),14,theme.muted));
        review.content.addView(review.text(selected.getHost(),13,theme.ink));
        review.action(getString(R.string.browser_workspace_cancel),false,false,null);
        review.action(getString(R.string.browser_interface_hls_check_capture),true,false,null).setOnClickListener(clicked->{
            if(hlsSheet!=review||!review.isShowing()||privateWindow()||!reviewablePage(context))return;
            closeHlsReview();
            inspectHls(context,selected,master,variant,playback,expectedQuality,trace,true);
        });
        showHlsSheet(review);
        return true;
    }

    private boolean offerPublicHlsRetry(PageContext context,URI selected,BrowserHlsPlan.Playlist master,
            BrowserHlsPlan.Variant variant,BrowserMediaTrace trace){
        if(privateWindow()||!reviewablePage(context))return false;
        BrowserHlsPlan.PublicRetry retry=BrowserHlsPlan.publicRetry(selected,master,variant);
        if(retry==null)return false;
        AppSheet review=new AppSheet(this,getString(R.string.browser_interface_hls_public_retry));
        review.content.addView(review.text(getString(R.string.browser_interface_hls_public_retry_detail),14,theme.muted));
        review.content.addView(review.text(retry.entry.toASCIIString(),13,theme.ink));
        if(retry.quality!=null)review.content.addView(review.text(retry.quality.toASCIIString(),13,theme.ink));
        review.action(getString(R.string.browser_workspace_cancel),false,false,null);
        review.action(getString(R.string.browser_interface_hls_public_retry),true,false,null).setOnClickListener(clicked->{
            if(hlsSheet!=review||!review.isShowing()||privateWindow()||!reviewablePage(context))return;
            closeHlsReview();
            // Exactly the reviewed public URL(s). Never forward captured headers, cookies or sign-in.
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.PUBLIC_RETRY);
            inspectHls(context,retry.entry,null,null,null,retry.quality,trace);
        });
        showHlsSheet(review);
        return true;
    }

    private void confirmHls(PageContext context,BrowserHlsPlan.Playlist plan,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace){
        if(!reviewablePage(context))return;
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.WAITING_CONFIRMATION);
        BrowserDownloadService.Job refresh=refreshJob(true);
        AppSheet review=new AppSheet(this,refresh==null?getString(R.string.browser_interface_hls_save_review):getString(R.string.browser_download_use_link));
        String item=hlsFilename(plan.uri);
        String stem=item.toLowerCase(java.util.Locale.ROOT).endsWith(".m3u8")
                ?item.substring(0,item.length()-".m3u8".length()):item;
        String token=UUID.randomUUID().toString().replace("-","").substring(0,12);
        String title=context.view.getTitle();
        boolean includesAudio=plan.audio!=null;
        String label=title==null||title.trim().isEmpty()?stem:title.trim();
        if(variant!=null&&variant.height>0)label+=" - "+variant.height+"p";
        String destination=refresh==null?BrowserRules.preferredDownloadName(
                label+".mp4",token):refresh.name();
        long seconds=plan.durationUs/1_000_000;
        int wish=streamWish;streamWish=0;
        boolean silent=!includesAudio&&plan.fragmented()&&!plan.captured;
        if(refresh==null&&wish==2&&playback!=null){
            watch(BrowserPlaybackActivity.intent(this,plan,playback,title));return;
        }
        // A picture without its sound is worth a question; anything else was already chosen.
        if(refresh==null&&wish==1&&!silent&&Build.VERSION.SDK_INT>=29){
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.APPROVED);
            startBrowserDownload(null,new BrowserHlsJob(getApplicationContext(),plan,destination,playback)
                    .withDiagnostics(trace),context.page);
            return;
        }
        TextView filename=review.text(destination,15,review.theme.ink);
        filename.setMaxLines(2);filename.setEllipsize(TextUtils.TruncateAt.END);
        review.content.addView(filename);
        List<String> summary=new ArrayList<>();
        if(variant!=null&&variant.height>0)summary.add(getString(R.string.media_review_quality,variant.height));
        if(seconds>0)summary.add(android.text.format.DateUtils.formatElapsedTime(seconds));
        summary.add("MP4");
        if(includesAudio)summary.add(getString(R.string.media_review_video_audio));
        else if(plan.fragmented()&&!plan.captured)summary.add(getString(R.string.media_review_video_only));
        TextView details=review.text(android.text.TextUtils.join(" · ",summary),13,review.theme.muted);
        details.setPadding(0,dp(4),0,dp(8));
        review.content.addView(details);
        if(refresh==null&&playback!=null){
            sheetRow(review,getString(R.string.browser_interface_hls_play),R.drawable.ic_play,GroupedSurface.SINGLE,false,()->{
                review.dismiss();
                if(reviewablePage(context))watch(BrowserPlaybackActivity.intent(this,plan,playback,title));
            });
        }
        review.action(getString(R.string.browser_workspace_cancel),false,false,()->{
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.CANCELLED);
        });
        review.action(refresh==null?getString(R.string.browser_interface_hls_save):getString(R.string.browser_download_use_link),true,false,()->{
            if(!reviewablePage(context)||Build.VERSION.SDK_INT<29)return;
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.APPROVED);
            if(refresh!=null){
                if(!BrowserDownloadService.refreshHls(this,refresh,plan,playback)){
                    hlsNotice(getString(R.string.browser_download_refresh_failed));return;
                }
                refreshDownloadId=null;
                showDownloadQueue();
                return;
            }
            startBrowserDownload(null,new BrowserHlsJob(getApplicationContext(),plan,destination,playback)
                    .withDiagnostics(trace),context.page);
        });
        showHlsSheet(review);
    }

    private String hlsQuality(BrowserHlsPlan.Variant variant){
        String size=variant.height>0?variant.height+"p":getString(R.string.browser_interface_size_undeclared);
        return size+" · "+String.format(java.util.Locale.getDefault(),"%.1f",variant.bandwidth/1_000_000.0)+" Mbps";
    }

    private static String hlsFilename(URI playlist){
        String path=playlist.getPath();
        return path.substring(path.lastIndexOf('/')+1);
    }

    private void hlsNotice(String text){
        Toast.makeText(this,text,Toast.LENGTH_LONG).show();
    }

    private void showHlsSheet(AppSheet sheet){
        hlsSheet=sheet;
        sheet.setOnDismissListener(d->{if(hlsSheet==sheet)closeHlsReview();});
        sheet.show();
    }

    private void closeHlsReview(){
        BrowserHlsJob.Request active=hlsInspection;hlsInspection=null;
        if(active!=null)active.cancel();
        java.util.concurrent.Future<?> observed=observedPlaylistReview;observedPlaylistReview=null;
        if(observed!=null)observed.cancel(true);
        AppSheet shown=hlsSheet;hlsSheet=null;
        if(shown!=null&&shown.isShowing())shown.dismiss();
    }

    private void pollHls(){
        main.removeCallbacks(hlsPoll);
        if(!foreground||!showingQueue||hlsRows==null)return;
        BrowserHlsJob job=hlsJob;
        BrowserDownloadService.Job download=BrowserDownloadService.current();
        if(job==null||download==null||!showActiveDownload(download)){hlsRows.setVisibility(View.GONE);return;}
        String key=System.identityHashCode(job)+":"+job.state();
        if(!key.equals(hlsRows.getTag())){
            hlsRows.setTag(key);hlsRows.removeAllViews();hlsRows.setVisibility(View.VISIBLE);
            hlsStatus=addJobHeading(hlsRows,download);
            hlsProgress=WaveBar.create(this);
            hlsProgress.setProgressTintList(ColorStateList.valueOf(theme.accent));
            hlsProgress.setMax(job.totalSegments());
            hlsRows.addView(hlsProgress,new LinearLayout.LayoutParams(-1,dp(12)));
        }
        hlsStatus.setText(getResources().getQuantityString(R.plurals.browser_hls_queue_progress,job.totalSegments(),
                transferStatus(download),job.completedSegments(),
                job.totalSegments(),MainActivity.size(job.bytes())));
        hlsProgress.setProgress(job.completedSegments());
        hlsProgress.setVisibility(job.finished()||download.paused()?View.GONE:View.VISIBLE);
        if(!job.finished())main.postDelayed(hlsPoll,400);
    }

    /** What was asked of a stream before it was read: 0 look first, 1 save it, 2 play it. */
    private int streamWish;
    private boolean offerNow;

    private static int pictureHeight(BrowserMediaEvidence.Row row){
        String[] parts=row.resolution.toLowerCase(java.util.Locale.ROOT).split("[^0-9]+");
        try{return parts.length>1?Integer.parseInt(parts[1]):parts.length==1&&!parts[0].isEmpty()?Integer.parseInt(parts[0]):0;}
        catch(NumberFormatException huge){return 0;}
    }

    /** Videos before subtitles, the sharpest first; "automatic" goes when its qualities are listed anyway. */
    private List<BrowserMediaEvidence.Row> bestFirst(BrowserTab tab){
        List<BrowserMediaEvidence.Row> rows=reviewableMedia(tab);
        Set<URI> split=new HashSet<>();
        for(BrowserMediaEvidence.Row row:rows)if(row.master!=null)split.add(row.master);
        rows.removeIf(row->row.adaptive&&split.contains(row.address));
        rows.sort((a,b)->{
            boolean words=a.kind==BrowserMediaEvidence.Kind.SUBTITLE,others=b.kind==BrowserMediaEvidence.Kind.SUBTITLE;
            if(words!=others)return words?1:-1;
            int taller=Integer.compare(pictureHeight(b),pictureHeight(a));
            return taller!=0?taller:Long.compare(b.verifiedBytes,a.verifiedBytes);
        });
        return rows;
    }

    /** The page stays where it was; the line below the address leads to the download. */
    private void downloadStarted(){
        String text=getString(R.string.browser_download_started);
        message(text);
        notice.setOnClickListener(v->{message("");setQueue(true);});
        main.postDelayed(()->{if(notice!=null&&text.contentEquals(notice.getText()))message("");},6000);
        if(downloadsButton!=null&&android.animation.ValueAnimator.areAnimatorsEnabled()){
            downloadsButton.setTranslationY(-dp(8));
            downloadsButton.animate().translationY(0).setDuration(620).setInterpolator(new android.view.animation.BounceInterpolator());
        }
    }

    private void inspectMedia(PageContext context){
        if(!context.stillCurrent()||chromeSheetShowing())return;
        if(!javaScriptEnabled){showMediaChoices(context,Collections.emptyList());return;}
        try{
            context.view.evaluateJavascript(BrowserMediaChoices.INSPECT_SCRIPT,evaluation->{
                if(!context.stillCurrent()||chromeSheetShowing())return;
                showMediaChoices(context,BrowserMediaChoices.parse(evaluation,context.page));
            });
        }catch(RuntimeException unavailable){
            if(context.stillCurrent()&&!chromeSheetShowing()){
                showMediaChoices(context,Collections.emptyList(),true);
            }
        }
    }

    private BrowserMediaTrace armedMediaSupport(PageContext context){
        return !privateWindow()&&context.mediaReportToken==armedMediaSupport&&context.stillCurrent()
                &&mediaSupportTrace!=null&&mediaSupportTrace.active()?mediaSupportTrace:null;
    }

    private BrowserMediaTrace takeMediaSupport(PageContext context,BrowserMediaTrace.Code code){
        BrowserMediaTrace trace=armedMediaSupport(context);
        if(trace==null)return null;
        armedMediaSupport=null;
        trace.note(BrowserMediaTrace.Stage.DETECTION,code);
        return trace;
    }

    private void clearMediaSupport(){
        if(mediaSupportTrace!=null)mediaSupportTrace.erase();
        mediaSupportTrace=null;armedMediaSupport=null;
    }

    private void viewMediaSupport(){
        BrowserMediaTrace trace=mediaSupportTrace;
        if(privateWindow()||trace==null||!trace.active())return;
        String report=trace.report();
        if(report.isEmpty())return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_media_report_title));
        TextView body=sheet.text(report,12,theme.ink);
        body.setTextIsSelectable(true);
        body.setTypeface(android.graphics.Typeface.MONOSPACE);
        sheet.content.addView(body);
        sheetRow(sheet,getString(R.string.browser_interface_media_report_copy),R.drawable.ic_paste,
                GroupedSurface.SINGLE,false,()->{
                    if(privateWindow()||trace!=mediaSupportTrace||!trace.active())return;
                    ClipboardManager clipboard=getSystemService(ClipboardManager.class);
                    if(clipboard!=null)clipboard.setPrimaryClip(ClipData.newPlainText(
                            getString(R.string.browser_interface_media_report_title),trace.report()));
                });
        sheet.action(getString(R.string.browser_interface_media_report_clear),false,false,this::clearMediaSupport);
        sheet.action(getString(R.string.browser_workspace_done),true,false,null);
        showHlsSheet(sheet);
    }

    private void showMediaChoices(PageContext context,List<BrowserMediaChoices.Choice> choices){
        showMediaChoices(context,choices,false);
    }

    private void showMediaChoices(PageContext context,List<BrowserMediaChoices.Choice> choices,boolean scriptFailed){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_video_downloads));
        if(scriptFailed)sheet.content.addView(sheet.text(
                getString(R.string.browser_interface_inspect_media_failed),13,theme.muted));
        List<BrowserMediaEvidence.Row> captured=bestFirst(context.tab);
        if(captured.isEmpty()&&choices.isEmpty()){
            if(!scriptFailed&&Build.VERSION.SDK_INT>=29&&reviewablePage(context)&&!context.tab.mediaEvidence
                    .pendingPlaylistReview(context.tab.mediaGeneration,context.page).isEmpty()){discoverHls(context);return;}
            ToolScreenStyle ui=new ToolScreenStyle(this,theme);
            sheet.content.addView(ui.hero(R.drawable.ic_type_video,ui.title(getString(R.string.browser_media_none),18),
                    ui.text(getString(R.string.browser_media_none_detail),14,theme.muted)));
        }
        Set<URI> activeVideoFiles=new HashSet<>();
        if(Build.VERSION.SDK_INT>=29){
            for(BrowserMediaEvidence.Row row:captured){
                if(row.kind==BrowserMediaEvidence.Kind.DIRECT)activeVideoFiles.add(row.address);
            }
        }
        List<BrowserMediaChoices.Choice> declared=new ArrayList<>();
        List<Runnable> sizeChecks=new ArrayList<>();
        for(BrowserMediaChoices.Choice choice:choices){
            if(!activeVideoFiles.contains(choice.url))declared.add(choice);
        }
        for(int i=0;i<captured.size();i++){
            BrowserMediaEvidence.Row item=captured.get(i);
            long generation=context.tab.mediaGeneration;
            BrowserMediaEvidence evidence=context.tab.mediaEvidence;
            URI frameOrigin=evidence.originForRow(generation,item);
            URI referer=evidence.observedReferer(generation,item.address);
            if(referer==null&&item.master!=null)referer=evidence.observedReferer(generation,item.master);
            BrowserDownloadProtocol.PlaybackContext playback=frameOrigin==null?null:
                    new BrowserDownloadProtocol.PlaybackContext(frameOrigin,context.view.getSettings().getUserAgentString(),referer);
            boolean hls=item.kind==BrowserMediaEvidence.Kind.HLS;
            boolean dash=item.kind==BrowserMediaEvidence.Kind.DASH;
            String title=capturedMediaTitle(item);
            String size=item.verifiedBytes>0?MainActivity.size(item.verifiedBytes)
                    :estimatedMediaSize(context.tab,item,captured);
            int[] wish={1};
            Runnable take=()->{
                sheet.dismiss();
                if(!context.stillCurrent())return;
                streamWish=wish[0];wish[0]=1;
                if(hls){
                    BrowserMediaTrace trace=takeMediaSupport(context,BrowserMediaTrace.Code.HLS_SELECTED);
                    if(Build.VERSION.SDK_INT>=29&&playback!=null&&BrowserHlsPlan.capturedAddress(item.address)!=null){
                        inspectCapturedHls(context,item,playback,trace);
                    }else{
                        if(trace!=null)trace.note(BrowserMediaTrace.Stage.INSPECT_ENTRY,BrowserMediaTrace.Code.UNSUPPORTED);
                        hlsNotice(getString(R.string.browser_captured_unavailable));
                    }
                }else if(dash){
                    BrowserDashExportSheet.show(this,item.address,null);
                }else if(item.kind==BrowserMediaEvidence.Kind.DIRECT){
                    BrowserMediaTrace trace=takeMediaSupport(context,BrowserMediaTrace.Code.DIRECT_HANDOFF);
                    if(Build.VERSION.SDK_INT>=29&&playback!=null)confirmCapturedVideo(context,item,playback,trace);
                    else hlsNotice(getString(R.string.browser_captured_unavailable));
                }else{
                    BrowserMediaTrace trace=takeMediaSupport(context,BrowserMediaTrace.Code.SUBTITLE_HANDOFF);
                    if(playback!=null)confirmCapturedSubtitle(context,item,playback,trace);
                    else offer(item.address.toASCIIString(),null,"text/vtt",-1,context,trace);
                }
            };
            Button row=sheetRow(sheet,title+"\n"+size,item.kind==BrowserMediaEvidence.Kind.SUBTITLE?R.drawable.ic_type_text:R.drawable.ic_type_video,
                    GroupedSurface.position(i,captured.size()),false,take);
            row.setSingleLine(false);row.setMaxLines(2);
            row.setContentDescription(getString(R.string.browser_media_save_named,title,size));
            LinearLayout.LayoutParams tall=(LinearLayout.LayoutParams)row.getLayoutParams();tall.height=dp(60);
            LinearLayout line=new LinearLayout(this);line.setGravity(Gravity.CENTER_VERTICAL);
            int at=sheet.content.indexOfChild(row);sheet.content.removeView(row);
            line.addView(row,new LinearLayout.LayoutParams(0,dp(60),1));
            if((hls||item.kind==BrowserMediaEvidence.Kind.DIRECT)&&playback!=null){
                ImageButton play=iconButton(getString(R.string.browser_interface_hls_play),R.drawable.ic_play,false,v->{
                    if(hls){wish[0]=2;take.run();return;}
                    sheet.dismiss();
                    if(context.stillCurrent())watch(BrowserPlaybackActivity.file(this,item.address,item.mediaMime,playback,context.view.getTitle()));
                });
                barIcon(play,R.drawable.ic_play);
                LinearLayout.LayoutParams beside=new LinearLayout.LayoutParams(dp(50),dp(50));beside.setMarginStart(dp(4));line.addView(play,beside);
                // On a television a video is there to be watched; saving it stays one step to the side.
                if(UiTheme.television(this)){row.setOnClickListener(v->play.performClick());row.setContentDescription(title+", "+size);}
            }
            ImageButton save=iconButton(getString(R.string.browser_captured_save_action),R.drawable.ic_download,false,v->take.run());
            barIcon(save,R.drawable.ic_download);save.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams edge=new LinearLayout.LayoutParams(dp(50),dp(50));edge.setMarginStart(dp(2));line.addView(save,edge);
            sheet.content.addView(line,at,tall);
            if(playback!=null&&!hls&&!dash&&item.verifiedBytes<=0)sizeChecks.add(()->resolveMediaSize(sheet,row,title,item.address,playback,
                    item.kind==BrowserMediaEvidence.Kind.SUBTITLE));
        }
        for(int i=0;i<declared.size();i++){
            BrowserMediaChoices.Choice choice=declared.get(i);
            LinearLayout row=new LinearLayout(this);row.setOrientation(LinearLayout.VERTICAL);
            row.setPaddingRelative(dp(12),dp(8),dp(12),dp(8));row.setMinimumHeight(dp(56));
            TextView filename=sheet.text(choice.label,15,theme.ink);
            filename.setTypeface(getResources().getFont(R.font.inter_medium));
            filename.setSingleLine();filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            String facts=mediaFormat(choice.mime)+" · "+(choice.quality.isEmpty()?getString(R.string.browser_interface_quality_unknown):choice.quality);
            if(!choice.url.getHost().equalsIgnoreCase(context.page.getHost()))facts+=" · "+choice.url.getHost();
            String description=facts;
            TextView details=sheet.text(detailsWithUnknownSize(facts),12,theme.muted);details.setMaxLines(2);
            details.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(filename);row.addView(details);
            filename.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            details.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.setContentDescription(choice.label+", "+facts);
            row.setFocusable(true);
            row.setOnClickListener(v->{
                sheet.dismiss();
                if(context.stillCurrent()&&BrowserDownloadProtocol.direct(choice.url.toASCIIString())!=null){
                    BrowserMediaTrace trace=takeMediaSupport(context,BrowserMediaTrace.Code.DIRECT_HANDOFF);
                    offerNow=true;
                    offer(choice.url.toASCIIString(),null,choice.mime,-1,context,trace);
                }
            });
            GroupedSurface.bind(row,theme,GroupedSurface.position(i,declared.size()),false);
            LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(-1,-2);spacing.bottomMargin=dp(2);
            BrowserDownloadProtocol.PlaybackContext playback=new BrowserDownloadProtocol.PlaybackContext(
                    context.page,context.view.getSettings().getUserAgentString());
            LinearLayout line=new LinearLayout(this);line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(row,new LinearLayout.LayoutParams(0,-2,1));
            if(choice.mime!=null&&choice.mime.startsWith("video/")&&BrowserDownloadProtocol.direct(choice.url.toASCIIString())!=null){
                ImageButton play=iconButton(getString(R.string.browser_interface_hls_play),R.drawable.ic_play,false,v->{
                    sheet.dismiss();
                    if(context.stillCurrent())watch(BrowserPlaybackActivity.file(this,choice.url,choice.mime,playback,context.view.getTitle()));
                });
                barIcon(play,R.drawable.ic_play);
                LinearLayout.LayoutParams beside=new LinearLayout.LayoutParams(dp(50),dp(50));beside.setMarginStart(dp(4));line.addView(play,beside);
                if(UiTheme.television(this))row.setOnClickListener(v->play.performClick());
            }
            sheet.content.addView(line,spacing);
            sizeChecks.add(()->resolveMediaSize(sheet,details,description,choice.url,playback,false));
        }
        List<View> rare=new ArrayList<>();
        Button more=sheetRow(sheet,getString(R.string.browser_media_missing),R.drawable.ic_help_center,GroupedSurface.SINGLE,false,()->{
            for(View row:rare)row.setVisibility(row.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE);
        });
        if(Build.VERSION.SDK_INT>=29&&reviewablePage(context))
            rare.add(sheetRow(sheet,getString(R.string.browser_interface_check_hls),R.drawable.ic_video,GroupedSurface.SINGLE,false,()->{
                sheet.dismiss();discoverHls(context);
            }));
        if(!privateWindow()){
            rare.add(sheetRow(sheet,getString(R.string.browser_interface_media_report_start),R.drawable.ic_document,
                    GroupedSurface.SINGLE,false,()->{
                        if(mediaPicker!=sheet||!sheet.isShowing()||!context.stillCurrent()||privateWindow())return;
                        clearMediaSupport();
                        BrowserMediaTrace trace=new BrowserMediaTrace();
                        mediaSupportTrace=trace;armedMediaSupport=context.mediaReportToken;
                        int hlsCount=0;
                        for(BrowserMediaEvidence.Row item:captured)if(item.kind==BrowserMediaEvidence.Kind.HLS)hlsCount++;
                        trace.count(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.CAPTURED_HLS,hlsCount);
                        trace.count(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.CAPTURED_FILES,captured.size()-hlsCount);
                        trace.count(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.DECLARED_FILES,declared.size());
                        if(!javaScriptEnabled)trace.note(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.PAGE_SCRIPT_DISABLED);
                        if(scriptFailed)trace.note(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.SCRIPT_FAILED);
                        if(captured.isEmpty()&&declared.isEmpty())
                            trace.note(BrowserMediaTrace.Stage.DETECTION,BrowserMediaTrace.Code.NO_CANDIDATES);
                        hlsNotice(getString(R.string.browser_interface_media_report_started));
                    }));
            rare.add(sheetRow(sheet,getString(R.string.browser_interface_media_report_view),R.drawable.ic_document,
                    GroupedSurface.SINGLE,false,()->{
                        if(mediaSupportTrace!=null&&mediaSupportTrace.active()){
                            sheet.dismiss();viewMediaSupport();
                        }else hlsNotice(getString(R.string.browser_interface_media_report_empty));
                    }));
        }
        for(View row:rare)row.setVisibility(View.GONE);
        if(rare.isEmpty())more.setVisibility(View.GONE);
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        mediaPicker=sheet;
        List<java.util.concurrent.Future<?>> pendingSizes=new ArrayList<>(2);
        sheet.setOnDismissListener(d->{
            if(mediaPicker==sheet)mediaPicker=null;
            for(java.util.concurrent.Future<?> pending:pendingSizes)pending.cancel(true);
        });
        sheet.show();
        for(int lane=0;lane<Math.min(2,sizeChecks.size());lane++){
            int start=lane;
            pendingSizes.add(mediaSizeWorker.submit(()->{
                for(int i=start;i<sizeChecks.size()&&!Thread.currentThread().isInterrupted();i+=2)sizeChecks.get(i).run();
            }));
        }
    }

    private String detailsWithUnknownSize(String details){return details+" · "+getString(R.string.browser_interface_size_unknown);}

    private String estimatedMediaSize(BrowserTab tab,BrowserMediaEvidence.Row row,List<BrowserMediaEvidence.Row> choices){
        long first=tab.mediaEvidence.estimatedBytes(tab.mediaGeneration,row),last=first;
        if(row.adaptive){
            for(BrowserMediaEvidence.Row variant:choices){
                if(!row.address.equals(variant.master))continue;
                long estimate=tab.mediaEvidence.estimatedBytes(tab.mediaGeneration,variant);
                if(estimate<=0)continue;
                if(first<=0||estimate<first)first=estimate;
                last=Math.max(last,estimate);
            }
        }
        if(first<=0)return getString(R.string.browser_interface_size_unknown);
        String amount=MainActivity.size(first);
        if(last>first)amount+=" – "+MainActivity.size(last);
        return getString(R.string.browser_interface_estimated_size,amount);
    }

    private void resolveMediaSize(AppSheet sheet,TextView row,String label,URI uri,
            BrowserDownloadProtocol.PlaybackContext playback,boolean subtitle){
            BrowserDownloadProtocol.Gate gate=()->{
                if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException();
            };
            try{
                long size;
                try{
                    BrowserDownloadProtocol.Head head=readMediaHead(uri,playback,gate,true);
                    size=head.status==200?BrowserDownloadProtocol.mediaLength(head,subtitle)
                            :BrowserDownloadProtocol.mediaRangeLength(head,subtitle);
                }
                catch(BrowserDownloadProtocol.Rejected unavailable){size=-1;}
                if(size<0)size=BrowserDownloadProtocol.mediaLength(readMediaHead(uri,playback,gate,false),subtitle);
                if(size<0)return;
                long bytes=size;
                main.post(()->{
                    if(mediaPicker==sheet&&sheet.isShowing())
                        row.setText(getString(row instanceof Button?R.string.ui_pair_lines:R.string.ui_pair_inline,
                                label,MainActivity.size(bytes)));
                });
            }catch(IOException|RuntimeException unavailable){/* The size is optional. */}
    }

    private BrowserDownloadProtocol.Head readMediaHead(URI uri,BrowserDownloadProtocol.PlaybackContext playback,
            BrowserDownloadProtocol.Gate gate,boolean range)throws IOException{
        try(BrowserPublicTls.HttpResponse response=BrowserPublicTls.openDownload(uri,gate,socket->{},null,null,null,true,
                address->range?BrowserDownloadProtocol.capturedSizeRangeRequest(address,playback)
                        :BrowserDownloadProtocol.capturedMetadataRequest(address,playback))){
            return response.head;
        }
    }

    private String capturedMediaTitle(BrowserMediaEvidence.Row item){
        if(item.adaptive)return getString(R.string.browser_captured_adaptive);
        if(item.kind==BrowserMediaEvidence.Kind.DASH)return getString(R.string.browser_dash_title);
        if(item.kind==BrowserMediaEvidence.Kind.HLS){
            return pictureHeight(item)<=0?getString(R.string.browser_captured_playlist):pictureHeight(item)+"p";
        }
        if(item.kind==BrowserMediaEvidence.Kind.DIRECT){
            if(!"video/mp4".equals(item.mediaMime)){
                String format=BrowserDownloadProtocol.mediaExtension(item.mediaMime).toUpperCase(java.util.Locale.ROOT);
                return item.resolution.isEmpty()?format:format+" · "+item.resolution;
            }
            return item.label.isEmpty()?getString(R.string.browser_captured_mp4_quality,item.resolution)
                    :getString(R.string.browser_captured_mp4_duration,item.resolution,item.label);
        }
        String path=item.address.getPath();
        String label=item.label.isEmpty()?path.substring(path.lastIndexOf('/')+1):item.label;
        return label.isEmpty()?getString(R.string.browser_captured_subtitle_unnamed)
                :getString(R.string.browser_captured_subtitle,label);
    }

    private void confirmCapturedSubtitle(PageContext page,BrowserMediaEvidence.Row subtitle,
            BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace){
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.WAITING_CONFIRMATION);
        String path=subtitle.address.getPath();
        String filename=path.substring(path.lastIndexOf('/')+1);
        if(!filename.toLowerCase(java.util.Locale.ROOT).endsWith(".vtt"))
            filename=(subtitle.label.isEmpty()?"Subtitle":subtitle.label)+".vtt";
        String token=UUID.randomUUID().toString().replace("-","").substring(0,12);
        String name=BrowserRules.preferredDownloadName(filename,token);
        BrowserDownloadService.Job refresh=refreshJob(false);
        if(refresh==null){
            if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.APPROVED);
            startBrowserDownload(new BrowserDirectDownload(getApplicationContext(),subtitle.address,name,playback,true)
                    .withDiagnostics(trace),null,page.page);
            return;
        }
        AppSheet sheet=new AppSheet(this,refresh==null?getString(R.string.browser_interface_subtitle_save_review):getString(R.string.browser_download_use_link));
        sheet.content.addView(sheet.text(name,15,theme.ink));
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(refresh==null?getString(R.string.browser_interface_subtitle_save):getString(R.string.browser_download_use_link),true,false,()->{
            if(!page.stillCurrent())return;
            if(refresh==null){
                if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.APPROVED);
                startBrowserDownload(new BrowserDirectDownload(getApplicationContext(),subtitle.address,name,playback,true)
                        .withDiagnostics(trace),null,page.page);
            }
            else if(refresh.direct.isSubtitle())useRefreshedDirect(refresh,subtitle.address,playback);
            else hlsNotice(getString(R.string.browser_interface_choose_replacement_video));
        });
        showApproval(sheet);
    }

    private void watch(Intent player){startActivity(player.putExtra(BrowserPlaybackActivity.EXTRA_UNSEEN,privateWindow()));}

    private void confirmCapturedVideo(PageContext context,BrowserMediaEvidence.Row item,
            BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace){
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.WAITING_CONFIRMATION);
        String path=item.address.getPath();
        String token=UUID.randomUUID().toString().replace("-","").substring(0,12);
        String filename=path.substring(path.lastIndexOf('/')+1);
        String extension="."+BrowserDownloadProtocol.mediaExtension(item.mediaMime);
        if(!filename.toLowerCase(java.util.Locale.ROOT).endsWith(extension)){
            String title=context.view.getTitle();
            if(title!=null&&!title.trim().isEmpty())filename=title.trim()+(item.resolution.isEmpty()?"":" - "+item.resolution);
            if(filename.isEmpty())filename=getString(R.string.browser_interface_video);
            filename+=extension;
        }
        String name=BrowserRules.preferredDownloadName(filename,token);
        BrowserDownloadService.Job refresh=refreshJob(false);
        if(refresh==null){startDirect(item.address,name,playback,trace);return;}
        int review="video/mp4".equals(item.mediaMime)?R.string.browser_captured_save_mp4:R.string.browser_interface_download_review;
        AppSheet sheet=new AppSheet(this,getString(refresh==null?review:R.string.browser_download_use_link));
        sheet.content.addView(sheet.text(capturedMediaTitle(item),15,theme.ink));
        sheet.content.addView(sheet.text(name,13,theme.muted));
        if(item.verifiedBytes>0)sheet.content.addView(sheet.text(MainActivity.size(item.verifiedBytes),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(getString(refresh==null?R.string.browser_captured_save_action:R.string.browser_download_use_link),true,false,()->{
            if(context.stillCurrent())startDirect(item.address,name,playback,trace);
        });
        showApproval(sheet);
    }

    private String mediaFormat(String mime){
        switch(mime){
            case "video/mp4":return "MP4";
            case "video/webm":return "WebM";
            case "video/ogg":return "Ogg";
            case "video/x-m4v":return "M4V";
            case "video/quicktime":return "MOV";
            default:return getString(R.string.browser_interface_video);
        }
    }

    private void addLink(){
        if(approval!=null)return;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_add_link));
        EditText link=new Controls.Field(this);link.setSingleLine();link.setHint("https://");
        link.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI
                |InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        link.setSaveEnabled(false);link.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if(Build.VERSION.SDK_INT>=30)link.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        link.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        link.setTypeface(getResources().getFont(R.font.inter));link.setTextSize(15);
        link.setTextColor(theme.ink);link.setHintTextColor(theme.muted);
        link.setPaddingRelative(dp(12),0,dp(12),0);
        link.setBackground(theme.searchFieldBackground(dp(18),dp(1)));
        sheet.content.addView(link,new LinearLayout.LayoutParams(-1,dp(52)));
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(getString(R.string.browser_interface_review),true,false,null).setOnClickListener(v->{
            String raw=link.getText().toString().trim();
            if(BrowserRules.https(raw)==null){link.setError(getString(R.string.browser_interface_use_direct_https));return;}
            approval=null;sheet.dismiss();offer(raw,null,null,-1);
        });
        showApproval(sheet);
    }

    private void showAddDownload(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_add_downloads));
        sheetRow(sheet,getString(R.string.browser_interface_enter_link),R.drawable.ic_chevron_right,GroupedSurface.START,false,
                ()->{sheet.dismiss();addLink();});
        sheetRow(sheet,getString(R.string.browser_interface_paste_links),R.drawable.ic_paste,GroupedSurface.SOFT,false,
                ()->{sheet.dismiss();reviewLinks(readClipboard(),false);});
        sheetRow(sheet,getString(R.string.browser_interface_import_link_list),R.drawable.ic_document,GroupedSurface.END,false,
                ()->{sheet.dismiss();chooseTextFile(IMPORT_LINKS);});
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);sheet.show();
    }

    boolean torrentReviewEnabled(){
        return !privateWindow()&&BrowserTorrentReviewSheet.available(this)
                &&getSharedPreferences("browser-download-options",MODE_PRIVATE).getBoolean(TORRENT_REVIEW_PREF,false);
    }

    private boolean torrentPublicQaAvailable(){
        return BuildConfig.DEBUG&&BuildConfig.TORRENT_FIXTURE_LAB&&Build.VERSION.SDK_INT>=29
                &&!privateWindow()&&"com.callcraftstudio.anything.torrentqa.fresh".equals(getPackageName());
    }

    private boolean torrentPublicQaEnabled(){
        return torrentPublicQaAvailable()&&!isFinishing()&&!isDestroyed()
                &&getSharedPreferences("browser-download-options",MODE_PRIVATE).getBoolean(TORRENT_PUBLIC_QA_PREF,false);
    }

    private boolean showTorrentPublicQa(Uri selected){
        if(!torrentPublicQaEnabled())return false;
        try{
            Class<?> screen=Class.forName("dev.fastsearch.android.BrowserTorrentPublicQaSheet",false,getClassLoader());
            java.lang.reflect.Method entry=screen.getDeclaredMethod("show",Activity.class,Uri.class,
                    java.util.function.BooleanSupplier.class);
            return Boolean.TRUE.equals(entry.invoke(null,this,selected,
                    (java.util.function.BooleanSupplier)this::torrentPublicQaEnabled));
        }catch(ReflectiveOperationException|LinkageError|SecurityException unavailable){
            return false;
        }
    }

    private boolean showTorrentPublicQaMagnet(){
        if(!torrentPublicQaEnabled())return false;
        try{
            Class<?> screen=Class.forName("dev.fastsearch.android.BrowserTorrentPublicQaSheet",false,getClassLoader());
            java.lang.reflect.Method entry=screen.getDeclaredMethod("showMagnet",Activity.class,
                    java.util.function.BooleanSupplier.class);
            return Boolean.TRUE.equals(entry.invoke(null,this,(java.util.function.BooleanSupplier)this::torrentPublicQaEnabled));
        }catch(ReflectiveOperationException|LinkageError|SecurityException unavailable){
            return false;
        }
    }

    private boolean torrentStandardQaEnabled(){
        return BuildConfig.TORRENT_INGRESS_LAB&&torrentPublicQaEnabled();
    }

    private boolean showTorrentStandardQa(Uri selected){
        if(!torrentStandardQaEnabled())return false;
        try{
            Class<?> screen=Class.forName("dev.fastsearch.android.BrowserTorrentStandardAnnounceQaSheet",false,getClassLoader());
            java.lang.reflect.Method entry=screen.getDeclaredMethod("show",Activity.class,Uri.class,
                    java.util.function.BooleanSupplier.class);
            return Boolean.TRUE.equals(entry.invoke(null,this,selected,
                    (java.util.function.BooleanSupplier)this::torrentStandardQaEnabled));
        }catch(ReflectiveOperationException|LinkageError|SecurityException unavailable){
            return false;
        }
    }

    private void pickLocalTorrent(){pickTorrentDocument(PICK_TORRENT_REVIEW);}

    private void pickTorrentDocument(int request){
        if(request==PICK_TORRENT_REVIEW){if(!torrentReviewEnabled())return;}
        else if(request==PICK_TORRENT_PUBLIC_QA||request==PICK_TORRENT_DIRECT_QA){if(!torrentPublicQaEnabled())return;}
        else if(request==PICK_TORRENT_STANDARD_QA){if(!torrentStandardQaEnabled())return;}
        else return;
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY,true)
                .putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"application/x-bittorrent","application/x-torrent","application/octet-stream"});
        pickImport(request,intent);
    }

    /** A site asked for files. One chooser at a time; closing it answers the site with nothing. */
    private boolean chooseUpload(android.webkit.ValueCallback<Uri[]> reply,android.webkit.WebChromeClient.FileChooserParams wanted){
        answerUpload(null);
        uploadReply=reply;uploadMany=wanted.getMode()==android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;
        uploadOther=wanted.createIntent();uploadProfile=uploadProfile(wanted.getAcceptTypes());
        if(!FileIndex.hasAccess(this)){otherUpload();return true;}
        startActivityForResult(ToolInputPicker.pick(this,uploadProfile,uploadMany?ToolInputPicker.MAX_SELECTION:1,null,true),PICK_UPLOAD);
        return true;
    }
    private void otherUpload(){
        try{startActivityForResult(uploadOther,PICK_UPLOAD_OTHER);}
        catch(RuntimeException unavailable){answerUpload(null);hlsNotice(getString(R.string.browser_interface_file_picker_unavailable));}
    }
    private void answerUpload(Uri[] files){
        android.webkit.ValueCallback<Uri[]> reply=uploadReply;uploadReply=null;uploadOther=null;
        if(reply!=null)reply.onReceiveValue(files);
    }
    private static ToolInputPicker.Profile uploadProfile(String[] accepted){
        ToolInputPicker.Profile found=null;
        for(String list:accepted==null?new String[0]:accepted)for(String type:list.toLowerCase(Locale.ROOT).split(",")){
            type=type.trim();if(type.isEmpty())continue;
            ToolInputPicker.Profile next=type.startsWith("image/")||type.matches("\\.(jpe?g|png|webp|gif|heic)")?ToolInputPicker.Profile.PHOTOS
                    :type.startsWith("video/")?ToolInputPicker.Profile.VIDEO:type.startsWith("audio/")?ToolInputPicker.Profile.AUDIO
                    :type.equals("application/pdf")||type.equals(".pdf")?ToolInputPicker.Profile.PDF:ToolInputPicker.Profile.ANY_FILE;
            if(found!=null&&found!=next)return ToolInputPicker.Profile.ANY_FILE;
            found=next;
        }
        return found==null?ToolInputPicker.Profile.ANY_FILE:found;
    }
    /** Files from the in-app picker, turned into the read-only addresses the rest of the browser expects. */
    private Uri[] pickedFiles(Intent data,ToolInputPicker.Profile profile,int limit){
        try{
            List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(data,profile,limit);
            Uri[] result=new Uri[files.size()];
            for(int i=0;i<result.length;i++){
                File file=new File(files.get(i).path);
                result[i]=RootFileProvider.issue(this,new dev.fastsearch.core.FileEntry(file.getPath(),false,file.length(),file.lastModified()),false,files.get(i).identity);
            }
            return result.length==0?null:result;
        }catch(Exception changed){hlsNotice(getString(R.string.browser_interface_link_file_read_failed));return null;}
    }
    private static ToolInputPicker.Profile importProfile(int request){
        switch(request){
            case PICK_THEME_PACKAGE:case IMPORT_WORKSPACE:return ToolInputPicker.Profile.BACKUP;
            case SCAN_QR_IMAGE:return ToolInputPicker.Profile.PHOTOS;
            case IMPORT_LINKS:case IMPORT_AD_RULES:return ToolInputPicker.Profile.PLAIN_TEXT;
            default:return ToolInputPicker.Profile.TORRENT;
        }
    }
    private void pickImport(int request,Intent other){
        if(!FileIndex.hasAccess(this)){
            try{startActivityForResult(other,request);}
            catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_interface_file_picker_unavailable));}
            return;
        }
        importOther=other;
        startActivityForResult(ToolInputPicker.pick(this,importProfile(request),1,null,true),request);
    }

    private void chooseTextFile(int request){
        pickImport(request,new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"));
    }

    private CharSequence readClipboard(){
        ClipboardManager manager=getSystemService(ClipboardManager.class);
        ClipData clip=manager==null?null:manager.getPrimaryClip();
        return clip==null||clip.getItemCount()==0?"":clip.getItemAt(0).getText();
    }

    private void reviewLinks(CharSequence input,boolean openTabs){
        if(input==null||input.length()>65536){hlsNotice(getString(R.string.browser_interface_link_list_limit));return;}
        Set<URI> links=new java.util.LinkedHashSet<>();
        for(String line:input.toString().split("\\s+")){
            URI uri=openTabs?BrowserRules.browsingHttps(line):BrowserRules.https(line);
            if(uri!=null)links.add(uri);
            if(links.size()==32)break;
        }
        if(links.isEmpty()){hlsNotice(getString(R.string.browser_interface_no_public_links));return;}
        AppSheet sheet=new AppSheet(this,openTabs?getString(R.string.browser_interface_open_link_tabs):getString(R.string.browser_interface_review_download_links));
        if(!openTabs)sheet.content.addView(sheet.text(getString(R.string.browser_download_method_link_list),13,theme.muted));
        for(URI uri:links){
            TextView title=sheet.text(uri.getHost()+" · "+uri.getPath(),13,theme.ink);
            title.setMaxLines(2);title.setEllipsize(TextUtils.TruncateAt.END);
            title.setPaddingRelative(dp(8),dp(6),dp(8),dp(6));sheet.content.addView(title);
        }
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(openTabs?getString(R.string.browser_interface_open_tabs):getString(R.string.browser_interface_queue_downloads),true,false,()->{
            for(URI uri:links){
                if(openTabs){
                    if(sessions.size()>=MAX_TABS)break;
                    BrowserTab tab=new BrowserTab();tab.pendingLink=uri;sessions.add(tab);
                }else{
                    String name=URLUtil.guessFileName(uri.toASCIIString(),null,null);
                    enqueue(uri,BrowserRules.preferredDownloadName(name,UUID.randomUUID().toString().replace("-","").substring(0,12)));
                }
            }
            if(openTabs){storeTabs();refreshCapturedMedia();showTabs();}
        });
        showApproval(sheet);
    }

    private void showQrScan(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_qr_scan));
        addMenuBack(sheet,this::showPageActions);
        Intent camera=ScanDocuments.camera(this);
        sheetRow(sheet,getString(R.string.browser_qr_camera),R.drawable.ic_preview_focus,GroupedSurface.START,false,()->{
            if(camera!=null){sheet.dismiss();openQrInput(camera,SCAN_QR_CAMERA);}
        }).setEnabled(camera!=null);
        sheetRow(sheet,getString(R.string.browser_qr_image),R.drawable.ic_file,GroupedSurface.END,false,()->{
            sheet.dismiss();
            pickImport(SCAN_QR_IMAGE,new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"));
        });
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);sheet.show();
    }

    private void openQrInput(Intent input,int request){
        try{startActivityForResult(input,request);}
        catch(android.content.ActivityNotFoundException|SecurityException unavailable){
            hlsNotice(getString(R.string.browser_qr_input_unavailable));
        }
    }

    @SuppressWarnings("deprecation")
    private void readQrResult(int request,Intent data){
        worker.execute(()->{
            String text=null;
            try{
                if(request==SCAN_QR_CAMERA&&data!=null){
                    Bitmap photo=Build.VERSION.SDK_INT>=33?data.getParcelableExtra("data",Bitmap.class)
                            :data.getParcelableExtra("data");
                    text=BrowserQrCode.read(photo);
                }else if(data!=null&&data.getData()!=null){
                    text=BrowserQrCode.read(getContentResolver(),data.getData());
                }
            }catch(IOException|RuntimeException unreadable){/* The selected image could not be decoded. */}
            String decoded=text;
            main.post(()->{
                if(isFinishing()||isDestroyed()||approval!=null)return;
                if(decoded==null){hlsNotice(getString(R.string.browser_qr_unreadable));return;}
                URI destination=decoded.length()<=4096?BrowserRules.browsingHttps(decoded):null;
                if(destination==null){hlsNotice(getString(R.string.browser_qr_unsupported));return;}
                AppSheet review=new AppSheet(this,getString(R.string.browser_qr_review));
                TextView address=review.text(destination.toASCIIString(),14,theme.ink);
                address.setTextIsSelectable(true);
                review.content.addView(address);
                review.action(getString(R.string.browser_workspace_cancel),false,false,null);
                review.action(getString(R.string.browser_qr_open),true,false,()->navigate(destination));
                showApproval(review);
            });
        });
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==PICK_UPLOAD||request==PICK_UPLOAD_OTHER){
            if(uploadReply==null)return;
            if(request==PICK_UPLOAD&&ToolInputPicker.requestedAndroidFiles(result,data)){otherUpload();return;}
            answerUpload(result!=RESULT_OK?null:request==PICK_UPLOAD?pickedFiles(data,uploadProfile,uploadMany?ToolInputPicker.MAX_SELECTION:1)
                    :android.webkit.WebChromeClient.FileChooserParams.parseResult(result,data));
            return;
        }
        if(importOther!=null&&request!=PICK_DOWNLOAD_FOLDER&&request!=SCAN_QR_CAMERA){
            Intent other=importOther;importOther=null;
            if(ToolInputPicker.requestedAndroidFiles(result,data)){
                try{startActivityForResult(other,request);}
                catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_interface_file_picker_unavailable));}
                return;
            }
            if(result==RESULT_OK&&data!=null&&data.getData()==null){
                Uri[] files=pickedFiles(data,importProfile(request),1);
                data=files==null?null:new Intent().setData(files[0]);
            }
        }
        if(request==PICK_TORRENT_STANDARD_QA){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&torrentStandardQaEnabled()
                    &&!showTorrentStandardQa(data.getData()))
                hlsNotice(getString(R.string.browser_torrent_public_qa_unavailable));
            return;
        }
        if(request==PICK_TORRENT_DIRECT_QA){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&torrentPublicQaEnabled()
                    &&!BrowserTorrentReceiveRuntimeSheet.show(this,data.getData(),this::torrentPublicQaEnabled))
                hlsNotice(getString(R.string.browser_torrent_public_qa_unavailable));
            return;
        }
        if(request==PICK_TORRENT_PUBLIC_QA){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&torrentPublicQaEnabled()
                    &&!showTorrentPublicQa(data.getData()))
                hlsNotice(getString(R.string.browser_torrent_public_qa_unavailable));
            return;
        }
        if(request==PICK_TORRENT_REVIEW){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null&&torrentReviewEnabled()){
                if(!BrowserTorrentReviewSheet.showTorrent(this,data.getData()))
                    hlsNotice(getString(R.string.browser_torrent_review_read_failed));
            }
            return;
        }
        if(request==PICK_DOWNLOAD_FOLDER){
            if(result==RESULT_OK&&data!=null&&canChangeDownloadFolder())changeDownloadFolder(data);
            else showDownloadLocation();
            return;
        }
        if(request==PICK_THEME_PACKAGE){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)reviewThemePackage(data.getData());
            else showWorkspaceTheme();
            return;
        }
        if(request==SCAN_QR_CAMERA||request==SCAN_QR_IMAGE){
            if(result==RESULT_OK)readQrResult(request,data);
            return;
        }
        if(request==EXPORT_WORKSPACE||request==IMPORT_WORKSPACE){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)handleWorkspaceBackup(request,data.getData());
            return;
        }
        if((request!=IMPORT_LINKS&&request!=IMPORT_AD_RULES)||result!=RESULT_OK||data==null||data.getData()==null)return;
        Uri uri=data.getData();
        worker.execute(()->{
            String text=null;
            try(InputStream stream=getContentResolver().openInputStream(uri)){
                if(stream!=null){
                    ByteArrayOutputStream output=new ByteArrayOutputStream();
                    byte[] bytes=new byte[4096];
                    for(int length;(length=stream.read(bytes))>0;){
                        if(output.size()+length>65536)throw new IOException("Text file is too large");
                        output.write(bytes,0,length);
                    }
                    text=new String(output.toByteArray(),StandardCharsets.UTF_8);
                }
            }catch(IOException|RuntimeException unreadable){/* Report the read failure in the sheet. */}
            String list=text;
            main.post(()->{
                if(isDestroyed()||isFinishing())return;
                if(list==null)hlsNotice(getString(R.string.browser_interface_link_file_read_failed));
                else if(request==IMPORT_AD_RULES)editAdRules(list);
                else reviewLinks(list,false);
            });
        });
    }

    private void showApproval(AppSheet sheet){
        showApproval(sheet,null);
    }

    private void showApproval(AppSheet sheet,Runnable onDismiss){
        leaveWebFullscreen(true,false);showControls();
        approval=sheet;
        sheet.setOnDismissListener(d->{
            if(approval==sheet)approval=null;
            if(onDismiss!=null)onDismiss.run();
        });
        sheet.show();
    }

    private void offer(String raw,String disposition,String mime,long length){
        offer(raw,disposition,mime,length,null);
    }

    private void offerBlob(BrowserTab tab,String url,String disposition){
        PageContext page=currentPage();
        if(page==null||page.tab!=tab||approval!=null)return;
        if(Build.VERSION.SDK_INT<29||!tab.mediaCaptureEnabled||!BrowserBlobDownload.fromPage(url,page.page)){
            hlsNotice(getString(R.string.browser_blob_unavailable));return;
        }
        page.view.evaluateJavascript(BrowserBlobDownload.inspectScript(url),response->{
            if(!page.stillCurrent()||approval!=null)return;
            try{
                org.json.JSONArray info=new org.json.JSONArray(response);
                int size=info.getInt(0);
                if(size<0||size>BrowserBlobDownload.MAX_BYTES)throw new org.json.JSONException("Invalid size");
                String mime=BrowserBlobDownload.mimeOrBinary(info.getString(1));
                String name=pageFileName(page,info.getString(2),disposition,mime);
                reviewPageFile(page,new BrowserBlobDownload(url,name,mime,size));
            }catch(org.json.JSONException|RuntimeException unavailable){hlsNotice(getString(R.string.browser_blob_unavailable));}
        });
    }

    private void offerInlineFile(BrowserTab tab,String url,String disposition){
        PageContext page=currentPage();
        if(page==null||page.tab!=tab||approval!=null)return;
        if(Build.VERSION.SDK_INT<29){hlsNotice(getString(R.string.browser_blob_unavailable));return;}
        worker.execute(()->{
            try{
                BrowserBlobDownload.InlineFile file=BrowserBlobDownload.parseDataUrl(url);
                main.post(()->{
                    if(page.stillCurrent()&&approval==null)
                        reviewPageFile(page,file.named(pageFileName(page,"",disposition,file.mime)));
                });
            }catch(IOException|RuntimeException unavailable){
                main.post(()->{if(page.stillCurrent())hlsNotice(getString(R.string.browser_blob_unavailable));});
            }
        });
    }

    private String pageFileName(PageContext page,String suggested,String disposition,String mime){
        String filename=suggested.isEmpty()?URLUtil.guessFileName("https://"+page.page.getRawAuthority()+"/download",
                disposition!=null&&disposition.length()<=1024?disposition:null,mime):suggested;
        String token=UUID.randomUUID().toString().replace("-","").substring(0,12);
        return BrowserRules.preferredDownloadName(filename,token);
    }

    private void reviewPageFile(PageContext page,BrowserBlobDownload file){
        AppSheet review=new AppSheet(this,getString(R.string.browser_interface_download_review));
        review.content.addView(review.text(file.name,15,theme.ink));
        review.content.addView(review.text(page.page.getHost()+" · "+MainActivity.size(file.size),13,theme.muted));
        review.action(getString(R.string.browser_workspace_cancel),false,false,null);
        review.action(getString(R.string.browser_download_method_use_anything),true,false,()->saveBlob(page,file));
        showApproval(review);
    }

    private void receiveInlineBlob(WebView view,long generation,URI origin,JSONObject record){
        PageContext page=currentPage();
        if(privateWindow()||Build.VERSION.SDK_INT<29||page==null||approval!=null||page.view!=view
                ||page.tab.mediaGeneration!=generation||!sameWebOrigin(page.page,origin))return;
        String url=record.optString("blobUrl");
        int size=record.optInt("size",-1);
        if(!BrowserBlobDownload.fromPage(url,page.page)||size<0||size>BrowserBlobDownload.MAX_BYTES){
            hlsNotice(getString(R.string.browser_blob_unavailable));return;
        }
        String mime=BrowserBlobDownload.mimeOrBinary(record.optString("mime"));
        String name=pageFileName(page,record.optString("name"),null,mime);
        reviewPageFile(page,new BrowserBlobDownload(url,name,mime,size));
    }

    private void receiveWorkerLink(WebView view,long generation,URI origin,JSONObject record){
        PageContext page=currentPage();
        URI address=BrowserRules.https(record.optString("workerLink"));
        if(privateWindow()||Build.VERSION.SDK_INT<29||page==null||approval!=null||page.view!=view
                ||page.tab.mediaGeneration!=generation||!sameWebOrigin(page.page,origin)
                ||!sameWebOrigin(origin,address))return;
        String suggested=record.optString("name");
        String disposition=suggested.isEmpty()?null:"attachment; filename=\""
                +pageFileName(page,suggested,null,null).replace("\"","")+"\"";
        offer(address.toASCIIString(),disposition,null,-1,null,null,
                view.getSettings().getUserAgentString(),page,false);
    }

    private final class WorkerFileReview{
        final PageContext page;
        final AppSheet sheet;
        final String name,id=UUID.randomUUID().toString();
        final long expectedSize;

        WorkerFileReview(PageContext page,AppSheet sheet,String name,long expectedSize){
            this.page=page;this.sheet=sheet;this.name=name;this.expectedSize=expectedSize;
        }
    }

    private void prepareWorkerFile(PageContext page,URI address,String name,long size,boolean attachment){
        if(!page.stillCurrent()||workerFileReview!=null||blobDownload!=null)return;
        AppSheet busy=new AppSheet(this,getString(R.string.browser_page_save_worker));
        busy.content.addView(busy.text(name,15,theme.ink));
        busy.action(getString(R.string.browser_workspace_cancel),false,false,null);
        WorkerFileReview request=new WorkerFileReview(page,busy,name,size);
        workerFileReview=request;
        Runnable timeout=()->{
            if(workerFileReview!=request)return;
            busy.dismiss();
            if(page.stillCurrent())hlsNotice(getString(R.string.browser_blob_unavailable));
        };
        showApproval(busy,()->{
            main.removeCallbacks(timeout);
            if(workerFileReview==request){
                workerFileReview=null;
                if(page.tab.view==page.view)page.view.evaluateJavascript(
                        "window[Symbol.for('anything.worker.abort')]?.("+JSONObject.quote(request.id)+")",null);
            }
        });
        main.postDelayed(timeout,45_000);
        page.view.evaluateJavascript("window[Symbol.for('anything.worker.download')]?.("
                +JSONObject.quote(address.toASCIIString())+","+JSONObject.quote(request.id)+","+attachment+")",started->{
            if(!"true".equals(started))timeout.run();
        });
    }

    private void receiveWorkerFile(WebView view,long generation,URI origin,JSONObject record){
        WorkerFileReview request=workerFileReview;
        if(request==null||request.page.view!=view||request.page.tab.mediaGeneration!=generation
                ||!request.id.equals(record.optString("workerFile"))||!sameWebOrigin(request.page.page,origin)
                ||!request.page.stillCurrent())return;
        String url=record.optString("blobUrl");
        int size=record.optInt("size",-1);
        workerFileReview=null;
        request.sheet.dismiss();
        if(!BrowserBlobDownload.fromPage(url,request.page.page)||size<0||size>BrowserBlobDownload.MAX_BYTES
                ||request.expectedSize>0&&request.expectedSize!=size){
            hlsNotice(getString(R.string.browser_blob_unavailable));return;
        }
        String mime=BrowserBlobDownload.mimeOrBinary(record.optString("mime"));
        saveBlob(request.page,new BrowserBlobDownload(url,request.name,mime,size));
    }

    private void saveBlob(PageContext page,BrowserBlobDownload file){
        if(Build.VERSION.SDK_INT<29){hlsNotice(getString(R.string.browser_blob_unavailable));return;}
        if(!page.stillCurrent()||blobDownload!=null)return;
        blobDownload=file;
        AppSheet busy=new AppSheet(this,getString(R.string.browser_transfer_ui_downloading));
        busy.content.addView(busy.text(file.name,15,theme.ink));
        busy.action(getString(R.string.browser_workspace_cancel),false,false,null);
        showApproval(busy,()->{
            if(blobDownload==file){blobDownload=null;file.cancel();}
        });
        BrowserDownloadDestination.Location location=BrowserDownloadDestination.Location.current(this);
        worker.execute(()->{
            boolean saved=false;
            try{
                saved=file.save(getApplicationContext(),location,(offset,count)->main.post(()->{
                    if(blobDownload!=file)return;
                    if(!page.stillCurrent()){busy.dismiss();return;}
                    page.view.evaluateJavascript(file.readScript(offset,count),accepted->{
                        if(!"true".equals(accepted))file.receive(file.id,offset,"");
                    });
                }))!=null;
            }catch(Exception unavailable){/* The owned pending file is rolled back by the writer. */}
            boolean published=saved;
            main.post(()->{
                if(blobDownload!=file)return;
                blobDownload=null;
                busy.dismiss();
                if(published)showDownloadQueue();
                else hlsNotice(getString(R.string.browser_blob_unavailable));
            });
        });
    }

    private void offer(String raw,String disposition,String mime,long length,PageContext requiredPage){
        offer(raw,disposition,mime,length,requiredPage,null);
    }

    private void offer(String raw,String disposition,String mime,long length,PageContext requiredPage,
            BrowserMediaTrace trace){
        offer(raw,disposition,mime,length,requiredPage,trace,null);
    }

    private void offer(String raw,String disposition,String mime,long length,PageContext requiredPage,
            BrowserMediaTrace trace,String userAgent){
        offer(raw,disposition,mime,length,requiredPage,trace,userAgent,null,false);
    }

    private void offer(String raw,String disposition,String mime,long length,PageContext requiredPage,
            BrowserMediaTrace trace,String userAgent,PageContext pageFileSource,boolean pageAttachment){
        boolean now=offerNow;offerNow=false;
        if(privateWindow()){
            hlsNotice(getString(R.string.browser_private_download_blocked));
            return;
        }
        if(requiredPage!=null&&!requiredPage.stillCurrent())return;
        if(!foreground||isFinishing()||approval!=null)return;
        URI uri=BrowserRules.https(raw);
        if(uri==null){message(getString(R.string.browser_interface_direct_rule));return;}
        String basis;
        try{basis=URLUtil.guessFileName(uri.toASCIIString(),
                disposition!=null&&disposition.length()<=1024?disposition:null,
                mime!=null&&mime.length()<=128?mime:null);}
        catch(RuntimeException invalid){basis="download";}
        String name=BrowserRules.preferredDownloadName(basis,UUID.randomUUID().toString().replace("-","").substring(0,12));
        boolean eligible=Build.VERSION.SDK_INT>=29&&BrowserDownloadProtocol.direct(raw)!=null
                &&length<=BrowserDownloadProtocol.MAX_BYTES;
        if(requiredPage!=null&&!eligible)return;
        BrowserDownloadService.Job refresh=refreshJob(false);
        if(refresh!=null&&!eligible){hlsNotice(getString(R.string.browser_download_refresh_failed));return;}
        if(now&&eligible&&refresh==null){startDirect(uri,name,null,trace,userAgent);return;}
        boolean canChoose=eligible&&requiredPage==null&&refresh==null;
        boolean useAndroid=!eligible||canChoose&&BrowserDownloadDestination.preferAndroidDownloads(this);
        String location=getString(R.string.browser_interface_download_location_default);
        if(Build.VERSION.SDK_INT>=29){
            BrowserDownloadDestination.Location destination=BrowserDownloadDestination.Location.current(this);
            String picked=useAndroid?null:destination.pickedFolderLabel();
            location=picked!=null?picked:destination.folder.isEmpty()?getString(R.string.browser_workspace_downloads)
                    :getString(R.string.browser_interface_download_subfolder,destination.folder);
        }
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.WAITING_CONFIRMATION);
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_interface_download_review));
        TextView file=sheet.text(name,15,theme.ink);
        file.setTypeface(getResources().getFont(R.font.inter_medium));
        file.setMaxLines(2);file.setEllipsize(TextUtils.TruncateAt.END);
        sheet.content.addView(file);
        String detail=getString(R.string.browser_interface_download_destination, uri.getHost(), location)
                +(length>0?" · "+MainActivity.size(length):"")
                +"\n"+getString(useAndroid?R.string.browser_download_method_android_detail
                :R.string.browser_download_method_anything_detail);
        TextView info=sheet.text(detail,13,theme.muted);info.setPadding(0,dp(8),0,dp(12));
        sheet.content.addView(info);
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        Runnable direct=()->{
            if(requiredPage==null||requiredPage.stillCurrent())startDirect(uri,name,null,trace,userAgent);
            else hlsNotice(getString(R.string.browser_interface_media_page_changed));
        };
        Runnable platform=()->enqueue(uri,name,userAgent);
        String androidLabel=getString(R.string.browser_download_method_use_android);
        String directLabel=getString(refresh==null?R.string.browser_download_method_use_anything:R.string.browser_download_use_link);
        if(canChoose)sheetRow(sheet,useAndroid?directLabel:androidLabel,R.drawable.ic_archive,GroupedSurface.SINGLE,false,()->{
            sheet.dismiss();
            if(useAndroid)direct.run();else platform.run();
        });
        if(Build.VERSION.SDK_INT>=29&&refresh==null&&pageFileSource!=null&&pageFileSource.tab.mediaCaptureEnabled
                &&sameWebOrigin(pageFileSource.page,uri)&&length<=BrowserBlobDownload.MAX_BYTES){
            View pageSave=sheetRow(sheet,getString(R.string.browser_page_save_worker),R.drawable.ic_download,
                    GroupedSurface.SINGLE,false,()->{
                sheet.dismiss();
                prepareWorkerFile(pageFileSource,uri,name,length,pageAttachment);
            });
            pageSave.setVisibility(View.GONE);
            String eligibleDocument=pageAttachment?"true":"navigator.serviceWorker?.controller";
            pageFileSource.view.evaluateJavascript("Boolean("+eligibleDocument
                    +"&&window[Symbol.for('anything.worker.download')])",available->{
                if(pageFileSource.stillCurrent()&&"true".equals(available))pageSave.setVisibility(View.VISIBLE);
            });
        }
        sheet.action(useAndroid?androidLabel:directLabel,true,false,useAndroid?platform:direct);
        showApproval(sheet);
    }

    private void startDirect(URI uri,String name){
        startDirect(uri,name,null);
    }

    private void startDirect(URI uri,String name,BrowserDownloadProtocol.PlaybackContext playback){
        startDirect(uri,name,playback,null);
    }

    private void startDirect(URI uri,String name,BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace){
        startDirect(uri,name,playback,trace,null);
    }

    private void startDirect(URI uri,String name,BrowserDownloadProtocol.PlaybackContext playback,BrowserMediaTrace trace,
            String userAgent){
        if(privateWindow()||!foreground||Build.VERSION.SDK_INT<29)return;
        BrowserDownloadService.Job refresh=refreshJob(false);
        if(refresh!=null){
            useRefreshedDirect(refresh,uri,playback);
            return;
        }
        PageContext page=currentPage();
        if(trace!=null)trace.note(BrowserMediaTrace.Stage.REVIEW,BrowserMediaTrace.Code.APPROVED);
        startBrowserDownload(new BrowserDirectDownload(getApplicationContext(),uri,name,playback)
                .withUserAgent(userAgent).withDiagnostics(trace),null,page==null?null:page.page);
    }

    private void startBrowserDownload(BrowserDirectDownload file,BrowserHlsJob hls,URI sourcePage){
        if(privateWindow())return;
        if(updatingDownloadFolder){hlsNotice(getString(R.string.browser_download_folder_busy));return;}
        BrowserDownloadService.Job job=BrowserDownloadService.current();
        if(!BrowserDownloadService.managedPreviewRequested(this)&&job!=null&&!job.finished()){
            hlsNotice(getString(R.string.browser_interface_download_slot_busy));
            return;
        }
        if(!BrowserDownloadService.start(this,file,hls,sourcePage)){
            hlsNotice(getString(R.string.browser_download_service_failed));
            return;
        }
        refreshDownloadId=null;
        if(showingQueue)showDownloadQueue();else downloadStarted();
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED){
            android.content.SharedPreferences options=getSharedPreferences("browser-download-options",MODE_PRIVATE);
            if(!options.getBoolean("notificationPermissionRequested",false)){
                options.edit().putBoolean("notificationPermissionRequested",true).apply();
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},71);
            }
        }
    }

    private void syncDownloadJobs(){
        BrowserDownloadService.Job job=BrowserDownloadService.current();
        direct=job==null?null:job.direct;
        hlsJob=job==null?null:job.hls;
    }

    private void showDownloadQueue(){
        syncDownloadJobs();
        setQueue(true);
    }

    private TextView addJobHeading(LinearLayout container,BrowserDownloadService.Job job){
        int queueState=BrowserDownloadService.managedJobStatusLabel(job);
        ImageButton action=null;
        if(job.paused()&&job.needsLink()&&job.refreshable())
            action=iconButton(getString(R.string.browser_download_refresh),R.drawable.ic_refresh,false,v->beginDownloadRefresh(job));
        else if(job.paused()||queueState==R.string.browser_managed_queue_state_paused)
            action=iconButton(getString(R.string.browser_download_resume),R.drawable.ic_play,false,v->BrowserDownloadService.resume(this,job));
        else if(job.pausable()||queueState==R.string.browser_managed_queue_state_queued)
            action=iconButton(getString(R.string.browser_download_pause),R.drawable.ic_pause,false,v->BrowserDownloadService.pause(this,job));
        ImageButton cancel=job.cancellable()?iconButton(getString(R.string.browser_download_cancel),R.drawable.ic_close,false,
                v->confirmDownloadCancel(job)):null;
        return addDownloadHeading(container,job.name(),action,cancel,()->showActiveDownloadActions(job));
    }

    private String transferStatus(BrowserDownloadService.Job job){
        if(job.paused()&&BrowserDownloadDataBudget.pauseCode(job.message())!=0)return job.displayMessage(this);
        if(job.needsLink())return getString(R.string.browser_transfer_ui_link_attention);
        if(job.hls!=null&&job.hls.pausedByMediaServer())return job.displayMessage(this);
        if(job.paused())return BrowserDirectDownload.PAUSED_RESTART.equals(job.message())?job.displayMessage(this):getString(R.string.browser_transfer_ui_paused);
        if(job.finished())return jobGroup(job)==2?getString(R.string.browser_transfer_ui_finished):getString(R.string.browser_transfer_ui_stopped);
        if(BrowserTransferConditions.waiting(job.message()))return job.displayMessage(this);
        if(job.direct!=null&&job.direct.state()==BrowserDirectDownload.State.DOWNLOADING
                ||job.hls!=null&&job.hls.state()==BrowserHlsJob.State.DOWNLOADING&&job.progress()>0)return getString(R.string.browser_transfer_ui_downloading);
        return job.displayMessage(this);
    }

    private TextView addDownloadHeading(LinearLayout container,String filename,ImageButton primary,ImageButton secondary,Runnable menu){
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView type=new ImageView(this);
        type.setImageDrawable(IconShape.of(this,theme,downloadIcon(filename),40));
        type.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams iconSpace=new LinearLayout.LayoutParams(dp(40),dp(40));
        iconSpace.setMarginEnd(dp(12));header.addView(type,iconSpace);
        TextView title=label(filename,theme.ink,15);
        title.setSingleLine();title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        title.setIncludeFontPadding(false);
        LinearLayout labels=new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);labels.setGravity(Gravity.CENTER_VERTICAL);
        labels.addView(title,new LinearLayout.LayoutParams(-1,-2));
        TextView state=label("",theme.muted,12);
        state.setIncludeFontPadding(false);state.setSingleLine();state.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams stateSpace=new LinearLayout.LayoutParams(-1,-2);
        stateSpace.topMargin=dp(4);labels.addView(state,stateSpace);
        header.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        if(primary!=null)header.addView(primary,new LinearLayout.LayoutParams(dp(48),dp(48)));
        if(secondary!=null)header.addView(secondary,new LinearLayout.LayoutParams(dp(48),dp(48)));
        header.addView(iconButton(getString(R.string.browser_transfer_ui_actions_for, filename),R.drawable.ic_more_vertical,false,v->menu.run()),
                new LinearLayout.LayoutParams(dp(48),dp(48)));
        header.setMinimumHeight(dp(60));
        container.addView(header,new LinearLayout.LayoutParams(-1,-2));
        return state;
    }

    private static int downloadIcon(String filename){
        switch(BrowserRules.downloadFileType(filename)){
            case 1:return R.drawable.ic_type_video;
            case 2:return R.drawable.ic_type_audio;
            case 3:return R.drawable.ic_type_text;
            case 4:return R.drawable.ic_type_photo;
            case 5:return filename.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")?R.drawable.ic_type_pdf:R.drawable.ic_type_document;
            case 6:return R.drawable.ic_type_archive;
            case 7:return R.drawable.ic_type_apk;
            case 8:return R.drawable.ic_swap;
            default:return R.drawable.ic_document;
        }
    }

    private void showActiveDownloadActions(BrowserDownloadService.Job job){
        if(BrowserDownloadService.findJob(job.id)!=job)return;
        int queueState=BrowserDownloadService.managedJobStatusLabel(job);
        boolean held=queueState==R.string.browser_managed_queue_state_paused;
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_transfer_ui_actions));
        sheet.content.addView(sheet.text(job.name(),15,theme.ink));
        sheet.content.addView(sheet.text(job.displayMessage(this)+" · "+MainActivity.size(job.bytes()),13,theme.muted));
        if(!held&&(job.pausable()||queueState==R.string.browser_managed_queue_state_queued))sheetRow(
                sheet,getString(R.string.browser_download_pause),R.drawable.ic_pause,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();BrowserDownloadService.pause(this,job);});
        if(held||job.paused()&&!job.needsLink())sheetRow(sheet,getString(R.string.browser_download_resume),R.drawable.ic_play,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();BrowserDownloadService.resume(this,job);});
        if(job.refreshable())sheetRow(sheet,getString(R.string.browser_download_refresh),R.drawable.ic_refresh,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();beginDownloadRefresh(job);});
        if(job.cancellable())sheetRow(sheet,getString(R.string.browser_download_cancel),R.drawable.ic_close,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();confirmDownloadCancel(job);});
        addDownloadLinkActions(sheet,job.downloadLink());
        if(job.sourcePage!=null)sheetRow(sheet,getString(R.string.browser_transfer_ui_open_source),R.drawable.ic_browser_external,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();navigate(job.sourcePage);});
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void confirmDownloadCancel(BrowserDownloadService.Job job){
        if(BrowserDownloadService.findJob(job.id)!=job||!job.cancellable())return;
        confirmDownloadCancel(job.name(),()->{
            if(job.cancellable())BrowserDownloadService.cancel(this,job);
        });
    }

    private void confirmDownloadCancel(String name,Runnable cancel){
        AppSheet confirm=new AppSheet(this,getString(R.string.browser_download_confirm_cancel));
        confirm.content.addView(confirm.text(name,14,theme.ink));
        confirm.action(getString(R.string.browser_download_confirm_no),false,false,null);
        confirm.action(getString(R.string.browser_download_confirm_yes),true,true,cancel);
        showApproval(confirm);
    }


    private BrowserDownloadService.Job refreshJob(boolean hls){
        BrowserDownloadService.Job job=BrowserDownloadService.findJob(refreshDownloadId);
        return job!=null&&job.paused()&&(job.hls!=null)==hls?job:null;
    }

    private void beginDownloadRefresh(BrowserDownloadService.Job job){
        if(BrowserDownloadService.findJob(job.id)!=job||!job.refreshable())return;
        refreshDownloadId=job.id;
        if(job.sourcePage!=null){
            navigate(job.sourcePage);
            hlsNotice(getString(R.string.browser_download_refresh_prompt));
        }else if(job.direct!=null&&job.direct.acceptsManualRefresh()){
            showRefreshAddress(job);
        }
    }

    private void showRefreshAddress(BrowserDownloadService.Job job){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_refresh));
        addDownloadLinkActions(sheet,job.downloadLink());
        EditText address=new Controls.Field(this);
        address.setSingleLine();
        address.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        address.setHint("https://");
        address.setSaveEnabled(false);
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        if(Build.VERSION.SDK_INT>=30)address.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO);
        sheet.content.addView(address,new LinearLayout.LayoutParams(-1,dp(52)));
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(getString(R.string.browser_download_use_link),true,false,null).setOnClickListener(v->{
            URI replacement=BrowserDownloadProtocol.direct(address.getText().toString().trim());
            if(replacement==null){address.setError(getString(R.string.browser_interface_use_direct_https));return;}
            sheet.dismiss();
            useRefreshedDirect(job,replacement,null);
        });
        showApproval(sheet);
    }

    private void useRefreshedDirect(BrowserDownloadService.Job job,URI replacement,BrowserDownloadProtocol.PlaybackContext playback){
        if(!BrowserDownloadService.refreshDirect(this,job,replacement,playback)){
            hlsNotice(getString(R.string.browser_download_refresh_failed));
            return;
        }
        refreshDownloadId=null;
        showDownloadQueue();
    }

    private void pollDirect(){
        main.removeCallbacks(directPoll);
        if(!foreground||!showingQueue||directRows==null)return;
        BrowserDownloadService.Job download=BrowserDownloadService.current();
        if(direct==null||download==null||!showActiveDownload(download)){directRows.setVisibility(View.GONE);return;}
        BrowserDirectDownload.State state=direct.state();
        boolean pausable=direct.pauseAvailable();
        long total=direct.total(),done=direct.received();
        String pace=transferPace.describe(this,download.id,done,total,state==BrowserDirectDownload.State.DOWNLOADING&&!download.paused());
        String display=(pace.isEmpty()?transferStatus(download):pace)+(total>=0?" · "+MainActivity.size(done)
                +" / "+MainActivity.size(total):"");
        String fingerprint=System.identityHashCode(direct)+":"+state+":"+pausable;
        if(!fingerprint.equals(directRows.getTag())){
            directRows.setTag(fingerprint);directRows.removeAllViews();directRows.setVisibility(View.VISIBLE);
            directStatus=addJobHeading(directRows,download);
            directProgress=WaveBar.create(this);
            directProgress.setProgressTintList(ColorStateList.valueOf(theme.accent));
            directRows.addView(directProgress,new LinearLayout.LayoutParams(-1,dp(12)));
        }
        directStatus.setText(display);
        directProgress.setIndeterminate(total<0);
        if(total>=0)directProgress.setProgress(total==0?(direct.finished()?100:0):(int)Math.min(100,done*100/total));
        directProgress.setVisibility(direct.finished()||download.paused()?View.GONE:View.VISIBLE);
        if(!direct.finished())main.postDelayed(directPoll,400);
    }
    private TextView directStatus;
    private ProgressBar directProgress;

    private void enqueue(URI uri,String name){enqueue(uri,name,null);}

    private void enqueue(URI uri,String name,String userAgent){
        if(privateWindow())return;
        // Android's DownloadProvider enforces this app's cleartext policy on redirects.
        // Do not export browser cookies, Authorization, Referer or other page-supplied headers.
        try{
            DownloadManager manager=getSystemService(DownloadManager.class);
            if(manager==null||!hasHttpsOnlyPolicy())throw new IllegalStateException("Download service unavailable");
            String relative=Build.VERSION.SDK_INT>=29
                    ?BrowserDownloadDestination.Location.current(this).path(name):Environment.DIRECTORY_DOWNLOADS+"/";
            String subfolder=relative.substring(Environment.DIRECTORY_DOWNLOADS.length()+1);
            File folder=Build.VERSION.SDK_INT>=29?new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),subfolder)
                    :getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
            String destination=folder!=null&&new File(folder,name).exists()
                    ?BrowserRules.safeName(name,UUID.randomUUID().toString().replace("-","").substring(0,12)):name;
            DownloadManager.Request request=new DownloadManager.Request(Uri.parse(uri.toASCIIString()))
                    .setTitle(destination).setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            String approvedAgent=BrowserDownloadProtocol.validUserAgent(userAgent);
            if(approvedAgent!=null)request.addRequestHeader("User-Agent",approvedAgent);
            if(Build.VERSION.SDK_INT>=29)request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,subfolder+destination);
            else request.setDestinationInExternalFilesDir(this,Environment.DIRECTORY_DOWNLOADS,destination);
            long id=manager.enqueue(request);
            if(BrowserDownloadDestination.removeOnCompletion(this))
                BrowserDownloadDestination.hideFromQueue(this,"platform:"+id);
            setQueue(true);
        }catch(RuntimeException unavailable){message(getString(R.string.browser_transfer_ui_queue_failed));}
    }

    private static boolean hasHttpsOnlyPolicy(){
        return !android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted();
    }

    private void setQueue(boolean enabled){
        if(privateWindow())return;
        leaveWebFullscreen(true,false);closeFind();showControls();
        if(showingQueue!=enabled){closeHlsReview();leaveAddress();chromeGeneration++;}
        showingQueue=enabled;queue.setVisibility(enabled?View.VISIBLE:View.GONE);
        if(enabled&&startPage!=null)startPage.setVisibility(View.GONE);
        addressChrome.setVisibility(enabled?View.GONE:View.VISIBLE);
        downloadChrome.setVisibility(enabled?View.VISIBLE:View.GONE);
        progress.setVisibility(View.GONE);
        if(web!=null){web.setVisibility(enabled?View.GONE:View.VISIBLE);if(enabled)web.onPause();else web.onResume();}
        main.removeCallbacks(poll);main.removeCallbacks(directPoll);main.removeCallbacks(hlsPoll);
        if(enabled){message("");if(directRows==null)renderQueue(lastQueue);refreshDownloads();pollDirect();pollHls();}
        else {message(active.notice);updateStartPage();}
        refreshBrowserBack();
        refreshCapturedMedia();
    }

    private void refreshDownloads(){
        main.removeCallbacks(poll);
        if(!foreground||!showingQueue||queryRunning)return;
        queryRunning=true;
        worker.execute(()->{
            List<Download> values=null;
            try{values=readQueue();}catch(RuntimeException unavailable){/* UI reports unavailable. */}
            List<Download> result=values;
            main.post(()->{
                queryRunning=false;
                if(!foreground||!showingQueue)return;
                renderQueue(result);
                main.postDelayed(poll,1600);
            });
        });
    }

    private List<Download> readQueue(){
        DownloadManager manager=getSystemService(DownloadManager.class);
        if(manager==null)return null;
        List<Download> values=new ArrayList<>(24);
        Set<String> platformFiles=new HashSet<>();
        try(Cursor c=manager.query(new DownloadManager.Query())){
            if(c==null)return null;
            int id=c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID),
                    modified=c.getColumnIndexOrThrow(DownloadManager.COLUMN_LAST_MODIFIED_TIMESTAMP),
                    title=c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE), status=c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS),
                    reason=c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON),
                    done=c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
                    total=c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
                    local=c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI);
            // DownloadManager.query is scoped by Android to this caller's own jobs.
            while(values.size()<100&&!Thread.currentThread().isInterrupted()&&c.moveToNext()){
                Download row=new Download(c.getString(title),c.getInt(status),c.getInt(reason),c.getLong(done),c.getLong(total),
                        c.getLong(modified),c.getLong(id),null);
                String address=c.getString(local);
                if(address!=null){
                    Uri uri=Uri.parse(address);
                    if("file".equals(uri.getScheme())&&uri.getPath()!=null)
                        platformFiles.add(new File(uri.getPath()).getAbsolutePath());
                }
                if(row.status!=DownloadManager.STATUS_SUCCESSFUL
                        ||!BrowserDownloadDestination.hiddenFromQueue(this,row.historyKey()))values.add(row);
            }
        }
        if(Build.VERSION.SDK_INT>=29)appendPublishedDownloads(values,platformFiles);
        values.sort((a,b)->Long.compare(b.modified,a.modified));
        return values;
    }

    @androidx.annotation.RequiresApi(29)
    private void appendPublishedDownloads(List<Download> values,Set<String> platformFiles){
        Uri collection=android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
        File root=Environment.getExternalStorageDirectory();
        String[] columns={"_id","_display_name","_size","date_added","relative_path"};
        try(Cursor items=getContentResolver().query(collection,columns,"owner_package_name=? AND is_pending=0",
                new String[]{getPackageName()},"date_added DESC")){
            if(items==null)return;
            int limit=values.size()+100;
            while(values.size()<limit&&!Thread.currentThread().isInterrupted()&&items.moveToNext()){
                String title=items.getString(1);
                String path=items.getString(4);
                Uri uri=android.content.ContentUris.withAppendedId(collection,items.getLong(0));
                if(title==null||BrowserDownloadDestination.hiddenFromQueue(this,uri.toString())
                        ||path!=null&&platformFiles.contains(new File(root,path+title).getAbsolutePath()))continue;
                long size=items.getLong(2);
                values.add(new Download(title,DownloadManager.STATUS_SUCCESSFUL,0,size,size,
                        items.getLong(3)*1000,-1,uri));
            }
        }catch(RuntimeException unavailable){/* The manager queue is still available. */}
    }

    private void renderQueue(List<Download> values){
        BrowserDownloadService.Job current=BrowserDownloadService.current();
        List<BrowserDownloadService.Job> managed=BrowserDownloadService.managedJobs();
        StringBuilder fingerprint=new StringBuilder(current==null?"":current.id+":"+jobGroup(current));
        for(BrowserDownloadService.Job job:managed)fingerprint.append('|').append(job.id).append(':')
                .append(jobGroup(job)).append(':').append(BrowserDownloadService.managedJobStatusLabel(job))
                .append(':').append(job.progress());
        String jobState=fingerprint.toString();
        if(java.util.Objects.equals(lastQueue,values)&&jobState.equals(lastQueueJobState)&&rows.getChildCount()>0)return;
        lastQueueJobState=jobState;
        lastQueue=values;
        rows.removeAllViews();
        appendDownloadStatusTabs(values);
        directRows=new LinearLayout(this);directRows.setOrientation(LinearLayout.VERTICAL);
        hlsRows=new LinearLayout(this);hlsRows.setOrientation(LinearLayout.VERTICAL);
        if(managed.isEmpty()){
            addActiveDownloadCard(directRows);
            addActiveDownloadCard(hlsRows);
            pollDirect();pollHls();
        }else{
            long unfinished=managed.stream().filter(job->!job.finished()).count();
            if(unfinished>1){
                LinearLayout all=new LinearLayout(this);all.setGravity(Gravity.END);all.setPaddingRelative(0,0,dp(8),0);
                ImageButton pause=iconButton(getString(R.string.download_pause_all),R.drawable.ic_pause,false,v->BrowserDownloadService.pauseManagedJobs(this));
                ImageButton resume=iconButton(getString(R.string.download_resume_all),R.drawable.ic_play,false,v->BrowserDownloadService.resumeManagedJobs(this));
                barIcon(pause,R.drawable.ic_pause);barIcon(resume,R.drawable.ic_play);
                all.addView(pause,new LinearLayout.LayoutParams(dp(48),dp(48)));all.addView(resume,new LinearLayout.LayoutParams(dp(48),dp(48)));
                rows.addView(all);
            }
            for(BrowserDownloadService.Job job:managed)if(!job.finished()&&showActiveDownload(job))addManagedJob(job);
        }
        List<Download> shown=filteredDownloads(values);
        if(shown.isEmpty()){
            BrowserDownloadService.Job job=BrowserDownloadService.current();
            if(managed.stream().anyMatch(item->!item.finished()&&showActiveDownload(item))
                    ||managed.isEmpty()&&job!=null&&showActiveDownload(job))return;
            TextView empty=label(values==null?getString(R.string.browser_transfer_ui_queue_unavailable)
                    :values.isEmpty()?getString(R.string.browser_transfer_ui_queue_empty):getString(R.string.browser_transfer_ui_queue_no_match),theme.muted,14);
            empty.setPaddingRelative(dp(12),dp(12),dp(12),dp(12));
            if(values!=null&&values.isEmpty()){
                empty.setText(R.string.download_empty_title);empty.setTextSize(18);empty.setTextColor(theme.ink);
                empty.setPaddingRelative(dp(12),dp(48),dp(12),dp(4));empty.setGravity(Gravity.CENTER);
                rows.addView(empty);
                TextView detail=label(getString(R.string.download_empty_detail),theme.muted,14);
                detail.setGravity(Gravity.CENTER);detail.setPaddingRelative(dp(28),0,dp(28),dp(16));
                rows.addView(detail);
                return;
            }
            rows.addView(empty);
            return;
        }
        for(int i=0;i<shown.size();i++){
            Download row=shown.get(i);
            LinearLayout card=new LinearLayout(this);card.setOrientation(LinearLayout.VERTICAL);
            card.setPaddingRelative(dp(10),dp(1),dp(4),dp(4));
            GroupedSurface.bind(card,theme,GroupedSurface.position(i,shown.size()),false);
            LinearLayout.LayoutParams cardSpace=new LinearLayout.LayoutParams(-1,-2);
            cardSpace.topMargin=dp(2);
            rows.addView(card,cardSpace);
            boolean finished=row.status==DownloadManager.STATUS_SUCCESSFUL;
            ImageButton preview=finished?iconButton(getString(R.string.browser_transfer_ui_preview, row.name),R.drawable.ic_preview_focus,false,
                    v->openDownloadedFile(row,true)):null;
            ImageButton cancel=platformDownloadActive(row)?iconButton(getString(R.string.browser_download_cancel),
                    R.drawable.ic_close,false,v->confirmPlatformDownloadCancel(row)):null;
            TextView state=addDownloadHeading(card,row.name,preview,cancel,()->showDownloadActions(row));
            String sized=row.done>=0?MainActivity.size(row.done):"";
            if(row.total>0&&row.status!=DownloadManager.STATUS_SUCCESSFUL)
                sized+=(sized.isEmpty()?"":" / ")+MainActivity.size(row.total);
            state.setText(finished&&!sized.isEmpty()?getString(R.string.download_line,sized,
                    android.text.format.DateUtils.getRelativeTimeSpanString(row.modified)):status(row.status,row.reason)+(sized.isEmpty()?"":" · "+sized));
            card.setFocusable(true);card.setOnClickListener(v->{if(finished)openDownloadedFile(row,true);else showDownloadDetails(row);});
            if(finished)card.setOnLongClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.READY);selectDownloads(row);return true;});
            if(row.status==DownloadManager.STATUS_RUNNING&&row.total>0){
                ProgressBar bar=WaveBar.create(this);
                bar.setProgressTintList(ColorStateList.valueOf(theme.accent));
                bar.setProgress((int)Math.max(0,Math.min(100,100.0*row.done/row.total)));
                card.addView(bar,new LinearLayout.LayoutParams(-1,dp(12)));
            }
        }
    }

    private void addManagedJob(BrowserDownloadService.Job job){
        LinearLayout card=new LinearLayout(this);card.setOrientation(LinearLayout.VERTICAL);
        addActiveDownloadCard(card);
        TextView status=addJobHeading(card,job);
        int label=BrowserDownloadService.managedJobStatusLabel(job);
        String message=label==R.string.browser_managed_queue_state_queued
                ||label==R.string.browser_managed_queue_state_paused&&!job.paused()?getString(label):transferStatus(job);
        boolean moving=!job.paused()&&!job.finished()&&label!=R.string.browser_managed_queue_state_queued&&label!=R.string.browser_managed_queue_state_paused;
        // Segment downloads count pieces, so only direct files have a byte total to estimate from.
        String pace=transferPace.describe(this,job.id,job.bytes(),job.direct==null?-1:job.total(),moving);
        String amount=MainActivity.size(job.bytes());
        if(job.direct!=null&&job.total()>0)amount+=" / "+MainActivity.size(job.total());
        status.setText(getString(R.string.ui_pair_inline,pace.isEmpty()?message:pace,amount));
        if(job.paused()||label==R.string.browser_managed_queue_state_paused||job.total()<=0)return;
        ProgressBar bar=WaveBar.create(this);
        bar.setProgressTintList(ColorStateList.valueOf(theme.accent));
        bar.setProgress((int)Math.min(100,100.0*job.progress()/job.total()));
        card.addView(bar,new LinearLayout.LayoutParams(-1,dp(12)));
    }

    private void addActiveDownloadCard(LinearLayout card){
        card.setPaddingRelative(dp(10),dp(1),dp(4),dp(6));
        GroupedSurface.bind(card,theme,GroupedSurface.SINGLE,false);
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(-1,-2);
        space.topMargin=dp(2);space.bottomMargin=dp(4);
        rows.addView(card,space);
    }

    private void appendDownloadStatusTabs(List<Download> values){
        HorizontalScrollView scroll=new HorizontalScrollView(this);scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        LinearLayout bar=new LinearLayout(this);
        scroll.addView(bar);
        String[] categories=getResources().getStringArray(R.array.browser_transfer_ui_queue_categories);
        int[] counts=new int[categories.length];
        if(values!=null)for(Download file:values){counts[0]++;counts[statusGroup(file.status)]++;}
        List<BrowserDownloadService.Job> managed=BrowserDownloadService.managedJobs();
        if(managed.isEmpty()){
            BrowserDownloadService.Job current=BrowserDownloadService.current();
            if(current!=null&&jobGroup(current)!=2){counts[0]++;counts[jobGroup(current)]++;}
        }else for(BrowserDownloadService.Job job:managed)if(!job.finished()){
            counts[0]++;counts[jobGroup(job)]++;
        }
        for(int i=0;i<counts.length;i++){
            int selected=i;
            Button tab=button(getString(R.string.browser_transfer_ui_category_count, categories[i], counts[i]),v->{downloadStatusFilter=selected;redrawDownloads();});
            tab.setMinWidth(0);tab.setMinimumWidth(0);tab.setTextSize(12);tab.setPaddingRelative(dp(9),0,dp(9),0);
            if(i==downloadStatusFilter)GroupedSurface.bind(tab,theme,GroupedSurface.SINGLE,true);
            tab.setSelected(i==downloadStatusFilter);
            bar.addView(tab,new LinearLayout.LayoutParams(-2,dp(44),1));
        }
        LinearLayout.LayoutParams spacing=new LinearLayout.LayoutParams(-1,dp(44));
        spacing.bottomMargin=dp(8);rows.addView(scroll,spacing);
    }

    private void redrawDownloads(){rows.removeAllViews();renderQueue(lastQueue);}

    private void downloadFilters(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_transfer_ui_find));
        EditText query=new Controls.Field(this);query.setSingleLine();query.setHint(getString(R.string.browser_transfer_ui_filename_search));query.setText(downloadSearch);
        query.setSaveEnabled(false);sheet.content.addView(query,new LinearLayout.LayoutParams(-1,dp(48)));
        query.setBackground(AppSheet.shape(sheet.theme.expressive?sheet.theme.container:sheet.theme.card,dp(24)));query.setPadding(dp(18),0,dp(18),0);
        ToolScreenStyle ui=new ToolScreenStyle(this,sheet.theme);
        ui.add(sheet.content,ui.text(getString(R.string.browser_transfer_ui_file_type),13,sheet.theme.muted),16);
        ChipGroup types=new ChipGroup(this,sheet.theme,getResources().getStringArray(R.array.browser_transfer_ui_file_types),downloadTypeFilter,at->{});
        ui.add(sheet.content,types,8);
        ui.add(sheet.content,ui.text(getString(R.string.browser_transfer_ui_sort),13,sheet.theme.muted),16);
        ChipGroup sort=new ChipGroup(this,sheet.theme,getResources().getStringArray(R.array.browser_transfer_ui_sort_methods),downloadSort,at->{});
        ui.add(sheet.content,sort,8);
        sheet.action(getString(R.string.browser_transfer_ui_reset),false,false,()->{downloadSearch="";downloadTypeFilter=0;downloadSort=0;redrawDownloads();});
        sheet.action(getString(R.string.browser_page_theme_apply),true,false,()->{
            downloadSearch=query.getText().toString().trim();downloadTypeFilter=types.selected();
            downloadSort=sort.selected();redrawDownloads();
        });
        sheet.show();
    }

    private List<Download> filteredDownloads(List<Download> values){
        List<Download> filtered=new ArrayList<>();
        if(values!=null)for(Download file:values){
            if((downloadStatusFilter==0||downloadStatusFilter==statusGroup(file.status))&&matchesDownload(file.name))
                filtered.add(file);
        }
        if(downloadSort==1)filtered.sort((a,b)->a.name.compareToIgnoreCase(b.name));
        else if(downloadSort==2)filtered.sort((a,b)->Long.compare(b.total,a.total));
        return filtered;
    }

    private boolean matchesDownload(String filename){
        return (downloadTypeFilter==0||downloadTypeFilter==BrowserRules.downloadFileType(filename))
                &&filename.toLowerCase(java.util.Locale.ROOT).contains(downloadSearch.toLowerCase(java.util.Locale.ROOT));
    }

    private static int statusGroup(int status){
        if(status==DownloadManager.STATUS_SUCCESSFUL)return 2;
        if(status==DownloadManager.STATUS_FAILED)return 3;
        return 1;
    }

    private boolean showActiveDownload(BrowserDownloadService.Job job){
        if(!matchesDownload(job.name()))return false;
        if(jobGroup(job)==2)return false;
        return downloadStatusFilter==0||downloadStatusFilter==jobGroup(job);
    }

    private static int jobGroup(BrowserDownloadService.Job job){
        if(job.needsLink())return 3;
        if(!job.finished())return 1;
        return job.direct!=null&&job.direct.state()==BrowserDirectDownload.State.COMPLETE
                ||job.hls!=null&&job.hls.state()==BrowserHlsJob.State.COMPLETE?2:3;
    }

    private void showDownloadDetails(Download file){
        AppSheet detail=new AppSheet(this,getString(R.string.browser_transfer_ui_details));
        addMenuBack(detail,()->showDownloadActions(file));
        detail.content.addView(detail.text(file.name,15,theme.ink));
        detail.content.addView(detail.text(status(file.status,file.reason),13,theme.muted));
        if(file.total>=0)detail.content.addView(detail.text(MainActivity.size(file.total),13,theme.muted));
        if(file.status==DownloadManager.STATUS_SUCCESSFUL){
            detail.action(getString(R.string.browser_transfer_ui_open_anything),true,false,()->openDownloadedFile(file,true));
            if(Build.VERSION.SDK_INT>=29&&BrowserRules.downloadFileType(file.name)==1)loadVideoDetails(file,detail);
        }
        detail.action(getString(R.string.browser_workspace_done),false,false,null);detail.show();
    }

    private void loadVideoDetails(Download file,AppSheet detail){
        worker.execute(()->{
            try{
                Uri target=resolvedDownloadedUri(file);
                if(target==null)return;
                BrowserDownloadDestination.MediaDetails media=BrowserDownloadDestination.mediaDetails(this,target);
                main.post(()->{
                    if(!detail.isShowing()||isDestroyed()||media.width<=0||media.height<=0)return;
                    String info=media.width+" × "+media.height;
                    if(media.durationUs>0)info+=" · "+android.text.format.DateUtils.formatElapsedTime(media.durationUs/1_000_000);
                    String audio=media.audio==null?getString(R.string.browser_transfer_ui_audio_none):"audio/mp4a-latm".equals(media.audio)?"AAC":getString(R.string.browser_transfer_ui_audio_track);
                    if(media.channels==2)audio=getString(R.string.browser_transfer_ui_stereo, audio);
                    detail.content.addView(detail.text(info+" · "+audio,13,theme.muted));
                });
            }catch(IOException|RuntimeException unavailable){/* The basic file details stay available. */}
        });
    }

    private void showDownloadActions(Download file){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_transfer_ui_actions));
        sheet.content.addView(sheet.text(file.name,15,theme.ink));
        sheetRow(sheet,getString(R.string.browser_transfer_ui_action_details),R.drawable.ic_document,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();showDownloadDetails(file);});
        if(file.status==DownloadManager.STATUS_SUCCESSFUL){
            sheetRow(sheet,getString(R.string.browser_transfer_ui_open_anything),R.drawable.ic_preview_focus,GroupedSurface.START,false,
                    ()->{sheet.dismiss();openDownloadedFile(file,true);});
            sheetRow(sheet,getString(R.string.browser_transfer_ui_open_with),R.drawable.ic_browser_external,GroupedSurface.SOFT,false,
                    ()->{sheet.dismiss();openDownloadedFile(file,false);});
            sheetRow(sheet,getString(R.string.browser_transfer_ui_share),R.drawable.ic_share,GroupedSurface.END,false,
                    ()->{sheet.dismiss();shareDownloadedFile(file);});
            if(file.uri!=null&&Build.VERSION.SDK_INT>=29)
                sheetRow(sheet,getString(R.string.browser_transfer_ui_rename),R.drawable.ic_rename,GroupedSurface.SINGLE,false,
                        ()->{sheet.dismiss();renameDownload(file);});
            sheetRow(sheet,getString(R.string.browser_download_remove_entry),R.drawable.ic_close,GroupedSurface.START,false,
                    ()->{sheet.dismiss();removeDownloadEntry(file);});
            sheetRow(sheet,getString(R.string.download_select),R.drawable.ic_select,GroupedSurface.SOFT,false,
                    ()->{sheet.dismiss();selectDownloads(file);});
            sheetRow(sheet,getString(R.string.download_delete_file),R.drawable.ic_delete,GroupedSurface.END,false,
                    ()->{sheet.dismiss();confirmDeleteDownloads(java.util.Collections.singletonList(file));});
        }
        if(file.id>=0&&file.status!=DownloadManager.STATUS_SUCCESSFUL){
            sheetRow(sheet,getString(R.string.browser_download_refresh),R.drawable.ic_refresh,GroupedSurface.SINGLE,false,
                    ()->{sheet.dismiss();reviewPlatformRefresh(file);});
        }
        if(platformDownloadActive(file))sheetRow(sheet,getString(R.string.browser_download_cancel),R.drawable.ic_close,
                GroupedSurface.SINGLE,false,()->{sheet.dismiss();confirmPlatformDownloadCancel(file);});
        addDownloadLinkActions(sheet,downloadLink(file));
        sheetRow(sheet,getString(R.string.browser_workspace_browse_downloads),R.drawable.ic_folder,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();startActivity(MainActivity.browseDownloads(this));});
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private static final int ACTIVE_PLATFORM_DOWNLOADS=DownloadManager.STATUS_PENDING
            |DownloadManager.STATUS_RUNNING|DownloadManager.STATUS_PAUSED;

    private static boolean platformDownloadActive(Download file){
        return file.id>=0&&(file.status&ACTIVE_PLATFORM_DOWNLOADS)!=0;
    }

    private void confirmPlatformDownloadCancel(Download file){
        if(!platformDownloadActive(file))return;
        confirmDownloadCancel(file.name,()->worker.execute(()->{
            int message=R.string.browser_download_unavailable;
            DownloadManager manager=getSystemService(DownloadManager.class);
            if(manager!=null)try(Cursor row=manager.query(new DownloadManager.Query().setFilterById(file.id)
                    .setFilterByStatus(ACTIVE_PLATFORM_DOWNLOADS))){
                if(row!=null&&row.moveToFirst()){
                    message=manager.remove(file.id)==1?R.string.browser_download_cancelled:R.string.browser_download_unavailable;
                }
            }catch(RuntimeException unavailable){message=R.string.browser_download_cancel_failed;}
            int result=message;
            main.post(()->{
                if(isDestroyed())return;
                hlsNotice(getString(result));
                refreshDownloads();
            });
        }));
    }

    private void renameDownload(Download file){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_transfer_ui_rename_file));
        addMenuBack(sheet,()->showDownloadActions(file));
        EditText name=new Controls.Field(this);
        name.setSingleLine();name.setSaveEnabled(false);name.setText(file.name);
        int extension=file.name.lastIndexOf('.');
        name.setSelection(0,extension>0?extension:file.name.length());
        name.setHint(getString(R.string.browser_transfer_ui_filename));
        sheet.content.addView(name,new LinearLayout.LayoutParams(-1,dp(52)));
        Button save=sheet.action(getString(R.string.browser_transfer_ui_rename),true,false,null);
        save.setOnClickListener(v->{
            String selected=name.getText().toString().trim();
            if(extension>0&&!selected.equals(file.name)&&selected.lastIndexOf('.')<=0)selected+=file.name.substring(extension);
            if(!BrowserRules.validDownloadName(selected)){name.setError(getString(R.string.browser_transfer_ui_invalid_filename));return;}
            if(selected.equals(file.name)){sheet.dismiss();return;}
            String destination=selected;
            save.setEnabled(false);
            worker.execute(()->{
                try{
                    BrowserDownloadDestination.renamePublishedDownload(this,file.uri,destination);
                    main.post(()->{
                        if(isDestroyed())return;
                        sheet.dismiss();refreshDownloads();
                    });
                }catch(IOException|RuntimeException unavailable){
                    main.post(()->{
                        if(isDestroyed()||!sheet.isShowing())return;
                        name.setError(getString(R.string.browser_transfer_ui_rename_failed));save.setEnabled(true);
                    });
                }
            });
        });
        sheet.show();
    }

    private void removeDownloadEntry(Download file){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_remove_entry));
        addMenuBack(sheet,()->showDownloadActions(file));
        sheet.content.addView(sheet.text(getString(R.string.browser_download_remove_entry_detail),14,theme.muted));
        sheet.action(getString(R.string.browser_interface_remove),true,false,()->hideCompletedEntries(java.util.Collections.singletonList(file.historyKey())));
        sheet.show();
    }

    private final TransferPace transferPace=new TransferPace();
    private void selectDownloads(Download first){
        AppSheet sheet=new AppSheet(this,getString(R.string.download_select));
        Set<Download> chosen=new java.util.LinkedHashSet<>();
        Button share=sheet.action(getString(R.string.browser_transfer_ui_share),false,false,()->shareDownloads(new ArrayList<>(chosen)));
        Button delete=sheet.action(getString(R.string.download_delete_files),true,true,()->confirmDeleteDownloads(new ArrayList<>(chosen)));
        share.setEnabled(false);delete.setEnabled(false);
        for(Download file:filteredDownloads(lastQueue)){
            if(file.status!=DownloadManager.STATUS_SUCCESSFUL)continue;
            android.widget.CheckBox row=new Controls.Tick(this);
            row.setText(getString(R.string.download_line,file.name,MainActivity.size(Math.max(0,file.done))));
            row.setTextColor(theme.ink);row.setMinHeight(dp(48));row.setMaxLines(2);
            row.setOnCheckedChangeListener((view,checked)->{
                if(checked)chosen.add(file);else chosen.remove(file);
                share.setEnabled(!chosen.isEmpty());delete.setEnabled(!chosen.isEmpty());
            });
            row.setChecked(file.equals(first));
            sheet.content.addView(row);
        }
        if(sheet.content.getChildCount()==0)sheet.content.addView(sheet.text(getString(R.string.download_select_empty),14,theme.muted));
        sheet.show();
    }
    private void shareDownloads(List<Download> files){
        if(files.size()==1){shareDownloadedFile(files.get(0));return;}
        try{
            ArrayList<Uri> uris=new ArrayList<>();ClipData clip=null;
            for(Download file:files){
                Uri uri=resolvedDownloadedUri(file);if(uri==null)continue;
                uris.add(uri);
                if(clip==null)clip=ClipData.newRawUri(file.name,uri);else clip.addItem(new ClipData.Item(uri));
            }
            if(uris.isEmpty()){hlsNotice(getString(R.string.browser_transfer_ui_gone));return;}
            Intent send=new Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(clip);
            startActivity(Intent.createChooser(send,getString(R.string.browser_transfer_ui_share)));
        }catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_transfer_ui_share_failed));}
    }
    private void confirmDeleteDownloads(List<Download> files){
        AppSheet sheet=new AppSheet(this,getString(files.size()==1?R.string.download_delete_file:R.string.download_delete_files));
        StringBuilder names=new StringBuilder();
        for(int i=0;i<Math.min(files.size(),12);i++)names.append(i==0?"":"\n").append(files.get(i).name);
        if(files.size()>12)names.append("\n+").append(files.size()-12);
        sheet.content.addView(sheet.text(names.toString(),15,theme.ink));
        sheet.content.addView(sheet.text(getString(R.string.download_delete_note),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_cancel),false,false,null);
        sheet.action(getString(R.string.download_delete_file),true,true,()->worker.execute(()->{
            DownloadManager manager=getSystemService(DownloadManager.class);
            int kept=0;
            for(Download file:files)try{
                // Both routes act only on files this app saved itself.
                int removed=file.uri!=null?getContentResolver().delete(file.uri,null,null):manager==null?0:manager.remove(file.id);
                if(removed==0)kept++;
            }catch(RuntimeException refused){kept++;}
            boolean all=kept==0;
            main.post(()->{
                if(isDestroyed())return;
                TouchFeedback.play(rows,all?TouchFeedback.Cue.DONE:TouchFeedback.Cue.ERROR);
                Toast.makeText(this,getString(all?R.string.download_deleted:R.string.download_delete_some),Toast.LENGTH_SHORT).show();
                refreshDownloads();
            });
        }));
        showApproval(sheet);
    }

    private void selectFinishedEntries(){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_remove_finished));
        addMenuBack(sheet,this::showDownloadSettings);
        List<String> selected=new ArrayList<>();
        Button remove=sheet.action(getString(R.string.browser_interface_remove),true,false,()->hideCompletedEntries(selected));
        remove.setEnabled(false);
        if(lastQueue!=null)for(Download file:lastQueue){
            if(file.status!=DownloadManager.STATUS_SUCCESSFUL)continue;
            android.widget.CheckBox row=new Controls.Tick(this);
            row.setText(file.name);row.setTextColor(theme.ink);row.setMinHeight(dp(48));row.setMaxLines(2);
            row.setOnCheckedChangeListener((view,checked)->{
                if(checked)selected.add(file.historyKey());
                else selected.remove(file.historyKey());
                remove.setEnabled(!selected.isEmpty());
            });
            sheet.content.addView(row);
        }
        if(sheet.content.getChildCount()==0)
            sheet.content.addView(sheet.text(getString(R.string.browser_download_remove_empty),14,theme.muted));
        else sheet.content.addView(sheet.text(getString(R.string.browser_download_remove_entry_detail),13,theme.muted));
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);sheet.show();
    }

    private void hideCompletedEntries(List<String> rowsToHide){
        List<String> ids=new ArrayList<>(rowsToHide);
        if(ids.isEmpty())return;
        worker.execute(()->{
            boolean removed=BrowserDownloadDestination.hideFromQueue(this,ids);
            main.post(()->{
                if(isDestroyed())return;
                if(removed)refreshDownloads();
                else hlsNotice(getString(R.string.browser_download_remove_entry_failed));
            });
        });
    }

    private void reviewPlatformRefresh(Download file){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_download_refresh));
        addMenuBack(sheet,()->showDownloadActions(file));
        addDownloadLinkActions(sheet,downloadLink(file));
        sheet.content.addView(sheet.text(getString(R.string.browser_transfer_ui_replacement, file.name),14,theme.muted));
        EditText input=new Controls.Field(this);input.setHint("https://");input.setSingleLine();input.setSaveEnabled(false);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        sheet.content.addView(input,new LinearLayout.LayoutParams(-1,dp(48)));
        sheet.action(getString(R.string.browser_transfer_ui_start),true,false,null).setOnClickListener(v->{
            URI uri=BrowserRules.https(input.getText().toString().trim());
            if(uri==null){input.setError(getString(R.string.browser_transfer_ui_https_required));return;}
            sheet.dismiss();enqueue(uri,file.name);
        });
        sheet.show();
    }

    private void addDownloadLinkActions(AppSheet sheet,URI download){
        if(download==null)return;
        sheetRow(sheet,getString(R.string.browser_transfer_ui_open_link),R.drawable.ic_browser_external,GroupedSurface.SINGLE,false,
                ()->{sheet.dismiss();navigate(download);});
        sheetRow(sheet,getString(R.string.browser_transfer_ui_copy_link),R.drawable.ic_copy,GroupedSurface.SINGLE,false,()->{
            sheet.dismiss();
            ClipboardManager clipboard=getSystemService(ClipboardManager.class);
            if(clipboard!=null){
                ClipData clip=ClipData.newPlainText(getString(R.string.browser_transfer_ui_clipboard_label),download.toASCIIString());
                if(download.getRawQuery()!=null){
                    android.os.PersistableBundle metadata=new android.os.PersistableBundle();
                    metadata.putBoolean("android.content.extra.IS_SENSITIVE",true);
                    clip.getDescription().setExtras(metadata);
                }
                clipboard.setPrimaryClip(clip);
            }
        });
    }

    private URI downloadLink(Download file){
        if(file.id<0)return BrowserDownloadDestination.sourceFor(this,file.uri);
        DownloadManager manager=getSystemService(DownloadManager.class);
        if(manager==null)return null;
        try(Cursor row=manager.query(new DownloadManager.Query().setFilterById(file.id))){
            if(row!=null&&row.moveToFirst()){
                String link=row.getString(row.getColumnIndexOrThrow(DownloadManager.COLUMN_URI));
                return BrowserRules.browsingHttps(link);
            }
        }catch(RuntimeException unavailable){/* The download can disappear while its menu is open. */}
        return null;
    }

    private Uri resolvedDownloadedUri(Download file){
        DownloadManager manager=getSystemService(DownloadManager.class);
        return file.uri!=null?file.uri:manager==null?null:manager.getUriForDownloadedFile(file.id);
    }

    private void openDownloadedFile(Download file,boolean internal){
        try{
            Uri uri=resolvedDownloadedUri(file);
            if(uri==null){hlsNotice(getString(R.string.browser_transfer_ui_gone));return;}
            Intent open=internal?FileViewerActivity.browserDownloadIntent(this,uri,file.name,file.total,file.id)
                    :Intent.createChooser(new Intent(Intent.ACTION_VIEW).setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),getString(R.string.browser_transfer_ui_open_with));
            startActivity(open);
        }catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_transfer_ui_open_failed));}
    }

    private void shareDownloadedFile(Download file){
        try{
            Uri uri=resolvedDownloadedUri(file);
            if(uri==null){hlsNotice(getString(R.string.browser_transfer_ui_gone));return;}
            String type=getContentResolver().getType(uri);
            Intent share=new Intent(Intent.ACTION_SEND).setType(type==null?"application/octet-stream":type)
                    .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            share.setClipData(ClipData.newRawUri(file.name,uri));
            startActivity(Intent.createChooser(share,getString(R.string.browser_transfer_ui_share)));
        }catch(RuntimeException unavailable){hlsNotice(getString(R.string.browser_transfer_ui_share_failed));}
    }

    private List<Download> lastQueue;
    private static final class Download {
        final String name;final int status,reason;final long done,total,modified,id;
        final Uri uri;
        Download(String name,int status,int reason,long done,long total,long modified,long id,Uri uri){
            this.name=name==null?"Download":name;this.status=status;this.reason=reason;this.done=done;this.total=total;
            this.modified=modified;this.id=id;this.uri=uri;
        }
        String historyKey(){return uri!=null?uri.toString():"platform:"+id;}
        @Override public boolean equals(Object o){
            if(!(o instanceof Download))return false;
            Download other=(Download)o;return status==other.status&&reason==other.reason&&done==other.done
                    &&total==other.total&&modified==other.modified&&id==other.id
                    &&java.util.Objects.equals(uri,other.uri)&&name.equals(other.name);
        }
        @Override public int hashCode(){return java.util.Objects.hash(name,status,reason,done,total,modified,id,uri);}
    }
    private String status(int value,int reason){
        switch(value){
            case DownloadManager.STATUS_PENDING:return getString(R.string.browser_transfer_ui_queued);
            case DownloadManager.STATUS_RUNNING:return getString(R.string.browser_transfer_ui_downloading);
            case DownloadManager.STATUS_SUCCESSFUL:return getString(R.string.browser_transfer_ui_complete);
            case DownloadManager.STATUS_PAUSED:
                switch(reason){
                    case DownloadManager.PAUSED_WAITING_FOR_NETWORK:return getString(R.string.browser_transfer_ui_wait_connection);
                    case DownloadManager.PAUSED_WAITING_TO_RETRY:return getString(R.string.browser_transfer_ui_wait_android_retry);
                    case DownloadManager.PAUSED_QUEUED_FOR_WIFI:return getString(R.string.browser_transfer_ui_wait_wifi);
                    default:return getString(R.string.browser_transfer_ui_wait_android);
                }
            case DownloadManager.STATUS_FAILED:
                switch(reason){
                    case DownloadManager.ERROR_INSUFFICIENT_SPACE:return getString(R.string.browser_transfer_ui_no_space);
                    case DownloadManager.ERROR_DEVICE_NOT_FOUND:return getString(R.string.browser_transfer_ui_no_storage);
                    case DownloadManager.ERROR_CANNOT_RESUME:return getString(R.string.browser_transfer_ui_resume_failed);
                    case DownloadManager.ERROR_FILE_ALREADY_EXISTS:return getString(R.string.browser_transfer_ui_already_exists);
                    default:return reason>=400&&reason<=599?getString(R.string.browser_transfer_ui_server_declined, reason):getString(R.string.browser_transfer_ui_failed);
                }
            default:return getString(R.string.browser_transfer_ui_unavailable);
        }
    }

    @Override protected void onSaveInstanceState(Bundle state){
        if(!privateWindow())state.putBoolean("queue",showingQueue);
        super.onSaveInstanceState(state);
    }

    /** The file behind getPreferences, so the app's settings screen shows and changes the same values. */
    static String settingsName(Context context){
        String name=BrowserActivity.class.getName(),app=context.getPackageName();
        return name.startsWith(app+".")?name.substring(app.length()+1):name;
    }
    private void readSharedSettings(){
        android.content.SharedPreferences preferences=getPreferences(MODE_PRIVATE);
        reviewScriptedRedirects=preferences.getBoolean("reviewScriptedRedirects",true);
        blockAppLaunches=preferences.getBoolean("blockAppLaunches",true);
        boolean ads=preferences.getBoolean("blockAds",true),popups=preferences.getBoolean("blockPopups",true);
        boolean scripts=preferences.getBoolean("browserJavaScript",true),toolbar=preferences.getBoolean("keepBrowserToolbar",true);
        if(ads!=blockAds){blockAds=ads;for(BrowserTab tab:sessions)applyAdStyles(tab);}
        if(popups!=blockPopups){blockPopups=popups;for(BrowserTab tab:sessions)if(tab.view!=null)tab.view.getSettings().setSupportMultipleWindows(popups);}
        if(scripts!=javaScriptEnabled){
            javaScriptEnabled=scripts;
            for(BrowserTab tab:sessions)if(tab.view!=null){tab.view.getSettings().setJavaScriptEnabled(scripts);applyUserscripts(tab);}
        }
        if(toolbar!=keepControlsVisible){keepControlsVisible=toolbar;showControls();}
    }
    @Override protected void onResume(){
        super.onResume();
        if(root==null)return;
        readSharedSettings();
        refreshSharedAccent();
        foreground=true;
        if(!privateWindow()){
            library();SyncVault.now(this);
            BrowserDownloadService.setResultListener(downloadResultListener);
            syncDownloadJobs();
            handleDownloadIntent();
        }
        if(web!=null&&!showingQueue)web.onResume();
        if(showingQueue){refreshDownloads();pollDirect();pollHls();}
    }

    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(privateWindow())return;
        setIntent(intent);
        // The browser was opened as itself, so its tabs belong to it again.
        if(!intent.hasExtra(HOME_ADDRESS))for(BrowserTab tab:sessions){tab.visitor=false;tab.before=null;}
        if(foreground)handleDownloadIntent();
    }

    private void handleDownloadIntent(){
        Intent intent=getIntent();
        if(intent==null)return;
        if(intent.hasExtra(HOME_ADDRESS)){
            URI address=BrowserRules.browsingHttps(intent.getStringExtra(HOME_ADDRESS));
            setIntent(new Intent(this,BrowserActivity.class));
            if(address!=null){
                // A page from elsewhere never replaces the one that was being read.
                BrowserTab reading=active;
                if(!atHome()&&sessions.size()<MAX_TABS)newTab();
                active.visitor=true;
                active.before=reading==active?reading.before:reading;
                navigate(address,BrowserRules.typedGoogleSearch(address));
            }
            return;
        }
        String action=intent.getAction();
        boolean refresh=BrowserDownloadService.REFRESH.equals(action);
        boolean reviewCancel=BrowserDownloadService.REVIEW_CANCEL.equals(action);
        boolean openSaved=BrowserDownloadService.OPEN_SAVED.equals(action);
        boolean openQueue=BrowserDownloadService.OPEN.equals(action);
        if(!refresh&&!reviewCancel&&!openSaved&&!openQueue)return;
        String id=BrowserDownloadService.routedJobId(intent);
        Intent consumed=new Intent(this,BrowserActivity.class);
        setIntent(consumed);
        if(id==null||privateWindow())return;
        if(openSaved){
            BrowserFinishedDownloadReceipt file=BrowserDownloadService.routedSavedFile(intent);
            if(Build.VERSION.SDK_INT<29||file==null)return;
            worker.execute(()->{
                Uri uri=BrowserDownloadDestination.verifiedSavedUri(this,file);
                main.post(()->{
                    if(isDestroyed()||!foreground||getIntent()!=consumed||privateWindow())return;
                    if(uri==null){
                        showDownloadQueue();
                        hlsNotice(getString(R.string.browser_transfer_ui_gone));
                        return;
                    }
                    openDownloadedFile(new Download(file.display,DownloadManager.STATUS_SUCCESSFUL,0,
                            file.size,file.size,0,-1,uri),true);
                });
            });
            return;
        }
        BrowserDownloadService.Job job=BrowserDownloadService.findJob(id);
        if(!BrowserDownloadService.selectJob(job)){
            if(openQueue)showDownloadQueue(); // Old Open actions may outlive the queue or be from a prior process.
            else message(getString(R.string.browser_download_unavailable));
            return;
        }
        if(refresh)beginDownloadRefresh(job);
        else{
            showDownloadQueue();
            if(reviewCancel)confirmDownloadCancel(job);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(!focused&&fullscreenGesture!=null)fullscreenGesture.cancel();
        if(focused&&fullscreenConsent!=null&&fullscreenConsent.accepted)completeFullscreenConsent(fullscreenConsent);
    }

    @Override protected void onPause(){
        if(root==null){super.onPause();return;}
        leaveWebFullscreen(true,false);closeFind();showControls();
        closeHlsReview();
        chromeGeneration++;foreground=false;main.removeCallbacks(poll);main.removeCallbacks(directPoll);main.removeCallbacks(hlsPoll);
        if(!privateWindow())BrowserDownloadService.clearResultListener(downloadResultListener);
        if(web!=null)web.onPause();
        if(approval!=null)approval.dismiss();
        if(tabPicker!=null)tabPicker.dismiss();
        if(pagePicker!=null)pagePicker.dismiss();
        if(bookmarkPicker!=null)bookmarkPicker.dismiss();
        if(linkPicker!=null)linkPicker.dismiss();
        if(mediaPicker!=null)mediaPicker.dismiss();
        if(historyPicker!=null)historyPicker.dismiss();
        super.onPause();
    }

    private boolean hasBrowserBack(){
        return !privateWindow() || !atHome() || fullscreen!=null || fullscreenConsent!=null || fullscreenAssistShown() || findPage!=null || showingQueue || address!=null&&address.hasFocus();
    }

    /** The page a new tab opens with: the start page, or Google when that was chosen. */
    private boolean atHome(){
        if(active==null||emptyTab(active))return true;
        return !privateWindow()&&homeMode()==BrowserStart.GOOGLE
                &&(BrowserStart.home(active.loadedAddress)||active.site!=null&&BrowserStart.home(active.site.toString()));
    }
    /** The first page of a tab leads home instead of out of the browser. The page stays under the closed tabs. */
    private void goHome(){
        BrowserTab previous=active;
        int place=sessions.indexOf(previous);
        if(place<0)return;
        if(!privateWindow()&&!previous.handoffBlocked){
            URI url=previous.site!=null?previous.site:previous.pendingLink;
            if(url!=null)closedTabs.remember(url.toASCIIString());
        }
        BrowserTab fresh=new BrowserTab();
        sessions.set(place,fresh);
        destroyWeb(previous);
        switchTab(fresh);
    }

    /** Whether everything before this page was only the way to it, like the hop a news link makes. */
    private boolean firstVisit(){
        if(web==null||!web.canGoBack())return true;
        android.webkit.WebBackForwardList pages=web.copyBackForwardList();
        for(int i=0;i<pages.getCurrentIndex();i++){
            URI page=BrowserRules.browsingHttps(pages.getItemAtIndex(i).getUrl());
            if(page==null||!"news.google.com".equals(page.getHost())||!page.getPath().contains("/articles/")&&!page.getPath().contains("/read/"))return false;
        }
        return true;
    }
    /** Back to the screen the page was opened from, with the browser's own tabs as they were. */
    private void leaveVisit(){
        BrowserTab guest=active;
        if(!guest.handoffBlocked){
            URI url=guest.site!=null?guest.site:guest.pendingLink;
            if(url!=null)closedTabs.remember(url.toASCIIString());
        }
        int place=sessions.indexOf(guest);
        sessions.remove(guest);
        destroyWeb(guest);
        if(sessions.isEmpty())sessions.add(new BrowserTab());
        active=sessions.contains(guest.before)?guest.before:sessions.get(Math.max(0,Math.min(place,sessions.size()-1)));
        web=active.view;
        storeTabs();
        finish();
    }

    private boolean handleBrowserBack(){
        if(fullscreen!=null){leaveWebFullscreen(true,true);return true;}
        if(fullscreenConsent!=null||fullscreenAssistShown()){leaveWebFullscreen(true,false);return true;}
        if(findPage!=null){closeFind();return true;}
        if(showingQueue){setQueue(false);return true;}
        if(address.hasFocus()){
            // Typing is given up first; only the next press leaves the page.
            if(active!=null)active.draft=null;
            leaveAddress();root.requestFocus();
            return true;
        }
        // Page by page, then home, then the tab beside the browser. A visit ends where it began.
        if(active!=null&&active.visitor&&!privateWindow()&&firstVisit()){leaveVisit();return true;}
        if(!atHome()){
            if(web!=null&&web.canGoBack()){leaveAddress();beginNavigation(active);web.goBack();}
            else goHome();
            return true;
        }
        if(privateWindow())return false;
        AnythingNavigation.cleaner(this);
        finish();
        return true;
    }

    private void refreshBrowserBack(){
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)return;
        if(!hasBrowserBack()){ clearBrowserBack();return; }
        if(browserBack==null){
            browserBack=()->{if(!handleBrowserBack())finish();};
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,browserBack);
        }
    }

    private void clearBrowserBack(){
        if(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && browserBack!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(browserBack);
            browserBack=null;
        }
    }

    private WebPointer pointer;
    /** With a remote control the page gets a pointer; it is made only when such a key arrives. */
    private boolean remoteKey(KeyEvent event){
        if(pointer==null){
            if(!WebPointer.remote(this,event))return false;
            TextView note=label("",Color.WHITE,16);
            note.setPadding(dp(20),dp(12),dp(20),dp(12));note.setBackground(AppSheet.shape(0xD9101418,dp(28)));note.setVisibility(View.GONE);
            FrameLayout.LayoutParams low=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);low.bottomMargin=dp(40);
            viewport.addView(note,low);
            pointer=new WebPointer(this,theme,note,new WebPointer.Screen(){
                @Override public WebView page(){
                    if(fullscreen!=null)return fullscreen.page.view;
                    // The start page and the lists over a page are ordinary controls, which the remote steps through.
                    if(startPage!=null&&startPage.isShown())return null;
                    View focus=getCurrentFocus();
                    return web!=null&&web.isShown()&&(focus==null||focus==root||focus==web)?web:null;
                }
                @Override public View fullscreen(){return fullscreen==null?null:fullscreen.custom;}
                @Override public void leaveTop(){showControls();View first=addressChrome.focusSearch(address,View.FOCUS_RIGHT);if(first==null||!first.requestFocus())address.requestFocus();}
                @Override public void menu(){showControls();showPageActions();}
            });
        }
        pointer.place(fullscreen==null?body:fullscreen.media);
        if(pointer.key(event))return true;
        if(event.getKeyCode()!=KeyEvent.KEYCODE_MENU||fullscreen!=null||web==null||showingQueue)return false;
        if(event.getAction()==KeyEvent.ACTION_UP){showControls();showPageActions();}
        return true;
    }
    @Override public boolean dispatchKeyEvent(KeyEvent event){
        return remoteKey(event)||super.dispatchKeyEvent(event);
    }

    @Override public boolean onKeyDown(int keyCode,KeyEvent event){
        if(fullscreen!=null&&keyCode==KeyEvent.KEYCODE_ESCAPE){leaveWebFullscreen(true,true);return true;}
        if(fullscreen!=null&&event.isCtrlPressed()&&(keyCode==KeyEvent.KEYCODE_L||keyCode==KeyEvent.KEYCODE_F))return true;
        if(event.isCtrlPressed()&&keyCode==KeyEvent.KEYCODE_L){closeFind();showControls();address.requestFocus();return true;}
        if(event.isCtrlPressed()&&keyCode==KeyEvent.KEYCODE_F){
            PageContext page=currentPage();if(page!=null){openFind(page);return true;}
        }
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                && keyCode==KeyEvent.KEYCODE_BACK && hasBrowserBack()){
            event.startTracking();
            return true;
        }
        return super.onKeyDown(keyCode,event);
    }

    @Override public boolean onKeyUp(int keyCode,KeyEvent event){
        if(Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && keyCode==KeyEvent.KEYCODE_BACK
                && event.isTracking() && !event.isCanceled() && handleBrowserBack()) return true;
        return super.onKeyUp(keyCode,event);
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){PanelPlace.touched(event);return super.dispatchTouchEvent(event);}
    @Override protected void onDestroy(){
        answerUpload(null);
        clearMediaSupport();
        leaveWebFullscreen(true,false);closeFind();
        if(accessibility!=null&&chromeAccessibility!=null)
            accessibility.removeTouchExplorationStateChangeListener(chromeAccessibility);
        foreground=false;
        if(approval!=null)approval.dismiss();
        if(main!=null)main.removeCallbacksAndMessages(null);
        closeHlsReview();
        if(tabPicker!=null)tabPicker.dismiss();
        if(pagePicker!=null)pagePicker.dismiss();
        if(bookmarkPicker!=null)bookmarkPicker.dismiss();
        if(linkPicker!=null)linkPicker.dismiss();
        if(mediaPicker!=null)mediaPicker.dismiss();
        if(historyPicker!=null)historyPicker.dismiss();
        worker.shutdownNow();
        mediaWorker.shutdownNow();
        mediaProbeWorker.shutdownNow();
        mediaSizeWorker.shutdownNow();
        for(BrowserTab tab:sessions)destroyWeb(tab);
        if(privateProfile!=null)privateProfile.close();
        sessions.clear();closedTabs.clear();clearBrowserBack();super.onDestroy();
    }

    private void destroyWeb(BrowserTab tab){
        if(fullscreen!=null&&fullscreen.page.tab==tab||fullscreenConsent!=null&&fullscreenConsent.page.tab==tab)
            leaveWebFullscreen(true,false);
        WebView view=tab.view;tab.view=null;
        tab.adStyle=null;
        tab.userscriptHandlers.clear();
        tab.mediaCaptureEnabled=false;
        tab.mediaNavigationPrepared=false;
        resetMediaCapture(tab);
        if(active==tab)web=null;
        if(view==null)return;
        if(view.getParent() instanceof ViewGroup)((ViewGroup)view.getParent()).removeView(view);
        try{view.setDownloadListener(null);view.stopLoading();}catch(RuntimeException dead){/* Renderer gone. */}
        view.destroy();
        if(active==tab){refreshBrowserBack();progress.setVisibility(View.GONE);}
    }

    private void message(String message){
        if(notice==null)return;
        notice.setOnClickListener(null);notice.setClickable(false);
        notice.setText(message);notice.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
        if(!message.isEmpty())showControls();
    }

    private ColorStateList actionInk(){
        return new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
                new int[]{theme.muted,theme.ink});
    }

    private Button button(String label,View.OnClickListener click){
        Button v=new Controls.Plain(this);
        v.setText(label);v.setAllCaps(false);v.setTextColor(actionInk());v.setTextSize(13);
        v.setTypeface(getResources().getFont(R.font.inter_medium));v.setSingleLine();v.setEllipsize(TextUtils.TruncateAt.END);
        v.setStateListAnimator(null);v.setMinWidth(0);v.setMinimumWidth(0);v.setMinHeight(dp(48));v.setMinimumHeight(dp(48));
        v.setPaddingRelative(dp(8),0,dp(8),0);v.setOnClickListener(click);
        return v;
    }

    private void promote(Button button){
        button.setTextColor(theme.primaryInk());
        button.setPaddingRelative(dp(16),0,dp(16),0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),theme.primaryAction(dp(24)),null));
    }

    private void refreshSharedAccent(){
        UiTheme current=UiTheme.resolve(this);
        if(theme.sameActionPalette(current)||theme.dark!=current.dark)return;
        theme=current;
        current.applyAccent(this);
        restyleChrome(addressChrome);
        restyleChrome(downloadChrome);
        address.setBackground(current.searchFieldBackground(dp(24),dp(1)));
        address.setPadding(dp(12),0,dp(12),0);
        tabsButton.setBackground(DesignSystem.iconSurface(this,current,false));
        tabsButton.setTextColor(nativeControlInk(current.glyphInk()));
        android.graphics.drawable.Drawable[] icons=capturedMedia.getCompoundDrawablesRelative();
        if(icons[0]!=null)icons[0].setTint(current.primaryInk());
        if(progress!=null)progress.setProgressTintList(ColorStateList.valueOf(current.glyphInk()));
    }

    private void restyleChrome(android.view.ViewGroup panel){
        if(panel==null)return;
        for(int index=0;index<panel.getChildCount();index++){
            View child=panel.getChildAt(index);
            if(child instanceof ImageButton){
                if(child.getTag() instanceof Integer){IconShape.tonal((ImageButton)child,theme,(Integer)child.getTag());continue;}
                Object role=child.getTag(R.id.browser_primary_icon);
                if(!(role instanceof Boolean))continue;
                boolean primary=(Boolean)role;
                ImageButton icon=(ImageButton)child;
                icon.setImageTintList(nativeControlInk(primary?theme.keyActionInk():theme.glyphInk()));
                if(panel==addressChrome||panel==downloadChrome)
                    icon.setBackground(DesignSystem.iconSurface(this,theme,primary));
                else DesignSystem.groupIcon(icon,theme);
                icon.setPadding(dp(13),dp(13),dp(13),dp(13));
            }else if(child instanceof android.view.ViewGroup)restyleChrome((android.view.ViewGroup)child);
        }
    }

    private ColorStateList nativeControlInk(int tint){
        return new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
                new int[]{(tint&0x00ffffff)|0x66000000,tint});
    }

    private ImageButton downloadsButton;
    /** The bars wear the same tinted shapes as the home screen. */
    private void barIcon(ImageButton button,int glyph){
        button.setTag(glyph);IconShape.tonal(button,theme,glyph);
        button.setPadding(dp(14),dp(14),dp(14),dp(14));button.setScaleType(ImageView.ScaleType.FIT_CENTER);
    }
    private ImageButton iconButton(String description,int glyph,boolean primary,View.OnClickListener click){
        ImageButton v=new ImageButton(this,null,android.R.attr.borderlessButtonStyle);
        v.setImageResource(glyph);v.setContentDescription(description);v.setTooltipText(description);
        int tint=primary?theme.keyActionInk():theme.glyphInk();
        v.setTag(R.id.browser_primary_icon,primary);
        v.setImageTintList(nativeControlInk(tint));
        v.setBackground(DesignSystem.iconSurface(this,theme,primary));
        v.setPadding(dp(13),dp(13),dp(13),dp(13));v.setOnClickListener(click);
        return v;
    }

    private TextView label(String title,int color,int size){
        TextView view=new TextView(this);view.setText(title);view.setTextColor(color);view.setTextSize(size);
        view.setTypeface(getResources().getFont(R.font.inter));return view;
    }

    private int dp(int size){return Math.round(getResources().getDisplayMetrics().density*size);}
}
