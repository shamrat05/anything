package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Only exported doorway for a single, temporarily granted external file. */
public final class IncomingFileActivity extends Activity {
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(2,2,20,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),task->{Thread thread=new Thread(task,"incoming-file-read");thread.setDaemon(true);return thread;},
            new ThreadPoolExecutor.AbortPolicy());
    static{WORK.allowCoreThreadTimeOut(true);}
    private final Handler main=new Handler(Looper.getMainLooper());
    private UiTheme theme;
    private LinearLayout buttons;
    private TextView title,detail;
    private IncomingFile.Verified verified;
    private Future<?> future;
    private CancellationSignal signal;
    private Runnable deadline;
    private int serial;
    private boolean closed;
    @Override public void onCreate(Bundle state){
        theme=UiTheme.apply(this);
        super.onCreate(state);
        theme.bars(this);
        build();
        detail.setText(R.string.ui_checking_the_file_s_read_access);
        CancellationSignal workerSignal=new CancellationSignal();
        Intent incoming=getIntent();
        android.content.Context app=getApplicationContext();
        run(workerSignal,()->IncomingFile.verify(app,incoming,workerSignal),this::showFile);
    }
    private void build(){
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setBackgroundColor(theme.chrome);
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_VERTICAL);content.setPadding(dp(23),dp(24),dp(23),dp(24));
        title=new TextView(this);title.setText(R.string.browser_transfer_ui_open_anything);title.setTextSize(24);title.setTextColor(theme.ink);
        title.setMaxLines(3);title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        content.addView(title,new LinearLayout.LayoutParams(-1,-2));
        detail=new TextView(this);detail.setTextSize(15);detail.setTextColor(theme.muted);detail.setPadding(0,dp(12),0,dp(14));
        detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(detail,new LinearLayout.LayoutParams(-1,-2));
        buttons=new LinearLayout(this);buttons.setOrientation(LinearLayout.VERTICAL);
        content.addView(buttons);
        addButton("Close",this::finish);
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        setContentView(scroll);
    }
    private void showFile(IncomingFile.Verified file){
        verified=file;
        title.setText(file.name);buttons.removeAllViews();
        if(file.path!=null)detail.setText(R.string.ui_anything_verified_the_exact_file_in_shared_storage);
        else detail.setText(R.string.ui_the_other_app_didn_t_reveal_a_verifiable_location_search);
        if(file.path!=null)addButton("Locate in Anything",()->navigate(file,true));
        if(file.canPreview())addButton("Preview read-only",()->preview(file));
        else detail.append("\n\nNo read-only preview is available for this file.");
        if(file.path==null)addButton("Search by name",()->navigate(file,false));
        addButton("Close",this::finish);
    }
    private void preview(IncomingFile.Verified file){
        if(future!=null)return;
        detail.setText(R.string.ui_preparing_the_requested_read_only_preview);
        CancellationSignal workerSignal=new CancellationSignal();
        android.content.Context app=getApplicationContext();
        run(workerSignal,()->file.openPreview(app,workerSignal),uri->{
            try{showFile(file);startActivity(FileViewerActivity.intent(this,uri,file.name,null,file.size));}
            catch(RuntimeException unavailable){
                ArchivePreviewSources.release(uri);showFile(file);detail.append("\n\nCould not open the preview.");
            }
        });
    }
    private void navigate(IncomingFile.Verified file,boolean locate){
        if(future!=null)return;
        startActivity(IncomingFile.route(this,file,locate));
        finish();
    }
    private void addButton(String label,Runnable callback){
        Button button=new Button(this);button.setAllCaps(false);button.setText(label);button.setMinHeight(dp(48));
        button.setOnClickListener(view->callback.run());
        buttons.addView(button,new LinearLayout.LayoutParams(-1,-2));
    }
    private <T> void run(CancellationSignal workerSignal,Callable<T> action,Consumer<T> receive){
        int request=++serial;signal=workerSignal;
        try{
            future=WORK.submit(()->{
                T result=null;String error=null;
                try{result=action.call();}
                catch(Exception unable){
                    error="The other app didn’t provide a usable file. Save or download it, then open it in Anything.";
                }
                T obtained=result;String failure=error;
                if(!main.post(()->{
                    if(closed||request!=serial||isFinishing()){release(obtained);return;}
                    stopTimeout();future=null;signal=null;
                    if(obtained==null){failed(failure);return;}
                    receive.accept(obtained);
                }))release(obtained);
            });
            deadline=()->{
                if(closed||request!=serial||future==null)return;
                cancelWork();failed("The other app didn’t respond in time. Open a local copy in Anything instead.");
            };
            main.postDelayed(deadline,8000);
        }catch(java.util.concurrent.RejectedExecutionException busy){
            signal=null;failed("Another file is being checked. Try again in a moment.");
        }
    }
    private void failed(String reason){
        if(verified!=null){showFile(verified);detail.append("\n\n"+reason);}
        else detail.setText(reason);
    }
    private void stopTimeout(){if(deadline!=null){main.removeCallbacks(deadline);deadline=null;}}
    private void cancelWork(){
        ++serial;stopTimeout();
        if(signal!=null){signal.cancel();signal=null;}
        if(future!=null){future.cancel(true);future=null;}
    }
    private static void release(Object obtained){
        if(obtained instanceof IncomingFile.Verified)((IncomingFile.Verified)obtained).close();
        if(obtained instanceof Uri)ArchivePreviewSources.release((Uri)obtained);
    }
    @Override protected void onDestroy(){
        closed=true;cancelWork();release(verified);verified=null;
        super.onDestroy();
    }
    private int dp(int pixels){return Math.round(pixels*getResources().getDisplayMetrics().density);}
}
