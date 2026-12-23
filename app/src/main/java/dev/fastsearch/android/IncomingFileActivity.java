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
    private boolean closed,straight,opened;
    @Override public void onCreate(Bundle state){
        theme=UiTheme.apply(this);
        super.onCreate(state);
        Intent words=getIntent();
        if(Intent.ACTION_SEND.equals(words.getAction())&&!words.hasExtra(Intent.EXTRA_STREAM)&&words.getCharSequenceExtra(Intent.EXTRA_TEXT)!=null){
            // Words, not a file.
            startActivity(ShareTextActivity.intent(this,words.getCharSequenceExtra(Intent.EXTRA_TEXT).toString()).putExtra(Intent.EXTRA_SUBJECT,words.getStringExtra(Intent.EXTRA_SUBJECT)));
            finish();return;
        }
        theme.bars(this);
        build();
        detail.setText(R.string.ui_checking_the_file_s_read_access);
        CancellationSignal workerSignal=new CancellationSignal();
        Intent incoming=getIntent();
        android.content.Context app=getApplicationContext();
        run(workerSignal,()->IncomingFile.verify(app,incoming,workerSignal),file->{
            showFile(file);
            if(state==null&&file.name.toLowerCase(java.util.Locale.ROOT).endsWith(".ics")){invitation(incoming);return;}
            // "Open" means open. The choices stay for files that were shared and for what cannot be shown.
            if(state==null&&Intent.ACTION_VIEW.equals(incoming.getAction()))open(file);
        });
    }
    /** An invitation file is a meeting to save, not a text to read. */
    private void invitation(Intent incoming){
        Uri at=Intent.ACTION_SEND.equals(incoming.getAction())?incoming.getParcelableExtra(Intent.EXTRA_STREAM):incoming.getData();
        if(at==null)return;
        CancellationSignal workerSignal=new CancellationSignal();
        run(workerSignal,()->{
            try(java.io.InputStream input=getContentResolver().openInputStream(at)){
                java.io.ByteArrayOutputStream data=new java.io.ByteArrayOutputStream();byte[] part=new byte[8192];
                for(int read;input!=null&&data.size()<200_000&&(read=input.read(part))>0;)data.write(part,0,read);
                return data.toString("UTF-8");
            }
        },text->{
            if(!text.trim().startsWith("BEGIN:VCALENDAR"))return;
            startActivity(ShareTextActivity.intent(this,text.trim()));finish();
        });
    }
    private void open(IncomingFile.Verified file){
        if(file.path==null){if(file.canPreview()){straight=true;preview(file);}return;}
        dev.fastsearch.core.FileEntry entry=new dev.fastsearch.core.FileEntry(file.path,false,file.size,new java.io.File(file.path).lastModified());
        PreviewSession session=PreviewSession.create(java.util.Collections.singletonList(entry),entry.path(),false);
        try{startActivity(FileViewerActivity.intent(this,null,entry.name,entry.path(),entry.size).putExtra(PreviewSession.EXTRA,session.id));straight=opened=true;}
        catch(RuntimeException unavailable){PreviewSession.release(session.id);}
    }
    /** Back from the viewer leads back to the app that asked. */
    @Override protected void onRestart(){super.onRestart();if(straight&&opened)finish();}
    private void build(){
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);scroll.setBackgroundColor(theme.chrome);
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER_VERTICAL);content.setPadding(dp(23),dp(24),dp(23),dp(24));
        title=new TextView(this);title.setTypeface(getResources().getFont(R.font.inter_semibold));title.setText(R.string.browser_transfer_ui_open_anything);title.setTextSize(24);title.setTextColor(theme.ink);
        title.setMaxLines(3);title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        content.addView(title,new LinearLayout.LayoutParams(-1,-2));
        detail=new TextView(this);detail.setTypeface(getResources().getFont(R.font.inter));detail.setTextSize(15);detail.setTextColor(theme.muted);detail.setPadding(0,dp(12),0,dp(14));
        detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(detail,new LinearLayout.LayoutParams(-1,-2));
        buttons=new LinearLayout(this);buttons.setOrientation(LinearLayout.VERTICAL);
        content.addView(buttons);
        addButton(IncomingFileActivity.this.getString(R.string.incoming_file_ui_close),this::finish);
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        setContentView(scroll);
    }
    private void showFile(IncomingFile.Verified file){
        verified=file;
        title.setText(file.name);buttons.removeAllViews();
        if(file.path!=null)detail.setText(R.string.ui_anything_verified_the_exact_file_in_shared_storage);
        else detail.setText(R.string.ui_the_other_app_didn_t_reveal_a_verifiable_location_search);
        if(file.path!=null)addButton(IncomingFileActivity.this.getString(R.string.incoming_file_ui_locate_in_anything),()->navigate(file,true));
        if(file.canPreview())addButton(IncomingFileActivity.this.getString(R.string.incoming_file_ui_preview_read_only),()->preview(file));
        else detail.append(IncomingFileActivity.this.getString(R.string.incoming_file_activity_detail_n_n_no_read_only_preview_is_available_for_this));
        if(file.path==null)addButton(IncomingFileActivity.this.getString(R.string.incoming_file_ui_search_by_name),()->navigate(file,false));
        addButton(IncomingFileActivity.this.getString(R.string.incoming_file_ui_close),this::finish);
    }
    private void preview(IncomingFile.Verified file){
        if(future!=null)return;
        detail.setText(R.string.ui_preparing_the_requested_read_only_preview);
        CancellationSignal workerSignal=new CancellationSignal();
        android.content.Context app=getApplicationContext();
        run(workerSignal,()->file.openPreview(app,workerSignal),uri->{
            try{showFile(file);startActivity(FileViewerActivity.intent(this,uri,file.name,null,file.size));opened=true;}
            catch(RuntimeException unavailable){
                ArchivePreviewSources.release(uri);showFile(file);detail.append(IncomingFileActivity.this.getString(R.string.incoming_file_activity_detail_n_n_could_not_open_the_preview));
            }
        });
    }
    private void navigate(IncomingFile.Verified file,boolean locate){
        if(future!=null)return;
        startActivity(IncomingFile.route(this,file,locate));
        finish();
    }
    private void addButton(String label,Runnable callback){
        ToolScreenStyle style=new ToolScreenStyle(this,theme);
        String close=getString(R.string.incoming_file_ui_close);
        int icon=label.equals(close)?R.drawable.ic_close:label.equals(getString(R.string.incoming_file_ui_locate_in_anything))?R.drawable.ic_folder
                :label.equals(getString(R.string.incoming_file_ui_search_by_name))?R.drawable.ic_search:R.drawable.ic_preview_focus;
        style.add(buttons,style.row(icon,label,null,callback),6);
    }
    private <T> void run(CancellationSignal workerSignal,Callable<T> action,Consumer<T> receive){
        int request=++serial;signal=workerSignal;
        try{
            future=WORK.submit(()->{
                T result=null;String error=null;
                try{result=action.call();}
                catch(Exception unable){
                    error=IncomingFileActivity.this.getString(R.string.incoming_file_activity_detail_the_other_app_didn_t_provide_a_usable_file_save);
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
                cancelWork();failed(IncomingFileActivity.this.getString(R.string.incoming_file_activity_detail_the_other_app_didn_t_respond_in_time_open_a));
            };
            main.postDelayed(deadline,8000);
        }catch(java.util.concurrent.RejectedExecutionException busy){
            signal=null;failed(IncomingFileActivity.this.getString(R.string.incoming_file_activity_detail_another_file_is_being_checked_try_again_in_a_moment));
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
