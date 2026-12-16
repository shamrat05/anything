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
    private static final int CREATE_COPY=409;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private PdfTableClient reader;
    private TextView status;
    private LinearLayout review;
    private Button save;
    private String inputPath,expected;
    private int page;
    private boolean closed,picking,saving;
    private Snapshot ready;
    private Uri restoredDestination;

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
        LinearLayout top=new LinearLayout(this);top.addView(button(PdfWorkbookActivity.this.getString(R.string.pdf_workbook_back),v->finish()));
        TextView title=label(PdfWorkbookActivity.this.getString(R.string.pdf_workbook_pdf_to_excel),theme.ink,20);top.addView(title,new LinearLayout.LayoutParams(0,dp(54),1));
        content.addView(top);
        status=label(PdfWorkbookActivity.this.getString(R.string.pdf_workbook_reading_selectable_text_on_page, (page+1)),theme.muted,14);
        status.setPadding(dp(16),dp(6),dp(16),dp(12));status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        ScrollView vertical=new ScrollView(this);
        review=new LinearLayout(this);review.setOrientation(LinearLayout.VERTICAL);vertical.addView(review);
        content.addView(vertical,new LinearLayout.LayoutParams(-1,0,1));
        save=button(PdfWorkbookActivity.this.getString(R.string.pdf_workbook_save_xlsx_copy),v->pickDestination());save.setEnabled(false);
        content.addView(save,new LinearLayout.LayoutParams(-1,dp(56)));
        setContentView(content);
        if(state!=null){picking=state.getBoolean("pickerOpen");restoredDestination=state.getParcelable("pendingDestination");}
        if(android.os.Build.VERSION.SDK_INT<35){
            status.setText(R.string.ui_pdf_table_conversion_needs_android_15_or_newer_with_pdf);return;
        }
        if(inputPath==null||!inputPath.startsWith("/")||expected==null||page<0
                ||!inputPath.toLowerCase(Locale.ROOT).endsWith(".pdf")){
            status.setText(R.string.ui_open_a_local_pdf_in_anything_files_first);return;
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
                        if(data==null){status.setText(problem);return;}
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
                    if(restoredDestination!=null){
                        Uri output=restoredDestination;restoredDestination=null;picking=false;saveTo(output);
                    }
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
        save.setEnabled(!picking&&!saving);
    }
    private TextView cell(String value,boolean index,boolean header){
        TextView box=label(value,header||index?theme.muted:theme.ink,14);
        box.setGravity(android.view.Gravity.TOP);box.setPadding(dp(9),dp(8),dp(9),dp(8));
        box.setLayoutParams(new TableRow.LayoutParams(dp(index?46:142),-2));
        android.graphics.drawable.GradientDrawable border=AppSheet.shape(header||index?theme.chrome:theme.surface,0);
        border.setStroke(Math.max(1,dp(1)),theme.line);box.setBackground(border);
        return box;
    }
    private void pickDestination(){
        if(ready==null||picking||saving)return;
        String name=new File(inputPath).getName();
        String stem=name.substring(0,name.length()-4).replaceAll("[\\p{Cntrl}\\p{Cf}\\\\/:]","_");
        if(stem.length()>100)stem=stem.substring(0,100);
        String title=stem+" - page "+(page+1)+".xlsx";
        Intent base=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(PdfTableXlsx.MIME).putExtra(Intent.EXTRA_TITLE,title).putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        for(String picker:new String[]{"com.android.documentsui","com.google.android.documentsui"}){
            Intent choice=new Intent(base).setPackage(picker);
            ResolveInfo found=getPackageManager().resolveActivity(choice,PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
            if(found==null||found.activityInfo==null||!picker.equals(found.activityInfo.packageName)
                    ||!found.activityInfo.exported||(found.activityInfo.applicationInfo.flags
                    &(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))==0)continue;
            choice.setComponent(new ComponentName(picker,found.activityInfo.name));
            try{picking=true;save.setEnabled(false);startActivityForResult(choice,CREATE_COPY);return;}
            catch(RuntimeException unavailable){picking=false;save.setEnabled(true);}
        }
        status.setText(R.string.ui_android_s_local_document_picker_is_unavailable_nothing_was_exported);
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=CREATE_COPY||!picking)return;
        picking=false;
        Uri output=data==null?null:data.getData();
        if(result!=RESULT_OK||output==null){save.setEnabled(ready!=null);return;}
        if(ready==null){restoredDestination=output;return;}
        saveTo(output);
    }
    private void saveTo(Uri output){
        Snapshot selected=ready;
        saving=true;save.setEnabled(false);status.setText(R.string.ui_saving_the_workbook_copy);
        io.execute(()->{
            try{
                if(selected==null)throw new IOException("Review the table first.");
                try(ParcelFileDescriptor source=SafeFileAccess.openLocal(inputPath)){
                    if(!selected.identity.equals(RootFileProvider.identity(Os.fstat(source.getFileDescriptor()))))
                        throw new IOException("The PDF changed after review. No workbook was written.");
                }
                ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(getApplicationContext(),output);
                String name;
                try(Cursor rows=resolver.query(output,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                    if(rows==null||!rows.moveToFirst())throw new IOException("Android did not return a new filename.");
                    name=rows.getString(0);
                    if(name==null||!name.toLowerCase(Locale.ROOT).endsWith(".xlsx")||rows.moveToNext())
                        throw new IOException("Choose a new document with the .xlsx extension.");
                }
                try(ParcelFileDescriptor file=resolver.openFileDescriptor(output,"rw")){
                    if(file==null)throw new IOException("Android couldn't open the new workbook.");
                    TextEditorActivity.writeCopy(file,selected.workbook,selected.device,selected.inode);
                }
                runOnUiThread(()->{
                    if(closed)return;
                    saving=false;save.setEnabled(true);status.setText(getString(R.string.polish_workbook_saved,name));
                });
            }catch(Exception failure){error(failure,PdfWorkbookActivity.this.getString(R.string.pdf_workbook_ui_couldn_t_verify_the_saved_copy_the_source));}
        });
    }
    private void error(Throwable failure,String fallback){
        String value=failure instanceof IOException?FailureText.display(PdfWorkbookActivity.this, failure.getMessage()):null;
        runOnUiThread(()->{if(!closed){saving=false;status.setText(value==null?fallback:value);save.setEnabled(ready!=null&&!picking);}});
    }
    private TextView label(String text,int color,int size){TextView label=new TextView(this);label.setText(text);label.setTextColor(color);
        label.setGravity(android.view.Gravity.CENTER_VERTICAL);label.setTextSize(size);return label;}
    private Button button(String title,View.OnClickListener click){Button b=new Button(this,null,android.R.attr.borderlessButtonStyle);
        b.setText(title);b.setAllCaps(false);b.setTextColor(theme.accent);b.setOnClickListener(click);return b;}
    private int dp(float value){return Math.round(getResources().getDisplayMetrics().density*value);}
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putBoolean("pickerOpen",picking);state.putParcelable("pendingDestination",restoredDestination);
    }
    @Override protected void onDestroy(){
        closed=true;if(reader!=null)reader.close();
        if(saving)io.shutdown();else io.shutdownNow();
        super.onDestroy();
    }
}
