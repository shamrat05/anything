package dev.fastsearch.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.text.TextUtils;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** App-owned compact panels. No platform alert layout or retained Activity references. */
final class AppSheet extends Dialog {
    final UiTheme theme;
    final LinearLayout content, actions;
    private View scrollBody;
    private final LinearLayout panel;
    private final LinearLayout heading;
    private final TextView titleLabel;
    private final ImageButton closeButton;
    private final boolean reader;
    private final GradientDrawable floatingFrame;
    private final java.util.function.Consumer<Boolean> blurListener = this::updateFloatingBlur;
    private WindowManager blurManager;
    FileHoldActions fileHoldActions;
    private java.util.function.BooleanSupplier navigateBack;
    private Runnable userClose,parentBack;
    private android.window.OnBackInvokedCallback backCallback;
    AppSheet(Activity activity,String title){this(activity,title,false);}
    AppSheet(Activity activity,String title,boolean reader){
        super(activity);
        this.reader=reader;
        boolean compactChrome=!reader&&DesignSystem.allowsFloatingChrome(activity);
        if(compactChrome)getContext().getTheme().applyStyle(R.style.AnythingCompactGlassSheet,true);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        theme=UiTheme.resolve(activity);theme.applyAccent(getContext());
        panel=new LinearLayout(activity);panel.setOrientation(LinearLayout.VERTICAL);panel.setPadding(dp(16),dp(6),dp(16),dp(12));
        GradientDrawable frame=shape(theme.sheet,dp(theme.expressive?30:24));
        if(!theme.expressive)frame.setStroke(dp(1),theme.line);
        Window window=getWindow();
        floatingFrame=compactChrome&&window!=null?frame:null;
        if(floatingFrame==null)panel.setBackground(frame);
        heading=new LinearLayout(activity);heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView label=titleLabel=text(title,18,theme.ink);label.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        label.setMaxLines(2);label.setEllipsize(TextUtils.TruncateAt.END);
        label.setMinHeight(dp(DesignSystem.TOUCH_MIN_DP));
        heading.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        ImageButton close=closeButton=new ImageButton(activity);close.setImageResource(R.drawable.ic_close);close.setContentDescription(activity.getText(R.string.app_sheet_close));
        close.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));close.setBackground(DesignSystem.iconSurface(activity,theme,false));close.setPadding(dp(14),dp(14),dp(14),dp(14));close.setOnClickListener(v->{if(userClose==null)dismiss();else userClose.run();});
        // A whole page is left by the arrow at its start, a panel by the cross at its end.
        if(reader){close.setImageResource(R.drawable.ic_back);heading.addView(close,0,new LinearLayout.LayoutParams(dp(48),dp(48)));label.setPaddingRelative(dp(8),0,0,0);}
        else heading.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
        panel.addView(heading);
        content=new LinearLayout(activity);content.setOrientation(LinearLayout.VERTICAL);content.setPadding(0,dp(4),0,dp(10));
        if(reader){
            panel.setBackgroundColor(theme.surface);
            panel.setPadding(dp(12),dp(4),dp(12),dp(8));
            panel.addView(content,new LinearLayout.LayoutParams(-1,0,1));
        }else{
            ScrollView scroll=new EdgeFastScroll.Document(activity){@Override protected void onMeasure(int width,int height){int maximum=(int)(getResources().getDisplayMetrics().heightPixels*.66f);if(View.MeasureSpec.getMode(height)!=View.MeasureSpec.UNSPECIFIED)maximum=Math.min(maximum,View.MeasureSpec.getSize(height));super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(maximum,View.MeasureSpec.AT_MOST));}};
            // The last row fades while there is more below it.
            scroll.setVerticalFadingEdgeEnabled(true);scroll.setFadingEdgeLength(dp(28));scroll.setVerticalScrollBarEnabled(false);
            scroll.setFillViewport(false);scroll.addView(content);scrollBody=scroll;panel.addView(scroll,new LinearLayout.LayoutParams(-1,-2));
        }
        actions=new LinearLayout(activity);actions.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);panel.addView(actions);
        setContentView(panel);setCanceledOnTouchOutside(true);
        if(window!=null){
            if(floatingFrame!=null)window.setBackgroundDrawable(floatingFrame);
            else window.setBackgroundDrawableResource(android.R.color.transparent);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.35f);
            window.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        }
    }
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){
        PanelPlace.touched(event);
        return fileHoldActions!=null&&fileHoldActions.dispatch(event,super::dispatchTouchEvent)||super.dispatchTouchEvent(event);
    }
    void setUserCloseAction(Runnable action){userClose=action;}
    void setBackNavigation(java.util.function.BooleanSupplier action){navigateBack=action;}
    void setParentOnBack(Runnable action){parentBack=action;}
    private void handleBack(){
        if(fileHoldActions!=null&&(fileHoldActions.isOpen()||fileHoldActions.isTracking())){fileHoldActions.stop();return;}
        if(navigateBack!=null&&navigateBack.getAsBoolean())return;
        if(parentBack!=null){Runnable parent=parentBack;dismiss();parent.run();return;}
        super.onBackPressed();
    }
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){handleBack();}
    private void updateFloatingBlur(boolean enabled){
        Window window=getWindow();
        if(floatingFrame==null||window==null||Build.VERSION.SDK_INT<Build.VERSION_CODES.S)return;
        // Foreground and outline stay opaque. Use the system's bounded, rounded background blur.
        // The studio look is solid: text showing through a sheet only makes both harder to read.
        enabled&=!theme.expressive;
        int fill=enabled?(theme.sheet&0x00FFFFFF)|(DesignSystem.COMPACT_GLASS_OPACITY<<24):theme.sheet;
        floatingFrame.setColor(fill);
        window.setBackgroundBlurRadius(enabled?Math.min(dp(14),56):0);
    }
    @Override protected void onStart(){
        super.onStart();
        Window window=getWindow();
        if(floatingFrame!=null&&window!=null&&Build.VERSION.SDK_INT>=Build.VERSION_CODES.S){
            blurManager=window.getWindowManager();
            if(blurManager!=null){
                updateFloatingBlur(blurManager.isCrossWindowBlurEnabled());
                blurManager.addCrossWindowBlurEnabledListener(blurListener);
            }
        }
        if(android.os.Build.VERSION.SDK_INT>=33){
            backCallback=this::handleBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);
        }
    }
    @Override protected void onStop(){
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.S&&blurManager!=null){
            blurManager.removeCrossWindowBlurEnabledListener(blurListener);
            blurManager=null;
        }
        if(android.os.Build.VERSION.SDK_INT>=33&&backCallback!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallback=null;
        }
        super.onStop();
    }

    void allowWrappingTitle(int closeDescription){
        titleLabel.setMaxLines(Integer.MAX_VALUE);
        titleLabel.setEllipsize(null);
        titleLabel.setTypeface(getContext().getResources().getFont(R.font.inter_medium));
        titleLabel.setMinimumHeight(dp(DesignSystem.TOUCH_MIN_DP));
        titleLabel.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        closeButton.setContentDescription(getContext().getText(closeDescription));
        if(android.os.Build.VERSION.SDK_INT>=28)titleLabel.setAccessibilityHeading(true);
    }

    void reviewList(View list,int height){
        if(scrollBody==null)throw new IllegalStateException("Review list needs a compact sheet");
        int index=panel.indexOfChild(scrollBody);
        if(scrollBody instanceof ScrollView)((ScrollView)scrollBody).removeView(content);
        panel.removeViewAt(index);
        if(content.getChildCount()>0)panel.addView(content,index++,new LinearLayout.LayoutParams(-1,-2));
        panel.addView(list,index,new LinearLayout.LayoutParams(-1,height));
        scrollBody=list;
    }

    void fixedFooter(View footer){
        panel.addView(footer,panel.indexOfChild(actions),new LinearLayout.LayoutParams(-1,-2));
    }

    /** A page of its own: the tab bar stays below it, and is also how it is left. */
    void page(View rail){
        closeButton.setVisibility(View.GONE);
        panel.setPadding(dp(12),dp(4),dp(12),0);panel.setClipToPadding(false);panel.setClipChildren(false);
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,-2);place.setMargins(-dp(12),0,-dp(12),0);
        panel.addView(rail,place);
        Window window=getWindow();
        // Moving between tabs must not slide or dim whole windows.
        if(window!=null){window.setWindowAnimations(0);window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);}
    }
    void headerLead(View action){heading.addView(action,0,new LinearLayout.LayoutParams(dp(48),dp(48)));leadShown(action,action.getVisibility()==View.VISIBLE);}
    /** A page inside a page has one arrow: the one that goes back a step takes the place of the one that leaves. */
    void leadShown(View action,boolean show){action.setVisibility(show?View.VISIBLE:View.GONE);if(reader)closeButton.setVisibility(show?View.GONE:View.VISIBLE);}
    void retitle(String title){titleLabel.setText(title);}
    void headerAction(View action){heading.addView(action,heading.getChildCount()-(reader?0:1));}
    TextView text(String value,int size,int color){TextView text=new TextView(getContext());text.setText(value);text.setTextSize(size);text.setTextColor(color);text.setGravity(Gravity.CENTER_VERTICAL);text.setTypeface(getContext().getResources().getFont(R.font.inter));return text;}
    Button action(String label,boolean primary,boolean destructive,Runnable action){
        // A caller may give the button its own work later, so any listener makes it worth showing.
        boolean[] built={false};
        Controls.Key button=new Controls.Key(getContext()){
            @Override public void setOnClickListener(View.OnClickListener work){super.setOnClickListener(work);if(action==null&&built!=null&&built[0]){built[0]=false;spare.remove(this);setVisibility(View.VISIBLE);actions.setVisibility(View.VISIBLE);}}
        };
        if(action==null)spare.add(button);
        // What cannot be taken back is said in words.
        if(destructive)button.worded();
        if(primary)button.strong();
        button.setText(label);button.setAllCaps(false);button.setTextSize(14);
        button.setTypeface(getContext().getResources().getFont(R.font.inter_medium));
        button.setMinHeight(dp(DesignSystem.TOUCH_MIN_DP));button.setMinimumHeight(dp(DesignSystem.TOUCH_MIN_DP));
        button.setPaddingRelative(dp(20),dp(7),dp(20),dp(7));button.setMinWidth(dp(96));button.setGravity(Gravity.CENTER);
        button.setStateListAnimator(null);
        int fill=primary?(destructive?0xFFBD3046:theme.keyActionFill()):theme.expressive?theme.container:Color.TRANSPARENT;
        int ink=primary?(destructive?Color.WHITE:theme.keyActionInk()):theme.ink;
        int[] disabled={-android.R.attr.state_enabled};
        int radius=dp(24);
        button.setTextColor(new ColorStateList(new int[][]{disabled,new int[0]},new int[]{theme.muted,ink}));
        android.graphics.drawable.StateListDrawable backgrounds=new android.graphics.drawable.StateListDrawable();
        backgrounds.addState(disabled,shape(theme.skeleton,radius));
        backgrounds.addState(new int[0],shape(fill,radius));
        button.setBackground(new RippleDrawable(pressTint(ink),backgrounds,shape(Color.WHITE,radius)));
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(-2,-2);
        if(actions.getChildCount()>0)layout.setMarginStart(dp(8));
        actions.addView(button,layout);
        button.setOnClickListener(v->{dismiss();if(action!=null)action.run();});
        built[0]=true;
        if(isShowing())actions.post(this::hideSpare);
        return button;
    }

    /** "Done" and "Cancel" only repeat the close button at the top, so they are left out while it is there. */
    private final java.util.ArrayList<View> spare=new java.util.ArrayList<>();
    private void hideSpare(){
        if(userClose!=null||closeButton.getVisibility()!=View.VISIBLE)return;
        for(View one:spare)one.setVisibility(View.GONE);
        boolean any=false;
        for(int i=0;i<actions.getChildCount();i++)any|=actions.getChildAt(i).getVisibility()==View.VISIBLE;
        if(!any)actions.setVisibility(View.GONE);
    }
    /** Buttons are as wide as their words; when a language needs more than one line they share it equally. */
    private void fitActions(){
        int room=Math.min(getContext().getResources().getDisplayMetrics().widthPixels-dp(24),reader?Integer.MAX_VALUE:dp(560))-dp(32),wanted=0,count=actions.getChildCount();
        for(int i=0;i<count;i++){
            View child=actions.getChildAt(i);
            if(!(child instanceof Button)||!(child.getLayoutParams() instanceof LinearLayout.LayoutParams)||child.getLayoutParams().width!=-2)return;
            if(child.getVisibility()!=View.GONE&&ActionIcon.of(((Button)child).getText())==0)
                wanted+=Math.max(dp(96),Math.round(((Button)child).getPaint().measureText(((Button)child).getText().toString()))+dp(40))+dp(8);
            else wanted+=dp(72);
        }
        if(count==0||wanted<=room)return;
        for(int i=0;i<count;i++){
            Button button=(Button)actions.getChildAt(i);LinearLayout.LayoutParams place=(LinearLayout.LayoutParams)button.getLayoutParams();
            place.width=0;place.weight=1;button.setMinWidth(0);button.setMinimumWidth(0);button.setPaddingRelative(dp(10),dp(7),dp(10),dp(7));button.setLayoutParams(place);
        }
    }
    private static ColorStateList pressTint(int ink){
        return ColorStateList.valueOf((ink&0x00FFFFFF)|0x2E000000);
    }
    @Override public void show(){
        hideSpare();
        if(actions.getOrientation()==LinearLayout.HORIZONTAL){actions.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);fitActions();}
        super.show();Window window=getWindow();FocusRing.install(window,theme);
        // The dimmed page behind already sets the sheet apart; a shadow would only be cut off at the window's edge.
        if(window!=null)window.setElevation(0);content.post(()->Controls.join(content));if(window!=null){
        if(reader){window.setLayout(-1,-1);return;}
        PanelPlace.apply(window,dp(560));}
        content.post(this::startInside);}
    /** With a remote or a keyboard the first useful thing is selected, not the close button. A sheet that begins with a field is ready to type in. */
    private void startInside(){
        if(!isShowing())return;
        View now=getCurrentFocus();
        for(View at=now;at!=null;at=at.getParent() instanceof View?(View)at.getParent():null)if(at==content||at==actions)return;
        View first=first(content);
        // A long list with a search field on top is there to be read first.
        if(first instanceof android.widget.EditText&&(!content.isInTouchMode()||pressable(content)<6)){
            first.requestFocus();
            int typing=getWindow()==null?0:getWindow().getAttributes().softInputMode&android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE;
            if(typing!=android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN&&typing!=android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN&&(getContext().getResources().getConfiguration().uiMode&android.content.res.Configuration.UI_MODE_TYPE_MASK)!=android.content.res.Configuration.UI_MODE_TYPE_TELEVISION)
                getContext().getSystemService(android.view.inputmethod.InputMethodManager.class).showSoftInput(first,0);
        }else if(!content.isInTouchMode()&&!content.requestFocus(View.FOCUS_DOWN))actions.requestFocus(View.FOCUS_DOWN);
    }
    private static int pressable(View view){
        if(view.getVisibility()!=View.VISIBLE)return 0;
        int count=view.isClickable()&&!(view instanceof android.widget.EditText)?1:0;
        if(view instanceof android.view.ViewGroup)for(int i=0;i<((android.view.ViewGroup)view).getChildCount();i++)count+=pressable(((android.view.ViewGroup)view).getChildAt(i));
        return count;
    }
    private static View first(View view){
        if(view.getVisibility()!=View.VISIBLE)return null;
        if(view instanceof android.widget.EditText||view.isClickable()&&!(view instanceof android.view.ViewGroup&&((android.view.ViewGroup)view).getChildCount()>20))return view;
        if(view instanceof android.view.ViewGroup)for(int i=0;i<((android.view.ViewGroup)view).getChildCount();i++){View found=first(((android.view.ViewGroup)view).getChildAt(i));if(found!=null)return found;}
        return null;
    }
    int dp(float value){return Math.round(value*getContext().getResources().getDisplayMetrics().density);}
    static GradientDrawable shape(int color,float radius){GradientDrawable shape=new GradientDrawable();shape.setColor(color);shape.setCornerRadius(ExpressivePalette.corner(radius));return shape;}
}
