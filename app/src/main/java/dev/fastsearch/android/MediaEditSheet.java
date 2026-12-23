package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/** Two-step lossless export: choose a range, then review the exact sample boundaries. */
final class MediaEditSheet {
    static final String LABEL="Trim or split";
    private final AppSheet sheet;
    private final ExecutorService worker;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Context app;
    private final TextView status;
    private final ProgressBar spinner;
    private final long playbackUs;
    private final String path,identity;
    static final String AUDIO_COPY_LABEL="Extract audio";
    private Button primary;
    private EditText start,end;
    private TextView startLabel,endLabel;
    private Switch split;
    private LinearLayout fields;
    private MediaLosslessTrim.Source source;
    private MediaLosslessTrim.Plan plan;
    private Future<?> pending;

    static AppSheet open(Activity activity,ExecutorService worker,String path,String identity,int playbackMs) {
        MediaEditSheet editor=new MediaEditSheet(activity,worker,path,identity,playbackMs,false);
        editor.sheet.show();editor.load();return editor.sheet;
    }
    static AppSheet openAudioCopy(Activity activity,ExecutorService worker,String path,String identity){
        MediaEditSheet editor=new MediaEditSheet(activity,worker,path,identity,0,true);
        editor.sheet.show();editor.loadAudioCopy();return editor.sheet;
    }
    private MediaEditSheet(Activity activity,ExecutorService worker,String path,String identity,int playbackMs,boolean audioOnly){
        this.worker=worker;this.path=path;this.identity=identity;this.app=activity.getApplicationContext();
        playbackUs=Math.max(0L,playbackMs*1000L);
        sheet=new AppSheet(activity,audioOnly?AUDIO_COPY_LABEL:LABEL);
        TextView intro=sheet.text(audioOnly?activity.getString(R.string.media_edit_sheet_save_a_new_m4_a_with_just_the):activity.getString(R.string.media_edit_sheet_keep_the_original_new_clips_are_saved_beside),14,sheet.theme.ink);
        intro.setPadding(0,0,0,sheet.dp(12));sheet.content.addView(intro);
        status=sheet.text(activity.getString(R.string.media_edit_sheet_checking_the_media_tracks),14,sheet.theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        spinner=new Controls.Busy(activity);
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(sheet.dp(26),sheet.dp(26));
        size.topMargin=sheet.dp(8);sheet.content.addView(spinner,size);
        sheet.action(activity.getString(R.string.media_edit_sheet_cancel),false,false,null);
        primary=sheet.action(audioOnly?activity.getString(R.string.media_edit_sheet_save_m4_a_copy):activity.getString(R.string.media_edit_sheet_review_cut),true,false,null);primary.setOnClickListener(v->{if(plan==null)review();else save();});
        primary.setEnabled(false);
        sheet.setOnDismissListener(d->{if(pending!=null)pending.cancel(true);});
    }
    private void loadAudioCopy(){
        submit(()->{
            try{
                MediaLosslessTrim.Plan ready=MediaLosslessTrim.audioCopy(path,identity);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    plan=ready;
                    setBusy(false);
                    status.setText(sheet.getContext().getString(R.string.polish_media_audio_copy,
                            time(ready.source.duration)));
                });
            }catch(Exception failure){showFailure(failure,MediaEditSheet.this.app.getString(R.string.media_edit_sheet_ui_this_video_s_audio_could_not_be_inspected));}
        });
    }
    private void load(){
        submit(()->{
            try{
                MediaLosslessTrim.Source ready=MediaLosslessTrim.inspect(path,identity);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    setBusy(false);source=ready;
                    status.setText(sheet.getContext().getString(source.video?R.string.polish_media_video_cuts
                            :R.string.polish_media_audio_cuts,time(source.duration)));
                    fields=new LinearLayout(sheet.getContext());fields.setOrientation(LinearLayout.VERTICAL);sheet.content.addView(fields);
                    split=new Controls.Toggle(sheet.getContext());split.setText(R.string.ui_split_into_two_files);split.setMinHeight(sheet.dp(48));
                    fields.addView(split);
                    startLabel=label(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_start));start=timeField(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_detail_start),0);
                    endLabel=label(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_end));end=timeField(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_detail_end),source.duration);
                    split.setOnCheckedChangeListener((v,enabled)->{
                        startLabel.setText(enabled?MediaEditSheet.this.app.getString(R.string.media_edit_sheet_split_at):MediaEditSheet.this.app.getString(R.string.media_edit_sheet_start));
                        start.setHint(enabled?MediaEditSheet.this.app.getString(R.string.media_edit_sheet_split_at):MediaEditSheet.this.app.getString(R.string.media_edit_sheet_start));
                        start.setContentDescription(enabled?MediaEditSheet.this.app.getString(R.string.media_edit_sheet_split_at):MediaEditSheet.this.app.getString(R.string.media_edit_sheet_start));
                        endLabel.setVisibility(enabled?View.GONE:View.VISIBLE);
                        end.setVisibility(enabled?View.GONE:View.VISIBLE);
                        start.setText(time(enabled&&playbackUs>0&&playbackUs<source.duration?playbackUs:enabled?source.duration/2:0));
                    });
                    primary.setEnabled(true);
                });
            }catch(Exception failure){showFailure(failure,MediaEditSheet.this.app.getString(R.string.media_edit_sheet_ui_this_media_file_could_not_be_inspected));}
        });
    }
    private TextView label(String value){
        TextView label=sheet.text(value,13,sheet.theme.muted);
        label.setPadding(0,sheet.dp(5),0,0);
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        fields.addView(label);
        return label;
    }
    private EditText timeField(String label,long us){
        EditText field=new Controls.Field(sheet.getContext());field.setSingleLine(true);field.setMinHeight(sheet.dp(48));
        field.setTextColor(sheet.theme.ink);field.setHintTextColor(sheet.theme.muted);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setHint(label);field.setContentDescription(label);field.setText(time(us));
        fields.addView(field);return field;
    }
    private void review(){
        if(source==null)return;
        boolean splitNow=split.isChecked();long a,b;
        try{a=parse(start.getText().toString());b=splitNow?source.duration:parse(end.getText().toString());}
        catch(IllegalArgumentException invalid){status.setText(R.string.ui_use_seconds_or_minutes_seconds_for_example_1_23_500);return;}
        setBusy(true);setFieldsEnabled(false);status.setText(R.string.ui_finding_a_safe_cut);
        submit(()->{
            try{
                MediaLosslessTrim.Plan ready=MediaLosslessTrim.plan(source,a,b,splitNow);
                main.post(()->{
                    if(!sheet.isShowing())return;
                    setBusy(false);plan=ready;fields.setVisibility(View.GONE);
                    status.setText(ready.split?sheet.getContext().getString(R.string.polish_media_split_review,
                            time(ready.bounds[0]),time(ready.bounds[1]),time(ready.bounds[2]))
                            :sheet.getContext().getString(R.string.polish_media_trim_review,time(ready.bounds[0]),
                                    time(ready.bounds[1])));
                    Button back=sheet.action(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_adjust),false,false,null);
                    back.setOnClickListener(v->{sheet.actions.removeView(back);fields.setVisibility(View.VISIBLE);setFieldsEnabled(true);
                        plan=null;primary.setText(R.string.ui_review_cut);status.setText(R.string.ui_edit_the_requested_cut_times);});
                    primary.setText(ready.split?MediaEditSheet.this.app.getString(R.string.media_edit_sheet_save_both):MediaEditSheet.this.app.getString(R.string.media_edit_sheet_save_clip));primary.setEnabled(true);
                });
            }catch(Exception failure){showFailure(failure,MediaEditSheet.this.app.getString(R.string.media_edit_sheet_ui_no_compatible_cut_was_found));}
        });
    }
    private void save(){
        MediaLosslessTrim.Plan approved=plan;if(approved==null)return;
        setBusy(true);status.setText(R.string.ui_copying_encoded_samples);
        for(int i=0;i<sheet.actions.getChildCount();i++){
            View item=sheet.actions.getChildAt(i);if(item!=primary&&i>0)item.setEnabled(false);
        }
        submit(()->{
            List<String> outputs=new ArrayList<>();String problem=null;
            try{outputs=MediaLosslessTrim.export(app,approved);}
            catch(MediaLosslessTrim.ExportException partial){outputs=partial.saved;problem=FailureText.display(MediaEditSheet.this.app, partial.getMessage());}
            catch(Exception failure){problem=failure instanceof IOException?FailureText.display(MediaEditSheet.this.app, failure.getMessage()):null;if(problem==null)problem=MediaEditSheet.this.app.getString(R.string.media_edit_sheet_detail_could_not_save_next_to_the_original);}
            if(!outputs.isEmpty())FileIndex.get(app).reconcilePaths(outputs);
            List<String> saved=outputs;String warning=problem;
            main.post(()->{
                if(!sheet.isShowing())return;
                setBusy(false);StringBuilder receipt=new StringBuilder(warning==null?app.getString(R.string.media_lossless_saved):warning);
                for(String path:saved)receipt.append("\n").append(new java.io.File(path).getName());
                status.setText(receipt.toString());
                sheet.actions.removeAllViews();sheet.action(MediaEditSheet.this.app.getString(R.string.media_edit_sheet_done),true,false,null);
            });
        });
    }
    private void setBusy(boolean busy){
        spinner.setVisibility(busy?View.VISIBLE:View.GONE);primary.setEnabled(!busy);
    }
    private void setFieldsEnabled(boolean enabled){
        if(fields!=null)for(int i=0;i<fields.getChildCount();i++)fields.getChildAt(i).setEnabled(enabled);
    }
    private void submit(Runnable work){
        try{pending=worker.submit(work);}
        catch(java.util.concurrent.RejectedExecutionException busy){showFailure(busy,MediaEditSheet.this.app.getString(R.string.media_edit_sheet_ui_file_access_is_busy_try_again));}
    }
    private void showFailure(Exception failure,String fallback){
        String message=failure instanceof IOException?FailureText.display(MediaEditSheet.this.app, failure.getMessage()):fallback;
        main.post(()->{
            if(!sheet.isShowing())return;
            setBusy(false);status.setText(message==null?fallback:message);setFieldsEnabled(true);
            primary.setEnabled(source!=null);
        });
    }
    static String time(long us){
        long seconds=us/1_000_000,fraction=us%1_000_000;
        String lead=String.format(Locale.US,"%d:%02d",seconds/60,seconds%60);
        if(fraction==0)return lead;
        return lead+String.format(Locale.US,".%06d",fraction).replaceFirst("0+$","");
    }
    static long parse(String text){
        String normalized=text.trim();
        if(!normalized.matches("[0-9]{1,5}(?::[0-9]{1,2})?(?:\\.[0-9]{1,6})?"))throw new IllegalArgumentException();
        String[] parts=normalized.split(":",-1);
        java.math.BigDecimal seconds=new java.math.BigDecimal(parts[parts.length-1]);
        if(parts.length==2){
            if(seconds.compareTo(java.math.BigDecimal.valueOf(60))>=0)throw new IllegalArgumentException();
            seconds=seconds.add(java.math.BigDecimal.valueOf(60L*Long.parseLong(parts[0])));
        }
        return seconds.movePointRight(6).longValueExact();
    }
}
