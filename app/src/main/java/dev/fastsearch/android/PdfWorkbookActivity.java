package dev.fastsearch.android;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.StructStat;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TableLayout;
import android.widget.TableRow;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A local PDF-page table becomes an editable workbook only after a visible review. */
public final class PdfWorkbookActivity extends Activity {
    static final String LABEL="Export page table to Excel";
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private PdfTableClient reader;
    private TextView status;
    private LinearLayout review;
    private LinearLayout saved;
    private ToolDock dock;
    private android.widget.ProgressBar working;
    private String inputPath,expected;
    private int page;
    private boolean closed,saving;
    private Snapshot ready;

    private static final class Snapshot {
        final PdfTableReconstruction.Table table;
        final byte[] workbook;
        final String identity;
        final long device,inode;
        final int pages;
        Snapshot(PdfTableReconstruction.Table table,byte[] workbook,String identity,StructStat source,int pages){
            this.table=table;this.workbook=workbook;this.identity=identity;device=source.st_dev;inode=source.st_ino;this.pages=pages;
        }
    }
    static Intent intent(Context context,String path,String identity,int page){
        return new Intent(context,PdfWorkbookActivity.class).putExtra("path",path).putExtra("identity",identity).putExtra("page",page);
    }
    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);
        inputPath=getIntent().getStringExtra("path");expected=getIntent().getStringExtra("identity");
        page=getIntent().getIntExtra("page",-1);
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);content.setBackgroundColor(theme.surface);
        content.setOnApplyWindowInsetsListener((view,insets)->{
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        ToolScreenStyle ui=new ToolScreenStyle(this,theme);
        ui.header(content,ui.back(this::finish),ui.title(getString(R.string.pdf_workbook_pdf_to_excel),20)).setBackground(null);
        saved=ui.column();ui.inset(saved,14,0);content.addView(saved);
        status=label(getString(R.string.pdf_workbook_reading_selectable_text_on_page,(page+1)),theme.muted,13);
        ui.inset(status,20,8);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        working=WaveBar.create(this);working.setIndeterminate(true);
        LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(-1,-2);line.setMargins(dp(20),0,dp(20),0);content.addView(working,line);
        ScrollView vertical=new ScrollView(this);
        review=new LinearLayout(this);review.setOrientation(LinearLayout.VERTICAL);ui.inset(review,14,8);vertical.addView(review);
        content.addView(vertical,new LinearLayout.LayoutParams(-1,0,1));
        dock=new ToolDock(this,theme);dock.setVisibility(View.GONE);content.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        setContentView(content);
        if(android.os.Build.VERSION.SDK_INT<35){
            status.setText(R.string.ui_pdf_table_conversion_needs_android_15_or_newer_with_pdf);working.setVisibility(View.GONE);return;
        }
        if(inputPath==null||!inputPath.startsWith("/")||expected==null||page<0
                ||!inputPath.toLowerCase(Locale.ROOT).endsWith(".pdf")){
            status.setText(R.string.ui_open_a_local_pdf_in_anything_files_first);working.setVisibility(View.GONE);return;
        }
        reader=new PdfTableClient(this);
        io.execute(()->{
            ParcelFileDescriptor input=null;
            try{
                input=SafeFileAccess.openLocal(inputPath);
                StructStat stat=Os.fstat(input.getFileDescriptor());
                if(stat.st_size<=0||stat.st_size>(20L<<20))throw new IOException("Choose a local PDF up to 20 MB.");
                String identity=RootFileProvider.identity(stat);
                if(!expected.equals(identity))throw new IOException("The PDF changed. Reopen the file to export it.");
                ParcelFileDescriptor handed=input;input=null;
                runOnUiThread(()->{
                    if(closed){try{handed.close();}catch(IOException ignored){}return;}
                    reader.read(handed,page,(data,problem)->{
                        if(closed)return;
                        if(data==null){working.setVisibility(View.GONE);status.setText(problem);return;}
                        finishReview(data,identity,stat);
                    });
                });
            }catch(Exception failure){error(failure,PdfWorkbookActivity.this.getString(R.string.pdf_workbook_ui_couldn_t_open_the_pdf_nothing_was_exported));}
            finally{if(input!=null)try{input.close();}catch(IOException ignored){}}
        });
    }

    private void finishReview(PdfTableIsolatedService.Result data,String identity,StructStat stat){
        io.execute(()->{
            try{
                PdfTableReconstruction.Table table=PdfTableReconstruction.reconstruct(data.page);
                Snapshot result=new Snapshot(table,PdfTableXlsx.write(table),identity,stat,data.pages);
                runOnUiThread(()->{
                    if(closed)return;
                    ready=result;draw(result.table,result.pages);
                });
            }catch(IOException failure){error(failure,PdfWorkbookActivity.this.getString(R.string.pdf_workbook_ui_couldn_t_verify_a_table_on_this_page));}
        });
    }

    private void draw(PdfTableReconstruction.Table table,int pages){
        review.removeAllViews();
        boolean aligned=table.evidence==PdfTableReconstruction.Evidence.ALIGNED_SELECTABLE_TEXT;
        status.setText(getString(pages>1?R.string.polish_workbook_review_page_only:R.string.polish_workbook_review,
                page+1,pages,table.rows.size(),table.columns,
                getString(aligned?R.string.polish_workbook_aligned:R.string.polish_workbook_ruled)));
        HorizontalScrollView side=new HorizontalScrollView(this);
        TableLayout grid=new TableLayout(this);side.addView(grid);
        TableRow headings=new TableRow(this);
        headings.addView(cell("#",true,false));
        for(int j=0;j<table.columns;j++)headings.addView(cell(String.valueOf((char)('A'+j)),false,true));
        grid.addView(headings);
        int r=0;
        for(java.util.List<String> row:table.rows){
            TableRow line=new TableRow(this);line.addView(cell(Integer.toString(++r),true,false));
            for(String value:row)line.addView(cell(value,false,false));
            grid.addView(line);
        }
        side.setContentDescription(PdfWorkbookActivity.this.getString(R.string.pdf_workbook_workbook_preview_swipe_horizontally_for_more_columns));
        review.addView(side,new LinearLayout.LayoutParams(-1,-2));
        side.setHorizontalScrollBarEnabled(false);side.setBackground(AppSheet.shape(theme.card,dp(22)));side.setClipToOutline(true);
        working.setVisibility(View.GONE);showDock();
    }
    private TextView cell(String value,boolean index,boolean header){
        TextView box=label(value,header||index?theme.muted:theme.ink,14);
        box.setGravity(android.view.Gravity.TOP);box.setPadding(dp(9),dp(8),dp(9),dp(8));
        box.setLayoutParams(new TableRow.LayoutParams(dp(index?46:142),-2));
        android.graphics.drawable.GradientDrawable border=AppSheet.shape(header||index?theme.container:theme.card,0);
        border.setStroke(Math.max(1,dp(1)),theme.line);box.setBackground(border);
        return box;
    }
    private void showDock(){
        java.util.List<ToolDock.Item> steps=new java.util.ArrayList<>();
        if(ready!=null)steps.add(new ToolDock.Item(R.drawable.ic_copy,getString(R.string.workbook_copy),this::copyTable));
        dock.show(ready==null||saving?null:new ToolDock.Item(R.drawable.ic_download,getString(R.string.wav_save),this::save),steps);
        dock.setVisibility(ready==null?View.GONE:View.VISIBLE);
    }
    /** Tab-separated, so that it lands in cells when pasted into a sheet. */
    private void copyTable(){
        if(ready==null)return;
        StringBuilder text=new StringBuilder();
        for(java.util.List<String> row:ready.table.rows){
            for(int i=0;i<row.size();i++)text.append(i==0?"":"\t").append(row.get(i).replace('\t',' ').replace('\n',' '));
            text.append("\n");
        }
        getSystemService(android.content.ClipboardManager.class).setPrimaryClip(android.content.ClipData.newPlainText("table",text));
        status.setText(R.string.device_copied);
    }
    private void save(){
        if(ready==null||saving)return;
        if(!ToolOutput.available(this)){status.setText(R.string.zip_need_access);return;}
        Snapshot selected=ready;
        saving=true;showDock();working.setVisibility(View.VISIBLE);status.setText(R.string.ui_saving_the_workbook_copy);
        io.execute(()->{
            try{
                try(ParcelFileDescriptor source=SafeFileAccess.openLocal(inputPath)){
                    if(!selected.identity.equals(RootFileProvider.identity(Os.fstat(source.getFileDescriptor()))))
                        throw new IOException("The PDF changed after review. No workbook was written.");
                }
                File made=ToolOutput.save(getApplicationContext(),ToolOutput.base(new File(inputPath).getName())+" - page "+(page+1),".xlsx",output->output.write(selected.workbook));
                runOnUiThread(()->{
                    if(closed)return;
                    saving=false;working.setVisibility(View.GONE);showDock();status.setText("");
                    saved.removeAllViews();saved.addView(ToolOutput.card(this,theme,made));TouchFeedback.play(saved,TouchFeedback.Cue.DONE);
                });
            }catch(Exception failure){error(failure,getString(R.string.pdf_workbook_ui_couldn_t_verify_the_saved_copy_the_source));}
        });
    }
    private void error(Throwable failure,String fallback){
        String value=failure instanceof IOException?FailureText.display(PdfWorkbookActivity.this, failure.getMessage()):null;
        runOnUiThread(()->{if(!closed){saving=false;working.setVisibility(View.GONE);status.setText(value==null?fallback:value);showDock();}});
    }
    private TextView label(String text,int color,int size){TextView label=new TextView(this);label.setText(text);label.setTextColor(color);
        label.setGravity(android.view.Gravity.CENTER_VERTICAL);label.setTextSize(size);return label;}
    private int dp(float value){return Math.round(getResources().getDisplayMetrics().density*value);}
    @Override protected void onDestroy(){
        closed=true;if(reader!=null)reader.close();
        if(saving)io.shutdown();else io.shutdownNow();
        super.onDestroy();
    }
}
