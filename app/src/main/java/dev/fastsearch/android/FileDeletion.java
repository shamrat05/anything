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
        // The files as everywhere in the app: looked at, shown as a list or a grid, and taken out again with a tap on their picture.
        java.util.Set<String> chosen=new java.util.LinkedHashSet<>();
        for(dev.fastsearch.core.FileEntry entry:reviewed)chosen.add(entry.path());
        Runnable[] again={()->{}},grow={()->{}};
        FileBoard[] shown=new FileBoard[1];
        FileBoard board=shown[0]=new FileBoard(activity,sheet.theme,null,new FileBoard.Host(){
            @Override void open(dev.fastsearch.core.FileEntry entry){if(entry.directory)select(entry);else{grow[0].run();shown[0].look(entry);}}
            @Override void picture(dev.fastsearch.core.FileEntry entry,android.view.View view){select(entry);}
            @Override boolean selected(dev.fastsearch.core.FileEntry entry){return chosen.contains(entry.path());}
            @Override boolean selectable(dev.fastsearch.core.FileEntry entry){return true;}
            @Override void select(dev.fastsearch.core.FileEntry entry){if(!chosen.remove(entry.path()))chosen.add(entry.path());shown[0].refresh();again[0].run();}
            @Override boolean root(){return root;}
        }).preview(executor);
        android.widget.ImageButton layout=new android.widget.ImageButton(activity);
        IconShape.tonal(layout,sheet.theme,R.drawable.ic_list);layout.setPadding(sheet.dp(13),sheet.dp(13),sheet.dp(13),sheet.dp(13));
        if(count>1){board.switchWith(layout);sheet.headerAction(layout);}
        int tall=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.56f);
        // A few files need little room; a preview or tiles get more.
        sheet.reviewList(board,board.mode()==FileBoard.GRID?tall:Math.min(tall,sheet.dp(count==1?380:24+66*count)));
        grow[0]=()->{android.view.ViewGroup.LayoutParams room=board.getLayoutParams();if(room.height<tall){room.height=tall;board.setLayoutParams(room);}};
        board.reshaped=grow[0];
        board.show(reviewed);
        android.widget.LinearLayout details=new android.widget.LinearLayout(activity);
        details.setOrientation(android.widget.LinearLayout.VERTICAL);
        details.setPaddingRelative(sheet.dp(8),sheet.dp(8),sheet.dp(8),sheet.dp(8));
        boolean includesFolder=false;
        for(dev.fastsearch.core.FileEntry entry:reviewed)if(entry.directory){includesFolder=true;break;}
        details.addView(sheet.text(activity.getString(includesFolder?R.string.delete_review_permanent_folders:
                R.string.delete_review_permanent_files),13,sheet.theme.muted));
        sheet.fixedFooter(details);
        SelectionPreparation[] ready={new SelectionPreparation()};
        android.widget.ProgressBar preparing=WaveBar.create(activity);preparing.setIndeterminate(true);preparing.setContentDescription(activity.getText(R.string.delete_review_checking));details.addView(preparing,new android.widget.LinearLayout.LayoutParams(-1,sheet.dp(2)));
        sheet.action(activity.getString(android.R.string.cancel),false,false,null);android.widget.Button confirm=sheet.action(activity.getString(R.string.delete_review_checking),true,true,null);
        confirm.setOnClickListener(view->{try{
            if(!canDelete.getAsBoolean())throw new java.io.IOException("File access changed. Select the items again.");
            FileClipboard.Snapshot snapshot=ready[0].snapshot;
            if(snapshot==null)throw new java.io.IOException("The selection has not been verified.");
            FileOperationService.delete(activity,snapshot,receipt);sheet.dismiss();accepted.run();}
            catch(Exception failure){Toast.makeText(activity,FailureText.display(activity, failure.getMessage()),Toast.LENGTH_LONG).show();}});
        android.widget.TextView problem=sheet.text("",13,sheet.theme.muted);problem.setVisibility(android.view.View.GONE);details.addView(problem);
        android.os.Handler later=new android.os.Handler(android.os.Looper.getMainLooper());
        // Exactly what is ticked is checked before it can be deleted.
        Runnable check=()->{
            java.util.List<dev.fastsearch.core.FileEntry> left=new java.util.ArrayList<>();
            for(dev.fastsearch.core.FileEntry entry:reviewed)if(chosen.contains(entry.path()))left.add(entry);
            if(left.isEmpty()||!sheet.isShowing())return;
            SelectionPreparation preparation=ready[0]=new SelectionPreparation();
            preparing.setVisibility(android.view.View.VISIBLE);
            preparation.start(sheet,left,root,executor,()->{
                if(ready[0]!=preparation)return;
                preparing.setVisibility(android.view.View.GONE);confirm.setText(R.string.ui_delete);confirm.setEnabled(preparation.snapshot!=null);confirm.setAlpha(preparation.snapshot!=null?1:.4f);
                problem.setText(preparation.error);problem.setVisibility(preparation.error==null?android.view.View.GONE:android.view.View.VISIBLE);
            });
            sheet.setOnDismissListener(closed->{later.removeCallbacksAndMessages(null);ready[0].stop();board.close();});
        };
        again[0]=()->{
            ready[0].stop();confirm.setEnabled(false);confirm.setAlpha(.4f);
            int left=chosen.size();
            sheet.retitle(activity.getResources().getQuantityString(R.plurals.delete_review_title,left,left));
            preparing.setVisibility(android.view.View.GONE);problem.setVisibility(android.view.View.GONE);
            later.removeCallbacksAndMessages(null);later.postDelayed(check,200);
        };
        confirm.setEnabled(false);confirm.setAlpha(.4f);sheet.show();
        sheet.setOnDismissListener(closed->board.close());
        check.run();
        // One file is simply shown.
        if(count==1)board.post(()->board.look(reviewed.get(0)));
        return sheet;
    }
    private FileDeletion(){}
}
