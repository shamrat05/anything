package dev.fastsearch.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.Formatter;

import java.net.URI;
import java.util.UUID;

/** Keeps an approved browser transfer alive while its download notification is active. */
public final class BrowserDownloadService extends Service {
    private static final String CHANNEL="browser-downloads";
    private static final String RESULTS_CHANNEL="browser-download-results";
    private static final String SHOW_RESULTS="showDownloadResults";
    static final String WIFI_SHORTCUT="downloadWifiShortcut";
    private static final int NOTIFICATION=7201;
    private static final int SETTLED_NOTIFICATION=7202;
    private static final String START="start-browser-download", PAUSE="pause-browser-download",
            RESUME="resume-browser-download", CANCEL="cancel-approved-browser-download", UPDATE="update-browser-download";
    private static final String PAUSE_ALL="pause-all-managed-downloads", RESUME_ALL="resume-all-managed-downloads";
    static final String OPEN="dev.fastsearch.android.browser.DOWNLOADS";
    static final String OPEN_SAVED="dev.fastsearch.android.browser.OPEN_SAVED_DOWNLOAD";
    private static final String SAVED_ID="saved_download_row", SAVED_NAME="saved_download_name",
            SAVED_PATH="saved_download_path", SAVED_DEVICE="saved_download_device", SAVED_INODE="saved_download_inode",
            SAVED_SIZE="saved_download_size", SAVED_SECONDS="saved_download_mtime_seconds", SAVED_NANOS="saved_download_mtime_nanos";
    static final String REFRESH="dev.fastsearch.android.browser.REFRESH_LINK";
    static final String REVIEW_CANCEL="dev.fastsearch.android.browser.REVIEW_DOWNLOAD_CANCEL";
    static final String JOB_ID="browser_download_id";
    private static final int IMMUTABLE=PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT;
    private static Job current;
    private static java.util.function.Consumer<Job> resultListener;
    private static boolean loadedCheckpoint;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable poll=this::update;
    private int startedId;
    private boolean promoted;
    private PowerManager.WakeLock cpuLock;
    private long renewCpuAt;
    private WifiManager.WifiLock wifiLock;

    private static final String QUEUE_PREVIEW="managedQueuePreview";
    private static final String QUEUE_LIMIT="managedQueueLimit";
    // Runtime.create normalizes to application context; no Service/Activity is retained.
    @SuppressWarnings("StaticFieldLeak")
    private static BrowserManagedQueueRuntime managedQueue;

    private static final String LIVE_MANAGED_QA="com.callcraftstudio.anything.managedliveqa.fresh";

    static boolean managedPreviewAvailable(Context context){
        return BuildConfig.DEBUG&&("com.callcraftstudio.anything.releasecontinuation.qa".equals(context.getPackageName())
                ||isLiveManagedQa(context)&&BrowserPublicTls.fixturePinsInstalled());
    }

    private static boolean isLiveManagedQa(Context context){
        String installed=context.getPackageName();
        return BuildConfig.APPLICATION_ID.equals(installed)&&(LIVE_MANAGED_QA.equals(installed)
                ||"com.callcraftstudio.anything.managedliveqa.retry".equals(installed)
                ||"com.callcraftstudio.anything.managedliveqa.settlement".equals(installed));
    }

    static AutoCloseable installLiveQaFixturePins(Context context,BrowserPublicTls.FixturePins pins)throws java.io.IOException{
        if(!BuildConfig.DEBUG||!isLiveManagedQa(context)||BrowserManagedDownloadDispatch.hasReservations())
            throw new java.io.IOException("QA fixture pins require the exact idle debug target.");
        return BrowserPublicTls.installFixturePins(pins);
    }

    static boolean managedPreviewRequested(Context context){
        return managedByDefault(context)||managedPreviewAvailable(context)&&context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getBoolean(QUEUE_PREVIEW,false);
    }

    static boolean managedQueueAvailable(Context context){
        return managedByDefault(context)||managedPreviewAvailable(context);
    }

    private static boolean managedByDefault(Context context){
        if(Build.VERSION.SDK_INT<29)return false;
        String id=context.getPackageName();
        return !BuildConfig.DEBUG||"com.callcraftstudio.anything.debug".equals(id)
                ||"com.callcraftstudio.anything.releasecontinuation.qa".equals(id);
    }

    static boolean managedPreviewReady(Context context){
        return managedPreviewRequested(context)&&managedQueue!=null;
    }

    static int managedLimit(Context context){
        return BrowserDownloadQueuePolicy.activeLimit(context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getInt(QUEUE_LIMIT,managedByDefault(context)?2:BrowserDownloadQueuePolicy.DEFAULT_ACTIVE_LIMIT));
    }

    static boolean setManagedPreviewLimit(Context context,int limit){
        if(!managedQueueAvailable(context)||limit!=BrowserDownloadQueuePolicy.activeLimit(limit))return false;
        restore(context);
        if(managedQueue==null&&current!=null&&!current.finished())return false;
        if(!context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE).edit()
                .putBoolean(QUEUE_PREVIEW,true).putInt(QUEUE_LIMIT,limit).commit())return false;
        if(managedQueue==null){
            current=null;
            loadedCheckpoint=false;
            restore(context);
        }
        return managedQueue!=null;
    }

    static java.util.List<Job> managedJobs(){
        return managedQueue==null?java.util.Collections.emptyList():managedQueue.jobs();
    }

    static int managedJobStatusLabel(Job job){
        BrowserManagedQueueRuntime queue=managedQueue;
        return queue==null||job==null?0:queue.statusLabel(job);
    }

    static Job findJob(String id){
        if(managedQueue!=null)return managedQueue.find(id);
        return current!=null&&current.id.equals(id)?current:null;
    }

    static boolean selectJob(Job job){
        if(job==null||findJob(job.id)!=job)return false;
        current=job;
        return true;
    }

    static boolean pauseManagedJobs(Context context){return signalManaged(context,PAUSE_ALL);}
    static boolean resumeManagedJobs(Context context){return signalManaged(context,RESUME_ALL);}

    private static boolean signalManaged(Context context,String action){
        if(managedQueue==null||managedQueue.jobs().isEmpty())return false;
        try{
            return context.startForegroundService(new Intent(context,BrowserDownloadService.class).setAction(action))!=null;
        }catch(RuntimeException unavailable){return false;}
    }

    static boolean refreshDirect(Context context,Job job,URI replacement,BrowserDownloadProtocol.PlaybackContext playback){
        if(managedQueue==null)return watch(context,job)&&job.direct.refresh(replacement,playback);
        if(!watch(context,job))return false;
        return managedQueue.prepareRefresh(job,replacement,null,playback);
    }

    static boolean refreshHls(Context context,Job job,BrowserHlsPlan.Playlist plan,BrowserDownloadProtocol.PlaybackContext playback){
        if(managedQueue==null)return watch(context,job)&&job.hls.refresh(plan,playback);
        if(!watch(context,job))return false;
        return managedQueue.prepareRefresh(job,null,plan,playback);
    }

    // The Activity and Service access the registry on Android's main thread.
    static Job current(){return current;}

    static void setResultListener(java.util.function.Consumer<Job> listener){resultListener=listener;}
    static void clearResultListener(java.util.function.Consumer<Job> listener){
        if(resultListener==listener)resultListener=null;
    }

    static void restore(Context context){
        if(Build.VERSION.SDK_INT<29||loadedCheckpoint)return;
        loadedCheckpoint=true;
        if(managedPreviewRequested(context)){
            try{
                managedQueue=BrowserManagedQueueRuntime.open(context);
                java.util.List<Job> jobs=managedQueue.jobs();
                current=jobs.isEmpty()?null:jobs.get(0);
            }catch(java.io.IOException|RuntimeException unavailable){
                // Do not reopen v1 automatically after a failed or interrupted handoff.
                managedQueue=null;
                current=null;
                android.util.Log.w("BrowserDownload","Managed queue restore did not complete.");
            }
            return;
        }
        BrowserDownloadCheckpoint store=new BrowserDownloadCheckpoint(context);
        BrowserDownloadCheckpoint.Saved saved=store.read();
        if(saved!=null){
            BrowserDirectDownload direct=BrowserDirectDownload.restore(context.getApplicationContext(),store,saved);
            if(direct!=null)current=new Job(saved.id,direct,null,saved.page);
        }else{
            org.json.JSONObject fields=store.readFields();
            if(fields!=null&&"hls".equals(fields.optString("kind"))){
                BrowserHlsJob hls=BrowserHlsJob.restore(context.getApplicationContext(),store,fields);
                if(hls!=null)current=new Job(fields.optString("id"),null,hls,BrowserRules.browsingHttps(fields.optString("page",null)));
            }
        }
    }

    static final class Job {
        final String id;
        final BrowserDirectDownload direct;
        final BrowserHlsJob hls;
        URI sourcePage;
        boolean resultDelivered;

        Job(String id,BrowserDirectDownload direct,BrowserHlsJob hls,URI sourcePage){
            this.id=id;this.direct=direct;this.hls=hls;this.sourcePage=sourcePage;
        }

        String name(){return direct!=null?direct.name:hls.name;}
        BrowserFinishedDownloadReceipt completedFile(){
            return !complete()?null:direct!=null?direct.completedFile():hls.completedFile();
        }
        URI downloadLink(){return direct!=null?direct.downloadLink():hls.downloadLink();}
        String message(){return direct!=null?direct.message():hls.message();}
        String displayMessage(Context context){
            return BrowserDownloadMessages.display(context,message());
        }
        boolean finished(){return direct!=null?direct.finished():hls.finished();}
        boolean cancelled(){
            return direct!=null?direct.state()==BrowserDirectDownload.State.CANCELLED:hls.state()==BrowserHlsJob.State.CANCELLED;
        }
        boolean complete(){
            return direct!=null?direct.state()==BrowserDirectDownload.State.COMPLETE:hls.state()==BrowserHlsJob.State.COMPLETE;
        }
        boolean failed(){
            return direct!=null?direct.state()==BrowserDirectDownload.State.FAILED:hls.state()==BrowserHlsJob.State.FAILED;
        }
        boolean paused(){return direct!=null?direct.state()==BrowserDirectDownload.State.PAUSED:hls.state()==BrowserHlsJob.State.PAUSED;}
        boolean pausable(){return direct!=null?direct.pauseAvailable():hls.canPause();}
        boolean cancellable(){
            return direct!=null?!direct.finished()&&direct.state()!=BrowserDirectDownload.State.CANCELLING
                    :hls.canCancel();
        }
        boolean refreshable(){return paused()&&(sourcePage!=null||direct!=null&&direct.acceptsManualRefresh());}
        boolean needsLink(){return direct!=null?direct.needsLink():hls.needsLink();}
        boolean transferring(){
            if(BrowserTransferConditions.waiting(message()))return false;
            return direct!=null?(direct.state()==BrowserDirectDownload.State.CONNECTING
                    ||direct.state()==BrowserDirectDownload.State.DOWNLOADING)
                    :hls.state()==BrowserHlsJob.State.DOWNLOADING;
        }
        boolean saving(){
            return direct!=null?direct.state()==BrowserDirectDownload.State.SAVING
                    :hls.state()==BrowserHlsJob.State.VERIFYING||hls.state()==BrowserHlsJob.State.PUBLISHING;
        }
        long bytes(){return direct!=null?direct.received():hls.bytes();}
        long total(){return direct!=null?direct.total():hls.totalSegments();}
        long progress(){return direct!=null?direct.received():hls.completedSegments();}
        void start(){if(direct!=null)direct.start();else hls.start();}
        void pause(){if(direct!=null)direct.pause();else hls.pause();}
        void cancel(){if(direct!=null)direct.cancel();else hls.cancel();}
    }

    static boolean start(Context context,BrowserDirectDownload direct,BrowserHlsJob hls,URI page){
        if(Build.VERSION.SDK_INT<29)return false;
        restore(context);
        if(managedPreviewRequested(context)){
            if(managedQueue==null)return false;
            try{
                Job admitted=managedQueue.admit(direct,hls,page);
                current=admitted;
                if(!signal(context,admitted,START))managedQueue.setHeld(admitted.id,true);
                return true;
            }catch(java.io.IOException|RuntimeException unavailable){
                return false;
            }
        }
        if(current!=null&&!current.finished())return false;
        Job previous=current;
        Job job=new Job(UUID.randomUUID().toString(),direct,hls,page);
        if(direct!=null)direct.attachCheckpoint(job.id,page);
        else hls.attachCheckpoint(job.id,page);
        current=job;
        if(signal(context,job,START))return true;
        current=previous;
        return false;
    }

    static boolean resume(Context context,Job job){return signal(context,job,RESUME);}
    static boolean pause(Context context,Job job){return signal(context,job,PAUSE);}
    static boolean cancel(Context context,Job job){return signal(context,job,CANCEL);}
    static boolean watch(Context context,Job job){return signal(context,job,UPDATE);}

    private static boolean signal(Context context,Job job,String action){
        if(job==null||(managedQueue==null?job!=current:managedQueue.find(job.id)!=job))return false;
        try{
            return context.startForegroundService(command(context,job,action))!=null;
        }catch(RuntimeException unavailable){return false;}
    }

    private static android.net.Uri jobRoute(String id){
        return android.net.Uri.fromParts("anything-browser-download",id,null);
    }

    static String routedJobId(Intent intent){
        if(intent==null)return null;
        String id=intent.getStringExtra(JOB_ID);
        return id!=null&&!id.isEmpty()&&jobRoute(id).equals(intent.getData())?id:null;
    }

    static PendingIntent browserPending(Context context,Job job,String action){
        return PendingIntent.getActivity(context,job.id.hashCode(),browserIntent(context,job,action),IMMUTABLE);
    }

    static Intent savedResultIntent(Context context,String jobId,BrowserFinishedDownloadReceipt file){
        return new Intent(context,BrowserActivity.class).setAction(OPEN_SAVED).setData(jobRoute(jobId))
                .putExtra(JOB_ID,jobId).putExtra(SAVED_ID,file.rowId).putExtra(SAVED_NAME,file.display)
                .putExtra(SAVED_PATH,file.path).putExtra(SAVED_DEVICE,file.device).putExtra(SAVED_INODE,file.inode)
                .putExtra(SAVED_SIZE,file.size).putExtra(SAVED_SECONDS,file.modifiedSeconds).putExtra(SAVED_NANOS,file.modifiedNanos)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    static BrowserFinishedDownloadReceipt routedSavedFile(Intent intent){
        if(intent==null||!OPEN_SAVED.equals(intent.getAction())||routedJobId(intent)==null
                ||!intent.hasExtra(SAVED_DEVICE)||!intent.hasExtra(SAVED_SECONDS))return null;
        return BrowserFinishedDownloadReceipt.create(intent.getLongExtra(SAVED_ID,0),intent.getStringExtra(SAVED_NAME),
                intent.getStringExtra(SAVED_PATH),intent.getLongExtra(SAVED_DEVICE,0),intent.getLongExtra(SAVED_INODE,0),
                intent.getLongExtra(SAVED_SIZE,0),intent.getLongExtra(SAVED_SECONDS,0),intent.getLongExtra(SAVED_NANOS,-1));
    }

    static PendingIntent commandPending(Context context,Job job,String action){
        return PendingIntent.getForegroundService(context,job.id.hashCode(),command(context,job,action),IMMUTABLE);
    }

    private static Intent command(Context context,Job job,String action){
        return new Intent(context,BrowserDownloadService.class).setAction(action).setData(jobRoute(job.id)).putExtra(JOB_ID,job.id);
    }

    static Intent browserIntent(Context context,Job job,String action){
        return new Intent(context,BrowserActivity.class).setAction(action).setData(jobRoute(job.id)).putExtra(JOB_ID,job.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    @Override public void onCreate(){
        super.onCreate();
        ensureNotificationChannels(this);
    }

    private static void ensureNotificationChannels(Context context){
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,context.getString(R.string.browser_download_channel),
                NotificationManager.IMPORTANCE_LOW));
        if(manager.getNotificationChannel(RESULTS_CHANNEL)==null){
            NotificationChannel results=new NotificationChannel(RESULTS_CHANNEL,
                    context.getString(R.string.browser_download_results_channel),NotificationManager.IMPORTANCE_DEFAULT);
            results.setSound(null,null);
            results.enableVibration(false);
            manager.createNotificationChannel(results);
        }
    }

    static boolean showResults(Context context){
        return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE).getBoolean(SHOW_RESULTS,true);
    }

    enum WifiShortcut {
        OFF(R.string.browser_download_wifi_shortcut_off),
        COMPLETE(R.string.browser_download_wifi_shortcut_complete),
        COMPLETE_OR_FAILURE(R.string.browser_download_wifi_shortcut_failure);

        final int label;

        WifiShortcut(int label){this.label=label;}

        static WifiShortcut parse(Object value){
            for(WifiShortcut mode:values())if(mode.name().equals(value))return mode;
            return null;
        }

        boolean includes(Job job){
            return this!=OFF&&(job.complete()||this==COMPLETE_OR_FAILURE&&job.failed());
        }
    }

    static WifiShortcut wifiShortcut(Context context){
        WifiShortcut mode=WifiShortcut.parse(context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getString(WIFI_SHORTCUT,WifiShortcut.OFF.name()));
        return mode!=null?mode:WifiShortcut.OFF;
    }

    static void setWifiShortcut(Context context,WifiShortcut mode){
        context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE).edit()
                .putString(WIFI_SHORTCUT,mode.name()).apply();
    }

    static void setShowResults(Context context,boolean enabled){
        context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE).edit().putBoolean(SHOW_RESULTS,enabled).apply();
        if(!enabled&&(current==null||current.finished()))
            context.getSystemService(NotificationManager.class).cancel(SETTLED_NOTIFICATION);
    }

    static Intent notificationSettings(Context context,boolean results){
        ensureNotificationChannels(context);
        return new Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,context.getPackageName())
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID,results?RESULTS_CHANNEL:CHANNEL);
    }

    @Override public int onStartCommand(Intent intent,int flags,int startId){
        startedId=startId;
        restore(this);
        if(managedQueue!=null)return managedCommand(intent,startId);
        Job job=current;
        if(job==null||intent==null||!job.id.equals(routedJobId(intent))){
            // A notification can outlive the in-process transfer after Android restarts the app.
            if(job==null){promote(base().setContentText(getString(R.string.browser_download_unavailable)).build());stopSelfResult(startId);}
            else {promote(notification(job));update();}
            return START_NOT_STICKY;
        }
        promote(notification(job));
        manager().cancel(SETTLED_NOTIFICATION);
        String action=intent.getAction();
        if(START.equals(action)||RESUME.equals(action))job.start();
        else if(PAUSE.equals(action))job.pause();
        else if(CANCEL.equals(action))job.cancel();
        update();
        return START_NOT_STICKY;
    }

    private int managedCommand(Intent intent,int startId){
        promote(base().setContentText(getString(R.string.browser_download_channel)).build());
        if(intent!=null){
            String action=intent.getAction();
            Job job=managedQueue.find(routedJobId(intent));
            if(PAUSE_ALL.equals(action))managedQueue.pauseAll();
            else if(RESUME_ALL.equals(action))managedQueue.resumeAll();
            else if(job!=null){
                if(RESUME.equals(action))managedQueue.setHeld(job.id,false);
                else if(PAUSE.equals(action))managedQueue.setHeld(job.id,true);
                else if(CANCEL.equals(action))job.cancel();
            }
        }
        updateManaged();
        return START_NOT_STICKY;
    }

    private void updateManaged(){
        main.removeCallbacks(poll);
        managedQueue.tick(managedLimit(this));
        boolean active=BrowserManagedDownloadDispatch.hasReservations();
        Job locking=null;
        for(Job job:managedQueue.jobs()){
            boolean running=BrowserManagedDownloadDispatch.isReserved(job.id);
            active|=running;
            if(running&&(locking==null||job.transferring()&&!locking.transferring()))locking=job;
            String tag="browser-managed:"+job.id;
            if(running||job.paused()||job.finished()&&showResults(this))manager().notify(tag,SETTLED_NOTIFICATION,notification(job));
            else manager().cancel(tag,SETTLED_NOTIFICATION);
            if(job.finished()&&!running&&!job.resultDelivered){
                job.sourcePage=null;
                job.resultDelivered=true;
                if(!job.cancelled()&&resultListener!=null
                        &&getSharedPreferences("browser-download-options",MODE_PRIVATE).getBoolean("downloadResultWindow",false))
                    resultListener.accept(job);
                managedQueue.retireNotified(job.id);
                if(current==job)current=null;
            }
        }
        if(current==null){
            java.util.List<Job> jobs=managedQueue.jobs();
            if(!jobs.isEmpty())current=jobs.get(0);
        }
        updatePowerLocks(locking);
        if(active){
            Notification aggregate=base().setContentText(getString(R.string.browser_download_channel)).build();
            if(promoted)manager().notify(NOTIFICATION,aggregate);else promote(aggregate);
            main.postDelayed(poll,900);
        }else{
            stopForeground(STOP_FOREGROUND_REMOVE);
            promoted=false;
            stopSelfResult(startedId);
        }
    }

    private void update(){
        if(managedQueue!=null){updateManaged();return;}
        main.removeCallbacks(poll);
        Job job=current;
        updatePowerLocks(job);
        if(job==null){stopForeground(STOP_FOREGROUND_REMOVE);stopSelfResult(startedId);return;}
        if(job.finished())job.sourcePage=null;
        Notification note=notification(job);
        if(job.finished()||job.paused()){
            stopForeground(STOP_FOREGROUND_REMOVE);
            promoted=false;
            // Give the paused or final notification its own record so Android's
            // asynchronous foreground removal cannot replace its actions.
            if(job.paused()||showResults(this))manager().notify(SETTLED_NOTIFICATION,note);
            if(job.finished()&&!job.resultDelivered){
                job.resultDelivered=true;
                if(!job.cancelled()&&resultListener!=null
                        &&getSharedPreferences("browser-download-options",MODE_PRIVATE).getBoolean("downloadResultWindow",false))
                    resultListener.accept(job);
            }
            stopSelfResult(startedId);
        }else{
            if(promoted)manager().notify(NOTIFICATION,note);
            else promote(note);
            main.postDelayed(poll,900);
        }
    }

    private void updatePowerLocks(Job job){
        try{updateRequestedPowerLocks(job);}
        catch(RuntimeException unavailable){
            // Power optimizations are optional. A device that refuses a lock can still download.
            if(cpuLock!=null&&cpuLock.isHeld())cpuLock.release();
            if(wifiLock!=null&&wifiLock.isHeld())wifiLock.release();
        }
    }

    private void updateRequestedPowerLocks(Job job){
        boolean transferring=job!=null&&job.transferring();
        android.content.SharedPreferences options=getSharedPreferences("browser-download-options",MODE_PRIVATE);
        PowerManager power=getSystemService(PowerManager.class);
        if(power!=null&&options.getBoolean("keepDownloadsAwake",false)
                &&(transferring||job!=null&&job.saving())){
            if(cpuLock==null){
                cpuLock=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,getPackageName()+":downloads");
                cpuLock.setReferenceCounted(false);
            }
            long now=SystemClock.elapsedRealtime();
            if(!cpuLock.isHeld()||now>=renewCpuAt){
                cpuLock.acquire(60_000);
                renewCpuAt=now+30_000;
            }
        }else if(cpuLock!=null&&cpuLock.isHeld())cpuLock.release();
        boolean useWifi=transferring&&options.getBoolean("downloadWifiLock",false)
                &&(Build.VERSION.SDK_INT<34||power!=null&&power.isInteractive())&&onWifi();
        if(useWifi){
            if(wifiLock==null){
                WifiManager wifi=getApplicationContext().getSystemService(WifiManager.class);
                if(wifi==null)return;
                wifiLock=wifi.createWifiLock(downloadWifiMode(),getPackageName()+":downloads");
                wifiLock.setReferenceCounted(false);
            }
            if(!wifiLock.isHeld())wifiLock.acquire();
        }else if(wifiLock!=null&&wifiLock.isHeld())wifiLock.release();
    }

    private static int downloadWifiMode(){
        return Build.VERSION.SDK_INT>=34?WifiManager.WIFI_MODE_FULL_LOW_LATENCY:WifiManager.WIFI_MODE_FULL_HIGH_PERF;
    }

    private boolean onWifi(){
        ConnectivityManager connectivity=getSystemService(ConnectivityManager.class);
        android.net.Network active=connectivity==null?null:connectivity.getActiveNetwork();
        NetworkCapabilities network=active==null?null:connectivity.getNetworkCapabilities(active);
        return network!=null&&network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }

    private void promote(Notification note){
        if(android.os.Build.VERSION.SDK_INT>=29)startForeground(NOTIFICATION,note,ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(NOTIFICATION,note);
        promoted=true;
    }

    private NotificationManager manager(){return getSystemService(NotificationManager.class);}

    private Notification.Builder base(){
        return base(false);
    }

    private Notification.Builder base(boolean results){
        return new Notification.Builder(this,results?RESULTS_CHANNEL:CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
                .setOnlyAlertOnce(true).setShowWhen(false).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(results?Notification.CATEGORY_STATUS:Notification.CATEGORY_PROGRESS)
                .setContentTitle(getString(R.string.browser_download_channel));
    }

    private Notification notification(Job job){
        int key=job.id.hashCode();
        boolean finished=job.finished(), complete=finished&&job.complete(), paused=!finished&&job.paused();
        BrowserFinishedDownloadReceipt file=complete?job.completedFile():null;
        PendingIntent open=file==null?browserPending(this,job,OPEN)
                :PendingIntent.getActivity(this,key,savedResultIntent(this,job.id,file),IMMUTABLE);
        Notification.Builder note=base(finished).setContentTitle(file==null?job.name():file.display)
                .setContentText(complete?getString(R.string.browser_transfer_ui_complete):job.displayMessage(this))
                .setContentIntent(open).setOngoing(!finished&&!paused).setAutoCancel(finished);
        if(complete){
            note.setSmallIcon(android.R.drawable.stat_sys_download_done);
            if(file!=null)note.addAction(new Notification.Action.Builder(null,
                    getString(R.string.browser_transfer_ui_open_anything),open).build());
        }else if(finished){
            note.setSmallIcon(job.failed()?android.R.drawable.stat_notify_error:android.R.drawable.stat_sys_download_done);
        }
        if(!finished){
            long total=job.total();
            int percent=total>0?(int)Math.min(100,100*job.progress()/total):0;
            note.setProgress(100,percent,total<=0&&!paused)
                    .setSubText(Formatter.formatShortFileSize(this,job.bytes()));
            if(job.pausable())note.addAction(action(job,PAUSE,R.string.browser_download_pause));
            if(paused)note.addAction(action(job,RESUME,R.string.browser_download_resume));
            if(job.refreshable()){
                PendingIntent refresh=browserPending(this,job,REFRESH);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_refresh),refresh).build());
            }
            if(job.cancellable()){
                PendingIntent review=browserPending(this,job,REVIEW_CANCEL);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_cancel),review).build());
            }
        }else if(showResults(this)&&wifiShortcut(this).includes(job)){
            Intent wifi=new Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if(wifi.resolveActivity(getPackageManager())!=null){
                PendingIntent openWifi=PendingIntent.getActivity(this,key,wifi,IMMUTABLE);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_wifi_shortcut_open),openWifi).build());
            }
        }
        return note.build();
    }

    private Notification.Action action(Job job,String action,int label){
        PendingIntent pending=commandPending(this,job,action);
        return new Notification.Action.Builder(null,getString(label),pending).build();
    }

    @Override public void onTimeout(int startId,int type){
        if(managedQueue!=null){
            managedQueue.pauseAll();
            updatePowerLocks(null);
            stopForeground(STOP_FOREGROUND_DETACH);
            stopSelf();
            return;
        }
        Job job=current;
        if(job!=null){
            if(job.pausable())job.pause();
            else if(!job.paused())job.cancel();
            manager().notify(NOTIFICATION,notification(job));
        }
        updatePowerLocks(null);
        stopForeground(STOP_FOREGROUND_DETACH);
        stopSelf();
    }

    @Override public void onDestroy(){
        main.removeCallbacksAndMessages(null);
        updatePowerLocks(null);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent){return null;}
}
