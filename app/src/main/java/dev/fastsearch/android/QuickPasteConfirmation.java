package dev.fastsearch.android;

import android.app.Activity;
import android.widget.TextView;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Hand-off to the ordinary file-operation worker only after the exact destination is reviewed. */
final class QuickPasteConfirmation {
    private QuickPasteConfirmation(){}

    static AppSheet show(Activity activity,String directory,BooleanSupplier rootAllowed,
                         Runnable accepted,Consumer<String> error){
        FileClipboard.Snapshot snapshot=FileClipboard.read(activity);
        if(snapshot==null){error.accept(activity.getString(R.string.quick_paste_confirmation_detail_clipboard_is_empty));return null;}
        try{FileOperationWorker.requirePath(directory);}
        catch(IOException invalid){error.accept(FailureText.display(activity, invalid.getMessage()));return null;}
        if("/".equals(directory)||snapshot.root&&!rootAllowed.getAsBoolean()){
            error.accept(activity.getString(R.string.quick_paste_confirmation_detail_this_destination_or_its_required_access_is_unavailable));
            return null;
        }
        AppSheet sheet=new AppSheet(activity,snapshot.move?activity.getString(R.string.quick_paste_confirmation_move_here):activity.getString(R.string.quick_paste_confirmation_paste_here));
        TextView path=sheet.text(directory,14,sheet.theme.ink);
        path.setTextIsSelectable(true);
        sheet.content.addView(sheet.text(activity.getString(R.string.quick_paste_confirmation_destination),13,sheet.theme.muted));
        sheet.content.addView(path);
        FileSelectionReview.attach(sheet,FileSelectionReview.entries(snapshot));
        TextView safety=sheet.text(activity.getString(R.string.quick_paste_confirmation_existing_files_are_never_replaced),13,sheet.theme.muted);
        safety.setPaddingRelative(sheet.dp(8),sheet.dp(8),sheet.dp(8),sheet.dp(8));
        sheet.fixedFooter(safety);
        sheet.action(activity.getString(R.string.quick_paste_confirmation_cancel),false,false,null);
        sheet.action(snapshot.move?activity.getString(R.string.quick_paste_confirmation_move_here_2):activity.getString(R.string.quick_paste_confirmation_paste_here_2),true,false,()->{
            FileClipboard.Snapshot latest=FileClipboard.read(activity);
            if(latest==null||!snapshot.id.equals(latest.id)||!snapshot.entries.toString().equals(latest.entries.toString())
                    ||snapshot.root&&!rootAllowed.getAsBoolean()){
                error.accept(activity.getString(R.string.quick_paste_confirmation_detail_the_clipboard_or_storage_access_changed_open_paste_again));
                return;
            }
            try{FileOperationService.transfer(activity,directory,snapshot);accepted.run();}
            catch(IOException failure){error.accept(FailureText.display(activity, failure.getMessage()));}
        });
        sheet.show();
        return sheet;
    }
}
