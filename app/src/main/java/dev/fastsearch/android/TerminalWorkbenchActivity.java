package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Production-capable manual workbench. Nothing in this UI starts a native shell or a root attempt. */
public final class TerminalWorkbenchActivity extends Activity {
    static final String LABEL="Terminal & command pad";
    private static final int MAX_TYPED=4096;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private AtomicBoolean pending;
    private boolean foreground,closed;
    private UiTheme theme;
    private ToolWorkbenchUi ui;
    private Button open,review,cancel,example,jump,copy;
    private EditText typed;
    private TextView status,output,outputHeading;
    private LinearLayout outputPanel, outputAnchor;
    private AlertDialog prompt;

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        ui=new ToolWorkbenchUi(this,theme);
        LinearLayout root=ui.page(LABEL,TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_ui_two_ways_to_work_locally));
        LinearLayout body=ui.scrollingBody(root);
        LinearLayout pad=ui.section(body);
        pad.addView(ui.heading(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_local_command_pad),16));
        ui.add(pad,label(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_type_or_paste_a_small_built_in_program),13,theme.muted),4,8);
        typed=new EditText(this);typed.setHint(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_type_built_in_commands));typed.setContentDescription(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_local_command_pad_source_not_executed_until_reviewed));
        typed.setSaveEnabled(false);typed.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        typed.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                |android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        typed.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        ui.styleEditor(typed);
        typed.setGravity(Gravity.TOP|Gravity.START);typed.setMinLines(4);typed.setMaxLines(8);
        // Refuse an oversized insert as a unit; never execute a silently truncated program.
        typed.setFilters(new android.text.InputFilter[]{(incoming,start,end,dest,from,to)->
                dest.length()-(to-from)+(end-start)>MAX_TYPED?"":null});
        pad.addView(typed,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout buttons=ui.row();
        review=ui.action(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_review_commands),true,this::review);cancel=ui.action(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_cancel_run),false,this::cancelWork);
        ui.split(buttons,review);ui.split(buttons,cancel);ui.add(pad,buttons,8,0);
        status=label(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_nothing_has_run),14,theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);ui.add(pad,status,7,0);
        LinearLayout helpers=ui.row();
        example=ui.action(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_load_example),false,this::fillExample);
        jump=ui.action(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_go_to_output),false,()->ui.reveal(outputAnchor));
        ui.split(helpers,example);ui.split(helpers,jump);ui.add(pad,helpers,8,0);
        outputPanel=ui.section(body);
        outputHeading=ui.heading(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_command_output),16);
        outputAnchor=ui.column();outputAnchor.addView(outputHeading);
        outputPanel.addView(outputAnchor);
        output=label("",13,theme.ink);output.setTypeface(Typeface.MONOSPACE);output.setTextIsSelectable(true);output.setSaveEnabled(false);
        output.setAutoLinkMask(0);
        copy=ui.action(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_copy_output),false,()->ui.copyOutput(output,foreground&&pending==null&&prompt==null));
        ui.add(outputAnchor,copy,6,0);ui.add(outputPanel,output,8,0);
        LinearLayout terminal=ui.section(body);
        terminal.addView(ui.heading(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_full_terminal),16));
        ui.add(terminal,label(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_open_your_installed_termux_app_for_its_own),13,theme.muted),4,8);
        open=ui.action(TerminalHandoff.LABEL,false,this::handoff);
        terminal.addView(open);
        typed.addTextChangedListener(new android.text.TextWatcher(){
            @Override public void beforeTextChanged(CharSequence text,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence text,int start,int before,int count){enable();}
            @Override public void afterTextChanged(android.text.Editable text){}
        });
        setContentView(root);showOutput(null);enable();
    }

    private void fillExample(){
        if(!foreground||closed||pending!=null||prompt!=null||typed.length()!=0)return;
        typed.setText(R.string.ui_echo_hello_from_anything);
        status.setText(R.string.ui_example_loaded_review_it_before_running);
    }

    private void handoff(){
        if(!foreground||pending!=null||prompt!=null)return;
        ComponentName pinned=TerminalHandoff.target(this);
        if(pinned==null){status.setText(R.string.ui_termux_is_not_installed_or_available_in_this_android_profile);return;}
        prompt=new AlertDialog.Builder(this).setTitle(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_open_termux_separately))
                .setMessage(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_opens_termux_in_its_own_task_anything_sends))
                .setNegativeButton(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_cancel),null).setPositiveButton(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_open_termux),(d,w)->{
                    if(!foreground||closed||isFinishing())return;
                    Intent launch=pinned.equals(TerminalHandoff.target(this))?TerminalHandoff.launchIntent(pinned):null;
                    if(launch==null){status.setText(R.string.ui_the_termux_launcher_changed_open_it_again_from_the_button);return;}
                    try{startActivity(launch);}
                    catch(RuntimeException unavailable){status.setText(R.string.ui_android_could_not_open_termux_no_command_was_sent);}
                }).create();
        prompt.setOnDismissListener(d->prompt=null);ui.showConfirmation(prompt);
    }
    private void review(){
        if(!foreground||pending!=null||prompt!=null)return;
        String source=typed.getText().toString().replace("\r\n","\n");
        LocalScript.Program accepted;
        try{accepted=LocalScript.compile(source);}
        catch(LocalScript.Unsupported unsupported){status.setText(getString(R.string.release_command_not_run,FailureText.display(TerminalWorkbenchActivity.this, unsupported.getMessage())));return;}
        if(accepted.commands()==0){status.setText(R.string.ui_enter_at_least_one_supported_command);return;}
        LinearLayout review=ui.column();review.setPadding(dp(14),dp(4),dp(14),dp(10));
        review.addView(label(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_run_this_exact_in_memory_draft_once_no),14,theme.muted));
        TextView listing=label(source,14,theme.ink);listing.setTypeface(Typeface.MONOSPACE);review.addView(listing);
        ScrollView content=new ScrollView(this);content.addView(review);
        prompt=new AlertDialog.Builder(this).setTitle(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_review_built_ins)).setView(content)
                .setNegativeButton(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_cancel),null).setPositiveButton(TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_run_reviewed_commands),(d,w)->{
                    if(foreground&&!closed&&!isFinishing()&&pending==null&&source.equals(typed.getText().toString().replace("\r\n","\n")))
                        run(accepted);
                }).create();
        prompt.setOnDismissListener(d->prompt=null);ui.showConfirmation(prompt);
    }
    private void run(LocalScript.Program accepted){
        AtomicBoolean token=new AtomicBoolean();pending=token;
        showOutput(null);status.setText(R.string.ui_running_reviewed_built_ins);enable();
        worker.execute(()->{
            LocalScript.Result result=accepted.run(token::get);
            runOnUiThread(()->{
                if(closed||pending!=token)return;
                pending=null;
                if(!foreground)return;
                status.setText(token.get()?TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_run_canceled):result.status==LocalScript.Status.EXITED?
                        TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_finished_exit, result.exitCode):result.message);
                showOutput(token.get()?null:result.output);
                enable();
            });
        });
    }
    private void cancelWork(){
        AtomicBoolean active=pending;
        if(active!=null){active.set(true);status.setText(R.string.ui_canceling_the_run);}
        enable();
    }
    private void showOutput(String result){
        output.setText(result==null?"":result.isEmpty()?TerminalWorkbenchActivity.this.getString(R.string.terminal_workbench_no_output):result);
        boolean displayed=result!=null;
        outputPanel.setVisibility(displayed?View.VISIBLE:View.GONE);
        jump.setVisibility(displayed?View.VISIBLE:View.GONE);
        copy.setVisibility(WorkbenchOutputPolicy.copyable(result)?View.VISIBLE:View.GONE);
    }
    private void enable(){
        boolean ready=foreground&&pending==null&&!closed;
        open.setEnabled(ready);review.setEnabled(ready);typed.setEnabled(ready);
        example.setEnabled(ready&&typed.length()==0);copy.setEnabled(ready);jump.setEnabled(ready);
        cancel.setEnabled(foreground&&pending!=null&&!pending.get());
        cancel.setVisibility(pending==null?View.GONE:View.VISIBLE);
    }
    @Override protected void onResume(){super.onResume();foreground=true;enable();}
    @Override protected void onPause(){
        foreground=false;
        if(prompt!=null)prompt.dismiss();
        if(pending!=null){pending.set(true);pending=null;showOutput(null);status.setText(R.string.ui_run_canceled_when_this_screen_left_the_foreground);}
        enable();super.onPause();
    }
    @Override protected void onDestroy(){closed=true;worker.shutdownNow();super.onDestroy();}
    private TextView label(String value,int size,int color){return ui.text(value,size,color);}
    private int dp(int px){return ui.dp(px);}
}
