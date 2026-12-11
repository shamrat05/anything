package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.function.Consumer;

/** Framing overlay over the entire transformed preview, in recipe-normalized coordinates. */
final class ImageCropView extends View {
    private static final int LEFT=1, TOP=2, RIGHT=4, BOTTOM=8, MOVE=16;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final RectF photo=new RectF(),frame=new RectF();
    private final float density;
    private Bitmap bitmap;
    private ImageEditPlan.Crop crop=ImageEditPlan.Crop.FULL,start;
    private Consumer<ImageEditPlan.Crop> changed;
    private int handle;
    private float downX,downY;

    ImageCropView(Context context){
        super(context);
        density=getResources().getDisplayMetrics().density;
        setContentDescription("Crop preview. Drag edges or corners to resize, or drag inside to move. Use Adjust edges for buttons and sliders.");
        setFocusable(true);
        setBackgroundColor(UiTheme.resolve(context).chrome);
    }
    void listener(Consumer<ImageEditPlan.Crop> listener){changed=listener;}
    void show(Bitmap image,ImageEditPlan.Crop value){bitmap=image;crop=value;layout();invalidate();}
    void crop(ImageEditPlan.Crop value){crop=value;layout();invalidate();}

    @Override protected void onSizeChanged(int w,int h,int oldW,int oldH){layout();}
    private void layout(){
        if(bitmap==null||bitmap.isRecycled()||getWidth()<1||getHeight()<1){photo.setEmpty();frame.setEmpty();return;}
        float margin=14*density;
        float fit=Math.min(Math.max(1,getWidth()-2*margin)/bitmap.getWidth(),
                Math.max(1,getHeight()-2*margin)/bitmap.getHeight());
        float width=bitmap.getWidth()*fit,height=bitmap.getHeight()*fit;
        photo.set((getWidth()-width)/2,(getHeight()-height)/2,(getWidth()+width)/2,(getHeight()+height)/2);
        frame.set(photo.left+crop.left*photo.width()/ImageEditPlan.UNIT,
                photo.top+crop.top*photo.height()/ImageEditPlan.UNIT,
                photo.left+crop.right*photo.width()/ImageEditPlan.UNIT,
                photo.top+crop.bottom*photo.height()/ImageEditPlan.UNIT);
    }

    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        if(photo.isEmpty()||bitmap==null||bitmap.isRecycled())return;
        paint.setColor(Color.WHITE);paint.setStyle(Paint.Style.FILL);
        canvas.drawBitmap(bitmap,null,photo,paint);
        paint.setColor(0xA8000000);
        canvas.drawRect(photo.left,photo.top,photo.right,frame.top,paint);
        canvas.drawRect(photo.left,frame.bottom,photo.right,photo.bottom,paint);
        canvas.drawRect(photo.left,frame.top,frame.left,frame.bottom,paint);
        canvas.drawRect(frame.right,frame.top,photo.right,frame.bottom,paint);
        paint.setStrokeWidth(density);
        paint.setColor(0xBFFFFFFF);
        for(int n=1;n<=2;n++){
            float x=frame.left+frame.width()*n/3,y=frame.top+frame.height()*n/3;
            canvas.drawLine(x,frame.top,x,frame.bottom,paint);
            canvas.drawLine(frame.left,y,frame.right,y,paint);
        }
        paint.setColor(Color.WHITE);paint.setStrokeWidth(2*density);paint.setStyle(Paint.Style.STROKE);
        canvas.drawRect(frame,paint);
        paint.setStyle(Paint.Style.FILL);paint.setStrokeWidth(3*density);
        float xmark=Math.min(12*density,frame.width()/2),ymark=Math.min(12*density,frame.height()/2);
        for(int n=0;n<4;n++){
            boolean left=(n&1)==0, top=(n&2)==0;
            float x=left?frame.left:frame.right,y=top?frame.top:frame.bottom;
            canvas.drawLine(x,y,x+(left?xmark:-xmark),y,paint);
            canvas.drawLine(x,y,x,y+(top?ymark:-ymark),paint);
        }
    }

    private int hit(float x,float y){
        float slop=23*density;
        if(!photo.contains(x,y)&&!(x>=photo.left-slop&&x<=photo.right+slop&&y>=photo.top-slop&&y<=photo.bottom+slop))return 0;
        if(x<frame.left-slop||x>frame.right+slop||y<frame.top-slop||y>frame.bottom+slop)return 0;
        float dl=Math.abs(x-frame.left),dr=Math.abs(x-frame.right);
        float dt=Math.abs(y-frame.top),db=Math.abs(y-frame.bottom);
        int h=(Math.min(dl,dr)<=slop?(dl<=dr?LEFT:RIGHT):0)|(Math.min(dt,db)<=slop?(dt<=db?TOP:BOTTOM):0);
        return h!=0?h:frame.contains(x,y)?MOVE:0;
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        if(photo.isEmpty())return false;
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                handle=hit(e.getX(),e.getY());if(handle==0)return false;
                start=crop;downX=e.getX();downY=e.getY();
                if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if(start==null)return false;
                drag(e.getX(),e.getY());return true;
            case MotionEvent.ACTION_UP:
                if(start==null)return false;
                drag(e.getX(),e.getY());if(crop.equals(start))performClick();
                finishDrag();return true;
            case MotionEvent.ACTION_CANCEL:
                if(start==null)return false;
                apply(start);finishDrag();return true;
            default:return start!=null;
        }
    }
    @Override public boolean performClick(){super.performClick();return true;}
    private void finishDrag(){
        start=null;handle=0;if(getParent()!=null)getParent().requestDisallowInterceptTouchEvent(false);
    }
    private void drag(float x,float y){
        int dx=Math.round((x-downX)*ImageEditPlan.UNIT/photo.width());
        int dy=Math.round((y-downY)*ImageEditPlan.UNIT/photo.height());
        int l=start.left,t=start.top,r=start.right,b=start.bottom;
        int min=ImageEditPlan.Crop.MIN,full=ImageEditPlan.UNIT;
        if(handle==MOVE){
            dx=limit(dx,-l,full-r);dy=limit(dy,-t,full-b);
            l+=dx;r+=dx;t+=dy;b+=dy;
        }else{
            if((handle&LEFT)!=0)l=limit(l+dx,0,r-min);
            if((handle&TOP)!=0)t=limit(t+dy,0,b-min);
            if((handle&RIGHT)!=0)r=limit(r+dx,l+min,full);
            if((handle&BOTTOM)!=0)b=limit(b+dy,t+min,full);
        }
        apply(new ImageEditPlan.Crop(l,t,r,b));
    }
    private void apply(ImageEditPlan.Crop value){crop(value);if(changed!=null)changed.accept(value);}
    private static int limit(int v,int min,int max){return Math.max(min,Math.min(max,v));}
}
