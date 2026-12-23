package dev.fastsearch.android;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

/** The system alert, dressed like the rest of the app: filled fields and rounded buttons. */
final class AnythingDialog extends AlertDialog.Builder {
    AnythingDialog(Context context){super(context);}

    @Override public AlertDialog create(){
        AlertDialog dialog=super.create();
        View decor=dialog.getWindow()==null?null:dialog.getWindow().getDecorView();
        if(decor!=null)decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){view.removeOnAttachStateChangeListener(this);dress(dialog,view);}
            @Override public void onViewDetachedFromWindow(View view){}
        });
        return dialog;
    }

    private static void dress(AlertDialog dialog,View decor){
        UiTheme theme=UiTheme.resolve(dialog.getContext());float density=decor.getResources().getDisplayMetrics().density;
        fields(decor,theme,density);
        Button yes=dialog.getButton(AlertDialog.BUTTON_POSITIVE),no=dialog.getButton(AlertDialog.BUTTON_NEGATIVE),other=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        boolean choice=shown(yes)&&shown(no);
        button(yes,choice?theme.keyActionFill():theme.selected,choice?theme.keyActionInk():theme.ink,density);
        button(no,theme.selected,theme.ink,density);button(other,theme.selected,theme.ink,density);
    }
    private static boolean shown(Button button){return button!=null&&button.getVisibility()==View.VISIBLE&&button.length()>0;}
    private static void button(Button button,int fill,int text,float density){
        if(!shown(button))return;
        int side=Math.round(18*density);
        GradientDrawable shape=AppSheet.shape(fill,Math.round(22*density));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(text&0x00FFFFFF|0x24000000),shape,null));
        button.setAllCaps(false);button.setPadding(side,0,side,0);button.setMinHeight(Math.round(44*density));
        // A disabled button keeps its shape and fades its label.
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled},{}},new int[]{text&0x00FFFFFF|0x80000000,text}));
        ViewGroup.LayoutParams params=button.getLayoutParams();
        if(params instanceof ViewGroup.MarginLayoutParams){((ViewGroup.MarginLayoutParams)params).setMarginStart(Math.round(6*density));button.setLayoutParams(params);}
    }
    private static void fields(View view,UiTheme theme,float density){
        if(view instanceof EditText){
            int side=Math.round(16*density),edge=Math.round(12*density);
            view.setBackground(AppSheet.shape(theme.selected,Math.round(18*density)));view.setPadding(side,edge,side,edge);
            if(view.getParent() instanceof LinearLayout&&((LinearLayout)view.getParent()).getOrientation()==LinearLayout.VERTICAL&&view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams){
                ViewGroup.MarginLayoutParams stacked=(ViewGroup.MarginLayoutParams)view.getLayoutParams();
                if(stacked.topMargin==0){stacked.topMargin=Math.round(8*density);view.setLayoutParams(stacked);}
            }
            // A field handed over on its own sits flush with the window edge; give it the title's margin.
            ViewGroup.LayoutParams params=view.getLayoutParams();
            if(!(view.getParent() instanceof LinearLayout)&&params instanceof ViewGroup.MarginLayoutParams){
                ViewGroup.MarginLayoutParams margins=(ViewGroup.MarginLayoutParams)params;
                if(margins.leftMargin==0&&margins.rightMargin==0){int gap=Math.round(20*density);margins.setMargins(gap,Math.round(8*density),gap,Math.round(8*density));view.setLayoutParams(margins);}
            }
            return;
        }
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++)fields(group.getChildAt(i),theme,density);}
    }
}
