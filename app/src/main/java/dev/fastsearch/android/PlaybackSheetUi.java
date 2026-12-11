package dev.fastsearch.android;

import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** Playback-specific frosted content inside the standard native bottom sheet. */
final class PlaybackSheetUi {
    private final AppSheet sheet;
    private final LinearLayout body;
    private final int ink,muted,accent,outline;
    private final boolean dark;

    PlaybackSheetUi(AppSheet sheet,boolean video,Bitmap frame){
        this.sheet=sheet;dark=video||sheet.theme.dark;
        ink=dark?0xfff2f5ff:0xff182447;
        muted=dark?0xffc6d0ec:0xff3a4d74;
        accent=sheet.theme.decorativeColor(dark?0xffb9caff:0xff3450a4);
        outline=sheet.theme.decorativeColor(dark?0x55c6d3ff:0x66959fca);
        ImageView backdrop=new ImageView(sheet.getContext());
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        if(frame!=null&&!frame.isRecycled()){
            BitmapDrawable tint=new BitmapDrawable(sheet.getContext().getResources(),frame);
            tint.setFilterBitmap(true);backdrop.setImageDrawable(tint);
        }else backdrop.setImageDrawable(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,sheet.theme.decorativeGradient(dark
                ?new int[]{0xff245a6f,0xff45549f,0xff874476}
                :new int[]{0xffa5dfe5,0xffacbafb,0xffedbadf})));
        if(Build.VERSION.SDK_INT>=31)backdrop.setRenderEffect(
                RenderEffect.createBlurEffect(dp(44),dp(44),Shader.TileMode.CLAMP));
        FrameLayout glass=new FrameLayout(sheet.getContext());
        glass.setBackground(AppSheet.shape(Color.TRANSPARENT,dp(18)));
        glass.setClipToOutline(true);
        glass.addView(backdrop,new FrameLayout.LayoutParams(-1,-1));
        GradientDrawable glaze=new GradientDrawable(GradientDrawable.Orientation.TL_BR,sheet.theme.decorativeGradient(dark
                ?new int[]{0xd1232e5a,0xca171d38,0xd138234d}
                :new int[]{0xd8f6fbff,0xd3dce7ff,0xd8ecdafb}));
        glaze.setCornerRadius(dp(18));glaze.setStroke(dp(1),outline);
        body=new LinearLayout(sheet.getContext());body.setOrientation(LinearLayout.VERTICAL);
        body.setPaddingRelative(dp(7),dp(7),dp(7),dp(7));body.setBackground(glaze);
        glass.addView(body,new FrameLayout.LayoutParams(-1,-2));
        sheet.content.addView(glass,new LinearLayout.LayoutParams(-1,-2));
    }

    TextView readout(int icon,String caption){
        LinearLayout sample=new LinearLayout(sheet.getContext());
        sample.setGravity(Gravity.CENTER_VERTICAL);
        sample.setPaddingRelative(dp(8),dp(6),dp(8),dp(3));
        ImageView glyph=new ImageView(sheet.getContext());glyph.setImageDrawable(icon(icon,accent,19));
        glyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        glyph.setPadding(dp(8),dp(8),dp(8),dp(8));
        glyph.setBackground(AppSheet.shape(dark?0x279fbcff:0x266886dc,dp(11)));
        sample.addView(glyph,new LinearLayout.LayoutParams(dp(36),dp(36)));
        TextView label=sheet.text(caption,13,muted);
        LinearLayout.LayoutParams labelSize=new LinearLayout.LayoutParams(0,-2,1);
        labelSize.setMarginStart(dp(9));labelSize.setMarginEnd(dp(6));sample.addView(label,labelSize);
        TextView value=sheet.text("",20,ink);
        value.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        value.setTypeface(sheet.getContext().getResources().getFont(R.font.inter_semibold));
        sample.addView(value,new LinearLayout.LayoutParams(-2,-2));
        body.addView(sample,new LinearLayout.LayoutParams(-1,-2));
        return value;
    }

    void slider(SeekBar slider){
        slider.setMinimumHeight(dp(48));
        slider.setProgressTintList(ColorStateList.valueOf(accent));
        slider.setThumbTintList(ColorStateList.valueOf(dark?0xffd6e1ff:0xff3450a4));
        slider.setProgressBackgroundTintList(ColorStateList.valueOf(dark?0x77b4c5ed:0x70617cae));
        slider.setSplitTrack(false);
        slider.setPaddingRelative(dp(13),0,dp(13),0);
        body.addView(slider,new LinearLayout.LayoutParams(-1,dp(48)));
    }

    void range(String low,String middle,String high){
        LinearLayout range=new LinearLayout(sheet.getContext());
        range.setPaddingRelative(dp(13),0,dp(13),dp(4));
        range.setGravity(Gravity.CENTER_VERTICAL);
        int[] gravity={Gravity.START,Gravity.CENTER,Gravity.END};
        String[] labels={low,middle,high};
        for(int i=0;i<labels.length;i++){
            TextView label=sheet.text(labels[i],12,muted);label.setGravity(gravity[i]|Gravity.CENTER_VERTICAL);
            range.addView(label,new LinearLayout.LayoutParams(0,-2,i==1?1.3f:1));
        }
        body.addView(range,new LinearLayout.LayoutParams(-1,-2));
    }

    void note(String label){
        TextView message=sheet.text(label,13,muted);
        message.setPaddingRelative(dp(9),dp(8),dp(9),dp(8));
        body.addView(message,new LinearLayout.LayoutParams(-1,-2));
    }

    void option(String label,int icon,int id,boolean subpage,boolean selected,Runnable action){
        Button option=new Button(sheet.getContext());option.setId(id);
        format(option,false,selected);
        option.setText(label);
        option.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        option.setCompoundDrawablePadding(dp(10));
        option.setCompoundDrawablesRelative(icon(icon,selected?accent:ink,19),null,
                subpage?icon(R.drawable.ic_chevron_right,muted,16):selected?icon(R.drawable.ic_check,accent,16):null,null);
        option.setSelected(selected);
        option.setOnClickListener(view->action.run());
        LinearLayout.LayoutParams row=new LinearLayout.LayoutParams(-1,-2);row.bottomMargin=dp(3);
        body.addView(option,row);
    }

    Button footer(String label,boolean primary,Runnable afterDismiss){
        Button button=sheet.action(label,primary,false,afterDismiss);
        format(button,primary,false);
        return button;
    }

    private void format(Button button,boolean primary,boolean selected){
        button.setAllCaps(false);button.setTextSize(14);
        button.setTextColor(primary?(dark?0xff101b3d:Color.WHITE):ink);
        button.setTypeface(sheet.getContext().getResources().getFont(R.font.inter_medium));
        button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(dp(48));
        button.setPaddingRelative(dp(11),dp(7),dp(11),dp(7));button.setStateListAnimator(null);
        int fill=primary?(dark?0xffbecdff:0xff3854a5):
                selected?(dark?0x536e89d3:0x535778d4):(dark?0x24dae4ff:0x2f5369ac);
        GradientDrawable shape=AppSheet.shape(fill,dp(13));shape.setStroke(dp(1),outline);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark?0x46dadeff:0x47516ac2),
                shape,AppSheet.shape(Color.WHITE,dp(13))));
    }

    private Drawable icon(int id,int color,int size){
        Drawable glyph=sheet.getContext().getDrawable(id).mutate();
        glyph.setTint(color);glyph.setBounds(0,0,dp(size),dp(size));return glyph;
    }
    private int dp(float value){return sheet.dp(value);}
}
