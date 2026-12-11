package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import androidx.core.graphics.ColorUtils;

/** Samples small edge regions and carries only their colors into the viewer chrome. */
final class MediaAmbientGlow {
    private MediaAmbientGlow() { }
    static final class Edges {
        final int[] tones;
        final Bitmap top,bottom;
        Edges(Bitmap source){
            tones=sample(source);
            top=softEdge(source,true);
            bottom=softEdge(source,false);
        }
    }
    static Edges neutral(UiTheme theme){
        Bitmap seed=Bitmap.createBitmap(24,12,Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas=new android.graphics.Canvas(seed);
        android.graphics.Paint paint=new android.graphics.Paint();
        paint.setShader(new android.graphics.LinearGradient(0,0,24,12,theme.decorativeGradient(theme.dark
                ?new int[]{0xff284268,0xff2a315e,0xff4c3765}
                :new int[]{0xffcedff0,0xffced8f4,0xffe7d4eb}),
                null,android.graphics.Shader.TileMode.CLAMP));
        canvas.drawRect(0,0,24,12,paint);
        Edges edges=new Edges(seed);
        seed.recycle();
        return edges;
    }
    private static Bitmap softEdge(Bitmap source,boolean top){
        int band=Math.max(1,source.getHeight()*3/8);
        int start=top?0:source.getHeight()-band;
        Bitmap soft=Bitmap.createBitmap(12,4,Bitmap.Config.ARGB_8888);
        android.graphics.Canvas c=new android.graphics.Canvas(soft);
        c.drawBitmap(source,new android.graphics.Rect(0,start,source.getWidth(),start+band),
                new android.graphics.Rect(0,0,12,4),
                new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
        Bitmap smooth=Bitmap.createScaledBitmap(soft,24,8,true);
        soft.recycle();
        return smooth;
    }
    static android.graphics.drawable.Drawable chrome(android.content.res.Resources resources,int base,
            int tone,Bitmap edge,boolean top,boolean dark){
        android.graphics.drawable.BitmapDrawable color=new android.graphics.drawable.BitmapDrawable(resources,edge);
        color.setGravity(android.view.Gravity.FILL);
        color.setFilterBitmap(true);
        int protection=tint(base,tone,dark?.16f:.08f);
        int shaded=(dark?0xb1000000:0xdb000000)|(protection&0x00ffffff);
        int lit=(dark?0x92000000:0xc8000000)|(protection&0x00ffffff);
        GradientDrawable scrim=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                top?new int[]{shaded,lit}:new int[]{lit,shaded});
        return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{color,scrim});
    }
    static int[] sample(Bitmap bitmap) {
        return new int[]{edge(bitmap,true),edge(bitmap,false)};
    }
    private static int edge(Bitmap bitmap,boolean top){
        int width=bitmap.getWidth(),height=bitmap.getHeight();
        double red=0,green=0,blue=0,weight=0;
        for(int y=0;y<5;y++)for(int x=0;x<12;x++){
            int py=Math.min(height-1,Math.round((top?.025f+.065f*y:.975f-.065f*y)*(height-1)));
            int px=Math.min(width-1,Math.round((x+.5f)*(width-1)/12f));
            int color=bitmap.getPixel(px,py);
            if(Color.alpha(color)<64)continue;
            int r=Color.red(color),g=Color.green(color),b=Color.blue(color);
            int high=Math.max(r,Math.max(g,b)),low=Math.min(r,Math.min(g,b));
            double relevance=(.2+(high-low)/255.0)*(1-y*.09)*(.5+high/255.0);
            red+=relevance*r;green+=relevance*g;blue+=relevance*b;weight+=relevance;
        }
        return weight<=0?Color.TRANSPARENT:Color.rgb((int)(red/weight),(int)(green/weight),(int)(blue/weight));
    }
    static int tint(int base,int color,float strength){
        return ColorUtils.blendARGB(base,ColorUtils.setAlphaComponent(color,255),strength*Color.alpha(color)/255f);
    }
    static GradientDrawable field(int base,int[] tones,boolean dark){
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{
                tint(base,tones[0],dark?.37f:.24f),
                base,
                tint(base,tones[1],dark?.35f:.22f)});
    }
}
