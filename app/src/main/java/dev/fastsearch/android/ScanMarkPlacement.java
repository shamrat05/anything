package dev.fastsearch.android;

/** Native-independent placement on the actual Letter paper, not the underlying image. */
final class ScanMarkPlacement {
    static final float WIDTH=612,HEIGHT=792,INSET=12;
    final float left,top,width,height;
    private ScanMarkPlacement(float left,float top,float width,float height){
        this.left=left;this.top=top;this.width=width;this.height=height;
    }
    static ScanMarkPlacement at(float x,float y,float size,int imageWidth,int imageHeight){
        if(imageWidth<1||imageHeight<1)throw new IllegalArgumentException("Empty mark");
        float width=WIDTH*(.08f+.78f*unit(size)),height=width*imageHeight/imageWidth;
        if(height>HEIGHT*.84f){width*=HEIGHT*.84f/height;height=HEIGHT*.84f;}
        return new ScanMarkPlacement(INSET+(WIDTH-2*INSET-width)*unit(x),
                INSET+(HEIGHT-2*INSET-height)*unit(y),width,height);
    }
    float xForCenter(float x){return unit((x-INSET-width/2)/(WIDTH-2*INSET-width));}
    float yForCenter(float y){return unit((y-INSET-height/2)/(HEIGHT-2*INSET-height));}
    static float unit(float f){return Float.isNaN(f)?0:Math.max(0,Math.min(1,f));}
}
