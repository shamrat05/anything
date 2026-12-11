package dev.fastsearch.android;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/** Allocates action space before measuring the elastic browsing area. */
final class ToolInputPickerLayout extends LinearLayout {
    final LinearLayout body, controls;
    final ScrollView controlScroll;
    private LinearLayout actions;

    ToolInputPickerLayout(Context context){
        super(context);setOrientation(VERTICAL);
        body=new LinearLayout(context);body.setOrientation(VERTICAL);
        addView(body,new LayoutParams(LayoutParams.MATCH_PARENT,0,1f));
        controls=new LinearLayout(context);controls.setOrientation(VERTICAL);
        // Normally all controls fit. In short/IME windows they scroll without pushing off the actions.
        controlScroll=new ScrollView(context){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int maximum=MeasureSpec.getSize(heightSpec);
                if(MeasureSpec.getMode(heightSpec)==MeasureSpec.AT_MOST){
                    int roomForResults=Math.min(dp(96),maximum/3);
                    heightSpec=MeasureSpec.makeMeasureSpec(maximum-roomForResults,MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthSpec,heightSpec);
            }
        };
        controlScroll.setFillViewport(false);
        controlScroll.addView(controls,new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        body.addView(controlScroll,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
    }

    LinearLayout addActions(Button primary,Button secondary,int surface){
        if(actions!=null)throw new IllegalStateException("Picker actions already installed.");
        actions=new LinearLayout(getContext());
        actions.setOrientation(HORIZONTAL);actions.setGravity(Gravity.CENTER_VERTICAL);actions.setBaselineAligned(false);
        actions.setBackgroundColor(surface);
        actions.setPaddingRelative(dp(12),dp(4),dp(12),dp(6));
        addAction(primary,false);
        if(secondary!=null)addAction(secondary,true);
        addView(actions,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.WRAP_CONTENT));
        return actions;
    }

    private void addAction(Button action,boolean secondary){
        // Width must be 0 with a weight, not MATCH_PARENT on both children of a horizontal row.
        LayoutParams position=new LayoutParams(0,LayoutParams.WRAP_CONTENT,1f);
        if(secondary)position.setMarginStart(dp(8));
        action.setMinWidth(0);action.setMinimumWidth(0);
        action.setMinHeight(dp(48));action.setMinimumHeight(dp(48));
        action.setSingleLine(false);action.setMaxLines(2);
        actions.addView(action,position);
    }
    private int dp(int dp){return Math.round(dp*getResources().getDisplayMetrics().density);}
}
