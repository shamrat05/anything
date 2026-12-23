package dev.fastsearch.android;

import android.content.res.ColorStateList;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.ListView;

/** Connected rows: rounded ends, quiet inner corners and spacing instead of bright rules. */
final class GroupedSurface {
    static final int START=1, END=2, SOFT=0, SINGLE=START|END;
    static final int GROUP_EDGE_RADIUS_DP=10;
    private static final int FILE_ROW=4, HORIZONTAL=8, RTL=16;
    static int position(int index,int count){
        return (index==0?START:0)|(index==count-1?END:0);
    }
    static int columnPosition(int index,int count,int columns){
        if(columns<1||index<0||index>=count)return SOFT;
        return (index<columns?START:0)|(index>=count-columns?END:0);
    }
    static int fill(UiTheme theme,boolean selected){
        return selected?theme.selected:theme.expressive?theme.card:(theme.dark?0xFF171717:0xFFF0F0F0);
    }
    static void list(ListView list,UiTheme theme){
        list.setDivider(new ColorDrawable(theme.expressive?0:theme.surface));
        // Rows with rounded inner corners need a gap between them, or the corners look like nicks.
        list.setDividerHeight(dp(list,theme.expressive?2:1));
    }
    static void actionCell(View cell,UiTheme theme,int index,int count,boolean rtl){
        bind(cell,theme,position(index,count)|HORIZONTAL|(rtl?RTL:0),false);
    }
    static float[] horizontalRadii(float outer,int edges,boolean rtl){
        float left=(edges&(rtl?END:START))!=0?outer:0;
        float right=(edges&(rtl?START:END))!=0?outer:0;
        return new float[]{left,left,right,right,right,right,left,left};
    }
    static void fileRow(View row,UiTheme theme,int edges,boolean selected){
        bind(row,theme,edges|FILE_ROW,selected);
    }
    static void bind(View row,UiTheme theme,int edges,boolean selected){
        State state=(State)row.getTag(R.id.grouped_surface_state);
        if(state==null||state.theme!=theme||row.getBackground()!=state.background){
            state=new State(theme);
            int left=row.getPaddingLeft(),top=row.getPaddingTop(),right=row.getPaddingRight(),bottom=row.getPaddingBottom();
            row.setTag(R.id.grouped_surface_state,state);
            row.setBackground(state.background);
            row.setPadding(left,top,right,bottom);
        }
        if(state.edges!=edges){
            state.edges=edges;
            corners(row,state,edges);
        }
        colour(row,state,selected);
    }
    /** True for whole action rows; file rows and side-by-side cells keep their own corners. */
    static boolean isRow(View row){
        State state=(State)row.getTag(R.id.grouped_surface_state);
        return state!=null&&row.getBackground()==state.background&&(state.edges&(FILE_ROW|HORIZONTAL))==0;
    }
    static void edges(View row,int edges){
        State state=(State)row.getTag(R.id.grouped_surface_state);
        if(state!=null&&state.edges!=edges){state.edges=edges;corners(row,state,edges);}
    }
    private static void corners(View row,State state,int edges){
            UiTheme theme=state.theme;
            float radius=dp(row,theme.expressive?22:GROUP_EDGE_RADIUS_DP),inner=theme.expressive?dp(row,5):0;
            float[] corners=theme.expressive&&(edges&FILE_ROW)!=0?radii(dp(row,14),0,SINGLE):(edges&HORIZONTAL)!=0?horizontalRadii(radius,edges,(edges&RTL)!=0)
                    :radii(radius,inner,edges);
            state.fill.setCornerRadii(corners);state.mask.setCornerRadii(corners);
    }
    private static void colour(View row,State state,boolean selected){
        UiTheme theme=state.theme;
        boolean file=(state.edges&FILE_ROW)!=0;
        boolean outlined=file&&selected;
        if(state.outlined!=outlined){
            state.outlined=outlined;
            state.fill.setStroke(outlined?dp(row,1):0,theme.selectionLine());
        }
        // File lists are flat on the page in the studio look; only a chosen row gets a surface.
        int color=file&&!selected&&theme.expressive?0:file&&!selected
                ?androidx.core.graphics.ColorUtils.blendARGB(theme.surface,theme.ink,theme.dark?.078f:.045f)
                :fill(theme,selected);
        if(state.color!=color){state.color=color;state.fill.setColor(color);}
    }
    static float[] radii(float outer,float inner,int edges){
        float top=(edges&START)!=0?outer:inner,bottom=(edges&END)!=0?outer:inner;
        return new float[]{top,top,top,top,bottom,bottom,bottom,bottom};
    }
    private static int dp(View view,int value){
        return Math.round(value*view.getResources().getDisplayMetrics().density);
    }
    private static final class State{
        final UiTheme theme;
        final GradientDrawable fill=new GradientDrawable(),mask=new GradientDrawable();
        final RippleDrawable background;
        int edges=-1,color;
        boolean outlined;
        State(UiTheme theme){
            this.theme=theme;
            background=new RippleDrawable(ColorStateList.valueOf(theme.dark?0x26FFFFFF:0x20000000),fill,mask);
            // A clear fill cannot bound the ripple by itself.
            mask.setColor(0xFFFFFFFF);
        }
    }
    private GroupedSurface(){}
}
