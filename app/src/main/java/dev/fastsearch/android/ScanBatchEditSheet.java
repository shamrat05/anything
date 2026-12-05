package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** A private batch draft. Only the fixed Apply action passes edits back to the scanner. */
final class ScanBatchEditSheet {
    static final class Edit{
        final ScanPdf.Page page;
        final ScanPageTuning.Recipe before,after;
        final int oldTurns,newTurns;
        Edit(ScanPdf.Page page,ScanPageTuning.Recipe before,int oldTurns,ScanPageTuning.Recipe after,int newTurns){
            this.page=page;this.before=before;this.oldTurns=oldTurns;this.after=after;this.newTurns=newTurns;
        }
        boolean expected(){return page.tuning==before&&page.quarterTurns==oldTurns;}
        Edit reversed(){return new Edit(page,after,newTurns,before,oldTurns);}
    }

    private final AppSheet panel;
    private final Activity activity;
    private final ExecutorService worker;
    private final List<ScanPdf.Page> pages;
    private final ScanPageTuning.Recipe[] recipes;
    private final int[] turns;
    private final boolean[] selected;
    private final List<CheckBox> checks=new ArrayList<>();
    private final Preview preview;
    private final TextView header,feedback;
    private final Button previous,next,compare,apply;
    private final CheckBox includeCurrent;
    private boolean closed,setting,original;
    private int pageIndex,delta;
    private long version;
    private Future<?> pending;
    private ScanPageTuning.Mode preset;

    ScanBatchEditSheet(Activity activity,List<ScanPdf.Page> draft,ExecutorService worker,
                       Consumer<List<Edit>> commit,Runnable dismissed){
        this.activity=activity;this.worker=worker;pages=new ArrayList<>(draft);
        recipes=new ScanPageTuning.Recipe[pages.size()];turns=new int[pages.size()];
        selected=new boolean[pages.size()];Arrays.fill(selected,true);
        for(int i=0;i<pages.size();i++){recipes[i]=pages.get(i).tuning;turns[i]=pages.get(i).quarterTurns;}
        panel=new AppSheet(activity,"Batch edit pages",true);
        panel.setCanceledOnTouchOutside(false);
        panel.setOnDismissListener(dialog->{
            closed=true;version++;
            if(pending!=null)pending.cancel(true);
            releasePreview();dismissed.run();
        });
        panel.content.setPadding(0,0,0,panel.dp(5));
        ScrollView scroll=new ScrollView(activity);scroll.setFillViewport(false);
        panel.content.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout body=new LinearLayout(activity);body.setOrientation(LinearLayout.VERTICAL);scroll.addView(body);
        header=panel.text("",16,panel.theme.ink);body.addView(header,new LinearLayout.LayoutParams(-1,panel.dp(28)));
        preview=new Preview();GroupedSurface.bind(preview,panel.theme,GroupedSurface.SINGLE,false);
        int height=Math.max(120,Math.min(210,Math.round(
                activity.getResources().getDisplayMetrics().heightPixels/activity.getResources().getDisplayMetrics().density*.27f)));
        body.addView(preview,new LinearLayout.LayoutParams(-1,panel.dp(height)));
        LinearLayout navigation=row(body);
        previous=control(navigation,"Previous",()->showPage(pageIndex-1));
        compare=control(navigation,"Show before",()->{original=!original;refresh();});
        next=control(navigation,"Next",()->showPage(pageIndex+1));
        includeCurrent=new CheckBox(activity);
        includeCurrent.setText(R.string.ui_include_this_page);includeCurrent.setTextColor(panel.theme.ink);
        includeCurrent.setButtonTintList(ColorStateList.valueOf(panel.theme.accent));
        body.addView(includeCurrent,new LinearLayout.LayoutParams(-1,panel.dp(48)));
        includeCurrent.setOnCheckedChangeListener((button,on)->{if(!setting)checks.get(pageIndex).setChecked(on);});

        TextView clean=panel.text("Cleanup preset",14,panel.theme.ink);
        clean.setPadding(0,panel.dp(5),0,0);body.addView(clean);
        ScanPageTuning.Mode[] modes=ScanPageTuning.Mode.values();
        String[] names=new String[modes.length+1];names[0]="Keep each page’s cleanup";
        for(int i=0;i<modes.length;i++)names[i+1]=modes[i].label;
        Spinner mode=new Spinner(activity);mode.setContentDescription("Cleanup preset");
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        mode.setAdapter(adapter);body.addView(mode,new LinearLayout.LayoutParams(-1,panel.dp(48)));
        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            @Override public void onItemSelected(AdapterView<?> parent,View view,int position,long id){
                preset=position==0?null:modes[position-1];original=false;refresh();
            }
            @Override public void onNothingSelected(AdapterView<?> parent){}
        });
        LinearLayout rotations=row(body);
        control(rotations,"Rotate left",()->{delta=Math.floorMod(delta-1,4);original=false;refresh();});
        control(rotations,"Reset turn",()->{delta=0;original=false;refresh();});
        control(rotations,"Rotate right",()->{delta=Math.floorMod(delta+1,4);original=false;refresh();});
        feedback=panel.text("",13,panel.theme.muted);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(feedback,new LinearLayout.LayoutParams(-1,-2));

        TextView selection=panel.text("Pages to change",16,panel.theme.ink);
        selection.setPadding(0,panel.dp(12),0,0);body.addView(selection);
        LinearLayout scope=row(body);
        control(scope,"Select all",()->setAll(true));
        control(scope,"Clear selection",()->setAll(false));
        for(int i=0;i<pages.size();i++){
            int index=i;
            CheckBox check=new CheckBox(activity);check.setText("Page "+(i+1));
            check.setTextColor(panel.theme.ink);check.setChecked(true);check.setMinHeight(panel.dp(48));
            check.setButtonTintList(ColorStateList.valueOf(panel.theme.accent));checks.add(check);
            body.addView(check,new LinearLayout.LayoutParams(-1,-2));
            check.setOnCheckedChangeListener((button,checked)->{
                selected[index]=checked;
                if(!setting){pageIndex=index;original=false;refresh();}
            });
        }
        panel.action("Cancel",false,false,null);
        apply=panel.action("Apply",true,false,()->{List<Edit> edits=changes();if(!edits.isEmpty())commit.accept(edits);});
        apply.setMaxLines(2);
    }

    private void releasePreview(){preview.clear();}
    void show(){panel.show();refresh();}
    void dismiss(){panel.dismiss();}
    private LinearLayout row(LinearLayout body){
        LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(row,new LinearLayout.LayoutParams(-1,-2));return row;
    }
    private Button control(LinearLayout row,String label,Runnable action){
        Button button=new Button(activity);button.setAllCaps(false);button.setText(label);button.setTextColor(panel.theme.ink);
        button.setTextSize(13);button.setMaxLines(2);button.setPadding(panel.dp(3),0,panel.dp(3),0);
        GroupedSurface.bind(button,panel.theme,GroupedSurface.SINGLE,false);
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,panel.dp(48),1);
        if(row.getChildCount()>0)size.setMarginStart(panel.dp(4));size.bottomMargin=panel.dp(5);
        row.addView(button,size);button.setOnClickListener(v->action.run());return button;
    }
    private void setAll(boolean value){
        setting=true;
        for(int i=0;i<selected.length;i++){selected[i]=value;checks.get(i).setChecked(value);}
        setting=false;original=false;refresh();
    }
    private void showPage(int index){
        if(index<0||index>=pages.size())return;
        pageIndex=index;original=false;refresh();
    }
    private ScanBatchEditPlan plan(int i){return ScanBatchEditPlan.of(recipes[i],turns[i],preset,delta);}
    private List<Edit> changes(){
        List<Edit> edits=new ArrayList<>();
        for(int i=0;i<pages.size();i++)if(selected[i]){
            ScanBatchEditPlan plan=plan(i);
            if(plan.changes(recipes[i],turns[i]))edits.add(new Edit(pages.get(i),recipes[i],turns[i],plan.recipe,plan.turns));
        }
        return edits;
    }
    private void refresh(){
        if(closed||apply==null)return;
        int count=0;for(boolean enabled:selected)if(enabled)count++;
        int changed=changes().size(),index=pageIndex;
        header.setText("Page "+(index+1)+" of "+pages.size()+(selected[index]?" · Selected":" · Not selected"));
        previous.setEnabled(index>0);next.setEnabled(index<pages.size()-1);
        setting=true;includeCurrent.setChecked(selected[index]);setting=false;
        includeCurrent.setContentDescription("Include page "+(index+1)+" in this edit");
        compare.setEnabled(selected[index]&&plan(index).changes(recipes[index],turns[index]));
        compare.setText(original?"Show after":"Show before");
        setApplyEnabled(changed>0);
        apply.setText(changed==0?"Apply":changed==1?"Apply to 1 page":"Apply to "+changed+" pages");
        String angle=delta==0?"No rotation":delta==3?"90° left":delta==2?"180° rotation":"90° right";
        feedback.setText(angle+" · "+count+" of "+pages.size()+" selected. Crops and marks stay.");
        refreshPreview(index);
    }
    private void setApplyEnabled(boolean enabled){apply.setEnabled(enabled);apply.setAlpha(enabled?1f:.5f);}
    private void refreshPreview(int index){
        long ticket=++version;
        if(pending!=null)pending.cancel(true);
        ScanPdf.Page item=pages.get(index);
        ScanBatchEditPlan target=original||!selected[index]?ScanBatchEditPlan.of(recipes[index],turns[index],null,0):plan(index);
        boolean before=original;
        String label=(before||!selected[index]?"Current appearance, ":"Proposed result, ")+"page "+(index+1);
        if(target.recipe==recipes[index]){
            preview.show(item.displayThumbnail(),target.turns,"",label);
            pending=null;return;
        }
        setApplyEnabled(false);
        preview.show(null,0,"Preparing preview…",label);
        pending=worker.submit(()->{
            Bitmap bitmap=null;
            try{bitmap=ScanPdf.applyTuning(item.thumbnail,target.recipe);}
            catch(RuntimeException|OutOfMemoryError memory){/* Surface error without committing an unreviewed bitmap. */}
            Bitmap candidate=bitmap;
            activity.runOnUiThread(()->{
                if(closed||ticket!=version){if(candidate!=null&&candidate!=item.thumbnail)candidate.recycle();return;}
                if(candidate==null)preview.show(null,0,"Preview unavailable",label);
                else{preview.show(candidate,target.turns,"",label);setApplyEnabled(!changes().isEmpty());}
            });
        });
    }
    private final class Preview extends View{
        private final RectF frame=new RectF();
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        Bitmap bitmap;
        int turns;
        String note="";
        Preview(){super(activity);}
        void clear(){bitmap=null;invalidate();}
        void show(Bitmap pixels,int angle,String message,String label){
            bitmap=pixels;turns=angle;note=message;setContentDescription(label);invalidate();
        }
        @Override protected void onDraw(Canvas canvas){
            super.onDraw(canvas);
            if(bitmap==null){
                paint.setColor(panel.theme.muted);paint.setTextSize(panel.dp(14));paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText(note,getWidth()/2f,getHeight()/2f,paint);return;
            }
            int w=bitmap.getWidth(),h=bitmap.getHeight();boolean swapped=(turns&1)!=0;
            float scale=Math.min((getWidth()-panel.dp(8))/(float)(swapped?h:w),
                    (getHeight()-panel.dp(8))/(float)(swapped?w:h));
            if(scale<=0)return;
            int state=canvas.save();
            canvas.translate(getWidth()/2f,getHeight()/2f);canvas.rotate(turns*90);canvas.scale(scale,scale);
            paint.setColor(0xffffffff);frame.set(-w/2f,-h/2f,w/2f,h/2f);
            canvas.drawRect(frame,paint);canvas.drawBitmap(bitmap,null,frame,paint);canvas.restoreToCount(state);
        }
    }
}
