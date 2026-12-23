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
    GradientDrawable panel(){return shape(theme.card,Color.TRANSPARENT,26);}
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
        ImageButton back=icon(R.drawable.ic_back,context.getString(R.string.tool_screen_style_back),action);
        IconShape.quiet(back,theme,R.drawable.ic_back,theme.glyphInk());return back;
    }
    Button button(String label,boolean primary,Runnable action){
        Controls.Key button=new Controls.Key(context);if(primary)button.strong();button.setAllCaps(false);button.setText(label);button.setTextSize(14);
        button.setTypeface(context.getResources().getFont(R.font.inter_medium));
        button.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);button.setMinHeight(dp(48));button.setMinimumWidth(0);
        button.setTextColor(new ColorStateList(new int[][]{ {-android.R.attr.state_enabled},{} },
                new int[]{theme.muted,primary?theme.primaryInk():theme.ink}));
        button.setBackground(ripple(primary?theme.primaryAction(dp(24)):shape(theme.expressive?theme.container:theme.card,Color.TRANSPARENT,24),24));IconShape.springy(button);
        inset(button,10,8);button.setOnClickListener(v->action.run());return button;
    }
    /** An icon in its own tinted shape, filled while pressed or switched on, for bars. */
    ImageButton icon(int glyph,String label,Runnable action){
        ImageButton button=new ImageButton(context);
        button.setImageResource(glyph);button.setContentDescription(label);button.setTooltipText(label);
        button.setPadding(dp(14),dp(14),dp(14),dp(14));button.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        IconShape.tonal(button,theme,glyph);
        button.setOnClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.TAP);action.run();});return button;
    }
    android.widget.ImageView shape(android.graphics.drawable.Drawable drawable){
        android.widget.ImageView view=new android.widget.ImageView(context);view.setImageDrawable(drawable);
        view.setDuplicateParentStateEnabled(true);view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);return view;
    }
    /** A coloured card with its icon above a short name. */
    View tile(int glyph,String label,Runnable action){
        LinearLayout tile=column();tile.setGravity(Gravity.CENTER_HORIZONTAL);tile.setPadding(dp(6),dp(14),dp(6),dp(12));
        tile.setBackground(ripple(shape(IconShape.card(theme,IconShape.tone(context,glyph)),Color.TRANSPARENT,24),24));
        tile.addView(shape(IconShape.of(context,theme,glyph,44)),new LinearLayout.LayoutParams(dp(44),dp(44)));
        TextView name=text(label,13,theme.ink);name.setGravity(Gravity.CENTER);name.setMaxLines(2);name.setPadding(0,dp(8),0,0);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);tile.addView(name,new LinearLayout.LayoutParams(-1,-2));
        pressable(tile,label,action);return tile;
    }
    LinearLayout row(int glyph,String title,String detail,Runnable action){
        return row(IconShape.of(context,theme,glyph,44),title,detail,null,action);
    }
    LinearLayout row(android.graphics.drawable.Drawable icon,String title,String detail,String badge,Runnable action){
        LinearLayout row=row();inset(row,14,10);row.setMinimumHeight(dp(68));
        row.setBackground(ripple(shape(theme.card,Color.TRANSPARENT,24),24));
        LinearLayout.LayoutParams mark=new LinearLayout.LayoutParams(dp(44),dp(44));mark.setMarginEnd(dp(14));row.addView(shape(icon),mark);
        LinearLayout words=column();
        TextView name=text(title,16,theme.ink);name.setSingleLine();name.setEllipsize(android.text.TextUtils.TruncateAt.END);words.addView(name);
        if(detail!=null&&!detail.isEmpty()){
            TextView more=text(detail,13,theme.muted);if(detail.toString().indexOf('/')>=0){more.setSingleLine();more.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);}else{more.setMaxLines(2);more.setEllipsize(android.text.TextUtils.TruncateAt.END);}words.addView(more);
        }
        row.addView(words,new LinearLayout.LayoutParams(0,-2,1));
        if(badge!=null){
            // Only a number stands out; a time or a size is said quietly.
            boolean number=badge.length()<5&&!badge.isEmpty()&&Character.isDigit(badge.charAt(0));
            TextView count=text(badge,13,number?IconShape.onSolid(theme,IconShape.AMBER):theme.muted);count.setGravity(Gravity.CENTER);inset(count,10,4);
            if(number)count.setBackground(shape(IconShape.solid(theme,IconShape.AMBER),Color.TRANSPARENT,14));
            LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(-2,-2);at.setMarginStart(dp(10));row.addView(count,at);
        }
        pressable(row,title+(detail==null?"":", "+detail)+(badge==null?"":", "+badge),action);return row;
    }
    private void pressable(View view,String label,Runnable action){
        view.setFocusable(true);view.setContentDescription(label);IconShape.springy(view);
        view.setOnClickListener(v->{TouchFeedback.play(v,TouchFeedback.Cue.TAP);action.run();});
    }
    /** Opens a screen that has nothing on it yet: one large mark and a title, no box around them. */
    LinearLayout hero(int glyph,TextView title,TextView message){
        LinearLayout hero=column();hero.setGravity(Gravity.CENTER_HORIZONTAL);inset(hero,16,20);
        hero.addView(shape(IconShape.of(context,theme,glyph,88)),new LinearLayout.LayoutParams(dp(88),dp(88)));
        title.setGravity(Gravity.CENTER);message.setGravity(Gravity.CENTER);add(hero,title,16);add(hero,message,6);return hero;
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
        root.addView(header);return header;
    }
    void divider(LinearLayout layout){
        View line=new View(context);line.setBackgroundColor(theme.expressive?0:theme.line);
        line.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);layout.addView(line,new LinearLayout.LayoutParams(-1,dp(1)));
    }
    LinearLayout notice(String title,String message){
        LinearLayout notice=column();notice.setBackground(panel());inset(notice,20,18);
        add(notice,title(title,18),0);
        if(!message.isEmpty())add(notice,text(message,14,theme.muted),6);
        return notice;
    }
    ProgressBar spinner(){
        ProgressBar progress=new Controls.Busy(context,null,android.R.attr.progressBarStyleSmall);
        progress.setIndeterminateTintList(ColorStateList.valueOf(theme.accent));
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return progress;
    }
}
