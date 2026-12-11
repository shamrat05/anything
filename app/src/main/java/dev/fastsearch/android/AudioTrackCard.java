package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

/** The existing live spectrum with the filename in its title slot. */
// Programmatic-only: the theme, track name and clock are required, not XML attributes.
@android.annotation.SuppressLint("ViewConstructor")
final class AudioTrackCard extends FrameLayout implements AutoCloseable {
    AudioTrackCard(Context context,UiTheme theme,String filename,java.util.function.LongSupplier clock){
        super(context);
        this.theme=theme;this.clock=clock;
        setWillNotDraw(false);
        Filename title=new Filename(context,theme);
        title.setText(filename);
        title.setTextColor(theme.dark?0xffeafbff:0xff23477c);title.setTextSize(17);
        title.setTypeface(getResources().getFont(R.font.inter_semibold));
        FrameLayout.LayoutParams placement=new FrameLayout.LayoutParams(-1,dp(44),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        placement.leftMargin=placement.rightMargin=dp(24);
        addView(title,placement);
    }
    private final UiTheme theme;
    private android.graphics.Paint glow;
    private android.graphics.Shader bars;
    private final android.graphics.Paint bandPaint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final TrackSpectrum spectrum=new TrackSpectrum();
    private final float[] bandLevels=new float[TrackSpectrum.BANDS];
    private final java.util.function.LongSupplier clock;
    private boolean closed;
    void start(java.io.FileDescriptor descriptor){spectrum.start(descriptor);invalidate();}
    @Override public void close(){closed=true;spectrum.close();}
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
        super.onSizeChanged(w,h,oldW,oldH);
        if(w<1||h<1)return;
        glow=new android.graphics.Paint();
        glow.setShader(new android.graphics.RadialGradient(w*.49f,h*.39f,Math.max(w,h)*.48f,
                theme.decorativeGradient(theme.dark?new int[]{0x80275298,0x382D286A,0x002D286A}:new int[]{0x6992C4FA,0x358E9BEE,0x008E9BEE}),
                new float[]{0,.54f,1},android.graphics.Shader.TileMode.CLAMP));
        bars=new android.graphics.LinearGradient(w*.14f,0,w*.86f,0,
                theme.decorativeGradient(0xff55dfe4,0xff788cf9,0xffba71ef,0xffff9eac),null,android.graphics.Shader.TileMode.CLAMP);
        getChildAt(0).setTranslationY(Math.max(dp(12),h*.22f-dp(22)));
    }
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(focused&&!closed)invalidate();
    }
    @Override public void onVisibilityAggregated(boolean visible){
        super.onVisibilityAggregated(visible);
        if(visible&&!closed)invalidate();
    }
    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        if(glow!=null)canvas.drawRect(0,0,getWidth(),getHeight(),glow);
        long position=clock.getAsLong();
        if(position>=0)spectrum.playhead=position;
        TrackSpectrum.Sample actual=spectrum.near(Math.max(0,position));
        float w=getWidth(),h=getHeight(),center=h*.39f,step=w*.76f/bandLevels.length;
        float width=Math.max(2,step*.53f);
        bandPaint.setShader(bars);
        for(int i=0;i<bandLevels.length;i++){
            float value=actual==null?0:actual.bands[i];
            bandLevels[i]+=(value-bandLevels[i])*(value>bandLevels[i]?.76f:.33f);
            float high=Math.max(2,h*.14f*bandLevels[i]),x=w*.12f+step*(i+.5f),reflection=center+h*.15f;
            bandPaint.setAlpha(230);
            canvas.drawRoundRect(x-width/2,center-high,x+width/2,center+high,width/2,width/2,bandPaint);
            bandPaint.setAlpha(42);
            canvas.drawRoundRect(x-width/2,reflection,x+width/2,reflection+high*.42f,width/2,width/2,bandPaint);
        }
        if(!closed&&isShown()&&hasWindowFocus())postInvalidateDelayed(54);
    }

    private int dp(int value){return DesignSystem.dp(getContext(),value);}

    private static final class Filename extends TextView{
        private static final float[] PEARL_STOPS={0f,.16f,.34f,.49f,.63f,.81f,1f};
        private static final int[] DARK_PEARL={
                0xffb0c4e8,0xffe5f7ff,0xfffbfdff,0xffc9e8f9,0xffe6edff,0xffc4b2ef,0xffb5c0e5};
        private static final int[] LIGHT_PEARL={
                0xff25346d,0xff2b5782,0xff253854,0xff175d71,0xff314774,0xff523a7f,0xff393a74};
        private static final long HOLD_MS=1350;
        private StaticLayout line,still;
        private LinearGradient gradient;
        private final android.graphics.Matrix gradientPosition=new android.graphics.Matrix();
        private final android.graphics.Paint leftMask=new android.graphics.Paint(),rightMask=new android.graphics.Paint();
        private float offset,feather;
        private int overflow;
        private boolean running,rtl;
        private long began,swipe;
        private final boolean dark;
        private final UiTheme palette;

        Filename(Context context,UiTheme theme){
            super(context);this.dark=theme.dark;this.palette=theme;setSingleLine(true);
            setEllipsize(android.text.TextUtils.TruncateAt.END);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            android.graphics.PorterDuffXfermode cut=new android.graphics.PorterDuffXfermode(
                    android.graphics.PorterDuff.Mode.DST_OUT);
            leftMask.setXfermode(cut);rightMask.setXfermode(cut);
        }
        @Override protected void onSizeChanged(int width,int height,int oldWidth,int oldHeight){
            super.onSizeChanged(width,height,oldWidth,oldHeight);
            if(width<1||height<1)return;
            TextPaint lettering=new TextPaint(getPaint());
            float density=getResources().getDisplayMetrics().density;
            if(dark)lettering.setShadowLayer(1.4f*density,0,.85f*density,0xc1091432);
            int words=Math.max(1,(int)Math.ceil(Layout.getDesiredWidth(getText(),lettering))+2);
            // Normalize both axes before applying the viewport matrix. The pearl highlight
            // stays diagonal through each glyph rather than becoming a flat horizontal rainbow.
            gradient=new LinearGradient(.05f,.10f,.82f,.90f,palette.decorativeGradient(dark?DARK_PEARL:LIGHT_PEARL),
                    PEARL_STOPS,Shader.TileMode.CLAMP);
            lettering.setShader(gradient);
            line=StaticLayout.Builder.obtain(getText(),0,getText().length(),lettering,words)
                    .setIncludePad(false).setMaxLines(1).build();
            overflow=Math.max(0,words-width);
            still=overflow==0?line:StaticLayout.Builder.obtain(getText(),0,getText().length(),lettering,width)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).setMaxLines(1)
                    .setEllipsize(android.text.TextUtils.TruncateAt.END).build();
            rtl=line.getParagraphDirection(0)<0;
            feather=Math.min(width*.12f,16f*density);
            leftMask.setShader(new LinearGradient(0,0,feather,0,0xff000000,0x00000000,Shader.TileMode.CLAMP));
            rightMask.setShader(new LinearGradient(width-feather,0,width,0,0x00000000,0xff000000,Shader.TileMode.CLAMP));
            swipe=Math.max(1000L,Math.round(overflow*1000f/density/31f));
            resetMotion();
        }
        private void resetMotion(){
            began=android.os.SystemClock.uptimeMillis();offset=rtl?overflow:0;
            running=overflow>0&&ValueAnimator.areAnimatorsEnabled();
            invalidate();
        }
        @Override public void onWindowFocusChanged(boolean focus){
            super.onWindowFocusChanged(focus);
            if(focus)resetMotion();
        }
        private static float glide(float t){return t*.72f+t*t*(3f-2f*t)*.28f;}
        @Override protected void onDraw(Canvas canvas){
            if(line==null){super.onDraw(canvas);return;}
            if(running&&hasWindowFocus()&&isShown()){
                long phase=(android.os.SystemClock.uptimeMillis()-began)%(2*swipe+2*HOLD_MS);
                float progress;
                if(phase<HOLD_MS){
                    progress=0;postInvalidateDelayed(HOLD_MS-phase);
                }else if(phase<HOLD_MS+swipe){
                    progress=glide((phase-HOLD_MS)/(float)swipe);postInvalidateOnAnimation();
                }else if(phase<2*HOLD_MS+swipe){
                    progress=1;postInvalidateDelayed(2*HOLD_MS+swipe-phase);
                }else{
                    progress=1-glide((phase-2*HOLD_MS-swipe)/(float)swipe);postInvalidateOnAnimation();
                }
                offset=overflow*(rtl?1-progress:progress);
            }
            StaticLayout display=running?line:still;
            float clipOffset=running?offset:0;
            float left=running?-clipOffset:(getWidth()-display.getWidth())/2f;
            float top=(getHeight()-display.getHeight())/2f;
            canvas.save();
            canvas.clipRect(0,0,getWidth(),getHeight());
            int layer=running?canvas.saveLayer(0,0,getWidth(),getHeight(),null):-1;
            canvas.save();
            canvas.translate(left,top);
            gradientPosition.setScale(running?getWidth():display.getWidth(),Math.max(1,display.getHeight()));
            gradientPosition.postTranslate(clipOffset,0);
            gradient.setLocalMatrix(gradientPosition);
            display.draw(canvas);
            canvas.restore();
            if(layer>=0){
                fade(canvas,leftMask,0,feather,clipOffset);
                fade(canvas,rightMask,getWidth()-feather,getWidth(),overflow-clipOffset);
                canvas.restoreToCount(layer);
            }
            canvas.restore();
        }
        private void fade(Canvas canvas,android.graphics.Paint mask,float start,float end,float hidden){
            // Preserve complete first/last letters when resting at an end of the title.
            if(hidden<=0||feather<=0)return;
            mask.setAlpha(Math.round(244*Math.min(1,hidden/feather)));
            canvas.drawRect(start,0,end,getHeight(),mask);
        }
    }
}
