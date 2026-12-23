package dev.fastsearch.android;

import android.app.Activity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Explicit pair comparison. Dismissing the result cancels unfinished reading. */
final class FolderCompareSheet {
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),task->new Thread(task,"folder-compare"));
    static { WORK.allowCoreThreadTimeOut(true); }

    static AppSheet open(Activity activity,String left,String right,List<String> roots,Consumer<AppSheet> closed){
        AppSheet sheet=new AppSheet(activity,activity.getString(R.string.compare_folders_title),true);
        LinearLayout header=new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        TextView a=sheet.text(activity.getString(R.string.folder_compare_sheet_a, FileComparison.safe(left)),14,sheet.theme.ink);
        TextView b=sheet.text(activity.getString(R.string.folder_compare_sheet_b, FileComparison.safe(right)),14,sheet.theme.ink);
        a.setTextIsSelectable(true);b.setTextIsSelectable(true);
        header.addView(a);header.addView(b);
        TextView summary=sheet.text(activity.getString(R.string.compare_folders_running),14,sheet.theme.ink);
        summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        summary.setPadding(0,sheet.dp(12),0,sheet.dp(8));
        header.addView(summary);
        TextView limits=sheet.text(activity.getString(R.string.compare_folders_limits),12,sheet.theme.muted);
        limits.setPadding(0,0,0,sheet.dp(8));header.addView(limits);
        ProgressBar progress=new Controls.Busy(activity);
        LinearLayout.LayoutParams indicator=new LinearLayout.LayoutParams(sheet.dp(36),sheet.dp(36));
        indicator.gravity=android.view.Gravity.CENTER_HORIZONTAL;header.addView(progress,indicator);
        ListView list=new ListView(activity);
        list.addHeaderView(header,null,false);GroupedSurface.list(list,sheet.theme);list.setSelector(android.R.color.transparent);
        list.setAdapter((android.widget.ListAdapter)null);
        sheet.content.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        Button close=sheet.action(activity.getString(R.string.compare_bytes_cancel),true,false,null);
        Future<?>[] task={null};
        sheet.setOnDismissListener(dialog->{if(task[0]!=null)task[0].cancel(true);WORK.purge();closed.accept(sheet);});
        sheet.show();
        try{
            task[0]=WORK.submit(()->{
                try{
                    FolderComparison.Result result=LocalFolderComparison.compare(left,right,roots,Thread.currentThread()::isInterrupted);
                    activity.runOnUiThread(()->{
                        if(!sheet.isShowing()||activity.isDestroyed())return;
                        result(activity,sheet,list,summary,result);
                        progress.setVisibility(View.GONE);close.setText(R.string.compare_bytes_done);
                    });
                }catch(Exception unavailable){
                    if(!Thread.currentThread().isInterrupted())activity.runOnUiThread(()->{
                        if(!sheet.isShowing()||activity.isDestroyed())return;
                        summary.setText(error(unavailable));
                        progress.setVisibility(View.GONE);close.setText(R.string.compare_bytes_done);
                    });
                }
            });
        }catch(RejectedExecutionException busy){
            summary.setText(R.string.compare_folders_busy);progress.setVisibility(View.GONE);close.setText(R.string.compare_bytes_done);
        }
        return sheet;
    }

    private static void result(Activity activity,AppSheet sheet,ListView list,TextView summary,FolderComparison.Result result){
        String label=result.differences()==0
                ?activity.getString(R.string.compare_folders_match)
                :activity.getString(R.string.compare_folders_summary,result.added,result.removed,result.changed);
        if(result.excluded>0)label+="\n"+activity.getResources().getQuantityString(R.plurals.compare_folders_skipped,result.excluded,result.excluded);
        if(result.rows.size()<result.differences())label+="\n"+activity.getString(R.string.compare_folders_truncated,
                result.rows.size(),result.differences());
        summary.setText(label);summary.setTextIsSelectable(true);
        if(result.rows.isEmpty())return;
        List<String> rows=new ArrayList<>();
        for(FolderComparison.Row row:result.rows){
            int description;
            switch(row.kind){
                case ADDED:description=row.after==FolderComparison.Type.FOLDER?R.string.compare_folders_added_folder:R.string.compare_folders_added;break;
                case REMOVED:description=row.before==FolderComparison.Type.FOLDER?R.string.compare_folders_removed_folder:R.string.compare_folders_removed;break;
                case TYPE_CHANGED:description=R.string.compare_folders_type;break;
                default:description=R.string.compare_folders_content;break;
            }
            rows.add(activity.getString(description)+"\n"+FileComparison.safe(row.path));
        }
        list.setAdapter(new ArrayAdapter<String>(activity,android.R.layout.simple_list_item_1,rows){
            @Override public boolean isEnabled(int position){return false;}
            @Override public View getView(int position,View convert,android.view.ViewGroup parent){
                TextView row=convert instanceof TextView?(TextView)convert:sheet.text("",14,sheet.theme.ink);
                row.setText(getItem(position));row.setPadding(sheet.dp(16),sheet.dp(10),sheet.dp(16),sheet.dp(10));
                GroupedSurface.bind(row,sheet.theme,GroupedSurface.position(position,getCount()),false);
                return row;
            }
        });
    }

    private static int error(Exception failure){
        if(failure instanceof FolderComparison.Refused){
            switch(((FolderComparison.Refused)failure).reason){
                case SCOPE:return R.string.compare_folders_scope;
                case SAME_FOLDER:return R.string.compare_folders_overlap;
                case CHANGED:return R.string.compare_folders_changed;
                case ENTRIES:return R.string.compare_folders_entry_limit;
                case DEPTH:return R.string.compare_folders_depth_limit;
                case BYTES:return R.string.compare_folders_byte_limit;
                case TIME:return R.string.compare_folders_time_limit;
            }
        }
        return R.string.compare_folders_inaccessible;
    }
    private FolderCompareSheet(){}
}
