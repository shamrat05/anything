package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

/** A decorative outline glint for the logical start of the search field. */
final class SearchAccentWash extends View {
    private static final int SPECK_COUNT=30;
    private final float density;
    private final int color;
    /** The studio look has a clean field: no specks, and the glint only while typing. */
    private final boolean plain;
    private final Paint outlinePaint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint speckPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outline=new Path();
    private final float[] specks=new float[SPECK_COUNT*4];
    private ValueAnimator focusAnimation;
    private ValueAnimator typingAnimation;
    private boolean focused;
    private float focusLevel;
    private float typingLevel;

    public SearchAccentWash(Context context){
        this(context,UiTheme.resolve(context));
    }

    SearchAccentWash(Context context,UiTheme theme){
        super(context);
        density=getResources().getDisplayMetrics().density;
        color=theme.glyphInk();
        plain=theme.expressive;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFocusable(false);
        setClickable(false);
        outlinePaint.setStyle(Paint.Style.STROKE);
        outlinePaint.setStrokeCap(Paint.Cap.ROUND);
        outlinePaint.setStrokeWidth(density);
        speckPaint.setColor(color);
    }

    void focus(boolean hasFocus){
        if(hasFocus==focused)return;
        focused=hasFocus;
        if(focusAnimation!=null){focusAnimation.cancel();focusAnimation=null;}
        if(!hasFocus&&typingAnimation!=null){
            typingAnimation.cancel();
            typingAnimation=null;
            typingLevel=0f;
        }
        float target=hasFocus?1f:0f;
        if(!motionEnabled()){
            focusLevel=target;
            invalidate();
            return;
        }
        focusAnimation=ValueAnimator.ofFloat(focusLevel,target);
        focusAnimation.setDuration(220L);
        focusAnimation.addUpdateListener(animator->{
            focusLevel=(float)animator.getAnimatedValue();
            invalidate();
        });
        focusAnimation.start();
    }

    void typed(){
        if(!focused||!motionEnabled())return;
        if(typingAnimation!=null)typingAnimation.cancel();
        // Start at the current intensity so rapid typing never flashes.
        typingAnimation=ValueAnimator.ofFloat(typingLevel,1f,0f);
        typingAnimation.setDuration(360L);
        typingAnimation.addUpdateListener(animator->{
            typingLevel=(float)animator.getAnimatedValue();
            invalidate();
        });
        typingAnimation.start();
    }

    private boolean motionEnabled(){
        return isAttachedToWindow()&&isShown()&&ValueAnimator.areAnimatorsEnabled();
    }

    @Override protected void onDetachedFromWindow(){
        if(focusAnimation!=null){focusAnimation.cancel();focusAnimation=null;}
        if(typingAnimation!=null){typingAnimation.cancel();typingAnimation=null;}
        focusLevel=focused?1f:0f;
        typingLevel=0f;
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int width,int height,int oldWidth,int oldHeight){
        super.onSizeChanged(width,height,oldWidth,oldHeight);
        outline.reset();
        float extent=Math.min(width,116f*density);
        float radius=Math.min(height*.5f,24f*density);
        if(extent<=radius||radius<=density)return;
        float inset=density*.5f;
        // Match the search field’s 24dp corner, then fade along its top stroke.
        outline.moveTo(inset,radius);
        outline.arcTo(inset,inset,2f*radius-inset,2f*radius-inset,180f,90f,false);
        outline.lineTo(extent,inset);
        outlinePaint.setShader(new LinearGradient(
                0f,radius*.48f,extent,0f,
                color,Color.argb(0,Color.red(color),Color.green(color),Color.blue(color)),
                Shader.TileMode.CLAMP));
        for(int i=0;i<SPECK_COUNT;i++){
            float seed=noise(i*4+1);
            float distance=(.04f+.94f*seed*seed)*(extent+radius*.54f);
            float depth=(1.2f+noise(i*4+2)*3.5f)*density;
            float arc=(float)(radius*Math.PI/2.0);
            float x,y;
            if(distance<arc){
                float angle=180f+90f*distance/arc;
                x=radius+(radius-depth)*(float)Math.cos(Math.toRadians(angle));
                y=radius+(radius-depth)*(float)Math.sin(Math.toRadians(angle));
            }else{
                x=Math.min(extent,radius+distance-arc);
                y=depth;
            }
            int offset=i*4;
            specks[offset]=x;
            specks[offset+1]=y;
            specks[offset+2]=(.22f+noise(i*4+3)*.38f)*density;
            specks[offset+3]=(1f-x/extent)*(.35f+noise(i*4+4)*.65f);
        }
    }

    private static float noise(int value){
        int bits=value*0x9e3779b9;
        bits^=bits>>>16;
        bits*=0x7feb352d;
        bits^=bits>>>15;
        return (bits&0xffff)/65535f;
    }

    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        if(outline.isEmpty())return;
        int save=canvas.save();
        if(getLayoutDirection()==LAYOUT_DIRECTION_RTL){
            canvas.translate(getWidth(),0f);
            canvas.scale(-1f,1f);
        }
        if(plain&&focusLevel==0f){canvas.restoreToCount(save);return;}
        outlinePaint.setAlpha(Math.round((plain?0f:32f)+49f*focusLevel+24f*typingLevel));
        canvas.drawPath(outline,outlinePaint);
        if(plain){canvas.restoreToCount(save);return;}
        float strength=27f+48f*focusLevel+26f*typingLevel;
        for(int i=0;i<specks.length;i+=4){
            speckPaint.setAlpha(Math.round(strength*specks[i+3]));
            canvas.drawCircle(specks[i],specks[i+1],specks[i+2],speckPaint);
        }
        canvas.restoreToCount(save);
    }
}
