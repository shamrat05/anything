package dev.fastsearch.android;

/** Bounded crop + light-paper extraction; no Android or image ownership assumptions. */
final class ScanLiftPixels {
    static final int MAX_PIXELS=240_000;
    private ScanLiftPixels(){}
    static final class Crop {
        final int left,top,right,bottom;
        Crop(int left,int top,int right,int bottom){this.left=left;this.top=top;this.right=right;this.bottom=bottom;}
        int width(){return right-left;}
        int height(){return bottom-top;}
    }
    static Crop crop(int w,int h,int left,int top,int right,int bottom){
        if(w<=0||h<=0||(long)w*h>MAX_PIXELS)throw new IllegalArgumentException("Invalid mark image");
        int x0=w*clamp(left,0,90)/100,y0=h*clamp(top,0,90)/100;
        int x1=Math.max(x0+1,w-w*clamp(right,0,90)/100);
        int y1=Math.max(y0+1,h-h*clamp(bottom,0,90)/100);
        return new Crop(x0,y0,x1,y1);
    }
    static int[] extract(int[] input,int width,int height,Crop crop,boolean remove,int threshold){
        if(width<=0||height<=0||(long)width*height>MAX_PIXELS||input.length!=width*height
                ||crop.left<0||crop.top<0||crop.right>width||crop.bottom>height||crop.width()<1||crop.height()<1)
            throw new IllegalArgumentException("Invalid crop");
        int[] result=new int[crop.width()*crop.height()];
        int at=0,cut=clamp(threshold,0,180);
        for(int y=crop.top;y<crop.bottom;y++)for(int x=crop.left;x<crop.right;x++){
            int pixel=input[y*width+x];
            result[at++]=remove?lift(pixel,cut):pixel;
        }
        return result;
    }
    private static int lift(int pixel,int cutoff){
        int originalAlpha=pixel>>>24;
        if(originalAlpha==0)return 0;
        int r=(pixel>>>16)&255,g=(pixel>>>8)&255,b=pixel&255;
        int shade=255-Math.min(r,Math.min(g,b));
        if(shade<=cutoff)return 0;
        int ink=Math.min(255,shade*3);
        int feather=Math.min(255,(shade-cutoff)*14);
        int alpha=(ink*feather*originalAlpha+32512)/65025;
        if(alpha==0)return 0;
        // Approximate unmixed color against white to avoid a light halo.
        return alpha<<24|unmix(r,ink)<<16|unmix(g,ink)<<8|unmix(b,ink);
    }
    private static int unmix(int channel,int coverage){
        return clamp(255-((255-channel)*255+coverage/2)/coverage,0,255);
    }
    private static int clamp(int n,int lo,int hi){return Math.max(lo,Math.min(hi,n));}
    static boolean hasTransparency(int[] pixels){
        for(int pixel:pixels)if((pixel>>>24)<255)return true;
        return false;
    }
    static boolean hasVisibleInk(int[] pixels){
        for(int color:pixels)if((color>>>24)>=8)return true;
        return false;
    }
}
