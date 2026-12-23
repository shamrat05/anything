package dev.fastsearch.android;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Standalone opt-in lab panel: intentionally not attached to FileViewerActivity or production playback. */
final class SubdlSubtitleLabPanel implements AutoCloseable {
    private static final ThreadPoolExecutor REQUESTS=new ThreadPoolExecutor(1,1,20,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),task->{Thread t=new Thread(task,"subdl-opt-in");t.setDaemon(true);return t;},
            new ThreadPoolExecutor.AbortPolicy());
    static{REQUESTS.allowCoreThreadTimeOut(true);}
    private static final SubdlSubtitleProvider.RateGate QUOTAS=new SubdlSubtitleProvider.RateGate();
    private final Activity owner;
    private final Consumer<Selection> selected;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final AppSheet sheet;
    private final EditText key,title,language;
    private final TextView notice;
    private final List<View> transientRows=new ArrayList<>();
    private Button search;
    private SubdlSubtitleProvider session;
    private Future<?> work;
    private int generation;
    private boolean closed;

    static SubdlSubtitleLabPanel open(Activity activity,Consumer<Selection> callback){
        SubdlSubtitleLabPanel panel=new SubdlSubtitleLabPanel(activity,callback);
        panel.sheet.show();return panel;
    }
    private SubdlSubtitleLabPanel(Activity owner,Consumer<Selection> selected){
        this.owner=owner;this.selected=selected;
        sheet=new AppSheet(owner,owner.getString(R.string.subdl_subtitle_lab_panel_find_subtitles_on_sub_dl));
        if(sheet.getWindow()!=null)sheet.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        sheet.setOnDismissListener(dialog->close());
        sheet.content.addView(sheet.text(owner.getString(R.string.subdl_subtitle_lab_panel_optional_search_sends_the_title_and_language_you),13,sheet.theme.muted));
        key=entry(owner.getString(R.string.subdl_subtitle_lab_panel_detail_your_sub_dl_api_key_not_your_password),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        title=entry(owner.getString(R.string.subdl_subtitle_lab_panel_detail_type_a_title),InputType.TYPE_CLASS_TEXT);
        language=entry(owner.getString(R.string.subdl_subtitle_lab_panel_detail_language_code_e_g_en_or_bn),InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        notice=sheet.text("",13,sheet.theme.muted);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);sheet.content.addView(notice);
        search=button(owner.getString(R.string.subdl_subtitle_lab_panel_search_sub_dl),this::search);sheet.content.addView(search);
        sheet.action(owner.getString(R.string.subdl_subtitle_lab_panel_close),false,false,null);
    }
    private EditText entry(String hint,int type){
        EditText value=new Controls.Field(owner);value.setHint(hint);value.setSingleLine();value.setInputType(type);
        value.setTextColor(sheet.theme.ink);value.setHintTextColor(sheet.theme.muted);value.setSaveEnabled(false);
        value.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        value.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(160)});
        sheet.content.addView(value,new android.widget.LinearLayout.LayoutParams(-1,-2));return value;
    }
    private Button button(String text,Runnable command){
        Button value=new Controls.Key(owner);value.setText(text);value.setAllCaps(false);value.setTextColor(sheet.theme.ink);
        value.setMinHeight(sheet.dp(48));value.setMaxLines(2);
        value.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        value.setOnClickListener(view->command.run());
        return value;
    }
    private void search(){
        if(closed||work!=null)return;
        SubdlSubtitleProvider.Criteria criteria;
        try{criteria=new SubdlSubtitleProvider.Criteria(title.getText().toString(),language.getText().toString());}
        catch(IllegalArgumentException invalid){notice.setText(FailureText.display(SubdlSubtitleLabPanel.this.owner, invalid.getMessage()));return;}
        if(key.length()>0){
            Editable editor=key.getText();
            char[] entered=new char[editor.length()];
            editor.getChars(0,entered.length,entered,0);editor.clear();
            try{
                SubdlSubtitleProvider replacement=new SubdlSubtitleProvider(new SubdlHttpsTransport(),QUOTAS,entered);
                if(session!=null)session.close();
                session=replacement;
            }catch(IllegalArgumentException invalid){notice.setText(FailureText.display(SubdlSubtitleLabPanel.this.owner, invalid.getMessage()));return;}
            finally{Arrays.fill(entered,'\0');}
        }
        SubdlSubtitleProvider api=session;
        if(api==null){notice.setText(R.string.ui_enter_an_api_key_from_your_own_subdl_account);return;}
        clearResults();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(22);
        notice.setText(R.string.ui_searching_subdl);
        submit(()->api.search(criteria,()->allow(until)),this::showMatches);
    }
    private void showMatches(List<SubdlSubtitleProvider.Candidate> matches){
        clearResults();
        notice.setText(matches.isEmpty()?SubdlSubtitleLabPanel.this.owner.getString(R.string.subdl_subtitle_lab_panel_no_confirmed_single_file_srt_matches_subtitle_packs)
                :SubdlSubtitleLabPanel.this.owner.getString(R.string.subdl_subtitle_lab_panel_choose_a_release_timing_may_differ_from_your));
        for(SubdlSubtitleProvider.Candidate match:matches){
            Button candidate=button(match.label+" · "+match.language.toUpperCase(java.util.Locale.ROOT),()->download(match));
            transientRows.add(candidate);sheet.content.addView(candidate);
        }
    }
    private void download(SubdlSubtitleProvider.Candidate candidate){
        if(closed||work!=null||session==null)return;
        SubdlSubtitleProvider api=session;
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(22);
        notice.setText(R.string.ui_getting_the_selected_plain_text_subtitle);
        submit(()->api.fetch(candidate,()->allow(until)),track->{
            Selection match=new Selection("SubDL · "+candidate.label,track);
            sheet.dismiss();
            selected.accept(match);
        });
    }
    private static void allow(long deadline)throws IOException{
        if(Thread.currentThread().isInterrupted()||System.nanoTime()-deadline>=0)
            throw new InterruptedIOException("The SubDL request was stopped.");
    }
    private <T> void submit(Callable<T> invoke,Consumer<T> result){
        int expected=++generation;
        WeakReference<SubdlSubtitleLabPanel> reference=new WeakReference<>(this);
        Handler loop=main;
        search.setEnabled(false);for(View row:transientRows)row.setEnabled(false);
        try{work=REQUESTS.submit(()->{
            T value=null;String error=null;
            try{value=invoke.call();}catch(IOException problem){error=FailureText.display(SubdlSubtitleLabPanel.this.owner, problem.getMessage());}
            catch(Exception problem){error=SubdlSubtitleLabPanel.this.owner.getString(R.string.subdl_subtitle_lab_panel_detail_the_sub_dl_request_couldn_t_be_finished);}
            T delivered=value;String failed=error;
            loop.post(()->{
                SubdlSubtitleLabPanel panel=reference.get();
                if(panel==null||panel.closed||expected!=panel.generation||panel.owner.isFinishing()||panel.owner.isDestroyed())return;
                panel.work=null;panel.search.setEnabled(true);for(View row:panel.transientRows)row.setEnabled(true);
                if(delivered==null)panel.notice.setText(failed==null?SubdlSubtitleLabPanel.this.owner.getString(R.string.subdl_subtitle_lab_panel_the_sub_dl_request_couldn_t_be_finished):failed);
                else result.accept(delivered);
            });
        });}catch(RejectedExecutionException busy){
            search.setEnabled(true);for(View row:transientRows)row.setEnabled(true);
            notice.setText(R.string.ui_a_subdl_request_is_still_finishing_try_again);
        }
    }
    private void clearResults(){for(View row:transientRows)sheet.content.removeView(row);transientRows.clear();}
    @Override public void close(){
        if(closed)return;
        closed=true;generation++;key.getText().clear();
        if(work!=null){work.cancel(true);work=null;REQUESTS.purge();}
        if(session!=null){session.close();session=null;}
        if(sheet.isShowing())sheet.dismiss();
    }
    static final class Selection {
        final String label;
        final LocalSubtitleTrack track;
        Selection(String label,LocalSubtitleTrack track){this.label=label;this.track=track;}
    }
}
