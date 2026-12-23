package dev.fastsearch.android;

import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;

import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

/** Playback-specific frosted content inside the standard native bottom sheet. */
final class PlaybackSheetUi {
    private final AppSheet sheet;
    private final LinearLayout body;
    private final int ink,muted,accent;
    private final MediaStyle style;

    PlaybackSheetUi(AppSheet sheet){
        this.sheet=sheet;
        style=new MediaStyle(sheet.theme,false);ink=style.ink;
        muted=style.muted;
        accent=style.accent;
        body=new LinearLayout(sheet.getContext());body.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(body,new LinearLayout.LayoutParams(-1,-2));
    }

    /** One choice as its shape with a short name below, four beside each other. */
    void tile(String label,int icon,int id,boolean on,Runnable action){
        if(tiles==null||tiles.getChildCount()==4){
            tiles=new LinearLayout(sheet.getContext());tiles.setWeightSum(4);
            body.addView(tiles,new LinearLayout.LayoutParams(-1,-2));
        }
        LinearLayout tile=new LinearLayout(sheet.getContext());tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);tile.setId(id);tile.setPadding(dp(4),dp(10),dp(4),dp(8));
        ImageView shape=new ImageView(sheet.getContext());shape.setImageDrawable(IconShape.of(sheet.getContext(),sheet.theme,icon,48));
        shape.setDuplicateParentStateEnabled(true);shape.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tile.addView(shape,new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView name=sheet.text(label,12,on?accent:ink);name.setGravity(Gravity.CENTER);name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);name.setPadding(0,dp(6),0,0);
        tile.addView(name,new LinearLayout.LayoutParams(-1,-2));
        tile.setActivated(on);tile.setFocusable(true);tile.setContentDescription(label);
        tile.setOnClickListener(view->{TouchFeedback.play(view,TouchFeedback.Cue.TAP);action.run();});
        IconShape.springy(tile);
        tiles.addView(tile,new LinearLayout.LayoutParams(0,-2,1));
    }
    private LinearLayout tiles;

    TextView readout(int icon,String caption){
        LinearLayout sample=new LinearLayout(sheet.getContext());
        sample.setGravity(Gravity.CENTER_VERTICAL);
        sample.setPaddingRelative(dp(8),dp(6),dp(8),dp(3));
        ImageView glyph=new ImageView(sheet.getContext());glyph.setImageDrawable(IconShape.of(sheet.getContext(),sheet.theme,icon,44));
        glyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        sample.addView(glyph,new LinearLayout.LayoutParams(dp(44),dp(44)));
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
        style.slider(slider,sheet.getContext().getResources().getDisplayMetrics().density);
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
        Button option=new Controls.Key(sheet.getContext());option.setId(id);
        format(option,false,selected);
        option.setText(label);
        option.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        option.setCompoundDrawablePadding(dp(10));
        option.setCompoundDrawablesRelative(icon(icon,selected?accent:ink,19),null,
                subpage?icon(R.drawable.ic_chevron_right,muted,16):selected?icon(R.drawable.ic_check,accent,16):null,null);
        option.setSelected(selected);
        option.setOnClickListener(view->action.run());
        LinearLayout.LayoutParams row=new LinearLayout.LayoutParams(-1,-2);row.bottomMargin=dp(4);
        body.addView(option,row);
    }

    Button footer(String label,boolean primary,Runnable afterDismiss){
        Button button=sheet.action(label,primary,false,afterDismiss);
        format(button,primary,false);
        return button;
    }

    private void format(Button button,boolean primary,boolean selected){
        button.setAllCaps(false);button.setTextSize(14);
        button.setTextColor(primary?style.onAccent:ink);
        button.setTypeface(sheet.getContext().getResources().getFont(R.font.inter_medium));
        button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(dp(48));
        button.setPaddingRelative(dp(11),dp(7),dp(11),dp(7));button.setStateListAnimator(null);
        int fill=primary?accent:selected?(accent&0x00FFFFFF)|0x3D000000:style.tonal;
        button.setBackground(style.key(fill,dp(20)));
    }

    private Drawable icon(int id,int color,int size){
        Drawable glyph=sheet.getContext().getDrawable(id).mutate();
        glyph.setTint(color);glyph.setBounds(0,0,dp(size),dp(size));return glyph;
    }
    private int dp(float value){return sheet.dp(value);}
}
