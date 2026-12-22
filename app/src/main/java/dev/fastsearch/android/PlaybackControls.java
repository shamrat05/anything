package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.os.Build;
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
    private final FrameLayout glass;
    private final ImageView backdrop;
    private final MediaStyle style;
    private final CookieShape playShape;
    private Boolean shownPlaying;
    private final java.util.ArrayList<ImageButton> keys=new java.util.ArrayList<>();
    private static final int GLASS_BLUR_DP=44;
    private final SeekBar seek;
    private final TextView elapsed,total;
    private final ImageButton play;
    private final ImageButton speed;
    private ImageButton aspect,full;
    private final Runnable visibilityChanged;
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
        glass=new FrameLayout(context);
        glass.setBackground(MediaStyle.shape(Color.TRANSPARENT,dp(32)));
        glass.setClipToOutline(true);
        backdrop=new ImageView(context);
        backdrop.setScaleType(ImageView.ScaleType.FIT_XY);
        backdrop.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        // Until a frame arrives, and for audio, one quiet tint of the accent keeps the glass alive.
        int still=androidx.core.graphics.ColorUtils.blendARGB(style.dark?0xff1a1a1d:0xffececf0,style.accent,.16f);
        backdrop.setImageDrawable(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{androidx.core.graphics.ColorUtils.blendARGB(still,style.accent,.22f),still}));
        if(Build.VERSION.SDK_INT>=31)backdrop.setRenderEffect(
                RenderEffect.createBlurEffect(dp(GLASS_BLUR_DP),dp(GLASS_BLUR_DP),Shader.TileMode.CLAMP));
        glass.addView(backdrop,new FrameLayout.LayoutParams(-1,-1));
        column=new LinearLayout(context);column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(14),dp(10),dp(14),dp(12));
        GradientDrawable panel=new GradientDrawable();panel.setColor(style.panel);
        panel.setCornerRadius(dp(32));panel.setStroke(dp(1),style.edge);
        column.setBackground(panel);

        seek=new SeekBar(context);seek.setId(R.id.media_seek);seek.setContentDescription(context.getString(R.string.playback_controls_seek_playback));
        style.slider(seek,getResources().getDisplayMetrics().density);
        column.addView(seek,new LinearLayout.LayoutParams(-1,dp(36)));
        LinearLayout times=new LinearLayout(context);times.setPaddingRelative(dp(6),0,dp(6),dp(4));
        elapsed=label("0:00");total=label("0:00");total.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        times.addView(elapsed,new LinearLayout.LayoutParams(0,-2,1));
        times.addView(total,new LinearLayout.LayoutParams(0,-2,1));
        column.addView(times,new LinearLayout.LayoutParams(-1,-2));

        // Play stays in the exact middle; the side groups share the remaining width equally.
        buttons=new LinearLayout(context);buttons.setGravity(Gravity.CENTER_VERTICAL);
        boolean narrow=context.getResources().getConfiguration().screenWidthDp<350;
        LinearLayout start=group(context,Gravity.START),middle=group(context,Gravity.CENTER),end=group(context,Gravity.END);
        if(video){
            speed=null;
            aspect=action(start,R.drawable.ic_viewer_fit,context.getString(R.string.playback_controls_video_aspect_fit),R.id.video_aspect,aspectVideo);
        }else speed=action(start,R.drawable.ic_media_speed,context.getString(R.string.playback_controls_playback_speed_1x),R.id.media_speed,changeSpeed);
        if(!narrow)tonal(action(middle,R.drawable.ic_viewer_replay10,context.getString(R.string.playback_controls_back_10_seconds),View.NO_ID,()->skip(-10_000)));
        play=action(middle,R.drawable.ic_play,context.getString(R.string.playback_controls_play),R.id.media_play,this::toggle);
        playShape=new CookieShape(style.accent,8);
        play.setBackground(new RippleDrawable(ColorStateList.valueOf((style.onAccent&0x00ffffff)|0x33000000),playShape,null));
        play.setImageTintList(ColorStateList.valueOf(style.onAccent));
        play.setPadding(dp(22),dp(22),dp(22),dp(22));
        LinearLayout.LayoutParams center=new LinearLayout.LayoutParams(dp(72),dp(72));
        center.setMarginStart(dp(10));center.setMarginEnd(dp(10));play.setLayoutParams(center);
        if(!narrow)tonal(action(middle,R.drawable.ic_viewer_forward10,context.getString(R.string.playback_controls_forward_10_seconds),View.NO_ID,()->skip(10_000)));
        action(end,R.drawable.ic_more_vertical,context.getString(R.string.playback_controls_more_playback_options),R.id.media_options,playbackOptions);
        if(video)full=action(end,R.drawable.ic_preview_focus,context.getString(R.string.playback_controls_enter_full_screen),R.id.video_fullscreen,fullscreen);
        else action(start,R.drawable.ic_volume,context.getString(R.string.playback_controls_volume),R.id.media_volume,volume);
        buttons.addView(start,new LinearLayout.LayoutParams(0,-2,1));
        buttons.addView(middle,new LinearLayout.LayoutParams(-2,-2));
        buttons.addView(end,new LinearLayout.LayoutParams(0,-2,1));
        column.addView(buttons,new LinearLayout.LayoutParams(-1,-2));
        glass.addView(column,new FrameLayout.LayoutParams(-1,-2));
        addView(glass,new FrameLayout.LayoutParams(-1,-2));setVisibility(INVISIBLE);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int value,boolean user){
                if(!user)return;elapsed.setText(time(value));
                // Keyboard and screen-reader progress changes do not always send touch callbacks.
                if(!dragging&&media!=null)media.seekTo(value);
            }
            public void onStartTrackingTouch(SeekBar bar){dragging=true;removeCallbacks(tick);}
            public void onStopTrackingTouch(SeekBar bar){dragging=false;if(media!=null)media.seekTo(bar.getProgress());show();}
        });
    }
    @Override public void setAnchorView(View anchor){if(getParent() instanceof ViewGroup)((ViewGroup)getParent()).removeView(this);
        if(anchor instanceof FrameLayout){FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);layout.setMargins(dp(8),0,dp(8),dp(8));((FrameLayout)anchor).addView(this,layout);}}
    void backdrop(Bitmap frame){
        if(frame==null)return;
        android.graphics.drawable.BitmapDrawable softened=
                new android.graphics.drawable.BitmapDrawable(getResources(),frame);
        softened.setFilterBitmap(true);backdrop.setImageDrawable(softened);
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
        if(!(getLayoutParams() instanceof FrameLayout.LayoutParams))return;
        FrameLayout.LayoutParams old=(FrameLayout.LayoutParams)getLayoutParams();
        if(old.leftMargin==left+dp(8)&&old.rightMargin==right+dp(8)&&old.bottomMargin==bottom+dp(8))return;
        old.setMargins(left+dp(8),0,right+dp(8),bottom+dp(8));setLayoutParams(old);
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
        removeCallbacks(tick);setVisibility(INVISIBLE);
        if(was&&visibilityChanged!=null)visibilityChanged.run();
    }
    @Override public boolean isShowing(){return getVisibility()==VISIBLE;}
    void speed(float value){
        if(speed==null)return;
        String label=VideoControlsPolicy.label(VideoControlsPolicy.rate(value));
        speed.setSelected(Float.compare(value,1f)!=0);speed.setContentDescription(PlaybackControls.this.getContext().getString(R.string.playback_controls_playback_speed, label));speed.setTooltipText(PlaybackControls.this.getContext().getString(R.string.playback_controls_playback_speed, label));
    }
    private void refresh(){removeCallbacks(tick);if(!isShowing()||media==null)return;
        if(!dragging){int duration=media.getDuration(),position=media.getCurrentPosition();seek.setMax(Math.max(1,duration));seek.setProgress(position);elapsed.setText(time(position));total.setText(time(duration));}
        boolean playing=media.isPlaying();if(shownPlaying==null||shownPlaying!=playing){playShape.morphTo(playing?1f:0f,shownPlaying!=null);shownPlaying=playing;}play.setImageResource(playing?R.drawable.ic_pause:R.drawable.ic_play);play.setContentDescription(playing?PlaybackControls.this.getContext().getString(R.string.playback_controls_pause):PlaybackControls.this.getContext().getString(R.string.playback_controls_play));play.setTooltipText(playing?PlaybackControls.this.getContext().getString(R.string.playback_controls_pause):PlaybackControls.this.getContext().getString(R.string.playback_controls_play));
        if(playing&&!dragging)postDelayed(tick,250);}
    void toggleFromGesture(){toggle();}
    private void toggle(){if(media==null||!isEnabled())return;if(media.isPlaying())media.pause();else media.start();show();}
    private void skip(int delta){if(media==null)return;media.seekTo(Math.max(0,Math.min(media.getDuration(),media.getCurrentPosition()+delta)));show();}
    @Override public boolean dispatchKeyEvent(KeyEvent event){int key=event.getKeyCode();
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
    private void tonal(ImageButton key){key.setBackground(style.key(style.tonal,dp(24)));}
    private ImageButton action(LinearLayout group,int resource,String description,int id,Runnable listener){
        ImageButton key=new ImageButton(getContext());key.setId(id);
        key.setImageResource(resource);key.setScaleType(ImageView.ScaleType.FIT_CENTER);
        key.setImageTintList(ColorStateList.valueOf(style.ink));
        key.setContentDescription(description);key.setTooltipText(description);
        key.setPadding(dp(12),dp(12),dp(12),dp(12));key.setBackground(style.key(Color.TRANSPARENT,dp(24)));
        key.setOnClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.TAP);listener.run();});keys.add(key);
        group.addView(key,new LinearLayout.LayoutParams(dp(48),dp(48)));
        return key;
    }
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private static String time(int millis){int seconds=Math.max(0,millis/1000);return seconds>=3600?String.format(Locale.ROOT,"%d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60):String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);}
}
