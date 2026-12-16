package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/** Explicitly chooses the second clip, reviews the join and saves into a new file. */
final class MediaAppendSheet {
    static final String LABEL="Append video clip";
    private final AppSheet sheet;
    private final ExecutorService worker;
    private final Context app;
    private final String first,identity;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final LinearLayout choices;
    private final TextView status;
    private final ProgressBar progress;
    private final Button action;
    private MediaClipAppend.Plan plan;
    private String selected;
    private Future<?> pending;
    private boolean saving;

    static AppSheet open(Activity activity,ExecutorService worker,String path,String identity){
        MediaAppendSheet append=new MediaAppendSheet(activity,worker,path,identity);
        append.sheet.show();append.list();return append.sheet;
    }

    private MediaAppendSheet(Activity activity,ExecutorService worker,String path,String identity){
        this.worker=worker;this.first=path;this.identity=identity;this.app=activity.getApplicationContext();
        sheet=new AppSheet(activity,LABEL);
        TextView intro=sheet.text(activity.getString(R.string.media_append_sheet_choose_a_second_clip_from_this_folder_both),14,sheet.theme.ink);
        intro.setPadding(0,0,0,sheet.dp(10));sheet.content.addView(intro);
        status=sheet.text(activity.getString(R.string.media_append_sheet_looking_for_video_clips),14,sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        progress=new ProgressBar(activity);
        sheet.content.addView(progress,new LinearLayout.LayoutParams(sheet.dp(28),sheet.dp(28)));
        choices=new LinearLayout(activity);choices.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(choices);
        sheet.action(activity.getString(R.string.media_append_sheet_cancel),false,false,null);
        action=sheet.action(activity.getString(R.string.media_append_sheet_review_join),true,false,null);
        action.setEnabled(false);action.setOnClickListener(v->{if(plan==null)review();else save();});
        sheet.setOnDismissListener(d->{if(pending!=null&&!saving)pending.cancel(true);});
    }

    private void list(){
        submit(()->{
            try{
                List<String> files=MediaClipAppend.siblings(first);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    progress.setVisibility(View.GONE);
                    if(files.isEmpty()){status.setText(R.string.ui_no_other_mp4_or_m4v_clips_in_this_folder);return;}
                    pick(files);
                });
            }catch(Exception failure){report(failure,MediaAppendSheet.this.app.getString(R.string.media_append_sheet_ui_couldn_t_read_this_video_folder));}
        });
    }

    private void pick(List<String> files){
        status.setText(R.string.ui_both_clips_must_be_matching_h_264_video_without_audio);
        for(String path:files){
            Button row=new Button(sheet.getContext(),null,android.R.attr.borderlessButtonStyle);
            row.setText(ZipDirectory.safeLabel(new File(path).getName()));row.setTextColor(sheet.theme.ink);
            row.setAllCaps(false);row.setSingleLine();row.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            row.setMinHeight(sheet.dp(48));row.setGravity(android.view.Gravity.CENTER_VERTICAL|android.view.Gravity.START);
            row.setOnClickListener(v->{
                selected=path;action.setEnabled(true);
                for(int i=0;i<choices.getChildCount();i++){
                    View item=choices.getChildAt(i);item.setActivated(item==row);
                    item.setBackground(AppSheet.shape(item==row?sheet.theme.selected:sheet.theme.chrome,sheet.dp(10)));
                }
                status.setText(sheet.getContext().getString(R.string.polish_append_second,
                       ZipDirectory.safeLabel(new File(path).getName())));
            });choices.addView(row,new LinearLayout.LayoutParams(-1,sheet.dp(48)));
        }
    }

    private void review(){
        String second=selected;
        if(second==null)return;
        setBusy(true);status.setText(R.string.ui_checking_the_frame_timing_and_encoded_video);
        submit(()->{
            try{
                MediaClipAppend.Plan ready=MediaClipAppend.prepare(first,identity,second);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    setBusy(false);plan=ready;choices.setVisibility(View.GONE);
                    status.setText(sheet.getContext().getString(R.string.polish_append_review,
                           ZipDirectory.safeLabel(new File(first).getName()),ZipDirectory.safeLabel(new File(second).getName()),
                           MediaEditSheet.time(ready.duration())));
                    action.setText(R.string.audio_join_save);
                    Button back=sheet.action(MediaAppendSheet.this.app.getString(R.string.media_append_sheet_change_clip),false,false,null);
                    back.setOnClickListener(v->{
                        sheet.actions.removeView(back);plan=null;choices.setVisibility(View.VISIBLE);
                        action.setText(R.string.audio_join_review);status.setText(R.string.ui_choose_a_different_second_clip);
                    });
                });
            }catch(Exception failure){report(failure,MediaAppendSheet.this.app.getString(R.string.media_append_sheet_ui_couldn_t_verify_this_pair_of_clips_neither));}
        });
    }

    private void save(){
        MediaClipAppend.Plan ready=plan;
        if(ready==null)return;
        saving=true;setBusy(true);sheet.setCancelable(false);sheet.setCanceledOnTouchOutside(false);
        for(int i=0;i<sheet.actions.getChildCount();i++)sheet.actions.getChildAt(i).setEnabled(false);
        status.setText(R.string.ui_copying_and_verifying_the_encoded_frames);
        submit(()->{
            try{
                String output=MediaLosslessTrim.exportAppend(app,ready);
                FileIndex.get(app).reconcilePaths(Collections.singletonList(output));
                main.post(()->{
                    saving=false;
                    if(!sheet.isShowing())return;
                    progress.setVisibility(View.GONE);
                    status.setText(sheet.getContext().getString(R.string.polish_append_saved,
                           ZipDirectory.safeLabel(new File(output).getName())));
                    sheet.actions.removeAllViews();sheet.action(MediaAppendSheet.this.app.getString(R.string.media_append_sheet_done),true,false,null);sheet.setCancelable(true);
                });
            }catch(Exception failure){report(failure,MediaAppendSheet.this.app.getString(R.string.media_append_sheet_ui_couldn_t_save_a_joined_copy_neither_original));}
        });
    }

    private void setBusy(boolean busy){
        progress.setVisibility(busy?View.VISIBLE:View.GONE);
        action.setEnabled(!busy&&selected!=null);
        for(int i=0;i<choices.getChildCount();i++)choices.getChildAt(i).setEnabled(!busy);
    }
    private void report(Exception error,String fallback){
        String message=error instanceof IOException?FailureText.display(MediaAppendSheet.this.app, error.getMessage()):null;
        main.post(()->{
            saving=false;
            if(!sheet.isShowing())return;
            sheet.setCancelable(true);sheet.setCanceledOnTouchOutside(true);
            for(int i=0;i<sheet.actions.getChildCount();i++)sheet.actions.getChildAt(i).setEnabled(true);
            setBusy(false);status.setText(message==null?fallback:message);
        });
    }
    private void submit(Runnable work){
        try{pending=worker.submit(work);}
        catch(java.util.concurrent.RejectedExecutionException busy){report(busy,MediaAppendSheet.this.app.getString(R.string.media_append_sheet_ui_file_access_is_busy_try_again));}
    }
}
