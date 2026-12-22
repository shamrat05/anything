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
    private static final int PICK_WAV=66, PICK_FIRST=68;
    private static final int TRIM=0, SPLIT=1, MERGE=2, MIX=3;
    private static final String AUTHORITY=BuildConfig.APPLICATION_ID+".files";
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final CancellationSignal cancel=new CancellationSignal();
    private Future<?> active;
    private File workspace;
    private PcmWavDocuments.Source first,second;
    private ToolScreenStyle ui;
    private ToolDock dock;
    private WaveformView wave;
    private TextView status,description,clock;
    private LinearLayout options,results;
    private android.widget.ImageButton play;
    private android.media.MediaPlayer player;
    private long stopAt;
    private boolean filling;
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
        if(identity==null&&name==null){
            // Opened from Tools, without a file: the recording comes first.
            if(state==null)startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.WAV,1,null),PICK_FIRST);
            return;
        }
        if(identity==null||!supports(launch.getData(),name)){finish();return;}
        build();
        Context app=getApplicationContext();
        runTask(PcmWavEditorActivity.this.getString(R.string.pcm_wav_editor_checking_pcm_wav),()->{
            workspace=Files.createTempDirectory(app.getCacheDir().toPath(),"wav-edit-").toFile();
            PcmWavDocuments.Source loaded=PcmWavDocuments.primary(app,launch.getData(),
                    launch.getStringExtra("path"),launch.getBooleanExtra("root",false),
                    name,identity,workspace,cancel);
            float[] bars=WaveformView.read(loaded.file,loaded.layout,140);
            return ()->{first=loaded;wave.show(bars);render();status.setText("");};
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
        ui=new ToolScreenStyle(this,theme);
        TextView title=ui.title(name,18);title.setSingleLine();title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        ui.header(base,ui.back(this::finish),title).setBackground(null);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);
        LinearLayout body=column();ui.inset(body,14,8);
        results=column();body.addView(results);
        wave=new WaveformView(this,theme,(from,to,done)->{
            halt();filling=true;
            if(start!=null)start.setText(seconds(from));
            if(end!=null)end.setText(seconds(to));
            filling=false;clock();
        });
        ui.add(body,wave,0);wave.getLayoutParams().height=dp(190);
        LinearLayout line=ui.row();ui.inset(line,4,10);
        play=ui.icon(R.drawable.ic_play,getString(R.string.wav_play),this::playPause);IconShape.tonal(play,theme,R.drawable.ic_play);
        line.addView(play,new LinearLayout.LayoutParams(dp(52),dp(52)));
        LinearLayout words=column();words.setPaddingRelative(dp(14),0,0,0);
        clock=ui.text("",18,theme.ink);words.addView(clock);
        description=ui.text("",13,theme.muted);words.addView(description);
        line.addView(words,new LinearLayout.LayoutParams(0,-2,1));body.addView(line);
        options=column();body.addView(options);
        status=ui.text("",13,theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.inset(status,20,4);
        working=WaveBar.create(this);working.setIndeterminate(true);working.setVisibility(View.GONE);
        scroll.addView(body);base.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout.LayoutParams busyLine=new LinearLayout.LayoutParams(-1,-2);busyLine.setMargins(dp(20),0,dp(20),0);base.addView(working,busyLine);
        base.addView(status);
        dock=new ToolDock(this,theme);base.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        base.setFocusableInTouchMode(true);base.requestFocus();updateControls();
    }

    private void render(){
        halt();options.removeAllViews();start=end=null;balance=null;
        if(first==null){updateControls();return;}
        description.setText(getString(R.string.polish_pcm_details,clock(length()),
                first.layout.rate,first.layout.bits,getString(first.layout.channels==1
                       ?R.string.polish_pcm_mono:R.string.polish_pcm_stereo)));
        wave.mode(mode==TRIM?WaveformView.RANGE:mode==SPLIT?WaveformView.POINT:WaveformView.NONE);
        if(mode==TRIM){
            wave.select(0,1);
            LinearLayout times=ui.row();
            start=timeInput(times,getString(R.string.wav_start),"0");end=timeInput(times,getString(R.string.wav_end),PcmWavEditorPlan.end(first.layout));
            ui.add(options,times,0);
        }else if(mode==SPLIT){
            wave.select(.5f,1);
            LinearLayout times=ui.row();start=timeInput(times,getString(R.string.wav_cut_at),PcmWavEditorPlan.midpoint(first.layout));ui.add(options,times,0);
        }else{
            boolean match=second!=null&&first.layout.compatible(second.layout);
            ui.add(options,ui.row(R.drawable.ic_audio,second==null?getString(R.string.pcm_wav_editor_choose_second_wav):second.name,
                    second!=null&&!match?getString(R.string.pcm_wav_editor_wav_settings_do_not_match_choose_a_different)
                            :getString(mode==MIX?R.string.wav_mix_detail:R.string.wav_join_detail),this::pickSecond),0);
            if(mode==MIX){
                TextView weights=ui.text(balanceLabel(),14,theme.ink);ui.inset(weights,8,0);ui.add(options,weights,14);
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
            }
        }
        ui.add(options,ui.row(R.drawable.ic_type_audio,getString(R.string.wav_m4a),getString(R.string.wav_m4a_detail),this::convertToAac),12);
        clock();updateControls();
    }

    // Listening

    private double length(){return first==null?0:first.layout.frames()/(double)first.layout.rate;}
    private String seconds(float part){return String.format(java.util.Locale.US,"%.3f",Math.min(length(),part*length()));}
    private static String clock(double seconds){
        long whole=(long)seconds;return String.format(java.util.Locale.getDefault(),"%d:%02d.%01d",whole/60,whole%60,(long)(seconds*10)%10);
    }
    private double time(EditText field,double other){
        try{return field==null?other:Math.max(0,Math.min(length(),Double.parseDouble(field.getText().toString())));}
        catch(NumberFormatException unfinished){return other;}
    }
    private void clock(){
        if(first==null)return;
        double from=time(start,0),to=mode==TRIM?time(end,length()):length();
        clock.setText(mode==TRIM?clock(Math.max(0,to-from)):mode==SPLIT?clock(from)+" + "+clock(length()-from):clock(length()));
    }
    private void typed(){
        if(filling||first==null||length()<=0)return;
        halt();wave.select((float)(time(start,0)/length()),mode==TRIM?(float)(time(end,length())/length()):1);clock();
    }
    private void playPause(){
        if(first==null||busy)return;
        if(player!=null){halt();return;}
        try{
            double from=mode==TRIM||mode==SPLIT?time(start,0):0,to=mode==TRIM?time(end,length()):length();
            if(to<=from)return;
            player=new android.media.MediaPlayer();
            player.setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA).build());
            player.setDataSource(first.file.getPath());player.prepare();
            player.seekTo((int)(from*1000));stopAt=(long)(to*1000);
            player.setOnCompletionListener(done->halt());player.start();
            play.setImageDrawable(getDrawable(R.drawable.ic_pause));play.setContentDescription(getString(R.string.wav_pause));
            wave.post(this::follow);
        }catch(IOException|RuntimeException unavailable){halt();status.setText(R.string.wav_cannot_play);}
    }
    private void follow(){
        if(player==null||closed)return;
        int at=player.getCurrentPosition();
        if(at>=stopAt){halt();return;}
        wave.playing((float)(at/1000d/length()));wave.postDelayed(this::follow,33);
    }
    private void halt(){
        android.media.MediaPlayer old=player;player=null;
        if(old!=null)old.release();
        if(wave!=null)wave.playing(-1);
        if(play!=null){play.setImageDrawable(getDrawable(R.drawable.ic_play));play.setContentDescription(getString(R.string.wav_play));}
    }
    @Override protected void onPause(){halt();super.onPause();}

    private String balanceLabel(){return getString(R.string.wav_balance,firstPercent,100-firstPercent);}

    private EditText timeInput(LinearLayout line,String label,String value){
        LinearLayout box=column();ui.inset(box,18,10);box.setBackground(AppSheet.shape(theme.card,dp(22)));
        box.addView(ui.text(label,12,theme.muted));
        EditText field=new EditText(this);field.setContentDescription(label);field.setTextColor(theme.ink);field.setTextSize(17);
        field.setBackground(null);field.setPadding(0,dp(2),0,0);
        field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);
        field.setKeyListener(android.text.method.DigitsKeyListener.getInstance(java.util.Locale.US,false,true));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(14)});
        field.setSingleLine();field.setText(value);
        field.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence text,int from,int count,int after){}
            public void onTextChanged(CharSequence text,int from,int before,int count){}
            public void afterTextChanged(android.text.Editable text){typed();}
        });
        box.addView(field,new LinearLayout.LayoutParams(-1,-2));ui.weight(line,box);return field;
    }
    private void updateControls(){
        boolean ready=first!=null&&!busy;
        if(start!=null)start.setEnabled(!busy);
        if(end!=null)end.setEnabled(!busy);
        if(balance!=null)balance.setEnabled(!busy);
        if(wave!=null)wave.setEnabled(ready);
        if(play!=null)play.setEnabled(ready);
        if(working!=null)working.setVisibility(busy?View.VISIBLE:View.GONE);
        if(dock==null)return;
        int[] icons={R.drawable.ic_cut,R.drawable.ic_panes_side,R.drawable.ic_plus,R.drawable.ic_audio};
        int[] names={R.string.pcm_wav_editor_activity_detail_trim,R.string.pcm_wav_editor_activity_detail_split,R.string.pcm_wav_editor_activity_detail_merge,R.string.pcm_wav_editor_activity_detail_mix};
        java.util.List<ToolDock.Item> steps=new java.util.ArrayList<>();
        for(int i=0;i<icons.length;i++){int choice=i;steps.add(new ToolDock.Item(icons[i],getString(names[i]),mode==i,()->{if(!busy&&first!=null){mode=choice;status.setText("");render();}}));}
        dock.show(first==null?null:new ToolDock.Item(R.drawable.ic_download,getString(R.string.wav_save),this::save),steps);
    }

    private void convertToAac(){
        if(busy||first==null||!allowed())return;
        if(!PcmAacEncoder.supports(first.layout)){status.setText(R.string.ui_aac_needs_44_1_or_48_khz_8_or_16);return;}
        halt();PcmWavDocuments.Source source=first;
        runTask(getString(R.string.pcm_wav_editor_converting_and_verifying_aac),()->{
            File made=PcmAacEncoder.encode(source.file,workspace);
            File saved=keep(made,"",".m4a");
            return ()->saved(saved);
        });
    }
    private boolean allowed(){
        if(ToolOutput.available(this))return true;
        status.setText(R.string.zip_need_access);return false;
    }
    private void pickSecond(){
        if(busy||!allowed())return;
        halt();startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.WAV,1,null),PICK_WAV);
    }

    /** Copies a finished file into Documents/Anything and removes the private one. */
    private File keep(File made,String suffix,String extension)throws Exception{
        try{return ToolOutput.save(this,ToolOutput.base(name)+suffix,extension,output->Files.copy(made.toPath(),output));}
        finally{made.delete();}
    }
    private void saved(File...files){
        results.removeAllViews();
        for(File file:files)ui.add(results,ToolOutput.card(this,theme,file),6);
        ui.inset(results,0,8);status.setText("");TouchFeedback.play(results,TouchFeedback.Cue.DONE);
    }
    private void save(){
        if(busy||first==null||!allowed())return;
        if((mode==MERGE||mode==MIX)&&(second==null||!first.layout.compatible(second.layout))){pickSecond();return;}
        halt();
        String time=start==null?null:start.getText().toString(),until=end==null?null:end.getText().toString();
        int selectedMode=mode,gain=firstPercent;
        PcmWavDocuments.Source a=first,b=second;
        runTask(getString(R.string.pcm_wav_editor_preparing_and_checking_the_new_wav),()->{
            if(selectedMode==MIX){File file=keep(PcmWavStage.mix(a.file,b.file,gain,workspace)," mixed",".wav");return ()->saved(file);}
            if(selectedMode==MERGE){
                File file=keep(PcmWavStage.stage(Arrays.asList(new PcmWavStage.Slice(a.file,0,a.layout.frames()),
                        new PcmWavStage.Slice(b.file,0,b.layout.frames())),workspace)," joined",".wav");
                return ()->saved(file);
            }
            long cut=PcmWavEditorPlan.frame(time,a.layout);
            if(selectedMode==TRIM){File file=keep(slice(a,cut,PcmWavEditorPlan.frame(until,a.layout))," trimmed",".wav");return ()->saved(file);}
            if(cut==0||cut==a.layout.frames())throw new IOException("Choose a split point with audio on both sides.");
            File one=keep(slice(a,0,cut)," part 1",".wav"),two=keep(slice(a,cut,a.layout.frames())," part 2",".wav");
            return ()->saved(one,two);
        });
    }
    private File slice(PcmWavDocuments.Source source,long from,long to)throws Exception{
        return PcmWavStage.stage(Collections.singletonList(new PcmWavStage.Slice(source.file,from,to)),workspace);
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==PICK_FIRST){
            try{
                java.util.List<ToolInputPicker.Selection> files=result==RESULT_OK?ToolInputPicker.readResult(data,ToolInputPicker.Profile.WAV,1):Collections.emptyList();
                if(!files.isEmpty())startActivity(request(this,null,files.get(0).name,files.get(0).path,false,files.get(0).identity));
            }catch(IOException changed){android.widget.Toast.makeText(this,R.string.wav_cannot_play,android.widget.Toast.LENGTH_SHORT).show();}
            finish();return;
        }
        if(request!=PICK_WAV||result!=RESULT_OK||busy)return;
        runTask(getString(R.string.pcm_wav_editor_checking_the_second_wav),()->{
            java.util.List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(data,ToolInputPicker.Profile.WAV,1);
            if(files.isEmpty())return ()->status.setText("");
            PcmWavDocuments.Source loaded=PcmWavDocuments.picked(files.get(0),workspace);
            if(second!=null)second.file.delete();
            return ()->{second=loaded;render();status.setText("");};
        });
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
        closed=true;halt();cancel.cancel();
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
    private int dp(int dp){return Math.round(dp*getResources().getDisplayMetrics().density);}
}
