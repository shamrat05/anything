package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Modal, cancellable tool opened only by the viewer's explicit More action. */
final class ArchiveIntegrityDialog {
    static AppSheet open(Activity owner,ExecutorService worker,Uri uri,String path,boolean root,
                         String expected,String name,Consumer<AppSheet> dismissed){
        Context context=owner.getApplicationContext();
        AppSheet sheet=new AppSheet(owner,owner.getString(R.string.archive_integrity_dialog_test_archive_integrity));
        CancellationSignal cancel=new CancellationSignal();
        Future<?>[] pending=new Future<?>[1];
        ProgressBar progress=new Controls.Busy(owner);
        progress.setIndeterminate(true);
        TextView status=sheet.text(owner.getString(R.string.archive_integrity_dialog_checking, ZipDirectory.safeLabel(name)),14,sheet.theme.ink);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView scope=sheet.text(owner.getString(R.string.archive_integrity_dialog_checks_zip_data_and_crcs_only_it_does),13,sheet.theme.muted);
        scope.setPadding(0,sheet.dp(10),0,0);
        sheet.content.addView(status);
        sheet.content.addView(progress);
        sheet.content.addView(scope);
        Button done=sheet.action(owner.getString(R.string.archive_integrity_dialog_cancel),true,false,null);
        sheet.setOnDismissListener(dialog->{
            if(pending[0]!=null&&!pending[0].isDone())pending[0].cancel(true);
            cancel.cancel();
            dismissed.accept(sheet);
        });
        sheet.show();
        Handler ui=new Handler(Looper.getMainLooper());
        WeakReference<AppSheet> visible=new WeakReference<>(sheet);
        // The UI task is short-lived even if a document provider is slow to cancel.
        WeakReference<TextView> currentStatus=new WeakReference<>(status);
        WeakReference<ProgressBar> currentProgress=new WeakReference<>(progress);
        WeakReference<Button> currentDone=new WeakReference<>(done);
        try{
            pending[0]=worker.submit(()->{
                String result;
                try(ParcelFileDescriptor descriptor=uri==null?SafeFileAccess.open(context,path,root)
                        :context.getContentResolver().openFileDescriptor(uri,"r",cancel)){
                    if(descriptor==null)throw new IOException("File access unavailable.");
                    String before=RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()));
                    if(expected!=null&&!expected.equals(before))result="File changed. Reopen it before testing.";
                    else {
                        try(ParcelFileDescriptor.AutoCloseInputStream file=new ParcelFileDescriptor.AutoCloseInputStream(
                                ParcelFileDescriptor.dup(descriptor.getFileDescriptor()))){
                            ArchiveIntegrity.Result checked=ArchiveIntegrity.check(file.getChannel(),cancel::isCanceled);
                            result=before.equals(RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor())))
                                    ? summary(owner,checked):owner.getString(R.string.archive_integrity_dialog_detail_file_changed_while_testing_the_result_was_discarded);
                        }
                    }
                }catch(Exception problem){
                    if(cancel.isCanceled()||Thread.currentThread().isInterrupted())return;
                    result=owner.getString(R.string.archive_integrity_dialog_detail_could_not_test_this_archive_its_zip_directory_may_be);
                }
                final String outcome=result;
                ui.post(()->{
                    AppSheet popup=visible.get();
                    TextView label=currentStatus.get();
                    ProgressBar bar=currentProgress.get();
                    Button close=currentDone.get();
                    if(popup==null||!popup.isShowing()||cancel.isCanceled()||label==null||bar==null||close==null)return;
                    label.setText(outcome);
                    popup.content.removeView(bar);
                    close.setText(R.string.audio_join_done);
                });
            });
        }catch(RejectedExecutionException busy){
            status.setText(R.string.audio_join_busy);
            sheet.content.removeView(progress);
            done.setText(R.string.audio_join_done);
        }
        return sheet;
    }

    static String summary(android.content.Context context, ArchiveIntegrity.Result result){
        if(result.passed()){
            if(result.entries==0)return context.getString(R.string.archive_integrity_dialog_detail_empty);
            return context.getResources().getQuantityString(R.plurals.archive_passed_count,
                    (int)Math.min(Integer.MAX_VALUE,result.entries),result.verified,result.entries);
        }
        StringBuilder text=new StringBuilder(context.getString(result.damaged>0
                ? R.string.archive_integrity_dialog_detail_damaged
                : R.string.archive_integrity_dialog_detail_partial));
        text.append("\n\n").append(context.getString(R.string.archive_integrity_dialog_detail_verified,result.verified,result.entries));
        if(result.damaged>0)text.append("\n").append(context.getString(R.string.archive_integrity_dialog_detail_damaged_value,result.damaged));
        if(result.unsupported>0)text.append("\n").append(context.getString(R.string.archive_integrity_dialog_detail_unsupported_value,result.unsupported));
        if(result.overBudget>0)text.append("\n").append(context.getString(R.string.archive_integrity_dialog_detail_over_budget_value,result.overBudget));
        if(result.unlisted>0)text.append("\n").append(context.getString(R.string.archive_integrity_dialog_detail_unlisted_value,result.unlisted));
        if(result.firstDamagedEntry!=null)text.append("\n\n").append(context.getString(R.string.archive_integrity_dialog_detail_first_damaged_entry_value,result.firstDamagedEntry));
        return text.toString();
    }
}
