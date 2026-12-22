package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ComponentCallbacks2;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.graphics.pdf.PdfRenderer;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.graphics.SurfaceTexture;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.util.LruCache;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.text.NumberFormat;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import dev.fastsearch.core.FileEntry;

/** Native previews use no-follow descriptors; external opens use identity-bound grants. */
public final class FileViewerActivity extends Activity {
    private int INK = 0xFF202020, MUTED = 0xFF60656B, CHROME = 0xFFF0F1FA, ACCENT = 0xFF1A2FFB;
    private UiTheme theme;
    private FileHoldActions previewActions;
    private AppSheet activeSheet;
    private MenuDialog languageMenu, previewSelectionMenu;
    private FolderPathDialog extractFolderPicker;
    private boolean sharingArchiveEntry;
    private static final int MAX_ARCHIVE_IMAGE_BYTES = 16 * 1024 * 1024;
    private boolean readerSource, plainTextOverride;
    private CodeSyntax.Language readerLanguage;
    private int readerSize=16;
    private float playbackSpeed=1,appliedSpeed=1;
    private VideoControlsPolicy.Aspect videoAspect=VideoControlsPolicy.Aspect.FIT;
    private boolean videoTurned,videoFullscreen,mediaSystemBarsHidden;
    private int queuedSeek=-1;
    private View viewerBar,photoTools;
    private boolean mediaChromeHidden,viewerResumed,touchInProgress,hasViewerNotice;
    private final Runnable hideMediaChrome=this::hideIdleMediaChrome;
    private long mediaIdleSince;
    private LinearLayout viewerRoot;
    private int videoInsetLeft,videoInsetRight,videoInsetBottom,videoBackLeft,videoBackRight;
    private android.view.accessibility.AccessibilityManager videoAccessibility;
    private final android.view.accessibility.AccessibilityManager.AccessibilityStateChangeListener accessibilityState=enabled->videoAccessChanged();
    private final android.view.accessibility.AccessibilityManager.TouchExplorationStateChangeListener touchExploration=enabled->videoAccessChanged();
    private final Runnable applySpeedLater=this::applyPlaybackSpeed;
    private TextView videoLevel, mediaSeekPulse;
    private final Runnable hideSeekPulse=()->{if(mediaSeekPulse!=null)mediaSeekPulse.setVisibility(View.INVISIBLE);};
    private final Runnable hideLevel=()->{if(videoLevel!=null)videoLevel.setVisibility(View.GONE);};
    private android.widget.SeekBar speedSlider;
    private TextView speedReadout;
    private final VideoControlsPolicy.Gesture levelGesture=new VideoControlsPolicy.Gesture();
    private boolean levelApplied,levelStarted,levelMoved;
    private long lastMediaTap=-1;
    private float lastMediaTapX,lastMediaTapY;
    private final Runnable mediaSingleTap=()->{if(this.mediaAnchor!=null&&this.started)this.mediaAnchor.performClick();};
    private float levelBaseline;
    private int lastVolumeLevel=-1;
    static final int MAX_BITMAP_EDGE = 2048, MAX_BITMAP_PIXELS = 4 * 1024 * 1024;
    private static final int MAX_PDF_EDGE=1536;
    static final long MAX_DOCUMENT_BYTES = 128L * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor PREVIEWS = createExecutor();
    static final String EXTRA_MINIMIZED = "preview.minimized", EXTRA_REVEAL = "preview.reveal";
    private static final String EXTRA_RESTORE = "preview.restore";
    private static final String EXTRA_CLEANER_REVIEW="preview.cleanerReview",
            EXTRA_CLEANER_REVISION="preview.cleanerRevision";
    private boolean cleanerReview;
    private boolean incomingReview;
    private String cleanerRevision;
    private byte[] expectedScannerPdf;
    private static final String EXTRA_SCANNER_PDF="preview.verifiedScannerPdf";
    private static final String EXTRA_BROWSER_DOWNLOAD="preview.browserDownloadId";
    private static final String EXTRA_NAME = "preview.name", EXTRA_PATH = "preview.path", EXTRA_SIZE = "preview.size";
    private enum Kind { IMAGE, SVG, VIDEO, AUDIO, PDF, TEXT, MARKDOWN, HTML, OFFICE, EBOOK, ZIP, STREAM_ARCHIVE, SEVEN_Z, APK, DEX, OTHER }
    private static final int CACHE_BYTES=(int)Math.min(24L*1024*1024,Math.max(4L*1024*1024,Runtime.getRuntime().maxMemory()/16));
    private static final LruCache<String, PreviewData> CACHE=new LruCache<String, PreviewData>(CACHE_BYTES){
        @Override protected int sizeOf(String key,PreviewData data){return data.bytes;}
    };
    private static final java.util.LinkedHashMap<String,ViewState> VIEW_STATES=new java.util.LinkedHashMap<String,ViewState>(128,.75f,true){
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,ViewState> eldest){return size()>128;}
    };
    private static final AtomicBoolean CACHE_CALLBACKS=new AtomicBoolean();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable mediaTimeout = new MediaTimeout(this);
    private final BroadcastReceiver noisy = new NoisyReceiver(this);
    private FrameLayout stage, mediaAnchor;
    private PreviewContent previewContent;
    private TextView details, notice;
    private ZoomPreviewView image;
    private ScrollView textScroll;
    private ListView archiveList;
    private ArchiveFolderTree.Node archiveLocation;
    private String archiveFolder="";
    private final java.util.LinkedHashMap<String,int[]> archiveFolderScroll=
            new java.util.LinkedHashMap<String,int[]>(24,.75f,true){
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,int[]> eldest){return size()>24;}
    };
    private android.widget.HorizontalScrollView archiveBreadcrumb;
    private TextView archiveEmpty;
    private ImageButton archiveUp;
    private String archivePartial;
    private java.util.function.Consumer<ArchiveFolderTree.Node> archiveOpen;
    private TextureView videoTexture;
    private SurfaceView videoPlainSurface;
    private Surface videoOutput;
    private FilePreviewPlayer player;
    private MediaController controller;
    private LocalVideoSubtitles localSubtitles;
    private boolean openingBackground;
    private AudioManager audio;
    private AudioFocusRequest audioFocus;
    private boolean prepared, surfaceReady, seeking, playWhenReady = true, mediaCompleted, hasFocus, resumeAfterFocus, noisyRegistered;
    private int videoWidth, videoHeight, mediaPosition, focusGeneration;
    private Uri uri;
    private String name, path, mime;
    private long size;
    private Kind kind;
    private boolean started, destroyed;
    private int generation, page, pageCount, scrollY, archivePosition, archiveTop;
    private float zoom = 1, centerX = .5f, centerY = .5f;
    private Future<?> pending;
    private PreviewJob job;
    private PreviewResult shown;
    private String stateKey;
    private boolean restoreOnLoad=true;
    private PreviewSession session;
    private ThumbnailLoader thumbnails;
    private TextView title, filePosition;
    private ImageButton location, focusAction, moreAction;
    private View formatGuideTarget, mediaLoading;
    private SpotlightTour viewerGuide;
    static final String EXTRA_OTHER_PANE="preview.otherPane";
    private String otherPaneTarget;
    private boolean viewerTransfer,viewerTransferSeen,viewerMove;
    private final FileOperationService.Listener viewerTransferListener=this::viewerTransferStatus;
    private View viewerIdentity, navigationDock;
    private VideoAmbientProbe videoAmbient;
    private AudioTrackCard audioTrackCard;
    private int[] ambientTones;
    private MediaAmbientGlow.Edges ambientEdges,neutralAmbient;
    private final java.util.LinkedHashMap<String,MediaAmbientGlow.Edges> recentAmbient=
            new java.util.LinkedHashMap<String,MediaAmbientGlow.Edges>(8,.75f,true){
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,MediaAmbientGlow.Edges> entry){
                    return size()>8;
                }
            };
    private View ambientTop,ambientBottom;
    private android.animation.ValueAnimator presentationMotion;
    private boolean stagingPresentation;
    private final int[] normalViewerInsets=new int[4];
    private boolean focusMode;
    private Bundle minimizeResult;
    private String revealResult;
    private LinearLayout fileNavigation;
    private ImageButton previousFile, nextFile, selectFile, copyFile, moveFile, deleteSelected;
    private View navigationPlaceholder;
    private View loadingPlaceholder;
    private LinearLayout selectedStrip;
    private HorizontalScrollView selectedScroll;
    private LinearLayout selectedTray;
    private ProgressBar selectionProgress;
    private boolean selectionBusy, pasteAfterPreview, extracting;
    private final ThreadPoolExecutor actions = new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), task -> new Thread(task,"preview-file-action"),new ThreadPoolExecutor.AbortPolicy());

    public static Intent intent(Context context, Uri uri, String name, String path, long size) {
        return new Intent(context, FileViewerActivity.class).setData(uri)
                .putExtra(EXTRA_NAME, name).putExtra(EXTRA_PATH, path).putExtra(EXTRA_SIZE, size);
    }

    static Intent browserDownloadIntent(Context context,Uri uri,String name,long size,long id){
        return intent(context,uri,name,null,size).putExtra(EXTRA_BROWSER_DOWNLOAD,id);
    }

    private boolean canReadPreviewUri(Uri file){
        if(!"content".equals(file.getScheme()))return false;
        if((getPackageName()+".files").equals(file.getAuthority()))return true;
        if(!getIntent().hasExtra(EXTRA_BROWSER_DOWNLOAD))return false;
        long id=getIntent().getLongExtra(EXTRA_BROWSER_DOWNLOAD,-1);
        if(id<0)return Build.VERSION.SDK_INT>=29&&BrowserDownloadDestination.canPreview(this,file);
        android.app.DownloadManager downloads=getSystemService(android.app.DownloadManager.class);
        if(downloads==null)return false;
        try{return file.equals(downloads.getUriForDownloadedFile(id));}
        catch(RuntimeException unavailable){return false;}
    }

    static Intent scannerCopyIntent(Context context,ScanDocuments.Published copy){
        return intent(context,copy.uri,copy.name,"",copy.size).putExtra(EXTRA_CLEANER_REVIEW,true)
                .putExtra(EXTRA_SCANNER_PDF,copy.digest.clone());
    }
    static Intent cleanerIntent(Context context,FileEntry entry,String session,String identity){
        return intent(context,null,entry.name,entry.path(),entry.size).putExtra(PreviewSession.EXTRA,session)
                .putExtra(EXTRA_CLEANER_REVIEW,true).putExtra(EXTRA_CLEANER_REVISION,identity);
    }

    /** Only locally opened file metadata is returned. No URI, descriptor, View or bitmap is docked. */
    static Intent restoreIntent(Context context, Bundle state) {
        return intent(context,null,state.getString("fileName"),state.getString("filePath"),state.getLong("fileSize",-1))
                .putExtra(PreviewSession.EXTRA,state.getString(PreviewSession.EXTRA))
                .putExtra(EXTRA_RESTORE,new Bundle(state));
    }

    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2), action -> {
                    Thread thread = new Thread(action, "file-preview"); thread.setDaemon(true); return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        worker.allowCoreThreadTimeOut(true);
        return worker;
    }

    @Override public void onCreate(Bundle saved) {
        theme=UiTheme.apply(this);INK=theme.ink;MUTED=theme.muted;CHROME=theme.chrome;ACCENT=theme.accent;
        super.onCreate(saved);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        previewActions=new FileHoldActions(theme,(x,y)->null);
        if(saved==null)saved=getIntent().getBundleExtra(EXTRA_RESTORE);
        getIntent().removeExtra(EXTRA_RESTORE);
        focusMode=saved!=null&&saved.getBoolean("focusMode",false);
        readerSize=Math.max(12,Math.min(26,getSharedPreferences("ui",0).getInt("readerSize",16)));readerSource=saved!=null&&saved.getBoolean("readerSource",false);
        if(saved!=null){
            playbackSpeed=VideoControlsPolicy.rate(saved.getFloat("playbackSpeed",1))/100f;
            videoAspect=VideoControlsPolicy.Aspect.read(saved.getInt("videoAspect"));
            videoTurned=saved.getBoolean("videoTurned");videoFullscreen=saved.getBoolean("videoFullscreen");
            WindowManager.LayoutParams attributes=getWindow().getAttributes();
            attributes.screenBrightness=saved.getFloat("brightness",-1);getWindow().setAttributes(attributes);
        }
        incomingReview=ArchivePreviewSources.incoming(getIntent().getData());
        cleanerReview=getIntent().getBooleanExtra(EXTRA_CLEANER_REVIEW,false)||incomingReview;
        cleanerRevision=getIntent().getStringExtra(EXTRA_CLEANER_REVISION);
        expectedScannerPdf=getIntent().getByteArrayExtra(EXTRA_SCANNER_PDF);
        uri = getIntent().getData();
        name = getIntent().getStringExtra(EXTRA_NAME);
        path = getIntent().getStringExtra(EXTRA_PATH);
        size = getIntent().getLongExtra(EXTRA_SIZE, -1);
        session = PreviewSession.get(getIntent().getStringExtra(PreviewSession.EXTRA));
        registerCacheCallbacks(getApplicationContext());
        thumbnails = new ThumbnailLoader(this);
        if (name == null || name.isEmpty()) name = FileViewerActivity.this.getString(R.string.viewer_file);
        if (path == null) path = "";
        if (saved != null) {
            restoreOnLoad=false;
            name=saved.getString("fileName",name);path=saved.getString("filePath",path);size=saved.getLong("fileSize",size);
            String restoredUri=saved.getString("fileUri");if(restoredUri!=null)uri=Uri.parse(restoredUri);
            if(session!=null){
                int restoredPosition=saved.getInt("filePosition",session.position);
                if(restoredPosition>=0&&restoredPosition<session.entries.size()
                        &&session.entries.get(restoredPosition).pathEquals(path))session.position=restoredPosition;
                else session=null;
            }
            page = Math.max(0, saved.getInt("page", 0));
            mediaPosition = Math.max(0, saved.getInt("mediaPosition", 0));
            playWhenReady = saved.getBoolean("playing", false);
            mediaCompleted = saved.getBoolean("completed", false);
            zoom = saved.getFloat("zoom", 1); centerX = saved.getFloat("centerX", .5f); centerY = saved.getFloat("centerY", .5f);
            scrollY = Math.max(0, saved.getInt("scrollY", 0));
            archivePosition = Math.max(0, saved.getInt("archivePosition", 0)); archiveTop = saved.getInt("archiveTop", 0);
            archiveFolder=saved.getString("archiveFolder","");
            Bundle folderScroll=saved.getBundle("archiveFolderScroll");
            if(folderScroll!=null)for(String folder:folderScroll.keySet()){
                int[] mark=folderScroll.getIntArray(folder);
                if(mark!=null&&mark.length==2)archiveFolderScroll.put(folder,mark);
            }
        }
        String previewName=previewFormatName();
        mime=mimeFor(previewName);kind=kindFor(previewName,mime);
        if(saved!=null && saved.getString("readerLanguage")!=null)
            try{readerLanguage=CodeSyntax.Language.valueOf(saved.getString("readerLanguage"));}
            catch(IllegalArgumentException ignored){}
        if(cleanerReview)playWhenReady=false;
        plainTextOverride=saved!=null&&saved.getBoolean("plainTextOverride")&&canReadAsText();
        if(plainTextOverride)kind=Kind.TEXT;
        if(saved!=null&&saved.getString("formatOverride")!=null){
            formatOverride=saved.getString("formatOverride");formatChosen=true;
            mime=mimeFor(previewFormatName());kind=kindFor(previewFormatName(),mime);
        }
        if(saved!=null&&uri==null&&session==null&&!path.isEmpty()){
            session=PreviewSession.create(java.util.Collections.singletonList(new FileEntry(path,false,size,-1)),path,saved.getBoolean("fileRoot",false));
            getIntent().putExtra(PreviewSession.EXTRA,session.id);
        }
        otherPaneTarget=getIntent().getStringExtra(EXTRA_OTHER_PANE);
        buildUi();
        if(Build.VERSION.SDK_INT>=34){overrideActivityTransition(OVERRIDE_TRANSITION_OPEN,R.anim.preview_enter,0);
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE,0,R.anim.preview_exit);}
        else overridePendingTransition(R.anim.preview_enter,0);
        if(Build.VERSION.SDK_INT>=33)getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,this::handleBack);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){handleBack();}
    private void handleBack(){if(previewActions!=null&&previewActions.isOpen()){previewActions.stop();return;}if(viewerGuide!=null){stopViewerGuide();return;}if(videoFullscreen){setVideoFullscreen(false);return;}if(focusMode){setFocusMode(false);return;}if(session!=null&&!session.selected.isEmpty()){session.selected.clear();updateFileControls();return;}if(archiveLocation!=null&&archiveLocation.parent!=null){moveArchiveFolder(archiveLocation.parent);return;}finish();}
    @Override public boolean dispatchKeyEvent(KeyEvent event){int key=event.getKeyCode();
        if(event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0&&!selectionBusy&&viewerGuide==null){
            if(mediaChromeHidden&&key!=KeyEvent.KEYCODE_BACK){
                showController();
                if(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN||key==KeyEvent.KEYCODE_TAB){
                    if(controller instanceof PlaybackControls)((PlaybackControls)controller).playTarget().requestFocus();
                    else focusAction.requestFocus();
                    return true;
                }
            }
            if(key==KeyEvent.KEYCODE_ESCAPE&&videoFullscreen){setVideoFullscreen(false);return true;}
            if(isVideoFullscreen()&&controller instanceof PlaybackControls&&!controller.isShowing()
                    &&(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN||key==KeyEvent.KEYCODE_TAB)){
                showController();((PlaybackControls)controller).playTarget().requestFocus();return true;
            }
            if(key==KeyEvent.KEYCODE_ESCAPE&&focusMode){setFocusMode(false);return true;}
            if(event.isAltPressed()&&(key==KeyEvent.KEYCODE_DPAD_LEFT||key==KeyEvent.KEYCODE_DPAD_RIGHT)){
                navigate(key==KeyEvent.KEYCODE_DPAD_LEFT?-1:1);return session!=null&&session.entries.size()>1;
            }
        }
        if(event.getAction()==KeyEvent.ACTION_UP)scheduleMediaAutoHide();
        if(controller!=null&&(key==KeyEvent.KEYCODE_HEADSETHOOK||key==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||key==KeyEvent.KEYCODE_SPACE
                ||key==KeyEvent.KEYCODE_MEDIA_PLAY||key==KeyEvent.KEYCODE_MEDIA_STOP||key==KeyEvent.KEYCODE_MEDIA_PAUSE))return controller.dispatchKeyEvent(event);
        return super.dispatchKeyEvent(event);}
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        PanelPlace.touched(event);
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            touchInProgress=true;
            ui.removeCallbacks(hideMediaChrome);
        }
        try{return super.dispatchTouchEvent(event);}
        finally{
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                touchInProgress=false;
                scheduleMediaAutoHide();
            }
        }
    }
    private static void registerCacheCallbacks(Context context){
        if(!CACHE_CALLBACKS.compareAndSet(false,true))return;
        context.registerComponentCallbacks(new ComponentCallbacks2(){
            @Override public void onConfigurationChanged(Configuration configuration){}
            @Override public void onLowMemory(){CACHE.evictAll();synchronized(VIEW_STATES){VIEW_STATES.clear();}}
            @Override public void onTrimMemory(int level){if(level>=TRIM_MEMORY_BACKGROUND||level==TRIM_MEMORY_RUNNING_CRITICAL)CACHE.evictAll();
                else if(level==TRIM_MEMORY_RUNNING_LOW)CACHE.trimToSize(CACHE_BYTES/2);}
        });
    }

    @Override protected void onStart() {
        super.onStart(); started = true;thumbnails.resume();FileOperationService.addListener(viewerTransferListener);
        videoAccessibility=getSystemService(android.view.accessibility.AccessibilityManager.class);
        if(videoAccessibility!=null){
            videoAccessibility.addAccessibilityStateChangeListener(accessibilityState);
            videoAccessibility.addTouchExplorationStateChangeListener(touchExploration);
        }
        {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(noisy, filter);
            noisyRegistered = true;
        }
        load();
    }

    @Override protected void onStop() {
        stopPresentation();
        if(languageMenu!=null)languageMenu.dismiss();
        if(previewActions!=null)previewActions.stop();
        FileOperationService.removeListener(viewerTransferListener);stopViewerGuide();thumbnails.pause();
        if(activeSheet!=null&&!sharingArchiveEntry){activeSheet.dismiss();activeSheet=null;}
        rememberFile(); started = false; cancelLoad(); releaseMedia(); clearShown();
        if(videoAccessibility!=null){
            videoAccessibility.removeAccessibilityStateChangeListener(accessibilityState);
            videoAccessibility.removeTouchExplorationStateChangeListener(touchExploration);videoAccessibility=null;
        }
        ((PreviewStage)stage).reset();navigationPlaceholder=loadingPlaceholder=null;stage.removeAllViews();previewContent=null; image = null; textScroll = null; resetArchiveNavigation(); mediaAnchor = null; videoTexture = null;
        if (noisyRegistered) { unregisterReceiver(noisy); noisyRegistered = false; }
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        viewerResumed=true;
        sharingArchiveEntry = false;
        showController();
    }

    @Override protected void onPause(){
        viewerResumed=false;
        touchInProgress=false;
        ui.removeCallbacks(hideMediaChrome);
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus){
        super.onWindowFocusChanged(hasFocus);
        if(hasFocus)showController();
        else{touchInProgress=false;ui.removeCallbacks(hideMediaChrome);}
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        if(localSubtitles!=null&&localSubtitles.onActivityResult(request,result,data))return;
        super.onActivityResult(request,result,data);
    }

    @Override protected void onDestroy() {
        if(localSubtitles!=null){localSubtitles.close();localSubtitles=null;}
        if(previewSelectionMenu!=null)previewSelectionMenu.dismiss();
        if(previewActions!=null)previewActions.stop();
        stopViewerGuide();
        if (activeSheet != null) activeSheet.dismiss();
        destroyed = true; cancelLoad(); releaseMedia(); clearShown(); ui.removeCallbacksAndMessages(null);
        actions.shutdownNow();thumbnails.close();stage.animate().cancel();
        if(isFinishing())ArchivePreviewSources.release(uri);
        if(session!=null&&isFinishing()&&minimizeResult==null){String id=session.id;MAIN.postDelayed(()->PreviewSession.release(id),60_000);}
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        captureViewerState(out);
        out.putString("fileUri",uri==null?null:uri.toString());
        super.onSaveInstanceState(out);
    }
    private void captureViewerState(Bundle out) {
        rememberView(); snapshotMedia();
        out.putString("fileName",name);out.putString("filePath",path);out.putLong("fileSize",size);
        out.putBoolean("focusMode",focusMode);
        out.putBoolean("plainTextOverride",plainTextOverride);out.putString("formatOverride",formatOverride);
        if(readerLanguage!=null)out.putString("readerLanguage",readerLanguage.name());
        out.putBoolean("fileRoot",session!=null&&session.root);
        if(session!=null)out.putInt("filePosition",session.position);
        out.putFloat("playbackSpeed",playbackSpeed);out.putFloat("brightness",getWindow().getAttributes().screenBrightness);out.putBoolean("readerSource",readerSource);out.putInt("page", page); out.putInt("mediaPosition", mediaPosition); out.putBoolean("playing", playWhenReady);
        out.putBoolean("completed", mediaCompleted);
        out.putInt("videoAspect",videoAspect.ordinal());out.putBoolean("videoTurned",videoTurned);
        out.putBoolean("videoFullscreen",videoFullscreen);
        out.putFloat("zoom", zoom); out.putFloat("centerX", centerX); out.putFloat("centerY", centerY);
        out.putInt("scrollY", scrollY); out.putInt("archivePosition", archivePosition); out.putInt("archiveTop", archiveTop);
        if(!archiveFolder.isEmpty())out.putString("archiveFolder",archiveFolder);
        if(!archiveFolderScroll.isEmpty()){
            Bundle marks=new Bundle();
            for(java.util.Map.Entry<String,int[]> entry:archiveFolderScroll.entrySet())marks.putIntArray(entry.getKey(),entry.getValue());
            out.putBundle("archiveFolderScroll",marks);
        }
    }

    private void buildUi() {
        theme.bars(this);
        getWindow().setStatusBarColor(theme.surface);
        LinearLayout root = new LinearLayout(this);viewerRoot=root;root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            videoInsetLeft=insets.getSystemWindowInsetLeft();videoInsetRight=insets.getSystemWindowInsetRight();
            videoInsetBottom=insets.getSystemWindowInsetBottom();
            if(Build.VERSION.SDK_INT>=30){
                android.graphics.Insets safe=insets.getInsets(android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.displayCutout());
                videoInsetLeft=Math.max(videoInsetLeft,safe.left);videoInsetRight=Math.max(videoInsetRight,safe.right);
                videoInsetBottom=Math.max(videoInsetBottom,safe.bottom);
            }
            if(Build.VERSION.SDK_INT>=29){
                android.graphics.Insets edge=insets.getSystemGestureInsets();videoBackLeft=edge.left;videoBackRight=edge.right;
            }
            if(Build.VERSION.SDK_INT>=30){
                android.graphics.Insets resting=insets.getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.displayCutout());
                normalViewerInsets[0]=resting.left;normalViewerInsets[1]=resting.top;
                normalViewerInsets[2]=resting.right;normalViewerInsets[3]=resting.bottom;
            }else if(!isVideoFullscreen()&&!mediaChromeHidden){
                normalViewerInsets[0]=insets.getSystemWindowInsetLeft();normalViewerInsets[1]=insets.getSystemWindowInsetTop();
                normalViewerInsets[2]=insets.getSystemWindowInsetRight();normalViewerInsets[3]=insets.getSystemWindowInsetBottom();
            }
            if(presentationMotion==null&&!stagingPresentation){
                if(isVideoFullscreen()||mediaChromeHidden)view.setPadding(0,0,0,0);
                else view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            }
            updateVideoControlInsets();
            return insets.consumeSystemWindowInsets();
        });
        setContentView(root);
        LinearLayout bar=row();viewerBar=bar;ambientTop=bar;bar.setPadding(dp(4),dp(2),dp(4),dp(2));bar.setMinimumHeight(dp(52));
        ImageButton back=actionIcon(R.drawable.ic_back,incomingReview?FileViewerActivity.this.getString(R.string.viewer_back_to_shared_file):cleanerReview?FileViewerActivity.this.getString(R.string.viewer_back_to_review):FileViewerActivity.this.getString(R.string.viewer_back_to_files),View.NO_ID);
        back.setOnClickListener(view -> handleBack()); bar.addView(back);
        LinearLayout identity = new LinearLayout(this); viewerIdentity=identity;identity.setOrientation(LinearLayout.VERTICAL);
        identity.setPadding(dp(4),dp(2),dp(4),dp(2));
        title=text(name,15,INK);title.setTypeface(getResources().getFont(R.font.inter_semibold));
        title.setSingleLine(true);title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setOnLongClickListener(view->{selectCurrent();return true;});
        identity.addView(title);
        details=text(metadata(),11,MUTED);details.setSingleLine(true);details.setEllipsize(TextUtils.TruncateAt.END);
        filePosition=text("",11,MUTED);filePosition.setSingleLine(true);filePosition.setPaddingRelative(0,0,dp(8),0);
        LinearLayout facts=row();facts.addView(filePosition);facts.addView(details,new LinearLayout.LayoutParams(0,-2,1));
        identity.addView(facts); bar.addView(identity,new LinearLayout.LayoutParams(0,-2,1));
        location=actionIcon(R.drawable.ic_folder,FileViewerActivity.this.getString(R.string.viewer_show_full_path),R.id.preview_path);
        location.setTooltipText(FileViewerActivity.this.getString(R.string.viewer_file_location));location.setOnClickListener(view->showPath());
        bar.addView(location);
        focusAction=actionIcon(R.drawable.ic_preview_focus,FileViewerActivity.this.getString(R.string.viewer_enter_focus_mode),R.id.preview_focus);
        focusAction.setOnClickListener(view->setFocusMode(!focusMode));
        moreAction=actionIcon(R.drawable.ic_more_vertical,FileViewerActivity.this.getString(R.string.viewer_more_file_actions),View.NO_ID);
        moreAction.setOnClickListener(view->showFileActions(view));bar.addView(moreAction);bar.addView(focusAction);
        root.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        notice=text("",12,MUTED);notice.setPadding(dp(12),dp(6),dp(12),dp(6));
        notice.setBackgroundColor(CHROME);notice.setVisibility(View.GONE);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(notice,new LinearLayout.LayoutParams(-1,-2));
        FrameLayout viewport=new FrameLayout(this);
        stage = new PreviewStage();stage.setId(R.id.preview_stage);stage.setBackgroundColor(stageColor(kind));viewport.addView(stage,new FrameLayout.LayoutParams(-1,-1));
        root.addView(viewport,new LinearLayout.LayoutParams(-1,0,1));
        selectionProgress=WaveBar.create(this);selectionProgress.setIndeterminate(true);selectionProgress.setVisibility(View.GONE);
        root.addView(selectionProgress,new LinearLayout.LayoutParams(-1,dp(6)));
        selectedScroll=new HorizontalScrollView(this);selectedScroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->thumbnails.viewportChanged());selectedScroll.setHorizontalScrollBarEnabled(false);selectedScroll.setBackgroundColor(CHROME);
        selectedStrip=row();selectedStrip.setPadding(dp(6),0,dp(6),0);selectedScroll.addView(selectedStrip);
        selectedTray=row();selectedTray.setBackgroundColor(CHROME);
        selectedTray.addView(selectedScroll,new LinearLayout.LayoutParams(0,dp(48),1));
        deleteSelected=actionIcon(R.drawable.ic_delete,FileViewerActivity.this.getString(R.string.viewer_delete_selected_files),R.id.preview_delete_selected);
        deleteSelected.setOnClickListener(view->deleteSelectedFiles());
        selectedTray.addView(deleteSelected,new LinearLayout.LayoutParams(dp(48),dp(48)));
        root.addView(selectedTray,new LinearLayout.LayoutParams(-1,dp(48)));
        fileNavigation=row();fileNavigation.setGravity(Gravity.CENTER_VERTICAL);fileNavigation.setPadding(dp(4),dp(2),dp(4),dp(2));
        previousFile=actionIcon(R.drawable.ic_viewer_previous,FileViewerActivity.this.getString(R.string.viewer_previous_file),R.id.preview_previous);
        previousFile.setOnClickListener(view->navigate(-1));fileNavigation.addView(previousFile);
        neighborScroll=new HorizontalScrollView(this);neighborScroll.setHorizontalScrollBarEnabled(false);
        neighborScroll.setHorizontalFadingEdgeEnabled(true);neighborScroll.setFadingEdgeLength(dp(16));
        neighborScroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->thumbnails.viewportChanged());
        neighbors=row();neighbors.setGravity(Gravity.CENTER_VERTICAL);neighborScroll.addView(neighbors);
        fileNavigation.addView(neighborScroll,new LinearLayout.LayoutParams(0,dp(56),1));
        nextFile=actionIcon(R.drawable.ic_viewer_next,FileViewerActivity.this.getString(R.string.viewer_next_file),R.id.preview_next);
        nextFile.setOnClickListener(view->navigate(1));fileNavigation.addView(nextFile);
        LinearLayout navigation=row();navigation.setPadding(dp(6),0,dp(6),dp(4));
        ImageButton share=actionIcon(R.drawable.ic_share,getString(R.string.menu_share),View.NO_ID);share.setOnClickListener(view->sendCurrentFile(true));
        dockItem(navigation,share,R.string.menu_share);
        editFile=actionIcon(R.drawable.ic_edit_text,getString(R.string.viewer_dock_edit),View.NO_ID);
        editSlot=dockItem(navigation,editFile,R.string.viewer_dock_edit);
        selectFile=actionIcon(R.drawable.ic_select,FileViewerActivity.this.getString(R.string.viewer_select_file),R.id.preview_select);selectFile.setOnClickListener(view->toggleCurrent());
        dockItem(navigation,selectFile,R.string.explorer_select);
        ImageButton info=actionIcon(R.drawable.ic_document,getString(R.string.menu_properties),View.NO_ID);info.setOnClickListener(view->showProperties());
        dockItem(navigation,info,R.string.viewer_dock_info);
        deleteFile=actionIcon(R.drawable.ic_delete,getString(R.string.menu_delete),View.NO_ID);deleteFile.setOnClickListener(view->deleteCurrent());
        deleteFile.setImageTintList(ColorStateList.valueOf(theme.dark?0xFFFFA5A5:0xFF9C2424));
        dockItem(navigation,deleteFile,R.string.menu_delete);
        copyFile=actionIcon(R.drawable.ic_copy,FileViewerActivity.this.getString(R.string.viewer_copy_files),R.id.preview_copy);copyFile.setOnClickListener(view->prepareClipboard(false));
        moveFile=actionIcon(R.drawable.ic_cut,FileViewerActivity.this.getString(R.string.viewer_move_files),R.id.preview_move);moveFile.setOnClickListener(view->prepareClipboard(true));
        selectedTray.addView(copyFile,1,new LinearLayout.LayoutParams(dp(48),dp(48)));
        selectedTray.addView(moveFile,2,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout bottom=new LinearLayout(this);bottom.setOrientation(LinearLayout.VERTICAL);navigationDock=bottom;ambientBottom=bottom;
        bottom.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
        bottom.addView(fileNavigation,new LinearLayout.LayoutParams(-1,-2));
        bottom.addView(navigation,new LinearLayout.LayoutParams(-1,-2));root.addView(bottom);
        updateFileControls();setFocusMode(focusMode);
    }

    private LinearLayout neighbors,editSlot;
    private HorizontalScrollView neighborScroll;
    private ImageButton editFile,deleteFile;
    private Runnable photoEditor;

    /** An icon with its name below; the whole cell is the button. */
    private LinearLayout dockItem(LinearLayout dock,ImageButton button,int label){
        LinearLayout cell=new LinearLayout(this);cell.setOrientation(LinearLayout.VERTICAL);cell.setGravity(Gravity.CENTER_HORIZONTAL);
        button.setPadding(dp(8),dp(10),dp(8),dp(4));
        cell.addView(button,new LinearLayout.LayoutParams(dp(48),dp(38)));
        TextView name=text(getString(label),11,MUTED);name.setGravity(Gravity.CENTER);name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);name.setPadding(dp(2),0,dp(2),dp(6));
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.addView(name,new LinearLayout.LayoutParams(-1,-2));
        cell.setOnClickListener(view->button.performClick());
        cell.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.setFocusable(false);
        dock.addView(cell,new LinearLayout.LayoutParams(0,-2,1));
        return cell;
    }

    /** The one change this file is most likely opened for, when there is one. */
    private void updateEditAction(){
        if(editFile==null)return;
        int label=0,icon=R.drawable.ic_edit_text;Runnable action=null;
        FileEntry entry=currentEntry();
        boolean readable=shown!=null&&shown.identity!=null&&(uri!=null||session!=null&&path.startsWith("/")&&entry.pathEquals(path));
        if(!cleanerReview&&photoEditor!=null){label=R.string.viewer_dock_edit;icon=R.drawable.ic_viewer_photo_edit;action=photoEditor;}
        else if(canEditMedia()){label=R.string.viewer_dock_trim;icon=R.drawable.ic_cut;action=this::editMedia;}
        else if(canInstallApk()){label=R.string.viewer_dock_install;icon=R.drawable.ic_app;action=this::installApk;}
        else if(canExtract()){label=R.string.viewer_dock_extract;icon=R.drawable.ic_archive;action=this::chooseExtraction;}
        else if(!cleanerReview&&readable&&!shown.transportStream&&TextEditorActivity.supports(uri,name)){
            label=R.string.viewer_dock_edit;
            action=()->{if(shown!=null&&shown.identity!=null)
                startActivity(TextEditorActivity.intent(this,uri,name,path,session!=null&&session.root,shown.identity));};
        }
        editSlot.setVisibility(action==null?View.GONE:View.VISIBLE);
        if(action==null)return;
        Runnable chosen=action;
        editFile.setImageResource(icon);editFile.setContentDescription(getString(label));editFile.setTooltipText(getString(label));
        ((TextView)editSlot.getChildAt(1)).setText(label);
        editFile.setOnClickListener(view->chosen.run());
    }

    /** The files around this one, so the next one can be picked and not only stepped to. */
    private void updateNeighbors(){
        neighbors.removeAllViews();
        if(session==null||session.entries.size()<2)return;
        int from=Math.max(0,session.position-15),to=Math.min(session.entries.size(),session.position+16);
        View current=null;
        for(int i=from;i<to;i++){
            final int at=i;FileEntry entry=session.entries.get(i);
            boolean here=i==session.position,chosen=session.selected.containsKey(entry.path());
            ImageView mini=new ImageView(this);mini.setScaleType(ImageView.ScaleType.CENTER_CROP);
            mini.setBackground(AppSheet.shape(theme.container,dp(10)));mini.setClipToOutline(true);
            mini.setContentDescription(entry.name);
            FrameLayout cell=new FrameLayout(this);
            FrameLayout.LayoutParams inner=new FrameLayout.LayoutParams(-1,-1);
            int edge=dp(here?3:1);inner.setMargins(edge,edge,edge,edge);
            cell.addView(mini,inner);
            if(here||chosen){
                GradientDrawable ring=AppSheet.shape(Color.TRANSPARENT,dp(12));ring.setStroke(dp(2),here?ACCENT:theme.muted);
                cell.setForeground(ring);
            }
            cell.setAlpha(here||chosen?1f:.72f);
            thumbnails.bind(mini,entry,dp(44),session.root);
            mini.setOnClickListener(view->{if(at!=session.position)navigateTo(at);});
            LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(dp(here?50:42),dp(here?50:42));
            place.setMargins(dp(2),0,dp(2),0);neighbors.addView(cell,place);
            if(here)current=cell;
        }
        View center=current;
        if(center!=null)neighborScroll.post(()->{
            neighborScroll.scrollTo(center.getLeft()+center.getWidth()/2-neighborScroll.getWidth()/2,0);thumbnails.viewportChanged();
        });
    }

    private void setFocusMode(boolean enabled){
        if(enabled!=focusMode&&(isVisualMedia()||kind==Kind.AUDIO))
            changePresentation(()->applyFocusMode(enabled));
        else applyFocusMode(enabled);
    }
    private void applyFocusMode(boolean enabled){
        focusMode=enabled;
        viewerIdentity.setVisibility(enabled?View.INVISIBLE:View.VISIBLE);
        location.setVisibility(enabled?View.GONE:View.VISIBLE);
        syncViewerChrome();scheduleMediaAutoHide();
        focusAction.setImageResource(enabled?R.drawable.ic_preview_exit_focus:R.drawable.ic_preview_focus);
        String action=enabled?FileViewerActivity.this.getString(R.string.viewer_exit_focus_mode):FileViewerActivity.this.getString(R.string.viewer_enter_focus_mode);
        focusAction.setContentDescription(action);focusAction.setTooltipText(action);focusAction.setSelected(enabled);
    }
    private boolean canReturnFile(){return !cleanerReview&&session!=null&&!session.entries.isEmpty()&&path.startsWith("/")&&!selectionBusy;}
    private void minimize(){
        if(!canReturnFile())return;
        Bundle state=new Bundle();captureViewerState(state);
        state.putString(PreviewSession.EXTRA,session.id);
        // A minimized player must not start audio while the user is browsing or restoring it.
        state.putBoolean("playing",false);state.putBoolean("videoFullscreen",false);
        minimizeResult=state;finish();
    }

    private void revealFile(){
        if(!canReturnFile())return;
        revealResult=path;finish();
    }

    private ImageButton actionIcon(int resource,String label,int id){ImageButton button=new ImageButton(this,null,0);button.setId(id);button.setImageResource(resource);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(INK));button.setContentDescription(label);button.setTooltipText(label);
        button.setBackground(controlBackground(Color.TRANSPARENT,12));button.setPadding(dp(14),dp(14),dp(14),dp(14));
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));return button;}
    private View viewerRule(){View view=new View(this);view.setBackgroundColor(theme.line);return view;}
    private GradientDrawable panel(int color,int radius) {
        GradientDrawable background=AppSheet.shape(color,dp(radius)); background.setStroke(dp(1),theme.line);return background;
    }
    private RippleDrawable controlBackground(int fill,int radius) {
        return new RippleDrawable(ColorStateList.valueOf(theme.line),AppSheet.shape(fill,dp(radius)),AppSheet.shape(Color.WHITE,dp(radius)));
    }
    private boolean canEditMedia(){
        return !cleanerReview&&session!=null&&!session.root&&uri==null&&shown!=null&&shown.identity!=null
                &&(kind==Kind.AUDIO||kind==Kind.VIDEO)&&MediaLosslessTrim.supportsPath(path);
    }
    private void editMedia(){
        if(!canEditMedia())return;
        playWhenReady=false;pausePlayer();if(controller!=null)controller.hide();
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=MediaEditSheet.open(this,actions,path,shown.identity,mediaPosition);
    }
    private void appendVideo(){
        if(!canEditMedia()||kind!=Kind.VIDEO||!MediaClipAppend.supports(path))return;
        playWhenReady=false;pausePlayer();if(controller!=null)controller.hide();
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=MediaAppendSheet.open(this,actions,path,shown.identity);
    }
    private void joinAudio(){
        if(!canEditMedia()||kind!=Kind.AUDIO||!AudioClipJoin.supports(path))return;
        playWhenReady=false;pausePlayer();if(controller!=null)controller.hide();
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=AudioJoinSheet.open(this,actions,path,shown.identity);
    }
    private void editSoundtrack(){
        if(!canExtractAudio())return;
        playWhenReady=false;pausePlayer();if(controller!=null)controller.hide();
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=VideoSoundtrackSheet.open(this,actions,path,shown.identity);
    }
    private boolean canExtractAudio(){
        return canEditMedia()&&kind==Kind.VIDEO&&MediaLosslessTrim.supportsVideoAudioCopy(path);
    }
    private void extractAudio(){
        if(!canExtractAudio())return;
        playWhenReady=false;pausePlayer();if(controller!=null)controller.hide();
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=MediaEditSheet.openAudioCopy(this,actions,path,shown.identity);
    }
    private boolean canExportPdfTable(){
        return android.os.Build.VERSION.SDK_INT>=35&&kind==Kind.PDF&&!cleanerReview&&uri==null&&shown!=null
                &&shown.identity!=null&&session!=null&&!session.root&&currentEntry().pathEquals(path);
    }
    private boolean canDraftStudyExcerpt(){
        return !incomingReview&&!cleanerReview&&uri==null&&session!=null&&!session.root
                &&(kind==Kind.TEXT||kind==Kind.MARKDOWN)&&shown!=null&&shown.text!=null
                &&!shown.text.text.trim().isEmpty();
    }
    private void reopenFileActions(View anchor,String originalPath){
        stage.post(()->{if(started&&!isFinishing()&&anchor.isShown()&&path.equals(originalPath))showFileActions(anchor);});
    }
    private void showFileActions(View anchor) {
        android.view.Menu menu=theme.popup(this,anchor).getMenu();
        if(cleanerReview){
            menu.add("Properties");
            if(isVisualMedia())menu.add(ViewerAutoHideSettings.TITLE);
            previewActions.begin(new FileHoldActions.Target(anchor,currentEntry(),false,false,menu,label->{
                if(ViewerAutoHideSettings.TITLE.equals(label))chooseMediaAutoHide().setOnCancelListener(d->reopenFileActions(anchor,path));
                else {showProperties();if(activeSheet!=null)activeSheet.setParentOnBack(()->reopenFileActions(anchor,path));}
            }));
            return;
        }
        boolean toPane=availablePeerTarget(),hasPath=!path.isEmpty();
        menu.add(0,3,0,"Share file");
        menu.add(0,R.id.preview_copy,1,toPane?"Copy to other pane":"Copy file").setEnabled(hasPath&&!selectionBusy&&!viewerTransfer);
        menu.add(0,R.id.preview_move,2,toPane?"Move to other pane":"Move file").setEnabled(hasPath&&!selectionBusy&&!viewerTransfer);
        menu.add(0,5,3,"Properties");
        if(canExportPdfTable())menu.add(0,R.id.pdf_export_xlsx,3,PdfWorkbookActivity.LABEL).setIcon(R.drawable.ic_document);
        if(canEditMedia())menu.add(0,R.id.preview_edit_media,3,MediaEditSheet.LABEL).setIcon(R.drawable.ic_cut);
        if(canEditMedia()&&kind==Kind.VIDEO&&MediaClipAppend.supports(path))
            menu.add(0,R.id.preview_append_video,3,MediaAppendSheet.LABEL);
        if(canEditMedia()&&kind==Kind.AUDIO&&AudioClipJoin.supports(path))
            menu.add(0,R.id.preview_join_audio,3,AudioJoinSheet.LABEL).setIcon(R.drawable.ic_audio);
        if(canExtractAudio()){
            menu.add(0,R.id.preview_extract_audio,3,MediaEditSheet.AUDIO_COPY_LABEL).setIcon(R.drawable.ic_audio);
            menu.add(0,R.id.preview_soundtrack,3,VideoSoundtrackSheet.LABEL).setIcon(R.drawable.ic_audio);
        }
        if(ArchiveIntegrity.supports(name))
            menu.add(0,ArchiveIntegrity.MENU_ID,4,"Test archive integrity").setEnabled(uri!=null||session!=null);
        menu.add(0,R.id.preview_reveal,4,"Show in Anything Files").setVisible(session!=null).setEnabled(canReturnFile());
        menu.add(0,1,5,"Open in another app").setVisible(kind!=Kind.OFFICE||shown==null||shown.office==null)
                .setEnabled(uri!=null||session!=null);
        menu.add(0,21,5,getString(R.string.viewer_view_as)).setIcon(R.drawable.ic_type_code).setEnabled(uri!=null||session!=null);
        menu.add(0,R.id.preview_minimize,6,"Minimize preview").setVisible(session!=null).setEnabled(canReturnFile());
        menu.add(0,2,7,"Rename").setEnabled(hasPath&&!selectionBusy&&!viewerTransfer);
        menu.add(0,R.id.preview_delete,8,"Delete file").setEnabled(hasPath&&!selectionBusy&&!viewerTransfer);
        if(session!=null&&!session.selected.isEmpty())
            menu.add(0,R.id.preview_delete_selected,9,"Delete selected").setEnabled(canDeleteSelected());
        menu.add(0,R.id.preview_paste,9,"Paste into folder").setVisible(FileClipboard.count(this)>0);
        menu.add(0,4,10,"Viewer guide");
        if(isVisualMedia())menu.add(0,R.id.viewer_autohide,10,ViewerAutoHideSettings.TITLE);
        FileEntry entry=currentEntry();
        boolean localHex=session!=null&&!entry.directory&&path.startsWith("/")&&entry.pathEquals(path);
        String toolReview=uri==null&&!incomingReview&&localHex&&shown!=null&&shown.identity!=null
                ?ConnectedToolRoutes.offer(this,entry):null;
        if(toolReview!=null)menu.add(0,R.id.preview_open_tool,11,toolReview).setIcon(R.drawable.ic_document);
        if(localHex)menu.add(0,R.id.preview_hex,11,HexInspectionSheet.LABEL);
        if(localHex&&canDraftStudyExcerpt())
            menu.add(0,R.id.preview_study_excerpt,11,"Make a study card");
        if(kind==Kind.AUDIO&&shown!=null&&shown.identity!=null&&(uri!=null||localHex)
                &&PcmWavEditorActivity.supports(uri,name))
            menu.add(0,R.id.edit_pcm_wav,12,"Edit PCM WAV").setIcon(R.drawable.ic_audio);
        if(shown!=null&&shown.identity!=null&&(uri!=null||localHex)
                &&TextEditorActivity.supports(uri,name)&&!shown.transportStream)
            menu.add(0,R.id.edit_text,12,"Edit text").setIcon(R.drawable.ic_edit_text);
        previewActions.begin(new FileHoldActions.Target(anchor,entry,false,false,menu,label->{
            AppSheet prior=activeSheet;
            int itemId=0;
            for(int i=0;i<menu.size();i++){android.view.MenuItem item=menu.getItem(i);
                if(item.isEnabled()&&item.isVisible()&&label.contentEquals(item.getTitle())){itemId=item.getItemId();break;}}
            if(itemId==1)openExternal();
            else if(itemId==21)showViewAs();
            else if(itemId==2)renameCurrent();
            else if(itemId==R.id.preview_reveal)revealFile();
            else if(itemId==R.id.preview_minimize)minimize();
            else if(itemId==R.id.preview_delete)deleteCurrent();
            else if(itemId==R.id.preview_delete_selected)deleteSelectedFiles();
            else if(itemId==3)sendCurrentFile(true);
            else if(itemId==R.id.preview_edit_media)editMedia();
            else if(itemId==R.id.preview_append_video)appendVideo();
            else if(itemId==R.id.preview_join_audio)joinAudio();
            else if(itemId==R.id.preview_extract_audio)extractAudio();
            else if(itemId==R.id.preview_soundtrack)editSoundtrack();
            else if(itemId==4)stage.post(this::showViewerGuide);
            else if(itemId==R.id.viewer_autohide)chooseMediaAutoHide().setOnCancelListener(d->reopenFileActions(anchor,entry.path()));
            else if(itemId==5)showProperties();
            else if(itemId==R.id.pdf_export_xlsx&&canExportPdfTable())
                startActivity(PdfWorkbookActivity.intent(this,path,shown.identity,page));
            else if(itemId==ArchiveIntegrity.MENU_ID)testArchiveIntegrity();
            else if(itemId==R.id.preview_hex&&localHex)showHex(entry);
            else if(itemId==R.id.preview_open_tool&&toolReview!=null&&shown!=null&&shown.identity!=null&&entry.pathEquals(path)){
                Intent review=ConnectedToolRoutes.preview(this,entry,shown.identity,toolReview);
                if(review!=null)startActivity(review);
            }
            else if(itemId==R.id.preview_study_excerpt&&localHex&&canDraftStudyExcerpt()){
                String excerpt=StudyExcerpt.fromPreview(shown.text.text);
                if(excerpt.isEmpty())return;
                new AlertDialog.Builder(this).setTitle(FileViewerActivity.this.getString(R.string.viewer_use_a_local_text_excerpt))
                        .setMessage(FileViewerActivity.this.getString(R.string.viewer_the_first_part_of_this_text_will_open))
                        .setNegativeButton(FileViewerActivity.this.getString(R.string.viewer_cancel),null).setPositiveButton(FileViewerActivity.this.getString(R.string.viewer_open_study),(d,which)->{
                            if(canDraftStudyExcerpt()){
                                Intent draft=StudyExcerpt.prepare(this,excerpt);
                                if(draft!=null)startActivity(draft);
                            }
                        }).show();
            }
            else if(itemId==R.id.edit_pcm_wav&&shown!=null&&shown.identity!=null&&(uri!=null||entry.pathEquals(path)))
                startActivity(PcmWavEditorActivity.request(this,uri,name,path,session!=null&&session.root,shown.identity));
            else if(itemId==R.id.edit_text&&shown!=null&&shown.identity!=null&&(uri!=null||entry.pathEquals(path)))
                startActivity(TextEditorActivity.intent(this,uri,name,path,session!=null&&session.root,shown.identity));
            else if(itemId==R.id.preview_copy)fileMenuTransfer(false);
            else if(itemId==R.id.preview_move)fileMenuTransfer(true);
            else if(itemId==R.id.preview_paste){pasteAfterPreview=true;finish();}
            if(activeSheet!=null&&activeSheet!=prior&&activeSheet.isShowing())
                activeSheet.setParentOnBack(()->reopenFileActions(anchor,entry.path()));
        }));
    }
    private void showHex(FileEntry entry){
        if(!entry.pathEquals(path))return;
        if(activeSheet!=null)activeSheet.dismiss();
        HexInspectionSheet inspect=new HexInspectionSheet(this,entry,actions,closed->{if(activeSheet==closed)activeSheet=null;});
        activeSheet=inspect.dialog();inspect.show();
    }
    private void testArchiveIntegrity(){
        if(!ArchiveIntegrity.supports(name)||uri==null&&session==null)return;
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=ArchiveIntegrityDialog.open(this,actions,uri,path,session!=null&&session.root,
                shown==null?null:shown.identity,name,sheet->{if(activeSheet==sheet)activeSheet=null;});
    }
    private void showProperties(){
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=FileProperties.show(this,currentEntry(),path);
    }
    private boolean availablePeerTarget(){
        if(otherPaneTarget==null||!canReturnFile()||"/".equals(otherPaneTarget))return false;
        return !otherPaneTarget.equals(new java.io.File(path).getParent());
    }
    private void fileMenuTransfer(boolean move){
        if(selectionBusy||viewerTransfer)return;
        if(!availablePeerTarget()){prepareClipboard(move,true);return;}
        FileEntry entry=currentEntry();String target=otherPaneTarget;boolean useRoot=session.root;
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,move?FileViewerActivity.this.getString(R.string.viewer_move_to_other_pane):FileViewerActivity.this.getString(R.string.viewer_copy_to_other_pane));activeSheet=sheet;
        sheet.content.addView(sheet.text(FileViewerActivity.this.getString(R.string.viewer_destination_existing_files_won_t_be_replaced, entry.name, target),14,INK));
        sheet.action(FileViewerActivity.this.getString(R.string.viewer_cancel),false,false,null);
        sheet.action(move?FileViewerActivity.this.getString(R.string.viewer_move_here):FileViewerActivity.this.getString(R.string.viewer_copy_here),true,false,()->performPeerTransfer(entry,target,move,useRoot));sheet.show();
    }
    private void performPeerTransfer(FileEntry entry,String target,boolean move,boolean useRoot){
        if(selectionBusy||viewerTransfer||FileOperationService.getState().running)return;
        selectionBusy=true;updateFileControls();Context context=getApplicationContext();
        try{actions.execute(()->{
            try{
                FileClipboard.Snapshot snapshot=FileClipboard.capture(context,java.util.Collections.singletonList(entry),move,useRoot);
                ui.post(()->{
                    selectionBusy=false;
                    if(destroyed||isFinishing()||!started)return;
                    viewerTransfer=true;viewerTransferSeen=false;viewerMove=move;updateFileControls();
                    try{FileOperationService.transfer(this,target,snapshot);}
                    catch(Exception failure){viewerTransfer=false;updateFileControls();showTransferNotice(FailureText.display(FileViewerActivity.this, failure.getMessage()));}
                });
            }catch(Exception failure){ui.post(()->{
                selectionBusy=false;
                if(!destroyed&&!isFinishing()){updateFileControls();showTransferNotice(FailureText.display(FileViewerActivity.this, failure.getMessage()));}
            });}
        });}catch(java.util.concurrent.RejectedExecutionException busy){
            selectionBusy=false;updateFileControls();showTransferNotice(FileViewerActivity.this.getString(R.string.viewer_file_access_is_busy));
        }
    }
    private void viewerTransferStatus(FileOperationService.State state){
        if(!viewerTransfer||destroyed||isFinishing())return;
        if(state.running){viewerTransferSeen=true;showTransferNotice(state.status);return;}
        if(!viewerTransferSeen)return;
        viewerTransfer=false;updateFileControls();
        if(state.error!=null&&!state.error.isEmpty()){showTransferNotice(state.error);return;}
        showTransferNotice(state.status);
        if(viewerMove&&!state.cancelled&&state.completed>0){
            Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_moved_to_the_other_pane),Toast.LENGTH_SHORT).show();finish();
        }
    }
    private void showTransferNotice(String message){
        note(message==null?FileViewerActivity.this.getString(R.string.viewer_the_file_operation_could_not_be_completed):message);
    }
    private void showViewerGuide(){
        if(destroyed||isFinishing()||!started)return;
        stopViewerGuide();
        if(isVideoFullscreen())setVideoFullscreen(false);
        else showController();
        setFocusMode(false);
        SpotlightTour.Step focus=new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_give_the_file_more_room),isVisualMedia()
                ?FileViewerActivity.this.getString(R.string.viewer_tap_the_photo_or_playing_video_to_hide)
                :FileViewerActivity.this.getString(R.string.viewer_focus_mode_hides_the_file_controls_back_exits),()->focusAction);
        SpotlightTour.Step original=new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_find_the_original_file),FileViewerActivity.this.getString(R.string.viewer_tap_the_location_for_the_full_path_when),()->location);
        SpotlightTour.Step more=new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_more_file_actions),FileViewerActivity.this.getString(R.string.viewer_tap_these_three_dots_for_actions_on_the),()->moreAction);
        ArrayList<SpotlightTour.Step> quick=new ArrayList<>();
        ArrayList<SpotlightTour.Topic> topics=new ArrayList<>();
        quick.add(focus);
        boolean multiple=session!=null&&session.entries.size()>1;
        SpotlightTour.Step neighbors=new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_browse_neighboring_files),FileViewerActivity.this.getString(R.string.viewer_use_the_arrows_or_swipe_across_an_unzoomed),()->fileNavigation);
        if(multiple)quick.add(neighbors);
        ArrayList<SpotlightTour.Step> format=new ArrayList<>();
        if(controller instanceof PlaybackControls&&prepared){
            controller.show(0);
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_play_and_pause),FileViewerActivity.this.getString(R.string.viewer_tap_the_preview_to_show_the_playback_controls),
                    ()->controller instanceof PlaybackControls?((PlaybackControls)controller).playTarget():null));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_seek_to_a_spot),FileViewerActivity.this.getString(R.string.viewer_drag_the_timeline_to_move_to_a_different),()->findViewById(R.id.media_seek)));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_adjust_playback),FileViewerActivity.this.getString(kind==Kind.VIDEO ? R.string.viewer_video_controls_hint : R.string.viewer_use_the_speed_and_volume_controls),()->findViewById(R.id.media_speed)));
        }else if(kind==Kind.PDF){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_change_pdf_pages),FileViewerActivity.this.getString(R.string.viewer_the_arrows_below_the_page_go_to_the),()->formatGuideTarget));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_the_fine_print),FileViewerActivity.this.getString(R.string.viewer_pinch_or_double_tap_to_zoom_into_the),()->image));
        }else if(kind==Kind.OFFICE&&shown!=null&&shown.slide!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_move_between_slides),FileViewerActivity.this.getString(R.string.viewer_the_buttons_below_the_slide_go_to_the),()->formatGuideTarget));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_the_slide_text),FileViewerActivity.this.getString(R.string.viewer_pinch_or_double_tap_to_zoom_tap_slide),()->viewerGuideControl(previewContent,readerSource?FileViewerActivity.this.getString(R.string.viewer_slide_view):FileViewerActivity.this.getString(R.string.viewer_slide_text))));
        }else if(shown!=null&&shown.worksheet!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_choose_a_worksheet),FileViewerActivity.this.getString(R.string.viewer_tap_the_worksheet_name_to_switch_sheets_scroll),()->formatGuideTarget));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_copy_saved_cell_values),FileViewerActivity.this.getString(R.string.viewer_tap_values_as_text_for_a_selectable_view),()->viewerGuideControl(previewContent,readerSource?FileViewerActivity.this.getString(R.string.viewer_grid):FileViewerActivity.this.getString(R.string.viewer_values_as_text))));
        }else if(image!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_fit_the_image),FileViewerActivity.this.getString(R.string.viewer_the_middle_button_resets_zoom_use_or_pinch),()->formatGuideTarget));
            if(kind==Kind.SVG)format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_the_svg_source),FileViewerActivity.this.getString(R.string.viewer_tap_source_below_the_image_to_inspect_its),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_source))));
        }else if(shown!=null&&shown.table!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_the_table),FileViewerActivity.this.getString(R.string.viewer_scroll_across_the_columns_or_down_the_rows),()->formatGuideTarget));
        }else if(kind==Kind.OFFICE&&textScroll!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_an_office_summary),FileViewerActivity.this.getString(R.string.viewer_pinch_to_resize_the_document_text_workbook_values),()->formatGuideTarget));
        }else if(textScroll!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_read_or_copy_text),FileViewerActivity.this.getString(R.string.viewer_pinch_the_text_or_use_a_and_a),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_larger_text))));
            if(kind==Kind.HTML||kind==Kind.MARKDOWN||kind==Kind.SVG)
                format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_switch_between_reading_and_source),FileViewerActivity.this.getString(R.string.viewer_when_the_file_has_a_formatted_view_switch),()->viewerGuideControl(previewContent,kind==Kind.SVG?FileViewerActivity.this.getString(R.string.viewer_show_svg_image):readerSource?FileViewerActivity.this.getString(R.string.viewer_read):FileViewerActivity.this.getString(R.string.viewer_source))));
            if(kind==Kind.TEXT)format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_change_syntax_colors),FileViewerActivity.this.getString(R.string.viewer_code_colors_are_chosen_by_filename_pick_another),()->previewContent==null?null:previewContent.findViewById(R.id.preview_syntax)));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_open_the_whole_document),FileViewerActivity.this.getString(R.string.viewer_large_files_may_show_only_the_first_part),()->moreAction));
        }else if(archiveList!=null){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_browse_the_archive),FileViewerActivity.this.getString(R.string.viewer_open_folders_follow_the_path_back_or_tap),()->archiveList));
            if(canExtract()) format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_extract_into_a_new_folder),
                    FileViewerActivity.this.getString(R.string.viewer_choose_extract_all_then_check_the_destination_existing),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_extract_all))));
        }else if((kind==Kind.STREAM_ARCHIVE || kind==Kind.SEVEN_Z) && canExtract()){
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_extract_into_a_new_folder),
                    FileViewerActivity.this.getString(R.string.viewer_choose_extract_all_then_check_the_destination_existing),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_extract_all))));
        }else if(kind==Kind.APK||kind==Kind.DEX){
            if(canInstallApk())format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_install_with_android),
                    FileViewerActivity.this.getString(R.string.viewer_check_the_package_name_and_version_then_tap),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_install_apk))));
            if(kind==Kind.APK)format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_browse_package_contents),
                    FileViewerActivity.this.getString(R.string.viewer_search_paths_inside_the_apk_and_preview_eligible),
                    ()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_browse_package_contents))));
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_inspect_dex_classes),
                    FileViewerActivity.this.getString(R.string.viewer_browse_classes_and_read_smali_without_running_or),()->viewerGuideControl(previewContent,FileViewerActivity.this.getString(R.string.viewer_browse_dex_classes))));
        }else{
            format.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_when_a_preview_isn_t_available),FileViewerActivity.this.getString(R.string.viewer_some_formats_need_a_different_app_use_more),()->moreAction));
        }
        quick.add(format.get(0));quick.add(original);quick.add(more);
        topics.add(new SpotlightTour.Topic(FileViewerActivity.this.getString(R.string.viewer_controls_for_this_file),FileViewerActivity.this.getString(R.string.viewer_the_tools_available_in_this_preview),format.toArray(new SpotlightTour.Step[0])));
        topics.add(new SpotlightTour.Topic(FileViewerActivity.this.getString(R.string.viewer_focus_navigation),FileViewerActivity.this.getString(R.string.viewer_keep_browsing_without_leaving_the_viewer),
                focus,multiple?neighbors:new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_open_a_file_alongside_its_neighbors),FileViewerActivity.this.getString(R.string.viewer_open_a_file_from_a_folder_or_search),()->location),original,
                new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_pause_and_return_later),FileViewerActivity.this.getString(R.string.viewer_from_a_files_or_search_preview_choose_minimize),()->moreAction)));
        ArrayList<SpotlightTour.Step> actions=new ArrayList<>();
        actions.add(more);
        actions.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_share_or_inspect_the_current_file),kind==Kind.APK
                ?FileViewerActivity.this.getString(R.string.viewer_use_share_file_or_properties_opening_the_preview)
                :FileViewerActivity.this.getString(R.string.viewer_use_share_file_properties_or_open_in_another),()->moreAction));
        actions.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_copy_move_rename_or_delete),FileViewerActivity.this.getString(R.string.viewer_more_file_actions_has_a_separate_action_for),()->moreAction));
        if(multiple)actions.add(new SpotlightTour.Step(FileViewerActivity.this.getString(R.string.viewer_select_neighboring_files),FileViewerActivity.this.getString(R.string.viewer_use_the_selection_control_or_hold_the_image),()->selectFile));
        topics.add(new SpotlightTour.Topic(FileViewerActivity.this.getString(R.string.viewer_preview_file_actions),FileViewerActivity.this.getString(R.string.viewer_inspect_share_or_manage_files_from_the_viewer),actions.toArray(new SpotlightTour.Step[0])));
        viewerGuide=new SpotlightTour(this,()->{viewerGuide=null;if(started)showController();},topics,null,quick.toArray(new SpotlightTour.Step[0]));
        ui.removeCallbacks(hideMediaChrome);
        viewerGuide.start();
    }
    private View viewerGuideControl(View current,String label){
        if(current==null)return null;
        if(label.contentEquals(current.getContentDescription()==null?"":current.getContentDescription())
                ||(current instanceof TextView&&label.contentEquals(((TextView)current).getText())))return current;
        if(current instanceof ViewGroup){
            ViewGroup group=(ViewGroup)current;
            for(int i=0;i<group.getChildCount();i++){
                View found=viewerGuideControl(group.getChildAt(i),label);if(found!=null)return found;
            }
        }
        return null;
    }
    private void stopViewerGuide(){if(viewerGuide!=null){SpotlightTour tour=viewerGuide;viewerGuide=null;tour.close();}}
    private boolean hasSelectedFiles(){return session!=null&&!session.selected.isEmpty();}
    private FileEntry currentEntry(){return session==null?new FileEntry(path.isEmpty()?name:path,false,size,0):session.entries.get(session.position);}
    private void showPath(){if(activeSheet!=null)activeSheet.dismiss();activeSheet=new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_file_location));
        TextView full=activeSheet.text(path,14,INK);full.setTextIsSelectable(true);full.setLineSpacing(dp(4),1);activeSheet.content.addView(full);
        if(canReturnFile())activeSheet.action(FileViewerActivity.this.getString(R.string.viewer_show_in_files),true,false,this::revealFile);
        else activeSheet.action(FileViewerActivity.this.getString(R.string.viewer_close),false,false,null);
        activeSheet.action(FileViewerActivity.this.getString(R.string.viewer_copy_path),false,false,()->{
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(FileViewerActivity.this.getString(R.string.viewer_file_path),path));haptic(location);});activeSheet.show();}
    private void haptic(View source){if(getSharedPreferences("ui",0).getBoolean("haptics",true))source.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);}
    private void ensureSession(){if(session!=null)return;ArrayList<FileEntry> entries=new ArrayList<>();entries.add(currentEntry());session=PreviewSession.create(entries,path,false);getIntent().putExtra(PreviewSession.EXTRA,session.id);}
    private void selectCurrent(){if(cleanerReview)return;ensureSession();FileEntry entry=currentEntry();if(session.selected.containsKey(entry.path()))return;
        if(!session.toggle(entry)){Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_choose_up_to_512_items_at_once),Toast.LENGTH_SHORT).show();return;}haptic(stage);updateFileControls();}
    private void toggleCurrent(){if(cleanerReview)return;ensureSession();if(!session.toggle(currentEntry()))Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_choose_up_to_512_items_at_once),Toast.LENGTH_SHORT).show();else haptic(selectFile);updateFileControls();}
    private void updateFileControls(){
        boolean multiple=session!=null&&session.entries.size()>1;
        fileNavigation.setVisibility(multiple?View.VISIBLE:View.GONE);
        previousFile.setEnabled(multiple&&session.position>0);nextFile.setEnabled(multiple&&session.position+1<session.entries.size());
        previousFile.setAlpha(previousFile.isEnabled()?1f:.38f);nextFile.setAlpha(nextFile.isEnabled()?1f:.38f);
        filePosition.setText(multiple?(session.position+1)+" / "+session.entries.size():"");
        filePosition.setVisibility(multiple?View.VISIBLE:View.GONE);
        updateNeighbors();
        deleteFile.setEnabled(!path.isEmpty()&&!selectionBusy&&!viewerTransfer);deleteFile.setAlpha(deleteFile.isEnabled()?1f:.4f);
        updateEditAction();
        filePosition.setContentDescription(multiple?FileViewerActivity.this.getString(R.string.viewer_file_of, (session.position+1), session.entries.size()):null);
        boolean selected=session!=null&&session.selected.containsKey(path);selectFile.setImageResource(selected?R.drawable.ic_check:R.drawable.ic_select);
        selectFile.setContentDescription(selected?FileViewerActivity.this.getString(R.string.viewer_deselect_file):FileViewerActivity.this.getString(R.string.viewer_select_file));selectFile.setImageTintList(android.content.res.ColorStateList.valueOf(selected?ACCENT:INK));
        selectFile.setEnabled(!selectionBusy);copyFile.setEnabled(!selectionBusy);moveFile.setEnabled(!selectionBusy);
        selectionProgress.setVisibility(selectionBusy?View.VISIBLE:View.GONE);
        selectedStrip.removeAllViews();int count=session==null?0:session.selected.size();
        selectedTray.setVisibility(count>0&&!focusMode&&!isVideoFullscreen()&&!mediaChromeHidden?View.VISIBLE:View.GONE);
        scheduleMediaAutoHide();
        deleteSelected.setEnabled(canDeleteSelected());
        deleteSelected.setContentDescription(deleteSelected.isEnabled()?FileViewerActivity.this.getString(R.string.viewer_delete_selected_files):FileViewerActivity.this.getString(R.string.viewer_selected_files_cannot_be_deleted_from_here));
        deleteSelected.setAlpha(deleteSelected.isEnabled()?1f:.4f);
        copyFile.setVisibility(count>0?View.VISIBLE:View.GONE);moveFile.setVisibility(count>0?View.VISIBLE:View.GONE);
        if(count>0){TextView label=text(Integer.toString(count),12,INK);label.setContentDescription(FileViewerActivity.this.getResources().getQuantityString(R.plurals.viewer_selected_files, count, count));label.setPadding(dp(4),0,dp(12),0);selectedStrip.addView(label,new LinearLayout.LayoutParams(-2,dp(44)));
            ArrayList<FileEntry> chosen=new ArrayList<>(session.selected.values());for(int i=Math.max(0,chosen.size()-24);i<chosen.size();i++){
                FileEntry entry=chosen.get(i);ImageView mini=new ImageView(this);mini.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_selected, entry.name));mini.setPadding(dp(2),dp(2),dp(2),dp(2));
                thumbnails.bind(mini,entry,dp(44),session.root);selectedStrip.addView(mini,new LinearLayout.LayoutParams(dp(48),dp(48)));
                mini.setOnClickListener(view->{for(int n=0;n<session.entries.size();n++)if(session.entries.get(n).path().equals(entry.path())){navigateTo(n);break;}});
                mini.setOnLongClickListener(view->{showPreviewSelection(view,entry);return true;});}}
    }
    private void showPreviewSelection(View anchor,FileEntry held){
        if(!hasSelectedFiles())return;
        if(previewSelectionMenu!=null)previewSelectionMenu.dismiss();
        int count=session.selected.size();
        boolean ready=!selectionBusy&&!viewerTransfer;
        android.view.Menu model=theme.popup(this,anchor).getMenu();
        model.add("Copy").setIcon(R.drawable.ic_copy).setEnabled(ready);
        model.add("Move").setIcon(R.drawable.ic_cut).setEnabled(ready);
        model.add("Delete selected").setIcon(R.drawable.ic_delete).setEnabled(canDeleteSelected());
        model.add("Deselect this file").setIcon(R.drawable.ic_close);
        model.add("Clear selection").setIcon(R.drawable.ic_close);
        MenuDialog next=new MenuDialog(this,theme,anchor,model,
                count==1?"1 item selected":count+" items selected",2,choice->{
            if(session==null||selectionBusy||viewerTransfer)return;
            switch(choice){
                case "Copy":prepareClipboard(false);break;
                case "Move":prepareClipboard(true);break;
                case "Delete selected":deleteSelectedFiles();break;
                case "Deselect this file":session.selected.remove(held.path());updateFileControls();break;
                case "Clear selection":session.selected.clear();updateFileControls();break;
            }
        });
        previewSelectionMenu=next;
        next.setOnDismissListener(menu->{if(previewSelectionMenu==next)previewSelectionMenu=null;});
        next.show();
    }

    private void navigate(int direction){if(session!=null)((PreviewStage)stage).goTo(session.position+direction);}
    private void navigateTo(int position){if(selectionBusy||session==null||position<0||position>=session.entries.size()||position==session.position)return;
        displaySessionPosition(position,true);
    }
    private void displaySessionPosition(int position,boolean remember){
        if(previewActions!=null)previewActions.stop();
        if(previewSelectionMenu!=null)previewSelectionMenu.dismiss();
        if(localSubtitles!=null)localSubtitles.reset();
        if(remember)rememberFile();
        videoFullscreen=false;videoTurned=false;videoAspect=VideoControlsPolicy.Aspect.FIT;
        cancelLoad();releaseMedia();clearShown();stateKey=null;restoreOnLoad=true;session.position=position;FileEntry entry=currentEntry();name=entry.name;path=entry.path();size=entry.size;uri=null;
        formatOverride=null;formatChosen=false;readerSource=false;plainTextOverride=false;readerLanguage=null;archiveFolder="";archiveFolderScroll.clear();mime=mimeFor(name);kind=kindFor(name,mime);page=pageCount=mediaPosition=scrollY=archivePosition=archiveTop=0;zoom=1;centerX=centerY=.5f;mediaCompleted=false;playWhenReady=true;
        title.setText(name);details.setText(metadata());updateFileControls();load();}
    private void renameCurrent(){if(selectionBusy||viewerTransfer)return;ensureSession();List<FileEntry> chosen=java.util.Collections.singletonList(currentEntry());
        activeSheet=FileRename.show(this,chosen,session.root,actions,this::finish);}
    private void deleteCurrent(){if(selectionBusy||viewerTransfer)return;ensureSession();
        deleteFromPreview(java.util.Collections.singletonList(currentEntry()),()->!selectionBusy&&!viewerTransfer);
    }
    private void deleteFromPreview(List<FileEntry> chosen,java.util.function.BooleanSupplier allowed){
        java.lang.ref.WeakReference<FileViewerActivity> owner=new java.lang.ref.WeakReference<>(this);
        PreviewSession deletingSession=session;
        activeSheet=FileDeletion.confirm(this,chosen,session.root,actions,()->{
            selectionBusy=true;updateFileControls();
        },allowed,(deleted,result)->{
            boolean changed=deletingSession.removeDeleted(deleted);
            FileViewerActivity viewer=owner.get();
            if(viewer==null||viewer.destroyed||viewer.isFinishing()||viewer.session!=deletingSession)return;
            viewer.selectionBusy=false;
            if(deletingSession.entries.isEmpty()){viewer.finish();return;}
            if(changed)viewer.displaySessionPosition(deletingSession.position,false);
            else viewer.updateFileControls();
            if(result.error!=null&&!result.error.isEmpty())viewer.note(result.error);
        });
    }
    private boolean canDeleteSelected(){
        if(session==null||session.selected.isEmpty()||selectionBusy||viewerTransfer)return false;
        for(FileEntry entry:session.selected.values())if(!entry.path().startsWith("/"))return false;
        return true;
    }
    private void deleteSelectedFiles(){
        if(!canDeleteSelected())return;
        List<FileEntry> chosen=new ArrayList<>(session.selected.values());
        if(activeSheet!=null)activeSheet.dismiss();
        deleteFromPreview(chosen,this::canDeleteSelected);
    }
    private void prepareClipboard(boolean move){prepareClipboard(move,false);}
    private void prepareClipboard(boolean move,boolean currentOnly){if(selectionBusy||viewerTransfer)return;ensureSession();
        ArrayList<FileEntry> chosen=currentOnly?new ArrayList<>():new ArrayList<>(session.selected.values());
        if(chosen.isEmpty())chosen.add(currentEntry());boolean root=session.root;selectionBusy=true;updateFileControls();Context context=getApplicationContext();
        try{actions.execute(()->{String error=null;try{FileClipboard.save(context,chosen,move,root);}catch(Exception failure){error=FailureText.display(FileViewerActivity.this, failure.getMessage());}String failure=error;
            ui.post(()->{if(destroyed||isFinishing())return;selectionBusy=false;updateFileControls();if(failure==null){haptic(copyFile);Toast.makeText(this,move?FileViewerActivity.this.getString(R.string.viewer_choose_a_destination_to_move):FileViewerActivity.this.getString(R.string.viewer_choose_a_destination_to_paste),Toast.LENGTH_SHORT).show();}
                else Toast.makeText(this,failure,Toast.LENGTH_LONG).show();});});}catch(java.util.concurrent.RejectedExecutionException busy){selectionBusy=false;updateFileControls();}}
    @Override public void finish(){
        Intent result=new Intent().putExtra("preview.paste",pasteAfterPreview);
        if(session!=null)result.putExtra(PreviewSession.EXTRA,session.id);
        if(minimizeResult!=null)result.putExtra(EXTRA_MINIMIZED,minimizeResult);
        if(revealResult!=null)result.putExtra(EXTRA_REVEAL,revealResult);
        setResult(RESULT_OK,result);super.finish();
        if(Build.VERSION.SDK_INT<34)overridePendingTransition(0,R.anim.preview_exit);}

    private final class PreviewStage extends FrameLayout {
        private float downX,downY,drag;
        private boolean swiping,settling,multiTouch,playerControlsDown;
        private int peekPosition=-1;
        private FrameLayout peek;
        private android.animation.ValueAnimator animator;
        private android.view.VelocityTracker velocity;
        private final int slop=android.view.ViewConfiguration.get(FileViewerActivity.this).getScaledTouchSlop();
        private final GestureDetector gestures;
        PreviewStage(){super(FileViewerActivity.this);setClipChildren(true);gestures=new GestureDetector(FileViewerActivity.this,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent event){return true;}
            @Override public void onLongPress(MotionEvent event){if(!swiping&&!settling&&kind!=Kind.TEXT&&kind!=Kind.MARKDOWN&&kind!=Kind.HTML&&kind!=Kind.VIDEO&&textScroll==null&&archiveList==null)selectCurrent();}});}
        @Override public boolean dispatchTouchEvent(MotionEvent event){
            if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
                if(velocity!=null)velocity.recycle();velocity=android.view.VelocityTracker.obtain();
                downX=event.getX();downY=event.getY();swiping=false;multiTouch=false;
                if(controller!=null&&controller.isShowing()&&(kind==Kind.VIDEO||kind==Kind.AUDIO)){
                    int[] where=new int[2];controller.getLocationOnScreen(where);
                    float x=event.getRawX(),y=event.getRawY();
                    playerControlsDown=x>=where[0]&&x<where[0]+controller.getWidth()&&y>=where[1]&&y<where[1]+controller.getHeight();
                }else playerControlsDown=false;
            }
            if(event.getPointerCount()>1)multiTouch=true;
            if(velocity!=null)velocity.addMovement(event);
            gestures.onTouchEvent(event);
            boolean handled=super.dispatchTouchEvent(event);
            if(event.getActionMasked()==MotionEvent.ACTION_UP||event.getActionMasked()==MotionEvent.ACTION_CANCEL){if(velocity!=null){velocity.recycle();velocity=null;}}
            return handled;
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent event){
            if(settling)return true;
            if(event.getPointerCount()>1){if(swiping)settle(false);return false;}
            if(event.getActionMasked()==MotionEvent.ACTION_MOVE&&canSwipe(event)){
                swiping=true;follow(event.getX()-downX);return true;
            }
            return swiping;
        }
        @Override public boolean onTouchEvent(MotionEvent event){
            if(settling)return true;
            // Empty/error frames have no child touch target, so interception alone never sees their MOVE.
            if(event.getActionMasked()==MotionEvent.ACTION_MOVE&&!swiping&&canSwipe(event))swiping=true;
            if(event.getActionMasked()==MotionEvent.ACTION_MOVE&&swiping){follow(event.getX()-downX);return true;}
            if(event.getActionMasked()==MotionEvent.ACTION_UP){
                if(swiping){float speed=0;if(velocity!=null){velocity.computeCurrentVelocity(1000);speed=velocity.getXVelocity();}
                    boolean fling=Math.abs(speed)>dp(450)&&Math.abs(drag)>slop*2&&Math.signum(speed)==Math.signum(drag);
                    settle(peek!=null&&(Math.abs(drag)>getWidth()*.2f||fling));}
                else performClick();return true;
            }
            if(event.getActionMasked()==MotionEvent.ACTION_CANCEL){if(swiping)settle(false);return true;}
            return true;
        }
        private boolean canSwipe(MotionEvent event){return !isVideoFullscreen()&&!playerControlsDown&&!multiTouch&&event.getPointerCount()==1&&session!=null&&session.entries.size()>1
                &&(shown==null||shown.table==null&&shown.worksheet==null||readerSource)
                &&(image==null||image.state()[0]<=1.05f)&&Math.abs(event.getX()-downX)>slop*1.5f
                &&Math.abs(event.getX()-downX)>Math.abs(event.getY()-downY)*1.35f;}
        private void follow(float distance){
            if(session==null)return;int position=session.position+(distance<0?1:-1);
            boolean available=position>=0&&position<session.entries.size();
            if(!available){removePeek();distance*=.18f;}
            else if(peekPosition!=position){removePeek();peekPosition=position;FileEntry entry=session.entries.get(position);
                Kind nextKind=kindFor(entry.name,mimeFor(entry.name));
                peek=new FrameLayout(FileViewerActivity.this);peek.setBackgroundColor(stageColor(nextKind));
                ImageView picture=new ImageView(FileViewerActivity.this);
                boolean visual=nextKind==Kind.IMAGE||nextKind==Kind.SVG||nextKind==Kind.VIDEO||nextKind==Kind.PDF;
                if(visual)thumbnails.bindPreview(picture,entry,Math.min(getWidth(),dp(512)),session.root);
                else{picture.setImageTintList(null);picture.setImageDrawable(UiTheme.fileGlyph(FileViewerActivity.this,entry));}
                FrameLayout.LayoutParams pictureLayout=visual?new FrameLayout.LayoutParams(-1,-1):new FrameLayout.LayoutParams(dp(64),dp(64),Gravity.CENTER);
                if(nextKind==Kind.PDF||nextKind==Kind.SVG||nextKind==Kind.IMAGE){
                    int inset=nextKind==Kind.PDF?dp(16):dp(8);
                    pictureLayout.setMargins(inset,inset,inset,dp(66));
                }
                peek.addView(picture,pictureLayout);
                addView(peek,0,new FrameLayout.LayoutParams(-1,-1));
            }
            drag=Math.max(-getWidth(),Math.min(getWidth(),distance));
            for(int i=0;i<getChildCount();i++){View child=getChildAt(i);child.setTranslationX(child==peek?(drag<0?getWidth():-getWidth())+drag:drag);}
        }
        void goTo(int position){if(session==null||position<0||position>=session.entries.size()||position==session.position||settling)return;
            if(!android.animation.ValueAnimator.areAnimatorsEnabled()){navigateTo(position);return;}
            float direction=position>session.position?-1:1;follow(direction*slop*2);settleTo(position);}
        private void settle(boolean commit){if(commit)settleTo(peekPosition);else animateTo(0,-1);}
        private void settleTo(int position){animateTo(position>session.position?-getWidth():getWidth(),position);}
        private void animateTo(float target,int destination){
            if(!android.animation.ValueAnimator.areAnimatorsEnabled()){complete(destination);return;}
            settling=true;swiping=false;float from=drag;
            animator=android.animation.ValueAnimator.ofFloat(from,target);animator.setDuration(destination<0?160:210);
            animator.setInterpolator(new android.view.animation.PathInterpolator(.2f,.8f,.2f,1));
            animator.addUpdateListener(value->{drag=(float)value.getAnimatedValue();for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);child.setTranslationX(child==peek?(target<0||from<0?getWidth():-getWidth())+drag:drag);}});
            animator.addListener(new android.animation.AnimatorListenerAdapter(){@Override public void onAnimationEnd(android.animation.Animator value){animator=null;complete(destination);}});animator.start();
        }
        private void complete(int destination){
            settling=false;swiping=false;drag=0;
            if(destination>=0&&peek!=null){FrameLayout ready=peek;removeView(ready);ready.setTranslationX(0);peek=null;peekPosition=-1;navigationPlaceholder=ready;}
            else removePeek();
            for(int i=0;i<getChildCount();i++)getChildAt(i).setTranslationX(0);
            if(destination>=0&&started&&!destroyed)navigateTo(destination);
        }
        private void removePeek(){if(peek!=null)removeView(peek);peek=null;peekPosition=-1;}
        void reset(){if(animator!=null){animator.removeAllListeners();animator.removeAllUpdateListeners();animator.cancel();animator=null;}
            if(velocity!=null){velocity.recycle();velocity=null;}removePeek();settling=swiping=false;drag=0;
            for(int i=0;i<getChildCount();i++)getChildAt(i).setTranslationX(0);
            long now=android.os.SystemClock.uptimeMillis();MotionEvent cancel=MotionEvent.obtain(now,now,MotionEvent.ACTION_CANCEL,0,0,0);gestures.onTouchEvent(cancel);cancel.recycle();}
        @Override public boolean performClick(){super.performClick();return true;}
        @Override protected void onDetachedFromWindow(){reset();super.onDetachedFromWindow();}
    }

    /** Keep the incoming frame until the replacement has laid out; never resize it during the handoff. */
    private static final class PreviewContent extends FrameLayout {
        private View cover;
        private android.view.ViewTreeObserver.OnPreDrawListener reveal;
        PreviewContent(Context context){super(context);}
        void coverWith(View view,boolean waitForVideo){
            cover=view;addView(view,new FrameLayout.LayoutParams(-1,-1));
            if(!waitForVideo)reveal();
        }
        void reveal(){
            if(cover==null||reveal!=null)return;
            reveal=()->{
                getViewTreeObserver().removeOnPreDrawListener(reveal);reveal=null;
                View frame=cover;
                if(frame!=null){
                    if(android.animation.ValueAnimator.areAnimatorsEnabled())frame.animate().alpha(0).setDuration(100)
                            .withEndAction(()->{removeView(frame);if(cover==frame)cover=null;}).start();
                    else{removeView(frame);cover=null;}
                }
                return true;
            };
            getViewTreeObserver().addOnPreDrawListener(reveal);invalidate();
        }
        @Override protected void onDetachedFromWindow(){
            if(reveal!=null){if(getViewTreeObserver().isAlive())getViewTreeObserver().removeOnPreDrawListener(reveal);reveal=null;}
            if(cover!=null){cover.animate().withEndAction(null).cancel();cover=null;}
            super.onDetachedFromWindow();
        }
    }

    private void load() {
        if (!started || destroyed || isFinishing()) return;
        cancelLoad(); clearShown(); image=null;textScroll=null;resetArchiveNavigation();formatGuideTarget=null;mediaLoading=null;
        photoTools=null;hasViewerNotice=false;
        setMediaChromeHidden(false);
        ui.removeCallbacks(hideMediaChrome);
        ((PreviewStage)stage).reset();stage.removeAllViews();
        resetAmbient();
        stage.setBackgroundColor(stageColor(kind));
        previewContent=new PreviewContent(this);stage.addView(previewContent,new FrameLayout.LayoutParams(-1,-1));
        if ((uri == null && session == null) || (uri != null && !canReadPreviewUri(uri))) {
            failure(FileViewerActivity.this.getString(R.string.viewer_file_access_is_unavailable_return_to_results_and_open)); return;
        }
        View placeholder=navigationPlaceholder;navigationPlaceholder=null;
        if(kind==Kind.IMAGE||kind==Kind.SVG||kind==Kind.AUDIO||kind==Kind.VIDEO)seedAmbient(placeholder);
        loadingPlaceholder=placeholder;
        if(placeholder!=null)previewContent.addView(placeholder,new FrameLayout.LayoutParams(-1,-1));
        else addLoadingIndicator(previewContent,kind==Kind.PDF?FileViewerActivity.this.getString(R.string.viewer_opening_page, (page+1))
                :kind==Kind.EBOOK?FileViewerActivity.this.getString(R.string.viewer_opening_ebook)
                :kind==Kind.OFFICE&&OfficePreview.format(name)==OfficePreview.Format.SLIDES
                    ?FileViewerActivity.this.getString(R.string.viewer_opening_slide, (page+1)):FileViewerActivity.this.getString(R.string.viewer_opening_preview));
        job = new PreviewJob(this, getApplicationContext(), uri, kind, page, generation);
        job.restoreState=restoreOnLoad;restoreOnLoad=false;
        if(uri==null&&session!=null){job.entry=currentEntry();job.allowRoot=!cleanerReview&&session.root;}
        try { pending = PREVIEWS.submit(job); }
        catch (java.util.concurrent.RejectedExecutionException busy) { job.cancel(); job = null; failure(FileViewerActivity.this.getString(R.string.viewer_another_preview_is_finishing),true); }
    }

    private void cancelLoad() {
        generation++;
        if (job != null) { job.cancel(); job = null; }
        if (pending != null) { pending.cancel(true); pending = null; }
        PREVIEWS.purge();
    }

    private void accept(PreviewResult result, int expectedGeneration) {
        if (!started || destroyed || isFinishing() || isDestroyed() || generation != expectedGeneration) { result.close(); return; }
        pending = null; job = null;
        if(result.uri!=null)uri=result.uri;
        if(result.transportStream){kind=Kind.VIDEO;stage.setBackgroundColor(stageColor(kind));}
        if (result.error != null) {
            String error = result.error,found=result.detected; result.close();
            // The contents say what it is even when the name does not.
            if(found!=null&&!formatChosen&&formatOverride==null&&kindFor("x."+found,mimeFor("x."+found))!=kind){viewAs(found,false);return;}
            failure(error); return;
        }
        shown = result;
        stateKey=result.key;
        if(result.state!=null)restoreViewState(result.state);
        if (result.size >= 0) size = result.size;
        details.setText(metadata());View cover=loadingPlaceholder;loadingPlaceholder=null;photoEditor=null;previewContent.removeAllViews();
        if (kind == Kind.IMAGE || kind == Kind.PDF || kind==Kind.SVG&&!readerSource) showImage(result);
        else if (kind==Kind.TEXT&&result.table!=null)showDelimitedTable(result);
        else if (kind==Kind.HTML&&!cleanerReview) {
            HtmlPreviewPanel panel=new HtmlPreviewPanel(this,theme,name,path,result.identity,result.text,result.code,
                    readerSource,code->{readerSource=code;if(!code)textScroll=null;},
                    (restyle,value)->{textScroll=readerScroll(restyle,value);return textScroll;});
            formatGuideTarget=panel.modeControl();
            previewContent.addView(panel,new FrameLayout.LayoutParams(-1,-1));
        }
        else if (kind == Kind.TEXT || kind==Kind.MARKDOWN || kind==Kind.HTML || kind==Kind.SVG) showDocument(result);
        else if (kind == Kind.OFFICE) {
            if(result.slide!=null)showSlides(result.slide);
            else if(result.worksheet!=null)showWorksheet(result.worksheet);
            else showOffice(result.office);
        }
        else if (kind == Kind.EBOOK) {result.ebookBound=true;showEbook(result.ebook,result.ebookPictures);}
        else if (kind == Kind.ZIP) showArchive(result.archive);
        else if (kind == Kind.STREAM_ARCHIVE) showStreamArchive(StreamArchiveExtraction.format(name),result.tar);
        else if (kind == Kind.SEVEN_Z) showSevenZip(result.sevenZip);
        else if (kind == Kind.APK) showApk(result.apk);
        else if (kind == Kind.DEX) showDexEntry();
        else showMedia(result);
        if(result.tableMalformed)note(FileViewerActivity.this.getString(R.string.viewer_the_table_has_incomplete_or_invalid_quoting_showing));
        if(cleanerReview)hideReviewTransfers(previewContent);
        updateEditAction();
        scheduleMediaAutoHide();
        if(cover!=null&&shown==result){
            PreviewContent current=previewContent;boolean waitsForFrame=kind==Kind.VIDEO&&playWhenReady;
            current.coverWith(cover,waitsForFrame);
            if(waitsForFrame)ui.postDelayed(()->{if(previewContent==current)current.reveal();},2400);
        }
    }

    private void hideReviewTransfers(View view){
        if(view instanceof Button){
            CharSequence label=((Button)view).getText();
            if(FileViewerActivity.this.getString(R.string.viewer_open_in_another_app).contentEquals(label)||FileViewerActivity.this.getString(R.string.viewer_browse_dex_classes).contentEquals(label)
                    ||FileViewerActivity.this.getString(R.string.viewer_inspect_apk).contentEquals(label)){
                view.setOnClickListener(null);view.setVisibility(View.GONE);
            }
        }
        if(view instanceof TextView&&((TextView)view).isTextSelectable())
            ((TextView)view).setCustomSelectionActionModeCallback(new android.view.ActionMode.Callback(){
                public boolean onCreateActionMode(android.view.ActionMode mode,android.view.Menu menu){return true;}
                public boolean onPrepareActionMode(android.view.ActionMode mode,android.view.Menu menu){
                    boolean changed=false;
                    for(int i=menu.size()-1;i>=0;i--){
                        android.view.MenuItem item=menu.getItem(i);
                        if(item.getItemId()==android.R.id.shareText||item.getIntent()!=null){
                            menu.removeItem(item.getItemId());changed=true;
                        }
                    }
                    return changed;
                }
                public boolean onActionItemClicked(android.view.ActionMode mode,android.view.MenuItem item){
                    return item.getItemId()==android.R.id.shareText||item.getIntent()!=null;
                }
                public void onDestroyActionMode(android.view.ActionMode mode){}
            });
        if(view instanceof ViewGroup){
            ViewGroup group=(ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)hideReviewTransfers(group.getChildAt(i));
        }
    }

    private void showImage(PreviewResult result) {
        LinearLayout column = new LinearLayout(this); column.setOrientation(LinearLayout.VERTICAL);
        image = new ZoomPreviewView(this);
        image.setContentDescription(FileViewerActivity.this.getString(isVisualMedia() ? R.string.viewer_visual_zoom_hint : R.string.viewer_pinch_or_double_tap_to_zoom_drag_to, name));
        if(isVisualMedia())image.setOnClickListener(v->toggleMediaChrome());
        image.setBackgroundColor(stageColor(kind));
        if(kind==Kind.IMAGE&&!cleanerReview&&result.bitmap!=null){
            try{applyAmbient(new MediaAmbientGlow.Edges(result.bitmap));image.setBackgroundColor(Color.TRANSPARENT);}
            catch(IllegalArgumentException unavailable){/* Hardware-only bitmap: keep the normal backdrop. */}
        }
        image.setOnLongClickListener(view->{selectCurrent();return true;});
        if(result.picture!=null)image.setPicture(result.picture);else image.setImage(result.bitmap, result.orientation); image.restore(zoom, centerX, centerY);
        LinearLayout.LayoutParams canvas=new LinearLayout.LayoutParams(-1,0,1);
        int inset=kind==Kind.PDF?dp(16):dp(8);
        canvas.setMargins(inset,inset,inset,dp(4));
        column.addView(image,canvas);
        if (kind == Kind.PDF) {
            page = result.page; pageCount = result.pageCount;
            image.enablePageEdge(()->pageCount,p->{if(p!=page)changePage(p);});
            LinearLayout navigation=row();
            ImageButton previous=actionIcon(R.drawable.ic_viewer_previous,FileViewerActivity.this.getString(R.string.viewer_previous_page),View.NO_ID);
            previous.setEnabled(page>0);previous.setAlpha(page>0?1f:.38f);
            previous.setOnClickListener(view->changePage(page-1));navigation.addView(previous);
            TextView position=text((page+1)+" / "+pageCount,12,INK);position.setGravity(Gravity.CENTER);
            position.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_page_of, (page+1), pageCount));
            navigation.addView(position,new LinearLayout.LayoutParams(dp(60),dp(48)));
            ImageButton next=actionIcon(R.drawable.ic_viewer_next,FileViewerActivity.this.getString(R.string.viewer_next_page),View.NO_ID);
            next.setEnabled(page+1<pageCount);next.setAlpha(page+1<pageCount?1f:.38f);
            next.setOnClickListener(view->changePage(page+1));navigation.addView(next);
            formatGuideTarget=navigation;addViewerTools(column,navigation);
            details.setText(getString(R.string.ui_pair_inline,metadata(),countLabel(R.plurals.release_pages,pageCount)));
        } else {
            LinearLayout tools=row();
            ImageButton less=actionIcon(R.drawable.ic_viewer_zoom_out,FileViewerActivity.this.getString(R.string.viewer_zoom_out),View.NO_ID);less.setOnClickListener(v->image.zoomBy(.8f));tools.addView(less);
            ImageButton fit=actionIcon(R.drawable.ic_viewer_fit,FileViewerActivity.this.getString(R.string.viewer_fit_image),View.NO_ID);fit.setOnClickListener(v->image.fit());tools.addView(fit);
            ImageButton more=actionIcon(R.drawable.ic_viewer_zoom_in,FileViewerActivity.this.getString(R.string.viewer_zoom_in),View.NO_ID);more.setOnClickListener(v->image.zoomBy(1.25f));tools.addView(more);
            formatGuideTarget=fit;
            if(kind==Kind.SVG){
                Button source=button(FileViewerActivity.this.getString(R.string.viewer_source));source.setOnClickListener(v->{rememberView();readerSource=true;photoTools=null;
                    setMediaChromeHidden(false);scheduleMediaAutoHide();previewContent.removeAllViews();image=null;showDocument(result);});
                tools.addView(source,new LinearLayout.LayoutParams(dp(76),dp(48)));
            }
            boolean localPhoto=kind==Kind.IMAGE&&!cleanerReview&&uri==null&&session!=null&&result.identity!=null;
            boolean editPhoto=localPhoto&&ImageEditCopy.eligible(name,result.size);
            if(editPhoto){
                View divider=viewerRule();
                LinearLayout.LayoutParams bar=new LinearLayout.LayoutParams(dp(1),dp(24));
                bar.gravity=Gravity.CENTER_VERTICAL;bar.setMarginStart(dp(4));bar.setMarginEnd(dp(4));
                divider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                tools.addView(divider,bar);
            }
            if(editPhoto){
                ImageButton edit=actionIcon(R.drawable.ic_viewer_photo_edit,FileViewerActivity.this.getString(R.string.viewer_edit_image),View.NO_ID);
                photoEditor=()->{
                    if(shown!=result||!started||destroyed)return;
                    if(activeSheet!=null)activeSheet.dismiss();
                    ImageEditorSheet editor=new ImageEditorSheet(this,actions,
                            new ImageEditCopy.Source(path,result.identity,name,session.root),
                            closed->{if(activeSheet==closed)activeSheet=null;});
                    activeSheet=editor.sheet;editor.show();
                };
                edit.setOnClickListener(v->{if(photoEditor!=null)photoEditor.run();});
                tools.addView(edit);
            }
            addViewerTools(column,tools);
            photoTools=tools;
            if(result.width>0&&result.height>0)details.setText(getString(R.string.release_image_dimensions,metadata(),result.width,result.height));
            if (name.toLowerCase(Locale.ROOT).endsWith(".gif")) note(FileViewerActivity.this.getString(R.string.viewer_still_image_preview_use_open_for_animation));
        }
        previewContent.addView(column, new FrameLayout.LayoutParams(-1, -1));
        if(isVisualMedia())scheduleMediaAutoHide();
    }

    private void addViewerTools(LinearLayout column, LinearLayout tools) {
        tools.setBackground(panel(theme.surface,14));
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(-2,-2);
        layout.gravity=Gravity.CENTER_HORIZONTAL;
        layout.setMargins(0,dp(4),0,dp(10));column.addView(tools,layout);
    }

    private void changePage(int value) {
        if (value < 0 || value >= pageCount) return;
        page = value; zoom = 1; centerX = centerY = .5f; load();
    }

    private void showSlides(PresentationSlide slide){
        page=slide.index;pageCount=slide.count;
        details.setText(getString(R.string.ui_pair_inline,metadata(),countLabel(R.plurals.release_slides,pageCount)));
        LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        FrameLayout slides=new FrameLayout(this);
        column.addView(slides,new LinearLayout.LayoutParams(-1,0,1));

        image=new ZoomPreviewView(this);image.setBackgroundColor(stageColor(kind));
        image.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_slide_of_pinch_or_double_tap_to_zoom, (page+1), pageCount));
        FrameLayout.LayoutParams drawing=new FrameLayout.LayoutParams(-1,-1);
        int inset=dp(12);drawing.setMargins(inset,inset,inset,inset);
        slides.addView(image,drawing);
        image.setPicture(slide.picture);image.restore(zoom,centerX,centerY);
        if(slide.picture!=null)image.setOnLongClickListener(view->{selectCurrent();return true;});

        TextView outline=text(slide.text.isEmpty()?FileViewerActivity.this.getString(R.string.viewer_no_readable_text_on_this_slide):slide.text,readerSize,INK);
        outline.setTextIsSelectable(true);outline.setGravity(Gravity.TOP|Gravity.START);
        outline.setPadding(dp(20),dp(16),dp(20),dp(24));outline.setLineSpacing(dp(4),1.08f);simpleTextLayout(outline);
        textScroll=readerScroll(null,outline);textScroll.setFillViewport(true);
        textScroll.addView(outline,new ScrollView.LayoutParams(-1,-2));
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
        slides.addView(textScroll,new FrameLayout.LayoutParams(-1,-1));

        if(slide.limited){
            TextView notice=text(FileViewerActivity.this.getString(R.string.viewer_some_slide_styles_or_objects_couldn_t_be),12,MUTED);
            notice.setGravity(Gravity.CENTER);notice.setPadding(dp(12),dp(3),dp(12),dp(3));
            column.addView(notice,new LinearLayout.LayoutParams(-1,-2));
        }
        column.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
        LinearLayout tools=row();tools.setGravity(Gravity.CENTER);tools.setBackgroundColor(CHROME);
        Button out=button("−"),fit=button(FileViewerActivity.this.getString(R.string.viewer_fit)),in=button("+"),mode=button("");
        out.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_zoom_out));fit.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_fit_slide));in.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_zoom_in));
        out.setOnClickListener(v->image.zoomBy(1/1.5f));fit.setOnClickListener(v->image.fit());in.setOnClickListener(v->image.zoomBy(1.5f));
        for(Button control:new Button[]{out,fit,in})tools.addView(control,new LinearLayout.LayoutParams(dp(48),dp(48)));
        tools.addView(mode,new LinearLayout.LayoutParams(dp(100),dp(48)));
        Runnable showMode=()->{
            image.setVisibility(readerSource?View.GONE:View.VISIBLE);
            textScroll.setVisibility(readerSource?View.VISIBLE:View.GONE);
            mode.setText(readerSource?FileViewerActivity.this.getString(R.string.viewer_slide_view):FileViewerActivity.this.getString(R.string.viewer_slide_text));
            for(Button control:new Button[]{out,fit,in})control.setEnabled(!readerSource);
        };
        showMode.run();mode.setOnClickListener(v->{readerSource=!readerSource;showMode.run();});
        column.addView(tools,new LinearLayout.LayoutParams(-1,dp(48)));

        LinearLayout pages=row();pages.setGravity(Gravity.CENTER);pages.setBackgroundColor(CHROME);
        Button back=button(FileViewerActivity.this.getString(R.string.viewer_previous_slide)),next=button(FileViewerActivity.this.getString(R.string.viewer_next_slide));
        TextView position=text(FileViewerActivity.this.getString(R.string.viewer_slide, (page+1), pageCount),13,MUTED);
        position.setGravity(Gravity.CENTER);
        position.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        back.setEnabled(page>0);next.setEnabled(page+1<pageCount);
        back.setOnClickListener(v->{scrollY=0;changePage(page-1);});
        next.setOnClickListener(v->{scrollY=0;changePage(page+1);});
        pages.addView(back,new LinearLayout.LayoutParams(0,dp(48),1));
        pages.addView(position,new LinearLayout.LayoutParams(dp(94),dp(48)));
        pages.addView(next,new LinearLayout.LayoutParams(0,dp(48),1));
        column.addView(pages,new LinearLayout.LayoutParams(-1,dp(48)));
        formatGuideTarget=pages;
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
    }

    private void showWorksheet(OfficePreview.Worksheet worksheet){
        page=worksheet.index;pageCount=worksheet.names.size();
        LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        Button sheets=button(worksheet.title()+(pageCount>1?"  ▾":""));
        sheets.setSingleLine(true);sheets.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sheets.setContentDescription(pageCount>1?FileViewerActivity.this.getString(R.string.viewer_choose_worksheet_of, worksheet.title(), (page+1), pageCount):worksheet.title());
        if(pageCount>1)sheets.setOnClickListener(v->chooseWorksheet(worksheet));
        column.addView(sheets,new LinearLayout.LayoutParams(-1,dp(48)));
        formatGuideTarget=sheets;

        FrameLayout frame=new FrameLayout(this);
        View grid=CsvPreviewGrid.create(this,theme,worksheet,false);
        frame.addView(grid,new FrameLayout.LayoutParams(-1,-1));
        TextView values=text(worksheet.summary.isEmpty()?FileViewerActivity.this.getString(R.string.viewer_no_cells_in_this_worksheet_preview):worksheet.summary,readerSize,INK);
        values.setTypeface(android.graphics.Typeface.MONOSPACE);values.setTextIsSelectable(true);
        values.setPadding(dp(12),dp(10),dp(12),dp(12));simpleTextLayout(values);
        textScroll=readerScroll(null,values);textScroll.setFillViewport(true);
        textScroll.addView(values,new ScrollView.LayoutParams(-1,-2));
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
        frame.addView(textScroll,new FrameLayout.LayoutParams(-1,-1));
        column.addView(frame,new LinearLayout.LayoutParams(-1,0,1));

        LinearLayout tools=row();tools.setBackgroundColor(CHROME);tools.setGravity(Gravity.CENTER);
        Button mode=button(""),external=button(FileViewerActivity.this.getString(R.string.viewer_open_in_another_app));
        external.setOnClickListener(v->openExternal());
        tools.addView(mode,new LinearLayout.LayoutParams(0,dp(48),1));
        tools.addView(external,new LinearLayout.LayoutParams(0,dp(48),1));
        column.addView(tools,new LinearLayout.LayoutParams(-1,-2));
        Runnable show=()->{
            grid.setVisibility(readerSource?View.GONE:View.VISIBLE);
            textScroll.setVisibility(readerSource?View.VISIBLE:View.GONE);
            mode.setText(readerSource?FileViewerActivity.this.getString(R.string.viewer_grid):FileViewerActivity.this.getString(R.string.viewer_values_as_text));
        };
        show.run();mode.setOnClickListener(v->{readerSource=!readerSource;show.run();});
        details.setText(getString(R.string.release_workbook_details,metadata(),countLabel(R.plurals.release_worksheets,pageCount)));
        note(FileViewerActivity.this.getString(worksheet.limited ? R.string.viewer_partial_sheet_hint : R.string.viewer_saved_values_only_dates_can_appear_as_numbers));
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
    }

    private void chooseWorksheet(OfficePreview.Worksheet worksheet){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_worksheets));activeSheet=sheet;
        for(int i=0;i<worksheet.names.size();i++){
            int index=i;
            String title=worksheet.names.get(i);
            Button choice=button(title+(i==worksheet.index?"  ✓":""));
            choice.setSingleLine(true);choice.setEllipsize(android.text.TextUtils.TruncateAt.END);
            choice.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
            choice.setContentDescription(title+(i==worksheet.index?", selected":""));
            choice.setOnClickListener(v->{
                sheet.dismiss();
                if(index!=page){scrollY=0;changePage(index);}
            });
            sheet.content.addView(choice,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        sheet.show();
    }

    private void showEbook(EpubTextBook.Page ebook, java.util.List<EpubRasterImages.Picture> pictures) {
        page=ebook.index;pageCount=ebook.chapters.size();
        EpubReaderPanel[] panel=new EpubReaderPanel[1];
        panel[0]=new EpubReaderPanel(this,theme,ebook,pictures,readerSize,targets->readerScroll(null,targets),chapter->{
            if(chapter!=page&&chapter>=0&&chapter<pageCount){scrollY=0;changePage(chapter);}
        },delta->{
            readerSize=Math.max(12,Math.min(26,readerSize+delta));
            panel[0].setReadingSize(readerSize);
            getSharedPreferences("ui",0).edit().putInt("readerSize",readerSize).apply();
        },sheet->{
            if(activeSheet!=null)activeSheet.dismiss();
            activeSheet=sheet;
            sheet.setOnDismissListener(d->{if(activeSheet==sheet)activeSheet=null;});
        });
        textScroll=panel[0].scroll;
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
        previewContent.addView(panel[0],new FrameLayout.LayoutParams(-1,-1));
        details.setText(getString(R.string.release_epub_details,metadata()));
        if(ebook.limited)note(FileViewerActivity.this.getString(R.string.viewer_this_ebook_has_content_outside_the_supported_text));
    }

    private void showOffice(OfficePreview.Result office) {
        LinearLayout column = new LinearLayout(this); column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout sections=new LinearLayout(this); sections.setOrientation(LinearLayout.VERTICAL);
        sections.setPadding(dp(18),dp(12),dp(18),dp(24));
        String caveat=office.format==OfficePreview.Format.SHEET
                ?FileViewerActivity.this.getString(R.string.viewer_visible_worksheets_only_up_to_40_rows_and)
                :office.format==OfficePreview.Format.SLIDES
                    ?FileViewerActivity.this.getString(R.string.viewer_reads_text_in_presentation_order_images_layout_and)
                    :FileViewerActivity.this.getString(R.string.viewer_reads_the_main_document_text_and_simple_table);
        TextView mode=text(FileViewerActivity.this.getString(R.string.viewer_read_only_preview),13,MUTED);
        mode.setPadding(0,dp(4),0,dp(4));sections.addView(mode);
        TextView caption=text(caveat,12,MUTED);
        caption.setPadding(0,dp(3),0,dp(10)); sections.addView(caption);
        ArrayList<TextView> zoomable=new ArrayList<>();
        for(OfficePreview.Section section:office.sections){
            TextView title=text(section.title,15,INK);
            title.setTypeface(getResources().getFont(R.font.inter_semibold)); title.setPadding(0,dp(13),0,dp(5));
            if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
            title.setTextSize(readerSize);sections.addView(title);zoomable.add(title);
            TextView content=text(section.text,readerSize,INK);
            if(office.format==OfficePreview.Format.SHEET)content.setTypeface(android.graphics.Typeface.MONOSPACE);
            content.setTextIsSelectable(true); content.setLineSpacing(dp(4),1.05f); simpleTextLayout(content);
            sections.addView(content);zoomable.add(content);
        }
        textScroll=readerScroll(null,zoomable.toArray(new TextView[0])); textScroll.setFillViewport(true);
        textScroll.addView(sections,new ScrollView.LayoutParams(-1,-2));
        column.addView(textScroll,new LinearLayout.LayoutParams(-1,0,1));
        column.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
        LinearLayout dock=row();dock.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        dock.setBackgroundColor(CHROME);dock.setPadding(dp(16),dp(6),dp(16),dp(6));
        Button open=button(FileViewerActivity.this.getString(R.string.viewer_open_in_another_app));open.setPadding(dp(16),0,dp(16),0);
        open.setTextColor(theme.dark?theme.surface:Color.WHITE);open.setBackground(controlBackground(ACCENT,14));
        open.setOnClickListener(v->openExternal());formatGuideTarget=open;
        dock.addView(open,new LinearLayout.LayoutParams(-2,dp(48)));
        column.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
        details.setText(getString(R.string.ui_pair_inline,metadata(),office.format.label));
        if(office.limited)note(FileViewerActivity.this.getString(R.string.viewer_this_is_a_partial_summary_use_open_in));
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
    }

    private void showDelimitedTable(PreviewResult preview){
        CsvPreview.Result table=preview.table;
        LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        TextView summary=text((table.limited?"Preview: ":"")+table.rows.size()+" rows · "+table.columns+" columns",13,MUTED);
        summary.setPadding(dp(12),dp(8),dp(12),dp(8));
        column.addView(summary,new LinearLayout.LayoutParams(-1,-2));
        FrameLayout frame=new FrameLayout(this);
        View grid=CsvPreviewGrid.create(this,theme,table,false);
        frame.addView(grid,new FrameLayout.LayoutParams(-1,-1));
        TextView literal=text(preview.text.text.isEmpty()?FileViewerActivity.this.getString(R.string.viewer_this_file_is_empty):preview.text.text,readerSize,INK);
        literal.setTypeface(android.graphics.Typeface.MONOSPACE);literal.setTextIsSelectable(true);
        literal.setPadding(dp(12),dp(10),dp(12),dp(12));simpleTextLayout(literal);
        textScroll=readerScroll(null,literal);textScroll.setFillViewport(true);
        textScroll.addView(literal,new ScrollView.LayoutParams(-1,-2));
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
        frame.addView(textScroll,new FrameLayout.LayoutParams(-1,-1));
        column.addView(frame,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout tools=row();tools.setBackgroundColor(CHROME);tools.setGravity(Gravity.END);
        Button mode=button("");formatGuideTarget=mode;
        tools.addView(mode,new LinearLayout.LayoutParams(-2,dp(48)));
        Button external=button(FileViewerActivity.this.getString(R.string.viewer_open_in_another_app));external.setOnClickListener(v->openExternal());
        tools.addView(external,new LinearLayout.LayoutParams(-2,dp(48)));
        column.addView(tools,new LinearLayout.LayoutParams(-1,-2));
        Runnable show=()->{
            grid.setVisibility(readerSource?View.GONE:View.VISIBLE);
            textScroll.setVisibility(readerSource?View.VISIBLE:View.GONE);
            mode.setText(readerSource?FileViewerActivity.this.getString(R.string.viewer_table_view):FileViewerActivity.this.getString(R.string.viewer_source_text));
            if(readerSource&&preview.text.truncated)note(FileViewerActivity.this.getString(R.string.viewer_source_preview_limited_to_the_first_128_ki));
            else if(!readerSource&&table.limited)note(FileViewerActivity.this.getString(R.string.viewer_showing_a_limited_table_preview_open_the_full));
            else clearNotice();
        };
        show.run();mode.setOnClickListener(v->{readerSource=!readerSource;show.run();});
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
        details.setText(getString(R.string.ui_pair_inline,metadata(),table.format.label));
    }

    private void showDocument(PreviewResult preview) {
        formatGuideTarget=null;
        PreviewText.Result result=preview.text;LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout tools=row();tools.setBackground(panel(theme.card,16));tools.setPadding(dp(12),0,dp(4),0);
        TextView content=text("",readerSize,INK);content.setGravity(Gravity.TOP);content.setPadding(dp(14),dp(14),dp(16),dp(24));
        content.setTextIsSelectable(true);content.setLinkTextColor(ACCENT);simpleTextLayout(content);
        Button syntax=button("");syntax.setId(R.id.preview_syntax);syntax.setSingleLine(true);syntax.setEllipsize(TextUtils.TruncateAt.END);
        syntax.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);syntax.setPadding(dp(14),0,dp(14),0);
        syntax.setOnClickListener(v->chooseReaderLanguage(syntax,preview));
        Runnable bind=()->{
            boolean rich=!readerSource&&preview.formatted!=null;
            syntax.setVisibility(rich||preview.code==null||result.text.isEmpty()?View.GONE:View.VISIBLE);
            if(rich){
                content.setTypeface(getResources().getFont(R.font.inter));content.setLineSpacing(dp(4),1.12f);
                if(cleanerReview){
                    android.text.SpannableString passive=new android.text.SpannableString(preview.formatted);
                    for(android.text.style.ClickableSpan link:passive.getSpans(0,passive.length(),android.text.style.ClickableSpan.class))
                        passive.removeSpan(link);
                    content.setText(passive);
                    content.setMovementMethod(android.text.method.ArrowKeyMovementMethod.getInstance());
                }else{
                    content.setText(preview.formatted);
                    content.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
                }
            }else{
                // Selectable movement must be reinstalled when changing back from a rich document.
                content.setMovementMethod(android.text.method.ArrowKeyMovementMethod.getInstance());
                CodeSyntax.Model code=preview.code;
                if(code==null){content.setText(result.text.isEmpty()?FileViewerActivity.this.getString(R.string.viewer_this_file_is_empty):result.text);return;}
                syntax.setText(getString(readerLanguage==null?R.string.release_syntax_auto:R.string.release_syntax,code.language.label));
                syntax.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_syntax_highlighting, code.language.label, (readerLanguage==null?", automatic":"")));
                boolean plain=code.language==CodeSyntax.Language.PLAIN;
                content.setTypeface(kind==Kind.TEXT&&plain?getResources().getFont(R.font.inter):android.graphics.Typeface.MONOSPACE);
                content.setLineSpacing(dp(3),1.08f);
                int gutter=Math.max(dp(32),Math.round(content.getPaint().measureText("0000")*.8f)+dp(20));
                int tab=Math.round(content.getPaint().measureText("    "));
                content.setText(CodePreviewStyle.style(code,theme.dark,MUTED,gutter,dp(10),Math.max(1,tab)));
            }
            if(result.truncated)note(FileViewerActivity.this.getString(R.string.viewer_showing_the_first_128_ki_b_or_2));
            else if(!rich&&preview.code!=null&&preview.code.limited)note(FileViewerActivity.this.getString(R.string.viewer_syntax_colors_are_limited_for_dense_files_all));
            else clearNotice();
        };bind.run();
        if(preview.formatted!=null||kind==Kind.SVG){Button mode=button(kind==Kind.SVG?FileViewerActivity.this.getString(R.string.viewer_image):readerSource?FileViewerActivity.this.getString(R.string.viewer_read):FileViewerActivity.this.getString(R.string.viewer_source));
            mode.setContentDescription(kind==Kind.SVG?FileViewerActivity.this.getString(R.string.viewer_show_svg_image):readerSource?FileViewerActivity.this.getString(R.string.viewer_show_formatted_document):FileViewerActivity.this.getString(R.string.viewer_show_source_text));
            mode.setOnClickListener(v->{if(kind==Kind.SVG){readerSource=false;previewContent.removeAllViews();textScroll=null;showImage(preview);}
                else{readerSource=!readerSource;bind.run();mode.setText(readerSource?FileViewerActivity.this.getString(R.string.viewer_read):FileViewerActivity.this.getString(R.string.viewer_source));
                    mode.setContentDescription(readerSource?FileViewerActivity.this.getString(R.string.viewer_show_formatted_document):FileViewerActivity.this.getString(R.string.viewer_show_source_text));}});
            tools.addView(mode,new LinearLayout.LayoutParams(0,dp(48),1));}
        else tools.addView(text(result.encoding,12,MUTED),new LinearLayout.LayoutParams(0,dp(48),1));
        Button smaller=button(FileViewerActivity.this.getString(R.string.viewer_a)),larger=button(FileViewerActivity.this.getString(R.string.viewer_a_2));smaller.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_smaller_text));larger.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_larger_text));
        TextZoomScroll reader=readerScroll(()->{
            if((readerSource||preview.formatted==null)&&preview.code!=null){
                int first=content.getSelectionStart(),last=content.getSelectionEnd();
                bind.run();
                if(first>=0&&last>=0&&first!=last&&content.getText() instanceof android.text.Spannable
                        &&Math.max(first,last)<=content.length())
                    android.text.Selection.setSelection((android.text.Spannable)content.getText(),first,last);
            }
        },content);
        smaller.setOnClickListener(v->reader.step(-2));larger.setOnClickListener(v->reader.step(2));
        tools.addView(smaller,new LinearLayout.LayoutParams(dp(48),dp(48)));tools.addView(larger,new LinearLayout.LayoutParams(dp(48),dp(48)));
        ImageButton copy=actionIcon(R.drawable.ic_copy,FileViewerActivity.this.getString(R.string.viewer_copy_text),View.generateViewId());copy.setOnClickListener(v->{
            CharSequence copied=!readerSource&&preview.formatted!=null?preview.formatted:result.text;
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(name,copied));
        });tools.addView(copy);
        LinearLayout.LayoutParams toolsLayout=new LinearLayout.LayoutParams(-1,-2);
        toolsLayout.setMargins(dp(10),dp(10),dp(10),0);column.addView(tools,toolsLayout);
        LinearLayout.LayoutParams syntaxLayout=new LinearLayout.LayoutParams(-2,dp(48));
        syntaxLayout.setMargins(dp(10),0,dp(10),0);column.addView(syntax,syntaxLayout);
        textScroll=reader;textScroll.setFillViewport(true);textScroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        column.addView(textScroll,new LinearLayout.LayoutParams(-1,0,1));previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
        details.setText(metadata());
        textScroll.addOnLayoutChangeListener(new RestoreScroll(scrollY));
    }

    private void chooseReaderLanguage(View anchor,PreviewResult preview) {
        if(languageMenu!=null)languageMenu.dismiss();
        android.view.Menu menu=theme.popup(this,anchor).getMenu();
        menu.add(1,1,0,"Automatic ("+CodeSyntax.detect(name,preview.code.display).label+")");
        for(CodeSyntax.Language language:CodeSyntax.Language.values())
            menu.add(1,language.ordinal()+2,language.ordinal()+1,language.label);
        menu.setGroupCheckable(1,true,true);
        menu.findItem(readerLanguage==null?1:readerLanguage.ordinal()+2).setChecked(true);
        MenuDialog choices=new MenuDialog(this,theme,anchor,menu,"Syntax",label->{
            if(shown!=preview)return;
            for(int i=0;i<menu.size();i++){
                android.view.MenuItem item=menu.getItem(i);
                if(!label.contentEquals(item.getTitle()))continue;
                CodeSyntax.Language chosen=item.getItemId()==1?null:CodeSyntax.Language.values()[item.getItemId()-2];
                if(chosen!=readerLanguage){rememberView();readerLanguage=chosen;load();}
                break;
            }
        });
        languageMenu=choices;
        choices.setOnDismissListener(dialog->{if(languageMenu==choices)languageMenu=null;});
        choices.show();
    }
    private TextZoomScroll readerScroll(Runnable restyle,TextView... targets) {
        return new TextZoomScroll(this,readerSize,size->{
            readerSize=size;
            for(TextView target:targets)target.setTextSize(size);
            if(restyle!=null)restyle.run();
        },()->getSharedPreferences("ui",0).edit().putInt("readerSize",readerSize).apply(),targets);
    }

    @SuppressLint("WrongConstant")
    static void simpleTextLayout(TextView text) {
        // Layout's API 23 constant has the same value as the API 29 LineBreaker
        // constant used by SDK 36's annotation. Keep this call valid on API 26.
        text.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);
    }
    private static final class RestoreScroll implements View.OnLayoutChangeListener {
        private final int position;
        RestoreScroll(int position) { this.position = position; }
        @Override public void onLayoutChange(View view, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
            view.removeOnLayoutChangeListener(this); ((ScrollView) view).scrollTo(0, position);
        }
    }

    private boolean canInstallApk() {
        return !cleanerReview && kind == Kind.APK && shown != null && shown.apk != null
                && ApkInstallAction.supported() && shown.apk.canInstall();
    }

    private void installApk() {
        if (canInstallApk()) shown.apk.install(this);
    }

    private void showApk(ApkInstallAction.Details apk) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20),dp(12),dp(20),dp(16));
        TextView label = text(apk.label,20,INK);
        label.setTypeface(getResources().getFont(R.font.inter_semibold));
        body.addView(label,new LinearLayout.LayoutParams(-1,-2));
        TextView metadata = text(FileViewerActivity.this.getString(R.string.viewer_version_minimum_android_api_targets_api, apk.packageName, apk.version, apk.minSdk, apk.targetSdk),14,MUTED);
        metadata.setPadding(0,dp(8),0,dp(12));
        metadata.setTextIsSelectable(true);
        body.addView(metadata,new LinearLayout.LayoutParams(-1,-2));
        boolean installable = canInstallApk();
        if (installable) {
            body.addView(text(FileViewerActivity.this.getString(R.string.viewer_android_reviews_the_installation_only_install_apks_from),13,MUTED));
        } else {
            String reason = apk.installUnavailableReason();
            if (reason != null) body.addView(text(reason,13,MUTED));
        }
        addPreviewAction(body,FileViewerActivity.this.getString(R.string.viewer_inspect_apk),()->{
            if(shown==null||shown.apk!=apk||kind!=Kind.APK)return;
            if(activeSheet!=null)activeSheet.dismiss();
            AppSheet inspection=ApkInspectionSheet.create(this,apk,actions,closed->{if(activeSheet==closed)activeSheet=null;});
            activeSheet=inspection;inspection.show();
        });
        addPreviewAction(body,FileViewerActivity.this.getString(R.string.viewer_browse_package_contents),()->{
            if(shown!=null&&shown.apk==apk&&kind==Kind.APK)showApkContents(apk);
        });
        addPreviewAction(body,FileViewerActivity.this.getString(R.string.viewer_browse_dex_classes),this::browseDex);
        scroll.addView(body,new ScrollView.LayoutParams(-1,-2));
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        if (installable) {
            column.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
            LinearLayout actions=row();
            actions.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
            actions.setBackgroundColor(CHROME);
            actions.setPadding(dp(16),dp(6),dp(16),dp(6));
            Button install=button(FileViewerActivity.this.getString(R.string.viewer_install_apk));
            install.setTextColor(theme.dark?theme.surface:Color.WHITE);
            install.setBackground(controlBackground(ACCENT,14));
            install.setPadding(dp(18),0,dp(18),0);
            install.setOnClickListener(v->installApk());
            actions.addView(install,new LinearLayout.LayoutParams(-2,dp(48)));
            column.addView(actions,new LinearLayout.LayoutParams(-1,-2));
        }
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
    }

    private void showApkContents(ApkInstallAction.Details apk) {
        if(activeSheet!=null)activeSheet.dismiss();
        ApkContents panel=new ApkContents(apk);
        activeSheet=panel.sheet;
        panel.show();
    }

    private final class ApkContents {
        final ApkInstallAction.Details apk;
        final AppSheet sheet;
        final LinearLayout listingPanel, detailPanel;
        final TextView count;
        final android.widget.EditText filter;
        final EdgeFastScroll.List list;
        List<ZipDirectory.Entry> shownEntries=new ArrayList<>();
        ZipDirectory.Listing listing;
        Future<?> pending;
        private volatile java.util.Map.Entry<ZipDirectory.Entry,ApkResources.Table> verifiedResourceTable;
        private volatile ApkResources.Table xmlResourceNames;
        private volatile boolean xmlResourceTableTried;
        int request;
        boolean inDetail;

        ApkContents(ApkInstallAction.Details apk) {
            this.apk=apk;
            sheet=new AppSheet(FileViewerActivity.this,FileViewerActivity.this.getString(R.string.viewer_apk_contents),true);
            listingPanel=new LinearLayout(FileViewerActivity.this);
            listingPanel.setOrientation(LinearLayout.VERTICAL);
            detailPanel=new LinearLayout(FileViewerActivity.this);
            detailPanel.setOrientation(LinearLayout.VERTICAL);
            detailPanel.setVisibility(View.GONE);
            sheet.content.addView(listingPanel,new LinearLayout.LayoutParams(-1,0,1));
            sheet.content.addView(detailPanel,new LinearLayout.LayoutParams(-1,0,1));
            filter=new android.widget.EditText(FileViewerActivity.this);
            filter.setSingleLine(true);
            filter.setHint(FileViewerActivity.this.getString(R.string.viewer_filter_package_paths));
            filter.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_filter_package_paths));
            filter.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(200)});
            filter.setMinHeight(dp(48));
            filter.setTextSize(14);
            filter.setEnabled(false);
            filter.addTextChangedListener(new android.text.TextWatcher(){
                @Override public void beforeTextChanged(CharSequence text,int start,int count,int after){}
                @Override public void onTextChanged(CharSequence text,int start,int before,int count){ applyFilter(); }
                @Override public void afterTextChanged(android.text.Editable editable){}
            });
            listingPanel.addView(filter,new LinearLayout.LayoutParams(-1,-2));
            count=sheet.text(FileViewerActivity.this.getString(R.string.viewer_reading_package_directory),13,MUTED);
            count.setPadding(dp(4),dp(8),dp(4),dp(8));
            count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            listingPanel.addView(count,new LinearLayout.LayoutParams(-1,-2));
            list=new EdgeFastScroll.List(FileViewerActivity.this);list.enableReleasePick();
            list.setDivider(new android.graphics.drawable.ColorDrawable(theme.line));
            list.setDividerHeight(dp(1));
            list.labels=p->p>=0&&p<shownEntries.size()?shownEntries.get(p).name:"";
            list.setOnItemClickListener((p,v,i,id)->{if(i>=0&&i<shownEntries.size())showEntry(shownEntries.get(i));});
            listingPanel.addView(list,new LinearLayout.LayoutParams(-1,0,1));
            sheet.setBackNavigation(this::backToContents);
            sheet.setOnDismissListener(dialog->{
                cancel();
                clearDetail();
                if(activeSheet==sheet)activeSheet=null;
            });
        }

        void show() {
            listingPanel.setFocusableInTouchMode(true);
            listingPanel.requestFocus();
            sheet.show();
            sheet.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            int ticket=++request;
            try {
                pending=PREVIEWS.submit(()->{
                    ZipDirectory.Listing contents=null;
                    String error=null;
                    try (ParcelFileDescriptor.AutoCloseInputStream input=
                                 new ParcelFileDescriptor.AutoCloseInputStream(apk.openContents())) {
                        contents=ZipDirectory.read(input.getChannel());
                    } catch (Exception | OutOfMemoryError failure) {
                        error=FileViewerActivity.this.getString(R.string.viewer_this_package_directory_couldn_t_be_listed_reopen_the);
                    }
                    ZipDirectory.Listing result=contents;String message=error;
                    ui.post(()->{
                        if(!isCurrentSheet(sheet)||ticket!=request)return;
                        if(result==null){count.setText(message);return;}
                        listing=result;
                        filter.setEnabled(true);
                        applyFilter();
                    });
                });
            } catch(java.util.concurrent.RejectedExecutionException busy) {
                count.setText(R.string.ui_the_viewer_is_busy_reopen_package_contents_to_retry);
            }
        }

        private void applyFilter() {
            if(listing==null)return;
            String term=filter.getText().toString().trim().toLowerCase(Locale.ROOT);
            List<ZipDirectory.Entry> filtered=new ArrayList<>();
            for(ZipDirectory.Entry entry:listing.entries) {
                if(term.isEmpty()||entry.name.toLowerCase(Locale.ROOT).contains(term))filtered.add(entry);
            }
            shownEntries=filtered;
            list.setAdapter(new ArchiveAdapter(filtered,true));
            String found=NumberFormat.getIntegerInstance().format(filtered.size());
            String total=NumberFormat.getIntegerInstance().format(listing.totalEntries);
            if(listing.truncated)
                count.setText(getResources().getQuantityString(R.plurals.release_package_partial_matches,filtered.size(),
                        found,NumberFormat.getIntegerInstance().format(listing.entries.size()),total));
            else if(term.isEmpty()) count.setText(countLabel(R.plurals.release_package_entries,listing.totalEntries));
            else count.setText(getString(R.string.ui_pair_inline,countLabel(R.plurals.release_matches,filtered.size()),
                    countLabel(R.plurals.release_entries,listing.totalEntries)));
        }

        private void showEntry(ZipDirectory.Entry entry) {
            if(inDetail||!isCurrentSheet(sheet))return;
            cancel();
            inDetail=true;
            android.view.inputmethod.InputMethodManager ime=getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(ime!=null)ime.hideSoftInputFromWindow(filter.getWindowToken(),0);
            filter.clearFocus();
            listingPanel.setVisibility(View.GONE);
            detailPanel.setVisibility(View.VISIBLE);
            ScrollView scroller=new EdgeFastScroll.Document(FileViewerActivity.this);
            scroller.setFillViewport(false);
            LinearLayout body=new LinearLayout(FileViewerActivity.this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(dp(10),dp(6),dp(10),dp(12));
            TextView label=sheet.text(entry.name,16,INK);
            label.setTextIsSelectable(true);
            label.setTypeface(getResources().getFont(R.font.inter_semibold));
            body.addView(label,new LinearLayout.LayoutParams(-1,-2));
            TextView info=sheet.text(ApkPackageContents.type(entry)+(entry.directory?"":" · "+bytes(entry.size)),13,MUTED);
            info.setPadding(0,dp(6),0,dp(12));
            body.addView(info,new LinearLayout.LayoutParams(-1,-2));
            TextView status=sheet.text("",14,INK);
            status.setTextIsSelectable(true);
            simpleTextLayout(status);
            body.addView(status,new LinearLayout.LayoutParams(-1,-2));
            scroller.addView(body,new ScrollView.LayoutParams(-1,-2));
            detailPanel.addView(scroller,new LinearLayout.LayoutParams(-1,0,1));
            Button back=button(FileViewerActivity.this.getString(R.string.viewer_back_to_package_contents));
            back.setOnClickListener(v->backToContents());
            detailPanel.addView(back,new LinearLayout.LayoutParams(-1,dp(48)));
            ApkPackageContents.Format format=ApkPackageContents.format(entry);
            if(format==ApkPackageContents.Format.NONE) {
                status.setText(ZipDirectory.isDexEntry(entry.name)
                        ?FileViewerActivity.this.getString(R.string.viewer_go_back_to_the_apk_and_use_browse)
                        :FileViewerActivity.this.getString(R.string.viewer_only_the_name_and_type_are_available_for));
                return;
            }
            status.setText(R.string.ui_loading_read_only_preview);
            if(format==ApkPackageContents.Format.XML||format==ApkPackageContents.Format.RESOURCE_TABLE)
                status.setTypeface(android.graphics.Typeface.MONOSPACE);
            int ticket=++request;
            try {
                pending=PREVIEWS.submit(()->{
                    Object rendered=null;String error=null;
                    try (ParcelFileDescriptor.AutoCloseInputStream input=
                                 new ParcelFileDescriptor.AutoCloseInputStream(apk.openContents())) {
                        java.nio.channels.FileChannel channel=input.getChannel();
                        if(format==ApkPackageContents.Format.RESOURCE_TABLE){
                            rendered=readResourceTable(channel,entry).describe();
                        }else{
                            byte[] data=ApkPackageContents.readVerified(channel,entry,format);
                            if(format==ApkPackageContents.Format.XML){
                                ApkResources.Table table=ApkBinaryXml.looksLike(data)?resourcesForXml(channel):null;
                                rendered=ApkPackageContents.decodeXml(data,table);
                            }else rendered=readArchiveEntry(new java.io.ByteArrayInputStream(data),
                                            format==ApkPackageContents.Format.TEXT?Kind.TEXT:Kind.IMAGE,data.length);
                        }
                    } catch (Exception | OutOfMemoryError failure) {
                        error=archivePreviewError(failure);
                    }
                    Object ready=rendered;String message=error;
                    ui.post(()->{
                        if(!isCurrentSheet(sheet)||ticket!=request||!inDetail) {
                            recycle(ready);
                            return;
                        }
                        if(ready instanceof android.graphics.drawable.BitmapDrawable) {
                            body.removeView(status);
                            android.graphics.drawable.BitmapDrawable drawable=(android.graphics.drawable.BitmapDrawable)ready;
                            ImageView image=new ImageView(FileViewerActivity.this);
                            image.setContentDescription(entry.name);
                            image.setAdjustViewBounds(true);
                            image.setMaxHeight(dp(400));
                            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                            image.setImageDrawable(drawable);
                            body.addView(image,new LinearLayout.LayoutParams(-1,-2));
                        } else {
                            status.setText(ready instanceof CharSequence?(CharSequence)ready:
                                    message==null?FileViewerActivity.this.getString(R.string.viewer_this_package_entry_couldn_t_be_previewed):message);
                        }
                    });
                });
            } catch(java.util.concurrent.RejectedExecutionException busy) {
                status.setText(R.string.ui_the_viewer_is_busy_go_back_and_tap_this_entry);
            }
        }

        private ApkResources.Table readResourceTable(java.nio.channels.FileChannel channel,ZipDirectory.Entry entry)
                throws IOException{
            java.util.Map.Entry<ZipDirectory.Entry,ApkResources.Table> cached=verifiedResourceTable;
            if(cached!=null&&cached.getKey()==entry)return cached.getValue();
            ApkResources.Table table=ApkResources.read(ApkPackageContents.readVerified(
                    channel,entry,ApkPackageContents.Format.RESOURCE_TABLE));
            PreviewText.cancelled();
            verifiedResourceTable=new java.util.AbstractMap.SimpleImmutableEntry<>(entry,table);
            return table;
        }

        private ApkResources.Table resourcesForXml(java.nio.channels.FileChannel channel){
            if(xmlResourceTableTried||listing==null)return xmlResourceNames;
            ZipDirectory.Entry match=null;
            try{
                int inspected=0;
                for(ZipDirectory.Entry entry:listing.entries){
                    if((inspected++&511)==0)PreviewText.cancelled();
                    if(!"resources.arsc".equals(entry.name))continue;
                    // Multiple ZIP entries with the same name are ambiguous.
                    if(match!=null){xmlResourceTableTried=true;return null;}
                    match=entry;
                }
                if(match!=null)xmlResourceNames=readResourceTable(channel,match);
            }catch(IOException unavailable){
                // A missing, malformed, oversized or unresolved table never prevents XML preview.
            }
            if(!Thread.currentThread().isInterrupted())xmlResourceTableTried=true;
            return xmlResourceNames;
        }

        private void recycle(Object rendered) {
            if(rendered instanceof android.graphics.drawable.BitmapDrawable)
                ((android.graphics.drawable.BitmapDrawable)rendered).getBitmap().recycle();
        }

        private void clearDetail() {
            detailPanel.removeAllViews();
        }

        private boolean backToContents() {
            if(!inDetail)return false;
            cancel();
            clearDetail();
            inDetail=false;
            detailPanel.setVisibility(View.GONE);
            listingPanel.setVisibility(View.VISIBLE);
            listingPanel.requestFocus();
            return true;
        }

        private void cancel() {
            request++;
            if(pending!=null) {
                pending.cancel(true);
                if(pending instanceof Runnable)PREVIEWS.remove((Runnable)pending);
                pending=null;
            }
        }
    }

    private void showDexEntry() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(12), dp(20), dp(16));
        body.addView(text(FileViewerActivity.this.getString(R.string.viewer_dalvik_bytecode), 20, INK));
        body.addView(text(FileViewerActivity.this.getString(R.string.viewer_read_smali_without_running_or_changing_this_file), 14, MUTED));
        addPreviewAction(body, FileViewerActivity.this.getString(R.string.viewer_browse_dex_classes), this::browseDex);
        previewContent.addView(body, new FrameLayout.LayoutParams(-1, -2));
    }

    private void browseDex() {
        if (cleanerReview || shown == null || shown.identity == null || (kind != Kind.APK && kind != Kind.DEX)) return;
        startActivity(DexViewerActivity.intent(this, uri, name, path, shown.identity,
                session != null && session.root, kind == Kind.APK));
    }

    private boolean canExtract() {
        if (cleanerReview || shown == null) return false;
        if (kind == Kind.STREAM_ARCHIVE) return StreamArchiveExtraction.format(name) != null
                && shown.size<=ArchiveExtraction.MAX_BYTES && (shown.tar==null||!shown.tar.requiresDedicatedApp());
        if (kind == Kind.SEVEN_Z) return shown.sevenZip != null && shown.sevenZip.count > 0;
        return kind == Kind.ZIP && shown.archive != null && !shown.archive.truncated
                && !shown.archive.entries.isEmpty() && ArchiveExtraction.supports(extension(name));
    }

    private void chooseExtraction() {
        if (!canExtract() || extracting) return;
        if (activeSheet != null) activeSheet.dismiss();
        AppSheet sheet = new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_extract_archive));
        activeSheet = sheet;
        sheet.setOnDismissListener(dialog->{
            if(extractFolderPicker!=null){extractFolderPicker.dismiss();extractFolderPicker=null;}
            if(activeSheet==sheet)activeSheet=null;
        });
        String downloads = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS).getAbsolutePath();
        String parent = path.isEmpty() ? null : new java.io.File(path).getParent();
        // Never use root to create output. Shared storage roots in the index can use the backing path.
        String shared = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        if (parent != null && shared.startsWith("/storage/emulated/")) {
            String backing = "/data/media/" + new java.io.File(shared).getName();
            if (parent.equals(backing) || parent.startsWith(backing + "/"))
                parent = shared + parent.substring(backing.length());
        }
        StreamArchiveExtraction.Format stream = StreamArchiveExtraction.format(name);
        String base = (stream == null ? name.substring(0,Math.max(0,name.lastIndexOf('.'))) : stream.stem(name)).trim();
        try { ArchiveExtraction.validateLeaf(base); }
        catch (IOException invalid) { base = "Extracted files"; }
        sheet.content.addView(sheet.text(FileViewerActivity.this.getString(R.string.viewer_files_go_into_a_new_folder_nothing_existing),13,MUTED));
        android.widget.EditText destination = new android.widget.EditText(this);
        destination.setSingleLine(true);
        destination.setText(parent == null || parent.startsWith("/data/") ? downloads : parent);
        destination.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_destination_folder));
        android.widget.EditText folder = new android.widget.EditText(this);
        folder.setSingleLine(true);
        folder.setText(base);
        folder.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_new_folder_name));
        sheet.content.addView(sheet.text(FileViewerActivity.this.getString(R.string.viewer_destination_folder),13,MUTED));
        LinearLayout destinationRow=row();
        destinationRow.addView(destination,new LinearLayout.LayoutParams(0,-2,1));
        ImageButton browse=actionIcon(R.drawable.ic_folder,FileViewerActivity.this.getString(R.string.viewer_browse_extraction_destination),View.generateViewId());
        browse.setImageTintList(android.content.res.ColorStateList.valueOf(UiTheme.fileColor(this,2)));
        browse.setOnClickListener(v->chooseExtractionFolder(destination));
        destinationRow.addView(browse,new LinearLayout.LayoutParams(dp(48),dp(48)));
        sheet.content.addView(destinationRow);
        sheet.content.addView(sheet.text(FileViewerActivity.this.getString(R.string.viewer_new_folder_name),13,MUTED));
        sheet.content.addView(folder,new LinearLayout.LayoutParams(-1,-2));
        sheet.action(FileViewerActivity.this.getString(R.string.viewer_cancel),false,false,sheet::dismiss);
        Button extract = sheet.action(FileViewerActivity.this.getString(R.string.viewer_extract_here),true,false,null);
        extract.setOnClickListener(view->{
            String to = destination.getText().toString().trim(), leaf = folder.getText().toString().trim();
            try { FileOperationWorker.requirePath(to); }
            catch (IOException invalid) { destination.setError(FileViewerActivity.this.getString(R.string.viewer_enter_an_absolute_folder_path)); return; }
            try { ArchiveExtraction.validateLeaf(leaf); }
            catch (IOException invalid) { folder.setError(FileViewerActivity.this.getString(R.string.viewer_enter_a_safe_folder_name)); return; }
            sheet.dismiss();
            extractArchive(to,leaf);
        });
        sheet.show();
    }

    // Canonicalize the user's /sdcard alias to the platform's current storage root.
    @SuppressWarnings("SdCardPath")
    private void chooseExtractionFolder(android.widget.EditText destination){
        if(extractFolderPicker!=null)return;
        FileIndex index=FileIndex.get(this);
        String internal=android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        java.util.function.UnaryOperator<String> normalize=path->{
            if(path==null||!path.startsWith("/"))return null;
            String direct=new File(path).toPath().normalize().toString();
            if(direct.equals("/sdcard")||direct.startsWith("/sdcard/"))direct=internal+direct.substring(7);
            try{return FileOperationWorker.requirePath(direct);}catch(IOException invalid){return null;}
        };
        java.util.Map<String,String> locations=new java.util.LinkedHashMap<>();
        locations.put(internal,FileViewerActivity.this.getString(R.string.viewer_internal_storage));
        for(String root:index.roots()){
            String path=normalize.apply(root);
            if(path!=null&&path.startsWith("/storage/")&&!path.equals("/storage/emulated"))
                locations.putIfAbsent(path,new File(path).getName());
        }
        java.util.function.Predicate<String> allowed=path->{
            if(path==null)return false;
            for(String volume:locations.keySet())if(path.equals(volume)||path.startsWith(volume+"/")){
                String child=path.substring(volume.length());
                return !child.equals("/Android/data")&&!child.startsWith("/Android/data/")
                        &&!child.equals("/Android/obb")&&!child.startsWith("/Android/obb/");
            }
            return false;
        };
        extractFolderPicker=new FolderPathDialog(this,index,FileViewerActivity.this.getString(R.string.viewer_choose_extraction_folder),destination.getText().toString().trim(),normalize,
                destination::setText,()->extractFolderPicker=null,locations,allowed,false,true,false);
        extractFolderPicker.show();
    }

    private void extractArchive(String destination,String leaf) {
        if (!canExtract() || extracting) return;
        extracting = true;
        Context context = getApplicationContext();
        String sourcePath = path, identity = shown.identity, sourceName = name;
        StreamArchiveExtraction.Format stream = StreamArchiveExtraction.format(sourceName);
        boolean seven = kind == Kind.SEVEN_Z;
        Uri source = uri;
        boolean root = session != null && session.root;
        note(FileViewerActivity.this.getString(R.string.viewer_extracting_into, leaf));
        try {
            actions.execute(()->{
                String error = null;
                java.nio.file.Path temporary = null;
                try {
                    temporary = java.nio.file.Files.createTempDirectory(context.getCacheDir().getCanonicalFile().toPath(),"archive-stage-");
                    java.nio.file.Path staged = java.nio.file.Files.createDirectory(temporary.resolve(leaf));
                    try (ParcelFileDescriptor descriptor = source == null ? SafeFileAccess.open(context,sourcePath,root)
                            : context.getContentResolver().openFileDescriptor(source,"r")) {
                        if (descriptor == null || !identity.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()))))
                            throw new IOException("The archive changed. Reopen it before extracting.");
                        try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                                ParcelFileDescriptor.dup(descriptor.getFileDescriptor()))) {
                            if (seven) SevenZipArchive.extract(input.getChannel(),staged);
                            else if (stream == null) ArchiveExtraction.extract(input.getChannel(),staged);
                            else StreamArchiveExtraction.extract(input.getChannel(),sourceName,stream,staged);
                        }
                        if (!identity.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()))))
                            throw new IOException("The archive changed during extraction. Nothing was extracted.");
                    }
                    FileClipboard.Snapshot snapshot = FileClipboard.capture(context,java.util.Collections.singletonList(
                            new FileEntry(staged.toString(),true,0,-1)),false,false);
                    org.json.JSONObject result = FileOperationWorker.runLocal(context,snapshot.request(destination),()->false,null);
                    if (!result.optBoolean("ok")) throw new IOException(result.optString("error","Could not write to this folder."));
                    try {
                        FileIndex.get(context).reconcilePaths(java.util.Collections.singletonList(destination+"/"+leaf));
                    } catch (Exception ignored) { /* The completed output is still available in Files. */ }
                } catch (Exception failure) {
                    error = failure instanceof IOException && failure.getMessage() != null
                            ? FailureText.display(FileViewerActivity.this, failure.getMessage()) : FileViewerActivity.this.getString(R.string.viewer_could_not_extract_to_this_folder_check_file_access);
                } finally {
                    if (temporary != null) ArchiveExtraction.removeStaging(temporary);
                }
                final String problem = error;
                ui.post(()->{
                    extracting = false;
                    if (destroyed || isFinishing()) return;
                    String message = problem == null ? getString(R.string.viewer_extracted_to, destination + "/" + leaf) : problem;
                    if (sourcePath.equals(path)) note(message);
                    else Toast.makeText(this,message,Toast.LENGTH_LONG).show();
                });
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            extracting = false; note(FileViewerActivity.this.getString(R.string.viewer_file_access_is_busy_try_again));
        }
    }

    private void showSevenZip(SevenZipArchive.Listing listing) {
        ArchiveFolderTree tree=new ArchiveFolderTree();
        for(SevenZipArchive.Entry entry:listing.entries)
            tree.add(entry.name,entry.directory,entry,!entry.directory&&entry.size<=ArchiveEntryFile.MAX_BYTES,
                    bytes(Math.max(0,entry.size)));
        showArchiveFolders(tree,listing.entries.size()<listing.count
                ?"Showing "+listing.entries.size()+" of "+listing.count+" archive records.":"",listing.count,node->{
            SevenZipArchive.Entry entry=(SevenZipArchive.Entry)node.entry;
            long length=Math.max(0,entry.size);
            showArchiveMember(node.leaf,length,(app,channel)->ArchiveEntryFile.write(app,length,
                    output->SevenZipArchive.copyEntry(channel,entry,output)));
        });
    }

    private void showStreamArchive(StreamArchiveExtraction.Format format,TarArchiveListing.Listing listing) {
        if(format==null){failure(FileViewerActivity.this.getString(R.string.viewer_this_archive_format_could_not_be_identified));return;}
        if(listing==null){
            LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
            String filename=StreamArchiveExtraction.decompressedName(name);
            LinearLayout info=new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);info.setPadding(dp(20),dp(16),dp(20),dp(10));
            TextView intro=text(getString(R.string.gzip_preview_contains,filename),15,INK);
            intro.setTextIsSelectable(true);
            info.addView(intro);
            Kind payload=kindFor(filename,mimeFor(filename));
            boolean readable=payload!=Kind.APK&&payload!=Kind.OTHER;
            boolean fits=shown!=null&&shown.size<=GzipPayloadPreview.MAX_BYTES;
            boolean eligible=fits&&readable;
            int copy=eligible?R.string.gzip_preview_hint:!readable?R.string.gzip_preview_unsupported:R.string.gzip_preview_limit;
            TextView description=text(getString(copy),13,MUTED);
            description.setPadding(0,dp(6),0,dp(8));
            info.addView(description);
            if(eligible)addPreviewAction(info,getString(R.string.gzip_preview_open),()->showArchiveMember(filename,-1,(app,channel)->{
                GzipPayloadPreview.Plan plan=GzipPayloadPreview.inspect(channel);
                return ArchiveEntryFile.write(app,plan.decoded,output->GzipPayloadPreview.inflate(channel,plan,output));
            }));
            column.addView(info,new LinearLayout.LayoutParams(-1,0,1));
            if(canExtract())showExtractDock(column);
            previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
            return;
        }
        ArchiveFolderTree tree=new ArchiveFolderTree();
        for(TarArchiveListing.Member member:listing.entries){
            boolean eligible=TarArchiveListing.canPreview(member,format.gzip)
                    &&(!format.gzip||shown!=null&&shown.size<=TarArchiveListing.MAX_COMPRESSED);
            tree.add(member.name,member.directory,member,eligible,member.special?FileViewerActivity.this.getString(R.string.viewer_special_file_review_only):bytes(member.size));
        }
        String partial="";
        switch(listing.stop){
            case COMPLETE:break;
            case ENTRY_LIMIT:partial=getResources().getQuantityString(R.plurals.viewer_archive_records,listing.entries.size(),listing.entries.size());break;
            case READ_LIMIT:partial=FileViewerActivity.this.getString(R.string.viewer_the_archive_preview_reached_its_scan_limit);break;
            default:partial=FileViewerActivity.this.getString(R.string.viewer_an_unsupported_record_stopped_the_listing);
        }
        if(listing.specialEntries)partial=joinArchiveNotes(partial,FileViewerActivity.this.getString(R.string.viewer_links_and_special_files_cannot_be_opened_here));
        showArchiveFolders(tree,partial,listing.stop==TarArchiveListing.Stop.COMPLETE?listing.entries.size():-1,node->{
            TarArchiveListing.Member member=(TarArchiveListing.Member)node.entry;
            showArchiveMember(node.leaf,member.size,(app,channel)->ArchiveEntryFile.write(app,member.size,
                    output->TarArchiveListing.copyEntry(channel,format.gzip,member,output)));
        });
    }

    private void showArchive(ZipDirectory.Listing listing) {
        ArchiveFolderTree tree=new ArchiveFolderTree();
        for(ZipDirectory.Entry entry:listing.entries){
            boolean eligible=!entry.encrypted&&!entry.special;
            String detail=bytes(entry.size)+(entry.encrypted?" · encrypted":entry.special?" · special file":"");
            String exact=entry.rawName;
            // An archive link written with a trailing slash must not become a directory ancestor.
            if(entry.directory&&entry.special&&exact!=null&&exact.endsWith("/"))exact=exact.substring(0,exact.length()-1);
            tree.add(exact,entry.directory&&!entry.special,entry,eligible,detail);
        }
        showArchiveFolders(tree,listing.truncated
                ?"Showing "+listing.entries.size()+" of "+listing.totalEntries+" archive records.":"",listing.totalEntries,
                node->showArchiveEntry((ZipDirectory.Entry)node.entry));
    }

    private static String joinArchiveNotes(String first,String second){return first.isEmpty()?second:first+" "+second;}
    private void showArchiveFolders(ArchiveFolderTree tree,String partial,long recordCount,
                                    java.util.function.Consumer<ArchiveFolderTree.Node> open){
        archiveOpen=open;
        archiveLocation=tree.folder(archiveFolder);archiveFolder=archiveLocation.path();
        archivePartial=partial;
        if(tree.omitted)archivePartial=joinArchiveNotes(archivePartial,FileViewerActivity.this.getString(R.string.viewer_unsafe_or_ambiguous_paths_were_hidden));
        if(tree.bounded)archivePartial=joinArchiveNotes(archivePartial,FileViewerActivity.this.getString(R.string.viewer_some_folders_exceed_the_preview_limit));
        if(recordCount>=0)details.setText(getString(R.string.ui_pair_inline,metadata(),countLabel(R.plurals.release_entries,recordCount)));
        LinearLayout column=new LinearLayout(this);column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout breadcrumbBar=row();
        archiveUp=actionIcon(R.drawable.ic_back,FileViewerActivity.this.getString(R.string.viewer_up_one_archive_folder),View.NO_ID);
        archiveUp.setOnClickListener(v->{if(archiveLocation!=null)moveArchiveFolder(archiveLocation.parent);});
        breadcrumbBar.addView(archiveUp,new LinearLayout.LayoutParams(dp(48),dp(48)));
        archiveBreadcrumb=new android.widget.HorizontalScrollView(this){
            @Override public boolean dispatchTouchEvent(MotionEvent event){
                if(event.getActionMasked()==MotionEvent.ACTION_DOWN)requestDisallowInterceptTouchEvent(true);
                return super.dispatchTouchEvent(event);
            }
        };
        archiveBreadcrumb.setHorizontalScrollBarEnabled(false);archiveBreadcrumb.setFillViewport(true);
        breadcrumbBar.addView(archiveBreadcrumb,new LinearLayout.LayoutParams(0,dp(48),1));
        column.addView(breadcrumbBar,new LinearLayout.LayoutParams(-1,dp(48)));
        column.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
        if(!archivePartial.isEmpty()){
            TextView limits=text(FileViewerActivity.this.getString(R.string.viewer_partial_listing, archivePartial),12,MUTED);
            limits.setPadding(dp(16),dp(6),dp(16),dp(5));
            column.addView(limits,new LinearLayout.LayoutParams(-1,-2));
        }
        FrameLayout body=new FrameLayout(this);
        EdgeFastScroll.List entries=new EdgeFastScroll.List(this);
        entries.enableReleasePick();archiveList=entries;
        archiveList.setPadding(dp(12),dp(3),dp(12),dp(6));
        archiveList.setDivider(new android.graphics.drawable.ColorDrawable(theme.line));
        archiveList.setDividerHeight(dp(1));
        body.addView(archiveList,new FrameLayout.LayoutParams(-1,-1));
        archiveEmpty=text("",14,MUTED);archiveEmpty.setGravity(Gravity.CENTER);
        body.addView(archiveEmpty,new FrameLayout.LayoutParams(-1,-1));
        column.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        if(canExtract())showExtractDock(column);
        previewContent.addView(column,new FrameLayout.LayoutParams(-1,-1));
        refreshArchiveFolder();
    }
    private void moveArchiveFolder(ArchiveFolderTree.Node target){
        if(archiveLocation==null||target==null||target==archiveLocation||!target.folder||target.blocked)return;
        rememberArchiveMark();
        archiveLocation=target;archiveFolder=target.path();
        refreshArchiveFolder();
    }
    private void rememberArchiveMark(){
        if(archiveList==null||archiveLocation==null||archiveList.getChildCount()==0)return;
        View first=archiveList.getChildAt(0);
        // Accept a visible row only if it was bound to the current adapter's folder.
        if(first.getTag()!=archiveLocation)return;
        // Android restores relative to effective list padding, not absolute child top.
        int offset=first.getTop()-archiveList.getListPaddingTop();
        archiveFolderScroll.put(archiveFolder,new int[]{archiveList.getFirstVisiblePosition(),offset});
    }
    private void resetArchiveNavigation(){
        archiveList=null;archiveLocation=null;archiveBreadcrumb=null;archiveEmpty=null;archiveUp=null;archiveOpen=null;archivePartial=null;
    }
    private void refreshArchiveFolder(){
        if(archiveLocation==null||archiveList==null)return;
        EdgeFastScroll.List entries=(EdgeFastScroll.List)archiveList;
        List<ArchiveFolderTree.Node> rows=archiveLocation.visible();
        entries.labels=p->p>=0&&p<rows.size()?rows.get(p).leaf:"";
        archiveList.setAdapter(new ArchiveFolderAdapter(rows));
        archiveList.setOnItemClickListener((parent,view,position,id)->{
            if(position<0||position>=rows.size())return;
            ArchiveFolderTree.Node node=rows.get(position);
            if(node.folder)moveArchiveFolder(node);
            else if(node.enabled&&archiveOpen!=null)archiveOpen.accept(node);
        });
        int[] mark=archiveFolderScroll.get(archiveFolder);
        if(mark!=null&&!rows.isEmpty())archiveList.setSelectionFromTop(Math.max(0,Math.min(mark[0],rows.size()-1)),mark[1]);
        archiveEmpty.setText(!archivePartial.isEmpty()?FileViewerActivity.this.getString(R.string.viewer_no_items_shown_here)
                :archiveLocation.parent==null?FileViewerActivity.this.getString(R.string.viewer_this_archive_is_empty):FileViewerActivity.this.getString(R.string.viewer_this_folder_is_empty));
        archiveEmpty.setVisibility(rows.isEmpty()?View.VISIBLE:View.GONE);
        drawArchiveBreadcrumb();
    }
    private void drawArchiveBreadcrumb(){
        archiveBreadcrumb.removeAllViews();
        LinearLayout trail=row();trail.setGravity(Gravity.CENTER_VERTICAL);trail.setPadding(dp(8),0,dp(8),0);
        java.util.ArrayDeque<ArchiveFolderTree.Node> hierarchy=new java.util.ArrayDeque<>();
        for(ArchiveFolderTree.Node node=archiveLocation;node!=null;node=node.parent)hierarchy.addFirst(node);
        archiveUp.setVisibility(archiveLocation.parent!=null?View.VISIBLE:View.GONE);
        int index=0;
        for(ArchiveFolderTree.Node node:hierarchy){
            if(index++>0){TextView split=text("›",14,MUTED);split.setPadding(dp(3),0,dp(3),0);trail.addView(split);}
            String label=node.parent==null?FileViewerActivity.this.getString(R.string.viewer_archive):node.leaf;
            TextView crumb=text(label,13,node==archiveLocation?INK:theme.accent);
            crumb.setSingleLine(true);crumb.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            crumb.setMaxWidth(dp(188));crumb.setMinHeight(dp(48));crumb.setGravity(Gravity.CENTER_VERTICAL);
            crumb.setPadding(dp(8),0,dp(8),0);
            if(node!=archiveLocation){
                crumb.setContentDescription(node.parent==null?FileViewerActivity.this.getString(R.string.viewer_archive_root):FileViewerActivity.this.getString(R.string.viewer_open_folder, label));
                crumb.setOnClickListener(v->moveArchiveFolder(node));
            }
            trail.addView(crumb,new LinearLayout.LayoutParams(-2,dp(48)));
        }
        android.widget.HorizontalScrollView target=archiveBreadcrumb;
        target.addView(trail,new FrameLayout.LayoutParams(-2,-1));
        target.post(()->{
            if(archiveBreadcrumb!=target||trail.getParent()!=target)return;
            int end=Math.max(0,trail.getWidth()-target.getWidth());
            target.scrollTo(target.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL?0:end,0);
        });
    }

    private void showExtractDock(LinearLayout column) {
        // Keep the primary control aligned with the sheet's right-hand confirmation.
        column.addView(viewerRule(),new LinearLayout.LayoutParams(-1,dp(1)));
        LinearLayout dock = row();
        dock.setPadding(dp(20),dp(8),dp(20),dp(12));
        int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(24),dp(560));
        LinearLayout.LayoutParams dockLayout = new LinearLayout.LayoutParams(Math.max(dp(48),width),-2);
        dockLayout.gravity = Gravity.CENTER_HORIZONTAL;
        column.addView(dock,dockLayout);
        dock.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));
        Button extract = button(column.getContext().getString(R.string.viewer_extract_all));
        extract.setTextColor(theme.dark ? theme.surface : Color.WHITE);
        extract.setBackground(controlBackground(theme.accent,14));
        extract.setOnClickListener(v->chooseExtraction());
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(0,dp(48),1);
        action.setMarginStart(dp(10));
        dock.addView(extract,action);
    }

    private void showArchiveEntry(ZipDirectory.Entry entry) {
        if (shown == null) return;
        if (!cleanerReview && session != null && shown.localArchive && uri == null
                && shown.size <= ZipTextEditStage.MAX_ARCHIVE_BYTES && ArchiveEditedCopy.eligible(path, entry)) {
            if (activeSheet != null) activeSheet.dismiss();
            String archive = path, identity = shown.identity;
            int expected = generation;
            activeSheet = ArchiveTextEditor.open(this, PREVIEWS, archive, identity, entry.rawName,
                    closed -> { if (activeSheet == closed) activeSheet = null; },
                    () -> { if (generation == expected && archive.equals(path)) previewArchiveEntry(entry); },
                    () -> { if (generation == expected && archive.equals(path)) load(); });
            return;
        }
        previewArchiveEntry(entry);
    }

    private void previewArchiveEntry(ZipDirectory.Entry entry) {
        if (shown == null) return;
        if (activeSheet != null) activeSheet.dismiss();
        String entryName = entry.name.substring(entry.name.lastIndexOf('/') + 1);
        Kind format = kindFor(entryName, mimeFor(entryName));
        if (format == Kind.AUDIO || format == Kind.VIDEO || format == Kind.OFFICE || format==Kind.EBOOK || CsvPreview.format(entryName)!=null
                || format == Kind.ZIP || format == Kind.SEVEN_Z || format == Kind.STREAM_ARCHIVE) {
            openArchivePreview(entry,entryName);
            return;
        }
        AppSheet sheet = new AppSheet(this, entryName, format == Kind.PDF);
        activeSheet = sheet;
        TextView location = sheet.text(name + "  ›  " + entry.name + "  ·  " + bytes(entry.size), 12, MUTED);
        location.setTextIsSelectable(true);
        location.setMaxLines(2);
        location.setPadding(0, 0, 0, dp(8));
        sheet.content.addView(location, new LinearLayout.LayoutParams(-1, -2));
        TextView status = sheet.text(FileViewerActivity.this.getString(R.string.viewer_loading_preview), 14, INK);
        sheet.content.addView(status);
        String archivePath = path;
        String identity = shown.identity;
        Uri archiveUri = uri;
        boolean root = session != null && session.root;
        Context context = getApplicationContext();
        CancellationSignal signal = new CancellationSignal();
        ArchivePdfReader reader = format == Kind.PDF ? new ArchivePdfReader(sheet, status, entryName) : null;
        if (!cleanerReview && !entry.encrypted && (entry.method == 0 || entry.method == 8) && entry.size <= ArchiveEntryFile.MAX_BYTES) {
            ImageButton share = actionIcon(R.drawable.ic_share, FileViewerActivity.this.getString(R.string.viewer_share_archive_entry), View.NO_ID);
            share.setOnClickListener(v -> {
                share.setEnabled(false);
                try {
                    actions.execute(() -> {
                        Uri grant = null;
                        String error = null;
                        try {
                            grant = RootFileProvider.issueArchiveEntry(context, archiveUri, archivePath, root, identity, entry);
                        } catch (Exception failure) { error = FailureText.display(FileViewerActivity.this, failure.getMessage()); }
                        Uri result = grant;
                        String message = error;
                        ui.post(() -> {
                            if (!isCurrentSheet(sheet)) return;
                            share.setEnabled(true);
                            if (result != null) handOffFile(result, entryName, true, true);
                            else Toast.makeText(this, message == null ? FileViewerActivity.this.getString(R.string.viewer_this_zip_entry_could_not_be_shared) : message, Toast.LENGTH_LONG).show();
                        });
                    });
                } catch (java.util.concurrent.RejectedExecutionException busy) {
                    share.setEnabled(true);
                    Toast.makeText(this, FileViewerActivity.this.getString(R.string.viewer_file_access_is_busy), Toast.LENGTH_SHORT).show();
                }
            });
            sheet.headerAction(share);
        }
        try {
            Future<?> task = PREVIEWS.submit(() -> {
                Object content = null;
                String error = null;
                try (ParcelFileDescriptor descriptor = archiveUri == null
                        ? SafeFileAccess.open(context, archivePath, root)
                        : context.getContentResolver().openFileDescriptor(archiveUri, "r", signal)) {
                    if (descriptor == null || !identity.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()))))
                        throw new IOException("The archive changed. Reopen it to preview its entries.");
                    try (ParcelFileDescriptor.AutoCloseInputStream archive =
                            new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(descriptor.getFileDescriptor()));
                            java.io.InputStream input = ZipDirectory.open(archive.getChannel(), entry)) {
                        if (reader == null) content = readArchiveEntry(input, format, entry.size);
                        else {
                            reader.prepare(ArchiveEntryFile.copy(context, input, entry.size));
                            content = reader.render(0);
                        }
                    }
                } catch (Exception | OutOfMemoryError failure) {
                    error = archivePreviewError(failure);
                }
                Object preview = content;
                String message = error;
                ui.post(() -> {
                    if (!isCurrentSheet(sheet)) {
                        if (preview instanceof PreviewResult) ((PreviewResult) preview).close();
                        return;
                    }
                    if (reader != null) {
                        reader.show((PreviewResult) preview, message);
                    } else if (preview instanceof android.graphics.drawable.Drawable) {
                        sheet.content.removeView(status);
                        ImageView image = new ImageView(this);
                        image.setImageDrawable((android.graphics.drawable.Drawable) preview);
                        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        image.setAdjustViewBounds(true);
                        image.setMaxHeight(dp(360));
                        image.setContentDescription(entryName);
                        sheet.content.addView(image, new LinearLayout.LayoutParams(-1, -2));
                    } else {
                        status.setText(preview instanceof CharSequence ? (CharSequence) preview
                                : message == null ? FileViewerActivity.this.getString(R.string.viewer_this_entry_could_not_be_previewed) : message);
                        status.setTextIsSelectable(true);
                        status.setLineSpacing(dp(3), 1f);
                        simpleTextLayout(status);
                    }
                });
            });
            sheet.setOnDismissListener(dialog -> {
                signal.cancel();
                task.cancel(true);
                if (task instanceof Runnable) PREVIEWS.remove((Runnable) task);
                if (reader != null) reader.close();
                if (activeSheet == sheet) activeSheet = null;
            });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            status.setText(R.string.ui_the_preview_is_busy_tap_the_entry_again_in_a);
        }
        sheet.show();
    }

    private boolean isCurrentSheet(AppSheet sheet) {
        return !destroyed && activeSheet == sheet && sheet.isShowing();
    }

    private void openArchivePreview(ZipDirectory.Entry entry,String entryName){
        showArchiveMember(entryName,entry.size,(app,channel)->{
            if(entry.special||entry.encrypted||entry.crc<0)throw new IOException("This archive entry cannot be safely previewed.");
            try(java.util.zip.CheckedInputStream input=new java.util.zip.CheckedInputStream(
                    ZipDirectory.open(channel,entry),new java.util.zip.CRC32())){
                ParcelFileDescriptor copy=ArchiveEntryFile.copy(app,input,entry.size);
                if(input.getChecksum().getValue()!=entry.crc){
                    copy.close();throw new IOException("This archive entry is damaged: checksum does not match.");
                }
                return copy;
            }
        });
    }

    private interface ArchiveMemberReader {
        ParcelFileDescriptor decode(Context app,java.nio.channels.FileChannel channel)throws Exception;
    }

    /** Reuse the bounded ordinary viewer after reading a verified private source. */
    private void showArchiveMember(String entryName,long entrySize,ArchiveMemberReader member){
        if(shown==null)return;
        AppSheet progress=new AppSheet(this,entryName);
        activeSheet=progress;
        TextView status=progress.text(FileViewerActivity.this.getString(R.string.viewer_checking_archive_entry),14,MUTED);
        progress.content.addView(status);
        progress.action(FileViewerActivity.this.getString(R.string.viewer_close),false,false,null);
        String sourcePath=path,identity=shown.identity;
        Uri sourceUri=uri;
        boolean root=session!=null&&session.root;
        Context app=getApplicationContext();
        CancellationSignal canceled=new CancellationSignal();
        java.util.concurrent.atomic.AtomicReference<Future<?>> pending=new java.util.concurrent.atomic.AtomicReference<>();
        progress.setOnDismissListener(ignored->{
            if(activeSheet==progress)activeSheet=null;
            canceled.cancel();
            Future<?> task=pending.getAndSet(null);
            if(task!=null)task.cancel(true);
        });
        progress.show();
        try{
            pending.set(PREVIEWS.submit(()->{
                Uri uri=null;
                long decodedSize=entrySize;
                String error=null;
                try{
                    int depth=ArchivePreviewSources.depth(sourceUri)+1;
                    if(depth>ArchivePreviewSources.MAX_DEPTH)throw new IOException("Nested archive previews are limited to four levels.");
                    try(ParcelFileDescriptor descriptor=sourceUri==null?SafeFileAccess.open(app,sourcePath,root)
                                :app.getContentResolver().openFileDescriptor(sourceUri,"r",canceled)){
                        if(descriptor==null||!identity.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()))))
                            throw new IOException("The archive changed. Reopen it.");
                        try(ParcelFileDescriptor.AutoCloseInputStream archive=new ParcelFileDescriptor.AutoCloseInputStream(
                                ParcelFileDescriptor.dup(descriptor.getFileDescriptor()))){
                            ParcelFileDescriptor snapshot=member.decode(app,archive.getChannel());
                            try{
                                if(!identity.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()))))
                                    throw new IOException("The archive changed while reading its entry.");
                                if(canceled.isCanceled()||Thread.currentThread().isInterrupted())
                                    throw new java.io.InterruptedIOException();
                                if(decodedSize<0)decodedSize=snapshot.getStatSize();
                                uri=ArchivePreviewSources.publish(snapshot,decodedSize,entryName,depth);
                                snapshot=null;
                            }finally{if(snapshot!=null)snapshot.close();}
                        }
                    }
                }catch(Exception|OutOfMemoryError failure){
                    error=failure instanceof GzipPayloadPreview.Refused?getString(gzipError((GzipPayloadPreview.Refused)failure)):
                            archivePreviewError(failure);
                }
                Uri prepared=uri;String message=error;long preparedSize=decodedSize;
                if(canceled.isCanceled()||destroyed||!MAIN.post(()->{
                    if(!isCurrentSheet(progress)){ArchivePreviewSources.release(prepared);return;}
                    if(prepared==null){status.setText(message==null?FileViewerActivity.this.getString(R.string.viewer_could_not_open_this_archive_entry):message);return;}
                    pending.set(null);
                    progress.dismiss();activeSheet=null;
                    try{
                        Intent next=intent(this,prepared,entryName,null,preparedSize);
                        if(cleanerReview)next.putExtra(EXTRA_CLEANER_REVIEW,true);
                        startActivity(next);
                    }
                    catch(RuntimeException unable){
                        ArchivePreviewSources.release(prepared);
                        Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_could_not_open_this_archive_entry),Toast.LENGTH_LONG).show();
                    }
                }))ArchivePreviewSources.release(prepared);
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){
            status.setText(R.string.ui_preview_is_busy_close_this_message_and_try_again);
        }
    }

    private static int gzipError(GzipPayloadPreview.Refused problem){
        switch(problem.cause){
            case LIMIT:return R.string.gzip_preview_limit;
            case HEADER:return R.string.gzip_preview_header;
            case CHECKSUM:return R.string.gzip_preview_checksum;
            default:return R.string.gzip_preview_trailer;
        }
    }

    private String archivePreviewError(Throwable failure) {
        if (failure instanceof SecurityException) return FileViewerActivity.this.getString(R.string.viewer_this_pdf_is_password_protected_or_uses_unsupported_encryption);
        if (failure instanceof IOException && failure.getMessage() != null) return FailureText.display(FileViewerActivity.this, failure.getMessage());
        return FileViewerActivity.this.getString(R.string.viewer_this_entry_could_not_be_previewed);
    }

    private final class ArchivePdfReader {
        private final AppSheet sheet;
        private final TextView status;
        private final String name;
        private ParcelFileDescriptor source;
        private boolean closed;
        private Future<?> task;
        private ZoomPreviewView pageView;
        private Button previous, next;
        private TextView position;
        private int page, count;

        ArchivePdfReader(AppSheet sheet, TextView status, String name) {
            this.sheet = sheet;
            this.status = status;
            this.name = name;
        }

        synchronized void prepare(ParcelFileDescriptor input) throws IOException {
            if (closed) {
                input.close();
                throw new IOException("Preview stopped.");
            }
            source = input;
        }

        private synchronized ParcelFileDescriptor duplicate() throws IOException {
            if (source == null) throw new IOException("Preview stopped.");
            return ParcelFileDescriptor.dup(source.getFileDescriptor());
        }

        PreviewResult render(int wantedPage) throws Exception {
            PreviewResult result = new PreviewResult();
            boolean ready = false;
            try (ParcelFileDescriptor input = duplicate()) {
                Os.lseek(input.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                renderPdfPage(input, result, wantedPage);
                ready = true;
                return result;
            } finally {
                if (!ready) result.close();
            }
        }

        void show(PreviewResult result, String error) {
            if (result != null) {
                if (pageView == null) {
                    pageView = new ZoomPreviewView(FileViewerActivity.this);
                    pageView.enablePageEdge(()->count,p->{if(p!=page)request(p);});
                    pageView.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_pinch_or_double_tap_to_zoom, name));
                    sheet.content.addView(pageView, new LinearLayout.LayoutParams(-1, 0, 1));
                    previous = button(FileViewerActivity.this.getString(R.string.viewer_previous_page));
                    next = button(FileViewerActivity.this.getString(R.string.viewer_next_page));
                    position = sheet.text("", 13, INK);
                    position.setGravity(Gravity.CENTER);
                    position.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                    sheet.actions.addView(previous, new LinearLayout.LayoutParams(0, dp(48), 1));
                    sheet.actions.addView(position, new LinearLayout.LayoutParams(0, dp(48), 1));
                    sheet.actions.addView(next, new LinearLayout.LayoutParams(0, dp(48), 1));
                    previous.setOnClickListener(v -> request(page - 1));
                    next.setOnClickListener(v -> request(page + 1));
                }
                page = result.page;
                count = result.pageCount;
                pageView.setImage(result.bitmap, 1);
                pageView.fit();
                position.setText(getString(R.string.release_page_position,page+1,count));
            }
            status.setVisibility(result == null ? View.VISIBLE : View.GONE);
            if (result == null) status.setText(error == null ? FileViewerActivity.this.getString(R.string.viewer_this_pdf_page_could_not_be_previewed) : error);
            if (previous != null) {
                previous.setEnabled(page > 0);
                next.setEnabled(page + 1 < count);
            }
        }

        private void request(int wantedPage) {
            previous.setEnabled(false);
            next.setEnabled(false);
            try {
                task = PREVIEWS.submit(() -> {
                    PreviewResult result = null;
                    String error = null;
                    try { result = render(wantedPage); }
                    catch (Exception | OutOfMemoryError failure) { error = archivePreviewError(failure); }
                    PreviewResult preview = result;
                    String message = error;
                    ui.post(() -> {
                        if (isCurrentSheet(sheet)) show(preview, message);
                        else if (preview != null) preview.close();
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException busy) {
                show(null, FileViewerActivity.this.getString(R.string.viewer_the_preview_is_busy_try_this_page_again));
            }
        }

        synchronized void close() {
            closed = true;
            if (task != null) {
                task.cancel(true);
                if (task instanceof Runnable) PREVIEWS.remove((Runnable) task);
            }
            if (source != null) {
                try { source.close(); } catch (IOException ignored) { }
                source = null;
            }
            if (pageView != null) pageView.setImage(null, 1);
        }
    }

    private Object readArchiveEntry(java.io.InputStream input, Kind format, long size) throws Exception {
        switch (format) {
            case SVG:
                return new android.graphics.drawable.PictureDrawable(SvgPreview.read(input).picture);
            case IMAGE:
                if (size > MAX_ARCHIVE_IMAGE_BYTES) throw new IOException("Images over 16 MiB exceed the ZIP preview limit.");
                byte[] encoded = new byte[(int) size];
                int used = 0;
                while (used < encoded.length) {
                    PreviewText.cancelled();
                    int count = input.read(encoded, used, encoded.length - used);
                    if (count < 0) throw new IOException("The archived image is incomplete.");
                    used += count;
                }
                if (input.read() != -1) throw new IOException("The archived image size is invalid.");
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
                if (options.outWidth < 1 || options.outHeight < 1) throw new IOException("This image format could not be decoded.");
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > MAX_BITMAP_EDGE
                        || (long) (options.outWidth / options.inSampleSize) * (options.outHeight / options.inSampleSize) > MAX_BITMAP_PIXELS)
                    options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                PreviewText.cancelled();
                Bitmap bitmap = BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
                if (bitmap == null) throw new IOException("This image could not be decoded.");
                return new android.graphics.drawable.BitmapDrawable(null, bitmap);
            case TEXT:
            case MARKDOWN:
            case HTML:
            case OTHER:
                PreviewText.Result text = PreviewText.read(input);
                if (text.truncated) return text.text + "\n\n" + FileViewerActivity.this.getString(R.string.viewer_text_limit);
                if (text.text.isEmpty()) return FileViewerActivity.this.getString(R.string.viewer_this_file_is_empty);
                if (format == Kind.MARKDOWN) return RichText.markdown(text.text);
                if (format == Kind.HTML) return RichText.html(text.text);
                return text.text;
            default:
                throw new IOException("This entry is not supported by the in-archive reader.");
        }
    }

    private final class ArchiveFolderAdapter extends BaseAdapter {
        private final List<ArchiveFolderTree.Node> entries;
        ArchiveFolderAdapter(List<ArchiveFolderTree.Node> entries){this.entries=entries;}
        @Override public int getCount(){return entries.size();}
        @Override public ArchiveFolderTree.Node getItem(int position){return entries.get(position);}
        @Override public long getItemId(int position){return position;}
        @Override public boolean areAllItemsEnabled(){return false;}
        @Override public boolean isEnabled(int position){return getItem(position).folder||getItem(position).enabled;}
        @Override public View getView(int position,View recycled,ViewGroup parent){
            LinearLayout item;
            if(recycled instanceof LinearLayout)item=(LinearLayout)recycled;
            else{
                item=row();item.setGravity(Gravity.CENTER_VERTICAL);
                item.setMinimumHeight(dp(55));item.setPadding(dp(7),dp(5),dp(7),dp(5));
                android.graphics.drawable.StateListDrawable press=new android.graphics.drawable.StateListDrawable();
                press.addState(new int[]{android.R.attr.state_pressed},AppSheet.shape(theme.selected,dp(8)));
                press.addState(new int[0],new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
                item.setBackground(press);
                ImageView icon=new ImageView(FileViewerActivity.this);
                icon.setPadding(dp(9),dp(9),dp(9),dp(9));icon.setBackground(AppSheet.shape(theme.selected,dp(12)));
                item.addView(icon,new LinearLayout.LayoutParams(dp(40),dp(40)));
                LinearLayout labels=new LinearLayout(FileViewerActivity.this);
                labels.setPaddingRelative(dp(10),0,dp(6),0);labels.setOrientation(LinearLayout.VERTICAL);
                TextView title=text("",14,INK);title.setSingleLine(true);title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                labels.addView(title);labels.addView(text("",11,MUTED));
                item.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
                ImageView next=new ImageView(FileViewerActivity.this);next.setImageResource(R.drawable.ic_chevron_right);
                next.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                next.setImageTintList(ColorStateList.valueOf(MUTED));item.addView(next,new LinearLayout.LayoutParams(dp(18),dp(18)));
            }
            ArchiveFolderTree.Node node=getItem(position);
            item.setTag(node.parent);
            ImageView icon=(ImageView)item.getChildAt(0);
            FileEntry entry=new FileEntry(node.leaf,node.folder,0,0);
            icon.setImageTintList(null);
            icon.setImageDrawable(UiTheme.fileGlyph(FileViewerActivity.this,entry));
            LinearLayout labels=(LinearLayout)item.getChildAt(1);
            ((TextView)labels.getChildAt(0)).setText(node.leaf);
            ((TextView)labels.getChildAt(1)).setText(node.folder?FileViewerActivity.this.getString(R.string.viewer_folder):
                    joinArchiveNotes(node.detail,node.enabled?"":getString(R.string.viewer_preview_unavailable_note)));
            item.getChildAt(2).setVisibility(isEnabled(position)?View.VISIBLE:View.INVISIBLE);
            return item;
        }
    }

    private final class ArchiveAdapter extends BaseAdapter {
        private final List<ZipDirectory.Entry> entries;
        private final boolean packageContents;
        ArchiveAdapter(List<ZipDirectory.Entry> entries) { this(entries,false); }
        ArchiveAdapter(List<ZipDirectory.Entry> entries,boolean packageContents) {
            this.entries=entries; this.packageContents=packageContents;
        }
        @Override public int getCount() { return entries.size(); }
        @Override public Object getItem(int position) { return entries.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) {
            ZipDirectory.Entry entry = entries.get(position);
            return packageContents || !entry.directory && !entry.encrypted;
        }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout item;
            if (recycled instanceof LinearLayout) item = (LinearLayout) recycled;
            else {
                item = row(); item.setMinimumHeight(dp(58)); item.setPadding(dp(6), dp(8), dp(6), dp(8));
                android.graphics.drawable.StateListDrawable press=new android.graphics.drawable.StateListDrawable();
                press.addState(new int[]{android.R.attr.state_pressed},AppSheet.shape(theme.selected,dp(8)));
                press.addState(new int[0],new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
                item.setBackground(press);
                ImageView icon = new ImageView(FileViewerActivity.this);icon.setPadding(dp(9),dp(9),dp(9),dp(9));
                icon.setBackground(AppSheet.shape(theme.selected,dp(12)));item.addView(icon,new LinearLayout.LayoutParams(dp(40),dp(40)));
                LinearLayout labels = new LinearLayout(FileViewerActivity.this); labels.setPadding(dp(10), 0, 0, 0); labels.setOrientation(LinearLayout.VERTICAL);
                TextView label = text("", 13, INK); label.setSingleLine(true); label.setEllipsize(TextUtils.TruncateAt.MIDDLE); labels.addView(label);
                labels.addView(text("", 11, MUTED)); item.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
                ImageView arrow=new ImageView(FileViewerActivity.this);arrow.setImageResource(R.drawable.ic_chevron_right);
                arrow.setImageTintList(ColorStateList.valueOf(MUTED));item.addView(arrow,new LinearLayout.LayoutParams(dp(18),dp(18)));
            }
            ZipDirectory.Entry entry = entries.get(position);
            ImageView icon = (ImageView) item.getChildAt(0);
            FileEntry iconEntry=new FileEntry(entry.name,entry.directory,entry.size,0);
            icon.setImageTintList(null);
            icon.setImageDrawable(UiTheme.fileGlyph(FileViewerActivity.this,iconEntry));
            LinearLayout labels = (LinearLayout) item.getChildAt(1);
            ((TextView) labels.getChildAt(0)).setText(entry.name);
            ((TextView) labels.getChildAt(1)).setText(packageContents
                    ? ApkPackageContents.type(entry)+(entry.directory?"":" · "+bytes(entry.size))
                    : (entry.directory ? FileViewerActivity.this.getString(R.string.viewer_folder) : bytes(entry.size)) + (entry.encrypted ? " · encrypted" : ""));
            item.getChildAt(2).setVisibility(!packageContents&&(entry.directory||entry.encrypted)?View.INVISIBLE:View.VISIBLE);
            return item;
        }
    }

    private void rememberView() {
        if (image != null) { float[] state = image.state(); zoom = state[0]; centerX = state[1]; centerY = state[2]; }
        if (textScroll != null) scrollY = textScroll.getScrollY();
        rememberArchiveMark();
        if (archiveList != null) {
            archivePosition = archiveList.getFirstVisiblePosition(); View first = archiveList.getChildAt(0); archiveTop = first == null ? 0 : first.getTop();
        }
    }
    private void rememberFile(){rememberView();snapshotMedia();
        if(!cleanerReview&&uri==null&&session!=null&&!session.root&&stateKey!=null&&shown!=null&&shown.ebook!=null)
            EpubBookmark.write(this,stateKey,shown.ebook.index,scrollY);
        if(cleanerReview||stateKey==null||Build.VERSION.SDK_INT<27)return;
        ViewState state=new ViewState();state.page=page;state.mediaPosition=mediaPosition;state.playing=playWhenReady;state.completed=mediaCompleted;state.readerSource=readerSource;
        state.videoAspect=videoAspect;state.videoTurned=videoTurned;
        state.zoom=zoom;state.centerX=centerX;state.centerY=centerY;state.scrollY=scrollY;state.archivePosition=archivePosition;state.archiveTop=archiveTop;
        synchronized(VIEW_STATES){VIEW_STATES.put(stateKey,state);}}
    private void restoreViewState(ViewState state){page=state.page;mediaPosition=state.mediaPosition;playWhenReady=!cleanerReview&&state.playing;mediaCompleted=state.completed;readerSource=state.readerSource;
        videoAspect=state.videoAspect;videoTurned=state.videoTurned;
        zoom=state.zoom;centerX=state.centerX;centerY=state.centerY;scrollY=state.scrollY;archivePosition=state.archivePosition;archiveTop=state.archiveTop;}

    private void clearShown() {
        if (image != null) image.setImage(null, 1);
        if (shown != null) { shown.close(); shown = null; }
    }

    private View addLoadingIndicator(FrameLayout frame,String label){
        LinearLayout pill=row();pill.setPadding(dp(12),0,dp(12),0);
        pill.setBackground(panel(theme.surface,14));pill.setGravity(Gravity.CENTER);
        pill.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ProgressBar progress=new ProgressBar(this,null,android.R.attr.progressBarStyleSmall);
        progress.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        pill.addView(progress,new LinearLayout.LayoutParams(dp(20),dp(20)));
        TextView status=text(label,12,INK);status.setPadding(dp(10),0,0,0);
        pill.addView(status,new LinearLayout.LayoutParams(-2,dp(44)));
        frame.addView(pill,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        return pill;
    }

    private void failure(String message){failure(message,false);}
    private void failure(String message,boolean retry){
        loadingPlaceholder=null;formatGuideTarget=null;photoEditor=null;updateEditAction();previewContent.removeAllViews();
        ScrollView body=new ScrollView(this);body.setFillViewport(false);
        body.setPadding(dp(16),dp(12),dp(16),dp(12));
        body.setClipToPadding(false);
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);content.setGravity(Gravity.START);
        content.setPadding(dp(18),dp(18),dp(18),dp(16));
        content.setBackground(panel(theme.card,24));
        ImageView file=new ImageView(this);
        FileEntry unread=currentEntry();int unreadType=FileTypes.category(new FileEntry("/"+(name.isEmpty()?"file":name.replace('/','_')),false,0,0));
        int fileGlyph=FileTypes.icon(unreadType,extension(name));
        file.setImageResource(fileGlyph);file.setImageTintList(ColorStateList.valueOf(theme.keyActionInk()));
        file.setBackground(AppSheet.shape(theme.keyActionFill(),dp(20)));file.setPadding(dp(16),dp(16),dp(16),dp(16));
        file.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content.addView(file,new LinearLayout.LayoutParams(dp(68),dp(68)));
        TextView heading=text(FileViewerActivity.this.getString(R.string.viewer_preview_unavailable),16,INK);heading.setPadding(0,dp(12),0,0);
        heading.setTypeface(getResources().getFont(R.font.inter_semibold));if(Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
        content.addView(heading);
        TextView error=text(message,13,MUTED);error.setPadding(0,dp(6),0,dp(10));error.setLineSpacing(dp(2),1f);content.addView(error);
        // What is known about it anyway, so the next step is not a guess.
        String known=metadata()+(unread.modified>0?" · "+java.text.DateFormat.getDateInstance().format(new java.util.Date(unread.modified)):"");
        if(path.startsWith("/")&&!unread.parent.isEmpty())known+="\n"+unread.parent;
        TextView facts=text(known,12,MUTED);facts.setLineSpacing(dp(2),1f);facts.setPadding(0,0,0,dp(8));facts.setTextIsSelectable(true);content.addView(facts);
        boolean textFallback=canReadAsText();
        if(retry)addUnavailableAction(content,FileViewerActivity.this.getString(R.string.viewer_try_again),R.drawable.ic_refresh,true,this::load);
        if(textFallback)addUnavailableAction(content,FileViewerActivity.this.getString(R.string.viewer_read_as_text),R.drawable.ic_document,!retry,()->{
            plainTextOverride=true;kind=Kind.TEXT;load();
        });
        if(!cleanerReview&&(uri!=null||session!=null))
            addUnavailableAction(content,FileViewerActivity.this.getString(R.string.viewer_open_in_another_app),R.drawable.ic_app,!retry&&!textFallback,this::openExternal);
        if(!cleanerReview&&size!=0&&(uri!=null||session!=null))addUnavailableAction(content,getString(R.string.viewer_view_as),R.drawable.ic_document,false,this::showViewAs);
        if(canReturnFile())addUnavailableAction(content,FileViewerActivity.this.getString(R.string.viewer_show_in_anything_files),R.drawable.ic_folder,false,this::revealFile);
        body.addView(content,new ScrollView.LayoutParams(-1,-2));
        previewContent.addView(body,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
    }
    private void addUnavailableAction(LinearLayout column,String label,int icon,boolean primary,Runnable action){
        Button control=DesignSystem.action(this,theme,primary);control.setText(label);
        control.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        android.graphics.drawable.Drawable glyph=getDrawable(icon).mutate();
        glyph.setBounds(0,0,dp(20),dp(20));glyph.setTint(primary?theme.keyActionInk():theme.glyphInk());
        control.setCompoundDrawablesRelative(glyph,null,null,null);control.setCompoundDrawablePadding(dp(12));
        control.setOnClickListener(v->action.run());
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,-2);size.topMargin=dp(6);column.addView(control,size);
    }

    private void addPreviewAction(LinearLayout column,String label,Runnable action){
        Button button=button(label);button.setTextColor(ACCENT);button.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        button.setPadding(0,0,dp(8),0);button.setMinHeight(dp(48));button.setOnClickListener(v->action.run());
        column.addView(button,new LinearLayout.LayoutParams(-2,-2));
    }
    private void note(String message) {
        notice.setText(message);hasViewerNotice=true;
        showController();
    }
    private void clearNotice(){hasViewerNotice=false;notice.setVisibility(View.GONE);}

    private void openExternal() {
        sendCurrentFile(false);
    }

    private void sendCurrentFile(boolean share) {
        if(cleanerReview)return;
        if(uri==null){FileEntry entry=currentEntry();boolean root=session!=null&&session.root;String identity=shown==null?null:shown.identity;Context context=getApplicationContext();
            try{actions.execute(()->{try{Uri grant=RootFileProvider.issue(context,entry,root,identity);ui.post(()->{if(!destroyed&&!isFinishing()&&entry.path().equals(path)){uri=grant;sendCurrentFile(share);}});}
                catch(Exception failure){ui.post(()->{if(!destroyed&&!isFinishing())Toast.makeText(this,FailureText.display(FileViewerActivity.this, failure.getMessage()),Toast.LENGTH_LONG).show();});}});}
            catch(java.util.concurrent.RejectedExecutionException busy){Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_file_access_is_busy),Toast.LENGTH_SHORT).show();}return;}
        handOffFile(uri, name, share, false);
    }

    private void handOffFile(Uri file, String label, boolean share, boolean archiveEntry) {
        sharingArchiveEntry = archiveEntry;
        String type=sendAs;sendAs=null;
        String failure = ExternalFileActions.launch(this, file, label, share,
                type!=null?type:ExternalFileActions.mimeFor(archiveEntry||formatOverride==null?label:label+"."+formatOverride));
        if (failure != null) {
            sharingArchiveEntry = false;
            if (archiveEntry) Toast.makeText(this,failure,Toast.LENGTH_LONG).show();
            else {note(failure);if(!share&&!cleanerReview)showViewAs();}
        }
    }

    private String countLabel(int resource,long count) {
        return getResources().getQuantityString(resource,(int)Math.min(Integer.MAX_VALUE,count),
                NumberFormat.getIntegerInstance().format(count));
    }

    private String metadata() {
        String type=extension(previewFormatName());
        if("jpg".equals(type))type="jpeg";
        return (type.isEmpty()?getString(R.string.viewer_file_fallback):type.toUpperCase(Locale.ROOT))+" · "+bytes(size);
    }
    private String ambientKey(){
        if(uri!=null||session==null||session.entries.isEmpty())return null;
        FileEntry entry=currentEntry();
        return entry.pathEquals(path)?path+'\n'+entry.size+'\n'+entry.modified:null;
    }
    private void seedAmbient(View placeholder){
        String key=ambientKey();
        MediaAmbientGlow.Edges seed=key==null?null:recentAmbient.get(key);
        if(seed==null&&placeholder instanceof ViewGroup){
            View child=((ViewGroup)placeholder).getChildAt(0);
            if(child instanceof ImageView){
                Drawable source=((ImageView)child).getDrawable();
                if(source instanceof BitmapDrawable){
                    try{seed=new MediaAmbientGlow.Edges(((BitmapDrawable)source).getBitmap());}
                    catch(RuntimeException unavailable){/* Use the same-strength neutral blur instead. */}
                }
            }
        }
        if(seed==null){
            if(neutralAmbient==null)neutralAmbient=MediaAmbientGlow.neutral(theme);
            seed=neutralAmbient;
        }
        ambientEdges=seed;
        paintAmbient(seed);
    }
    private void applyAmbient(MediaAmbientGlow.Edges edges){
        ambientEdges=edges;ambientTones=edges.tones;
        String key=ambientKey();
        if(key!=null)recentAmbient.put(key,edges);
        paintAmbient(edges);
    }
    private void paintAmbient(MediaAmbientGlow.Edges edges){
        if(stage==null)return;
        stage.setBackground(MediaAmbientGlow.field(stageColor(kind),edges.tones,theme.dark));
        if(ambientTop!=null)ambientTop.setBackground(MediaAmbientGlow.chrome(
                getResources(),theme.surface,edges.tones[0],edges.top,true,theme.dark));
        if(ambientBottom!=null)ambientBottom.setBackground(MediaAmbientGlow.chrome(
                getResources(),theme.surface,edges.tones[1],edges.bottom,false,theme.dark));
    }
    private void resetAmbient(){
        ambientTones=null;ambientEdges=null;
        if(viewerBar!=null)viewerBar.setBackgroundColor(theme.surface);
        if(navigationDock!=null)navigationDock.setBackgroundColor(theme.surface);
    }
    private int stageColor(Kind format) {
        switch(format){
            case VIDEO: return Color.BLACK;
            case IMAGE: case SVG: return theme.dark?0xFF0C0F15:0xFFF1F3F7;
            case PDF: case AUDIO: return CHROME;
            default: return theme.surface;
        }
    }
    private String bytes(long value) {
        if (value < 0) return getString(R.string.viewer_unknown_size);
        if (value < 1024) return value + " B";
        if (value < 1024L * 1024) return String.format(Locale.getDefault(), "%.1f KiB", value / 1024d);
        if (value < 1024L * 1024 * 1024) return String.format(Locale.getDefault(), "%.1f MiB", value / (1024d * 1024));
        return String.format(Locale.getDefault(), "%.1f GiB", value / (1024d * 1024 * 1024));
    }
    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView text(String value, float size, int color) {
        TextView text = new TextView(this); text.setText(value); text.setTextSize(size); text.setTextColor(color); text.setGravity(Gravity.CENTER_VERTICAL);
        text.setTypeface(getResources().getFont(R.font.inter));return text;
    }
    private LinearLayout row() { LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL); return row; }
    private Button button(String label) {
        Button button = new Button(this, null, 0); button.setText(label); button.setAllCaps(false); button.setTextSize(13);
        button.setGravity(Gravity.CENTER);
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},new int[]{MUTED,ACCENT}));
        button.setTypeface(getResources().getFont(R.font.inter_medium));
        button.setMinHeight(0); button.setMinimumHeight(0); button.setMinWidth(0); button.setMinimumWidth(0);
        button.setBackground(controlBackground(Color.TRANSPARENT,24)); return button;
    }

    static String mimeFor(String name) { return ExternalFileActions.mimeFor(name); }
    private boolean canReadAsText() {
        return kind==Kind.OTHER && !isExternalArchive(extension(name)) && !isSplitPackage(extension(name))
                && (uri!=null || session!=null && !path.isEmpty());
    }

    private static boolean isExternalArchive(String ext) {
        return has("rar xz bz2 zst tbz2 txz",ext);
    }

    private static boolean isSplitPackage(String ext) {
        return has("apks apkm xapk",ext);
    }

    private static String otherPreviewMessage(Context context,String ext) {
        if (isSplitPackage(ext)) return context.getString(R.string.viewer_this_is_an_apk_bundle_not_a_standalone_apk);
        if (isExternalArchive(ext)) return context.getString(R.string.viewer_this_archive_format_needs_a_dedicated_archive_app_extract);
        return context.getString(R.string.viewer_preview_is_unavailable_for_this_file_type);
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.'); return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** The ending to go by instead of the one in the name: found in the contents, or chosen by hand. */
    private String formatOverride,sendAs;
    private boolean formatChosen;
    private void viewAs(String ending,boolean chosen){
        formatOverride=ending;formatChosen=chosen;
        readerSource=plainTextOverride=false;readerLanguage=null;page=pageCount=mediaPosition=scrollY=0;
        releaseMedia();
        String named=previewFormatName();mime=mimeFor(named);kind=kindFor(named,mime);
        updateFileControls();load();
    }
    private void showViewAs(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,getString(R.string.viewer_view_as));activeSheet=sheet;
        sheet.setOnDismissListener(closed->{if(activeSheet==sheet)activeSheet=null;});
        String text=getString(R.string.viewer_as_text),picture=getString(R.string.viewer_as_image),video=getString(R.string.viewer_as_video),
                audio=getString(R.string.viewer_as_audio);
        sheet.content.addView(sheet.text(getString(R.string.viewer_as_here),13,theme.muted));
        android.widget.GridLayout here=typeGrid(sheet);
        typeTile(sheet,here,text,R.drawable.ic_document,()->viewAs("txt",true));
        typeTile(sheet,here,picture,R.drawable.ic_type_photo,()->viewAs("jpg",true));
        typeTile(sheet,here,video,R.drawable.ic_type_video,()->viewAs("mp4",true));
        typeTile(sheet,here,audio,R.drawable.ic_type_audio,()->viewAs("mp3",true));
        typeTile(sheet,here,"PDF",R.drawable.ic_type_pdf,()->viewAs("pdf",true));
        typeTile(sheet,here,getString(R.string.viewer_as_web),R.drawable.ic_type_web,()->viewAs("html",true));
        typeTile(sheet,here,"ZIP",R.drawable.ic_archive,()->viewAs("zip",true));
        if(session!=null&&path.startsWith("/")&&currentEntry().pathEquals(path))
            typeTile(sheet,here,MenuLabels.display(this,HexInspectionSheet.LABEL).toString(),R.drawable.ic_type_code,()->showHex(currentEntry()));
        TextView other=sheet.text(getString(R.string.viewer_as_app),13,theme.muted);other.setPadding(0,dp(14),0,0);sheet.content.addView(other);
        android.widget.GridLayout apps=typeGrid(sheet);
        typeTile(sheet,apps,text,R.drawable.ic_document,()->openAs("text/plain"));
        typeTile(sheet,apps,picture,R.drawable.ic_type_photo,()->openAs("image/*"));
        typeTile(sheet,apps,video,R.drawable.ic_type_video,()->openAs("video/*"));
        typeTile(sheet,apps,audio,R.drawable.ic_type_audio,()->openAs("audio/*"));
        typeTile(sheet,apps,"PDF",R.drawable.ic_type_pdf,()->openAs("application/pdf"));
        typeTile(sheet,apps,getString(R.string.viewer_as_web),R.drawable.ic_type_web,()->openAs("text/html"));
        typeTile(sheet,apps,"ZIP",R.drawable.ic_archive,()->openAs("application/zip"));
        typeTile(sheet,apps,getString(R.string.viewer_as_any),R.drawable.ic_app,()->openAs("*/*"));
        if(formatOverride!=null)sheet.action(getString(R.string.viewer_as_name),false,false,()->viewAs(null,true));
        sheet.show();
    }
    private void openAs(String type){sendAs=type;sendCurrentFile(false);}
    private android.widget.GridLayout typeGrid(AppSheet sheet){
        android.widget.GridLayout grid=new android.widget.GridLayout(this);grid.setColumnCount(4);
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.topMargin=dp(6);
        sheet.content.addView(grid,place);return grid;
    }
    private void typeTile(AppSheet sheet,android.widget.GridLayout grid,String label,int icon,Runnable action){
        LinearLayout tile=new LinearLayout(this){
            @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        };
        tile.setOrientation(LinearLayout.VERTICAL);tile.setGravity(Gravity.CENTER);tile.setPadding(dp(4),dp(10),dp(4),dp(10));
        ImageView mark=new ImageView(this);mark.setImageDrawable(IconShape.of(this,theme,icon,40));mark.setDuplicateParentStateEnabled(true);
        tile.addView(mark,new LinearLayout.LayoutParams(dp(40),dp(40)));IconShape.springy(tile);
        TextView name=sheet.text(label,12,theme.ink);name.setGravity(Gravity.CENTER);name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);name.setPadding(0,dp(6),0,0);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);tile.addView(name,new LinearLayout.LayoutParams(-1,-2));
        tile.setContentDescription(label);tile.setFocusable(true);
        tile.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.ink&0x00FFFFFF|0x24000000),
                AppSheet.shape(theme.container,dp(16)),AppSheet.shape(-1,dp(16))));
        tile.setOnClickListener(view->{sheet.dismiss();action.run();});
        android.widget.GridLayout.LayoutParams cell=new android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED),android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED,1f));
        cell.width=0;cell.setMargins(dp(3),dp(3),dp(3),dp(3));grid.addView(tile,cell);
    }

    private String previewFormatName() {
        if(formatOverride!=null)return name+"."+formatOverride;
        if(!getIntent().hasExtra(EXTRA_BROWSER_DOWNLOAD))return name;
        String candidate=BrowserRules.downloadTypeName(name);
        if(candidate.equals(name))return name;
        Kind candidateKind=kindFor(candidate,mimeFor(candidate));
        return candidateKind==Kind.VIDEO||candidateKind==Kind.AUDIO||VideoFormats.ambiguousTransport(extension(candidate))
                ?candidate:name;
    }
    static boolean supportsIncomingPreview(String name,String providerType){
        String expected=mimeFor(name);
        Kind type=kindFor(name,expected);
        if(type==Kind.OTHER||type==Kind.APK||type==Kind.DEX)return false;
        if(VideoFormats.acceptsTransportHint(extension(name),providerType))return true;
        if(providerType==null||"application/octet-stream".equals(providerType)||"*/*".equals(providerType)
                ||expected.equals(providerType))return true;
        switch(type){
            case IMAGE:case SVG:return providerType.startsWith("image/");
            case AUDIO:return providerType.startsWith("audio/");
            case VIDEO:return providerType.startsWith("video/");
            case TEXT:case HTML:case MARKDOWN:return providerType.startsWith("text/");
            case ZIP:return "application/zip".equals(providerType)||"application/x-zip-compressed".equals(providerType)
                    ||"application/java-archive".equals(providerType)||"application/x-cbz".equals(providerType);
            case STREAM_ARCHIVE:return "application/x-gzip".equals(providerType)||"application/gzip".equals(providerType)
                    ||"application/x-compressed-tar".equals(providerType);
            default:return false;
        }
    }
    private static Kind kindFor(String name, String mime) {
        String ext = extension(name);
        if ("pdf".equals(ext)) return Kind.PDF;
        if ("epub".equals(ext)) return Kind.EBOOK;
        if (OfficePreview.format(name)!=null) return Kind.OFFICE;
        if (CsvPreview.format(name)!=null) return Kind.TEXT;
        if(has("svg svgz",ext))return Kind.SVG;
        if(has("md markdown",ext))return Kind.MARKDOWN;
        if(has("html htm",ext))return Kind.HTML;
        if ("apk".equals(ext)) return Kind.APK;
        if ("dex".equals(ext)) return Kind.DEX;
        if (ArchiveExtraction.supports(ext)) return Kind.ZIP;
        if ("7z".equals(ext)) return Kind.SEVEN_Z;
        if (StreamArchiveExtraction.format(name) != null) return Kind.STREAM_ARCHIVE;
        // .ts and .mts can be TypeScript or transport video; the worker checks the file bytes.
        if (VideoFormats.ambiguousTransport(ext)) return Kind.TEXT;
        if (has("jpg jpeg png gif webp bmp heic heif avif ico", ext) || (mime.startsWith("image/") && !"svg".equals(ext) && !"svgz".equals(ext))) return Kind.IMAGE;
        if (mime.startsWith("video/") || has("mp4 m4v mkv webm 3gp 3gpp mov avi mpeg mpg ts mts", ext)) return Kind.VIDEO;
        if (mime.startsWith("audio/") || has("mp3 m4a aac wav ogg oga opus flac amr mid midi aif aiff", ext)) return Kind.AUDIO;
        if (mime.startsWith("text/") || CodeSyntax.known(name)) return Kind.TEXT;
        return Kind.OTHER;
    }
    private static boolean has(String values, String value) { return !value.isEmpty() && (" " + values + " ").contains(" " + value + " "); }

    private void showMedia(PreviewResult result) {
        if(ambientEdges==null)seedAmbient(loadingPlaceholder);
        mediaAnchor=new FrameLayout(this);mediaAnchor.setBackgroundColor(stageColor(kind));
        mediaAnchor.setFocusable(true);mediaAnchor.setClickable(true);
        mediaAnchor.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_media_preview_tap_for_playback_controls));
        previewContent.addView(mediaAnchor,new FrameLayout.LayoutParams(-1,-1));
        if(kind==Kind.VIDEO){
            if(videoTurned||videoAspect!=VideoControlsPolicy.Aspect.FIT)installVideoTexture();
            else installPlainVideoSurface();
            mediaAnchor.addOnLayoutChangeListener(new VideoLayoutListener(this));
            setupLevelGesture();
        }else{
            ImageView icon=new ImageView(this);icon.setImageResource(R.drawable.ic_audio);
            icon.setImageTintList(ColorStateList.valueOf(ACCENT));icon.setPadding(dp(28),dp(28),dp(28),dp(28));
            icon.setBackground(panel(theme.selected,28));
            if(cleanerReview)mediaAnchor.addView(icon,new FrameLayout.LayoutParams(dp(112),dp(112),Gravity.CENTER));
            else{
                audioTrackCard=new AudioTrackCard(this,theme,name,videoPositionClock());
                mediaAnchor.addView(audioTrackCard,new FrameLayout.LayoutParams(-1,-1));
                setupLevelGesture();
            }
        }
        if(ordinaryLocalMedia()&&kind==Kind.VIDEO){
            if(localSubtitles==null)localSubtitles=new LocalVideoSubtitles(this,this::note);
            localSubtitles.bind(mediaAnchor,new LocalVideoSubtitles.Clock(){
                public long positionMillis(){if(!prepared||seeking||player==null||mediaCompleted)return -1;
                    return Math.max(0,player.getCurrentPosition());}
                public boolean playing(){return isPlaying();}
                public float speed(){return appliedSpeed;}
            });
            localSubtitles.discoverFor(path,result.identity);
        }
        mediaLoading=addLoadingIndicator(mediaAnchor,kind==Kind.VIDEO?FileViewerActivity.this.getString(R.string.viewer_preparing_video):FileViewerActivity.this.getString(R.string.viewer_preparing_audio));
        controller=new PlaybackControls(this,kind==Kind.VIDEO,this::handleBack,()->adjustMedia(false),
                this::choosePlaybackSpeed,()->{videoAspect=videoAspect.next();changeVideoPresentation();},
                ()->setVideoFullscreen(!videoFullscreen),this::showPlaybackOptions,this::syncViewerChrome);
        if(ambientEdges!=null){
            ((PlaybackControls)controller).backdrop(ambientEdges.bottom);
            if(kind==Kind.VIDEO)mediaAnchor.setBackgroundColor(Color.TRANSPARENT);
        }
        controller.setAnchorView(mediaAnchor);
        controller.setMediaPlayer(new MediaControls(this));controller.setEnabled(false);
        updateVideoPresentation();syncViewerChrome();
        mediaAnchor.setOnClickListener(view->{
            if(kind==Kind.VIDEO)toggleMediaChrome();else showController();
        });
        try{
            Uri download=result.repairedMedia!=null?Uri.fromFile(result.repairedMedia):
                    kind==Kind.VIDEO&&uri!=null&&getIntent().hasExtra(EXTRA_BROWSER_DOWNLOAD)?uri:null;
            player=new FilePreviewPlayer(this,download,audioAttributes(),new MediaCallbacks(this),
                    result.directTransport||download==null&&kind==Kind.VIDEO&&result.size>0
                            &&FilePreviewPlayer.useLocalPlayer(name)?result.media:null,result.size);
            if(videoOutput!=null){surfaceReady=true;player.setSurface(videoOutput);}
            else if(videoPlainSurface!=null&&videoPlainSurface.getHolder().getSurface().isValid()){
                surfaceReady=true;player.setDisplay(videoPlainSurface.getHolder());
            }
            player.setDataSource(result.media.getFileDescriptor());
            if(audioTrackCard!=null&&result.size>0)audioTrackCard.start(result.media.getFileDescriptor());
            // Do not compete with startup for a second decoder just to sample edge colors.
            if(cleanerReview||kind!=Kind.VIDEO||Build.VERSION.SDK_INT<27||result.directTransport){
                result.media.close();result.media=null;
            }
            player.prepareAsync();ui.postDelayed(mediaTimeout,20_000);
        }catch(Exception error){mediaFailure();}
    }

    private java.util.function.LongSupplier videoPositionClock(){
        return ()->{
            if(player==null||!prepared||seeking||!started||mediaCompleted)return -1;
            try{return Math.max(0,player.getCurrentPosition());}
            catch(IllegalStateException released){return -1;}
        };
    }
    private boolean ordinaryLocalMedia(){
        return (kind==Kind.VIDEO||kind==Kind.AUDIO)&&!incomingReview&&!cleanerReview&&uri==null
                &&session!=null&&!session.root&&path!=null&&path.startsWith("/")&&currentEntry().pathEquals(path);
    }
    private PlaybackSheetUi playbackStyle(AppSheet sheet){
        return new PlaybackSheetUi(sheet,kind==Kind.VIDEO,ambientEdges==null?null:ambientEdges.bottom);
    }
    private void showPlaybackOptions(){
        if(!started||destroyed||!prepared||isFinishing())return;
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_playback_options));activeSheet=sheet;
        PlaybackSheetUi style=playbackStyle(sheet);
        boolean added=false;
        if(kind==Kind.VIDEO){
            style.option(FileViewerActivity.this.getString(R.string.viewer_playback_speed, VideoControlsPolicy.label(VideoControlsPolicy.rate(playbackSpeed))),
                    R.drawable.ic_media_speed,R.id.media_speed,true,false,()->choosePlaybackSpeed(true));
            style.option(FileViewerActivity.this.getString(R.string.viewer_volume),R.drawable.ic_volume,R.id.media_volume,true,false,()->adjustMedia(false,true));
            style.option(FileViewerActivity.this.getString(R.string.viewer_brightness),R.drawable.ic_brightness,R.id.media_brightness,true,false,()->adjustMedia(true,true));
            style.option(videoTurned?FileViewerActivity.this.getString(R.string.viewer_reset_video_rotation):FileViewerActivity.this.getString(R.string.viewer_rotate_video_clockwise),
                    R.drawable.ic_media_rotate,R.id.video_rotate,false,videoTurned,()->{
                        sheet.dismiss();videoTurned=!videoTurned;changeVideoPresentation();
                    });
            if(!availableAudioTracks().isEmpty())
                style.option(FileViewerActivity.this.getString(R.string.viewer_audio_track),R.drawable.ic_audio,View.NO_ID,true,false,this::chooseAudioTrack);
            else style.note(FileViewerActivity.this.getString(R.string.viewer_no_playable_audio_track));
            added=true;
        }
        if(kind==Kind.VIDEO&&ordinaryLocalMedia()&&localSubtitles!=null){
            style.option(FileViewerActivity.this.getString(R.string.viewer_subtitles),R.drawable.ic_type_text,View.NO_ID,true,false,localSubtitles::openControls);
            added=true;
        }
        if(BuildConfig.DEBUG&&BackgroundMediaService.isActive()){
            style.option(FileViewerActivity.this.getString(R.string.viewer_stop_background_playback),R.drawable.ic_stop,View.NO_ID,false,false,()->{
                sheet.dismiss();BackgroundMediaService.stop(this);
            });
            added=true;
        }else if(BuildConfig.DEBUG&&ordinaryLocalMedia()){
            style.option(kind==Kind.VIDEO?FileViewerActivity.this.getString(R.string.viewer_play_audio_in_background):FileViewerActivity.this.getString(R.string.viewer_play_in_background),
                    R.drawable.ic_play,View.NO_ID,false,false,()->{sheet.dismiss();beginBackgroundPlayback();});
            added=true;
        }
        if(!added)style.note(FileViewerActivity.this.getString(R.string.viewer_there_are_no_additional_options_for_this_preview));
        style.footer(FileViewerActivity.this.getString(R.string.viewer_close),false,null);
        sheet.setOnDismissListener(d->{if(activeSheet==sheet){activeSheet=null;syncViewerChrome();}});
        sheet.show();syncViewerChrome();
    }
    private List<FilePreviewPlayer.AudioTrack> availableAudioTracks(){
        if(player!=null)try{return player.audioTracks();}catch(RuntimeException unavailable){}
        return java.util.Collections.emptyList();
    }
    private void chooseAudioTrack(){
        FilePreviewPlayer media=player;
        if(!started||!prepared||media==null)return;
        List<FilePreviewPlayer.AudioTrack> tracks=availableAudioTracks();
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_audio_track));
        PlaybackSheetUi style=playbackStyle(sheet);
        int number=0;
        for(FilePreviewPlayer.AudioTrack track:tracks){
            number++;
            String language=track.language==null?"":Locale.forLanguageTag(track.language).getDisplayLanguage();
            String label=(language.isEmpty()||"und".equals(track.language)?"Track "+number:
                    number+". "+language)+(track.selected?" \u00b7 Selected":"");
            style.option(label,R.drawable.ic_audio,View.NO_ID,false,track.selected,()->{
                if(media==player&&prepared)try{track.select.run();}
                catch(RuntimeException unavailable){note(FileViewerActivity.this.getString(R.string.viewer_couldn_t_select_that_audio_track));}
                sheet.dismiss();
            });
        }
        if(tracks.isEmpty())style.note(FileViewerActivity.this.getString(R.string.viewer_no_playable_audio_track));
        style.footer(FileViewerActivity.this.getString(R.string.viewer_close),false,null);
        showPlaybackChild(sheet,true,null);
    }
    // Recreate only the More level; no parent window remains dimmed or interactive behind it.
    private void showPlaybackChild(AppSheet child,boolean backToOptions,Runnable cleanup){
        activeSheet=child;
        child.setOnDismissListener(d->{
            if(cleanup!=null)cleanup.run();
            if(activeSheet!=child)return; // Navigation, teardown or a newer sheet won.
            activeSheet=null;
            if(backToOptions&&started&&prepared&&!destroyed&&!isFinishing())showPlaybackOptions();
            else showController();
        });
        child.show();syncViewerChrome();
    }
    private void beginBackgroundPlayback(){
        if(!BuildConfig.DEBUG||openingBackground||!started||!prepared||!ordinaryLocalMedia()
                ||shown==null||shown.identity==null||isFinishing())return;
        final String origin=path,identity=shown.identity;
        final int expected=generation;
        final Context app=getApplicationContext();
        openingBackground=true;
        try{actions.execute(()->{
            BackgroundMediaService.Source value=null;
            try{value=BackgroundMediaService.Source.openLocal(app,origin,identity);}catch(Exception unavailable){}
            final BackgroundMediaService.Source verified=value;
            MAIN.post(()->{
                openingBackground=false;
                if(destroyed||isFinishing()||!started||expected!=generation||!ordinaryLocalMedia()
                        ||!prepared||player==null||shown==null||!origin.equals(path)||!identity.equals(shown.identity)){
                    if(verified!=null)try{verified.close();}catch(java.io.IOException ignored){}
                    return;
                }
                if(verified==null){note(FileViewerActivity.this.getString(R.string.viewer_this_file_is_not_available_for_background_playback));return;}
                if(!hasWindowFocus()){
                    try{verified.close();}catch(java.io.IOException ignored){}
                    note(FileViewerActivity.this.getString(R.string.viewer_return_to_this_preview_and_try_background_playback));return;
                }
                snapshotMedia();playWhenReady=false;pausePlayer();abandonFocus();
                if(BackgroundMediaService.start(this,verified,mediaPosition,playbackSpeed,kind==Kind.VIDEO))
                    note(FileViewerActivity.this.getString(R.string.viewer_starting_background_playback_use_android_s_media_controls));
                else note(FileViewerActivity.this.getString(R.string.viewer_background_playback_could_not_start_tap_play_to));
            });
        });}catch(java.util.concurrent.RejectedExecutionException stopped){openingBackground=false;}
    }
    private void refreshLocalSubtitles(){if(localSubtitles!=null)localSubtitles.refresh();}

    private void installPlainVideoSurface(){
        if(mediaAnchor==null||videoPlainSurface!=null)return;
        SurfaceView plain=new SurfaceView(this);videoPlainSurface=plain;
        plain.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        plain.getHolder().addCallback(new PlainVideoSurfaceCallbacks(this));
        mediaAnchor.addView(plain,0,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
    }

    private void installVideoTexture(){
        if(mediaAnchor==null||videoTexture!=null)return;
        TextureView transformed=new TextureView(this);videoTexture=transformed;transformed.setOpaque(false);
        transformed.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        transformed.setSurfaceTextureListener(new VideoSurfaceCallbacks(this));
        mediaAnchor.addView(transformed,0,new FrameLayout.LayoutParams(-1,-1));
    }
    private void changeVideoPresentation(){
        if((videoTurned||videoAspect!=VideoControlsPolicy.Aspect.FIT)&&videoTexture==null)installVideoTexture();
        layoutVideo();updateVideoPresentation();
    }
    private void layoutVideo(){
        if(videoPlainSurface!=null&&mediaAnchor!=null){
            VideoControlsPolicy.Frame fit=VideoControlsPolicy.frame(mediaAnchor.getWidth(),mediaAnchor.getHeight(),
                    videoWidth,videoHeight,false,VideoControlsPolicy.Aspect.FIT);
            if(fit!=null){
                int w=Math.max(1,Math.round(fit.width)),h=Math.max(1,Math.round(fit.height));
                ViewGroup.LayoutParams prior=videoPlainSurface.getLayoutParams();
                if(prior.width!=w||prior.height!=h)
                    videoPlainSurface.setLayoutParams(new FrameLayout.LayoutParams(w,h,Gravity.CENTER));
            }
        }
        TextureView picture=videoTexture;if(picture==null)return;
        int width=picture.getWidth(),height=picture.getHeight();
        VideoControlsPolicy.Frame frame=VideoControlsPolicy.frame(width,height,videoWidth,videoHeight,videoTurned,videoAspect);
        if(frame==null)return;
        float cx=width*.5f,cy=height*.5f;
        android.graphics.Matrix transform=new android.graphics.Matrix();
        transform.setRectToRect(new android.graphics.RectF(0,0,width,height),
                new android.graphics.RectF(cx-frame.width*.5f,cy-frame.height*.5f,cx+frame.width*.5f,cy+frame.height*.5f),
                android.graphics.Matrix.ScaleToFit.FILL);
        if(videoTurned)transform.postRotate(90,cx,cy);
        picture.setTransform(transform);
    }
    private void updateVideoPresentation(){
        if(controller instanceof PlaybackControls)((PlaybackControls)controller).presentation(videoAspect,videoFullscreen);
    }
    private boolean isVideoFullscreen(){return started&&kind==Kind.VIDEO&&videoFullscreen
            &&(videoTexture!=null||videoPlainSurface!=null);}
    private boolean accessibleVideo(){return videoAccessibility!=null&&videoAccessibility.isEnabled();}
    private boolean mediaTouchExploration(){return videoAccessibility!=null&&videoAccessibility.isTouchExplorationEnabled();}
    private boolean isVisualMedia(){return kind==Kind.IMAGE||kind==Kind.SVG&&!readerSource||kind==Kind.VIDEO;}
    private boolean canHideMediaChrome(boolean manual){
        boolean showing=shown!=null&&(kind==Kind.VIDEO?prepared&&isPlaying():isVisualMedia()&&image!=null&&photoTools!=null);
        boolean keyboard=viewerRoot!=null&&!viewerRoot.isInTouchMode()&&getCurrentFocus()!=null;
        boolean busy=!started||!viewerResumed||!hasWindowFocus()||isFinishing()||destroyed||presentationMotion!=null||stagingPresentation
                ||isInPictureInPictureMode()||levelApplied||seeking||selectionBusy||viewerTransfer
                ||hasSelectedFiles()||viewerGuide!=null||(activeSheet!=null&&activeSheet.isShowing())
                ||(previewActions!=null&&previewActions.isOpen())
                ||(previewSelectionMenu!=null&&previewSelectionMenu.isShowing())
                ||controller instanceof PlaybackControls&&((PlaybackControls)controller).isScrubbing();
        return ViewerAutoHidePolicy.canHide(showing,accessibleVideo(),keyboard,!manual&&touchInProgress,busy);
    }
    private void scheduleMediaAutoHide(){
        ui.removeCallbacks(hideMediaChrome);
        if(!mediaChromeHidden&&canHideMediaChrome(false)){
            mediaIdleSince=android.os.SystemClock.uptimeMillis();
            int delay=ViewerAutoHideSettings.delay(this);
            if(delay>0)ui.postAtTime(hideMediaChrome,mediaIdleSince+delay);
        }
    }
    private void hideIdleMediaChrome(){
        int delay=ViewerAutoHideSettings.delay(this);
        if(delay==0||mediaChromeHidden||!canHideMediaChrome(false))return;
        long due=mediaIdleSince+delay;
        // A preference change must never let a previously queued shorter delay hide the controls early.
        if(android.os.SystemClock.uptimeMillis()<due)ui.postAtTime(hideMediaChrome,due);
        else changePresentation(()->setMediaChromeHidden(true));
    }
    private void toggleMediaChrome(){
        if(mediaChromeHidden||!canHideMediaChrome(true))showController();
        else changePresentation(()->setMediaChromeHidden(true));
    }
    private void setMediaChromeHidden(boolean hidden){
        ui.removeCallbacks(hideMediaChrome);
        mediaChromeHidden=hidden;
        if(hidden&&controller!=null)controller.hide();
        syncViewerChrome();
    }
    AlertDialog chooseMediaAutoHide(){return ViewerAutoHideSettings.choose(this,this::showController);}
    private void videoAccessChanged(){
        if(isVisualMedia())showController();
    }
    private void setVideoFullscreen(boolean enabled){
        if(enabled&&(kind!=Kind.VIDEO||videoTexture==null&&videoPlainSurface==null))return;
        if(videoFullscreen!=enabled)
            changePresentation(()->{videoFullscreen=enabled;updateVideoPresentation();syncViewerChrome();showController();});
    }
    private void updateVideoControlInsets(){
        if(controller instanceof PlaybackControls){
            boolean full=isVideoFullscreen();
            ((PlaybackControls)controller).safeInsets(full?videoInsetLeft:0,full?videoInsetRight:0,full?videoInsetBottom:0);
            if(localSubtitles!=null){
                float density=getResources().getDisplayMetrics().density;
                int base=full?Math.round(videoInsetBottom/density):0;
                int overlay=controller.isShowing()?Math.max(64,Math.round(controller.getHeight()/density))+16:28;
                localSubtitles.bottomInsetDp(base+overlay);
            }
        }
    }
    private static final int PRESENTATION_MS=250;

    // Resize the existing viewport instead of replacing its content or taking a frame screenshot.
    // The video surface, decoded image and playing audio remain attached throughout both directions.
    private void changePresentation(Runnable change){
        if(viewerRoot==null||!viewerRoot.isLaidOut()||!started||isFinishing()
                ||!android.animation.ValueAnimator.areAnimatorsEnabled()){
            stopPresentation();change.run();return;
        }
        View[] chrome={viewerBar,navigationDock,selectedTray};
        int[] prior=new int[chrome.length],target=new int[chrome.length];
        float[] alpha=new float[chrome.length];
        for(int i=0;i<chrome.length;i++){
            View layer=chrome[i];
            prior[i]=layer.getVisibility()==View.VISIBLE
                    ?presentationMotion==null?layer.getHeight():Math.max(0,layer.getLayoutParams().height):0;
            alpha[i]=prior[i]==0?0:layer.getAlpha();
        }
        int[] begin={viewerRoot.getPaddingLeft(),viewerRoot.getPaddingTop(),
                viewerRoot.getPaddingRight(),viewerRoot.getPaddingBottom()};
        if(presentationMotion!=null){
            android.animation.ValueAnimator interrupted=presentationMotion;
            presentationMotion=null;interrupted.cancel();
        }
        stagingPresentation=true;
        try{change.run();}finally{stagingPresentation=false;}
        boolean full=isVideoFullscreen()||mediaChromeHidden;
        boolean[] visible={!full,!full&&!focusMode&&!cleanerReview,!full&&!focusMode&&hasSelectedFiles()};
        int[] end=full?new int[4]:normalViewerInsets.clone();
        int room=Math.max(1,viewerRoot.getWidth()-end[0]-end[2]);
        for(int i=0;i<chrome.length;i++){
            View layer=chrome[i];
            if(visible[i]){
                if(i==2)target[i]=dp(48);
                else{
                    layer.measure(View.MeasureSpec.makeMeasureSpec(room,View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                    target[i]=layer.getMeasuredHeight();
                }
            }
            layer.setVisibility(prior[i]>0||target[i]>0?View.VISIBLE:View.GONE);
            setChromeHeight(layer,prior[i]);layer.setAlpha(alpha[i]);
        }
        android.animation.ValueAnimator motion=android.animation.ValueAnimator.ofFloat(0f,1f);
        presentationMotion=motion;
        motion.setDuration(PRESENTATION_MS);
        motion.setInterpolator(new android.view.animation.PathInterpolator(.24f,.72f,.24f,1f));
        motion.addUpdateListener(pulse->{
            if(presentationMotion!=motion)return;
            float t=(float)pulse.getAnimatedValue();
            for(int i=0;i<chrome.length;i++){
                setChromeHeight(chrome[i],mix(prior[i],target[i],t));
                chrome[i].setAlpha(alpha[i]+((visible[i]?1f:0f)-alpha[i])*t);
            }
            int left=mix(begin[0],end[0],t),top=mix(begin[1],end[1],t);
            int right=mix(begin[2],end[2],t),bottom=mix(begin[3],end[3],t);
            if(viewerRoot.getPaddingLeft()!=left||viewerRoot.getPaddingTop()!=top
                    ||viewerRoot.getPaddingRight()!=right||viewerRoot.getPaddingBottom()!=bottom)
                viewerRoot.setPadding(left,top,right,bottom);
        });
        motion.addListener(new android.animation.AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(android.animation.Animator animation){
                if(presentationMotion!=motion)return;
                presentationMotion=null;
                restoreChromeLayout();
                syncViewerChrome();
                scheduleMediaAutoHide();
            }
        });
        ui.removeCallbacks(hideMediaChrome);
        motion.start();
    }
    private static int mix(int from,int to,float t){return Math.round(from+(to-from)*t);}
    private static void setChromeHeight(View view,int height){
        if(view==null||view.getLayoutParams()==null)return;
        ViewGroup.LayoutParams params=view.getLayoutParams();
        if(params.height!=height){params.height=height;view.setLayoutParams(params);}
    }
    private void restoreChromeLayout(){
        setChromeHeight(viewerBar,-2);setChromeHeight(navigationDock,-2);setChromeHeight(selectedTray,dp(48));
        if(viewerBar!=null)viewerBar.setAlpha(1);
        if(navigationDock!=null)navigationDock.setAlpha(1);
        if(selectedTray!=null)selectedTray.setAlpha(1);
    }
    private void stopPresentation(){
        if(presentationMotion==null)return;
        android.animation.ValueAnimator old=presentationMotion;
        presentationMotion=null;old.cancel();restoreChromeLayout();syncViewerChrome();
    }
    @SuppressWarnings("deprecation")
    private void syncViewerChrome(){
        if(viewerRoot==null||stagingPresentation||presentationMotion!=null)return;
        boolean hidden=mediaChromeHidden,full=isVideoFullscreen()||hidden;
        if(viewerBar!=null)viewerBar.setVisibility(full?View.GONE:View.VISIBLE);
        if(navigationDock!=null)navigationDock.setVisibility(full||focusMode||cleanerReview?View.GONE:View.VISIBLE);
        if(selectedTray!=null)selectedTray.setVisibility(!full&&!focusMode&&hasSelectedFiles()?View.VISIBLE:View.GONE);
        if(photoTools!=null)photoTools.setVisibility(hidden?View.GONE:View.VISIBLE);
        if(notice!=null)notice.setVisibility(hasViewerNotice&&!hidden?View.VISIBLE:View.GONE);
        if(full&&(viewerRoot.getPaddingTop()!=0||viewerRoot.getPaddingBottom()!=0
                ||viewerRoot.getPaddingLeft()!=0||viewerRoot.getPaddingRight()!=0))viewerRoot.setPadding(0,0,0,0);
        viewerRoot.requestApplyInsets();updateVideoControlInsets();
        if(Build.VERSION.SDK_INT>=30){
            android.view.WindowInsetsController bars=getWindow().getInsetsController();
            if(bars!=null){
                if(full)bars.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if(hidden)bars.hide(android.view.WindowInsets.Type.systemBars());
                else if(mediaSystemBarsHidden)bars.show(android.view.WindowInsets.Type.systemBars());
                mediaSystemBarsHidden=hidden;
            }
        }else{
            final int mask=View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    |View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_FULLSCREEN
                    |View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            View decor=getWindow().getDecorView();
            int flags=decor.getSystemUiVisibility()&~mask;
            if(full)flags|=View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
            if(hidden)flags|=View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            decor.setSystemUiVisibility(flags);mediaSystemBarsHidden=hidden;
        }
    }
    private void maybeStart(){
        if(!started||destroyed||isFinishing()||!prepared||seeking||!playWhenReady||player==null||(kind==Kind.VIDEO&&!surfaceReady))return;
        if(BuildConfig.DEBUG&&BackgroundMediaService.isActive()){
            playWhenReady=false;note(FileViewerActivity.this.getString(R.string.viewer_background_playback_is_active_tap_play_to_switch));showController();return;
        }
        if(!requestFocus()){playWhenReady=false;note(FileViewerActivity.this.getString(R.string.viewer_playback_paused_because_audio_focus_is_unavailable));showController();return;}
        try{
            if(!player.isPlaying())player.start();
            if(mediaAnchor!=null&&kind==Kind.VIDEO)mediaAnchor.setKeepScreenOn(true);
            applyPlaybackSpeed();refreshLocalSubtitles();clearNotice();
            if(controller instanceof PlaybackControls)((PlaybackControls)controller).playbackChanged();
            syncViewerChrome();scheduleMediaAutoHide();
        }catch(RuntimeException invalid){mediaFailure();}
    }
    private void pausePlayer(){
        ui.removeCallbacks(applySpeedLater);
        if(mediaAnchor!=null)mediaAnchor.setKeepScreenOn(false);
        if(!prepared||player==null)return;
        try{player.pause();snapshotMedia();}catch(RuntimeException ignored){}
        refreshLocalSubtitles();syncViewerChrome();scheduleMediaAutoHide();
    }
    private void snapshotMedia(){
        if(mediaCompleted){mediaPosition=0;return;}
        if(!seeking&&prepared&&player!=null)try{mediaPosition=Math.max(0,player.getCurrentPosition());}catch(RuntimeException ignored){}
    }
    private void requestMediaSeek(int position){
        mediaPosition=Math.max(0,position);mediaCompleted=false;
        if(!prepared||player==null)return;
        if(seeking){queuedSeek=mediaPosition;return;}
        seeking=true;refreshLocalSubtitles();
        try{player.seekTo(mediaPosition);}
        catch(RuntimeException ignored){seeking=false;queuedSeek=-1;refreshLocalSubtitles();scheduleMediaAutoHide();}
    }
    private void showController(){
        if(mediaChromeHidden){
            if(stagingPresentation||!started||shown==null)setMediaChromeHidden(false);
            else changePresentation(()->setMediaChromeHidden(false));
        }
        if(controller!=null&&prepared&&started&&!destroyed&&!isFinishing()&&mediaAnchor!=null&&mediaAnchor.getWindowToken()!=null)
            try{controller.show();}catch(RuntimeException ignored){}
        syncViewerChrome();scheduleMediaAutoHide();
    }
    private boolean isPlaying(){
        if(!prepared||player==null)return false;
        try{return player.isPlaying();}catch(RuntimeException ignored){return false;}
    }
    private void mediaFailure(){
        videoFullscreen=false;releaseMedia();clearShown();
        failure(FileViewerActivity.this.getString(R.string.viewer_this_device_can_t_play_this_media_format_or));
    }
    private void startVideoAmbient(){
        PreviewResult result=shown;
        if(result==null||result.media==null||kind!=Kind.VIDEO||Build.VERSION.SDK_INT<27)return;
        try(ParcelFileDescriptor fd=result.media){
            result.media=null;
            videoAmbient=VideoAmbientProbe.start(fd.getFileDescriptor(),videoPositionClock(),edges->{
                if(shown!=result||destroyed||!started||!(controller instanceof PlaybackControls)){
                    edges.top.recycle();edges.bottom.recycle();return;
                }
                ((PlaybackControls)controller).backdrop(edges.bottom);
                mediaAnchor.setBackgroundColor(Color.TRANSPARENT);
                applyAmbient(edges);
            });
        }catch(IOException ignored){/* Optional colors must never interrupt playback. */}
    }
    private void releaseVideoAmbient(){
        if(audioTrackCard!=null){audioTrackCard.close();audioTrackCard=null;}
        if(videoAmbient!=null){videoAmbient.close();videoAmbient=null;}
    }

    private void releaseMedia(){
        releaseVideoAmbient();
        if(localSubtitles!=null)localSubtitles.unbind();
        ui.removeCallbacks(mediaTimeout);ui.removeCallbacks(hideLevel);ui.removeCallbacks(applySpeedLater);
        levelGesture.cancel();levelApplied=false;videoLevel=null;
        ui.removeCallbacks(hideSeekPulse);
        if(mediaSeekPulse!=null){mediaSeekPulse.animate().cancel();mediaSeekPulse.setVisibility(View.INVISIBLE);mediaSeekPulse=null;}
        ui.removeCallbacks(mediaSingleTap);lastMediaTap=-1;
        MediaController oldController=controller;controller=null;
        if(oldController!=null){oldController.hide();oldController.setEnabled(false);}
        mediaLoading=null;
        if(mediaAnchor!=null)mediaAnchor.setKeepScreenOn(false);
        if(player!=null){
            FilePreviewPlayer old=player;player=null;prepared=false;old.release();
        }
        if(videoOutput!=null){videoOutput.release();videoOutput=null;}
        videoTexture=null;videoPlainSurface=null;
        appliedSpeed=1;prepared=false;seeking=false;queuedSeek=-1;surfaceReady=false;videoWidth=videoHeight=0;
        abandonFocus();setMediaChromeHidden(false);
    }

    private AudioAttributes audioAttributes() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(kind == Kind.VIDEO ? AudioAttributes.CONTENT_TYPE_MOVIE : AudioAttributes.CONTENT_TYPE_MUSIC).build();
    }
    private boolean requestFocus() {
        if (hasFocus) return true;
        if (audio == null) audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        if (audio == null) return false;
        if (audioFocus == null) audioFocus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(audioAttributes())
                .setOnAudioFocusChangeListener(new FocusListener(this, ++focusGeneration), ui).build();
        hasFocus = audio.requestAudioFocus(audioFocus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return hasFocus;
    }
    private void abandonFocus() {
        focusGeneration++;
        if (audio != null && audioFocus != null) audio.abandonAudioFocusRequest(audioFocus);
        audioFocus = null; hasFocus = false; resumeAfterFocus = false;
    }
    private static final class FocusListener implements AudioManager.OnAudioFocusChangeListener {
        private final WeakReference<FileViewerActivity> owner;
        private final int generation;
        FocusListener(FileViewerActivity owner, int generation) { this.owner = new WeakReference<>(owner); this.generation = generation; }
        @Override public void onAudioFocusChange(int change) {
            FileViewerActivity activity = owner.get();
            if (activity == null || !activity.started || activity.focusGeneration != generation) return;
            if (change == AudioManager.AUDIOFOCUS_GAIN) {
                activity.hasFocus = true;
                if (activity.player != null) activity.player.setVolume(1);
                if (activity.resumeAfterFocus) { activity.resumeAfterFocus = false; activity.maybeStart(); }
            } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                if (activity.player != null) activity.player.setVolume(.2f);
            } else {
                activity.hasFocus = false; activity.resumeAfterFocus = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && activity.playWhenReady;
                if (!activity.resumeAfterFocus) activity.playWhenReady = false;
                activity.pausePlayer(); activity.showController();
            }
        }
    }
    private static String duration(int milliseconds) {
        int seconds = milliseconds / 1000;
        return seconds >= 3600 ? String.format(Locale.getDefault(), "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
                : String.format(Locale.getDefault(), "%d:%02d", seconds / 60, seconds % 60);
    }

    private AudioManager mediaAudio(){return getSystemService(AudioManager.class);}
    private float windowBrightness(){
        float value=getWindow().getAttributes().screenBrightness;
        if(value<0)try{value=android.provider.Settings.System.getInt(getContentResolver(),
                android.provider.Settings.System.SCREEN_BRIGHTNESS,128)/255f;}
        catch(RuntimeException denied){value=.5f;}
        return Math.max(.01f,Math.min(1f,value));
    }
    private void windowBrightness(float value){
        WindowManager.LayoutParams settings=getWindow().getAttributes();
        settings.screenBrightness=Math.max(.01f,Math.min(1f,value));
        getWindow().setAttributes(settings);
    }
    private void mediaVolume(AudioManager manager,int step){
        if(manager!=null&&!manager.isVolumeFixed())manager.setStreamVolume(AudioManager.STREAM_MUSIC,step,0);
    }
    private void adjustMedia(boolean brightness){adjustMedia(brightness,false);}
    private void adjustMedia(boolean brightness,boolean backToOptions){
        AudioManager manager=mediaAudio();
        if(!brightness&&(manager==null||manager.isVolumeFixed())){note(FileViewerActivity.this.getString(R.string.viewer_this_device_controls_its_own_media_volume));return;}
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet controls=new AppSheet(this,brightness?FileViewerActivity.this.getString(R.string.viewer_brightness):FileViewerActivity.this.getString(R.string.viewer_volume));
        PlaybackSheetUi style=playbackStyle(controls);
        TextView value=style.readout(brightness?R.drawable.ic_brightness:R.drawable.ic_volume,
                brightness?FileViewerActivity.this.getString(R.string.viewer_this_preview_only):FileViewerActivity.this.getString(R.string.viewer_android_media_volume));
        android.widget.SeekBar slider=new android.widget.SeekBar(this);
        slider.setContentDescription(brightness?FileViewerActivity.this.getString(R.string.viewer_player_window_brightness):FileViewerActivity.this.getString(R.string.viewer_android_media_volume));
        slider.setMax(brightness?100:manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        slider.setProgress(brightness?Math.round(windowBrightness()*100):manager.getStreamVolume(AudioManager.STREAM_MUSIC));
        java.util.function.IntConsumer updateLevel=step->{
            int percent=slider.getMax()>0?Math.round(step*100f/slider.getMax()):0;
            String label=java.text.NumberFormat.getPercentInstance().format(percent/100f);
            value.setText(label);
            if(Build.VERSION.SDK_INT>=30)slider.setStateDescription(label);
        };
        updateLevel.accept(slider.getProgress());
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(android.widget.SeekBar bar,int progress,boolean user){
                updateLevel.accept(progress);
                if(!user)return;
                if(brightness)windowBrightness(progress/100f);
                else try{mediaVolume(manager,progress);}catch(RuntimeException denied){note(FileViewerActivity.this.getString(R.string.viewer_this_device_controls_its_own_media_volume));}
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar){}
            public void onStopTrackingTouch(android.widget.SeekBar bar){}
        });
        style.slider(slider);
        style.range(brightness?FileViewerActivity.this.getString(R.string.viewer_dim):FileViewerActivity.this.getString(R.string.viewer_quiet),"",FileViewerActivity.this.getString(R.string.viewer_high));
        style.footer(FileViewerActivity.this.getString(R.string.viewer_done),true,null);
        showPlaybackChild(controls,backToOptions,null);
    }
    private void choosePlaybackSpeed(){choosePlaybackSpeed(false);}
    private void choosePlaybackSpeed(boolean backToOptions){
        if(!prepared||player==null)return;
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,FileViewerActivity.this.getString(R.string.viewer_playback_speed_2));
        PlaybackSheetUi style=playbackStyle(sheet);
        speedReadout=style.readout(R.drawable.ic_media_speed,FileViewerActivity.this.getString(R.string.viewer_playback_rate));
        android.widget.SeekBar slider=new android.widget.SeekBar(this);speedSlider=slider;slider.setId(R.id.video_speed_slider);
        slider.setContentDescription(FileViewerActivity.this.getString(R.string.viewer_playback_speed_half_to_twice_normal));
        slider.setMax((VideoControlsPolicy.MAX_SPEED-VideoControlsPolicy.MIN_SPEED)/VideoControlsPolicy.STEP);
        slider.setKeyProgressIncrement(1);
        style.slider(slider);
        style.range("0.5x","1x normal","2x");
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(android.widget.SeekBar bar,int progress,boolean user){
                if(user)setRequestedSpeed(VideoControlsPolicy.MIN_SPEED+progress*VideoControlsPolicy.STEP);
            }
            public void onStartTrackingTouch(android.widget.SeekBar bar){}
            public void onStopTrackingTouch(android.widget.SeekBar bar){applyPlaybackSpeed();}
        });
        Button reset=style.footer(FileViewerActivity.this.getString(R.string.viewer_reset_to_1x),false,null);
        reset.setOnClickListener(v->{setRequestedSpeed(100);applyPlaybackSpeed();});
        style.footer(FileViewerActivity.this.getString(R.string.viewer_done),true,null);
        updateSpeedLabel();
        showPlaybackChild(sheet,backToOptions,()->{
            if(speedSlider==slider){speedSlider=null;speedReadout=null;}
        });
    }
    private void setRequestedSpeed(int rate){
        playbackSpeed=VideoControlsPolicy.snap(rate)/100f;updateSpeedLabel();
        ui.removeCallbacks(applySpeedLater);
        if(isPlaying()&&!seeking)ui.postDelayed(applySpeedLater,65);
    }
    private void updateSpeedLabel(){
        int rate=VideoControlsPolicy.rate(playbackSpeed);
        if(speedReadout!=null)speedReadout.setText(VideoControlsPolicy.label(rate));
        if(speedSlider!=null){
            int at=(rate-VideoControlsPolicy.MIN_SPEED)/VideoControlsPolicy.STEP;
            if(speedSlider.getProgress()!=at)speedSlider.setProgress(at);
            if(Build.VERSION.SDK_INT>=30)speedSlider.setStateDescription(VideoControlsPolicy.label(rate));
        }
        if(controller instanceof PlaybackControls)((PlaybackControls)controller).speed(playbackSpeed);
    }
    private void applyPlaybackSpeed(){
        ui.removeCallbacks(applySpeedLater);
        if(player==null||!prepared||seeking||!playWhenReady||!isPlaying()||Float.compare(playbackSpeed,appliedSpeed)==0)return;
        // MediaPlayer can start playback when setPlaybackParams is called while paused.
        // Apply a queued value only after start() and focus handoff, never to a paused player.
        try{player.setSpeed(playbackSpeed);appliedSpeed=playbackSpeed;refreshLocalSubtitles();}
        catch(RuntimeException unsupported){
            playbackSpeed=appliedSpeed;updateSpeedLabel();
            Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_this_file_or_device_doesn_t_support_that),Toast.LENGTH_SHORT).show();
        }
    }

    // Delayed single taps dispatch mediaAnchor.performClick through mediaSingleTap.
    // Drags and double taps must not also synthesize a single click.
    // The seek pulse is positioned with physical video touch coordinates.
    @android.annotation.SuppressLint({"ClickableViewAccessibility","RtlHardcoded"})
    private void setupLevelGesture(){
        TextView level=text("",14,INK);videoLevel=level;
        level.setId(R.id.video_level_indicator);
        level.setPadding(dp(14),dp(8),dp(14),dp(8));level.setGravity(Gravity.CENTER);
        level.setBackground(panel(theme.card,16));level.setVisibility(View.GONE);
        level.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mediaAnchor.addView(level,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        TextView pulse=text("",15,Color.WHITE);mediaSeekPulse=pulse;
        pulse.setTypeface(getResources().getFont(R.font.inter_semibold));
        pulse.setGravity(Gravity.CENTER);pulse.setSingleLine(true);
        pulse.setVisibility(View.INVISIBLE);
        pulse.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable ripple=new GradientDrawable();
        ripple.setShape(GradientDrawable.OVAL);
        ripple.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        ripple.setGradientRadius(dp(64));
        ripple.setColors(theme.decorativeGradient(0xe8384372,0x993a467b,0x00223255));
        pulse.setBackground(ripple);
        mediaAnchor.addView(pulse,new FrameLayout.LayoutParams(dp(128),dp(128),Gravity.TOP|Gravity.LEFT));
        int slop=android.view.ViewConfiguration.get(this).getScaledTouchSlop();
        mediaAnchor.setOnTouchListener((view,event)->{
            int action=event.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                levelStarted=prepared&&!mediaTouchExploration()&&!cleanerReview;
                levelApplied=false;levelMoved=false;lastVolumeLevel=-1;
                levelGesture.down(event.getX(),event.getY(),view.getWidth(),view.getHeight(),
                        Math.max(dp(24),videoBackLeft),Math.max(dp(24),videoBackRight),slop,levelStarted);
                if(levelGesture.axis()==VideoControlsPolicy.Axis.BLOCKED)levelStarted=false;
                return levelStarted; // Defer a tap briefly to distinguish it from a double tap.
            }
            if(!levelStarted)return false;
            if(action==MotionEvent.ACTION_POINTER_DOWN||mediaTouchExploration()){
                levelMoved=true;levelGesture.cancel();
                ui.removeCallbacks(mediaSingleTap);lastMediaTap=-1;
                if(levelApplied)endLevelGesture(view);
                view.cancelPendingInputEvents();view.setPressed(false);return true;
            }
            if(action==MotionEvent.ACTION_MOVE){
                VideoControlsPolicy.Axis axis=levelGesture.move(event.getX(),event.getY(),event.getPointerCount()==1);
                if(axis==VideoControlsPolicy.Axis.BLOCKED){levelMoved=true;view.setPressed(false);return true;}
                if(axis==VideoControlsPolicy.Axis.WAITING)return true;
                boolean brightness=axis==VideoControlsPolicy.Axis.BRIGHTNESS;
                ui.removeCallbacks(mediaSingleTap);lastMediaTap=-1;
                if(brightness&&kind==Kind.AUDIO){levelMoved=true;return true;}
                AudioManager manager=mediaAudio();
                int maximum=brightness||manager==null?0:manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if(!levelApplied){
                    levelApplied=levelMoved=true;view.cancelPendingInputEvents();view.setPressed(false);
                    view.getParent().requestDisallowInterceptTouchEvent(true);
                    levelBaseline=brightness?windowBrightness():maximum>0?manager.getStreamVolume(AudioManager.STREAM_MUSIC)/(float)maximum:0;
                    ui.removeCallbacks(hideLevel);
                }
                float value=levelGesture.value(levelBaseline,event.getY());
                if(brightness){
                    windowBrightness(value);showVideoLevel("Brightness "+Math.max(1,Math.round(value*100))+"%");
                }else if(maximum>0&&!manager.isVolumeFixed()){
                    int step=Math.round(value*maximum);
                    try{if(step!=lastVolumeLevel){mediaVolume(manager,step);lastVolumeLevel=step;}
                        showVideoLevel("Volume "+Math.round(step*100f/maximum)+"%");}
                    catch(RuntimeException denied){showVideoLevel(FileViewerActivity.this.getString(R.string.viewer_volume_controlled_by_android));}
                }else showVideoLevel(FileViewerActivity.this.getString(R.string.viewer_volume_controlled_by_android));
                return true;
            }
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                boolean consumed=levelMoved||levelApplied;
                levelStarted=false;endLevelGesture(view);
                view.setPressed(false);
                if(action==MotionEvent.ACTION_UP&&!consumed)mediaTap(view,event);
                else if(consumed||action==MotionEvent.ACTION_CANCEL){ui.removeCallbacks(mediaSingleTap);lastMediaTap=-1;}
                return true;
            }
            return levelApplied||levelMoved;
        });
    }
    private void mediaTap(View view,MotionEvent event){
        long tap=event.getEventTime();
        float x=event.getX(),y=event.getY();
        int side=VideoControlsPolicy.seekSide(x,view.getWidth());
        int timeout=android.view.ViewConfiguration.getDoubleTapTimeout();
        boolean close=Math.hypot(lastMediaTapX-x,lastMediaTapY-y)<dp(56);
        if(lastMediaTap>=0&&tap-lastMediaTap<=timeout&&close
                &&side==VideoControlsPolicy.seekSide(lastMediaTapX,view.getWidth())){
            lastMediaTap=-1;ui.removeCallbacks(mediaSingleTap);
            if(player!=null&&prepared){
                if(side==0&&controller instanceof PlaybackControls){
                    boolean wasPlaying=isPlaying();
                    ((PlaybackControls)controller).toggleFromGesture();
                    haptic(view);
                    showMediaPulse(view,x,y,wasPlaying?FileViewerActivity.this.getString(R.string.viewer_pause):FileViewerActivity.this.getString(R.string.viewer_play));
                    return;
                }
                try{
                    int previous=queuedSeek>=0?queuedSeek:seeking?mediaPosition:player.getCurrentPosition();
                    int target=VideoControlsPolicy.seekBy(previous,player.getDuration(),side);
                    if(target!=previous){
                        requestMediaSeek(target);
                        haptic(view);
                        showMediaPulse(view,x,y,side<0?"\u00ab  \u221210s":"+10s  \u00bb");
                        ui.removeCallbacks(hideLevel);ui.postDelayed(hideLevel,850);
                    }
                }catch(IllegalStateException ignored){/* Playback was just released. */}
            }
        }else{
            ui.removeCallbacks(mediaSingleTap);
            lastMediaTap=tap;lastMediaTapX=x;lastMediaTapY=y;
            ui.postDelayed(mediaSingleTap,timeout);
        }
    }
    private void showMediaPulse(View anchor,float x,float y,String label){
        TextView pulse=mediaSeekPulse;
        if(pulse==null)return;
        FrameLayout.LayoutParams spot=(FrameLayout.LayoutParams)pulse.getLayoutParams();
        spot.leftMargin=Math.max(0,Math.min(anchor.getWidth()-spot.width,Math.round(x-spot.width/2f)));
        spot.topMargin=Math.max(0,Math.min(anchor.getHeight()-spot.height,Math.round(y-spot.height/2f)));
        pulse.setLayoutParams(spot);
        pulse.setText(label);
        ui.removeCallbacks(hideSeekPulse);
        pulse.animate().cancel();
        pulse.setVisibility(View.VISIBLE);
        if(!android.animation.ValueAnimator.areAnimatorsEnabled()){
            pulse.setAlpha(1);pulse.setScaleX(1);pulse.setScaleY(1);ui.postDelayed(hideSeekPulse,580);return;
        }
        pulse.setAlpha(.55f);pulse.setScaleX(.72f);pulse.setScaleY(.72f);
        pulse.animate().alpha(1).scaleX(1).scaleY(1).setStartDelay(0).setDuration(130)
                .withEndAction(()->pulse.animate().alpha(0).scaleX(1.06f).scaleY(1.06f)
                    .setStartDelay(220).setDuration(190).withEndAction(()->pulse.setVisibility(View.INVISIBLE)).start()).start();
    }
    private void endLevelGesture(View view){
        levelGesture.cancel();levelApplied=false;
        if(view.getParent()!=null)view.getParent().requestDisallowInterceptTouchEvent(false);
        ui.removeCallbacks(hideLevel);ui.postDelayed(hideLevel,850);
        if(controller instanceof PlaybackControls)((PlaybackControls)controller).playbackChanged();
    }
    private void showVideoLevel(String label){
        if(videoLevel!=null){videoLevel.setText(label);videoLevel.setVisibility(View.VISIBLE);}
    }

    private static final class MediaControls implements MediaController.MediaPlayerControl {
        private final WeakReference<FileViewerActivity> owner;
        MediaControls(FileViewerActivity owner) { this.owner = new WeakReference<>(owner); }
        @Override public void start() {
            FileViewerActivity activity = owner.get();
            if (activity != null) {
                if(BuildConfig.DEBUG)BackgroundMediaService.stop(activity);
                activity.playWhenReady = true;
                if (activity.mediaCompleted && activity.prepared && activity.player != null) {
                    activity.requestMediaSeek(0);
                } else activity.maybeStart();
            }
        }
        @Override public void pause() { FileViewerActivity activity = owner.get(); if (activity != null) { activity.playWhenReady = false; activity.pausePlayer(); activity.abandonFocus(); } }
        @Override public int getDuration() {
            FileViewerActivity activity = owner.get();
            try { return activity != null && activity.prepared && activity.player != null ? Math.max(0, activity.player.getDuration()) : 0; } catch (RuntimeException invalid) { return 0; }
        }
        @Override public int getCurrentPosition() { FileViewerActivity activity = owner.get(); if (activity == null) return 0; activity.snapshotMedia(); return activity.mediaPosition; }
        @Override public void seekTo(int position) {
            FileViewerActivity activity = owner.get(); if (activity == null) return;
            activity.requestMediaSeek(Math.max(0,Math.min(position,getDuration())));
        }
        @Override public boolean isPlaying() { FileViewerActivity activity = owner.get(); return activity != null && activity.isPlaying(); }
        @Override public int getBufferPercentage() { return 100; }
        @Override public boolean canPause() { return true; }
        @Override public boolean canSeekBackward() { return getDuration() > 0; }
        @Override public boolean canSeekForward() { return getDuration() > 0; }
        @Override public int getAudioSessionId() {
            FileViewerActivity activity = owner.get();
            try { return activity != null && activity.player != null ? activity.player.getAudioSessionId() : 0; } catch (RuntimeException ignored) { return 0; }
        }
    }
    private static final class NoisyReceiver extends BroadcastReceiver {
        private final WeakReference<FileViewerActivity> owner;
        NoisyReceiver(FileViewerActivity owner) { this.owner = new WeakReference<>(owner); }
        @Override public void onReceive(Context context, Intent intent) {
            FileViewerActivity activity = owner.get();
            if (activity != null && activity.started && !activity.destroyed && !activity.isFinishing()
                    && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                activity.playWhenReady=false;activity.pausePlayer();activity.abandonFocus();activity.showController();
            }
        }
    }
    private void fallbackToPlainVideo(){
        TextureView previous=videoTexture;videoTexture=null;videoTurned=false;videoAspect=VideoControlsPolicy.Aspect.FIT;
        if(previous!=null&&mediaAnchor!=null)mediaAnchor.removeView(previous);
        if(videoOutput!=null){videoOutput.release();videoOutput=null;}
        installPlainVideoSurface();
        if(videoPlainSurface!=null&&videoPlainSurface.getHolder().getSurface().isValid()&&player!=null)try{
            player.setDisplay(videoPlainSurface.getHolder());surfaceReady=true;maybeStart();
        }catch(RuntimeException invalid){mediaFailure();return;}
        updateVideoPresentation();
        Toast.makeText(this,FileViewerActivity.this.getString(R.string.viewer_this_decoder_is_keeping_the_original_fit_view),Toast.LENGTH_SHORT).show();
    }
    private static final class PlainVideoSurfaceCallbacks implements SurfaceHolder.Callback{
        private final WeakReference<FileViewerActivity> owner;
        PlainVideoSurfaceCallbacks(FileViewerActivity owner){this.owner=new WeakReference<>(owner);}
        private FileViewerActivity active(SurfaceHolder holder){
            FileViewerActivity activity=owner.get();
            return activity!=null&&activity.started&&!activity.destroyed&&!activity.isFinishing()
                    &&activity.videoPlainSurface!=null&&activity.videoPlainSurface.getHolder()==holder
                    &&activity.videoOutput==null?activity:null;
        }
        @Override public void surfaceCreated(SurfaceHolder holder){
            FileViewerActivity activity=active(holder);if(activity==null)return;
            activity.surfaceReady=true;
            if(activity.player!=null)try{activity.player.setDisplay(holder);activity.maybeStart();}
            catch(RuntimeException invalid){activity.mediaFailure();}
        }
        @Override public void surfaceChanged(SurfaceHolder holder,int format,int width,int height){
            FileViewerActivity activity=active(holder);if(activity!=null)activity.layoutVideo();
        }
        @Override public void surfaceDestroyed(SurfaceHolder holder){
            FileViewerActivity activity=active(holder);if(activity==null)return;
            activity.surfaceReady=false;activity.pausePlayer();
            if(activity.player!=null)try{activity.player.setDisplay(null);}catch(RuntimeException ignored){}
        }
    }

    private static final class VideoSurfaceCallbacks implements TextureView.SurfaceTextureListener {
        private final WeakReference<FileViewerActivity> owner;
        VideoSurfaceCallbacks(FileViewerActivity owner){this.owner=new WeakReference<>(owner);}
        private FileViewerActivity active(SurfaceTexture origin){
            FileViewerActivity activity=owner.get();
            return activity!=null&&activity.started&&!activity.destroyed&&!activity.isFinishing()
                    &&activity.videoTexture!=null&&activity.videoTexture.getSurfaceTexture()==origin?activity:null;
        }
        @Override public void onSurfaceTextureAvailable(SurfaceTexture texture,int width,int height){
            FileViewerActivity activity=active(texture);if(activity==null)return;
            // TextureView can invoke this from inside its parent's dispatchDraw. Do not
            // remove the old SurfaceView (or fall back by adding one) during that traversal.
            activity.ui.post(()->attachWhenIdle(texture));
        }
        private void attachWhenIdle(SurfaceTexture texture){
            FileViewerActivity activity=active(texture);
            if(activity==null||!activity.videoTexture.isAvailable())return;
            Surface next=new Surface(texture);
            if(activity.player!=null)try{activity.player.setSurface(next);}
            catch(RuntimeException unsupported){
                next.release();activity.fallbackToPlainVideo();return;
            }
            if(activity.videoOutput!=null)activity.videoOutput.release();
            activity.videoOutput=next;activity.surfaceReady=true;
            // Keep the native output until the new surface was accepted. Neither
            // a surface callback nor a later stale runnable can detach another preview.
            SurfaceView plain=activity.videoPlainSurface;activity.videoPlainSurface=null;
            if(plain!=null&&activity.mediaAnchor!=null&&plain.getParent()==activity.mediaAnchor)
                activity.mediaAnchor.removeView(plain);
            activity.layoutVideo();activity.maybeStart();
        }
        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture,int width,int height){
            FileViewerActivity activity=active(texture);
            if(activity!=null)activity.ui.post(()->{FileViewerActivity latest=active(texture);if(latest!=null)latest.layoutVideo();});
        }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture){
            FileViewerActivity activity=active(texture);
            if(activity!=null){
                activity.surfaceReady=false;activity.pausePlayer();
                if(activity.player!=null)try{activity.player.setSurface(null);}catch(RuntimeException ignored){}
                if(activity.videoOutput!=null){activity.videoOutput.release();activity.videoOutput=null;}
            }
            return true;
        }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture texture){}
    }
    private static final class VideoLayoutListener implements View.OnLayoutChangeListener {
        private final WeakReference<FileViewerActivity> owner;
        VideoLayoutListener(FileViewerActivity owner) { this.owner = new WeakReference<>(owner); }
        @Override public void onLayoutChange(View view, int left, int top, int right, int bottom, int oldLeft, int oldTop, int oldRight, int oldBottom) {
            FileViewerActivity activity = owner.get();
            if (activity != null && activity.started && !activity.destroyed && !activity.isFinishing() && view == activity.mediaAnchor) activity.layoutVideo();
        }
    }
    private static final class MediaCallbacks implements FilePreviewPlayer.Events {
        private final WeakReference<FileViewerActivity> owner;
        MediaCallbacks(FileViewerActivity owner) { this.owner = new WeakReference<>(owner); }
        private FileViewerActivity active(FilePreviewPlayer player) {
            FileViewerActivity activity = owner.get();
            return activity != null && activity.started && !activity.destroyed && !activity.isFinishing() && activity.player == player ? activity : null;
        }
        @Override public void prepared(FilePreviewPlayer media) {
            FileViewerActivity activity = active(media); if (activity == null) return;
            activity.prepared=true;activity.ui.removeCallbacks(activity.mediaTimeout);activity.controller.setEnabled(true);
            try{
                List<FilePreviewPlayer.AudioTrack> tracks=media.audioTracks();
                if(!tracks.isEmpty()&&tracks.stream().noneMatch(track->track.selected))tracks.get(0).select.run();
            }catch(RuntimeException unavailable){/* Leave the platform's track selection in place. */}
            if(activity.mediaLoading!=null){activity.mediaAnchor.removeView(activity.mediaLoading);activity.mediaLoading=null;}
            if(activity.kind==Kind.VIDEO&&!activity.playWhenReady&&activity.previewContent!=null)activity.previewContent.reveal();
            if(activity.controller instanceof PlaybackControls)((PlaybackControls)activity.controller).speed(activity.playbackSpeed);
            int duration = Math.max(0, media.getDuration()); activity.mediaPosition = Math.min(activity.mediaPosition, Math.max(0, duration - 1));
            activity.videoWidth = media.getVideoWidth(); activity.videoHeight = media.getVideoHeight(); activity.layoutVideo();
            activity.details.setText(activity.getString(R.string.ui_pair_inline,activity.metadata(),duration(duration)));
            if(activity.mediaPosition>0)activity.requestMediaSeek(activity.mediaPosition);
            else activity.maybeStart();
            activity.refreshLocalSubtitles();activity.showController();
        }
        @Override public void seekComplete(FilePreviewPlayer media){
            FileViewerActivity activity=active(media);if(activity==null)return;
            activity.seeking=false;
            if(activity.queuedSeek>=0){
                int latest=activity.queuedSeek;activity.queuedSeek=-1;activity.requestMediaSeek(latest);
            }else activity.maybeStart();
            activity.refreshLocalSubtitles();
            if(activity.controller instanceof PlaybackControls)((PlaybackControls)activity.controller).playbackChanged();
            activity.scheduleMediaAutoHide();
        }
        @Override public void sizeChanged(FilePreviewPlayer media, int width, int height) {
            FileViewerActivity activity = active(media); if (activity != null) { activity.videoWidth = width; activity.videoHeight = height; activity.layoutVideo(); }
        }
        @Override public void playingChanged(FilePreviewPlayer media){
            FileViewerActivity activity=active(media);
            if(activity==null||!activity.prepared)return;
            if(activity.controller instanceof PlaybackControls)((PlaybackControls)activity.controller).playbackChanged();
            activity.scheduleMediaAutoHide();
        }
        @Override public void completed(FilePreviewPlayer media) {
            FileViewerActivity activity = active(media); if (activity == null) return;
            activity.playWhenReady=false;activity.mediaCompleted=true;activity.mediaPosition=0;
            if(activity.mediaAnchor!=null)activity.mediaAnchor.setKeepScreenOn(false);
            activity.abandonFocus();activity.refreshLocalSubtitles();activity.showController();
        }
        @Override public void failed(FilePreviewPlayer media) { FileViewerActivity activity = active(media); if (activity != null) activity.mediaFailure(); }
        @Override public void firstFrame(FilePreviewPlayer media){
            FileViewerActivity activity=active(media);
            if(activity!=null&&activity.previewContent!=null){activity.previewContent.reveal();activity.startVideoAmbient();}
        }
    }
    private static final class MediaTimeout implements Runnable {
        private final WeakReference<FileViewerActivity> owner;
        MediaTimeout(FileViewerActivity owner) { this.owner = new WeakReference<>(owner); }
        @Override public void run() {
            FileViewerActivity activity = owner.get();
            if (activity != null && activity.started && activity.player != null && !activity.prepared) activity.mediaFailure();
        }
    }

    /** Immutable decoded data only. Evicted bitmaps are reclaimed after the last visible frame releases them. */
    private static final class PreviewData {
        final Bitmap bitmap;
        final android.graphics.Picture picture;
        final android.text.Spanned formatted;
        final PreviewText.Result text;
        final CodeSyntax.Model code;
        final OfficePreview.Result office;
        final CsvPreview.Result table;
        final boolean tableMalformed;
        final ZipDirectory.Listing archive;
        final TarArchiveListing.Listing tar;
        final int orientation,width,height,page,pageCount,bytes;
        PreviewData(PreviewResult result){bitmap=result.bitmap;picture=result.picture;formatted=result.formatted;text=result.text;code=result.code;office=result.office;table=result.table;tableMalformed=result.tableMalformed;archive=result.archive;tar=result.tar;orientation=result.orientation;
            width=result.width;height=result.height;page=result.page;pageCount=result.pageCount;
            int count=256+result.vectorBytes+(bitmap==null?0:bitmap.getAllocationByteCount())+(text==null?0:text.text.length()*2)+(formatted==null?0:formatted.length()*4)+(code==null?0:code.memoryBytes())+(office==null?0:office.memoryBytes())+(table==null?0:table.memoryBytes());
            if(archive!=null)for(ZipDirectory.Entry entry:archive.entries)count+=80+entry.name.length()*2+(entry.rawName==null?0:entry.rawName.length()*2);
            if(tar!=null)for(TarArchiveListing.Member member:tar.entries)count+=64+member.name.length()*2;
            bytes=count;result.sharedBitmap=true;}
        void copyTo(PreviewResult result){result.bitmap=bitmap;result.picture=picture;result.formatted=formatted;result.text=text;result.code=code;result.office=office;result.table=table;result.tableMalformed=tableMalformed;result.archive=archive;result.tar=tar;result.orientation=orientation;
            result.width=width;result.height=height;result.page=page;result.pageCount=pageCount;result.sharedBitmap=true;result.cached=true;}
    }
    private static final class ViewState {
        int page,mediaPosition,scrollY,archivePosition,archiveTop;
        float zoom=1,centerX=.5f,centerY=.5f;
        boolean playing,completed,readerSource,videoTurned;
        VideoControlsPolicy.Aspect videoAspect=VideoControlsPolicy.Aspect.FIT;
    }
    private static final class PreviewResult implements AutoCloseable {
        String detected;
        java.io.File repairedMedia;
        Uri uri;
        Bitmap bitmap;
        android.graphics.Picture picture;
        android.text.Spanned formatted;
        int vectorBytes;
        ParcelFileDescriptor media;
        PreviewText.Result text;
        CodeSyntax.Model code;
        OfficePreview.Result office;
        EpubTextBook.Page ebook;
        java.util.List<EpubRasterImages.Picture> ebookPictures;
        boolean ebookBound;
        CsvPreview.Result table;
        boolean tableMalformed;
        PresentationSlide slide;
        OfficePreview.Worksheet worksheet;
        boolean transportStream;
        boolean directTransport;
        ZipDirectory.Listing archive;
        boolean localArchive;
        TarArchiveListing.Listing tar;
        SevenZipArchive.Listing sevenZip;
        ApkInstallAction.Details apk;
        int orientation = 1, width, height, page, pageCount;
        long size = -1;
        long cpuNanos;
        String error,key,identity;
        boolean sharedBitmap,cached;
        ViewState state;
        @Override public void close() {
            if (bitmap != null) { if (!sharedBitmap&&!bitmap.isRecycled()) bitmap.recycle(); bitmap = null; }
            if (media != null) { try { media.close(); } catch (IOException ignored) { } media = null; }
            if(repairedMedia!=null){repairedMedia.delete();repairedMedia=null;}
            if (apk != null) { apk.close(); apk = null; }
            if(!ebookBound&&ebookPictures!=null)EpubRasterImages.recycle(ebookPictures);
            picture=null;formatted=null;text = null;code=null;office=null;ebook=null;ebookPictures=null;table=null;slide=null;worksheet=null; archive = null; tar = null; sevenZip = null;
        }
    }

    private static final class PreviewJob implements Runnable {
        final WeakReference<FileViewerActivity> owner;
        final Context context;
        Uri uri;
        FileEntry entry;
        boolean allowRoot,restoreState;
        final String sourcePath, expectedCleanerRevision;
        final boolean readOnlyReview;
        final byte[] scannerPdf;
        final long scannerPdfSize;
        String sourceName;
        final CodeSyntax.Language language;
        final Kind kind;
        final int requestedPage, generation;
        final AtomicBoolean cancelled = new AtomicBoolean();
        final CancellationSignal signal = new CancellationSignal();
        PreviewJob(FileViewerActivity owner, Context context, Uri uri, Kind kind, int page, int generation) {
            this.owner = new WeakReference<>(owner); this.context = context; this.uri = uri; this.kind = kind; requestedPage = page; this.generation = generation;
            readOnlyReview=owner!=null&&owner.cleanerReview;
            expectedCleanerRevision=owner==null?null:owner.cleanerRevision;
            scannerPdf=owner==null?null:owner.expectedScannerPdf;
            scannerPdfSize=owner==null?-1:owner.size;
            sourcePath=owner==null?String.valueOf(uri):owner.path;sourceName=owner==null?"":owner.previewFormatName();language=owner==null?null:owner.readerLanguage;allowRoot=owner!=null&&owner.session!=null&&owner.session.root;
        }
        void cancel() { cancelled.set(true); signal.cancel(); }
        @Override public void run() {
            PreviewResult result = read();
            if (cancelled.get() || Thread.currentThread().isInterrupted()) { result.close(); return; }
            if (!MAIN.post(new Delivery(owner, result, generation, cancelled))) result.close();
        }
        PreviewResult read() {
            PreviewResult result = new PreviewResult(); ParcelFileDescriptor file = null;long cpuStart=android.os.Debug.threadCpuTimeNanos();
            try {
                checkCancelled();
                result.uri=uri;
                if(kind==Kind.OTHER&&!readOnlyReview){
                    String ext = extension(sourceName);
                    if(isSplitPackage(ext)||isExternalArchive(ext)){result.error = otherPreviewMessage(context,ext);return result;}
                }
                if (uri == null && entry != null && kind == Kind.ZIP && !readOnlyReview) {
                    try {
                        file = SafeFileAccess.openLocal(entry.path());
                        result.localArchive = true;
                    } catch (Exception unavailable) {
                        if (!allowRoot) throw unavailable;
                        checkCancelled();
                        file = SafeFileAccess.open(context,entry.path(),true);
                    }
                } else {
                    if(uri==null&&entry!=null){
                        boolean displayOnly=kind==Kind.VIDEO||kind==Kind.IMAGE||kind==Kind.AUDIO;
                        file=displayOnly&&allowRoot&&!readOnlyReview
                                ?SafeFileAccess.openPreview(context,entry.path(),true)
                                :SafeFileAccess.open(context,entry.path(),allowRoot);
                    }else file=context.getContentResolver().openFileDescriptor(uri, "r", signal);
                }
                if (file == null) throw new IOException("File access is unavailable.");
                checkCancelled(); result.size = file.getStatSize();
                if (result.size < 0) throw new IOException("This file does not support a seekable preview.");
                result.identity=RootFileProvider.identity(Os.fstat(file.getFileDescriptor()));
                if(scannerPdf!=null){
                    if(uri==null||kind!=Kind.PDF||!readOnlyReview)throw new PreviewLimit("The scanner preview is unavailable.");
                    ScanDocuments.verifyPublishedCopy(file,scannerPdfSize,scannerPdf);
                }
                if(readOnlyReview&&uri==null&&(expectedCleanerRevision==null||!expectedCleanerRevision.equals(result.identity)))
                    throw new PreviewLimit("This file changed. Return to Cleaner and run a new scan.");
                if(result.size==0){result.error=context.getString(R.string.viewer_empty_file);return result;}
                if(kind==Kind.OTHER){result.detected=detect(file);result.error=otherPreviewMessage(context,extension(sourceName));return result;}
                result.key=sourcePath+'\0'+allowRoot+':'+result.identity;
                boolean ambiguousTransport=kind==Kind.TEXT&&VideoFormats.ambiguousTransport(extension(sourceName));
                if(kind==Kind.VIDEO||ambiguousTransport){
                    int packet=transportPacketSize(file,result.size);
                    result.directTransport=packet==188;
                    result.transportStream=ambiguousTransport&&packet!=0;
                }
                boolean preciseMetadata=!readOnlyReview&&Build.VERSION.SDK_INT>=27;
                if(restoreState&&preciseMetadata)synchronized(VIEW_STATES){result.state=VIEW_STATES.get(result.key);}
                if(kind==Kind.EBOOK&&restoreState&&result.state==null&&!readOnlyReview&&uri==null&&!allowRoot){
                    EpubBookmark.Mark mark=EpubBookmark.read(context,result.key);
                    if(mark!=null){result.state=new ViewState();result.state.page=mark.chapter;result.state.scrollY=mark.scroll;}
                }
                if(result.transportStream){
                    result.media=file;file=null;return result;
                }
                int wantedPage=result.state==null?requestedPage:result.state.page;
                String cacheKey=result.key+':'+kind+':'+(kind==Kind.PDF?wantedPage:0)+':'+sourceName+':'+language;
                // API 26 exposes only whole-second metadata. Slides are read lazily; don't retain pages and their images in the general cache.
                boolean isPresentation=kind==Kind.OFFICE&&OfficePreview.format(sourceName)==OfficePreview.Format.SLIDES;
                boolean isWorkbook=kind==Kind.OFFICE&&OfficePreview.format(sourceName)==OfficePreview.Format.SHEET;
                boolean cacheable=preciseMetadata&&kind!=Kind.APK&&kind!=Kind.SEVEN_Z&&kind!=Kind.EBOOK&&!isPresentation&&!isWorkbook;
                PreviewData existing=cacheable?CACHE.get(cacheKey):null;
                if(existing!=null){existing.copyTo(result);return result;}
                if (kind == Kind.IMAGE || kind == Kind.PDF) {
                    if (result.size > MAX_DOCUMENT_BYTES) throw new PreviewLimit("Files larger than 128 MiB need another app.");
                    if (kind == Kind.IMAGE) decodeImage(file, result); else renderPdf(file, result,wantedPage);
                } else if (kind == Kind.SVG) {
                    try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))){
                        SvgPreview.Result vector=SvgPreview.read(input);result.picture=vector.picture;result.vectorBytes=vector.source.length*32;
                        result.width=vector.picture.getWidth();result.height=vector.picture.getHeight();result.text=PreviewText.read(new java.io.ByteArrayInputStream(vector.source));}
                } else if (kind == Kind.TEXT || kind==Kind.MARKDOWN || kind==Kind.HTML) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) { result.text = PreviewText.read(input); }
                    checkCancelled();if(kind==Kind.MARKDOWN)result.formatted=RichText.markdown(result.text.text);else if(kind==Kind.HTML)result.formatted=RichText.html(result.text.text);
                } else if (kind == Kind.OFFICE) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                        if(isPresentation){
                            try{result.slide=PresentationSlide.render(OfficePreview.readSlide(input.getChannel(),wantedPage),false);}
                            catch(IOException unavailable){
                                checkCancelled();
                                // The same bounded text-only reader stays available when visual drawing is unsupported.
                                input.getChannel().position(0);
                                try{result.office=OfficePreview.read(input.getChannel(),OfficePreview.Format.SLIDES);}
                                catch(IOException noOutline){throw unavailable;}
                            }
                        }else if(isWorkbook){
                            try{result.worksheet=OfficePreview.readWorksheet(input.getChannel(),wantedPage,false);}
                            catch(IOException unavailable){
                                checkCancelled();input.getChannel().position(0);
                                try{result.office=OfficePreview.read(input.getChannel(),OfficePreview.Format.SHEET);}
                                catch(IOException noSummary){throw unavailable;}
                            }
                        }else result.office=OfficePreview.read(input.getChannel(),OfficePreview.format(sourceName));
                    }
                } else if (kind == Kind.EBOOK) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                        result.ebook=EpubTextBook.read(input.getChannel(),wantedPage);
                        result.ebookPictures=EpubRasterImages.decode(result.ebook);
                    }
                } else if (kind == Kind.ZIP) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) { result.archive = ZipDirectory.read(input.getChannel()); }
                } else if (kind == Kind.SEVEN_Z) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input =
                                 new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                        result.sevenZip = SevenZipArchive.inspect(input.getChannel());
                    }
                } else if (kind == Kind.STREAM_ARCHIVE) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input =
                                 new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                        StreamArchiveExtraction.Format format=StreamArchiveExtraction.format(sourceName);
                        if(format==null)throw new IOException("Unrecognized archive format.");
                        if(format.tar)result.tar=TarArchiveListing.read(input.getChannel(),format.gzip);
                        else StreamArchiveExtraction.inspect(input.getChannel(),format);
                    }
                } else if (kind == Kind.APK) {
                    result.apk = ApkInstallAction.inspect(context,file);
                } else if (kind != Kind.DEX) {
                    if(kind==Kind.VIDEO&&!result.directTransport&&Build.VERSION.SDK_INT>=29&&"mp4".equals(extension(sourceName))
                            &&result.size<BrowserHlsMuxer.MP4_AUTO_LIMIT){
                        boolean packed=false;
                        try{packed=BrowserHlsMuxer.hasPackedAudio(file.getFileDescriptor());}
                        catch(IOException unreadable){/* The normal preview can try other formats. */}
                        if(packed){
                            checkCancelled();
                            result.repairedMedia=java.io.File.createTempFile("preview-audio-",".mp4",context.getCacheDir());
                            BrowserHlsMuxer.repairPackedAudio(file.getFileDescriptor(),result.repairedMedia.toPath(),this::checkCancelled);
                        }
                    }
                    result.media=file;file=null;
                }
                if(result.text!=null){
                    CsvPreview.Format delimiters=kind==Kind.TEXT?CsvPreview.format(sourceName):null;
                    if(delimiters!=null)try{result.table=CsvPreview.parse(result.text,delimiters,false);}
                    catch(CsvPreview.Malformed malformed){result.tableMalformed=true;}
                    if(result.table==null)result.code=CodeSyntax.model(sourceName,result.text.text,language);
                }
                checkCancelled();
                if(file!=null){
                    if(!result.identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor())))){throw new IOException("File changed while loading.");}
                    if(cacheable)CACHE.put(cacheKey,new PreviewData(result));
                }
            } catch (StackOverflowError complex) {
                result.close();result.error=PreviewJob.this.context.getString(R.string.viewer_this_file_is_too_complex_to_preview);
            } catch (OutOfMemoryError exhausted) {
                result.close(); result.error = PreviewJob.this.context.getString(R.string.viewer_this_file_needs_too_much_memory_to_preview);
            } catch (SecurityException denied) {
                result.close(); result.error = kind == Kind.PDF ? PreviewJob.this.context.getString(R.string.viewer_this_pdf_is_protected_or_cannot_be_rendered)
                        : PreviewJob.this.context.getString(R.string.viewer_file_access_expired_or_was_denied_return_to);
            } catch (Exception failure) {
                result.close();
                if (failure instanceof PreviewLimit || (failure instanceof IOException && (kind == Kind.TEXT || kind == Kind.OFFICE || kind == Kind.EBOOK || kind == Kind.ZIP || kind == Kind.STREAM_ARCHIVE || kind == Kind.SEVEN_Z || kind == Kind.APK || kind==Kind.SVG || kind==Kind.MARKDOWN || kind==Kind.HTML)))
                    result.error = FailureText.display(PreviewJob.this.context, failure.getMessage());
                else result.error = PreviewJob.this.context.getString(R.string.viewer_could_not_preview_this_file_it_may_have);
                if (result.error == null || result.error.length() > 240) result.error = PreviewJob.this.context.getString(R.string.viewer_could_not_read_this_file);
                if(!cancelled.get())result.detected=detect(file);
            } finally { if (file != null) try { file.close(); } catch (IOException ignored) { }result.cpuNanos=android.os.Debug.threadCpuTimeNanos()-cpuStart; }
            return result;
        }

        static String detect(ParcelFileDescriptor file){
            if(file==null)return null;
            try{
                byte[] head=new byte[FileSignature.HEAD];
                return FileSignature.ending(head,Os.pread(file.getFileDescriptor(),head,0,head.length,0));
            }catch(android.system.ErrnoException|IOException|RuntimeException unreadable){return null;}
        }

        private static int transportPacketSize(ParcelFileDescriptor file,long size) throws android.system.ErrnoException, IOException {
            if(size<4L*188)return 0;
            byte[] header=new byte[(int)Math.min(size,5L*204)];
            int read=Os.pread(file.getFileDescriptor(),header,0,header.length,0);
            for(int packet:new int[]{188,192,204}){
                int offset=packet==192?4:0;
                if(read<=offset+3*packet)continue;
                boolean sync=true;
                for(int i=0;i<4;i++)if(header[offset+i*packet]!=0x47){sync=false;break;}
                if(sync)return packet;
            }
            return 0;
        }

        private void decodeImage(ParcelFileDescriptor file, PreviewResult result) throws Exception {
            decodeImage(file,result,MAX_BITMAP_EDGE);
        }

        private void decodeImage(ParcelFileDescriptor file, PreviewResult result,int maxEdge) throws Exception {
            BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(), null, bounds);
            checkCancelled();
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw new PreviewLimit("This image format is unsupported on this device.");
            result.width = bounds.outWidth; result.height = bounds.outHeight;
            result.orientation = ImageOrientation.read(file);
            checkCancelled(); Os.lseek(file.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inPreferredConfig = Bitmap.Config.ARGB_8888; options.inScaled = false;
            options.inSampleSize = 1;
            while ((long) Math.ceil(bounds.outWidth / (double) options.inSampleSize) * (long) Math.ceil(bounds.outHeight / (double) options.inSampleSize) > MAX_BITMAP_PIXELS
                    || Math.ceil(bounds.outWidth / (double) options.inSampleSize) > maxEdge || Math.ceil(bounds.outHeight / (double) options.inSampleSize) > maxEdge) {
                if (options.inSampleSize > (1 << 28)) throw new PreviewLimit("This image is too large to preview.");
                options.inSampleSize *= 2;
            }
            result.bitmap = BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(), null, options);
            checkCancelled();
            if (result.bitmap == null) throw new PreviewLimit("This image format is unsupported on this device.");
            if ((long) result.bitmap.getWidth() * result.bitmap.getHeight() > MAX_BITMAP_PIXELS
                    || result.bitmap.getWidth() > maxEdge || result.bitmap.getHeight() > maxEdge
                    || result.bitmap.getAllocationByteCount() > MAX_BITMAP_PIXELS * 4L) throw new PreviewLimit("This image needs another app to preview.");
        }

        private void renderPdf(ParcelFileDescriptor file, PreviewResult result,int wantedPage) throws Exception {
            checkCancelled();
            renderPdfPage(file, result, wantedPage);
            checkCancelled();
        }
        private void checkCancelled() throws IOException {
            if (cancelled.get()) throw new IOException("Preview stopped."); PreviewText.cancelled();
        }
    }

    private static void renderPdfPage(ParcelFileDescriptor file, PreviewResult result, int wantedPage) throws Exception {
        renderPdfPage(file,result,wantedPage,MAX_PDF_EDGE);
    }

    private static void renderPdfPage(ParcelFileDescriptor file, PreviewResult result, int wantedPage,int maxEdge) throws Exception {
        // Older PdfRenderer constructors leave their input open on failure.
        try (ParcelFileDescriptor input = ParcelFileDescriptor.dup(file.getFileDescriptor());
             PdfRenderer renderer = new PdfRenderer(input)) {
            PreviewText.cancelled();
            result.pageCount = renderer.getPageCount();
            if (result.pageCount <= 0) throw new PreviewLimit("This PDF has no pages.");
            result.page = Math.max(0, Math.min(wantedPage, result.pageCount - 1));
            try (PdfRenderer.Page pdf = renderer.openPage(result.page)) {
                int width = pdf.getWidth(), height = pdf.getHeight();
                if (width <= 0 || height <= 0) throw new PreviewLimit("This PDF page cannot be rendered.");
                float scale = Math.min(maxEdge / (float) Math.max(width, height),
                        (float) Math.sqrt(MAX_BITMAP_PIXELS / ((double) width * height)));
                int bitmapWidth = Math.max(1, (int) (width * scale)), bitmapHeight = Math.max(1, (int) (height * scale));
                result.bitmap = Bitmap.createBitmap(bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888);
                result.bitmap.eraseColor(Color.WHITE);
                pdf.render(result.bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                PreviewText.cancelled();
            }
        }
    }

    // Inline previews use the same no-follow source and decoders, with smaller rendered images.
    enum QuickKind { IMAGE, PDF, TEXT, TABLE, WORKSHEET, AUDIO, VIDEO, UNSUPPORTED }
    static QuickKind quickKind(String name) {
        if(CsvPreview.format(name)!=null)return QuickKind.TABLE;
        if(OfficePreview.format(name)==OfficePreview.Format.SHEET)return QuickKind.WORKSHEET;
        switch (kindFor(name,mimeFor(name))) {
            case IMAGE: return QuickKind.IMAGE;
            case PDF: return QuickKind.PDF;
            case TEXT: case MARKDOWN: case HTML: return QuickKind.TEXT;
            case AUDIO: return QuickKind.AUDIO;
            case VIDEO: return QuickKind.VIDEO;
            default: return QuickKind.UNSUPPORTED;
        }
    }
    static final class InlineImage implements AutoCloseable {
        final Bitmap bitmap;
        final int orientation;
        InlineImage(Bitmap bitmap,int orientation){this.bitmap=bitmap;this.orientation=orientation;}
        @Override public void close(){if(!bitmap.isRecycled())bitmap.recycle();}
    }
    /** The preview the contents allow when the name does not say, or says something else; null when there is none. */
    static Object readDetected(Context context,FileEntry entry,boolean root,QuickKind tried)throws Exception {
        String ending;
        try(ParcelFileDescriptor file=SafeFileAccess.openPreview(context,entry.path(),root)){ending=PreviewJob.detect(file);}
        QuickKind found=ending==null?QuickKind.UNSUPPORTED:quickKind("x."+ending);
        return found==tried||found!=QuickKind.IMAGE&&found!=QuickKind.PDF&&found!=QuickKind.TEXT?null:readInline(context,entry,root,found);
    }
    static Object readInline(Context context,FileEntry entry,boolean root,QuickKind format)throws Exception {
        if(format==QuickKind.UNSUPPORTED)throw new IOException("Quick preview isn’t available for this file type.");
        try(ParcelFileDescriptor file=SafeFileAccess.openPreview(context,entry.path(),root)) {
            long bytes=file.getStatSize();
            if(bytes<0)throw new IOException("This file cannot be read here.");
            if(format!=QuickKind.TEXT&&format!=QuickKind.TABLE&&bytes>MAX_DOCUMENT_BYTES)
                throw new IOException("This file is too large for quick preview.");
            if(format==QuickKind.TEXT||format==QuickKind.TABLE) {
                String identity=format==QuickKind.TABLE?RootFileProvider.identity(Os.fstat(file.getFileDescriptor())):null;
                try(ParcelFileDescriptor.AutoCloseInputStream input=
                            new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                    PreviewText.Result text=PreviewText.read(input);
                    if(identity!=null){
                        if(!identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor()))))
                            throw new IOException("The file changed. Reopen it to preview.");
                        try{return CsvPreview.parse(text,CsvPreview.format(entry.name),true);}
                        catch(CsvPreview.Malformed malformed){/* Show inert source instead. */}
                    }
                    String value=text.text;
                    // The quick viewport scrolls. Keep an independent UI-layout budget.
                    int end=Math.min(value.length(),12_000),lines=0;
                    for(int i=0;i<end;i++) {
                        char c=value.charAt(i);
                        if((c=='\n'||c=='\r'&&(i+1>=end||value.charAt(i+1)!='\n'))&&++lines>=180){
                            end=i;break;
                        }
                    }
                    if(end<value.length()&&end>0&&Character.isHighSurrogate(value.charAt(end-1)))end--;
                    boolean partial=text.truncated||end<value.length();
                    return (end==value.length()?value:value.substring(0,end))
                            +(partial?"\n\n" + context.getString(R.string.viewer_inline_limit):"");
                }
            }
            String identity=RootFileProvider.identity(Os.fstat(file.getFileDescriptor()));
            if(format==QuickKind.WORKSHEET){
                try(ParcelFileDescriptor.AutoCloseInputStream input=
                            new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(file.getFileDescriptor()))) {
                    OfficePreview.Worksheet worksheet=OfficePreview.readWorksheet(input.getChannel(),0,true);
                    if(!identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor()))))
                        throw new IOException("The file changed. Reopen it to preview.");
                    return worksheet;
                }
            }
            try(PreviewResult result=new PreviewResult()) {
                if(format==QuickKind.PDF) renderPdfPage(file,result,0,960);
                else if(format==QuickKind.IMAGE) {
                    PreviewJob worker=new PreviewJob(null,context,null,Kind.IMAGE,0,0);
                    worker.decodeImage(file,result,960);
                } else throw new IOException("Select Play to preview audio or video.");
                PreviewText.cancelled();
                if(!identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor()))))
                    throw new IOException("The file changed. Reopen it to preview.");
                InlineImage image=new InlineImage(result.bitmap,result.orientation);
                result.bitmap=null;
                return image;
            }
        }
    }

    /** Codec/descriptor checks without launching an Activity or touching a user's files. */
    static PreviewCheck checkForProbe(Context context, Uri uri, String name, int page) {
        PreviewJob task = new PreviewJob(null, context.getApplicationContext(), uri, kindFor(name, mimeFor(name)), page, 0);
        task.sourceName = name;
        try (PreviewResult result = task.read()) { return new PreviewCheck(result); }
    }
    static final class PreviewCheck {
        final String error, text;
        final int width, height, bitmapWidth, bitmapHeight, orientation, page, pageCount, archiveEntries;
        final boolean truncated, mediaDescriptor;
        PreviewCheck(PreviewResult result) {
            error = result.error; text = result.text == null ? null : result.text.text;
            width = result.width; height = result.height; orientation = result.orientation; page = result.page; pageCount = result.pageCount;

            bitmapWidth = result.bitmap == null ? 0 : result.bitmap.getWidth(); bitmapHeight = result.bitmap == null ? 0 : result.bitmap.getHeight();
            archiveEntries = result.archive == null ? 0 : result.archive.entries.size();
            truncated = result.text != null && result.text.truncated; mediaDescriptor = result.media != null && result.media.getFileDescriptor().valid();
        }
    }

    private static final class Delivery implements Runnable {
        final WeakReference<FileViewerActivity> owner;
        final PreviewResult result;
        final int generation;
        final AtomicBoolean cancelled;
        Delivery(WeakReference<FileViewerActivity> owner, PreviewResult result, int generation, AtomicBoolean cancelled) {
            this.owner = owner; this.result = result; this.generation = generation; this.cancelled = cancelled;
        }
        @Override public void run() {
            FileViewerActivity activity = owner.get();
            if (activity == null || cancelled.get()) result.close(); else activity.accept(result, generation);
        }
    }
    private static final class PreviewLimit extends IOException {
        PreviewLimit(String message) { super(message); }
    }
}
