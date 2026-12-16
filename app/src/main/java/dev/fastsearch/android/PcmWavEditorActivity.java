package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Isolated WAV editing. No decoder, transcoder, or source writes. */
public final class PcmWavEditorActivity extends Activity {
    private static final int PICK_WAV=66, SAVE_WAV=67;
    private static final int TRIM=0, SPLIT=1, MERGE=2, MIX=3;
    private static final String AUTHORITY=BuildConfig.APPLICATION_ID+".files";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final CancellationSignal cancel=new CancellationSignal();
    private Future<?> active;
    private File workspace,staged;
    private PcmWavDocuments.Source first,second;
    private Button[] tabs;
    private Button primary,secondary,choose,convert;
    private TextView status,description;
    private LinearLayout options;
    private EditText start,end;
    private android.widget.SeekBar balance;
    private android.widget.ProgressBar working;
    private int firstPercent=50;
    private UiTheme theme;
    private String name;
    private int mode;
    private boolean busy,closed;

    static boolean supports(Uri source,String name){
        return PcmWavDocuments.wavName(name)&&(source==null||("content".equals(source.getScheme())
                &&AUTHORITY.equals(source.getAuthority())&&!ArchivePreviewSources.matches(source)
                &&source.getPathSegments().size()==2));
    }
    static Intent request(Context context,Uri source,String name,String path,boolean root,String identity){
        return new Intent(context,PcmWavEditorActivity.class).setData(source)
                .putExtra("name",name).putExtra("path",path).putExtra("root",root).putExtra("identity",identity);
    }

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);
        Intent launch=getIntent();name=launch.getStringExtra("name");
        String identity=launch.getStringExtra("identity");
        if(identity==null||!supports(launch.getData(),name)){finish();return;}
        build();
        Context app=getApplicationContext();
        runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_checking_pcm_wav),()->{
            workspace=Files.createTempDirectory(app.getCacheDir().toPath(),"wav-edit-").toFile();
            PcmWavDocuments.Source loaded=PcmWavDocuments.primary(app,launch.getData(),
                    launch.getStringExtra("path"),launch.getBooleanExtra("root",false),
                    name,identity,workspace,cancel);
            return ()->{first=loaded;render();status.setText(R.string.ui_ready_the_original_is_read_only);};
        });
    }

    private void build(){
        theme.bars(this);
        LinearLayout base=column();base.setBackgroundColor(theme.surface);
        base.setOnApplyWindowInsetsListener((view,insets)->{
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        setContentView(base);
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(theme.chrome);
        Button back=button(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_back_to_preview),v->finish());
        header.addView(back,new LinearLayout.LayoutParams(-2,dp(48)));
        TextView title=text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_wav_editor),18,theme.ink);
        title.setGravity(Gravity.CENTER);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        header.addView(title,new LinearLayout.LayoutParams(0,dp(48),1));base.addView(header);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);
        LinearLayout body=column();body.setPadding(dp(18),dp(16),dp(18),dp(16));
        TextView filename=text(name,17,theme.ink);
        filename.setMaxLines(2);filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);body.addView(filename);
        description=text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_reads_plain_pcm_wav_8_or_16_bit),13,theme.muted);
        description.setPadding(0,dp(4),0,dp(10));body.addView(description);
        TextView note=text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_cuts_snap_to_the_nearest_sample_frame_trim),13,theme.muted);
        note.setPadding(0,0,0,dp(14));body.addView(note);
        tabs=new Button[4];
        LinearLayout modes=new LinearLayout(this);
        String[] names={PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_activity_detail_trim),PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_activity_detail_split),PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_activity_detail_merge),PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_activity_detail_mix)};
        for(int i=0;i<tabs.length;i++){
            final int choice=i;
            tabs[i]=button(names[i],v->{mode=choice;render();});
            modes.addView(tabs[i],new LinearLayout.LayoutParams(0,dp(48),1));
        }
        body.addView(modes);
        convert=button(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_convert_to_aac_m4_a),v->confirmConversion());
        body.addView(convert,new LinearLayout.LayoutParams(-1,dp(48)));
        options=column();options.setPadding(0,dp(12),0,0);body.addView(options);
        status=text("",13,theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setPadding(dp(18),dp(8),dp(18),dp(8));status.setBackgroundColor(theme.chrome);
        working=new android.widget.ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        working.setIndeterminate(true);working.setVisibility(View.GONE);
        scroll.addView(body);base.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));base.addView(working);base.addView(status);
        base.setFocusableInTouchMode(true);base.requestFocus();updateControls();
    }

    private void render(){
        options.removeAllViews();primary=secondary=choose=null;start=end=null;balance=null;
        if(first==null){updateControls();return;}
        description.setText(getString(R.string.polish_pcm_details,PcmWavEditorPlan.end(first.layout),
                first.layout.rate,first.layout.bits,getString(first.layout.channels==1
                       ?R.string.polish_pcm_mono:R.string.polish_pcm_stereo)));
        if(mode==TRIM){
            start=timeInput("Start (seconds)","0");end=timeInput("End (seconds)",PcmWavEditorPlan.end(first.layout));
            primary=option(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_trimmed_copy),v->prepare(0));
        }else if(mode==SPLIT){
            start=timeInput(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_activity_detail_split_at_seconds),PcmWavEditorPlan.midpoint(first.layout));
            options.addView(text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_each_part_separately_both_copies_use_the),13,theme.muted));
            primary=option(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_first_part),v->prepare(0));secondary=option(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_second_part),v->prepare(1));
        }else{
            options.addView(text("1. "+first.name,15,theme.ink));
            boolean match=second!=null&&first.layout.compatible(second.layout);
            options.addView(text(second==null?(mode==MIX?PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_2_choose_the_wav_to_layer):PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_2_choose_the_wav_to_append)):match?"2. "+second.name
                    :PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_the_second_wav_must_match_the_first_file),14,theme.muted));
            choose=option(second==null?PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_choose_second_wav):PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_change_second_wav),v->pickSecond());
            if(mode==MIX){
                options.addView(text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_both_tracks_start_together_the_shorter_one_falls),13,theme.muted));
                TextView weights=text(balanceLabel(),14,theme.ink);options.addView(weights);
                balance=new android.widget.SeekBar(this);balance.setMax(100);balance.setProgress(firstPercent);
                balance.setContentDescription(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_first_wav_level_in_percent));
                balance.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener(){
                    @Override public void onProgressChanged(android.widget.SeekBar bar,int progress,boolean fromUser){
                        firstPercent=progress;weights.setText(balanceLabel());
                    }
                    @Override public void onStartTrackingTouch(android.widget.SeekBar bar){}
                    @Override public void onStopTrackingTouch(android.widget.SeekBar bar){}
                });
                options.addView(balance,new LinearLayout.LayoutParams(-1,dp(48)));
                primary=option(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_mixed_copy),v->prepare(0));
            }else primary=option(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_save_merged_copy),v->prepare(0));
        }
        updateControls();
    }

    private String balanceLabel(){return "First "+firstPercent+"% · Second "+(100-firstPercent)+"%";}

    private EditText timeInput(String label,String value){
        TextView heading=text(label,13,theme.ink);options.addView(heading);
        EditText field=new EditText(this);field.setContentDescription(label);field.setTextColor(theme.ink);
        field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
        field.setKeyListener(android.text.method.DigitsKeyListener.getInstance(java.util.Locale.US,false,true));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(14)});
        field.setSingleLine();field.setText(value);
        options.addView(field,new LinearLayout.LayoutParams(-1,dp(48)));return field;
    }
    private Button option(String label,View.OnClickListener click){
        Button view=button(label,click);options.addView(view,new LinearLayout.LayoutParams(-1,dp(48)));return view;
    }
    private void updateControls(){
        if(tabs!=null)for(int i=0;i<tabs.length;i++){
            tabs[i].setEnabled(first!=null&&!busy);
            tabs[i].setSelected(mode==i);
            tabs[i].setBackground(AppSheet.shape(mode==i?theme.selected:theme.surface,dp(12)));
        }
        if(start!=null)start.setEnabled(!busy);
        if(end!=null)end.setEnabled(!busy);
        if(balance!=null)balance.setEnabled(!busy);
        if(convert!=null)convert.setEnabled(!busy&&first!=null);
        if(working!=null)working.setVisibility(busy?View.VISIBLE:View.GONE);
        if(primary!=null)primary.setEnabled(!busy&&(mode!=MERGE&&mode!=MIX||second!=null&&first.layout.compatible(second.layout)));
        if(secondary!=null)secondary.setEnabled(!busy);if(choose!=null)choose.setEnabled(!busy);
    }

    private void confirmConversion(){
        if(busy||first==null)return;
        if(!PcmAacEncoder.supports(first.layout)){
            status.setText(R.string.ui_aac_needs_44_1_or_48_khz_8_or_16);
            return;
        }
        AppSheet disclosure=new AppSheet(this,PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_convert_to_aac_m4_a));
        disclosure.content.addView(disclosure.text(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_aac_is_compressed_and_lossy_use_it_for),
                14,disclosure.theme.ink));
        disclosure.action(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_cancel),false,false,null);
        disclosure.action(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_prepare_m4_a_copy),true,false,this::convertToAac);
        disclosure.show();
    }
    private void convertToAac(){
        if(busy||first==null)return;
        PcmWavDocuments.Source source=first;
        Intent destination=SmaliDocumentExport.localPicker(this,name.substring(0,name.length()-4)+".m4a","audio/mp4");
        if(destination==null){status.setText(R.string.ui_the_local_files_picker_is_not_available);return;}
        runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_converting_and_verifying_aac),()->{
            staged=PcmAacEncoder.encode(source.file,workspace);
            return ()->picker(destination,SAVE_WAV);
        });
    }

    private void pickSecond(){
        if(busy)return;
        Intent picker=PcmWavDocuments.inputPicker(this);
        if(picker==null){status.setText(R.string.ui_the_local_files_picker_is_not_available);return;}
        picker(picker,PICK_WAV);
    }

    private void prepare(int part){
        if(busy||first==null)return;
        String time=start==null?null:start.getText().toString(),until=end==null?null:end.getText().toString();
        int selectedMode=mode,gain=firstPercent;
        PcmWavDocuments.Source a=first,b=second;
        String suffix=selectedMode==MIX?"mixed":selectedMode==MERGE?"merged":selectedMode==TRIM?"trimmed":"part "+(part+1);
        Intent picker=SmaliDocumentExport.localPicker(this,name.substring(0,name.length()-4)+" - "+suffix+".wav");
        if(picker==null){status.setText(R.string.ui_the_local_files_picker_is_not_available);return;}
        runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_preparing_and_checking_the_new_wav),()->{
            if(selectedMode==MIX){
                if(b==null||!a.layout.compatible(b.layout))throw new IOException("Choose a second WAV with the same audio settings.");
                staged=PcmWavStage.mix(a.file,b.file,gain,workspace);
            }else if(selectedMode==MERGE){
                if(b==null||!a.layout.compatible(b.layout))throw new IOException("Choose a second WAV with the same audio settings.");
                staged=PcmWavStage.stage(Arrays.asList(new PcmWavStage.Slice(a.file,0,a.layout.frames()),
                        new PcmWavStage.Slice(b.file,0,b.layout.frames())),workspace);
            }else{
                long cut=PcmWavEditorPlan.frame(time,a.layout),from,to;
                if(selectedMode==TRIM){from=cut;to=PcmWavEditorPlan.frame(until,a.layout);}
                else{
                    if(cut==0||cut==a.layout.frames())throw new IOException("Choose a split point with audio on both sides.");
                    from=part==0?0:cut;to=part==0?cut:a.layout.frames();
                }
                staged=PcmWavStage.stage(Collections.singletonList(new PcmWavStage.Slice(a.file,from,to)),workspace);
            }
            return ()->picker(picker,SAVE_WAV);
        });
    }

    private void picker(Intent intent,int request){
        busy=true;updateControls();status.setText(request==PICK_WAV?PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_choose_an_existing_local_wav):PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_choose_a_location_for_the_audio_copy));
        try{startActivityForResult(intent,request);}
        catch(RuntimeException unavailable){
            if(request==SAVE_WAV)discardStage();
            busy=false;updateControls();status.setText(R.string.ui_the_local_files_picker_could_not_open);
        }
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if((request!=PICK_WAV&&request!=SAVE_WAV)||!busy)return;
        busy=false;updateControls();
        Uri item=data==null?null:data.getData();
        if(result!=RESULT_OK||item==null){
            if(request==SAVE_WAV)discardStage();
            status.setText(R.string.ui_canceled_originals_were_not_changed);return;
        }
        Context app=getApplicationContext();
        if(request==PICK_WAV){
            runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_checking_the_second_wav),()->{
                PcmWavDocuments.Source loaded=PcmWavDocuments.added(app,item,workspace,cancel);
                if(second!=null)second.file.delete();
                return ()->{second=loaded;render();status.setText(first.layout.compatible(second.layout)
                        ?(mode==MIX?PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_matching_wavs_set_the_mix_balance):PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_matching_wavs_ready_to_merge)):PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_wav_settings_do_not_match_choose_a_different));};
            });
        }else{
            File output=staged;
            staged=null;
            if(output==null){status.setText(R.string.ui_the_copy_expired_try_exporting_again);return;}
            String other=second==null?null:second.name;
            boolean aac=output.getName().endsWith(".m4a");
            runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_saving_and_verifying_the_audio_copy),()->{
                try{
                    String saved=PcmWavDocuments.publish(app,item,output,name,other,aac);
                    return ()->status.setText(getString(R.string.polish_pcm_saved,saved));
                }catch(Exception failure){
                    throw new IOException(message(failure,PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_ui_the_audio_copy_could_not_be_saved))
                            +" Originals were not changed. Check the chosen copy if it was created.",failure);
                }finally{output.delete();}
            });
        }
    }

    private void discardStage(){
        File old=staged;staged=null;
        if(old!=null)worker.execute(old::delete);
    }

    private interface Work {Runnable run()throws Exception;}
    private void runTask(String label,Work work){
        busy=true;updateControls();status.setText(label);
        active=worker.submit(()->{
            Runnable result;
            try{result=work.run();}
            catch(Exception failure){result=()->status.setText(message(failure,PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_ui_the_wav_operation_could_not_finish)));}
            Runnable deliver=result;
            runOnUiThread(()->{if(closed||isFinishing())return;busy=false;updateControls();deliver.run();});
        });
    }

    @Override protected void onDestroy(){
        closed=true;cancel.cancel();
        if(active!=null)active.cancel(true);
        worker.execute(()->{
            File[] files=workspace==null?null:workspace.listFiles();
            if(files!=null)for(File file:files)file.delete();
            if(workspace!=null)workspace.delete();
        });
        worker.shutdown();super.onDestroy();
    }
    private String message(Exception error,String backup){
        return error instanceof IOException&&error.getMessage()!=null?FailureText.display(this, error.getMessage()):backup;
    }
    private LinearLayout column(){LinearLayout view=new LinearLayout(this);view.setOrientation(LinearLayout.VERTICAL);return view;}
    private TextView text(String label,int sp,int color){
        TextView value=new TextView(this);value.setText(label);value.setTextSize(sp);value.setTextColor(color);return value;
    }
    private Button button(String label,View.OnClickListener listener){
        Button view=new Button(this);view.setText(label);view.setAllCaps(false);view.setTextColor(theme.accent);
        view.setMinHeight(dp(48));view.setOnClickListener(listener);return view;
    }
    private int dp(int dp){return Math.round(dp*getResources().getDisplayMetrics().density);}
}
