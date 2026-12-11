package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextDirectionHeuristics;

final class ScanMark {
    final Bitmap image;
    final float x,y,size,opacity;
    ScanMark(Bitmap image,float x,float y,float size,float opacity){
        this.image=image;this.x=x;this.y=y;this.size=size;this.opacity=opacity;
    }
    ScanMarkPlacement placement(){return ScanMarkPlacement.at(x,y,size,image.getWidth(),image.getHeight());}
    void draw(Canvas canvas){
        ScanMarkPlacement pos=placement();
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        paint.setAlpha(Math.round(255*(.15f+.85f*ScanMarkPlacement.unit(opacity))));
        canvas.drawBitmap(image,null,new RectF(pos.left,pos.top,pos.left+pos.width,pos.top+pos.height),paint);
    }
    static Bitmap text(String input){
        String value=input.trim();
        if(value.isEmpty()||value.length()>64||value.codePoints().anyMatch(c->Character.isISOControl(c)||c==0x2028||c==0x2029))
            throw new IllegalArgumentException("Enter 1–64 characters on one line.");
        TextPaint paint=new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.BLACK);paint.setTextSize(65);
        float preferred=Layout.getDesiredWidth(value,paint);
        if(preferred>860)paint.setTextSize(65*860/preferred);
        int width=Math.min(900,Math.max(16,(int)Math.ceil(Layout.getDesiredWidth(value,paint))+22));
        StaticLayout layout=StaticLayout.Builder.obtain(value,0,value.length(),paint,width-16)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(true).setMaxLines(1).build();
        Bitmap image=Bitmap.createBitmap(width,layout.getHeight()+16,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(image);canvas.translate(8,8);layout.draw(canvas);
        return image;
    }
}
