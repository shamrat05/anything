package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;

import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.Locale;

/** Embedded playback UI. Timers run only while visible and playing. */
// Constructed with its player callbacks; never inflated by Android tools.
@android.annotation.SuppressLint("ViewConstructor")
final class PlaybackControls extends android.widget.MediaController {
    private final UiTheme theme;
    private final LinearLayout column,buttons;
    private final WaveBar wave;
    private final MediaStyle style;
    private final CookieShape playShape;
    private Boolean shownPlaying;
    private final java.util.ArrayList<ImageButton> keys=new java.util.ArrayList<>();
    private static final int WIDEST_DP=560;
    private final SeekBar seek;
    private final TextView elapsed,total;
    private final ImageButton play;
    private final ImageButton speed;
    private ImageButton aspect,full;
    private final Runnable visibilityChanged;
    /** A player that can show the picture under the finger while the bar is dragged. */
    interface Scrubber{void scrub(boolean on);}
    private long scrubbed;
    private MediaPlayerControl media;
    private boolean dragging;
    private final Runnable back;
    private final Runnable tick=this::refresh;
    PlaybackControls(Activity context,boolean video,Runnable back,Runnable volume,Runnable changeSpeed,
                     Runnable aspectVideo,Runnable fullscreen,Runnable playbackOptions,
                     Runnable visibilityChanged){
        super(context);this.back=back;this.visibilityChanged=visibilityChanged;
        theme=UiTheme.resolve(context);removeAllViews();
        style=new MediaStyle(theme,video);
        column=new LinearLayout(context);column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(8),dp(video?40:4),dp(8),dp(10));
        // The picture stays whole: it only gets darker towards the edge, enough to read the controls.
        if(video)setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,new int[]{0xD9000000,0x99000000,0}));

        seek=new Controls.Slider(context);seek.setId(R.id.media_seek);seek.setContentDescription(context.getString(R.string.playback_controls_seek_playback));
        wave=style.scrubber(seek,getResources().getDisplayMetrics().density);
        LinearLayout line=new LinearLayout(context);line.setGravity(Gravity.CENTER_VERTICAL);line.setPaddingRelative(dp(8),0,dp(8),0);
        elapsed=label("0:00");total=label("0:00");total.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        elapsed.setMinWidth(dp(36));total.setMinWidth(dp(36));
        line.addView(elapsed,new LinearLayout.LayoutParams(-2,-2));
        line.addView(seek,new LinearLayout.LayoutParams(0,dp(48),1));
        line.addView(total,new LinearLayout.LayoutParams(-2,-2));
        column.addView(line,new LinearLayout.LayoutParams(-1,-2));

        // Play stays in the exact middle; the side groups share the remaining width equally.
        buttons=new LinearLayout(context);buttons.setGravity(Gravity.CENTER_VERTICAL);
        // On the narrowest screens a double tap on either side still jumps ten seconds.
        boolean narrow=context.getResources().getConfiguration().screenWidthDp<352;
        LinearLayout start=group(context,Gravity.START),middle=group(context,Gravity.CENTER),end=group(context,Gravity.END);
        speed=action(start,R.drawable.ic_media_speed,context.getString(R.string.playback_controls_playback_speed_1x),R.id.media_speed,changeSpeed);
        if(video){
            aspect=action(playbackOptions==null?end:start,R.drawable.ic_viewer_fit,context.getString(R.string.playback_controls_video_aspect_fit),R.id.video_aspect,aspectVideo);
        }
        if(!narrow)action(middle,R.drawable.ic_viewer_replay10,context.getString(R.string.playback_controls_back_10_seconds),View.NO_ID,()->skip(-10_000));
        play=action(middle,R.drawable.ic_play,context.getString(R.string.playback_controls_play),R.id.media_play,this::toggle);
        playShape=new CookieShape(style.accent,8);
        play.setBackground(new RippleDrawable(ColorStateList.valueOf((style.onAccent&0x00ffffff)|0x33000000),playShape,null));
        play.setImageTintList(ColorStateList.valueOf(style.onAccent));
        play.setPadding(dp(22),dp(22),dp(22),dp(22));
        LinearLayout.LayoutParams center=new LinearLayout.LayoutParams(dp(72),dp(72));
        int beside=context.getResources().getConfiguration().screenWidthDp<400?4:8;
        center.setMarginStart(dp(beside));center.setMarginEnd(dp(beside));play.setLayoutParams(center);
        if(!narrow)action(middle,R.drawable.ic_viewer_forward10,context.getString(R.string.playback_controls_forward_10_seconds),View.NO_ID,()->skip(10_000));
        if(video){
            if(playbackOptions!=null)action(end,R.drawable.ic_options,context.getString(R.string.playback_controls_more_playback_options),R.id.media_options,playbackOptions);
            full=action(end,R.drawable.ic_preview_focus,context.getString(R.string.playback_controls_enter_full_screen),R.id.video_fullscreen,fullscreen);
        }else action(end,R.drawable.ic_volume,context.getString(R.string.playback_controls_volume),R.id.media_volume,volume);
        buttons.addView(start,new LinearLayout.LayoutParams(0,-2,1));
        buttons.addView(middle,new LinearLayout.LayoutParams(-2,-2));
        buttons.addView(end,new LinearLayout.LayoutParams(0,-2,1));
        column.addView(buttons,new LinearLayout.LayoutParams(-1,-2));
        addView(column,new FrameLayout.LayoutParams(-1,-2));setVisibility(INVISIBLE);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int value,boolean user){
                if(!user)return;elapsed.setText(time(value));
                // Keyboard and screen-reader progress changes do not always send touch callbacks.
                if(!dragging&&media!=null)media.seekTo(value);
                else if(media instanceof Scrubber&&android.os.SystemClock.uptimeMillis()-scrubbed>90){scrubbed=android.os.SystemClock.uptimeMillis();media.seekTo(value);}
            }
            public void onStartTrackingTouch(SeekBar bar){dragging=true;removeCallbacks(tick);if(media instanceof Scrubber)((Scrubber)media).scrub(true);}
            public void onStopTrackingTouch(SeekBar bar){dragging=false;if(media instanceof Scrubber)((Scrubber)media).scrub(false);if(media!=null)media.seekTo(bar.getProgress());show();}
        });
    }
    @Override public void setAnchorView(View anchor){if(getParent() instanceof ViewGroup)((ViewGroup)getParent()).removeView(this);
        if(anchor instanceof FrameLayout){FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);((FrameLayout)anchor).addView(this,layout);}}
    /** On a tablet, a television or a phone held sideways the controls stay within reach of each other. */
    @Override protected void onMeasure(int width,int height){
        int spare=Math.max(0,(MeasureSpec.getSize(width)-getPaddingLeft()-getPaddingRight()-dp(WIDEST_DP))/2);
        FrameLayout.LayoutParams place=(FrameLayout.LayoutParams)column.getLayoutParams();
        place.leftMargin=place.rightMargin=MeasureSpec.getMode(width)==MeasureSpec.UNSPECIFIED?0:spare;
        super.onMeasure(width,height);
    }
    @Override public void setMediaPlayer(MediaPlayerControl player){media=player;}
    View playTarget(){return play;}
    void presentation(VideoControlsPolicy.Aspect mode,boolean fullscreen){
        if(aspect==null)return;
        aspect.setImageResource(mode==VideoControlsPolicy.Aspect.FIT?R.drawable.ic_viewer_fit:
                mode==VideoControlsPolicy.Aspect.FILL?R.drawable.ic_media_fill:R.drawable.ic_media_stretch);
        aspect.setContentDescription(PlaybackControls.this.getContext().getString(R.string.playback_controls_video_aspect_change_to, aspectName(mode), aspectName(mode.next())));
        aspect.setTooltipText(switchLabel(mode));
        full.setImageResource(fullscreen?R.drawable.ic_preview_exit_focus:R.drawable.ic_preview_focus);
        full.setContentDescription(fullscreen?PlaybackControls.this.getContext().getString(R.string.playback_controls_exit_full_screen):PlaybackControls.this.getContext().getString(R.string.playback_controls_enter_full_screen));
    }
    private String aspectName(VideoControlsPolicy.Aspect mode){
        return getContext().getString(mode==VideoControlsPolicy.Aspect.FIT ? R.string.video_aspect_fit
                : mode==VideoControlsPolicy.Aspect.FILL ? R.string.video_aspect_fill : R.string.video_aspect_stretch);
    }
    private String switchLabel(VideoControlsPolicy.Aspect mode){
        if(mode==VideoControlsPolicy.Aspect.FIT)return getContext().getString(R.string.video_aspect_hint_fit);
        if(mode==VideoControlsPolicy.Aspect.FILL)return getContext().getString(R.string.video_aspect_hint_fill);
        return getContext().getString(R.string.video_aspect_hint_stretch);
    }
    void safeInsets(int left,int right,int bottom){
        if(getPaddingLeft()==left&&getPaddingRight()==right&&getPaddingBottom()==bottom)return;
        setPadding(left,0,right,bottom);
    }
    void playbackChanged(){if(isShowing())refresh();}
    boolean isScrubbing(){return dragging;}
    @Override public void setEnabled(boolean enabled){super.setEnabled(enabled);if(seek!=null)seek.setEnabled(enabled);
        if(keys!=null)for(ImageButton key:keys)key.setEnabled(enabled);}
    @Override public void show(){
        boolean was=isShowing();setVisibility(VISIBLE);refresh();
        if(!was&&visibilityChanged!=null)visibilityChanged.run();
    }
    // FileViewerActivity owns the timer so both file and player chrome change together.
    @Override public void show(int ignoredTimeout){show();}
    @Override public void hide(){
        boolean was=isShowing();
        removeCallbacks(tick);wave.moving(false);setVisibility(INVISIBLE);
        if(was&&visibilityChanged!=null)visibilityChanged.run();
    }
    @Override public boolean isShowing(){return getVisibility()==VISIBLE;}
    void speed(float value){
        if(speed==null)return;
        String label=VideoControlsPolicy.label(VideoControlsPolicy.rate(value));
        speed.setActivated(Float.compare(value,1f)!=0);speed.setContentDescription(PlaybackControls.this.getContext().getString(R.string.playback_controls_playback_speed, label));speed.setTooltipText(PlaybackControls.this.getContext().getString(R.string.playback_controls_playback_speed, label));
    }
    private void refresh(){removeCallbacks(tick);if(!isShowing()||media==null)return;
        if(!dragging){int duration=media.getDuration(),position=media.getCurrentPosition();seek.setMax(Math.max(1,duration));seek.setProgress(position);elapsed.setText(time(position));total.setText(time(duration));}
        boolean playing=media.isPlaying();wave.moving(playing&&!dragging);if(shownPlaying==null||shownPlaying!=playing){playShape.morphTo(playing?1f:0f,shownPlaying!=null);shownPlaying=playing;}play.setImageResource(playing?R.drawable.ic_pause:R.drawable.ic_play);play.setContentDescription(playing?PlaybackControls.this.getContext().getString(R.string.playback_controls_pause):PlaybackControls.this.getContext().getString(R.string.playback_controls_play));play.setTooltipText(playing?PlaybackControls.this.getContext().getString(R.string.playback_controls_pause):PlaybackControls.this.getContext().getString(R.string.playback_controls_play));
        if(playing&&!dragging)postDelayed(tick,250);}
    void toggleFromGesture(){toggle();}
    private void toggle(){if(media==null||!isEnabled())return;if(media.isPlaying())media.pause();else media.start();show();}
    private void skip(int delta){if(media==null)return;media.seekTo(Math.max(0,Math.min(media.getDuration(),media.getCurrentPosition()+delta)));show();}
    private int aim=-1;private long aimed;
    /** Seeking with keys: ten seconds a press, further and further while it is held. */
    private boolean steer(KeyEvent event,int way){
        if(media==null||!isEnabled())return false;
        if(event.getAction()!=KeyEvent.ACTION_DOWN)return true;
        int held=event.getRepeatCount();
        if(held%4!=0)return true;
        long now=android.os.SystemClock.uptimeMillis();
        int from=aim>=0&&now-aimed<1200?aim:media.getCurrentPosition(),length=media.getDuration();
        aim=Math.max(0,from+way*(held<8?10_000:held<24?30_000:60_000));
        if(length>0)aim=Math.min(Math.max(0,length-1000),aim);
        aimed=now;media.seekTo(aim);show();
        return true;
    }
    /** Keys of a remote while the picture is alone on the screen. True when nothing else should happen. */
    boolean remote(KeyEvent event){
        int key=event.getKeyCode();boolean down=event.getAction()==KeyEvent.ACTION_DOWN;
        boolean side=key==KeyEvent.KEYCODE_DPAD_LEFT||key==KeyEvent.KEYCODE_DPAD_RIGHT,middle=key==KeyEvent.KEYCODE_DPAD_CENTER||key==KeyEvent.KEYCODE_ENTER;
        if(isShowing()||media==null||!isEnabled()||!side&&!middle)return false;
        if(!down)return true;
        if(side){steer(event,key==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1);seek.requestFocus();}
        else if(event.getRepeatCount()==0){toggle();play.requestFocus();swallow=key;}
        return true;
    }
    private int swallow;
    @Override public boolean dispatchKeyEvent(KeyEvent event){int key=event.getKeyCode();
        if(key==swallow){if(event.getAction()==KeyEvent.ACTION_UP)swallow=0;return true;}
        if(seek!=null&&seek.isFocused()&&(key==KeyEvent.KEYCODE_DPAD_LEFT||key==KeyEvent.KEYCODE_DPAD_RIGHT)&&steer(event,key==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1))return true;
        if((key==KeyEvent.KEYCODE_MEDIA_FAST_FORWARD||key==KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD)&&steer(event,1))return true;
        if((key==KeyEvent.KEYCODE_MEDIA_REWIND||key==KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD)&&steer(event,-1))return true;
        if(key==KeyEvent.KEYCODE_BACK){if(event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0)back.run();return true;}
        if(key==KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE||key==KeyEvent.KEYCODE_HEADSETHOOK||key==KeyEvent.KEYCODE_SPACE){if(event.getAction()==KeyEvent.ACTION_DOWN&&event.getRepeatCount()==0)toggle();return true;}
        if(media!=null&&(key==KeyEvent.KEYCODE_MEDIA_PLAY||key==KeyEvent.KEYCODE_MEDIA_PAUSE||key==KeyEvent.KEYCODE_MEDIA_STOP)){
            if(event.getAction()==KeyEvent.ACTION_DOWN){if(key==KeyEvent.KEYCODE_MEDIA_PLAY)media.start();else media.pause();show();}return true;}
        return super.dispatchKeyEvent(event);}
    @Override protected void onDetachedFromWindow(){hide();super.onDetachedFromWindow();}
    private TextView label(String value){
        TextView label=new TextView(getContext());label.setText(value);label.setTextSize(12);
        label.setTextColor(style.muted);label.setGravity(Gravity.CENTER_VERTICAL);
        label.setFontFeatureSettings("tnum");label.setSingleLine(true);
        label.setTypeface(getResources().getFont(R.font.inter_medium));return label;
    }
    private LinearLayout group(Activity context,int gravity){
        LinearLayout layout=new LinearLayout(context);
        layout.setGravity(gravity|Gravity.CENTER_VERTICAL);
        return layout;
    }

    private ImageButton action(LinearLayout group,int resource,String description,int id,Runnable listener){
        ImageButton key=new ImageButton(getContext());key.setId(id);
        key.setImageResource(resource);key.setScaleType(ImageView.ScaleType.FIT_CENTER);
        key.setContentDescription(description);key.setTooltipText(description);
        key.setPadding(dp(11),dp(11),dp(11),dp(11));IconShape.tonal(key,theme,resource,style.dark,38);IconShape.springy(key);
        key.setOnClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.TAP);listener.run();});keys.add(key);
        group.addView(key,new LinearLayout.LayoutParams(dp(44),dp(48)));
        return key;
    }
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private static String time(int millis){int seconds=Math.max(0,millis/1000);return seconds>=3600?String.format(Locale.ROOT,"%d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60):String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);}
}
