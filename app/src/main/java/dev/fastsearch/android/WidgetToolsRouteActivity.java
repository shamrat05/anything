package dev.fastsearch.android;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Non-exported destination of immutable widget clicks; transfers only a one-shot nonce to exported Main. */
public final class WidgetToolsRouteActivity extends Activity {
    private static final String ACTION_OPEN="dev.fastsearch.android.widget.TOOLS_OPEN";
    private static final String NONCE="tools.route";
    private static final LinkedHashMap<String,Launch> LAUNCHES=new LinkedHashMap<>();
    private static final ThreadPoolExecutor CHECKS=new ThreadPoolExecutor(0,1,5,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),action->new Thread(action,"widget-folder-check"));
    private Future<?> validation;

    static final class Launch {
        final int id;
        final WidgetToolsProvider.Action action;
        final String folder;
        final long expires=SystemClock.elapsedRealtime()+15_000;
        Launch(int id,WidgetToolsProvider.Action action,String folder){
            this.id=id;this.action=action;this.folder=folder;
        }
    }

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        Intent incoming=getIntent();Uri key=incoming==null?null:incoming.getData();
        if(key==null||!WidgetToolsProvider.ACTION_CLICK.equals(incoming.getAction())
                ||!"anything-widget".equals(key.getScheme())||!getPackageName().equals(key.getAuthority())){
            finish();return;
        }
        List<String> segments=key.getPathSegments();
        if(segments.size()!=2){finish();return;}
        final int id;final WidgetToolsProvider.Action action;
        try{id=Integer.parseInt(segments.get(0));action=WidgetToolsProvider.Action.valueOf(segments.get(1));}
        catch(IllegalArgumentException invalid){finish();return;}
        if(!WidgetToolsProvider.owns(this,id)){finish();return;}
        if(action==WidgetToolsProvider.Action.SETTINGS){configure(id);return;}
        if(action==WidgetToolsProvider.Action.STUDY){
            // Open the same private Study home as in-app navigation; ignore incoming extras.
            startActivity(new Intent(this,StudyActivity.class));
            finish();return;
        }
        if(action!=WidgetToolsProvider.Action.FOLDER){
            if(action==WidgetToolsProvider.Action.STORAGE)WidgetToolsProvider.refreshReading(this,AppWidgetManager.getInstance(this),id);
            forward(id,action,null);return;
        }
        String path=WidgetToolsProvider.folder(this,id);
        if(path==null){configure(id);return;}
        // The regular Internal storage view may explain missing permissions itself.
        if(WidgetToolsProvider.primary().equals(path)){forward(id,action,path);return;}
        try{
            validation=CHECKS.submit(()->{
                boolean readable=WidgetToolsProvider.readable(path);
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing())return;
                    if(!WidgetToolsProvider.owns(this,id)){finish();return;}
                    if(!readable||!path.equals(WidgetToolsProvider.folder(this,id)))configure(id);
                    else forward(id,action,path);
                });
            });
        }catch(java.util.concurrent.RejectedExecutionException busy){finish();}
    }

    private void configure(int id){
        startActivity(new Intent(this,WidgetToolsConfigureActivity.class)
                .setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id));
        finish();
    }

    private void forward(int id,WidgetToolsProvider.Action action,String folder){
        String token=UUID.randomUUID().toString();
        synchronized(LAUNCHES){
            while(LAUNCHES.size()>=8)LAUNCHES.remove(LAUNCHES.keySet().iterator().next());
            LAUNCHES.put(token,new Launch(id,action,folder));
        }
        try{
            startActivity(new Intent(this,MainActivity.class).setAction(ACTION_OPEN).putExtra(NONCE,token)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP));
        }catch(RuntimeException unavailable){synchronized(LAUNCHES){LAUNCHES.remove(token);}}
        finish();
    }

    static Launch take(Context context,Intent incoming){
        if(incoming==null||!ACTION_OPEN.equals(incoming.getAction())||incoming.getData()!=null
                ||incoming.getClipData()!=null)return null;
        String token;
        try{token=incoming.getStringExtra(NONCE);}
        catch(RuntimeException invalid){return null;}
        if(token==null||token.length()!=36)return null;
        Launch route;
        synchronized(LAUNCHES){route=LAUNCHES.remove(token);}
        if(route==null||route.expires<SystemClock.elapsedRealtime()||!WidgetToolsProvider.owns(context,route.id))return null;
        if(route.action==WidgetToolsProvider.Action.FOLDER&&!route.folder.equals(WidgetToolsProvider.folder(context,route.id)))return null;
        return route;
    }

    @Override protected void onDestroy(){
        if(validation!=null)validation.cancel(true);
        super.onDestroy();
    }
}
