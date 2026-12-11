package dev.fastsearch.android;

import java.util.Locale;

/** Renderer-independent presentation, speed and single-pointer gesture rules. */
final class VideoControlsPolicy {
    static final int MIN_SPEED=50,MAX_SPEED=200,STEP=5;
    enum Aspect {
        FIT("Fit"),FILL("Fill"),STRETCH("Stretch");
        final String label;
        Aspect(String label){this.label=label;}
        Aspect next(){return values()[(ordinal()+1)%values().length];}
        static Aspect read(int value){return value>=0&&value<values().length?values()[value]:FIT;}
    }
    enum Axis { WAITING, BLOCKED, BRIGHTNESS, VOLUME }
    static int seekSide(float x,float width){
        if(width<=0||x<0||x>=width)return 0;
        return x<width*.43f?-1:x>width*.57f?1:0;
    }
    static int seekBy(int position,int duration,int side){
        if(duration<=0||side==0)return position;
        return (int)Math.max(0,Math.min(duration,position+(side<0?-10000L:10000L)));
    }
    static int rate(float value){return Float.isFinite(value)?snap(Math.round(value*100)):100;}
    static int snap(int value){return Math.max(MIN_SPEED,Math.min(MAX_SPEED,Math.round(value/(float)STEP)*STEP));}
    static String label(int value){
        return String.format(Locale.ROOT,"%.2f",snap(value)/100f).replaceAll("0+$","").replaceFirst("[.]$","")+"×";
    }
    static boolean canHide(boolean playing,boolean accessibility,boolean keyboardFocus,boolean touchActive,boolean busy){
        return playing&&!accessibility&&!keyboardFocus&&!touchActive&&!busy;
    }
    static final class Frame {
        final float width,height;
        Frame(float width,float height){this.width=width;this.height=height;}
    }
    /** Destination dimensions before the texture's center rotation, not decoder buffer dimensions. */
    static Frame frame(int viewWidth,int viewHeight,int videoWidth,int videoHeight,boolean rotated,Aspect aspect){
        if(viewWidth<=0||viewHeight<=0||videoWidth<=0||videoHeight<=0)return null;
        float finalVideoWidth=rotated?videoHeight:videoWidth, finalVideoHeight=rotated?videoWidth:videoHeight;
        if(aspect==Aspect.STRETCH)return rotated?new Frame(viewHeight,viewWidth):new Frame(viewWidth,viewHeight);
        float horizontal=viewWidth/finalVideoWidth,vertical=viewHeight/finalVideoHeight;
        float scale=aspect==Aspect.FILL?Math.max(horizontal,vertical):Math.min(horizontal,vertical);
        return new Frame(videoWidth*scale,videoHeight*scale);
    }
    static final class Gesture {
        private Axis axis=Axis.BLOCKED;
        private float x,y,slop,travel;
        private boolean left;
        Axis axis(){return axis;}
        void down(float x,float y,float width,float height,float leftEdge,float rightEdge,float slop,boolean enabled){
            this.x=x;this.y=y;this.slop=Math.max(1,slop);travel=Math.max(1,height*.62f);
            left=x<width/2;
            axis=enabled&&width>0&&height>0&&x>=leftEdge&&x<=width-rightEdge?Axis.WAITING:Axis.BLOCKED;
        }
        Axis move(float x,float y,boolean singlePointer){
            if(!singlePointer){axis=Axis.BLOCKED;return axis;}
            if(axis!=Axis.WAITING)return axis;
            float dx=Math.abs(x-this.x),dy=Math.abs(y-this.y);
            if(Math.max(dx,dy)<=slop)return axis;
            if(dy>dx*1.35f)axis=left?Axis.BRIGHTNESS:Axis.VOLUME;
            else if(dx>dy*1.35f||Math.max(dx,dy)>slop*2)axis=Axis.BLOCKED;
            return axis;
        }
        float value(float baseline,float y){return Math.max(0,Math.min(1,baseline+(this.y-y)/travel));}
        void cancel(){axis=Axis.BLOCKED;}
    }
}
