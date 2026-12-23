package dev.fastsearch.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Small feature-local components using Anything's sheet, typography and grouped-row tokens. */
final class ToolSurface {
    final Context context;
    final UiTheme theme;

    ToolSurface(Context context, UiTheme theme) {
        this.context=context;
        this.theme=theme;
    }

    int dp(float value){return Math.round(value*context.getResources().getDisplayMetrics().density);}

    TextView text(String value,int size,int color,boolean medium){
        TextView text=new TextView(context);
        text.setText(value);text.setTextSize(size);text.setTextColor(color);
        text.setTypeface(context.getResources().getFont(medium?R.font.inter_medium:R.font.inter));
        text.setGravity(Gravity.CENTER_VERTICAL);
        return text;
    }

    void heading(View view){if(android.os.Build.VERSION.SDK_INT>=28)view.setAccessibilityHeading(true);}

    LinearLayout column(){
        LinearLayout layout=new LinearLayout(context);layout.setOrientation(LinearLayout.VERTICAL);return layout;
    }

    Button action(String label,boolean primary,Runnable pressed){
        Controls.Key button=new Controls.Key(context);if(primary)button.strong();
        button.setText(label);button.setAllCaps(false);button.setTextSize(13);
        button.setTypeface(context.getResources().getFont(R.font.inter_medium));
        button.setTextColor(stateColors(primary?theme.keyActionInk():theme.ink));
        button.setGravity(Gravity.CENTER);
        button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(dp(48));button.setMinimumHeight(dp(48));
        button.setPaddingRelative(dp(8),dp(6),dp(8),dp(6));
        button.setStateListAnimator(null);
        button.setBackground(buttonBackground(primary));
        button.setOnClickListener(v->pressed.run());
        return button;
    }

    void addAction(LinearLayout parent,View action){
        LinearLayout.LayoutParams placement=new LinearLayout.LayoutParams(0,-2,1);
        if(parent.getChildCount()>0)placement.setMarginStart(dp(6));
        parent.addView(action,placement);
    }

    ImageView icon(int icon,int color){
        ImageView image=new ImageView(context);
        image.setImageResource(icon);
        if(color!=Color.TRANSPARENT){
            int ink=color==theme.ink||color==theme.muted||color==theme.accent?theme.glyphInk():color;
            image.setImageTintList(stateColors(ink));
        }
        image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return image;
    }

    ImageButton iconButton(int icon,String description,Runnable pressed){
        ImageButton button=new ImageButton(context);
        button.setImageResource(icon);button.setImageTintList(stateColors(theme.glyphInk()));
        button.setContentDescription(description);button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setPadding(dp(13),dp(13),dp(13),dp(13));button.setStateListAnimator(null);
        button.setBackground(buttonBackground(false));
        button.setOnClickListener(v->pressed.run());
        return button;
    }

    private ColorStateList stateColors(int enabled){
        return new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},
                new int[]{(enabled&0x00FFFFFF)|0x88000000,enabled});
    }

    GradientDrawable panel(){
        GradientDrawable panel=AppSheet.shape(theme.card,dp(26));return panel;
    }

    private RippleDrawable buttonBackground(boolean primary){
        int radius=dp(24),tone=primary?theme.keyActionInk():theme.glyphInk();
        GradientDrawable fill=AppSheet.shape(primary?theme.keyActionFill():GroupedSurface.fill(theme,false),radius);
        return new RippleDrawable(ColorStateList.valueOf((tone&0x00FFFFFF)|0x2B000000),
                fill,AppSheet.shape(Color.WHITE,radius));
    }
}
