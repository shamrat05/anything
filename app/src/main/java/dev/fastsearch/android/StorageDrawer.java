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
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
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
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/** Start-edge destinations with a single optional pinned tools shortcut. */
final class StorageDrawer extends Dialog {
    private static final int TOUCH_DP=48, ICON_DP=21, ICON_GAP_DP=13, ROW_SIDE_DP=12;
    private static final int CONTENT_MAX_DP=350, DISMISS_MIN_DP=64;
    private final Activity owner;
    private final UiTheme theme;
    private final LinearLayout items,footer;
    private final ImageButton settingsButton;
    private final FrameLayout surface;
    private final View motionPanel,motionFooter;
    private final AccessibilityManager accessibility;
    private final int touchSlop;
    private final DrawerBackdrop backdrop;
    private View blurredContent,homeLayer;
    private float homeX,homeY,homeScaleX,homeScaleY;
    private boolean entering,homeMoved;
    private ValueAnimator enterAnimator;
    private Runnable exitAction;
    private final Runnable enterAfterAttach=this::startEntrance;
    private static final int BLUR_STEPS=5;
    private boolean firstSection=true,primarySection;
    private float touchX,touchY,dragDistance,fade;
    private boolean possibleDrag,dragging,consumeDrag,settlingClose;
    private ValueAnimator settleAnimator;
    private android.window.OnBackInvokedCallback drawerBack;
    private int lastBlur=-1,lastDim=-1;
    private int closePointer=-1;
    private final java.util.ArrayList<View> pickable=new java.util.ArrayList<>();
    private final int[] hitLocation=new int[2];
    private final android.graphics.Rect hitBounds=new android.graphics.Rect();
    private final java.util.Map<String,View> actions=new java.util.LinkedHashMap<>();

    StorageDrawer(Activity activity){
        super(activity,R.style.StorageDrawerWindow);
        owner=activity;theme=UiTheme.resolve(activity);requestWindowFeature(Window.FEATURE_NO_TITLE);
        backdrop=new DrawerBackdrop(theme,dp(28));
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
            view.setPadding(safe.left+(mirrored?0:dp(14)),safe.top+dp(10),
                    safe.right+(mirrored?dp(14):0),safe.bottom+dp(9));
            return insets;
        });
        scene.addView(panel,new LinearLayout.LayoutParams(0,-1));
        LinearLayout heading=new LinearLayout(activity);heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=label(activity.getString(R.string.app_name),19,theme.ink);
        title.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        title.setPaddingRelative(dp(ROW_SIDE_DP),0,dp(8),0);title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        title.setMinHeight(dp(TOUCH_DP));
        heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        panel.addView(heading,new LinearLayout.LayoutParams(-1,-2));
        surface.addOnLayoutChangeListener((view,l,t,r,b,oldL,oldT,oldR,oldB)->{
            boolean mirrored=surface.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
            int headingInset=mirrored?surface.getPaddingRight():surface.getPaddingLeft();
            backdrop.setMenuGeometry(panel.getWidth()+headingInset,mirrored);
        });

        ScrollView scroll=new MenuDragScroll(activity,this::actionAt);scroll.setVerticalScrollBarEnabled(false);
        panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        items=new LinearLayout(activity);items.setOrientation(LinearLayout.VERTICAL);items.setPadding(0,0,0,dp(12));
        scroll.addView(items,new ScrollView.LayoutParams(-1,-2));
        // Reserve room for the pinned controls without shrinking the scrolling column sideways.
        panel.addView(new android.widget.Space(activity),new LinearLayout.LayoutParams(-1,dp(60)));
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
        footerRow.setPaddingRelative(dp(2),0,dp(14),dp(5));
        footer=new LinearLayout(activity);footer.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        footer.setPaddingRelative(0,0,dp(10),0);
        footer.addView(new android.widget.Space(activity),new LinearLayout.LayoutParams(0,dp(TOUCH_DP)));
        footerRow.addView(footer,new LinearLayout.LayoutParams(0,-2,1));
        LinearLayout actions=new LinearLayout(activity);
        actions.setId(R.id.storage_drawer_footer_actions);actions.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable pill=AppSheet.shape(theme.dark?0xE8303134:0xEDF0F1F2,dp(26));
        pill.setStroke(dp(1),theme.dark?0xE34B4C50:0xE3D8D9DC);actions.setBackground(pill);
        actions.setElevation(dp(5));
        settingsButton=footerAction(R.id.storage_drawer_settings_button,R.drawable.ic_drawer_settings,R.string.storage_drawer_settings);
        settingsButton.setVisibility(View.GONE);
        actions.addView(settingsButton,new LinearLayout.LayoutParams(dp(TOUCH_DP),dp(TOUCH_DP)));
        ImageButton close=footerAction(R.id.storage_drawer_close_button,R.drawable.ic_close,R.string.storage_drawer_close);
        close.setOnClickListener(view->requestClose());
        actions.addView(close,new LinearLayout.LayoutParams(dp(TOUCH_DP),dp(TOUCH_DP)));
        footerRow.addView(actions,new LinearLayout.LayoutParams(-2,-2));
        surface.addView(footerRow,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        setContentView(surface);setCanceledOnTouchOutside(false);

        Window window=getWindow();
        if(window!=null){
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false);
            // Configure this dialog only. Android still supplies its contrast scrim in three-button mode.
            window.setNavigationBarColor(Color.TRANSPARENT);
            if(Build.VERSION.SDK_INT>=28)window.setNavigationBarDividerColor(Color.TRANSPARENT);
            androidx.core.view.WindowCompat.getInsetsController(window,surface).setAppearanceLightNavigationBars(!theme.dark);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setBackgroundDrawable(backdrop);window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.44f);window.setGravity(Gravity.FILL);window.setElevation(0f);
            // The controls and the underlying Home move separately over a stationary frost.
            window.setWindowAnimations(0);
        }
    }

    private ImageButton footerAction(int id,int icon,int label){
        ImageButton action=new ImageButton(owner);
        action.setId(id);action.setImageResource(icon);
        action.setImageTintList(ColorStateList.valueOf(theme.ink));
        action.setContentDescription(owner.getText(label));action.setTooltipText(owner.getText(label));
        action.setBackground(ripple(Color.TRANSPARENT,theme.ink,24));
        action.setPadding(dp(13),dp(13),dp(13),dp(13));
        return action;
    }
    void setSettingsAction(Runnable action){
        settingsButton.setVisibility(action==null?View.GONE:View.VISIBLE);
        settingsButton.setOnClickListener(action==null?null:view->closeThen(action));
    }
    /**
     * Two inexpensive shaders grade the translucent surface over the live owner layer.
     * The local text scrim recedes into the open rail rather than ending in a visible seam.
     */
    private static final class DrawerBackdrop extends Drawable {
        private static final float[] STOPS={0f,.62f,.86f,.95f,1f};
        private final Paint wash=new Paint(),textScrim=new Paint();
        private final UiTheme theme;
        private final boolean dark;
        private final int feather;
        private boolean live,rtl;
        private int menuWidth,alpha=255;
        DrawerBackdrop(UiTheme theme,int feather){this.theme=theme;this.dark=theme.dark;this.feather=feather;}

        void setLive(boolean value){
            if(live==value)return;
            live=value;
            rebuild();
        }

        void setMenuGeometry(int width,boolean mirrored){
            if(width==menuWidth&&rtl==mirrored)return;
            menuWidth=width;rtl=mirrored;
            rebuild();
        }

        @Override protected void onBoundsChange(Rect bounds){rebuild();}

        private void rebuild(){
            Rect area=getBounds();
            if(area.isEmpty())return;
            if(live){
                int[] colors=dark
                        ?new int[]{0xA3222326,0x85202223,0x56222427,0x24222427,0x3C222427}
                        :new int[]{0xBCFBFBFC,0xA0F9F9FA,0x71F4F5F6,0x40F4F5F6,0x58F4F5F6};
                wash.setShader(new LinearGradient(area.left,area.top,area.left,area.bottom,
                        theme.decorativeGradient(colors),STOPS,Shader.TileMode.CLAMP));
                // Full scrim through the label area, then fade into the dismiss rail.
                float start=rtl?area.right:area.left;
                float direction=rtl?-1f:1f;
                int tint=dark?0xAD1C1D20:0xBEF9F9FA;
                float inner=start+direction*Math.max(0,Math.min(menuWidth,area.width()));
                float outer=inner+direction*feather;
                textScrim.setShader(new LinearGradient(inner,area.top,outer,area.top,
                        tint,tint&0x00FFFFFF,Shader.TileMode.CLAMP));
            }else{
                wash.setShader(new LinearGradient(area.left,area.top,area.left,area.bottom,
                        theme.decorativeGradient(dark?0xFF232426:Color.WHITE,dark?0xFF1D1E20:0xFFF5F5F5),
                        null,Shader.TileMode.CLAMP));
            }
            invalidateSelf();
        }

        @Override public void draw(Canvas canvas){
            Rect area=getBounds();
            if(area.isEmpty()||alpha==0)return;
            canvas.drawRect(area,wash);
            if(live&&menuWidth>0)canvas.drawRect(area,textScrim);
        }
        @Override public void setAlpha(int value){
            if(alpha==value)return;
            alpha=value;
            wash.setAlpha(value);textScrim.setAlpha(value);
            invalidateSelf();
        }
        @Override public int getAlpha(){return alpha;}
        @Override public void setColorFilter(ColorFilter filter){
            wash.setColorFilter(filter);textScrim.setColorFilter(filter);
            invalidateSelf();
        }
        @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
    }

    private void applyBackdropFade(float value){
        fade=Math.max(0f,Math.min(1f,value));
        int alpha=Math.round(255f*(1f-fade));
        if(backdrop.getAlpha()!=alpha)backdrop.setAlpha(alpha);
        if(Build.VERSION.SDK_INT>=31&&blurredContent!=null){
            // The owner is drawn normally into Android's hardware render layer; the sidebar
            // stays crisp and above it. No captures or CPU bitmap work, and no second window blur.
            int step=Math.round(BLUR_STEPS*(1f-fade));
            if(step!=lastBlur){
                lastBlur=step;
                // A smaller blur keeps the nearby text and glyph luminance visible as soft glow.
                ContentFrost.set(blurredContent,dp(3f*step));
            }
        }
        Window window=getWindow();
        int dim=Math.round((blurredContent!=null?8f:44f)*(1f-fade)/4f)*4;
        if(window!=null&&dim!=lastDim){
            lastDim=dim;
            window.setDimAmount(dim/100f);
        }
    }

    @androidx.annotation.RequiresApi(31)
    private static final class ContentFrost {
        static void set(View content,int radius){
            content.setRenderEffect(radius>0?RenderEffect.createBlurEffect(radius,radius,Shader.TileMode.CLAMP):null);
        }
    }

    @Override protected void onStart(){
        super.onStart();
        if(Build.VERSION.SDK_INT>=33){
            drawerBack=this::requestClose;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,drawerBack);
        }
        View content=owner.findViewById(android.R.id.content);
        homeLayer=content;
        if(content!=null){
            homeX=content.getTranslationX();homeY=content.getTranslationY();
            homeScaleX=content.getScaleX();homeScaleY=content.getScaleY();
            if(Build.VERSION.SDK_INT>=31&&content.isHardwareAccelerated())blurredContent=content;
        }
        backdrop.setLive(blurredContent!=null);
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
        animation.setDuration(270L);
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

    private void restoreHome(){
        if(!homeMoved||homeLayer==null)return;
        homeLayer.setTranslationX(homeX);homeLayer.setTranslationY(homeY);
        homeLayer.setScaleX(homeScaleX);homeLayer.setScaleY(homeScaleY);
        homeMoved=false;
    }

    private void resetScene(){
        cancelEntrance();cancelSettle();
        exitAction=null;
        clearDragCandidate();
        dragging=consumeDrag=false;
        restoreHome();homeLayer=null;
        if(Build.VERSION.SDK_INT>=31&&blurredContent!=null){
            if(lastBlur>0)ContentFrost.set(blurredContent,0);
            blurredContent=null;
        }
        lastBlur=-1;
        backdrop.setLive(false);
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
        motionPanel.setTranslationX(translation);
        motionFooter.setTranslationX(translation);
        float open=DrawerSwipe.openProgress(dragDistance,width);
        motionFooter.setTranslationY(animate?dp(6)*(1f-open):0f);
        motionFooter.setAlpha(animate?DrawerSwipe.footerOpacity(open):1f);
        if(homeLayer!=null&&animate&&open>0f){
            // Move the live owner view, not a capture; leave the original pivot unchanged.
            float scale=DrawerSwipe.homeScale(open);
            homeLayer.setTranslationX(homeX+dp(14)*DrawerSwipe.homeOffsetX(open,sign>0));
            homeLayer.setTranslationY(homeY+dp(16)*open);
            homeLayer.setScaleX(homeScaleX*scale);homeLayer.setScaleY(homeScaleY*scale);
            homeMoved=true;
        }else restoreHome();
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
        int drawable=icon==R.drawable.ic_folder?R.drawable.ic_storage_drawer_folder
                :icon==R.drawable.ic_grid?R.drawable.ic_storage_drawer_grid
                :icon==R.drawable.ic_options?R.drawable.ic_storage_drawer_tools:icon;
        Drawable mark=owner.getDrawable(drawable).mutate();
        mark.setTint(ink);
        mark.setBounds(0,0,dp(ICON_DP),dp(ICON_DP));
        view.setCompoundDrawablesRelative(mark,null,null,null);
        view.setCompoundDrawablePadding(dp(ICON_GAP_DP));
    }
    void section(String text){
        primarySection=firstSection;firstSection=false;
        TextView header=label(text,13,theme.muted);
        header.setTypeface(owner.getResources().getFont(R.font.inter_medium));
        header.setPaddingRelative(dp(ROW_SIDE_DP),dp(primarySection?5:15),dp(8),dp(4));
        if(Build.VERSION.SDK_INT>=28)header.setAccessibilityHeading(true);
        items.addView(header,new LinearLayout.LayoutParams(-1,-2));
    }
    private TextView row(String text,int icon,boolean selected,Runnable action){
        TextView row=label(text,16,theme.ink);
        row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        row.setPaddingRelative(dp(ROW_SIDE_DP),dp(5),dp(8),dp(5));
        row.setSelected(selected);row.setMinHeight(dp(52));row.setMinWidth(dp(TOUCH_DP));
        row.setMaxLines(2);row.setEllipsize(android.text.TextUtils.TruncateAt.END);
        withIcon(row,icon,theme.glyphInk());
        row.setBackground(ripple(selected?theme.selected:Color.TRANSPARENT,theme.ink,13));
        row.setFocusable(true);row.setOnClickListener(view->closeThen(action));pickable.add(row);
        return row;
    }
    /** Full rail and inline whitespace share strict tap bounds; neither turns a drag into a click. */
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

    private View rowBand(View entry){
        // The trailing sibling isn't part of the item or the drag-to-pick resolver.
        View trailing=new BlankDismissTarget(owner);
        trailing.setOnClickListener(view->requestClose());
        trailing.setFocusable(false);
        // Close already has a dedicated accessible target; don't add one redundant stop per row.
        trailing.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout pair=new FrameLayout(owner){
            @Override protected void onLayout(boolean changed,int l,int t,int r,int b){
                super.onLayout(changed,l,t,r,b);
                boolean rtl=getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
                int left=rtl?0:entry.getRight(),right=rtl?entry.getLeft():getWidth();
                trailing.layout(left,0,Math.max(left,right),getHeight());
            }
        };
        // A zero-size measured sibling cannot stretch the band's natural one- or two-line height.
        pair.addView(trailing,new FrameLayout.LayoutParams(0,0));
        pair.addView(entry,new FrameLayout.LayoutParams(-2,-2,Gravity.START|Gravity.TOP));
        return pair;
    }
    void action(String text,int icon,boolean selected,Runnable callback){
        View entry=row(text,icon,selected,callback);
        actions.put(text,entry);items.addView(rowBand(entry),new LinearLayout.LayoutParams(-1,-2));
    }
    void primaryAction(String text,int icon,Runnable callback){
        Button entry=new Button(owner);
        entry.setText(text);entry.setAllCaps(false);entry.setTextSize(14);
        entry.setSingleLine(true);entry.setEllipsize(android.text.TextUtils.TruncateAt.END);
        entry.setTypeface(owner.getResources().getFont(R.font.inter_medium));entry.setTextColor(theme.featuredActionInk());
        entry.setStateListAnimator(null);entry.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        entry.setMinHeight(dp(TOUCH_DP));entry.setMinimumHeight(dp(TOUCH_DP));
        entry.setPaddingRelative(dp(15),dp(7),dp(16),dp(7));withIcon(entry,icon,theme.featuredActionInk());
        entry.setBackground(ripple(theme.featuredActionFill(),theme.featuredActionInk(),26));
        entry.setOnClickListener(view->closeThen(callback));
        actions.put(text,entry);footer.addView(entry,new LinearLayout.LayoutParams(-2,-2));
        footer.setVisibility(View.VISIBLE);
    }
    private View actionAt(float x,float y){
        for(View entry:pickable)if(entry.isEnabled()&&FileHoldActions.inside(entry,x,y,hitLocation,hitBounds))return entry;
        return null;
    }
    View findAction(String text){return actions.get(text);}
    Volume volume(String text,boolean selected,Runnable callback){
        LinearLayout volume=new LinearLayout(owner);volume.setOrientation(LinearLayout.VERTICAL);
        volume.addView(rowBand(row(text,R.drawable.ic_locations,selected,callback)),new LinearLayout.LayoutParams(-1,-2));
        TextView detail=label(owner.getString(R.string.storage_drawer_checking_space),12,theme.muted);
        int indent=ROW_SIDE_DP+ICON_DP+ICON_GAP_DP;
        detail.setPaddingRelative(dp(indent),0,dp(ROW_SIDE_DP),dp(3));
        volume.addView(detail,new LinearLayout.LayoutParams(-1,-2));
        ProgressBar bar=new ProgressBar(owner,null,android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(false);bar.setMax(100);bar.setVisibility(View.INVISIBLE);
        bar.setProgressTintList(ColorStateList.valueOf(theme.muted));bar.setProgressBackgroundTintList(ColorStateList.valueOf(theme.line));
        bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams track=new LinearLayout.LayoutParams(-1,dp(3));
        track.setMarginStart(dp(indent));track.setMarginEnd(dp(ROW_SIDE_DP));
        track.topMargin=dp(2);track.bottomMargin=dp(9);
        volume.addView(bar,track);LinearLayout.LayoutParams panel=new LinearLayout.LayoutParams(-1,-2);panel.bottomMargin=dp(5);
        items.addView(volume,panel);return new Volume(detail,bar);
    }
    static final class Volume{
        private final TextView detail;
        private final ProgressBar bar;
        Volume(TextView detail,ProgressBar bar){this.detail=detail;this.bar=bar;}
        void update(String text,int used){
            detail.setText(text);
            bar.setVisibility(used<0?View.INVISIBLE:View.VISIBLE);
            if(used>=0)bar.setProgress(Math.max(0,Math.min(100,used)));
        }
    }
}
