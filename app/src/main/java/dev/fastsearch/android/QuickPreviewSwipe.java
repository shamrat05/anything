package dev.fastsearch.android;

import android.content.Context;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import java.util.function.BooleanSupplier;

/** Claims only a clearly horizontal single-finger gesture inside the preview body. */
// Requires explicit previous/next callbacks; instantiated only by the preview card.
@android.annotation.SuppressLint("ViewConstructor")
final class QuickPreviewSwipe extends FrameLayout {
    private static final int PREVIOUS=AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD;
    private static final int NEXT=AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    private final Runnable previous,next;
    private final BooleanSupplier allowSwipe,allowPaging;
    private final float slop,threshold;
    private float startX,startY;
    private boolean armed,dragging;

    QuickPreviewSwipe(Context context,Runnable previous,Runnable next,
                      BooleanSupplier allowSwipe,BooleanSupplier allowPaging){
        super(context);
        this.previous=previous;this.next=next;this.allowSwipe=allowSwipe;this.allowPaging=allowPaging;
        slop=ViewConfiguration.get(context).getScaledTouchSlop();
        threshold=Math.max(slop*3,56*getResources().getDisplayMetrics().density);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setClickable(previous!=null||next!=null);
    }

    // A scrolling child may disallow parent interception for the next DOWN while
    // its fling is settling. Observe the stream here, without bypassing child
    // scroll/selection until a new, clearly horizontal gesture is established.
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            startX=event.getX();startY=event.getY();dragging=false;
            armed=event.getPointerCount()==1&&(previous!=null||next!=null)
                    &&allowSwipe.getAsBoolean()&&allowPaging.getAsBoolean();
            return super.dispatchTouchEvent(event);
        }
        if(dragging){
            if(action==MotionEvent.ACTION_POINTER_DOWN||action==MotionEvent.ACTION_POINTER_UP)armed=false;
            if(action==MotionEvent.ACTION_UP){
                float dx=event.getX()-startX,dy=event.getY()-startY;
                Runnable go=dx<0?next:previous;
                if(armed&&event.getPointerCount()==1&&allowPaging.getAsBoolean()
                        &&go!=null&&Math.abs(dx)>=threshold&&Math.abs(dx)>Math.abs(dy)*1.5f)post(go);
            }
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL)armed=dragging=false;
            return true;
        }
        if(action==MotionEvent.ACTION_MOVE&&armed){
            float dx=event.getX()-startX,dy=event.getY()-startY;
            if(event.getPointerCount()!=1||!allowPaging.getAsBoolean()||!allowSwipe.getAsBoolean()
                    ||Math.abs(dy)>slop&&Math.abs(dy)>=Math.abs(dx))armed=false;
            else if(Math.abs(dx)>slop*2&&Math.abs(dx)>Math.abs(dy)*1.5f){
                if((dx<0?next:previous)==null)armed=false;
                else{
                    dragging=true;
                    MotionEvent cancel=MotionEvent.obtain(event);
                    try{cancel.setAction(MotionEvent.ACTION_CANCEL);super.dispatchTouchEvent(cancel);}
                    finally{cancel.recycle();}
                    return true;
                }
            }
        }
        if(action==MotionEvent.ACTION_POINTER_DOWN||action==MotionEvent.ACTION_POINTER_UP
                ||action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_UP)armed=false;
        return super.dispatchTouchEvent(event);
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info){
        super.onInitializeAccessibilityNodeInfo(info);
        if(previous!=null)info.addAction(new AccessibilityNodeInfo.AccessibilityAction(PREVIOUS,QuickPreviewSwipe.this.getContext().getString(R.string.quick_preview_swipe_detail_previous_file)));
        if(next!=null)info.addAction(new AccessibilityNodeInfo.AccessibilityAction(NEXT,QuickPreviewSwipe.this.getContext().getString(R.string.quick_preview_swipe_detail_next_file)));
    }

    @Override public boolean performAccessibilityAction(int action,Bundle args){
        Runnable go=action==PREVIOUS?previous:action==NEXT?next:null;
        if(go!=null&&allowPaging.getAsBoolean()){post(go);return true;}
        return super.performAccessibilityAction(action,args);
    }
}
