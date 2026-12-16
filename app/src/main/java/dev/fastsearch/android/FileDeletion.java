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
        return confirm(activity,entries,root,executor,accepted,canDelete,null);
    }

    static AppSheet confirm(Activity activity,java.util.List<dev.fastsearch.core.FileEntry> entries,boolean root,
            java.util.concurrent.ExecutorService executor,Runnable accepted,java.util.function.BooleanSupplier canDelete,
            java.util.function.BiConsumer<java.util.Set<String>,FileOperationService.State> receipt){
        if (activity.isFinishing() || activity.isDestroyed() || entries.isEmpty()) return null;
        if (!root && Build.VERSION.SDK_INT <= 29
                && activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 33);
            Toast.makeText(activity, activity.getString(R.string.file_deletion_allow_storage_changes_then_tap_delete_again_if), Toast.LENGTH_LONG).show();
            return null;
        }
        java.util.List<dev.fastsearch.core.FileEntry> reviewed=new java.util.ArrayList<>(entries);
        int count=reviewed.size();
        String title=activity.getResources().getQuantityString(R.plurals.delete_review_title,count,count);
        AppSheet sheet=new AppSheet(activity,title);
        FileSelectionReview.attach(sheet,reviewed);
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
            FileOperationService.delete(activity,preparation.snapshot,receipt);sheet.dismiss();accepted.run();}
            catch(Exception failure){Toast.makeText(activity,FailureText.display(activity, failure.getMessage()),Toast.LENGTH_LONG).show();}});
        confirm.setEnabled(false);confirm.setAlpha(.4f);sheet.show();preparation.start(sheet,reviewed,root,executor,()->{
            preparing.setVisibility(android.view.View.GONE);confirm.setText(R.string.ui_delete);confirm.setEnabled(preparation.snapshot!=null);confirm.setAlpha(preparation.snapshot!=null?1:.4f);
            if(preparation.error!=null)details.addView(sheet.text(preparation.error,13,sheet.theme.muted));
        });return sheet;
    }
    private FileDeletion(){}
}
