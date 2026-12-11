package dev.fastsearch.android;

/** Geometry and allocation policy, independent from Android's bitmap implementation. */
final class ImageEditPlan {
    static final int MAX_EDGE=4096, MAX_PIXELS=6_000_000, PREVIEW_EDGE=640;
    private ImageEditPlan(){}
    static final int UNIT=1000;
    static final class Crop {
        static final int MIN=25;
        static final Crop FULL=new Crop(0,0,UNIT,UNIT);
        final int left,top,right,bottom;
        Crop(int left,int top,int right,int bottom){
            if(left<0||top<0||right>UNIT||bottom>UNIT||right-left<MIN||bottom-top<MIN)
                throw new IllegalArgumentException("Invalid crop");
            this.left=left;this.top=top;this.right=right;this.bottom=bottom;
        }
        int width(){return right-left;}
        int height(){return bottom-top;}
        Crop rotate(){return new Crop(UNIT-bottom,left,UNIT-top,right);}
        Crop flip(boolean horizontal){return horizontal?new Crop(UNIT-right,top,UNIT-left,bottom)
                :new Crop(left,UNIT-bottom,right,UNIT-top);}
        @Override public boolean equals(Object value){
            if(!(value instanceof Crop))return false;
            Crop c=(Crop)value;return left==c.left&&top==c.top&&right==c.right&&bottom==c.bottom;
        }
        @Override public int hashCode(){return (((left*31)+top)*31+right)*31+bottom;}
    }

    static final class Edit {
        static final Edit ORIGINAL=new Edit(0,false,false,0,Crop.FULL,0,0,0,0,0,92);
        final int turn,straighten,brightness,contrast,saturation,warmth,edge,quality;
        final boolean flipX,flipY;
        final Crop crop;
        Edit(int turn,boolean flipX,boolean flipY,int straighten,Crop crop,
             int brightness,int contrast,int saturation,int warmth,int edge,int quality){
            if(turn<0||turn>3||straighten<-25||straighten>25||crop==null||edge<0||edge>MAX_EDGE
                    ||quality<55||quality>100||!amount(brightness)||!amount(contrast)||!amount(saturation)||!amount(warmth))
                throw new IllegalArgumentException("Invalid image edit");
            this.turn=turn;this.flipX=flipX;this.flipY=flipY;this.straighten=straighten;this.crop=crop;
            this.brightness=brightness;this.contrast=contrast;this.saturation=saturation;this.warmth=warmth;
            this.edge=edge;this.quality=quality;
        }
        private static boolean amount(int value){return value>=-100&&value<=100;}
        Edit rotate(){return new Edit((turn+1)&3,flipY,flipX,straighten,crop.rotate(),
                brightness,contrast,saturation,warmth,edge,quality);}
        Edit mirror(boolean x){return new Edit(turn,flipX^x,flipY^!x,-straighten,crop.flip(x),
                brightness,contrast,saturation,warmth,edge,quality);}
        Edit straighten(int value){return new Edit(turn,flipX,flipY,value,crop,
                brightness,contrast,saturation,warmth,edge,quality);}
        Edit crop(Crop value){return new Edit(turn,flipX,flipY,straighten,value,
                brightness,contrast,saturation,warmth,edge,quality);}
        Edit tone(int light,int contrast,int saturation,int warmth){return new Edit(turn,flipX,flipY,straighten,crop,
                light,contrast,saturation,warmth,edge,quality);}
        Edit export(int size,int quality){return new Edit(turn,flipX,flipY,straighten,crop,
                brightness,contrast,saturation,warmth,size,quality);}
        @Override public boolean equals(Object value){
            if(!(value instanceof Edit))return false;
            Edit e=(Edit)value;return turn==e.turn&&flipX==e.flipX&&flipY==e.flipY&&straighten==e.straighten
                    &&crop.equals(e.crop)&&brightness==e.brightness&&contrast==e.contrast&&saturation==e.saturation
                    &&warmth==e.warmth&&edge==e.edge&&quality==e.quality;
        }
        @Override public int hashCode(){
            return java.util.Objects.hash(turn,flipX,flipY,straighten,crop,brightness,contrast,saturation,warmth,edge,quality);
        }
    }

    static int[] oriented(int width,int height,int orientation,int turn){
        return (((orientation>=5&&orientation<=8?1:0)^turn)&1)==0?new int[]{width,height}:new int[]{height,width};
    }

    static int[] cropped(int width,int height,Crop crop){
        return new int[]{scaled(width,UNIT,crop.width()),scaled(height,UNIT,crop.height())};
    }
    static int[] output(int width,int height,Edit edit,boolean preview){
        int[] crop=cropped(width,height,edit.crop);
        int limit=maxEdge(crop[0],crop[1]);
        int edge=edit.edge==0?limit:Math.min(edit.edge,limit);
        if(preview)edge=Math.min(PREVIEW_EDGE,edge);
        return dimensions(crop[0],crop[1],edge,0);
    }

    static Crop centered(int width,int height,double aspect){
        if(width<1||height<1||!Double.isFinite(aspect)||aspect<=0)return Crop.FULL;
        double original=width/(double)height;
        int w=UNIT,h=UNIT;
        if(aspect<original)w=(int)Math.round(UNIT*aspect/original);
        else if(aspect>original)h=(int)Math.round(UNIT*original/aspect);
        // A tiny sliver is hard to adjust. No silent substitution for an impossible preset.
        if(w<Crop.MIN||h<Crop.MIN)return null;
        int left=(UNIT-w)/2,top=(UNIT-h)/2;
        return new Crop(left,top,left+w,top+h);
    }

    static int decodeEdge(int[] changed,int[] out,Crop crop){
        double scale=Math.max(out[0]*UNIT/(double)(changed[0]*crop.width()),
                out[1]*UNIT/(double)(changed[1]*crop.height()));
        return Math.max(1,(int)Math.min(MAX_EDGE,Math.ceil(Math.max(changed[0],changed[1])*scale)));
    }

    static double straightenScale(int width,int height,int angle){
        double radians=Math.toRadians(Math.abs(angle));
        return Math.cos(radians)+Math.sin(radians)*Math.max(width/(double)height,height/(double)width);
    }

    /** RGBA color matrix with centered contrast and luma-preserving saturation weights. */
    static float[] tone(Edit edit){
        float gain=1+edit.contrast*.006f,sat=1+edit.saturation*.01f;
        float r=(1-sat)*.213f,g=(1-sat)*.715f,b=(1-sat)*.072f;
        float offset=127.5f*(1-gain)+edit.brightness*.8f,warm=edit.warmth*.35f;
        return new float[]{gain*(r+sat),gain*g,gain*b,0,offset+warm,
                gain*r,gain*(g+sat),gain*b,0,offset,
                gain*r,gain*g,gain*(b+sat),0,offset-warm,
                0,0,0,1,0};
    }


    static int maxEdge(int width,int height){
        int longEdge=Math.max(width,height);
        int trial=Math.min(MAX_EDGE,longEdge);
        int shorter=Math.min(width,height);
        while((long)trial*scaled(shorter,longEdge,trial)>MAX_PIXELS)trial--;
        return trial;
    }

    static int[] dimensions(int width,int height,int edge,int quarterTurns){
        int longest=Math.max(width,height);
        int w=scaled(width,longest,edge),h=scaled(height,longest,edge);
        return (quarterTurns&1)==0?new int[]{w,h}:new int[]{h,w};
    }

    static int sample(int width,int height,int targetEdge){
        int sample=1,longest=Math.max(width,height);
        while(longest/(sample*2)>=targetEdge)sample*=2;
        while(ceil(width,sample)*ceil(height,sample)>MAX_PIXELS||ceil(longest,sample)>MAX_EDGE)sample*=2;
        return sample;
    }

    private static int scaled(int side,int longest,int target){
        return Math.max(1,(int)Math.round(side*(double)target/longest));
    }

    private static long ceil(int size,int sample){return ((long)size+sample-1)/sample;}
}
