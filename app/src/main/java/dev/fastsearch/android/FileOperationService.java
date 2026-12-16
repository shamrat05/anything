package dev.fastsearch.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** One user-requested clipboard operation, independent of any Activity lifetime. */
public final class FileOperationService extends Service {
    private static final String CANCEL = "dev.fastsearch.android.CANCEL_FILE_OPERATION";
    private static final String DESTINATION = "destination";
    private static final String DIRECT_TRANSFER = "directTransfer";
    private static final int NOTIFICATION = 2;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<WeakReference<Listener>> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean();
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static volatile State state = new State(false, false, 0, 0, "", "");
    private static volatile FileOperationProcess active;
    private static final java.util.concurrent.atomic.AtomicReference<FileClipboard.Snapshot> PENDING_TRANSFER=new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<DeleteRequest> PENDING_DELETE=new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicReference<RenameRequest> PENDING_RENAME=new java.util.concurrent.atomic.AtomicReference<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private boolean submitted;
    private volatile boolean taskFinished;
    private volatile boolean destroyed;
    private long notified;

    public interface Listener { void onChanged(State state); }

    public static final class State {
        public final boolean running;
        public final boolean cancelled;
        public final int completed;
        public final int total;
        public final String status;
        public final String error;
        State(boolean running, boolean cancelled, int completed, int total, String status, String error) {
            this.running = running; this.cancelled = cancelled; this.completed = completed; this.total = total;
            this.status = status; this.error = error;
        }
    }

    public static State getState() { return state; }

    public static void addListener(Listener listener) {
        if (listener == null) return;
        for (WeakReference<Listener> ref : LISTENERS) if (ref.get() == listener) return;
        WeakReference<Listener> ref = new WeakReference<>(listener);
        LISTENERS.add(ref);
        MAIN.post(() -> { Listener current = ref.get(); if (current != null && LISTENERS.contains(ref)) current.onChanged(state); });
    }

    public static void removeListener(Listener listener) {
        for (WeakReference<Listener> ref : LISTENERS) if (ref.get() == null || ref.get() == listener) LISTENERS.remove(ref);
    }

    public static synchronized void start(Context context, String destinationDirectory) throws IOException {
        FileOperationWorker.requirePath(destinationDirectory);
        if (state.running || BUSY.get()) throw new IOException(context.getString(R.string.operation_a_file_operation_is_already_running));
        int count = FileClipboard.count(context);
        if (count == 0) throw new IOException(context.getString(R.string.operation_copy_or_cut_files_or_folders_first));
        BUSY.set(true);
        CANCEL_REQUESTED.set(false);
        publish(new State(true, false, 0, count, context.getString(R.string.operation_preparing_file_operation), ""));
        try {
            context.getApplicationContext().startForegroundService(new Intent(context, FileOperationService.class).putExtra(DESTINATION, destinationDirectory));
        } catch (RuntimeException error) {
            BUSY.set(false);
            publish(new State(false, false, 0, count, context.getString(R.string.operation_file_operation_did_not_start), context.getString(R.string.operation_android_could_not_start_file_operations)));
            throw new IOException(context.getString(R.string.operation_android_could_not_start_file_operations), error);
        }
    }

    /** Transfer this confirmed selection without touching the user's persistent clipboard. */
    static synchronized void transfer(Context context,String destination,FileClipboard.Snapshot snapshot)throws IOException{
        FileOperationWorker.requirePath(destination);
        if(snapshot==null||snapshot.entries.length()==0)throw new IOException(context.getString(R.string.operation_select_files_or_folders_first));
        if(state.running||!BUSY.compareAndSet(false,true))throw new IOException(context.getString(R.string.operation_a_file_operation_is_already_running));
        CANCEL_REQUESTED.set(false);PENDING_TRANSFER.set(snapshot);
        publish(new State(true,false,0,snapshot.entries.length(),context.getString(R.string.operation_preparing_file_operation),""));
        try{
            context.getApplicationContext().startForegroundService(new Intent(context,FileOperationService.class)
                    .putExtra(DIRECT_TRANSFER,true).putExtra(DESTINATION,destination));
        }catch(RuntimeException error){
            PENDING_TRANSFER.set(null);BUSY.set(false);
            publish(new State(false,false,0,snapshot.entries.length(),context.getString(R.string.operation_file_operation_did_not_start),context.getString(R.string.operation_android_could_not_start_file_operations)));
            throw new IOException(context.getString(R.string.operation_android_could_not_start_file_operations),error);
        }
    }

    private static final class DeleteRequest {
        final FileClipboard.Snapshot snapshot;
        final java.util.function.BiConsumer<java.util.Set<String>,State> receipt;
        DeleteRequest(FileClipboard.Snapshot snapshot,java.util.function.BiConsumer<java.util.Set<String>,State> receipt){
            this.snapshot=snapshot;this.receipt=receipt;
        }
    }

    static void delete(Context context,FileClipboard.Snapshot snapshot)throws IOException{delete(context,snapshot,null);}

    static synchronized void delete(Context context,FileClipboard.Snapshot snapshot,
            java.util.function.BiConsumer<java.util.Set<String>,State> receipt)throws IOException{
        if(state.running||!BUSY.compareAndSet(false,true))throw new IOException(context.getString(R.string.operation_a_file_operation_is_already_running));
        CANCEL_REQUESTED.set(false);PENDING_DELETE.set(new DeleteRequest(snapshot,receipt));
        publish(new State(true,false,0,snapshot.entries.length(),context.getString(R.string.operation_preparing_deletion),""));
        try{context.getApplicationContext().startForegroundService(new Intent(context,FileOperationService.class).putExtra("delete",true));}
        catch(RuntimeException failure){PENDING_DELETE.set(null);BUSY.set(false);publish(new State(false,false,0,snapshot.entries.length(),context.getString(R.string.operation_deletion_did_not_start),context.getString(R.string.operation_android_could_not_start_deletion)));throw new IOException(context.getString(R.string.operation_android_could_not_start_deletion),failure);}
    }

    private String deletionFailure(int completed,int total,String details){
        return getResources().getQuantityString(R.plurals.operation_delete_error,total,completed,total,
                details==null||details.isEmpty()?FileOperationService.this.getString(R.string.operation_the_deletion_did_not_finish):details);
    }

    private static final class RenameRequest {
        final FileClipboard.Snapshot snapshot;final JSONObject request;
        RenameRequest(FileClipboard.Snapshot snapshot,java.util.Map<String,String> names)throws Exception{this.snapshot=snapshot;JSONArray entries=new JSONArray(snapshot.entries.toString());
            for(int i=0;i<entries.length();i++){JSONObject item=entries.getJSONObject(i);String name=names.get(item.getString("path"));if(name==null)throw new IOException("The rename selection changed.");dev.fastsearch.core.RenameRules.validate(name);item.put("newName",name);}
            request=new JSONObject().put("mode","rename").put("entries",entries);
        }
    }
    static synchronized void rename(Context context,FileClipboard.Snapshot snapshot,java.util.Map<String,String> names)throws Exception{
        RenameRequest request=new RenameRequest(snapshot,names);
        if(state.running||!BUSY.compareAndSet(false,true))throw new IOException(context.getString(R.string.operation_a_file_operation_is_already_running));
        CANCEL_REQUESTED.set(false);PENDING_RENAME.set(request);publish(new State(true,false,0,snapshot.entries.length(),context.getString(R.string.operation_preparing_rename),""));
        try{context.getApplicationContext().startForegroundService(new Intent(context,FileOperationService.class).putExtra("rename",true));}
        catch(RuntimeException failure){PENDING_RENAME.set(null);BUSY.set(false);publish(new State(false,false,0,snapshot.entries.length(),context.getString(R.string.operation_rename_did_not_start),context.getString(R.string.operation_android_could_not_start_renaming)));throw new IOException(context.getString(R.string.operation_android_could_not_start_renaming),failure);}
    }

    /** Context is retained only for API symmetry; cancellation works without an Activity. */
    public static void cancel(Context context) {
        CANCEL_REQUESTED.set(true);
        FileOperationProcess process = active;
        if (process != null) process.cancel();
    }

    private static void publish(State next) {
        state = next;
        MAIN.post(() -> {
            for (WeakReference<Listener> ref : LISTENERS) {
                Listener listener = ref.get();
                if (listener == null) LISTENERS.remove(ref);
                else listener.onChanged(next);
            }
        });
    }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("file-operations", FileOperationService.this.getString(R.string.operation_file_operations), NotificationManager.IMPORTANCE_LOW));
        startForeground(NOTIFICATION, notification(FileOperationService.this.getString(R.string.operation_preparing_file_operation)));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || CANCEL.equals(intent.getAction())) {
            cancel(this);
            if (!submitted) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
            return START_NOT_STICKY;
        }
        if (submitted) return START_NOT_STICKY;
        submitted = true;
        String destination = intent.getStringExtra(DESTINATION);
        DeleteRequest deletion=intent.getBooleanExtra("delete",false)?PENDING_DELETE.getAndSet(null):null;
        RenameRequest renaming=intent.getBooleanExtra("rename",false)?PENDING_RENAME.getAndSet(null):null;
        boolean direct=intent.getBooleanExtra(DIRECT_TRANSFER,false);
        FileClipboard.Snapshot transfer=direct?PENDING_TRANSFER.getAndSet(null):null;
        worker.execute(() -> perform(destination,deletion,renaming,direct,transfer));
        return START_NOT_STICKY;
    }

    private void perform(String destination,DeleteRequest deletion,RenameRequest renaming,
                         boolean direct,FileClipboard.Snapshot transfer) {
        boolean deleting=deletion!=null;
        FileClipboard.Snapshot clipboard = deleting?deletion.snapshot:renaming!=null?renaming.snapshot:direct?transfer:FileClipboard.read(this);
        JSONArray committed = new JSONArray();
        boolean changed = false;
        int total = clipboard == null ? 0 : clipboard.entries.length();
        boolean move = clipboard != null && clipboard.move;
        State outcome = null;
        long storageStarted=android.os.SystemClock.elapsedRealtimeNanos(),storageFinished=0;
        try {
            if (clipboard == null) throw new IOException(FileOperationService.this.getString(R.string.operation_the_file_clipboard_is_empty_or_expired));
            if (CANCEL_REQUESTED.get()) throw new IOException(FileOperationService.this.getString(R.string.operation_file_operation_stopped));
            if(!deleting&&renaming==null)FileOperationWorker.requirePath(destination);
            final JSONArray[] progressIndices = {committed};
            JSONObject request = deleting ? clipboard.deleteRequest()
                    : renaming != null ? renaming.request : clipboard.request(destination);
            FileOperationProcess.Progress progress = (done, count, indices) -> {
                if (indices != null) progressIndices[0] = indices;
                update(true, CANCEL_REQUESTED.get(), done, count, getResources().getQuantityString(
                        deleting?R.plurals.operation_deleting:renaming!=null?R.plurals.operation_renaming:
                        move?R.plurals.operation_moving:R.plurals.operation_copying,count,done,count), "");
            };
            try {
                changed = true; // Reconcile conservatively even if an operation stops before its final record.
                JSONObject result;
                if (deleting && !clipboard.root) {
                    result = FileOperationWorker.runLocal(this, request, CANCEL_REQUESTED::get, progress);
                } else {
                    try (FileOperationProcess process = new FileOperationProcess(this, request, clipboard.root, progress)) {
                        active = process;
                        if (CANCEL_REQUESTED.get()) process.cancel();
                        result = process.run();
                    }
                }
                storageFinished=android.os.SystemClock.elapsedRealtimeNanos();
                committed = result.optJSONArray("completedIndices");
                if (committed == null) committed = progressIndices[0];
                // A completed delete response distinguishes no changes from a partial deletion.
                // If the helper fails before responding, still reconcile conservatively.
                if (deleting) changed = result.optBoolean("changed", true);
                int done = committed.length();
                boolean stopped = result.optBoolean("cancelled") || CANCEL_REQUESTED.get();
                String status = result.optBoolean("ok") ? getResources().getQuantityString(
                        deleting?R.plurals.operation_deleted:renaming!=null?R.plurals.operation_renamed:
                        move?R.plurals.operation_moved:R.plurals.operation_copied,done,done)
                        : getResources().getQuantityString(stopped?R.plurals.operation_stopped_after:R.plurals.operation_finished,total,done,total);
                String error=result.optBoolean("ok") ? "" : FailureText.display(this,result.optString("error", getString(R.string.operation_file_operation_failed)));
                outcome = new State(false, stopped, done, total, status, deleting&&!error.isEmpty()
                        ? deletionFailure(done,total,error):error);
            } finally {
                // Progress acknowledgements remain useful if a helper exits without a final record.
                if (committed.length() == 0 && progressIndices[0].length() != 0) committed = progressIndices[0];
            }
        } catch (Exception failure) {
            String error = failure instanceof IOException ? FailureText.display(FileOperationService.this, failure.getMessage()) : FileOperationService.this.getString(R.string.operation_file_operation_failed_refresh_and_try_again);
            outcome = new State(false, CANCEL_REQUESTED.get(), committed.length(), total,
                    CANCEL_REQUESTED.get() ? FileOperationService.this.getString(R.string.operation_file_operation_stopped) : FileOperationService.this.getString(R.string.operation_file_operation_failed),
                    deleting?deletionFailure(committed.length(),total,error):error == null ? FileOperationService.this.getString(R.string.operation_file_operation_failed) : error);
        } finally {
            active = null;
            if (clipboard != null){if(deleting||renaming!=null)FileClipboard.deleted(this,clipboard,committed);else if(!direct)FileClipboard.completed(this, clipboard, committed);}
            if (changed || committed.length() != 0) {
                boolean verifiedLeaves=deleting&&storageFinished!=0&&clipboard!=null
                        &&committed.length()==total&&allLeaves(clipboard);
                if(!verifiedLeaves)update(true, CANCEL_REQUESTED.get(), committed.length(), total, FileOperationService.this.getString(R.string.operation_updating_file_index), "");
                long indexStarted=android.os.SystemClock.elapsedRealtimeNanos();
                try { java.util.List<String> paths;
                    if(renaming!=null){paths=new java.util.ArrayList<>();JSONArray entries=renaming.request.getJSONArray("entries");for(int i=0;i<entries.length();i++){
                        JSONObject item=entries.getJSONObject(i);String source=item.getString("path");paths.add(source);paths.add(new java.io.File(new java.io.File(source).getParent(),item.getString("newName")).getPath());}}
                    else paths=affectedPaths(clipboard,destination,deleting);
                    if(!deleting)ThumbnailStore.invalidate(this,paths);
                    FileIndex index=FileIndex.get(this);
                    JSONObject delta=(verifiedLeaves?index.reconcileDeletedFiles(paths):index.reconcilePaths(paths)).get();
                    if(deleting){
                        android.util.Log.d("AnythingDelete","items="+committed.length()+" storageUs="
                                +((storageFinished==0?indexStarted:storageFinished)-storageStarted)/1000
                                +" indexUs="+(android.os.SystemClock.elapsedRealtimeNanos()-indexStarted)/1000
                                +" exactLeafDelta="+delta.optBoolean("confirmedLeafDelta"));
                        try{ThumbnailStore.invalidate(this,paths);}
                        catch(RuntimeException cacheFailure){android.util.Log.w("AnythingDelete","Thumbnail cache cleanup skipped");}
                    } }
                catch (Exception failure) {
                    if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
                    State previous=outcome;
                    outcome=new State(false,CANCEL_REQUESTED.get(),committed.length(),total,
                            previous==null?FileOperationService.this.getString(R.string.operation_file_operation_finished):previous.status,deleting
                                    ? deletionFailure(committed.length(),total,FileOperationService.this.getString(R.string.operation_could_not_update_the_index_refresh_to_see_the))
                                    : FileOperationService.this.getString(R.string.operation_file_changes_could_not_be_saved_refresh_to_retry));
                }
            }
            // Final listeners may read the clipboard, so publish only after its
            // acknowledged move entries have been removed.
            SupportLog.record(deleting ? SupportLog.Event.DELETE_FINISHED : renaming != null
                    ? SupportLog.Event.RENAME_FINISHED : move ? SupportLog.Event.MOVE_FINISHED
                    : SupportLog.Event.COPY_FINISHED, clipboard != null && clipboard.root,
                    committed.length(), total);
            State finalState=outcome!=null?outcome:new State(false,true,committed.length(),total,
                    FileOperationService.this.getString(R.string.operation_file_operation_stopped),FileOperationService.this.getString(R.string.operation_file_operation_stopped));
            publish(finalState);
            if(deleting&&deletion.receipt!=null){
                java.util.Set<String> removed=new java.util.HashSet<>();
                for(int i=0;i<committed.length();i++){
                    int at=committed.optInt(i,-1);
                    JSONObject entry=at<0?null:clipboard.entries.optJSONObject(at);
                    if(entry!=null&&!entry.optString("path").isEmpty())removed.add(entry.optString("path"));
                }
                MAIN.post(()->deletion.receipt.accept(removed,finalState));
            }
            taskFinished = true;
            if (destroyed) BUSY.set(false);
            MAIN.post(() -> { if (!destroyed) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); } });
        }
    }

    private static boolean allLeaves(FileClipboard.Snapshot clipboard){
        for(int i=0;i<clipboard.entries.length();i++){
            JSONObject entry=clipboard.entries.optJSONObject(i);
            if(entry==null||entry.optBoolean("directory",true))return false;
        }
        return true;
    }

    private static java.util.List<String> affectedPaths(FileClipboard.Snapshot clipboard,String destination,boolean deleting)throws Exception{
        java.util.List<String> paths=new java.util.ArrayList<>();
        if(clipboard!=null)for(int i=0;i<clipboard.entries.length();i++){
            String source=clipboard.entries.getJSONObject(i).getString("path");
            if(deleting||clipboard.move)paths.add(source);
            if(!deleting)paths.add(new java.io.File(destination,new java.io.File(source).getName()).getPath());
        }
        return paths;
    }

    private void update(boolean running, boolean cancelled, int completed, int total, String text, String error) {
        publish(new State(running, cancelled, completed, total, text, error));
        long now = android.os.SystemClock.elapsedRealtime();
        if (running && now - notified >= 1000) {
            notified = now;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(text));
        }
    }

    private Notification notification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 2, new Intent(this, FileOperationService.class).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, "file-operations").setSmallIcon(R.drawable.ic_search).setContentTitle(FileOperationService.this.getString(R.string.file_operation_service_file_operations))
                .setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, FileOperationService.this.getString(R.string.operation_stop), stop).build()).build();
    }

    @Override public void onTimeout(int startId, int foregroundServiceType) { cancel(this); stopSelf(); }
    @Override public void onDestroy() {
        destroyed = true;
        if (!taskFinished) cancel(this);
        // Explicit helper cancellation permits rollback. Let even an already
        // queued task run its finally block instead of abandoning BUSY forever.
        worker.shutdown();
        if (!submitted && state.running) publish(new State(false, true, state.completed, state.total,
                FileOperationService.this.getString(R.string.operation_file_operation_stopped), ""));
        if (!submitted || taskFinished) BUSY.set(false);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
