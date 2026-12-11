package dev.fastsearch.android;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Environment;
import android.os.StatFs;
import android.text.format.Formatter;
import android.view.View;
import android.widget.RemoteViews;
import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Generic launcher actions and explicitly enabled, approximate primary storage information. */
public final class WidgetToolsProvider extends AppWidgetProvider {
    enum Action { FOLDER, STORAGE, CLEANER, STUDY, SETTINGS }
    static final String ACTION_CLICK="dev.fastsearch.android.widget.TOOLS_CLICK";
    private static final String PREFS="widget-tools-private";
    // Read only requested snapshots once per batch, with a bounded backlog and no retained Activity.
    private static final ThreadPoolExecutor READINGS=new ThreadPoolExecutor(0,1,5,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),action->new Thread(action,"widget-tools-readings"));
    private static final Object RENDER_LOCK=new Object();

    static String primary(){return Environment.getExternalStorageDirectory().getAbsolutePath();}
    static boolean owns(Context context,int id){
        if(id<=AppWidgetManager.INVALID_APPWIDGET_ID)return false;
        AppWidgetManager manager=AppWidgetManager.getInstance(context);
        if(manager==null)return false;
        AppWidgetProviderInfo info=manager.getAppWidgetInfo(id);
        return info!=null&&new ComponentName(context,WidgetToolsProvider.class).equals(info.provider);
    }
    private static SharedPreferences prefs(Context context){return context.getSharedPreferences(PREFS,Context.MODE_PRIVATE);}
    static String folder(Context context,int id){return prefs(context).getString("folder."+id,null);}
    static boolean showStorage(Context context,int id){return prefs(context).getBoolean("storage."+id,false);}
    static boolean showStudyCount(Context context,int id){return prefs(context).getBoolean("study-count."+id,false);}
    static boolean save(Context context,int id,String path,boolean showStorage,boolean showStudyCount){
        synchronized(RENDER_LOCK){
            return owns(context,id)&&WidgetFolderRules.allowed(primary(),path)
                    &&prefs(context).edit().putString("folder."+id,path).putBoolean("storage."+id,showStorage)
                        .putBoolean("study-count."+id,showStudyCount).commit();
        }
    }
    static boolean readable(String path){
        if(!WidgetFolderRules.allowed(primary(),path))return false;
        try{
            File file=new File(path);
            return path.equals(file.getCanonicalPath())&&file.isDirectory()&&file.canRead();
        }catch(IOException|SecurityException unavailable){return false;}
    }

    @Override public void onUpdate(Context context,AppWidgetManager manager,int[] ids){
        updateFromHost(context,manager,ids);
    }

    @Override public void onAppWidgetOptionsChanged(Context context,AppWidgetManager manager,int id,android.os.Bundle options){
        updateFromHost(context,manager,new int[]{id});
    }

    private void updateFromHost(Context context,AppWidgetManager manager,int[] ids){
        // The launcher already has a safe widget for an opted-out instance. Publish fresh
        // actions for a new/restored instance without queuing filesystem work.
        boolean needMeasure=false;
        for(int id:ids)needMeasure|=shouldMeasure(context,manager,id)||shouldCount(context,manager,id);
        update(context,manager,ids,needMeasure?goAsync():null,needMeasure);
    }

    static void publishConfiguration(Context context,AppWidgetManager manager,int id){
        if(manager==null)return;
        // Initial configurable widgets may not get onUpdate. Install all real actions before
        // reporting RESULT_OK, even if the async reading is delayed or the process is stopped.
        render(context,manager,id,null,null,true);
        if(shouldMeasure(context,manager,id)||shouldCount(context,manager,id))update(context,manager,new int[]{id},null,true);
    }

    static void refreshReading(Context context,AppWidgetManager manager,int id){
        if(shouldMeasure(context,manager,id))update(context,manager,new int[]{id},null,true);
    }

    static void refreshStudy(Context context){
        Context app=context.getApplicationContext();
        try{
            AppWidgetManager manager=AppWidgetManager.getInstance(app);
            if(manager==null)return;
            int[] ids=manager.getAppWidgetIds(new ComponentName(app,WidgetToolsProvider.class));
            if(ids==null)return;
            int count=0;
            // Don't redraw unrelated widgets or look at Study's database when no home widget opted in.
            for(int id:ids)if(shouldCount(app,manager,id))ids[count++]=id;
            if(count>0)update(app,manager,java.util.Arrays.copyOf(ids,count),null,true);
        }catch(RuntimeException unavailable){/* A launcher error cannot turn a committed Study write into a failure. */}
    }

    private static boolean homeScreen(AppWidgetManager manager,int id){
        int category=manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_HOST_CATEGORY,
                AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN);
        return category==AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN;
    }

    private static boolean shouldMeasure(Context context,AppWidgetManager manager,int id){
        return manager!=null&&owns(context,id)&&WidgetStorageModel.canMeasure(showStorage(context,id),homeScreen(manager,id));
    }
    private static boolean shouldCount(Context context,AppWidgetManager manager,int id){
        return manager!=null&&owns(context,id)&&showStudyCount(context,id)&&homeScreen(manager,id);
    }

    private static void update(Context context,AppWidgetManager manager,int[] ids,PendingResult broadcast,boolean needMeasure){
        if(manager==null){if(broadcast!=null)broadcast.finish();return;}
        if(!needMeasure){for(int id:ids)render(context,manager,id,null,null,false);return;}
        Context app=context.getApplicationContext();
        try{
            READINGS.execute(()->{
                try{
                    boolean any=false,dueEnabled=false;
                    for(int id:ids){
                        any|=shouldMeasure(app,manager,id);
                        dueEnabled|=shouldCount(app,manager,id);
                    }
                    WidgetStorageModel snapshot=null;
                    if(any)try{
                        StatFs stats=new StatFs(primary());
                        snapshot=WidgetStorageModel.measure(stats.getTotalBytes(),stats.getFreeBytes(),stats.getAvailableBytes());
                    }catch(IllegalArgumentException|SecurityException unavailable){/* keep the Storage overview action */}
                    Integer due=dueEnabled?StudyStore.dueForWidget(app,System.currentTimeMillis()):null;
                    for(int id:ids)render(app,manager,id,snapshot,due,false);
                }finally{if(broadcast!=null)broadcast.finish();}
            });
        }catch(RejectedExecutionException busy){
            try{for(int id:ids)render(app,manager,id,null,null,false);}
            finally{if(broadcast!=null)broadcast.finish();}
        }
    }

    private static void render(Context context,AppWidgetManager manager,int id,WidgetStorageModel snapshot,Integer due,boolean pending){
        synchronized(RENDER_LOCK){
            if(!owns(context,id))return;
            WidgetStorageModel.Display display=WidgetStorageModel.display(!pending&&showStorage(context,id),homeScreen(manager,id),snapshot);
            RemoteViews tile=new RemoteViews(context.getPackageName(),R.layout.widget_tools);
            String summary=null;
            if(display==WidgetStorageModel.Display.SNAPSHOT){
                String free=Formatter.formatShortFileSize(context,snapshot.available);
                String used=NumberFormat.getPercentInstance(context.getResources().getConfiguration().getLocales().get(0))
                        .format(snapshot.usedPercent/100.0);
                summary=context.getString(R.string.widget_tools_storage_free,free);
                tile.setContentDescription(R.id.widget_tools_storage,context.getString(R.string.widget_tools_storage_spoken,free,used));
            }else if(display==WidgetStorageModel.Display.UNAVAILABLE){
                summary=context.getString(R.string.widget_tools_storage_unavailable);
                tile.setContentDescription(R.id.widget_tools_storage,context.getString(R.string.widget_tools_storage_unavailable_spoken));
            }else{
                tile.setContentDescription(R.id.widget_tools_storage,context.getString(R.string.widget_tools_open_storage));
            }
            tile.setTextViewText(R.id.widget_tools_storage_status,summary==null?"":summary);
            tile.setViewVisibility(R.id.widget_tools_storage_status,summary==null?View.GONE:View.VISIBLE);
            boolean measured=display==WidgetStorageModel.Display.SNAPSHOT;
            tile.setProgressBar(R.id.widget_tools_storage_progress,100,measured?snapshot.usedPercent:0,false);
            tile.setViewVisibility(R.id.widget_tools_storage_progress,measured?View.VISIBLE:View.GONE);
            boolean showDue=!pending&&due!=null&&due>=0&&shouldCount(context,manager,id);
            String dueNumber=showDue?NumberFormat.getIntegerInstance(context.getResources().getConfiguration().getLocales().get(0))
                    .format(due):"";
            tile.setTextViewText(R.id.widget_tools_study_status,showDue?context.getString(R.string.widget_tools_study_due,dueNumber):"");
            tile.setViewVisibility(R.id.widget_tools_study_status,showDue?View.VISIBLE:View.GONE);
            tile.setContentDescription(R.id.widget_tools_study,showDue
                    ?context.getString(R.string.widget_tools_study_spoken,dueNumber)
                    :context.getString(R.string.widget_tools_open_study));
            tile.setOnClickPendingIntent(R.id.widget_tools_folder,pending(context,id,Action.FOLDER,false));
            tile.setOnClickPendingIntent(R.id.widget_tools_storage,pending(context,id,Action.STORAGE,false));
            tile.setOnClickPendingIntent(R.id.widget_tools_cleaner,pending(context,id,Action.CLEANER,false));
            tile.setOnClickPendingIntent(R.id.widget_tools_study,pending(context,id,Action.STUDY,false));
            tile.setOnClickPendingIntent(R.id.widget_tools_settings,pending(context,id,Action.SETTINGS,false));
            manager.updateAppWidget(id,tile);
        }
    }

    static PendingIntent pending(Context context,int id,Action action,boolean existingOnly){
        Uri identity=new Uri.Builder().scheme("anything-widget").authority(context.getPackageName())
                .appendPath(Integer.toString(id)).appendPath(action.name()).build();
        Intent intent=new Intent(context,WidgetToolsRouteActivity.class).setAction(ACTION_CLICK).setData(identity)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_NO_ANIMATION);
        return PendingIntent.getActivity(context,id,intent,PendingIntent.FLAG_IMMUTABLE
                |(existingOnly?PendingIntent.FLAG_NO_CREATE:0));
    }

    @Override public void onDeleted(Context context,int[] ids){erase(context,ids);}

    @Override public void onRestored(Context context,int[] oldIds,int[] newIds){
        // Folder preferences have no backup. Never inherit an unrelated/reused instance's private choice.
        erase(context,oldIds);erase(context,newIds);
    }

    private static void erase(Context context,int[] ids){
        synchronized(RENDER_LOCK){
            SharedPreferences.Editor edit=prefs(context).edit();
            for(int id:ids){
                edit.remove("folder."+id).remove("storage."+id).remove("study-count."+id);
                for(Action action:Action.values()){
                    PendingIntent intent=pending(context,id,action,true);
                    if(intent!=null)intent.cancel();
                }
            }
            edit.apply();
        }
    }
}
