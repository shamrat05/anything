package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import android.view.View;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** A local, explicit crop of user-selected artwork. No detection or acquisition of signatures. */
final class ScanLiftPanel extends LinearLayout {
    private final Bitmap input;
    private final int[] pixels;
    private final Consumer<Bitmap> finish;
    private final ImagePreview source,result;
    private final TextView status;
    private final SeekBar[] cropControls=new SeekBar[4];
    private final int[] insets=new int[4];
    private int threshold=20;
    private boolean clean=true,stale=true;
    private Bitmap lifted;
    private final Button use,save;
    private final TextView copyStatus;
    private boolean transparent,saving;
    private final Runnable sample=this::render;

    ScanLiftPanel(Context context,UiTheme theme,Bitmap input,Consumer<Bitmap> finish,Consumer<Bitmap> saveCopy){
        super(context);this.input=input;this.finish=finish;setOrientation(VERTICAL);
        int w=input.getWidth(),h=input.getHeight();
        if((long)w*h>ScanLiftPixels.MAX_PIXELS)throw new IllegalArgumentException("The image preview is too large.");
        pixels=new int[w*h];input.getPixels(pixels,0,w,0,0,w,h);
        TextView notice=label("Crop to a mark you own or may use. Paper removal works best on light, plain backgrounds. Check for any other content before using the mark.",theme);
        addView(notice);
        LinearLayout columns=new LinearLayout(context);
        LinearLayout left=new LinearLayout(context),right=new LinearLayout(context);
        left.setOrientation(VERTICAL);right.setOrientation(VERTICAL);
        left.addView(label("Source crop",theme));right.addView(label("Transparent preview",theme));
        source=new ImagePreview(false);source.image=input;
        source.setContentDescription("Original photo with crop rectangle");
        result=new ImagePreview(true);result.setContentDescription("Preview of the mark on a checkerboard");
        left.addView(source,new LayoutParams(-1,dp(130)));right.addView(result,new LayoutParams(-1,dp(130)));
        columns.addView(left,new LayoutParams(0,-2,1));columns.addView(right,new LayoutParams(0,-2,1));addView(columns);
        String[] edges={"Left crop","Top crop","Right crop","Bottom crop"};
        for(int edge=0;edge<4;edge++){
            final int index=edge;
            cropControls[edge]=slider(edges[edge],90,0,theme,value->{
                int opposite=(index+2)%4;
                insets[index]=Math.min(value,90-insets[opposite]);
                if(insets[index]!=value)cropControls[index].setProgress(insets[index]);
                source.invalidate();schedule();
            });
        }
        CheckBox paper=new CheckBox(context);paper.setText(R.string.ui_remove_light_paper);paper.setTextColor(theme.ink);
        paper.setChecked(true);addView(paper);
        SeekBar cutoff=slider("Paper removal",150,threshold,theme,value->{threshold=value;schedule();});
        paper.setOnCheckedChangeListener((ignored,enabled)->{clean=enabled;cutoff.setEnabled(enabled);schedule();});
        status=label("Preparing crop preview…",theme);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(status);
        use=new Button(context);use.setAllCaps(false);use.setText(R.string.ui_use_lifted_mark);use.setTextColor(theme.accent);
        use.setMinHeight(dp(48));use.setEnabled(false);
        use.setOnClickListener(v->{removeCallbacks(sample);if(stale)render();if(lifted!=null)finish.accept(lifted);});
        addView(use);
        save=new Button(context);save.setAllCaps(false);save.setText(R.string.ui_save_transparent_png_copy);
        save.setTextColor(theme.accent);save.setMinHeight(dp(48));save.setEnabled(false);
        save.setOnClickListener(v->{removeCallbacks(sample);if(stale)render();
            if(!saving&&lifted!=null&&transparent)saveCopy.accept(lifted);});
        addView(save);
        copyStatus=label("Optional: save a local copy to import elsewhere. Nothing is shared.",theme);
        copyStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);addView(copyStatus);
        render();
    }
    void saving(boolean active,String notice){saving=active;copyStatus.setText(notice);updateActions();}
    private void updateActions(){use.setEnabled(!saving&&lifted!=null);save.setEnabled(!saving&&lifted!=null&&transparent);}
    private void schedule(){stale=true;removeCallbacks(sample);postDelayed(sample,100);}
    @Override protected void onDetachedFromWindow(){removeCallbacks(sample);super.onDetachedFromWindow();}
    private ScanLiftPixels.Crop crop(){return ScanLiftPixels.crop(input.getWidth(),input.getHeight(),
            insets[0],insets[1],insets[2],insets[3]);}
    private void render(){
        stale=false;ScanLiftPixels.Crop crop=crop();
        int[] output=ScanLiftPixels.extract(pixels,input.getWidth(),input.getHeight(),crop,clean,threshold);
        lifted=ScanLiftPixels.hasVisibleInk(output)?Bitmap.createBitmap(output,crop.width(),crop.height(),Bitmap.Config.ARGB_8888):null;
        result.image=lifted;
        transparent=ScanLiftPixels.hasTransparency(output);
        result.invalidate();updateActions();
        String caption=lifted==null?"No visible mark. Adjust the crop or decrease paper removal.":transparent?"Review the preview; only the crop will be used.":"Review the crop. A transparent PNG copy requires some transparent pixels.";
        if(!caption.contentEquals(status.getText()))status.setText(caption);
    }
    private SeekBar slider(String name,int max,int defaultValue,UiTheme theme,IntConsumer callback){
        TextView number=label(name+": "+defaultValue,theme);addView(number);
        SeekBar bar=new SeekBar(getContext());bar.setMax(max);bar.setProgress(defaultValue);bar.setContentDescription(name);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onProgressChanged(SeekBar seek,int value,boolean user){
                number.setText(name+": "+value);if(user)callback.accept(value);
            }
            @Override public void onStartTrackingTouch(SeekBar seek){}
            @Override public void onStopTrackingTouch(SeekBar seek){}
        });
        addView(bar);return bar;
    }
    private TextView label(String text,UiTheme theme){
        TextView view=new TextView(getContext());view.setText(text);view.setTextSize(13);view.setTextColor(theme.muted);return view;
    }
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private final class ImagePreview extends View{
        private final RectF imageFrame=new RectF();
        final boolean checker;Bitmap image;
        final Paint brush=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        ImagePreview(boolean checker){super(ScanLiftPanel.this.getContext());this.checker=checker;}
        @Override protected void onDraw(Canvas canvas){
            if(checker){
                int step=Math.max(1,dp(10));
                for(int y=0;y<getHeight();y+=step)for(int x=0;x<getWidth();x+=step){
                    brush.setColor(((x/step+y/step)&1)==0?0xffeeeeee:0xffcccccc);
                    canvas.drawRect(x,y,x+step,y+step,brush);
                }
            }else canvas.drawColor(0xffeaeaea);
            if(image==null)return;
            float scale=Math.min(getWidth()/(float)image.getWidth(),getHeight()/(float)image.getHeight());
            float x=(getWidth()-image.getWidth()*scale)/2,y=(getHeight()-image.getHeight()*scale)/2;
            brush.setStyle(Paint.Style.FILL);
            imageFrame.set(x,y,x+image.getWidth()*scale,y+image.getHeight()*scale);
            canvas.drawBitmap(image,null,imageFrame,brush);
            if(!checker){
                ScanLiftPixels.Crop c=crop();
                brush.setColor(Color.RED);brush.setStrokeWidth(dp(2));brush.setStyle(Paint.Style.STROKE);
                canvas.drawRect(x+c.left*scale,y+c.top*scale,x+c.right*scale,y+c.bottom*scale,brush);
                brush.setStyle(Paint.Style.FILL);
            }
        }
    }
}
