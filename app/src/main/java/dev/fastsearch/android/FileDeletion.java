package dev.fastsearch.android;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Build;
import android.widget.Toast;

/** A captured selection is never deleted until this explicit confirmation is accepted. */
final class FileDeletion {
    static AppSheet confirm(Activity activity,java.util.List<dev.fastsearch.core.FileEntry> entries,boolean root,java.util.concurrent.ExecutorService executor,Runnable accepted){
        return confirm(activity,entries,root,executor,accepted,()->true);
    }
    static AppSheet confirm(Activity activity,java.util.List<dev.fastsearch.core.FileEntry> entries,boolean root,
            java.util.concurrent.ExecutorService executor,Runnable accepted,java.util.function.BooleanSupplier canDelete){
        if (activity.isFinishing() || activity.isDestroyed() || entries.isEmpty()) return null;
        if (!root && Build.VERSION.SDK_INT <= 29
                && activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 33);
            Toast.makeText(activity, "Allow storage changes, then tap Delete again. If no prompt appears, check the app’s storage permission in Settings.", Toast.LENGTH_LONG).show();
            return null;
        }
        java.util.List<dev.fastsearch.core.FileEntry> reviewed=new java.util.ArrayList<>(entries);
        int count=reviewed.size();
        String title=activity.getResources().getQuantityString(R.plurals.delete_review_title,count,count);
        AppSheet sheet=new AppSheet(activity,title);
        android.widget.ListView files=reviewList(sheet,reviewed);
        int available=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.44f);
        sheet.reviewList(files,Math.max(sheet.dp(60),Math.min(available,sheet.dp(78*Math.min(count,5)))));
        android.widget.LinearLayout details=new android.widget.LinearLayout(activity);
        details.setOrientation(android.widget.LinearLayout.VERTICAL);
        details.setPaddingRelative(sheet.dp(8),sheet.dp(8),sheet.dp(8),sheet.dp(8));
        boolean includesFolder=false;
        for(dev.fastsearch.core.FileEntry entry:reviewed)if(entry.directory){includesFolder=true;break;}
        details.addView(sheet.text(activity.getString(includesFolder?R.string.delete_review_permanent_folders:
                R.string.delete_review_permanent_files),13,sheet.theme.muted));
        sheet.fixedFooter(details);
        SelectionPreparation preparation=new SelectionPreparation();
        android.widget.ProgressBar preparing=new android.widget.ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal);preparing.setIndeterminate(true);preparing.setContentDescription(activity.getText(R.string.delete_review_checking));details.addView(preparing,new android.widget.LinearLayout.LayoutParams(-1,sheet.dp(2)));
        sheet.action(activity.getString(android.R.string.cancel),false,false,null);android.widget.Button confirm=sheet.action(activity.getString(R.string.delete_review_checking),true,true,null);
        confirm.setOnClickListener(view->{try{
            if(!canDelete.getAsBoolean())throw new java.io.IOException("File access changed. Select the items again.");
            if(preparation.snapshot==null)throw new java.io.IOException("The selection has not been verified.");
            FileOperationService.delete(activity,preparation.snapshot);sheet.dismiss();accepted.run();}
            catch(Exception failure){Toast.makeText(activity,failure.getMessage(),Toast.LENGTH_LONG).show();}});
        confirm.setEnabled(false);confirm.setAlpha(.4f);sheet.show();preparation.start(sheet,reviewed,root,executor,()->{
            preparing.setVisibility(android.view.View.GONE);confirm.setText(R.string.ui_delete);confirm.setEnabled(preparation.snapshot!=null);confirm.setAlpha(preparation.snapshot!=null?1:.4f);
            if(preparation.error!=null)details.addView(sheet.text(preparation.error,13,sheet.theme.muted));
        });return sheet;
    }
    static android.widget.ListView reviewList(AppSheet sheet,java.util.List<dev.fastsearch.core.FileEntry> entries){
        android.content.Context context=sheet.getContext();
        android.widget.ListView list=new android.widget.ListView(context);
        GroupedSurface.list(list,sheet.theme);
        list.setSelector(android.R.color.transparent);
        list.setAdapter(new android.widget.BaseAdapter(){
            @Override public int getCount(){return entries.size();}
            @Override public Object getItem(int index){return entries.get(index);}
            @Override public long getItemId(int index){return index;}
            @Override public boolean isEnabled(int index){return false;}
            @Override public boolean areAllItemsEnabled(){return false;}
            @Override public android.view.View getView(int index,android.view.View recycled,android.view.ViewGroup parent){
                android.widget.LinearLayout row=(android.widget.LinearLayout)recycled;
                if(row==null){
                    row=new android.widget.LinearLayout(context);
                    row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    row.setMinimumHeight(sheet.dp(62));
                    row.setPaddingRelative(sheet.dp(10),sheet.dp(8),sheet.dp(10),sheet.dp(8));
                    android.widget.ImageView icon=new android.widget.ImageView(context);
                    icon.setImportantForAccessibility(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    row.addView(icon,new android.widget.LinearLayout.LayoutParams(sheet.dp(22),sheet.dp(22)));
                    android.widget.LinearLayout fields=new android.widget.LinearLayout(context);
                    fields.setOrientation(android.widget.LinearLayout.VERTICAL);
                    android.widget.LinearLayout.LayoutParams remaining=new android.widget.LinearLayout.LayoutParams(0,-2,1);
                    remaining.setMarginStart(sheet.dp(10));
                    fields.addView(sheet.text("",14,sheet.theme.ink));
                    fields.addView(sheet.text("",12,sheet.theme.muted));
                    row.addView(fields,remaining);
                }
                dev.fastsearch.core.FileEntry entry=entries.get(index);
                android.widget.ImageView icon=(android.widget.ImageView)row.getChildAt(0);
                icon.setImageDrawable(UiTheme.fileGlyph(context,entry));
                android.widget.LinearLayout fields=(android.widget.LinearLayout)row.getChildAt(1);
                ((android.widget.TextView)fields.getChildAt(0)).setText(entry.name);
                ((android.widget.TextView)fields.getChildAt(1)).setText(entry.parent);
                GroupedSurface.bind(row,sheet.theme,GroupedSurface.position(index,entries.size()),false);
                return row;
            }
        });
        return list;
    }

    private FileDeletion(){}
}
