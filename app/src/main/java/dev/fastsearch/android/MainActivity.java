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
    private String[] categoryLabels;
    private static final int FILE_MANAGER=FileTypes.CATEGORY_COUNT;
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

    private static final String FOLDER_TO_OPEN="folder_to_open";
    /** Brings the open window forward, so the tool stays where it was behind it. */
    static Intent folderIntent(Context context,String folder){
        return new Intent(context,MainActivity.class).putExtra(OPEN_DOWNLOAD_FOLDER,true).putExtra(FOLDER_TO_OPEN,folder)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP|Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
    }
    private String downloadFolder(Intent intent){
        String asked=intent.getStringExtra(FOLDER_TO_OPEN);
        intent.removeExtra(FOLDER_TO_OPEN);
        if(asked!=null){
            String folder=normalizeFolderPath(asked);
            if(isInside(folder,internalStoragePath())){
                intent.removeExtra(OPEN_DOWNLOAD_FOLDER);return folder;
            }
        }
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
                android.widget.Toast.makeText(this,FailureText.display(MainActivity.this, unavailable.getMessage()),android.widget.Toast.LENGTH_LONG).show();
            }
        }
        return root.getAbsolutePath();
    }
    private Spinner category;
    private ImageButton refresh,viewMode,sortButton,optionsButton,pasteButton,clearSearch,subtypeButton,locationsButton;
    private TextView status,message,emptyText,selectionCount,sectionLabel,folderPath,mapSelection;
    private LinearLayout resultStrip;
    private ImageButton gridSelect;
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
    private boolean emptyClearsRules;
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
        categoryLabels=getResources().getStringArray(R.array.home_categories);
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
        itemActions.setExtra(()->viewModeStrip(()->itemActions.stop()));
        if(BuildConfig.DEBUG&&probeIndex==index){
            try{cacheRootForLabels=getCacheDir().getCanonicalPath();}
            catch(java.io.IOException unavailable){cacheRootForLabels=getCacheDir().getPath();}
        }
        deviceSearch=new DeviceSearch(this);thumbnails=new ThumbnailLoader(this);itemActions.setThumbnails(thumbnails);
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
        rootPlace=saved==null?null:saved.getString("rootPlace");beforeRoot=saved==null?null:saved.getBundle("beforeRoot");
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
        // Only a plain start: a widget, a shared file or a folder link already says where to go.
        openToday=saved==null&&(Reminders.TODAY.equals(getIntent().getAction())
                ||Intent.ACTION_MAIN.equals(getIntent().getAction())&&!downloadFolder&&!widgetLaunch&&prefs.getBoolean("startToday",false));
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
        // Changing the theme rebuilds the page; the settings stay where they were.
        if(saved!=null&&saved.getString("settingsPage")!=null){
            String page=saved.getString("settingsPage");int offset=saved.getInt("settingsOffset");
            ui.post(()->showAppSettings(page,offset));
        }
        // Android may have closed this screen while a page from Today was read; Back still leads to the same place there.
        if(saved!=null&&saved.containsKey("todayWords"))ui.post(()->{showToday();if(today!=null)today.restore(saved.getString("todayWords",""),saved.getInt("todayAt"));});
        // It does not wait for the file index; its search takes the files in as soon as they are there.
        if(openToday){openToday=false;ui.post(this::showToday);}
        ui.postDelayed(()->submitFileAction(()->Reminders.schedule(getApplicationContext())),3000);
        String localQuery=AnythingNavigation.takeSearch(getIntent());
        if(localQuery!=null)applyWorkspaceDestination(AnythingWidgetProvider.SEARCH,null,localQuery);
        if(AnythingNavigation.takeHome(getIntent())&&AnythingNavigation.takeCleaner())
            ui.post(()->showCleaner(CleanerSheet.Mode.TEMP_CACHE));
        else if(!acceptIncomingFile(getIntent())){
            if(widgetTools==null||widgetTools.folder!=null)ui.post(this::offerFileAccess);
            else openWidgetTool(widgetTools);
        }
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        if(Reminders.TODAY.equals(intent.getAction())){if(today==null)showToday();else today.resume();return;}
        if(AnythingNavigation.takeHome(intent)){
            if(AnythingNavigation.takeCleaner()){
                dismissNavigationMenus();
                if(activeSheet==null||activeSheet!=pageSheet||!"cleaner".equals(pageId))showCleaner(CleanerSheet.Mode.TEMP_CACHE);
                return;
            }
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
            clearSelection();holdRows();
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
                    if(!exact){toast(MainActivity.this.getString(R.string.home_the_shared_file_moved_or_changed_open_it));return;}
                    incomingSearchName=null;
                    revealPreviewFile(route.path);
                });
            });}catch(RejectedExecutionException busy){toast(MainActivity.this.getString(R.string.home_file_access_is_busy_try_again));}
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
            toast(MainActivity.this.getString(R.string.home_searching_by_name_results_may_not_be_the));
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
        super.onStart();SyncVault.now(this);thumbnails.resume();appOwnerBadges.resume();index.addListener(this);FileOperationService.addListener(operationListener);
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
        if(livePreview!=null)livePreview.hide();
        if(saveSearchRows!=null){ui.removeCallbacks(saveSearchRows);saveSearchRows.run();}
        ui.removeCallbacks(folderRefresh);ui.removeCallbacks(dropRows);
        if(observingMedia)getContentResolver().unregisterContentObserver(mediaObserver);
        observingMedia=mediaPending=false;
        ui.removeCallbacks(mediaRefresh);
        cancelRootWatch();
        if(itemActions!=null)itemActions.stop();
        thumbnails.pause();appOwnerBadges.pause();
        // Android Files stops this Activity. Keep only the originating Connected Folders session
        // alive for its exact outstanding result; ordinary sheets still close in the background.
        boolean returningConnected=connectedFolders!=null&&activeSheet==connectedFolders.dialog()&&connectedFolders.awaitingPicker();
        // A page with the tab bar is a place, not a passing sheet, and is still there on the way back.
        if(activeSheet!=null&&activeSheet!=pageSheet&&cleanerPreviewOwner!=activeSheet&&toolsParent!=activeSheet&&!returningConnected){activeSheet.dismiss();activeSheet=null;}
        if(spotlightTour!=null)spotlightTour.close();
        if(storageDrawer!=null)storageDrawer.dismiss();
        if(pathDialog!=null)pathDialog.dismiss();
        saveHistory();saveBrowseLocation();prefs.edit().putInt("sort",sort).putBoolean("descending",descending)
                .putInt("filter",category.getSelectedItemPosition()).apply();
        index.removeListener(this);FileOperationService.removeListener(operationListener);super.onStop();
    }
    @Override protected void onDestroy(){
        if(settingsScreen!=null)settingsScreen.sheet().dismiss();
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
        if(today!=null){b.putString("todayWords",today.words());b.putInt("todayAt",today.offset());}
        if(settingsScreen!=null){b.putString("settingsPage",settingsScreen.opened());b.putInt("settingsOffset",settingsScreen.offset());}
        b.putString("overviewVolumeRoot",overviewVolumeRoot);
        b.putString("rootPlace",rootPlace);b.putBundle("beforeRoot",beforeRoot);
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
    /** Another screen may have changed the shared layout meanwhile. */
    private void followLayout(){
        int view=prefs.getInt("view",0),wide=Math.max(72,Math.min(240,prefs.getInt("gridWidth",112)));
        if(results==null||view==layoutMode&&wide==gridWidth)return;
        layoutMode=view;gridWidth=wide;activeLayout=-1;replaceResults();
    }
    @Override protected void onResume(){super.onResume();mainResumed=true;followLayout();if(tabRail!=null)tabRail.recentre();if(pageRail!=null&&pageRail.isAttachedToWindow())pageRail.recentre();if(today!=null)today.resume();if(settingsScreen!=null)settingsScreen.refresh();if(waitingPermission){waitingPermission=false;
        boolean scopeSwitch=indexScopePermission;indexScopePermission=false;
        if(scopeSwitch&&FileIndex.hasAccess(this))startIndexing(true);
        else if(isDeviceCategory(category.getSelectedItemPosition()))runSearch();else if(isFolderView())updateFiles();else if(FileIndex.hasAccess(this))startIndexing();}}
    @Override protected void onPause(){mainResumed=false;super.onPause();}
    /** The menu key of a remote opens the same menu as the three dots. */
    @Override public boolean onKeyUp(int key,android.view.KeyEvent event){
        View more=findViewById(R.id.overflow);
        if(key==android.view.KeyEvent.KEYCODE_MENU&&more!=null&&more.isShown()&&!event.isCanceled()){more.performClick();return true;}
        return super.onKeyUp(key,event);
    }
    // Android 13+ uses the registered platform callback; this handles Android 8-12.
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){handleBack();}
    private void handleBack(){if(itemActions!=null&&(itemActions.isOpen()||itemActions.isTracking())){itemActions.stop();return;}if(spotlightTour!=null){spotlightTour.close();return;}
        if(selectionMode)clearSelection();else if(livePreview!=null&&livePreview.isOpen())livePreview.hide();else if(mapSearchResults)setStorageMap(false);
        else if(atRootPlace()&&query.length()>0)query.setText("");
        else if(canGoUp()&&!isDeviceCategory(category.getSelectedItemPosition()))backFolder();
        else if(query.length()>0)query.setText("");else finish();}
    private Bundle browseLocation(){if(browseRestore!=null)return new Bundle(browseRestore);
        Bundle location=new Bundle();location.putString("scope",folderScope);location.putString("query",storableQuery());
        location.putString("rootHome",rootHome);
        if(rowsHeld||searchRunning&&!refreshResults)return location;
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
    private void saveBrowseLocation(){
        // A folder of the Root tab is not where Files was left.
        if(rootPlace!=null)return;
        try{JSONArray history=new JSONArray();for(Bundle location:folderHistory)history.put(writeLocation(location));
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
        revealedPreviewPath=null;if(livePreview!=null)livePreview.hide();
        if(path.equals(folderScope)&&!isDeviceCategory(category.getSelectedItemPosition()))return;
        if(rememberOrigin){if(folderHistory.size()>=64)folderHistory.remove(0);folderHistory.add(browseLocation());}
        browseRestore=null;
        if(isDeviceCategory(category.getSelectedItemPosition()))category.setSelection(0);
        holdRows();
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
    private void showStorageExplorer(){
        if(isFinishing()||isDestroyed())return;
        if(activeSheet!=null)activeSheet.dismiss();
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        Map<String,String> volumes=new LinkedHashMap<>();
        volumes.put(shared,getString(R.string.home_internal_storage));
        for(Map.Entry<String,String> volume:removableLocations().entrySet())volumes.put(volume.getValue(),volume.getKey());
        String start=folderScope==null?shared:folderScope,internal=internalStoragePath();
        if(isInside(start,internal))start=shared+start.substring(internal.length());
        else if(volumes.keySet().stream().noneMatch(start::startsWith))start=shared;
        AppSheet sheet=StorageExplorer.create(this,index,volumes,start,fileActions,new StorageExplorer.Host(){
            @Override public void open(FileEntry entry){prepareFileAction(entry,false,false);}
            @Override public void share(List<FileEntry> entries){shareFiles(entries);}
            @Override public void clip(List<FileEntry> entries,boolean move){saveItemsClipboard(entries,move);}
            @Override public void openFolder(String path){
                if(!isFileManager())category.setSelection(FILE_MANAGER);
                jumpToFolder(path);
            }
            @Override public void reveal(String path){revealPreviewFile(path);}
            @Override public void properties(FileEntry entry){MainActivity.this.properties(entry);}
            @Override public void copyPath(String path){MainActivity.this.copyPath(path);}
            @Override public void duplicates(){showCleaner(CleanerSheet.Mode.DUPLICATES);}
            @Override public void cleaner(){showCleaner(CleanerSheet.Mode.TEMP_CACHE);}
            @Override public void apps(){openKind(9);}
        });
        openPage(sheet,"map");
    }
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
            locations.put(primary,MainActivity.this.getString(R.string.home_internal_storage));
            capacityPaths.put(primary,shared);
            if(!ownedProbe)for(Map.Entry<String,String> volume:removableLocations().entrySet()){
                String folder=normalizeFolderPath(volume.getValue());
                locations.put(folder,volume.getKey());
                capacityPaths.put(folder,volume.getValue());
            }
        }
        pathDialog=new FolderPathDialog(this,index,fromSidebar?MainActivity.this.getString(R.string.home_folder_tree):MainActivity.this.getString(R.string.home_go_to_folder),start,this::normalizeFolderPath,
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
        String toggle=bookmarked?MainActivity.this.getString(R.string.home_remove_bookmark):MainActivity.this.getString(R.string.home_bookmark_this_folder);
        Menu menu=theme.popup(this,anchor).getMenu();
        menu.add(toggle).setEnabled(path!=null);
        menu.add("Recent folders");
        menu.add("Bookmarked folders");
        showMenu(anchor,menu,"Folder history",choice->{
            if(choice.equals(toggle)){
                if(bookmarked)bookmarks.remove(path);else bookmarks.add(0,path);
                prefs.edit().putString("folderBookmarks",new JSONArray(bookmarks).toString()).apply();
                toast(bookmarked?MainActivity.this.getString(R.string.home_bookmark_removed):MainActivity.this.getString(R.string.home_folder_bookmarked));
            }else{
                boolean recent=choice.equals("Recent folders");
                List<String> folders=stored(recent?"folderRecents":"folderBookmarks");
                AlertDialog.Builder picker=new AnythingDialog(this).setTitle(choice).setNegativeButton(MainActivity.this.getString(R.string.home_close),null);
                if(folders.isEmpty())picker.setMessage(recent?MainActivity.this.getString(R.string.home_no_recent_folders_yet):MainActivity.this.getString(R.string.home_no_bookmarked_folders_yet));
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
            showAppSettings();
            if(settingsScreen!=null)settingsScreen.sheet().setParentOnBack(()->showLocations(anchor));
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
        addDrawerVolume(drawer,getString(R.string.home_internal_storage),internalStoragePath(),Environment.getExternalStorageDirectory().getAbsolutePath());
        for(Map.Entry<String,String> volume:removableLocations().entrySet())addDrawerVolume(drawer,volume.getKey(),volume.getValue(),volume.getValue());
        String search=getString(R.string.home_search),files=getString(R.string.home_files),map=getString(R.string.home_storage_map);
        drawer.mode(search,search,R.drawable.ic_search,!isFolderView()||mapSearchResults,()->selectBrowseMode(0));
        drawer.mode(files,files,R.drawable.ic_file_manager_outline,isFileManager()&&!storageMap,()->selectBrowseMode(1));
        drawer.mode(getString(R.string.home_map),map,R.drawable.ic_storage_map,storageMap&&!mapSearchResults,()->selectBrowseMode(2));
        drawer.tool(getString(R.string.home_cleaner),R.drawable.ic_cleaner,()->showCleaner(CleanerSheet.Mode.TEMP_CACHE));
        drawer.tool(getString(R.string.tools_duplicates),R.drawable.ic_duplicate_finder,()->showCleaner(CleanerSheet.Mode.DUPLICATES));
        drawer.primaryAction(getString(R.string.home_anything_tools),R.drawable.ic_storage_drawer_tools,()->{
            showAnythingTools();
            if(toolsParent!=null)toolsParent.setParentOnBack(()->{activeSheet=null;showLocations(anchor);});
        });
        drawer.section(getString(R.string.drawer_places));
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] names={getString(R.string.home_downloads),getString(R.string.home_documents),getString(R.string.home_pictures)};
        String[] folders={Environment.DIRECTORY_DOWNLOADS,Environment.DIRECTORY_DOCUMENTS,Environment.DIRECTORY_PICTURES};
        int[] marks={R.drawable.ic_download,R.drawable.ic_document,R.drawable.ic_photo};
        for(int i=0;i<names.length;i++){
            String path=normalizeFolderPath(new File(shared,folders[i]).getAbsolutePath());
            if(!"/".equals(path))drawer.action(names[i],marks[i],path.equals(folderScope),()->openDrawerFolder(path,false));
        }
        drawer.action(getString(R.string.home_recent_saved),R.drawable.ic_history,false,()->showFolderHistory(anchor));
        drawer.action(getString(R.string.home_folder_tree),R.drawable.ic_storage_drawer_folder,false,this::showStorageExplorer);
        if(index.isRootEnabled()||TerminalWorkbenchActivity.rootOffered()){
            drawer.section(getString(R.string.home_root));
            drawer.action(getString(R.string.root_apps),R.drawable.ic_container,false,this::showRootPlaces);
            if(TerminalHandoff.target(this)!=null)drawer.action(getString(R.string.root_termux),R.drawable.ic_terminal_prompt,
                    (RootPlaces.TERMUX+"/home").equals(folderScope),()->openPlace(RootPlaces.TERMUX+"/home"));
            drawer.action(getString(R.string.home_device_root),R.drawable.ic_root,"/".equals(folderScope),()->openPlace("/"));
        }
        drawer.section(getString(R.string.drawer_more));
        drawer.action(getString(R.string.home_storage_overview),R.drawable.ic_widget_storage,false,this::showStorageOverview);
        drawer.action(getString(R.string.home_two_pane_files),R.drawable.ic_two_pane_files,false,this::showDualPane);
        drawer.action(getString(R.string.home_workspace_tabs),R.drawable.ic_workspaces,false,()->showWorkspaceMenu(anchor));
        drawer.section(getString(R.string.today));
        readToday(drawer);
        drawer.show();
    }
    private TodayPage today;
    private boolean openToday;
    private void showToday(){
        if(isFinishing()||isDestroyed())return;
        if(activeSheet!=null)activeSheet.dismiss();
        TodayPage page=new TodayPage(this,prefs,new TodayPage.Host(){
            @Override public void recent(){leaveToday();openRecent();}
            @Override public void cleaner(){leaveToday();showCleaner(CleanerSheet.Mode.TEMP_CACHE);}
            @Override public String free(){return railFree;}
            @Override public List<FileEntry> files(){FileIndex.State now=index.getState();return index.isCurrentStorage(now)&&now.loaded?now.entries:Collections.emptyList();}
            @Override public boolean root(){return index.isRootEnabled();}
            @Override public void open(FileEntry entry,List<FileEntry> among){
                if(!entry.directory){prepareFilePreview(entry,among);return;}
                leaveToday();openDrawerFolder(entry.path(),false);
            }
            /** The menu every file has in the app. What needs the list of files goes there first. */
            @Override public void more(FileEntry entry,View anchor){
                FileHoldActions.Target same=fileTarget(anchor,entry);
                itemActions.begin(new FileHoldActions.Target(anchor,entry,false,true,action->{
                    if("Open".equals(action)&&entry.directory||"Select items".equals(action)){leaveToday();openDrawerFolder(entry.directory&&"Open".equals(action)?entry.path():entry.parent,false);return;}
                    if("Open".equals(action)){prepareFilePreview(entry,Collections.singletonList(entry));return;}
                    same.action.accept(action);
                    if(activeSheet==null||activeSheet!=pageSheet)activeSheet=today==null?activeSheet:pageSheet;
                }));
            }
            @Override public ThumbnailLoader thumbnails(){return thumbnails;}
            @Override public DeviceSearch device(){return deviceSearch;}
            @Override public void show(DeviceSearch.Result result){
                if(result.domain!=DeviceSearch.APPS){DeviceDetails.open(MainActivity.this,result,closed->{});return;}
                Intent launch=getPackageManager().getLaunchIntentForPackage(result.packageName);
                if(launch!=null)TodayFeed.open(MainActivity.this,launch);
            }
            @Override public List<TodaySearch.Find> places(){return findable();}
            @Override public void everywhere(String words){leaveToday();applyWorkspaceDestination(AnythingWidgetProvider.SEARCH,null,words);}
            @Override public void changed(){if(today!=null)today.done();}
        });
        today=page;
        page.sheet.setOnDismissListener(d->{page.close();if(today==page)today=null;if(activeSheet==page.sheet)activeSheet=null;});
        openPage(page.sheet,"today");
    }
    private void leaveToday(){if(today!=null)today.sheet.dismiss();else if(activeSheet!=null)activeSheet.dismiss();}
    /** What the search on Today can open inside the app: every tab, tool and setting. */
    private List<TodaySearch.Find> findable(){
        List<TodaySearch.Find> all=new ArrayList<>();
        String app=getString(R.string.find_in_app);
        for(CurveTabs.Tab tab:railTabs())if(!"today".equals(tab.id)&&!"map".equals(tab.id))
            all.add(new TodaySearch.Find(tab.icon,tab.label,app,()->{if(!tab.leaves)leaveToday();tab.open.run();}));
        Object[][] tools={
                {R.drawable.ic_storage_map,R.string.home_storage_map,(Runnable)()->{leaveToday();showStorageExplorer();}},
                {R.drawable.ic_widget_storage,R.string.home_storage_overview,(Runnable)()->{leaveToday();showStorageOverview();}},
                {R.drawable.ic_type_word,R.string.tools_pdf,(Runnable)()->startActivity(new Intent(this,PdfToWordActivity.class))},
                {R.drawable.ic_type_photo,R.string.pdf_from_photos,(Runnable)()->startActivity(PdfToWordActivity.fromPhotos(this))},
                {R.drawable.ic_type_book,R.string.home_study,(Runnable)()->startActivity(new Intent(this,StudyActivity.class))},
                {R.drawable.ic_note,R.string.notes_title,(Runnable)()->startActivity(NotesActivity.home(this))},
                {R.drawable.ic_connected_folder,R.string.connected_tools_title,(Runnable)()->{leaveToday();showConnectedFolders(null,false);}},
                {R.drawable.ic_archive,R.string.zip_tools_title,(Runnable)()->startActivity(new Intent(this,ZipWorkspaceActivity.class))},
                {R.drawable.ic_type_audio,R.string.tools_sound,(Runnable)()->startActivity(new Intent(this,PcmWavEditorActivity.class))},
                {R.drawable.ic_duplicate_finder,R.string.tools_duplicates,(Runnable)()->{leaveToday();showCleaner(CleanerSheet.Mode.DUPLICATES);}},
                {R.drawable.ic_device_info,R.string.home_device_info,(Runnable)this::openDeviceInfo},
                {R.drawable.ic_calculator,R.string.handy_calculator,(Runnable)()->CalculatorSheet.show(this)},
                {R.drawable.ic_terminal_prompt,R.string.term_title,(Runnable)()->startActivity(new Intent(this,TerminalWorkbenchActivity.class))},
                {R.drawable.ic_bookmark,R.string.plan_booking,(Runnable)()->PlanSheet.booking(this,false)}};
        for(Object[] tool:tools)all.add(new TodaySearch.Find((Integer)tool[0],getString((Integer)tool[1]),app,(Runnable)tool[2]));
        for(SettingsScreen.Page page:settingsPages()){
            Runnable show=()->{SettingsScreen screen=new SettingsScreen(this,settingsPages(),page.id,0);settingsScreen=screen;
                screen.sheet().setOnDismissListener(closed->{if(settingsScreen==screen)settingsScreen=null;});screen.sheet().show();};
            all.add(new TodaySearch.Find(page.icon,page.title,getString(R.string.find_settings),show));
            for(SettingsScreen.Row row:page.rows)all.add(new TodaySearch.Find(row.icon==0?page.icon:row.icon,row.label,getString(R.string.find_settings)+" \u00b7 "+page.title,show));
        }
        return all;
    }
    private void leavePage(){if(activeSheet!=null)activeSheet.dismiss();}
    private void readToday(StorageDrawer drawer){
        submitFileAction(()->{
            List<TodayFeed.Item> today=TodayFeed.read(this,prefs,this::openRecent,()->{});
            ui.post(()->{if(!isDestroyed()&&storageDrawer==drawer)drawer.feed(today);});
        });
    }
    private void showRootPlaces(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=RootPlaces.page(this,this::showRootPlaces,this::openPlace);
        sheet.setOnDismissListener(d->{if(activeSheet==sheet)activeSheet=null;});
        openPage(sheet,"root");
    }
    /** Cleaner, Tools, Root and the like stand beside Files as pages with the same tab bar. */
    private String pageId;
    private void openPage(AppSheet sheet,String id){
        activeSheet=pageSheet=sheet;pageId=id;
        if(prefs.getBoolean(RAIL,true)){
            CurveTabs rail=new CurveTabs(this,theme);
            List<CurveTabs.Tab> tabs=new ArrayList<>();
            for(CurveTabs.Tab tab:railTabs()){
                CurveTabs.Tab here=new CurveTabs.Tab(tab.id,tab.label,tab.icon,tab.place,false,()->{
                    if(tab.id.equals(id))return;
                    // The browser is a window of its own; closing it comes back to this page.
                    if(tab.leaves){tab.open.run();return;}
                    // The next page is up before this one goes, so nothing flashes between them.
                    if(activeSheet==sheet)activeSheet=null;
                    tab.open.run();
                    ui.postDelayed(()->{if(!isDestroyed())sheet.dismiss();},80);
                });
                here.spoken=tab.spoken;here.leaves=tab.leaves;tabs.add(here);
            }
            rail.show(tabs,id);pageRail=rail;
            if(railPart>=0)rail.storage(railPart,railColor);
            sheet.page(rail);
            ui.postDelayed(tabRail::recentre,400);
        }
        sheet.show();
    }
    private CurveTabs pageRail;
    private AppSheet pageSheet;
    private float railPart=-1;
    private int railColor;
    /** Shared storage keeps its own history and volume; anything else is only reachable as root. */
    /** The folder the Root tab opened, and what the file list showed before it. */
    private String rootPlace;
    private Bundle beforeRoot;
    private final Runnable restoreFiles=()->{
        Bundle before=beforeRoot;rootPlace=null;beforeRoot=null;
        if(before==null||isDestroyed()||workspaces.isEmpty())return;
        workspaces.set(workspace,before);showWorkspace(workspace);
    };
    /** Folders of the Root tab use the same list as Files, but belong to Root: Back leads to its page. */
    private void enterRootPlace(String path){
        ui.removeCallbacks(restoreFiles);
        if(rootPlace==null){saveCurrentWorkspace();if(!workspaces.isEmpty())beforeRoot=new Bundle(workspaces.get(workspace));}
        rootPlace=null;
        openDrawerFolder(path,!isInside(path,internalStoragePath()));
        folderHistory.clear();rootPlace=folderScope;
        updateSearchControls();updateRail();
    }
    private boolean atRootPlace(){
        return rootPlace!=null&&isFileManager()&&!mapSearchResults&&(rootPlace.equals(folderScope)||!canLeaveFolder());
    }
    private void leaveRootPlace(){
        clearSelection();if(livePreview!=null)livePreview.hide();
        RootPlaces.back=true;showRootPlaces();
        // Under the page, where the change is not seen.
        ui.removeCallbacks(restoreFiles);ui.postDelayed(restoreFiles,320);
    }
    /** Another tab was chosen, so the list starts from that tab again. */
    private void forgetRootPlace(){
        ui.removeCallbacks(restoreFiles);
        if(rootPlace==null)return;
        rootPlace=null;beforeRoot=null;folderHistory.clear();browseRestore=null;
        // chooseLocation then starts clean instead of leading back into the root folder.
        rootHome="/";
    }
    private void openPlace(String path){
        path=normalizeFolderPath(path);
        boolean shared=isInside(path,internalStoragePath())&&!path.contains("/Android/");
        if(shared&&!index.isRootEnabled()){openDrawerFolder(path,false);return;}
        if(index.isRootEnabled()){enterRootPlace(path);return;}
        String wanted=path;
        AppSheet ask=new AppSheet(this,getString(R.string.root_turn_on));
        ask.content.addView(ask.text(getString(R.string.root_turn_on_detail),15,ask.theme.muted));
        ask.action(getString(R.string.root_not_now),false,false,null);
        ask.action(getString(R.string.root_turn_on_do),true,false,()->{switchStorage(true);enterRootPlace(normalizeFolderPath(wanted));});
        activeSheet=ask;ask.show();
    }
    private AppSheet toolsParent;
    private void showAnythingTools(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet tools=new AppSheet(this,MainActivity.this.getString(R.string.home_anything_tools),true);
        toolsParent=tools;
        tools.setOnDismissListener(d->{if(activeSheet==tools)activeSheet=null;if(toolsParent==tools)toolsParent=null;});
        toolGroup(tools,R.string.tools_documents);
        if(BuildConfig.DEBUG)toolRow(tools,MainActivity.this.getString(R.string.home_scan_documents),MainActivity.this.getString(R.string.home_capture_or_import_pages_and_save_a_pdf),R.drawable.ic_document,
                GroupedSurface.START,()->startActivity(LocalScannerEntry.open(this,folderScope)));
        toolRow(tools,getString(R.string.tools_pdf),MainActivity.this.getString(R.string.home_turn_selectable_pdf_text_into_a_new_editable),R.drawable.ic_type_word,
                GroupedSurface.SOFT,()->startActivity(new Intent(this,PdfToWordActivity.class)));
        toolRow(tools,MainActivity.this.getString(R.string.home_study),MainActivity.this.getString(R.string.home_create_import_and_review_local_flashcards),R.drawable.ic_type_book,
                GroupedSurface.SOFT,()->startActivity(new Intent(this,StudyActivity.class)));
        toolRow(tools,getString(R.string.notes_title),getString(R.string.tools_notes_detail),R.drawable.ic_note,
                GroupedSurface.END,()->startActivity(NotesActivity.home(this)));
        boolean offlineText=OfflineOcr.unavailable()==null,wordExport=PdfToWordActivity.available();
        if(!offlineText||!wordExport){
            int status=!offlineText&&!wordExport?R.string.navigation_ocr_and_word_unavailable
                    :!offlineText?R.string.navigation_ocr_unavailable:R.string.navigation_word_unavailable;
            TextView capability=tools.text(getString(status),13,tools.theme.muted);
            capability.setPaddingRelative(dp(12),dp(5),dp(12),dp(1));
            tools.content.addView(capability);
        }
        toolGroup(tools,R.string.tools_files);
        toolRow(tools,getString(R.string.tools_browser),MainActivity.this.getString(R.string.home_search_google_open_https_pages_and_manage_downloads),R.drawable.ic_navigation_globe,
                GroupedSurface.START,()->startActivity(BrowserActivity.openBrowser(this)));
        toolRow(tools,getString(R.string.connected_tools_title),getString(R.string.connected_tools_detail),R.drawable.ic_connected_folder,
                GroupedSurface.SOFT,()->showConnectedFolders(null,false));
        toolRow(tools,getString(R.string.zip_tools_title),getString(R.string.zip_tools_detail),R.drawable.ic_archive,
                GroupedSurface.END,()->startActivity(new Intent(this,ZipWorkspaceActivity.class)));
        toolRow(tools,getString(R.string.tools_sound),getString(R.string.tools_sound_detail),R.drawable.ic_type_audio,
                GroupedSurface.SOFT,()->startActivity(new Intent(this,PcmWavEditorActivity.class)));
        toolRow(tools,getString(R.string.pdf_from_photos),getString(R.string.pdf_from_photos),R.drawable.ic_type_photo,
                GroupedSurface.SOFT,()->startActivity(PdfToWordActivity.fromPhotos(this)));
        toolRow(tools,getString(R.string.tools_duplicates),getString(R.string.tools_duplicates),R.drawable.ic_duplicate_finder,
                GroupedSurface.SOFT,()->{showCleaner(CleanerSheet.Mode.DUPLICATES);});
        toolGroup(tools,R.string.tools_phone);
        toolRow(tools,MainActivity.this.getString(R.string.home_device_info),MainActivity.this.getString(R.string.home_check_charging_battery_readings_storage_and_hardware),R.drawable.ic_device_info,
                GroupedSurface.START,this::openDeviceInfo);
        toolRow(tools,getString(R.string.handy_calculator),getString(R.string.handy_calculator),R.drawable.ic_calculator,
                GroupedSurface.SOFT,()->CalculatorSheet.show(this));
        if(LocalScriptEntry.AVAILABLE)toolRow(tools,LocalScriptEntry.LABEL,MainActivity.this.getString(R.string.home_review_and_run_supported_built_ins_no_shell),R.drawable.ic_scripts_run,
                GroupedSurface.SOFT,R.string.navigation_scripts_scope,()->LocalScriptEntry.open(this));
        toolRow(tools,getString(R.string.term_title),MainActivity.this.getString(R.string.home_use_local_built_ins_or_open_termux_without),R.drawable.ic_terminal_prompt,
                BuildConfig.DEBUG?GroupedSurface.SOFT:GroupedSurface.END,R.string.navigation_terminal_scope,
                ()->startActivity(new Intent(this,TerminalWorkbenchActivity.class)));
        if(BuildConfig.DEBUG)toolRow(tools,MainActivity.this.getString(R.string.home_local_terminal_lab),MainActivity.this.getString(R.string.home_open_an_explicit_foreground_app_shell_or_fixed),R.drawable.ic_terminal_lab,
                GroupedSurface.END,R.string.navigation_terminal_lab_scope,
                ()->startActivity(new Intent().setClassName(this,"dev.fastsearch.android.LocalTerminalActivity")));
        android.widget.ScrollView toolScroll=new android.widget.ScrollView(this);toolScroll.setVerticalScrollBarEnabled(false);
        LinearLayout all=new LinearLayout(this);all.setOrientation(LinearLayout.VERTICAL);
        while(tools.content.getChildCount()>0){View next=tools.content.getChildAt(0);tools.content.removeViewAt(0);all.addView(next);}
        toolScroll.addView(all);tools.content.addView(toolScroll,new LinearLayout.LayoutParams(-1,-1));
        openPage(tools,"tools");
    }
    private void toolRow(AppSheet tools,String title,String description,int icon,int edges,Runnable action){
        toolRow(tools,title,description,icon,edges,0,action);
    }
    /** One tile under the current heading: the shape says what kind of tool it is, the name says which. */
    private void toolRow(AppSheet tools,String title,String description,int icon,int edges,int scope,Runnable action){
        android.widget.GridLayout grid=(android.widget.GridLayout)tools.content.getChildAt(tools.content.getChildCount()-1);
        LinearLayout card=new LinearLayout(this){
            @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        };
        card.setOrientation(LinearLayout.VERTICAL);card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(6),dp(14),dp(6),dp(12));card.setMinimumHeight(dp(116));
        int tone=IconShape.tone(this,icon);
        ImageView mark=new ImageView(this);mark.setImageDrawable(IconShape.of(this,tools.theme,icon,50));mark.setDuplicateParentStateEnabled(true);
        card.addView(mark,new LinearLayout.LayoutParams(dp(50),dp(50)));IconShape.springy(card);
        TextView name=tools.text(title,13,tools.theme.ink);
        name.setTypeface(getResources().getFont(R.font.inter_medium));name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);name.setPadding(0,dp(8),0,0);
        card.addView(name,new LinearLayout.LayoutParams(-1,-2));
        for(int i=0;i<card.getChildCount();i++)card.getChildAt(i).setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        String use=scope!=0?getString(scope):description;
        card.setContentDescription(title+". "+use);card.setTooltipText(use);
        card.setFocusable(true);card.setOnClickListener(v->action.run());
        card.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf((tools.theme.ink&0x00FFFFFF)|0x24000000),
                AppSheet.shape(IconShape.card(tools.theme,tone),dp(24)),AppSheet.shape(-1,dp(24))));
        android.widget.GridLayout.LayoutParams cell=new android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED,android.widget.GridLayout.FILL),
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED,1f));
        cell.width=0;cell.setMargins(dp(4),dp(4),dp(4),dp(4));grid.addView(card,cell);
    }
    private void toolGroup(AppSheet tools,int title){
        TextView heading=tools.text(getString(title),13,tools.theme.muted);
        heading.setTypeface(getResources().getFont(R.font.inter_medium));
        heading.setPaddingRelative(dp(6),dp(tools.content.getChildCount()==0?0:12),0,dp(4));
        if(Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
        tools.content.addView(heading);
        android.widget.GridLayout grid=new android.widget.GridLayout(this);grid.setColumnCount(3);
        tools.content.addView(grid,new LinearLayout.LayoutParams(-1,-2));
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
        volumes.add(new StorageOverview.Volume(MainActivity.this.getString(R.string.home_internal_storage),primary,capacity));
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
        forgetRootPlace();
        if(mapSearchResults)setStorageMap(false);
        if(!storageMap&&!isFileManager())category.setSelection(FILE_MANAGER);
        chooseLocation(path,root);
    }
    private void addDrawerVolume(StorageDrawer drawer,String label,String path,String capacityPath){
        StorageDrawer.Volume card=drawer.volume(label,path.equals(folderScope),()->openDrawerFolder(path,false));
        try{fileActions.execute(()->{
            String amount=null,description=getString(R.string.home_space_information_unavailable);float part=0;
            try{
                android.os.StatFs fs=new android.os.StatFs(capacityPath);
                long total=fs.getTotalBytes(),free=Math.max(0,Math.min(total,fs.getAvailableBytes()));
                if(total>0){
                    part=(total-free)/(float)total;amount=getString(R.string.drawer_free,size(free));
                    description=getString(R.string.drawer_used_of,size(total-free),size(total));
                }
            }catch(RuntimeException unavailable){/* Some volumes are unavailable without a grant. */}
            String value=description,headline=amount;float fraction=part;
            ui.post(()->{if(isDestroyed()||storageDrawer!=drawer)return;if(headline==null)card.unavailable(value);else card.update(headline,value,fraction);});
        });}catch(RejectedExecutionException ended){card.unavailable(getString(R.string.home_space_information_unavailable));}
    }
    private void chooseLocation(String path,boolean root){
        if(root||overviewVolumeRoot!=null&&!isInside(path,overviewVolumeRoot))overviewVolumeRoot=null;
        boolean leavingRoot=!root&&(rootHome!=null||"/".equals(folderScope));
        rootHome=root?"/":null;
        if(root||leavingRoot){folderHistory.clear();folderScope=null;}
        navigateFolder(path,!root&&!leavingRoot);
    }
    private void chooseStartLocation(){String[] labels={MainActivity.this.getString(R.string.home_internal_storage),MainActivity.this.getString(R.string.home_root),MainActivity.this.getString(R.string.home_last_location)};
        ArrayAdapter<String> choices=new ArrayAdapter<String>(this,android.R.layout.select_dialog_singlechoice,labels){
            private void look(android.widget.CheckedTextView row){row.setTypeface(getResources().getFont(R.font.inter));row.setTextSize(15);row.setTextColor(theme.ink);row.setCheckMarkDrawable(null);
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(Controls.choiceMark(MainActivity.this,theme),null,null,null);row.setCompoundDrawablePadding(dp(12));}
            @Override public boolean areAllItemsEnabled(){return false;}
            @Override public boolean isEnabled(int position){return position!=1||index.isRootEnabled();}
            @Override public View getView(int position,View recycled,ViewGroup parent){View row=super.getView(position,recycled,parent);
                if(row instanceof android.widget.CheckedTextView)look((android.widget.CheckedTextView)row);
                row.setEnabled(isEnabled(position));row.setAlpha(isEnabled(position)?1f:.38f);return row;}
        };
        new AnythingDialog(this).setTitle(MainActivity.this.getString(R.string.home_start_location)).setSingleChoiceItems(choices,prefs.getInt("startLocation",2),(dialog,which)->{
            prefs.edit().putInt("startLocation",which).apply();dialog.dismiss();}).setNegativeButton(MainActivity.this.getString(R.string.home_cancel),null).show();
    }
    private boolean canGoUp(){return atRootPlace()||canLeaveFolder();}
    private boolean canLeaveFolder(){return atOverviewVolume()||(folderScope!=null&&!folderScope.equals(rootHome)
            &&(!folderHistory.isEmpty()||parentFolder()!=null));}
    private String parentFolder(){
        if(folderScope==null||folderScope.equals(rootHome)||folderScope.equals(internalStoragePath())
                ||removableLocations().containsValue(folderScope))return null;
        File parent=new File(folderScope).getParentFile();
        return parent==null?null:parent.getPath();
    }
    private void backFolder(){if(!canGoUp())return;
        if(atRootPlace()){leaveRootPlace();return;}
        revealedPreviewPath=null;clearSelection();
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
        holdRows();
        String input=browseRestore.getString("query","");
        if(!query.getText().toString().equals(input))query.setText(input);else runSearch();saveBrowseLocation();}
    private void restoreBrowsePosition(Bundle location){if(location==null)return;
        int position=location.getInt("position",0);String anchor=location.getString("anchor");
        boolean found=false;
        if(anchor!=null)for(int i=0;i<adapter.items.size();i++)if(adapter.items.get(i).pathEquals(anchor)){position=adapter.devices.size()+i;found=true;break;}
        if(!found&&anchor!=null&&anchor.equals(revealedPreviewPath)){
            revealedPreviewPath=null;toast(MainActivity.this.getString(R.string.home_this_file_is_not_visible_in_the_folder));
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
    private GradientDrawable background(int color,int radius){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(ExpressivePalette.corner(dp(radius)));return d;}
    private int barIcon;
    private ImageButton icon(int resource,String description){barIcon=resource;ImageButton b=new ImageButton(this);b.setImageResource(resource);
        IconShape.quiet(b,theme,resource,theme.glyphInk());b.setContentDescription(description);b.setTooltipText(description);b.setPadding(dp(12),dp(12),dp(12),dp(12));
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));return b;}
    private LinearLayout iconGroup(){
        LinearLayout group=row();
        group.setBackground(DesignSystem.iconGroupSurface(this,theme));
        group.setPadding(0,0,0,0);
        return group;
    }
    private void addGroupedIcon(LinearLayout group,ImageButton button){
        // The shape set by icon() is what the group shows; it only needs a resting state.
        IconShape.tonal(button,theme,barIcon);
        group.addView(button);
    }
    private Button button(String value){Button b=DesignSystem.action(this,theme,false);b.setText(value);return b;}
    private void haptic(View v){if(prefs.getBoolean("haptics",true))v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);}
    private void buildUi(){
        LinearLayout root=new LinearLayout(this){
            // The preview above the list gives up height exactly as far as the list is scrolled.
            @Override public boolean onStartNestedScroll(View child,View target,int axes){
                return target==results&&(axes&View.SCROLL_AXIS_VERTICAL)!=0
                        &&(livePreview!=null&&livePreview.isOpen()||folderPlaces!=null&&folderPlaces.getVisibility()==View.VISIBLE);
            }
            @Override public void onNestedPreScroll(View target,int dx,int dy,int[] consumed){
                if(dy<=0)return;
                int cards=folderPlaces.scroll(dy);
                consumed[1]=cards+livePreview.scroll(dy-cards);
            }
            @Override public void onNestedScroll(View target,int dx,int dy,int leftX,int leftY){
                if(leftY<0)folderPlaces.scroll(leftY-livePreview.scroll(leftY));
            }
            @Override public boolean onNestedPreFling(View target,float x,float y){
                if(y>0||!target.canScrollVertically(-1)){livePreview.finish(y);folderPlaces.finish(y);}
                return false;
            }
            @Override public void onStopNestedScroll(View target){super.onStopNestedScroll(target);livePreview.finish(0);folderPlaces.finish(0);}
        };root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(theme.surface);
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
        query.setHint(MainActivity.this.getString(R.string.home_search_hint));query.setContentDescription(BuildConfig.SMS_ENABLED?MainActivity.this.getString(R.string.home_search_files_apps_contacts_and_sms):MainActivity.this.getString(R.string.home_search_files_apps_and_contacts));query.setThreshold(1);
        query.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        query.setDropDownBackgroundDrawable(AppSheet.shape(theme.selected,dp(20)));query.setDropDownVerticalOffset(dp(4));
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
        locationsButton=icon(R.drawable.ic_sidebar,MainActivity.this.getString(R.string.home_open_sidebar));locationsButton.setId(R.id.browse_locations);locationsButton.setOnClickListener(this::showLocations);
        IconShape.tonal(locationsButton,theme,R.drawable.ic_sidebar);
        searchField.addView(locationsButton,new FrameLayout.LayoutParams(dp(48),-1,Gravity.START));
        clearSearch=icon(R.drawable.ic_close,MainActivity.this.getString(R.string.home_clear_search));clearSearch.setId(R.id.clear_search);
        clearSearch.setVisibility(View.GONE);clearSearch.setOnClickListener(v->clearSearchOrFolder());
        clearSearch.setOnLongClickListener(v->{showClearOptions();return true;});
        DesignSystem.groupIcon(clearSearch,theme);
        searchField.addView(clearSearch,new FrameLayout.LayoutParams(dp(48),-1,Gravity.END));
        search.addView(searchField,new LinearLayout.LayoutParams(0,dp(48),1));
        refresh=icon(R.drawable.ic_refresh,MainActivity.this.getString(R.string.home_refresh_index));refresh.setId(R.id.refresh);
        refresh.setOnClickListener(v->{haptic(v);rootWatchFailedScope=null;if(isFolderView()&&!mapSearchResults)updateFiles();
            else if(isDeviceCategory(category.getSelectedItemPosition())){deviceSearch.invalidateApps();runSearch();}
            else if(state.scanning)index.cancelScan();else startIndexing();});addGroupedIcon(searchActions,refresh);
        ImageButton windows=icon(R.drawable.ic_windows,MainActivity.this.getString(R.string.home_switch_windows));windows.setId(R.id.workspace_switcher);
        windows.setOnClickListener(this::showWorkspaceMenu);
        // The extra preview button needs this room, or the category name is cut short.
        boolean windowInTools=getResources().getConfiguration().screenWidthDp>=480;
        if(!windowInTools)addGroupedIcon(searchActions,windows);
        ImageButton overflow=icon(R.drawable.ic_more_vertical,MainActivity.this.getString(R.string.home_more_actions));overflow.setId(R.id.overflow);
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
        previewDock=row();previewDock.setPadding(dp(6),0,dp(4),0);previewDock.setBackground(background(theme.card,14));
        resumePreview=button(MainActivity.this.getString(R.string.home_resume_preview));resumePreview.setId(R.id.preview_resume);resumePreview.setAllCaps(false);
        resumePreview.setSingleLine();resumePreview.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        resumePreview.setContentDescription(MainActivity.this.getString(R.string.home_resume_minimized_preview));
        resumePreview.setOnClickListener(v->restoreMinimizedPreview());previewDock.addView(resumePreview,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton discardPreview=icon(R.drawable.ic_close,MainActivity.this.getString(R.string.home_close_minimized_preview));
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
        {
            // The same arrow the other pickers have, without a box in the bar.
            android.graphics.drawable.Drawable arrow=getDrawable(R.drawable.ic_chevron_right).mutate();arrow.setTint(theme.muted);
            android.graphics.drawable.RotateDrawable down=new android.graphics.drawable.RotateDrawable();
            down.setDrawable(arrow);down.setFromDegrees(90);down.setToDegrees(90);down.setLevel(1);
            android.graphics.drawable.LayerDrawable face=new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{down});
            face.setLayerSize(0,dp(18),dp(18));face.setLayerGravity(0,Gravity.END|Gravity.CENTER_VERTICAL);face.setLayerInsetEnd(0,dp(1));
            category.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),face,background(Color.WHITE,24)));
            category.setPaddingRelative(0,0,dp(19),0);
        }
        category.setId(R.id.category);category.setContentDescription(MainActivity.this.getString(R.string.home_search_category));
        category.setAdapter(new CategoryAdapter());category.setTooltipText(MainActivity.this.getString(R.string.home_hold_to_choose_file_types));
        category.setOnLongClickListener(v->{chooseTypes();return true;});controls.addView(category,new LinearLayout.LayoutParams(0,dp(48),1));
        subtypeButton=icon(R.drawable.ic_subtype,MainActivity.this.getString(R.string.home_file_extensions));subtypeButton.setId(R.id.file_subtypes);subtypeButton.setVisibility(View.GONE);
        IconShape.tonal(subtypeButton,theme,R.drawable.ic_subtype);subtypeButton.setOnClickListener(v->showSubtypes(false));controls.addView(subtypeButton);
        LinearLayout toolActions=iconGroup();
        viewMode=icon(R.drawable.ic_list,MainActivity.this.getString(R.string.home_change_view));viewMode.setId(R.id.view_mode);viewMode.setOnClickListener(this::chooseView);addGroupedIcon(toolActions,viewMode);
        gridSelect=icon(R.drawable.ic_select,getString(R.string.home_select_multiple_files));
        gridSelect.setId(R.id.grid_select);
        gridSelect.setVisibility(View.GONE);
        gridSelect.setOnClickListener(this::startGridSelection);
        addGroupedIcon(toolActions,gridSelect);
        sortButton=icon(R.drawable.ic_sort,MainActivity.this.getString(R.string.home_sort_results));sortButton.setId(R.id.sort);sortButton.setOnClickListener(this::showSort);addGroupedIcon(toolActions,sortButton);
        livePreviewOn=prefs.getBoolean("livePreview",false);
        livePreviewToggle=icon(R.drawable.ic_preview_focus,getString(R.string.live_preview_toggle));
        livePreviewToggle.setActivated(livePreviewOn);
        livePreviewToggle.setOnClickListener(v->setLivePreview(!livePreviewOn));
        addGroupedIcon(toolActions,livePreviewToggle);
        optionsButton=icon(R.drawable.ic_options,MainActivity.this.getString(R.string.home_search_options));optionsButton.setId(R.id.search_options);optionsButton.setOnClickListener(v->searchOptions());addGroupedIcon(toolActions,optionsButton);updateSearchOptionsBadge();
        pasteButton=icon(R.drawable.ic_paste,MainActivity.this.getString(R.string.home_paste_files));pasteButton.setId(R.id.paste);pasteButton.setOnClickListener(v->paste());if(windowInTools)addGroupedIcon(toolActions,windows);addGroupedIcon(toolActions,pasteButton);
        // Keep the grid commands in the existing toolbar. On narrow screens secondary
        // actions can scroll without squeezing the category or shrinking touch targets.
        HorizontalScrollView actionsViewport=new HorizontalScrollView(this){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int available=MeasureSpec.getSize(widthSpec);
                if(MeasureSpec.getMode(widthSpec)!=MeasureSpec.UNSPECIFIED)
                    widthSpec=MeasureSpec.makeMeasureSpec(Math.max(0,available-dp(88)),MeasureSpec.AT_MOST);
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        actionsViewport.addView(toolActions,new FrameLayout.LayoutParams(-2,dp(48)));
        controls.addView(actionsViewport,new LinearLayout.LayoutParams(-2,dp(48)));root.addView(controls);
        selectionBar=row();selectionBar.setId(R.id.selection_bar);selectionBar.setBackgroundColor(CHROME);selectionBar.setVisibility(View.GONE);
        selectionBar.setPadding(dp(4),0,dp(4),0);LinearLayout chosenActions=iconGroup();
        ImageButton close=icon(R.drawable.ic_close,MainActivity.this.getString(R.string.home_clear_selection));close.setOnClickListener(v->clearSelection());selectionBar.addView(close);
        selectionCount=text("",15);selectionCount.setTypeface(getResources().getFont(R.font.inter_semibold));selectionCount.setGravity(Gravity.CENTER_VERTICAL);
        selectionCount.setId(R.id.selection_count);selectionCount.setSingleLine();selectionBar.addView(selectionCount,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton select=icon(R.drawable.ic_select,MainActivity.this.getString(R.string.home_selection_options));select.setOnClickListener(this::selectionMenu);addGroupedIcon(chosenActions,select);
        if(getResources().getConfiguration().screenWidthDp>=360){
            ImageButton share=icon(R.drawable.ic_share,MainActivity.this.getString(R.string.home_share_selected_files));share.setOnClickListener(v->shareSelection());addGroupedIcon(chosenActions,share);
        }
        ImageButton copy=icon(R.drawable.ic_copy,MainActivity.this.getString(R.string.home_copy_selected_files));copy.setOnClickListener(v->saveClipboard(false));addGroupedIcon(chosenActions,copy);
        ImageButton cut=icon(R.drawable.ic_cut,MainActivity.this.getString(R.string.home_move_selected_files));cut.setOnClickListener(v->saveClipboard(true));addGroupedIcon(chosenActions,cut);
        ImageButton delete=icon(R.drawable.ic_delete,MainActivity.this.getString(R.string.home_delete_selected_files));delete.setId(R.id.delete);delete.setOnClickListener(v->deleteSelection());addGroupedIcon(chosenActions,delete);selectionBar.addView(chosenActions);root.addView(selectionBar);
        progress=WaveBar.create(this);progress.setIndeterminate(true);
        root.addView(progress,new LinearLayout.LayoutParams(-1,dp(6)));progress.setVisibility(View.GONE);
        message=text("",12);message.setPadding(dp(12),dp(6),dp(12),dp(6));message.setBackgroundColor(theme.warning);message.setVisibility(View.GONE);root.addView(message);
        modeDots=new ModeDots(this,theme);
        root.addView(modeDots,new LinearLayout.LayoutParams(-1,dp(8)));
        folderBar=row();folderBar.setBackgroundColor(CHROME);folderBar.setVisibility(View.GONE);
        folderUp=icon(R.drawable.ic_back,MainActivity.this.getString(R.string.home_parent_folder));folderUp.setOnClickListener(v->backFolder());folderBar.addView(folderUp);
        folderPath=text("",13);folderPath.setSingleLine();folderPath.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        folderPath.setPadding(dp(4),0,dp(12),0);folderBar.addView(folderPath,new LinearLayout.LayoutParams(0,dp(40),1));
        folderPath.setOnClickListener(v->editFolderPath());
        folderTrail=new PathTrail(this,theme,path->navigateFolder(path,true),this::editFolderPath);
        folderBar.addView(folderTrail,new LinearLayout.LayoutParams(0,dp(48),1));
        newFolderButton=icon(R.drawable.ic_new_folder,getString(R.string.home_new_folder));
        newFolderButton.setOnClickListener(v->createFolder());
        addGroupedIcon(folderBar,newFolderButton);
        folderHistoryButton=icon(R.drawable.ic_history,MainActivity.this.getString(R.string.home_folder_history));
        folderHistoryButton.setOnClickListener(this::showFolderHistory);
        addGroupedIcon(folderBar,folderHistoryButton);
        mapListButton=icon(R.drawable.ic_storage_map,MainActivity.this.getString(R.string.home_show_storage_map));
        mapListButton.setOnClickListener(v->{if(mapSearchResults)setStorageMap(false);else selectBrowseMode(storageMap?1:2);});
        mapListButton.setOnLongClickListener(v->{if(!storageMap)return false;showMapList(!mapList);return true;});
        addGroupedIcon(folderBar,mapListButton);
        root.addView(folderBar);
        folderOverview=text("",12);folderOverview.setTextColor(MUTED);
        folderOverview.setPadding(dp(12),dp(5),dp(12),dp(5));folderOverview.setVisibility(View.GONE);
        root.addView(folderOverview,new LinearLayout.LayoutParams(-1,-2));
        mapLegend=row();mapLegend.setPadding(dp(6),dp(2),dp(6),dp(2));
        mapLegend.setVisibility(View.GONE);root.addView(mapLegend);
        mapSizeKey=row();mapSizeKey.setGravity(Gravity.CENTER_VERTICAL);
        mapSizeKey.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mapLegend.addView(mapSizeKey,new LinearLayout.LayoutParams(0,dp(48),1));
        mapLayoutToggle=text(MainActivity.this.getString(R.string.home_list),12);mapLayoutToggle.setGravity(Gravity.CENTER);
        mapLayoutToggle.setFocusable(true);
        mapLayoutToggle.setBackground(new android.graphics.drawable.InsetDrawable(background(theme.card,14),dp(2),dp(10),dp(2),dp(10)));
        mapLayoutToggle.setOnClickListener(v->{showMapList(!mapList);saveBrowseLocation();});
        mapLegend.addView(mapLayoutToggle,new LinearLayout.LayoutParams(dp(64),dp(48)));
        folderPlaces=new FolderPlaces(this,theme,this::jumpToFolder);
        root.addView(folderPlaces,new LinearLayout.LayoutParams(-1,-2));
        livePreview=new LivePreview(this,theme,fileActions,thumbnails,new LivePreview.Host(){
            @Override public FileEntry beside(FileEntry entry,int direction){
                int at=adapter.items.indexOf(entry);
                if(at<0)for(int i=0;i<adapter.items.size();i++)if(adapter.items.get(i).pathEquals(entry.path())){at=i;break;}
                if(at<0)return null;
                for(int i=at+direction;i>=0&&i<adapter.items.size();i+=direction)if(!adapter.items.get(i).directory)return adapter.items.get(i);
                return null;
            }
            @Override public boolean selectable(FileEntry entry){return gridCanSelect();}
            @Override public boolean selected(FileEntry entry){return isSelected(entry);}
            @Override public void select(FileEntry entry){toggle(entry,livePreview);}
            @Override public void shown(FileEntry entry){
                int at=adapter.items.indexOf(entry);if(at<0)return;
                at+=adapter.devices.size();
                if(at<=results.getFirstVisiblePosition()||at>=results.getLastVisiblePosition())results.setSelection(at);
            }
            @Override public void open(FileEntry entry){MainActivity.this.open(entry);}
            @Override public boolean root(){return index.isRootEnabled();}
            @Override public AbsListView list(){return results;}
            @Override public boolean holds(int at,FileEntry entry){FileEntry here=adapter.fileAt(at);return here!=null&&here.pathEquals(entry.path());}
            @Override public boolean hasMore(){return true;}
            @Override public void more(FileEntry entry,View anchor){itemActions.begin(fileTarget(anchor,entry));}
            @Override public int[] place(FileEntry entry){
                int at=0,count=0;
                for(FileEntry item:adapter.items)if(!item.directory){count++;if(item==entry||item.pathEquals(entry.path()))at=count;}
                return at==0?null:new int[]{at,count};
            }
        });
        LinearLayout.LayoutParams dockPlace=new LinearLayout.LayoutParams(-1,-2);
        dockPlace.setMargins(dp(8),0,dp(8),dp(6));
        root.addView(livePreview,dockPlace);
        View resultsDivider=new View(this);
        resultsDivider.setBackgroundColor(theme.expressive?0:theme.line);
        resultsDivider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(resultsDivider,new LinearLayout.LayoutParams(-1,dp(1)));
        body=new PullRefreshLayout(this,theme,new PullRefreshLayout.Host(){
            @Override public View target(){
                return results==null||results.getVisibility()!=View.VISIBLE||selectionMode||storageMap&&!mapList
                        ||livePreview!=null&&!livePreview.whole()||folderPlaces!=null&&!folderPlaces.whole()?null:results;
            }
            @Override public void refresh(){refreshFromPull();}
            @Override public boolean busy(){return searchRunning||state.scanning&&(!isFolderView()||mapSearchResults);}
        });adapter=new ResultsAdapter();replaceResults();
        mapView=new StorageMapView(this,theme,MainActivity::size);
        mapView.setAppOwnerBadges(appOwnerBadges);
        mapView.labels=tile->edgeFileLabel(tile.entry,mapSort,tile.bytes);
        mapView.setVisibility(View.GONE);body.addView(mapView,new FrameLayout.LayoutParams(-1,-1));
        for(int i=0;i<mapSizeSwatches.length;i++){
            final int band=i;
            TextView swatch=text(i==0?MainActivity.this.getString(R.string.home_smallest):i==mapSizeSwatches.length-1?MainActivity.this.getString(R.string.home_largest):"",9);
            swatch.setGravity(Gravity.CENTER);
            swatch.setSingleLine(true);swatch.setEllipsize(TextUtils.TruncateAt.END);swatch.setFocusable(true);
            swatch.setOnClickListener(v->setMapSizeBand(mapSizeBand==band?StorageMapData.UNKNOWN:band));
            mapSizeSwatches[i]=swatch;
            mapSizeKey.addView(swatch,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        setMapSizeBand(StorageMapData.UNKNOWN);
        resultStrip=row();resultStrip.setGravity(Gravity.CENTER_VERTICAL);
        resultStrip.setBackgroundColor(theme.surface);
        sectionLabel=text("",11);sectionLabel.setId(R.id.result_section);sectionLabel.setSingleLine();sectionLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        sectionLabel.setTextColor(MUTED);sectionLabel.setPaddingRelative(dp(12),0,dp(4),0);
        sectionLabel.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);sectionLabel.setVisibility(View.GONE);
        resultStrip.addView(sectionLabel,new LinearLayout.LayoutParams(0,-1,2));
        status=text(MainActivity.this.getString(R.string.home_loading),11);status.setId(R.id.status);status.setSingleLine();status.setEllipsize(TextUtils.TruncateAt.END);
        status.setTextColor(MUTED);status.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        status.setPaddingRelative(dp(4),0,dp(12),0);
        resultStrip.addView(status,new LinearLayout.LayoutParams(0,-1,3));
        body.addView(resultStrip,new FrameLayout.LayoutParams(-1,dp(24),Gravity.TOP));
        skeleton=new LoadingSkeleton(this,activeLayout==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);skeleton.setVisibility(View.GONE);body.addView(skeleton,new FrameLayout.LayoutParams(-1,-1));
        empty=new LinearLayout(this);empty.setOrientation(LinearLayout.VERTICAL);empty.setGravity(Gravity.CENTER);empty.setPadding(dp(24),dp(16),dp(24),dp(16));empty.setBackgroundColor(theme.surface);
        emptyText=text(MainActivity.this.getString(R.string.home_loading_index),16);emptyText.setGravity(Gravity.CENTER);empty.addView(emptyText,new LinearLayout.LayoutParams(-1,-2));
        emptyAction=button(MainActivity.this.getString(R.string.home_build_index));if(emptyAction instanceof Controls.Key)((Controls.Key)emptyAction).worded();emptyAction.setOnClickListener(v->{if(emptySearchesAll){category.setSelection(0);return;}if(emptyClearsRules){searchRule(()->{matchCase=wholeWord=regex=false;});return;}int c=category.getSelectedItemPosition();if(c==10||c==11)requestDataAccess(c);else startIndexing();});
        LinearLayout.LayoutParams actionParams=new LinearLayout.LayoutParams(-2,dp(48));actionParams.topMargin=dp(12);empty.addView(emptyAction,actionParams);body.addView(empty,new FrameLayout.LayoutParams(-1,-1));root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        if(searchBarAtBottom)root.addView(search,new LinearLayout.LayoutParams(-1,-2));
        tabRail=new CurveTabs(this,theme);
        root.addView(tabRail,new LinearLayout.LayoutParams(-1,-2));
        root.getViewTreeObserver().addOnGlobalLayoutListener(this::updateRailVisibility);
        updateStatusVisibility();
        mapSelection=text("",12);mapSelection.setTextIsSelectable(true);
        mapSelection.setPadding(dp(12),dp(7),dp(12),dp(7));
        mapDetails=new ScrollView(this){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int max=Math.min(MeasureSpec.getSize(heightSpec),dp(104));
                super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        mapDetails.setBackground(background(theme.card,20));mapDetails.setElevation(dp(3));mapDetails.setVisibility(View.GONE);
        mapDetails.addView(mapSelection,new ScrollView.LayoutParams(-1,-2));
        FrameLayout.LayoutParams detailsParams=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        detailsParams.setMargins(dp(6),0,dp(6),dp(5));body.addView(mapDetails,detailsParams);
        refreshPulse=new PullRefreshIndicator(this,theme);
        FrameLayout.LayoutParams pulseLayout=new FrameLayout.LayoutParams(dp(38),dp(38),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        pulseLayout.topMargin=dp(8);body.addView(refreshPulse,pulseLayout);
        category.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}
            public void onItemSelected(AdapterView<?> p,View v,int position,long id){if(restoringWorkspace||position==subtypeCategory)return;
                if(position!=FILE_MANAGER&&rootPlace!=null){forgetRootPlace();rootHome=null;folderScope=null;}
                prefs.edit().putInt("filter",position).apply();
                if(position!=0&&position!=FILE_MANAGER&&multiTypes!=0){multiTypes=0;prefs.edit().putInt("types",0).apply();}clearSelection();
                if(position!=subtypeCategory){subtype=null;subtypeCategory=position;if(subtypePopup!=null)subtypePopup.dismiss();}
                if(isDeviceCategory(position)&&rootHome==null){folderScope=null;folderHistory.clear();}
                if(storageMap&&(isDeviceCategory(position)||mapSearchResults&&position==FILE_MANAGER))setStorageMap(false);
                else if(storageMap&&!mapSearchResults&&position!=0&&position!=FILE_MANAGER){setStorageMap(true,true);return;}
                if(position==FILE_MANAGER&&folderScope==null)folderScope=internalStoragePath();
                saveBrowseLocation();
                holdRows();replaceResults();optionsButton.setVisibility(isDeviceCategory(position)?View.GONE:View.VISIBLE);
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
        root.addView(searchBar,bottom?root.indexOfChild(tabRail):0,layout);
        if(focus!=null)focus.requestFocus();
        root.requestApplyInsets();
    }
    private void selectBrowseMode(int mode){
        if(mode==2){showStorageExplorer();return;}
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
        if(rowsHeld)return;
        folderOverview.setVisibility(isFolderView()?View.VISIBLE:View.GONE);
        if(!isFolderView())return;
        if(searchRunning){folderOverview.setText(mapSearchResults?MainActivity.this.getString(R.string.home_mapping_indexed_results):MainActivity.this.getString(R.string.home_checking_folder));return;}
        if(mapSearchResults){
            String summary=getString(mapFolderCount==0?R.string.home_indexed_size:R.string.home_indexed_size_without_folders,size(mapTotalBytes));
            if(mapAnalysis.largestFile!=null){
                FileEntry largest=mapAnalysis.largestFile;
                summary=getString(R.string.home_largest_match,summary,largest.name.replace('\n',' ').replace('\r',' '),size(largest.size));
            }
            folderOverview.setMaxLines(2);folderOverview.setEllipsize(TextUtils.TruncateAt.END);
            folderOverview.setText(summary);return;
        }
        int folders=mapFolderCount;
        if(!storageMap){folders=0;for(FileEntry entry:adapter.items)if(entry.directory)folders++;}
        int files=(storageMap?mapTiles.size():adapter.items.size())-folders;
        String totals=getString(R.string.home_folder_totals,indexCount(R.plurals.home_totals_folders,folders),indexCount(R.plurals.home_totals_files,files));
        if(!storageMap){
            folderOverview.setMaxLines(1);
            if(internalStoragePath().equals(folderScope))try{
                totals=getString(R.string.home_folder_totals_free,totals,size(Environment.getExternalStorageDirectory().getUsableSpace()));
            }catch(RuntimeException unavailable){/* The totals alone are still correct. */}
            folderOverview.setText(totals);return;
        }
        FileEntry largest=mapAnalysis.largestFile;
        String summary=getString(R.string.home_size_totals,size(mapTotalBytes),totals);
        if(largest!=null){
            String name=largest.name.replace('\n',' ').replace('\r',' ');
            summary=getString(mapAnalysis.indexed?R.string.home_largest_indexed:R.string.home_largest_file,summary,name,size(largest.size));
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
        model.putString("rootPlace",rootPlace);model.putBundle("beforeRoot",beforeRoot);
        model.putParcelableArrayList("history",new ArrayList<>(folderHistory.subList(Math.max(0,folderHistory.size()-16),folderHistory.size())));
        workspaces.set(workspace,model);
    }
    private String workspaceLabel(int position){
        Bundle state=workspaces.get(position);
        String mode=state.getBoolean("map")?MainActivity.this.getString(R.string.home_map):state.getInt("category")==FILE_MANAGER?MainActivity.this.getString(R.string.home_files):MainActivity.this.getString(R.string.home_search);
        String name=state.getString("query","");
        if(name.isEmpty()){
            String path=state.getString("scope");
            if(path!=null)name="/".equals(path)?MainActivity.this.getString(R.string.home_root):new File(path).getName();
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
                String resume=getString(R.string.home_resume_window,label),discard=getString(R.string.home_close_window,label);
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
            LinearLayout tile=row();tile.setBackground(background(theme.card,20));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,dp(48));lp.setMarginEnd(dp(6));workspaceTabs.addView(tile,lp);
            Button tab=new Controls.Key(this).worded();tab.setAllCaps(false);tab.setText(workspaceLabel(i));tab.setTextSize(12);tab.setMaxWidth(dp(150));
            tab.setSingleLine();tab.setEllipsize(TextUtils.TruncateAt.END);tab.setPadding(dp(8),0,dp(8),0);
            tab.setMinimumWidth(0);tab.setMinWidth(0);tab.setSelected(i==workspace);tab.setTextColor(i==workspace?theme.primaryInk():INK);
            tab.setBackground(new android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(theme.line),
                    background(i==workspace?theme.primaryFill():theme.card,20),background(Color.WHITE,20)));
            FrameLayout tabSlot=new FrameLayout(this);
            tabSlot.addView(tab,new FrameLayout.LayoutParams(-2,dp(48)));
            if(i==workspace){
                activeTabRule=BrandAccent.rule(this);
                FrameLayout.LayoutParams ruleLayout=new FrameLayout.LayoutParams(dp(26),dp(2),Gravity.CENTER_HORIZONTAL|Gravity.BOTTOM);
                ruleLayout.bottomMargin=dp(3);tabSlot.addView(activeTabRule,ruleLayout);
            }
            tile.addView(tabSlot,new LinearLayout.LayoutParams(-2,dp(48)));
            tab.setOnClickListener(view->{if(position!=workspace){saveCurrentWorkspace();showWorkspace(position);}});
            ImageButton grip=icon(R.drawable.ic_workspace_grip,MainActivity.this.getString(R.string.home_move_tab, (i+1)));
            grip.setTooltipText(MainActivity.this.getString(R.string.home_drag_to_reorder_tap_for_move_options));tile.addView(grip);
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
                        if(workspaceDrag!=position)view.setForeground(background(0x303293ff,20));return true;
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
        drawWorkspaces();workspaceStrip.announceForAccessibility(getString(R.string.home_tab_position,to+1));
    }
    private void showWorkspace(int position){
        workspace=position;
        Bundle model=workspaces.get(position);
        restoringWorkspace=true;
        try{
            clearSelection();holdRows();
            readWorkspaceSearchOptions(model);updateSearchOptionsBadge();
            folderScope=model.getString("scope");rootHome=index.isRootEnabled()?model.getString("rootHome"):null;
            overviewVolumeRoot=model.getString("overviewVolumeRoot");
            ui.removeCallbacks(restoreFiles);rootPlace=index.isRootEnabled()?model.getString("rootPlace"):null;beforeRoot=model.getBundle("beforeRoot");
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
        if(rowsHeld&&results!=null)return;
        int next=effectiveLayout();boolean layoutChanged=next!=activeLayout;viewModeIcon(next);if(next==activeLayout&&results!=null)return;
        int position=results==null?0:results.getFirstVisiblePosition();
        int offset=results==null||results.getChildCount()==0?0:results.getChildAt(0).getTop()-results.getPaddingTop();
        thumbnails.setFlinging(false);appOwnerBadges.setFlinging(false);
        if(results!=null){results.setOnScrollListener(null);results.setAdapter(null);body.removeView(results);}
        activeLayout=next;
        if(skeleton!=null)skeleton.setStyle(next==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);
        if(next==3){GridView grid=new EdgeFastScroll.Grid(this);grid.setNumColumns(GridView.AUTO_FIT);grid.setColumnWidth(dp(gridWidth));grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setHorizontalSpacing(dp(6));grid.setVerticalSpacing(dp(6));grid.setPadding(dp(8),dp(6),dp(8),dp(6));results=grid;}
        else if(getResources().getConfiguration().screenWidthDp>=840){
            // Tablets and televisions: rows side by side instead of one line across the whole screen.
            GridView grid=new EdgeFastScroll.Grid(this);grid.setNumColumns(Math.max(2,getResources().getConfiguration().screenWidthDp/420));
            grid.setHorizontalSpacing(dp(6));grid.setSelector(new android.graphics.drawable.ColorDrawable(0));grid.setPadding(dp(6),0,dp(6),0);grid.setClipToPadding(false);results=grid;}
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
        results.setId(R.id.results);results.setSaveEnabled(false);results.setNestedScrollingEnabled(true);results.setClipToPadding(false);results.setAdapter(adapter);

        results.setOnItemClickListener((p,v,pos,id)->{if(longPressConsumed||rowsHeld)return;FileEntry entry=adapter.fileAt(pos);if(entry!=null){if(selectionMode){toggle(entry,v);if(livePreviewOn&&isSelected(entry))livePreview.show(entry);}else{selected=entry;tapFile(entry);}}
            else openDevice(adapter.deviceAt(pos));});
        results.setOnItemLongClickListener((p,v,pos,id)->{
            FileEntry entry=rowsHeld?null:adapter.fileAt(pos);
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
        if(livePreview!=null&&livePreview.isOpen())livePreview.guide();
    }
    private static boolean matchesType(FileEntry entry,int kind,int types){return kind==0&&types!=0?(types&(1<<FileTypes.category(entry)))!=0:FileTypes.matches(entry,kind);}
    private String typeLabel(){int first=0,count=Integer.bitCount(multiTypes);for(int type:new int[]{6,7,3,4,8,2,5,1})if((multiTypes&(1<<type))!=0){first=type;break;}
        return (first==1?getString(R.string.home_other_files):categoryLabels[first])+(count>1?" +"+(count-1):"");}
    private void chooseTypes(){
        int[] types={6,7,3,4,8,2,5,1};
        int kind=category.getSelectedItemPosition(),all=0x1FE;
        int[] selected={multiTypes!=0?multiTypes:kind>=2&&kind<=8?1<<kind:kind==1?0x1FA:all};
        Menu model=theme.popup(this,category).getMenu();
        for(int i=0;i<types.length;i++){
            int type=types[i];
            android.view.MenuItem item=model.add(0,type,i,type==1?getString(R.string.home_other_files):categoryLabels[type]);
            item.setIcon(categoryGlyph(type));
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
        ((BaseAdapter)category.getAdapter()).notifyDataSetChanged();category.setContentDescription(mask==0?MainActivity.this.getString(R.string.home_search_category):MainActivity.this.getString(R.string.home_file_types, typeLabel()));
        if(storageMap&&!mapSearchResults&&mask!=0){setStorageMap(true,true);return;}
        clearSelection();replaceResults();runSearch();}
    private void viewModeIcon(int style){
        if(viewMode==null)return;
        viewMode.setImageResource(style==3?R.drawable.ic_grid:style==2?R.drawable.ic_compact:R.drawable.ic_list);
        String label=getString(style==3?R.string.home_grid_layout_change_view:R.string.home_change_view);
        viewMode.setContentDescription(label);
        viewMode.setTooltipText(label);
    }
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
            useListView(which);
        });
    }
    private void useListView(int which){
        layoutMode=which;prefs.edit().putInt("view",which).apply();
        if(storageMap)setStorageMap(false);else replaceResults();
    }
    private View viewModeStrip(Runnable done){
        if(isDeviceCategory(category.getSelectedItemPosition()))return null;
        return new ViewModeStrip(this,theme,storageMap?4:effectiveLayout(),which->{
            done.run();
            if(which==4)setStorageMap(true,false);else useListView(which);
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
        holdRows();replaceResults();runSearch();saveBrowseLocation();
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
            String label=getString(StorageMapView.SIZE_LABELS[i]);
            swatch.setTooltipText(selected?MainActivity.this.getString(R.string.home_clear_highlight, label.toLowerCase(java.util.Locale.ROOT)):MainActivity.this.getString(R.string.home_highlight, label.toLowerCase(java.util.Locale.ROOT)));
            swatch.setContentDescription(selected?MainActivity.this.getString(R.string.home_highlighted_tap_to_clear, label):MainActivity.this.getString(R.string.home_highlight, label.toLowerCase(java.util.Locale.ROOT)));
        }
    }
    private void showMapList(boolean shown){
        mapList=shown;
        mapListButton.setImageResource(storageMap?R.drawable.ic_list:R.drawable.ic_storage_map);
        mapListButton.setContentDescription(mapSearchResults?MainActivity.this.getString(R.string.home_return_to_search_results):storageMap?MainActivity.this.getString(R.string.home_open_folder_in_files):MainActivity.this.getString(R.string.home_show_storage_map));
        mapListButton.setTooltipText(mapSearchResults?MainActivity.this.getString(R.string.home_return_to_search_results):storageMap?MainActivity.this.getString(R.string.home_files_hold_to_switch_map_layout):MainActivity.this.getString(R.string.home_storage_map));
        if(!rowsHeld){
            results.setVisibility(!storageMap||shown?View.VISIBLE:View.GONE);
            mapView.setVisibility(storageMap&&!shown?View.VISIBLE:View.GONE);
        }
        mapLegend.setVisibility(storageMap?View.VISIBLE:View.GONE);
        mapSizeKey.setVisibility(shown?View.INVISIBLE:View.VISIBLE);
        mapLayoutToggle.setText(shown?MainActivity.this.getString(R.string.home_map):MainActivity.this.getString(R.string.home_list));
        mapLayoutToggle.setContentDescription(shown?MainActivity.this.getString(R.string.home_show_map_blocks):mapSearchResults?MainActivity.this.getString(R.string.home_list_mapped_results):MainActivity.this.getString(R.string.home_list_folder_contents));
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
                label.setText(seeMore?MainActivity.this.getString(R.string.home_more):position==0?MainActivity.this.getString(R.string.home_all):choice.extension.isEmpty()?MainActivity.this.getString(R.string.home_no_extension):choice.extension.toUpperCase(Locale.ROOT));
                long total=0;if(position==0)for(FileSubtypes.Choice option:choices)total+=option.count;
                value.setText(seeMore?"":format(position==0?total:choice.count));value.setVisibility(seeMore?View.GONE:View.VISIBLE);
                android.graphics.drawable.Drawable mark=seeMore
                        ?UiTheme.styleFileGlyph(MainActivity.this,getDrawable(R.drawable.ic_more_vertical),0)
                        :position==0?UiTheme.fileGlyph(MainActivity.this,0)
                        :UiTheme.fileGlyph(MainActivity.this,FileTypes.categoryOfExtension(choice.extension),choice.extension);
                if(mark!=null)mark.setBounds(0,0,dp(14),dp(14));
                label.setCompoundDrawablesRelative(mark,null,null,null);label.setCompoundDrawablePadding(dp(5));
                label.setTextColor(checked?theme.glyphInk():INK);cell.setBackground(background(checked?theme.selected:theme.card,18));
                cell.setActivated(checked);
                String spoken=seeMore?getString(R.string.home_more_extensions,label.getText()):
                        getResources().getQuantityString(R.plurals.home_extension_files,(int)Math.min(Integer.MAX_VALUE,position==0?total:choice.count),label.getText(),value.getText());
                cell.setContentDescription(checked?getString(R.string.home_marked,spoken):spoken);return cell;}
        });
        int height=Math.min(rowHeight*((count+columns-1)/columns)+dp(8),(int)(getResources().getDisplayMetrics().heightPixels*.45f));
        PopupWindow window=new PopupWindow(grid,width,height,true);window.setBackgroundDrawable(background(theme.card,14));window.setElevation(dp(5));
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
        String label=count==0?MainActivity.this.getString(R.string.home_search_options):getResources().getQuantityString(R.plurals.home_search_options_active,count,count);
        optionsButton.setActivated(count>0);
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
        m.add(101,0,0,"Two-pane Files");
        m.add(101,0,0,"Workspace tabs");
        m.add(101,0,0,"Anything tools").setIcon(R.drawable.ic_storage_drawer_tools);
        m.add(101,0,0,WidgetPinSheet.TITLE).setIcon(R.drawable.ic_widgets);
        m.add(102,0,0,R.string.anything_settings_title).setIcon(R.drawable.ic_drawer_settings);
        m.add(102,0,0,"Check for updates");
        m.add(102,0,0,"Guided tour").setIcon(R.drawable.ic_guided_tour);
        m.add(102,0,0,"Help");

        showMenu(anchor,m,"More actions",this::action);}
    private SettingsScreen settingsScreen;
    private void showAppSettings(){showAppSettings("",0);}
    /** Other panels open over this one, so closing them comes back here. */
    private void showAppSettings(String page,int offset){
        if(isFinishing()||isDestroyed())return;
        dismissNavigationMenus();
        if(activeSheet!=null)activeSheet.dismiss();
        if(settingsScreen!=null)settingsScreen.sheet().dismiss();
        SettingsScreen screen=new SettingsScreen(this,settingsPages(),page,offset);
        settingsScreen=screen;
        screen.sheet().setOnDismissListener(closed->{if(settingsScreen==screen)settingsScreen=null;});
        screen.sheet().show();
    }
    private String menuName(String command){return String.valueOf(MenuLabels.display(this,command));}
    private String[] names(int... labels){String[] names=new String[labels.length];for(int i=0;i<labels.length;i++)names[i]=getString(labels[i]);return names;}
    private String[] menuNames(String... commands){String[] names=new String[commands.length];for(int i=0;i<commands.length;i++)names[i]=menuName(commands[i]);return names;}
    private void flip(String key,boolean on){prefs.edit().putBoolean(key,on).apply();}
    private void searchRule(Runnable change){
        change.run();
        prefs.edit().putBoolean("case",matchCase).putBoolean("word",wholeWord)
                .putBoolean("path",matchPath).putBoolean("regex",regex).putBoolean("tolerateTypos",tolerateTypos).apply();
        updateSearchOptionsBadge();clearSelection();runSearch();
    }
    private List<SettingsScreen.Page> settingsPages(){
        List<SettingsScreen.Page> pages=new ArrayList<>();
        String look=getString(R.string.settings_section_app),files=getString(R.string.tools_files),phone=getString(R.string.tools_phone);
        String[] themes=getResources().getStringArray(R.array.home_themes);
        String[] styles=names(R.string.theme_style_classic,R.string.theme_style_expressive,R.string.theme_style_wallpaper);
        String[] timeouts=getResources().getStringArray(R.array.viewer_control_timeout);
        LauncherAppearance[] icons=LauncherAppearance.values();
        String[] iconNames=new String[icons.length];
        for(int i=0;i<icons.length;i++)iconNames[i]=String.valueOf(getText(icons[i].label));
        pages.add(new SettingsScreen.Page("look",look,R.drawable.ic_settings_theme,getString(R.string.app_appearance),
                ()->themes[prefs.getInt("theme",UiTheme.DEFAULT_MODE)]+" · "+styles[ExpressivePalette.style(prefs)])
                .group(getString(R.string.settings_colors))
                .choose(R.drawable.ic_settings_theme,menuName("Theme"),themes,()->prefs.getInt("theme",UiTheme.DEFAULT_MODE),
                        next->{prefs.edit().putInt("theme",next).apply();recreate();})
                .choose(R.drawable.ic_settings_accent,getString(R.string.theme_style),styles,()->ExpressivePalette.style(prefs),
                        next->{prefs.edit().putInt(ExpressivePalette.PREFERENCE,next).apply();recreate();})
                .choose(R.drawable.ic_settings_accent,getString(R.string.home_action_color),names(R.string.home_action_color_default,R.string.home_action_color_gold,
                        R.string.home_action_color_blue,R.string.home_action_color_sage,R.string.home_action_color_graphite),
                        ()->UiTheme.actionColor(prefs.getInt(UiTheme.ACTION_COLOR_PREFERENCE,0)),
                        next->{prefs.edit().putInt(UiTheme.ACTION_COLOR_PREFERENCE,next).apply();recreate();})
                .toggle(R.drawable.ic_settings_wallpaper,menuName("Wallpaper tint"),()->prefs.getBoolean(AmbientPalette.PREFERENCE,true),
                        on->{flip(AmbientPalette.PREFERENCE,on);recreate();})
                .choose(R.drawable.ic_settings_launcher,getString(R.string.launcher_icon_title),iconNames,()->LauncherAppearance.current(this).ordinal(),next->{
                    try{icons[next].activate(this);}
                    catch(RuntimeException unavailable){
                        android.util.Log.w("LauncherAppearance","Could not set the launcher icon",unavailable);
                        toast(getString(R.string.launcher_icon_unavailable));
                    }
                })
                .group(getString(R.string.settings_layout))
                .choose(R.drawable.ic_search,getString(R.string.home_search_bar_position),names(R.string.home_search_bar_top,R.string.home_search_bar_bottom),
                        ()->searchBarAtBottom?1:0,next->setSearchBarPosition(next==1))
                .toggle(R.drawable.ic_workspaces,getString(R.string.rail_setting),()->prefs.getBoolean(RAIL,true),
                        on->{flip(RAIL,on);updateRailVisibility();updateRail();})
                .toggle(R.drawable.ic_settings_status,menuName("Show status"),()->prefs.getBoolean("showStatus",true),
                        on->{flip("showStatus",on);updateStatusVisibility();})
                .group(getString(R.string.settings_previews))
                .toggle(R.drawable.ic_settings_quick_preview,menuName(QuickPreviewCard.SETTING),()->prefs.getBoolean(QuickPreviewCard.PREFERENCE,false),
                        on->flip(QuickPreviewCard.PREFERENCE,on))
                .toggle(R.drawable.ic_photo,getString(R.string.live_preview_toggle),()->livePreviewOn,on->{if(on!=livePreviewOn)setLivePreview(on);})
                .choose(R.drawable.ic_settings_auto_hide,menuName(ViewerAutoHideSettings.TITLE),timeouts,
                        ()->ViewerAutoHidePolicy.indexOf(prefs.getInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.DEFAULT_SECONDS)),
                        next->prefs.edit().putInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.choice(next)).apply())
                .slide(R.drawable.ic_edit_text,getString(R.string.settings_reading_size),12,26,1,()->Math.max(12,Math.min(26,prefs.getInt("readerSize",16))),
                        next->prefs.edit().putInt("readerSize",next).apply(),String::valueOf));
        pages.add(new SettingsScreen.Page("feel",look,R.drawable.ic_settings_touch,getString(R.string.settings_feel),
                ()->onOff(prefs.getBoolean("haptics",true)||prefs.getBoolean(TouchFeedback.SOUNDS,true)))
                .toggle(R.drawable.ic_settings_touch,menuName("Touch feedback"),()->prefs.getBoolean("haptics",true),on->flip("haptics",on))
                .toggle(R.drawable.ic_volume,getString(R.string.interface_sounds),()->prefs.getBoolean(TouchFeedback.SOUNDS,true),
                        on->{flip(TouchFeedback.SOUNDS,on);if(on)TouchFeedback.play(results,TouchFeedback.Cue.DONE);}));
        String[] views=menuNames("Automatic","List","Compact list","Grid"),sorts=menuNames("Name","Path","Size","Modified","Recently added");
        pages.add(new SettingsScreen.Page("files",files,R.drawable.ic_file_manager_outline,getString(R.string.settings_files),
                ()->views[Math.max(0,Math.min(3,layoutMode))]+" · "+sorts[Math.max(0,Math.min(4,sort))])
                .group(getString(R.string.settings_list))
                .choose(R.drawable.ic_grid,menuName("View"),views,()->layoutMode,this::useListView)
                .slide(R.drawable.ic_menu_size,getString(R.string.settings_grid_size),72,240,8,()->gridWidth,next->{
                    gridWidth=next;prefs.edit().putInt("gridWidth",next).apply();
                    if(activeLayout==3){activeLayout=-1;replaceResults();}
                },size->getString(R.string.settings_grid_width,size))
                .choose(R.drawable.ic_sort,getString(R.string.home_sort_results),sorts,()->sort,next->{
                    if(next==RecentFiles.SORT&&sort!=RecentFiles.SORT)descending=true;
                    sort=next;runSearch();
                })
                .toggle(R.drawable.ic_sort,menuName("Descending"),()->descending,on->{descending=on;runSearch();})
                .toggle(R.drawable.ic_folder,menuName("Hidden files"),()->showHidden,on->{showHidden=on;flip("showHidden",on);clearSelection();runSearch();})
                .group(menuName("Two-pane Files"))
                .toggle(R.drawable.ic_panes_stacked,getString(R.string.pane_stacked),()->prefs.getBoolean("paneStacked",true),on->flip("paneStacked",on)));
        pages.add(new SettingsScreen.Page("search",files,R.drawable.ic_search,menuName("Search"),
                ()->{int count=searchOptionsCount();return count==0?getString(R.string.home_action_color_default):getResources().getQuantityString(R.plurals.home_search_options_active,count,count);})
                .group(getString(R.string.settings_matching))
                .toggle(R.drawable.ic_search,menuName("Typo-tolerant search"),()->tolerateTypos,on->searchRule(()->tolerateTypos=on))
                .toggle(R.drawable.ic_edit_text,menuName("Match case"),()->matchCase,on->searchRule(()->matchCase=on))
                .toggle(R.drawable.ic_type_text,menuName("Whole words"),()->wholeWord,on->searchRule(()->wholeWord=on))
                .toggle(R.drawable.ic_folder,menuName("Include folder paths"),()->matchPath,on->searchRule(()->matchPath=on))
                .toggle(R.drawable.ic_terminal_prompt,menuName("Regular expressions"),()->regex,on->searchRule(()->regex=on))
                .group(getString(R.string.settings_kept))
                .open(R.drawable.ic_history,menuName("Recent searches"),()->homeNumber(stored("history").size()),()->chooseQuery("Recent searches","history"))
                .open(R.drawable.ic_bookmark,menuName("Saved searches"),()->homeNumber(stored("bookmarks").size()),()->chooseQuery("Saved searches","bookmarks")));
        android.content.SharedPreferences web=getSharedPreferences(BrowserActivity.settingsName(this),MODE_PRIVATE);
        pages.add(new SettingsScreen.Page("browser",files,R.drawable.ic_navigation_globe,getString(R.string.settings_browser),
                ()->getString(R.string.browser_workspace_block_ads)+" · "+onOff(web.getBoolean("blockAds",true)))
                .group(getString(R.string.settings_blocking))
                .toggle(R.drawable.ic_stop,getString(R.string.browser_workspace_block_ads),()->web.getBoolean("blockAds",true),on->web.edit().putBoolean("blockAds",on).apply())
                .toggle(R.drawable.ic_browser_external,getString(R.string.browser_workspace_block_popups),()->web.getBoolean("blockPopups",true),on->web.edit().putBoolean("blockPopups",on).apply())
                .toggle(R.drawable.ic_app,getString(R.string.browser_workspace_block_app_launches),()->web.getBoolean("blockAppLaunches",true),on->web.edit().putBoolean("blockAppLaunches",on).apply())
                .toggle(R.drawable.ic_swap,getString(R.string.browser_workspace_review_redirects),()->web.getBoolean("reviewScriptedRedirects",true),on->web.edit().putBoolean("reviewScriptedRedirects",on).apply())
                .group(getString(R.string.settings_pages))
                .toggle(R.drawable.ic_type_code,getString(R.string.browser_workspace_enable_javascript),()->web.getBoolean("browserJavaScript",true),on->web.edit().putBoolean("browserJavaScript",on).apply())
                .toggle(R.drawable.ic_workspaces,getString(R.string.browser_workspace_keep_toolbar),()->web.getBoolean("keepBrowserToolbar",true),on->web.edit().putBoolean("keepBrowserToolbar",on).apply()));
        SyncVault vault=new SyncVault(this);
        Runnable sync=()->new SyncSheet(this,null).show();
        pages.add(new SettingsScreen.Page("sync",files,R.drawable.ic_refresh,getString(R.string.sync_title),()->vault.on()?vault.where():onOff(false))
                .open(R.drawable.ic_refresh,getString(R.string.sync_title),()->vault.on()?vault.where():getString(R.string.sync_hero),sync));
        boolean root=index.isRootEnabled();
        String[] starts=root?names(R.string.home_internal_storage,R.string.home_root,R.string.home_last_location):names(R.string.home_internal_storage,R.string.home_last_location);
        String[] scopes=menuNames("Shared storage","Root folders");
        java.util.function.Supplier<String> entries=()->indexCount(R.plurals.home_index_entries,index.getState().entries.size());
        pages.add(new SettingsScreen.Page("storage",phone,R.drawable.ic_settings_index,getString(R.string.anything_settings_storage),entries)
                .group(getString(R.string.home_index_title))
                .choose(R.drawable.ic_settings_index,menuName("Index scope"),scopes,()->index.isRootEnabled()?1:0,next->{
                    switchStorage(next==1);
                    // The places a session can start in depend on the scope.
                    if(settingsScreen!=null)showAppSettings("storage",settingsScreen.offset());
                })
                .open(R.drawable.ic_refresh,getString(R.string.home_refresh_index),()->state.scanning?getString(R.string.settings_working):index.getState().status,()->{
                    if(!state.scanning)startIndexing(true);
                    if(settingsScreen!=null)settingsScreen.refresh();
                })
                .open(R.drawable.ic_device_info,menuName("Index statistics"),entries,this::stats)
                .group(getString(R.string.settings_access))
                .toggle(R.drawable.ic_calendar,getString(R.string.today_start),()->prefs.getBoolean("startToday",false),on->prefs.edit().putBoolean("startToday",on).apply())
                .choose(R.drawable.ic_navigation_home,menuName("Start location"),starts,()->{
                    int saved=prefs.getInt("startLocation",2);
                    return root?saved:saved==2?1:0;
                },next->prefs.edit().putInt("startLocation",root?next:next==1?2:0).apply())
                .open(R.drawable.ic_folder,menuName("File access"),()->onOff(FileIndex.hasAccess(this)),()->{waitingPermission=true;openFileSettings();}));
        if(Build.VERSION.SDK_INT>=33)pages.add(new SettingsScreen.Page("language",phone,R.drawable.ic_settings_language,getString(R.string.app_language_title),
                ()->getResources().getConfiguration().getLocales().get(0).getDisplayName(getResources().getConfiguration().getLocales().get(0)))
                .open(R.drawable.ic_settings_language,getString(R.string.app_language_title),
                        ()->getResources().getConfiguration().getLocales().get(0).getDisplayName(getResources().getConfiguration().getLocales().get(0)),()->AppLanguage.show(this)));
        String version=appVersion();
        pages.add(new SettingsScreen.Page("about",phone,R.drawable.ic_help_center,getString(R.string.settings_about),()->version)
                .group("Anything")
                .open(R.drawable.ic_app_update,menuName("Check for updates"),()->version,()->action("Check for updates"))
                .open(R.drawable.ic_help_center,menuName("Help"),null,()->action("Help"))
                .open(R.drawable.ic_guided_tour,menuName("Guided tour"),null,()->{settingsScreen.sheet().dismiss();showGuidedTour();})
                .open(R.drawable.ic_widgets,menuName(WidgetPinSheet.TITLE),null,()->action(WidgetPinSheet.TITLE))
                .group(getString(R.string.settings_reset_group))
                .open(R.drawable.ic_history,getString(R.string.settings_forget),()->homeNumber(pasteFolders().size()),()->{
                    prefs.edit().remove("tabForecast").remove("pasteFolders").apply();forecast=null;updateRail();
                    if(settingsScreen!=null)settingsScreen.refresh();
                    toast(getString(R.string.settings_forgotten));
                })
                .open(R.drawable.ic_refresh,getString(R.string.settings_reset),null,this::confirmSettingsReset));
        return pages;
    }
    private String onOff(boolean on){return getString(on?R.string.settings_on:R.string.settings_off);}
    private String appVersion(){
        try{return getPackageManager().getPackageInfo(getPackageName(),0).versionName;}
        catch(android.content.pm.PackageManager.NameNotFoundException impossible){return "";}
    }
    private void confirmSettingsReset(){
        new AnythingDialog(this).setTitle(R.string.settings_reset).setMessage(R.string.settings_reset_detail)
                .setNegativeButton(R.string.home_cancel,null).setPositiveButton(R.string.settings_reset_do,(dialog,which)->{
                    matchCase=wholeWord=matchPath=regex=false;tolerateTypos=true;showHidden=true;
                    sort=3;descending=true;layoutMode=0;gridWidth=112;
                    android.content.SharedPreferences.Editor edit=prefs.edit();
                    for(String key:new String[]{"theme",ExpressivePalette.PREFERENCE,UiTheme.ACTION_COLOR_PREFERENCE,AmbientPalette.PREFERENCE,SEARCH_BAR_AT_BOTTOM,RAIL,
                            "showStatus",QuickPreviewCard.PREFERENCE,"livePreview",ViewerAutoHidePolicy.PREFERENCE,"readerSize","haptics",TouchFeedback.SOUNDS,
                            "view","gridWidth","sort","descending","showHidden","paneStacked","paneShare","case","word","path","regex","tolerateTypos","startLocation"})edit.remove(key);
                    edit.apply();
                    android.content.SharedPreferences.Editor web=getSharedPreferences(BrowserActivity.settingsName(this),MODE_PRIVATE).edit();
                    for(String key:new String[]{"blockAds","blockPopups","blockAppLaunches","reviewScriptedRedirects","browserJavaScript","keepBrowserToolbar"})web.remove(key);
                    web.apply();
                    recreate();
                }).show();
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
            item.setIcon(categoryGlyph(i));
            item.setCheckable(true).setChecked(i==current);
        }
        final String filters=MainActivity.this.getString(R.string.home_file_types_2);
        model.add(0,visibleChoices+1,visibleChoices,filters).setIcon(R.drawable.ic_subtype);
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
        // Another menu level covers this one. A panel or a screen takes over from it, with nothing left behind.
        next.whenPageOpened(()->{if(navigationMenu==next)dismissNavigationMenus();});
        showNavigationMenu(next,parent);
    }
    private boolean opensMenuPage(String label){
        if(label.equals(getString(R.string.anything_settings_title))
                ||label.equals(getString(R.string.theme_style))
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
        if(getString(R.string.anything_settings_title).equals(value)){showAppSettings();return;}
        if(getString(R.string.launcher_icon_title).equals(value)){showLauncherAppearance();return;}
        if(getString(R.string.app_language_title).equals(value)){AppLanguage.show(this);return;}
        if(getString(R.string.home_search_bar_top).equals(value)){setSearchBarPosition(false);return;}
        if(getString(R.string.home_search_bar_bottom).equals(value)){setSearchBarPosition(true);return;}
        if(getString(R.string.theme_style).equals(value)){showThemeStyle();return;}
        if(getString(R.string.interface_sounds).equals(value)){
            boolean on=!prefs.getBoolean(TouchFeedback.SOUNDS,true);
            prefs.edit().putBoolean(TouchFeedback.SOUNDS,on).apply();
            if(on)TouchFeedback.play(results,TouchFeedback.Cue.DONE);
            return;
        }
        if(getString(R.string.rail_setting).equals(value)){
            prefs.edit().putBoolean(RAIL,!prefs.getBoolean(RAIL,true)).apply();updateRailVisibility();updateRail();return;
        }
        if(getString(R.string.home_action_color).equals(value)){showActionColor();return;}
        switch(value){
        case "Clear search":case "Clear search and folder":clearSearchAndFolder(true,true);break;
        case "Select all":selectAll();break;case "Paste":paste();break;
        case "Root folders":switchStorage(true);break;case "Shared storage":switchStorage(false);break;
        case "Start location":chooseStartLocation();break;case "Search options":searchOptions();break;
        case "Recent searches":chooseQuery("Recent searches","history");break;
        case "Save search":String q=query.getText().toString().trim();if(q.isEmpty())toast(MainActivity.this.getString(R.string.home_enter_a_search));else{addQuery("bookmarks",q);toast(MainActivity.this.getString(R.string.home_search_saved));}break;
        case "Saved searches":chooseQuery("Saved searches","bookmarks");break;
        case "Export results":
            if(provisionalSearchKey!=null){toast(MainActivity.this.getString(R.string.home_wait_for_the_index_before_exporting));break;}
            if(isDeviceCategory(category.getSelectedItemPosition())){toast(MainActivity.this.getString(R.string.home_choose_a_file_category));break;}
            Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/csv").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"file-search.csv");
            try{startActivityForResult(create,20);}catch(Exception e){toast(MainActivity.this.getString(R.string.home_no_document_picker_available));}break;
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
        case "Theme":new AnythingDialog(this).setTitle(MainActivity.this.getString(R.string.home_theme)).setSingleChoiceItems(R.array.home_themes,prefs.getInt("theme",UiTheme.DEFAULT_MODE),(dialog,which)->{
            prefs.edit().putInt("theme",which).apply();dialog.dismiss();recreate();}).setNegativeButton(MainActivity.this.getString(R.string.home_close),null).show();break;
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

    private void showThemeStyle(){
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=new AppSheet(this,getString(R.string.theme_style));
        activeSheet=sheet;
        int current=ExpressivePalette.style(prefs);
        int[][] options={{ExpressivePalette.CLASSIC,R.string.theme_style_classic},
                {ExpressivePalette.EXPRESSIVE,R.string.theme_style_expressive},
                {ExpressivePalette.WALLPAPER,R.string.theme_style_wallpaper}};
        for(int i=0;i<options.length;i++){
            int next=options[i][0];
            TextView choice=sheet.text(getString(options[i][1]),16,theme.ink);
            choice.setMinHeight(dp(56));choice.setPaddingRelative(dp(16),dp(8),dp(16),dp(8));
            choice.setCompoundDrawablePadding(dp(14));
            // Each option previews its own colors, not those of the style in use.
            ExpressivePalette tones=ExpressivePalette.resolve(this,next,theme.dark);
            CookieShape swatch=new CookieShape(tones==null?(theme.dark?0xFFE5E5E5:0xFF343434):tones.accent,8);
            swatch.setBounds(0,0,dp(28),dp(28));
            android.graphics.drawable.Drawable check=null;
            if(next==current){
                check=getDrawable(R.drawable.ic_check).mutate();
                check.setTint(theme.glyphInk());check.setBounds(0,0,dp(20),dp(20));
            }
            choice.setCompoundDrawablesRelative(swatch,null,check,null);
            choice.setSelected(next==current);
            choice.setFocusable(true);
            choice.setOnClickListener(view->{
                sheet.dismiss();
                if(next==current)return;
                prefs.edit().putInt(ExpressivePalette.PREFERENCE,next).apply();
                recreate();
            });
            GroupedSurface.bind(choice,theme,GroupedSurface.position(i,options.length),next==current);
            LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);
            if(i>0)place.topMargin=dp(3);
            sheet.content.addView(choice,place);
        }
        ExpressivePalette.resolve(this,current,theme.dark);
        sheet.setOnDismissListener(closed->{if(activeSheet==sheet)activeSheet=null;});
        sheet.show();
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
            RadioButton choice=new Controls.Choice(this);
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
            RadioButton choice=new Controls.Choice(this);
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
            volumes.put(shared,MainActivity.this.getString(R.string.home_internal_storage));
        for(Map.Entry<String,String> volume:removableLocations().entrySet()){
            String path=volume.getValue();
            if(dev.fastsearch.core.CleanerRules.isSharedVolumeRoot(path))volumes.put(path,volume.getKey());
        }
        AppSheet sheet=CleanerSheet.create(this,index,volumes,CleanerReviewScanner.using(index),
                dismissed->{if(activeSheet==dismissed)activeSheet=null;},this::revealPreviewFile,firstMode,this::openCleanerPreview);
        openPage(sheet,"cleaner");
    }
    private void openCleanerPreview(AppSheet sheet,FileEntry entry,String identity,Runnable returned){
        if(activeSheet!=sheet||!sheet.isShowing()||cleanerPreviewOwner!=null||isFinishing()||isDestroyed())return;
        PreviewSession session=PreviewSession.create(java.util.Collections.singletonList(entry),entry.path(),false);
        cleanerPreviewOwner=sheet;cleanerPreviewReturn=returned;
        try{startActivityForResult(FileViewerActivity.cleanerIntent(this,entry,session.id,identity),CLEANER_PREVIEW_REQUEST);}
        catch(RuntimeException unavailable){
            cleanerPreviewOwner=null;cleanerPreviewReturn=null;PreviewSession.release(session.id);
            toast(MainActivity.this.getString(R.string.home_couldn_t_open_the_file_preview));
        }
    }

    private void showDualPane(){
        if(isFinishing()||isDestroyed())return;
        if(activeSheet!=null)activeSheet.dismiss();
        AppSheet sheet=DualPaneManager.open(this,index,folderScope,internalStoragePath(),removableLocations(),
                showHidden,dualPaneState,saved->dualPaneState=saved,
                intent->startActivityForResult(intent,DualPaneManager.PREVIEW_REQUEST),
                dismissed->{if(activeSheet==dismissed)activeSheet=null;},this::prepareFileAction,this::properties,this::copyPath,appOwnerBadges);
        openPage(sheet,"panes");
    }
    private void showGuidedTour(){
        if(spotlightTour!=null)spotlightTour.close();
        if(activeSheet!=null)activeSheet.dismiss();
        query.dismissDropDown();query.clearFocus();
        android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(query.getWindowToken(),0);
        SpotlightTour.Step find=tourControl(MainActivity.this.getString(R.string.home_find_by_name),MainActivity.this.getString(R.string.home_type_part_of_a_filename_try_ext_pdf),()->query);
        SpotlightTour.Step sidebar=tourControl(MainActivity.this.getString(R.string.home_open_the_sidebar),MainActivity.this.getString(R.string.home_tap_the_sidebar_icon_in_search_or_swipe),()->locationsButton);
        SpotlightTour.Step browse=tourSidebar(MainActivity.this.getString(R.string.home_browse_a_folder),MainActivity.this.getString(R.string.home_files_shows_the_current_folder_tap_a_folder),MainActivity.this.getString(R.string.home_files));
        SpotlightTour.Step map=tourSidebar(MainActivity.this.getString(R.string.home_see_what_takes_up_space),MainActivity.this.getString(R.string.home_larger_blocks_hold_more_data_and_color_marks),MainActivity.this.getString(R.string.home_storage_map));
        SpotlightTour.Step tabs=tourSidebar(MainActivity.this.getString(R.string.home_keep_another_folder_open),MainActivity.this.getString(R.string.home_create_a_tab_here_drag_its_grip_to),MainActivity.this.getString(R.string.home_workspace_tabs));
        SpotlightTour.Step layout=tourControl(MainActivity.this.getString(R.string.home_switch_the_result_layout),MainActivity.this.getString(R.string.home_view_offers_automatic_list_compact_list_and_grid),()->viewMode);
        SpotlightTour.Step sort=tourControl(MainActivity.this.getString(R.string.home_sort_results),MainActivity.this.getString(R.string.home_sort_by_name_path_size_or_modified_recently),()->sortButton);
        SpotlightTour.Step categoryHold=tourControl(MainActivity.this.getString(R.string.home_hold_anything_to_combine_file_types),
                MainActivity.this.getString(R.string.home_tap_anything_for_one_category_hold_that_same),()->category);
        SpotlightTour.Step holdFile=tourControl(MainActivity.this.getString(R.string.home_file_actions),
                MainActivity.this.getString(R.string.home_tap_to_open_hold_anywhere_on_a_file),
                this::tourFileTarget);
        SpotlightTour.Step preview=tourControl(MainActivity.this.getString(R.string.home_open_a_preview),
                MainActivity.this.getString(R.string.home_tap_a_supported_file_to_open_it_here),
                this::tourFileTarget);
        SpotlightTour.Step settings=new SpotlightTour.Step(MainActivity.this.getString(R.string.home_open_settings),
                MainActivity.this.getString(R.string.home_tap_the_gear_at_the_bottom_of_the),this::tourSettingsTarget);
        java.util.List<SpotlightTour.Topic> topics=Arrays.asList(
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_search_filters),MainActivity.this.getString(R.string.home_search_combine_file_types_and_save_queries),
                find,
                tourControl(MainActivity.this.getString(R.string.home_combine_search_terms),MainActivity.this.getString(R.string.home_use_quotes_for_an_exact_phrase_for_alternatives),()->query),
                tourControl(MainActivity.this.getString(R.string.home_choose_one_category),MainActivity.this.getString(R.string.home_tap_anything_to_choose_a_single_category_such),()->category),
                categoryHold,
                tourControl(MainActivity.this.getString(R.string.home_filter_by_extension),MainActivity.this.getString(R.string.home_where_the_file_extensions_icon_appears_use_it),()->subtypeButton.isShown()?subtypeButton:category),
                tourControl(MainActivity.this.getString(R.string.home_search_options),MainActivity.this.getString(R.string.home_toggle_match_case_whole_words_include_folder_paths),()->optionsButton),
                tourControl(MainActivity.this.getString(R.string.home_clear_text_without_losing_a_folder),MainActivity.this.getString(R.string.home_with_a_search_and_folder_active_hold_the),()->clearSearch.isShown()?clearSearch:query),
                tourControl(MainActivity.this.getString(R.string.home_save_or_revisit_a_search),MainActivity.this.getString(R.string.home_more_actions_search_has_save_search_recent_and),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_refresh_the_index_or_export_results),MainActivity.this.getString(R.string.home_refresh_reloads_the_current_folder_or_updates_the),()->refresh.isShown()?refresh:findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_search_the_web_on_purpose),MainActivity.this.getString(R.string.home_when_a_web_shortcut_appears_in_search_tap),()->webSuggestion.isShown()?webSuggestion:query)),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_files_storage_tree),MainActivity.this.getString(R.string.home_browse_folders_check_space_and_find_saved_locations),
                sidebar,browse,
                tourControl(MainActivity.this.getString(R.string.home_move_around_a_folder),MainActivity.this.getString(R.string.home_use_the_up_arrow_to_return_or_tap),()->folderBar.isShown()?folderPath:locationsButton),
                tourSidebar(MainActivity.this.getString(R.string.home_open_the_folder_tree),MainActivity.this.getString(R.string.home_open_folder_tree_to_expand_folders_without_leaving),MainActivity.this.getString(R.string.home_folder_tree)),
                tourSidebar(MainActivity.this.getString(R.string.home_recent_saved_folders),MainActivity.this.getString(R.string.home_recall_a_recently_opened_folder_or_bookmark_the),MainActivity.this.getString(R.string.home_recent_saved)),
                tourSidebar(MainActivity.this.getString(R.string.home_check_used_and_available_space),MainActivity.this.getString(R.string.home_the_sidebar_lists_internal_storage_and_any_detected),MainActivity.this.getString(R.string.home_storage_overview)),
                tourSidebar(MainActivity.this.getString(R.string.home_review_cleanup_candidates),MainActivity.this.getString(R.string.home_cleaner_and_duplicate_finder_are_separate_review_the),MainActivity.this.getString(R.string.home_cleaner)),
                tourSidebar(MainActivity.this.getString(R.string.home_review_exact_duplicates),MainActivity.this.getString(R.string.home_open_an_exact_match_group_check_which_copy),MainActivity.this.getString(R.string.home_duplicate_finder)),
                tourControl(MainActivity.this.getString(R.string.home_build_the_file_index),MainActivity.this.getString(R.string.home_on_an_empty_search_index_tap_build_index),()->emptyAction.isShown()?emptyAction:refresh.isShown()?refresh:findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_file_access_and_start_location),MainActivity.this.getString(R.string.home_settings_storage_indexing_controls_file_access_start_location),()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_map_sort_view),MainActivity.this.getString(R.string.home_read_the_map_change_the_layout_and_set),
                map,
                tourControl(MainActivity.this.getString(R.string.home_map_your_search_results),MainActivity.this.getString(R.string.home_choose_view_then_map_results_to_compare_sizes),()->viewMode),
                tourControl(MainActivity.this.getString(R.string.home_browse_while_in_map),MainActivity.this.getString(R.string.home_search_within_the_current_folder_or_tap_the),()->mapListButton.isShown()?mapListButton:viewMode),
                tourControl(MainActivity.this.getString(R.string.home_read_the_map_legend),MainActivity.this.getString(R.string.home_color_compares_file_sizes_from_blue_to_red),()->mapLegend.isShown()?mapLegend:locationsButton),
                sort,layout),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_tabs_two_panes),MainActivity.this.getString(R.string.home_keep_different_folders_open_and_transfer_between_panes),
                tabs,
                tourControl(MainActivity.this.getString(R.string.home_switch_windows),MainActivity.this.getString(R.string.home_use_switch_windows_to_change_workspace_tabs_resume),this::windowsButton),
                tourSidebar(MainActivity.this.getString(R.string.home_browse_two_folders),MainActivity.this.getString(R.string.home_open_two_pane_files_from_the_sidebar_choose),MainActivity.this.getString(R.string.home_two_pane_files)),
                tourSidebar(MainActivity.this.getString(R.string.home_transfer_between_panes),MainActivity.this.getString(R.string.home_select_files_in_one_pane_leave_the_destination),MainActivity.this.getString(R.string.home_two_pane_files))),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_previews_file_actions),MainActivity.this.getString(R.string.home_learn_the_file_menu_hold_and_slide_gesture),
                preview,holdFile,
                tourControl(MainActivity.this.getString(R.string.home_slide_to_change_the_target),MainActivity.this.getString(R.string.home_keep_your_finger_down_and_slide_onto_another),this::tourFileTarget),
                tourControl(MainActivity.this.getString(R.string.home_read_the_name_and_path),MainActivity.this.getString(R.string.home_in_the_standard_file_menu_tap_the_filename),this::tourFileTarget),
                tourControl(MainActivity.this.getString(R.string.home_find_file_actions_in_more_actions),MainActivity.this.getString(R.string.home_tap_the_three_dots_then_file_actions_select),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_choose_a_file_action),MainActivity.this.getString(R.string.home_the_two_column_menu_can_open_share_open),this::tourFileTarget),
                tourControl(MainActivity.this.getString(R.string.home_select_several_items),MainActivity.this.getString(R.string.home_hold_a_filename_then_tap_files_to_select),this::tourFileTarget),
                tourControl(MainActivity.this.getString(R.string.home_open_the_batch_actions),MainActivity.this.getString(R.string.home_use_selection_options_or_hold_an_already_selected),()->selectionBar.isShown()?selectionBar:tourFileTarget()),
                tourControl(MainActivity.this.getString(R.string.home_copy_move_and_paste),MainActivity.this.getString(R.string.home_choose_copy_or_move_browse_to_your_destination),()->pasteButton.isShown()?pasteButton:tourFileTarget()),
                tourControl(MainActivity.this.getString(R.string.home_preview_controls_depend_on_the_file),MainActivity.this.getString(R.string.home_images_can_zoom_pdfs_have_page_arrows_and),this::tourFileTarget),
                tourControl(MainActivity.this.getString(R.string.home_try_the_optional_quick_preview_menu),MainActivity.this.getString(R.string.home_settings_appearance_quick_preview_file_menu_makes_a),()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic(BuildConfig.SMS_ENABLED?MainActivity.this.getString(R.string.home_apps_contacts_sms):MainActivity.this.getString(R.string.home_apps_contacts),MainActivity.this.getString(R.string.home_find_installed_apps_and_use_optional_device_categories),
                tourControl(MainActivity.this.getString(R.string.home_find_installed_apps),MainActivity.this.getString(R.string.home_choose_apps_in_the_category_picker_results_show),()->category),
                tourControl(MainActivity.this.getString(R.string.home_find_a_contact),MainActivity.this.getString(R.string.home_choose_contacts_and_grant_android_access_only_if),()->category),
                BuildConfig.SMS_ENABLED
                    ?tourControl(MainActivity.this.getString(R.string.home_find_a_text_message),MainActivity.this.getString(R.string.home_in_this_edition_choose_sms_and_allow_access),()->category)
                    :tourControl(MainActivity.this.getString(R.string.home_downloaded_apks),MainActivity.this.getString(R.string.home_browse_downloads_in_files_to_find_apks_on),()->locationsButton)),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_anything_tools),MainActivity.this.getString(R.string.home_open_a_tool_choose_its_input_review_the),
                tourControl(MainActivity.this.getString(R.string.home_find_anything_tools),MainActivity.this.getString(R.string.home_open_more_actions_anything_tools_open_only_the),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_know_what_a_tool_will_change),MainActivity.this.getString(R.string.home_when_a_tool_offers_open_import_or_add),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_find_tools_that_run_on_this_device),MainActivity.this.getString(R.string.home_the_available_tools_depend_on_the_build_and),()->findViewById(R.id.overflow))),
            new SpotlightTour.Topic(MainActivity.this.getString(R.string.home_settings_help_updates),MainActivity.this.getString(R.string.home_customize_the_workspace_find_help_and_check_for),
                settings,
                tourControl(MainActivity.this.getString(R.string.home_move_the_search_bar),MainActivity.this.getString(R.string.home_settings_appearance_search_bar_position_switches_between_top),()->query),
                tourControl(MainActivity.this.getString(R.string.home_make_anything_look_right),MainActivity.this.getString(R.string.home_settings_appearance_controls_theme_accent_color_wallpaper_tint),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_keep_the_viewer_clear),MainActivity.this.getString(R.string.home_settings_appearance_auto_hide_controls_changes_when_supported),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_add_a_home_screen_widget),MainActivity.this.getString(R.string.home_open_more_actions_home_screen_widgets_choose_a),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_get_help_or_report_a_problem),MainActivity.this.getString(R.string.home_more_actions_help_has_quick_start_troubleshooting_and),()->findViewById(R.id.overflow)),
                tourControl(MainActivity.this.getString(R.string.home_check_for_updates),MainActivity.this.getString(R.string.home_use_more_actions_check_for_updates_to_see),()->findViewById(R.id.overflow)))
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
        folderPath.setText(mapSearchResults?(scoped?MainActivity.this.getString(R.string.home_map_results, displayFolderPath(folderScope)):MainActivity.this.getString(R.string.home_map_results_2))
                :displayFolderPath(storageMap?mapScope():folderScope));
        boolean trail=folderScope!=null&&!mapSearchResults&&!storageMap;
        if(trail){
            String home=internalStoragePath(),homeLabel=getString(R.string.home_internal_storage);
            if(!isInside(folderScope,home)){
                home="/";homeLabel=getString(R.string.home_device_root);
                for(Map.Entry<String,String> volume:removableLocations().entrySet())
                    if(isInside(folderScope,volume.getValue())){home=volume.getValue();homeLabel=volume.getKey();}
            }
            folderTrail.show(homeLabel,home,folderScope);
        }
        folderTrail.setVisibility(trail?View.VISIBLE:View.GONE);
        folderPath.setVisibility(trail?View.GONE:View.VISIBLE);
        newFolderButton.setVisibility(trail&&isFileManager()?View.VISIBLE:View.GONE);
        modeDots.show(isFileManager());
        modeDots.setVisibility(storageMap?View.GONE:View.VISIBLE);
        updatePlaces();updateRail();
        folderUp.setEnabled(back);folderUp.setAlpha(back?1f:.38f);
        folderUp.setVisibility(mapSearchResults&&!back?View.GONE:View.VISIBLE);
        folderUp.setContentDescription(atOverviewVolume()?MainActivity.this.getString(R.string.home_back_to_storage_overview):MainActivity.this.getString(R.string.home_parent_folder));
        boolean editable=isFolderView()&&(!mapSearchResults||scoped);
        folderPath.setClickable(editable);folderPath.setFocusable(editable);
        folderPath.setContentDescription(editable?(scoped?MainActivity.this.getString(R.string.home_edit_folder_path, folderScope):MainActivity.this.getString(R.string.home_choose_folder)):null);
        folderHistoryButton.setVisibility(editable?View.VISIBLE:View.GONE);
        query.setEnabled(true);mapListButton.setVisibility(isFolderView()?View.VISIBLE:View.GONE);
        updateRefreshControl();
        showMapList(mapList);
        clearSearch.setVisibility(visible?View.VISIBLE:View.GONE);
        query.setPaddingRelative(dp(48),0,dp(webSuggestion.getVisibility()==View.VISIBLE?96:visible?48:6),0);
        String folder=scoped?new File(folderScope).getName():"";
        boolean rootFolder="/".equals(folderScope),internalFolder=scoped&&internalStoragePath().equals(folderScope);
        android.content.res.Configuration viewport=getResources().getConfiguration();
        // The folder's name is right below the field, so a narrow screen only says what the field does.
        boolean shortHint=viewport.screenWidthDp>0&&viewport.screenWidthDp<480;
        query.setHint(shortHint?MainActivity.this.getString(R.string.home_search_hint):!scoped?(mapSearchResults?MainActivity.this.getString(R.string.home_search_mapped_files):MainActivity.this.getString(R.string.home_search_hint))
                :rootFolder?MainActivity.this.getString(R.string.home_search_root):internalFolder?MainActivity.this.getString(R.string.home_search_internal_storage):MainActivity.this.getString(R.string.home_search_in, folder));
        query.setContentDescription(scoped?MainActivity.this.getString(R.string.home_search_in, folderScope):mapSearchResults?MainActivity.this.getString(R.string.home_search_mapped_files):BuildConfig.SMS_ENABLED?MainActivity.this.getString(R.string.home_search_files_apps_contacts_and_sms):MainActivity.this.getString(R.string.home_search_files_apps_and_contacts));
        String description=hasQuery?MainActivity.this.getString(R.string.home_clear_search):back?MainActivity.this.getString(R.string.home_back_to_previous_folder):MainActivity.this.getString(R.string.home_clear_search);
        clearSearch.setContentDescription(description);clearSearch.setTooltipText(scoped?folderScope:description);
        locationsButton.setContentDescription(MainActivity.this.getString(R.string.home_open_sidebar));locationsButton.setTooltipText(MainActivity.this.getString(R.string.home_storage_and_navigation));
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
        if("/".equals(path))return MainActivity.this.getString(R.string.home_device_root);
        String internal=internalStoragePath();
        if(isInside(path,internal))return breadcrumb(MainActivity.this.getString(R.string.home_internal_storage),path.substring(internal.length()));
        String shared=Environment.getExternalStorageDirectory().getAbsolutePath();
        if(isInside(path,shared))return breadcrumb(MainActivity.this.getString(R.string.home_internal_storage),path.substring(shared.length()));
        if(cacheRootForLabels!=null&&isInside(path,cacheRootForLabels)){
            if(path.length()<=cacheRootForLabels.length()+1)return MainActivity.this.getString(R.string.home_test_files);
            String remainder=path.substring(cacheRootForLabels.length()+1);
            int slash=remainder.indexOf('/');
            return breadcrumb(MainActivity.this.getString(R.string.home_test_files),slash<0?"":remainder.substring(slash));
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
        if(isDeviceCategory(category.getSelectedItemPosition()))return;
        // Without a folder to go back to, the cross still has to clear the one that is set.
        if(canGoUp())backFolder();else if(folderScope!=null)clearSearchAndFolder(false,true);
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
    private void switchStorage(boolean root){if(root==index.isRootEnabled())return;rootPlace=null;beforeRoot=null;clearResultRows();clearSelection();rootHome=null;overviewVolumeRoot=null;folderHistory.clear();browseRestore=null;
        folderScope=null;index.setRootEnabled(root);adapter.notifyDataSetChanged();if(isFileManager())folderScope=internalStoragePath();
        initialRequested=true;runSearch();saveBrowseLocation();startIndexing(true);}
    private void openFileSettings(){try{startActivity(new Intent(Build.VERSION.SDK_INT>=30?Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION:Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}catch(Exception failure){startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}}
    private void offerFileAccess(){
        if(!inPermissionProbe()||probeIndex==index||isFinishing()||index.isRootEnabled()||FileIndex.hasAccess(this)
                ||prefs.getBoolean("fileAccessIntroShown",false))return;
        prefs.edit().putBoolean("fileAccessIntroShown",true).apply();
        new AnythingDialog(this).setTitle(MainActivity.this.getString(R.string.home_file_access))
                .setMessage(MainActivity.this.getString(R.string.home_allow_file_access_to_find_files_and_folders))
                .setPositiveButton(MainActivity.this.getString(R.string.home_continue),(dialog,which)->startIndexing()).setNegativeButton(MainActivity.this.getString(R.string.home_later),null).show();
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
            Toast.makeText(this,MainActivity.this.getString(R.string.home_indexing_is_paused_for_this_automated_test_session),Toast.LENGTH_LONG).show();
            return;
        }
        Intent request=new Intent(this,IndexService.class);
        if(scopeSwitch)request.setAction(IndexService.STORAGE_SWITCH);
        indexScopePermission=false;
        try{startForegroundService(request);}catch(Exception failure){showError(MainActivity.this.getString(R.string.home_could_not_start_indexing, FailureText.display(MainActivity.this, failure.getMessage())));}}
    private void requestDataAccess(int kind){String permission=kind==10?Manifest.permission.READ_CONTACTS:Manifest.permission.READ_SMS;
        String asked=kind==10?"askedContacts":"askedSms";if(prefs.getBoolean(asked,false)&&!shouldShowRequestPermissionRationale(permission)){
            waitingPermission=true;startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
        }else{prefs.edit().putBoolean(asked,true).apply();requestPermissions(new String[]{permission},kind==10?30:31);}}
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants){super.onRequestPermissionsResult(request,permissions,grants);
        if(request==10||request==32){
            boolean scopeSwitch=indexScopePermission;indexScopePermission=false;
            if(request==32||FileIndex.hasAccess(this))startIndexing(scopeSwitch);
        }else if(request==30||request==31){runSearch();if(today!=null)today.again();}else if(request==TodayFeed.CALENDAR_REQUEST||request==StepCounter.REQUEST){if(today!=null)today.build();else if(request==TodayFeed.CALENDAR_REQUEST)showLocations(locationsButton);}}
    @Override public void onContentChanged(Set<String> paths){thumbnails.revalidate(paths);if(today!=null)today.again();}
    @Override public void onChanged(FileIndex.State next){if(!index.isCurrentStorage(next))return;boolean changed=state.scanning!=next.scanning;state=next;
        updateRefreshControl();
        if(next.scanning){initialRequested=true;if(!isFolderView())status.setText(next.updating?next.status:MainActivity.this.getString(R.string.home_indexing, format(next.discoveredItems)));}
        if(next.error!=null&&!next.error.isEmpty())showError(next.error);
        boolean entriesChanged=next.entries!=lastEntries;
        if(entriesChanged||changed){lastEntries=next.entries;
            if(!searchRunning&&!isDeviceCategory(category.getSelectedItemPosition())&&(!isFolderView()||entriesChanged)
                    &&!applyingLiveRootDelta())updateFiles();}
        if(next.loaded&&!next.scanning&&!initialRequested){
            initialRequested=true;checkUpdates();
            // With access already given there is nothing to ask: the first index builds itself.
            if(next.entries.isEmpty()&&next.lastScanMillis==0&&FileIndex.hasAccess(this))startIndexing();
        }
        updateEmpty();}
    /** Like the refresh button, except that a pull never stops a scan that is already running. */
    private void refreshFromPull(){
        rootWatchFailedScope=null;
        if(isFolderView()&&!mapSearchResults)updateFiles();
        else if(isDeviceCategory(category.getSelectedItemPosition())){deviceSearch.invalidateApps();runSearch();}
        else if(!state.scanning)startIndexing();
    }
    private void updateRefreshControl(){
        boolean indexing=state.scanning&&(!isFolderView()||mapSearchResults);
        progress.setVisibility(indexing?View.VISIBLE:View.GONE);
        refresh.setImageResource(indexing?R.drawable.ic_stop:R.drawable.ic_refresh);
        refresh.setContentDescription(mapSearchResults?(indexing?MainActivity.this.getString(R.string.home_stop_indexing):MainActivity.this.getString(R.string.home_refresh_index)):storageMap?MainActivity.this.getString(R.string.home_refresh_storage_map):isFileManager()?MainActivity.this.getString(R.string.home_refresh_folder):indexing?MainActivity.this.getString(R.string.home_stop_indexing):MainActivity.this.getString(R.string.home_refresh_index));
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
        if(field==3)return (entry.modified>0?DateFormat.getDateTimeInstance().format(new Date(entry.modified)):MainActivity.this.getString(R.string.home_date_unknown))+" · "+entry.name;
        if(field==RecentFiles.SORT)return (entry.firstSeen()>0?DateFormat.getDateTimeInstance().format(new Date(entry.firstSeen())):MainActivity.this.getString(R.string.home_added_date_unknown))+" · "+entry.name;
        return entry.name;
    }
    private boolean gridCanSelect(){
        return (!storageMap||mapList)&&adapter!=null&&!adapter.items.isEmpty()
                &&provisionalSearchKey==null&&!(isFileManager()&&searchRunning&&!refreshResults);
    }
    private void updateSection(int position){
        if(sectionLabel==null||results==null)return;
        boolean canSelect=gridCanSelect(), hasSection=!isFolderView()&&!adapter.items.isEmpty();
        // The folder line above already counts what is here; the strip returns for searches and work in progress.
        boolean counted=isFolderView()&&!mapSearchResults&&!storageMap&&!searchRunning&&query.length()==0&&!adapter.items.isEmpty();
        int top=hasSection||status.getVisibility()==View.VISIBLE&&!counted?dp(24):0;
        resultStrip.setVisibility(top>0?View.VISIBLE:View.GONE);
        sectionLabel.setVisibility(hasSection?View.VISIBLE:View.GONE);
        boolean offerSelection=canSelect&&!selectionMode;
        if(gridSelect!=null){
            // It keeps its place with nothing to select, so the row never shows a hole.
            gridSelect.setVisibility(selectionMode||storageMap&&!mapList?View.GONE:View.VISIBLE);
            gridSelect.setEnabled(offerSelection);gridSelect.setAlpha(offerSelection?1f:.4f);
        }
        if(hasSection){
            DeviceSearch.Result device=adapter.deviceAt(position);
            String label=device==null?adapter.sections.labelAt(Math.max(0,position-adapter.devices.size())):categoryLabels[device.domain+8];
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
    /**
     * Opening a folder or clearing a search keeps the last rows on screen until the next ones are
     * ready, so the list changes in one frame. Only a slow folder gets the loading picture.
     */
    private boolean rowsHeld;
    private static final long HOLD_ROWS=350;
    private final Runnable dropRows=()->{
        if(!rowsHeld||isDestroyed())return;
        rowsHeld=false;clearResultRows();adapter.notifyDataSetChanged();replaceResults();updateEmpty();displayFolderOverview();
    };
    private AbsListView settling;
    private void holdRows(){
        provisionalSearchKey=null;
        if(rowsHeld)return;
        if(adapter.getCount()==0){clearResultRows();adapter.notifyDataSetChanged();return;}
        rowsHeld=true;ui.postDelayed(dropRows,HOLD_ROWS);
    }
    /** The next rows are here, or the hold is over: the layout may follow them now. */
    private void releaseRows(){
        if(!rowsHeld)return;
        rowsHeld=false;ui.removeCallbacks(dropRows);replaceResults();
    }
    private void runSearch(boolean refresh,IndexRootScanner.LiveChanges liveIdentity){
        if(!refresh&&adapter!=null&&query!=null&&state!=null&&isFolderView())holdRows();
        findResults(refresh&&!rowsHeld,liveIdentity);
    }
    private void findResults(boolean refreshViewport,IndexRootScanner.LiveChanges liveIdentity){if(query==null||state==null||searches.isShutdown())return;
        boolean map=storageMap,resultMap=mapSearchResults,folderMap=map&&!resultMap,manager=isFileManager()&&!map;
        if((folderMap||manager)&&probeIndex!=index&&!index.isRootEnabled()&&!FileIndex.hasAccess(this)){
            sequence.incrementAndGet();
            if(pending!=null)pending.cancel(true);
            if(deviceCancellation!=null)deviceCancellation.cancel();
            releaseRows();clearResultRows();adapter.notifyDataSetChanged();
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
        if(map&&!rowsHeld&&!Objects.equals(mapRowsScope,scope)&&!adapter.items.isEmpty()){
            clearResultRows();adapter.notifyDataSetChanged();
        }
        boolean subtypes=(kind>0&&kind<9&&kind!=2)||(kind==0&&types!=0&&(types&~(1<<2))!=0);
        subtypeButton.setVisibility(subtypes?View.VISIBLE:View.GONE);subtypeButton.setActivated(subtype!=null);
        subtypeButton.setContentDescription(subtype==null?MainActivity.this.getString(R.string.home_file_extensions):MainActivity.this.getString(R.string.home_file_extension, (subtype.isEmpty()?MainActivity.this.getString(R.string.home_no_extension):subtype)));
        updateSearchControls();
        if(pending!=null)pending.cancel(true);searches.purge();if(deviceCancellation!=null)deviceCancellation.cancel();
        if (fileSearch && !loadedScope && !selectionMode) {
            if(rowsHeld){releaseRows();clearResultRows();adapter.notifyDataSetChanged();}
            searchRunning = false;
            if (searchKey!=null&&provisionalSearchKey == null && (rootMode || probeIndex==index || FileIndex.hasAccess(this))) {
                List<FileEntry> saved = SavedSearchRows.read(prefs, searchKey);
                if (!saved.isEmpty()) {
                    provisionalSearchKey = searchKey;
                    adapter.items = saved;
                    adapter.sections = FileSections.build(getResources().getStringArray(R.array.home_section_labels),saved, field);
                    adapter.notifyDataSetChanged();
                }
            }
            status.setText(provisionalSearchKey == null ? MainActivity.this.getString(R.string.home_loading_index_2) : MainActivity.this.getString(R.string.home_saved_results_loading_index));
            updateEmpty();
            return;
        }
        final CancellationSignal cancellation=new CancellationSignal();deviceCancellation=cancellation;searchRunning=true;refreshResults=refreshViewport;
        List<FileEntry> previousRows=rowsHeld?Collections.emptyList():adapter.items;
        if(resultMap)status.setText(loadedScope?MainActivity.this.getString(R.string.home_mapping_indexed_results):MainActivity.this.getString(R.string.home_loading_index_2));
        else if(map)status.setText(mapTotalBytes>0?getString(R.string.home_chk_storage_bytes,size(mapTotalBytes)):getString(R.string.home_chk_storage));
        else if(adapter.items.isEmpty()&&kind<9&&!refreshViewport)status.setText(loadedScope||manager?MainActivity.this.getString(R.string.home_loading_results):MainActivity.this.getString(R.string.home_loading_index_2));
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
                File storage=new File(internalStoragePath());String storageName=storage.getName(),storageParent=storage.getParent();
                for(int pass=0;pass<passes&&matchesInOrder.isEmpty();pass++){
                    boolean fuzzy=pass!=0;
                    int inspected=0;
                    for(int i=0;i<candidates.size();i++){if((i&511)==0&&(Thread.currentThread().isInterrupted()||sequence.get()!=ticket))return;
                        FileEntry e=candidates.get(i);if(!includeHidden&&e.hidden)continue;
                        if(suppressGenerated&&e.generatedThumbnail())continue;
                        // The storage itself is not a find; as a result it would read "0".
                        if(!manager&&e.directory&&e.parent.equals(storageParent)&&e.name.equals(storageName))continue;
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
            FileSections sections=manager||map?FileSections.EMPTY:reuseRoot?cached.sections:FileSections.build(getResources().getStringArray(R.array.home_section_labels),found,field);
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
                boolean swapped=rowsHeld;releaseRows();
                Bundle restore=browseRestore;
                if(restore==null&&refreshViewport&&settling!=results&&results.getChildCount()>0){
                    Bundle visible=browseLocation();
                    if(selectionMode||visible.getInt("position")!=0||visible.getInt("top")<0)restore=visible;
                }
                boolean changed=swapped||provisionalSearchKey!=null||!sameRows||adapter.devices!=deviceResults;
                provisionalSearchKey = null;
                if(changed)retainSelection(found);
                adapter.items=found;if(livePreview!=null)livePreview.refresh();adapter.devices=deviceResults;adapter.sections=sections;
                if(changed){
                    if(map)showMapTiles(scope,tiles,analysis,presentation);
                    else {mapSizes=Collections.emptyMap();mapTotalBytes=0;}
                }
                availableSubtypes=subtypeChoices;
                if(firstPage!=null){devicePages.add(firstPage);deviceNext=firstPage.next;if(deviceNext!=null){deviceStarts.add(deviceNext);deviceOffsets.add((long)firstPage.results.size());}}
                totalFileMatches=map?adapter.items.size():matches;lastSearchMillis=elapsed;typoResults=similarNames;
                if(changed){adapter.notifyDataSetChanged();
                    if(restore!=null){if(state.loaded||manager||map){restoreBrowsePosition(restore);browseRestore=null;}}
                    else {
                        restoreResultOffset(0,0);
                        // Until the list has really moved, its old position belongs to the rows before these.
                        settling=results;AbsListView moved=results;
                        moved.addOnLayoutChangeListener(new View.OnLayoutChangeListener(){
                            @Override public void onLayoutChange(View view,int l,int t,int r,int b,int ol,int ot,int or,int ob){view.removeOnLayoutChangeListener(this);if(settling==moved)settling=null;}
                        });
                    }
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
                if(!reportedFullyDrawn&&(state.loaded||kind>=9)){reportedFullyDrawn=true;if(today!=null)today.again();
                    ui.postDelayed(()->{if(!isDestroyed())submitFileAction(deviceSearch::warmApps);},1500);reportFullyDrawn();}
                if(kind<9&&index.isCurrentStorage(state)&&state.loaded&&state.entries!=entries&&!applyingLiveRootDelta())runSearch(true,liveIdentity);});
        }catch(android.os.OperationCanceledException|java.util.concurrent.CancellationException ignored){}catch(Exception failure){ui.post(()->{if(sequence.get()!=ticket||isDestroyed()||rootMode!=index.isRootEnabled())return;searchRunning=false;
            releaseRows();
            if(!refreshViewport){clearResultRows();adapter.notifyDataSetChanged();}
            showError(FailureText.display(MainActivity.this, failure.getMessage()));status.setText(manager||folderMap?MainActivity.this.getString(R.string.home_folder_unavailable):MainActivity.this.getString(R.string.home_search_unavailable));updateEmpty();});}});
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
        if(sequence.get()!=ticket||isDestroyed()||!adapter.items.isEmpty()&&!rowsHeld)return;
        releaseRows();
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
                retainSelection(rows);adapter.items=rows;if(livePreview!=null)livePreview.refresh();totalFileMatches=rows.size();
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
            }catch(android.os.OperationCanceledException ignored){}catch(Exception failure){ui.post(()->{if(isDestroyed()||sequence.get()!=ticket)return;searchRunning=false;showError(FailureText.display(MainActivity.this, failure.getMessage()));});}});
        }catch(RejectedExecutionException busy){searchRunning=false;}
    }
    private boolean emptySearchesAll;
    private void updateEmpty(){if(empty==null||rowsHeld)return;updateSection(results.getFirstVisiblePosition());boolean noResults=adapter.getCount()==0;int categoryPosition=category.getSelectedItemPosition();
        boolean waiting=(isFileManager()&&!storageMap&&searchRunning&&!refreshResults)
                // A settled empty result is content too. Background freshness checks
                // must not replace it with a skeleton on every index notification.
                ||(noResults&&(searchRunning&&!refreshResults||categoryPosition<9&&(!storageMap||mapSearchResults)&&(!state.loaded||state.scanning)));
        boolean hideFolderContent=isFolderView()&&(waiting||noResults);
        results.setVisibility(storageMap&&!mapList?View.GONE:hideFolderContent?View.INVISIBLE:View.VISIBLE);
        mapView.setVisibility(!storageMap||mapList?View.GONE:hideFolderContent?View.INVISIBLE:View.VISIBLE);
        boolean coldLoading=noResults&&state.loaded&&state.lastScanMillis==0&&state.scanning;
        skeleton.setStyle(coldLoading?LoadingSkeleton.BRAND:activeLayout==3?LoadingSkeleton.GRID:LoadingSkeleton.LIST);
        skeleton.setVisibility(waiting?View.VISIBLE:View.GONE);empty.setVisibility(noResults&&!waiting?View.VISIBLE:View.GONE);emptyAction.setVisibility(View.GONE);emptyClearsRules=false;emptySearchesAll=false;if(!noResults)return;
        int c=category.getSelectedItemPosition();
        if(isFolderView()&&!mapSearchResults){
            if(probeIndex!=index&&!index.isRootEnabled()&&!FileIndex.hasAccess(this)){
                emptyText.setText(storageMap?MainActivity.this.getString(R.string.home_allow_access_to_map_storage):MainActivity.this.getString(R.string.home_allow_access_to_browse_files));
                emptyAction.setText(R.string.ui_allow_file_access);emptyAction.setVisibility(View.VISIBLE);
            }else emptyText.setText(query.length()==0?MainActivity.this.getString(R.string.home_folder_is_empty):MainActivity.this.getString(R.string.home_no_matches_in_this_folder));
        }
        else if(c==10&&!DeviceSearch.hasContacts(this)){emptyText.setText(R.string.ui_search_contacts_by_name_or_number);emptyAction.setText(R.string.ui_allow_contacts);emptyAction.setVisibility(View.VISIBLE);}
        else if(c==11&&!DeviceSearch.hasSms(this)){emptyText.setText(R.string.ui_search_sms_by_sender_or_message);emptyAction.setText(R.string.ui_allow_sms);emptyAction.setVisibility(View.VISIBLE);}
        else if(c>=9)emptyText.setText(searchRunning?MainActivity.this.getString(R.string.home_searching):MainActivity.this.getString(R.string.home_no_results));
        else if(!state.loaded)emptyText.setText(R.string.ui_loading_index);else if(state.scanning)emptyText.setText(R.string.ui_building_file_index);
        else if(state.entries.isEmpty()){emptyText.setText(state.error!=null&&!state.error.isEmpty()?state.error:getString(R.string.ui_no_files_indexed));emptyAction.setText(index.isRootEnabled()||FileIndex.hasAccess(this)?MainActivity.this.getString(R.string.home_build_index):MainActivity.this.getString(R.string.home_allow_file_access));emptyAction.setVisibility(View.VISIBLE);}
        else emptyText.setText(R.string.ui_no_results);
        // A strict rule left on is the usual reason for nothing found; one tap searches without it.
        if(query.length()>0&&(matchCase||wholeWord||regex)&&(isFolderView()||c<9)&&emptyAction.getVisibility()!=View.VISIBLE){
            emptyClearsRules=true;emptyAction.setText(matchCase&&!wholeWord&&!regex?R.string.search_ignore_case:R.string.search_clear_rules);emptyAction.setVisibility(View.VISIBLE);
        }else if(query.length()>0&&!storageMap&&(isFileManager()||c>0&&!searchRunning)&&emptyAction.getVisibility()!=View.VISIBLE){
            // Not in this folder or of this kind, but it may well be somewhere else.
            emptySearchesAll=true;emptyAction.setText(R.string.search_everywhere);emptyAction.setVisibility(View.VISIBLE);
        }
    }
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
    private boolean modeSwipe,modeSwiping,modeReady;
    private float modeStartX,modeStartY;
    /** A sideways swipe on the search bar or the row below it moves between Search and Files. */
    private boolean handleModeSwipe(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            modeSwipe=modeSwiping=modeReady=false;
            if(searchBar==null||selectionMode||storageMap||drawerSwipe||spotlightTour!=null||navigationMenu!=null
                    ||query.hasFocus()&&query.length()>0)return false;
            android.graphics.Rect bounds=new android.graphics.Rect();
            int x=(int)event.getRawX(),y=(int)event.getRawY();
            boolean onBar=searchBar.getGlobalVisibleRect(bounds)&&bounds.contains(x,y)
                    ||category.getGlobalVisibleRect(bounds)&&bounds.contains(x,y)
                    ||modeDots.getGlobalVisibleRect(bounds)&&bounds.contains(x,y);
            modeSwipe=onBar;modeStartX=event.getX();modeStartY=event.getY();
            return false;
        }
        if(!modeSwipe)return false;
        float dx=event.getX()-modeStartX,dy=event.getY()-modeStartY;
        boolean files=isFileManager(),rtl=getWindow().getDecorView().getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
        // Files sits after Search, so it comes in from the end side.
        boolean valid=dx<0!=rtl?!files:files;
        int width=Math.max(1,body.getWidth());
        switch(action){
            case MotionEvent.ACTION_POINTER_DOWN:
                if(modeSwiping)settleModeSwipe();
                modeSwipe=false;return modeSwiping;
            case MotionEvent.ACTION_MOVE:
                if(!modeSwiping){
                    if(Math.abs(dy)>dp(14)&&Math.abs(dy)>Math.abs(dx)){modeSwipe=false;return false;}
                    if(Math.abs(dx)<dp(14)||Math.abs(dx)<Math.abs(dy)*1.6f)return false;
                    modeSwiping=true;
                    MotionEvent cancel=MotionEvent.obtain(event);cancel.setAction(MotionEvent.ACTION_CANCEL);
                    try{super.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
                    body.animate().cancel();
                }
                float pull=valid?dx*.6f:dx*.12f;
                body.setTranslationX(pull);
                body.setAlpha(1-Math.min(.55f,Math.abs(pull)/width));
                modeDots.drag(valid?Math.min(1,Math.abs(dx)/dp(84)):0,files);
                boolean ready=valid&&Math.abs(dx)>=dp(84);
                if(ready!=modeReady){modeReady=ready;TouchFeedback.play(searchBar,ready?TouchFeedback.Cue.READY:TouchFeedback.Cue.CANCEL);}
                return true;
            case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL:
                if(!modeSwiping)return modeSwipe=false;
                modeSwipe=modeSwiping=false;
                if(modeReady&&action==MotionEvent.ACTION_UP)slideToMode(files?0:1,dx<0?-1:1);
                else settleModeSwipe();
                return true;
        }
        return modeSwiping;
    }
    private void settleModeSwipe(){
        modeDots.show(isFileManager());
        body.animate().translationX(0).alpha(1).setDuration(180).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }
    private void slideToMode(int mode,int direction){
        float travel=body.getWidth()*.28f;
        body.animate().translationX(direction*travel).alpha(.45f).setDuration(80).withEndAction(()->{
            if(isDestroyed())return;
            selectBrowseMode(mode);
            modeDots.show(mode==1);
            body.setTranslationX(-direction*travel*.6f);
            body.animate().translationX(0).alpha(1).setDuration(210)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f)).start();
        }).start();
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
                android.graphics.Rect railBounds=new android.graphics.Rect();
                if(tabRail.isShown()&&tabRail.getGlobalVisibleRect(railBounds)
                        &&railBounds.contains((int)event.getRawX(),(int)event.getRawY()))onMap=true;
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
        PanelPlace.touched(event);
        int action=event.getActionMasked();
        if(drawerSwipeHandled&&action!=MotionEvent.ACTION_DOWN)return handleDrawerGesture(event);
        if(itemActions!=null&&itemActions.dispatch(event,super::dispatchTouchEvent)){
            pullRefreshArmed=pinchArmed=pinchingResults=drawerSwipe=false;return true;
        }
        if(handleDrawerGesture(event))return true;
        if(handleModeSwipe(event)){pullRefreshArmed=pinchArmed=false;return true;}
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
                    if(provisionalSearchKey!=null){toast(MainActivity.this.getString(R.string.home_wait_for_current_search_results));break;}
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
                    else toast(MainActivity.this.getString(R.string.home_wait_for_the_index_before_renaming));break;
                case "Delete":if(provisionalSearchKey==null)
                    activeSheet=FileDeletion.confirm(this,Collections.singletonList(entry),index.isRootEnabled(),fileActions,()->{});
                    else toast(MainActivity.this.getString(R.string.home_wait_for_the_index_before_deleting));break;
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
    private void saveItemClipboard(FileEntry entry, boolean move) {saveItemsClipboard(Collections.singletonList(entry),move);}
    private void saveItemsClipboard(List<FileEntry> entries, boolean move) {
        if(provisionalSearchKey!=null){toast(MainActivity.this.getString(R.string.home_wait_for_the_index_before_copying_or_moving));return;}
        boolean root=index.isRootEnabled();
        submitFileAction(()->{
            FileClipboard.save(getApplicationContext(),entries,move,root);
            ui.post(()->{if(isDestroyed())return;railCopied(move);updateClipboard();
                toast(move?MainActivity.this.getString(R.string.home_choose_a_destination_to_move):MainActivity.this.getString(R.string.home_choose_a_destination_to_paste));});
        });
    }
    private void beginSelection(FileEntry entry,View source){if(longPressConsumed)return;
        if(provisionalSearchKey!=null){toast(MainActivity.this.getString(R.string.home_wait_for_the_index_before_selecting_files));return;}
        longPressConsumed=true;enterSelection();
        if(!isSelected(entry)){if(allSelected)selection.remove(entry.path());else selection.add(entry.path());}selected=entry;haptic(source);updateSelection();adapter.notifyDataSetChanged();}
    private void startGridSelection(View source){
        if(selectionMode||!gridCanSelect())return;
        longPressConsumed=false;
        enterSelection();haptic(source);updateSelection();adapter.notifyDataSetChanged();
        results.announceForAccessibility(MainActivity.this.getString(R.string.home_tap_files_to_select_them));
    }
    private void enterSelection(){selectionMode=true;query.dismissDropDown();query.clearFocus();
        getSystemService(android.view.inputmethod.InputMethodManager.class).hideSoftInputFromWindow(query.getWindowToken(),0);
        if(results.isShown())results.requestFocus();}
    private long selectionSize(){return allSelected?Math.max(0,totalFileMatches-selection.size()):selection.size();}
    private void toggle(FileEntry entry,View source){enterSelection();if(!selection.remove(entry.path()))selection.add(entry.path());selected=entry;haptic(source);updateSelection();adapter.notifyDataSetChanged();}
    private void clearSelection(){if(livePreview!=null)ui.post(livePreview::refresh);selectionMode=false;allSelected=false;longPressConsumed=false;selection.clear();if(selectionBar!=null){updateSelection();adapter.notifyDataSetChanged();}}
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
                    .append('\n').append(StorageMapView.typeLabel(MainActivity.this,entry)).append("  •  ")
                    .append(bytes<0?MainActivity.this.getString(R.string.home_unknown_size):size(bytes)).append(share);
            details.setSpan(new StyleSpan(Typeface.BOLD),0,entry.name.length(),0);
            if(!TextUtils.equals(mapSelection.getText(),details)){mapSelection.setText(details);mapDetails.scrollTo(0,0);}
        }

    }
    private void selectAll(){if(totalFileMatches==0){toast(MainActivity.this.getString(R.string.home_no_files_to_select));return;}enterSelection();allSelected=true;selection.clear();haptic(results);updateSelection();adapter.notifyDataSetChanged();}
    private void selectionMenu(View anchor){
        long count=selectionSize();
        boolean ready=count>0&&count<=FileClipboard.MAX_ITEMS&&provisionalSearchKey==null
                &&!FileOperationService.getState().running;
        Menu model=theme.popup(this,anchor).getMenu();
        model.add("Share").setIcon(R.drawable.ic_share).setEnabled(ready);
        model.add("Copy").setIcon(R.drawable.ic_copy).setEnabled(ready);
        model.add("Move").setIcon(R.drawable.ic_cut).setEnabled(ready);
        model.add("Rename").setIcon(R.drawable.ic_rename).setEnabled(ready);
        model.add("Compress to ZIP").setIcon(R.drawable.ic_archive).setEnabled(ready);
        model.add("Delete selected").setIcon(R.drawable.ic_delete).setEnabled(ready);
        ArrayList<FileEntry> comparison=ready&&count==2?actionSelection():null;
        String compareBytes=getString(R.string.compare_bytes_title),compareFolders=getString(R.string.compare_folders_title);
        if(comparison!=null&&comparison.size()==2){
            if(comparison.get(0).directory&&comparison.get(1).directory)model.add(compareFolders).setIcon(R.drawable.ic_two_pane_files);
            else if(!comparison.get(0).directory&&!comparison.get(1).directory){
                model.add("Compare files").setIcon(R.drawable.ic_two_pane_files);
                model.add(compareBytes).setIcon(R.drawable.ic_type_code);
            }
        }
        if(count==1&&selected!=null&&isSelected(selected)){
            model.add("Copy path").setIcon(R.drawable.ic_copy);
            model.add("Properties").setIcon(R.drawable.ic_document);
            if(storageMap)model.add("Open").setIcon(R.drawable.ic_file);
        }
        model.add("Select all results").setIcon(R.drawable.ic_select);
        model.add("Invert selection").setIcon(R.drawable.ic_refresh);
        model.add("Clear selection").setIcon(R.drawable.ic_close);
        MenuDialog parent=prepareNavigationMenu();
        MenuDialog[] shown=new MenuDialog[1];
        MenuDialog next=shown[0]=new MenuDialog(this,theme,anchor,model,indexCount(R.plurals.home_selection_count,count),4,value->{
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
                case "Compress to ZIP":compressSelection();break;
                case "Compare files":compareSelection(false);break;
                case "Delete selected":deleteSelection();break;
                case "Copy path":if(selected!=null&&selectionSize()==1&&isSelected(selected))copyPath(selected.path());break;
                case "Properties":if(selected!=null&&selectionSize()==1&&isSelected(selected))properties(selected);break;
                case "Open":if(selected!=null&&selectionSize()==1&&isSelected(selected))open(selected);break;
            }
        }).tiles();
        next.strip(viewModeStrip(()->shown[0].dismiss()));
        showNavigationMenu(next,parent);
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
            toast(MainActivity.this.getString(R.string.home_select_two_files_from_the_current_results));return;
        }
        ArrayList<FileEntry> pair=actionSelection();
        if(pair==null||pair.size()!=2||pair.get(0).directory||pair.get(1).directory){
            toast(MainActivity.this.getString(R.string.home_choose_two_files_not_folders));return;
        }
        FileEntry before=pair.get(0),after=pair.get(1);
        FileComparison.Mode mode=bytes?FileComparison.Mode.BYTES:FileComparison.mode(before.name,after.name);
        if(mode==null){toast(MainActivity.this.getString(R.string.home_choose_two_apks_two_dex_files_or_two));return;}
        if(activeSheet!=null)activeSheet.dismiss();
        activeSheet=FileCompareSheet.open(this,before,after,!bytes&&index.isRootEnabled(),mode,
                closed->{if(activeSheet==closed)activeSheet=null;});
    }
    private void saveClipboard(boolean move){if(selectionSize()==0){toast(MainActivity.this.getString(R.string.home_select_files));return;}if(selectionSize()>FileClipboard.MAX_ITEMS){toast(MainActivity.this.getString(R.string.home_choose_up_to_512_items_at_once));return;}
        List<FileEntry> entries=adapter.items;Set<String> marked=new HashSet<>(selection);boolean invert=allSelected,root=index.isRootEnabled();
        submitFileAction(()->{ArrayList<FileEntry> chosen=new ArrayList<>();
            for(FileEntry e:entries){if(Thread.currentThread().isInterrupted())return;if(invert!=marked.contains(e.path()))chosen.add(e);}
            FileClipboard.save(getApplicationContext(),chosen,move,root);ui.post(()->{if(isDestroyed())return;haptic(results);clearSelection();railCopied(move);updateClipboard();toast(move?MainActivity.this.getString(R.string.home_choose_a_destination_to_move):MainActivity.this.getString(R.string.home_choose_a_destination_to_paste));});});}
    private void updateClipboard(){if(pasteButton!=null)pasteButton.setVisibility(FileClipboard.count(this)>0?View.VISIBLE:View.GONE);updateRail();}
    private ArrayList<FileEntry> actionSelection(){
        if(selectionSize()==0){toast(MainActivity.this.getString(R.string.home_select_files));return null;}if(selectionSize()>FileClipboard.MAX_ITEMS){toast(MainActivity.this.getString(R.string.home_choose_up_to_512_items_at_once));return null;}
        ArrayList<FileEntry> chosen=new ArrayList<>();
        for(FileEntry entry:adapter.items)if(isSelected(entry))chosen.add(entry);
        return chosen;
    }
    private void deleteSelection(){
        if(provisionalSearchKey!=null){toast(MainActivity.this.getString(R.string.home_wait_for_current_results_before_deleting));return;}
        if(FileOperationService.getState().running){toast(MainActivity.this.getString(R.string.home_a_file_operation_is_already_running));return;}
        ArrayList<FileEntry> chosen=actionSelection();boolean root=index.isRootEnabled();
        if(chosen!=null)activeSheet=FileDeletion.confirm(this,chosen,root,fileActions,this::clearSelection,()->!root||index.isRootEnabled());}
    private void renameSelection(){ArrayList<FileEntry> chosen=actionSelection();if(chosen!=null)activeSheet=FileRename.show(this,chosen,index.isRootEnabled(),fileActions,this::clearSelection);}
    private void paste(){FileClipboard.Snapshot clipboard=FileClipboard.read(this);
        if(clipboard==null){updateClipboard();toast(MainActivity.this.getString(R.string.home_clipboard_is_empty));return;}
        AppSheet sheet=new AppSheet(this,clipboard.move?MainActivity.this.getString(R.string.home_move_files):MainActivity.this.getString(R.string.home_paste_files));
        LinearLayout content=sheet.content;
        TextView itemsLabel=sheet.text(getResources().getQuantityString(clipboard.move?R.plurals.home_pending_move:R.plurals.home_clipboard_copied,clipboard.entries.length(),clipboard.entries.length()),13,theme.muted);
        content.addView(itemsLabel);
        StringBuilder names=new StringBuilder();
        for(int i=0;i<clipboard.entries.length();i++){
            org.json.JSONObject entry=clipboard.entries.optJSONObject(i);
            if(entry==null)continue;
            if(names.length()>0)names.append('\n');
            names.append(new File(entry.optString("path")).getName());
        }
        TextView destinationLabel=sheet.text(MainActivity.this.getString(R.string.home_destination),13,theme.muted);
        destinationLabel.setPadding(0,dp(12),0,0);
        content.addView(destinationLabel);
        LinearLayout navigation=row();
        EditText destination=new Controls.Field(this);
        destination.setSingleLine();destination.setTextSize(14);
        destination.setContentDescription(MainActivity.this.getString(R.string.home_destination_folder));
        String initial=storageMap&&!mapSearchResults?mapScope():folderScope!=null?folderScope:Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath();
        destination.setText(initial);
        navigation.addView(destination,new LinearLayout.LayoutParams(0,dp(48),1));
        ImageButton browse=icon(R.drawable.ic_folder,MainActivity.this.getString(R.string.home_browse_destination));
        navigation.addView(browse);
        content.addView(navigation);
        TextView copiedNames=sheet.text(names.toString(),15,theme.ink);
        copiedNames.setPadding(0,dp(8),0,dp(4));
        content.addView(copiedNames);
        navigation.setFocusableInTouchMode(true);navigation.requestFocus();
        browse.setOnClickListener(v->{
            if(pathDialog!=null)return;
            String value=destination.getText().toString().trim();
            pathDialog=new FolderPathDialog(this,index,MainActivity.this.getString(R.string.home_choose_destination),value.isEmpty()?initial:value,this::normalizeFolderPath,
                    destination::setText,()->pathDialog=null,FolderPathDialog.defaultRoots(index,this::normalizeFolderPath),
                    folder->!"/".equals(folder),showHidden,true);
            pathDialog.show();
        });
        sheet.action(MainActivity.this.getString(R.string.home_clear_clipboard),false,false,()->{FileClipboard.clear(this);updateClipboard();});
        sheet.action(clipboard.move?MainActivity.this.getString(R.string.home_move_here):MainActivity.this.getString(R.string.home_paste_here),true,false,()->{
            try{
                String chosen=destination.getText().toString().trim();
                FileOperationService.start(this,chosen);haptic(results);clearSelection();railPasting=chosen;
            }
            catch(Exception failure){showError(FailureText.display(MainActivity.this, failure.getMessage()));}
        });
        sheet.show();
    }
    private void onOperationChanged(FileOperationService.State operation){if(isDestroyed())return;if(operation.running){
        if(saveSearchRows!=null){ui.removeCallbacks(saveSearchRows);saveSearchRows=null;}
        SavedSearchRows.clear(prefs);
        status.setText(operation.status);if(operation.completed>0&&operation.completed==operation.total)updateClipboard();}else{railPasted(operation);updateClipboard();if(operation.error!=null&&!operation.error.isEmpty())showError(operation.error);
        else if(isFolderView()&&!searchRunning)updateFiles();}}
    private interface FileAction {void run()throws Exception;}
    private void submitFileAction(FileAction action){try{fileActions.execute(()->{try{action.run();}catch(Exception failure){ui.post(()->{if(!isDestroyed())showError(FailureText.display(MainActivity.this, failure.getMessage()));});}});}catch(RejectedExecutionException busy){toast(MainActivity.this.getString(R.string.home_file_access_is_busy));}}
    private boolean livePreviewOn;
    private LivePreview livePreview;
    private ImageButton livePreviewToggle,newFolderButton;
    private ModeDots modeDots;
    private PathTrail folderTrail;
    private FolderPlaces folderPlaces;
    private FolderFacts folderFacts;
    private boolean placesRequested;
    private void tapFile(FileEntry entry){
        if(livePreviewOn&&!entry.directory){query.clearFocus();livePreview.show(entry);}else open(entry);
    }
    private static final String RAIL="tabRail";
    private CurveTabs tabRail;
    private TabForecast forecast;
    /** What the next tab is likely to follow: an action, or else the tab that is open. */
    private String railAfter,railSource,railPasting,railArrived,railFiles;
    private int sortBeforeRecent=-1;
    private boolean orderBeforeRecent;

    private void updateRailVisibility(){
        if(tabRail==null)return;
        android.view.WindowInsets insets=getWindow().getDecorView().getRootWindowInsets();
        boolean typing=insets!=null&&(Build.VERSION.SDK_INT>=30?insets.isVisible(android.view.WindowInsets.Type.ime())
                :insets.getSystemWindowInsetBottom()>dp(120));
        int shown=prefs.getBoolean(RAIL,true)&&!selectionMode&&!typing?View.VISIBLE:View.GONE;
        if(tabRail.getVisibility()!=shown)tabRail.setVisibility(shown);
    }
    private boolean showingRecent(){
        return !isFolderView()&&sort==RecentFiles.SORT&&descending&&query.length()==0&&category.getSelectedItemPosition()==0;
    }
    private static final int[] RAIL_KINDS={6,7,3,4,9};
    private static final String[] RAIL_KIND_IDS={"photos","videos","music","documents","apps"};
    private void openKind(int kind){
        leaveRecent();
        if(isFolderView())selectBrowseMode(0);
        multiTypes=0;prefs.edit().putInt("types",0).apply();
        if(rootHome==null)folderScope=null;
        if(category.getSelectedItemPosition()!=kind)category.setSelection(kind);else runSearch();
    }
    private String railCurrent(String downloads){
        if(storageMap&&!mapSearchResults)return "map";
        if(isFileManager())return rootPlace!=null?"root":downloads.equals(folderScope)?"downloads":"files";
        int kind=category.getSelectedItemPosition();
        for(int i=0;i<RAIL_KINDS.length;i++)if(RAIL_KINDS[i]==kind)return RAIL_KIND_IDS[i];
        return showingRecent()?"recent":"search";
    }
    private void updateRail(){
        if(tabRail==null||query==null||restoringWorkspace||!prefs.getBoolean(RAIL,true))return;
        if(forecast==null)forecast=TabForecast.read(prefs.getString("tabForecast",""));
        String downloads=normalizeFolderPath(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath());
        String current=railCurrent(downloads);
        if(current.equals("files")&&folderScope!=null)railFiles=folderScope;
        if(!current.equals("recent")&&sort!=RecentFiles.SORT)sortBeforeRecent=-1;
        List<CurveTabs.Tab> tabs=railTabs();measureStorage();
        List<CurveTabs.Tab> ahead=railSuggestions(current);
        if(ahead.isEmpty()){
            List<String> known=new ArrayList<>();for(CurveTabs.Tab tab:tabs)known.add(tab.id);
            String likely=forecast.next(railAfter==null?current:railAfter,known);
            for(int i=0;likely!=null&&i<tabs.size();i++)if(tabs.get(i).id.equals(likely)&&!likely.equals(current)){
                CurveTabs.Tab tab=tabs.remove(i);
                CurveTabs.Tab next=new CurveTabs.Tab(tab.id,tab.label,tab.icon,tab.place,true,tab.open);next.leaves=tab.leaves;ahead.add(next);break;
            }
        }
        for(int i=0;i<tabs.size();i++)if(tabs.get(i).id.equals(current)){tabs.addAll(i+1,ahead);break;}
        tabRail.show(tabs,current);
    }
    private List<CurveTabs.Tab> railTabs(){
        String downloads=normalizeFolderPath(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath());
        List<CurveTabs.Tab> tabs=new ArrayList<>();
        railTab(tabs,"web",R.string.rail_web,R.drawable.ic_navigation_globe,true,()->startActivity(BrowserActivity.openBrowser(this)));
        tabs.get(0).leaves=true;
        railTab(tabs,"cleaner",R.string.home_cleaner,R.drawable.ic_cleaner,true,()->showCleaner(CleanerSheet.Mode.TEMP_CACHE));
        railTab(tabs,"today",R.string.rail_today,R.drawable.ic_calendar,true,this::showToday);
        railTab(tabs,"search",R.string.home_search,R.drawable.ic_search,true,()->{leaveRecent();selectBrowseMode(0);});
        railTab(tabs,"files",R.string.home_files,R.drawable.ic_file_manager_outline,true,()->
                openDrawerFolder(railFiles==null?internalStoragePath():railFiles,false));
        railTab(tabs,"photos",R.string.rail_photos,R.drawable.ic_photo,true,()->openKind(6));
        railTab(tabs,"videos",R.string.places_videos,R.drawable.ic_video,true,()->openKind(7));
        railTab(tabs,"music",R.string.places_music,R.drawable.ic_audio,true,()->openKind(3));
        railTab(tabs,"downloads",R.string.home_downloads,R.drawable.ic_download,true,()->openDrawerFolder(downloads,false));
        railTab(tabs,"recent",R.string.rail_recent,R.drawable.ic_history,true,this::openRecent);
        railTab(tabs,"documents",R.string.home_documents,R.drawable.ic_document,true,()->openKind(4));
        railTab(tabs,"apps",R.string.rail_apps,R.drawable.ic_type_app,true,()->openKind(9));
        CurveTabs.Tab map=new CurveTabs.Tab("map",railFree==null?getString(R.string.home_map):getString(R.string.drawer_free,railFree),
                R.drawable.ic_storage_map,true,false,()->{railChosen("map");showStorageExplorer();});
        if(railFree!=null)map.spoken=getString(R.string.home_storage_map)+", "+getString(R.string.explorer_free,railFree,railTotal);
        tabs.add(map);
        railTab(tabs,"panes",R.string.rail_panes,R.drawable.ic_two_pane_files,true,this::showDualPane);
        railTab(tabs,"tools",R.string.rail_tools,R.drawable.ic_storage_drawer_tools,true,this::showAnythingTools);
        if(index.isRootEnabled()||TerminalWorkbenchActivity.rootOffered())railTab(tabs,"root",R.string.home_root,R.drawable.ic_root,true,this::showRootPlaces);
        return tabs;
    }
    private String railFree,railTotal;
    private long storageMeasured;
    private void measureStorage(){
        long now=android.os.SystemClock.elapsedRealtime();
        if(storageMeasured!=0&&now-storageMeasured<15_000)return;
        storageMeasured=now;
        submitFileAction(()->{
            android.os.StatFs disk=new android.os.StatFs(Environment.getExternalStorageDirectory().getAbsolutePath());
            long total=disk.getTotalBytes(),free=Math.max(0,Math.min(total,disk.getAvailableBytes()));
            if(total<=0)return;
            String left=size(free),all=size(total);
            float part=free/(float)total;
            // Android itself starts to complain near 5%; amber leaves time to act before that.
            int color=part<.07f?(theme.dark?0xFFFF8A80:0xFFB3261E):part<.15f?(theme.dark?0xFFF2B84B:0xFFB26A00):theme.accent;
            ui.post(()->{
                if(isDestroyed())return;
                railPart=1-part;railColor=color;tabRail.storage(railPart,color);
                if(!left.equals(railFree)){railFree=left;railTotal=all;updateRail();}
            });
        });
    }
    private void railTab(List<CurveTabs.Tab> tabs,String id,int label,int icon,boolean place,Runnable open){
        tabs.add(new CurveTabs.Tab(id,getString(label),icon,place,false,()->{railChosen(id);open.run();}));
    }
    /** What the last action leaves to do: put the files somewhere, then see them or go back for more. */
    private List<CurveTabs.Tab> railSuggestions(String current){
        List<CurveTabs.Tab> ahead=new ArrayList<>();
        if(FileClipboard.count(this)>0){
            boolean here=folderScope!=null&&isFolderView()&&!mapSearchResults;
            if(here&&!folderScope.equals(railSource))
                ahead.add(new CurveTabs.Tab("paste",getString(R.string.rail_paste_here),R.drawable.ic_paste,false,true,this::paste));
            for(String folder:pasteFolders()){
                if(ahead.size()>=2)break;
                if(folder.equals(folderScope)&&here||folder.equals(railSource)||!index.isRootEnabled()&&!isInside(folder,internalStoragePath()))continue;
                ahead.add(folderTab(folder));
            }
            if(ahead.isEmpty())ahead.add(new CurveTabs.Tab("paste",getString(R.string.rail_paste),R.drawable.ic_paste,false,true,this::paste));
        }else if(railArrived!=null){
            if(!railArrived.equals(folderScope))ahead.add(folderTab(railArrived));
            else if(railSource!=null&&!railSource.equals(folderScope))
                ahead.add(new CurveTabs.Tab("back",getString(R.string.rail_back_to,folderName(railSource)),R.drawable.ic_back,false,true,()->{
                    String source=railSource;railArrived=railSource=null;openDrawerFolder(source,false);
                }));
        }
        return ahead;
    }
    private CurveTabs.Tab folderTab(String folder){
        return new CurveTabs.Tab("to:"+folder,folderName(folder),R.drawable.ic_folder,false,true,()->openDrawerFolder(folder,false));
    }
    private String folderName(String folder){
        return folder.equals(internalStoragePath())?getString(R.string.home_internal_storage):new File(folder).getName();
    }
    private List<String> pasteFolders(){
        List<String> folders=new ArrayList<>();
        try{JSONArray saved=new JSONArray(prefs.getString("pasteFolders","[]"));for(int i=0;i<saved.length();i++)folders.add(saved.getString(i));}
        catch(org.json.JSONException damaged){/* Start over. */}
        return folders;
    }
    private void railCopied(boolean move){
        railAfter=move?"move":"copy";railArrived=null;
        railSource=folderScope!=null&&isFolderView()&&!mapSearchResults?folderScope:null;
    }
    private void railPasted(FileOperationService.State operation){
        storageMeasured=0;
        String folder=railPasting;railPasting=null;
        if(folder==null||operation.completed==0||operation.error!=null&&!operation.error.isEmpty())return;
        folder=normalizeFolderPath(folder);railArrived=folder;railAfter="paste";
        List<String> folders=pasteFolders();folders.remove(folder);folders.add(0,folder);
        prefs.edit().putString("pasteFolders",new JSONArray(folders.subList(0,Math.min(6,folders.size()))).toString()).apply();
    }
    private void railChosen(String id){
        String downloads=normalizeFolderPath(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getAbsolutePath());
        forecast.record(railAfter==null?railCurrent(downloads):railAfter,id);railAfter=null;
        prefs.edit().putString("tabForecast",forecast.write()).apply();
        if(FileClipboard.count(this)==0){railArrived=null;railSource=null;}
    }
    private void openRecent(){
        if(!showingRecent()){sortBeforeRecent=sort;orderBeforeRecent=descending;}
        sort=RecentFiles.SORT;descending=true;
        if(rootHome==null)folderScope=null;
        multiTypes=0;prefs.edit().putInt("types",0).apply();
        if(query.length()>0)query.setText("");
        if(isFolderView())selectBrowseMode(0);
        else if(category.getSelectedItemPosition()!=0)category.setSelection(0);
        else runSearch();
    }
    /** Recent borrows the sort order; search gets its own back. */
    private void leaveRecent(){
        if(sortBeforeRecent<0||!showingRecent())return;
        sort=sortBeforeRecent;descending=orderBeforeRecent;sortBeforeRecent=-1;runSearch();
    }
    private void setLivePreview(boolean on){
        livePreviewOn=on;prefs.edit().putBoolean("livePreview",on).apply();
        livePreviewToggle.setActivated(on);
        TouchFeedback.play(livePreviewToggle,TouchFeedback.Cue.TAP);
        if(!on)livePreview.hide();
        toast(getString(on?R.string.live_preview_on:R.string.live_preview_off));
    }
    /** Shortcuts belong at the top of a volume; inside a folder the list gets the whole height. */
    private void updatePlaces(){
        String base=internalStoragePath();
        boolean top=isFileManager()&&!storageMap&&base.equals(folderScope)&&query.length()==0;
        if(top&&!placesRequested){
            placesRequested=true;
            File shared=Environment.getExternalStorageDirectory();
            submitFileAction(()->{
                List<FolderPlaces.Place> found=FolderPlaces.find(this,shared,base);
                ui.post(()->{if(!isDestroyed()){folderPlaces.show(found);updatePlaces();}});
            });
        }
        folderPlaces.setVisibility(top&&!folderPlaces.isEmpty()?View.VISIBLE:View.GONE);
    }
    private void createFolder(){
        if(folderScope==null||storageMap)return;
        String parent=folderScope;
        activeSheet=NewFolderSheet.show(this,parent,displayFolderPath(parent),index.isRootEnabled(),fileActions,()->{
            TouchFeedback.play(results,TouchFeedback.Cue.DONE);toast(getString(R.string.home_new_folder_created));
            if(parent.equals(folderScope)){index.discoverOnOpen(parent);runSearch(true);}
        });
    }
    private void compressSelection(){
        List<FileEntry> files=actionSelection();
        if(files==null||files.isEmpty())return;
        activeSheet=ZipCreation.show(this,files,index.isRootEnabled(),fileActions,file->{
            clearSelection();TouchFeedback.play(results,TouchFeedback.Cue.DONE);
            toast(getString(R.string.zip_create_done,file.getName()));
            index.discoverOnOpen(file.getParent());if(isFolderView())runSearch(true);
        });
    }
    private void open(FileEntry e){
        if(revealedPreviewPath!=null){revealedPreviewPath=null;adapter.notifyDataSetChanged();}
        if(e.directory){
            navigateFolder(e.path());
            return;
        }
        prepareFileAction(e,false,false);
    }
    private void shareSelection(){shareFiles(actionSelection());}
    private void shareFiles(List<FileEntry> files){
        if(files==null||files.isEmpty())return;
        for(FileEntry entry:files)if(entry.directory){toast(MainActivity.this.getString(R.string.home_select_files_to_share));return;}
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
                if(clip==null){clip=ClipData.newRawUri(MainActivity.this.getString(R.string.home_selected_files),uri);mime=type==null?"*/*":type;}
                else{clip.addItem(new ClipData.Item(uri));if(!mime.equals(type))mime="*/*";}
            }
            Intent share=new Intent(Intent.ACTION_SEND_MULTIPLE).setType(mime).putParcelableArrayListExtra(Intent.EXTRA_STREAM,uris);
            share.setClipData(clip);share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ui.post(()->{if(!isDestroyed())try{startActivity(Intent.createChooser(share,MainActivity.this.getString(R.string.home_share)));}catch(Exception failure){toast(MainActivity.this.getString(R.string.home_no_compatible_app));}});
        });
    }
    private void prepareFilePreview(FileEntry e,List<FileEntry> ordered){
        boolean root=index.isRootEnabled();
        if(openingPreview)return;
        openingPreview=true;
        try{previews.purge();previews.execute(()->{PreviewSession session=PreviewSession.create(ordered,e.path(),root);ui.post(()->{openingPreview=false;
                if(isDestroyed()){PreviewSession.release(session.id);return;}
                startActivityForResult(FileViewerActivity.intent(this,null,e.name,e.path(),e.size).putExtra(PreviewSession.EXTRA,session.id),21);});});}
        catch(RejectedExecutionException busy){openingPreview=false;toast(MainActivity.this.getString(R.string.home_file_access_is_busy));}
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
        }catch(Exception failure){showError(FailureText.display(MainActivity.this, failure.getMessage()));}}
    private String accessFolder;
    private Map<String,String> accessLines=Collections.emptyMap();
    /** Outside shared storage a row says who may read, write and run it, read once for the whole folder. */
    private String accessOf(FileEntry entry){
        String folder=folderScope;
        if(folder==null||!isFileManager()||storageMap||!index.isRootEnabled()||!entry.parent.equals(folder)
                ||isInside(folder,internalStoragePath())&&!folder.contains("/Android/"))return null;
        if(!folder.equals(accessFolder)){
            accessFolder=folder;accessLines=Collections.emptyMap();
            submitFileAction(()->{
                Map<String,String> found=FileAccess.folder(folder);
                ui.post(()->{if(!isDestroyed()&&folder.equals(accessFolder)){accessLines=found;adapter.notifyDataSetChanged();}});
            });
        }
        return accessLines.get(entry.path());
    }
    private void properties(FileEntry e){FileProperties.show(this,e,e.path(),index);}
    private void copyPath(String value){getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(MainActivity.this.getString(R.string.home_file_path),value));haptic(results);toast(MainActivity.this.getString(R.string.home_path_copied));}
    private String indexCount(int resource,long count){
        return getResources().getQuantityString(resource,(int)Math.min(Integer.MAX_VALUE,count),format(count));
    }
    private void stats(){
        FileIndex.State s=index.getState();
        dialog(getString(R.string.home_index_title),getString(R.string.home_index_summary,
                indexCount(R.plurals.home_index_entries,s.entries.size()),
                getString(index.isRootEnabled()?R.string.menu_root_folders:R.string.menu_shared_storage),
                s.lastScanMillis==0?getString(R.string.home_never):DateFormat.getDateTimeInstance().format(new Date(s.lastScanMillis)),
                s.scanDurationMillis/1000.0,lastSearchMillis,s.status,
                indexCount(R.plurals.home_index_watches,s.watchCount),indexCount(R.plurals.home_index_denied,s.deniedDirectories)));
    }
    private void showError(String value){message.setText(value==null||value.isEmpty()?MainActivity.this.getString(R.string.home_action_unavailable):value);message.setVisibility(View.VISIBLE);}
    private void toast(String value){Toast.makeText(this,value,Toast.LENGTH_SHORT).show();}
    private void dialog(String title,String value){new AnythingDialog(this).setTitle(title).setMessage(value).setPositiveButton(MainActivity.this.getString(R.string.home_close),null).show();}
    private List<String> stored(String key){ArrayList<String> values=new ArrayList<>();try{JSONArray json=new JSONArray(prefs.getString(key,"[]"));for(int i=0;i<json.length();i++)values.add(json.getString(i));}catch(Exception ignored){}return values;}
    private void addQuery(String key,String value){List<String> values=stored(key);values.remove(value);values.add(0,value);if(values.size()>50)values=values.subList(0,50);prefs.edit().putString(key,new JSONArray(values).toString()).apply();}
    private void saveHistory(){if(query==null||hasIncomingSearch())return;String value=query.getText().toString().trim();prefs.edit().putString("query",value).apply();if(!value.isEmpty())addQuery("history",value);refreshHistory();}
    private void refreshHistory(){query.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_dropdown_item_1line,stored("history")){
        @Override public View getView(int at,View old,ViewGroup parent){TextView line=(TextView)super.getView(at,old,parent);line.setTypeface(getResources().getFont(R.font.inter));line.setTextSize(15);line.setTextColor(theme.ink);line.setPaddingRelative(dp(18),0,dp(18),0);return line;}});}
    private void chooseQuery(String title,String key){List<String> values=stored(key);if(values.isEmpty()){toast(MainActivity.this.getString(R.string.home_no_saved_searches));return;}new AnythingDialog(this).setTitle(title).setItems(values.toArray(new String[0]),(d,n)->query.setText(values.get(n)))
        .setNeutralButton(key.equals("history")?MainActivity.this.getString(R.string.home_clear_history):MainActivity.this.getString(R.string.home_clear_saved),(d,w)->{prefs.edit().remove(key).apply();if(key.equals("history"))query.setText("");refreshHistory();}).setNegativeButton(MainActivity.this.getString(R.string.home_close),null).show();}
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
    /** "Just now", "5 min. ago", or a date for anything older than a week. */
    static String ago(android.content.Context context,long time){
        long now=System.currentTimeMillis();
        if(now-time<60_000&&time-now<60_000)return context.getString(R.string.just_now);
        return android.text.format.DateUtils.getRelativeTimeSpanString(time,now,android.text.format.DateUtils.MINUTE_IN_MILLIS,
                android.text.format.DateUtils.FORMAT_ABBREV_ALL).toString();
    }
    static String size(long bytes) {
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
        String name=state.getString("fileName",getString(R.string.home_file));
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
            resumePreview.setText(count==1?MainActivity.this.getString(R.string.home_resume, minimizedPreviews.get(0).getString("fileName",getString(R.string.home_file)))
                    :MainActivity.this.getResources().getQuantityString(R.plurals.home_resume_latest_previews, count, count));
            resumePreview.setContentDescription(count==1?MainActivity.this.getString(R.string.home_resume_minimized_preview):MainActivity.this.getResources().getQuantityString(R.plurals.home_resume_latest_of_previews, count, count));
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
            discardMinimizedPreview(position);updatePreviewDock();toast(MainActivity.this.getString(R.string.home_reopen_this_file_with_the_current_storage_access));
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
            toast(MainActivity.this.getString(R.string.home_closed_the_oldest_preview_to_keep_four_windows));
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
        if(sourceUsedRoot&&!index.isRootEnabled()){toast(MainActivity.this.getString(R.string.home_reopen_this_file_with_the_current_storage_access));return true;}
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
                toast(MainActivity.this.getString(R.string.home_the_provider_did_not_grant_readable_access_to));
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
            long exported=count;ui.post(()->{if(!isDestroyed())toast(MainActivity.this.getResources().getQuantityString(R.plurals.home_exported_files, (int)Math.min(Integer.MAX_VALUE,exported), format(exported)));});}});}
    private static String csv(String value){return "\""+value.replace("\"","\"\"")+"\"";}

    private final class CategoryAdapter extends BaseAdapter {
        public int getCount(){return FILE_MANAGER+1;}public Object getItem(int p){return p==FILE_MANAGER?MainActivity.this.getString(R.string.home_file_manager):categoryLabels[p];}public long getItemId(int p){return p;}
        public View getView(int p,View reuse,ViewGroup parent){return make(p,reuse,false);}public View getDropDownView(int p,View reuse,ViewGroup parent){return make(p,reuse,true);}
        private View make(int p,View reuse,boolean dropdown){LinearLayout r;if(reuse==null){r=row();r.setPadding(dp(4),0,0,0);ImageView i=new ImageView(MainActivity.this);i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);r.addView(i,new LinearLayout.LayoutParams(dp(32),dp(32)));TextView label=text("",14);label.setPadding(dp(10),0,dp(2),0);label.setSingleLine();label.setEllipsize(TextUtils.TruncateAt.END);r.addView(label,new LinearLayout.LayoutParams(0,dp(48),1));r.setTag(new Object[]{i,label});}else r=(LinearLayout)reuse;
            Object[] h=(Object[])r.getTag();ImageView mark=(ImageView)h[0];TextView label=(TextView)h[1];
            mark.setImageDrawable(IconShape.of(MainActivity.this,theme,categoryGlyph(p),32));mark.setVisibility(View.VISIBLE);
            label.setPaddingRelative(dp(dropdown?8:6),0,0,0);
            label.setText(!dropdown&&p==FILE_MANAGER?MainActivity.this.getString(R.string.home_files):!dropdown&&p==0&&multiTypes!=0?typeLabel():(String)getItem(p));
            r.setBackgroundColor(dropdown?theme.surface:Color.TRANSPARENT);
            if(!dropdown&&label.getAutoSizeTextType()==TextView.AUTO_SIZE_TEXT_TYPE_NONE){
                // The name always fits beside the tools: it gets smaller before it would be cut.
                r.setPadding(dp(2),0,0,0);label.setSingleLine(false);label.setMaxLines(1);
                label.setLayoutParams(new LinearLayout.LayoutParams(0,dp(48),1));label.setGravity(Gravity.CENTER_VERTICAL);
                label.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            }r.setContentDescription(label.getText());return r;}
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
            String[] labels=new String[sections.labels.length+1];labels[0]=isDeviceCategory(category.getSelectedItemPosition())?categoryLabels[category.getSelectedItemPosition()]:BuildConfig.SMS_ENABLED?MainActivity.this.getString(R.string.home_apps_contacts_sms_2):MainActivity.this.getString(R.string.home_apps_contacts_2);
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
                    h.card.setStroke(dp(1),marked?theme.selectionLine():revealed?BLUE:Color.TRANSPARENT);
                }
            }
            if(h.card==null){
                // Sticky sort labels do not interrupt the underlying continuous results list.
                int edges=GroupedSurface.position(pos,getCount());
                GroupedSurface.fileRow(h.root,theme,edges,marked||revealed);
            }
            if(e!=null){h.name.setText(e.name);if (activeLayout==1) {
                    // In one folder every row has the same parent, so say what the item is instead.
                    String access=accessOf(e);
                    if(access!=null){FolderFacts.clear(h.path);h.path.setText(access);}
                    else if(isFileManager()&&!storageMap&&e.parent.equals(folderScope)){
                        if(e.directory){if(folderFacts==null)folderFacts=new FolderFacts(getApplicationContext());folderFacts.bind(h.path,e);}
                        else{FolderFacts.clear(h.path);h.path.setText(StorageMapView.typeLabel(MainActivity.this,e));}
                    }else{FolderFacts.clear(h.path);h.path.setText(displayFolderPath(e.parent));}
                }
                Long mappedSize=storageMap?mapBytes(e):null;
                String formatted=mappedSize!=null?(mappedSize<0?MainActivity.this.getString(R.string.home_unknown_size):size(mappedSize)):e.directory?"":size(e.size);
                boolean addedDate=!storageMap&&!isFileManager()&&sort==RecentFiles.SORT;
                String displayedDate=dateLabel(addedDate?e.firstSeen():e.modified);
                String dateDescription=addedDate?(displayedDate.isEmpty()?MainActivity.this.getString(R.string.home_added_date_unknown):MainActivity.this.getString(R.string.home_added_date,displayedDate)):null;
                
                // A small tile has room for one of the two. The date is already above the group.
                boolean one=activeLayout==3&&!formatted.isEmpty()&&gridTilePixels()<dp(150);
                if(activeLayout==3){h.date.setVisibility(one?View.GONE:View.VISIBLE);h.size.setVisibility(formatted.isEmpty()?View.GONE:View.VISIBLE);h.date.setGravity((formatted.isEmpty()?Gravity.START:Gravity.END)|Gravity.CENTER_VERTICAL);}
                h.size.setText(formatted);h.date.setText(addedDate&&displayedDate.isEmpty()?MainActivity.this.getString(R.string.home_unknown):displayedDate);
                thumbnails.bind(h.image,e,iconEdge,index.isRootEnabled());
                h.ownerActionDescription=getString(selectionMode?(marked?R.string.home_deselect_named:R.string.home_select_named):R.string.home_open_named,e.name);
                h.ownerDescription=e.directory?getString(R.string.home_folder_detail,e.name,e.parent):
                        getString(R.string.home_file_detail,e.name,e.parent,formatted);
                if(dateDescription!=null)h.ownerDescription=getString(R.string.home_dated,h.ownerDescription,dateDescription);
                if(revealed)h.ownerDescription=getString(R.string.home_revealed,h.ownerDescription);
                if(marked)h.ownerDescription=getString(R.string.home_marked,h.ownerDescription);
            }else{h.name.setText(device.title);if (activeLayout==1) {FolderFacts.clear(h.path);h.path.setText(device.subtitle);}h.size.setText("");if(activeLayout==3){h.size.setVisibility(View.GONE);h.date.setVisibility(View.VISIBLE);h.date.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);}h.date.setText(device.domain==DeviceSearch.APPS?"":device.domain==DeviceSearch.CONTACTS?MainActivity.this.getString(R.string.home_contact):device.date>0?dateLabel(device.date):MainActivity.this.getString(R.string.home_sms));
                if(device.domain==DeviceSearch.APPS)thumbnails.bindApp(h.image,device.packageName);
                else{

                    thumbnails.clearBinding(h.image);h.image.setTag(R.id.thumbnail_placeholder,null);
                    h.image.setImageTintList(null);h.image.setImageDrawable(new ConversationViews.Avatar(MainActivity.this,device.title,0));h.image.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                }
                h.ownerDescription=device.title+", "+device.subtitle;
                h.ownerActionDescription=getString(R.string.home_open_named,device.title);}
            h.root.setContentDescription(h.ownerDescription);
            h.picture.setContentDescription(h.ownerActionDescription);
            appOwnerBadges.bind(h.root,e,badge->{
                AppOwnerBadges.present(h.appOwner,theme,badge);
                h.root.setContentDescription(AppOwnerBadges.describe(MainActivity.this,h.ownerDescription,badge));
                h.picture.setContentDescription(AppOwnerBadges.describe(MainActivity.this,h.ownerActionDescription,badge));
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
            h.check.setContentDescription(MainActivity.this.getString(R.string.home_deselect_file));
            h.check.setVisibility(View.INVISIBLE);
            // A remote or keyboard moves by whole rows; the picture stays a touch target.
            h.picture.setFocusable(false);
            h.picture.setOnClickListener(v -> {
                if (h.entry == null) openDevice(h.device);
                else if (!longPressConsumed) {
                    if (!selectionMode) tapFile(h.entry);
                    else { toggle(h.entry, v); if (livePreviewOn && isSelected(h.entry)) livePreview.show(h.entry); }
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
            int badge=dp(style==3?22:12);if(style==3)pictureFrame.corner(dp(7));
            h.picture.addView(h.check,new FrameLayout.LayoutParams(badge,badge,Gravity.END|Gravity.TOP));
            pictureFrame.marks(h.image,h.check);
            h.name=text("",14);h.name.setEllipsize(TextUtils.TruncateAt.MIDDLE);h.path=text("",11);h.path.setTextColor(MUTED);h.path.setSingleLine();h.path.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            h.size=text("",11);h.date=text("",10.5f);h.size.setTextColor(MUTED);h.date.setTextColor(MUTED);
            if(style==3){h.root.setOrientation(LinearLayout.VERTICAL);h.root.setGravity(Gravity.TOP|Gravity.START);
                h.card=background(theme.expressive?theme.card:theme.chrome,18);h.root.setBackground(h.card);h.root.setClipToOutline(true);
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
