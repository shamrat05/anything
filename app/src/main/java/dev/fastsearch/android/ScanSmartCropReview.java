package dev.fastsearch.android;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

/** Group review renders outlines over the existing thumbnails. No crop is applied by opening it. */
final class ScanSmartCropReview {
    static final class Suggestion {
        final ScanPdf.Page page;
        final int number;
        final ScanPageTuning.Recipe before;
        final ScanSmartCrop.Crop crop;
        Suggestion(ScanPdf.Page page,int number,ScanPageTuning.Recipe before,ScanSmartCrop.Crop crop){
            this.page=page;this.number=number;this.before=before;this.crop=crop;
        }
    }
    private ScanSmartCropReview(){}
    static AppSheet create(Activity activity,List<Suggestion> suggestions,int unclear,int protectedCount,int unprocessed,
                           BiConsumer<List<Suggestion>,Boolean> apply,Runnable dismissed){
        AppSheet sheet=new AppSheet(activity,"Review smart crops");
        TextView intro=sheet.text("Review the outline on each page. Uncheck any crop you want to skip.",14,sheet.theme.ink);
        intro.setPadding(0,0,0,dp(activity,8));sheet.content.addView(intro);
        String notes=(unclear==0?"":unclear+(unclear==1?" page has":" pages have")+" unclear edges. ")
                +(protectedCount==0?"":protectedCount+(protectedCount==1?" adjusted page stays":" adjusted pages stay")+" unchanged. ")
                +(unprocessed==0?"":unprocessed+" not checked yet.");
        if(!notes.isEmpty()){
            TextView note=sheet.text(notes.trim(),13,sheet.theme.muted);
            note.setPadding(0,0,0,dp(activity,8));sheet.content.addView(note);
        }
        List<CheckBox> boxes=new ArrayList<>();
        for(Suggestion suggestion:suggestions){
            LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);
            GroupedSurface.bind(row,sheet.theme,GroupedSurface.SINGLE,false);
            row.setPaddingRelative(dp(activity,8),dp(activity,5),dp(activity,5),dp(activity,5));
            View outline=new Outline(activity,suggestion.page.thumbnail,suggestion.page.quarterTurns,
                    suggestion.crop.outline,sheet.theme.accent);
            outline.setContentDescription("Proposed crop outline on page "+suggestion.number);
            row.addView(outline,new LinearLayout.LayoutParams(dp(activity,82),dp(activity,78)));
            CheckBox pick=new CheckBox(activity);
            pick.setText("Page "+suggestion.number);pick.setTextColor(sheet.theme.ink);
            pick.setContentDescription("Apply crop to page "+suggestion.number);
            pick.setButtonTintList(ColorStateList.valueOf(sheet.theme.accent));
            pick.setChecked(true);pick.setMinHeight(dp(activity,48));boxes.add(pick);
            row.addView(pick,new LinearLayout.LayoutParams(0,-2,1));
            LinearLayout.LayoutParams rowSize=new LinearLayout.LayoutParams(-1,-2);rowSize.bottomMargin=dp(activity,5);
            sheet.content.addView(row,rowSize);
        }
        CheckBox cleanup=new CheckBox(activity);
        cleanup.setText(R.string.ui_also_use_light_color_cleanup_on_pages_still_set_to);
        cleanup.setTextColor(sheet.theme.ink);cleanup.setButtonTintList(ColorStateList.valueOf(sheet.theme.accent));
        cleanup.setMinHeight(dp(activity,48));sheet.content.addView(cleanup);
        sheet.action("Cancel",false,false,null);
        Button use=sheet.action("Apply "+suggestions.size()+(suggestions.size()==1?" crop":" crops"),true,false,()->{
            ArrayList<Suggestion> chosen=new ArrayList<>();
            for(int i=0;i<boxes.size();i++)if(boxes.get(i).isChecked())chosen.add(suggestions.get(i));
            if(!chosen.isEmpty())apply.accept(chosen,cleanup.isChecked());
        });
        for(CheckBox pick:boxes)pick.setOnCheckedChangeListener((button,selected)->{
            int count=0;for(CheckBox checked:boxes)if(checked.isChecked())count++;
            use.setEnabled(count>0);use.setAlpha(count>0?1f:.5f);
            use.setText(count==0?"Apply crops":"Apply "+count+(count==1?" crop":" crops"));
        });
        sheet.setOnDismissListener(dialog->dismissed.run());
        return sheet;
    }
    private static int dp(Activity app,int value){return Math.round(value*app.getResources().getDisplayMetrics().density);}
    private static final class Outline extends View{
        private final RectF photoFrame=new RectF();
        private final Path path=new Path();
        final Bitmap photo;final int turns;final ScanPerspective.Quad corners;final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        final int outlineColor;
        Outline(Activity app,Bitmap photo,int turns,ScanPerspective.Quad corners,int tint){
            super(app);this.photo=photo;this.turns=turns;this.corners=corners;outlineColor=tint;
        }
        @Override protected void onDraw(Canvas canvas){
            int w=photo.getWidth(),h=photo.getHeight();boolean swap=(turns&1)!=0;
            float scale=Math.min(getWidth()/(float)(swap?h:w),getHeight()/(float)(swap?w:h));
            if(scale<=0)return;
            int save=canvas.save();canvas.translate(getWidth()/2f,getHeight()/2f);
            canvas.rotate(turns*90);canvas.scale(scale,scale);canvas.translate(-w/2f,-h/2f);
            paint.setStyle(Paint.Style.FILL);paint.setColor(0xffffffff);
            photoFrame.set(0,0,w,h);
            canvas.drawBitmap(photo,null,photoFrame,paint);
            path.rewind();
            for(int i=0;i<4;i++){
                float x=corners.x(i)*w/1000f,y=corners.y(i)*h/1000f;
                if(i==0)path.moveTo(x,y);else path.lineTo(x,y);
            }
            path.close();paint.setColor(0xff101820);paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(4f/scale);canvas.drawPath(path,paint);
            paint.setColor(outlineColor);paint.setStrokeWidth(2f/scale);canvas.drawPath(path,paint);
            canvas.restoreToCount(save);
        }
    }
}
