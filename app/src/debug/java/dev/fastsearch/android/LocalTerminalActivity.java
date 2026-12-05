package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.ApplicationInfo;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/** Debug-only foreground console; never invoked by an intent extra, file, widget or script runner. */
public final class LocalTerminalActivity extends Activity {
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable poll=this::refresh;
    private final Runnable confirmationExpiry=this::expireConfirmation;
    private Boolean confirmedRoot;
    private UiTheme theme;
    private ToolWorkbenchUi ui;
    private TextView notice,transcript;
    private Button appShell,root,send,stop,clear,interrupt,copy,latest;
    private LinearLayout transcriptActions;
    private boolean usePty;
    private int sentRows=-1,sentCols=-1;
    private EditText input;
    private ScrollView scroll;
    private TerminalSession session;
    private boolean foreground;
    private int shownVersion=-1;
    private String finalTranscript;

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);
        if(!BuildConfig.DEBUG||(getApplicationInfo().flags&ApplicationInfo.FLAG_DEBUGGABLE)==0){finish();return;}
        usePty="com.callcraftstudio.anything.terminal.pty.fresh".equals(getPackageName());
        theme.bars(this);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        ui=new ToolWorkbenchUi(this,theme);
        LinearLayout page=ui.page("Local terminal · lab",usePty?"Plain-text PTY":"Local pipe console");
        LinearLayout controls=ui.column();controls.setPaddingRelative(dp(12),dp(8),dp(12),dp(6));
        LinearLayout start=ui.row();
        appShell=ui.action(usePty?"Open local PTY":"Open app shell",true,()->confirm(false));
        root=ui.action("Root diagnostics",false,()->confirm(true));
        ui.split(start,appShell);
        if(!usePty)ui.split(start,root);
        controls.addView(start);
        notice=ui.text(usePty?"No shell running. App-UID PTY with a plain text console. Root, full-screen apps and password prompts are not supported."
                :"No shell running. Pipe console; full-screen terminal apps and interactive password prompts are not supported.",13,theme.muted);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);ui.add(controls,notice,5,0);page.addView(controls);

        transcriptActions=ui.row();transcriptActions.setPaddingRelative(dp(12),0,dp(12),dp(6));
        copy=ui.action("Copy output",false,()->ui.copyOutput(transcript,foreground));
        latest=ui.action("Latest output",false,this::scrollToEnd);
        ui.split(transcriptActions,copy);ui.split(transcriptActions,latest);
        page.addView(transcriptActions);
        scroll=new ScrollView(this);scroll.setFillViewport(true);
        scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->updateTranscriptActions());
        transcript=ui.text("",13,theme.ink);transcript.setTypeface(Typeface.MONOSPACE);
        transcript.setPadding(dp(12),dp(8),dp(12),dp(8));transcript.setTextIsSelectable(true);
        transcript.setSaveEnabled(false);transcript.setAutoLinkMask(0);
        ui.styleTranscript(scroll);scroll.addView(transcript);
        LinearLayout.LayoutParams transcriptLayout=new LinearLayout.LayoutParams(-1,0,1);
        transcriptLayout.setMarginStart(dp(12));transcriptLayout.setMarginEnd(dp(12));page.addView(scroll,transcriptLayout);

        LinearLayout inputRow=ui.row();inputRow.setPaddingRelative(dp(12),dp(8),dp(12),dp(4));
        input=new EditText(this);input.setSingleLine(true);input.setHint("Enter one command");
        input.setContentDescription("Command text, not submitted until Send");
        input.setSaveEnabled(false);input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_NONE|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setFilters(new android.text.InputFilter[]{(source,startAt,end,dest,destStart,destEnd)->{
            // Do not flatten pasted multi-line scripts into executable commands.
            for(int i=startAt;i<end;i++)if(source.charAt(i)=='\n'||source.charAt(i)=='\r'||source.charAt(i)=='\0')return "";
            if(dest.length()-(destEnd-destStart)+(end-startAt)>TerminalPolicy.MAX_COMMAND)return "";
            return null;
        }});
        ui.styleEditor(input);
        inputRow.addView(input,new LinearLayout.LayoutParams(0,-2,1));
        send=ui.action("Send",true,this::send);
        send.setMinWidth(dp(64));send.setMinimumWidth(dp(64));
        LinearLayout.LayoutParams sendLayout=new LinearLayout.LayoutParams(-2,-2);
        sendLayout.setMarginStart(dp(8));inputRow.addView(send,sendLayout);page.addView(inputRow);
        LinearLayout actions=ui.row();actions.setPaddingRelative(dp(12),0,dp(12),dp(8));
        clear=ui.action("Clear output",false,()->{
            if(session!=null)session.output().clear();
            finalTranscript=null;transcript.setText("");
            updateTranscriptActions();
        });
        stop=ui.action("End session",false,()->end("Session ended."));

        ui.split(actions,clear);
        interrupt=ui.action("Ctrl+C",false,()->{
            if(foreground&&hasWindowFocus()&&session!=null)session.interrupt();
        });
        if(usePty)ui.split(actions,interrupt);
        ui.split(actions,stop);page.addView(actions);
        setContentView(page);setCommands(false,false);
    }

    private void confirm(boolean privileged){
        if(!foreground||session!=null||confirmedRoot!=null||(usePty&&privileged))return;
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(privileged?"Open root diagnostics?":"Open a local app shell?")
                .setMessage(privileged?
                        "This starts a new root session only if your device’s root manager already permits this debug app. Root mode accepts only fixed read-only diagnostics. No mount changes or automatic retry."
                        :"Commands start with Anything’s own app access, including storage and internet permission. This is not a sandbox. Commands can change files, invoke other programs, or start detached processes. Closing the console cannot undo those actions."
                        +(usePty?" Do not enter passwords or tokens.":""))
                .setNegativeButton("Cancel",null)
                .setPositiveButton(privileged?"Open root diagnostics":"Open local shell",(which,action)->{
                    if(!foreground||confirmedRoot!=null)return;
                    confirmedRoot=privileged;
                    main.postDelayed(confirmationExpiry,2000);
                    main.post(this::startIfConfirmed);
                }).create();
        ui.showConfirmation(dialog);
    }
    private void expireConfirmation(){
        if(confirmedRoot!=null){confirmedRoot=null;notice.setText(R.string.ui_the_terminal_lost_focus_no_shell_started);}
    }
    private void startIfConfirmed(){
        if(confirmedRoot==null||!foreground||!hasWindowFocus()||isFinishing())return;
        boolean privileged=confirmedRoot;confirmedRoot=null;main.removeCallbacks(confirmationExpiry);
        start(privileged);
    }
    private void start(boolean privileged){
        if(session!=null||!foreground||!hasWindowFocus())return;
        final int uid=privileged?0:android.os.Process.myUid();
        if(!privileged&&uid<=0){notice.setText(R.string.ui_a_non_root_anything_app_uid_is_required);return;}
        String su=privileged?IndexRootScanner.suBinary():null;
        if(TerminalPolicy.launcher(privileged,su,path->new File(path).canExecute())==null){
            notice.setText(R.string.ui_no_approved_system_root_manager_executable_is_available_no_root);return;
        }
        final File directory=getFilesDir();
        File relay=usePty?new File(getApplicationInfo().nativeLibraryDir,"libterminalpty.so"):null;
        if(usePty&&(relay==null||!relay.isFile()||!relay.canExecute())){
            notice.setText(R.string.ui_the_native_pty_helper_is_missing_from_this_lab_build);return;
        }
        TerminalSession candidate=new TerminalSession(privileged,uid,usePty);session=candidate;
        sentRows=sentCols=-1;
        transcript.setText("");shownVersion=-1;finalTranscript=null;input.setText("");
        notice.setText(privileged?"Root requested. Checking the shell UID…":"Opening app UID shell…");
        setCommands(false,true);
        candidate.open(()->launch(directory,privileged,su,relay));
        main.post(poll);
    }
    private static Process launch(File working,boolean privileged,String su,File relay)throws IOException{
        String[] args=relay!=null?new String[]{relay.getAbsolutePath()}:
                TerminalPolicy.launcher(privileged,su,path->new File(path).canExecute());
        if(args==null)throw new IOException("Approved su no longer available");
        ProcessBuilder shell=new ProcessBuilder(args);
        shell.directory(working).redirectErrorStream(true);
        Map<String,String> env=shell.environment();
        env.clear();env.put("PATH","/system/bin:/system/xbin");env.put("HOME",working.getAbsolutePath());
        env.put("TMPDIR",working.getAbsolutePath());env.put("TERM","dumb");env.put("LANG","C.UTF-8");
        return shell.start();
    }
    private void send(){
        TerminalSession shell=session;
        if(shell==null||!foreground||!hasWindowFocus()||shell.state()!=TerminalSession.State.ACTIVE)return;
        String command=input.getText().toString();
        if(TerminalPolicy.command(command,shell.root())==null){
            notice.setText(shell.root()?"Root diagnostic choices: "+TerminalPolicy.rootActions():"Enter one command on one line.");
            return;
        }
        if(shell.pty()&&command.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>4094){
            notice.setText(R.string.ui_enter_a_command_under_4_095_utf_8_bytes);return;
        }
        if(shell.send(command))input.setText("");
        else notice.setText(R.string.ui_the_shell_is_busy_or_has_ended_nothing_was_queued);
    }
    private TerminalSession.State shownState;
    private void refresh(){
        TerminalSession current=session;
        if(!foreground||current==null)return;
        TerminalSession.State state=current.state();
        if(state!=shownState){
            shownState=state;
            if(state==TerminalSession.State.ACTIVE)
                notice.setText(current.root()?"ROOT UID 0 · read-only diagnostics: "+TerminalPolicy.rootActions():
                        "APP UID "+android.os.Process.myUid()+(current.pty()?" · local PTY, plain text":" · local pipe shell"));
        }
        int version=current.output().version();
        if(WorkbenchOutputPolicy.replaceTranscript(shownVersion,version,transcript.hasSelection())){
            shownVersion=version;
            boolean following=nearTranscriptEnd();
            transcript.setText(current.output().read());
            // Never steal editor/IME focus when output arrives.
            if(following)scroll.post(()->{if(foreground&&session==current&&!transcript.hasSelection())jumpToEnd();});
            scroll.post(this::updateTranscriptActions);
        }
        if(state==TerminalSession.State.ENDED||state==TerminalSession.State.DENIED){
            if(version!=shownVersion&&transcript.hasSelection())finalTranscript=current.output().read();
            notice.setText(state==TerminalSession.State.DENIED?(current.root()?
                    "Root denied, unsupported or timed out. No root input enabled.":
                    (current.pty()?"Android could not start or verify the PTY. No input enabled or fallback started."
                    :"App UID could not be verified. No input enabled.")):"Session ended.");
            session=null;shownState=null;setCommands(false,false);return;
        }
        if(current.pty()&&state==TerminalSession.State.ACTIVE){
            int rows=Math.max(4,Math.min(120,(scroll.getHeight()-dp(16))/Math.max(1,transcript.getLineHeight())));
            int cols=Math.max(16,Math.min(240,(scroll.getWidth()-dp(24))/Math.max(1,(int)Math.ceil(transcript.getPaint().measureText("M")))));
            if((sentRows!=rows||sentCols!=cols)&&current.resize(rows,cols)){sentRows=rows;sentCols=cols;}
        }
        setCommands(state==TerminalSession.State.ACTIVE,true);
        main.postDelayed(poll,150);
    }
    private void setCommands(boolean ready,boolean active){
        input.setEnabled(ready);send.setEnabled(ready);stop.setEnabled(active);
        clear.setEnabled(active||transcript.length()>0);appShell.setEnabled(!active);root.setEnabled(!active&&!usePty);
        interrupt.setEnabled(ready&&usePty);
        updateTranscriptActions();
    }
    private boolean nearTranscriptEnd(){
        return WorkbenchOutputPolicy.nearEnd(transcript.getHeight(),scroll.getHeight(),scroll.getScrollY(),dp(34));
    }
    private void jumpToEnd(){
        scroll.scrollTo(0,Math.max(0,transcript.getHeight()-scroll.getHeight()));
    }
    private void scrollToEnd(){
        if(!foreground||!hasWindowFocus()||!WorkbenchOutputPolicy.copyable(transcript.getText()))return;
        if(finalTranscript!=null){
            transcript.setText(finalTranscript);
            finalTranscript=null;
            scroll.post(()->{if(foreground&&hasWindowFocus())jumpToEnd();});
        }else jumpToEnd();
        updateTranscriptActions();
    }
    private void updateTranscriptActions(){
        if(transcript==null)return;
        boolean visible=foreground&&WorkbenchOutputPolicy.copyable(transcript.getText());
        transcriptActions.setVisibility(visible?View.VISIBLE:View.GONE);
        copy.setEnabled(visible);latest.setEnabled(visible&&(finalTranscript!=null||!nearTranscriptEnd()));
    }
    private void end(String message){
        confirmedRoot=null;main.removeCallbacks(confirmationExpiry);
        main.removeCallbacks(poll);
        TerminalSession previous=session;session=null;shownState=null;finalTranscript=null;
        if(previous!=null)previous.close();
        if(input!=null){input.setText("");transcript.setText("");notice.setText(message);setCommands(false,false);}
    }
    @Override protected void onResume(){super.onResume();foreground=true;}
    @Override protected void onPause(){foreground=false;end("Session closed when the terminal left the foreground.");super.onPause();}
    @Override public void onWindowFocusChanged(boolean focused){
        super.onWindowFocusChanged(focused);
        if(focused)startIfConfirmed();
        else if(session!=null)end("Session closed when terminal focus was lost.");
    }
    @Override protected void onDestroy(){end("Session ended.");super.onDestroy();}
    private int dp(int value){return ui.dp(value);}
}
