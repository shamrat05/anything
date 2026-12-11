package dev.fastsearch.android;

import android.content.Context;
import android.view.MotionEvent;
import android.widget.GridView;

// Programmatic menu with an explicit column count.
@android.annotation.SuppressLint("ViewConstructor")
final class MenuDragGrid extends GridView {
    private final MenuPressGesture gesture;
    MenuDragGrid(Context context,int columns) {
        super(context);
        setNumColumns(columns);
        setStretchMode(STRETCH_COLUMN_WIDTH);
        gesture=MenuPressGesture.forList(this,super::onTouchEvent);
    }
    // MenuPressGesture dispatches performItemClick and preserves native touch exploration.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent event){return gesture.touch(event);}
    void clearPick(){if(gesture!=null)gesture.clear();}
    @Override public void onWindowFocusChanged(boolean focused){
        if(!focused)clearPick();
        super.onWindowFocusChanged(focused);
    }
}
