package dev.fastsearch.android;

/** Pixel-independent scan recipe. Coordinates refer to the EXIF-oriented photo before user rotation. */
final class ScanPageTuning {
    static final int SCALE=1000, MAX_INSET=750, DEFAULT_THRESHOLD=165;
    enum Mode{
        ORIGINAL("Original"), COLOR("Color cleanup"), GRAY("Grayscale"), BW("Black & white");
        final String label;Mode(String label){this.label=label;}
    }
    static final Recipe ORIGINAL=new Recipe(Mode.ORIGINAL,0,DEFAULT_THRESHOLD,0,0,0,0);
    static final class Recipe{
        final Mode mode;
        final int contrast,threshold,left,top,right,bottom;
        final ScanPerspective.Quad corners;
        Recipe(Mode mode,int contrast,int threshold,int left,int top,int right,int bottom){
            this(mode,contrast,threshold,left,top,right,bottom,null);
        }
        Recipe(Mode mode,int contrast,int threshold,int left,int top,int right,int bottom,ScanPerspective.Quad corners){
            this.corners=corners!=null&&!corners.fullFrame()?corners:null;
            this.mode=mode;this.contrast=Math.max(0,Math.min(60,contrast));
            this.threshold=Math.max(1,Math.min(254,threshold));
            this.left=corners==null?clampInset(left):0;this.top=corners==null?clampInset(top):0;
            this.right=corners==null?Math.min(MAX_INSET-this.left,clampInset(right)):0;
            this.bottom=corners==null?Math.min(MAX_INSET-this.top,clampInset(bottom)):0;
        }
        boolean cropped(){return corners!=null||left+top+right+bottom!=0;}
        boolean straightened(){return corners!=null;}
        boolean unchanged(){return !cropped()&&mode==Mode.ORIGINAL;}
        Pixels pixels(int w,int h){
            if(w<1||h<1)throw new IllegalArgumentException("Scan is empty.");
            int x=(int)((long)left*w/SCALE),y=(int)((long)top*h/SCALE);
            int endX=w-(int)((long)right*w/SCALE),endY=h-(int)((long)bottom*h/SCALE);
            return new Pixels(x,y,Math.max(x+1,endX),Math.max(y+1,endY));
        }
    }
    static final class Pixels{
        final int l,t,r,b;
        Pixels(int l,int t,int r,int b){this.l=l;this.t=t;this.r=r;this.b=b;}
        int width(){return r-l;}int height(){return b-t;}
    }
    private static int clampInset(int amount){return Math.min(MAX_INSET,Math.max(0,amount));}
    private static int clamp8(int amount){return Math.min(255,Math.max(0,amount));}
    private static int flatten(int part,int alpha){return (part*alpha+255*(255-alpha)+127)/255;}
    private static int contrast(int level,int amount){
        // Symmetric linear contrast around a neutral midtone. No hue transform.
        return clamp8(128+Math.round((level-128)*(1f+amount/100f)));
    }
    static int luminance(int pixel){
        int a=pixel>>>24,r=flatten(pixel>>>16&255,a),g=flatten(pixel>>>8&255,a),b=flatten(pixel&255,a);
        return (54*r+183*g+19*b+128)>>>8;
    }
    static int apply(int pixel,Recipe recipe){
        if(recipe.mode==Mode.ORIGINAL)return pixel;
        if(recipe.mode==Mode.COLOR){
            int a=pixel>>>24;
            int r=contrast(flatten(pixel>>>16&255,a),recipe.contrast);
            int g=contrast(flatten(pixel>>>8&255,a),recipe.contrast);
            int b=contrast(flatten(pixel&255,a),recipe.contrast);
            return 0xff000000|(r<<16)|(g<<8)|b;
        }
        int gray=contrast(luminance(pixel),recipe.contrast);
        if(recipe.mode==Mode.BW)gray=gray>=recipe.threshold?255:0;
        return 0xff000000|(gray<<16)|(gray<<8)|gray;
    }

    /** Conservative suggestion only: all four edges must separate a bright rectangle from a dark border. */
    static int[] suggest(int[] pixels,int w,int h){
        if(w<30||h<30||(long)w*h>100_000||pixels==null||pixels.length!=w*h)return null;
        int[] across=new int[h],down=new int[w];
        int x0=w/5,x1=w-x0,y0=h/5,y1=h-y0;
        for(int y=0;y<h;y++)for(int x=0;x<w;x++)if(luminance(pixels[y*w+x])>=174){
            if(x>=x0&&x<x1)across[y]++;
            if(y>=y0&&y<y1)down[x]++;
        }
        int top=transition(across,x1-x0,false),bottom=transition(across,x1-x0,true);
        int left=transition(down,y1-y0,false),right=transition(down,y1-y0,true);
        if(top<0||bottom<0||left<0||right<0)return null;
        int r=w-right,b=h-bottom;
        if(r-left<w*0.45f||b-top<h*0.45f)return null;
        if(!border(pixels,w,h,left,top,r,b))return null;
        // Leave one sample pixel of paper boundary/context rather than cutting into its edge.
        return new int[]{(left-1)*SCALE/w,(top-1)*SCALE/h,(right-1)*SCALE/w,(bottom-1)*SCALE/h};
    }
    private static int transition(int[] guide,int samples,boolean reverse){
        int size=guide.length;
        for(int i=Math.max(2,size/32);i<=size*3/10;i++){
            boolean bright=true,dark=true;
            int window=Math.max(2,Math.min(size/24,Math.min(i,size-i)));
            for(int j=0;j<window;j++){
                int inner=i+j,outer=i-j-1;
                bright&=guide[reverse?size-1-inner:inner]*10>=samples*7;
                dark&=guide[reverse?size-1-outer:outer]*10<=samples*2;
            }
            if(bright&&dark)return i;
        }
        return -1;
    }
    private static boolean border(int[] pixels,int w,int h,int l,int t,int r,int b){
        // Reject a cross/stripes on a dark field, and a light rectangle with no four-sided exterior.
        int step=Math.max(1,Math.min(w,h)/120),edge=Math.max(1,Math.min(w,h)/100);
        int[] inside=new int[4],outside=new int[4],samples=new int[4];
        for(int x=l+edge;x<r-edge;x+=step){
            edgeSample(pixels[(t+edge)*w+x],pixels[(t-edge)*w+x],0,inside,outside,samples);
            edgeSample(pixels[(b-1-edge)*w+x],pixels[(b-1+edge)*w+x],1,inside,outside,samples);
        }
        for(int y=t+edge;y<b-edge;y+=step){
            edgeSample(pixels[y*w+l+edge],pixels[y*w+l-edge],2,inside,outside,samples);
            edgeSample(pixels[y*w+r-1-edge],pixels[y*w+r-1+edge],3,inside,outside,samples);
        }
        for(int i=0;i<4;i++)if(samples[i]<8||inside[i]*10<samples[i]*8||outside[i]*10>samples[i]*2)return false;
        // Require consistent bright corners just inside the suggested paper rectangle.
        int x=l+edge,y=t+edge,z=r-1-edge,v=b-1-edge;
        return luminance(pixels[y*w+x])>=174&&luminance(pixels[y*w+z])>=174
                &&luminance(pixels[v*w+x])>=174&&luminance(pixels[v*w+z])>=174;
    }
    private static void edgeSample(int inner,int outer,int side,int[] inside,int[] outside,int[] samples){
        samples[side]++;
        if(luminance(inner)>=174)inside[side]++;
        if(luminance(outer)>=139)outside[side]++;
    }
    private ScanPageTuning(){}
}
