package dev.fastsearch.android;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityManager;
import android.view.animation.PathInterpolator;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** The navigation panel: free space first, then the three views, cleaning, and places to go. */
final class StorageDrawer extends Dialog {
    private static final int TOUCH_DP=48, ICON_DP=30, ICON_GAP_DP=10, ROW_SIDE_DP=8;
    private static final int CONTENT_MAX_DP=336, DISMISS_MIN_DP=56;
    private final Activity owner;
    private final UiTheme theme;
    private final LinearLayout items,footer;
    private final ImageButton settingsButton;
    private final FrameLayout surface;
    private final View motionPanel,motionFooter;
    private final AccessibilityManager accessibility;
    private final int touchSlop;
    private final DrawerBackdrop backdrop;
    private boolean entering;
    private ValueAnimator enterAnimator;
    private Runnable exitAction;
    private final Runnable enterAfterAttach=this::startEntrance;
    private LinearLayout modes,tools;
    private float touchX,touchY,dragDistance,fade;
    private boolean possibleDrag,dragging,consumeDrag,settlingClose;
    private ValueAnimator settleAnimator;
    private android.window.OnBackInvokedCallback drawerBack;
    private int closePointer=-1;
    private final java.util.ArrayList<View> pickable=new java.util.ArrayList<>();
    private final int[] hitLocation=new int[2];
    private final android.graphics.Rect hitBounds=new android.graphics.Rect();
    private final java.util.Map<String,View> actions=new java.util.LinkedHashMap<>();

    StorageDrawer(Activity activity){
        super(activity,R.style.StorageDrawerWindow);
        owner=activity;theme=UiTheme.resolve(activity);requestWindowFeature(Window.FEATURE_NO_TITLE);
        backdrop=new DrawerBackdrop(theme,activity.getResources().getDisplayMetrics().density);
        accessibility=activity.getSystemService(AccessibilityManager.class);
        ViewConfiguration gestureConfig=ViewConfiguration.get(activity);
        touchSlop=gestureConfig.getScaledTouchSlop();
        surface=new FrameLayout(activity);
        surface.setId(R.id.storage_drawer_surface);
        surface.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View v){}
            @Override public void onViewDetachedFromWindow(View v){resetScene();}
        });
        LinearLayout panel=new LinearLayout(activity);panel.setOrientation(LinearLayout.VERTICAL);motionPanel=panel;
        // A bounded navigation column and a genuine, empty tap target share one full-window background.
        LinearLayout scene=new LinearLayout(activity){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int usable=Math.max(0,View.MeasureSpec.getSize(widthSpec)-getPaddingLeft()-getPaddingRight());
                int desired=Math.min(dp(CONTENT_MAX_DP),Math.max(0,usable-dp(DISMISS_MIN_DP)));
                panel.getLayoutParams().width=desired;
                // Measured after this row, so the pinned controls stay inside the same slab.
                motionFooter.getLayoutParams().width=desired;
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        scene.setOrientation(LinearLayout.HORIZONTAL);
        surface.addView(scene,new FrameLayout.LayoutParams(-1,-1));
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(surface,(view,insets)->{
            androidx.core.graphics.Insets safe=insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars()
                    |androidx.core.view.WindowInsetsCompat.Type.displayCutout()
                    |androidx.core.view.WindowInsetsCompat.Type.ime()
                    |androidx.core.view.WindowInsetsCompat.Type.mandatorySystemGestures());
            boolean mirrored=view.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
            view.setPadding(safe.left+(mirrored?0:dp(12)),safe.top+dp(12),
                    safe.right+(mirrored?dp(12):0),safe.bottom+dp(8));
            return insets;
        });
        scene.addView(panel,new LinearLayout.LayoutParams(0,-1));
        surface.addOnLayoutChangeListener((view,l,t,r,b,oldL,oldT,oldR,oldB)->{
            // Flush with the screen edge; only the two free corners are round.
            int start=surface.getPaddingLeft()+panel.getLeft(),end=start+panel.getWidth()+dp(12),over=dp(32);
            if(surface.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL)backdrop.setSlab(start-dp(12),0,surface.getWidth()+over,surface.getHeight());
            else backdrop.setSlab(-over,0,end,surface.getHeight());
            positionDrawer(dragDistance);
        });

        ScrollView scroll=new MenuDragScroll(activity,this::actionAt);scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);scroll.setFadingEdgeLength(dp(20));
        panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        items=new LinearLayout(activity);items.setOrientation(LinearLayout.VERTICAL);items.setPadding(0,0,0,dp(12));
        scroll.addView(items,new ScrollView.LayoutParams(-1,-2));
        // Reserve room for the pinned controls without shrinking the scrolling column sideways.
        panel.addView(new android.widget.Space(activity),new LinearLayout.LayoutParams(-1,dp(56)));
        FrameLayout endRegion=new FrameLayout(activity);
        scene.addView(endRegion,new LinearLayout.LayoutParams(0,-1,1));
        View dismissArea=new BlankDismissTarget(activity);
        dismissArea.setId(R.id.storage_drawer_dismiss_area);
        dismissArea.setContentDescription(activity.getText(R.string.storage_drawer_close));
        dismissArea.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        dismissArea.setFocusable(true);dismissArea.setOnClickListener(view->requestClose());
        endRegion.addView(dismissArea,new FrameLayout.LayoutParams(-1,-1));

        // Only its actual buttons consume touch. The empty trailing area underneath is still tappable.
        LinearLayout footerRow=new LinearLayout(activity);footerRow.setGravity(Gravity.CENTER_VERTICAL);motionFooter=footerRow;
        footerRow.setClipChildren(false);footerRow.setClipToPadding(false);
        footerRow.setPaddingRelative(0,0,0,dp(2));
        footer=new LinearLayout(activity);footer.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        footer.setPaddingRelative(0,0,dp(10),0);
        footer.addView(new android.widget.Space(activity),new LinearLayout.LayoutParams(0,dp(TOUCH_DP)));
        footerRow.addView(footer,new LinearLayout.LayoutParams(0,-2,1));
        settingsButton=footerAction(R.id.storage_drawer_settings_button,R.drawable.ic_drawer_settings,R.string.storage_drawer_settings);
        settingsButton.setVisibility(View.GONE);
        footerRow.addView(settingsButton,new LinearLayout.LayoutParams(dp(TOUCH_DP),dp(TOUCH_DP)));
        surface.addView(footerRow,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM|Gravity.START));
        setContentView(surface);setCanceledOnTouchOutside(false);FocusRing.install(getWindow(),theme);

        Window window=getWindow();
        if(window!=null){
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false);
            // Configure this dialog only. Android still supplies its contrast scrim in three-button mode.
            window.setNavigationBarColor(Color.TRANSPARENT);
            if(Build.VERSION.SDK_INT>=28)window.setNavigationBarDividerColor(Color.TRANSPARENT);
            androidx.core.view.WindowCompat.getInsetsController(window,surface).setAppearanceLightNavigationBars(!theme.dark);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setBackgroundDrawable(backdrop);window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setGravity(Gravity.FILL);window.setElevation(0f);
            window.setWindowAnimations(0);
        }
    }

    private ImageButton footerAction(int id,int icon,int label){
        ImageButton action=new ImageButton(owner);
        action.setId(id);action.setImageResource(icon);
        action.setContentDescription(owner.getText(label));action.setTooltipText(owner.getText(label));
        IconShape.quiet(action,theme,icon,theme.ink);
        action.setPadding(dp(13),dp(13),dp(13),dp(13));
        return action;
    }
    void setSettingsAction(Runnable action){
        settingsButton.setVisibility(action==null?View.GONE:View.VISIBLE);
        settingsButton.setOnClickListener(action==null?null:view->closeThen(action));
    }
    /** A plain panel over a dimmed screen, drawn once as the window background. */
    private static final class DrawerBackdrop extends Drawable {
        private final Rect slab=new Rect();
        private final float corner;
        private final android.graphics.Paint fill=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int shade;
        private float travel;
        private int alpha=255;
        DrawerBackdrop(UiTheme theme,float density){
            corner=28*density;
            fill.setColor(theme.expressive?theme.sheet:theme.dark?0xFF121212:0xFFFFFFFF);
            shade=theme.dark?0x99:0x66;
        }

        void setSlab(int left,int top,int right,int bottom){
            if(slab.left==left&&slab.top==top&&slab.right==right&&slab.bottom==bottom)return;
            slab.set(left,top,right,bottom);
            invalidateSelf();
        }

        void setTravel(float value){
            if(travel==value)return;
            travel=value;
            invalidateSelf();
        }

        @Override public void draw(Canvas canvas){
            canvas.drawColor(Color.argb(shade*alpha/255,0,0,0));
            if(!slab.isEmpty())canvas.drawRoundRect(slab.left+travel,slab.top,slab.right+travel,slab.bottom,corner,corner,fill);
        }
        /** Fades the shade only. The panel itself slides away instead of dissolving. */
        @Override public void setAlpha(int value){
            if(alpha==value)return;
            alpha=value;
            invalidateSelf();
        }
        @Override public int getAlpha(){return alpha;}
        @Override public void setColorFilter(ColorFilter filter){}
        @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }

    private void applyBackdropFade(float value){
        fade=Math.max(0f,Math.min(1f,value));
        backdrop.setAlpha(Math.round(255f*(1f-fade)));
    }

    @Override protected void onStart(){
        super.onStart();
        if(Build.VERSION.SDK_INT>=33){
            drawerBack=this::requestClose;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,drawerBack);
        }
        TouchFeedback.play(surface,TouchFeedback.Cue.OPEN);
        entering=ValueAnimator.areAnimatorsEnabled();
        positionDrawer(entering?dragWidth():0f);
        applyBackdropFade(entering?1f:0f);
        if(entering)surface.post(enterAfterAttach);
    }

    private void startEntrance(){
        if(!entering||!isShowing())return;
        if(!ValueAnimator.areAnimatorsEnabled()){
            cancelEntrance();positionDrawer(0f);applyBackdropFade(0f);return;
        }
        ValueAnimator animation=ValueAnimator.ofFloat(1f,0f);
        enterAnimator=animation;
        animation.setDuration(230L);
        animation.setInterpolator(new PathInterpolator(.22f,.72f,.25f,1f));
        animation.addUpdateListener(frame->{
            float hidden=(float)frame.getAnimatedValue();
            positionDrawer(hidden*dragWidth());
            applyBackdropFade(hidden);
        });
        animation.addListener(new AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(Animator finished){
                if(enterAnimator!=finished)return;
                enterAnimator=null;entering=false;
                positionDrawer(0f);applyBackdropFade(0f);
            }
        });
        animation.start();
    }

    private void cancelEntrance(){
        surface.removeCallbacks(enterAfterAttach);
        ValueAnimator current=enterAnimator;
        enterAnimator=null;entering=false;
        if(current!=null)current.cancel();
    }

    private void resetScene(){
        cancelEntrance();cancelSettle();
        exitAction=null;
        clearDragCandidate();
        dragging=consumeDrag=false;
        // The dialog may already be detached; do not update its window attributes here.
        fade=0f;backdrop.setAlpha(255);
        positionDrawer(0f);
    }

    @Override protected void onStop(){
        if(Build.VERSION.SDK_INT>=33&&drawerBack!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(drawerBack);
            drawerBack=null;
        }
        resetScene();
        super.onStop();
    }

    @Override public void show(){
        super.show();
        Window window=getWindow();
        if(window!=null)
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT);
    }

    private int outwardSign(){return surface.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL?1:-1;}

    private int dragWidth(){
        return surface.getWidth()>0?surface.getWidth():Math.max(1,owner.getResources().getDisplayMetrics().widthPixels);
    }

    private boolean canBeginClose(MotionEvent event){
        if(event.getPointerCount()!=1||!event.isFromSource(android.view.InputDevice.SOURCE_TOUCHSCREEN)
                ||accessibility!=null&&accessibility.isTouchExplorationEnabled())return false;
        if(Build.VERSION.SDK_INT>=29){
            Window window=getWindow();
            android.view.WindowInsets insets=window==null?null:window.getDecorView().getRootWindowInsets();
            if(insets!=null){
                android.graphics.Insets system=insets.getSystemGestureInsets();
                if(event.getX()<system.left||event.getX()>=dragWidth()-system.right)return false;
            }
        }
        return true;
    }

    private void positionDrawer(float distance){
        float width=dragWidth();
        dragDistance=Math.min(width,Math.max(0f,distance));
        boolean animate=ValueAnimator.areAnimatorsEnabled();
        int sign=outwardSign();
        float translation=animate?sign*dragDistance:0f;
        backdrop.setTravel(translation);
        motionPanel.setTranslationX(translation);
        motionFooter.setTranslationX(translation);
        float open=DrawerSwipe.openProgress(dragDistance,width);
        motionFooter.setTranslationY(animate?dp(6)*(1f-open):0f);
        motionFooter.setAlpha(animate?DrawerSwipe.footerOpacity(open):1f);
    }

    private void clearDragCandidate(){
        possibleDrag=false;closePointer=-1;
    }

    private void cancelSettle(){
        ValueAnimator current=settleAnimator;
        settleAnimator=null;settlingClose=false;
        if(current!=null)current.cancel();
    }

    @Override public boolean onKeyUp(int code,android.view.KeyEvent event){
        if(code==android.view.KeyEvent.KEYCODE_BACK&&!event.isCanceled()&&isShowing()){
            requestClose();return true;
        }
        return super.onKeyUp(code,event);
    }

    private void requestClose(){closeThen(null);}

    private void closeThen(Runnable action){
        if(settlingClose)return;
        exitAction=action;
        TouchFeedback.play(surface,TouchFeedback.Cue.CLOSE);
        settleDrag(true);
    }

    private void finishSwipeClose(){
        Runnable action=exitAction;
        exitAction=null;
        positionDrawer(dragWidth());applyBackdropFade(1f);
        dismiss();
        if(action!=null)action.run();
    }

    private void settleDrag(boolean close){
        cancelEntrance();cancelSettle();
        if(!ValueAnimator.areAnimatorsEnabled()){
            if(close)finishSwipeClose();
            else{positionDrawer(0f);applyBackdropFade(0f);}
            return;
        }
        if(!close&&dragDistance<=0f){positionDrawer(0f);applyBackdropFade(0f);return;}
        settlingClose=close;
        final float start=dragDistance,end=close?dragWidth():0f;
        final float startFade=fade;
        ValueAnimator animation=ValueAnimator.ofFloat(start,end);
        settleAnimator=animation;
        float remaining=Math.abs(end-start)/Math.max(1f,dragWidth());
        animation.setDuration(close?Math.round(135f+155f*remaining):165L);
        animation.setInterpolator(new PathInterpolator(.22f,.72f,.25f,1f));
        animation.addUpdateListener(frame->{
            positionDrawer((float)frame.getAnimatedValue());
            if(close){
                // Keep the frost strong while the controls initially recede; reveal the sharp app late.
                float fraction=Math.min(1f,frame.getCurrentPlayTime()/(float)frame.getDuration());
                applyBackdropFade(DrawerSwipe.closeBackdropFade(startFade,fraction));
            }
        });
        animation.addListener(new AnimatorListenerAdapter(){
            @Override public void onAnimationEnd(Animator finished){
                if(settleAnimator!=finished)return;
                settleAnimator=null;settlingClose=false;
                if(close&&isShowing())finishSwipeClose();
                else{positionDrawer(0f);applyBackdropFade(0f);}
            }
        });
        animation.start();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event){
        PanelPlace.touched(event);
        if(settlingClose)return true;
        // The moving hit targets still receive clicks, but don't snap the panel to start a drag.
        if(entering)return super.dispatchTouchEvent(event);
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_DOWN){
            cancelSettle();
            positionDrawer(0f);
            clearDragCandidate();
            dragging=consumeDrag=false;
            if(canBeginClose(event)){
                touchX=event.getX();touchY=event.getY();
                possibleDrag=true;closePointer=event.getPointerId(0);
            }
            return super.dispatchTouchEvent(event);
        }
        if(consumeDrag&&!dragging)return true;
        if(!possibleDrag)return super.dispatchTouchEvent(event);
        if(action==MotionEvent.ACTION_POINTER_DOWN||action==MotionEvent.ACTION_POINTER_UP
                ||event.findPointerIndex(closePointer)<0||action==MotionEvent.ACTION_CANCEL){
            clearDragCandidate();
            if(dragging){dragging=false;settleDrag(false);return true;}
            return super.dispatchTouchEvent(event);
        }
        int pointer=event.findPointerIndex(closePointer);
        float outward=(event.getX(pointer)-touchX)*outwardSign();
        float cross=Math.abs(event.getY(pointer)-touchY);
        if(action==MotionEvent.ACTION_MOVE){
            if(!dragging){
                if(outward< -touchSlop||cross>=touchSlop&&cross>=outward*.82f){
                    clearDragCandidate();
                    return super.dispatchTouchEvent(event);
                }
                if(outward<Math.max(dp(12),touchSlop)||outward<=cross*1.45f)
                    return super.dispatchTouchEvent(event);
                // Cancel the row/blank region/gear click before we move their hit boxes.
                MotionEvent cancel=MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                try{super.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
                dragging=consumeDrag=true;
            }
            positionDrawer(outward-touchSlop);
            return true;
        }
        if(action==MotionEvent.ACTION_UP){
            if(!dragging){
                clearDragCandidate();
                return super.dispatchTouchEvent(event);
            }
            positionDrawer(outward-touchSlop);
            float density=owner.getResources().getDisplayMetrics().density;
            boolean dismiss=DrawerSwipe.shouldCommitClose(dragDistance/density,dragWidth()/density);
            dragging=false;
            clearDragCandidate();
            if(dismiss)TouchFeedback.play(surface,TouchFeedback.Cue.CLOSE);
            settleDrag(dismiss);
            return true;
        }
        return dragging||super.dispatchTouchEvent(event);
    }
    int dp(float value){return Math.round(owner.getResources().getDisplayMetrics().density*value);}
    private TextView label(String text,float size,int color){
        TextView label=new TextView(owner);label.setText(text);label.setTextSize(size);label.setTextColor(color);
        label.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);label.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);label.setIncludeFontPadding(false);
        label.setTypeface(owner.getResources().getFont(R.font.inter));return label;
    }
    private RippleDrawable ripple(int fill,int ink,int radius){
        int wave=(ink&0x00FFFFFF)|0x24000000;
        return new RippleDrawable(ColorStateList.valueOf(wave),
                AppSheet.shape(fill,dp(radius)),AppSheet.shape(Color.WHITE,dp(radius)));
    }
    private void withIcon(TextView view,int icon,int ink){
        Drawable mark=IconShape.of(owner,theme,icon,ICON_DP);
        mark.setBounds(0,0,dp(ICON_DP),dp(ICON_DP));
        view.setCompoundDrawablesRelative(mark,null,null,null);
        view.setCompoundDrawablePadding(dp(ICON_GAP_DP));
    }
    private int raised(){return theme.expressive?theme.card:theme.dark?0xFF1E1E1E:0xFFF1F1F1;}
    void section(String text){
        TextView header=label(text,12,theme.muted);
        header.setTypeface(owner.getResources().getFont(R.font.inter_medium));
        header.setPaddingRelative(dp(ROW_SIDE_DP),dp(14),dp(8),dp(4));
        if(Build.VERSION.SDK_INT>=28)header.setAccessibilityHeading(true);
        items.addView(header,new LinearLayout.LayoutParams(-1,-2));grid=null;
    }
    private android.widget.GridLayout grid;
    private TextView row(String text,int icon,boolean selected,Runnable action){
        TextView row=label(text,14,theme.ink);
        row.setTypeface(owner.getResources().getFont(R.font.inter_medium));
        row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        row.setPaddingRelative(dp(ROW_SIDE_DP),dp(4),dp(6),dp(4));
        row.setSelected(selected);row.setMinHeight(dp(TOUCH_DP));
        row.setMaxLines(2);row.setEllipsize(android.text.TextUtils.TruncateAt.END);
        withIcon(row,icon,theme.muted);IconShape.springy(row);
        row.setBackground(ripple(selected?IconShape.container(theme,IconShape.tone(owner,icon)):Color.TRANSPARENT,theme.ink,16));
        row.setFocusable(true);row.setOnClickListener(view->closeThen(action));pickable.add(row);
        return row;
    }
    /** The three ways to look at files, side by side: icon over name, the current one filled. */
    void mode(String text,String key,int icon,boolean selected,Runnable callback){
        if(modes==null){
            modes=new LinearLayout(owner);
            modes.setPadding(dp(3),dp(3),dp(3),dp(3));
            modes.setBackground(AppSheet.shape(raised(),dp(24)));
            LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.setMargins(0,dp(10),0,dp(4));
            items.addView(modes,place);
        }
        int ink=selected?theme.keyActionInk():theme.ink;
        TextView part=label(text,13,ink);
        part.setTypeface(owner.getResources().getFont(R.font.inter_medium));part.setSingleLine();part.setEllipsize(android.text.TextUtils.TruncateAt.END);
        Drawable mark=owner.getDrawable(icon).mutate();mark.setTint(ink);mark.setBounds(0,0,dp(18),dp(18));
        part.setCompoundDrawablesRelative(mark,null,null,null);part.setCompoundDrawablePadding(dp(6));
        LinearLayout cell=new LinearLayout(owner);cell.setGravity(Gravity.CENTER);cell.setPadding(dp(8),0,dp(8),0);
        cell.addView(part,new LinearLayout.LayoutParams(-2,-2));
        cell.setBackground(ripple(selected?theme.keyActionFill():Color.TRANSPARENT,ink,21));
        cell.setSelected(selected);cell.setFocusable(true);cell.setContentDescription(key);IconShape.springy(cell);
        cell.setOnClickListener(view->closeThen(callback));pickable.add(cell);actions.put(key,cell);
        // A longer word gets more of the width.
        modes.addView(cell,new LinearLayout.LayoutParams(-2,dp(42),1));
    }
    /** Cleaning sits with the other entries, first in line. */
    void tool(String text,int icon,Runnable callback){action(text,icon,false,callback);}
    /** The rail beside the menu closes it on a strict tap and never turns a drag into a click. */
    private final class BlankDismissTarget extends View {
        private float downX,downY;
        private boolean tap;
        BlankDismissTarget(Activity activity){super(activity);}

        @Override public boolean onTouchEvent(MotionEvent event){
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    downX=event.getX();downY=event.getY();tap=true;return true;
                case MotionEvent.ACTION_MOVE:
                    for(int i=0;i<event.getHistorySize()&&tap;i++){
                        tap=withinTapSlop(event.getHistoricalX(i),event.getHistoricalY(i));
                    }
                    tap=tap&&withinTapSlop(event.getX(),event.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                    boolean clicked=tap&&withinTapSlop(event.getX(),event.getY())
                            &&event.getX()>=0&&event.getX()<getWidth()&&event.getY()>=0&&event.getY()<getHeight();
                    tap=false;
                    if(clicked)performClick();
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_CANCEL:tap=false;return true;
                default:return true;
            }
        }

        private boolean withinTapSlop(float x,float y){
            return DrawerSwipe.stayedWithinTapSlop(x-downX,y-downY,touchSlop);
        }

        @Override public boolean performClick(){return super.performClick();}
    }

    /** Two short entries side by side, without a card around each. */
    void action(String text,int icon,boolean selected,Runnable callback){
        if(grid==null){
            grid=new android.widget.GridLayout(owner);grid.setColumnCount(2);
            items.addView(grid,new LinearLayout.LayoutParams(-1,-2));
        }
        TextView entry=row(text,icon,selected,callback);
        entry.setContentDescription(text);actions.put(text,entry);
        android.widget.GridLayout.LayoutParams cell=new android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED,android.widget.GridLayout.FILL),
                android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED,1f));
        cell.width=0;cell.setMargins(dp(1),dp(1),dp(1),dp(1));grid.addView(entry,cell);
    }
    private LinearLayout feed;
    /** Fills in below the places once it has been read, so the panel itself never waits for it. */
    void feed(java.util.List<TodayFeed.Item> today){
        if(feed==null){feed=new LinearLayout(owner);feed.setOrientation(LinearLayout.VERTICAL);items.addView(feed,new LinearLayout.LayoutParams(-1,-2));}
        for(int i=0;i<feed.getChildCount();i++)pickable.remove(feed.getChildAt(i));
        feed.removeAllViews();
        for(int i=0;i<today.size();i++){
            TodayFeed.Item item=today.get(i);
            android.text.SpannableStringBuilder words=new android.text.SpannableStringBuilder(item.title);
            if(item.detail!=null&&!item.detail.isEmpty()){
                int from=words.length();words.append("  ").append(item.detail);
                words.setSpan(new android.text.style.ForegroundColorSpan(theme.muted),from,words.length(),0);
                words.setSpan(new android.text.style.RelativeSizeSpan(.86f),from,words.length(),0);
            }
            TextView row=row("",item.icon,false,item.open);
            row.setText(words);row.setSingleLine();row.setEllipsize(android.text.TextUtils.TruncateAt.END);
            feed.addView(row,new LinearLayout.LayoutParams(-1,-2));
        }
    }
    /** Pinned beside Settings, always within reach. */
    void primaryAction(String text,int icon,Runnable callback){
        TextView entry=row(text,icon,false,callback);
        pickable.remove(entry);
        entry.setPaddingRelative(dp(ROW_SIDE_DP),dp(4),dp(16),dp(4));
        actions.put(text,entry);footer.addView(entry,new LinearLayout.LayoutParams(-1,-2));
        footer.setVisibility(View.VISIBLE);
    }
    private View actionAt(float x,float y){
        for(View entry:pickable)if(entry.isEnabled()&&FileHoldActions.inside(entry,x,y,hitLocation,hitBounds))return entry;
        return null;
    }
    View findAction(String text){return actions.get(text);}
    /** The first volume is the headline of the panel; a card or drive after it takes one compact row. */
    Volume volume(String text,boolean selected,Runnable callback){
        boolean hero=heroPending;heroPending=false;
        LinearLayout volume=new LinearLayout(owner);volume.setOrientation(LinearLayout.VERTICAL);
        volume.setPaddingRelative(dp(ROW_SIDE_DP),dp(hero?6:8),dp(ROW_SIDE_DP),dp(10));
        volume.setBackground(ripple(Color.TRANSPARENT,theme.ink,16));IconShape.springy(volume);
        volume.setSelected(selected);volume.setFocusable(true);
        volume.setOnClickListener(view->closeThen(callback));pickable.add(volume);actions.put(text,volume);
        LinearLayout line=new LinearLayout(owner);line.setGravity(Gravity.BOTTOM);line.setBaselineAligned(true);
        TextView free=label(hero?"":text,hero?22:14,theme.ink);
        free.setTypeface(owner.getResources().getFont(hero?R.font.inter_semibold:R.font.inter_medium));free.setSingleLine();
        if(hero){free.setLetterSpacing(-.02f);free.setMinHeight(dp(30));}
        line.addView(free,new LinearLayout.LayoutParams(0,-2,1));
        TextView detail=label(owner.getString(R.string.storage_drawer_checking_space),12,theme.muted);detail.setSingleLine();
        detail.setPaddingRelative(dp(8),0,0,0);
        line.addView(detail,new LinearLayout.LayoutParams(-2,-2));
        volume.addView(line,new LinearLayout.LayoutParams(-1,-2));
        volume.setContentDescription(text);
        Gauge gauge=new Gauge(owner,theme);
        LinearLayout.LayoutParams track=new LinearLayout.LayoutParams(-1,dp(hero?8:5));track.topMargin=dp(8);
        volume.addView(gauge,track);
        items.addView(volume,new LinearLayout.LayoutParams(-1,-2));
        return new Volume(hero?free:null,detail,gauge);
    }
    private boolean heroPending=true;

    /** Used space as one solid bar that grows into place. */
    private static final class Gauge extends View {
        private final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final int track,used;
        private float shown;
        Gauge(Activity activity,UiTheme theme){
            super(activity);track=theme.expressive?theme.container:theme.line;used=theme.accent;
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        void set(float fraction){
            if(!ValueAnimator.areAnimatorsEnabled()){shown=fraction;invalidate();return;}
            ValueAnimator grow=ValueAnimator.ofFloat(0,fraction);
            grow.setDuration(420);grow.setInterpolator(new PathInterpolator(.2f,.8f,.2f,1f));
            grow.addUpdateListener(frame->{shown=(float)frame.getAnimatedValue();invalidate();});
            grow.start();
        }
        @Override protected void onDraw(Canvas canvas){
            float width=getWidth(),height=getHeight(),round=height/2,length=shown<=0?0:Math.max(height,width*shown);
            paint.setColor(track);canvas.drawRoundRect(0,0,width,height,round,round,paint);
            paint.setColor(used);
            if(getLayoutDirection()==LAYOUT_DIRECTION_RTL)canvas.drawRoundRect(width-length,0,width,height,round,round,paint);
            else canvas.drawRoundRect(0,0,length,height,round,round,paint);
        }
    }
    static final class Volume{
        private final TextView free,detail;
        private final Gauge gauge;
        Volume(TextView free,TextView detail,Gauge gauge){this.free=free;this.detail=detail;this.gauge=gauge;}
        void unavailable(String text){detail.setText(text);}
        void update(String amount,String used,float fraction){
            if(free!=null)free.setText(amount);
            detail.setText(used);
            gauge.set(Math.max(0,Math.min(1,fraction)));
        }
    }
}
