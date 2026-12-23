package dev.fastsearch.android;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Environment;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** A terminal on Android's own shell: one session, its folder kept between commands, and root when the phone allows it. */
public final class TerminalWorkbenchActivity extends Activity {
    static final String LABEL="Terminal";
    private static final String FOLDER="terminalFolder";
    private static final int MOST_TEXT=160_000;
    private static final String TERMUX="/data/data/com.termux/files";
    private UiTheme theme;
    private ToolScreenStyle ui;
    private ShellSession shell;
    private String folder;
    private boolean root,running,opened,closed,follow=true;
    private final SpannableStringBuilder text=new SpannableStringBuilder();
    private final StringBuilder arriving=new StringBuilder();
    private final List<String> history=new ArrayList<>();
    private int recalled;
    private TextView output,place;
    private EditText line;
    private ScrollView scroll;
    private View start;
    private ImageButton send;
    private final Runnable draw=this::drawArrived;

    static Intent at(Context context,String folder){
        Intent open=new Intent(context,TerminalWorkbenchActivity.class);
        return folder==null?open:open.putExtra(FOLDER,folder);
    }

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);
        ui=new ToolScreenStyle(this,theme);
        String asked=getIntent().getStringExtra(FOLDER);
        folder=asked!=null?asked:FileIndex.hasAccess(this)?Environment.getExternalStorageDirectory().getAbsolutePath():getFilesDir().getAbsolutePath();
        LinearLayout page=ui.column();page.setBackgroundColor(theme.surface);
        page.setOnApplyWindowInsetsListener((view,insets)->{
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout header=ui.header(page,ui.back(this::finish),ui.title(getString(R.string.term_title),20));
        header.addView(ui.icon(R.drawable.ic_more_vertical,getString(R.string.term_more),this::more),new LinearLayout.LayoutParams(dp(48),dp(48)));

        scroll=new ScrollView(this);scroll.setFillViewport(true);
        LinearLayout body=ui.column();ui.inset(body,16,8);scroll.addView(body);
        start=start();body.addView(start);
        output=ui.text("",13,theme.ink);output.setTypeface(Typeface.MONOSPACE);output.setTextIsSelectable(true);
        output.setTextDirection(View.TEXT_DIRECTION_LTR);output.setSaveEnabled(false);output.setVisibility(View.GONE);
        body.addView(output,new LinearLayout.LayoutParams(-1,-2));
        // Reading older output must not be interrupted by new lines.
        scroll.setOnScrollChangeListener((view,x,y,oldX,oldY)->follow=!view.canScrollVertically(1)||follow&&y>=oldY);
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));

        place=ui.text("",12,theme.muted);place.setSingleLine();place.setEllipsize(android.text.TextUtils.TruncateAt.START);
        place.setTextDirection(View.TEXT_DIRECTION_LTR);ui.inset(place,20,4);page.addView(place);
        page.addView(keys());
        page.addView(inputBar());
        setContentView(page);
        connect(false);
    }

    /** What people open a terminal for, one tap away while nothing has run yet. */
    private View start(){
        LinearLayout box=ui.column();
        TextView heading=ui.title(getString(R.string.term_quick),14);heading.setTextColor(theme.muted);ui.inset(heading,6,8);box.addView(heading);
        GridLayout grid=new GridLayout(this);grid.setColumnCount(3);
        int[] names={R.string.term_files,R.string.term_storage,R.string.term_memory,R.string.term_processes,R.string.term_network,R.string.term_system};
        int[] icons={R.drawable.ic_folder,R.drawable.ic_widget_storage,R.drawable.ic_device_info,R.drawable.ic_app,R.drawable.ic_navigation_globe,R.drawable.ic_settings_launcher};
        String[] commands={"ls -la","df -h","head -8 /proc/meminfo","ps -A -o PID,USER,RSS,NAME","ping -c 4 1.1.1.1",
                "getprop ro.product.model; getprop ro.build.version.release; uname -r; uptime"};
        for(int i=0;i<names.length;i++){
            String command=commands[i];
            View tile=ui.tile(icons[i],getString(names[i]),()->run(command));
            GridLayout.LayoutParams cell=new GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED,GridLayout.FILL),GridLayout.spec(GridLayout.UNDEFINED,1f));
            cell.width=0;cell.setMargins(dp(4),dp(4),dp(4),dp(4));grid.addView(tile,cell);
        }
        box.addView(grid,new LinearLayout.LayoutParams(-1,-2));
        if(rootOffered()){
            LinearLayout more=ui.column();more.setPadding(dp(4),dp(8),dp(4),0);
            ui.add(more,ui.row(R.drawable.ic_root,getString(R.string.term_root),getString(R.string.term_root_detail),()->connect(!root)),0);
            ui.add(more,ui.row(R.drawable.ic_terminal_prompt,getString(R.string.term_termux_home),TERMUX+"/home",this::enterTermux),3);
            box.addView(more);
        }
        return box;
    }

    /** Characters that sit two layers deep on a phone keyboard. */
    private View keys(){
        HorizontalScrollView strip=new HorizontalScrollView(this);strip.setHorizontalScrollBarEnabled(false);
        LinearLayout row=ui.row();row.setPadding(dp(12),0,dp(12),0);strip.addView(row);
        row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        String[] keys={"↑","↓","/","-","~","|",">","*","$","\"","'","&&",".."};
        for(int i=0;i<keys.length;i++){
            String key=keys[i];int way=i==0?-1:i==1?1:0;
            TextView view=ui.text(key,16,theme.ink);view.setTypeface(Typeface.MONOSPACE);view.setGravity(Gravity.CENTER);
            view.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),AppSheet.shape(theme.card,dp(14)),AppSheet.shape(Color.WHITE,dp(14))));
            view.setFocusable(true);
            if(way!=0)view.setContentDescription(getString(way<0?R.string.term_earlier:R.string.term_later));
            view.setOnClickListener(pressed->{
                TouchFeedback.play(pressed,TouchFeedback.Cue.TAP);
                if(way!=0)recall(way);
                else line.getText().replace(Math.max(0,line.getSelectionStart()),Math.max(0,line.getSelectionEnd()),key);
            });
            LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(dp(44),dp(40));cell.setMarginEnd(dp(4));row.addView(view,cell);
        }
        return strip;
    }

    private View inputBar(){
        LinearLayout bar=ui.row();ui.inset(bar,12,8);
        line=new Controls.Field(this);line.setHint(R.string.term_hint);line.setTextSize(15);line.setTypeface(Typeface.MONOSPACE);
        line.setTextColor(theme.ink);line.setHintTextColor(theme.muted);line.setSingleLine();
        line.setBackground(AppSheet.shape(theme.card,dp(26)));line.setPaddingRelative(dp(18),0,dp(18),0);
        line.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS|InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        line.setTypeface(Typeface.MONOSPACE);
        line.setImeOptions(EditorInfo.IME_ACTION_SEND|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        line.setSaveEnabled(false);line.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        line.setOnEditorActionListener((view,action,event)->{
            if(event!=null&&event.getAction()!=KeyEvent.ACTION_DOWN)return true;
            submit();return true;
        });
        line.setOnKeyListener((view,key,event)->{
            if(event.getAction()!=KeyEvent.ACTION_DOWN||key!=KeyEvent.KEYCODE_DPAD_UP&&key!=KeyEvent.KEYCODE_DPAD_DOWN)return false;
            recall(key==KeyEvent.KEYCODE_DPAD_UP?-1:1);return true;
        });
        bar.addView(line,new LinearLayout.LayoutParams(0,dp(52),1));
        send=new ImageButton(this);send.setScaleType(ImageView.ScaleType.CENTER);
        send.setOnClickListener(view->{if(running)stop();else submit();});
        IconShape.springy(send);
        LinearLayout.LayoutParams edge=new LinearLayout.LayoutParams(dp(52),dp(52));edge.setMarginStart(dp(8));bar.addView(send,edge);
        return bar;
    }

    static boolean rootOffered(){
        for(String path:new String[]{"/system/bin/su","/system/xbin/su","/sbin/su","/product/bin/su","/debug_ramdisk/su"})if(new File(path).exists())return true;
        return false;
    }

    private void connect(boolean asRoot){
        if(shell!=null)shell.close();
        shell=null;root=asRoot;running=true;opened=false;state(0);
        File home=new File(getFilesDir(),"home");
        home.mkdirs();
        // Output of a closed shell may still be on its way; only the current one may write.
        ShellSession[] mine=new ShellSession[1];
        try{
            shell=mine[0]=new ShellSession(asRoot,new File(folder),home,new ShellSession.Listener(){
                @Override public void text(String part){
                    synchronized(arriving){
                        // A command that never stops printing must not fill the memory while it is drawn.
                        if(arriving.length()>MOST_TEXT)arriving.delete(0,arriving.length()-MOST_TEXT/2);
                        arriving.append(part);
                    }
                    output.removeCallbacks(draw);output.postDelayed(draw,40);
                }
                @Override public void done(int code,String now){
                    output.post(()->{if(mine[0]==shell&&!closed){drawArrived();opened=true;folder=now;running=false;state(code);}});
                }
                @Override public void ended(){
                    output.post(()->{
                        if(closed||mine[0]!=shell)return;
                        drawArrived();
                        boolean refused=!opened;
                        queued=null;
                        if(refused&&!root){shell=null;running=false;state(1);note(getString(R.string.term_unavailable));return;}
                        note(getString(refused?R.string.term_root_refused:R.string.term_restarted));connect(!refused&&root);
                    });
                }
            });
        }catch(IOException unavailable){
            running=false;state(1);
            if(asRoot){note(getString(R.string.term_root_refused));connect(false);}
            else note(getString(R.string.term_unavailable));
        }
    }
    private void enterTermux(){
        folder=TERMUX+"/home";connect(true);
        queued="export PREFIX="+TERMUX+"/usr PATH="+TERMUX+"/usr/bin:$PATH LD_LIBRARY_PATH="+TERMUX+"/usr/lib HOME="+TERMUX+"/home; cd ~; ls";
    }
    private String queued;

    private void submit(){
        String command=line.getText().toString().trim();
        if(command.isEmpty()||running)return;
        line.setText("");run(command);
    }
    private void run(String command){
        if(shell==null||running)return;
        TouchFeedback.play(send,TouchFeedback.Cue.TAP);
        history.remove(command);history.add(command);recalled=history.size();
        if(command.equals("clear")){clear();return;}
        follow=true;show();
        if(text.length()>0&&text.charAt(text.length()-1)!='\n')text.append('\n');
        int from=text.length();
        text.append(root?"# ":"$ ").append(command).append('\n');
        text.setSpan(new ForegroundColorSpan(IconShape.solid(theme,root?IconShape.RED:IconShape.GREEN)),from,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        output.setText(text);
        running=true;state(0);
        try{shell.run(command);}
        catch(IOException gone){note(getString(R.string.term_restarted));connect(root);}
    }
    private void stop(){
        note(getString(R.string.term_stopped));connect(root);
    }
    private void recall(int way){
        if(history.isEmpty())return;
        recalled=Math.max(0,Math.min(history.size(),recalled+way));
        line.setText(recalled==history.size()?"":history.get(recalled));line.setSelection(line.length());
    }
    private void show(){start.setVisibility(View.GONE);output.setVisibility(View.VISIBLE);}
    private void clear(){
        text.clear();synchronized(arriving){arriving.setLength(0);}
        output.setText("");output.setVisibility(View.GONE);start.setVisibility(View.VISIBLE);
    }
    private void note(String message){
        show();
        if(text.length()>0&&text.charAt(text.length()-1)!='\n')text.append('\n');
        int from=text.length();text.append(message).append('\n');
        text.setSpan(new ForegroundColorSpan(theme.muted),from,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        output.setText(text);end();
    }
    private void drawArrived(){
        output.removeCallbacks(draw);
        String part;
        synchronized(arriving){part=arriving.toString();arriving.setLength(0);}
        if(closed||part.isEmpty())return;
        show();text.append(part);
        if(text.length()>MOST_TEXT)text.delete(0,text.length()-MOST_TEXT*3/4);
        output.setText(text);end();
    }
    private void end(){if(follow)scroll.post(()->scroll.scrollTo(0,output.getBottom()));}
    private void state(int code){
        if(!running&&queued!=null){String next=queued;queued=null;run(next);return;}
        int tone=running?IconShape.RED:root?IconShape.ORANGE:IconShape.GREEN;
        send.setImageResource(running?R.drawable.ic_stop:R.drawable.ic_play);
        send.setImageTintList(ColorStateList.valueOf(IconShape.onSolid(theme,tone)));
        send.setBackground(new CookieShape(IconShape.solid(theme,tone),running?4:8));
        send.setContentDescription(getString(running?R.string.term_stop:R.string.term_run));
        String shown=folder.replaceFirst("^/storage/emulated/0(?=/|$)","~");
        place.setText(code==0?shown:getString(R.string.term_exit,shown,code));
        place.setTextColor(code==0?theme.muted:IconShape.solid(theme,IconShape.RED));
    }

    private void more(){
        AppSheet sheet=new AppSheet(this,getString(R.string.term_title));
        List<View> rows=new ArrayList<>();
        if(text.length()>0){
            rows.add(ui.row(R.drawable.ic_copy,getString(R.string.term_copy),null,()->{sheet.dismiss();copy();}));
            rows.add(ui.row(R.drawable.ic_cleaner,getString(R.string.term_clear),null,()->{sheet.dismiss();clear();}));
        }
        if(rootOffered()){
            rows.add(ui.row(R.drawable.ic_root,getString(root?R.string.term_root_leave:R.string.term_root),null,()->{sheet.dismiss();connect(!root);}));
            rows.add(ui.row(R.drawable.ic_terminal_prompt,getString(R.string.term_termux_home),null,()->{sheet.dismiss();enterTermux();}));
        }
        ComponentName termux=TerminalHandoff.target(this);
        if(termux!=null)rows.add(ui.row(R.drawable.ic_browser_external,getString(R.string.term_termux_open),null,()->{
            sheet.dismiss();
            Intent open=TerminalHandoff.launchIntent(termux);
            try{if(open!=null)startActivity(open);}catch(RuntimeException unavailable){note(getString(R.string.term_unavailable));}
        }));
        for(int i=0;i<rows.size();i++){
            GroupedSurface.bind(rows.get(i),theme,GroupedSurface.position(i,rows.size()),false);
            ui.add(sheet.content,rows.get(i),3);
        }
        if(rows.isEmpty())sheet.content.addView(sheet.text(getString(R.string.term_no_actions),14,theme.muted));
        sheet.show();
    }
    private void copy(){
        ClipboardManager board=getSystemService(ClipboardManager.class);
        if(board!=null)board.setPrimaryClip(ClipData.newPlainText(getString(R.string.term_title),text.toString()));
    }
    @Override protected void onDestroy(){closed=true;if(shell!=null)shell.close();super.onDestroy();}
    private int dp(int value){return ui.dp(value);}
}
