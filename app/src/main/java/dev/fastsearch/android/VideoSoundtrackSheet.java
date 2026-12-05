package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Switch;
import android.widget.SeekBar;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Explicit soundtrack replacement, with cancelable processing and a final save receipt. */
final class VideoSoundtrackSheet {
    static final String LABEL="Add, replace, or mix audio";
    private final AppSheet sheet;
    private final Context app;
    private final ExecutorService worker;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final String video,identity;
    private final TextView status;
    private final LinearLayout options;
    private final Button next;
    private final ProgressBar progress;
    private Button change;
    private LinearLayout mixing;
    private Switch mixMode;
    private SeekBar balance;
    private Future<?> work;
    private String selected;
    private VideoSoundtrack.Plan plan;
    private boolean busy;

    static AppSheet open(Activity owner,ExecutorService worker,String video,String identity){
        VideoSoundtrackSheet flow=new VideoSoundtrackSheet(owner,worker,video,identity);
        flow.sheet.show();flow.list();return flow.sheet;
    }
    private VideoSoundtrackSheet(Activity owner,ExecutorService worker,String video,String identity){
        this.worker=worker;this.video=video;this.identity=identity;
        app=owner.getApplicationContext();sheet=new AppSheet(owner,LABEL);
        TextView intro=sheet.text("Choose an AAC M4A from the same folder. Both originals stay untouched.",14,sheet.theme.ink);
        intro.setPadding(0,0,0,sheet.dp(8));sheet.content.addView(intro);
        status=sheet.text("Looking for audio…",14,sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        progress=new ProgressBar(owner);
        sheet.content.addView(progress,new LinearLayout.LayoutParams(sheet.dp(28),sheet.dp(28)));
        options=new LinearLayout(owner);options.setOrientation(LinearLayout.VERTICAL);sheet.content.addView(options);
        sheet.action("Cancel",false,false,null);
        next=sheet.action("Review soundtrack",true,false,null);
        next.setEnabled(false);
        next.setOnClickListener(v->{if(!busy){if(plan==null)review();else save();}});
        sheet.setOnDismissListener(dialog->{if(work!=null)work.cancel(true);});
    }
    private void list(){
        busy(true);
        start(()->{
            try{
                List<String> found=VideoSoundtrack.siblings(video);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    busy(false);
                    if(found.isEmpty()){status.setText(R.string.ui_no_aac_m4a_files_found_here_move_one_beside_the);return;}
                    status.setText(R.string.ui_choose_an_audio_file_to_add_replace_or_mix_with);
                    for(String path:found)makeOption(path);
                });
            }catch(Exception failure){failure(failure,"Couldn’t read this folder.");}
        });
    }
    private void makeOption(String path){
        Button row=new Button(sheet.getContext(),null,android.R.attr.borderlessButtonStyle);
        row.setText(ZipDirectory.safeLabel(new File(path).getName()));row.setTextColor(sheet.theme.ink);
        row.setAllCaps(false);row.setSingleLine();row.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        row.setOnClickListener(v->{
            if(busy)return;
            selected=path;next.setEnabled(true);
            for(int i=0;i<options.getChildCount();i++){
                View item=options.getChildAt(i);item.setSelected(item==row);
                item.setBackground(AppSheet.shape(item==row?sheet.theme.selected:sheet.theme.chrome,sheet.dp(10)));
            }
            status.setText("Selected: "+ZipDirectory.safeLabel(new File(path).getName()));
        });
        options.addView(row,new LinearLayout.LayoutParams(-1,sheet.dp(48)));
    }
    private void review(){
        String audio=selected;if(audio==null)return;
        busy(true);status.setText(R.string.ui_checking_both_media_tracks);
        start(()->{
            try{
                VideoSoundtrack.Plan prepared=VideoSoundtrack.prepare(video,identity,audio);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    plan=prepared;options.setVisibility(View.GONE);next.setText(R.string.ui_save_mp4_copy);
                    renderReview();
                    mixing=new LinearLayout(sheet.getContext());mixing.setOrientation(LinearLayout.VERTICAL);
                    if(prepared.video.tracks.size()>1){
                        if(VideoSoundtrack.canMix(prepared)){
                            mixMode=new Switch(sheet.getContext());mixMode.setText(R.string.ui_mix_both_audio_tracks);mixMode.setMinHeight(sheet.dp(48));
                            mixing.addView(mixMode);
                            TextView levels=sheet.text("Original 50% · Added 50%",14,sheet.theme.ink);
                            mixing.addView(levels);
                            balance=new SeekBar(sheet.getContext());balance.setMax(100);balance.setProgress(50);
                            balance.setContentDescription("Original soundtrack level in percent");
                            mixing.addView(balance,new LinearLayout.LayoutParams(-1,sheet.dp(48)));
                            balance.setVisibility(View.GONE);levels.setVisibility(View.GONE);
                            balance.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                                public void onProgressChanged(SeekBar bar,int value,boolean user){
                                    levels.setText("Original "+value+"% · Added "+(100-value)+"%");
                                }
                                public void onStartTrackingTouch(SeekBar bar){}
                                public void onStopTrackingTouch(SeekBar bar){}
                            });
                            mixMode.setOnCheckedChangeListener((button,on)->{
                                levels.setVisibility(on?View.VISIBLE:View.GONE);
                                balance.setVisibility(on?View.VISIBLE:View.GONE);renderReview();
                            });
                        }else mixing.addView(sheet.text("Mixing needs matching 44.1 or 48 kHz mono/stereo AAC-LC tracks and a video no longer than 90 seconds.",
                                13,sheet.theme.muted));
                        sheet.content.addView(mixing);
                    }
                    change=sheet.action("Change audio",false,false,null);
                    change.setOnClickListener(v->{
                        if(busy)return;
                        sheet.actions.removeView(change);change=null;plan=null;
                        clearMixControls();
                        options.setVisibility(View.VISIBLE);next.setText(R.string.ui_review_soundtrack);
                        status.setText(R.string.ui_choose_a_different_audio_file);
                    });
                    busy(false);
                });
            }catch(Exception failure){failure(failure,"Couldn’t review the soundtrack. Neither original changed.");}
        });
    }
    private void clearMixControls(){
        if(mixing!=null){sheet.content.removeView(mixing);mixing=null;}
        mixMode=null;balance=null;
    }
    private void renderReview(){
        if(plan==null)return;
        boolean mix=mixMode!=null&&mixMode.isChecked();
        status.setText((mix?"Mixes the current soundtrack with the selected audio."
                :plan.video.tracks.size()>1?"Replaces the original soundtrack.":"Adds an audio track.")
                +"\nAudio: "+ZipDirectory.safeLabel(new File(selected).getName())+" · "+MediaEditSheet.time(plan.audioUs)
                +"\nVideo: "+MediaEditSheet.time(plan.videoUs)
                +(mix?"\n\nBoth tracks start together. Any missing tail is silent. Audio is re-encoded as lossy AAC. Video is not re-encoded."
                     :"\n\nAudio starts with the video. A shorter track leaves the rest silent. No re-encoding."));
    }
    private void save(){
        VideoSoundtrack.Plan prepared=plan;if(prepared==null)return;
        boolean mix=mixMode!=null&&mixMode.isChecked();
        int level=balance==null?50:balance.getProgress();
        busy(true);status.setText(mix?"Preparing both audio tracks…":"Copying and checking the video and audio…");
        start(()->{
            try{
                String result=mix?MediaLosslessTrim.exportSoundtrackMix(app,prepared,level,
                        phase->main.post(()->{if(sheet.isShowing())status.setText(phase);}))
                        :MediaLosslessTrim.exportSoundtrack(app,prepared);
                try{FileIndex.get(app).reconcilePaths(Collections.singletonList(result));}catch(RuntimeException ignored){}
                main.post(()->{
                    if(!sheet.isShowing())return;
                    busy(false);
                    status.setText((mix?"Saved a new MP4 with mixed AAC audio. Original video was not re-encoded."
                            :"Saved a new MP4 copy without re-encoding.")+"\n"+ZipDirectory.safeLabel(new File(result).getName()));
                    clearMixControls();
                    sheet.actions.removeAllViews();sheet.action("Done",true,false,null);
                });
            }catch(Exception failure){failure(failure,"Couldn’t save the MP4 copy. Neither original was replaced.");}
        });
    }
    private void busy(boolean ongoing){
        busy=ongoing;next.setEnabled(!ongoing&&selected!=null);
        progress.setVisibility(ongoing?View.VISIBLE:View.GONE);
        if(change!=null)change.setEnabled(!ongoing);
        if(mixMode!=null)mixMode.setEnabled(!ongoing);
        if(balance!=null)balance.setEnabled(!ongoing);
        for(int i=0;i<options.getChildCount();i++)options.getChildAt(i).setEnabled(!ongoing);
    }
    private void failure(Exception error,String fallback){
        String why=error instanceof IOException?error.getMessage():null;
        main.post(()->{if(sheet.isShowing()){busy(false);status.setText(why==null?fallback:why);}});
    }
    private void start(Runnable job){
        try{work=worker.submit(job);}catch(RejectedExecutionException busy){failure(busy,"File access is busy. Try again.");}
    }
}
