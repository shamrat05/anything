package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

/** Start-edge destinations with a single optional pinned tools shortcut. */
final class StorageDrawer extends Dialog {
    private static final int TOUCH_DP=48, ICON_DP=21, ICON_GAP_DP=13, ROW_SIDE_DP=12;
    private final Activity owner;
    private final UiTheme theme;
    private final LinearLayout items,footer;
    private boolean firstSection=true,primarySection;
    private float touchX,touchY;
    private boolean swipe;
    private final java.util.ArrayList<View> pickable=new java.util.ArrayList<>();
    private final int[] hitLocation=new int[2];
    private final android.graphics.Rect hitBounds=new android.graphics.Rect();
    private final java.util.Map<String,View> actions=new java.util.LinkedHashMap<>();

    StorageDrawer(Activity activity){
        super(activity);owner=activity;theme=UiTheme.resolve(activity);requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel=new LinearLayout(activity);panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,theme.dark
                ?new int[]{0xFF242424,0xFF111111}:new int[]{Color.WHITE,0xFFF6F6F6}));
        panel.setPaddingRelative(dp(14),dp(8),dp(14),dp(6));
        LinearLayout heading=new LinearLayout(activity);heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=label(activity.getString(R.string.app_name),19,theme.ink);
        title.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        title.setPaddingRelative(dp(ROW_SIDE_DP),0,dp(8),0);title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        title.setMinHeight(dp(TOUCH_DP));
        heading.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        ImageButton close=new ImageButton(activity);close.setImageResource(R.drawable.ic_close);
        close.setImageTintList(ColorStateList.valueOf(theme.ink));
        close.setContentDescription(activity.getText(R.string.storage_drawer_close));
        close.setPadding(dp(13),dp(13),dp(13),dp(13));close.setBackground(ripple(Color.TRANSPARENT,theme.ink,24));
        close.setOnClickListener(view->dismiss());
        heading.addView(close,new LinearLayout.LayoutParams(dp(TOUCH_DP),dp(TOUCH_DP)));
        panel.addView(heading,new LinearLayout.LayoutParams(-1,-2));

        ScrollView scroll=new MenuDragScroll(activity,this::actionAt);scroll.setVerticalScrollBarEnabled(false);
        panel.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        items=new LinearLayout(activity);items.setOrientation(LinearLayout.VERTICAL);items.setPadding(0,0,0,dp(12));
        scroll.addView(items,new ScrollView.LayoutParams(-1,-2));
        footer=new LinearLayout(activity);footer.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        footer.setPaddingRelative(dp(2),dp(8),dp(2),dp(5));footer.setVisibility(View.GONE);
        panel.addView(footer,new LinearLayout.LayoutParams(-1,-2));
        setContentView(panel);setCanceledOnTouchOutside(true);

        Window window=getWindow();
        if(window!=null){
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.44f);window.setGravity(Gravity.START|Gravity.TOP);
            boolean rtl=activity.getResources().getConfiguration().getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
            window.setWindowAnimations(ValueAnimator.areAnimatorsEnabled()
                    ?(rtl?R.style.StorageDrawerMotionRtl:R.style.StorageDrawerMotion):0);
        }
    }

    @Override public void show(){
        super.show();
        Window window=getWindow();
        int width=owner.getWindow().getDecorView().getWidth();
        if(width<=0)width=owner.getResources().getDisplayMetrics().widthPixels;
        if(window!=null)window.setLayout(Math.max(1,Math.min(dp(332),Math.round(width*.84f))),-1);
    }
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event){
        switch(event.getActionMasked()){
            case android.view.MotionEvent.ACTION_DOWN:
                touchX=event.getX();touchY=event.getY();swipe=true;break;
            case android.view.MotionEvent.ACTION_MOVE:
                if(swipe){
                    boolean rtl=owner.getResources().getConfiguration().getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
                    float outward=(event.getX()-touchX)*(rtl?1:-1),dy=Math.abs(event.getY()-touchY);
                    if(dy>Math.max(dp(28),outward))swipe=false;
                    if(swipe&&outward>=dp(64)&&outward>dy*1.6f){
                        android.view.MotionEvent cancel=android.view.MotionEvent.obtain(event);
                        cancel.setAction(android.view.MotionEvent.ACTION_CANCEL);
                        try{super.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
                        swipe=false;dismiss();return true;
                    }
                }
                break;
            case android.view.MotionEvent.ACTION_CANCEL:case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_POINTER_DOWN:
                swipe=false;break;
            default:break;
        }
        return super.dispatchTouchEvent(event);
    }
    int dp(float value){return Math.round(owner.getResources().getDisplayMetrics().density*value);}
    private TextView label(String text,float size,int color){
        TextView label=new TextView(owner);label.setText(text);label.setTextSize(size);label.setTextColor(color);
        label.setGravity(Gravity.CENTER_VERTICAL);label.setIncludeFontPadding(false);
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
        TextView row=label(text,primarySection?16:15,theme.ink);
        row.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        row.setPaddingRelative(dp(ROW_SIDE_DP),dp(5),dp(8),dp(5));
        row.setSelected(selected);row.setMinHeight(dp(primarySection?52:TOUCH_DP));
        row.setMaxLines(2);row.setEllipsize(android.text.TextUtils.TruncateAt.END);
        withIcon(row,icon,selected||primarySection?theme.ink:theme.muted);
        row.setBackground(ripple(selected?theme.selected:Color.TRANSPARENT,theme.ink,13));
        row.setFocusable(true);row.setOnClickListener(view->{dismiss();action.run();});pickable.add(row);
        return row;
    }
    void action(String text,int icon,boolean selected,Runnable callback){
        View entry=row(text,icon,selected,callback);
        actions.put(text,entry);items.addView(entry,new LinearLayout.LayoutParams(-1,-2));
    }
    void primaryAction(String text,int icon,Runnable callback){
        Button entry=new Button(owner);
        entry.setText(text);entry.setAllCaps(false);entry.setTextSize(14);
        entry.setTypeface(owner.getResources().getFont(R.font.inter_medium));entry.setTextColor(theme.featuredActionInk());
        entry.setStateListAnimator(null);entry.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        entry.setMinHeight(dp(TOUCH_DP));entry.setMinimumHeight(dp(TOUCH_DP));
        entry.setPaddingRelative(dp(15),dp(7),dp(16),dp(7));withIcon(entry,icon,theme.featuredActionInk());
        entry.setBackground(ripple(theme.featuredActionFill(),theme.featuredActionInk(),26));
        entry.setOnClickListener(view->{dismiss();callback.run();});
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
        volume.addView(row(text,R.drawable.ic_locations,selected,callback),new LinearLayout.LayoutParams(-1,-2));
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
