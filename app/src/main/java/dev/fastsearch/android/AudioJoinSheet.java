package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Thumb-reachable review/save, with an explicit cancellation cutoff before publication. */
final class AudioJoinSheet {
    static final int LABEL=R.string.audio_join_title;
    private final AppSheet sheet;
    private final Context app;
    private final String first,identity;
    private final ExecutorService worker;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final TextView status;
    private final LinearLayout choices;
    private final ProgressBar progress;
    private final Button back,action;
    private Future<?> pending;
    private String second;
    private boolean done;
    private AudioClipJoin.Plan plan;
    private AudioJoinControl export;

    static AppSheet open(Activity activity,ExecutorService worker,String first,String identity){
        AudioJoinSheet edit=new AudioJoinSheet(activity,worker,first,identity);
        edit.sheet.show();edit.scan();
        return edit.sheet;
    }

    private AudioJoinSheet(Activity activity,ExecutorService worker,String first,String identity){
        this.worker=worker;this.first=first;this.identity=identity;app=activity.getApplicationContext();
        sheet=new AppSheet(activity,text(LABEL));
        TextView note=sheet.text(text(R.string.audio_join_intro),14,sheet.theme.ink);
        note.setPadding(0,0,0,sheet.dp(8));sheet.content.addView(note);
        status=sheet.text(text(R.string.audio_join_searching),14,sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        progress=new ProgressBar(activity);
        LinearLayout.LayoutParams spinner=new LinearLayout.LayoutParams(sheet.dp(28),sheet.dp(28));
        spinner.topMargin=sheet.dp(8);sheet.content.addView(progress,spinner);
        choices=new LinearLayout(activity);choices.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(choices);
        back=sheet.action(text(R.string.audio_join_cancel),false,false,null);
        back.setOnClickListener(v->{
            if(export!=null)requestCancel();
            else if(plan!=null)showChoices();
            else sheet.dismiss();
        });
        action=sheet.action(text(R.string.audio_join_review),true,false,null);
        action.setEnabled(false);
        action.setOnClickListener(v->{
            if(done)sheet.dismiss();else if(plan==null)review();else save();
        });
        sheet.setUserCloseAction(()->{if(export!=null)requestCancel();else sheet.dismiss();});
        sheet.setBackNavigation(()->{
            if(export!=null){requestCancel();return true;}
            if(plan!=null&&!done){showChoices();return true;}
            return false;
        });
        sheet.setOnDismissListener(d->{
            if(export!=null)export.cancel();
            else if(pending!=null)pending.cancel(true);
        });
    }
    private String text(int id,Object...args){return app.getString(id,args);}
    private static String label(String path){return ZipDirectory.safeLabel(new File(path).getName());}
    private void scan(){
        submit(()->{
            try{
                java.util.List<String> siblings=AudioClipJoin.siblings(first);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    progress.setVisibility(View.GONE);
                    if(siblings.isEmpty()){status.setText(text(R.string.audio_join_empty));return;}
                    status.setText(text(R.string.audio_join_choose));
                    for(String path:siblings)addChoice(path);
                });
            }catch(Exception error){failure(error,text(R.string.audio_join_folder_error));}
        });
    }
    private void addChoice(String path){
        Button row=new Button(sheet.getContext(),null,android.R.attr.borderlessButtonStyle);
        row.setText(label(path));row.setTextColor(sheet.theme.ink);row.setAllCaps(false);
        row.setSingleLine();row.setEllipsize(TextUtils.TruncateAt.MIDDLE);row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        row.setMinHeight(sheet.dp(48));row.setMinimumHeight(sheet.dp(48));
        row.setOnClickListener(v->{
            second=path;
            for(int i=0;i<choices.getChildCount();i++){
                View item=choices.getChildAt(i);item.setSelected(item==row);
                item.setBackground(AppSheet.shape(item==row?sheet.theme.selected:sheet.theme.chrome,sheet.dp(10)));
            }
            action.setEnabled(true);status.setText(text(R.string.audio_join_selected,label(second)));
        });
        choices.addView(row,new LinearLayout.LayoutParams(-1,-2));
    }
    private void showChoices(){
        plan=null;choices.setVisibility(View.VISIBLE);
        action.setText(text(R.string.audio_join_review));back.setText(text(R.string.audio_join_cancel));status.setText(text(R.string.audio_join_choose));
    }
    private void review(){
        final String chosen=second;
        if(chosen==null)return;
        busy(true);status.setText(text(R.string.audio_join_checking));
        submit(()->{
            try{
                AudioClipJoin.Plan result=AudioClipJoin.prepare(first,identity,chosen);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    plan=result;busy(false);choices.setVisibility(View.GONE);
                    status.setText(text(R.string.audio_join_order,label(first),label(chosen),MediaEditSheet.time(result.duration())));
                    back.setText(text(R.string.audio_join_change));action.setText(text(R.string.audio_join_save));
                });
            }catch(Exception error){failure(error,text(R.string.audio_join_verify_error));}
        });
    }
    private void save(){
        final AudioClipJoin.Plan selected=plan;
        if(selected==null||export!=null)return;
        final AudioJoinControl control=export=new AudioJoinControl();
        busy(true);back.setText(text(R.string.audio_join_cancel));
        sheet.setCancelable(false);sheet.setCanceledOnTouchOutside(false);
        status.setText(text(R.string.audio_join_copying));
        submit(()->{
            try{
                String output=MediaLosslessTrim.exportAudioJoin(app,selected,control);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    export=null;done=true;busy(false);
                    sheet.setCancelable(true);sheet.setCanceledOnTouchOutside(true);
                    status.setText(text(R.string.audio_join_saved,label(output)));
                    back.setVisibility(View.GONE);action.setText(text(R.string.audio_join_done));
                });
                try{FileIndex.get(app).reconcilePaths(Collections.singletonList(output));}catch(RuntimeException ignored){}
            }catch(Exception error){
                failure(error,control.wasCanceled()?text(R.string.audio_join_canceled):text(R.string.audio_join_save_error));
            }
        });
    }
    private void requestCancel(){
        if(export==null)return;
        status.setText(export.cancel()?text(R.string.audio_join_canceling):text(R.string.audio_join_finishing));
        back.setEnabled(false);
    }
    private void busy(boolean value){
        progress.setVisibility(value?View.VISIBLE:View.GONE);
        action.setEnabled(!value&&second!=null);
        for(int i=0;i<choices.getChildCount();i++)choices.getChildAt(i).setEnabled(!value);
        back.setEnabled(true);
    }
    private void failMessage(String message){
        if(!sheet.isShowing())return;
        boolean canceled=export!=null&&export.wasCanceled();
        export=null;busy(false);sheet.setCancelable(true);sheet.setCanceledOnTouchOutside(true);
        back.setText(plan==null?text(R.string.audio_join_cancel):text(R.string.audio_join_change));
        status.setText(canceled?text(R.string.audio_join_canceled):message);
    }
    private void failure(Exception error,String fallback){
        String message=error instanceof IOException?FailureText.display(AudioJoinSheet.this.app, error.getMessage()):null;
        if(error instanceof AudioJoinRules.Failure){
            switch(((AudioJoinRules.Failure)error).kind){
                case MISMATCH:message=text(R.string.audio_join_mismatch);break;
                case PACKET_COUNT:message=text(R.string.audio_join_packet_count);break;
                case TIMING:message=text(R.string.audio_join_timing);break;
                case UNVERIFIED:message=text(R.string.audio_join_unverified);break;
                case CANCELED:message=text(R.string.audio_join_canceled);break;
            }
        }
        final String resolved=message==null?fallback:message;
        main.post(()->failMessage(resolved));
    }
    private void submit(Runnable job){
        try{pending=worker.submit(job);}
        catch(RejectedExecutionException ignored){failMessage(text(R.string.audio_join_busy));}
    }
}
