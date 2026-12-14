package dev.fastsearch.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.Menu;
import android.view.MenuItem;
import android.view.SubMenu;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.MetadataOrder;
import dev.fastsearch.core.SearchQuery;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.OutputStreamWriter;
import java.text.DateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** The results own the screen; secondary controls live in native menus. */
public final class MainActivity extends Activity implements FileIndex.Listener {
    private static final int FILE_MANAGER=FileTypes.LABELS.length;
    private static final int MATCH_OPTIONS=30751, RESET_MATCH_OPTIONS=5, TYPO_MATCH_OPTION=6;
    private static final int MAX_TYPO_CANDIDATES=250_000, MAX_TYPO_RESULTS=128;
    // Debug-only bounded index; the index owns application context and tests clear it.
    @SuppressWarnings("StaticFieldLeak")
    private static volatile FileIndex probeIndex;
    static void setProbeIndex(FileIndex value){if(!BuildConfig.DEBUG)throw new IllegalStateException("Debug probe only");probeIndex=value;}
    private static volatile boolean instrumentationPermissionProbe;
    private boolean intentPermissionProbe;
    private boolean inPermissionProbe(){return BuildConfig.DEBUG&&(intentPermissionProbe||instrumentationPermissionProbe);}
    static void setPermissionProbe(boolean value){if(!BuildConfig.DEBUG)throw new IllegalStateException("Debug probe only");instrumentationPermissionProbe=value;}
    private int INK=0xFF202020, CHROME=0xFFF0F1FA, LINE=0xFFE4E6EF,
            MUTED=0xFF60656B, BLUE=0xFF1A2FFB;
    private UiTheme theme;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor searches=executor("file-search",1);
    // Previews should not queue behind file operations such as clipboard validation.
    private final ThreadPoolExecutor previews=executor("open-preview",2);
    private final ThreadPoolExecutor fileActions=executor("file-action",2);
    private final ThreadPoolExecutor mapOrders=executor("map-order",1),mapFilter=executor("map-filter",1);
    private final AtomicInteger sequence=new AtomicInteger();
    private final Set<String> selection=new HashSet<>();
    private final FileOperationService.Listener operationListener=this::onOperationChanged;
    private Future<?> pending;
    private CancellationSignal deviceCancellation;
    private FileIndex index;
    private FileIndex.State state;
    private SharedPreferences prefs;
    private DeviceSearch deviceSearch;
    private ThumbnailLoader thumbnails;
    private AppOwnerBadges appOwnerBadges;
    private AutoCompleteTextView query;
    private ImageButton webSuggestion;
    private static final String OPEN_DOWNLOAD_FOLDER="open_download_folder";
    private static final String USE_DOWNLOAD_LOCATION="use_download_location";

    static Intent browseDownloads(Context context){
        return new Intent(context,MainActivity.class).putExtra(OPEN_DOWNLOAD_FOLDER,true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    static Intent browseDownloadLocation(Context context){
        return browseDownloads(context).putExtra(USE_DOWNLOAD_LOCATION,true);
    }

    private String downloadFolder(Intent intent){
        boolean usePreference=intent.getBooleanExtra(USE_DOWNLOAD_LOCATION,false);
        intent.removeExtra(OPEN_DOWNLOAD_FOLDER);
        intent.removeExtra(USE_DOWNLOAD_LOCATION);
        File root=Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if(usePreference&&Build.VERSION.SDK_INT>=29){
            BrowserDownloadDestination.Location selected=BrowserDownloadDestination.Location.current(this);
            try{
                String relative=selected.requireFolderPermission(this).substring(BrowserDownloadFolder.DOWNLOADS_PATH.length());
                File location=new File(root,relative);
                if(location.isDirectory())return location.getAbsolutePath();
            }catch(java.io.IOException unavailable){
                android.widget.Toast.makeText(this,unavailable.getMessage(),android.widget.Toast.LENGTH_LONG).show();
            }
        }
        return root.getAbsolutePath();
    }
    private Spinner category;
    private ImageButton refresh,viewMode,sortButton,optionsButton,pasteButton,clearSearch,subtypeButton,locationsButton;
    private TextView status,message,emptyText,selectionCount,sectionLabel,folderPath,mapSelection;
    private LinearLayout resultStrip, gridControls;
    private Button gridSelect,gridModePill;
    private LinearLayout folderBar;
    private LinearLayout mapLegend,mapSizeKey;
    private TextView mapLayoutToggle;
    private final TextView[] mapSizeSwatches=new TextView[StorageMapView.SIZE_LABELS.length];
    private int mapSizeBand=StorageMapData.UNKNOWN;
    private ScrollView mapDetails;
    private ImageButton folderUp,folderHistoryButton,mapListButton;
    private StorageMapView mapView;
    private TextView folderOverview;
    private Bundle dualPaneState;
    private final ArrayList<Bundle> workspaces=new ArrayList<>();
    private final Object workspaceDragToken=new Object();
    private int workspace,workspaceDrag=-1;
    private boolean restoringWorkspace;
    private HorizontalScrollView workspaceStrip;
    private View activeTabRule;
    private PullRefreshIndicator refreshPulse;
    private LinearLayout workspaceTabs;
    private Button emptyAction;
    private ProgressBar progress;
    private static final String SEARCH_BAR_AT_BOTTOM="searchBarAtBottom";
    private boolean searchBarAtBottom;
    private LinearLayout searchBar,controls,selectionBar;
    private FrameLayout body;
    private AbsListView results;
    private LinearLayout empty;
    private LoadingSkeleton skeleton;
    private boolean longPressConsumed;
    private FileHoldActions itemActions;
    private final int[] itemScreen=new int[2];
    private final android.graphics.Rect itemVisible=new android.graphics.Rect();
    private boolean pullRefreshArmed;
    private float pullStartX, pullStartY;
    private ResultsAdapter adapter;
    private List<FileEntry> lastEntries;
    private FileEntry selected,mapPreview;
    private String folderScope,rootHome;
    private final ArrayList<Bundle> folderHistory=new ArrayList<>();
    private Bundle browseRestore;
    private boolean openingPreview;
    private boolean widgetSearchFocus;
    private static final String PREVIEW_WINDOWS="preview.windows";
    private static final int MAX_PREVIEW_WINDOWS=4;
    private final ArrayList<Bundle> minimizedPreviews=new ArrayList<>();
    private LinearLayout previewDock;
    private Button resumePreview;
    private String revealedPreviewPath, incomingSearchName;
    private String subtype;
    private int subtypeCategory;
    private List<FileSubtypes.Choice> availableSubtypes=Collections.emptyList();
    private PopupWindow subtypePopup;
    private MenuDialog navigationMenu;
    private FolderPathDialog pathDialog;
    private int sort,layoutMode,activeLayout=-1,multiTypes;
    private AppSheet activeSheet;
    private static final int CLEANER_PREVIEW_REQUEST=1734;
    private AppSheet cleanerPreviewOwner;
    private Runnable cleanerPreviewReturn;
    private CleanerMediaTrash.Request cleanerTrashRequest;
    private java.util.function.Consumer<CleanerMediaTrash.Receipt> cleanerTrashReturn;
    private StorageDrawer storageDrawer;
    private String overviewVolumeRoot;
    private String cacheRootForLabels;
    private boolean drawerSwipe,drawerSwipeHandled;
    private float drawerStartX,drawerStartY;
    private SpotlightTour spotlightTour;
    private int gridWidth=112;
    private android.view.ScaleGestureDetector resultPinch;
    private boolean pinchArmed,pinchingResults;
    private float pinchScale=1,screenOffsetX,screenOffsetY;
    private boolean mixedDeviceSearch;
    private boolean descending,initialRequested,waitingPermission,searchRunning,showHidden,reportedFullyDrawn;
    private boolean indexScopePermission;
    private boolean matchCase,wholeWord,matchPath,regex,selectionMode,allSelected;
    private boolean tolerateTypos,typoResults;
    private String provisionalSearchKey;
    private Runnable saveSearchRows;
    private long totalFileMatches,lastSearchMillis;
    // Accessed only by the search worker. Keep one full Root view for repeat location switches.
    private RootSearchResult rootSearchResult;
    private final ArrayList<DeviceSearch.Page> devicePages=new ArrayList<>();
    private final ArrayList<String> deviceStarts=new ArrayList<>();
    private final ArrayList<Long> deviceOffsets=new ArrayList<>();
    private int firstDevicePage;
    private String deviceNext;
    private boolean restoringDeviceScroll;
    private boolean refreshResults;
    private boolean storageMap,mapList,mapSearchResults;
    private Bundle resultMapReturn;
    private String mapRowsScope;
    private List<StorageMapData.Tile> mapTiles=Collections.emptyList(),orderedMapTiles=Collections.emptyList();
    private int mapSort;
    private boolean mapDescending;
    private Future<?> pendingMapOrder,pendingMapFilter;
    private int mapFilterRevision,mapFolderCount;
    private Map<String,Long> mapSizes=Collections.emptyMap();
    private long mapTotalBytes;
    private StorageMapData.Analysis mapAnalysis=new StorageMapData.Analysis(new StorageMapData.Scale(0,0),null,false);
    private static final long FOREGROUND_CHANGE_CHECK_MS=850;
    private static final long UNINDEXED_FOLDER_CHECK_MS=5_000;
    private long lastFolderCheck;
    private final ThreadPoolExecutor rootWatches=executor("open-root-folder",1);
    private CancellationSignal rootWatchCancellation;
    private Runnable rootWatchDeadline;
    private String rootWatchScope,rootWatchFailedScope,rootWatchVisit,rootDeltaScope;
    private java.util.concurrent.atomic.AtomicBoolean rootWatchReady;
    private boolean rootWatchMap;
    private final Runnable folderRefresh=this::refreshOpenFolder;
    private boolean observingMedia,mediaPending;
    private static final long MEDIA_BATCH_MS=300, MEDIA_FIRST_MS=32;
    private long nextMediaRefresh;
    private final Runnable mediaRefresh=()->{
        mediaPending=false;
        nextMediaRefresh=android.os.SystemClock.uptimeMillis()+MEDIA_BATCH_MS;
        if(observingMedia&&state.loaded&&state.lastScanMillis>0)
            index.discoverOnOpen(storageMap&&!mapSearchResults?mapScope():folderScope);
    };
    private final android.database.ContentObserver mediaObserver=new android.database.ContentObserver(ui){
        @Override public void onChange(boolean self){
            if(!observingMedia||mediaPending)return;
            mediaPending=true;
            // Let a lone publication through promptly. Coalesce follow-up signals
            // without querying the provider more than once per batch interval.
            long now=android.os.SystemClock.uptimeMillis();
            ui.postAtTime(mediaRefresh,Math.max(now+MEDIA_FIRST_MS,nextMediaRefresh));
        }
    };

    private static ThreadPoolExecutor executor(String name,int waiting) {
        return new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,new ArrayBlockingQueue<>(waiting),
                task->new Thread(task,name),new ThreadPoolExecutor.AbortPolicy());
    }
    private static final class RootSearchResult {
        final java.lang.ref.WeakReference<List<FileEntry>> snapshot;
        final int sort;
        final boolean descending, showHidden;
        final List<FileEntry> rows;
        final FileSections sections;

        RootSearchResult(List<FileEntry> snapshot, int sort, boolean descending, boolean showHidden,
                         List<FileEntry> rows, FileSections sections) {
            this.snapshot = new java.lang.ref.WeakReference<>(snapshot);
            this.sort = sort;
            this.descending = descending;
            this.showHidden = showHidden;
            this.rows = rows;
            this.sections = sections;
        }
    }
    @Override public void onCreate(Bundle saved) {
        theme=UiTheme.apply(this);INK=theme.ink;CHROME=theme.chrome;LINE=theme.line;MUTED=theme.muted;BLUE=theme.accent;
        super.onCreate(saved);
        ArchiveEditedCopy.recoverInterruptedEdits(this);
        theme.bars(this);
        itemActions=new FileHoldActions(theme,this::fileTargetAt,new FileHoldActions.QuickMode(
                ()->prefs.getBoolean(QuickPreviewCard.PREFERENCE,false),()->index.isRootEnabled(),previews));
        intentPermissionProbe=BuildConfig.DEBUG&&getPackageName().endsWith(".fresh")&&getIntent().getBooleanExtra("permissionProbe",false);
        prefs=getSharedPreferences("ui",MODE_PRIVATE);
        searchBarAtBottom=prefs.getBoolean(SEARCH_BAR_AT_BOTTOM,false);
        boolean initialDescending=!prefs.getBoolean("descendingDefault4",false);
        if(initialDescending)prefs.edit().putBoolean("descending",true).putBoolean("descendingDefault4",true).apply();
        index=probeIndex==null?FileIndex.get(this):probeIndex;state=index.getState();
        itemActions.setFolderSizes(index.folderSizes());
        if(BuildConfig.DEBUG&&probeIndex==index){
            try{cacheRootForLabels=getCacheDir().getCanonicalPath();}
            catch(java.io.IOException unavailable){cacheRootForLabels=getCacheDir().getPath();}
        }
        deviceSearch=new DeviceSearch(this);thumbnails=new ThumbnailLoader(this);
        appOwnerBadges=new AppOwnerBadges(this,index::isRootEnabled);
        sort=saved==null?prefs.getInt("sort",3):saved.getInt("sort",3);
        descending=initialDescending||(saved==null?prefs.getBoolean("descending",true):saved.getBoolean("descending",true));
        gridWidth=Math.max(72,Math.min(240,saved==null?prefs.getInt("gridWidth",112):saved.getInt("gridWidth",112)));
        layoutMode=saved==null?prefs.getInt("view",0):saved.getInt("layout",prefs.getInt("view",0));multiTypes=saved==null?prefs.getInt("types",0):saved.getInt("types",0);
        showHidden=prefs.getBoolean("showHidden",true);
        storageMap=saved==null?prefs.getBoolean("storageMap",false):saved.getBoolean("storageMap");
        mapSearchResults=storageMap&&(saved==null?prefs.getBoolean("mapSearchResults",false):saved.getBoolean("mapSearchResults"));
        resultMapReturn=saved==null?null:saved.getBundle("resultMapReturn");
        mapSort=prefs.getInt("mapSort",2);mapDescending=prefs.getBoolean("mapDescending",true);
        mapList=saved!=null&&saved.getBoolean("mapList");
        matchCase=prefs.getBoolean("case",false);wholeWord=prefs.getBoolean("word",false);
        matchPath=prefs.getBoolean("path",false);regex=prefs.getBoolean("regex",false);
        tolerateTypos=prefs.getBoolean("tolerateTypos",true);
        initialRequested=saved!=null&&saved.getBoolean("initialRequested",false);
        WidgetToolsRouteActivity.Launch widgetTools=saved==null?WidgetToolsRouteActivity.take(this,getIntent()):null;
        int widgetDestination=widgetTools!=null?AnythingWidgetProvider.FILES:
                saved==null?AnythingWidgetProvider.destination(getIntent()):AnythingWidgetProvider.NONE;
        boolean widgetLaunch=widgetDestination!=AnythingWidgetProvider.NONE;
        Bundle start=saved==null?(widgetLaunch?new Bundle():startingLocation()):null;
        folderScope=saved==null?start.getString("scope"):saved.getString("scope");
        overviewVolumeRoot=saved==null?null:saved.getString("overviewVolumeRoot");
        rootHome=saved==null?start.getString("rootHome"):saved.getString("rootHome");
        subtype=saved==null?null:saved.getString("subtype");
        subtypeCategory=Math.min(FILE_MANAGER,saved==null?prefs.getInt("filter",0):saved.getInt("filter",0));
        if(widgetLaunch){
            if(widgetTools!=null&&widgetTools.folder!=null)folderScope=normalizeFolderPath(widgetTools.folder);
            storageMap=false;mapSearchResults=false;multiTypes=0;
            subtypeCategory=widgetDestination==AnythingWidgetProvider.FILES?FILE_MANAGER:0;
            widgetSearchFocus=widgetDestination==AnythingWidgetProvider.SEARCH;
        }
        else if(saved==null&&prefs.getInt("startLocation",2)<2&&isDeviceCategory(subtypeCategory))subtypeCategory=0;
        if(storageMap&&isDeviceCategory(subtypeCategory))subtypeCategory=0;
        boolean downloadFolder=saved==null&&getIntent().getBooleanExtra(OPEN_DOWNLOAD_FOLDER,false);
        if(downloadFolder){
            folderScope=downloadFolder(getIntent());
            rootHome=null;storageMap=false;mapSearchResults=false;multiTypes=0;subtype=null;subtypeCategory=FILE_MANAGER;
        }
        if((subtypeCategory==FILE_MANAGER||storageMap&&!mapSearchResults)&&folderScope==null)folderScope=internalStoragePath();
        if(saved!=null){ArrayList<Bundle> history=saved.getParcelableArrayList("folderHistory");if(history!=null)folderHistory.addAll(history);
            browseRestore=saved.getBundle("browseLocation");}else browseRestore=downloadFolder?null:start;
        if(saved!=null){
            ArrayList<Bundle> previous=saved.getParcelableArrayList("workspaces");
            if(previous!=null&&previous.size()<=8){
                int selected=saved.getInt("workspace"),keptBefore=0;
                for(int i=0;i<previous.size();i++){
                    Bundle tab=previous.get(i);
                    // Ignore the removed workspace type in Android's saved instance state.
                    if(tab!=null&&!tab.getBoolean("analysis")){
                        if(i<selected)keptBefore++;
                        workspaces.add(tab);
                    }
                }
                workspace=Math.max(0,Math.min(workspaces.size()-1,keptBefore));
            }
        }
        if(saved!=null)dualPaneState=saved.getBundle("dualPaneState");
        if(workspaces.isEmpty())workspaces.add(new Bundle());
        readWorkspaceSearchOptions(workspaces.get(workspace));
        if(saved!=null){
            ArrayList<Bundle> windows=saved.getParcelableArrayList(PREVIEW_WINDOWS);
            if(windows!=null)minimizedPreviews.addAll(windows.subList(0,Math.min(windows.size(),MAX_PREVIEW_WINDOWS)));
            else{
                Bundle older=saved.getBundle(FileViewerActivity.EXTRA_MINIMIZED);
                if(older!=null)minimizedPreviews.add(older);
            }
        }
        buildUi();initResultPinch();
        category.setSelection(subtypeCategory);
        replaceResults();
        optionsButton.setVisibility(isDeviceCategory(subtypeCategory)?View.GONE:View.VISIBLE);sortButton.setVisibility(isDeviceCategory(subtypeCategory)?View.GONE:View.VISIBLE);
        query.setText(downloadFolder?"":saved==null?start.getString("query",""):saved.getString("query",""));
        if(saved!=null){selectionMode=saved.getBoolean("selecting",false);allSelected=saved.getBoolean("allSelected",false);
            ArrayList<String> marked=saved.getStringArrayList("selectedPaths");if(marked!=null)selection.addAll(marked);lastEntries=state.entries;updateSelection();}
        if(Build.VERSION.SDK_INT>=33)getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,this::handleBack);
        if(widgetLaunch){
            persistWidgetMode();
            if(widgetDestination==AnythingWidgetProvider.FILES)focusWidgetFiles();
        }
        // Restore the last matching page before the first frame, even on a slow SQLite load.
        if(!state.loaded&&!selectionMode&&!isFolderView()&&!storageMap&&!isDeviceCategory(subtypeCategory)
                &&getIntent().getData()==null&&android.content.Intent.ACTION_MAIN.equals(getIntent().getAction()))
            runSearch();
        index.load();
        String localQuery=AnythingNavigation.takeSearch(getIntent());
        if(localQuery!=null)applyWorkspaceDestination(AnythingWidgetProvider.SEARCH,null,localQuery);
        if(!acceptIncomingFile(getIntent())){
            if(widgetTools==null||widgetTools.folder!=null)ui.post(this::offerFileAccess);
            else openWidgetTool(widgetTools);
        }
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(AnythingNavigation.takeHome(intent)){
            if(activeSheet!=null){activeSheet.dismiss();activeSheet=null;}
            if(toolsParent!=null){toolsParent.dismiss();toolsParent=null;}
            dismissNavigationMenus();
            return;
        }
        if(BuildConfig.DEBUG&&Intent.ACTION_MAIN.equals(intent.getAction())&&intent.hasCategory(Intent.CATEGORY_LAUNCHER)){
            intentPermissionProbe=false;
            setIntent(intent);
        }
        if(acceptIncomingFile(intent))return;
        if(intent.getBooleanExtra(OPEN_DOWNLOAD_FOLDER,false)){
            openDrawerFolder(downloadFolder(intent),false);
            return;
        }
        WidgetToolsRouteActivity.Launch widgetTools=WidgetToolsRouteActivity.take(this,intent);
        int destination=widgetTools!=null?AnythingWidgetProvider.FILES:AnythingWidgetProvider.destination(intent);
        String localQuery=AnythingNavigation.takeSearch(intent);
        if(localQuery!=null)destination=AnythingWidgetProvider.SEARCH;
        if(destination==AnythingWidgetProvider.NONE)return;
        applyWorkspaceDestination(destination,widgetTools,localQuery);
    }
    private void applyWorkspaceDestination(int destination,WidgetToolsRouteActivity.Launch widgetTools,String localQuery){
        if(localQuery!=null&&activeSheet!=null)activeSheet.dismiss();
        widgetSearchFocus=destination==AnythingWidgetProvider.SEARCH;
        saveHistory();
        restoringWorkspace=true;
        try{
            clearSelection();clearResultRows();adapter.notifyDataSetChanged();
            query.dismissDropDown();query.setText("");
            storageMap=false;mapList=false;mapSearchResults=false;resultMapReturn=null;
            rootHome=null;overviewVolumeRoot=null;revealedPreviewPath=null;
            folderScope=widgetTools!=null&&widgetTools.folder!=null?normalizeFolderPath(widgetTools.folder):
                    destination==AnythingWidgetProvider.FILES?internalStoragePath():null;
            folderHistory.clear();browseRestore=null;
            multiTypes=0;subtype=null;subtypeCategory=destination==AnythingWidgetProvider.FILES?FILE_MANAGER:0;
            category.setSelection(subtypeCategory);
            if(localQuery!=null)query.setText(localQuery,false);
        }finally{restoringWorkspace=false;}
        optionsButton.setVisibility(View.VISIBLE);sortButton.setVisibility(View.VISIBLE);
        replaceResults();persistWidgetMode();runSearch();saveBrowseLocation();
        if(widgetSearchFocus)focusWidgetSearch();else focusWidgetFiles();
        if(widgetTools!=null)openWidgetTool(widgetTools);
    }
    private void openWidgetTool(WidgetToolsRouteActivity.Launch route){
        ui.post(()->{
            if(isFinishing()||isDestroyed())return;
            if(route.action==WidgetToolsProvider.Action.STORAGE)showStorageOverview();
            else if(route.action==WidgetToolsProvider.Action.CLEANER)showCleaner(CleanerSheet.Mode.TEMP_CACHE);
        });
    }
    private boolean acceptIncomingFile(Intent intent){
        IncomingFile.Route route=IncomingFile.takeRoute(intent);
        if(route==null)return false;
        if(route.path!=null){
            try{fileActions.execute(()->{
                boolean exact=IncomingFile.sameSharedFile(getApplicationContext(),route.path,route.identity);
                ui.post(()->{
                    if(isDestroyed()||isFinishing())return;
                    if(!exact){toast("The shared file moved or changed. Open it from the source app again.");return;}
                    incomingSearchName=null;
                    revealPreviewFile(route.path);
                });
            });}catch(RejectedExecutionException busy){toast("File access is busy. Try again.");}
        }else{
            restoringWorkspace=true;
            try{
                clearSelection();clearResultRows();adapter.notifyDataSetChanged();
                storageMap=false;mapList=false;mapSearchResults=false;resultMapReturn=null;
                rootHome=null;overviewVolumeRoot=null;revealedPreviewPath=null;
                folderScope=internalStoragePath();folderHistory.clear();browseRestore=null;
                multiTypes=0;subtype=null;subtypeCategory=0;category.setSelection(0);
                incomingSearchName=route.name;
                query.dismissDropDown();query.setText(route.name);query.clearFocus();
            }finally{restoringWorkspace=false;}
            optionsButton.setVisibility(View.VISIBLE);sortButton.setVisibility(View.VISIBLE);
            replaceResults();runSearch();
            toast("Searching by name. Results may not be the same file.");
        }
        return true;
    }
    private boolean hasIncomingSearch(){
        return incomingSearchName!=null&&query!=null&&incomingSearchName.contentEquals(query.getText());
    }
    private String storableQuery(){return hasIncomingSearch()?"":query.getText().toString();}
    private void focusWidgetFiles(){
        // clearFocus() alone can put initial focus straight back on the first EditText (Android 8).
        body.setFocusableInTouchMode(true);
        body.requestFocus();
        android.os.IBinder token=body.getWindowToken();
        android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
        if(token!=null&&keyboard!=null)keyboard.hideSoftInputFromWindow(token,0);
    }
    private void persistWidgetMode(){
        prefs.edit().putBoolean("storageMap",false).putBoolean("mapSearchResults",false)
                .putInt("filter",subtypeCategory).putInt("types",0).apply();
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(focused)focusWidgetSearch();
        else {
            // If a root manager takes the screen before su's handshake, do not
            // keep opening its authorization prompt on return to the same folder.
            if(rootWatchReady!=null&&!rootWatchReady.get())rootWatchFailedScope=rootWatchScope;
            cancelRootWatch();
        }
    }
    private void focusWidgetSearch(){
        if(!widgetSearchFocus||query==null||!hasWindowFocus())return;
        query.post(()->{
            if(!widgetSearchFocus||isFinishing()||isDestroyed()||!hasWindowFocus())return;
            widgetSearchFocus=false;
            if(query.requestFocus()){
                android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(keyboard!=null)keyboard.showSoftInput(query,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }
    @Override protected void onStart(){
        super.onStart();thumbnails.resume();appOwnerBadges.resume();index.addListener(this);FileOperationService.addListener(operationListener);
        onChanged(index.getState());updateClipboard();checkUpdates();
        if(isFolderView()&&!searchRunning)updateFiles();
        try{
            android.net.Uri mediaUri=android.net.Uri.parse("content://"+android.provider.MediaStore.AUTHORITY);
            getContentResolver().registerContentObserver(mediaUri,true,mediaObserver);
            observingMedia=true;
        }catch(SecurityException denied){observingMedia=false;}
        ui.postDelayed(folderRefresh,FOREGROUND_CHANGE_CHECK_MS);
    }
    @Override protected void onStop(){
        if(saveSearchRows!=null){ui.removeCallbacks(saveSearchRows);saveSearchRows.run();}
        ui.removeCallbacks(folderRefresh);
        if(observingMedia)getContentResolver().unregisterContentObserver(mediaObserver);
        observingMedia=mediaPending=false;
        ui.removeCallbacks(mediaRefresh);
        cancelRootWatch();
        if(itemActions!=null)itemActions.stop();
        thumbnails.pause();appOwnerBadges.pause();
        // Android Files stops this Activity. Keep only the originating Connected Folders session
        // alive for its exact outstanding result; ordinary sheets still close in the background.
        boolean returningConnected=connectedFolders!=null&&activeSheet==connectedFolders.dialog()&&connectedFolders.awaitingPicker();
        if(activeSheet!=null&&cleanerPreviewOwner!=activeSheet&&toolsParent!=activeSheet&&!returningConnected){activeSheet.dismiss();activeSheet=null;}
        if(spotlightTour!=null)spotlightTour.close();
        if(storageDrawer!=null)storageDrawer.dismiss();
        if(pathDialog!=null)pathDialog.dismiss();
        saveHistory();saveBrowseLocation();prefs.edit().putInt("sort",sort).putBoolean("descending",descending)
                .putInt("filter",category.getSelectedItemPosition()).apply();
        index.removeListener(this);FileOperationService.removeListener(operationListener);super.onStop();
    }
    @Override protected void onDestroy(){
        if(connectedFolders!=null)connectedFolders.dialog().dismiss();
        if(toolsParent!=null){toolsParent.dismiss();toolsParent=null;}
        if(cleanerPreviewOwner!=null){cleanerPreviewOwner.dismiss();cleanerPreviewOwner=null;}
        cleanerPreviewReturn=null;
        dismissNavigationMenus();
        if(subtypePopup!=null)subtypePopup.dismiss();
        if(isFinishing())while(!minimizedPreviews.isEmpty())discardMinimizedPreview(0);
        sequence.incrementAndGet();if(pending!=null)pending.cancel(true);
        if(deviceCancellation!=null)deviceCancellation.cancel();
        cancelRootWatch();rootWatches.shutdownNow();
        searches.shutdownNow();fileActions.shutdownNow();previews.shutdownNow();mapOrders.shutdownNow();mapFilter.shutdownNow();thumbnails.close();appOwnerBadges.close();
        ui.removeCallbacksAndMessages(null);index.removeListener(this);FileOperationService.removeListener(operationListener);
        results.setOnScrollListener(null);results.setAdapter(null);adapter.items=Collections.emptyList();
        adapter.devices=Collections.emptyList();lastEntries=null;selection.clear();super.onDestroy();
    }
    @Override public void onTrimMemory(int level){super.onTrimMemory(level);if(thumbnails!=null&&(level==TRIM_MEMORY_RUNNING_LOW||level==TRIM_MEMORY_RUNNING_CRITICAL||level>=TRIM_MEMORY_BACKGROUND))thumbnails.trim();}
    @Override protected void onSaveInstanceState(Bundle b){
        b.putString("overviewVolumeRoot",overviewVolumeRoot);
        b.putInt("layout",layoutMode);b.putInt("gridWidth",gridWidth);
        b.putInt("types",multiTypes);b.putString("query",storableQuery());b.putString("scope",folderScope);b.putString("rootHome",rootHome);b.putInt("sort",sort);
        b.putBoolean("descending",descending);b.putInt("filter",category.getSelectedItemPosition());
        b.putString("subtype",subtype);
        if(!minimizedPreviews.isEmpty())b.putParcelableArrayList(PREVIEW_WINDOWS,new ArrayList<>(minimizedPreviews));
        b.putBoolean("storageMap",storageMap);b.putBoolean("mapSearchResults",mapSearchResults);
        b.putBundle("resultMapReturn",resultMapReturn);
        b.putBoolean("mapList",mapList);b.putBundle("dualPaneState",dualPaneState);saveCurrentWorkspace();
        b.putParcelableArrayList("workspaces",new ArrayList<>(workspaces));b.putInt("workspace",workspace);
        b.putParcelableArrayList("folderHistory",folderHistory);b.putBundle("browseLocation",browseLocation());
        b.putBoolean("initialRequested",initialRequested);super.onSaveInstanceState(b);
        // Saved exclusions alone would select newly arrived files after recreation.
        ArrayList<String> marked=new ArrayList<>();
        long bytes=0;
        if(selectionMode&&!allSelected){
            for(String path:selection){
                bytes+=8+path.length()*2L;
                if(bytes>=128*1024)break;
                marked.add(path);
            }
        }else if(selectionMode)for(FileEntry entry:adapter.items){
            if(!isSelected(entry))continue;
            String path=entry.path();
            bytes+=8+path.length()*2L;
            if(bytes>=128*1024)break;
            marked.add(path);
        }
        boolean carrySelection=selectionMode&&bytes<128*1024&&!marked.isEmpty();
        b.putBoolean("selecting",carrySelection);
        if(carrySelection)b.putStringArrayList("selectedPaths",marked);
    }
    private boolean mainResumed;
    @Override protected void onResume(){super.onResume();mainResumed=true;if(waitingPermission){waitingPermission=false;
        boolean scopeSwitch=indexScopePermission;indexScopePermission=false;
        if(scopeSwitch&&FileIndex.hasAccess(this))startIndexing(true);
        else if(isDeviceCategory(category.getSelectedItemPosition()))runSearch();else if(isFolderView())updateFiles();else if(FileIndex.hasAccess(this))startIndexing();}}
    @Override protected void onPause(){mainResumed=false;super.onPause();}
    // Android 13+ uses the registered platform callback; this handles Android 8-12.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){handleBack();}
    private void handleBack(){if(itemActions!=null&&(itemActions.isOpen()||itemActions.isTracking())){itemActions.stop();return;}if(spotlightTour!=null){spotlightTour.close();return;}
        if(selectionMode)clearSelection();else if(mapSearchResults)setStorageMap(false);
        else if(canGoUp()&&!isDeviceCategory(category.getSelectedItemPosition()))backFolder();
        else if(query.length()>0)query.setText("");else finish();}
    private Bundle browseLocation(){if(browseRestore!=null)return new Bundle(browseRestore);
        Bundle location=new Bundle();location.putString("scope",folderScope);location.putString("query",storableQuery());
        location.putString("rootHome",rootHome);
        if(searchRunning&&!refreshResults)return location;
        int first=results.getFirstVisiblePosition();location.putInt("position",first);
        location.putInt("top",results.getChildCount()==0?0:results.getChildAt(0).getTop()-results.getPaddingTop());
        FileEntry anchor=adapter.fileAt(first);if(anchor!=null)location.putString("anchor",anchor.path());return location;}
    private Bundle startingLocation(){
        Bundle location=new Bundle();int choice=prefs.getInt("startLocation",2);
        location.putString("query",prefs.getString("query",""));
        try{JSONObject saved=new JSONObject(prefs.getString("browseLocation","{}"));
            if(saved.optBoolean("root",index.isRootEnabled())!=index.isRootEnabled())return choice<2?fixedStart(choice):location;
            Bundle current=readLocation(saved.getJSONObject("current"));JSONArray history=saved.optJSONArray("history");
            if(choice<2&&current.getString("rootHome")==null)return fixedStart(choice);
            ArrayList<Bundle> restored=new ArrayList<>();if(history!=null)for(int i=Math.max(0,history.length()-64);i<history.length();i++)restored.add(readLocation(history.getJSONObject(i)));
            folderHistory.addAll(restored);return current;
        }catch(org.json.JSONException ignored){return choice<2?fixedStart(choice):location;}
    }
    private Bundle fixedStart(int choice){Bundle location=new Bundle();
        location.putString("scope",choice==1&&index.isRootEnabled()?"/":internalStoragePath());return location;}
    private static Bundle readLocation(JSONObject saved)throws org.json.JSONException{
        Bundle location=new Bundle();String scope=saved.has("scope")?saved.getString("scope"):null;
        if(scope!=null&&(!scope.startsWith("/")||scope.indexOf('\0')>=0))throw new org.json.JSONException("Invalid folder");
        location.putString("scope",scope);location.putString("query",saved.optString("query",""));
        if(saved.has("rootHome"))location.putString("rootHome",saved.getString("rootHome"));
        location.putInt("position",Math.max(0,saved.optInt("position")));location.putInt("top",saved.optInt("top"));
        if(saved.has("anchor"))location.putString("anchor",saved.getString("anchor"));return location;
    }
    private static JSONObject writeLocation(Bundle location)throws org.json.JSONException{
        return new JSONObject().put("scope",location.getString("scope")).put("query",location.getString("query",""))
            .put("position",location.getInt("position")).put("top",location.getInt("top")).put("anchor",location.getString("anchor"))
            .put("rootHome",location.getString("rootHome"));
    }
    private void saveBrowseLocation(){try{JSONArray history=new JSONArray();for(Bundle location:folderHistory)history.put(writeLocation(location));
        JSONObject saved=new JSONObject().put("root",index.isRootEnabled()).put("current",writeLocation(browseLocation())).put("history",history);
        prefs.edit().putString("browseLocation",saved.toString()).apply();
        }catch(org.json.JSONException ignored){/* Keep the previously saved location if serialization fails. */}}
    private String internalStoragePath(){
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        // Root traversal excludes storage aliases and indexes their /data/media backing directory.
        if(index.isRootEnabled()&&shared.startsWith("/storage/emulated/")){
            String user=new File(shared).getName();if(!user.isEmpty()&&TextUtils.isDigitsOnly(user))return "/data/media/"+user;
        }
        return shared;
    }
    private void navigateFolder(String path){navigateFolder(path,true);}
    private void navigateFolder(String path,boolean rememberOrigin){
        revealedPreviewPath=null;
        if(path.equals(folderScope)&&!isDeviceCategory(category.getSelectedItemPosition()))return;
        if(rememberOrigin){if(folderHistory.size()>=64)folderHistory.remove(0);folderHistory.add(browseLocation());}
        browseRestore=null;
        if(isDeviceCategory(category.getSelectedItemPosition()))category.setSelection(0);
        clearResultRows();adapter.notifyDataSetChanged();
        folderScope=path;clearSelection();if(query.length()>0)query.setText("");else runSearch();
        saveBrowseLocation();
    }
    private Map<String,String> removableLocations(){
        Map<String,String> volumes=new LinkedHashMap<>();
        if(Build.VERSION.SDK_INT>=30){
            android.os.storage.StorageManager storage=getSystemService(android.os.storage.StorageManager.class);
            if(storage!=null)for(android.os.storage.StorageVolume volume:storage.getStorageVolumes()){
                File directory=volume.getDirectory();
                if(directory==null||volume.isPrimary())continue;
                String label="SD card"+(volumes.isEmpty()?"":" "+(volumes.size()+1));
                volumes.put(label,directory.getAbsolutePath());
            }
        }else for(File appDir:getExternalFilesDirs(null)){
            if(appDir==null)continue;
            String path=appDir.getAbsolutePath();int marker=path.indexOf("/Android/data/");
            if(marker>0&&Environment.isExternalStorageRemovable(appDir)){
                String label="SD card"+(volumes.isEmpty()?"":" "+(volumes.size()+1));
                volumes.put(label,path.substring(0,marker));
            }
        }
        return volumes;
    }
    private String mapScope(){if(folderScope!=null)return folderScope;
        Iterator<String> volumes=removableLocations().values().iterator();return volumes.hasNext()?volumes.next():internalStoragePath();}
    private void editFolderPath(){openFolderTree(false);}
    private void openFolderTree(boolean fromSidebar){
        if(pathDialog!=null)return;
        String start=folderScope!=null?folderScope:internalStoragePath();
        boolean compact=!fromSidebar&&isFileManager()&&!storageMap;
        Map<String,String> locations=FolderPathDialog.defaultRoots(index,this::normalizeFolderPath);
        Map<String,String> capacityPaths=null;
        if(compact){
            capacityPaths=new LinkedHashMap<>();
            boolean ownedProbe=probeIndex==index&&!index.roots().isEmpty();
            String shared=ownedProbe?index.roots().get(0):Environment.getExternalStorageDirectory().getAbsolutePath();
            String primary=normalizeFolderPath(shared);
            // Give mounted locations their real labels, but do not use filesystem-space totals for '/'.
            locations.put(primary,"Internal storage");
            capacityPaths.put(primary,shared);
            if(!ownedProbe)for(Map.Entry<String,String> volume:removableLocations().entrySet()){
                String folder=normalizeFolderPath(volume.getValue());
                locations.put(folder,volume.getKey());
                capacityPaths.put(folder,volume.getValue());
            }
        }
        pathDialog=new FolderPathDialog(this,index,fromSidebar?"Folder tree":"Go to folder",start,this::normalizeFolderPath,
                path->{if(fromSidebar&&!storageMap&&!isFileManager())category.setSelection(FILE_MANAGER);jumpToFolder(path);},
                ()->pathDialog=null,locations,value->true,showHidden,true,true,capacityPaths);
        if(!compact)pathDialog.offerStorageOverview(this::showStorageOverview);
        pathDialog.show();
    }
    // Normalize user-supplied legacy aliases, never use them as fixed destinations.
    @SuppressWarnings("SdCardPath")
    private String normalizeFolderPath(String path){
        path=new File(path).toPath().normalize().toString();
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        if(isInside(path,"/sdcard"))path=internalStoragePath()+path.substring("/sdcard".length());
        else if(isInside(path,shared))path=internalStoragePath()+path.substring(shared.length());
        return path;
    }
    private void jumpToFolder(String path){
        path=normalizeFolderPath(path);
        boolean storage=isInside(path,internalStoragePath());
        for(String volume:removableLocations().values())storage|=isInside(path,volume);
        if(index.isRootEnabled()&&rootHome==null&&!storage)chooseLocation(path,true);
        else navigateFolder(path,true);
    }
    private static boolean isInside(String path,String directory){return path.equals(directory)||path.startsWith(directory+"/");}
    private void showFolderHistory(View anchor){
        String path=folderScope;
        List<String> bookmarks=stored("folderBookmarks");
        boolean bookmarked=bookmarks.contains(path);
        String toggle=bookmarked?"Remove bookmark":"Bookmark this folder";
        Menu menu=theme.popup(this,anchor).getMenu();
        menu.add(toggle).setEnabled(path!=null);
        menu.add("Recent folders");
        menu.add("Bookmarked folders");
        showMenu(anchor,menu,"Folder history",choice->{
            if(choice.equals(toggle)){
                if(bookmarked)bookmarks.remove(path);else bookmarks.add(0,path);
                prefs.edit().putString("folderBookmarks",new JSONArray(bookmarks).toString()).apply();
                toast(bookmarked?"Bookmark removed":"Folder bookmarked");
            }else{
                boolean recent=choice.equals("Recent folders");
                List<String> folders=stored(recent?"folderRecents":"folderBookmarks");
                AlertDialog.Builder picker=new AlertDialog.Builder(this).setTitle(choice).setNegativeButton("Close",null);
                if(folders.isEmpty())picker.setMessage(recent?"No recent folders yet":"No bookmarked folders yet");
                else picker.setItems(folders.toArray(new String[0]),(dialog,which)->jumpToFolder(folders.get(which)));
                picker.show();
            }
        });
    }
    private void showLocations(View anchor){
        if(storageDrawer!=null)return;
        if(activeSheet!=null)activeSheet.dismiss();
        StorageDrawer drawer=new StorageDrawer(this);storageDrawer=drawer;
        drawer.setSettingsAction(()->{
            showAppSettings(locationsButton);
            if(navigationMenu!=null)navigationMenu.setRootBack(()->showLocations(anchor));
        });
        drawer.setOnDismissListener(dialog->{
            if(storageDrawer==drawer){storageDrawer=null;if(spotlightTour!=null)spotlightTour.close();}
        });
        drawer.setOnKeyListener((dialog,key,event)->{
            if(key==android.view.KeyEvent.KEYCODE_BACK&&event.getAction()==android.view.KeyEvent.ACTION_UP&&spotlightTour!=null){
                spotlightTour.close();return true;
            }
            return false;
        });
        drawer.section("Views");
        drawer.action("Search",R.drawable.ic_search,(!isFolderView()||mapSearchResults),()->selectBrowseMode(0));
        drawer.action("Files",R.drawable.ic_file_manager_outline,isFileManager()&&!storageMap,()->selectBrowseMode(1));
        drawer.action("Storage map",R.drawable.ic_storage_map,storageMap&&!mapSearchResults,()->selectBrowseMode(2));
        drawer.action("Two-pane Files",R.drawable.ic_two_pane_files,false,this::showDualPane);
        drawer.action("Workspace tabs",R.drawable.ic_workspaces,false,()->showWorkspaceMenu(anchor));
        drawer.section("Storage");
        drawer.action("Storage overview",R.drawable.ic_widget_storage,false,this::showStorageOverview);
        drawer.action("Cleaner",R.drawable.ic_cleaner,false,()->showCleaner(CleanerSheet.Mode.TEMP_CACHE));
        drawer.primaryAction("Anything tools",R.drawable.ic_storage_drawer_tools,()->{
            showAnythingTools();
            if(toolsParent!=null)toolsParent.setParentOnBack(()->{activeSheet=null;showLocations(anchor);});
        });
        drawer.action("Duplicate finder",R.drawable.ic_duplicate_finder,false,()->showCleaner(CleanerSheet.Mode.DUPLICATES));
        addDrawerVolume(drawer,"Internal storage",internalStoragePath(),Environment.getExternalStorageDirectory().getAbsolutePath());
        for(Map.Entry<String,String> volume:removableLocations().entrySet())addDrawerVolume(drawer,volume.getKey(),volume.getValue(),volume.getValue());
        if(index.isRootEnabled())drawer.action("Device root",R.drawable.ic_root,"/".equals(folderScope),()->openDrawerFolder("/",true));
        drawer.section("Folders");
        drawer.action("Folder tree",R.drawable.ic_folder,false,()->openFolderTree(true));
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        for(String[] place:new String[][]{{"Downloads",Environment.DIRECTORY_DOWNLOADS},{"Documents",Environment.DIRECTORY_DOCUMENTS},
                    {"Pictures",Environment.DIRECTORY_PICTURES}}){
            String path=normalizeFolderPath(new File(shared,place[1]).getAbsolutePath());
            if("/".equals(path))continue;
            drawer.action(place[0],R.drawable.ic_folder,path.equals(folderScope),()->openDrawerFolder(path,false));
        }
        drawer.action("Recent & saved",R.drawable.ic_history,false,()->showFolderHistory(anchor));
        drawer.show();
    }
    private AppSheet toolsParent;
    private void showAnythingTools(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet tools=new AppSheet(this,"Anything tools");
        activeSheet=tools;toolsParent=tools;
        tools.setOnDismissListener(d->{if(activeSheet==tools)activeSheet=null;if(toolsParent==tools)toolsParent=null;});
        ImageButton toolHome=AnythingNavigation.button(this,tools.theme);
        toolHome.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));
        toolHome.setOnClickListener(view->tools.dismiss());
        tools.headerAction(toolHome);
        toolHeading(tools,"Create & study");
        if(BuildConfig.DEBUG)toolRow(tools,"Scan documents","Capture or import pages and save a PDF copy.",R.drawable.ic_document,
                GroupedSurface.START,()->startActivity(LocalScannerEntry.open(this,folderScope)));
        toolRow(tools,"PDF to Word","Turn selectable PDF text into a new editable Word document.",R.drawable.ic_type_word,
                GroupedSurface.SOFT,()->startActivity(new Intent(this,PdfToWordActivity.class)));
        toolRow(tools,"Study","Create, import and review local flashcards.",R.drawable.ic_type_book,
                GroupedSurface.END,()->startActivity(new Intent(this,StudyActivity.class)));
        boolean offlineText=OfflineOcr.unavailable()==null,wordExport=PdfToWordActivity.available();
        if(!offlineText||!wordExport){
            int status=!offlineText&&!wordExport?R.string.navigation_ocr_and_word_unavailable
                    :!offlineText?R.string.navigation_ocr_unavailable:R.string.navigation_word_unavailable;
            TextView capability=tools.text(getString(status),13,tools.theme.muted);
            capability.setPaddingRelative(dp(12),dp(5),dp(12),dp(1));
            tools.content.addView(capability);
        }
        toolHeading(tools,"Browse & connect");
        toolRow(tools,"Browser and downloads","Search Google, open HTTPS pages, and manage downloads.",R.drawable.ic_navigation_globe,
                GroupedSurface.START,()->startActivity(BrowserActivity.openBrowser(this)));
        toolRow(tools,"Connected folders","Grant access to a storage folder through Android Files.",R.drawable.ic_connected_folder,
                GroupedSurface.SOFT,()->showConnectedFolders(null,false));
        toolRow(tools,"Advanced ZIP tools","Open saved archive work and manage recovery copies.",R.drawable.ic_archive,
                GroupedSurface.END,()->startActivity(new Intent(this,ZipWorkspaceActivity.class)));
        toolHeading(tools,"On this device");
        toolRow(tools,"Device info","Check charging, battery readings, storage and hardware.",R.drawable.ic_device_info,
                GroupedSurface.START,this::openDeviceInfo);
        if(LocalScriptEntry.AVAILABLE)toolRow(tools,LocalScriptEntry.LABEL,"Review and run supported built-ins. No shell or root.",R.drawable.ic_scripts_run,
                GroupedSurface.SOFT,R.string.navigation_scripts_scope,()->LocalScriptEntry.open(this));
        toolRow(tools,TerminalWorkbenchActivity.LABEL,"Use local built-ins or open Termux without sending a command.",R.drawable.ic_terminal_prompt,
                BuildConfig.DEBUG?GroupedSurface.SOFT:GroupedSurface.END,R.string.navigation_terminal_scope,
                ()->startActivity(new Intent(this,TerminalWorkbenchActivity.class)));
        if(BuildConfig.DEBUG)toolRow(tools,"Local terminal (lab)","Open an explicit foreground app shell or fixed root diagnostics.",R.drawable.ic_terminal_lab,
                GroupedSurface.END,R.string.navigation_terminal_lab_scope,
                ()->startActivity(new Intent().setClassName(this,"dev.fastsearch.android.LocalTerminalActivity")));
        tools.show();
    }
    private void toolHeading(AppSheet tools,String label){
        TextView title=tools.text(label,13,tools.theme.muted);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        title.setPaddingRelative(dp(12),dp(10),dp(12),dp(6));tools.content.addView(title);
    }
    private void toolRow(AppSheet tools,String title,String description,int icon,int edges,Runnable action){
        toolRow(tools,title,description,icon,edges,0,action);
    }
    private void toolRow(AppSheet tools,String title,String description,int icon,int edges,int scope,Runnable action){
        // The label is sufficient for everyday actions; keep scope labels for terminal tools.
        // One native focus/activation target includes the action and its accessibility description.
        LinearLayout container=new LinearLayout(this){
            @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        };
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setMinimumHeight(dp(scope==0?48:60));
        container.setPaddingRelative(dp(12),dp(8),dp(10),dp(8));
        ImageView mark=new ImageView(this);mark.setImageResource(icon);
        mark.setImageTintList(ColorStateList.valueOf(tools.theme.accent));
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        container.addView(mark,new LinearLayout.LayoutParams(dp(24),dp(24)));
        LinearLayout labels=new LinearLayout(this);labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPaddingRelative(dp(10),0,dp(8),0);
        TextView name=tools.text(title,16,tools.theme.ink);
        name.setTypeface(getResources().getFont(R.font.inter_medium));
        labels.addView(name,new LinearLayout.LayoutParams(-1,-2));
        if(scope!=0){
            LinearLayout.LayoutParams summary=new LinearLayout.LayoutParams(-1,-2);
            summary.topMargin=dp(2);
            labels.addView(tools.text(getString(scope),12,tools.theme.muted),summary);
        }
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        container.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        ImageView disclosure=new ImageView(this);
        disclosure.setImageResource(R.drawable.ic_chevron_right);
        disclosure.setImageTintList(ColorStateList.valueOf(tools.theme.accent));
        disclosure.setBackground(AppSheet.shape(tools.theme.selected,dp(11)));
        disclosure.setPadding(dp(6),dp(6),dp(6),dp(6));
        disclosure.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        container.addView(disclosure,new LinearLayout.LayoutParams(dp(32),dp(32)));
        container.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        container.setContentDescription(title+". "+description);
        container.setFocusable(true);container.setOnClickListener(v->action.run());
        GroupedSurface.bind(container,tools.theme,edges,false);
        LinearLayout.LayoutParams placement=new LinearLayout.LayoutParams(-1,-2);placement.bottomMargin=dp(2);
        tools.content.addView(container,placement);
    }
    private CloudDocuments connectedFolders;
    private void showConnectedFolders(android.net.Uri picked,boolean folder){showConnectedFolders(picked,folder,false);}
    private void showConnectedFolders(android.net.Uri picked,boolean folder,boolean editGrant){
        AppSheet parent=toolsParent;
        if(activeSheet!=null&&activeSheet!=parent)activeSheet.dismiss();
        connectedFolders=CloudDocuments.open(this,fileActions,picked,folder,editGrant,closed->{
            if(closed==activeSheet){activeSheet=parent!=null&&parent.isShowing()?parent:null;connectedFolders=null;}
        });
        activeSheet=connectedFolders.dialog();
    }
    private void openDeviceInfo(){startActivityForResult(new Intent(this,DeviceInfoActivity.class),DeviceInfoActivity.REQUEST);}
    private void showStorageOverview(){showStorageOverview(false);}
    private void showStorageOverview(boolean fromDeviceInfo){
        if(activeSheet!=null)activeSheet.dismiss();
        List<StorageOverview.Volume> volumes=new ArrayList<>();
        boolean ownedProbe=probeIndex==index&&!index.roots().isEmpty();
        String primary=ownedProbe?index.roots().get(0):internalStoragePath();
        String capacity=ownedProbe?primary:Environment.getExternalStorageDirectory().getAbsolutePath();
        volumes.add(new StorageOverview.Volume("Internal storage",primary,capacity));
        if(!ownedProbe){
            for(Map.Entry<String,String> volume:removableLocations().entrySet()){
                volumes.add(new StorageOverview.Volume(volume.getKey(),volume.getValue(),volume.getValue()));
            }
        }
        activeSheet=StorageOverview.open(this,volumes,fileActions,MainActivity::size,path->{
            overviewVolumeRoot=path;
            openDrawerFolder(path,false);
            if(query.length()>0)query.setText("");
            updateSearchControls();
        },closed->{if(activeSheet==closed)activeSheet=null;},fromDeviceInfo?this::returnToDeviceInfo:null);
    }
    private void returnToDeviceInfo(AppSheet originatingOverview){
        // An unrelated sheet, explicit volume choice, or paused owner must never launch Device Info.
        if(activeSheet!=originatingOverview||!mainResumed||isFinishing()||isDestroyed())return;
        activeSheet=null;
        openDeviceInfo();
    }
    private boolean atOverviewVolume(){return !mapSearchResults&&folderScope!=null&&folderScope.equals(overviewVolumeRoot)&&isFolderView();}
    private void openDrawerFolder(String path,boolean root){
        if(mapSearchResults)setStorageMap(false);
        if(!storageMap&&!isFileManager())category.setSelection(FILE_MANAGER);
        chooseLocation(path,root);
    }
    private void addDrawerVolume(StorageDrawer drawer,String label,String path,String capacityPath){
        StorageDrawer.Volume card=drawer.volume(label,path.equals(folderScope),()->openDrawerFolder(path,false));
        try{fileActions.execute(()->{
            String description="Space information unavailable";int percent=-1;
            try{
                android.os.StatFs fs=new android.os.StatFs(capacityPath);
                long total=fs.getTotalBytes(),free=Math.max(0,Math.min(total,fs.getAvailableBytes()));
                if(total>0){
                    long used=total-free;percent=(int)Math.round(100.0*used/total);
                    description=size(used)+" used  ·  "+size(free)+" available";
                }
            }catch(RuntimeException unavailable){/* Some volumes are unavailable without a grant. */}
            String value=description;int capacity=percent;
            ui.post(()->{if(!isDestroyed()&&storageDrawer==drawer)card.update(value,capacity);});
        });}catch(RejectedExecutionException ended){card.update("Space information unavailable",-1);}
    }
    private void chooseLocation(String path,boolean root){
        if(root||overviewVolumeRoot!=null&&!isInside(path,overviewVolumeRoot))overviewVolumeRoot=null;
        boolean leavingRoot=!root&&(rootHome!=null||"/".equals(folderScope));
        rootHome=root?"/":null;
        if(root||leavingRoot){folderHistory.clear();folderScope=null;}
        navigateFolder(path,!root&&!leavingRoot);
    }
    private void chooseStartLocation(){String[] labels={"Internal storage","Root","Last location"};
        ArrayAdapter<String> choices=new ArrayAdapter<String>(this,android.R.layout.select_dialog_singlechoice,labels){
            @Override public boolean areAllItemsEnabled(){return false;}
            @Override public boolean isEnabled(int position){return position!=1||index.isRootEnabled();}
            @Override public View getView(int position,View recycled,ViewGroup parent){View row=super.getView(position,recycled,parent);
                row.setEnabled(isEnabled(position));row.setAlpha(isEnabled(position)?1f:.38f);return row;}
        };
        new AlertDialog.Builder(this).setTitle("Start location").setSingleChoiceItems(choices,prefs.getInt("startLocation",2),(dialog,which)->{
            prefs.edit().putInt("startLocation",which).apply();dialog.dismiss();}).setNegativeButton("Cancel",null).show();
    }
    private boolean canGoUp(){return atOverviewVolume()||(folderScope!=null&&!folderScope.equals(rootHome)
            &&(!folderHistory.isEmpty()||parentFolder()!=null));}
    private String parentFolder(){
        if(folderScope==null||folderScope.equals(rootHome)||folderScope.equals(internalStoragePath())
                ||removableLocations().containsValue(folderScope))return null;
        File parent=new File(folderScope).getParentFile();
        return parent==null?null:parent.getPath();
    }
    private void backFolder(){if(!canGoUp())return;revealedPreviewPath=null;clearSelection();
        if(atOverviewVolume()){
            overviewVolumeRoot=null;
            updateSearchControls();
            showStorageOverview();
            return;
        }
        if(folderHistory.isEmpty()){
            browseRestore=new Bundle();
            if(isFolderView()||rootHome!=null)
                browseRestore.putString("scope",parentFolder());
        }else browseRestore=folderHistory.remove(folderHistory.size()-1);
        folderScope=browseRestore.getString("scope");
        if(folderScope==null&&(isFileManager()||rootHome!=null))folderScope=rootHome!=null?rootHome:internalStoragePath();
        clearResultRows();adapter.notifyDataSetChanged();
        String input=browseRestore.getString("query","");
        if(!query.getText().toString().equals(input))query.setText(input);else runSearch();saveBrowseLocation();}
    private void restoreBrowsePosition(Bundle location){if(location==null)return;
        int position=location.getInt("position",0);String anchor=location.getString("anchor");
        boolean found=false;
        if(anchor!=null)for(int i=0;i<adapter.items.size();i++)if(adapter.items.get(i).pathEquals(anchor)){position=adapter.devices.size()+i;found=true;break;}
        if(!found&&anchor!=null&&anchor.equals(revealedPreviewPath)){
            revealedPreviewPath=null;toast("This file is not visible in the folder.");
        }
        position=Math.max(0,Math.min(position,adapter.getCount()-1));
        restoreResultOffset(position,location.getInt("top",0));updateSection(position);}
    private void restoreResultOffset(int position,int offset){
        if(results instanceof ListView){((ListView)results).setSelectionFromTop(position,offset);return;}
        AbsListView grid=results;
        grid.setSelection(position);
        int ticket=sequence.get();
        grid.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener(){
            public boolean onPreDraw(){
                grid.getViewTreeObserver().removeOnPreDrawListener(this);
                if(grid!=results||sequence.get()!=ticket)return true;
                View anchor=grid.getChildAt(position-grid.getFirstVisiblePosition());
                if(anchor!=null)grid.scrollListBy(anchor.getTop()-grid.getPaddingTop()-offset);
                return true;
            }
        });
    }
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String value,float size){TextView t=new TextView(this);t.setText(value);t.setTextSize(size);
        t.setTextColor(INK);t.setGravity(Gravity.CENTER_VERTICAL);t.setIncludeFontPadding(false);return t;}
    private LinearLayout row(){LinearLayout r=new LinearLayout(this);r.setGravity(Gravity.CENTER_VERTICAL);return r;}
    private GradientDrawable background(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(radius));return d;}
    private ImageButton icon(int resource,String description){ImageButton b=new ImageButton(this);b.setImageResource(resource);
        b.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));b.setContentDescription(description);b.setTooltipText(description);
        b.setBackground(DesignSystem.iconSurface(this,theme,false));b.setPadding(dp(12),dp(12),dp(12),dp(12));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));return b;}
    private LinearLayout iconGroup(){
        LinearLayout group=row();
        group.setBackground(DesignSystem.iconGroupSurface(this,theme));
        group.setPadding(0,0,0,0);
        return group;
    }
    private void addGroupedIcon(LinearLayout group,ImageButton button){
        DesignSystem.groupIcon(button,theme);
        group.addView(button);
    }
    private Button button(String value){Button b=DesignSystem.action(this,theme,false);b.setText(value);return b;}
    private void haptic(View v){if(prefs.getBoolean("haptics",true))v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);}
    private void buildUi(){
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            int bottom=insets.getSystemWindowInsetBottom();
            if(searchBarAtBottom&&Build.VERSION.SDK_INT>=Build.VERSION_CODES.R){
                int edges=android.view.WindowInsets.Type.systemBars()|android.view.WindowInsets.Type.ime()
                        |android.view.WindowInsets.Type.mandatorySystemGestures()|android.view.WindowInsets.Type.displayCutout();
                bottom=Math.max(bottom,insets.getInsets(edges).bottom);
            }
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),bottom);
            return insets.consumeSystemWindowInsets();
        });
        setContentView(root);
        LinearLayout search=searchBar=row();search.setPadding(dp(8),dp(2),dp(4),dp(2));search.setBackgroundColor(CHROME);
        query=new AutoCompleteTextView(this);query.setId(R.id.query);query.setSaveEnabled(false);query.setTextSize(16);query.setSingleLine(true);
        query.setHint("Search");query.setContentDescription(BuildConfig.SMS_ENABLED?"Search files, apps, contacts and SMS":"Search files, apps and contacts");query.setThreshold(1);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        // Keep the two visible outlines aligned without reducing their 48dp hit areas.
        LinearLayout searchActions=iconGroup();
        android.graphics.Rect actionInsets=new android.graphics.Rect();
        searchActions.getBackground().getPadding(actionInsets);
        query.setBackground(new android.graphics.drawable.InsetDrawable(
                theme.searchFieldBackground(dp(20),dp(1)),0,actionInsets.top,0,actionInsets.bottom));
        query.setPaddingRelative(dp(48),0,dp(6),0);
        query.setTextColor(INK);query.setHintTextColor(MUTED);
        FrameLayout searchField=new FrameLayout(this);searchField.addView(query,new FrameLayout.LayoutParams(-1,-1));
        SearchAccentWash searchWash=new SearchAccentWash(this,theme);
        FrameLayout.LayoutParams glowBounds=new FrameLayout.LayoutParams(dp(120),-1,Gravity.START|Gravity.TOP);
        glowBounds.topMargin=actionInsets.top;glowBounds.bottomMargin=actionInsets.bottom;
        searchField.addView(searchWash,glowBounds);
        query.setOnFocusChangeListener((v,focused)->searchWash.focus(focused));
        searchWash.focus(query.hasFocus());
        locationsButton=icon(R.drawable.ic_sidebar,"Open sidebar");locationsButton.setId(R.id.browse_locations);locationsButton.setOnClickListener(this::showLocations);
        DesignSystem.groupIcon(locationsButton,theme);
        searchField.addView(locationsButton,new FrameLayout.LayoutParams(dp(48),-1,Gravity.START));
        clearSearch=icon(R.drawable.ic_close,"Clear search");clearSearch.setId(R.id.clear_search);
        clearSearch.setVisibility(View.GONE);clearSearch.setOnClickListener(v->clearSearchOrFolder());
        clearSearch.setOnLongClickListener(v->{showClearOptions();return true;});
        DesignSystem.groupIcon(clearSearch,theme);
        searchField.addView(clearSearch,new FrameLayout.LayoutParams(dp(48),-1,Gravity.END));
        search.addView(searchField,new LinearLayout.LayoutParams(0,dp(48),1));
        refresh=icon(R.drawable.ic_refresh,"Refresh index");refresh.setId(R.id.refresh);
        refresh.setOnClickListener(v->{haptic(v);rootWatchFailedScope=null;if(isFolderView()&&!mapSearchResults)updateFiles();
            else if(isDeviceCategory(category.getSelectedItemPosition())){deviceSearch.invalidateApps();runSearch();}
            else if(state.scanning)index.cancelScan();else startIndexing();});addGroupedIcon(searchActions,refresh);
        ImageButton windows=icon(R.drawable.ic_windows,"Switch windows");windows.setId(R.id.workspace_switcher);
        windows.setOnClickListener(this::showWorkspaceMenu);
        boolean windowInTools=getResources().getConfiguration().screenWidthDp>=392;
        if(!windowInTools)addGroupedIcon(searchActions,windows);
        ImageButton overflow=icon(R.drawable.ic_more_vertical,"More actions");overflow.setId(R.id.overflow);
        overflow.setOnClickListener(this::showOverflow);addGroupedIcon(searchActions,overflow);
        search.addView(searchActions,new LinearLayout.LayoutParams(-2,dp(48)));
        if(!searchBarAtBottom)root.addView(search,new LinearLayout.LayoutParams(-1,-2));
        webSuggestion=icon(R.drawable.ic_web_search,getString(R.string.home_search_google));
        webSuggestion.setId(R.id.home_web_search);
        webSuggestion.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        webSuggestion.setVisibility(View.GONE);
        webSuggestion.setOnClickListener(v->{
            java.net.URI target=currentWebSuggestion();
            if(target!=null){query.dismissDropDown();startActivity(BrowserActivity.openAddress(this,target));}
        });
        FrameLayout.LayoutParams webAction=new FrameLayout.LayoutParams(dp(48),-1,Gravity.END);
        webAction.setMarginEnd(dp(48));
        DesignSystem.groupIcon(webSuggestion,theme);
        searchField.addView(webSuggestion,webAction);
        workspaceStrip=new HorizontalScrollView(this);workspaceStrip.setHorizontalScrollBarEnabled(false);
        workspaceTabs=row();workspaceStrip.addView(workspaceTabs,new FrameLayout.LayoutParams(-2,dp(48)));
        root.addView(workspaceStrip,new LinearLayout.LayoutParams(-1,dp(48)));drawWorkspaces();
        previewDock=row();previewDock.setPadding(dp(6),0,dp(4),0);previewDock.setBackground(background(CHROME,14));
        resumePreview=button("Resume preview");resumePreview.setId(R.id.preview_resume);resumePreview.setAllCaps(false);
        resumePreview.setSingleLine();resumePreview.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        resumePreview.setContentDescription("Resume minimized preview");
        resumePreview.setOnClickListener(v->restoreMinimizedPreview());previewDock.addView(resumePreview,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton discardPreview=icon(R.drawable.ic_close,"Close minimized preview");
        discardPreview.setOnClickListener(v->{discardMinimizedPreview(0);updatePreviewDock();});previewDock.addView(discardPreview);
        LinearLayout.LayoutParams dockLayout=new LinearLayout.LayoutParams(-1,dp(48));dockLayout.setMargins(dp(7),0,dp(7),dp(4));
        root.addView(previewDock,dockLayout);updatePreviewDock();
        controls=row();controls.setPadding(dp(4),0,dp(4),0);controls.setBackgroundColor(CHROME);
        category=new Spinner(this,Spinner.MODE_DIALOG){
            // Calling Spinner.performClick would open a second native dialog.
            @android.annotation.SuppressLint("ClickableViewAccessibility")
            @Override public boolean performClick(){
                sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED);
                showCategories(this);return true;
            }
        };
        category.setId(R.id.category);category.setContentDescription("Search category");
        category.setAdapter(new CategoryAdapter());category.setTooltipText("Hold to choose file types");
        category.setOnLongClickListener(v->{chooseTypes();return true;});controls.addView(category,new LinearLayout.LayoutParams(0,dp(48),1));
        subtypeButton=icon(R.drawable.ic_subtype,"File extensions");subtypeButton.setId(R.id.file_subtypes);subtypeButton.setVisibility(View.GONE);
        subtypeButton.setOnClickListener(v->showSubtypes(false));controls.addView(subtypeButton);
        LinearLayout toolActions=iconGroup();
        viewMode=icon(R.drawable.ic_list,"Change view");viewMode.setId(R.id.view_mode);viewMode.setOnClickListener(v->chooseView());addGroupedIcon(toolActions,viewMode);
        sortButton=icon(R.drawable.ic_sort,"Sort results");sortButton.setId(R.id.sort);sortButton.setOnClickListener(this::showSort);addGroupedIcon(toolActions,sortButton);
        optionsButton=icon(R.drawable.ic_options,"Search options");optionsButton.setId(R.id.search_options);optionsButton.setOnClickListener(v->searchOptions());addGroupedIcon(toolActions,optionsButton);updateSearchOptionsBadge();
        pasteButton=icon(R.drawable.ic_paste,"Paste files");pasteButton.setId(R.id.paste);pasteButton.setOnClickListener(v->paste());if(windowInTools)addGroupedIcon(toolActions,windows);addGroupedIcon(toolActions,pasteButton);
        // Keep the grid commands in the existing toolbar. On narrow screens secondary
        // actions can scroll without squeezing the category or shrinking touch targets.
        LinearLayout toolbar=row();
        gridControls=row();
        gridControls.setVisibility(View.GONE);
        toolbar.addView(gridControls,new LinearLayout.LayoutParams(-2,dp(48)));
        toolbar.addView(toolActions,new LinearLayout.LayoutParams(-2,dp(48)));
        HorizontalScrollView actionsViewport=new HorizontalScrollView(this){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int available=MeasureSpec.getSize(widthSpec);
                if(MeasureSpec.getMode(widthSpec)!=MeasureSpec.UNSPECIFIED)
                    widthSpec=MeasureSpec.makeMeasureSpec(Math.max(0,available-dp(88)),MeasureSpec.AT_MOST);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        actionsViewport.addView(toolbar,new FrameLayout.LayoutParams(-2,dp(48)));
        controls.addView(actionsViewport,new LinearLayout.LayoutParams(-2,dp(48)));root.addView(controls);
        selectionBar=row();selectionBar.setId(R.id.selection_bar);selectionBar.setBackgroundColor(CHROME);selectionBar.setVisibility(View.GONE);
        ImageButton close=icon(R.drawable.ic_close,"Clear selection");close.setOnClickListener(v->clearSelection());selectionBar.addView(close);
        selectionCount=text("",14);selectionCount.setId(R.id.selection_count);selectionCount.setSingleLine();selectionBar.addView(selectionCount,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton select=icon(R.drawable.ic_select,"Selection options");select.setOnClickListener(this::selectionMenu);selectionBar.addView(select);
        if(getResources().getConfiguration().screenWidthDp>=360){
            ImageButton share=icon(R.drawable.ic_share,"Share selected files");share.setOnClickListener(v->shareSelection());selectionBar.addView(share);
        }
        ImageButton copy=icon(R.drawable.ic_copy,"Copy selected files");copy.setOnClickListener(v->saveClipboard(false));selectionBar.addView(copy);
        ImageButton cut=icon(R.drawable.ic_cut,"Move selected files");cut.setOnClickListener(v->saveClipboard(true));selectionBar.addView(cut);
        ImageButton delete=icon(R.drawable.ic_delete,"Delete selected files");delete.setId(R.id.delete);delete.setOnClickListener(v->deleteSelection());selectionBar.addView(delete);root.addView(selectionBar);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);progress.setIndeterminate(true);
        root.addView(progress,new LinearLayout.LayoutParams(-1,dp(2)));progress.setVisibility(View.GONE);
        message=text("",12);message.setPadding(dp(12),dp(6),dp(12),dp(6));message.setBackgroundColor(theme.warning);message.setVisibility(View.GONE);root.addView(message);
        folderBar=row();folderBar.setBackgroundColor(CHROME);folderBar.setVisibility(View.GONE);
        folderUp=icon(R.drawable.ic_back,"Parent folder");folderUp.setOnClickListener(v->backFolder());folderBar.addView(folderUp);
        folderPath=text("",13);folderPath.setSingleLine();folderPath.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        folderPath.setPadding(dp(4),0,dp(12),0);folderBar.addView(folderPath,new LinearLayout.LayoutParams(0,dp(40),1));
        folderPath.setOnClickListener(v->editFolderPath());
        folderHistoryButton=icon(R.drawable.ic_history,"Folder history");
        folderHistoryButton.setOnClickListener(this::showFolderHistory);
        folderBar.addView(folderHistoryButton);
        mapListButton=icon(R.drawable.ic_storage_map,"Show storage map");
        mapListButton.setOnClickListener(v->{if(mapSearchResults)setStorageMap(false);else selectBrowseMode(storageMap?1:2);});
        mapListButton.setOnLongClickListener(v->{if(!storageMap)return false;showMapList(!mapList);return true;});
        folderBar.addView(mapListButton);
        root.addView(folderBar);
        folderOverview=text("",12);folderOverview.setTextColor(MUTED);
        folderOverview.setPadding(dp(12),dp(5),dp(12),dp(5));folderOverview.setVisibility(View.GONE);
        root.addView(folderOverview,new LinearLayout.LayoutParams(-1,-2));
        mapLegend=row();mapLegend.setPadding(dp(6),dp(2),dp(6),dp(2));
        mapLegend.setVisibility(View.GONE);root.addView(mapLegend);
        mapSizeKey=row();mapSizeKey.setGravity(Gravity.CENTER_VERTICAL);
        mapSizeKey.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mapLegend.addView(mapSizeKey,new LinearLayout.LayoutParams(0,dp(48),1));
        mapLayoutToggle=text("List",12);mapLayoutToggle.setGravity(Gravity.CENTER);
        mapLayoutToggle.setFocusable(true);
        mapLayoutToggle.setBackground(new android.graphics.drawable.InsetDrawable(background(theme.chrome,8),dp(2),dp(10),dp(2),dp(10)));
        mapLayoutToggle.setOnClickListener(v->{showMapList(!mapList);saveBrowseLocation();});
        mapLegend.addView(mapLayoutToggle,new LinearLayout.LayoutParams(dp(64),dp(48)));
        View resultsDivider=new View(this);
        resultsDivider.setBackgroundColor(theme.line);
        resultsDivider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(resultsDivider,new LinearLayout.LayoutParams(-1,dp(1)));
        body=new FrameLayout(this);adapter=new ResultsAdapter();replaceResults();
        mapView=new StorageMapView(this,theme,MainActivity::size);
        mapView.setAppOwnerBadges(appOwnerBadges);
        mapView.labels=tile->edgeFileLabel(tile.entry,mapSort,tile.bytes);
        mapView.setVisibility(View.GONE);body.addView(mapView,new FrameLayout.LayoutParams(-1,-1));
        for(int i=0;i<mapSizeSwatches.length;i++){
            final int band=i;
            TextView swatch=text(i==0?"Smallest":i==mapSizeSwatches.length-1?"Largest":"",9);
            swatch.setGravity(Gravity.CENTER);
            swatch.setSingleLine(true);swatch.setEllipsize(TextUtils.TruncateAt.END);swatch.setFocusable(true);
            swatch.setOnClickListener(v->setMapSizeBand(mapSizeBand==band?StorageMapData.UNKNOWN:band));
            mapSizeSwatches[i]=swatch;
            mapSizeKey.addView(swatch,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        setMapSizeBand(StorageMapData.UNKNOWN);
        resultStrip=row();resultStrip.setGravity(Gravity.CENTER_VERTICAL);
        resultStrip.setBackgroundColor(theme.surface);resultStrip.setElevation(dp(2));
        sectionLabel=text("",11);sectionLabel.setId(R.id.result_section);sectionLabel.setSingleLine();sectionLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        sectionLabel.setTextColor(MUTED);sectionLabel.setPaddingRelative(dp(12),0,dp(4),0);
        sectionLabel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);sectionLabel.setVisibility(View.GONE);
        resultStrip.addView(sectionLabel,new LinearLayout.LayoutParams(0,-1,2));
        status=text("Loading",11);status.setId(R.id.status);status.setSingleLine();status.setEllipsize(TextUtils.TruncateAt.END);
        status.setTextColor(MUTED);status.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        status.setPaddingRelative(dp(4),0,dp(12),0);
        resultStrip.addView(status,new LinearLayout.LayoutParams(0,-1,3));
        body.addView(resultStrip,new FrameLayout.LayoutParams(-1,dp(24),Gravity.TOP));
        gridControls.setGravity(Gravity.CENTER_VERTICAL);

        gridModePill=makeGridPill("Grid","Grid layout. Change view");
        gridModePill.setId(R.id.grid_mode_pill);
        gridModePill.setOnClickListener(v->chooseView(v));
        gridControls.addView(gridModePill,new LinearLayout.LayoutParams(-2,dp(48)));

        gridSelect=makeGridPill("Select","Select multiple files");
        gridSelect.setId(R.id.grid_select);
        // Align the checkbox and its text as one small group, rather than centering
        // the label in a separately sized box.
        gridSelect.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        android.graphics.drawable.Drawable selectMark=getDrawable(R.drawable.ic_select).mutate();
        selectMark.setTint(theme.ink);selectMark.setBounds(0,0,dp(15),dp(15));
        gridSelect.setCompoundDrawablesRelative(selectMark,null,null,null);
        gridSelect.setCompoundDrawablePadding(dp(3));
        gridSelect.setOnClickListener(v->startGridSelection(v));
        LinearLayout.LayoutParams selectParams=new LinearLayout.LayoutParams(-2,dp(48));
        selectParams.setMarginStart(dp(2));
        gridControls.addView(gridSelect,selectParams);
        skeleton=new LoadingSkeleton(this,activeLayout==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);skeleton.setVisibility(View.GONE);body.addView(skeleton,new FrameLayout.LayoutParams(-1,-1));
        empty=new LinearLayout(this);empty.setOrientation(LinearLayout.VERTICAL);empty.setGravity(Gravity.CENTER);empty.setPadding(dp(24),dp(16),dp(24),dp(16));empty.setBackgroundColor(theme.surface);
        emptyText=text("Loading index",16);emptyText.setGravity(Gravity.CENTER);empty.addView(emptyText,new LinearLayout.LayoutParams(-1,-2));
        emptyAction=button("Build index");emptyAction.setOnClickListener(v->{int c=category.getSelectedItemPosition();if(c==10||c==11)requestDataAccess(c);else startIndexing();});
        LinearLayout.LayoutParams actionParams=new LinearLayout.LayoutParams(-2,dp(48));actionParams.topMargin=dp(12);empty.addView(emptyAction,actionParams);body.addView(empty,new FrameLayout.LayoutParams(-1,-1));root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        if(searchBarAtBottom)root.addView(search,new LinearLayout.LayoutParams(-1,-2));
        updateStatusVisibility();
        mapSelection=text("",12);mapSelection.setTextIsSelectable(true);
        mapSelection.setPadding(dp(12),dp(7),dp(12),dp(7));
        mapDetails=new ScrollView(this){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int max=Math.min(MeasureSpec.getSize(heightSpec),dp(104));
                super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        mapDetails.setBackground(background(CHROME,10));mapDetails.setElevation(dp(3));mapDetails.setVisibility(View.GONE);
        mapDetails.addView(mapSelection,new ScrollView.LayoutParams(-1,-2));
        FrameLayout.LayoutParams detailsParams=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        detailsParams.setMargins(dp(6),0,dp(6),dp(5));body.addView(mapDetails,detailsParams);
        refreshPulse=new PullRefreshIndicator(this,theme);
        FrameLayout.LayoutParams pulseLayout=new FrameLayout.LayoutParams(dp(38),dp(38),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        pulseLayout.topMargin=dp(8);body.addView(refreshPulse,pulseLayout);
        category.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}
            public void onItemSelected(AdapterView<?> p,View v,int position,long id){if(restoringWorkspace||position==subtypeCategory)return;
                prefs.edit().putInt("filter",position).apply();
                if(position!=0&&position!=FILE_MANAGER&&multiTypes!=0){multiTypes=0;prefs.edit().putInt("types",0).apply();}clearSelection();
                if(position!=subtypeCategory){subtype=null;subtypeCategory=position;if(subtypePopup!=null)subtypePopup.dismiss();}
                if(isDeviceCategory(position)&&rootHome==null){folderScope=null;folderHistory.clear();}
                if(storageMap&&(isDeviceCategory(position)||mapSearchResults&&position==FILE_MANAGER))setStorageMap(false);
                else if(storageMap&&!mapSearchResults&&position!=0&&position!=FILE_MANAGER){setStorageMap(true,true);return;}
                if(position==FILE_MANAGER&&folderScope==null)folderScope=internalStoragePath();
                saveBrowseLocation();
                replaceResults();optionsButton.setVisibility(isDeviceCategory(position)?View.GONE:View.VISIBLE);
                sortButton.setVisibility(isDeviceCategory(position)?View.GONE:View.VISIBLE);runSearch();}});
        query.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int a,int c,int f){}
            public void onTextChanged(CharSequence s,int a,int b,int c){if(restoringWorkspace)return;if(query.hasFocus())searchWash.typed();updateWebSuggestion();if(incomingSearchName!=null&&!hasIncomingSearch())incomingSearchName=null;clearSelection();if(storageMap&&!mapSearchResults&&Objects.equals(mapRowsScope,mapScope())){applyMapOrder(orderedMapTiles,true);updateSearchControls();}else if(!storageMap||mapSearchResults||!searchRunning)runSearch();}public void afterTextChanged(Editable value){}});
        query.setOnEditorActionListener((v,action,event)->{if(action==EditorInfo.IME_ACTION_SEARCH){saveHistory();query.dismissDropDown();runSearch();return true;}return false;});refreshHistory();
    }
    private void setSearchBarPosition(boolean bottom){
        if(searchBarAtBottom==bottom||!(searchBar.getParent() instanceof LinearLayout))return;
        LinearLayout root=(LinearLayout)searchBar.getParent();
        View focus=searchBar.findFocus();
        // Native suggestions are anchored to the field; close an open list before relocating it.
        query.dismissDropDown();
        LinearLayout.LayoutParams layout=(LinearLayout.LayoutParams)searchBar.getLayoutParams();
        searchBarAtBottom=bottom;
        prefs.edit().putBoolean(SEARCH_BAR_AT_BOTTOM,bottom).apply();
        root.removeView(searchBar);
        root.addView(searchBar,bottom?root.getChildCount():0,layout);
        if(focus!=null)focus.requestFocus();
        root.requestApplyInsets();
    }
    private void selectBrowseMode(int mode){
        if(mode==2){setStorageMap(true);return;}
        if(mode==1){
            if(folderScope==null)folderScope=internalStoragePath();
            if(!isFileManager())category.setSelection(FILE_MANAGER);
            if(storageMap)setStorageMap(false);else if(isFileManager())runSearch();
        }else{
            if(!isFolderView())return;
            if(isFileManager()||isDeviceCategory(category.getSelectedItemPosition()))category.setSelection(0);
            if(storageMap)setStorageMap(false);else runSearch();
        }
        saveBrowseLocation();
    }
    private void displayFolderOverview(){
        folderOverview.setVisibility(isFolderView()?View.VISIBLE:View.GONE);
        if(!isFolderView())return;
        if(searchRunning){folderOverview.setText(mapSearchResults?"Mapping indexed results…":"Checking folder…");return;}
        if(mapSearchResults){
            String summary=size(mapTotalBytes)+" in indexed files";
            if(mapFolderCount!=0)summary+="  •  Folder sizes not included";
            if(mapAnalysis.largestFile!=null){
                FileEntry largest=mapAnalysis.largestFile;
                summary+="\nLargest match: "+largest.name.replace('\n',' ').replace('\r',' ')+" · "+size(largest.size);
            }
            folderOverview.setMaxLines(2);folderOverview.setEllipsize(TextUtils.TruncateAt.END);
            folderOverview.setText(summary);return;
        }
        int folders=mapFolderCount;
        if(!storageMap){folders=0;for(FileEntry entry:adapter.items)if(entry.directory)folders++;}
        int files=(storageMap?mapTiles.size():adapter.items.size())-folders;
        String totals=format(folders)+(folders==1?" folder":" folders")+"  •  "+format(files)+(files==1?" file":" files");
        if(!storageMap){folderOverview.setMaxLines(1);folderOverview.setText(totals);return;}
        FileEntry largest=mapAnalysis.largestFile;
        String summary=size(mapTotalBytes)+" in files  •  "+totals;
        if(largest!=null){
            String name=largest.name.replace('\n',' ').replace('\r',' ');
            summary+="\n"+(mapAnalysis.indexed?"Largest indexed: ":"Largest file: ")+name+" · "+size(largest.size);
        }
        folderOverview.setMaxLines(2);folderOverview.setEllipsize(TextUtils.TruncateAt.END);
        folderOverview.setText(summary);
    }
    private void saveCurrentWorkspace(){
        if(query==null||results==null||workspaces.isEmpty())return;
        Bundle model=browseLocation();
        model.putInt("category",category.getSelectedItemPosition());
        model.putInt("sort",sort);model.putBoolean("descending",descending);
        writeWorkspaceSearchOptions(model);
        model.putInt("types",multiTypes);model.putInt("layout",layoutMode);model.putInt("grid",gridWidth);
        model.putString("subtype",subtype);model.putString("overviewVolumeRoot",overviewVolumeRoot);model.putBoolean("map",storageMap);model.putBoolean("mapList",mapList);
        model.putBoolean("mapSearchResults",mapSearchResults);model.putBundle("resultMapReturn",resultMapReturn);
        model.putParcelableArrayList("history",new ArrayList<>(folderHistory.subList(Math.max(0,folderHistory.size()-16),folderHistory.size())));
        workspaces.set(workspace,model);
    }
    private String workspaceLabel(int position){
        Bundle state=workspaces.get(position);
        String mode=state.getBoolean("map")?"Map":state.getInt("category")==FILE_MANAGER?"Files":"Search";
        String name=state.getString("query","");
        if(name.isEmpty()){
            String path=state.getString("scope");
            if(path!=null)name="/".equals(path)?"Root":new File(path).getName();
        }
        if(name.length()>42)name=name.substring(0,42)+"…";
        return name.isEmpty()?mode:mode+": "+name;
    }
    private View windowsButton(){return findViewById(R.id.workspace_switcher);}
    private void writeWorkspaceSearchOptions(Bundle model){
        model.putBoolean("showHidden",showHidden);model.putBoolean("case",matchCase);
        model.putBoolean("word",wholeWord);model.putBoolean("path",matchPath);
        model.putBoolean("regex",regex);model.putBoolean("tolerateTypos",tolerateTypos);
        model.putInt("mapSort",mapSort);model.putBoolean("mapDescending",mapDescending);
    }
    private void readWorkspaceSearchOptions(Bundle model){
        showHidden=model.getBoolean("showHidden",prefs.getBoolean("showHidden",true));
        matchCase=model.getBoolean("case",prefs.getBoolean("case",false));
        wholeWord=model.getBoolean("word",prefs.getBoolean("word",false));
        matchPath=model.getBoolean("path",prefs.getBoolean("path",false));
        regex=model.getBoolean("regex",prefs.getBoolean("regex",false));
        tolerateTypos=model.getBoolean("tolerateTypos",prefs.getBoolean("tolerateTypos",true));
        mapSort=model.getInt("mapSort",prefs.getInt("mapSort",2));
        mapDescending=model.getBoolean("mapDescending",prefs.getBoolean("mapDescending",true));
    }
    private void showWorkspaceMenu(View anchor){
        saveCurrentWorkspace();
        Menu menu=theme.popup(this,anchor).getMenu();
        java.util.Map<String,Bundle> previews=new java.util.LinkedHashMap<>(),closable=new java.util.LinkedHashMap<>();
        if(!minimizedPreviews.isEmpty()){
            SubMenu close=menu.addSubMenu("Close a preview");
            for(int i=0;i<minimizedPreviews.size();i++){
                Bundle state=minimizedPreviews.get(i);
                String label=(i+1)+". "+previewWindowLabel(state);
                String resume="Resume "+label,discard="Close "+label;
                menu.add(resume).setIcon(R.drawable.ic_file);
                close.add(discard).setIcon(R.drawable.ic_close);
                previews.put(resume,state);closable.put(discard,state);
            }
        }
        menu.add(dualPaneState==null?"Open two-pane Files":"Resume two-pane Files");
        for(int i=0;i<workspaces.size();i++)menu.add((i+1)+". "+workspaceLabel(i)).setIcon(R.drawable.ic_workspaces).setCheckable(true).setChecked(i==workspace);
        menu.add("New tab").setEnabled(workspaces.size()<8);
        menu.add("Close tab").setEnabled(workspaces.size()>1);
        showMenu(anchor,menu,"Switch windows",value->{
            if(previews.containsKey(value)){restoreMinimizedPreview(minimizedPreviews.indexOf(previews.get(value)));}
            else if(closable.containsKey(value)){
                discardMinimizedPreview(minimizedPreviews.indexOf(closable.get(value)));updatePreviewDock();
            }else if("Open two-pane Files".equals(value)||"Resume two-pane Files".equals(value)){showDualPane();}
            else if("New tab".equals(value)){
                Bundle next=new Bundle();next.putInt("sort",sort);next.putBoolean("descending",descending);
                workspaces.add(next);showWorkspace(workspaces.size()-1);
            }else if("Close tab".equals(value)){
                workspaces.remove(workspace);showWorkspace(Math.min(workspace,workspaces.size()-1));
            }else{
                int to=Integer.parseInt(value.substring(0,value.indexOf('.')))-1;
                if(to!=workspace)showWorkspace(to);
            }
        });
    }
    // Grip taps return to the native ImageButton and its click listener. Only a
    // horizontal drag is consumed; keyboard/accessibility use the same move menu.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private void drawWorkspaces(){
        workspaceStrip.setVisibility(workspaces.size()>1?View.VISIBLE:View.GONE);
        workspaceTabs.removeAllViews();activeTabRule=null;if(workspaces.size()<2)return;
        for(int i=0;i<workspaces.size();i++){
            final int position=i;
            LinearLayout tile=row();tile.setBackground(background(CHROME,12));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,dp(48));lp.setMarginEnd(dp(6));workspaceTabs.addView(tile,lp);
            Button tab=new Button(this);tab.setAllCaps(false);tab.setText(workspaceLabel(i));tab.setTextSize(12);tab.setMaxWidth(dp(150));
            tab.setSingleLine();tab.setEllipsize(TextUtils.TruncateAt.END);tab.setPadding(dp(8),0,dp(8),0);
            tab.setMinimumWidth(0);tab.setMinWidth(0);tab.setSelected(i==workspace);tab.setTextColor(i==workspace?theme.primaryInk():INK);
            tab.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),
                    background(i==workspace?theme.primaryFill():CHROME,12),background(Color.WHITE,12)));
            FrameLayout tabSlot=new FrameLayout(this);
            tabSlot.addView(tab,new FrameLayout.LayoutParams(-2,dp(48)));
            if(i==workspace){
                activeTabRule=BrandAccent.rule(this);
                FrameLayout.LayoutParams ruleLayout=new FrameLayout.LayoutParams(dp(26),dp(2),Gravity.CENTER_HORIZONTAL|Gravity.BOTTOM);
                ruleLayout.bottomMargin=dp(3);tabSlot.addView(activeTabRule,ruleLayout);
            }
            tile.addView(tabSlot,new LinearLayout.LayoutParams(-2,dp(48)));
            tab.setOnClickListener(view->{if(position!=workspace){saveCurrentWorkspace();showWorkspace(position);}});
            ImageButton grip=icon(R.drawable.ic_workspace_grip,"Move tab "+(i+1));
            grip.setTooltipText("Drag to reorder; tap for move options");tile.addView(grip);
            grip.setOnClickListener(view->{
                saveCurrentWorkspace();
                Menu menu=theme.popup(this,view).getMenu();
                menu.add("Move earlier").setEnabled(position>0);
                menu.add("Move later").setEnabled(position+1<workspaces.size());
                showMenu(view,menu,"Move tab",value->moveWorkspace(position,position+("Move earlier".equals(value)?-1:1)));
            });
            grip.setOnLongClickListener(view->beginWorkspaceDrag(view,tile,position));
            final float[] start=new float[2];
            final boolean[] dragging={false};
            final int slop=android.view.ViewConfiguration.get(this).getScaledTouchSlop();
            grip.setOnTouchListener((view,event)->{
                switch(event.getActionMasked()){
                    case MotionEvent.ACTION_DOWN:
                        dragging[0]=false;start[0]=event.getX();start[1]=event.getY();
                        view.getParent().requestDisallowInterceptTouchEvent(true);return false;
                    case MotionEvent.ACTION_MOVE:
                        if(dragging[0])return true;
                        float dx=Math.abs(event.getX()-start[0]),dy=Math.abs(event.getY()-start[1]);
                        if(dx>slop&&dx>=dy){
                            view.cancelLongPress();view.setPressed(false);
                            dragging[0]=beginWorkspaceDrag(view,tile,position);
                        }
                        return dragging[0];
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.getParent().requestDisallowInterceptTouchEvent(false);
                        return dragging[0];
                    default:return dragging[0];
                }
            });
            tile.setOnDragListener((view,event)->{
                if(event.getLocalState()!=workspaceDragToken)return false;
                switch(event.getAction()){
                    case android.view.DragEvent.ACTION_DRAG_STARTED:return workspaceDrag>=0;
                    case android.view.DragEvent.ACTION_DRAG_ENTERED:
                        if(workspaceDrag!=position)view.setForeground(background(0x303293ff,12));return true;
                    case android.view.DragEvent.ACTION_DRAG_EXITED:
                    case android.view.DragEvent.ACTION_DRAG_ENDED:
                        view.setForeground(null);return true;
                    case android.view.DragEvent.ACTION_DROP:
                        int from=workspaceDrag;workspaceDrag=-1;view.setForeground(null);
                        if(from>=0)ui.post(()->moveWorkspace(from,position));return from>=0;
                    default:return true;
                }
            });
        }
        View active=workspaceTabs.getChildAt(workspace);
        workspaceStrip.post(()->{if(active.getParent()==workspaceTabs)workspaceStrip.requestChildRectangleOnScreen(workspaceTabs,
                new android.graphics.Rect(active.getLeft(),0,active.getRight(),active.getHeight()),false);});
    }
    private boolean beginWorkspaceDrag(View grip,View tile,int position){
        workspaceDrag=position;
        if(grip.startDragAndDrop(null,new View.DragShadowBuilder(tile),workspaceDragToken,0))return true;
        workspaceDrag=-1;return false;
    }
    private void moveWorkspace(int from,int to){
        if(from<0||to<0||from>=workspaces.size()||to>=workspaces.size()||from==to)return;
        saveCurrentWorkspace();
        Bundle active=workspaces.get(workspace);
        workspaces.add(to,workspaces.remove(from));workspace=workspaces.indexOf(active);
        drawWorkspaces();workspaceStrip.announceForAccessibility("Moved tab to position "+(to+1));
    }
    private void showWorkspace(int position){
        workspace=position;
        Bundle model=workspaces.get(position);
        restoringWorkspace=true;
        try{
            clearSelection();clearResultRows();adapter.notifyDataSetChanged();
            readWorkspaceSearchOptions(model);updateSearchOptionsBadge();
            folderScope=model.getString("scope");rootHome=index.isRootEnabled()?model.getString("rootHome"):null;
            overviewVolumeRoot=model.getString("overviewVolumeRoot");
            storageMap=model.getBoolean("map");mapList=model.getBoolean("mapList");
            mapSearchResults=storageMap&&model.getBoolean("mapSearchResults");resultMapReturn=model.getBundle("resultMapReturn");
            subtypeCategory=model.getInt("category");category.setSelection(subtypeCategory);
            if((storageMap&&!mapSearchResults||subtypeCategory==FILE_MANAGER)&&folderScope==null)folderScope=internalStoragePath();
            if(!index.isRootEnabled()&&folderScope!=null&&(folderScope.startsWith("/data/media/")||"/".equals(folderScope)))folderScope=null;
            sort=model.getInt("sort",3);descending=model.getBoolean("descending",true);layoutMode=model.getInt("layout");
            gridWidth=model.getInt("grid",112);multiTypes=model.getInt("types");subtype=model.getString("subtype");
            folderHistory.clear();
            ArrayList<Bundle> history=model.getParcelableArrayList("history");if(history!=null)folderHistory.addAll(history);
            browseRestore=new Bundle(model);query.dismissDropDown();query.setText(model.getString("query",""));query.clearFocus();
            prefs.edit().putBoolean("storageMap",storageMap).putBoolean("mapSearchResults",mapSearchResults).putInt("filter",subtypeCategory).putInt("view",layoutMode)
                    .putInt("types",multiTypes).putInt("gridWidth",gridWidth).apply();
        }finally{restoringWorkspace=false;}
        optionsButton.setVisibility(isDeviceCategory(subtypeCategory)?View.GONE:View.VISIBLE);
        sortButton.setVisibility(isDeviceCategory(subtypeCategory)?View.GONE:View.VISIBLE);
        replaceResults();runSearch();saveBrowseLocation();drawWorkspaces();
        if(activeTabRule!=null)BrandAccent.reveal(activeTabRule);
    }
    private static boolean isDeviceCategory(int position){return position>=9&&position<FILE_MANAGER;}
    private boolean isFileManager(){return category.getSelectedItemPosition()==FILE_MANAGER;}
    private boolean isFolderView(){return storageMap||isFileManager();}
    private int effectiveLayout(){if(storageMap)return 1;int c=category==null?0:category.getSelectedItemPosition();boolean visual=c==6||c==7||(c==0&&multiTypes!=0&&(multiTypes&~((1<<6)|(1<<7)))==0);return layoutMode==0?(visual?3:1):layoutMode;}
    private void replaceResults(){
        int next=effectiveLayout();boolean layoutChanged=next!=activeLayout;viewModeIcon(next);if(next==activeLayout&&results!=null)return;
        int position=results==null?0:results.getFirstVisiblePosition();
        int offset=results==null||results.getChildCount()==0?0:results.getChildAt(0).getTop()-results.getPaddingTop();
        thumbnails.setFlinging(false);appOwnerBadges.setFlinging(false);
        if(results!=null){results.setOnScrollListener(null);results.setAdapter(null);body.removeView(results);}
        activeLayout=next;
        if(skeleton!=null)skeleton.setStyle(next==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);
        if(next==3){GridView grid=new EdgeFastScroll.Grid(this);grid.setNumColumns(GridView.AUTO_FIT);grid.setColumnWidth(dp(gridWidth));grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setHorizontalSpacing(dp(6));grid.setVerticalSpacing(dp(6));grid.setPadding(dp(8),dp(6),dp(8),dp(6));results=grid;}
        else{ListView list=new EdgeFastScroll.List(this);GroupedSurface.list(list,theme);
            list.setPadding(dp(6),0,dp(6),0);list.setClipToPadding(false);results=list;}
        java.util.function.IntFunction<String> label=p->{
            FileEntry entry=adapter.fileAt(p);
            if(entry!=null)return edgeFileLabel(entry,storageMap?mapSort:isFileManager()&&sort==RecentFiles.SORT?3:sort,storageMap?mapBytesOrEntrySize(entry):entry.size);
            DeviceSearch.Result device=adapter.deviceAt(p);
            return device==null?"":device.title;
        };
        if(results instanceof EdgeFastScroll.Grid)((EdgeFastScroll.Grid)results).labels=label;
        else ((EdgeFastScroll.List)results).labels=label;
        results.setId(R.id.results);results.setSaveEnabled(false);results.setClipToPadding(false);results.setAdapter(adapter);

        results.setOnItemClickListener((p,v,pos,id)->{if(longPressConsumed)return;FileEntry entry=adapter.fileAt(pos);if(entry!=null){if(selectionMode)toggle(entry,v);else{selected=entry;open(entry);}}
            else openDevice(adapter.deviceAt(pos));});
        results.setOnItemLongClickListener((p,v,pos,id)->{
            FileEntry entry=adapter.fileAt(pos);
            if(entry==null)return false;
            handleFileHold(entry,v);
            return true;
        });
        results.setOnScrollListener(new AbsListView.OnScrollListener(){public void onScrollStateChanged(AbsListView v,int state){
                thumbnails.setFlinging(state == SCROLL_STATE_FLING);
                appOwnerBadges.setFlinging(state == SCROLL_STATE_FLING);
            }
            public void onScroll(AbsListView v,int first,int visible,int count){thumbnails.viewportChanged();appOwnerBadges.viewportChanged();updateSection(first);if(visible==0||searchRunning||restoringDeviceScroll)return;
                if(isDeviceCategory(category.getSelectedItemPosition())||mixedDeviceSearch){
                    if(first<=8&&firstDevicePage>0)loadDevicePage(true);
                    else if(first<=adapter.devices.size()&&first+visible>=adapter.devices.size()-16&&deviceNext!=null)loadDevicePage(false);
                }
                }});
        FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(-1,-1);
        layout.topMargin=adapter.items.isEmpty()||isFolderView()?0:dp(24);
        body.addView(results,0,layout);if(adapter.getCount()>0)restoreResultOffset(position,layoutChanged?0:offset);updateSection(position);
    }
    private static boolean matchesType(FileEntry entry,int kind,int types){return kind==0&&types!=0?(types&(1<<FileTypes.category(entry)))!=0:FileTypes.matches(entry,kind);}
    private String typeLabel(){int first=0,count=Integer.bitCount(multiTypes);for(int type:new int[]{6,7,3,4,8,2,5,1})if((multiTypes&(1<<type))!=0){first=type;break;}
        return (first==1?"Other files":FileTypes.LABELS[first])+(count>1?" +"+(count-1):"");}
    private void chooseTypes(){
        int[] types={6,7,3,4,8,2,5,1};
        int kind=category.getSelectedItemPosition(),all=0x1FE;
        int[] selected={multiTypes!=0?multiTypes:kind>=2&&kind<=8?1<<kind:kind==1?0x1FA:all};
        Menu model=theme.popup(this,category).getMenu();
        for(int i=0;i<types.length;i++){
            int type=types[i];
            android.view.MenuItem item=model.add(0,type,i,type==1?"Other files":FileTypes.LABELS[type]);
            item.setIcon(categoryGlyph(type)).setIconTintList(ColorStateList.valueOf(theme.glyphInk()));
            item.setCheckable(true).setChecked((selected[0]&(1<<type))!=0);
        }
        MenuDialog parent=prepareNavigationMenu();
        MenuDialog next=new MenuDialog(this,theme,category,model,"File types",2,label->{});
        next.setVerticalColumnGroups(true);
        next.setLiveAction((menu,item)->{
            selected[0]^=1<<item.getItemId();
            item.setChecked((selected[0]&(1<<item.getItemId()))!=0);
            return true;
        });
        Runnable updateChecks=()->{
            for(int i=0;i<model.size();i++){
                android.view.MenuItem item=model.getItem(i);
                item.setChecked((selected[0]&(1<<item.getItemId()))!=0);
            }
        };
        next.setFilterFooter(()->{selected[0]=all;updateChecks.run();},
                ()->{selected[0]=0;updateChecks.run();},()->applyTypes(selected[0]==all?0:selected[0]),()->selected[0]!=0);
        showNavigationMenu(next,parent);
    }
    private void applyTypes(int mask){multiTypes=mask;subtype=null;prefs.edit().putInt("types",mask).putInt("filter",0).apply();category.setSelection(0);
        ((BaseAdapter)category.getAdapter()).notifyDataSetChanged();category.setContentDescription(mask==0?"Search category":"File types: "+typeLabel());
        if(storageMap&&!mapSearchResults&&mask!=0){setStorageMap(true,true);return;}
        clearSelection();replaceResults();runSearch();}
    private void viewModeIcon(int style){if(viewMode!=null)viewMode.setImageResource(style==3?R.drawable.ic_grid:style==2?R.drawable.ic_compact:R.drawable.ic_list);}
    private Button makeGridPill(String label,String description){
        Button pill=button(label);
        pill.setTextColor(theme.ink);pill.setContentDescription(description);
        pill.setTextSize(13);pill.setMinWidth(dp(48));pill.setMinimumWidth(dp(48));
        pill.setPadding(dp(9),0,dp(9),0);pill.setStateListAnimator(null);
        android.graphics.drawable.GradientDrawable fill=background(theme.chrome,24);
        fill.setStroke(dp(1),theme.line);
        android.graphics.drawable.InsetDrawable face=new android.graphics.drawable.InsetDrawable(
                fill,dp(1),dp(9),dp(1),dp(9));
        pill.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(theme.dark?0x25FFFFFF:0x28155CCE),face,null));
        pill.setPadding(dp(9),0,dp(9),0);
        pill.setVisibility(View.GONE);
        return pill;
    }

    private View layoutTarget(){return gridModePill!=null&&gridModePill.isShown()?gridModePill:viewMode;}
    private void chooseView(){chooseView(layoutTarget());}
    private void chooseView(View anchor){
        boolean mapAvailable=!isDeviceCategory(category.getSelectedItemPosition());
        String[] choices={"Automatic","List","Compact list","Grid","Storage map","Map results"};
        int[] icons={R.drawable.ic_menu_auto,R.drawable.ic_list,R.drawable.ic_compact,R.drawable.ic_grid,R.drawable.ic_storage_map,R.drawable.ic_map_results};
        Menu model=theme.popup(this,anchor).getMenu();
        int count=mapAvailable?(isFileManager()?5:6):4;
        for(int i=0;i<count;i++){
            model.add(choices[i]).setIcon(icons[i]).setCheckable(true)
                    .setChecked((storageMap?(mapSearchResults?5:4):layoutMode)==i);
        }
        showMenu(anchor,model,"View",name->{
            int which=Arrays.asList(choices).indexOf(name);
            if(which<0)return;
            if(which>=4){setStorageMap(true,which==5);return;}
            layoutMode=which;prefs.edit().putInt("view",which).apply();
            if(storageMap)setStorageMap(false);else replaceResults();
        });
    }
    private void setStorageMap(boolean enabled){setStorageMap(enabled,false);}
    private void setStorageMap(boolean enabled,boolean resultMap){
        if(storageMap==enabled&&mapSearchResults==resultMap)return;
        Bundle restore=null;
        if(resultMap&&!storageMap){
            resultMapReturn=browseLocation();
            resultMapReturn.putInt("category",category.getSelectedItemPosition());
            resultMapReturn.putInt("types",multiTypes);
            resultMapReturn.putString("subtype",subtype);
        }else if(!resultMap){
            if(!enabled&&resultMapReturn!=null
                    &&Objects.equals(folderScope,resultMapReturn.getString("scope"))
                    &&query.getText().toString().equals(resultMapReturn.getString("query"))
                    &&category.getSelectedItemPosition()==resultMapReturn.getInt("category")
                    &&multiTypes==resultMapReturn.getInt("types")&&Objects.equals(subtype,resultMapReturn.getString("subtype")))
                restore=resultMapReturn;
            resultMapReturn=null;
        }
        storageMap=enabled;mapSearchResults=resultMap;mapList=false;setMapSizeBand(StorageMapData.UNKNOWN);clearSelection();browseRestore=restore;
        if(enabled&&!resultMap&&folderScope==null)folderScope=internalStoragePath();
        prefs.edit().putBoolean("storageMap",enabled).putBoolean("mapSearchResults",resultMap).apply();
        clearResultRows();adapter.notifyDataSetChanged();replaceResults();runSearch();saveBrowseLocation();
    }
    private void setMapSizeBand(int band){
        mapSizeBand=band;
        mapView.highlightSizeBand(band);
        for(int i=0;i<mapSizeSwatches.length;i++){
            TextView swatch=mapSizeSwatches[i];
            boolean selected=i==band;
            GradientDrawable chip=background(mapView.fillColor(i),6);
            if(selected)chip.setStroke(dp(2),INK);
            swatch.setBackground(new android.graphics.drawable.InsetDrawable(chip,dp(2),dp(10),dp(2),dp(10)));
            swatch.setSelected(selected);
            String label=StorageMapView.SIZE_LABELS[i]+" files";
            swatch.setTooltipText(selected?"Clear "+label.toLowerCase(java.util.Locale.ROOT)+" highlight":"Highlight "+label.toLowerCase(java.util.Locale.ROOT));
            swatch.setContentDescription(selected?label+", highlighted. Tap to clear.":"Highlight "+label.toLowerCase(java.util.Locale.ROOT));
        }
    }
    private void showMapList(boolean shown){
        mapList=shown;
        mapListButton.setImageResource(storageMap?R.drawable.ic_list:R.drawable.ic_storage_map);
        mapListButton.setContentDescription(mapSearchResults?"Return to search results":storageMap?"Open folder in Files":"Show storage map");
        mapListButton.setTooltipText(mapSearchResults?"Return to search results":storageMap?"Files · Hold to switch map layout":"Storage map");
        results.setVisibility(!storageMap||shown?View.VISIBLE:View.GONE);
        mapView.setVisibility(storageMap&&!shown?View.VISIBLE:View.GONE);
        mapLegend.setVisibility(storageMap?View.VISIBLE:View.GONE);
        mapSizeKey.setVisibility(shown?View.INVISIBLE:View.VISIBLE);
        mapLayoutToggle.setText(shown?"Map":"List");
        mapLayoutToggle.setContentDescription(shown?"Show map blocks":mapSearchResults?"List mapped results":"List folder contents");
        updateMapDetails();
        thumbnails.viewportChanged();
    }
    private void showSubtypes(boolean expanded){
        if(searchRunning)return;if(subtypePopup!=null)subtypePopup.dismiss();
        List<FileSubtypes.Choice> choices=availableSubtypes;
        int width=Math.min(dp(312),getResources().getDisplayMetrics().widthPixels-dp(24)),columns=width>=dp(240)?3:2;
        boolean more=!expanded&&choices.size()>columns*3-1;
        int shown=more?columns*3-2:choices.size(),count=1+shown+(more?1:0),rowHeight=Math.max(dp(56),(int)(getResources().getDisplayMetrics().scaledDensity*36));
        GridView grid=new GridView(this);grid.setNumColumns(columns);grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);grid.setPadding(dp(4),dp(4),dp(4),dp(4));
        grid.setAdapter(new BaseAdapter(){
            public int getCount(){return count;}public Object getItem(int position){return position>0&&position<=shown?choices.get(position-1):null;}public long getItemId(int position){return position;}
            public View getView(int position,View recycled,ViewGroup parent){LinearLayout cell;TextView label,value;
                if(recycled==null){cell=new LinearLayout(MainActivity.this);cell.setOrientation(LinearLayout.VERTICAL);cell.setGravity(Gravity.CENTER_VERTICAL);cell.setPadding(dp(10),dp(4),dp(6),dp(4));
                    label=text("",14);label.setSingleLine();label.setEllipsize(TextUtils.TruncateAt.END);value=text("",11);value.setTextColor(MUTED);
                    cell.addView(label,new LinearLayout.LayoutParams(-1,-2));cell.addView(value,new LinearLayout.LayoutParams(-1,-2));cell.setTag(new TextView[]{label,value});cell.setLayoutParams(new AbsListView.LayoutParams(-1,rowHeight));
                }else{cell=(LinearLayout)recycled;TextView[] labels=(TextView[])cell.getTag();label=labels[0];value=labels[1];}
                boolean seeMore=more&&position==count-1;FileSubtypes.Choice choice=position==0||seeMore?null:choices.get(position-1);
                boolean checked=!seeMore&&(position==0?subtype==null:choice.extension.equals(subtype));
                label.setText(seeMore?"More":position==0?"All":choice.extension.isEmpty()?"No extension":choice.extension.toUpperCase(Locale.ROOT));
                long total=0;if(position==0)for(FileSubtypes.Choice option:choices)total+=option.count;
                value.setText(seeMore?"":format(position==0?total:choice.count));value.setVisibility(seeMore?View.GONE:View.VISIBLE);
                android.graphics.drawable.Drawable mark=seeMore
                        ?UiTheme.styleFileGlyph(MainActivity.this,getDrawable(R.drawable.ic_more_vertical),0)
                        :position==0?UiTheme.fileGlyph(MainActivity.this,0)
                        :UiTheme.fileGlyph(MainActivity.this,FileTypes.categoryOfExtension(choice.extension),choice.extension);
                if(mark!=null)mark.setBounds(0,0,dp(14),dp(14));
                label.setCompoundDrawablesRelative(mark,null,null,null);label.setCompoundDrawablePadding(dp(5));
                label.setTextColor(checked?theme.glyphInk():INK);cell.setBackground(background(checked?theme.selected:theme.chrome,8));
                cell.setActivated(checked);
                cell.setContentDescription(label.getText()+(seeMore?" file extensions":", "+value.getText()+((position==0?total:choice.count)==1?" file":" files"))+(checked?", selected":""));return cell;}
        });
        int height=Math.min(rowHeight*((count+columns-1)/columns)+dp(8),(int)(getResources().getDisplayMetrics().heightPixels*.45f));
        PopupWindow window=new PopupWindow(grid,width,height,true);window.setBackgroundDrawable(background(theme.chrome,14));window.setElevation(dp(8));
        window.setOutsideTouchable(true);window.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);subtypePopup=window;
        window.setOnDismissListener(()->{if(subtypePopup==window)subtypePopup=null;});
        grid.setOnItemClickListener((parent,view,position,id)->{window.dismiss();if(more&&position==count-1){showSubtypes(true);return;}
            subtype=position==0?null:choices.get(position-1).extension;clearSelection();runSearch();});
        window.showAsDropDown(subtypeButton,0,dp(4),Gravity.END);
    }
    private void showSort(View anchor){
        Menu model=theme.popup(this,anchor).getMenu();
        boolean indexedResults=!storageMap&&!isFileManager();
        String[] names={"Name","Path","Size","Modified","Recently added"};
        int[] icons={R.drawable.ic_rename,R.drawable.ic_folder,R.drawable.ic_menu_size,R.drawable.ic_history,R.drawable.ic_refresh};
        int active=storageMap?mapSort:(!indexedResults&&sort==RecentFiles.SORT?3:sort);
        for(int i=0;i<(indexedResults?names.length:RecentFiles.SORT);i++)model.add(names[i]).setIcon(icons[i]).setCheckable(true)
                .setChecked(active==i);
        model.add("Descending").setIcon(R.drawable.ic_sort).setCheckable(true).setChecked(storageMap?mapDescending:descending);
        showMenu(anchor,model,"Sort",name->{
            int choice=Arrays.asList(names).indexOf(name);
            boolean direction="Descending".equals(name);
            if(!direction&&choice<0)return;
            if(storageMap){
                if(direction)mapDescending=!mapDescending;else mapSort=choice;
                prefs.edit().putInt("mapSort",mapSort).putBoolean("mapDescending",mapDescending).apply();
                orderMap(true);
            }else{
                if(direction)descending=!descending;
                else {
                    if(choice==RecentFiles.SORT&&sort!=RecentFiles.SORT)descending=true;
                    sort=choice;
                }
                runSearch();
            }
        });
    }
    private void searchOptions(){
        Menu model=theme.popup(this,optionsButton).getMenu();
        addSearchMatching(model);
        showMenu(optionsButton,model,"Search options",value->{});
    }
    private void addSearchMatching(Menu model){
        String[] names={"Match case","Whole words","Include folder paths","Regular expressions"};
        for(int i=0;i<names.length;i++)model.add(MATCH_OPTIONS,i+1,i,names[i]).setCheckable(true);
        model.add(MATCH_OPTIONS,TYPO_MATCH_OPTION,names.length,"Typo-tolerant search").setCheckable(true);
        model.add(MATCH_OPTIONS,RESET_MATCH_OPTIONS,names.length+1,"Reset matching options");
        syncSearchMatching(model);
    }
    private void syncSearchMatching(Menu model){
        for(int i=0;i<model.size();i++){
            MenuItem item=model.getItem(i);
            if(item.getGroupId()!=MATCH_OPTIONS)continue;
            switch(item.getItemId()){
                case 1:item.setChecked(matchCase);break;
                case 2:item.setChecked(wholeWord);break;
                case 3:item.setChecked(matchPath);break;
                case 4:item.setChecked(regex);break;
                case TYPO_MATCH_OPTION:item.setChecked(tolerateTypos);break;
                case RESET_MATCH_OPTIONS:item.setEnabled(searchOptionsCount()>0);break;
            }
        }
    }
    private int searchOptionsCount(){return (matchCase?1:0)+(wholeWord?1:0)+(matchPath?1:0)+(regex?1:0)+(tolerateTypos?0:1);}
    private void updateSearchOptionsBadge(){
        if(optionsButton==null)return;
        int count=searchOptionsCount();
        String label=count==0?"Search options":"Search options, "+count+" active";
        optionsButton.setActivated(count>0);
        optionsButton.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        optionsButton.setContentDescription(label);
        optionsButton.setTooltipText(label);
    }
    private boolean applyLiveSearchOption(Menu model,MenuItem item){
        if(item.getGroupId()!=MATCH_OPTIONS)return false;
        switch(item.getItemId()){
            case 1:matchCase=!matchCase;break;
            case 2:wholeWord=!wholeWord;break;
            case 3:matchPath=!matchPath;break;
            case 4:regex=!regex;break;
            case TYPO_MATCH_OPTION:tolerateTypos=!tolerateTypos;break;
            case RESET_MATCH_OPTIONS:matchCase=wholeWord=matchPath=regex=false;tolerateTypos=true;break;
            default:return false;
        }
        prefs.edit().putBoolean("case",matchCase).putBoolean("word",wholeWord)
                .putBoolean("path",matchPath).putBoolean("regex",regex).putBoolean("tolerateTypos",tolerateTypos).apply();
        syncSearchMatching(model);updateSearchOptionsBadge();clearSelection();runSearch();
        return true;
    }
    private void showOverflow(View anchor){PopupMenu p=theme.popup(this,anchor);Menu m=p.getMenu();
        if(refresh.getVisibility()!=View.VISIBLE){
            boolean indexing=state.scanning&&(!isFolderView()||mapSearchResults);
            m.add(refresh.getContentDescription()).setIcon(indexing?R.drawable.ic_stop:R.drawable.ic_refresh)
                    .setOnMenuItemClickListener(item->refresh.performClick());
        }
        SubMenu search=m.addSubMenu("Search");
        if(!isDeviceCategory(category.getSelectedItemPosition()))addSearchMatching(search);
        search.add(0,0,10,"Recent searches").setIcon(R.drawable.ic_history);search.add(0,0,11,"Saved searches").setIcon(R.drawable.ic_bookmark);
        search.add(0,0,12,"Save search").setIcon(R.drawable.ic_bookmark_add).setEnabled(!query.getText().toString().trim().isEmpty());
        search.add(0,0,13,folderScope==null?"Clear search":"Clear search and folder")
                .setEnabled(query.length()>0||folderScope!=null);
        SubMenu filters=m.addSubMenu("Filters");filters.getItem().setIcon(R.drawable.ic_subtype);filters.add("File types");filters.add("Hidden files").setCheckable(true).setChecked(showHidden);
        SubMenu files=m.addSubMenu("File actions");files.getItem().setIcon(R.drawable.ic_file_manager_outline);files.add("Select all");files.add("Paste").setEnabled(FileClipboard.count(this)>0);files.add("Export results");
        SubMenu storage=m.addSubMenu("Storage");storage.getItem().setIcon(R.drawable.ic_widget_storage);
        storage.add("Index statistics");
        storage.add("Cleaner").setIcon(R.drawable.ic_cleaner);
        storage.add("Duplicate finder").setIcon(R.drawable.ic_duplicate_finder);
        m.add(R.string.anything_settings_title).setIcon(R.drawable.ic_drawer_settings);
        m.add("Two-pane Files");
        m.add("Workspace tabs");
        m.add("Anything tools").setIcon(R.drawable.ic_storage_drawer_tools);
        m.add(WidgetPinSheet.TITLE).setIcon(R.drawable.ic_widgets);
        m.add("Check for updates");
        m.add("Guided tour").setIcon(R.drawable.ic_guided_tour);
        m.add("Help");

        showMenu(anchor,m,"More actions",this::action);}
    private void showAppSettings(View anchor){
        if(anchor==null)return;
        Menu settings=theme.popup(this,anchor).getMenu();
        SubMenu appearance=settings.addSubMenu(R.string.app_appearance);
        SubMenu searchBarPosition=appearance.addSubMenu(R.string.home_search_bar_position);
        searchBarPosition.getItem().setIcon(R.drawable.ic_search);
        searchBarPosition.add(1,1,0,R.string.home_search_bar_top).setCheckable(true).setChecked(!searchBarAtBottom);
        searchBarPosition.add(1,2,1,R.string.home_search_bar_bottom).setCheckable(true).setChecked(searchBarAtBottom);
        searchBarPosition.setGroupCheckable(1,true,true);
        appearance.add("Theme").setIcon(R.drawable.ic_settings_theme);
        appearance.add(R.string.home_action_color).setIcon(R.drawable.ic_settings_accent);
        appearance.add("Wallpaper tint").setIcon(R.drawable.ic_settings_wallpaper).setCheckable(true).setChecked(prefs.getBoolean(AmbientPalette.PREFERENCE,true));
        appearance.add("Show status").setIcon(R.drawable.ic_settings_status).setCheckable(true).setChecked(prefs.getBoolean("showStatus",true));
        appearance.add("Touch feedback").setIcon(R.drawable.ic_settings_touch).setCheckable(true).setChecked(prefs.getBoolean("haptics",true));
        appearance.add(R.string.launcher_icon_title).setIcon(R.drawable.ic_settings_launcher);
        appearance.add(QuickPreviewCard.SETTING).setIcon(R.drawable.ic_settings_quick_preview).setCheckable(true)
                .setChecked(prefs.getBoolean(QuickPreviewCard.PREFERENCE,false));
        appearance.add(ViewerAutoHideSettings.TITLE).setIcon(R.drawable.ic_settings_auto_hide);
        SubMenu storage=settings.addSubMenu(R.string.anything_settings_storage);storage.getItem().setIcon(R.drawable.ic_settings_index);
        storage.add("Start location");
        SubMenu scope=storage.addSubMenu("Index scope");
        scope.add("Root folders").setCheckable(true).setChecked(index.isRootEnabled());
        scope.add("Shared storage").setCheckable(true).setChecked(!index.isRootEnabled());
        storage.add("File access");
        if(Build.VERSION.SDK_INT>=33)settings.add(R.string.app_language_title).setIcon(R.drawable.ic_settings_language);
        showMenu(anchor,settings,getString(R.string.anything_settings_title),this::action);
    }
    private android.graphics.drawable.Drawable categoryGlyph(int position){
        int icon;
        if(position==FILE_MANAGER)icon=R.drawable.ic_file_manager_outline;
        else switch(position){
            case 0:icon=R.drawable.ic_search;break;
            case 1:icon=R.drawable.ic_file;break;
            case 2:icon=R.drawable.ic_folder;break;
            case 3:icon=R.drawable.ic_audio;break;
            case 4:icon=R.drawable.ic_document;break;
            case 5:icon=R.drawable.ic_type_executable;break;
            case 6:icon=R.drawable.ic_photo;break;
            case 7:icon=R.drawable.ic_video;break;
            case 8:icon=R.drawable.ic_archive;break;
            case 9:icon=R.drawable.ic_app;break;
            case 10:icon=R.drawable.ic_type_contact;break;
            default:icon=R.drawable.ic_message;break;
        }
        android.graphics.drawable.Drawable glyph=getDrawable(icon).mutate();
        glyph.setTint(theme.glyphInk());
        return glyph;
    }
    private void showCategories(Spinner anchor){
        Menu model=theme.popup(this,anchor).getMenu();
        android.widget.SpinnerAdapter choices=anchor.getAdapter();
        int current=anchor.getSelectedItemPosition();
        int visibleChoices=choices.getCount();
        for(int i=0;i<visibleChoices;i++){
            android.view.MenuItem item=model.add(0,i+1,i,String.valueOf(choices.getItem(i)));
            item.setIcon(categoryGlyph(i)).setIconTintList(ColorStateList.valueOf(theme.glyphInk()));
            item.setCheckable(true).setChecked(i==current);
        }
        final String filters="File types…";
        model.add(0,visibleChoices+1,visibleChoices,filters).setIcon(R.drawable.ic_subtype)
                .setIconTintList(ColorStateList.valueOf(theme.accent));
        showMenu(anchor,model,"File category",2,true,label->{
            if(filters.equals(label)){chooseTypes();return;}
            for(int i=0;i<visibleChoices;i++)if(label.contentEquals(String.valueOf(choices.getItem(i)))){
                anchor.setSelection(i);
                break;
            }
        });
    }
    private void showMenu(View anchor,Menu model,String title,java.util.function.Consumer<String> action){
        showMenu(anchor,model,title,1,action);
    }
    private void showMenu(View anchor,Menu model,String title,int columns,java.util.function.Consumer<String> action){
        showMenu(anchor,model,title,columns,false,action);
    }
    private void showMenu(View anchor,Menu model,String title,int columns,boolean groupedColumns,java.util.function.Consumer<String> action){
        MenuDialog parent=prepareNavigationMenu();
        MenuDialog next=new MenuDialog(this,theme,anchor,model,title,columns,action);
        next.setVerticalColumnGroups(groupedColumns);
        next.setLiveAction(this::applyLiveSearchOption);
        next.keepOpenFor(this::opensMenuPage);
        showNavigationMenu(next,parent);
    }
    private boolean opensMenuPage(String label){
        if(label.equals(getString(R.string.anything_settings_title))
                ||label.equals(getString(R.string.home_action_color))
                ||label.equals(getString(R.string.launcher_icon_title))
                ||label.equals(getString(R.string.app_language_title)))return true;
        switch(label){
            case "Start location":case "Search options":case "Recent searches":case "Saved searches":
            case "Index statistics":case "File types":case "File types.":case "File access":
            case "Theme":case ViewerAutoHideSettings.TITLE:case "Two-pane Files":case "Open two-pane Files":
            case "Resume two-pane Files":case "Workspace tabs":case "Anything tools":case WidgetPinSheet.TITLE:
            case "Check for updates":case "Help":case "Cleaner":case "Duplicate finder":return true;
            default:return false;
        }
    }
    private MenuDialog prepareNavigationMenu(){
        MenuDialog current=navigationMenu;
        if(current!=null&&current.openingPage())return current;
        dismissNavigationMenus();
        return null;
    }
    private void showNavigationMenu(MenuDialog next,MenuDialog parent){
        if(isFinishing()||isDestroyed()){dismissNavigationMenus();return;}
        next.setNavigationParent(parent);navigationMenu=next;
        next.setOnDismissListener(dialog->{
            if(navigationMenu!=next)return; // Home/destruction closed the stack already.
            navigationMenu=parent;
            if(parent!=null&&(isFinishing()||isDestroyed()||!parent.revealFromChild()))dismissNavigationMenus();
        });
        if(parent!=null)parent.coverForChild();
        next.show();
    }
    private void dismissNavigationMenus(){
        MenuDialog current=navigationMenu;navigationMenu=null;
        while(current!=null){MenuDialog parent=current.navigationParent();current.dismiss();current=parent;}
    }
    private void action(String value){
        if(getString(R.string.anything_settings_title).equals(value)){showAppSettings(findViewById(R.id.overflow));return;}
        if(getString(R.string.launcher_icon_title).equals(value)){showLauncherAppearance();return;}
        if(getString(R.string.app_language_title).equals(value)){AppLanguage.show(this);return;}
        if(getString(R.string.home_search_bar_top).equals(value)){setSearchBarPosition(false);return;}
        if(getString(R.string.home_search_bar_bottom).equals(value)){setSearchBarPosition(true);return;}
        if(getString(R.string.home_action_color).equals(value)){showActionColor();return;}
        switch(value){
        case "Clear search":case "Clear search and folder":clearSearchAndFolder(true,true);break;
        case "Select all":selectAll();break;case "Paste":paste();break;
        case "Root folders":switchStorage(true);break;case "Shared storage":switchStorage(false);break;
        case "Start location":chooseStartLocation();break;case "Search options":searchOptions();break;
        case "Recent searches":chooseQuery("Recent searches","history");break;
        case "Save search":String q=query.getText().toString().trim();if(q.isEmpty())toast("Enter a search");else{addQuery("bookmarks",q);toast("Search saved");}break;
        case "Saved searches":chooseQuery("Saved searches","bookmarks");break;
        case "Export results":
            if(provisionalSearchKey!=null){toast("Wait for the index before exporting");break;}
            if(isDeviceCategory(category.getSelectedItemPosition())){toast("Choose a file category");break;}
            Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/csv").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"file-search.csv");
            try{startActivityForResult(create,20);}catch(Exception e){toast("No document picker available");}break;
        case "Index statistics":stats();break;case "File types":chooseTypes();break;
        case "File access":waitingPermission=true;openFileSettings();break;
        case QuickPreviewCard.SETTING:
            prefs.edit().putBoolean(QuickPreviewCard.PREFERENCE,
                    !prefs.getBoolean(QuickPreviewCard.PREFERENCE,false)).apply();break;
        case "Touch feedback":prefs.edit().putBoolean("haptics",!prefs.getBoolean("haptics",true)).apply();break;
        case "Hidden files":showHidden=!showHidden;prefs.edit().putBoolean("showHidden",showHidden).apply();clearSelection();runSearch();break;
        case "Show status":prefs.edit().putBoolean("showStatus",!prefs.getBoolean("showStatus",true)).apply();updateStatusVisibility();break;
        case "Wallpaper tint":
            prefs.edit().putBoolean(AmbientPalette.PREFERENCE,!prefs.getBoolean(AmbientPalette.PREFERENCE,true)).apply();
            recreate();break;
        case ViewerAutoHideSettings.TITLE:ViewerAutoHideSettings.choose(this,null);break;
        case "Theme":new AlertDialog.Builder(this).setTitle("Theme").setSingleChoiceItems(new String[]{"System","Light","Dark"},prefs.getInt("theme",UiTheme.DEFAULT_MODE),(dialog,which)->{
            prefs.edit().putInt("theme",which).apply();dialog.dismiss();recreate();}).setNegativeButton("Close",null).show();break;
        case "Two-pane Files":showDualPane();break;
        case "Workspace tabs":showWorkspaceMenu(locationsButton);break;
        case "Anything tools":showAnythingTools();break;
        case WidgetPinSheet.TITLE:
            if(activeSheet!=null)activeSheet.dismiss();
            AppSheet widgets=WidgetPinSheet.create(this,closed->{if(activeSheet==closed)activeSheet=null;});
            activeSheet=widgets;widgets.show();break;
        case "Check for updates":
            if(activeSheet!=null)activeSheet.dismiss();
            AppSheet updates=AppUpdates.dialog(this);activeSheet=updates;
            updates.setOnDismissListener(d->{if(activeSheet==updates)activeSheet=null;});
            updates.show();break;
        case "Guided tour":showGuidedTour();break;
        case "Help":showSupport(true);break;
        case "Cleaner":showCleaner(CleanerSheet.Mode.TEMP_CACHE);break;
        case "Duplicate finder":showCleaner(CleanerSheet.Mode.DUPLICATES);break;

    }}

    private void showSupport(boolean development){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet help=new HelpSheet(this,index,this::showGuidedTour,development).dialog();
        activeSheet=help;
        help.setOnDismissListener(d->{if(activeSheet==help)activeSheet=null;});
        help.show();
    }

    private void showActionColor(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,getString(R.string.home_action_color));
        activeSheet=sheet;
        RadioGroup choices=new RadioGroup(this);
        int current=UiTheme.actionColor(prefs.getInt(UiTheme.ACTION_COLOR_PREFERENCE,0));
        int[] labels={R.string.home_action_color_default,R.string.home_action_color_gold,
                R.string.home_action_color_blue,R.string.home_action_color_sage,R.string.home_action_color_graphite};
        for(int option=0;option<labels.length;option++){
            RadioButton choice=new RadioButton(this);
            choice.setId(View.generateViewId());
            choice.setTag(option);
            choice.setText(labels[option]);
            choice.setTextColor(theme.ink);
            choice.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                    new int[]{theme.accent,theme.muted}));
            choice.setMinimumHeight(dp(48));
            choice.setPaddingRelative(dp(8),0,dp(8),0);
            choices.addView(choice,new RadioGroup.LayoutParams(-1,-2));
            if(option==current)choices.check(choice.getId());
        }
        sheet.content.addView(choices);
        sheet.action(getString(android.R.string.cancel),false,false,null);
        sheet.action(getString(R.string.app_language_apply),true,false,()->{
            View selected=choices.findViewById(choices.getCheckedRadioButtonId());
            if(selected==null)return;
            int next=UiTheme.actionColor((Integer)selected.getTag());
            if(next==current)return;
            prefs.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,next).apply();
            recreate();
        });
        sheet.setOnDismissListener(closed->{if(activeSheet==sheet)activeSheet=null;});
        sheet.show();
    }

    private void showLauncherAppearance(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,getString(R.string.launcher_icon_title));
        activeSheet=sheet;
        RadioGroup choices=new RadioGroup(this);
        LauncherAppearance current=LauncherAppearance.current(this);
        for(LauncherAppearance appearance:LauncherAppearance.values()){
            RadioButton choice=new RadioButton(this);
            choice.setId(View.generateViewId());
            choice.setTag(appearance);
            choice.setText(appearance.label);
            choice.setTextColor(theme.ink);
            choice.setMinHeight(dp(56));
            choice.setPaddingRelative(dp(6),0,dp(12),0);
            android.graphics.drawable.Drawable icon=getDrawable(appearance.icon);
            if(icon!=null){
                int size=dp(40);
                icon.setBounds(0,0,size,size);
                choice.setCompoundDrawablesRelative(null,null,icon,null);
            }
            choices.addView(choice,new RadioGroup.LayoutParams(-1,-2));
            if(appearance==current)choices.check(choice.getId());
        }
        sheet.content.addView(choices);
        sheet.action(getString(R.string.launcher_icon_apply),true,false,()->{
            View selected=choices.findViewById(choices.getCheckedRadioButtonId());
            if(selected==null)return;
            try{((LauncherAppearance)selected.getTag()).activate(this);}
            catch(RuntimeException unavailable){
                android.util.Log.w("LauncherAppearance","Could not set the launcher icon",unavailable);
                toast(getString(R.string.launcher_icon_unavailable));
            }
        });
        sheet.setOnDismissListener(closed->{if(activeSheet==sheet)activeSheet=null;});
        sheet.show();
    }

    private void showCleaner(CleanerSheet.Mode firstMode){
        if(isFinishing()||isDestroyed())return;
        if(activeSheet!=null)activeSheet.dismiss();
        Map<String,String> volumes=new LinkedHashMap<>();
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        if(dev.fastsearch.core.CleanerRules.isSharedVolumeRoot(shared))
            volumes.put(shared,"Internal storage");
        for(Map.Entry<String,String> volume:removableLocations().entrySet()){
            String path=volume.getValue();
            if(dev.fastsearch.core.CleanerRules.isSharedVolumeRoot(path))volumes.put(path,volume.getKey());
        }
        AppSheet sheet=CleanerSheet.create(this,index,volumes,CleanerReviewScanner.using(index),
                dismissed->{if(activeSheet==dismissed)activeSheet=null;},this::revealPreviewFile,firstMode,this::openCleanerPreview);
        activeSheet=sheet;
        sheet.show();
    }
    private void openCleanerPreview(AppSheet sheet,FileEntry entry,String identity,Runnable returned){
        if(activeSheet!=sheet||!sheet.isShowing()||cleanerPreviewOwner!=null||isFinishing()||isDestroyed())return;
        PreviewSession session=PreviewSession.create(java.util.Collections.singletonList(entry),entry.path(),false);
        cleanerPreviewOwner=sheet;cleanerPreviewReturn=returned;
        try{startActivityForResult(FileViewerActivity.cleanerIntent(this,entry,session.id,identity),CLEANER_PREVIEW_REQUEST);}
        catch(RuntimeException unavailable){
            cleanerPreviewOwner=null;cleanerPreviewReturn=null;PreviewSession.release(session.id);
            toast("Couldn’t open the file preview.");
        }
    }

    private void showDualPane(){
        if(isFinishing()||isDestroyed())return;
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=DualPaneManager.open(this,index,folderScope,internalStoragePath(),removableLocations(),
                showHidden,dualPaneState,saved->dualPaneState=saved,
                intent->startActivityForResult(intent,DualPaneManager.PREVIEW_REQUEST),
                dismissed->{if(activeSheet==dismissed)activeSheet=null;},this::prepareFileAction,this::properties,this::copyPath,appOwnerBadges);
        activeSheet=sheet;
        sheet.show();
    }
    private void showGuidedTour(){
        if(spotlightTour!=null)spotlightTour.close();
        if(activeSheet!=null)activeSheet.dismiss();
        query.dismissDropDown();query.clearFocus();
        android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(query.getWindowToken(),0);
        SpotlightTour.Step find=tourControl("Find by name","Type part of a filename. Try ext:pdf to find PDF files.",()->query);
        SpotlightTour.Step sidebar=tourControl("Open the sidebar","Tap the sidebar icon in Search, or swipe inward from just inside the start edge. The outermost edge is still Android Back.",()->locationsButton);
        SpotlightTour.Step browse=tourSidebar("Browse a folder","Files shows the current folder. Tap a folder to go inside or use the breadcrumb to jump to a path.","Files");
        SpotlightTour.Step map=tourSidebar("See what takes up space","Larger blocks hold more data, and color marks the size range. Tap a folder block to open its own map.","Storage map");
        SpotlightTour.Step tabs=tourSidebar("Keep another folder open","Create a tab here. Drag its grip to reorder tabs without moving files.","Workspace tabs");
        SpotlightTour.Step layout=tourControl("Switch the result layout","View offers Automatic, List, Compact list and Grid. It also offers a map when the results are files.",()->layoutTarget());
        SpotlightTour.Step sort=tourControl("Sort results","Sort by Name, Path, Size or Modified. Recently added in Search means when Anything first saw a path, not when the file was created.",()->sortButton);
        SpotlightTour.Step categoryHold=tourControl("Hold Anything to combine file types",
                "Tap Anything for one category. Hold that same label to open File types directly: use Clear to start with none, check the types you want, then tap Apply. All checks every type.",()->category);
        SpotlightTour.Step holdFile=tourControl("File actions",
                "Tap to open. Hold anywhere on a file, slide to another file and lift for its menu. Tap Select to mark multiple files.",
                this::tourFileTarget);
        SpotlightTour.Step preview=tourControl("Open a preview",
                "Tap a supported file to open it here. Use the preview arrows or swipe to see neighboring files, then use Back to return.",
                this::tourFileTarget);
        SpotlightTour.Step settings=new SpotlightTour.Step("Open Settings",
                "Tap the gear at the bottom of the sidebar, or choose Settings in More actions. Settings are separate from the per-search controls.",this::tourSettingsTarget);
        java.util.List<SpotlightTour.Topic> topics=Arrays.asList(
            new SpotlightTour.Topic("Search & filters","Search, combine file types and save queries.",
                find,
                tourControl("Combine search terms","Use quotes for an exact phrase, | for alternatives and ! to exclude a term. Try ext:jpg;png or size:>10mb.",()->query),
                tourControl("Choose one category","Tap Anything to choose a single category such as Images or Apps. Choose Anything again to return to broad search. File types… also opens the multi-type checklist.",()->category),
                categoryHold,
                tourControl("Filter by extension","Where the File extensions icon appears, use it to narrow the category to a specific extension. You can also type ext: followed by one or more extensions.",()->subtypeButton.isShown()?subtypeButton:category),
                tourControl("Search options","Toggle Match case, Whole words, Include folder paths, Regular expressions or Typo-tolerant search. Reset matching options restores the defaults.",()->optionsButton),
                tourControl("Clear text without losing a folder","With a search and folder active, hold the X to choose Clear search, Clear folder or Clear both. With no folder scope, holding X clears the search.",()->clearSearch.isShown()?clearSearch:query),
                tourControl("Save or revisit a search","More actions → Search has Save search, recent and saved searches. More actions → Filters also includes Hidden files.",()->findViewById(R.id.overflow)),
                tourControl("Refresh the index or export results","Refresh reloads the current folder or updates the index. Tap the stop icon to cancel an active index scan. More actions → File actions → Export results saves a CSV.",()->refresh.isShown()?refresh:findViewById(R.id.overflow)),
                tourControl("Search the web on purpose","When a web shortcut appears in Search, tap the globe or open-site icon to search Google or open that address in Anything's browser. Normal file search stays in Anything.",()->webSuggestion.isShown()?webSuggestion:query)),
            new SpotlightTour.Topic("Files, storage & tree","Browse folders, check space and find saved locations.",
                sidebar,browse,
                tourControl("Move around a folder","Use the Up arrow to return or tap the breadcrumb to edit the path. The clock opens folder history and bookmarks.",()->folderBar.isShown()?folderPath:locationsButton),
                tourSidebar("Open the folder tree","Open Folder tree to expand folders without leaving your current view. Choose where to browse when you're ready.","Folder tree"),
                tourSidebar("Recent & saved folders","Recall a recently opened folder or bookmark the current one. Downloads, Documents and Pictures have their own shortcuts.","Recent & saved"),
                tourSidebar("Check used and available space","The sidebar lists Internal storage and any detected removable volumes. Volume usage is shown when Android can report it.","Storage overview"),
                tourSidebar("Review cleanup candidates","Cleaner and Duplicate finder are separate. Review the listed files and choose what to act on. Available removal options depend on the file and Android access.","Cleaner"),
                tourSidebar("Review exact duplicates","Open an exact match group, check which copy to keep and review the selection before removing extras.","Duplicate finder"),
                tourControl("Build the file index","On an empty search index, tap Build index. If Android asks for file access, grant it and return. Watch the status or open More actions → Storage → Index statistics. Use Refresh index to update existing results.",()->emptyAction.isShown()?emptyAction:refresh.isShown()?refresh:findViewById(R.id.overflow)),
                tourControl("File access and start location","Settings → Storage & indexing controls File access, Start location and Index scope. More actions → Storage has Index statistics. Device root requires a separate root grant.",()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic("Map, Sort & View","Read the map, change the layout and set the order.",
                map,
                tourControl("Map your search results","Choose View, then Map results to compare sizes in a file category or search. Map and List show the same matches. Storage map instead measures what's inside a folder.",()->layoutTarget()),
                tourControl("Browse while in Map","Search within the current folder or tap the list icon on the breadcrumb bar to open that folder in Files. Hold it to switch between map blocks and the map list.",()->mapListButton.isShown()?mapListButton:layoutTarget()),
                tourControl("Read the map legend","Color compares file sizes from blue to red. Tap a color to highlight that size, or tap it again to clear. Folder blocks still open, and List reaches every item.",()->mapLegend.isShown()?mapLegend:locationsButton),
                sort,layout),
            new SpotlightTour.Topic("Tabs & two panes","Keep different folders open and transfer between panes.",
                tabs,
                tourControl("Switch windows","Use Switch windows to change workspace tabs, resume or close a preview, or reopen your two-pane folders.",this::windowsButton),
                tourSidebar("Browse two folders","Open Two-pane Files from the sidebar. Choose a folder in each pane and tap a pane to make it active.","Two-pane Files"),
                tourSidebar("Transfer between panes","Select files in one pane, leave the destination open in the other, then choose Copy or Move. Check the source and destination before confirming.","Two-pane Files")),
            new SpotlightTour.Topic("Previews & file actions","Learn the file menu, hold-and-slide gesture, selection and transfers.",
                preview,holdFile,
                tourControl("Slide to change the target","Keep your finger down and slide onto another file. The highlight and details follow that item. Hold near the top or bottom of a scrollable list to reach more files; lift before tapping an action.",this::tourFileTarget),
                tourControl("Read the name and path","In the standard file menu, tap the filename to copy its name, or the path to copy its full location. Properties shows details; X or Back closes the menu without applying an action.",this::tourFileTarget),
                tourControl("Find File actions in More actions","Tap the three dots, then File actions. Select all acts on the current result set, Paste is available when files are queued, and Export results writes a CSV. Tap Back in the submenu to return to More actions.",()->findViewById(R.id.overflow)),
                tourControl("Choose a file action","The two-column menu can Open, Share, Open with, Copy, Move, Rename or Delete. Which actions appear depends on what you hold. Review the target before confirming any change.",this::tourFileTarget),
                tourControl("Select several items","Hold a filename, then tap files to select or deselect them. Back clears the selection.",this::tourFileTarget),
                tourControl("Open the batch actions","Use Selection options or hold an already-selected item. You can select all, invert or clear the selection. Two files can be compared, and two folders offer a folder comparison.",()->selectionBar.isShown()?selectionBar:tourFileTarget()),
                tourControl("Copy, move and paste","Choose Copy or Move, browse to your destination folder and tap Paste. Moving doesn't finish until you paste. Review any name conflicts before continuing.",()->pasteButton.isShown()?pasteButton:tourFileTarget()),
                tourControl("Preview controls depend on the file","Images can zoom, PDFs have page arrows, and audio/video have playback controls. In a supported preview, use More file actions → Viewer guide for its controls.",this::tourFileTarget),
                tourControl("Try the optional Quick preview menu","Settings → Appearance → Quick preview file menu makes a file hold open a bottom preview when you lift. Turn it off to use the standard two-column menu. Folder holds still show folder actions.",()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic(BuildConfig.SMS_ENABLED?"Apps, contacts & SMS":"Apps & contacts","Find installed apps and use optional device categories.",
                tourControl("Find installed apps","Choose Apps in the category picker. Results show app icons, and tapping an app opens it.",()->category),
                tourControl("Find a contact","Choose Contacts and grant Android access only if you want to search your address book. Tap a result to see contact details.",()->category),
                BuildConfig.SMS_ENABLED
                    ?tourControl("Find a text message","In this edition, choose SMS and allow access if you want to search by sender or message. The guide won't ask for that permission.",()->category)
                    :tourControl("Downloaded APKs","Browse Downloads in Files to find APKs on your storage. These are files, not installed apps.",()->locationsButton)),
            new SpotlightTour.Topic("Anything tools","Open a tool, choose its input, review the output and return to your files.",
                tourControl("Find Anything tools","Open More actions → Anything tools. Open only the tool you need; Back returns to the hub and then to your file view.",()->findViewById(R.id.overflow)),
                tourControl("Know what a tool will change","When a tool offers Open, Import or Add, choose an input and review the selection. When it offers Save copy, check the destination to keep the original unchanged.",()->findViewById(R.id.overflow)),
                tourControl("Find tools that run on this device","The available tools depend on the build and device. A root-only action needs an explicit root grant. Do not run an unfamiliar script.",()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic("Settings, help & updates","Customize the workspace, find help and check for updates.",
                settings,
                tourControl("Move the search bar","Settings → Appearance → Search bar position switches between Top and Bottom. Use it to put Search and sidebar controls closer to your thumb.",()->query),
                tourControl("Make Anything look right","Settings → Appearance controls Theme, Accent color, Wallpaper tint, the launcher icon, Show status and Touch feedback.",()->findViewById(R.id.overflow)),
                tourControl("Keep the viewer clear","Settings → Appearance → Auto-hide controls changes when supported image and video viewers hide their controls. Tap the viewer to bring them back.",()->findViewById(R.id.overflow)),
                tourControl("Add a home-screen widget","Open More actions → Home screen widgets. Choose a shortcut and approve the launcher's request if offered.",()->findViewById(R.id.overflow)),
                tourControl("Get help or report a problem","More actions → Help has Quick start, troubleshooting and bug reporting. Review any diagnostics before sending them.",()->findViewById(R.id.overflow)),
                tourControl("Check for updates","Use More actions → Check for updates to see your installed version and this edition's update link. Anything doesn't download or install updates in the background.",()->findViewById(R.id.overflow)))
        );
        spotlightTour=new SpotlightTour(this,()->{spotlightTour=null;closeTourDrawer();},topics,this::closeTourDrawer,
                find,sidebar,browse,categoryHold,layout,sort,preview,holdFile,map,tabs,settings);
        spotlightTour.start();
    }
    private View tourFileTarget(){
        if(storageMap&&!mapList&&mapView!=null&&mapView.isShown())return mapView;
        if(results!=null&&results.isShown()&&!isDeviceCategory(category.getSelectedItemPosition())){
            android.graphics.Rect visible=new android.graphics.Rect();
            for(int i=0;i<results.getChildCount();i++){
                View row=results.getChildAt(i);
                if(adapter.fileAt(results.getFirstVisiblePosition()+i)!=null&&row.getLocalVisibleRect(visible))
                    return row;
            }
        }
        // No eligible file is visible. Don't present an Apps/Contacts row as a file to hold.
        return null;
    }
    private View tourSettingsTarget(){
        if(storageDrawer==null)showLocations(locationsButton);
        View gear=storageDrawer==null?null:storageDrawer.findViewById(R.id.storage_drawer_settings_button);
        return gear==null?findViewById(R.id.overflow):gear;
    }
    private SpotlightTour.Step tourControl(String title,String description,java.util.function.Supplier<View> target){
        return new SpotlightTour.Step(title,description,()->{closeTourDrawer();return target.get();});
    }
    private SpotlightTour.Step tourSidebar(String title,String description,String label){
        return new SpotlightTour.Step(title,description,()->tourDrawerTarget(label));
    }
    private View tourDrawerTarget(String label){
        if(storageDrawer==null)showLocations(locationsButton);
        return storageDrawer==null?locationsButton:storageDrawer.findAction(label);
    }
    private void closeTourDrawer(){
        StorageDrawer current=storageDrawer;storageDrawer=null;
        if(current!=null)current.dismiss();
    }
    private void updateSearchControls(){
        updateWebSuggestion();
        boolean scoped=folderScope!=null&&!isDeviceCategory(category.getSelectedItemPosition()),hasQuery=query.length()>0;
        boolean back=scoped&&canGoUp();
        boolean visible=back||hasQuery;
        displayFolderOverview();
        folderBar.setVisibility(isFolderView()?View.VISIBLE:View.GONE);
        folderPath.setText(mapSearchResults?(scoped?"Map results · "+displayFolderPath(folderScope):"Map results")
                :displayFolderPath(storageMap?mapScope():folderScope));
        folderUp.setEnabled(back);folderUp.setAlpha(back?1f:.38f);
        folderUp.setVisibility(mapSearchResults&&!back?View.GONE:View.VISIBLE);
        folderUp.setContentDescription(atOverviewVolume()?"Back to storage overview":"Parent folder");
        boolean editable=isFolderView()&&(!mapSearchResults||scoped);
        folderPath.setClickable(editable);folderPath.setFocusable(editable);
        folderPath.setContentDescription(editable?(scoped?"Edit folder path, "+folderScope:"Choose folder"):null);
        folderHistoryButton.setVisibility(editable?View.VISIBLE:View.GONE);
        query.setEnabled(true);mapListButton.setVisibility(isFolderView()?View.VISIBLE:View.GONE);
        updateRefreshControl();
        showMapList(mapList);
        clearSearch.setVisibility(visible?View.VISIBLE:View.GONE);
        query.setPaddingRelative(dp(48),0,dp(webSuggestion.getVisibility()==View.VISIBLE?96:visible?48:6),0);
        String folder=scoped?new File(folderScope).getName():"";
        boolean rootFolder="/".equals(folderScope),internalFolder=scoped&&internalStoragePath().equals(folderScope);
        android.content.res.Configuration viewport=getResources().getConfiguration();
        boolean shortHint=viewport.screenWidthDp>0&&(viewport.screenWidthDp<=340
                ||viewport.screenWidthDp<=380&&viewport.fontScale>=1.2f);
        query.setHint(shortHint?"Search":!scoped?(mapSearchResults?"Search mapped files":"Search")
                :rootFolder?"Search root":internalFolder?"Search internal storage":"Search in "+folder);
        query.setContentDescription(scoped?"Search in "+folderScope:mapSearchResults?"Search mapped files":BuildConfig.SMS_ENABLED?"Search files, apps, contacts and SMS":"Search files, apps and contacts");
        String description=hasQuery?"Clear search":back?"Back to previous folder":"Clear search";
        clearSearch.setContentDescription(description);clearSearch.setTooltipText(scoped?folderScope:description);
        locationsButton.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        locationsButton.setContentDescription("Open sidebar");locationsButton.setTooltipText("Storage and navigation");
    }

    private void updateWebSuggestion(){
        if(webSuggestion==null||query==null)return;
        java.net.URI address=currentWebSuggestion();
        android.content.res.Configuration config=getResources().getConfiguration();
        boolean showWeb=address!=null;
        webSuggestion.setVisibility(showWeb?View.VISIBLE:View.GONE);
        // Keep two 48dp actions inside the field without squeezing out query text on compact phones.
        // Refresh/Stop stays available from More actions while the direct web action is visible.
        refresh.setVisibility(showWeb&&config.screenWidthDp<376?View.GONE:View.VISIBLE);
        if(showWeb){
            webSuggestion.setImageResource(BrowserRules.typedGoogleSearch(address)
                    ?R.drawable.ic_web_search:R.drawable.ic_browser_external);
            String label=webSuggestionLabel(address);
            webSuggestion.setContentDescription(label);
            webSuggestion.setTooltipText(label);
        }
    }
    private java.net.URI currentWebSuggestion(){
        return !isFolderView()&&!hasIncomingSearch()
                ?BrowserRules.homeSuggestion(query.getText().toString()):null;
    }
    private String webSuggestionLabel(java.net.URI address){
        return BrowserRules.typedGoogleSearch(address)?getString(R.string.home_search_google):
                getString(R.string.home_open_domain,address.getHost());
    }
    private String displayFolderPath(String path){
        if(path==null)return "";
        if("/".equals(path))return "Device root";
        String internal=internalStoragePath();
        if(isInside(path,internal))return breadcrumb("Internal storage",path.substring(internal.length()));
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        if(isInside(path,shared))return breadcrumb("Internal storage",path.substring(shared.length()));
        if(cacheRootForLabels!=null&&isInside(path,cacheRootForLabels)){
            if(path.length()<=cacheRootForLabels.length()+1)return "Test files";
            String remainder=path.substring(cacheRootForLabels.length()+1);
            int slash=remainder.indexOf('/');
            return breadcrumb("Test files",slash<0?"":remainder.substring(slash));
        }
        if(path.startsWith("/storage/")){
            int end=path.indexOf('/',"/storage/".length());
            if(end>0)return breadcrumb(path.substring("/storage/".length(),end),path.substring(end));
        }
        return path;
    }
    private static String breadcrumb(String first,String relative){
        return relative.isEmpty()?first:first+relative.replace("/", "  ›  ");
    }
    private void clearSearchOrFolder(){
        if(query.length()>0){clearSearchAndFolder(true,false);return;}
        if(!isDeviceCategory(category.getSelectedItemPosition())&&canGoUp())backFolder();
    }
    private void showClearOptions(){
        if(folderScope==null){clearSearchAndFolder(true,false);return;}
        Menu model=theme.popup(this,clearSearch).getMenu();
        model.add("Clear search").setIcon(R.drawable.ic_search);
        model.add("Clear folder").setIcon(R.drawable.ic_folder);
        model.add("Clear both").setIcon(R.drawable.ic_close);
        showMenu(clearSearch,model,"Clear",label->clearSearchAndFolder(!label.equals("Clear folder"),!label.equals("Clear search")));
    }
    private void clearSearchAndFolder(boolean text,boolean folder){
        clearSelection();if(folder){folderScope=rootHome!=null?rootHome:isFileManager()?internalStoragePath():null;folderHistory.clear();browseRestore=null;}
        if(text&&query.length()>0)query.setText("");else runSearch();
        saveBrowseLocation();
    }
    private void switchStorage(boolean root){if(root==index.isRootEnabled())return;clearResultRows();clearSelection();rootHome=null;overviewVolumeRoot=null;folderHistory.clear();browseRestore=null;
        folderScope=null;index.setRootEnabled(root);adapter.notifyDataSetChanged();if(isFileManager())folderScope=internalStoragePath();
        initialRequested=true;runSearch();saveBrowseLocation();startIndexing(true);}
    private void openFileSettings(){try{startActivity(new Intent(Build.VERSION.SDK_INT>=30?Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION:Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}catch(Exception failure){startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}}
    private void offerFileAccess(){
        if(!inPermissionProbe()||probeIndex==index||isFinishing()||index.isRootEnabled()||FileIndex.hasAccess(this)
                ||prefs.getBoolean("fileAccessIntroShown",false))return;
        prefs.edit().putBoolean("fileAccessIntroShown",true).apply();
        new AlertDialog.Builder(this).setTitle("File access")
                .setMessage("Allow file access to find files and folders on this device.")
                .setPositiveButton("Continue",(dialog,which)->startIndexing()).setNegativeButton("Later",null).show();
    }
    private void startIndexing(){startIndexing(false);}
    private void startIndexing(boolean scopeSwitch){initialRequested=true;
        if(BuildConfig.DEBUG&&probeIndex==index){if(scopeSwitch)index.refreshStorageScope();else index.refresh();return;}
        if(!index.isRootEnabled()&&!FileIndex.hasAccess(this)){indexScopePermission=scopeSwitch;waitingPermission=Build.VERSION.SDK_INT>=30;
        if(Build.VERSION.SDK_INT>=30)openFileSettings();else requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE},10);return;}
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED
                &&!prefs.getBoolean("askedNotifications",false)){
            indexScopePermission=scopeSwitch;prefs.edit().putBoolean("askedNotifications",true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},32);return;
        }
        if(inPermissionProbe()){
            Toast.makeText(this,"Indexing is paused for this automated test session. Reopen Anything normally to build the index.",Toast.LENGTH_LONG).show();
            return;
        }
        Intent request=new Intent(this,IndexService.class);
        if(scopeSwitch)request.setAction(IndexService.STORAGE_SWITCH);
        indexScopePermission=false;
        try{startForegroundService(request);}catch(Exception failure){showError("Could not start indexing: "+failure.getMessage());}}
    private void requestDataAccess(int kind){String permission=kind==10?Manifest.permission.READ_CONTACTS:Manifest.permission.READ_SMS;
        String asked=kind==10?"askedContacts":"askedSms";if(prefs.getBoolean(asked,false)&&!shouldShowRequestPermissionRationale(permission)){
            waitingPermission=true;startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
        }else{prefs.edit().putBoolean(asked,true).apply();requestPermissions(new String[]{permission},kind==10?30:31);}}
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants){super.onRequestPermissionsResult(request,permissions,grants);
        if(request==10||request==32){
            boolean scopeSwitch=indexScopePermission;indexScopePermission=false;
            if(request==32||FileIndex.hasAccess(this))startIndexing(scopeSwitch);
        }else if(request==30||request==31)runSearch();}
    @Override public void onContentChanged(Set<String> paths){thumbnails.revalidate(paths);}
    @Override public void onChanged(FileIndex.State next){if(!index.isCurrentStorage(next))return;boolean changed=state.scanning!=next.scanning;state=next;
        updateRefreshControl();
        if(next.scanning){initialRequested=true;if(!isFolderView())status.setText(next.status.startsWith("Updating")?next.status:"Indexing "+format(next.discoveredItems));}
        if(next.error!=null&&!next.error.isEmpty())showError(next.error);
        boolean entriesChanged=next.entries!=lastEntries;
        if(entriesChanged||changed){lastEntries=next.entries;
            if(!searchRunning&&!isDeviceCategory(category.getSelectedItemPosition())&&(!isFolderView()||entriesChanged)
                    &&!applyingLiveRootDelta())updateFiles();}
        if(next.loaded&&!next.scanning&&!initialRequested){initialRequested=true;checkUpdates();}
        updateEmpty();}
    private void updateRefreshControl(){
        boolean indexing=state.scanning&&(!isFolderView()||mapSearchResults);
        progress.setVisibility(indexing?View.VISIBLE:View.GONE);
        refresh.setImageResource(indexing?R.drawable.ic_stop:R.drawable.ic_refresh);
        refresh.setContentDescription(mapSearchResults?(indexing?"Stop indexing":"Refresh index"):storageMap?"Refresh storage map":isFileManager()?"Refresh folder":indexing?"Stop indexing":"Refresh index");
        refresh.setTooltipText(refresh.getContentDescription());
    }
    private void updateStatusVisibility(){
        if(status==null)return;
        status.setVisibility(prefs.getBoolean("showStatus",true)?View.VISIBLE:View.GONE);
        if(results!=null)updateSection(results.getFirstVisiblePosition());
    }
    private String edgeFileLabel(FileEntry entry,int field,long bytes){
        if(field==1)return entry.path();
        if(field==2)return size(bytes)+" · "+entry.name;
        if(field==3)return (entry.modified>0?DateFormat.getDateTimeInstance().format(new Date(entry.modified)):"Date unknown")+" · "+entry.name;
        if(field==RecentFiles.SORT)return (entry.firstSeen()>0?DateFormat.getDateTimeInstance().format(new Date(entry.firstSeen())):"Added date unknown")+" · "+entry.name;
        return entry.name;
    }
    private boolean gridCanSelect(){
        return (!storageMap||mapList)&&adapter!=null&&!adapter.items.isEmpty()
                &&provisionalSearchKey==null&&!(isFileManager()&&searchRunning&&!refreshResults);
    }
    private void updateSection(int position){
        if(sectionLabel==null||results==null)return;
        boolean canSelect=gridCanSelect(), hasSection=!isFolderView()&&!adapter.items.isEmpty();
        int top=hasSection||status.getVisibility()==View.VISIBLE?dp(24):0;
        resultStrip.setVisibility(top>0?View.VISIBLE:View.GONE);
        sectionLabel.setVisibility(hasSection?View.VISIBLE:View.GONE);
        boolean offerSelection=canSelect&&!selectionMode;
        boolean showGridPill=offerSelection&&activeLayout==3;
        if(gridSelect!=null)gridSelect.setVisibility(offerSelection?View.VISIBLE:View.GONE);
        if(gridModePill!=null)gridModePill.setVisibility(showGridPill?View.VISIBLE:View.GONE);
        if(gridControls!=null)gridControls.setVisibility(offerSelection?View.VISIBLE:View.GONE);
        if(viewMode!=null)viewMode.setVisibility(showGridPill?View.GONE:View.VISIBLE);
        if(hasSection){
            DeviceSearch.Result device=adapter.deviceAt(position);
            String label=device==null?adapter.sections.labelAt(Math.max(0,position-adapter.devices.size())):FileTypes.LABELS[device.domain+8];
            if(!TextUtils.equals(sectionLabel.getText(),label))sectionLabel.setText(label);
        }
        resultTop(results,top);
        resultTop(mapView,top);
        resultTop(skeleton,top);
        resultTop(empty,top);
    }
    private void resultTop(View view,int top){
        if(view!=null&&view.getLayoutParams() instanceof FrameLayout.LayoutParams){
            FrameLayout.LayoutParams layout=(FrameLayout.LayoutParams)view.getLayoutParams();
            if(layout.topMargin!=top){layout.topMargin=top;view.setLayoutParams(layout);}
        }
    }
    private void checkUpdates(){if(!state.loaded||state.scanning||state.lastScanMillis==0
            ||inPermissionProbe()||probeIndex==index||(!index.isRootEnabled()&&!FileIndex.hasAccess(this)))return;
        index.discoverOnOpen(folderScope);
        index.checkChanges();}
    private SearchQuery.Options options(){SearchQuery.Options o=new SearchQuery.Options();o.matchCase=matchCase;o.wholeWord=wholeWord;o.matchPath=matchPath;o.regex=regex;o.tolerateTypos=tolerateTypos;return o;}
    private Comparator<FileEntry> comparator(int field,boolean reverse){Comparator<FileEntry> c;
        Comparator<FileEntry> byName=Comparator.comparing((FileEntry entry)->entry.name,String.CASE_INSENSITIVE_ORDER)
                .thenComparing(FileEntry::comparePath);
        if(field==2||field==3){
            c=Comparator.comparingLong(entry->field==2?entry.size:entry.modified);
            return (reverse?c.reversed():c).thenComparing(byName);
        }
        c=field==1?((Comparator<FileEntry>)FileEntry::comparePathIgnoreCase).thenComparing(FileEntry::comparePath):byName;
        return reverse?c.reversed():c;}
    private void refreshOpenFolder(){
        if(hasWindowFocus()){
            String folder=storageMap&&!mapSearchResults?mapScope():folderScope;
            maintainRootWatch(visibleRootFolder());
            boolean indexed=state.loaded&&state.lastScanMillis>0;
            if(indexed){
                try{fileActions.execute(()->index.probeForegroundChanges(folder));}
                catch(RejectedExecutionException ignored){}
            }
            // A slow direct listing still catches non-Root folders without an index.
            // Never auto-poll a privileged folder that could not arm its scoped watcher.
            if(isFileManager()&&!storageMap&&!searchRunning&&!index.isRootEnabled()&&
                    (!indexed||!index.supportsForegroundCheck(folder))){
                long now=android.os.SystemClock.elapsedRealtime();
                if(now-lastFolderCheck>=UNINDEXED_FOLDER_CHECK_MS){lastFolderCheck=now;updateFiles();}
            }
        }
        ui.postDelayed(folderRefresh,FOREGROUND_CHANGE_CHECK_MS);
    }
    private String visibleRootFolder(){
        if(index==null||!hasWindowFocus()||mapSearchResults||!isFolderView())return null;
        String folder=storageMap?mapScope():folderScope;
        return index.supportsLiveRootFolder(folder)?folder:null;
    }
    private boolean applyingLiveRootDelta(){
        return rootDeltaScope!=null&&isFolderView()&&!mapSearchResults
                &&rootDeltaScope.equals(storageMap?mapScope():folderScope);
    }
    private void cancelRootWatch(){
        CancellationSignal signal=rootWatchCancellation;
        rootWatchCancellation=null;
        rootWatchScope=null;
        rootWatchReady=null;
        if(rootWatchDeadline!=null){ui.removeCallbacks(rootWatchDeadline);rootWatchDeadline=null;}
        if(signal!=null)signal.cancel();
    }
    private void maintainRootWatch(String folder){
        if(!Objects.equals(rootWatchScope,folder)||rootWatchMap!=storageMap)cancelRootWatch();
        if(folder==null||rootWatchCancellation!=null||rootDeltaScope!=null||rootWatches.isShutdown())return;
        if(!Objects.equals(rootWatchVisit,folder)){rootWatchVisit=folder;rootWatchFailedScope=null;}
        if(Objects.equals(rootWatchFailedScope,folder))return;
        if(storageMap&&(searchRunning||!Objects.equals(folder,mapRowsScope)))return;
        List<String> candidates=new ArrayList<>();
        if(storageMap)for(StorageMapData.Tile tile:mapTiles){
            if(tile.entry.directory)candidates.add(tile.entry.path());
            if(candidates.size()>=IndexRootScanner.LIVE_WATCH_LIMIT-1)break;
        }
        final boolean map=storageMap;
        final CancellationSignal request=new CancellationSignal();
        final java.util.concurrent.atomic.AtomicBoolean ready=new java.util.concurrent.atomic.AtomicBoolean();
        rootWatchScope=folder;rootWatchMap=map;rootWatchCancellation=request;rootWatchReady=ready;
        rootWatchDeadline=()->{
            if(rootWatchCancellation!=request)return;
            rootWatchFailedScope=folder;
            cancelRootWatch();
        };
        ui.postDelayed(rootWatchDeadline,34_000);
        try{rootWatches.execute(()->{
            IndexRootScanner.LiveChanges changes=null;
            try{changes=index.watchRootFolder(folder,candidates,request,()->ready.set(true));}
            catch(java.io.IOException|java.util.concurrent.CancellationException|android.os.OperationCanceledException unavailable){/* Existing shallow check remains available. */}
            final IndexRootScanner.LiveChanges result=changes;
            ui.post(()->{
                if(rootWatchCancellation!=request)return;
                rootWatchCancellation=null;
                rootWatchReady=null;
                if(rootWatchDeadline!=null){ui.removeCallbacks(rootWatchDeadline);rootWatchDeadline=null;}
                if(!Objects.equals(folder,visibleRootFolder())||map!=storageMap)return;
                if(result==null){
                    rootWatchFailedScope=folder;
                    return;
                }
                // Rearm on the normal focused cadence. Never call su in a background loop.
                if(!result.changed())return;
                if(result.paths.isEmpty())refreshChangedRootView(folder,map,result);
                else {
                    rootDeltaScope=folder;
                    index.reconcileLiveRootPaths(folder,result).whenComplete((stats,failure)->ui.post(()->{
                        rootDeltaScope=null;
                        if(failure==null&&(result.overflow||stats!=null&&stats.optInt("changedRows")>0))
                            refreshChangedRootView(folder,map,result);
                    }));
                }
            });
        });}catch(RejectedExecutionException busy){cancelRootWatch();}
    }
    private void refreshChangedRootView(String folder,boolean map,IndexRootScanner.LiveChanges identity){
        if(!Objects.equals(folder,visibleRootFolder())||map!=storageMap)return;
        // Root events may not trigger the general (explicit user navigation) scanner.
        runSearch(true,identity);
    }

    private void updateFiles(){runSearch(!searchRunning||refreshResults);}
    private void runSearch(){runSearch(false);}
    private void runSearch(boolean refreshViewport){runSearch(refreshViewport,null);}
    private void runSearch(boolean refreshViewport,IndexRootScanner.LiveChanges liveIdentity){if(query==null||state==null||searches.isShutdown())return;
        boolean map=storageMap,resultMap=mapSearchResults,folderMap=map&&!resultMap,manager=isFileManager()&&!map;
        if((folderMap||manager)&&probeIndex!=index&&!index.isRootEnabled()&&!FileIndex.hasAccess(this)){
            sequence.incrementAndGet();
            if(pending!=null)pending.cancel(true);
            if(deviceCancellation!=null)deviceCancellation.cancel();
            clearResultRows();adapter.notifyDataSetChanged();
            searchRunning=false;refreshResults=false;
            message.setVisibility(View.GONE);
            status.setText(R.string.release_file_access_off);
            updateSearchControls();updateEmpty();return;
        }
        int ticket=sequence.incrementAndGet(),kind=manager||folderMap?0:category.getSelectedItemPosition(),field=manager&&sort==RecentFiles.SORT?3:sort,types=manager||folderMap?0:multiTypes;
        boolean reverse=descending,includeHidden=showHidden;
        boolean incomingName=hasIncomingSearch();
        String input=folderMap?"":incomingName?IncomingFile.literalNameQuery(incomingSearchName):query.getText().toString(),scope=folderMap?mapScope():isDeviceCategory(kind)?null:folderScope,extension=folderMap?null:subtype;
        if(rootWatchCancellation!=null&&((!folderMap&&!manager)||rootWatchMap!=map||!Objects.equals(rootWatchScope,scope)))cancelRootWatch();

        boolean rootMode=index.isRootEnabled(),loadedScope=index.isCurrentStorage(state)&&state.loaded;
        SearchQuery.Options opts=incomingName?new SearchQuery.Options():options();
        List<FileEntry> entries=loadedScope?state.entries:Collections.emptyList();
        boolean fileSearch = !manager && !map && kind < 9;
        boolean homePage=kind==0&&types==0&&scope==null&&extension==null&&input.isEmpty();
        String searchKey = fileSearch&&!incomingName ? new JSONArray().put("scoped-v2").put(rootMode).put(kind).put(types)
                .put(field).put(reverse).put(includeHidden).put(input).put(scope).put(extension)
                .put(opts.matchCase).put(opts.wholeWord).put(opts.matchPath).put(opts.regex).put(opts.tolerateTypos).toString() : null;
        if (provisionalSearchKey != null && !Objects.equals(provisionalSearchKey, searchKey)) {
            clearResultRows();
            adapter.notifyDataSetChanged();
        }
        if(map&&!Objects.equals(mapRowsScope,scope)&&!adapter.items.isEmpty()){
            clearResultRows();adapter.notifyDataSetChanged();
        }
        boolean subtypes=(kind>0&&kind<9&&kind!=2)||(kind==0&&types!=0&&(types&~(1<<2))!=0);
        subtypeButton.setVisibility(subtypes?View.VISIBLE:View.GONE);subtypeButton.setActivated(subtype!=null);subtypeButton.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        subtypeButton.setContentDescription(subtype==null?"File extensions":"File extension: "+(subtype.isEmpty()?"No extension":subtype));
        updateSearchControls();
        if(pending!=null)pending.cancel(true);searches.purge();if(deviceCancellation!=null)deviceCancellation.cancel();
        if (fileSearch && !loadedScope && !selectionMode) {
            searchRunning = false;
            if (searchKey!=null&&provisionalSearchKey == null && (rootMode || probeIndex==index || FileIndex.hasAccess(this))) {
                List<FileEntry> saved = SavedSearchRows.read(prefs, searchKey);
                if (!saved.isEmpty()) {
                    provisionalSearchKey = searchKey;
                    adapter.items = saved;
                    adapter.sections = FileSections.build(saved, field);
                    adapter.notifyDataSetChanged();
                }
            }
            status.setText(provisionalSearchKey == null ? "Loading index…" : "Saved results · loading index…");
            updateEmpty();
            return;
        }
        final CancellationSignal cancellation=new CancellationSignal();deviceCancellation=cancellation;searchRunning=true;refreshResults=refreshViewport;
        List<FileEntry> previousRows=adapter.items;
        if(resultMap)status.setText(loadedScope?"Mapping indexed results…":"Loading index…");
        else if(map)status.setText(mapTotalBytes>0?getString(R.string.home_chk_storage_bytes,size(mapTotalBytes)):getString(R.string.home_chk_storage));
        else if(adapter.items.isEmpty()&&kind<9&&!refreshViewport)status.setText(loadedScope||manager?"Loading results…":"Loading index…");
        mixedDeviceSearch=field!=RecentFiles.SORT&&!manager&&!map&&kind==0&&types==0&&scope==null&&input.trim().length()>=2&&!regex&&!input.contains(":")&&!input.contains("|");
        boolean combined=mixedDeviceSearch;boolean preserveDevices=refreshViewport&&!devicePages.isEmpty();
        List<DeviceSearch.Result> preserved=preserveDevices?adapter.devices:null;
        if(!preserveDevices){devicePages.clear();deviceStarts.clear();deviceStarts.add(null);deviceOffsets.clear();deviceOffsets.add(0L);firstDevicePage=0;deviceNext=null;}
        updateEmpty();
        try{pending=searches.submit(()->{long begin=System.nanoTime();try{
            List<FileEntry> candidates=manager?index.listFolder(scope,cancellation,liveIdentity)
                    :entries;
            boolean reuse=!manager&&!map&&kind==0&&types==0&&extension==null&&scope==null&&field==0&&!reverse&&includeHidden&&input.trim().isEmpty()&&!opts.regex;
            boolean rootOverview=!manager&&!map&&kind==0&&types==0&&extension==null&&"/".equals(scope)
                    &&input.trim().isEmpty()&&!opts.regex;
            RootSearchResult cached=rootSearchResult;
            if(cached!=null&&cached.snapshot.get()!=entries){rootSearchResult=null;cached=null;}
            boolean reuseRoot=rootOverview&&cached!=null&&cached.sort==field&&cached.descending==reverse
                    &&cached.showHidden==includeHidden;
            boolean suppressGenerated=!manager&&scope==null&&!input.toLowerCase(java.util.Locale.ROOT).contains(".thumb");
            List<FileEntry> matchesInOrder=reuseRoot?cached.rows:reuse?withoutGenerated(entries,cancellation):new ArrayList<>();
            long count=matchesInOrder.size();Map<String,Integer> extensionCounts=new HashMap<>();
            List<StorageMapData.Tile> tiles;
            StorageMapData.Analysis analysis;
            int unreadable;
            boolean usedTypoFallback=false;
            if(resultMap){
                SearchQuery matcher=SearchQuery.compile(input,opts);
                String scopePrefix=scope==null?null:scope.endsWith("/")?scope:scope+"/";
                StorageMapData.ResultTiles mapped=new StorageMapData.ResultTiles();
                int mappedCount=0;
                for(int pass=0;pass<(matcher.hasTypoFallback()?2:1)&&mappedCount==0;pass++){
                    boolean fuzzy=pass!=0;
                    int inspected=0;
                    for(int i=0;i<candidates.size();i++){
                        if((i&511)==0)cancellation.throwIfCanceled();
                        FileEntry entry=candidates.get(i);
                        if(!includeHidden&&entry.hidden)continue;
                        if(suppressGenerated&&entry.generatedThumbnail())continue;
                        if(scopePrefix!=null&&!entry.parent.equals(scope)&&!entry.parent.startsWith(scopePrefix))continue;
                        if(!matchesType(entry,kind,types))continue;
                        if(fuzzy){
                            if(!FileSubtypes.matches(entry,extension))continue;
                            if(inspected++==MAX_TYPO_CANDIDATES)break;
                            if(!matcher.matchesTypo(entry))continue;
                        }else if(!matcher.matches(entry))continue;
                        if(subtypes&&!entry.directory){String ext=FileSubtypes.extension(entry);
                            extensionCounts.put(ext,extensionCounts.getOrDefault(ext,0)+1);}
                        if(!fuzzy&&!FileSubtypes.matches(entry,extension))continue;
                        mapped.add(entry);
                        mappedCount++;
                        if(fuzzy&&mappedCount==MAX_TYPO_RESULTS)break;
                    }
                    if(fuzzy&&mappedCount>0)usedTypoFallback=true;
                }
                tiles=mapped.tiles(cancellation::throwIfCanceled);analysis=mapped.analysis();unreadable=0;
                count=tiles.size();
            }else if(folderMap){
                StorageMapData data=new StorageMapData(scope,includeHidden);
                if(previousRows.isEmpty()&&!entries.isEmpty()){
                    StorageMapData saved=new StorageMapData(scope,includeHidden);
                    for(int i=0;i<entries.size();i++){
                        if((i&4095)==0)cancellation.throwIfCanceled();
                        saved.add(entries.get(i));
                    }
                    List<StorageMapData.Tile> initial=saved.tiles();
                    if(!initial.isEmpty()){
                        StorageMapData.Analysis provisional=saved.analysis(true);
                        StorageMapData.Presentation preview=StorageMapData.Presentation.build(initial,false,cancellation::throwIfCanceled);
                        ui.post(()->showIndexedMap(ticket,scope,initial,provisional,preview));
                    }
                }
                unreadable=index.scanMap(scope,includeHidden,cancellation,data,liveIdentity);
                if(index.isRootEnabled())for(int i=0;i<entries.size();i++){
                    if((i&4095)==0)cancellation.throwIfCanceled();
                    data.addIndexedFile(entries.get(i));
                }
                tiles=data.tiles();analysis=data.analysis(false);
                count=tiles.size();
            }else{tiles=Collections.emptyList();analysis=null;unreadable=0;}
            if(kind<9&&!reuse&&!reuseRoot&&!map){SearchQuery matcher=SearchQuery.compile(input,opts);Comparator<FileEntry> cmp=comparator(field,reverse);
                String scopePrefix=scope==null?null:scope.endsWith("/")?scope:scope+"/";
                int passes=!manager&&matcher.hasTypoFallback()?2:1;
                for(int pass=0;pass<passes&&matchesInOrder.isEmpty();pass++){
                    boolean fuzzy=pass!=0;
                    int inspected=0;
                    for(int i=0;i<candidates.size();i++){if((i&511)==0&&(Thread.currentThread().isInterrupted()||sequence.get()!=ticket))return;
                        FileEntry e=candidates.get(i);if(!includeHidden&&e.hidden)continue;
                        if(suppressGenerated&&e.generatedThumbnail())continue;
                        if(!manager&&scopePrefix!=null&&!e.parent.equals(scope)&&!e.parent.startsWith(scopePrefix))continue;
                        if(!rootOverview&&!matchesType(e,kind,types))continue;
                        if(fuzzy){
                            if(!FileSubtypes.matches(e,extension))continue;
                            if(inspected++==MAX_TYPO_CANDIDATES)break;
                            if(!matcher.matchesTypo(e))continue;
                        }else if(!rootOverview&&!matcher.matches(e))continue;
                        if(subtypes&&!e.directory){String ext=FileSubtypes.extension(e);extensionCounts.put(ext,extensionCounts.getOrDefault(ext,0)+1);}
                        if(!fuzzy&&!FileSubtypes.matches(e,extension))continue;
                        count++;matchesInOrder.add(e);
                        if(fuzzy&&matchesInOrder.size()==MAX_TYPO_RESULTS)break;
                    }
                    if(fuzzy&&!matchesInOrder.isEmpty())usedTypoFallback=true;
                }
                if(manager)matchesInOrder.sort(Comparator.comparing((FileEntry entry)->!entry.directory).thenComparing(cmp));
                else if(field!=0){
                    Comparator<FileEntry> cancellable=(left,right)->{
                        if(sequence.get()!=ticket)throw new CancellationException();
                        return cmp.compare(left,right);
                    };
                    if(field==RecentFiles.SORT){
                        matchesInOrder=RecentFiles.order(matchesInOrder,reverse,cancellation::throwIfCanceled);
                    }else if(matchesInOrder.size()>=65_536&&(field==2||field==3)){
                        matchesInOrder=MetadataOrder.sort(matchesInOrder,field==3,reverse,()->{
                            if(sequence.get()!=ticket)throw new CancellationException();
                        });
                    }else if(rootOverview&&matchesInOrder.size()>=65_536){
                        FileEntry[] ordered=matchesInOrder.toArray(new FileEntry[0]);
                        Arrays.parallelSort(ordered,cancellable);
                        matchesInOrder=Arrays.asList(ordered);
                    }else matchesInOrder.sort(cancellable);
                }else if(reverse)Collections.reverse(matchesInOrder);}
            StorageMapData.Presentation presentation=map
                    ? StorageMapData.Presentation.build(tiles,resultMap,cancellation::throwIfCanceled):null;
            List<FileEntry> found=map?presentation.rows:matchesInOrder;
            FileSections sections=manager||map?FileSections.EMPTY:reuseRoot?cached.sections:FileSections.build(found,field);
            if(rootOverview&&!reuseRoot&&!entries.isEmpty()&&sequence.get()==ticket){
                rootSearchResult=new RootSearchResult(entries,field,reverse,includeHidden,found,sections);
            }
            List<DeviceSearch.Result> devices=Collections.emptyList();DeviceSearch.Page fetched=null;
            if(preserved!=null)devices=preserved;
            else if(kind>=9||combined){fetched=deviceSearch.page(input,kind>=9?kind-8:DeviceSearch.ALL,null,cancellation);devices=fetched.results;}
            final List<FileSubtypes.Choice> subtypeChoices=FileSubtypes.sorted(extensionCounts);
            boolean sameRows=refreshViewport&&!map&&sameResults(previousRows,found);
            final boolean similarNames=usedTypoFallback;
            final long matches=count,elapsed=(System.nanoTime()-begin)/1000000;final List<DeviceSearch.Result> deviceResults=devices;final DeviceSearch.Page firstPage=fetched;
            ui.post(()->{if(sequence.get()!=ticket||isDestroyed()||rootMode!=index.isRootEnabled())return;searchRunning=false;
                Bundle restore=browseRestore;
                if(restore==null&&refreshViewport&&results.getChildCount()>0){
                    Bundle visible=browseLocation();
                    if(selectionMode||visible.getInt("position")!=0||visible.getInt("top")<0)restore=visible;
                }
                boolean changed=provisionalSearchKey!=null||!sameRows||adapter.devices!=deviceResults;
                provisionalSearchKey = null;
                if(changed)retainSelection(found);
                adapter.items=found;adapter.devices=deviceResults;adapter.sections=sections;
                if(changed){
                    if(map)showMapTiles(scope,tiles,analysis,presentation);
                    else {mapSizes=Collections.emptyMap();mapTotalBytes=0;}
                }
                availableSubtypes=subtypeChoices;
                if(firstPage!=null){devicePages.add(firstPage);deviceNext=firstPage.next;if(deviceNext!=null){deviceStarts.add(deviceNext);deviceOffsets.add((long)firstPage.results.size());}}
                totalFileMatches=map?adapter.items.size():matches;lastSearchMillis=elapsed;typoResults=similarNames;
                if(changed){adapter.notifyDataSetChanged();
                    if(restore!=null){if(state.loaded||manager||map){restoreBrowsePosition(restore);browseRestore=null;}}
                    else results.setSelection(0);
                }
                if(map&&unreadable>0)showError(StorageMapView.coverageNotice(this,unreadable,!tiles.isEmpty()));
                else if(manager||map||state.error==null||state.error.isEmpty())message.setVisibility(View.GONE);
                if(manager&&!refreshViewport){
                    List<String> recent=stored("folderRecents");
                    if(recent.isEmpty()||!scope.equals(recent.get(0)))addQuery("folderRecents",scope);
                }
                if(map){
                    updateMapStatus();
                }else if(manager||!state.scanning){
                    status.setText(searchStatus(resultCount(matches+deviceResults.size(),deviceNext!=null),similarNames));
                }
                updateSelection();updateEmpty();displayFolderOverview();
                if (searchKey!=null && !similarNames && state.loaded && state.entries == entries && state.error.isEmpty()) {
                    List<FileEntry> page = new ArrayList<>(found.subList(0, Math.min(found.size(), SavedSearchRows.MAX_ROWS)));
                    if(saveSearchRows!=null)ui.removeCallbacks(saveSearchRows);
                    saveSearchRows = () -> {
                        saveSearchRows=null;
                        SavedSearchRows.write(prefs, searchKey, page,homePage);
                    };
                    if(homePage)saveSearchRows.run();
                    else ui.postDelayed(saveSearchRows, 500);
                }
                if(!reportedFullyDrawn&&(state.loaded||kind>=9)){reportedFullyDrawn=true;reportFullyDrawn();}
                if(kind<9&&index.isCurrentStorage(state)&&state.loaded&&state.entries!=entries&&!applyingLiveRootDelta())runSearch(true,liveIdentity);});
        }catch(android.os.OperationCanceledException|java.util.concurrent.CancellationException ignored){}catch(Exception failure){ui.post(()->{if(sequence.get()!=ticket||isDestroyed()||rootMode!=index.isRootEnabled())return;searchRunning=false;
            if(!refreshViewport){clearResultRows();adapter.notifyDataSetChanged();}
            showError(failure.getMessage());status.setText(manager||folderMap?"Folder unavailable":"Search unavailable");updateEmpty();});}});
        }catch(RejectedExecutionException busy){searchRunning=false;}}
    private void clearResultRows(){
        provisionalSearchKey = null;
        adapter.items=Collections.emptyList();adapter.devices=Collections.emptyList();
        adapter.sections=FileSections.EMPTY;totalFileMatches=0;typoResults=false;
        mapView.clear();
        mapRowsScope=null;
        mapTiles=Collections.emptyList();orderedMapTiles=Collections.emptyList();
        mapFilterRevision++;if(pendingMapFilter!=null)pendingMapFilter.cancel(true);
        if(pendingMapOrder!=null)pendingMapOrder.cancel(true);
        mapSizes=Collections.emptyMap();mapTotalBytes=0;mapFolderCount=0;
        mapAnalysis=new StorageMapData.Analysis(new StorageMapData.Scale(0,0),null,false);
    }
    private void showIndexedMap(int ticket,String scope,List<StorageMapData.Tile> tiles,StorageMapData.Analysis analysis,
            StorageMapData.Presentation presentation){
        if(sequence.get()!=ticket||isDestroyed()||!adapter.items.isEmpty())return;
        adapter.items=presentation.rows;adapter.sections=FileSections.EMPTY;totalFileMatches=presentation.rows.size();
        showMapTiles(scope,tiles,analysis,presentation);adapter.notifyDataSetChanged();
        status.setText(getString(R.string.home_chk_storage_bytes,size(mapTotalBytes)));
        updateSelection();updateEmpty();
    }
    private void showMapTiles(String scope,List<StorageMapData.Tile> tiles,StorageMapData.Analysis analysis,
            StorageMapData.Presentation presentation){
        mapRowsScope=scope;
        if(mapSearchResults){selected=null;mapPreview=null;}
        mapAnalysis=analysis;
        mapTiles=tiles;
        mapSizes=presentation.folderSizes;
        mapTotalBytes=presentation.totalBytes;
        mapFolderCount=presentation.folderCount;
        orderMap(false);
    }
    private long mapBytesOrEntrySize(FileEntry entry){
        Long bytes=mapBytes(entry);
        return bytes==null?entry.size:bytes;
    }
    private Long mapBytes(FileEntry entry){
        if(!mapSearchResults)return mapSizes.get(entry.path());
        return entry.directory?(long)StorageMapData.UNKNOWN:entry.size;
    }
    private void orderMap(boolean fromTop){
        List<StorageMapData.Tile> source=mapTiles;
        if(pendingMapOrder!=null)pendingMapOrder.cancel(true);
        mapOrders.purge();
        int field=mapSort;boolean reverse=mapDescending;
        if(source.isEmpty()||field==2&&reverse){applyMapOrder(source,fromTop);return;}
        Runnable sortTiles=()->{
            List<StorageMapData.Tile> ordered=new ArrayList<>(source);
            Comparator<StorageMapData.Tile> order=StorageMapData.order(field,reverse);
            ordered.sort((a,b)->{
                if(Thread.currentThread().isInterrupted())throw new CancellationException();
                return order.compare(a,b);
            });
            if(Looper.myLooper()==Looper.getMainLooper())applyMapOrder(ordered,fromTop);
            else ui.post(()->{
                if(storageMap&&!isDestroyed()&&source==mapTiles&&field==mapSort&&reverse==mapDescending)applyMapOrder(ordered,fromTop);
            });
        };
        if(source.size()<4096)sortTiles.run();else pendingMapOrder=mapOrders.submit(sortTiles);
    }
    private void applyMapOrder(List<StorageMapData.Tile> ordered,boolean fromTop){
        orderedMapTiles=ordered;
        final int revision=++mapFilterRevision;
        if(pendingMapFilter!=null)pendingMapFilter.cancel(true);
        mapFilter.purge();
        String term=mapSearchResults?"":query.getText().toString().trim(); SearchQuery.Options criteria=options();
        Runnable filter=()->{
            SearchQuery matcher=term.isEmpty()?null:SearchQuery.compile(term,criteria);
            List<StorageMapData.Tile> visible=matcher==null?ordered:new ArrayList<>();
            if(matcher!=null)for(StorageMapData.Tile tile:ordered){
                if(Thread.currentThread().isInterrupted())return;
                if(matcher.matches(tile.entry))visible.add(tile);
            }
            List<FileEntry> rows=StorageMapData.rowsOf(visible);
            Runnable render=()->{
                if(!storageMap||isDestroyed()||revision!=mapFilterRevision)return;
                retainSelection(rows);adapter.items=rows;totalFileMatches=rows.size();
                displayMapOrder(mapRowsScope,visible,fromTop);adapter.notifyDataSetChanged();
                if(fromTop){mapView.setSelectionFromTop(0,0);results.setSelection(0);}
                updateMapStatus();displayFolderOverview();updateSelection();updateEmpty();
            };
            if(Looper.myLooper()==Looper.getMainLooper())render.run();else ui.post(render);
        };
        if(ordered.size()<=1024)filter.run();else if(!mapFilter.isShutdown())pendingMapFilter=mapFilter.submit(filter);
    }
    private void updateMapStatus(){
        int shown=adapter.items.size(),total=mapTiles.size();
        if(mapSearchResults){
            String matches=getResources().getQuantityString(R.plurals.home_count_indexed_matches,shown,homeNumber(shown));
            status.setText(searchStatus(matches,typoResults));
            return;
        }
        status.setText(shown==total?getResources().getQuantityString(R.plurals.home_count_map_items,total,homeNumber(total))
                :getResources().getQuantityString(R.plurals.home_count_map_visible,total,homeNumber(shown),homeNumber(total)));
    }
    private void displayMapOrder(String scope,List<StorageMapData.Tile> tiles,boolean fromTop){
        mapView.show(scope,tiles,mapAnalysis.scale,fromTop,e->{if(selectionMode)toggle(e,mapView);else open(e);},
                (children,e)->{
                    if(selectionMode)return false;
                    prepareFilePreview(e,children);
                    return true;
                },
                (anchor,e)->{longPressConsumed=false;boolean inspect=selectionMode;handleFileHold(e,anchor);return inspect;},
                e->{mapPreview=e;updateMapDetails();});
    }
    private static boolean sameResults(List<FileEntry> previous,List<FileEntry> next){
        if(previous==next)return true;
        if(previous.size()!=next.size())return false;
        for(int i=0;i<previous.size();i++){
            FileEntry a=previous.get(i),b=next.get(i);
            if(a!=b&&(a.size!=b.size||a.modified!=b.modified||a.firstSeen()!=b.firstSeen()||a.discoverySequence()!=b.discoverySequence()||a.directory!=b.directory||a.comparePath(b)!=0))return false;
        }
        return true;
    }
    private static List<FileEntry> withoutGenerated(List<FileEntry> rows,CancellationSignal cancel){
        ArrayList<FileEntry> visible=null;
        for(int i=0;i<rows.size();i++){
            if((i&1023)==0)cancel.throwIfCanceled();
            FileEntry entry=rows.get(i);
            if(entry.generatedThumbnail()){
                if(visible==null){
                    visible=new ArrayList<>(rows.size());
                    for(int j=0;j<i;j++)visible.add(rows.get(j));
                }
            }else if(visible!=null)visible.add(entry);
        }
        return visible==null?rows:visible;
    }
    private void retainSelection(List<FileEntry> next){
        if(!selectionMode||adapter.items==next||!allSelected&&selection.isEmpty())return;
        if(next.isEmpty()){
            if(state.loaded||!adapter.items.isEmpty())clearSelection();
            return;
        }
        Set<String> previous=new HashSet<>();
        if(allSelected)for(FileEntry entry:adapter.items)previous.add(entry.path());
        Set<String> stillMarked=new HashSet<>();
        for(FileEntry entry:next)
            if(selection.contains(entry.path())||(allSelected&&!previous.contains(entry.path())))stillMarked.add(entry.path());
        selection.clear();selection.addAll(stillMarked);
    }
    private void loadDevicePage(boolean backwards){
        if(searchRunning||searches.isShutdown())return;
        int pageIndex=backwards?firstDevicePage-1:firstDevicePage+devicePages.size();
        if(pageIndex<0||(!backwards&&deviceNext==null))return;
        String cursor=backwards?deviceStarts.get(pageIndex):deviceNext;
        int ticket=sequence.incrementAndGet(),kind=category.getSelectedItemPosition();String input=query.getText().toString();
        CancellationSignal signal=new CancellationSignal();deviceCancellation=signal;searchRunning=true;
        try{pending=searches.submit(()->{try{DeviceSearch.Page page=deviceSearch.page(input,kind>=9?kind-8:DeviceSearch.ALL,cursor,signal);
            ui.post(()->{if(isDestroyed()||sequence.get()!=ticket)return;
                int first=results.getFirstVisiblePosition(),top=results.getChildCount()==0?0:results.getChildAt(0).getTop(),shift=0;
                restoringDeviceScroll=true;
                if(backwards){devicePages.add(0,page);firstDevicePage--;shift=page.results.size();
                    if(devicePages.size()>20)devicePages.remove(devicePages.size()-1);}
                else{devicePages.add(page);if(devicePages.size()>20){shift=-devicePages.remove(0).results.size();firstDevicePage++;}}
                int following=pageIndex+1;
                if(page.next!=null){while(deviceStarts.size()<=following){deviceStarts.add(null);deviceOffsets.add(0L);}deviceStarts.set(following,page.next);deviceOffsets.set(following,deviceOffsets.get(pageIndex)+page.results.size());}
                deviceNext=devicePages.get(devicePages.size()-1).next;
                ArrayList<DeviceSearch.Result> rows=new ArrayList<>();for(DeviceSearch.Page part:devicePages)rows.addAll(part.results);
                adapter.devices=rows;adapter.notifyDataSetChanged();
                if(results instanceof ListView)((ListView)results).setSelectionFromTop(Math.max(0,first+shift),top);else results.setSelection(Math.max(0,first+shift));
                searchRunning=false;long offset=deviceOffsets.get(firstDevicePage);status.setText(searchStatus(resultCount(totalFileMatches+offset+rows.size(),deviceNext!=null),typoResults));
                ui.post(()->{restoringDeviceScroll=false;});updateEmpty();});
            }catch(android.os.OperationCanceledException ignored){}catch(Exception failure){ui.post(()->{if(isDestroyed()||sequence.get()!=ticket)return;searchRunning=false;showError(failure.getMessage());});}});
        }catch(RejectedExecutionException busy){searchRunning=false;}
    }
    private void updateEmpty(){if(empty==null)return;updateSection(results.getFirstVisiblePosition());boolean noResults=adapter.getCount()==0;int categoryPosition=category.getSelectedItemPosition();
        boolean waiting=(isFileManager()&&!storageMap&&searchRunning&&!refreshResults)
                // A settled empty result is content too. Background freshness checks
                // must not replace it with a skeleton on every index notification.
                ||(noResults&&(searchRunning&&!refreshResults||categoryPosition<9&&(!storageMap||mapSearchResults)&&(!state.loaded||state.scanning)));
        boolean hideFolderContent=isFolderView()&&(waiting||noResults);
        results.setVisibility(storageMap&&!mapList?View.GONE:hideFolderContent?View.INVISIBLE:View.VISIBLE);
        mapView.setVisibility(!storageMap||mapList?View.GONE:hideFolderContent?View.INVISIBLE:View.VISIBLE);
        boolean coldLoading=noResults&&state.loaded&&state.lastScanMillis==0&&state.scanning;
        skeleton.setStyle(coldLoading?LoadingSkeleton.BRAND:activeLayout==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);
        skeleton.setVisibility(waiting?View.VISIBLE:View.GONE);empty.setVisibility(noResults&&!waiting?View.VISIBLE:View.GONE);emptyAction.setVisibility(View.GONE);if(!noResults)return;
        int c=category.getSelectedItemPosition();
        if(isFolderView()&&!mapSearchResults){
            if(probeIndex!=index&&!index.isRootEnabled()&&!FileIndex.hasAccess(this)){
                emptyText.setText(storageMap?"Allow access to map storage":"Allow access to browse files");
                emptyAction.setText(R.string.ui_allow_file_access);emptyAction.setVisibility(View.VISIBLE);
            }else emptyText.setText(query.length()==0?"Folder is empty":"No matches in this folder");
        }
        else if(c==10&&!DeviceSearch.hasContacts(this)){emptyText.setText(R.string.ui_search_contacts_by_name_or_number);emptyAction.setText(R.string.ui_allow_contacts);emptyAction.setVisibility(View.VISIBLE);}
        else if(c==11&&!DeviceSearch.hasSms(this)){emptyText.setText(R.string.ui_search_sms_by_sender_or_message);emptyAction.setText(R.string.ui_allow_sms);emptyAction.setVisibility(View.VISIBLE);}
        else if(c>=9)emptyText.setText(searchRunning?"Searching":"No results");
        else if(!state.loaded)emptyText.setText(R.string.ui_loading_index);else if(state.scanning)emptyText.setText(R.string.ui_building_file_index);
        else if(state.entries.isEmpty()){emptyText.setText(state.error!=null&&!state.error.isEmpty()?state.error:getString(R.string.ui_no_files_indexed));emptyAction.setText(index.isRootEnabled()||FileIndex.hasAccess(this)?"Build index":"Allow file access");emptyAction.setVisibility(View.VISIBLE);}
        else emptyText.setText(R.string.ui_no_results);}
    private boolean isSelected(FileEntry e){return allSelected!=selection.contains(e.path());}
    private int gridTilePixels(){int width=results==null?getResources().getDisplayMetrics().widthPixels:results.getWidth();
        if(width<=0)width=getResources().getDisplayMetrics().widthPixels;
        int available=Math.max(dp(72),width-dp(16)),columns=Math.max(1,(available+dp(6))/(dp(gridWidth)+dp(6)));
        return Math.max(dp(64),(available-dp(6)*(columns-1))/columns);}
    private void initResultPinch(){resultPinch=new android.view.ScaleGestureDetector(this,new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener(){
        @Override public boolean onScaleBegin(android.view.ScaleGestureDetector detector){pinchScale=1;return pinchArmed;}
        @Override public boolean onScale(android.view.ScaleGestureDetector detector){
            pinchScale*=detector.getScaleFactor();if(pinchScale>1.20f||pinchScale<.83f){changeDensity(pinchScale>1?1:-1,detector.getFocusX()+screenOffsetX,detector.getFocusY()+screenOffsetY);pinchScale=1;}return true;}
    });resultPinch.setQuickScaleEnabled(false);}
    private void changeDensity(int direction,float x,float y){if(results==null||adapter.getCount()==0)return;
        int[] screen=new int[2];results.getLocationOnScreen(screen);
        int anchor=results.pointToPosition((int)(x-screen[0]),(int)(y-screen[1]));if(anchor<0)anchor=results.getFirstVisiblePosition();
        View child=results.getChildAt(anchor-results.getFirstVisiblePosition());int top=child==null?0:child.getTop();
        int[] widths={72,96,128,180,240};int level=activeLayout==2?0:activeLayout==1?1:2;
        if(activeLayout==3){int distance=Integer.MAX_VALUE;for(int i=0;i<widths.length;i++){int delta=Math.abs(widths[i]-gridWidth);if(delta<distance){distance=delta;level=i+2;}}}
        int next=Math.max(0,Math.min(6,level+direction));if(next==level)return;
        layoutMode=next==0?2:next==1?1:3;if(next>=2)gridWidth=widths[next-2];
        prefs.edit().putInt("view",layoutMode).putInt("gridWidth",gridWidth).apply();activeLayout=-1;replaceResults();
        int position=Math.max(0,Math.min(anchor,adapter.getCount()-1));
        // GridView inherits AbsListView's touch-mode LAYOUT_SPECIFIC with selection -1.
        // At one column that becomes an invalid row; only ListView supports this offset restore.
        if(results instanceof ListView)((ListView)results).setSelectionFromTop(position,top);
        else results.setSelection(position);haptic(results);
    }
    private boolean handleDrawerGesture(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN)drawerSwipeHandled=false;
        else if(drawerSwipeHandled){
            if(action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP)drawerSwipeHandled=false;
            return true;
        }
        if(locationsButton==null||storageDrawer!=null||selectionMode||spotlightTour!=null
                ||navigationMenu!=null||(activeSheet!=null&&activeSheet.isShowing())||pinchingResults){
            drawerSwipe=false;return false;
        }
        View decor=getWindow().getDecorView();
        boolean rtl=decor.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
        float density=getResources().getDisplayMetrics().density;
        switch(action){
            case MotionEvent.ACTION_DOWN:
                drawerStartX=event.getX();drawerStartY=event.getY();
                float edge=rtl?decor.getWidth()-drawerStartX:drawerStartX;
                int system=0;
                if(Build.VERSION.SDK_INT>=29&&decor.getRootWindowInsets()!=null){
                    android.graphics.Insets insets=decor.getRootWindowInsets().getSystemGestureInsets();
                    system=rtl?insets.right:insets.left;
                }
                android.view.accessibility.AccessibilityManager access=
                        getSystemService(android.view.accessibility.AccessibilityManager.class);
                // Leave canvas panning and touch exploration alone. The sidebar button stays available.
                boolean onMap=false;
                if(storageMap&&!mapList&&mapView!=null){
                    android.graphics.Rect mapBounds=new android.graphics.Rect();
                    onMap=mapView.getGlobalVisibleRect(mapBounds)
                            &&mapBounds.contains((int)event.getRawX(),(int)event.getRawY());
                }
                drawerSwipe=(access==null||!access.isTouchExplorationEnabled())&&!onMap
                        &&DrawerSwipe.canStart(edge/density,system/density);
                return false;
            case MotionEvent.ACTION_MOVE:
                if(!drawerSwipe)return false;
                float dx=(event.getX()-drawerStartX)*(rtl?-1:1),dy=event.getY()-drawerStartY;
                int outcome=DrawerSwipe.classify(dx/density,dy/density);
                if(outcome==DrawerSwipe.REJECT)drawerSwipe=false;
                if(outcome==DrawerSwipe.OPEN){
                    drawerSwipe=false;drawerSwipeHandled=true;
                    pullRefreshArmed=pinchArmed=false;
                    MotionEvent cancel=MotionEvent.obtain(event);cancel.setAction(MotionEvent.ACTION_CANCEL);
                    try{super.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
                    haptic(locationsButton);
                    showLocations(locationsButton);return true;
                }
                return false;
            case MotionEvent.ACTION_UP:case MotionEvent.ACTION_CANCEL:case MotionEvent.ACTION_POINTER_DOWN:
                drawerSwipe=false;return false;
            default:return false;
        }
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(drawerSwipeHandled&&action!=MotionEvent.ACTION_DOWN)return handleDrawerGesture(event);
        if(itemActions!=null&&itemActions.dispatch(event,super::dispatchTouchEvent)){
            pullRefreshArmed=pinchArmed=pinchingResults=drawerSwipe=false;return true;
        }
        if(handleDrawerGesture(event))return true;
        if(action==MotionEvent.ACTION_DOWN){
            View content=empty!=null&&empty.getVisibility()==View.VISIBLE?empty:storageMap&&!mapList?mapView:results;
            android.graphics.Rect bounds=new android.graphics.Rect();
            pullRefreshArmed=content!=null&&content.getVisibility()==View.VISIBLE
                    &&content.getGlobalVisibleRect(bounds)&&bounds.contains((int)event.getRawX(),(int)event.getRawY())
                    &&event.getRawX()<bounds.right-dp(24)&&!content.canScrollVertically(-1)&&!selectionMode&&refresh.isEnabled();
            pullStartX=event.getRawX();
            pullStartY=event.getRawY();
        }else if(action==MotionEvent.ACTION_POINTER_DOWN||action==MotionEvent.ACTION_CANCEL){
            pullRefreshArmed=false;
        }else if(pullRefreshArmed&&action==MotionEvent.ACTION_MOVE){
            float distance=event.getRawY()-pullStartY;
            float sideways=Math.abs(event.getRawX()-pullStartX);
            if(distance< -dp(12)||sideways>Math.max(dp(24),distance))pullRefreshArmed=false;
        }else if(action==MotionEvent.ACTION_UP){
            boolean pulled=pullRefreshArmed&&!longPressConsumed&&!selectionMode
                    &&event.getRawY()-pullStartY>=dp(72)
                    &&event.getRawY()-pullStartY>Math.abs(event.getRawX()-pullStartX)*2;
            pullRefreshArmed=false;
            if(pulled){
                MotionEvent cancel=MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                super.dispatchTouchEvent(cancel);
                cancel.recycle();
                // A pull is a check for changes. The toolbar retains explicit index controls.
                haptic(refresh);
                int kind=category.getSelectedItemPosition();
                if(isDeviceCategory(kind)){refreshPulse.showPulse();deviceSearch.invalidateApps();runSearch(true);}
                if(isFolderView()&&!mapSearchResults){
                    refreshPulse.showPulse();
                    runSearch(true);
                    index.discoverOnOpen(storageMap?mapScope():folderScope);
                }else if(state.lastScanMillis>0){
                    refreshPulse.showPulse();
                    index.discoverOnOpen(folderScope);
                    index.checkChangesNow();
                }else if(!state.scanning){
                    status.setText(R.string.ui_build_the_index_to_search_this_storage);
                }
                return true;
            }
        }
        if(action==MotionEvent.ACTION_DOWN){longPressConsumed=false;pinchingResults=false;pinchArmed=false;
            if(results!=null){android.graphics.Rect bounds=new android.graphics.Rect();results.getGlobalVisibleRect(bounds);
                pinchArmed=!storageMap&&bounds.contains((int)event.getRawX(),(int)event.getRawY())&&!isDeviceCategory(category.getSelectedItemPosition());}}
        if(pinchArmed&&resultPinch!=null){
            screenOffsetX=event.getRawX()-event.getX();screenOffsetY=event.getRawY()-event.getY();
            if(event.getPointerCount()>1&&!pinchingResults){pinchingResults=true;
                MotionEvent cancel=MotionEvent.obtain(event);cancel.setAction(MotionEvent.ACTION_CANCEL);super.dispatchTouchEvent(cancel);cancel.recycle();}
            resultPinch.onTouchEvent(event);
            if(pinchingResults){if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){pinchingResults=false;pinchArmed=false;}return true;}
        }
        return super.dispatchTouchEvent(event);
    }

    private void handleFileHold(FileEntry entry, View anchor) {
        if(selectionMode&&isSelected(entry)){
            longPressConsumed=true;
            haptic(anchor);
            selectionMenu(anchor);
            return;
        }
        if(selectionMode){beginSelection(entry,anchor);return;}
        longPressConsumed=true;
        if(navigationMenu!=null)navigationMenu.dismiss();
        View source=anchor.getParent() instanceof LinearLayout&&((LinearLayout)anchor.getParent()).getTag() instanceof Holder
                ?(View)anchor.getParent():anchor;
        itemActions.begin(fileTarget(source,entry));
    }
    private FileHoldActions.Target fileTargetAt(float x,float y){
        if(storageMap&&!mapList)return mapView.fileTargetAt(x,y,this::fileTarget);
        if(results==null)return null;
        int position=FileHoldActions.position(results,x,y,itemScreen,itemVisible);
        if(position==AbsListView.INVALID_POSITION)return null;
        FileEntry entry=adapter.fileAt(position);
        View row=results.getChildAt(position-results.getFirstVisiblePosition());
        return row!=null&&entry!=null?fileTarget(row,entry):null;
    }
    private FileHoldActions.Target fileTarget(View anchor,FileEntry entry){
        FileHoldActions.Target target=new FileHoldActions.Target(anchor,entry,false,true,action->{
            switch(action){
                case "Open":open(entry);break;
                case ConnectedToolRoutes.PDF:case ConnectedToolRoutes.STUDY:
                    if(provisionalSearchKey!=null){toast("Wait for current search results.");break;}
                    submitFileAction(()->{
                        Intent review=ConnectedToolRoutes.prepare(getApplicationContext(),entry,action);
                        ui.post(()->{if(!isDestroyed()&&!isFinishing())startActivity(review);});
                    });
                    break;
                case "Share":prepareFileAction(entry,true,false);break;
                case "Open with":prepareFileAction(entry,false,true);break;
                case "Copy":case "Move":saveItemClipboard(entry,"Move".equals(action));break;
                case "Properties":properties(entry);break;
                case "Copy path":copyPath(entry.path());break;
                case "Select items":longPressConsumed=false;beginSelection(entry,anchor);break;
                case "Rename":if(provisionalSearchKey==null)
                    activeSheet=FileRename.show(this,Collections.singletonList(entry),index.isRootEnabled(),fileActions,()->{});
                    else toast("Wait for the index before renaming");break;
                case "Delete":if(provisionalSearchKey==null)
                    activeSheet=FileDeletion.confirm(this,Collections.singletonList(entry),index.isRootEnabled(),fileActions,()->{});
                    else toast("Wait for the index before deleting");break;
            }
        });
        if(!storageMap)target.withEdgeScroll(results);
        if(storageMap&&!mapList){
            List<StorageMapData.Tile> shown=mapView.previewTiles();
            target.withPreviewOrder(shown.size(),i->shown.get(i).entry,e->fileTarget(anchor,e));
        }else{
            List<FileEntry> shown=adapter.items;
            target.withPreviewOrder(shown.size(),shown::get,e->fileTarget(anchor,e));
        }
        String destination=entry.parent;
        if(!entry.directory&&destination!=null&&destination.startsWith("/")&&!"/".equals(destination)
                &&pasteButton!=null&&pasteButton.getVisibility()==View.VISIBLE){
            target.withQuickPaste(destination,()->{
                if(isFinishing()||isDestroyed())return;
                activeSheet=QuickPasteConfirmation.show(this,destination,index::isRootEnabled,
                        ()->haptic(results),this::showError);
            });
        }
        return target;
    }
    private void saveItemClipboard(FileEntry entry, boolean move) {
        if(provisionalSearchKey!=null){toast("Wait for the index before copying or moving files");return;}
        boolean root=index.isRootEnabled();
        submitFileAction(()->{
            FileClipboard.save(getApplicationContext(),Collections.singletonList(entry),move,root);
            ui.post(()->{if(isDestroyed())return;updateClipboard();
                toast(move?"Choose a destination to move":"Choose a destination to paste");});
        });
    }
    private void beginSelection(FileEntry entry,View source){if(longPressConsumed)return;
        if(provisionalSearchKey!=null){toast("Wait for the index before selecting files");return;}
        longPressConsumed=true;enterSelection();
        if(!isSelected(entry)){if(allSelected)selection.remove(entry.path());else selection.add(entry.path());}selected=entry;haptic(source);updateSelection();adapter.notifyDataSetChanged();}
    private void startGridSelection(View source){
        if(selectionMode||!gridCanSelect())return;
        longPressConsumed=false;
        enterSelection();haptic(source);updateSelection();adapter.notifyDataSetChanged();
        results.announceForAccessibility("Tap files to select them");
    }
    private void enterSelection(){selectionMode=true;query.dismissDropDown();query.clearFocus();
        getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        if(results.isShown())results.requestFocus();}
    private long selectionSize(){return allSelected?Math.max(0,totalFileMatches-selection.size()):selection.size();}
    private void toggle(FileEntry entry,View source){enterSelection();if(!selection.remove(entry.path()))selection.add(entry.path());selected=entry;haptic(source);updateSelection();adapter.notifyDataSetChanged();}
    private void clearSelection(){selectionMode=false;allSelected=false;longPressConsumed=false;selection.clear();if(selectionBar!=null){updateSelection();adapter.notifyDataSetChanged();}}
    private void updateSelection(){if(selectionBar==null)return;selectionBar.setVisibility(selectionMode?View.VISIBLE:View.GONE);controls.setVisibility(selectionMode?View.GONE:View.VISIBLE);selectionCount.setText(getString(R.string.home_count_selected,homeNumber(selectionSize())));
        if(results!=null)updateSection(results.getFirstVisiblePosition());
        if(mapSelection==null)return;
        if(storageMap){
            mapView.updateSelection(this::isSelected);
            if(selectionMode&&(selected==null||!isSelected(selected)||mapBytes(selected)==null)){
                selected=null;
                for(FileEntry entry:adapter.items)if(isSelected(entry)){selected=entry;break;}
            }
        }
        updateMapDetails();
    }
    private void updateMapDetails(){
        if(mapDetails==null)return;
        FileEntry entry=mapPreview==null?selected:mapPreview;
        Long bytes=entry==null?null:mapBytes(entry);
        boolean show=storageMap&&!mapList&&selectionMode&&bytes!=null;
        mapDetails.setVisibility(show?View.VISIBLE:View.GONE);
        if(show){
            String share=bytes>=0&&mapTotalBytes>0?"  •  "+String.format(Locale.getDefault(),mapSearchResults?"%.1f%% of results":"%.1f%% of folder",bytes*100.0/mapTotalBytes):"";
            SpannableStringBuilder details=new SpannableStringBuilder(entry.name).append('\n').append(entry.path())
                    .append('\n').append(StorageMapView.typeLabel(entry)).append("  •  ")
                    .append(bytes<0?"Unknown size":size(bytes)).append(share);
            details.setSpan(new StyleSpan(Typeface.BOLD),0,entry.name.length(),0);
            if(!TextUtils.equals(mapSelection.getText(),details)){mapSelection.setText(details);mapDetails.scrollTo(0,0);}
        }

    }
    private void selectAll(){if(totalFileMatches==0){toast("No files to select");return;}enterSelection();allSelected=true;selection.clear();haptic(results);updateSelection();adapter.notifyDataSetChanged();}
    private void selectionMenu(View anchor){
        long count=selectionSize();
        boolean ready=count>0&&count<=FileClipboard.MAX_ITEMS&&provisionalSearchKey==null
                &&!FileOperationService.getState().running;
        Menu model=theme.popup(this,anchor).getMenu();
        model.add("Share").setIcon(R.drawable.ic_share).setEnabled(ready);
        model.add("Copy").setIcon(R.drawable.ic_copy).setEnabled(ready);
        model.add("Move").setIcon(R.drawable.ic_cut).setEnabled(ready);
        model.add("Rename").setIcon(R.drawable.ic_rename).setEnabled(ready);
        model.add("Delete selected").setIcon(R.drawable.ic_delete).setEnabled(ready);
        ArrayList<FileEntry> comparison=ready&&count==2?actionSelection():null;
        String compareBytes=getString(R.string.compare_bytes_title),compareFolders=getString(R.string.compare_folders_title);
        if(comparison!=null&&comparison.size()==2){
            if(comparison.get(0).directory&&comparison.get(1).directory)model.add(compareFolders).setIcon(R.drawable.ic_list);
            else if(!comparison.get(0).directory&&!comparison.get(1).directory){
                model.add("Compare files").setIcon(R.drawable.ic_list);
                model.add(compareBytes).setIcon(R.drawable.ic_list);
            }
        }
        if(count==1&&selected!=null&&isSelected(selected)){
            model.add("Copy path").setIcon(R.drawable.ic_copy);
            model.add("Properties").setIcon(R.drawable.ic_document);
            if(storageMap)model.add("Open").setIcon(R.drawable.ic_file);
        }
        model.add("Select all results").setIcon(R.drawable.ic_select);
        model.add("Invert selection").setIcon(R.drawable.ic_select);
        model.add("Clear selection").setIcon(R.drawable.ic_close);
        showMenu(anchor,model,count==1?"1 item selected":format(count)+" items selected",2,true,value->{
            if(compareBytes.equals(value)){compareSelection(true);return;}
            if(compareFolders.equals(value)){compareFolderSelection();return;}
            switch(value){
                case "Select all results":selectAll();break;
                case "Invert selection":allSelected=!allSelected;updateSelection();adapter.notifyDataSetChanged();break;
                case "Clear selection":clearSelection();break;
                case "Share":shareSelection();break;
                case "Copy":saveClipboard(false);break;
                case "Move":saveClipboard(true);break;
                case "Rename":renameSelection();break;
                case "Compare files":compareSelection(false);break;
                case "Delete selected":deleteSelection();break;
                case "Copy path":if(selected!=null&&selectionSize()==1&&isSelected(selected))copyPath(selected.path());break;
                case "Properties":if(selected!=null&&selectionSize()==1&&isSelected(selected))properties(selected);break;
                case "Open":if(selected!=null&&selectionSize()==1&&isSelected(selected))open(selected);break;
            }
        });
    }
    private void compareFolderSelection(){
        if(selectionSize()!=2||provisionalSearchKey!=null||FileOperationService.getState().running)return;
        ArrayList<FileEntry> pair=actionSelection();
        if(pair==null||pair.size()!=2||!pair.get(0).directory||!pair.get(1).directory)return;
        ArrayList<String> local=new ArrayList<>();
        // Debug-owned fixtures never widen the regular install's permitted roots.
        if(BuildConfig.DEBUG&&probeIndex==index&&getPackageName().endsWith(".fresh"))local.addAll(index.roots());
        else{
            local.add(android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
            local.addAll(removableLocations().values());
        }
        String a=pair.get(0).path(),b=pair.get(1).path();
        if(!FolderComparison.allowed(a,local)||!FolderComparison.allowed(b,local)){
            toast(getString(R.string.compare_folders_scope));return;
        }
        if(FolderComparison.overlapping(a,b)){
            toast(getString(R.string.compare_folders_overlap));return;
        }
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=FolderCompareSheet.open(this,a,b,local,closed->{if(activeSheet==closed)activeSheet=null;});
    }
    private void compareSelection(boolean bytes){
        if(selectionSize()!=2||provisionalSearchKey!=null||FileOperationService.getState().running){
            toast("Select two files from the current results.");return;
        }
        ArrayList<FileEntry> pair=actionSelection();
        if(pair==null||pair.size()!=2||pair.get(0).directory||pair.get(1).directory){
            toast("Choose two files, not folders.");return;
        }
        FileEntry before=pair.get(0),after=pair.get(1);
        FileComparison.Mode mode=bytes?FileComparison.Mode.BYTES:FileComparison.mode(before.name,after.name);
        if(mode==null){toast("Choose two APKs, two DEX files, or two text files.");return;}
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=FileCompareSheet.open(this,before,after,!bytes&&index.isRootEnabled(),mode,
                closed->{if(activeSheet==closed)activeSheet=null;});
    }
    private void saveClipboard(boolean move){if(selectionSize()==0){toast("Select files");return;}if(selectionSize()>512){toast("Choose up to 512 items at once");return;}
        List<FileEntry> entries=adapter.items;Set<String> marked=new HashSet<>(selection);boolean invert=allSelected,root=index.isRootEnabled();
        submitFileAction(()->{ArrayList<FileEntry> chosen=new ArrayList<>();
            for(FileEntry e:entries){if(Thread.currentThread().isInterrupted())return;if(invert!=marked.contains(e.path()))chosen.add(e);}
            FileClipboard.save(getApplicationContext(),chosen,move,root);ui.post(()->{if(isDestroyed())return;haptic(results);clearSelection();updateClipboard();toast(move?"Choose a destination to move":"Choose a destination to paste");});});}
    private void updateClipboard(){if(pasteButton!=null)pasteButton.setVisibility(FileClipboard.count(this)>0?View.VISIBLE:View.GONE);}
    private ArrayList<FileEntry> actionSelection(){
        if(selectionSize()==0){toast("Select files");return null;}if(selectionSize()>FileClipboard.MAX_ITEMS){toast("Choose up to 512 items at once");return null;}
        ArrayList<FileEntry> chosen=new ArrayList<>();
        for(FileEntry entry:adapter.items)if(isSelected(entry))chosen.add(entry);
        return chosen;
    }
    private void deleteSelection(){
        if(provisionalSearchKey!=null){toast("Wait for current results before deleting.");return;}
        if(FileOperationService.getState().running){toast("A file operation is already running.");return;}
        ArrayList<FileEntry> chosen=actionSelection();boolean root=index.isRootEnabled();
        if(chosen!=null)activeSheet=FileDeletion.confirm(this,chosen,root,fileActions,this::clearSelection,()->!root||index.isRootEnabled());}
    private void renameSelection(){ArrayList<FileEntry> chosen=actionSelection();if(chosen!=null)activeSheet=FileRename.show(this,chosen,index.isRootEnabled(),fileActions,this::clearSelection);}
    private void paste(){FileClipboard.Snapshot clipboard=FileClipboard.read(this);
        if(clipboard==null){updateClipboard();toast("Clipboard is empty");return;}
        AppSheet sheet=new AppSheet(this,clipboard.move?"Move files":"Paste files");
        LinearLayout content=sheet.content;
        TextView itemsLabel=sheet.text(clipboard.entries.length()+(clipboard.move?" to move":" copied"),13,theme.muted);
        content.addView(itemsLabel);
        StringBuilder names=new StringBuilder();
        for(int i=0;i<clipboard.entries.length();i++){
            org.json.JSONObject entry=clipboard.entries.optJSONObject(i);
            if(entry==null)continue;
            if(names.length()>0)names.append('\n');
            names.append(new File(entry.optString("path")).getName());
        }
        TextView destinationLabel=sheet.text("Destination",13,theme.muted);
        destinationLabel.setPadding(0,dp(12),0,0);
        content.addView(destinationLabel);
        LinearLayout navigation=row();
        EditText destination=new EditText(this);
        destination.setSingleLine();destination.setTextSize(14);
        destination.setContentDescription("Destination folder");
        String initial=storageMap&&!mapSearchResults?mapScope():folderScope!=null?folderScope:Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath();
        destination.setText(initial);
        navigation.addView(destination,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton browse=icon(R.drawable.ic_folder,"Browse destination");
        navigation.addView(browse);
        content.addView(navigation);
        TextView copiedNames=sheet.text(names.toString(),15,theme.ink);
        copiedNames.setPadding(0,dp(8),0,dp(4));
        content.addView(copiedNames);
        navigation.setFocusableInTouchMode(true);navigation.requestFocus();
        browse.setOnClickListener(v->{
            if(pathDialog!=null)return;
            String value=destination.getText().toString().trim();
            pathDialog=new FolderPathDialog(this,index,"Choose destination",value.isEmpty()?initial:value,this::normalizeFolderPath,
                    destination::setText,()->pathDialog=null,FolderPathDialog.defaultRoots(index,this::normalizeFolderPath),
                    folder->!"/".equals(folder),showHidden,true);
            pathDialog.show();
        });
        sheet.action("Clear clipboard",false,false,()->{FileClipboard.clear(this);updateClipboard();});
        sheet.action(clipboard.move?"Move here":"Paste here",true,false,()->{
            try{FileOperationService.start(this,destination.getText().toString().trim());haptic(results);clearSelection();}
            catch(Exception failure){showError(failure.getMessage());}
        });
        sheet.show();
    }
    private void onOperationChanged(FileOperationService.State operation){if(isDestroyed())return;if(operation.running){
        if(saveSearchRows!=null){ui.removeCallbacks(saveSearchRows);saveSearchRows=null;}
        SavedSearchRows.clear(prefs);
        status.setText(operation.status);if(operation.completed>0&&operation.completed==operation.total)updateClipboard();}else{updateClipboard();if(operation.error!=null&&!operation.error.isEmpty())showError(operation.error);
        else if(isFolderView()&&!searchRunning)updateFiles();}}
    private interface FileAction {void run()throws Exception;}
    private void submitFileAction(FileAction action){try{fileActions.execute(()->{try{action.run();}catch(Exception failure){ui.post(()->{if(!isDestroyed())showError(failure.getMessage());});}});}catch(RejectedExecutionException busy){toast("File access is busy");}}
    private void open(FileEntry e){
        if(revealedPreviewPath!=null){revealedPreviewPath=null;adapter.notifyDataSetChanged();}
        if(e.directory){
            navigateFolder(e.path());
            return;
        }
        prepareFileAction(e,false,false);
    }
    private void shareSelection(){
        List<FileEntry> files=actionSelection();
        if(files==null||files.isEmpty())return;
        for(FileEntry entry:files)if(entry.directory){toast("Select files to share");return;}
        if(files.size()==1){prepareFileAction(files.get(0),true,false);return;}
        boolean root=index.isRootEnabled();
        submitFileAction(()->{
            ArrayList<Uri> uris=new ArrayList<>(files.size());
            ClipData clip=null;
            String mime=null;
            for(FileEntry entry:files){
                Uri uri=RootFileProvider.issue(getApplicationContext(),entry,root);
                uris.add(uri);
                String type=getContentResolver().getType(uri);
                if(clip==null){clip=ClipData.newRawUri("Selected files",uri);mime=type==null?"*/*":type;}
                else{clip.addItem(new ClipData.Item(uri));if(!mime.equals(type))mime="*/*";}
            }
            Intent share=new Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime).putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);
            share.setClipData(clip);share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ui.post(()->{if(!isDestroyed())try{startActivity(Intent.createChooser(share,"Share"));}catch(Exception failure){toast("No compatible app");}});
        });
    }
    private void prepareFilePreview(FileEntry e,List<FileEntry> ordered){
        boolean root=index.isRootEnabled();
        if(openingPreview)return;
        openingPreview=true;
        try{previews.purge();previews.execute(()->{PreviewSession session=PreviewSession.create(ordered,e.path(),root);ui.post(()->{openingPreview=false;
                if(isDestroyed()){PreviewSession.release(session.id);return;}
                startActivityForResult(FileViewerActivity.intent(this,null,e.name,e.path(),e.size).putExtra(PreviewSession.EXTRA,session.id),21);});});}
        catch(RejectedExecutionException busy){openingPreview=false;toast("File access is busy");}
    }
    private void prepareFileAction(FileEntry e,boolean share,boolean external){boolean root=index.isRootEnabled();
        if(!share&&!external){prepareFilePreview(e,adapter.items);return;}
        submitFileAction(()->{Uri uri=RootFileProvider.issue(getApplicationContext(),e,root);ui.post(()->{
        if(isDestroyed())return;
        String failure=ExternalFileActions.launch(this,uri,e.name,share);
        if(failure!=null)showError(failure);});});}
    private void openDevice(DeviceSearch.Result result){if(result==null)return;try{
        if(result.domain==DeviceSearch.APPS){Intent launch=getPackageManager().getLaunchIntentForPackage(result.packageName);if(launch!=null)startActivity(launch);else startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+result.packageName)));}
        else {
            if(activeSheet!=null)activeSheet.dismiss();
            activeSheet=DeviceDetails.open(this,result,closed->{if(activeSheet==closed)activeSheet=null;});
        }
        }catch(Exception failure){showError(failure.getMessage());}}
    private void properties(FileEntry e){FileProperties.show(this,e,e.path(),index);}
    private void copyPath(String value){getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("File path",value));haptic(results);toast("Path copied");}
    private void stats(){FileIndex.State s=index.getState();dialog("Index",format(s.entries.size())+" files and folders\n"+(index.isRootEnabled()?"Root folders":"Shared storage")+"\n\nLast scan "+(s.lastScanMillis==0?"Never":DateFormat.getDateTimeInstance().format(new Date(s.lastScanMillis)))+
        "\nScan "+String.format(Locale.getDefault(),"%.2f s",s.scanDurationMillis/1000.0)+"\nSearch "+lastSearchMillis+" ms\n\n"+s.status+"\n\n"+format(s.watchCount)+" directory watches\n"+format(s.deniedDirectories)+" inaccessible directories");}
    private void showError(String value){message.setText(value==null||value.isEmpty()?"Action unavailable":value);message.setVisibility(View.VISIBLE);}
    private void toast(String value){Toast.makeText(this,value,Toast.LENGTH_SHORT).show();}
    private void dialog(String title,String value){new AlertDialog.Builder(this).setTitle(title).setMessage(value).setPositiveButton("Close",null).show();}
    private List<String> stored(String key){ArrayList<String> values=new ArrayList<>();try{JSONArray json=new JSONArray(prefs.getString(key,"[]"));for(int i=0;i<json.length();i++)values.add(json.getString(i));}catch(Exception ignored){}return values;}
    private void addQuery(String key,String value){List<String> values=stored(key);values.remove(value);values.add(0,value);if(values.size()>50)values=values.subList(0,50);prefs.edit().putString(key,new JSONArray(values).toString()).apply();}
    private void saveHistory(){if(query==null||hasIncomingSearch())return;String value=query.getText().toString().trim();prefs.edit().putString("query",value).apply();if(!value.isEmpty())addQuery("history",value);refreshHistory();}
    private void refreshHistory(){query.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_dropdown_item_1line,stored("history")));}
    private void chooseQuery(String title,String key){List<String> values=stored(key);if(values.isEmpty()){toast("No saved searches");return;}new AlertDialog.Builder(this).setTitle(title).setItems(values.toArray(new String[0]),(d,n)->query.setText(values.get(n)))
        .setNeutralButton(key.equals("history")?"Clear history":"Clear saved",(d,w)->{prefs.edit().remove(key).apply();if(key.equals("history"))query.setText("");refreshHistory();}).setNegativeButton("Close",null).show();}
    private static String format(long n){return String.format(Locale.getDefault(),"%,d",n);}
    private String homeNumber(long count){
        return java.text.NumberFormat.getIntegerInstance(getResources().getConfiguration().getLocales().get(0)).format(count);
    }
    private String resultCount(long count,boolean more){
        String number=homeNumber(count);
        if(more)return getString(R.string.home_count_more_results,number);
        int quantity=(int)Math.min(count,Integer.MAX_VALUE);
        return getResources().getQuantityString(R.plurals.home_count_results,quantity,number);
    }
    private String searchStatus(String count,boolean similar){
        return similar?getString(R.string.home_count_similar_names,count):count;
    }
    private static final String[] SIZE_UNITS = {"KB","MB","GB","TB"};
    private static final ThreadLocal<java.text.DecimalFormat> SIZE_FORMAT = ThreadLocal.withInitial(() -> {
        java.text.DecimalFormat format = new java.text.DecimalFormat("0");
        format.setRoundingMode(java.math.RoundingMode.HALF_UP);
        return format;
    });
    private static String size(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return bytes + " B";
        double amount = bytes / 1024.0;
        int unit = 0;
        while (amount >= 1024 && unit < SIZE_UNITS.length - 1) { amount /= 1024; unit++; }
        java.text.DecimalFormat format = SIZE_FORMAT.get();
        int digits = amount >= 10 ? 0 : 1;
        format.setMinimumFractionDigits(digits);
        format.setMaximumFractionDigits(digits);
        return format.format(amount) + " " + SIZE_UNITS[unit];
    }
    private String previewWindowLabel(Bundle state){
        String name=state.getString("fileName","File");
        File parent=new File(state.getString("filePath","")).getParentFile();
        if(parent==null)return name;
        String folder=parent.getName();
        File ancestor=parent.getParentFile();
        if(ancestor!=null&&!ancestor.getName().isEmpty())folder=ancestor.getName()+"/"+folder;
        return folder.isEmpty()?name:name+" · "+folder;
    }
    private void updatePreviewDock(){
        if(previewDock==null)return;
        int count=minimizedPreviews.size();
        previewDock.setVisibility(count==0?View.GONE:View.VISIBLE);
        if(count>0){
            resumePreview.setText(count==1?"Resume · "+minimizedPreviews.get(0).getString("fileName","File")
                    :"Resume latest · "+count+" previews");
            resumePreview.setContentDescription(count==1?"Resume minimized preview":"Resume latest of "+count+" previews");
        }
    }
    private void discardMinimizedPreview(int position){
        if(position<0||position>=minimizedPreviews.size())return;
        Bundle state=minimizedPreviews.remove(position);
        PreviewSession.release(state.getString(PreviewSession.EXTRA));
    }
    private void restoreMinimizedPreview(){restoreMinimizedPreview(0);}
    private void restoreMinimizedPreview(int position){
        if(position<0||position>=minimizedPreviews.size()||openingPreview)return;
        Bundle state=minimizedPreviews.get(position);
        if(state.getBoolean("fileRoot")&&!index.isRootEnabled()){
            discardMinimizedPreview(position);updatePreviewDock();toast("Reopen this file with the current storage access.");
            return;
        }
        minimizedPreviews.remove(position);updatePreviewDock();
        startActivityForResult(FileViewerActivity.restoreIntent(this,state),21);
    }
    private void rememberMinimizedPreview(Bundle paused){
        String path=paused.getString("filePath");
        String sessionId=paused.getString(PreviewSession.EXTRA);
        for(int i=minimizedPreviews.size()-1;i>=0;i--){
            Bundle existing=minimizedPreviews.get(i);
            if(!Objects.equals(path,existing.getString("filePath"))
                    ||paused.getBoolean("fileRoot")!=existing.getBoolean("fileRoot"))continue;
            if(Objects.equals(sessionId,existing.getString(PreviewSession.EXTRA)))minimizedPreviews.remove(i);
            else discardMinimizedPreview(i);
        }
        if(minimizedPreviews.size()>=MAX_PREVIEW_WINDOWS){
            discardMinimizedPreview(minimizedPreviews.size()-1);
            toast("Closed the oldest preview to keep four windows open.");
        }
        minimizedPreviews.add(0,paused);
        updatePreviewDock();
    }
    private boolean handlePreviewNavigationResult(Intent data){
        Bundle paused=data.getBundleExtra(FileViewerActivity.EXTRA_MINIMIZED);
        if(paused!=null){
            rememberMinimizedPreview(paused);return true;
        }
        String path=data.getStringExtra(FileViewerActivity.EXTRA_REVEAL);
        if(path==null)return false;
        String sessionId=data.getStringExtra(PreviewSession.EXTRA);
        PreviewSession source=PreviewSession.get(sessionId);
        boolean sourceUsedRoot=source!=null&&source.root;
        if(sessionId!=null)PreviewSession.release(sessionId);
        if(sourceUsedRoot&&!index.isRootEnabled()){toast("Reopen this file with the current storage access.");return true;}
        revealPreviewFile(path);return true;
    }
    private void revealPreviewFile(String rawPath){
        if(!rawPath.startsWith("/")||rawPath.indexOf(0)>=0)return;
        String path=normalizeFolderPath(rawPath);
        String parent=new File(path).getParent();
        if(parent==null)return;
        if(!parent.equals(folderScope)||!isFileManager()||storageMap||query.length()>0){
            if(folderHistory.size()>=64)folderHistory.remove(0);folderHistory.add(browseLocation());
        }
        restoringWorkspace=true;
        try{
            clearSelection();clearResultRows();adapter.notifyDataSetChanged();
            storageMap=false;mapSearchResults=false;resultMapReturn=null;mapList=false;folderScope=parent;subtype=null;subtypeCategory=FILE_MANAGER;
            category.setSelection(FILE_MANAGER);query.dismissDropDown();query.setText("");query.clearFocus();
            if(index.isRootEnabled()&&!isInside(parent,internalStoragePath())){
                boolean removable=false;for(String volume:removableLocations().values())removable|=isInside(parent,volume);
                if(!removable)rootHome="/";
            }
            prefs.edit().putBoolean("storageMap",false).putBoolean("mapSearchResults",false).putInt("filter",FILE_MANAGER).apply();
        }finally{restoringWorkspace=false;}
        revealedPreviewPath=path;browseRestore=new Bundle();browseRestore.putString("anchor",path);
        browseRestore.putString("scope",folderScope);browseRestore.putString("rootHome",rootHome);
        optionsButton.setVisibility(View.VISIBLE);sortButton.setVisibility(View.VISIBLE);
        replaceResults();runSearch();saveBrowseLocation();
    }
    void launchCleanerTrash(CleanerMediaTrash.Request request,
                            java.util.function.Consumer<CleanerMediaTrash.Receipt> returned)throws Exception{
        if(isFinishing()||isDestroyed()||cleanerTrashRequest!=null)throw new java.io.IOException("Android Trash is already active.");
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R)
            throw new java.io.IOException("Android Trash isn't available for this selection.");
        if(!request.fresh())throw new java.io.IOException("The Trash check expired. Recheck the selection.");
        cleanerTrashRequest=request;cleanerTrashReturn=returned;
        try{startIntentSenderForResult(request.confirm.getIntentSender(),CleanerMediaTrash.REQUEST,null,0,0,0);}
        catch(Exception unavailable){cleanerTrashRequest=null;cleanerTrashReturn=null;throw unavailable;}
    }

    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);
        if(request==DeviceInfoActivity.REQUEST){
            if(result==DeviceInfoActivity.SHOW_STORAGE&&!isFinishing()&&!isDestroyed())showStorageOverview(true);
            return;
        }
        if(request==CloudDocuments.LOCAL_COPY_REQUEST){
            if(connectedFolders!=null)connectedFolders.onLocalCopyResult(result,data);
            return;
        }
        if(request==CloudDocuments.UPLOAD_REQUEST){
            if(connectedFolders!=null)connectedFolders.onUploadResult(result,data);
            return;
        }
        if(request==CloudDocuments.EDIT_REQUEST){
            android.net.Uri editable=connectedFolders==null?null:connectedFolders.acceptEditResult(result,data);
            if(editable!=null)showConnectedFolders(editable,true,true);
            return;
        }
        if(request==CloudDocuments.FOLDER_REQUEST||request==CloudDocuments.FILE_REQUEST){
            boolean folder=request==CloudDocuments.FOLDER_REQUEST;
            android.net.Uri uri=result==RESULT_OK&&data!=null?data.getData():null;
            if(result==RESULT_OK&&!CloudDocuments.accepted(uri,data==null?0:data.getFlags(),folder))
                toast("The provider did not grant readable access to this item.");
            if(uri!=null&&CloudDocuments.accepted(uri,data.getFlags(),folder)){
                if(folder)CloudDocuments.remember(this,uri,data.getFlags());
                showConnectedFolders(uri,folder);
            }else showConnectedFolders(null,false);
            return;
        }
        if(request==CleanerMediaTrash.REQUEST){
            CleanerMediaTrash.Request pending=cleanerTrashRequest;
            java.util.function.Consumer<CleanerMediaTrash.Receipt> returned=cleanerTrashReturn;
            cleanerTrashRequest=null;cleanerTrashReturn=null;
            if(pending==null||returned==null)return;
            if(result!=RESULT_OK){
                returned.accept(new CleanerMediaTrash.Receipt(true,pending.count,0,0));
                return;
            }
            index.reconcilePaths(pending.paths());
            Context app=getApplicationContext();
            try{fileActions.execute(()->{
                CleanerMediaTrash.Receipt receipt=CleanerMediaTrash.confirm(app,pending,true);
                ui.post(()->{if(!isDestroyed())returned.accept(receipt);});
            });}catch(java.util.concurrent.RejectedExecutionException busy){
                returned.accept(new CleanerMediaTrash.Receipt(false,pending.count,0,0));
            }
            return;
        }
        if(request==CLEANER_PREVIEW_REQUEST){
            AppSheet owner=cleanerPreviewOwner;
            Runnable returned=cleanerPreviewReturn;
            cleanerPreviewOwner=null;cleanerPreviewReturn=null;
            if(data!=null)PreviewSession.release(data.getStringExtra(PreviewSession.EXTRA));
            if(owner!=null&&owner==activeSheet&&returned!=null)owner.content.post(returned);
            return;
        }
        if(request==DualPaneManager.PREVIEW_REQUEST){
            if(result==RESULT_OK&&data!=null&&handlePreviewNavigationResult(data))return;
            if(data!=null)PreviewSession.release(data.getStringExtra(PreviewSession.EXTRA));
            if(result==RESULT_OK&&data!=null&&data.getBooleanExtra("preview.paste",false))paste();
            else ui.post(this::showDualPane);
            return;
        }
        if(request==21&&result==RESULT_OK&&data!=null){
            if(handlePreviewNavigationResult(data))return;
            PreviewSession browsing=PreviewSession.get(data.getStringExtra(PreviewSession.EXTRA));
            if(browsing!=null){selection.clear();selection.addAll(browsing.selected.keySet());allSelected=false;selectionMode=!selection.isEmpty();updateSelection();adapter.notifyDataSetChanged();PreviewSession.release(browsing.id);}
            updateClipboard();if(data.getBooleanExtra("preview.paste",false))paste();return;}
        if(request!=20||result!=RESULT_OK||data==null||data.getData()==null)return;
        Uri destination=data.getData();List<FileEntry> entries=adapter.items;
        submitFileAction(()->{try(OutputStreamWriter out=new OutputStreamWriter(getContentResolver().openOutputStream(destination),"UTF-8")){out.write("Name,Path,Type,Size,Modified\r\n");long count=0;
            for(FileEntry e:entries){if(Thread.currentThread().isInterrupted())return;out.write(csv(e.name)+","+csv(e.path())+","+(e.directory?"folder":"file")+","+e.size+","+e.modified+"\r\n");count++;}
            long exported=count;ui.post(()->{if(!isDestroyed())toast("Exported "+format(exported)+" files");});}});}
    private static String csv(String value){return "\""+value.replace("\"","\"\"")+"\"";}

    private final class CategoryAdapter extends BaseAdapter {
        public int getCount(){return FILE_MANAGER+1;}public Object getItem(int p){return p==FILE_MANAGER?"File Manager":FileTypes.LABELS[p];}public long getItemId(int p){return p;}
        public View getView(int p,View reuse,ViewGroup parent){return make(p,reuse,false);}public View getDropDownView(int p,View reuse,ViewGroup parent){return make(p,reuse,true);}
        private View make(int p,View reuse,boolean dropdown){LinearLayout r;if(reuse==null){r=row();r.setPadding(dp(10),0,dp(8),0);ImageView i=new ImageView(MainActivity.this);i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);r.addView(i,new LinearLayout.LayoutParams(dp(22),dp(22)));TextView label=text("",14);label.setPadding(dp(10),0,dp(2),0);label.setSingleLine();label.setEllipsize(TextUtils.TruncateAt.END);r.addView(label,new LinearLayout.LayoutParams(0,dp(48),1));r.setTag(new Object[]{i,label});}else r=(LinearLayout)reuse;
            Object[] h=(Object[])r.getTag();ImageView mark=(ImageView)h[0];TextView label=(TextView)h[1];
            mark.setImageDrawable(categoryGlyph(p));mark.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));mark.setVisibility(View.VISIBLE);
            label.setPaddingRelative(dp(8),0,dp(2),0);
            label.setText(!dropdown&&p==FILE_MANAGER?"Files":!dropdown&&p==0&&multiTypes!=0?typeLabel():(String)getItem(p));
            r.setBackgroundColor(dropdown?theme.surface:Color.TRANSPARENT);return r;}
    }
    private static final class Holder {
        LinearLayout root; FrameLayout picture; ImageView image, check, appOwner; TextView name, path, size, date;
        String ownerDescription,ownerActionDescription;
        GradientDrawable card;
        FileEntry entry;
        DeviceSearch.Result device;
        boolean marked,revealed;
    }
    private final class ResultsAdapter extends BaseAdapter implements SectionIndexer {
        List<FileEntry> items=Collections.emptyList();List<DeviceSearch.Result> devices=Collections.emptyList();
        private final DateFormat dates = new java.text.SimpleDateFormat("dd MMM yy", Locale.getDefault());
        private final Date date = new Date();
        private final android.util.LruCache<Long, String> dayLabels = new android.util.LruCache<>(128);

        private String dateLabel(long time) {
            if (time <= 0) return "";
            long day = (time + dates.getTimeZone().getOffset(time)) / 86_400_000L;
            String label = dayLabels.get(day);
            if (label == null) {
                date.setTime(time);
                label = dates.format(date);
                dayLabels.put(day, label);
            }
            return label;
        }
        FileSections sections=FileSections.EMPTY;
        public Object[] getSections(){if(devices.isEmpty())return sections.labels;
            String[] labels=new String[sections.labels.length+1];labels[0]=isDeviceCategory(category.getSelectedItemPosition())?FileTypes.LABELS[category.getSelectedItemPosition()]:BuildConfig.SMS_ENABLED?"Apps / Contacts / SMS":"Apps / Contacts";
            System.arraycopy(sections.labels,0,labels,1,sections.labels.length);return labels;}
        public int getPositionForSection(int section){return !devices.isEmpty()&&section==0?0:devices.size()+sections.positionAt(section-(devices.isEmpty()?0:1));}
        public int getSectionForPosition(int position){return position<devices.size()?0:sections.sectionAt(position-devices.size())+(devices.isEmpty()?0:1);}
        public int getCount(){return devices.size()+items.size();}public Object getItem(int p){return p<devices.size()?devices.get(p):items.get(p-devices.size());}
        public long getItemId(int p){return p;}public int getViewTypeCount(){return 3;}public int getItemViewType(int p){return Math.max(0,activeLayout-1);}
        FileEntry fileAt(int p){int file=p-devices.size();return file>=0&&file<items.size()?items.get(file):null;}
        DeviceSearch.Result deviceAt(int p){return p>=0&&p<devices.size()?devices.get(p):null;}
        public View getView(int pos, View reuse, ViewGroup parent) {
            Holder h = reuse == null ? makeHolder(activeLayout) : (Holder) reuse.getTag();
            int iconEdge = activeLayout == 3 ? gridTilePixels() : dp(40);
            if (activeLayout == 3) {
                ViewGroup.LayoutParams picture = h.picture.getLayoutParams();
                int edge = iconEdge - 2 * dp(1);
                if (picture.height != edge) { picture.height = edge; h.picture.setLayoutParams(picture); }
            }
            FileEntry e = fileAt(pos);
            DeviceSearch.Result device = deviceAt(pos);
            h.entry = e;
            h.device = device;
            boolean marked = e != null && isSelected(e);
            boolean revealed=e!=null&&revealedPreviewPath!=null&&e.pathEquals(revealedPreviewPath);
            if(h.marked!=marked||h.revealed!=revealed){
                h.marked=marked;h.revealed=revealed;
                h.check.setVisibility(marked ? View.VISIBLE : View.INVISIBLE);
                h.root.setActivated(marked);
                if (h.card != null) {
                    h.card.setColor(marked||revealed?theme.selected:theme.surface);
                    h.card.setStroke(dp(1),marked?theme.selectionLine():revealed?BLUE:LINE);
                }
            }
            if(h.card==null){
                // Sticky sort labels do not interrupt the underlying continuous results list.
                int edges=GroupedSurface.position(pos,getCount());
                GroupedSurface.fileRow(h.root,theme,edges,marked||revealed);
            }
            if(e!=null){h.name.setText(e.name);if (activeLayout==1) h.path.setText(displayFolderPath(e.parent));
                Long mappedSize=storageMap?mapBytes(e):null;
                String formatted=mappedSize!=null?(mappedSize<0?"Unknown size":size(mappedSize)):e.directory?"":size(e.size);
                boolean addedDate=!storageMap&&!isFileManager()&&sort==RecentFiles.SORT;
                String displayedDate=dateLabel(addedDate?e.firstSeen():e.modified);
                String dateDescription=addedDate?(displayedDate.isEmpty()?"Added date unknown":"Added "+displayedDate):null;
                h.size.setText(formatted);h.date.setText(addedDate&&displayedDate.isEmpty()?"Unknown":displayedDate);
                thumbnails.bind(h.image,e,iconEdge,index.isRootEnabled());
                h.ownerActionDescription=(selectionMode?(marked?"Deselect ":"Select "):"Open ")+e.name;
                h.ownerDescription=e.name+", "+e.parent+(e.directory?", folder":", "+formatted)
                        +(dateDescription==null?"":", "+dateDescription)+(revealed?", revealed file":"")+(marked?", selected":"");
            }else{h.name.setText(device.title);if (activeLayout==1) h.path.setText(device.subtitle);h.size.setText("");h.date.setText(device.domain==DeviceSearch.APPS?"App":device.domain==DeviceSearch.CONTACTS?"Contact":"SMS");
                if(device.domain==DeviceSearch.APPS)thumbnails.bindApp(h.image,device.packageName);
                else{
                    int type=device.domain==DeviceSearch.CONTACTS?10:11;
                    thumbnails.clearBinding(h.image);h.image.setTag(R.id.thumbnail_placeholder,null);
                    h.image.setImageTintList(null);h.image.setImageDrawable(UiTheme.fileGlyph(MainActivity.this,type));h.image.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                }
                h.ownerDescription=device.title+", "+device.subtitle;
                h.ownerActionDescription="Open "+device.title;}
            h.root.setContentDescription(h.ownerDescription);
            h.picture.setContentDescription(h.ownerActionDescription);
            appOwnerBadges.bind(h.root,e,badge->{
                AppOwnerBadges.present(h.appOwner,theme,badge);
                h.root.setContentDescription(AppOwnerBadges.describe(h.ownerDescription,badge));
                h.picture.setContentDescription(AppOwnerBadges.describe(h.ownerActionDescription,badge));
            });
            return h.root;}
        // SDK 36 annotates these API 23 Layout constants using the equal-valued API 29 LineBreaker constants.
        // Badges use physical image corners, matching FileSelectionMark.Picture's geometry.
        @android.annotation.SuppressLint({"WrongConstant","RtlHardcoded"})
        private Holder makeHolder(int style){Holder h=new Holder();h.root=new LinearLayout(MainActivity.this);h.root.setTag(h);h.root.setGravity(Gravity.CENTER_VERTICAL);h.root.setPadding(dp(8),dp(2),dp(8),dp(2));
            FileSelectionMark.Picture pictureFrame=new FileSelectionMark.Picture(MainActivity.this);
            h.picture=pictureFrame;h.image=new ImageView(MainActivity.this);h.image.setId(R.id.file_icon);h.image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            int inset=style==3?0:dp(style==2?12:6);
            h.picture.setPadding(inset,inset,inset,inset);
            h.picture.addView(h.image,new FrameLayout.LayoutParams(-1,-1));
            h.appOwner=AppOwnerBadges.overlay(MainActivity.this);
            int ownerEdge=dp(style==3?16:12);
            h.picture.addView(h.appOwner,new FrameLayout.LayoutParams(ownerEdge,ownerEdge,
                    Gravity.RIGHT|Gravity.TOP));
            pictureFrame.ownerMark(h.appOwner);
            h.check=new ImageView(MainActivity.this);h.check.setId(R.id.file_selection_mark);
            h.check.setImageDrawable(FileSelectionMark.create(MainActivity.this,theme));
            h.check.setContentDescription("Deselect file");
            h.check.setVisibility(View.INVISIBLE);
            h.picture.setOnClickListener(v -> {
                if (h.entry == null) openDevice(h.device);
                else if (!longPressConsumed) {
                    if (!selectionMode) open(h.entry);
                    else toggle(h.entry, v);
                }
            });
            h.picture.setOnLongClickListener(v -> {
                if (h.entry == null) return false;
                handleFileHold(h.entry, v);
                return true;
            });
            h.check.setOnClickListener(v -> { if (h.entry != null && !longPressConsumed) toggle(h.entry, v); });
            h.check.setOnLongClickListener(v -> {
                if (h.entry == null) return false;
                handleFileHold(h.entry,h.root);
                return true;
            });
            int badge=dp(style==3?14:12);
            h.picture.addView(h.check,new FrameLayout.LayoutParams(badge,badge,Gravity.END|Gravity.TOP));
            pictureFrame.marks(h.image,h.check);
            h.name=text("",14);h.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);h.path=text("",11);h.path.setTextColor(MUTED);h.path.setSingleLine();h.path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            h.size=text("",11);h.date=text("",10.5f);h.size.setTextColor(MUTED);h.date.setTextColor(MUTED);
            if(style==3){h.root.setOrientation(LinearLayout.VERTICAL);h.root.setGravity(Gravity.TOP|Gravity.START);
                h.card=background(theme.surface,8);h.card.setStroke(dp(1),LINE);h.root.setBackground(h.card);h.root.setClipToOutline(true);
                h.root.setPadding(dp(1),dp(1),dp(1),dp(7));
                h.root.addView(h.picture,new LinearLayout.LayoutParams(-1,gridTilePixels()-2*dp(1)));
                h.name.setLines(2);h.name.setTextSize(12);h.name.setGravity(Gravity.TOP|Gravity.START);h.name.setEllipsize(TextUtils.TruncateAt.END);
                h.name.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_SIMPLE);h.name.setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE);
                h.name.setPadding(dp(6),dp(5),dp(6),0);int labelHeight=Math.max(dp(37),h.name.getLineHeight()*2+dp(5));
                h.root.addView(h.name,new LinearLayout.LayoutParams(-1,labelHeight));h.path.setVisibility(View.GONE);
                LinearLayout meta=row();meta.setPadding(dp(6),0,dp(6),0);h.size.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);h.size.setSingleLine();h.date.setSingleLine();h.size.setEllipsize(TextUtils.TruncateAt.END);h.date.setEllipsize(TextUtils.TruncateAt.END);
                int metaHeight=Math.max(dp(16),h.size.getLineHeight());meta.addView(h.size,new LinearLayout.LayoutParams(0,metaHeight,1));h.date.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);meta.addView(h.date,new LinearLayout.LayoutParams(0,metaHeight,1.5f));h.root.addView(meta);
            }else{h.root.setOrientation(LinearLayout.HORIZONTAL);h.root.setMinimumHeight(dp(style==2?48:54));
                h.root.addView(h.picture,new LinearLayout.LayoutParams(dp(48),dp(48)));
                LinearLayout names=new LinearLayout(MainActivity.this);names.setOrientation(LinearLayout.VERTICAL);names.setPadding(dp(2),0,dp(6),0);h.name.setSingleLine();names.addView(h.name,new LinearLayout.LayoutParams(-1,dp(20)));if(style!=2)names.addView(h.path,new LinearLayout.LayoutParams(-1,dp(16)));
                h.root.addView(names,new LinearLayout.LayoutParams(0,-2,1));LinearLayout meta=new LinearLayout(MainActivity.this);meta.setOrientation(LinearLayout.VERTICAL);h.size.setGravity(Gravity.END);h.date.setGravity(Gravity.END);meta.addView(h.size,new LinearLayout.LayoutParams(-1,dp(15)));meta.addView(h.date,new LinearLayout.LayoutParams(-1,dp(14)));h.root.addView(meta,new LinearLayout.LayoutParams(dp(62),-2));}
            return h;}
    }
}
