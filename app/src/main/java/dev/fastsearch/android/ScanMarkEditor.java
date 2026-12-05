package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

/** A page mark is optional draft state until Apply. It is never a digital signature. */
final class ScanMarkEditor {
    final ScanPdf.Page page;
    private final Activity activity;
    private final UiTheme theme;
    private final AlertDialog dialog;
    private final LinearLayout design;
    private final Preview preview;
    private final TextView status;
    private final BiPredicate<ScanMark,boolean[]> apply;
    private final int pageNumber;
    private final boolean[] chosenPages;
    private final TextView pageSelection;
    private final Consumer<Boolean> importImage;
    private final Consumer<Bitmap> saveLift;
    private ScanLiftPanel liftPanel;
    private final SeekBar xBar,yBar;
    private Bitmap image;
    private boolean importing,lifting;
    private float x=.80f,y=.86f,size=.23f,opacity=1f;

    ScanMarkEditor(Activity activity,UiTheme theme,ScanPdf.Page page,int pageNumber,int totalPages,
            BiPredicate<ScanMark,boolean[]> apply,Consumer<Boolean> importImage,Consumer<Bitmap> saveLift,Runnable dismissed){
        this.activity=activity;this.theme=theme;this.page=page;this.apply=apply;this.importImage=importImage;this.saveLift=saveLift;
        this.pageNumber=pageNumber;chosenPages=new boolean[totalPages];chosenPages[pageNumber-1]=true;
        if(page.mark!=null){
            image=page.mark.image;x=page.mark.x;y=page.mark.y;size=page.mark.size;opacity=page.mark.opacity;
        }
        ScrollView scroll=new ScrollView(activity);LinearLayout main=column();
        main.setPadding(dp(16),dp(6),dp(16),dp(12));scroll.addView(main);
        TextView caution=text("A visual mark only. This does not digitally sign or certify the PDF.");
        main.addView(caution);
        preview=new Preview();
        preview.setContentDescription("PDF page preview. Drag to place the mark or use the position sliders.");
        main.addView(preview,new LinearLayout.LayoutParams(-1,dp(270)));
        LinearLayout types=row();
        button(types,"Draw signature",this::drawSignature);
        button(types,"Import image",()->{if(!importing)this.importImage.accept(false);});
        button(types,"Text watermark",this::enterText);
        main.addView(types);
        LinearLayout photo=row();
        button(photo,"Lift from photo",()->{if(!importing)this.importImage.accept(true);});
        main.addView(photo);
        design=column();main.addView(design);
        LinearLayout targets=row();
        pageSelection=text("Apply to page "+pageNumber);
        targets.addView(pageSelection,new LinearLayout.LayoutParams(0,-2,1));pageSelection.setGravity(Gravity.CENTER_VERTICAL);
        button(targets,"Choose pages",this::choosePages);main.addView(targets);
        xBar=slider(main,"Horizontal position",x,v->{x=v;preview.invalidate();});
        yBar=slider(main,"Vertical position",y,v->{y=v;preview.invalidate();});
        slider(main,"Size",size,v->{size=v;preview.invalidate();});
        slider(main,"Opacity",opacity,v->{opacity=v;preview.invalidate();});
        status=text(image==null?"Choose a mark, then place it on the page.":"Drag or use the sliders to place the mark.");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        main.addView(status);
        dialog=new AlertDialog.Builder(activity).setTitle("Visual mark · page "+pageNumber).setView(scroll)
                .setNegativeButton("Cancel",null).setNeutralButton("Remove",null)
                .setPositiveButton("Apply",null).create();
        dialog.setOnDismissListener(ignored->dismissed.run());
        dialog.setOnShowListener(ignored->{
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                if(image==null||importing||lifting)return;
                if(this.apply.test(mark(),chosenPages.clone()))dialog.dismiss();
                else status.setText(R.string.ui_this_document_cannot_hold_more_visual_marks_use_a_smaller);
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
                if(importing||lifting)return;
                if(page.mark!=null){
                    boolean[] current=new boolean[chosenPages.length];current[pageNumber-1]=true;
                    if(this.apply.test(null,current))dialog.dismiss();
                    else status.setText(R.string.ui_the_mark_could_not_be_removed_return_to_the_page);
                }
                else{image=null;design.removeAllViews();status.setText(R.string.ui_draft_visual_mark_cleared);refresh();}
            });
            refresh();
        });
    }

    void show(){dialog.show();}
    void dismiss(){dialog.dismiss();}
    void acceptImage(Bitmap ready){
        importing=false;lifting=false;liftPanel=null;design.removeAllViews();image=ready;status.setText(R.string.ui_imported_visual_mark_adjust_placement_or_size);
        refresh();
    }
    void reviewLift(Bitmap source){
        importing=false;lifting=true;design.removeAllViews();
        ScanLiftPanel panel=new ScanLiftPanel(activity,theme,source,mark->{
            acceptImage(mark);status.setText(R.string.ui_lifted_mark_ready_drag_or_use_the_sliders_to_place);
        },this.saveLift);
        liftPanel=panel;design.addView(panel);
        LinearLayout buttons=row();
        button(buttons,"Cancel lift",()->{
            if(importing)return;
            lifting=false;liftPanel=null;design.removeAllViews();status.setText(R.string.ui_lift_canceled_no_mark_was_added);refresh();
        });
        design.addView(buttons);
        status.setText(R.string.ui_choose_the_crop_and_check_the_transparent_preview_before_using);
        refresh();
        panel.post(()->{
            if(panel.isAttachedToWindow()){
                android.graphics.Rect bounds=new android.graphics.Rect(0,0,panel.getWidth(),Math.min(panel.getHeight(),dp(290)));
                panel.requestRectangleOnScreen(bounds,true);
            }
        });
    }
    void savingLift(boolean active,String notice){
        importing=active;
        if(liftPanel!=null)liftPanel.saving(active,notice);
        dialog.setCancelable(!active);
        Button cancel=dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        if(cancel!=null)cancel.setEnabled(!active);
        refresh();
    }
    void notice(String value){status.setText(value);}
    void importing(boolean active,String value){importing=active;notice(value);refresh();}
    private ScanMark mark(){return image==null?null:new ScanMark(image,x,y,size,opacity);}
    private void refresh(){
        preview.invalidate();
        Button applyButton=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if(applyButton!=null)applyButton.setEnabled(!importing&&!lifting&&image!=null);
        Button remove=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if(remove!=null)remove.setEnabled(!importing&&!lifting&&(page.mark!=null||image!=null));
    }

    private void choosePages(){
        if(importing)return;
        String[] names=new String[chosenPages.length];boolean[] changed=chosenPages.clone();
        for(int i=0;i<names.length;i++)names[i]="Page "+(i+1);
        AlertDialog chooser=new AlertDialog.Builder(activity).setTitle("Apply visual mark to pages")
                .setMultiChoiceItems(names,changed,(dialog,index,on)->changed[index]=on)
                .setNegativeButton("Cancel",null).setPositiveButton("Done",null).create();
        chooser.setOnShowListener(unused->chooser.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view->{
            int count=0;for(boolean checked:changed)if(checked)count++;
            if(count==0){chooser.setTitle("Select at least one page");return;}
            System.arraycopy(changed,0,chosenPages,0,changed.length);
            StringBuilder list=new StringBuilder();
            for(int i=0;i<chosenPages.length;i++)if(chosenPages[i]){
                if(list.length()>0)list.append(", ");list.append(i+1);
            }
            pageSelection.setText((count==1?"Apply to page ":"Apply to pages ")+list);
            chooser.dismiss();
        }));
        chooser.show();
    }

    private void enterText(){
        if(importing)return;
        lifting=false;liftPanel=null;refresh();
        design.removeAllViews();
        EditText content=new EditText(activity);content.setSingleLine(true);
        content.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        content.setHint("Watermark text");content.setContentDescription("Watermark text");
        content.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        design.addView(content);
        LinearLayout actions=row();design.addView(actions);
        button(actions,"Use text",()->{
            if(importing)return;
            try{image=ScanMark.text(content.getText().toString());status.setText(R.string.ui_text_watermark_ready_adjust_placement_or_opacity);refresh();}
            catch(IllegalArgumentException invalid){status.setText(invalid.getMessage());}
        });
    }

    private void drawSignature(){
        if(importing)return;
        lifting=false;liftPanel=null;refresh();
        design.removeAllViews();
        InkPad pad=new InkPad();design.addView(pad,new LinearLayout.LayoutParams(-1,dp(132)));
        TextView tip=text("Draw your signature in the box. A stylus or finger works.");design.addView(tip);
        LinearLayout actions=row();design.addView(actions);
        button(actions,"Undo stroke",pad::undo);
        button(actions,"Clear",pad::clear);
        button(actions,"Use drawing",()->{
            if(importing)return;
            Bitmap signature=pad.snapshot();
            if(signature==null){status.setText(R.string.ui_draw_a_mark_first);return;}
            image=signature;status.setText(R.string.ui_drawn_mark_ready_drag_it_to_where_it_belongs);refresh();
        });
    }

    private final class Preview extends View {
        private final RectF paper=new RectF();
        Preview(){super(activity);setFocusable(true);setClickable(true);}
        @Override protected void onDraw(Canvas canvas){
            canvas.drawColor(theme.chrome);
            float scale=Math.min(getWidth()/ScanMarkPlacement.WIDTH,getHeight()/ScanMarkPlacement.HEIGHT);
            if(scale<=0)return;
            float w=ScanMarkPlacement.WIDTH*scale,h=ScanMarkPlacement.HEIGHT*scale;
            paper.set((getWidth()-w)/2,(getHeight()-h)/2,(getWidth()+w)/2,(getHeight()+h)/2);
            int state=canvas.save();canvas.clipRect(paper);canvas.translate(paper.left,paper.top);canvas.scale(scale,scale);
            ScanPdf.drawPaper(canvas,page.displayThumbnail(),page.quarterTurns,page.tuning.mode==ScanPageTuning.Mode.BW,mark());
            canvas.restoreToCount(state);
        }
        @Override public boolean onTouchEvent(MotionEvent event){
            if(image==null||paper.isEmpty())return false;
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    if(!paper.contains(event.getX(),event.getY()))return false;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    break;
                case MotionEvent.ACTION_MOVE:break;
                case MotionEvent.ACTION_UP:
                    getParent().requestDisallowInterceptTouchEvent(false);
                    performClick();break;
                case MotionEvent.ACTION_CANCEL:
                    getParent().requestDisallowInterceptTouchEvent(false);return true;
                default:return true;
            }
            ScanMarkPlacement placement=mark().placement();
            x=placement.xForCenter((event.getX()-paper.left)*ScanMarkPlacement.WIDTH/paper.width());
            y=placement.yForCenter((event.getY()-paper.top)*ScanMarkPlacement.HEIGHT/paper.height());
            xBar.setProgress(Math.round(x*100));yBar.setProgress(Math.round(y*100));
            invalidate();return true;
        }
        @Override public boolean performClick(){return super.performClick();}
    }

    private final class InkPad extends View {
        private static final int CANVAS_WIDTH=600,CANVAS_HEIGHT=180;
        private final List<List<float[]>> strokes=new ArrayList<>();
        private List<float[]> current;
        private int pointer=-1,points;
        InkPad(){super(activity);setContentDescription("Signature drawing pad");setClickable(true);}
        @Override protected void onDraw(Canvas canvas){
            canvas.drawColor(Color.WHITE);
            if(getWidth()==0||getHeight()==0)return;
            int state=canvas.save();canvas.scale(getWidth()/(float)CANVAS_WIDTH,getHeight()/(float)CANVAS_HEIGHT);
            paintStrokes(canvas);
            canvas.restoreToCount(state);
        }
        private void paintStrokes(Canvas canvas){
            Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
            ink.setColor(Color.BLACK);ink.setStrokeWidth(4);ink.setStrokeCap(Paint.Cap.ROUND);ink.setStrokeJoin(Paint.Join.ROUND);
            for(List<float[]> stroke:strokes){
                float[] start=stroke.get(0);
                if(stroke.size()==1){ink.setStyle(Paint.Style.FILL);canvas.drawCircle(start[0],start[1],2,ink);continue;}
                Path line=new Path();line.moveTo(start[0],start[1]);
                for(int i=1;i<stroke.size();i++)line.lineTo(stroke.get(i)[0],stroke.get(i)[1]);
                ink.setStyle(Paint.Style.STROKE);canvas.drawPath(line,ink);
            }
        }
        @Override public boolean onTouchEvent(MotionEvent event){
            if(getWidth()==0||getHeight()==0)return false;
            int action=event.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN&&strokes.size()<64&&points<8000){
                pointer=event.getPointerId(0);current=new ArrayList<>();strokes.add(current);
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if(current==null)return false;
            if(action==MotionEvent.ACTION_CANCEL){
                undo();finishStroke();return true;
            }
            int index=event.findPointerIndex(pointer);
            if(index<0)return true;
            boolean up=action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP
                    &&event.getPointerId(event.getActionIndex())==pointer;
            if((action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_MOVE||up)
                    &&current.size()<800&&points<8000){
                current.add(new float[]{ScanMarkPlacement.unit(event.getX(index)/getWidth())*CANVAS_WIDTH,
                        ScanMarkPlacement.unit(event.getY(index)/getHeight())*CANVAS_HEIGHT});
                points++;
            }
            if(up){finishStroke();performClick();}
            invalidate();return true;
        }
        private void finishStroke(){
            current=null;pointer=-1;getParent().requestDisallowInterceptTouchEvent(false);
        }
        @Override public boolean performClick(){return super.performClick();}
        void undo(){if(!strokes.isEmpty())points-=strokes.remove(strokes.size()-1).size();invalidate();}
        void clear(){strokes.clear();points=0;invalidate();}
        Bitmap snapshot(){
            if(strokes.isEmpty())return null;
            float x0=CANVAS_WIDTH,y0=CANVAS_HEIGHT,x1=0,y1=0;
            for(List<float[]> line:strokes)for(float[] p:line){
                x0=Math.min(x0,p[0]);y0=Math.min(y0,p[1]);x1=Math.max(x1,p[0]);y1=Math.max(y1,p[1]);
            }
            Bitmap image=Bitmap.createBitmap((int)Math.ceil(x1-x0)+14,(int)Math.ceil(y1-y0)+14,Bitmap.Config.ARGB_8888);
            Canvas canvas=new Canvas(image);canvas.translate(7-x0,7-y0);paintStrokes(canvas);return image;
        }
    }

    private SeekBar slider(LinearLayout group,String name,float initial,Consumer<Float> change){
        TextView label=text(name+": "+Math.round(initial*100)+"%");group.addView(label);
        SeekBar seek=new SeekBar(activity);seek.setMax(100);seek.setProgress(Math.round(initial*100));
        seek.setContentDescription(name);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean fromUser){
                label.setText(name+": "+value+"%");if(fromUser)change.accept(value/100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar){}
            @Override public void onStopTrackingTouch(SeekBar bar){}
        });
        group.addView(seek);return seek;
    }
    private LinearLayout column(){LinearLayout view=new LinearLayout(activity);view.setOrientation(LinearLayout.VERTICAL);return view;}
    private LinearLayout row(){LinearLayout view=new LinearLayout(activity);view.setGravity(Gravity.CENTER_VERTICAL);return view;}
    private TextView text(String wording){TextView view=new TextView(activity);view.setText(wording);view.setTextColor(theme.muted);view.setTextSize(13);return view;}
    private void button(LinearLayout row,String label,Runnable callback){
        Button b=new Button(activity);b.setAllCaps(false);b.setText(label);b.setTextColor(theme.accent);
        b.setPadding(dp(3),0,dp(3),0);
        b.setOnClickListener(view->callback.run());row.addView(b,new LinearLayout.LayoutParams(0,dp(48),1));
    }
    private int dp(int value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
}
