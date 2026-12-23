package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.RippleDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** A bounded, non-destructive photo workspace reached through FileViewer → Edit image. */
final class ImageEditorSheet {
    private static final int HISTORY=24;
    private static final int GEOMETRY=0,TONE=1,EXPORT=2;
    private static final ImageEditPlan.Edit ORIGINAL=ImageEditPlan.Edit.ORIGINAL;
    final AppSheet sheet;
    private final Activity activity;
    private final Context app;
    private final ExecutorService worker;
    private final ImageEditCopy.Source source;
    private final ZoomPreviewView image;
    private final ImageCropView cropView;
    private final TextView sizes,status;
    private final LinearLayout controls,tabs,body;
    private final ScrollView toolScroll;
    private final Button save,compare;
    private final List<View> toolInputs=new ArrayList<>();
    private final ArrayDeque<State> undo=new ArrayDeque<>(),redo=new ArrayDeque<>();
    private final Runnable nextPreview=this::renderPreview;
    private State state=new State(ORIGINAL,ImageEditCopy.Format.PNG),saved=state;
    private ImageEditCopy.Info info;
    private ImageEditPlan.Crop draftCrop;
    private Bitmap bitmap;
    private boolean displayingOriginal;
    private Future<?> work,previewWork;
    private boolean closed,loading=true,saving,comparing,rendering,previewPending;
    private int tab,version,readyVersion=-1;

    ImageEditorSheet(Activity activity,ExecutorService worker,ImageEditCopy.Source source,Consumer<AppSheet> onClose){
        this.activity=activity;app=activity.getApplicationContext();this.worker=worker;this.source=source;
        sheet=new AppSheet(activity,activity.getString(R.string.image_editor_sheet_edit_image),true);
        sheet.setCanceledOnTouchOutside(false);
        sheet.setUserCloseAction(this::requestClose);
        sheet.setBackNavigation(()->{requestClose();return true;});
        compare=button(activity.getString(R.string.image_editor_sheet_original),this::compare);
        sheet.headerAction(compare);
        FrameLayout preview=new FrameLayout(activity);
        image=new ZoomPreviewView(activity);
        image.setContentDescription(activity.getString(R.string.image_editor_sheet_edited_image_preview_pinch_to_zoom_or_double));
        cropView=new ImageCropView(activity);
        cropView.setVisibility(View.GONE);
        cropView.listener(value->{draftCrop=value;updateSize();});
        preview.addView(image,new FrameLayout.LayoutParams(-1,-1));
        preview.addView(cropView,new FrameLayout.LayoutParams(-1,-1));
        sheet.content.addView(preview,new LinearLayout.LayoutParams(-1,0,1.3f));
        sizes=caption(activity.getString(R.string.image_editor_sheet_ui_reading_image_dimensions));sizes.setGravity(Gravity.CENTER);
        sheet.content.addView(sizes,new LinearLayout.LayoutParams(-1,-2));
        tabs=row();sheet.content.addView(tabs);
        toolScroll=new ScrollView(activity);toolScroll.setFillViewport(false);
        body=column();toolScroll.addView(body,new ScrollView.LayoutParams(-1,-2));
        sheet.content.addView(toolScroll,new LinearLayout.LayoutParams(-1,0,1));
        status=caption(activity.getString(R.string.image_editor_sheet_ui_preparing_editor));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        controls=row();sheet.content.addView(controls);
        save=sheet.action(activity.getString(R.string.image_editor_sheet_save_copy),true,false,null);save.setOnClickListener(v->save());
        sheet.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                |WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        sheet.setOnDismissListener(dialog->{
            closed=true;image.removeCallbacks(nextPreview);clearBitmap();
            if(work!=null)work.cancel(true);
            if(previewWork!=null)previewWork.cancel(true);
            onClose.accept(sheet);
        });
        rebuild();
    }

    void show(){
        sheet.content.setFocusableInTouchMode(true);
        sheet.content.requestFocus();
        sheet.show();
        start(()->ImageEditCopy.inspect(app,source),(result,error)->{
            loading=false;
            if(error!=null){status.setText(error);updateButtons();return;}
            info=result;status.setText(R.string.ui_your_original_won_t_change);
            rebuild();schedulePreview();
        });
    }

    private static final class State{
        final ImageEditPlan.Edit edit;
        final ImageEditCopy.Format format;
        State(ImageEditPlan.Edit edit,ImageEditCopy.Format format){this.edit=edit;this.format=format;}
        boolean same(State other){return other!=null&&format==other.format&&edit.equals(other.edit);}
    }
    private void push(ArrayDeque<State> history,State item){
        if(history.size()==HISTORY)history.removeLast();
        history.push(item);
    }
    private void setEdit(ImageEditPlan.Edit value){set(new State(value,state.format),true);}
    private void set(State value,boolean record){
        if(value.same(state)||saving||closed||loading)return;
        if(record){push(undo,state);redo.clear();}
        state=value;comparing=false;
        updateSize();updateButtons();schedulePreview();
    }
    private void history(boolean reverse){
        if(!usable()||draftCrop!=null)return;
        ArrayDeque<State> from=reverse?undo:redo,to=reverse?redo:undo;
        if(from.isEmpty())return;
        push(to,state);set(from.pop(),false);rebuild();
    }

    private boolean usable(){return !loading&&!saving&&!closed&&info!=null;}
    private void compare(){
        if(!usable()||draftCrop!=null)return;
        comparing=!comparing;updateSize();updateButtons();schedulePreview();
    }

    private void toggleCrop(){
        if(!usable())return;
        comparing=false;draftCrop=state.edit.crop;
        // Avoid drawing handles over the last edited (already cropped) bitmap while full-frame render is pending.
        cropView.show(null,draftCrop);image.setVisibility(View.GONE);cropView.setVisibility(View.VISIBLE);
        rebuild();schedulePreview();
    }
    private void finishCrop(boolean apply){
        if(draftCrop==null)return;
        ImageEditPlan.Crop proposed=draftCrop;draftCrop=null;
        cropView.setVisibility(View.GONE);
        image.setImage(null,1);image.setVisibility(View.VISIBLE);
        rebuild();
        if(apply)setEdit(state.edit.crop(proposed));
        schedulePreview();
    }

    private void rebuild(){
        tabs.removeAllViews();body.removeAllViews();controls.removeAllViews();toolInputs.clear();
        if(draftCrop==null){
            for(int i=0;i<3;i++){
                final int next=i;
                Button choice=put(tabs,new String[]{ImageEditorSheet.this.activity.getString(R.string.image_editor_crop_rotate),ImageEditorSheet.this.activity.getString(R.string.image_editor_adjust),ImageEditorSheet.this.activity.getString(R.string.image_editor_export)}[i],()->{
                    tab=next;rebuild();toolScroll.scrollTo(0,0);
                });
                choice.setSelected(i==tab);
                if(i==tab)selectStyle(choice);
            }
            addHistory();
            if(tab==GEOMETRY)geometry();else if(tab==TONE)tone();else export();
        }else cropTools();
        updateSize();updateButtons();
    }

    private void addHistory(){
        put(controls,ImageEditorSheet.this.activity.getString(R.string.image_editor_undo),()->history(true));
        put(controls,ImageEditorSheet.this.activity.getString(R.string.image_editor_redo),()->history(false));
        put(controls,ImageEditorSheet.this.activity.getString(R.string.image_editor_reset),()->{set(new State(ORIGINAL,ImageEditCopy.Format.PNG),true);rebuild();});
    }
    private void geometry(){
        LinearLayout r=row();body.addView(r);
        put(r,ImageEditorSheet.this.activity.getString(R.string.image_editor_crop),this::toggleCrop);put(r,ImageEditorSheet.this.activity.getString(R.string.image_editor_rotate_90),()->{setEdit(state.edit.rotate());rebuild();});
        r=row();body.addView(r);
        put(r,"Flip ↔",()->{setEdit(state.edit.mirror(true));rebuild();}).setContentDescription(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_flip_horizontally));
        put(r,"Flip ↕",()->{setEdit(state.edit.mirror(false));rebuild();}).setContentDescription(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_flip_vertically));
        slider(body,R.string.polish_image_straighten,-25,25,state.edit.straighten,"°",v->toneChange(state.edit.straighten(v)));
        body.addView(caption(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_ui_straightening_trims_the_outer_corners_to_keep_the)));
    }
    private void tone(){
        LinearLayout presets=row();body.addView(presets);
        put(presets,ImageEditorSheet.this.activity.getString(R.string.image_editor_natural),()->preset(0,0,0,0));
        put(presets,ImageEditorSheet.this.activity.getString(R.string.image_editor_vivid),()->preset(0,22,30,0));
        put(presets,"B&W",()->preset(0,13,-100,0)).setContentDescription(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_black_and_white_preset));
        ImageEditPlan.Edit e=state.edit;
        slider(body,R.string.polish_image_brightness,-100,100,e.brightness,"",v->toneChange(state.edit.tone(v,state.edit.contrast,state.edit.saturation,state.edit.warmth)));
        slider(body,R.string.polish_image_contrast,-100,100,e.contrast,"",v->toneChange(state.edit.tone(state.edit.brightness,v,state.edit.saturation,state.edit.warmth)));
        slider(body,R.string.polish_image_saturation,-100,100,e.saturation,"",v->toneChange(state.edit.tone(state.edit.brightness,state.edit.contrast,v,state.edit.warmth)));
        slider(body,R.string.polish_image_warmth,-100,100,e.warmth,"",v->toneChange(state.edit.tone(state.edit.brightness,state.edit.contrast,state.edit.saturation,v)));
    }
    private void preset(int light,int contrast,int saturation,int warm){
        setEdit(state.edit.tone(light,contrast,saturation,warm));rebuild();
    }
    private void export(){
        LinearLayout formats=row();body.addView(formats);
        for(ImageEditCopy.Format format:ImageEditCopy.Format.values()){
            Button b=put(formats,format==ImageEditCopy.Format.WEBP?"WebP":format.name(),()->{
                set(new State(state.edit,format),true);rebuild();
            });
            b.setSelected(format==state.format);if(format==state.format)selectStyle(b);
        }
        LinearLayout resizing=row();body.addView(resizing);
        Button maximum=put(resizing,ImageEditorSheet.this.activity.getString(R.string.image_editor_best_fit),()->{setEdit(state.edit.export(0,state.edit.quality));rebuild();});
        maximum.setContentDescription(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_best_fit_largest_safe_output_without_upscaling));
        put(resizing,state.edit.edge==0?ImageEditorSheet.this.activity.getString(R.string.image_editor_set_size):activity.getString(R.string.image_max_edge,state.edit.edge),this::chooseSize);
        if(state.format!=ImageEditCopy.Format.PNG)
            slider(body,R.string.polish_image_quality,55,100,state.edit.quality,"%",v->toneChange(state.edit.export(state.edit.edge,v)));
        body.addView(caption((state.format==ImageEditCopy.Format.PNG?activity.getString(R.string.image_save_png)
                :state.format==ImageEditCopy.Format.JPEG?activity.getString(R.string.image_save_jpeg)
                :activity.getString(R.string.image_save_webp))));
    }
    private void chooseSize(){
        if(!usable())return;
        int maximum=info.maxEdge(state.edit);
        EditText size=new Controls.Field(activity);size.setSingleLine();size.setInputType(InputType.TYPE_CLASS_NUMBER);
        size.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        size.setHint(activity.getString(R.string.polish_image_size_hint,maximum));
        java.text.NumberFormat digits=java.text.NumberFormat.getIntegerInstance(
                activity.getResources().getConfiguration().getLocales().get(0));
        digits.setGroupingUsed(false);
        int[] dimensions=info.dimensions(state.edit,false);
        size.setText(digits.format(Math.max(dimensions[0],dimensions[1])));
        size.selectAll();size.setContentDescription(activity.getText(R.string.polish_image_long_edge));
        LinearLayout panel=column();int p=sheet.dp(22);panel.setPadding(p,0,p,0);panel.addView(size);
        AlertDialog d=new AnythingDialog(activity).setTitle(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_resize_copy))
                .setMessage(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_set_the_longest_edge_the_aspect_ratio_stays))
                .setView(panel).setNegativeButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_cancel),null).setPositiveButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_apply),null).create();
        d.setOnShowListener(ignored->d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            int value;
            try{value=Integer.parseInt(size.getText().toString());}
            catch(NumberFormatException invalid){value=0;}
            if(value<1||value>maximum){size.setError(ImageEditorSheet.this.activity.getResources().getQuantityString(R.plurals.image_editor_sheet_enter_1_pixels, maximum, maximum));return;}
            setEdit(state.edit.export(value,state.edit.quality));rebuild();d.dismiss();
        }));
        d.show();
    }

    private void cropTools(){
        body.addView(caption(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_ui_drag_a_crop_edge_or_corner_drag_inside)));
        LinearLayout r=row();body.addView(r);
        put(r,ImageEditorSheet.this.activity.getString(R.string.image_editor_full),()->setDraft(ImageEditPlan.Crop.FULL));
        put(r,"1:1",()->aspect(1));
        put(r,"4:3",()->aspect(4f/3));
        r=row();body.addView(r);
        put(r,"3:4",()->aspect(3f/4));
        put(r,"16:9",()->aspect(16f/9));
        put(r,ImageEditorSheet.this.activity.getString(R.string.image_editor_adjust_edges),this::adjustEdges);
        put(controls,ImageEditorSheet.this.activity.getString(R.string.image_editor_cancel_crop),()->finishCrop(false));Button apply=put(controls,ImageEditorSheet.this.activity.getString(R.string.image_editor_apply_crop),()->finishCrop(true));selectStyle(apply);
    }
    private void setDraft(ImageEditPlan.Crop value){
        if(draftCrop==null)return;
        draftCrop=value;cropView.crop(value);updateSize();
    }
    private void aspect(double ratio){
        int[] size=info.oriented(state.edit.turn);
        ImageEditPlan.Crop chosen=ImageEditPlan.centered(size[0],size[1],ratio);
        if(chosen!=null){setDraft(chosen);status.setText(R.string.ui_adjust_the_frame_then_apply_the_crop);}
        else status.setText(R.string.ui_this_aspect_ratio_is_too_narrow_for_this_image_adjust);
    }

    private void adjustEdges(){
        if(!usable()||draftCrop==null)return;
        ImageEditPlan.Crop starting=draftCrop;
        LinearLayout content=column();
        int p=sheet.dp(20);content.setPadding(p,0,p,0);
        ScrollView scroll=new ScrollView(activity);scroll.addView(content);
        int[] names={R.string.polish_image_left,R.string.polish_image_top,
                R.string.polish_image_right,R.string.polish_image_bottom};
        int[] values={starting.left,starting.top,1000-starting.right,1000-starting.bottom};
        TextView[] labels=new TextView[4];
        for(int i=0;i<4;i++){
            final int at=i;
            labels[i]=caption("");content.addView(labels[i]);
            SeekBar bar=new Controls.Slider(activity);
            bar.setContentDescription(activity.getString(R.string.polish_image_percent,activity.getString(names[i]),values[i]/10.0));
            bar.setMinimumHeight(sheet.dp(46));content.addView(bar);
            bar.setMax(975);bar.setProgress(values[i]);
            labels[i].setText(activity.getString(R.string.polish_image_percent,activity.getString(names[i]),values[i]/10.0));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
                @Override public void onProgressChanged(SeekBar seek,int progress,boolean user){
                    if(!user)return;
                    int value=Math.min(progress,975-values[(at+2)%4]);
                    values[at]=value;if(progress!=value)seek.setProgress(value);
                    labels[at].setText(activity.getString(R.string.polish_image_percent,activity.getString(names[at]),value/10.0));
                    seek.setContentDescription(activity.getString(R.string.polish_image_percent,activity.getString(names[at]),value/10.0));
                }
                @Override public void onStartTrackingTouch(SeekBar seek){}
                @Override public void onStopTrackingTouch(SeekBar seek){}
            });
        }
        new AnythingDialog(activity).setTitle(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_adjust_crop_edges)).setView(scroll)
                .setNegativeButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_cancel),null)
                .setPositiveButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_apply_edges),(dialog,which)->setDraft(
                        new ImageEditPlan.Crop(values[0],values[1],1000-values[2],1000-values[3]))).show();
    }

    private boolean sliderTracking;
    private State sliderStart;
    private void toneChange(ImageEditPlan.Edit value){set(new State(value,state.format),!sliderTracking);}
    private void slider(LinearLayout parent,int title,int minimum,int maximum,int current,String suffix,IntConsumer change){
        TextView name=caption(activity.getString(R.string.polish_image_slider,activity.getString(title),current,suffix));parent.addView(name);
        SeekBar bar=new Controls.Slider(activity);bar.setMax(maximum-minimum);bar.setProgress(current-minimum);
        bar.setContentDescription(activity.getString(R.string.polish_image_slider,activity.getString(title),current,suffix));
        bar.setMinimumHeight(sheet.dp(46));parent.addView(bar);toolInputs.add(bar);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar seek,int progress,boolean user){
                if(!user||!usable())return;
                int value=progress+minimum;
                name.setText(activity.getString(R.string.polish_image_slider,activity.getString(title),value,suffix));
                seek.setContentDescription(activity.getString(R.string.polish_image_slider,activity.getString(title),value,suffix));
                change.accept(value);
            }
            @Override public void onStartTrackingTouch(SeekBar seek){sliderTracking=true;sliderStart=state;}
            @Override public void onStopTrackingTouch(SeekBar seek){
                if(sliderStart!=null&&!state.same(sliderStart)){push(undo,sliderStart);redo.clear();}
                sliderStart=null;sliderTracking=false;updateButtons();
            }
        });
    }

    private void updateSize(){
        if(info==null)return;
        ImageEditPlan.Edit command=draftCrop==null?state.edit:state.edit.crop(draftCrop);
        if(comparing){
            int[] natural=info.oriented(0);
            sizes.setText(activity.getString(R.string.polish_image_dimensions,
                    activity.getString(R.string.polish_image_dimensions_original),natural[0],natural[1]));return;
        }
        int[] out=info.dimensions(command,false);
        sizes.setText(activity.getString(R.string.polish_image_dimensions,
                activity.getString(draftCrop==null?R.string.polish_image_dimensions_copy
                       :R.string.polish_image_dimensions_crop),out[0],out[1]));
    }
    private void updateButtons(){
        boolean ready=usable();
        for(View v:toolInputs)v.setEnabled(ready);
        if(draftCrop==null){
            controls.getChildAt(0).setEnabled(ready&&!undo.isEmpty()&&!sliderTracking);
            controls.getChildAt(1).setEnabled(ready&&!redo.isEmpty()&&!sliderTracking);
            controls.getChildAt(2).setEnabled(ready&&!state.same(new State(ORIGINAL,ImageEditCopy.Format.PNG))&&!sliderTracking);
        }
        compare.setEnabled(ready&&draftCrop==null);
        compare.setText(comparing?ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_edited):ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_original));
        compare.setContentDescription(comparing?ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_show_edited_picture):ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_show_original_picture));
        save.setVisibility(draftCrop==null?View.VISIBLE:View.GONE);
        save.setEnabled(ready&&draftCrop==null&&!comparing&&!sliderTracking&&readyVersion==version);
    }

    private void schedulePreview(){
        if(!usable())return;
        version++;
        previewPending=true;
        image.removeCallbacks(nextPreview);
        image.postDelayed(nextPreview,125);
        updateButtons();
    }
    private void renderPreview(){
        if(!usable()||!previewPending||rendering)return;
        previewPending=false;rendering=true;
        final boolean crop=draftCrop!=null,original=comparing;
        final int expected=version;
        final ImageEditPlan.Edit render=original?ORIGINAL
                :crop?state.edit.crop(ImageEditPlan.Crop.FULL).export(0,state.edit.quality):state.edit;
        final ImageEditCopy.Format format=original?ImageEditCopy.Format.PNG:state.format;
        try{
            previewWork=worker.submit(()->{
                Bitmap result=null;String issue=null;
                try{result=ImageEditCopy.render(app,source,render,format,true);}
                catch(OutOfMemoryError memory){issue=ImageEditorSheet.this.activity.getString(R.string.image_editor_not_enough_memory_for_this_preview);}
                catch(Exception error){issue=errorText(error);}
                final Bitmap built=result;final String failure=issue;
                activity.runOnUiThread(()->{
                    rendering=false;previewWork=null;
                    if(closed||expected!=version){if(built!=null)built.recycle();}
                    else if(failure!=null)status.setText(failure);
                    else{
                        boolean keepZoom=!crop&&!original&&!displayingOriginal&&image.getVisibility()==View.VISIBLE
                                &&bitmap!=null&&bitmap.getWidth()==built.getWidth()&&bitmap.getHeight()==built.getHeight();
                        float[] zoom=keepZoom?image.state():null;
                        clearBitmap();bitmap=built;displayingOriginal=original;
                        if(crop&&draftCrop!=null)cropView.show(bitmap,draftCrop);
                        else{image.setImage(bitmap,1);if(zoom==null)image.fit();else image.restore(zoom[0],zoom[1],zoom[2]);}
                        readyVersion=expected;
                        status.setText(crop?ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_drag_to_frame_the_crop):original?ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_original_is_unchanged):ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_edits_are_applied_only_to_the_saved_copy));
                    }
                    updateButtons();
                    if(!closed&&previewPending)renderPreview();
                });
            });
        }catch(java.util.concurrent.RejectedExecutionException busy){
            rendering=false;status.setText(R.string.ui_preview_is_unavailable_close_the_editor_and_try_again);updateButtons();
        }
    }
    private void clearBitmap(){
        image.setImage(null,1);
        cropView.show(null,ImageEditPlan.Crop.FULL);
        // The previous hardware display list may still reference this bitmap; let its last owner release it.
        bitmap=null;
    }
    private void save(){
        if(!save.isEnabled()||!usable())return;
        State requested=state;saving=true;updateButtons();status.setText(R.string.ui_saving_a_new_copy);
        start(()->ImageEditCopy.save(app,source,requested.edit,requested.format),(name,error)->{
            saving=false;
            if(error!=null)status.setText(error);
            else{
                saved=requested;
                status.setText(name.isEmpty()?ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_copy_saved_in_downloads):ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_saved_in_downloads, name));
            }
            updateButtons();
        });
    }
    private void requestClose(){
        if(closed)return;
        if(saving){status.setText(R.string.ui_please_wait_for_the_copy_to_finish_saving);return;}
        if(draftCrop!=null){finishCrop(false);return;}
        if(state.same(saved)){sheet.dismiss();return;}
        new AnythingDialog(activity).setTitle(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_discard_unsaved_edits))
                .setMessage(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_previously_saved_copies_and_the_original_will_stay))
                .setNegativeButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_keep_editing),null).setPositiveButton(ImageEditorSheet.this.activity.getString(R.string.image_editor_sheet_discard),(dialog,which)->sheet.dismiss()).show();
    }

    private interface Task<T>{T run()throws Exception;}
    private interface Finished<T>{void accept(T result,String error);}
    private <T> void start(Task<T> action,Finished<T> done){
        try{
            work=worker.submit(()->{
                T result=null;String issue=null;
                try{result=action.run();}
                catch(OutOfMemoryError memory){issue=ImageEditorSheet.this.activity.getString(R.string.image_editor_not_enough_memory_try_a_smaller_copy);}
                catch(Exception error){issue=errorText(error);}
                final T output=result;final String failure=issue;
                activity.runOnUiThread(()->{work=null;if(!closed)done.accept(output,failure);});
            });
        }catch(java.util.concurrent.RejectedExecutionException unavailable){done.accept(null,ImageEditorSheet.this.activity.getString(R.string.image_editor_the_editor_is_unavailable_close_it_and_try_again));}
    }
    private String errorText(Exception error){
        return error instanceof IOException&&error.getMessage()!=null?FailureText.display(ImageEditorSheet.this.activity, error.getMessage())
                :ImageEditorSheet.this.activity.getString(R.string.image_editor_couldn_t_process_the_picture_check_file_access_and);
    }
    private LinearLayout row(){return new LinearLayout(activity);}
    private LinearLayout column(){LinearLayout l=new LinearLayout(activity);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private TextView caption(String text){
        TextView view=sheet.text(text,13,sheet.theme.muted);
        view.setPadding(sheet.dp(4),sheet.dp(3),sheet.dp(4),sheet.dp(4));return view;
    }
    private Button put(LinearLayout at,String label,Runnable action){
        Button value=button(label,action);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,-2,1);
        params.leftMargin=sheet.dp(2);params.rightMargin=sheet.dp(2);params.topMargin=sheet.dp(2);
        at.addView(value,params);toolInputs.add(value);return value;
    }
    private Button button(String label,Runnable action){
        Button value=new Controls.Key(activity);
        value.setAllCaps(false);value.setText(label);value.setTextSize(13);
        value.setMinHeight(sheet.dp(48));value.setMinimumHeight(sheet.dp(48));
        value.setMinWidth(0);value.setMinimumWidth(0);value.setPadding(sheet.dp(6),sheet.dp(4),sheet.dp(6),sheet.dp(4));
        value.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        style(value,false);
        value.setOnClickListener(v->{if(usable())action.run();});return value;
    }
    private void selectStyle(Button button){style(button,true);}
    private void style(Button button,boolean selected){
        button.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
                new int[]{sheet.theme.muted,selected?sheet.theme.primaryInk():sheet.theme.ink}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(sheet.theme.line),
                selected?sheet.theme.primaryAction(sheet.dp(24)):AppSheet.shape(sheet.theme.card,sheet.dp(24)),
                AppSheet.shape(Color.WHITE,sheet.dp(24))));
    }
}
