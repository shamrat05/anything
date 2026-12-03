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
    static final String OPEN="dev.fastsearch.android.browser.DOWNLOADS";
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

    // The Activity and Service access the registry on Android's main thread.
    static Job current(){return current;}

    static void setResultListener(java.util.function.Consumer<Job> listener){resultListener=listener;}
    static void clearResultListener(java.util.function.Consumer<Job> listener){
        if(resultListener==listener)resultListener=null;
    }

    static void restore(Context context){
        if(loadedCheckpoint)return;
        loadedCheckpoint=true;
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
        URI downloadLink(){return direct!=null?direct.downloadLink():hls.downloadLink();}
        String message(){return direct!=null?direct.message():hls.message();}
        String displayMessage(Context context){
            String status=message();
            if(BrowserTransferConditions.WAIT_CHARGER.equals(status))return context.getString(R.string.browser_download_waiting_charger);
            if(BrowserDirectDownload.PAUSED_RESTART.equals(status))return context.getString(R.string.browser_download_paused_restart);
            return status;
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
        restore(context);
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
        if(job==null||job!=current)return false;
        try{
            return context.startForegroundService(command(context,job,action))!=null;
        }catch(RuntimeException unavailable){return false;}
    }

    private static Intent command(Context context,Job job,String action){
        return new Intent(context,BrowserDownloadService.class).setAction(action).putExtra(JOB_ID,job.id);
    }

    static Intent browserIntent(Context context,Job job,String action){
        return new Intent(context,BrowserActivity.class).setAction(action).putExtra(JOB_ID,job.id)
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
        Job job=current;
        if(job==null||intent==null||!job.id.equals(intent.getStringExtra(JOB_ID))){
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

    private void update(){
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
                int mode=Build.VERSION.SDK_INT>=34?WifiManager.WIFI_MODE_FULL_LOW_LATENCY:WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock=wifi.createWifiLock(mode,getPackageName()+":downloads");
                wifiLock.setReferenceCounted(false);
            }
            if(!wifiLock.isHeld())wifiLock.acquire();
        }else if(wifiLock!=null&&wifiLock.isHeld())wifiLock.release();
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
        Notification.Builder note=base(job.finished()).setContentTitle(job.name()).setContentText(job.displayMessage(this))
                .setContentIntent(PendingIntent.getActivity(this,key,browserIntent(this,job,OPEN),IMMUTABLE))
                .setOngoing(!job.finished()&&!job.paused()).setAutoCancel(job.finished());
        if(!job.finished()){
            long total=job.total();
            int percent=total>0?(int)Math.min(100,100*job.progress()/total):0;
            note.setProgress(100,percent,total<=0&&!job.paused())
                    .setSubText(Formatter.formatShortFileSize(this,job.bytes()));
            if(job.pausable())note.addAction(action(job,PAUSE,R.string.browser_download_pause));
            if(job.paused())note.addAction(action(job,RESUME,R.string.browser_download_resume));
            if(job.refreshable()){
                PendingIntent refresh=PendingIntent.getActivity(this,key,browserIntent(this,job,REFRESH),IMMUTABLE);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_refresh),refresh).build());
            }
            if(job.cancellable()){
                PendingIntent review=PendingIntent.getActivity(this,key,browserIntent(this,job,REVIEW_CANCEL),IMMUTABLE);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_cancel),review).build());
            }
        }else if(showResults(this)&&wifiShortcut(this).includes(job)){
            Intent wifi=new Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if(wifi.resolveActivity(getPackageManager())!=null){
                PendingIntent open=PendingIntent.getActivity(this,key,wifi,IMMUTABLE);
                note.addAction(new Notification.Action.Builder(null,getString(R.string.browser_download_wifi_shortcut_open),open).build());
            }
        }
        return note.build();
    }

    private Notification.Action action(Job job,String action,int label){
        PendingIntent pending=PendingIntent.getForegroundService(this,job.id.hashCode(),command(this,job,action),IMMUTABLE);
        return new Notification.Action.Builder(null,getString(label),pending).build();
    }

    @Override public void onTimeout(int startId,int type){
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
