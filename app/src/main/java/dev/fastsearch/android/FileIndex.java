package dev.fastsearch.android;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import android.os.Build;
import android.os.Environment;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.FileEntryTable;

import java.io.File;
import java.io.FileOutputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Persistent filename/metadata index. All traversal and database work runs on one worker.
 * Completed immutable snapshots remain searchable during scans, cancellation and IO errors.
 */
public final class FileIndex {
    public interface Listener {
        void onChanged(State state);
        default void onContentChanged(Set<String> paths){}
    }

    private void notifyContentChanged(Set<String> paths){
        if(paths.isEmpty()||listeners.isEmpty())return;
        Set<String> snapshot=Collections.unmodifiableSet(new HashSet<>(paths));
        main.post(()->{for(Listener listener:listeners)listener.onContentChanged(snapshot);});
    }

    public static final class State {
        public final List<FileEntry> entries;
        public final boolean scanning;
        public final boolean loaded;
        public final int scannedDirectories;
        public final int deniedDirectories;
        /** Requested FileObservers, since Android does not confirm successful registration. */
        public final int watchCount;
        public final int totalDirectories;
        public final long lastScanMillis;
        public final long scanDurationMillis;
        public final String status;
        public final boolean updating;
        public final String error;
        /** Discovered rows in the current scan, separate from the committed index. */
        public final long discoveredItems;
        private final Boolean storageRoot;

        private State(List<FileEntry> entries, boolean scanning, boolean loaded,
                      int scannedDirectories, int deniedDirectories, int watchCount,
                      int totalDirectories, long lastScanMillis, long scanDurationMillis,
                      String status, String error, long discoveredItems, Boolean storageRoot) {
            this(entries,scanning,loaded,scannedDirectories,deniedDirectories,watchCount,totalDirectories,
                    lastScanMillis,scanDurationMillis,status,error,discoveredItems,storageRoot,false);
        }

        private State(List<FileEntry> entries, boolean scanning, boolean loaded,
                      int scannedDirectories, int deniedDirectories, int watchCount,
                      int totalDirectories, long lastScanMillis, long scanDurationMillis,
                      String status, String error, long discoveredItems, Boolean storageRoot, boolean updating) {
            this.updating=updating;
            this.entries = entries;
            this.scanning = scanning;
            this.loaded = loaded;
            this.scannedDirectories = scannedDirectories;
            this.deniedDirectories = deniedDirectories;
            this.watchCount = watchCount;
            this.totalDirectories = totalDirectories;
            this.lastScanMillis = lastScanMillis;
            this.scanDurationMillis = scanDurationMillis;
            this.status = status;
            this.error = error == null ? "" : error;
            this.discoveredItems = discoveredItems;
            this.storageRoot = storageRoot;
        }
    }

    private static final int WATCH_LIMIT = 2048;
    private static final int EVENT_LIMIT = 2048;
    private static final long COMMITTED_EVENT_MS=16, FIRST_EVENT_DELAY_MS=64, BURST_DELAY_MS=160;
    private long lastEventElapsed; // guarded by eventsLock
    private static final int DISCOVERY_BATCH_LIMIT = 128;
    private static final long RECONCILE_INTERVAL = 30_000;
    private static final int LARGE_SNAPSHOT_ROWS = 65_536;
    private static final Comparator<FileEntry> ORDER = (a, b) -> {
        int order = a.name.compareToIgnoreCase(b.name);
        return order != 0 ? order : a.comparePath(b);
    };
    // Process-wide index owns application context, not an Activity or Service.
    @SuppressWarnings("StaticFieldLeak")
    private static volatile FileIndex instance;

    public static FileIndex get(Context context) {
        FileIndex value = instance;
        if (value == null) synchronized (FileIndex.class) {
            value = instance;
            if (value == null) instance = value = new FileIndex(context);
        }
        return value;
    }

    /** Shared-storage permission only; root access is tested by the root scan itself. */
    public static boolean hasAccess(Context context) {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private final Context context;
    private final String boundedProbeRoot;
    private final String storageAlias=Environment.getExternalStorageDirectory().getAbsolutePath();
    private final String storageBacking=storageAlias.startsWith("/storage/emulated/")?"/data/media/"+new File(storageAlias).getName():storageAlias;
    private final String preferenceName;
    private final String databasePrefix;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "filename-index");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<Listener> listeners = new CopyOnWriteArraySet<>();
    private final AtomicBoolean scanQueued = new AtomicBoolean();
    private final AtomicBoolean loadQueued = new AtomicBoolean();
    private final AtomicBoolean catchUpQueued = new AtomicBoolean();
    private final Object catchUpLock = new Object();
    private boolean automaticCatchUpRunning, resumeAutomaticCatchUp;
    private boolean initialObserversPending, initialCatchUpDeferred;
    private volatile boolean interruptAutomaticCatchUp;
    private int pendingPathUpdates;
    private volatile int pendingOperationUpdates;
    private List<String> foregroundPaths = Collections.emptyList();
    private long[] foregroundStamps = new long[0];
    private int foregroundScopeVersion = -1;
    // Immutable shallow candidates; the foreground reader must not touch the observer map.
    private volatile List<String> foregroundCandidates = Collections.emptyList();
    private final AtomicBoolean discoveryQueued = new AtomicBoolean();
    private final AtomicBoolean foregroundDiscoveryRetry = new AtomicBoolean();
    private final AtomicBoolean mediaRequested = new AtomicBoolean();
    private final AtomicBoolean reconcileAfterScan=new AtomicBoolean();
    private final AtomicBoolean cancelRequested = new AtomicBoolean();
    private final AtomicBoolean scopeScanPending = new AtomicBoolean();
    private final AtomicInteger scopeVersion = new AtomicInteger();
    private final AtomicInteger storageRefreshVersion = new AtomicInteger(-1);
    private final AtomicInteger scanCancellationVersion = new AtomicInteger();
    private final Object eventsLock = new Object();
    private final Map<String, Integer> pendingEvents = new LinkedHashMap<>();
    private final Map<String, DirectoryObserver> observers = new HashMap<>();
    private volatile boolean rootEnabled;
    private volatile boolean closed;
    private volatile IndexRootScanner rootScanner;
    private volatile FileOperationProcess updateProcess;
    private volatile Runnable transactionProbe;
    private volatile Runnable cacheLoadProbe;
    private volatile Runnable foregroundDiscoveryProbe;
    private volatile boolean probeLiveWatching=true;
    private volatile List<String> rootPaths;
    private volatile State state;
    private long discoveredItems;
    // The following fields belong exclusively to the worker.
    private volatile Boolean activeRootMode;
    private Database database;
    private FileEntryTable entries = new FileEntryTable();
    private Set<String> readableDirectories = new HashSet<>();
    private Set<String> deniedDirectories = new HashSet<>();
    private List<FileEntry> snapshot = Collections.emptyList();
    private boolean loaded;
    private volatile boolean cacheLoadFailed;
    // After a failed read, re-inventory without dates before trusting absence in the recovered cache.
    private final Set<Boolean> uncertainDiscoveryScopes = new HashSet<>();
    private volatile boolean scannedThisProcess;
    private volatile boolean reconcileNeeded;
    private boolean eventTaskQueued;
    private boolean eventGap;
    private int rootAccessErrors;
    private int rootExcludedPaths;
    private long lastScanMillis;
    private long lastVerifiedSharedElapsed;
    private long discoverySequence;
    private long scanDurationMillis;
    private long lastProgress;
    private long lastReconcileElapsed;
    private int fullScanStarts;
    private int wholeReconcileStarts;
    private int lastFolderCatchUpRows;
    private String scanWarning = "";

    private FileIndex(Context context) {
        this(context, null, "");
    }

    private FileIndex(Context context, String boundedProbeRoot, String databasePrefix) {
        Context application = context.getApplicationContext();
        this.context = application == null ? context : application;
        state = new State(Collections.emptyList(), false, false, 0, 0, 0, 0, 0, 0,
                this.context.getString(R.string.index_state_initial), "", 0, null);
        this.boundedProbeRoot = boundedProbeRoot;
        this.databasePrefix = databasePrefix;
        this.preferenceName = databasePrefix + "filename-index";
        rootEnabled = this.context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)
                .getBoolean("root_enabled", false);
        rootPaths = selectedRoots(rootEnabled);
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    }

    public State getState() { return state; }

    static final class CleanerSnapshot {
        final List<FileEntry> entries;
        final int version;
        final List<String> warmDirectories;
        final long[] warmStamps;
        private CleanerSnapshot(List<FileEntry> entries,int version,List<String> warmDirectories,long[] warmStamps){
            this.entries=entries;this.version=version;this.warmDirectories=warmDirectories;this.warmStamps=warmStamps;
        }
    }

    /** A metadata lease only, acquired by Cleaner's background worker; do not start or wait on a scan. */
    CleanerSnapshot cleanerSnapshot(List<String> scopes,java.util.function.Predicate<String> allowed,
                                    java.util.function.BooleanSupplier cancelled)throws IOException {
        int version=scopeVersion.get();
        if(!cleanerScopeCurrent(version)||hasPendingWork())return null;
        CompletableFuture<CleanerSnapshot> captured=new CompletableFuture<>();
        try { worker.execute(()->{
            if(captured.isDone())return;
            synchronized(eventsLock){
                if(eventGap||eventTaskQueued||!pendingEvents.isEmpty()){captured.complete(null);return;}
            }
            synchronized(catchUpLock){
                if(pendingPathUpdates>0){captured.complete(null);return;}
            }
            State current=state;
            boolean ready=cleanerScopeCurrent(version)&&!hasPendingWork()&&loaded&&!cacheLoadFailed
                    &&!reconcileNeeded&&scannedThisProcess&&!initialObserversPending&&!current.scanning
                    &&current.error.isEmpty()&&Boolean.FALSE.equals(activeRootMode)
                    &&!uncertainDiscoveryScopes.contains(Boolean.FALSE)
                    &&CleanerIndexedCandidates.covers(scopes,rootPaths,readableDirectories,deniedDirectories,allowed);
            if(!ready){captured.complete(null);return;}
            long now=SystemClock.elapsedRealtime();
            if(CleanerIndexedCandidates.fresh(lastVerifiedSharedElapsed,now)){
                captured.complete(new CleanerSnapshot(current.entries,version,Collections.emptyList(),new long[0]));return;
            }
            // A restart/automatic directory-only catch-up cannot establish file metadata
            // freshness. Within this process, a short warm lease still requires every
            // requested folder watched, and the Cleaner worker checks its real stamp.
            if(!CleanerIndexedCandidates.warm(lastVerifiedSharedElapsed,now)){
                captured.complete(null);return;
            }
            List<String> directories=new ArrayList<>();
            long[] stamps=new long[CleanerIndexedCandidates.MAX_WARM_DIRECTORIES];
            int inspected=0;
            for(String folder:readableDirectories){
                if((inspected++&255)==0&&captured.isDone())return;
                if(!allowed.test(folder))continue;
                boolean inScope=false;
                for(String scope:scopes)if(CleanerIndexedCandidates.inside(folder,scope)){inScope=true;break;}
                if(!inScope)continue;
                FileEntry folderRow=entries.get(folder);
                if(!observers.containsKey(folder)||folderRow==null||!folderRow.directory
                        ||folderRow.modified<0||directories.size()>=stamps.length){
                    captured.complete(null);return;
                }
                stamps[directories.size()]=folderRow.modified;
                directories.add(folder);
            }
            captured.complete(directories.isEmpty()?null:new CleanerSnapshot(current.entries,version,
                    directories,Arrays.copyOf(stamps,directories.size())));
        }); }catch(RejectedExecutionException stopped){return null;}
        try{
            CleanerSnapshot ready=captured.get(100,TimeUnit.MILLISECONDS);
            CleanerScopedWalk.checkpoint(cancelled);
            return ready;
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException("Cleaner canceled.");
        }catch(java.util.concurrent.TimeoutException|java.util.concurrent.ExecutionException unavailable){return null;}
        finally{captured.cancel(false);}
    }

    /** Cleaner worker verifies the bounded warm lease without issuing a privileged read. */
    boolean checkCleanerSnapshot(CleanerSnapshot captured){
        if(!cleanerScopeCurrent(captured.version)||hasPendingWork()||state.entries!=captured.entries)return false;
        if(!captured.warmDirectories.isEmpty()){
            long[] actual=NativeDiscovery.modified(captured.warmDirectories);
            if(!CleanerIndexedCandidates.sameWarmStamps(captured.warmStamps,actual))return false;
        }
        synchronized(eventsLock){if(eventGap||eventTaskQueued||!pendingEvents.isEmpty())return false;}
        synchronized(catchUpLock){
            return pendingPathUpdates==0&&cleanerScopeCurrent(captured.version)&&!hasPendingWork()
                    &&state.entries==captured.entries;
        }
    }

    boolean cleanerScopeCurrent(int expectedVersion){
        return !closed&&!rootEnabled&&scopeVersion.get()==expectedVersion&&sharedAccess();
    }
    private final FolderSizes folderSizes=new FolderSizes(this);
    FolderSizes folderSizes(){return folderSizes;}
    int folderSizeGeneration(){return scopeVersion.get();}
    boolean safeFolderSizeSnapshot(State candidate,boolean root){
        return candidate.loaded&&Boolean.valueOf(root).equals(candidate.storageRoot)&&Boolean.valueOf(root).equals(activeRootMode)&&rootEnabled==root;
    }

    String passiveRootFolderAlias(String path){
        if(boundedProbeRoot!=null)return null;
        return FolderSizeWalk.sharedFolderAlias(path,backingPrefix(),sharedAlias());
    }
    String folderSizeIndexPath(String path){return indexPath(path);}
    boolean canUseFolderScopeSizeIndex(){return !closed&&sharedAccess();}

    FolderSizes.Result measurePassiveRootFolder(String alias,android.os.CancellationSignal cancellation,long deadline){
        return measureLocalFolder(alias,sharedAlias(),true,FolderSizes.PASSIVE_ENTRY_LIMIT,cancellation,deadline);
    }

    private FolderSizes.Result measureLocalFolder(String path,String anchor,boolean root,int limit,
            android.os.CancellationSignal cancellation,long deadline){
        FolderSizeWalk result=FolderSizeWalk.measureWithin(anchor==null?null:new File(anchor).toPath(),
                new File(path).toPath(),limit,
                ()->cancellation.isCanceled()||SystemClock.elapsedRealtime()>=deadline||rootEnabled!=root);
        if(result.denied)return FolderSizes.denied();
        if((!result.readable||result.partial)&&SystemClock.elapsedRealtime()>=deadline)
            return FolderSizes.timedOut(result.bytes);
        return !result.readable?FolderSizes.unavailable():result.partial?FolderSizes.partial(result.bytes):FolderSizes.exact(result.bytes);
    }

    FolderSizes.Result measureFolder(String path,boolean root,android.os.CancellationSignal cancellation,long deadline)throws IOException{
        cancellation.throwIfCanceled();
        if(rootEnabled!=root)return FolderSizes.unavailable();
        if(!root)return measureLocalFolder(path,null,false,FolderSizeWalk.ENTRY_LIMIT,cancellation,deadline);
        // Only the explicit Properties route may start this existing scoped metadata helper.
        if(!IndexRootScanner.mapAvailable(path))return FolderSizes.unavailable();
        IndexRootScanner scanner=new IndexRootScanner(context.getCacheDir(),
                new File(context.getApplicationInfo().nativeLibraryDir,"librootindex.so").getPath());
        cancellation.setOnCancelListener(scanner::cancel);
        try{
            long[] total={0};
            boolean[] top={false},hadRows={false},overflow={false};
            String prefix=path.endsWith("/")?path:path+"/";
            IndexRootScanner.Result scan=scanner.scanMap((name,directory,bytes,modified)->{
                cancellation.throwIfCanceled();
                if(name.equals(path)){top[0]=directory;return;}
                if(!name.startsWith(prefix))return;
                hadRows[0]=true;
                if(bytes<0||total[0]>Long.MAX_VALUE-bytes){overflow[0]=true;return;}
                if(directory&&bytes==Long.MAX_VALUE)overflow[0]=true;
                total[0]+=bytes;
            },path,true);
            boolean partial=scan.accessErrors!=0||scan.otherErrors!=0||scan.excludedPaths!=0||overflow[0];
            if(!top[0]||!hadRows[0]&&partial)return scan.accessErrors!=0?FolderSizes.denied():FolderSizes.unavailable();
            return partial?FolderSizes.partial(total[0]):FolderSizes.exact(total[0]);
        }finally{cancellation.setOnCancelListener(null);}
    }

    /** One catch-up per loaded scope/process; returning from a preview never repeats it. */
    public boolean needsCatchUp() { return !closed && !cacheLoadFailed && (!scannedThisProcess || reconcileNeeded); }
    boolean hasPendingWork() { return discoveryQueued.get() || scanQueued.get() || loadQueued.get() || catchUpQueued.get() || scopeScanPending.get() || storageRefreshVersion.get()>=0; }
    public boolean isRootEnabled() { return rootEnabled; }
    boolean isCurrentStorage(State candidate) { return candidate!=null&&Boolean.valueOf(rootEnabled).equals(candidate.storageRoot); }
    public List<String> roots() { return rootPaths; }

    List<FileEntry> listFolder(String path,android.os.CancellationSignal cancellation)throws IOException{
        return listFolder(path,cancellation,true,null);
    }
    List<FileEntry> listFolder(String path,android.os.CancellationSignal cancellation,boolean allowRoot)throws IOException {
        return listFolder(path,cancellation,allowRoot,null);
    }
    List<FileEntry> listFolder(String path,android.os.CancellationSignal cancellation,
            IndexRootScanner.LiveChanges identity)throws IOException {
        return listFolder(path,cancellation,true,identity);
    }
    private List<FileEntry> listFolder(String path,android.os.CancellationSignal cancellation,boolean allowRoot,
            IndexRootScanner.LiveChanges identity)throws IOException {
        ArrayList<FileEntry> entries = new ArrayList<>();
        if (rootEnabled&&allowRoot) {
            readRootFolder(path, cancellation, entries::add,identity);
        } else {
            File[] children = new File(path).listFiles();
            if (children == null) throw new IOException("Could not read this folder.");
            for (File child : children) {
                cancellation.throwIfCanceled();
                FileEntry entry = metadata(child);
                if (entry != null) entries.add(entry);
            }
        }
        return entries;
    }

    int scanMap(String path,boolean showHidden,android.os.CancellationSignal cancellation,StorageMapData data)throws IOException {
        return scanMap(path,showHidden,cancellation,data,null);
    }
    int scanMap(String path,boolean showHidden,android.os.CancellationSignal cancellation,
                StorageMapData data,IndexRootScanner.LiveChanges identity)throws IOException {
        if(rootEnabled){
            IndexRootScanner scanner=new IndexRootScanner(context.getCacheDir(),
                    new File(context.getApplicationInfo().nativeLibraryDir,"librootindex.so").getPath());
            cancellation.setOnCancelListener(scanner::cancel);
            try{
                IndexRootScanner.Sink rows=(name,directory,bytes,modified)->{
                    cancellation.throwIfCanceled();
                    if(!path.equals(name))data.addTile(new FileEntry(name,directory,directory?0:bytes,modified),bytes);
                };
                IndexRootScanner.Result result=identity==null?scanner.scanMap(rows,path,showHidden)
                        :scanner.scanPinnedMap(rows,path,showHidden,identity);
                return result.accessErrors+result.otherErrors;
            }finally{cancellation.setOnCancelListener(null);}
        }
        ArrayDeque<File> directories=new ArrayDeque<>();
        directories.add(new File(path));int unreadable=0;
        while(!directories.isEmpty()){
            cancellation.throwIfCanceled();
            File directory=directories.removeLast();
            File[] children=directory.listFiles();
            if(children==null){
                if(directory.getPath().equals(path))throw new IOException("Could not read this folder.");
                unreadable++;continue;
            }
            for(File child:children){
                cancellation.throwIfCanceled();
                FileEntry entry=metadata(child);
                if(entry==null)continue;
                if(!showHidden&&entry.hidden)continue;
                data.add(entry);
                if(entry.directory)directories.add(child);
            }
        }
        return unreadable;
    }

    private void readRootFolder(String path,android.os.CancellationSignal cancellation,
                               java.util.function.Consumer<FileEntry> sink,IndexRootScanner.LiveChanges identity)throws IOException{
        IndexRootScanner scanner=new IndexRootScanner(context.getCacheDir(),
                new File(context.getApplicationInfo().nativeLibraryDir,"librootindex.so").getPath());
        cancellation.setOnCancelListener(scanner::cancel);
        try{
            IndexRootScanner.Sink records=(name,directory,size,modified)->{
                cancellation.throwIfCanceled();
                if(!path.equals(name))sink.accept(new FileEntry(name,directory,size,modified));
            };
            if(identity==null)scanner.listChildren(records,path);
            else scanner.listPinned(records,path,identity);
        }finally{cancellation.setOnCancelListener(null);}
    }

    /** Instrumentation only: isolated caches and traversal restricted to this app's cache. */
    static FileIndex forProbe(Context context, File fixture, String id) throws IOException {
        String path = fixture.getCanonicalPath();
        String cache = context.getCacheDir().getCanonicalPath() + "/";
        if (!path.startsWith(cache) || !fixture.getName().startsWith("IndexProbe-")
                || !id.matches("IndexProbe[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("Probe fixture must be a named child of the app cache.");
        }
        return new FileIndex(context, path, id + "-");
    }

    /** Pauses a real SQLite transaction so the probe can cancel and verify rollback. */
    void setTransactionProbe(Runnable action) {
        if (boundedProbeRoot == null) throw new IllegalStateException("Not a bounded probe instance.");
        transactionProbe = action;
    }
    void setCacheLoadProbe(Runnable action) {
        if (boundedProbeRoot == null) throw new IllegalStateException("Not a bounded probe instance.");
        cacheLoadProbe = action;
    }
    void setForegroundDiscoveryProbe(Runnable action) {
        if (boundedProbeRoot == null) throw new IllegalStateException("Not a bounded probe instance.");
        foregroundDiscoveryProbe = action;
    }
    boolean hasPendingOperationForProbe() {
        if (boundedProbeRoot == null) throw new IllegalStateException("Not a bounded probe instance.");
        return pendingOperationUpdates > 0;
    }
    void setProbeLiveWatching(boolean enabled){if(boundedProbeRoot==null)throw new IllegalStateException("Not a bounded probe instance.");probeLiveWatching=enabled;}
    int fullScanStartsForProbe(){if(boundedProbeRoot==null)throw new IllegalStateException("Not a bounded probe instance.");return fullScanStarts;}
    int wholeReconcileStartsForProbe(){if(boundedProbeRoot==null)throw new IllegalStateException("Not a bounded probe instance.");return wholeReconcileStarts;}
    int folderCatchUpRowsForProbe(){if(boundedProbeRoot==null)throw new IllegalStateException("Not a bounded probe instance.");return lastFolderCatchUpRows;}
    static synchronized void installForProbe(FileIndex value){
        if(!BuildConfig.DEBUG||value.boundedProbeRoot==null||!value.context.getPackageName().endsWith(".fresh"))throw new IllegalStateException("Not an isolated debug probe.");
        if(instance!=null&&instance!=value)throw new IllegalStateException("An index is already installed.");instance=value;
    }

    boolean awaitShutdown(long timeoutMillis) throws InterruptedException {
        return worker.awaitTermination(timeoutMillis, TimeUnit.MILLISECONDS);
    }

    private List<String> selectedRoots(boolean root) {
        if (boundedProbeRoot != null) return Collections.singletonList(boundedProbeRoot);
        return root ? Collections.singletonList("/") : sharedRoots(context);
    }

    private boolean sharedAccess() {
        // The probe can inspect its own cache without broad shared-storage permission.
        return boundedProbeRoot != null || hasAccess(context);
    }

    /** Switches independent caches; it never silently substitutes shared-only for root. */
    public void setRootEnabled(boolean enabled) {
        if (closed || rootEnabled == enabled) return;
        boolean restartScan = scanQueued.get() || scopeScanPending.get();
        if (restartScan) scopeScanPending.set(true);
        rootEnabled = enabled;
        scopeVersion.incrementAndGet();
        folderSizes.modeChanged();
        context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE).edit()
                .putBoolean("root_enabled", enabled).apply();
        requestCancellation();
        execute(() -> {
            try {
                ensureLoaded();
                if (restartScan && !closed && scopeScanPending.get()) refreshStorageScope();
            } finally {
                scopeScanPending.set(false);
                if (!scanQueued.get() && !closed) {
                    State completed = state;
                    publish(false, completed.scannedDirectories, completed.deniedDirectories,
                            completed.totalDirectories, completed.status, completed.error);
                }
            }
        });
    }

    public void addListener(Listener listener) {
        if (listener == null || closed) return;
        listeners.add(listener);
        main.post(() -> {
            if (listeners.contains(listener)) listener.onChanged(state);
        });
    }

    public void removeListener(Listener listener) { listeners.remove(listener); }

    public void load() {
        if (closed || !loadQueued.compareAndSet(false, true)) return;
        execute(() -> {
            try { ensureLoaded(); } finally { loadQueued.set(false); }
        });
    }

    /** Explicit complete rebuild. Routine refresh and resume must use refresh/reconcile instead. */
    public void startScan() {
        if (closed || !scanQueued.compareAndSet(false, true)) return;
        cancelRequested.set(false);
        execute(() -> {
            try {
                if (ensureLoaded(true)) scan();
            } finally {
                rootScanner = null;
                scanQueued.set(false);
                cancelRequested.set(false);
                if (!closed) {
                    State completed = state;
                    publish(false, completed.scannedDirectories, completed.deniedDirectories,
                            completed.totalDirectories, completed.status, completed.error);
                    if(reconcileAfterScan.getAndSet(false))reconcile(true);
                }
            }
        });
    }

    public void cancelScan() {
        scanCancellationVersion.incrementAndGet();
        scopeScanPending.set(false);
        requestCancellation();
    }

    private void requestCancellation() {
        cancelRequested.set(true);
        IndexRootScanner scanner = rootScanner;
        if (scanner != null) scanner.cancel();
        FileOperationProcess update=updateProcess;if(update!=null)update.cancel();
    }

    /** Resume reconciliation is throttled so service/activity callbacks cannot rescan in a loop. */
    public void reconcile() {
        reconcile(false);
    }
    public void refresh(){reconcile(true);}

    /** Display a valid saved scope, check nearby folders first, and then catch up in the background. */
    void refreshStorageScope(){
        int version=scopeVersion.get(), cancellation=scanCancellationVersion.get();
        if(closed||storageRefreshVersion.getAndSet(version)==version)return;
        try{worker.execute(()->{
            boolean ownsScan=false;
            try{
                if(closed||version!=scopeVersion.get()||cancellation!=scanCancellationVersion.get()||scanQueued.get())return;
                cancelRequested.set(false);
                // Failure to read a saved index is not evidence of an empty scope.
                if(!ensureLoaded()||closed||version!=scopeVersion.get()||cancellation!=scanCancellationVersion.get()||cancelRequested.get())return;
                if(lastScanMillis==0){
                    ownsScan=scanQueued.compareAndSet(false,true);
                    if(ownsScan&&!cancelRequested.get()&&version==scopeVersion.get())scan();
                }else{
                    discoverOnOpen(null);
                    checkChanges();
                }
            }finally{
                if(ownsScan){
                    updateProcess=null;scanQueued.set(false);
                    if(version==scopeVersion.get())cancelRequested.set(false);
                }
                storageRefreshVersion.compareAndSet(version,-1);
                if(!closed&&version==scopeVersion.get()){
                    State completed=state;
                    publish(false,completed.scannedDirectories,completed.deniedDirectories,
                            completed.totalDirectories,completed.status,completed.error);
                }
                if(ownsScan&&reconcileAfterScan.getAndSet(false))reconcile(true);
            }
        });}catch(RejectedExecutionException stopped){storageRefreshVersion.compareAndSet(version,-1);}
    }
    /** Cached results stay usable during the one automatic folder catch-up. */
    public void checkChanges(){checkChanges(false);}

    boolean checkChangesNow(){return checkChanges(true);}

    private boolean checkChanges(boolean requested){
        if(closed||scanQueued.get()||(!requested&&!needsCatchUp())||!catchUpQueued.compareAndSet(false,true))return false;
        try{worker.execute(()->{try{
            if(scanQueued.get())return;
            cancelRequested.set(false);
            if(!ensureLoaded()||lastScanMillis==0)return;
            if (!requested && initialObserversPending) {
                initialCatchUpDeferred = true;
                return;
            }
            synchronized(catchUpLock){
                if(pendingPathUpdates>0){resumeAutomaticCatchUp=true;return;}
                automaticCatchUpRunning=true;
            }
            reconcileCache(false,null,false,requested);
        }finally{
            synchronized(catchUpLock){
                if(interruptAutomaticCatchUp)lastReconcileElapsed=0;
                interruptAutomaticCatchUp=false;
                automaticCatchUpRunning=false;
                catchUpQueued.set(false);
            }
            if(!scanQueued.get())cancelRequested.set(false);
        }});}
        catch(RejectedExecutionException stopped){catchUpQueued.set(false);return false;}
        return true;
    }
    /** Small foreground-only check, ahead of offline catch-up. No recurring timer or service. */
    private boolean usesMediaProvider(){
        return boundedProbeRoot==null||boundedProbeRoot.startsWith(storageAlias+"/");
    }
    public void discoverOnOpen(String folder) {
        if(Build.VERSION.SDK_INT>=30&&usesMediaProvider())mediaRequested.set(true);
        if(!scheduleDiscovery(folder))foregroundDiscoveryRetry.set(true);
    }

    /** Shared-storage FUSE mounts can miss watcher events from another mount namespace. */
    synchronized void probeForegroundChanges(String folder) {
        if(closed||scanQueued.get()||!state.loaded||state.lastScanMillis==0||!sharedAccess())return;
        List<String> paths=new ArrayList<>();
        int version=scopeVersion.get();
        List<String> chosen=discoveryFolders(folder);
        for(String path:chosen)paths.add(ioPath(path));
        long[] stamps=NativeDiscovery.modified(paths);
        boolean retry=foregroundDiscoveryRetry.getAndSet(false);
        if(!retry&&version==foregroundScopeVersion&&paths.equals(foregroundPaths)
                &&Arrays.equals(stamps,foregroundStamps))return;
        if(scheduleDiscovery(folder)){
            foregroundScopeVersion=version;
            foregroundPaths=paths;
            foregroundStamps=stamps;
        }else if(retry)foregroundDiscoveryRetry.set(true);
    }

    private LinkedHashSet<String> commonSharedFolders(String folder){
        LinkedHashSet<String> chosen=new LinkedHashSet<>();
        if(folder!=null)chosen.add(indexPath(folder));
        List<String> bases=boundedProbeRoot!=null?Collections.singletonList(boundedProbeRoot):sharedRoots(context);
        for(String base:bases){
            String path=indexPath(base);chosen.add(path);
            // OEM captures can land in DCIM/Screenshots rather than Pictures/Screenshots.
            // List explicitly: writing a file to an existing subfolder does not change DCIM.
            for(String name:new String[]{"Download","DCIM","DCIM/Camera","DCIM/Screenshots",
                    "Pictures","Pictures/Screenshots","Movies","Music","Documents"})
                chosen.add(path+"/"+name);
        }
        return chosen;
    }

    private List<String> discoveryFolders(String folder) {
        LinkedHashSet<String> chosen=commonSharedFolders(folder);
        for(String path:foregroundCandidates){
            if(chosen.size()>=DISCOVERY_BATCH_LIMIT)break;
            chosen.add(path);
        }
        List<String> result=new ArrayList<>();
        for(String path:chosen){
            if(result.size()>=DISCOVERY_BATCH_LIMIT)break;
            if(underRoots(path)&&watchable(path))result.add(path);
        }
        return result;
    }

    boolean supportsForegroundCheck(String folder) {
        if(folder==null||!sharedAccess())return false;
        String path=indexPath(folder);
        return underRoots(path)&&watchable(path);
    }

    boolean supportsLiveRootFolder(String folder) {
        return !closed && rootEnabled && Boolean.TRUE.equals(activeRootMode)
                && state.loaded && state.lastScanMillis > 0 && !state.scanning
                && IndexRootScanner.liveWatchScope(folder) && underRoots(folder)
                && !supportsForegroundCheck(folder);
    }

    IndexRootScanner.LiveChanges watchRootFolder(String folder,List<String> directories,
            android.os.CancellationSignal cancellation,Runnable ready)throws IOException {
        cancellation.throwIfCanceled();
        if(!supportsLiveRootFolder(folder))throw new IOException("Root folder watch unavailable.");
        IndexRootScanner scanner=new IndexRootScanner(context.getCacheDir(),
                new File(context.getApplicationInfo().nativeLibraryDir,"librootindex.so").getPath());
        cancellation.setOnCancelListener(scanner::cancel);
        try{return scanner.watch(folder,directories,ready);}
        finally{cancellation.setOnCancelListener(null);}
    }

    private boolean scheduleDiscovery(String folder) {
        if(closed||!discoveryQueued.compareAndSet(false,true))return false;
        int version=scopeVersion.get();
        synchronized(catchUpLock){
        pendingPathUpdates++;
        try{worker.execute(()->{boolean complete=false,checkingMedia=false;try{
            if(scanQueued.get())return;
            checkDiscovery(version);
            if(!ensureLoaded()||lastScanMillis==0||!sharedAccess())return;
            Runnable probe = foregroundDiscoveryProbe;
            if (probe != null) {
                probe.run();
                checkDiscovery(version);
            }
            List<String> logical=discoveryFolders(folder),physical=new ArrayList<>(logical.size());
            for(String path:logical)physical.add(ioPath(path));
            long[] stamps=NativeDiscovery.modified(physical);ScanData additions=new ScanData();
            Map<String,Set<String>> listings=new HashMap<>();List<String> removed=new ArrayList<>();
            if(Build.VERSION.SDK_INT>=30&&(checkingMedia=mediaRequested.getAndSet(false))){
                additions.media=MediaChanges.read(context,database.getReadableDatabase(),()->checkDiscovery(version));
            }
            for(int i=0;i<logical.size();i++){
                checkDiscovery(version);if(stamps[i]<0)continue;
                String path=logical.get(i);FileEntry old=entries.get(path);
                if(old!=null&&old.directory&&old.modified==stamps[i]&&!deniedDirectories.contains(path))continue;
                File directory=new File(physical.get(i));ensureObserver(path);
                File[] children=directory.listFiles();if(children==null)continue;
                Set<String> seen=new HashSet<>();listings.put(path,seen);
                // Only new subtrees are walked. Existing descendants are never recursively revisited.
                for(File child:children){checkDiscovery(version);FileEntry fresh=indexedMetadata(child);
                    if(fresh==null){if(isDenied(child))seen.add(indexPath(child.getAbsolutePath()));continue;}
                    seen.add(fresh.path());
                    FileEntry previous=entries.get(fresh.path());
                    if(previous!=null&&previous.directory!=fresh.directory)removed.add(fresh.path());
                    if(fresh.directory&&(previous==null||!previous.directory))walk(child, additions, false, () -> checkDiscovery(version));
                    else if(!fresh.directory&&(previous==null||previous.directory||previous.modified!=fresh.modified||previous.size!=fresh.size))additions.entries.put(fresh);
                    // Keep existing child-directory stamps until their own listing completes.
                }
                additions.entries.put(new FileEntry(path,true,0,stamps[i]));additions.readable.add(path);
            }
            if(additions.media!=null){
                Set<String> hints=new HashSet<>();
                for(String path:additions.media.paths){
                    checkDiscovery(version);
                    String logicalPath=indexPath(path);
                    if(entries.get(logicalPath)!=null)hints.add(logicalPath);
                    if(!listings.containsKey(indexPath(new File(path).getParent())))collectMediaFile(path,additions,version);
                }
                notifyContentChanged(hints);
                if(additions.media.changed())checkRecentLeaves(listings,additions,removed,version);
                if(additions.media.gap){
                    reconcileNeeded=true;
                    lastReconcileElapsed=0;
                    synchronized(catchUpLock){resumeAutomaticCatchUp=true;}
                }
            }
            if(!listings.isEmpty())for(FileEntry entry:snapshot){checkDiscovery(version);Set<String> seen=listings.get(entry.parent);
                if(seen!=null&&!seen.contains(entry.path()))removed.add(entry.path());}
            checkDiscovery(version);
            if(!additions.entries.isEmpty()||!removed.isEmpty()
                    ||(additions.media!=null&&additions.media.changed())){
                int directoryCount=readableDirectories.size();
                persistDelta(removed,additions,version);
                if(removed.isEmpty()&&additions.entries.isEmpty()){complete=true;return;}
                List<FileEntry> next=mergeKnownDelta(removed,additions.entries);
                removeTrees(removed);entries.putAll(additions.entries);
                // chmod need not change directory mtime. Re-arm observers that Android
                // may have silently refused while the directory was inaccessible.
                for(String path:additions.readable)if(deniedDirectories.remove(path)){
                    DirectoryObserver stale=observers.remove(path);
                    if(stale!=null)stale.stop();
                }
                readableDirectories.removeAll(additions.denied);
                deniedDirectories.addAll(additions.denied);
                boolean newDirectory=readableDirectories.addAll(additions.readable);
                snapshot=next;
                if(newDirectory||directoryCount!=readableDirectories.size())syncObservers();
                publishStable("");
            }
            complete=true;
        } catch (CancellationException stopped) {
            // A normal file operation can preempt this bounded sample. It did not create a
            // whole-index coverage gap: retry the same foreground check, not a cache sweep.
            // A previously running whole-cache pass owns its separate catch-up intent.
        } catch (RuntimeException | OutOfMemoryError failed) {
            reconcileNeeded = true;
        } finally {
            if(!complete&&checkingMedia)mediaRequested.set(true);
            if(!complete||mediaRequested.get())foregroundDiscoveryRetry.set(true);
            discoveryQueued.set(false);
            finishPathUpdate(true);
        }});
        interruptCatchUpForPathUpdate();
        }catch(RejectedExecutionException stopped){discoveryQueued.set(false);pendingPathUpdates--;return false;}
        }
        return true;
    }

    private void checkRecentLeaves(Map<String,Set<String>> listings,ScanData additions,List<String> removed,int version){
        // A deleted provider row cannot appear in a generation query. INSERT OR REPLACE
        // gives recent edits the highest rowids. Probe a bounded tail without sorting.
        try(Cursor cursor=database.getReadableDatabase().rawQuery(
                "SELECT path FROM entries ORDER BY rowid DESC LIMIT 64",null)){
            while(cursor.moveToNext()){
                checkDiscovery(version);
                String key=cursor.getString(0);
                FileEntry prior=entries.get(key);
                if(prior==null||prior.directory||!watchable(key)||!underRoots(key)
                        ||listings.containsKey(prior.parent)||additions.entries.contains(prior))continue;
                String physical=ioPath(key);
                try{Os.lstat(physical);}
                catch(ErrnoException error){
                    if(error.errno==OsConstants.ENOENT&&new File(ioPath(prior.parent)).canRead())removed.add(key);
                }
            }
        }
    }

    private void collectMediaFile(String path,ScanData additions,int version){
        // Never trust a provider's size, display name or timestamp as proof of a file.
        String key=indexPath(path);
        if(!underRoots(key)||!watchable(key)||!path.equals(ioPath(key)))return;
        File source=new File(path);
        try{if(!source.getCanonicalPath().equals(path))return;}
        catch(IOException|SecurityException unavailable){return;}
        FileEntry entry=indexedMetadata(source);
        if(entry==null||entry.directory)return;
        FileEntry prior=entries.get(key);
        if(prior!=null&&prior.directory){additions.media.gap=true;return;}
        if(prior!=null&&prior.size==entry.size&&prior.modified==entry.modified)return;
        File parent=source.getParentFile();
        File firstMissing=null;
        while(parent!=null&&underRoots(indexPath(parent.getPath()))){
            String directory=indexPath(parent.getPath());
            if(readableDirectories.contains(directory)||additions.readable.contains(directory))break;
            if(deniedDirectories.contains(directory)||entries.get(directory)!=null)return;
            firstMissing=parent;
            parent=parent.getParentFile();
        }
        if(parent==null||!underRoots(indexPath(parent.getPath())))return;
        if(firstMissing!=null)walk(firstMissing,additions,false,()->checkDiscovery(version));
        else additions.entries.put(entry);
    }

    private void checkDiscovery(int version) {
        checkWork(version, false);
        if (pendingOperationUpdates > 0) throw new CancellationException("File operation update is waiting.");
    }

    /** Watch the accessible storage alias while retaining the root index's canonical keys. */
    private String sharedAlias(){return storageAlias;}
    private String backingPrefix(){return storageBacking;}
    private String ioPath(String path){
        if(Boolean.TRUE.equals(activeRootMode)&&boundedProbeRoot==null){String prefix=backingPrefix();
            if(path.equals(prefix)||path.startsWith(prefix+"/"))return sharedAlias()+path.substring(prefix.length());}
        return path;
    }
    private String indexPath(String path){
        if(Boolean.TRUE.equals(activeRootMode)&&boundedProbeRoot==null){String alias=sharedAlias();
            if(path.equals(alias)||path.startsWith(alias+"/"))return backingPrefix()+path.substring(alias.length());}
        return path;
    }
    private boolean watchable(String path){return !Boolean.TRUE.equals(activeRootMode)||boundedProbeRoot!=null||!path.equals(ioPath(path));}
    private FileEntry indexedMetadata(File file){FileEntry entry=metadata(file);if(entry==null)return null;
        String path=indexPath(entry.path());return path.equals(entry.path())?entry:new FileEntry(path,entry.directory,entry.size,entry.modified);}

    /** Only paths affected by an acknowledged or interrupted file operation, never a whole-cache check. */
    CompletableFuture<org.json.JSONObject> reconcilePaths(List<String> paths){
        return reconcilePaths(paths,null,0,0,false);
    }
    /** The delete worker acknowledged every leaf. Recheck only those names, not their siblings. */
    CompletableFuture<org.json.JSONObject> reconcileDeletedFiles(List<String> paths){
        return reconcilePaths(paths,null,0,0,true);
    }
    CompletableFuture<org.json.JSONObject> reconcileLiveRootPaths(String folder,IndexRootScanner.LiveChanges changes){
        return reconcilePaths(changes.paths,folder,changes.device,changes.inode,false);
    }
    private CompletableFuture<org.json.JSONObject> reconcilePaths(List<String> paths,String liveRootScope,long liveDevice,long liveInode,boolean confirmedLeafDeletion){
        int requestedVersion=scopeVersion.get();
        CompletableFuture<org.json.JSONObject> done=new CompletableFuture<>();List<String> requested=new ArrayList<>(paths);
        if(closed){done.completeExceptionally(new IOException("Index is closed."));return done;}
        synchronized(catchUpLock){
        pendingPathUpdates++;
        pendingOperationUpdates++;
        try{worker.execute(()->{try{
            if(liveRootScope!=null&&(requestedVersion!=scopeVersion.get()||!supportsLiveRootFolder(liveRootScope)))
                throw new CancellationException("Root folder changed.");
            if(!ensureLoaded())throw new IOException("Saved index is unavailable. Refresh to retry opening it.");
            List<String> chosen=new ArrayList<>();
            if(requested.size()>FileClipboard.MAX_ITEMS*2)throw new IOException("Too many changed paths.");
            for (String path : requested) {
                FileOperationWorker.requirePath(path);
                String indexed = indexPath(path);
                if (underRoots(indexed)&&(liveRootScope==null||indexed.startsWith(liveRootScope+"/")&&IndexRootScanner.liveWatchScope(indexed))) chosen.add(indexed);
            }
            Collections.sort(chosen);List<String> compact=new ArrayList<>();String previous=null;
            for(String path:chosen)if(previous==null||(!path.equals(previous)&&!path.startsWith(previous+"/"))){compact.add(path);previous=path;}
            if(compact.isEmpty()){done.complete(new org.json.JSONObject().put("checkedRows",0).put("snapshotRows",0));return;}
            cancelRequested.set(false);
            org.json.JSONObject result=confirmedLeafDeletion&&requestedVersion==scopeVersion.get()
                    ?evictDeletedLeaves(compact):null;
            if(result==null)result=reconcileCache(true,compact,false,false,liveRootScope,liveDevice,liveInode);
            if(result==null)throw new IOException(state.error.isEmpty()?"Changed-file update stopped.":state.error);
            done.complete(result);
        }catch(Exception|OutOfMemoryError failure){done.completeExceptionally(failure);}
        finally{synchronized(catchUpLock){pendingOperationUpdates--;}finishPathUpdate(false);}});
        interruptCatchUpForPathUpdate();}
        catch(RejectedExecutionException stopped){pendingPathUpdates--;pendingOperationUpdates--;done.completeExceptionally(stopped);}
        }
        return done;
    }

    private org.json.JSONObject evictDeletedLeaves(List<String> paths)throws Exception{
        int version=scopeVersion.get();
        List<String> removals=new ArrayList<>(paths.size());
        List<FileEntry> removedRows=new ArrayList<>(paths.size());
        Set<String> parents=new HashSet<>();
        for(String path:paths){
            checkCancelled(version);
            String physical=ioPath(path);
            // Only verify root-backed names through an accessible shared-storage alias.
            if((rootEnabled||Boolean.TRUE.equals(activeRootMode))&&physical.equals(path))return null;
            FileEntry existing=entries.get(path);
            // A recreated file, stale directory record or ambiguous access error must use normal reconciliation.
            if(existing!=null&&existing.directory)return null;
            try{Os.lstat(physical);return null;}
            catch(ErrnoException failure){if(failure.errno!=OsConstants.ENOENT)return null;}
            if(existing!=null){removals.add(path);removedRows.add(existing);}
            String parent=new File(path).getParent();
            if(parent!=null&&underRoots(parent))parents.add(parent);
        }
        for(String parent:parents){
            checkCancelled(version);
            FileEntry prior=entries.get(parent);
            if(prior==null||!prior.directory)continue;
            FileEntry now=indexedMetadata(new File(ioPath(parent)));
            if(now==null||!now.directory)return null;
            // This path verifies named leaves, not the directory listing. Its mtime is also
            // the foreground discovery watermark. Updating it here can hide a concurrent
            // screenshot/download when the shared-mount watcher did not deliver its event.
        }
        if(!removals.isEmpty()){
            FileEntryTable noMetadataEdits = new FileEntryTable();
            List<FileEntry> next=IndexLeafSnapshot.rewrite(snapshot,removedRows,noMetadataEdits,ORDER);
            if(next==null)next=mergeSnapshot(snapshot,removals,noMetadataEdits);
            persistDeletedLeaves(removals,version);
            for(String path:removals)entries.remove(path);
            snapshot=next;
            publishStable("");
        }
        return new org.json.JSONObject().put("confirmedLeafDelta",true).put("checkedRows",paths.size())
                .put("snapshotRows",0).put("listedDirectories",0);
    }

    private void persistDeletedLeaves(List<String> removals,int version){
        SQLiteDatabase db=database.getWritableDatabase();
        db.beginTransaction();
        try{
            try(SQLiteStatement remove=db.compileStatement("DELETE FROM entries WHERE path=? AND directory=0")){
                for(String path:removals){
                    remove.bindString(1,path);
                    remove.executeUpdateDelete();
                    FileEntry old = entries.get(path);
                    if (old != null && old.discoverySequence() > 0) db.delete("path_discovery", "path=?", new String[]{path});
                }
            }
            Runnable probe=transactionProbe;
            if(probe!=null)probe.run();
            checkCancelled(version);
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }

    // Called under catchUpLock. Explicit rebuilds and verification are separate.
    private void interruptCatchUpForPathUpdate(){
        if(!automaticCatchUpRunning||interruptAutomaticCatchUp)return;
        resumeAutomaticCatchUp=true;
        interruptAutomaticCatchUp=true;
        FileOperationProcess update=updateProcess;
        if(update!=null)update.cancel();
    }

    private void finishPathUpdate(boolean watcher){
        boolean resume;
        synchronized(catchUpLock){
            pendingPathUpdates--;
            resume=pendingPathUpdates==0&&resumeAutomaticCatchUp;
            if(resume)resumeAutomaticCatchUp=false;
        }
        if(resume){
            if(watcher)try{worker.schedule(()->{checkChanges();},750,TimeUnit.MILLISECONDS);}
            catch(RejectedExecutionException ignored){}
            else checkChanges();
        }
    }
    public void reconcile(boolean force) {
        if(closed||(!force&&cacheLoadFailed))return;
        if(!force&&!needsCatchUp()){execute(()->publishStable(""));return;}
        if(!scanQueued.compareAndSet(false,true)){if(force){reconcileAfterScan.set(true);if(!scanQueued.get()&&reconcileAfterScan.getAndSet(false))reconcile(true);}return;}
        cancelRequested.set(false);
        execute(()->{try{if(ensureLoaded(force)){if(lastScanMillis==0)scan();else reconcileCache(force);}}
            finally{updateProcess=null;scanQueued.set(false);cancelRequested.set(false);if(!closed){State done=state;publish(false,done.scannedDirectories,done.deniedDirectories,done.totalDirectories,done.status,done.error);if(reconcileAfterScan.getAndSet(false))reconcile(true);}}});
    }

    private org.json.JSONObject reconcileCache(boolean force){return reconcileCache(force,null,true);}
    private org.json.JSONObject reconcileCache(boolean force,List<String> targets,boolean visible){
        return reconcileCache(force,targets,visible,false);
    }
    private org.json.JSONObject reconcileCache(boolean force,List<String> targets,boolean visible,boolean requested){
        return reconcileCache(force,targets,visible,requested,null,0,0);
    }
    private org.json.JSONObject reconcileCache(boolean force,List<String> targets,boolean visible,boolean requested,String liveRootScope,long liveDevice,long liveInode){
        int version=scopeVersion.get();long started=SystemClock.elapsedRealtime();
        if(!requested&&!force&&scannedThisProcess&&!reconcileNeeded){return null;}
        if(!requested&&!force&&lastReconcileElapsed>0&&started-lastReconcileElapsed<RECONCILE_INTERVAL){return null;}
        if(targets==null){lastReconcileElapsed=started;wholeReconcileStarts++;}
        File snapshotFile=null;ScanData additions=new ScanData();Set<String> removed=new HashSet<>();
        Map<String,String> changedParents=new HashMap<>();
        // Both scopes use directory stamps for automatic catch-up. Do not populate a second
        // hash table and child map with every cached leaf merely to check those directories.
        // A changed directory emits a complete listing; untouched or unreadable ones retain
        // their old leaves. Explicit verification still checks every cached file.
        boolean foldersOnly=!force&&targets==null;
        Map<String,Set<String>> listings=new HashMap<>();Set<String> completeListings=new HashSet<>();
        try{
            rootPaths=selectedRoots(rootEnabled);checkCancelled(version);discoveredItems=0;
            if(visible)publish(true,0,0,0,context.getString(R.string.index_state_updating),"",true);
            List<FileEntry> source=snapshot;Set<String> parents=new HashSet<>(),targetSet=targets==null?null:new HashSet<>(targets);
            List<String> denied=new ArrayList<>();
            if(targets!=null){
                for(String path:targets){String parent=new File(path).getParent();if(parent!=null&&underRoots(parent)&&!within(parent,targetSet))parents.add(parent);}
                Map<String,FileEntry> selected=new LinkedHashMap<>();Set<String> trees=new HashSet<>();
                for(String path:targets){FileEntry entry=entries.get(path);if(entry!=null){selected.put(path,entry);if(entry.directory)trees.add(path);}}
                for(String path:parents){FileEntry entry=entries.get(path);if(entry!=null)selected.put(path,entry);}
                if(!trees.isEmpty()){int count=0;for(FileEntry entry:snapshot){if((count++&255)==0)checkCancelled(version);
                    if(within(entry.parent,trees))selected.put(entry.path(),entry);}}
                source=new ArrayList<>(selected.values());
                for(String path:deniedDirectories)if(within(path,targetSet))denied.add(path);
            }else denied.addAll(deniedDirectories);
            if(foldersOnly){List<FileEntry> folders=new ArrayList<>();for(FileEntry entry:source)if(entry.directory)folders.add(entry);source=folders;}
            if(rootEnabled){snapshotFile=File.createTempFile("index-snapshot-",".bin",context.getCacheDir());
            try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new FileOutputStream(snapshotFile),64*1024))){
                out.writeInt(1);out.writeInt(source.size());int count=0;
                for(FileEntry entry:source){if((count++&255)==0)checkCancelled(version);out.writeUTF(entry.path());out.writeBoolean(entry.directory);out.writeLong(entry.size);out.writeLong(entry.modified);}
            }}
            org.json.JSONObject request=new org.json.JSONObject().put("mode","reconcile").put("root",rootEnabled)
                .put("snapshot",snapshotFile==null?"":snapshotFile.getPath()).put("roots",new org.json.JSONArray(rootPaths)).put("denied",new org.json.JSONArray(denied))
                .put("verifyFiles",force).put("foldersOnly",foldersOnly);
            if(targets!=null)request.put("targets",new org.json.JSONArray(targets)).put("parents",new org.json.JSONArray(parents));
            if(liveRootScope!=null)request.put("liveRootScope",liveRootScope)
                    .put("liveRootDevice",liveDevice).put("liveRootInode",liveInode);
            FileOperationProcess.Progress callback=new FileOperationProcess.Progress(){
                @Override public void onProgress(int completed,int total,org.json.JSONArray ignored){checkCancelled(version);discoveredItems=completed;
                    if(visible)publish(true,completed,0,total,context.getString(R.string.index_state_progress,
                            java.text.NumberFormat.getIntegerInstance().format(completed),
                            java.text.NumberFormat.getIntegerInstance().format(total)),"",true);}
                @Override public void onDelta(org.json.JSONObject delta)throws Exception{checkCancelled(version);
                    if(delta.has("listing")){String path=delta.getString("listing");Set<String> seen=listings.computeIfAbsent(path,ignored->new HashSet<>());org.json.JSONArray names=delta.getJSONArray("seen");
                        for(int i=0;i<names.length();i++)seen.add(names.getString(i));if(delta.optBoolean("complete"))completeListings.add(path);return;}
                    org.json.JSONArray updates=delta.getJSONArray("entries"),deletions=delta.getJSONArray("removed");
                    for(int i=0;i<updates.length();i++){org.json.JSONObject item=updates.getJSONObject(i);
                        String path=item.getString("path");boolean directory=item.getBoolean("directory");
                        if(directory)changedParents.putIfAbsent(path,path);
                        additions.entries.put(new FileEntry(path,directory,item.getLong("size"),item.getLong("modified"),changedParents));
                        if(directory)additions.readable.add(path);}
                    for(int i=0;i<deletions.length();i++)removed.add(deletions.getString(i));}
            };
            org.json.JSONObject result;
            if(rootEnabled){try(FileOperationProcess process=new FileOperationProcess(context,request,true,callback)){updateProcess=process;if(cancelRequested.get()||interruptAutomaticCatchUp)process.cancel();try { result=process.run(); }
                catch(IOException failure){checkCancelled(version);throw failure;}
            }}
            else result=IndexReconciler.run(request,source,()->checkCancelled(version),message->{
                if("delta".equals(message.optString("event")))callback.onDelta(message);
                else if("progress".equals(message.optString("event")))callback.onProgress(message.optInt("completed"),message.optInt("total"),null);
            }).put("ok",true);
            result.put("snapshotRows",source.size());
            checkCancelled(version);if(!result.optBoolean("ok"))throw new IOException(result.optString("error","Could not check file changes."));
            if(foldersOnly&&!completeListings.isEmpty()){int checked=0;for(FileEntry entry:snapshot){if((checked++&255)==0)checkCancelled(version);
                if(completeListings.contains(entry.parent)&&!listings.get(entry.parent).contains(entry.name))removed.add(entry.path());}}
            List<String> deletions=new ArrayList<>(removed);Collections.sort(deletions);List<String> collapsed=new ArrayList<>();String parent=null;
            for(String path:deletions){if(parent!=null&&path.startsWith(parent+"/"))continue;collapsed.add(path);parent=path;}
            if(foldersOnly){Set<String> deletedTrees=new HashSet<>(collapsed);java.util.Iterator<FileEntry> unchanged=additions.entries.values().iterator();
                while(unchanged.hasNext()){FileEntry fresh=unchanged.next(),old=entries.get(fresh.path());
                    if(old!=null&&old.directory==fresh.directory&&old.size==fresh.size&&old.modified==fresh.modified&&!within(fresh.path(),deletedTrees))unchanged.remove();}}
            long completed=targets==null?System.currentTimeMillis():0,duration=SystemClock.elapsedRealtime()-started;
            persistDelta(collapsed,additions,version,completed,duration,targets!=null);
            List<FileEntry> next=mergeKnownDelta(collapsed,additions.entries);
            boolean watchChanges=targets==null;
            for(String path:collapsed){FileEntry old=entries.get(path);watchChanges|=old!=null&&old.directory;}
            removeTrees(collapsed);
            for(String path:additions.readable)if(!readableDirectories.contains(path))watchChanges=true;
            entries.putAll(additions.entries);readableDirectories.addAll(additions.readable);
            deniedDirectories.removeAll(additions.readable);snapshot=next;
            if(targets==null){
                if(foldersOnly)lastFolderCatchUpRows=source.size();
                lastScanMillis=completed;scanDurationMillis=duration;scannedThisProcess=true;reconcileNeeded=false;
                // A folder-stamp check can miss changes during failed-open recovery.
                // Only explicit full verification (or a completed rebuild) re-enables dating.
                if(force&&result.optInt("accessErrors")==0) {
                    uncertainDiscoveryScopes.remove(activeRootMode);
                    if(!rootEnabled)lastVerifiedSharedElapsed=SystemClock.elapsedRealtime();
                }
            }
            if(watchChanges)syncObservers();
            publishStable("",context.getString(R.string.index_state_updated,
                    quantity(R.plurals.index_count_updated,additions.entries.size()+collapsed.size()),
                    quantity(targets!=null?R.plurals.index_count_affected:force?R.plurals.index_count_rows:
                            R.plurals.index_count_cached,result.optInt("checkedRows")),
                    quantity(R.plurals.index_count_listed,result.optInt("listedDirectories")),
                    result.optInt("accessErrors")>0?context.getString(R.string.index_state_retained):""));
            return result;
        }catch(CancellationException stopped){reconcileNeeded=true;publishStable("",context.getString(R.string.index_state_update_stopped_saved_index_retained));}
        catch(Exception|OutOfMemoryError failure){reconcileNeeded=true;publishStable(context.getString(R.string.index_state_update_failed,failureMessage(failure)));}
        finally{updateProcess=null;if(snapshotFile!=null)snapshotFile.delete();}
        return null;
    }
    private static boolean within(String path,Set<String> roots){if(roots.contains(path))return true;
        for(int slash=path.lastIndexOf('/');slash>0;slash=path.lastIndexOf('/',slash-1))if(roots.contains(path.substring(0,slash)))return true;
        return false;}

    public void shutdown() {
        if (closed) return;
        closed = true;
        cancelScan();
        worker.execute(() -> {
            stopObservers();
            if (database != null) database.close();
            listeners.clear();
        });
        worker.shutdown();
        synchronized (FileIndex.class) { if (instance == this) instance = null; }
    }

    private void execute(Runnable operation) {
        if (closed) return;
        try { worker.execute(operation); } catch (RejectedExecutionException ignored) { }
    }

    private boolean ensureLoaded() { return ensureLoaded(false); }

    private boolean ensureLoaded(boolean retry) {
        boolean requestedRoot = rootEnabled;
        if (activeRootMode != null && activeRootMode == requestedRoot && loaded && (!cacheLoadFailed || !retry))
            return !cacheLoadFailed;
        stopObservers();
        synchronized (eventsLock) { pendingEvents.clear(); eventGap = false; }
        if (database != null) database.close();
        if(activeRootMode==null||activeRootMode!=requestedRoot)lastReconcileElapsed=0;
        activeRootMode = requestedRoot;
        rootPaths = selectedRoots(requestedRoot);
        database = new Database(context, requestedRoot, databasePrefix);
        entries = new FileEntryTable();
        readableDirectories = new HashSet<>();
        deniedDirectories = new HashSet<>();
        snapshot = Collections.emptyList();
        lastScanMillis = 0;
        lastVerifiedSharedElapsed = 0;
        discoverySequence = 0;
        scanDurationMillis = 0;
        rootAccessErrors = 0;
        rootExcludedPaths = 0;
        scanWarning = "";
        scannedThisProcess = false;
        reconcileNeeded = false;
        initialObserversPending = false;
        initialCatchUpDeferred = false;
        loaded = false;
        cacheLoadFailed = false;
        publish(false, 0, 0, 0, context.getString(R.string.index_state_loading_saved_filenames), "");
        try {
            SQLiteDatabase db = database.getWritableDatabase();
            Runnable probe = cacheLoadProbe;
            if (probe != null) probe.run();
            FileEntry[] ordered=loadCachedEntries(db);
            discoverySequence = readLong(db, "discovery_sequence");
            if (discoverySequence > 0) loadCachedDiscovery(db,ordered);
            try (Cursor cursor = db.rawQuery("SELECT path,readable FROM directories", null)) {
                while (cursor.moveToNext()) {
                    (cursor.getInt(1) != 0 ? readableDirectories : deniedDirectories).add(cursor.getString(0));
                }
            }
            lastScanMillis = readLong(db, "last_scan");
            scanDurationMillis = readLong(db, "duration");
            rootAccessErrors = (int) readLong(db, "root_access_errors");
            rootExcludedPaths = (int) readLong(db, "root_excluded");
            snapshot = ordered==null?sortedCache(entries):IndexLeafSnapshot.takeOrderedArray(ordered);
            loaded = true;
            publishStable("");
            // Give foreground work the first turn after publishing the saved snapshot.
            scheduleInitialObservers(scopeVersion.get());
            return true;
        } catch (RuntimeException | OutOfMemoryError failure) {
            entries.clear();
            readableDirectories.clear();
            deniedDirectories.clear();
            snapshot = Collections.emptyList();
            lastScanMillis = 0;
            scanDurationMillis = 0;
            cacheLoadFailed = true;
            uncertainDiscoveryScopes.add(requestedRoot);
            loaded = true;
            SupportLog.record(SupportLog.Event.CACHE_LOAD_FAILED, Boolean.TRUE.equals(activeRootMode), 0, 0);
            // An unreadable database is not an empty one. Never run a replacement transaction
            // on an unverified store merely because reading its completion timestamp failed.
            publishStable(context.getString(R.string.index_state_loading_failed,failureMessage(failure)));
            return false;
        }
    }

    private void scheduleInitialObservers(int version) {
        if (!probeLiveWatching || closed) return;
        initialObserversPending = true;
        try {
            worker.schedule(() -> {
                if (closed || version != scopeVersion.get()) return;
                if (pendingOperationUpdates > 0) {
                    scheduleInitialObservers(version);
                    return;
                }
                State current = state;
                boolean stable = current.status.equals(stableStatus());
                try {
                    syncObservers();
                    publish(current.scanning, current.scannedDirectories, current.deniedDirectories,
                            current.totalDirectories, stable ? stableStatus() : current.status, current.error, current.updating);
                } finally {
                    initialObserversPending = false;
                    if (initialCatchUpDeferred) {
                        initialCatchUpDeferred = false;
                        checkChanges();
                    }
                }
            }, 500, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopped) {
            initialObserversPending = false;
        }
    }

    private FileEntry[] loadCachedEntries(SQLiteDatabase db) {
        // Shared scans below the large-index threshold write in name order. Retain those
        // runs for the adaptive sort instead of scrambling them through the hash table.
        ArrayList<FileEntry> runs=Boolean.TRUE.equals(activeRootMode)?null:new ArrayList<>();
        Map<String,String> parents = new HashMap<>();
        String after = null;
        int pageSize = 4096;
        int rows;
        do {
            rows = 0;
            // Seek to the next row directly instead of replaying a growing prefix as the cursor window refills.
            String where = after == null ? "" : " WHERE rowid>?";
            try (Cursor cursor = db.rawQuery("SELECT rowid,path,directory,size,modified FROM entries"
                    + where + " ORDER BY rowid LIMIT " + pageSize, after == null ? null : new String[]{after})) {
                long lastRow = 0;
                while (cursor.moveToNext()) {
                    if(rows==pageSize-1)lastRow = cursor.getLong(0);
                    String path = cursor.getString(1);
                    boolean directory = cursor.getInt(2) != 0;
                    if (directory) parents.putIfAbsent(path, path);
                    FileEntry entry=new FileEntry(path,directory,cursor.getLong(3),cursor.getLong(4),parents);
                    entries.put(entry);
                    if(runs!=null){
                        if(entries.size()>=LARGE_SNAPSHOT_ROWS)runs=null;
                        else runs.add(entry);
                    }
                    rows++;
                }
                if (rows == pageSize) after = Long.toString(lastRow);
            }
        } while (rows == pageSize);
        if(runs==null||runs.size()!=entries.size())return null;
        FileEntry[] ordered=runs.toArray(new FileEntry[0]);
        Arrays.sort(ordered,ORDER);
        return ordered;
    }

    private void loadCachedDiscovery(SQLiteDatabase db,FileEntry[] ordered) {
        // Seek by the sparse table's binary primary key, not by offset. The ordinary warm
        // entry read above is unchanged even after a million-row legacy index is upgraded.
        String after = "";
        int count;
        do {
            count = 0;
            try (Cursor cursor = db.rawQuery("SELECT path,first_seen,sequence FROM path_discovery"
                    + " WHERE path>? ORDER BY path LIMIT 4096", new String[]{after})) {
                while (cursor.moveToNext()) {
                    after = cursor.getString(0);
                    long observedAt = cursor.getLong(1), sequence = cursor.getLong(2);
                    FileEntry row = entries.get(after);
                    if (row != null && !row.directory && observedAt > 0 && sequence > 0 && sequence <= discoverySequence){
                        FileEntry dated=row.withDiscovery(observedAt, sequence);
                        entries.put(dated);
                        if(ordered!=null)ordered[Arrays.binarySearch(ordered,row,ORDER)]=dated;
                    }
                    count++;
                }
            }
        } while (count == 4096);
    }

    private void scan() {
        fullScanStarts++;
        final int version = scopeVersion.get();
        final boolean root = Boolean.TRUE.equals(activeRootMode);
        SupportLog.record(SupportLog.Event.INDEX_STARTED, root, 0, 0);
        ScanData found = new ScanData();
        long started = SystemClock.elapsedRealtime();
        lastProgress = 0;
        discoveredItems = 0;
        publish(true, 0, 0, 0, root ? context.getString(R.string.index_state_indexing_root_filenames) : context.getString(R.string.index_state_indexing_shared_storage_filenames), "");
        boolean committed = false;
        try {
            checkCancelled(version);
            if(Build.VERSION.SDK_INT>=30&&usesMediaProvider()&&sharedAccess())
                found.media=MediaChanges.beforeScan(context);
            if (root) {
                IndexRootScanner scanner = new IndexRootScanner(context.getCacheDir(),
                        new File(context.getApplicationInfo().nativeLibraryDir, "librootindex.so").getPath());
                rootScanner = scanner;
                if (closed || cancelRequested.get() || version != scopeVersion.get()) scanner.cancel();
                Map<String,String> parents = new HashMap<>();
                IndexRootScanner.Sink sink = (path, directory, size, modified) -> {
                    checkCancelled(version);
                    if (directory) parents.putIfAbsent(path, path);
                    found.entries.put(new FileEntry(path, directory, size, modified, parents));
                    if (directory) found.readable.add(path);
                    progress(found);
                };
                IndexRootScanner.Result result = boundedProbeRoot == null ? scanner.scan(sink)
                        : scanner.scan(sink, boundedProbeRoot);
                found.rootAccessErrors = result.accessErrors;
                found.rootExcluded = result.excludedPaths;
                found.warning = result.warning;
            } else {
                if (!sharedAccess()) throw new IOException("Shared-storage access is not granted. Allow all files access, or enable root indexing.");
                rootPaths = selectedRoots(false);
                for (String path : rootPaths) walk(new File(path), found, version, true);
            }
            checkCancelled(version);
            long walkFinished=SystemClock.elapsedRealtime();
            // Rebuilds preserve the existing dates but never assume that a rebuilt row is an arrival.
            if (discoverySequence > 0) applyDiscoveryDates(found, version, 0, 0, true);
            List<FileEntry> completed = sortedCache(found.entries);
            long completedAt = System.currentTimeMillis();
            long duration = SystemClock.elapsedRealtime() - started;
            persistAll(found, completed, completedAt, duration, version);
            android.util.Log.i("AnythingIndex","Rebuild scope="+(root?"root":"shared")+" entries="+completed.size()
                    +" walkMs="+(walkFinished-started)+" sortMs="+(started+duration-walkFinished)
                    +" commitMs="+(SystemClock.elapsedRealtime()-started-duration));
            // No partially scanned state is published or saved outside that transaction.
            entries = found.entries;
            readableDirectories = found.readable;
            deniedDirectories = found.denied;
            snapshot = completed;
            lastScanMillis = completedAt;
            if(!root)lastVerifiedSharedElapsed=SystemClock.elapsedRealtime();
            scanDurationMillis = duration;
            rootAccessErrors = found.rootAccessErrors;
            rootExcludedPaths = found.rootExcluded;
            scanWarning = found.warning;
            scannedThisProcess = true;
            reconcileNeeded = false;
            committed = true;
            uncertainDiscoveryScopes.remove(activeRootMode);
            SupportLog.record(SupportLog.Event.INDEX_SAVED, root, completed.size(), duration);
            syncObservers();
            publishStable("");
        } catch (CancellationException cancelled) {
            SupportLog.record(SupportLog.Event.INDEX_STOPPED, root, 0, 0);
            found.clear();
            syncObservers();
            if (version == scopeVersion.get()) publishStable("", context.getString(R.string.index_state_indexing_stopped_previous_completed_index_retained));
        } catch (OutOfMemoryError memory) {
            if (!committed) found.clear();
            SupportLog.record(SupportLog.Event.INDEX_MEMORY_LIMIT, root, 0, 0);
            syncObservers();
            publishStable(context.getString(committed?R.string.index_state_memory_saved:R.string.index_state_memory_retained));
        } catch (IOException | RuntimeException failure) {
            SupportLog.record(SupportLog.Event.INDEX_FAILED, root, 0, 0);
            if (!committed) found.clear();
            syncObservers();
            publishStable(failureMessage(failure));
        } finally {
            rootScanner = null;
        }
    }

    private void progress(ScanData found) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastProgress < 350) return;
        lastProgress = now;
        discoveredItems = found.entries.size();
        int denied = found.denied.size() + found.rootAccessErrors;
        publish(true, found.readable.size(), denied, found.readable.size() + found.denied.size(),
                context.getString(R.string.index_state_scanning,quantity(R.plurals.index_count_items,found.entries.size()),
                        quantity(R.plurals.index_count_folders,found.readable.size())), "");
    }

    private void walk(File root, ScanData found, int version, boolean cancellable) {
        walk(root, found, cancellable, () -> checkWork(version, cancellable));
    }

    private void walk(File root, ScanData found, boolean cancellable, Runnable check) {
        ArrayDeque<File> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            check.run();
            File directory = pending.removeFirst();
            FileEntry directoryEntry = indexedMetadata(directory);
            if (directoryEntry == null) {
                if (isDenied(directory)) found.denied.add(indexPath(directory.getAbsolutePath()));
                continue;
            }
            found.entries.put(directoryEntry);
            if (!directoryEntry.directory) continue;
            // Register before listing to capture changes after this directory was visited.
            ensureObserver(directoryEntry.path());
            File[] children;
            try { children = directory.listFiles(); } catch (SecurityException denied) { children = null; }
            if (children == null) {
                found.denied.add(directoryEntry.path());
                continue;
            }
            found.readable.add(directoryEntry.path());
            for (File child : children) {
                check.run();
                FileEntry entry = indexedMetadata(child);
                if (entry == null) continue;
                found.entries.put(entry);
                if (entry.directory) pending.addLast(child);
            }
            if (cancellable) progress(found);
        }
    }

    /** lstat excludes symlinks, sockets, pipes and devices, so traversal never follows loops. */
    private static FileEntry metadata(File file) {
        try {
            android.system.StructStat stat=Os.lstat(file.getAbsolutePath());
            boolean directory=OsConstants.S_ISDIR(stat.st_mode);
            if(!directory&&!OsConstants.S_ISREG(stat.st_mode))return null;
            return new FileEntry(file.getAbsolutePath(),directory,directory?0:stat.st_size,NativeDiscovery.modified(stat));
        } catch (ErrnoException | SecurityException failure) {
            return null;
        }
    }

    private static boolean isDenied(File file) {
        try {
            Os.lstat(file.getAbsolutePath());
            return false;
        } catch (ErrnoException failure) {
            return failure.errno == OsConstants.EACCES || failure.errno == OsConstants.EPERM;
        } catch (SecurityException denied) { return true; }
    }

    private void checkWork(int version, boolean cancellable) {
        if (closed || version != scopeVersion.get() || (cancellable && (cancelRequested.get() || interruptAutomaticCatchUp))) {
            throw new CancellationException("Indexing cancelled.");
        }
    }

    private void checkCancelled(int version) { checkWork(version, true); }

    private void persistAll(ScanData found, List<FileEntry> orderedEntries, long completed, long duration, int version) {
        List<FileEntry> databaseOrder = orderedEntries;
        if ((Boolean.TRUE.equals(activeRootMode) || orderedEntries.size() >= LARGE_SNAPSHOT_ROWS)
                && availableHeapBytes() >= 16L * orderedEntries.size()) {
            // Keep the UI's filename order independent of path-local writes to the
            // SQLite primary-key B-tree. Skip the extra array under heap pressure.
            FileEntry[] pathOrder = orderedEntries.toArray(new FileEntry[0]);
            Arrays.sort(pathOrder, FileEntry::comparePath);
            databaseOrder = Arrays.asList(pathOrder);
            checkCancelled(version);
        }
        SQLiteDatabase db = database.getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("entries", null, null);
            db.delete("directories", null, null);
            // Stay well under Android 8's 999-variable limit and reuse one compiled statement.
            final int batch = 64;
            int end = databaseOrder.size();
            String prefix = "INSERT INTO entries(path,directory,size,modified) VALUES";
            if (end >= batch) {
                try (SQLiteStatement insert = db.compileStatement(insertRows(prefix, batch))) {
                    for (int offset = 0; offset <= end - batch; offset += batch) {
                        checkCancelled(version);
                        bindEntries(insert, databaseOrder, offset, batch);
                    }
                }
            }
            int tail = end % batch;
            if (tail != 0) {
                checkCancelled(version);
                try (SQLiteStatement insert = db.compileStatement(insertRows(prefix, tail))) {
                    bindEntries(insert, databaseOrder, end - tail, tail);
                }
            }
            try (SQLiteStatement dirs = db.compileStatement("INSERT OR REPLACE INTO directories(path,readable) VALUES(?,?)")) {
                int checked = 0;
                for (String path : found.readable) {
                    if ((checked++ & 255) == 0) checkCancelled(version);
                    insertDirectory(dirs, path, true);
                }
                for (String path : found.denied) {
                    if ((checked++ & 255) == 0) checkCancelled(version);
                    insertDirectory(dirs, path, false);
                }
            }
            if (discoverySequence > 0) {
                // Only the sparse table is scanned. Keep dates for surviving same-path files.
                db.execSQL("DELETE FROM path_discovery WHERE NOT EXISTS "
                        + "(SELECT 1 FROM entries WHERE entries.path=path_discovery.path AND entries.directory=0)");
            }
            writeLong(db, "last_scan", completed);
            writeLong(db, "duration", duration);
            writeLong(db, "root_access_errors", found.rootAccessErrors);
            writeLong(db, "root_excluded", found.rootExcluded);
            if(found.media!=null)found.media.commit(db);
            Runnable probe = transactionProbe;
            if (probe != null) probe.run();
            checkCancelled(version);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private static String insertRows(String prefix, int rows) {
        StringBuilder sql = new StringBuilder(prefix);
        for (int i = 0; i < rows; i++) {
            if (i != 0) sql.append(',');
            sql.append("(?,?,?,?)");
        }
        return sql.toString();
    }

    private static void bindEntries(SQLiteStatement statement, List<FileEntry> entries, int offset, int count) {
        for (int i = 0; i < count; i++) bindEntry(statement, 4 * i + 1, entries.get(offset + i));
        statement.execute();
    }

    private void syncObservers() {
        if (!sharedAccess()) {
            stopObservers();
            return;
        }
        List<String> paths = new ArrayList<>();
        for(String path:readableDirectories)if(watchable(path))paths.add(path);
        paths.sort((a, b) -> {
            int order = Integer.compare(a.length(), b.length());
            return order == 0 ? a.compareTo(b) : order;
        });
        foregroundCandidates = Collections.unmodifiableList(new ArrayList<>(
                paths.subList(0, Math.min(paths.size(), DISCOVERY_BATCH_LIMIT))));
        Set<String> desired = new HashSet<>(paths.subList(0, Math.min(paths.size(), WATCH_LIMIT)));
        Iterator<Map.Entry<String, DirectoryObserver>> iterator = observers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, DirectoryObserver> observer = iterator.next();
            if (!desired.contains(observer.getKey())) { observer.getValue().stop(); iterator.remove(); }
        }
        for (String path : desired) ensureObserver(path);
    }

    private void ensureObserver(String path) {
        if (closed || !probeLiveWatching || !watchable(path) || observers.size() >= WATCH_LIMIT || observers.containsKey(path)) return;
        DirectoryObserver observer = new DirectoryObserver(path);
        try {
            observer.startWatching();
            observers.put(path, observer);
        } catch (RuntimeException failure) { reconcileNeeded = true; }
    }

    private void stopObservers() {
        foregroundCandidates = Collections.emptyList();
        for (DirectoryObserver observer : observers.values()) observer.stop();
        observers.clear();
    }

    private final class DirectoryObserver extends FileObserver {
        private final String path;
        private volatile boolean active = true;
        DirectoryObserver(String path) {
            super(ioPath(path), CREATE | DELETE | MOVED_FROM | MOVED_TO | CLOSE_WRITE | ATTRIB | DELETE_SELF | MOVE_SELF);
            this.path = path;
        }
        void stop() { active = false; stopWatching(); }
        @Override public void onEvent(int event, String relativePath) {
            if (!active || closed) return;
            String changed = relativePath == null ? path : new File(path, relativePath).getAbsolutePath();
            long delay;
            synchronized (eventsLock) {
                long now=android.os.SystemClock.elapsedRealtime();
                delay=now-lastEventElapsed<500?BURST_DELAY_MS:FIRST_EVENT_DELAY_MS;
                lastEventElapsed=now;
                if ((event & 0x00004000) != 0) eventGap = true;
                else if(pendingEvents.size()<EVENT_LIMIT||pendingEvents.containsKey(changed))
                    pendingEvents.merge(changed,event,(old,more)->old|more);
                else eventGap=true;
                if (eventTaskQueued) return;
                eventTaskQueued = true;
            }
            synchronized(catchUpLock){
                pendingPathUpdates++;
                try{
                    boolean early=delay==FIRST_EVENT_DELAY_MS&&!listeners.isEmpty()
                            &&(event&(CREATE|CLOSE_WRITE|MOVED_TO))!=0;
                    long settleAt=early?android.os.SystemClock.uptimeMillis()+delay:0;
                    worker.schedule(()->drainEvents(settleAt),early?COMMITTED_EVENT_MS:delay,TimeUnit.MILLISECONDS);
                    interruptCatchUpForPathUpdate();
                }catch(RejectedExecutionException stopped){pendingPathUpdates--;}
            }
        }
    }

    private void drainEvents(long settleAt) {
        boolean deferred=false;
        try{
            Map<String,Integer> changes;
            boolean gap;
            synchronized(eventsLock){
                long remaining=settleAt-android.os.SystemClock.uptimeMillis();
                // A CREATE by itself can still be an empty or unfinished file.
                boolean committed=!eventGap&&pendingEvents.size()==1
                        &&(pendingEvents.values().iterator().next()&(FileObserver.CLOSE_WRITE|FileObserver.MOVED_TO))!=0;
                if(remaining>0&&!committed){
                    try{
                        worker.schedule(()->drainEvents(0),remaining,TimeUnit.MILLISECONDS);
                        deferred=true;
                        return;
                    }catch(RejectedExecutionException stopped){return;}
                }
                changes=new LinkedHashMap<>(pendingEvents);
                pendingEvents.clear();
                gap=eventGap;
                eventGap=false;
                eventTaskQueued=false;
            }
            applyEvents(changes,gap);
        }finally{if(!deferred)finishPathUpdate(true);}
    }

    private void applyEvents(Map<String,Integer> changes,boolean gap) {
        if (closed || !loaded || cacheLoadFailed) return;
        reconcileNeeded |= gap;
        if(gap){
            // Reconcile missed events once the pending watcher burst has drained.
            lastReconcileElapsed=0;
            synchronized(catchUpLock){resumeAutomaticCatchUp=true;}
        }
        if (changes.isEmpty()) { publishStable(""); return; }
        int version = scopeVersion.get();
        ScanData additions = new ScanData();
        List<String> removals = new ArrayList<>();
        try {
            // Collapse descendants when a newly moved/copied directory already covers them.
            List<String> paths = new ArrayList<>(changes.keySet());
            Set<String> hints=new HashSet<>();
            Collections.sort(paths);
            String previousTree = null;
            for (String path : paths) {
                checkWork(version, false);
                if (!underRoots(path) || (previousTree != null && path.startsWith(previousTree + "/"))) continue;
                FileEntry entry = indexedMetadata(new File(ioPath(path)));
                FileEntry previous=entries.get(path);
                if(entry!=null&&entry.directory&&previous!=null&&previous.directory
                        &&(changes.get(path)&(FileObserver.CREATE|FileObserver.MOVED_TO))==0){
                    // ATTRIB on an existing folder is not a request to walk its descendants.
                    if(entry.modified!=previous.modified)additions.entries.put(entry);
                    continue;
                }
                if(entry==null&&isDenied(new File(ioPath(path)))){reconcileNeeded=true;continue;}
                if (entry == null || entry.directory || (entries.get(path) != null && entries.get(path).directory)) {
                    removals.add(path);
                    previousTree = path;
                    if (entry != null) walk(new File(ioPath(path)), additions, version, false);
                    else if (isDenied(new File(ioPath(path))) && entries.get(path) != null && entries.get(path).directory) additions.denied.add(path);
                } else {
                    FileEntry old=entries.get(path);
                    if(old==null||old.size!=entry.size||old.modified!=entry.modified||old.directory!=entry.directory)
                        additions.entries.put(entry);
                    else if((changes.get(path)&(FileObserver.CLOSE_WRITE|FileObserver.MOVED_TO))!=0)
                        hints.add(path);
                }
            }
            notifyContentChanged(hints);
            if(removals.isEmpty()&&additions.entries.isEmpty()){publishStable("");return;}
            int directoryCount=readableDirectories.size()+deniedDirectories.size();
            persistDelta(removals, additions, version);
            List<FileEntry> next=mergeKnownDelta(removals,additions.entries);
            removeTrees(removals);
            entries.putAll(additions.entries);
            readableDirectories.addAll(additions.readable);
            deniedDirectories.addAll(additions.denied);
            snapshot = next;
            if(!additions.readable.isEmpty()||!additions.denied.isEmpty()
                    ||directoryCount!=readableDirectories.size()+deniedDirectories.size())syncObservers();
            publishStable("");
        } catch (CancellationException ignored) {
            reconcileNeeded = true;
        } catch (RuntimeException | OutOfMemoryError failure) {
            additions.clear();
            reconcileNeeded = true;
            SupportLog.record(SupportLog.Event.UPDATE_FAILED, Boolean.TRUE.equals(activeRootMode), 0, 0);
            publishStable(context.getString(R.string.index_state_save_failed,failureMessage(failure)));
        }
    }

    private boolean applyDiscoveryDates(ScanData data, int version, long wallTime, long sequence, boolean cancellable) {
        boolean partialRootBaseline = Boolean.TRUE.equals(activeRootMode) && rootAccessErrors > 0;
        return IndexDiscoveryDates.apply(entries, readableDirectories, deniedDirectories, data.entries, data.readable,
                wallTime, sequence, entry -> !partialRootBaseline || watchable(entry.parent),
                () -> checkWork(version, cancellable));
    }

    private void persistDelta(List<String> removals, ScanData additions, int version) {
        persistDelta(removals,additions,version,0,0);
    }
    private void persistDelta(List<String> removals, ScanData additions, int version,long completed,long duration) {
        persistDelta(removals,additions,version,completed,duration,false);
    }
    private void persistDelta(List<String> removals,ScanData additions,int version,long completed,long duration,boolean operation) {
        // Update the private delta, not the visible generation. A failed commit cannot leak dates.
        long observedAt = lastScanMillis > 0 && !uncertainDiscoveryScopes.contains(activeRootMode)
                ? System.currentTimeMillis() : 0;
        // A commit ordinal orders actual observations even when a user adjusts the clock.
        // Keep the recorded wall time real; only commit the next ordinal if something was discovered.
        long nextDiscovery = discoverySequence == Long.MAX_VALUE ? 0 : discoverySequence + 1;
        boolean discovered = (observedAt > 0 || discoverySequence > 0)
                && applyDiscoveryDates(additions, version, observedAt, nextDiscovery, operation || completed > 0);
        boolean hasDatedRows = discovered || discoverySequence > 0;
        SQLiteDatabase db = database.getWritableDatabase();
        db.beginTransaction();
        try {
            for (String path : removals) {
                String prefix = path.endsWith("/") ? path : path + "/";
                String upper = prefix.substring(0, prefix.length() - 1) + "0";
                String[] arguments = {path, prefix, upper};
                // Binary prefix range preserves case and literal %, _ and backslash names.
                db.delete("entries", "path=? OR (path>=? AND path<?)", arguments);
                db.delete("directories", "path=? OR (path>=? AND path<?)", arguments);
                if(hasDatedRows) db.delete("path_discovery", "path=? OR (path>=? AND path<?)", arguments);
            }
            try (SQLiteStatement insert = db.compileStatement("INSERT OR REPLACE INTO entries(path,directory,size,modified) VALUES(?,?,?,?)");
                 SQLiteStatement dirs = db.compileStatement("INSERT OR REPLACE INTO directories(path,readable) VALUES(?,?)")) {
                for (FileEntry entry : additions.entries.values()) insertEntry(insert, entry);
                for (String path : additions.readable) insertDirectory(dirs, path, true);
                for (String path : additions.denied) insertDirectory(dirs, path, false);
            }
            if(hasDatedRows) try(SQLiteStatement insert = db.compileStatement(
                    "INSERT OR REPLACE INTO path_discovery(path,first_seen,sequence) VALUES(?,?,?)")) {
                for(FileEntry entry : additions.entries.values()) {
                    if(entry.discoverySequence() == 0) continue;
                    insert.bindString(1, entry.path());
                    insert.bindLong(2, entry.firstSeen());
                    insert.bindLong(3, entry.discoverySequence());
                    insert.execute();
                }
            }
            checkWork(version, false);
            if(discovered)writeLong(db,"discovery_sequence",nextDiscovery);
            if(additions.media!=null)additions.media.commit(db);
            if(completed>0){checkCancelled(version);writeLong(db,"last_scan",completed);writeLong(db,"duration",duration);}
            if(completed>0||operation){Runnable probe=transactionProbe;if(probe!=null)probe.run();checkCancelled(version);}
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if(discovered)discoverySequence=nextDiscovery;
    }

    /** One pass over the index for the whole batch; a pass per removed folder took minutes on large indexes. */
    private void removeTrees(java.util.Collection<String> paths) {
        Set<String> folders = new HashSet<>();
        for (String path : paths) {
            FileEntry existing = entries.remove(path);
            readableDirectories.remove(path);
            deniedDirectories.remove(path);
            if (existing == null || existing.directory) folders.add(path);
        }
        if (folders.isEmpty()) return;
        entries.removeDescendants(folders);
        readableDirectories.removeIf(candidate -> FileEntryTable.isBelow(candidate, folders));
        deniedDirectories.removeIf(candidate -> FileEntryTable.isBelow(candidate, folders));
    }

    private boolean underRoots(String path) {
        for (String root : rootPaths) if (root.equals("/") || path.equals(root) || path.startsWith(root + "/")) return true;
        return false;
    }

    private void publishStable(String error) { publishStable(error, stableStatus()); }

    private void publishStable(String error, String status) {
        publish(false, readableDirectories.size(), deniedDirectories.size() + rootAccessErrors,
                readableDirectories.size() + deniedDirectories.size(), status, error);
    }

    private String stableStatus() {
        if (cacheLoadFailed) return context.getString(R.string.index_state_saved_index_unavailable_refresh_to_try_again);
        if (lastScanMillis == 0) return rootEnabled ? context.getString(R.string.index_state_root_index_is_empty_refresh_to_index_data_system)
                : context.getString(R.string.index_state_shared_storage_index_is_empty_refresh_to_index_accessible);
        if (Boolean.TRUE.equals(activeRootMode)) {
            return context.getString(R.string.index_state_root_status,quantity(R.plurals.index_count_items,snapshot.size()),
                    observers.size(),quantity(R.plurals.index_count_access,rootAccessErrors),
                    quantity(R.plurals.index_count_excluded,rootExcludedPaths),scanWarning.isEmpty()?"":" "+scanWarning);
        }
        int gaps = Math.max(0, readableDirectories.size() - observers.size());
        return context.getString(R.string.index_state_shared_status,quantity(R.plurals.index_count_items,snapshot.size()),
                observers.size(),readableDirectories.size(),quantity(R.plurals.index_count_denied,deniedDirectories.size()),
                gaps>0?quantity(R.plurals.index_count_gaps,gaps):"",reconcileNeeded?context.getString(R.string.index_state_gap):"");
    }

    private String quantity(int resource,int count){
        return context.getResources().getQuantityString(resource,count,count);
    }

    private void publish(boolean scanning, int scanned, int denied, int total, String status, String error) {
        publish(scanning,scanned,denied,total,status,error,false);
    }

    private void publish(boolean scanning, int scanned, int denied, int total, String status, String error, boolean updating) {
        // A foreground service must remain alive through cache preparation and scan commit.
        State next = new State(snapshot, scanning || scanQueued.get() || scopeScanPending.get(), loaded, scanned, denied, observers.size(), total,
                lastScanMillis, scanDurationMillis, status, error, scanning ? discoveredItems : snapshot.size(), activeRootMode, updating);
        state = next;
        main.post(() -> {
            for (Listener listener : listeners) listener.onChanged(next);
        });
    }

    private static long availableHeapBytes() {
        Runtime memory = Runtime.getRuntime();
        return memory.maxMemory() - memory.totalMemory() + memory.freeMemory();
    }

    private static List<FileEntry> sortedCache(FileEntryTable entries) {
        FileEntry[] ordered = entries.values().toArray(new FileEntry[0]);
        if (ordered.length >= LARGE_SNAPSHOT_ROWS && availableHeapBytes() >= 24L * ordered.length
                && Runtime.getRuntime().availableProcessors() >= 4) Arrays.parallelSort(ordered, ORDER);
        else Arrays.sort(ordered, ORDER);
        return IndexLeafSnapshot.takeOrderedArray(ordered);
    }

    /** Must run before applying the delta to the worker-owned path table. */
    private List<FileEntry> mergeKnownDelta(List<String> removals,FileEntryTable additions) {
        if(removals.size()+additions.size()<=IndexLeafSnapshot.MAX_SPARSE_EDITS){
            List<FileEntry> leaves = new ArrayList<>(removals.size());
            for(String path:removals){
                FileEntry old=entries.get(path);
                if(old==null||old.directory)return mergeSnapshot(snapshot,removals,additions);
                leaves.add(old);
            }
            List<FileEntry> next=IndexLeafSnapshot.patch(snapshot,leaves,additions,ORDER);
            if(next!=null)return next;
        }
        return mergeSnapshot(snapshot,removals,additions);
    }

    /** Keep existing order and sort only the delta; published snapshots remain immutable. */
    private static List<FileEntry> mergeSnapshot(List<FileEntry> previous,List<String> removals,FileEntryTable additions){
        if(removals.isEmpty()&&additions.isEmpty())return previous;
        Set<String> removed = new HashSet<>(removals);
        Map<String, Set<String>> removedNames = new HashMap<>();
        for (String path : removed) {
            int slash = path.lastIndexOf('/');
            if (slash >= 0) removedNames.computeIfAbsent(slash == 0 ? "/" : path.substring(0, slash),
                    key -> new HashSet<>()).add(path.substring(slash + 1));
        }
        boolean removeAll = removed.contains("/");
        String lastParent = null;
        boolean removedParent = false;
        Set<String> names = null;
        ArrayList<FileEntry> changed=new ArrayList<>(additions.values());changed.sort(ORDER);
        ArrayList<FileEntry> merged=new ArrayList<>(previous.size()+changed.size());int next=0;
        for(FileEntry entry:previous){
            if(additions.contains(entry))continue;
            if (!removed.isEmpty() && !entry.parent.equals(lastParent)) {
                lastParent = entry.parent;
                removedParent = removeAll || within(lastParent, removed);
                names = removedNames.get(lastParent);
            }
            if (removedParent || (names != null && names.contains(entry.name))) continue;
            while(next<changed.size()&&ORDER.compare(changed.get(next),entry)<0)merged.add(changed.get(next++));
            merged.add(entry);
        }
        while(next<changed.size())merged.add(changed.get(next++));
        return Collections.unmodifiableList(merged);
    }

    private static String failureMessage(Throwable failure) {
        String text = failure.getMessage();
        return text == null || text.trim().isEmpty() ? failure.getClass().getSimpleName() : text;
    }

    private static List<String> sharedRoots(Context context) {
        Set<String> paths = new LinkedHashSet<>();
        addRoot(paths, Environment.getExternalStorageDirectory());
        if (Build.VERSION.SDK_INT >= 30) {
            StorageManager manager = context.getSystemService(StorageManager.class);
            if (manager != null) for (StorageVolume volume : manager.getStorageVolumes()) addRoot(paths, volume.getDirectory());
        }
        return Collections.unmodifiableList(new ArrayList<>(paths));
    }

    private static void addRoot(Set<String> paths, File root) {
        if (root == null) return;
        try { paths.add(root.getCanonicalPath()); } catch (IOException failure) { paths.add(root.getAbsolutePath()); }
    }

    private static void insertEntry(SQLiteStatement insert, FileEntry entry) {
        insert.clearBindings();
        bindEntry(insert, 1, entry);
        insert.executeInsert();
    }

    private static void bindEntry(SQLiteStatement insert, int start, FileEntry entry) {
        insert.bindString(start, entry.path());
        insert.bindLong(start + 1, entry.directory ? 1 : 0);
        insert.bindLong(start + 2, entry.size);
        insert.bindLong(start + 3, entry.modified);
    }

    private static void insertDirectory(SQLiteStatement insert, String path, boolean readable) {
        insert.clearBindings();
        insert.bindString(1, path);
        insert.bindLong(2, readable ? 1 : 0);
        insert.executeInsert();
    }

    private static long readLong(SQLiteDatabase db, String name) {
        try (Cursor cursor = db.rawQuery("SELECT value FROM metadata WHERE name=?", new String[]{name})) {
            return cursor.moveToFirst() ? cursor.getLong(0) : 0;
        }
    }

    private static void writeLong(SQLiteDatabase db, String name, long value) {
        db.execSQL("INSERT OR REPLACE INTO metadata(name,value) VALUES(?,?)", new Object[]{name, value});
    }

    private static final class ScanData {
        MediaChanges media;
        FileEntryTable entries = new FileEntryTable();
        Set<String> readable = new HashSet<>();
        Set<String> denied = new HashSet<>();
        int rootAccessErrors;
        int rootExcluded;
        String warning = "";
        // Release table capacity as well as records when an oversized scan is abandoned.
        void clear() { entries.clear(); readable = Collections.emptySet(); denied = Collections.emptySet(); }
    }

    private static final class Database extends SQLiteOpenHelper {
        Database(Context context, boolean root, String prefix) { super(context, prefix + (root ? "root-filenames.db" : "shared-filenames.db"), null, 2); }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE entries(path TEXT PRIMARY KEY COLLATE BINARY,directory INTEGER NOT NULL,size INTEGER NOT NULL,modified INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE directories(path TEXT PRIMARY KEY COLLATE BINARY,readable INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE metadata(name TEXT PRIMARY KEY,value INTEGER NOT NULL)");
            createDiscoveryTable(db);
        }
        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion == 1 && newVersion == 2) {
                // Android wraps onUpgrade in a transaction. No copying, backfill or scan.
                createDiscoveryTable(db);
            } else throw new IllegalStateException("Unsupported index database version " + oldVersion + " to " + newVersion);
        }
        private static void createDiscoveryTable(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE path_discovery(path TEXT PRIMARY KEY COLLATE BINARY,"
                    + "first_seen INTEGER NOT NULL,sequence INTEGER NOT NULL) WITHOUT ROWID");
        }
    }
}
