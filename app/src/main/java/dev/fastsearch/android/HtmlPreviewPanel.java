package dev.fastsearch.android;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.BiFunction;

/** A static viewer with per-preview origin, explicit local assets and no script/browser handoff. */
// A caller supplies the offline preview policy and source; no XML inflation route.
@android.annotation.SuppressLint("ViewConstructor")
final class HtmlPreviewPanel extends LinearLayout {
    private final String previewUrl="https://preview-"+java.util.UUID.randomUUID()+".invalid/index.html";
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(1,1,12,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),r->new Thread(r,"html-preview"),new ThreadPoolExecutor.AbortPolicy());
    static {WORK.allowCoreThreadTimeOut(true);}

    private final UiTheme theme;
    private final String filename, source, identity;
    private final PreviewText.Result text;
    private final CodeSyntax.Model model;
    private final Consumer<Boolean> onMode;
    private final BiFunction<Runnable,TextView,ScrollView> sourceScroll;
    private final FrameLayout content;
    private final TextView status;
    private final Button previewButton, codeButton;
    private final android.widget.ImageButton optionsButton,copyButton;
    private HtmlOfflinePage.Page page;
    private WebView web;
    private AtomicBoolean bootstrapping;
    private AlertDialog consent;
    private AppSheet previewOptions;
    private Future<?> pending;
    private boolean code, desktop, folderEnabled, closed;
    private int turn;

    HtmlPreviewPanel(Context context,UiTheme theme,String filename,String source,String identity,
                     PreviewText.Result text,CodeSyntax.Model model,boolean startCode,Consumer<Boolean> onMode,
                     BiFunction<Runnable,TextView,ScrollView> sourceScroll){
        super(context);
        this.theme=theme;this.filename=filename;this.source=source;this.identity=identity;
        this.text=text;this.model=model;this.onMode=onMode;this.code=startCode;this.sourceScroll=sourceScroll;
        setOrientation(VERTICAL);
        LinearLayout toolbar=row();
        // Mode labels take only their own space. Keep a 48 dp tap region while painting a small pill.
        LinearLayout segments=new LinearLayout(context);
        segments.setGravity(Gravity.CENTER_VERTICAL);
        previewButton=modeButton(word(R.string.html_preview_preview),word(R.string.html_preview_show_preview),()->setMode(false));
        codeButton=modeButton(word(R.string.html_preview_code),word(R.string.html_preview_show_code),()->setMode(true));
        segments.addView(previewButton,new LayoutParams(-2,dp(48)));
        segments.addView(codeButton,new LayoutParams(-2,dp(48)));
        toolbar.addView(segments,new LayoutParams(-2,dp(48)));

        status=new TextView(context);
        status.setTextSize(12);status.setTextColor(theme.muted);
        status.setPaddingRelative(dp(6),0,0,0);
        status.setMaxLines(1);status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        toolbar.addView(status,new LayoutParams(0,-2,1));
        optionsButton=toolbarIcon(R.drawable.ic_options,word(R.string.html_preview_show_options),this::openOptions);
        copyButton=toolbarIcon(R.drawable.ic_copy,word(R.string.html_preview_copy_desc),this::copyCode);
        toolbar.addView(optionsButton,new LayoutParams(dp(48),dp(48)));
        toolbar.addView(copyButton,new LayoutParams(dp(48),dp(48)));
        addView(toolbar,new LayoutParams(-1,dp(48)));

        content=new FrameLayout(context);
        addView(content,new LayoutParams(-1,0,1));
        page=HtmlOfflinePage.render(text.text,null,()->false);
        draw();
    }

    View modeControl(){return codeButton;}
    private void setMode(boolean next){
        if(code==next)return;
        code=next;onMode.accept(code);draw();
    }
    private void draw(){
        modeSelection(previewButton,!code);modeSelection(codeButton,code);
        optionsButton.setVisibility(code?GONE:VISIBLE);copyButton.setVisibility(code?VISIBLE:GONE);
        if(code){destroyWeb();showCode();}
        else if(web==null){showPage();}
        describePage();
    }
    private void showCode(){
        content.removeAllViews();
        LinearLayout column=new LinearLayout(getContext());column.setOrientation(VERTICAL);
        TextView value=new TextView(getContext());value.setTextColor(theme.ink);
        value.setTextSize(15);value.setTypeface(Typeface.MONOSPACE);value.setTextIsSelectable(true);
        value.setPadding(dp(12),dp(10),dp(12),dp(24));FileViewerActivity.simpleTextLayout(value);
        Runnable bind=()->{
            if(model==null)value.setText(text.text.isEmpty()?HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_this_file_is_empty):text.text);
            else value.setText(CodePreviewStyle.style(model,theme.dark,theme.muted,dp(46),dp(9),
                    Math.max(1,Math.round(value.getPaint().measureText("    ")))));
        };
        ScrollView scroll=sourceScroll.apply(bind,value);
        bind.run();
        scroll.setFillViewport(true);scroll.addView(value,new ScrollView.LayoutParams(-1,-2));
        column.addView(scroll,new LayoutParams(-1,0,1));
        content.addView(column,new FrameLayout.LayoutParams(-1,-1));
    }

    private void copyCode(){
        ClipboardManager clip=getContext().getSystemService(ClipboardManager.class);
        if(clip!=null)clip.setPrimaryClip(ClipData.newPlainText(filename,text.text));
    }

    private boolean hasLocalProject(){
        return source!=null&&source.startsWith("/")&&identity!=null;
    }

    private void openOptions(){
        if(closed||code||previewOptions!=null||!(getContext() instanceof android.app.Activity))return;
        AppSheet sheet=new AppSheet((android.app.Activity)getContext(),word(R.string.html_preview_options_title));
        previewOptions=sheet;
        TextView layout=sheet.text(word(R.string.html_preview_viewport),13,theme.muted);
        layout.setPadding(dp(3),dp(4),0,dp(5));sheet.content.addView(layout);
        LinearLayout choices=row();
        Button mobile=button(word(R.string.html_preview_mobile),word(R.string.html_preview_mobile_desc),()->{sheet.dismiss();setDesktop(false);});
        Button wide=button(word(R.string.html_preview_desktop),word(R.string.html_preview_desktop_desc),()->{sheet.dismiss();setDesktop(true);});
        select(mobile,!desktop);select(wide,desktop);
        choices.addView(mobile,new LayoutParams(0,dp(48),1));choices.addView(wide,new LayoutParams(0,dp(48),1));
        sheet.content.addView(choices,new LayoutParams(-1,-2));

        TextView assets=sheet.text(folderEnabled?word(R.string.html_preview_assets_enabled)
                :word(R.string.html_preview_assets_explain),13,theme.muted);
        assets.setPadding(dp(3),dp(14),dp(3),dp(4));sheet.content.addView(assets);
        Button folder=button(folderEnabled?word(R.string.html_preview_assets_off):word(R.string.html_preview_assets_on),
                word(R.string.html_preview_assets_desc),()->{sheet.dismiss();folderAction();});
        folder.setEnabled(hasLocalProject()&&pending==null);
        sheet.content.addView(folder,new LayoutParams(-1,dp(48)));
        TextView boundary=sheet.text(word(R.string.html_preview_boundary),12,theme.muted);
        boundary.setPadding(dp(3),dp(8),dp(3),0);sheet.content.addView(boundary);
        sheet.action(word(R.string.html_preview_done),true,false,null);
        sheet.setOnDismissListener(d->{if(previewOptions==sheet)previewOptions=null;});
        sheet.show();
    }

    private void setDesktop(boolean next){
        if(desktop==next||code)return;
        desktop=next;
        if(web==null)showPage();
        else mountWeb();
        describePage();
    }

    @SuppressWarnings("deprecation")
    private void showPage(){
        if(closed||code)return;
        destroyWeb();content.removeAllViews();
        try {
            WebView pageView=new WebView(getContext()){
                @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){
                    // Project panning and native pinch take precedence over the file carousel.
                    if(event.getActionMasked()==android.view.MotionEvent.ACTION_DOWN && getParent()!=null) {
                        android.view.ViewParent parent=getParent();
                        if(parent.getParent() instanceof HorizontalScrollView)
                            parent=parent.getParent().getParent();
                        if(parent!=null)parent.requestDisallowInterceptTouchEvent(true);
                    }
                    if(event.getPointerCount()>1&&getParent()!=null)
                        getParent().requestDisallowInterceptTouchEvent(true);
                    return super.dispatchTouchEvent(event);
                }
            };
            web=pageView;
            pageView.setContentDescription(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_rendered_local_html));
            android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(pageView,false);
            WebSettings settings=pageView.getSettings();
            settings.setJavaScriptEnabled(false);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(false);
            settings.setDomStorageEnabled(false);
            settings.setDatabaseEnabled(false);
            settings.setGeolocationEnabled(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setAllowFileAccessFromFileURLs(false);
            settings.setAllowUniversalAccessFromFileURLs(false);
            settings.setBlockNetworkLoads(true);
            settings.setBlockNetworkImage(true);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setMediaPlaybackRequiresUserGesture(true);
            settings.setTextZoom(100);
            settings.setUseWideViewPort(false);
            settings.setSupportZoom(true);
            settings.setBuiltInZoomControls(true);
            settings.setDisplayZoomControls(false);
            // Snapshot one immutable render: an abandoned WebView cannot use a later render's assets.
            final HtmlOfflinePage.Page shown=page;
            final AtomicBoolean bootstrap=new AtomicBoolean(true);
            bootstrapping=bootstrap;
            pageView.setWebViewClient(new WebViewClient(){
                @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request){
                    return !sameAnchor(request.getUrl());
                }
                @Override public boolean shouldOverrideUrlLoading(WebView view,String url){return !sameAnchor(Uri.parse(url));}
                @Override public void onPageStarted(WebView view,String url,android.graphics.Bitmap favicon){
                    if(!originalPreview(uriOrNull(url))){
                        bootstrap.set(false);
                        view.stopLoading();
                    }
                }
                @Override public void onPageCommitVisible(WebView view,String url){bootstrap.set(false);}
                @Override public void onPageFinished(WebView view,String url){bootstrap.set(false);}
                @Override public void onReceivedSslError(WebView view,android.webkit.SslErrorHandler action,android.net.http.SslError error){
                    action.cancel();
                }
                @Override public void onReceivedHttpAuthRequest(WebView view,android.webkit.HttpAuthHandler action,String host,String realm){
                    action.cancel();
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest request){
                    // Android also invokes this for data: URLs. Return null only to decode a
                    // passive payload we already embedded; never fall through to file or network.
                    Uri uri=request.getUrl();
                    String url=uri==null?null:uri.toString();
                    String method=request.getMethod();
                    boolean main=request.isForMainFrame();
                    if(HtmlOfflinePage.isInitialDocumentPlaceholder(url,method,main,request.isRedirect())
                            &&bootstrap.compareAndSet(true,false))return null;
                    return !request.isRedirect()&&shown.permitsDataRequest(url,method,main)?null:blocked();
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView view,String url){return blocked();}
                @Override public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail){
                    if(web==view){destroyWeb();content.removeAllViews();message(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_ui_html_preview_paused_switch_to_code_to_read));}
                    return true;
                }
            });
            pageView.setWebChromeClient(new WebChromeClient(){
                @Override public void onPermissionRequest(PermissionRequest request){request.deny();}
                @Override public boolean onShowFileChooser(WebView view,android.webkit.ValueCallback<Uri[]> selection,
                                                           FileChooserParams params){
                    selection.onReceiveValue(null);return true;
                }
                @Override public void onGeolocationPermissionsShowPrompt(String origin,GeolocationPermissions.Callback callback){
                    callback.invoke(origin,false,false);
                }
            });
            pageView.setDownloadListener((url,userAgent,disposition,mime,size)->{});
            pageView.setBackgroundColor(Color.WHITE);
            mountWeb();
            pageView.loadDataWithBaseURL(previewUrl,shown.html,"text/html","UTF-8",previewUrl);
        } catch(RuntimeException unavailable){
            destroyWeb();content.removeAllViews();message(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_ui_html_rendering_needs_android_system_web_view_code));
        }
    }
    private static Uri uriOrNull(String url){return url==null?null:Uri.parse(url);}
    private boolean sameAnchor(Uri uri){
        return uri!=null&&uri.getFragment()!=null&&originalPreview(uri);
    }
    private boolean originalPreview(Uri uri){
        return uri!=null&&previewUrl.equals(uri.buildUpon().fragment(null).build().toString());
    }
    private static WebResourceResponse blocked(){
        return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",Collections.emptyMap(),new ByteArrayInputStream(new byte[0]));
    }
    private void mountWeb(){
        if(web==null)return;
        if(web.getParent() instanceof ViewGroup)((ViewGroup)web.getParent()).removeView(web);
        content.removeAllViews();
        if(!desktop){content.addView(web,new FrameLayout.LayoutParams(-1,-1));return;}
        HorizontalScrollView viewport=new HorizontalScrollView(getContext());
        viewport.setFillViewport(false);viewport.setHorizontalScrollBarEnabled(true);
        // A wide layout really changes the CSS viewport, rather than merely changing its scale.
        FrameLayout canvas=new FrameLayout(getContext()) {
            @Override protected void onMeasure(int width,int height){
                super.onMeasure(MeasureSpec.makeMeasureSpec(dp(1080),MeasureSpec.EXACTLY),height);
            }
        };
        canvas.addView(web,new FrameLayout.LayoutParams(-1,-1));
        viewport.addView(canvas,new HorizontalScrollView.LayoutParams(dp(1080),-1));
        content.addView(viewport,new FrameLayout.LayoutParams(-1,-1));
    }

    private void folderAction(){
        if(closed||code||!hasLocalProject()||pending!=null)return;
        if(folderEnabled){cancelBuild();folderEnabled=false;page=HtmlOfflinePage.render(text.text,null,()->false);showPage();describePage();return;}
        if(consent!=null)return;
        File folder=new File(source).getParentFile();
        if(folder==null)return;
        consent=new AnythingDialog(getContext()).setTitle(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_use_folder_assets))
                .setMessage(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_read_supported_styles_images_fonts_and_small_media, folder.getName()))
                .setNegativeButton(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_cancel),null).setPositiveButton(HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_use_folder),(dialog,which)->loadAssets()).create();
        consent.setOnDismissListener(dialog->consent=null);consent.show();
    }

    private void loadAssets(){
        if(closed)return;
        cancelBuild();int request=turn;
        status.setText(R.string.ui_reading_supported_folder_assets);
        try {
            pending=WORK.submit(()->{
                long deadline=System.nanoTime()+5_000_000_000L;
                HtmlOfflinePage.Page result=null;
                boolean available=false;
                try {
                    HtmlProjectAssets access=HtmlProjectAssets.open(source,identity);
                    available=access!=null;
                    if(available)result=HtmlOfflinePage.render(text.text,access,()->System.nanoTime()>deadline);
                } catch(Exception ignored){}
                HtmlOfflinePage.Page ready=result;
                boolean opened=available;
                post(()->{
                    if(closed||turn!=request)return;
                    pending=null;
                    if(ready==null) {
                        status.setText(opened?HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_folder_assets_took_too_long_keeping_the_offline)
                                :HtmlPreviewPanel.this.getContext().getString(R.string.html_preview_panel_folder_assets_aren_t_accessible_through_the_standard));
                        return;
                    }
                    folderEnabled=true;page=ready;
                    if(!code)showPage();
                    describePage();
                });
            });
        } catch(RejectedExecutionException busy){
            status.setText(R.string.ui_another_preview_is_finishing_try_again);
        }
    }
    private String word(int resource){return getContext().getString(resource);}

    private void describePage(){
        if(code){String label=word(text.truncated?R.string.html_preview_source_limited:R.string.html_preview_source_read_only);
            status.setText(label);status.setContentDescription(label);return;}
        String label=(desktop?word(R.string.html_preview_desktop):word(R.string.html_preview_mobile))+" · "
                +(folderEnabled?getResources().getQuantityString(R.plurals.html_preview_assets_count,page.embedded,page.embedded):word(R.string.html_preview_offline))+" · "+word(R.string.html_preview_scripts_off);
        if(page.limited||text.truncated)label+=" · "+word(R.string.html_preview_limited);
        status.setText(label);status.setContentDescription(label);
    }

    private void message(String value){
        TextView message=new TextView(getContext());message.setText(value);message.setTextColor(theme.ink);
        message.setTextSize(15);message.setPadding(dp(16),dp(16),dp(16),dp(16));content.addView(message);
    }
    private void cancelBuild(){
        turn++;
        if(pending!=null){pending.cancel(true);pending=null;WORK.purge();}
    }
    private void destroyWeb(){
        WebView old=web;web=null;
        if(bootstrapping!=null){bootstrapping.set(false);bootstrapping=null;}
        if(old==null)return;
        old.stopLoading();
        if(old.getParent() instanceof ViewGroup)((ViewGroup)old.getParent()).removeView(old);
        old.destroy();
    }
    @Override protected void onDetachedFromWindow(){
        closed=true;cancelBuild();
        if(consent!=null)consent.dismiss();
        if(previewOptions!=null)previewOptions.dismiss();
        destroyWeb();
        super.onDetachedFromWindow();
    }
    private LinearLayout row(){
        LinearLayout row=new LinearLayout(getContext());row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8),0,dp(8),0);row.setBackgroundColor(theme.chrome);return row;
    }
    private Button button(String title,String description,Runnable action){
        Button button=new Controls.Key(getContext());button.setAllCaps(false);button.setText(title);
        button.setContentDescription(description);button.setTextSize(13);button.setMinWidth(dp(48));
        button.setPadding(dp(3),0,dp(3),0);button.setOnClickListener(view->action.run());
        select(button,false);return button;
    }
    private Button modeButton(String title,String description,Runnable action){
        Button b=button(title,description,action);
        b.setMinWidth(dp(48));b.setMinimumWidth(dp(48));
        b.setPaddingRelative(dp(11),0,dp(11),0);b.setMaxLines(1);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        return b;
    }
    private android.widget.ImageButton toolbarIcon(int icon,String description,Runnable action){
        android.widget.ImageButton b=new android.widget.ImageButton(getContext());
        b.setImageResource(icon);b.setImageTintList(android.content.res.ColorStateList.valueOf(theme.glyphInk()));
        b.setContentDescription(description);b.setTooltipText(description);
        b.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(14),dp(14),dp(14),dp(14));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(theme.line),null,AppSheet.shape(0xffffffff,dp(24))));
        b.setOnClickListener(view->action.run());
        return b;
    }
    private void modeSelection(Button b,boolean active){
        b.setSelected(active);b.setTextColor(active?theme.accent:theme.ink);
        android.graphics.drawable.Drawable pill=new android.graphics.drawable.InsetDrawable(
                AppSheet.shape(active?theme.selected:android.graphics.Color.TRANSPARENT,dp(24)),
                dp(2),dp(9),dp(2),dp(9));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(theme.line),pill,AppSheet.shape(0xffffffff,dp(24))));
        b.setPaddingRelative(dp(11),0,dp(11),0);
    }
    private void select(Button button,boolean active){
        button.setSelected(active);button.setTextColor(active?theme.accent:theme.ink);
        button.setBackground(AppSheet.shape(active?theme.selected:theme.chrome,dp(24)));
    }
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
