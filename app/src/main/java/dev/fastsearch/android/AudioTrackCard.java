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
        title.setTextColor(theme.ink);title.setTextSize(23);
        title.setTypeface(getResources().getFont(R.font.inter_semibold));
        FrameLayout.LayoutParams placement=new FrameLayout.LayoutParams(-1,dp(44),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        placement.leftMargin=placement.rightMargin=dp(24);
        addView(title,placement);
        artist=new TextView(context);artist.setTextSize(14);artist.setTextColor(theme.muted);
        artist.setTypeface(getResources().getFont(R.font.inter));artist.setGravity(Gravity.CENTER);
        artist.setSingleLine(true);artist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        FrameLayout.LayoutParams below=new FrameLayout.LayoutParams(-1,-2,Gravity.TOP);
        below.leftMargin=below.rightMargin=dp(32);addView(artist,below);
        int tone=theme.keyActionFill();
        coverPlate=new CookieShape(androidx.core.graphics.ColorUtils.blendARGB(theme.expressive?theme.container:theme.dark?0xFF1D1D20:0xFFE6E6EA,tone,theme.dark?.34f:.26f),8);
        note=context.getDrawable(R.drawable.ic_audio).mutate();note.setTint(androidx.core.graphics.ColorUtils.blendARGB(tone,theme.dark?0xFFFFFFFF:0xFF101418,theme.dark?.35f:.3f));
    }
    private final TextView artist;
    private final CookieShape coverPlate;
    private final android.graphics.drawable.Drawable note;
    private final android.graphics.Rect cover=new android.graphics.Rect();
    private final android.graphics.Paint coverPaint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG|android.graphics.Paint.FILTER_BITMAP_FLAG);
    private android.graphics.Bitmap artwork;
    private float bandsTop,bandsHeight;
    private final UiTheme theme;
    private android.graphics.Paint glow;
    private android.graphics.Shader bars;
    private final android.graphics.Paint bandPaint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
    private final TrackSpectrum spectrum=new TrackSpectrum();
    private final float[] bandLevels=new float[TrackSpectrum.BANDS];
    private final java.util.function.LongSupplier clock;
    private boolean closed;
    void start(java.io.FileDescriptor descriptor){loadTags(descriptor);spectrum.start(descriptor);invalidate();}
    @Override public void close(){closed=true;spectrum.close();}
    /** Embedded cover and artist, read through a separate file handle so playback never seeks with it. */
    private void loadTags(java.io.FileDescriptor descriptor){
        final int number;
        final android.os.ParcelFileDescriptor held;
        try{held=android.os.ParcelFileDescriptor.dup(descriptor);number=held.getFd();}catch(java.io.IOException unavailable){return;}
        Thread reader=new Thread(()->{
            android.media.MediaMetadataRetriever tags=new android.media.MediaMetadataRetriever();
            try(android.os.ParcelFileDescriptor source=held;
                java.io.FileInputStream own=new java.io.FileInputStream("/proc/self/fd/"+number)){
                tags.setDataSource(own.getFD());
                String title=tags.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE);
                String by=tags.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ARTIST);
                byte[] picture=tags.getEmbeddedPicture();
                android.graphics.Bitmap image=null;
                if(picture!=null){
                    android.graphics.BitmapFactory.Options size=new android.graphics.BitmapFactory.Options();
                    size.inJustDecodeBounds=true;android.graphics.BitmapFactory.decodeByteArray(picture,0,picture.length,size);
                    size.inSampleSize=1;while(Math.min(size.outWidth,size.outHeight)/(size.inSampleSize*2)>=720)size.inSampleSize*=2;
                    size.inJustDecodeBounds=false;image=android.graphics.BitmapFactory.decodeByteArray(picture,0,picture.length,size);
                }
                android.graphics.Bitmap found=image;
                post(()->{
                    if(closed)return;
                    if(by!=null&&!by.trim().isEmpty())artist.setText(title==null||title.trim().isEmpty()?by.trim():title.trim()+"  \u00b7  "+by.trim());
                    if(found!=null){artwork=found;fitArtwork();}
                    invalidate();
                });
            }catch(java.io.IOException|RuntimeException|OutOfMemoryError noTags){/* The plain card is complete without tags. */}
            finally{try{tags.release();}catch(java.io.IOException|RuntimeException ignored){}}
        },"track-tags");
        reader.setPriority(Thread.MIN_PRIORITY);reader.start();
    }
    private void fitArtwork(){
        if(artwork==null||cover.isEmpty())return;
        android.graphics.BitmapShader image=new android.graphics.BitmapShader(artwork,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);
        float scale=Math.max(cover.width()/(float)artwork.getWidth(),cover.height()/(float)artwork.getHeight());
        android.graphics.Matrix fit=new android.graphics.Matrix();fit.setScale(scale,scale);
        fit.postTranslate(cover.exactCenterX()-artwork.getWidth()*scale/2,cover.exactCenterY()-artwork.getHeight()*scale/2);
        image.setLocalMatrix(fit);coverPaint.setShader(image);
    }
    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){
        super.onSizeChanged(w,h,oldW,oldH);
        if(w<1||h<1)return;
        // The player panel covers the lower part; keep the cover, words and spectrum above it.
        int free=Math.max(dp(160),h-dp(168)),words=dp(76),bands=Math.min(dp(84),Math.round(free*.18f));
        int edge=Math.max(dp(64),Math.min(Math.round(w*.74f),free-words-bands-dp(48)));
        int top=Math.max(dp(10),(free-edge-words-bands-dp(28))/2);
        cover.set((w-edge)/2,top,(w+edge)/2,top+edge);
        coverPlate.setBounds(cover);
        int inset=Math.round(edge*.33f);note.setBounds(cover.left+inset,cover.top+inset,cover.right-inset,cover.bottom-inset);
        getChildAt(0).setTranslationY(cover.bottom+dp(18));
        artist.setTranslationY(cover.bottom+dp(60));
        bandsTop=cover.bottom+dp(18)+words;bandsHeight=bands;
        int tone=theme.keyActionFill();
        glow=new android.graphics.Paint();
        glow.setShader(new android.graphics.RadialGradient(w*.5f,cover.exactCenterY(),Math.max(w,h)*.6f,
                (tone&0x00ffffff)|(theme.dark?0x2B000000:0x24000000),tone&0x00ffffff,Shader.TileMode.CLAMP));
        bars=new android.graphics.LinearGradient(0,bandsTop,0,bandsTop+bandsHeight,tone,
                androidx.core.graphics.ColorUtils.blendARGB(tone,theme.surface,.45f),Shader.TileMode.CLAMP);
        fitArtwork();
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
        if(artwork!=null&&coverPaint.getShader()!=null)
            canvas.drawRoundRect(cover.left,cover.top,cover.right,cover.bottom,dp(36),dp(36),coverPaint);
        else{coverPlate.draw(canvas);note.draw(canvas);}
        float w=getWidth(),center=bandsTop+bandsHeight/2,step=w*.76f/bandLevels.length;
        float width=Math.max(2,step*.46f);
        bandPaint.setShader(bars);
        for(int i=0;i<bandLevels.length;i++){
            float value=actual==null?0:actual.bands[i];
            bandLevels[i]+=(value-bandLevels[i])*(value>bandLevels[i]?.76f:.33f);
            float high=Math.max(width/2,bandsHeight/2*bandLevels[i]),x=w*.12f+step*(i+.5f);
            canvas.drawRoundRect(x-width/2,center-high,x+width/2,center+high,width/2,width/2,bandPaint);
        }
        if(!closed&&isShown()&&hasWindowFocus())postInvalidateDelayed(54);
    }

    private int dp(int value){return DesignSystem.dp(getContext(),value);}

    private static final class Filename extends TextView{
        private static final float[] PEARL_STOPS={0f,.16f,.34f,.49f,.63f,.81f,1f};
        private static final int[] DARK_PEARL={0xffd9d9de,0xffffffff,0xffffffff,0xfff3f3f6,0xffffffff,0xfff3f3f6,0xffd9d9de};
        private static final int[] LIGHT_PEARL={0xff2b2b2f,0xff151517,0xff151517,0xff1f1f23,0xff151517,0xff1f1f23,0xff2b2b2f};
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
            // Contrast comes from the solid lettering, not a drop shadow.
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
