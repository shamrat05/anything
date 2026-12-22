package dev.fastsearch.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** Tool screens use the same surface, typography, and action states as file panels. */
final class ToolScreenStyle {
    private final Context context;
    private final UiTheme theme;
    ToolScreenStyle(Context context,UiTheme theme){this.context=context;this.theme=theme;}
    int dp(int value){return Math.round(value*context.getResources().getDisplayMetrics().density);}
    LinearLayout column(){LinearLayout view=new LinearLayout(context);view.setOrientation(LinearLayout.VERTICAL);return view;}
    LinearLayout row(){LinearLayout view=new LinearLayout(context);view.setGravity(Gravity.CENTER_VERTICAL);return view;}
    void inset(View view,int horizontal,int vertical){view.setPaddingRelative(dp(horizontal),dp(vertical),dp(horizontal),dp(vertical));}
    private GradientDrawable shape(int fill,int stroke,int radius){
        GradientDrawable drawable=AppSheet.shape(fill,dp(radius));
        if(stroke!=Color.TRANSPARENT)drawable.setStroke(dp(1),stroke);
        return drawable;
    }
    GradientDrawable panel(){return shape(theme.card,theme.line,16);}
    private RippleDrawable ripple(GradientDrawable background,int radius){
        return new RippleDrawable(ColorStateList.valueOf(theme.dark?0x33FFFFFF:0x22155CCE),
                background,shape(Color.WHITE,Color.TRANSPARENT,radius));
    }
    TextView text(CharSequence label,int sp,int color){
        TextView view=new TextView(context);view.setText(label);view.setTextSize(sp);view.setTextColor(color);
        view.setTypeface(context.getResources().getFont(R.font.inter));
        view.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);return view;
    }
    TextView title(CharSequence label,int sp){
        TextView view=text(label,sp,theme.ink);
        view.setTypeface(context.getResources().getFont(R.font.inter_medium));
        if(Build.VERSION.SDK_INT>=28)view.setAccessibilityHeading(true);
        return view;
    }
    ImageButton back(Runnable action){
        ImageButton button=new ImageButton(context);
        button.setImageResource(R.drawable.ic_back);button.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        button.setContentDescription(ToolScreenStyle.this.context.getString(R.string.tool_screen_style_back));button.setBackground(ripple(null,24));button.setPadding(dp(12),dp(12),dp(12),dp(12));
        button.setOnClickListener(v->action.run());return button;
    }
    Button button(String label,boolean primary,Runnable action){
        Button button=new Button(context);button.setAllCaps(false);button.setText(label);button.setTextSize(14);
        button.setTypeface(context.getResources().getFont(R.font.inter_medium));
        button.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);button.setMinHeight(dp(48));button.setMinimumWidth(0);
        button.setTextColor(new ColorStateList(new int[][]{ {-android.R.attr.state_enabled},{} },
                new int[]{theme.muted,primary?theme.primaryInk():theme.ink}));
        button.setBackground(ripple(primary?theme.primaryAction(dp(14)):shape(theme.expressive?theme.container:theme.surface,theme.expressive?theme.container:theme.line,14),14));
        inset(button,10,8);button.setOnClickListener(v->action.run());return button;
    }
    void add(LinearLayout parent,View child,int gap){
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(-1,-2);
        if(parent.getChildCount()>0)layout.topMargin=dp(gap);
        parent.addView(child,layout);
    }
    void weight(LinearLayout parent,View child){
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(0,-2,1);
        if(parent.getChildCount()>0)layout.setMarginStart(dp(8));parent.addView(child,layout);
    }
    LinearLayout header(LinearLayout root,View back,TextView title){
        LinearLayout header=row();header.setBackgroundColor(theme.chrome);inset(header,12,4);
        header.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout.LayoutParams label=new LinearLayout.LayoutParams(0,-2,1);
        label.setMarginStart(dp(8));header.addView(title,label);
        if(context instanceof android.app.Activity)AnythingNavigation.addHome(header,(android.app.Activity)context,theme);
        root.addView(header);divider(root);return header;
    }
    void divider(LinearLayout layout){
        View line=new View(context);line.setBackgroundColor(theme.line);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);layout.addView(line,new LinearLayout.LayoutParams(-1,dp(1)));
    }
    LinearLayout notice(String title,String message){
        LinearLayout notice=column();notice.setBackground(panel());inset(notice,16,14);
        add(notice,title(title,18),0);
        if(!message.isEmpty())add(notice,text(message,14,theme.muted),6);
        return notice;
    }
    ProgressBar spinner(){
        ProgressBar progress=new ProgressBar(context,null,android.R.attr.progressBarStyleSmall);
        progress.setIndeterminateTintList(ColorStateList.valueOf(theme.accent));
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return progress;
    }
}
