package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Private draft until Apply; rectangular trim or bounded manual perspective correction. */
final class ScanAdjustDialog {
    private final Activity activity;
    private final UiTheme theme;
    private final ScanPdf.Page page;
    private final AlertDialog dialog;
    private final Consumer<ScanPageTuning.Recipe> commit;
    private final Preview source,output;
    private final Spinner modes;
    private final SeekBar[] edges=new SeekBar[4];
    private final int[] insets=new int[4];
    private final SeekBar contrast,threshold;
    private final TextView feedback;
    private final Button suggest,straighten,nextCorner;
    private final LinearLayout previewRow,photoColumn,outputColumn,rectControls,cornerControls;
    private final SeekBar cornerX,cornerY;
    private boolean updating,closed,perspective,suggesting;
    private int cropRevision,selectedCorner;
    private ScanPerspective.Quad corners;
    private static final String[] CORNER_NAMES={"Top left","Top right","Bottom right","Bottom left"};
    private ScanPageTuning.Mode mode;
    private final Runnable sample=this::redraw;

    ScanAdjustDialog(Activity activity,UiTheme theme,ScanPdf.Page page,int number,Executor worker,
                     Consumer<ScanPageTuning.Recipe> apply,Runnable dismissed){
        this.activity=activity;this.theme=theme;this.page=page;this.commit=apply;
        ScanPageTuning.Recipe original=page.tuning;
        mode=original.mode;insets[0]=original.left;insets[1]=original.top;insets[2]=original.right;insets[3]=original.bottom;
        perspective=original.straightened();corners=original.corners;
        ScrollView scroll=new ScrollView(activity);
        LinearLayout body=column();body.setPadding(dp(12),0,dp(12),0);scroll.addView(body);
        body.addView(label("These adjustments affect both text extraction and the PDF copy. Your photo stays unchanged."));
        previewRow=new LinearLayout(activity);
        photoColumn=column();outputColumn=column();
        photoColumn.addView(label("Photo crop"),new LinearLayout.LayoutParams(-1,-2));
        outputColumn.addView(label("Output preview"),new LinearLayout.LayoutParams(-1,-2));
        source=new Preview(true);source.setContentDescription("Photo with the current crop outline");
        output=new Preview(false);output.setContentDescription("Cleaned and rotated output preview");
        photoColumn.addView(source,new LinearLayout.LayoutParams(-1,dp(174)));
        outputColumn.addView(output,new LinearLayout.LayoutParams(-1,dp(174)));
        previewRow.addView(photoColumn,new LinearLayout.LayoutParams(0,-2,1));
        previewRow.addView(outputColumn,new LinearLayout.LayoutParams(0,-2,1));body.addView(previewRow);

        LinearLayout actions=new LinearLayout(activity);
        suggest=button("Suggest crop");Button reset=button("Reset");
        actions.addView(suggest,new LinearLayout.LayoutParams(0,dp(48),1));
        actions.addView(reset,new LinearLayout.LayoutParams(0,dp(48),1));body.addView(actions);
        straighten=button("Straighten corners");
        straighten.setEnabled(page.thumbnail.getWidth()>=ScanPerspective.MIN_INPUT_EDGE
                &&page.thumbnail.getHeight()>=ScanPerspective.MIN_INPUT_EDGE);
        body.addView(straighten,new LinearLayout.LayoutParams(-1,dp(48)));
        feedback=label("Move the four edges or try a crop suggestion. The outline follows the original photo orientation.");
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);body.addView(feedback);
        rectControls=column();body.addView(rectControls);
        String[] edgeLabels={"Left trim","Top trim","Right trim","Bottom trim"};
        for(int i=0;i<4;i++){
            int index=i;
            edges[i]=slider(rectControls,edgeLabels[i],75,insets[i]/10,"%");
            edges[i].setOnSeekBarChangeListener(change((value,user)->{
                if(updating||!user)return;
                int opposite=(index+2)%4;
                int cap=(ScanPageTuning.MAX_INSET-insets[opposite])/10;
                cropRevision++;corners=null;insets[index]=Math.min(value,cap)*10;
                if(value>cap)edges[index].setProgress(cap);
                schedule();
            },edgeLabels[i],"%"));
        }
        cornerControls=column();body.addView(cornerControls);
        nextCorner=button("Corner: "+CORNER_NAMES[0]);nextCorner.setOnClickListener(v->selectCorner((selectedCorner+1)%4));
        cornerControls.addView(nextCorner,new LinearLayout.LayoutParams(-1,dp(48)));
        cornerX=slider(cornerControls,"Horizontal position",100,0,"%");
        cornerY=slider(cornerControls,"Vertical position",100,0,"%");
        cornerX.setOnSeekBarChangeListener(change((value,user)->{
            if(user&&!updating&&corners!=null)moveCorner(selectedCorner,value*10,corners.y(selectedCorner),true);
        },"Horizontal position","%"));
        cornerY.setOnSeekBarChangeListener(change((value,user)->{
            if(user&&!updating&&corners!=null)moveCorner(selectedCorner,corners.x(selectedCorner),value*10,true);
        },"Vertical position","%"));

        TextView cleaner=label("Cleanup style");body.addView(cleaner);
        modes=new Spinner(activity);modes.setContentDescription("Cleanup style");
        ScanPageTuning.Mode[] styles=ScanPageTuning.Mode.values();
        String[] labels=new String[styles.length];for(int i=0;i<labels.length;i++)labels[i]=styles[i].label;
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);modes.setAdapter(adapter);
        modes.setSelection(mode.ordinal());body.addView(modes,new LinearLayout.LayoutParams(-1,dp(48)));
        contrast=slider(body,"Contrast",60,original.contrast,"%");
        contrast.setOnSeekBarChangeListener(change((value,user)->{if(user&&!updating)schedule();},"Contrast","%"));
        threshold=slider(body,"Black & white cutoff",253,original.threshold-1,"");
        threshold.setOnSeekBarChangeListener(change((value,user)->{if(user&&!updating)schedule();},"Black & white cutoff",""));
        body.addView(label("A higher cutoff turns more of the page black. Use Grayscale or Original if thin text disappears."));
        modes.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            @Override public void onItemSelected(AdapterView<?> parent,View child,int position,long id){
                if(updating)return;
                ScanPageTuning.Mode previous=mode;mode=styles[position];
                if(mode==ScanPageTuning.Mode.COLOR&&previous==ScanPageTuning.Mode.ORIGINAL&&contrast.getProgress()==0)
                    contrast.setProgress(15);
                updateEnabled();schedule();
            }
            @Override public void onNothingSelected(AdapterView<?> parent){}
        });

        dialog=new AlertDialog.Builder(activity).setTitle("Adjust page "+number).setView(scroll)
                .setNegativeButton("Cancel",null).setPositiveButton("Apply",null).create();
        dialog.setOnDismissListener(which->{closed=true;output.removeCallbacks(sample);output.bitmap=null;dismissed.run();});
        suggest.setOnClickListener(v->{
            if(suggesting)return;
            suggesting=true;suggest.setEnabled(false);
            feedback.setText(R.string.ui_looking_for_four_clear_page_edges);
            int requestedAt=cropRevision;
            boolean preferCorners=perspective;
            worker.execute(()->{
                Bitmap thumb=page.thumbnail;int w=thumb.getWidth(),h=thumb.getHeight();
                int[] data=new int[w*h];thumb.getPixels(data,0,w,0,0,w,h);
                int[] suggestion=preferCorners?null:ScanPageTuning.suggest(data,w,h);
                ScanPerspective.Quad suggestedCorners=suggestion==null?ScanCornerSuggestion.find(data,w,h):null;
                activity.runOnUiThread(()->{
                    if(closed)return;
                    suggesting=false;suggest.setEnabled(true);
                    if(cropRevision!=requestedAt)return;
                    if(suggestedCorners!=null){
                        cropRevision++;perspective=true;corners=suggestedCorners;selectedCorner=0;
                        syncCropMode();schedule();
                        feedback.setText(R.string.ui_suggested_corners_review_the_preview_and_adjust_before_applying);
                    }else if(suggestion==null){
                        feedback.setText(R.string.ui_no_clear_page_edges_found_keep_this_crop_or_adjust);
                    }else{
                        setInsets(suggestion);
                        feedback.setText(R.string.ui_suggested_crop_check_the_corners_and_adjust_before_applying);
                    }
                });
            });
        });
        reset.setOnClickListener(v->{
            cropRevision++;perspective=false;corners=null;selectedCorner=0;
            updating=true;mode=ScanPageTuning.Mode.ORIGINAL;modes.setSelection(mode.ordinal());
            contrast.setProgress(0);threshold.setProgress(ScanPageTuning.DEFAULT_THRESHOLD-1);
            updating=false;setInsets(new int[4]);syncCropMode();updateEnabled();
            feedback.setText(R.string.ui_full_photo_and_original_cleanup_restored);
        });
        straighten.setOnClickListener(v->{
            cropRevision++;perspective=!perspective;
            if(perspective&&corners==null){
                corners=ScanPerspective.Quad.rectangle(insets[0],insets[1],insets[2],insets[3]);
                if(corners==null)corners=ScanPerspective.Quad.rectangle(0,0,0,0);
            }
            syncCropMode();describeCornerMode();schedule();
        });
        syncCropMode();if(perspective)describeCornerMode();updateEnabled();redraw();
    }
    private void syncCropMode(){
        straighten.setText(perspective?"Use rectangular crop":"Straighten corners");
        rectControls.setVisibility(perspective?View.GONE:View.VISIBLE);
        cornerControls.setVisibility(perspective?View.VISIBLE:View.GONE);
        suggest.setEnabled(!suggesting);
        previewRow.setOrientation(perspective?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        photoColumn.setLayoutParams(perspective?new LinearLayout.LayoutParams(-1,-2):new LinearLayout.LayoutParams(0,-2,1));
        outputColumn.setLayoutParams(perspective?new LinearLayout.LayoutParams(-1,-2):new LinearLayout.LayoutParams(0,-2,1));
        photoColumn.setPadding(0,0,perspective?0:dp(4),0);outputColumn.setPadding(perspective?0:dp(4),0,0,0);
        source.setLayoutParams(new LinearLayout.LayoutParams(-1,dp(perspective?232:174)));
        source.setContentDescription(perspective?"Photo with four draggable page corners":"Photo with the current crop outline");
        if(perspective)selectCorner(selectedCorner);
    }
    private void describeCornerMode(){
        feedback.setText(perspective?"Move the four corner handles onto the page. Use the corner button and sliders for fine adjustment."
                :"Move the four edges or try a crop suggestion. Check the crop before applying.");
    }
    private void selectCorner(int corner){
        selectedCorner=corner;
        nextCorner.setText("Corner: "+CORNER_NAMES[corner]);nextCorner.setContentDescription("Selected corner: "+CORNER_NAMES[corner]+". Tap for next corner.");
        if(corners!=null){
            updating=true;refreshSlider(cornerX,"Horizontal position",corners.x(corner));
            refreshSlider(cornerY,"Vertical position",corners.y(corner));updating=false;
        }
        source.invalidate();
    }
    private void refreshSlider(SeekBar bar,String title,int value){
        bar.setProgress(Math.round(value/10f));((TextView)bar.getTag()).setText(title+": "+value/10+"."+value%10+"%");
    }
    private void moveCorner(int corner,int x,int y,boolean announce){
        ScanPerspective.Quad changed=corners.move(corner,x,y);
        if(changed==null){
            if(announce)feedback.setText(R.string.ui_keep_the_four_corners_apart_and_in_order);
            selectCorner(corner);return;
        }
        corners=changed;cropRevision++;selectCorner(corner);schedule();
    }
    void show(){
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{commit.accept(recipe());dialog.dismiss();}
            catch(IllegalArgumentException badShape){feedback.setText(R.string.ui_can_t_use_those_corners_move_them_apart_or_choose);}
        });
    }
    void dismiss(){dialog.dismiss();}
    private void setInsets(int[] sides){
        updating=true;corners=null;
        for(int i=0;i<4;i++){insets[i]=sides[i]/10*10;edges[i].setProgress(insets[i]/10);}
        updating=false;schedule();
    }
    private void updateEnabled(){
        contrast.setEnabled(mode!=ScanPageTuning.Mode.ORIGINAL);
        threshold.setEnabled(mode==ScanPageTuning.Mode.BW);
    }
    private ScanPageTuning.Recipe recipe(){
        return perspective
                ?new ScanPageTuning.Recipe(mode,contrast.getProgress(),threshold.getProgress()+1,0,0,0,0,corners)
                :new ScanPageTuning.Recipe(mode,contrast.getProgress(),threshold.getProgress()+1,insets[0],insets[1],insets[2],insets[3]);
    }
    private void schedule(){
        source.invalidate();
        output.removeCallbacks(sample);output.postDelayed(sample,90);
    }
    private void redraw(){
        if(closed)return;
        try{output.bitmap=ScanPdf.applyTuning(page.thumbnail,recipe());}
        catch(IllegalArgumentException badShape){
            output.bitmap=null;feedback.setText(R.string.ui_can_t_preview_those_corners_move_them_apart_or_choose);
        }
        source.invalidate();output.invalidate();
    }

    private SeekBar slider(LinearLayout parent,String title,int maximum,int value,String unit){
        TextView caption=label(caption(title,value,unit));parent.addView(caption);
        SeekBar bar=new SeekBar(activity);bar.setMax(maximum);bar.setProgress(value);bar.setContentDescription(title);
        bar.setTag(caption);parent.addView(bar,new LinearLayout.LayoutParams(-1,dp(44)));return bar;
    }
    private static String caption(String title,int value,String unit){
        return title+": "+(title.equals("Black & white cutoff")?value+1:value)+unit;
    }
    private interface Progress{void set(int value,boolean fromUser);}
    private SeekBar.OnSeekBarChangeListener change(Progress action,String title,String unit){
        return new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){
                ((TextView)bar.getTag()).setText(caption(title,value,unit));action.set(value,user);
            }
            @Override public void onStartTrackingTouch(SeekBar bar){}
            @Override public void onStopTrackingTouch(SeekBar bar){}
        };
    }
    private TextView label(String value){
        TextView text=new TextView(activity);text.setText(value);text.setTextColor(theme.muted);text.setTextSize(13);
        text.setPadding(0,dp(4),0,dp(5));return text;
    }
    private Button button(String value){
        Button button=new Button(activity);button.setText(value);button.setAllCaps(false);button.setTextColor(theme.accent);return button;
    }
    private LinearLayout column(){LinearLayout view=new LinearLayout(activity);view.setOrientation(LinearLayout.VERTICAL);return view;}
    private int dp(int size){return Math.round(size*activity.getResources().getDisplayMetrics().density);}
    private final class Preview extends View{
        final boolean crop;
        Bitmap bitmap;
        private int dragCorner=-1;
        private float dragOffsetX,dragOffsetY;
        private final RectF photoBounds=new RectF();
        private final RectF draw=new RectF(),selected=new RectF();
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path outline=new Path();
        Preview(boolean crop){super(activity);this.crop=crop;}
        @Override protected void onDraw(Canvas canvas){
            canvas.drawColor(theme.chrome);
            Bitmap image=crop?page.thumbnail:bitmap;
            if(image==null)return;
            int turns=crop?0:page.quarterTurns;
            float w=image.getWidth(),h=image.getHeight(),cx=getWidth()/2f,cy=getHeight()/2f;
            float scale=Math.min(getWidth()/((turns&1)==0?w:h),getHeight()/((turns&1)==0?h:w));
            draw.set(cx-w*scale/2,cy-h*scale/2,cx+w*scale/2,cy+h*scale/2);
            paint.setStyle(Paint.Style.FILL);paint.setAlpha(255);paint.setFilterBitmap(crop||mode!=ScanPageTuning.Mode.BW);
            int layer=canvas.save();canvas.rotate(turns*90,cx,cy);
            canvas.drawBitmap(image,null,draw,paint);canvas.restoreToCount(layer);
            if(crop&&perspective&&corners!=null){
                photoBounds.set(draw);drawCorners(canvas,draw);return;
            }
            if(crop){
                photoBounds.setEmpty();
                ScanPageTuning.Pixels r=recipe().pixels((int)w,(int)h);
                selected.set(draw.left+r.l*scale,draw.top+r.t*scale,draw.left+r.r*scale,draw.top+r.b*scale);
                paint.setColor(0x88000000);
                canvas.drawRect(draw.left,draw.top,draw.right,selected.top,paint);
                canvas.drawRect(draw.left,selected.bottom,draw.right,draw.bottom,paint);
                canvas.drawRect(draw.left,selected.top,selected.left,selected.bottom,paint);
                canvas.drawRect(selected.right,selected.top,draw.right,selected.bottom,paint);
                paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(2));paint.setColor(theme.accent);canvas.drawRect(selected,paint);
            }
        }
        private void drawCorners(Canvas canvas,RectF frame){
            outline.reset();outline.setFillType(Path.FillType.EVEN_ODD);outline.addRect(frame,Path.Direction.CW);
            outline.moveTo(atX(0),atY(0));for(int i=1;i<4;i++)outline.lineTo(atX(i),atY(i));outline.close();
            paint.setStyle(Paint.Style.FILL);paint.setColor(0x8a000000);canvas.drawPath(outline,paint);
            outline.reset();outline.moveTo(atX(0),atY(0));
            for(int i=1;i<4;i++)outline.lineTo(atX(i),atY(i));outline.close();
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(2));paint.setColor(theme.accent);canvas.drawPath(outline,paint);
            paint.setStyle(Paint.Style.FILL);
            for(int i=0;i<4;i++){
                float x=handleX(i),y=handleY(i);
                paint.setColor(android.graphics.Color.WHITE);canvas.drawCircle(x,y,dp(i==selectedCorner?10:8),paint);
                paint.setColor(theme.accent);canvas.drawCircle(x,y,dp(i==selectedCorner?7:5),paint);
            }
        }
        private float atX(int i){return photoBounds.left+photoBounds.width()*corners.x(i)/ScanPerspective.UNIT;}
        private float atY(int i){return photoBounds.top+photoBounds.height()*corners.y(i)/ScanPerspective.UNIT;}
        private float handleX(int i){return Math.max(dp(10),Math.min(getWidth()-dp(10),atX(i)));}
        private float handleY(int i){return Math.max(dp(10),Math.min(getHeight()-dp(10),atY(i)));}
        private int normalized(float value,float start,float length){
            return Math.max(0,Math.min(ScanPerspective.UNIT,Math.round((value-start)/length*ScanPerspective.UNIT)));
        }
        @Override public boolean onTouchEvent(MotionEvent event){
            if(!crop||!perspective||corners==null||photoBounds.isEmpty())return super.onTouchEvent(event);
            int action=event.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                float closest=dp(30)*dp(30);
                for(int i=0;i<4;i++){
                    float dx=event.getX()-handleX(i),dy=event.getY()-handleY(i),distance=dx*dx+dy*dy;
                    if(distance<=closest){closest=distance;dragCorner=i;}
                }
                if(dragCorner<0)return false;
                dragOffsetX=atX(dragCorner)-event.getX();dragOffsetY=atY(dragCorner)-event.getY();
                selectCorner(dragCorner);getParent().requestDisallowInterceptTouchEvent(true);return true;
            }
            if(dragCorner<0)return false;
            if(action==MotionEvent.ACTION_MOVE&&event.getPointerCount()==1){
                moveCorner(dragCorner,normalized(event.getX()+dragOffsetX,photoBounds.left,photoBounds.width()),
                        normalized(event.getY()+dragOffsetY,photoBounds.top,photoBounds.height()),false);
            }
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL||action==MotionEvent.ACTION_POINTER_DOWN){
                dragCorner=-1;getParent().requestDisallowInterceptTouchEvent(false);
                if(action==MotionEvent.ACTION_UP)performClick();
            }
            return true;
        }
        @Override public boolean performClick(){super.performClick();return true;}
    }
}
