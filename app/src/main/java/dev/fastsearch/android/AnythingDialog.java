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
        android.widget.ListView list=dialog.getListView();
        if(list!=null){
            list.setDivider(null);
            boolean many=list.getChoiceMode()==android.widget.ListView.CHOICE_MODE_MULTIPLE;
            for(int i=0;i<list.getChildCount();i++)mark(list.getChildAt(i),theme,many);
            list.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener(){
                @Override public void onChildViewAdded(View parent,View child){mark(child,theme,many);}
                @Override public void onChildViewRemoved(View parent,View child){}
            });
        }
        FocusRing.install(dialog.getWindow(),theme);
        Button yes=dialog.getButton(AlertDialog.BUTTON_POSITIVE),no=dialog.getButton(AlertDialog.BUTTON_NEGATIVE),other=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        boolean choice=shown(yes)&&shown(no);
        button(yes,theme,choice,choice?theme.keyActionFill():theme.selected,choice?theme.keyActionInk():theme.ink,density);
        button(no,theme,false,theme.selected,theme.ink,density);button(other,theme,false,theme.selected,theme.ink,density);
        order(yes,no,other);
    }
    /** The same places on a phone, a tablet and a television: the main choice last, at the end. */
    private static void order(Button yes,Button no,Button other){
        if(yes==null||no==null||other==null||!(yes.getParent() instanceof android.widget.LinearLayout)||no.getParent()!=yes.getParent()||other.getParent()!=yes.getParent())return;
        android.widget.LinearLayout bar=(android.widget.LinearLayout)yes.getParent();
        if(bar.getOrientation()!=android.widget.LinearLayout.HORIZONTAL)return;
        for(int i=bar.getChildCount()-1;i>=0;i--)if(!(bar.getChildAt(i) instanceof Button))bar.removeViewAt(i);
        bar.removeView(yes);bar.removeView(no);bar.removeView(other);
        bar.setGravity(android.view.Gravity.END|android.view.Gravity.CENTER_VERTICAL);
        bar.addView(other);bar.addView(new android.widget.Space(bar.getContext()),new android.widget.LinearLayout.LayoutParams(0,1,1));
        bar.addView(no);bar.addView(yes);
    }
    private static void mark(View row,UiTheme theme,boolean many){
        if(!(row instanceof android.widget.CheckedTextView)||Boolean.TRUE.equals(row.getTag()))return;
        android.widget.CheckedTextView line=(android.widget.CheckedTextView)row;line.setTag(true);
        line.setCheckMarkDrawable(null);
        line.setCompoundDrawablesRelativeWithIntrinsicBounds(many?Controls.tickMark(row.getContext(),theme):Controls.choiceMark(row.getContext(),theme),null,null,null);
        line.setTypeface(row.getResources().getFont(R.font.inter));line.setTextSize(16);line.setTextColor(theme.ink);
    }
    private static boolean shown(Button button){return button!=null&&button.getVisibility()==View.VISIBLE&&button.length()>0;}
    private static void picture(Button button,UiTheme theme,int icon,boolean strong,float density){
        int wide=Math.round(56*density),high=Math.round(48*density);
        button.setTooltipText(button.getText());button.setContentDescription(button.getText());
        button.setBackground(IconShape.act(button.getContext(),theme,icon,strong));
        button.setTextColor(0);button.setPadding(0,0,0,0);button.setSingleLine(true);
        button.setMinWidth(0);button.setMinimumWidth(0);button.setMinHeight(0);button.setMinimumHeight(0);button.setStateListAnimator(null);
        ViewGroup.LayoutParams place=button.getLayoutParams();place.width=high;place.height=high;
        if(place instanceof ViewGroup.MarginLayoutParams)((ViewGroup.MarginLayoutParams)place).setMarginStart(wide-high+Math.round(4*density));
        button.setLayoutParams(place);
        button.addTextChangedListener(new android.text.TextWatcher(){
            @Override public void beforeTextChanged(CharSequence was,int from,int count,int after){}
            @Override public void onTextChanged(CharSequence now,int from,int before,int count){button.setContentDescription(now);button.setTooltipText(now);}
            @Override public void afterTextChanged(android.text.Editable now){}
        });
    }
    private static void button(Button button,UiTheme theme,boolean strong,int fill,int text,float density){
        if(!shown(button))return;
        int side=Math.round(18*density);
        GradientDrawable shape=AppSheet.shape(fill,Math.round(22*density));
        int icon=ActionIcon.of(button.getText());
        // Deleting and removing keep their words; everything else is said by its picture.
        if(icon!=0&&icon!=R.drawable.ic_delete){picture(button,theme,icon,strong,density);return;}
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
