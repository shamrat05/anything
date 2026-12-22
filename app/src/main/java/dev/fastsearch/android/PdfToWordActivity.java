package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class PdfToWordActivity extends Activity {
    private static final int OPEN=61,SAVE=62,PICK_PDF=63,PICK_PHOTOS=64;
    private static final int MOST_PICTURES=100;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private PdfTextClient client;
    private final Handler main=new Handler(Looper.getMainLooper());
    private OcrCancellation recognition;
    private Runnable ocrTimeout;
    private boolean timedOut,ocrDraft;
    private VerifiedCopy verified;
    private PdfTextDocx.Draft lastSavedDraft,writingDraft;
    private boolean[] lastSavedHeadings,writingHeadings;
    private AlertDialog discardDialog;
    private android.window.OnBackInvokedCallback backCallback;
    private UiTheme theme;
    private ToolScreenStyle ui;
    private LinearLayout feedback,previewPanel,empty,reviewControls;
    private ProgressBar loading;
    private TextView emptyTitle,emptyText;
    private TextView status,pageLabel,preview;
    private android.widget.ImageButton previous,next;
    private ToolDock dock;
    private LinearLayout results;
    private ScrollView scroll;
    private PdfTextDocx.Draft draft,originalDraft;
    private boolean[] headings;
    private byte[] pending;
    private boolean busy,closed;
    private int page,sourcePages;
    private PdfInput source;
    private String sourceName,startFolder;
    private TextView previewFile;
    private interface PdfInput { ParcelFileDescriptor open() throws Exception; }
    private static final class VerifiedCopy {
        final Uri uri;final String name;final long bytes;final byte[] fingerprint;
        VerifiedCopy(Uri uri,String name,byte[] data)throws Exception{
            this.uri=uri;this.name=name;bytes=data.length;fingerprint=java.security.MessageDigest.getInstance("SHA-256").digest(data);
        }
    }
    private static boolean scannedTextAvailable(){return PdfOcrRaster.supported()&&OfflineOcr.unavailable()==null;}
    static boolean available(){return PdfNativeText.available()||scannedTextAvailable();}
    private String sourceIdentity;
    private PdfWordRange range;
    private AlertDialog pageDialog,editDialog;

    /** Internal file-menu target. Returns null unless the menu holds a bound shared-storage PDF. */
    static Intent fromFile(Context context,String path,String expectedIdentity){
        return ToolContextFile.intent(context,PdfToWordActivity.class,path,expectedIdentity,ToolInputPicker.Profile.PDF);
    }

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);theme.bars(this);client=new PdfTextClient(this);
        ui=new ToolScreenStyle(this,theme);
        LinearLayout root=column();root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,window)->{
            v.setPadding(window.getSystemWindowInsetLeft(),window.getSystemWindowInsetTop(),
                    window.getSystemWindowInsetRight(),window.getSystemWindowInsetBottom());
            return window.consumeSystemWindowInsets();
        });
        LinearLayout header=ui.header(root,ui.back(this::closeTool),ui.title("PDF",20));
        header.addView(ui.icon(R.drawable.ic_more,getString(R.string.pdf_to_word_pdf_options),this::conversionInfo),new LinearLayout.LayoutParams(dp(48),dp(48)));
        scroll=new ScrollView(this);scroll.setFillViewport(true);
        LinearLayout content=column();ui.inset(content,16,12);scroll.addView(content);
        emptyTitle=ui.title("",20);emptyText=ui.text("",14,theme.muted);
        empty=ui.hero(R.drawable.ic_type_word,emptyTitle,emptyText);ui.add(content,empty,0);
        recent=column();ui.add(content,recent,0);
        reviewControls=column();
        previewFile=ui.text("",13,theme.muted);previewFile.setMaxLines(2);
        previewFile.setEllipsize(android.text.TextUtils.TruncateAt.END);ui.add(reviewControls,previewFile,0);
        LinearLayout nav=ui.row();
        previous=ui.icon(R.drawable.ic_back,getString(R.string.pdf_to_word_previous),()->{if(page>0){page--;showPage(true);}});
        next=ui.icon(R.drawable.ic_chevron_right,getString(R.string.pdf_to_word_next),()->{if(draft!=null&&page+1<draft.pages.size()){page++;showPage(true);}});
        pageLabel=ui.title("",14);pageLabel.setGravity(android.view.Gravity.CENTER);
        nav.addView(previous,new LinearLayout.LayoutParams(dp(48),dp(48)));nav.addView(pageLabel,new LinearLayout.LayoutParams(0,-2,1));
        nav.addView(next,new LinearLayout.LayoutParams(dp(48),dp(48)));ui.add(reviewControls,nav,0);
        ui.add(content,reviewControls,0);
        results=column();ui.add(content,results,0);
        previewPanel=column();previewPanel.setBackground(ui.panel());ui.inset(previewPanel,14,12);
        preview=ui.text("",16,theme.ink);preview.setTextIsSelectable(true);
        preview.setLineSpacing(dp(3),1.05f);
        ui.add(previewPanel,preview,0);ui.add(content,previewPanel,8);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        feedback=ui.row();ui.inset(feedback,20,6);loading=ui.spinner();
        LinearLayout.LayoutParams indicator=new LinearLayout.LayoutParams(dp(20),dp(20));indicator.setMarginEnd(dp(10));feedback.addView(loading,indicator);
        status=ui.text("",13,theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status,new LinearLayout.LayoutParams(0,-2,1));root.addView(feedback);
        dock=new ToolDock(this,theme);root.addView(dock,new LinearLayout.LayoutParams(-1,-2));
        setContentView(root);
        working(false,"");
        showPage(true);
        ToolContextFile incoming=ToolContextFile.take(getIntent());
        if(incoming!=null&&available())offerIncoming(incoming);
        else if(available()){
            findRecent();
            if(state==null&&getIntent().getBooleanExtra("photos",false))pickPhotos();
        }
    }
    private LinearLayout recent;
    /** The PDFs saved last are usually the ones to convert, so they are one tap away. */
    private void findRecent(){
        worker.execute(()->{
            List<String[]> found=new ArrayList<>();
            String[] fields={android.provider.MediaStore.Files.FileColumns.DATA,android.provider.MediaStore.Files.FileColumns.SIZE};
            try(android.database.Cursor files=getContentResolver().query(android.provider.MediaStore.Files.getContentUri("external"),fields,
                    "mime_type=?",new String[]{"application/pdf"},"date_modified DESC")){
                while(files!=null&&found.size()<8&&files.moveToNext()){
                    java.io.File file=new java.io.File(files.getString(0));
                    if(file.canRead()&&file.length()>0)found.add(new String[]{file.getPath(),
                            MainActivity.size(file.length())+" · "+MainActivity.ago(this,file.lastModified())});
                }
            }catch(RuntimeException unavailable){return;}
            runOnUiThread(()->{
                if(closed||found.isEmpty())return;
                TextView label=ui.title(getString(R.string.pdf_recent),14);label.setTextColor(theme.muted);ui.inset(label,6,6);ui.add(recent,label,0);
                for(String[] file:found)ui.add(recent,ui.row(R.drawable.ic_type_pdf,new java.io.File(file[0]).getName(),file[1],()->{if(!busy)openRecent(file[0]);}),6);
            });
        });
    }
    private void openRecent(String path){
        try{
            Intent file=fromFile(this,path,RootFileProvider.identity(android.system.Os.stat(path)));
            ToolContextFile chosen=ToolContextFile.take(file);
            if(chosen!=null){offerIncoming(chosen);return;}
        }catch(android.system.ErrnoException moved){/* The message below covers a file that is gone. */}
        working(false,getString(R.string.pdf_to_word_ui_this_pdf_can_t_be_opened_here_choose));
    }

    private void offerIncoming(ToolContextFile incoming){
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_checking_the_selected_pdf));
        worker.execute(()->{
            try{
                ToolInputPicker.Selection file=incoming.capture(getApplicationContext(),ToolInputPicker.Profile.PDF);
                runOnUiThread(()->{
                    if(closed)return;
                    startFolder=new java.io.File(file.path).getParent();
                    inspectSource(file::open,file.name,true);
                });
            }catch(Exception rejected){
                String message=error(rejected,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_this_pdf_can_t_be_opened_here_choose));
                runOnUiThread(()->{if(!closed)working(false,message);});
            }
        });
    }

    private void conversionInfo(){
        AppSheet sheet=new AppSheet(this,PdfToWordActivity.this.getString(R.string.pdf_to_word_pdf_options));
        if(!busy&&available())ui.add(sheet.content,button(PdfToWordActivity.this.getString(R.string.pdf_to_word_choose_from_android_files),()->{
            sheet.dismiss();replaceSource(()->open(OPEN));
        }),0);
        ui.add(sheet.content,ui.text(PdfToWordActivity.this.getString(R.string.pdf_to_word_creates_an_editable_word_copy_without_changing_the),15,theme.ink),0);
        ui.add(sheet.content,ui.text(PdfToWordActivity.this.getString(R.string.pdf_to_word_check_reading_order_in_columns_and_forms_edit),14,theme.muted),8);
        if(scannedTextAvailable())
            ui.add(sheet.content,ui.text(PdfToWordActivity.this.getString(R.string.pdf_to_word_offline_scan_recognition_supports_english_or_bengali_and),14,theme.muted),8);
        else if(!PdfOcrRaster.supported())
            ui.add(sheet.content,ui.text(PdfOcrRaster.UNSUPPORTED,14,theme.muted),8);
        sheet.action(PdfToWordActivity.this.getString(R.string.pdf_to_word_done),true,false,null);sheet.show();
    }
    private void browsePdf(){
        if(busy||!available())return;
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_choose_a_pdf_in_anything));
        try{startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.PDF,1,startFolder,
                !ToolOutput.available(this)&&PdfWordFiles.picker(this,false)!=null),PICK_PDF);}
        catch(RuntimeException failed){working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_couldn_t_open_anything_s_file_picker_try));}
    }
    private void open(int request){
        Intent picker=PdfWordFiles.picker(this,request==SAVE);
        if(picker!=null&&request==SAVE&&range!=null)picker.putExtra(Intent.EXTRA_TITLE,range.copyTitle(sourceName));
        if(picker==null){clearPendingSave();working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_no_trusted_local_files_picker_is_available));return;}
        working(true,request==SAVE?PdfToWordActivity.this.getString(R.string.pdf_to_word_choose_where_to_save_the_new_docx):PdfToWordActivity.this.getString(R.string.pdf_to_word_choose_a_pdf_from_local_files));
        try{startActivityForResult(picker,request);}
        catch(RuntimeException failed){clearPendingSave();working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_android_could_not_open_local_files));}
    }

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==PICK_PDF){
            if(ToolInputPicker.requestedAndroidFiles(outcome,result)){open(OPEN);return;}
            if(outcome!=RESULT_OK||result==null){working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_no_pdf_was_selected));return;}
            try{
                List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,ToolInputPicker.Profile.PDF,1);
                if(files==null||files.size()!=1)throw new IOException("Choose one PDF.");
                ToolInputPicker.Selection selected=files.get(0);
                startFolder=new java.io.File(selected.path).getParent();
                inspectSource(selected::open,selected.name,true);
            }catch(IOException badSelection){working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_that_selection_could_not_be_verified_choose_the));}
            return;
        }
        if(request==PICK_PHOTOS){
            if(outcome!=RESULT_OK||result==null)return;
            try{
                List<ToolInputPicker.Selection> photos=ToolInputPicker.readResult(result,ToolInputPicker.Profile.SCAN_IMAGES,
                        ToolInputPicker.maxSelection(ToolInputPicker.Profile.SCAN_IMAGES));
                if(!photos.isEmpty())photosToPdf(photos);
            }catch(IOException badSelection){working(false,getString(R.string.pdf_save_failed));}
            return;
        }
        if(request!=OPEN&&request!=SAVE)return;
        Uri selected=result==null?null:result.getData();
        if(outcome!=RESULT_OK||selected==null){
            clearPendingSave();working(false,request==SAVE?PdfToWordActivity.this.getString(R.string.pdf_to_word_no_word_copy_was_saved):PdfToWordActivity.this.getString(R.string.pdf_to_word_no_pdf_was_selected));return;
        }
        if(request==OPEN)inspectSource(()->PdfWordFiles.openInput(getApplicationContext(),selected),null,true);
        else{
            byte[] data=pending;PdfTextDocx.Draft transfer=writingDraft;boolean[] choices=writingHeadings;clearPendingSave();
            if(data==null){working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_the_word_draft_expired_no_data_was_written));return;}
            working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_saving_and_verifying_the_word_copy));
            worker.execute(()->{
                String message;VerifiedCopy completed=null;
                try{
                    String name=PdfWordFiles.publish(getApplicationContext(),selected,data);
                    completed=new VerifiedCopy(selected,name,data);
                    message=getString(R.string.pdf_word_saved,name);
                }catch(Exception failure){message=error(failure,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_word_copy_could_not_be_saved_check));}
                String feedback=message;VerifiedCopy output=completed;
                runOnUiThread(()->{
                    if(closed)return;
                    if(output!=null){verified=output;lastSavedDraft=transfer;lastSavedHeadings=choices;}
                    working(false,feedback);
                    if(output!=null)ui.add(results,ui.row(R.drawable.ic_check,output.name,null,this::openVerifiedCopy),6);
                });
            });
        }
    }

    private void inspectSource(PdfInput selected,String label,boolean showRange){
        if(!available()){working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_text_conversion_is_unavailable_on_this_device));return;}
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_checking_the_local_pdf_page_count));
        worker.execute(()->{
            ParcelFileDescriptor input=null;
            try{
                input=selected.open();
                String identity=RootFileProvider.identity(android.system.Os.fstat(input.getFileDescriptor()));
                ParcelFileDescriptor ready=input;input=null;
                runOnUiThread(()->{
                    if(closed){PdfWordFiles.close(ready);return;}
                    client.inspect(ready,!PdfNativeText.available(),(total,problem)->{
                        if(closed)return;
                        if(problem!=null){working(false,problem);return;}
                        source=selected;sourceName=label;sourceIdentity=identity;sourcePages=total;
                        results.removeAllViews();range=null;draft=null;originalDraft=null;headings=null;ocrDraft=false;verified=null;lastSavedDraft=null;lastSavedHeadings=null;showPage(true);
                        working(false,getResources().getQuantityString(R.plurals.pdf_to_word_pdf_has_choose_the_pages_to_convert, total, total));
                        if(!showRange||!PdfNativeText.available())return;
                        // Asking for pages is only worth a step when the document is too long to take whole.
                        if(total>PdfSelectableText.MAX_PAGES){chooseRange();return;}
                        try{extract(PdfWordRange.parse(total==1?"1":"1-"+total,total));}
                        catch(IOException impossible){chooseRange();}
                    });
                });
            }catch(Exception failure){
                String message=error(failure,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_selected_pdf_could_not_be_opened));
                runOnUiThread(()->{if(!closed)working(false,message);});
            }finally{PdfWordFiles.close(input);}
        });
    }
    private void chooseRange(){chooseRange(false);}
    private void chooseRange(boolean ocr){
        if(busy||source==null||sourcePages<1||pageDialog!=null
                ||(ocr?!scannedTextAvailable():!PdfNativeText.available()))return;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(6),dp(20),dp(10));
        TextView info=text(getResources().getQuantityString(R.plurals.pdf_to_word_this_pdf_has_enter_one_page_or_a, sourcePages, sourcePages, (ocr?PdfOcrPlan.MAX_PAGES:PdfSelectableText.MAX_PAGES)),14,theme.ink);
        fields.addView(info);
        if(hasUnsavedCorrections())
            fields.addView(text(PdfToWordActivity.this.getString(R.string.pdf_to_word_a_successful_new_draft_will_replace_your_unsaved),13,theme.muted));
        EditText input=new EditText(this);input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        input.setHint(PdfToWordActivity.this.getString(R.string.pdf_to_word_page_or_range));input.setContentDescription(PdfToWordActivity.this.getString(R.string.pdf_to_word_page_or_range));
        input.setText(range!=null&&(!ocr||range.count()<=PdfOcrPlan.MAX_PAGES)?range.inputLabel()
                :!ocr&&sourcePages<=PdfSelectableText.MAX_PAGES&&sourcePages>1?"1-"+sourcePages:"1");
        input.selectAll();fields.addView(input);
        OfflineOcr.Language[] languages=OfflineOcr.Language.values();
        android.widget.Spinner language=new android.widget.Spinner(this);
        if(ocr){
            String[] labels=new String[languages.length];
            for(int i=0;i<labels.length;i++)labels[i]=languages[i].label;
            android.widget.ArrayAdapter<String> adapter=new android.widget.ArrayAdapter<>(this,android.R.layout.simple_spinner_item,labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            language.setAdapter(adapter);language.setMinimumHeight(dp(48));language.setContentDescription(PdfToWordActivity.this.getString(R.string.pdf_to_word_recognition_language));
            fields.addView(text(PdfToWordActivity.this.getString(R.string.pdf_to_word_recognition_language),14,theme.ink));fields.addView(language);
            fields.addView(text(PdfToWordActivity.this.getString(R.string.pdf_to_word_runs_on_this_device_review_text_for_mistakes),13,theme.muted));
        }
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(ocr?PdfToWordActivity.this.getString(R.string.pdf_to_word_recognize_scanned_text):PdfToWordActivity.this.getString(R.string.pdf_to_word_choose_pdf_pages)).setView(fields)
                .setNegativeButton(PdfToWordActivity.this.getString(R.string.pdf_to_word_cancel),null).setPositiveButton(ocr?PdfToWordActivity.this.getString(R.string.pdf_to_word_recognize_pages):PdfToWordActivity.this.getString(R.string.pdf_to_word_review_pages),null).create();
        pageDialog=dialog;
        dialog.setOnDismissListener(d->{if(pageDialog==dialog)pageDialog=null;});
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            PdfWordRange chosen;
            try{chosen=PdfWordRange.parse(input.getText().toString(),sourcePages);if(ocr)PdfOcrPlan.checkRange(chosen);}
            catch(IOException rejected){input.setError(FailureText.display(PdfToWordActivity.this, rejected.getMessage()));input.requestFocus();return;}
            dialog.dismiss();
            if(ocr)recognize(chosen,languages[Math.max(0,language.getSelectedItemPosition())]);
            else extract(chosen);
        });
    }
    private void recognize(PdfWordRange selected,OfflineOcr.Language language){
        if(!scannedTextAvailable()){
            working(false,PdfOcrRaster.supported()?PdfToWordActivity.this.getString(R.string.pdf_to_word_offline_scan_recognition_is_unavailable_on_this_device):PdfOcrRaster.UNSUPPORTED);
            return;
        }
        final PdfInput current=source;final String identity=sourceIdentity;
        OcrCancellation job=new OcrCancellation();
        recognition=job;timedOut=false;
        long deadline=SystemClock.elapsedRealtime()+PdfOcrPlan.TIME_MILLIS;
        ocrTimeout=()->cancelOcr(true);main.postDelayed(ocrTimeout,PdfOcrPlan.TIME_MILLIS);
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_preparing_on_device_text_recognition));
        worker.execute(()->{
            PdfTextDocx.Draft converted=null;String problem=null;
            try{
                if(job.begin()){
                    OfflineOcr.Session engine=OfflineOcr.load(getApplicationContext());
                    try{
                        List<String> texts=new ArrayList<>();
                        int chars=0;
                        for(int at=selected.first;at<=selected.last;at++){
                            verifyOcrTime(deadline);
                            final int pageNumber=at;
                            main.post(()->{
                                if(!closed&&recognition==job&&!job.canceled())
                                    working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_recognizing_page_of_this_pdf, pageNumber));
                            });
                            Bitmap raster=renderOcrPage(job,current,identity,at,selected.total,deadline);
                            try{
                                verifyOcrTime(deadline);
                                String text=OfflineOcr.bounded(engine.read(raster,language));
                                verifyOcrTime(deadline);
                                if(text.length()>PdfOcrPlan.MAX_PAGE_CHARS||text.length()>PdfOcrPlan.MAX_CHARS-chars)
                                    throw new IOException("The recognized text limit was reached. Select fewer or less dense pages.");
                                chars+=text.length();texts.add(text);
                            }finally{raster.recycle();}
                        }
                        try(ParcelFileDescriptor reopened=current.open()){verifySource(reopened,identity);}
                        converted=PdfOcrPlan.draft(selected,texts);verifyOcrTime(deadline);
                    }finally{engine.close();}
                }
            }catch(Exception failure){problem=error(failure,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_couldn_t_recognize_this_scan_try_a_smaller));}
            catch(OutOfMemoryError exhausted){problem=PdfToWordActivity.this.getString(R.string.pdf_word_not_enough_memory_for_text_recognition_try_a_smaller);}
            catch(LinkageError unavailable){problem=PdfToWordActivity.this.getString(R.string.pdf_word_the_offline_text_engine_could_not_finish_on_this);}
            finally{job.end();Thread.interrupted();}
            final PdfTextDocx.Draft proposal=converted;final String failure=problem;
            main.post(()->{
                if(closed||recognition!=job)return;
                main.removeCallbacks(ocrTimeout);ocrTimeout=null;recognition=null;
                if(job.canceled()){
                    working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_the_pdf_and_any_existing_draft_are_unchanged, (timedOut?PdfToWordActivity.this.getString(R.string.pdf_word_text_recognition_timed_out):PdfToWordActivity.this.getString(R.string.pdf_word_text_recognition_canceled))));return;
                }
                if(failure!=null||proposal==null){
                    working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_the_pdf_and_any_existing_draft_are_unchanged, (failure==null?PdfToWordActivity.this.getString(R.string.pdf_word_no_text_recognition_result_was_produced):failure)));return;
                }
                range=selected;draft=proposal;originalDraft=proposal;headings=new boolean[proposal.pages.size()];page=0;ocrDraft=true;
                working(false,proposal.blank==0?PdfToWordActivity.this.getString(R.string.pdf_to_word_review_the_recognized_text_before_saving_ocr_can)
                        :getResources().getQuantityString(R.plurals.pdf_to_word_selected_no_readable_text_review_before_saving, proposal.blank, proposal.blank));
                showPage(true);
            });
        });
    }
    private static void verifyOcrTime(long deadline)throws IOException{
        ScanDocuments.checkInterrupted();
        if(SystemClock.elapsedRealtime()>=deadline)throw new IOException("Text recognition timed out. Try fewer pages.");
    }
    private Bitmap renderOcrPage(OcrCancellation job,PdfInput current,String identity,int pageNumber,int total,long deadline)throws Exception{
        try(ParcelFileDescriptor output=PdfOcrRaster.anonymous(getCacheDir())){
            ParcelFileDescriptor input=current.open(),sink=null;
            try{verifySource(input,identity);sink=ParcelFileDescriptor.dup(output.getFileDescriptor());}
            catch(Exception denied){PdfWordFiles.close(input);PdfWordFiles.close(sink);throw denied;}
            final ParcelFileDescriptor renderInput=input,renderOutput=sink;
            CountDownLatch replied=new CountDownLatch(1);
            AtomicReference<int[]> size=new AtomicReference<>();
            AtomicReference<String> issue=new AtomicReference<>();
            main.post(()->{
                if(closed||recognition!=job||job.canceled()){
                    PdfWordFiles.close(renderInput);PdfWordFiles.close(renderOutput);replied.countDown();return;
                }
                client.render(renderInput,renderOutput,pageNumber,total,(dimensions,problem)->{
                    size.set(dimensions);issue.set(problem);replied.countDown();
                });
            });
            long remaining=Math.max(1,deadline-SystemClock.elapsedRealtime());
            if(!replied.await(remaining,TimeUnit.MILLISECONDS))throw new IOException("Text recognition timed out. Try fewer pages.");
            verifyOcrTime(deadline);
            int[] dimensions=size.get();
            if(dimensions==null)throw new IOException(issue.get()==null?"The selected PDF page could not be rendered.":issue.get());
            return PdfOcrRaster.load(output,dimensions[0],dimensions[1]);
        }
    }
    private void cancelOcr(boolean timeout){
        OcrCancellation job=recognition;
        if(job==null||job.canceled())return;
        timedOut=timeout;job.cancel();client.close();
        working(true,timeout?PdfToWordActivity.this.getString(R.string.pdf_to_word_text_recognition_timed_out_waiting_for_the_current)
                :PdfToWordActivity.this.getString(R.string.pdf_to_word_canceling_text_recognition_waiting_for_the_current_page));
    }
    private void extract(PdfWordRange selected){
        final PdfInput current=source;final String identity=sourceIdentity;
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_reading_selectable_text_from, rangeDescription(selected)));
        worker.execute(()->{
            ParcelFileDescriptor input=null;
            try{
                input=current.open();
                verifySource(input,identity);
                ParcelFileDescriptor ready=input;input=null;
                runOnUiThread(()->{
                    if(closed){PdfWordFiles.close(ready);return;}
                    client.extract(ready,selected,(pages,problem)->extracted(selected,pages,problem,current,identity));
                });
            }catch(Exception failure){
                String message=error(failure,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_selected_pdf_could_not_be_reopened_choose));
                runOnUiThread(()->{if(!closed)working(false,message);});
            }finally{PdfWordFiles.close(input);}
        });
    }
    private static void verifySource(ParcelFileDescriptor input,String identity)throws Exception{
        if(!identity.equals(RootFileProvider.identity(android.system.Os.fstat(input.getFileDescriptor()))))
            throw new IOException("The source PDF changed. Choose it again before converting.");
    }
    private void extracted(PdfWordRange selected,List<PdfSelectableText.Page> pages,String problem,PdfInput current,String identity){
        if(closed)return;
        if(problem!=null){working(false,problem);return;}
        worker.execute(()->{
            try{
                try(ParcelFileDescriptor reopened=current.open()){verifySource(reopened,identity);}
                PdfTextDocx.Draft converted=PdfTextDocx.reflow(pages);
                runOnUiThread(()->{
                    if(closed)return;
                    range=selected;draft=converted;originalDraft=converted;headings=new boolean[draft.pages.size()];page=0;ocrDraft=false;
                    working(false,draft.blank==0?PdfToWordActivity.this.getString(R.string.pdf_to_word_review_before_saving, rangeDescription(selected))
                            :PdfToWordActivity.this.getResources().getQuantityString(R.plurals.pdf_to_word_selected_no_selectable_text_and_will_be_blank, draft.blank, draft.blank));
                    showPage(true);
                });
            }catch(Exception problemWhileReading){
                String message=error(problemWhileReading,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_source_pdf_is_no_longer_available_choose));
                if(message!=null&&message.startsWith("No selectable text"))
                    message=getString(OfflineOcr.unavailable()==null?R.string.pdf_word_no_text:R.string.pdf_word_no_ocr,rangeDescription(selected));
                final String notice=message;
                runOnUiThread(()->{if(!closed)working(false,notice);});
            }
        });
    }
    private static String rangeDescription(PdfWordRange range){
        return (range.count()==1?"page ":"pages ")+range.inputLabel();
    }
    private void editPage(){
        if(busy||draft==null||originalDraft==null||editDialog!=null)return;
        final int at=page;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(8),dp(20),dp(8));
        fields.addView(text(PdfToWordActivity.this.getString(R.string.pdf_to_word_rearrange_or_correct_this_page_for_the_word),14,theme.muted));
        EditText input=new EditText(this);input.setMinLines(3);input.setMaxLines(9);
        input.setGravity(android.view.Gravity.TOP|android.view.Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PdfSelectableText.MAX_CHARS+1)});
        input.setContentDescription(PdfToWordActivity.this.getString(R.string.pdf_to_word_word_page_text));
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                |android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setText(PdfTextDocx.pageText(draft,at));input.setSelection(0);fields.addView(input);
        AlertDialog.Builder builder=new AlertDialog.Builder(this)
                .setTitle(PdfToWordActivity.this.getString(R.string.pdf_to_word_edit_text_for_pdf_page, (range.first+at))).setView(fields)
                .setNegativeButton(PdfToWordActivity.this.getString(R.string.pdf_to_word_cancel),null).setPositiveButton(PdfToWordActivity.this.getString(R.string.pdf_to_word_apply_to_draft),null);
        if(draft.pages.get(at)!=originalDraft.pages.get(at))builder.setNeutralButton(PdfToWordActivity.this.getString(R.string.pdf_to_word_restore_extracted),null);
        AlertDialog dialog=builder.create();editDialog=dialog;
        dialog.setOnDismissListener(d->{if(editDialog==dialog)editDialog=null;});
        dialog.show();input.requestFocus();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                draft=PdfTextDocx.replacePageText(draft,at,input.getText().toString());
                dialog.dismiss();showPage(true);working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_page_text_updated_in_the_word_draft));
            }catch(IOException limit){input.setError(FailureText.display(PdfToWordActivity.this, limit.getMessage()));}
        });
        Button restore=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if(restore!=null)restore.setOnClickListener(v->{
            try{
                draft=PdfTextDocx.restorePage(draft,originalDraft,at);
                dialog.dismiss();showPage(true);working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_restored_text_extracted_from_the_pdf));
            }catch(IOException limit){input.setError(FailureText.display(PdfToWordActivity.this, limit.getMessage()));}
        });
    }
    static Intent fromPhotos(android.content.Context context){return new Intent(context,PdfToWordActivity.class).putExtra("photos",true);}
    private ToolDock.Item step(int icon,int label,Runnable action){
        return new ToolDock.Item(icon,getString(label),()->{if(!busy)action.run();});
    }
    private String title(){return sourceName==null?"PDF":ToolOutput.base(sourceName);}
    private void addResult(java.io.File file){ui.add(results,ToolOutput.card(this,theme,file),6);scroll.post(()->scroll.smoothScrollTo(0,0));}
    private interface Output {java.io.File make()throws Exception;}
    /** Everything that ends in a new file: busy while it is made, then a card that opens it. */
    private void produce(Output output,Runnable after){
        if(!ToolOutput.available(this)){working(false,getString(R.string.pdf_needs_access));return;}
        working(true,getString(R.string.pdf_saving));
        worker.execute(()->{
            java.io.File made=null;String problem=null;
            try{made=output.make();}
            catch(Exception | OutOfMemoryError failure){problem=failure instanceof Exception?error((Exception)failure,getString(R.string.pdf_save_failed)):getString(R.string.pdf_save_failed);}
            java.io.File file=made;String notice=problem;
            runOnUiThread(()->{
                if(closed)return;
                working(false,notice==null?"":notice);
                if(file==null)return;
                if(after!=null)after.run();
                TouchFeedback.play(dock,TouchFeedback.Cue.DONE);addResult(file);
            });
        });
    }
    private void saveText(){
        PdfTextDocx.Draft words=draft;
        produce(()->ToolOutput.save(this,title(),".txt",output->{
            for(int at=0;at<words.pages.size();at++){
                if(at>0)output.write("\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                output.write(PdfTextDocx.pageText(words,at).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        }),null);
    }
    /** The chosen pages as pictures, sharp enough to read when zoomed. */
    private void savePictures(){
        PdfInput from=source;String identity=sourceIdentity;
        int first=range==null?1:range.first,last=Math.min(range==null?sourcePages:range.last,first+MOST_PICTURES-1);
        produce(()->{
            try(ParcelFileDescriptor input=from.open()){
                verifySource(input,identity);
                java.io.File folder=null;
                try(android.graphics.pdf.PdfRenderer pages=new android.graphics.pdf.PdfRenderer(input)){
                    folder=ToolOutput.newFolder(title());
                    for(int at=first;at<=last;at++){
                        if(closed)throw new IOException("Stopped");
                        try(android.graphics.pdf.PdfRenderer.Page page=pages.openPage(at-1)){
                            float scale=Math.min(3f,2000f/Math.max(1,Math.max(page.getWidth(),page.getHeight())));
                            android.graphics.Bitmap picture=android.graphics.Bitmap.createBitmap(Math.max(1,Math.round(page.getWidth()*scale)),
                                    Math.max(1,Math.round(page.getHeight()*scale)),android.graphics.Bitmap.Config.ARGB_8888);
                            picture.eraseColor(android.graphics.Color.WHITE);
                            page.render(picture,null,null,android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                            java.io.File file=new java.io.File(folder,String.format(java.util.Locale.ROOT,"page-%03d.png",at));
                            try(java.io.OutputStream output=java.nio.file.Files.newOutputStream(file.toPath())){
                                if(!picture.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output))throw new IOException(getString(R.string.pdf_save_failed));
                            }finally{picture.recycle();}
                            android.media.MediaScannerConnection.scanFile(getApplicationContext(),new String[]{file.getPath()},null,null);
                        }
                    }
                }
                return folder;
            }
        },null);
    }
    private void pickPhotos(){
        try{startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.SCAN_IMAGES,ToolInputPicker.maxSelection(ToolInputPicker.Profile.SCAN_IMAGES),startFolder),PICK_PHOTOS);}
        catch(RuntimeException failed){working(false,getString(R.string.pdf_to_word_couldn_t_open_anything_s_file_picker_try));}
    }
    private static android.graphics.Bitmap photo(String path)throws IOException{
        if(android.os.Build.VERSION.SDK_INT>=28)return android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(new java.io.File(path)),(decoder,info,source)->{
            decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
            int side=Math.max(info.getSize().getWidth(),info.getSize().getHeight());
            if(side>2000)decoder.setTargetSize(Math.max(1,info.getSize().getWidth()*2000/side),Math.max(1,info.getSize().getHeight()*2000/side));
        });
        android.graphics.BitmapFactory.Options size=new android.graphics.BitmapFactory.Options();
        size.inJustDecodeBounds=true;android.graphics.BitmapFactory.decodeFile(path,size);
        size.inJustDecodeBounds=false;size.inSampleSize=Math.max(1,Math.max(size.outWidth,size.outHeight)/2000);
        android.graphics.Bitmap raw=android.graphics.BitmapFactory.decodeFile(path,size);
        if(raw==null)throw new IOException("This photo could not be read.");
        int way=new android.media.ExifInterface(path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1);
        int turn=way==6?90:way==3?180:way==8?270:0;
        if(turn==0)return raw;
        android.graphics.Matrix upright=new android.graphics.Matrix();upright.setRotate(turn);
        return android.graphics.Bitmap.createBitmap(raw,0,0,raw.getWidth(),raw.getHeight(),upright,true);
    }
    /** One photo on each page; the page takes the shape of the photo, so nothing is cropped or framed. */
    private void photosToPdf(List<ToolInputPicker.Selection> photos){
        produce(()->ToolOutput.save(this,getString(R.string.pdf_photos_name),".pdf",output->{
            android.graphics.pdf.PdfDocument book=new android.graphics.pdf.PdfDocument();
            try{
                for(int at=0;at<photos.size();at++){
                    ToolInputPicker.Selection photo=photos.get(at);
                    android.graphics.Bitmap picture=photo(photo.path);
                    float scale=842f/Math.max(picture.getWidth(),picture.getHeight());
                    int wide=Math.max(1,Math.round(picture.getWidth()*scale)),high=Math.max(1,Math.round(picture.getHeight()*scale));
                    android.graphics.pdf.PdfDocument.Page page=book.startPage(new android.graphics.pdf.PdfDocument.PageInfo.Builder(wide,high,at+1).create());
                    page.getCanvas().drawBitmap(picture,null,new android.graphics.Rect(0,0,wide,high),new android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG));
                    book.finishPage(page);picture.recycle();
                }
                book.writeTo(output);
            }finally{book.close();}
        }),null);
    }
    private void draftStudy(){
        if(busy||draft==null||draft.pages.get(page).isEmpty())return;
        CharSequence displayed=preview.getText();
        int first=preview.getSelectionStart(),last=preview.getSelectionEnd();
        if(first>=0&&last>first&&last<=displayed.length())displayed=displayed.subSequence(first,last);
        Intent action=StudyExcerpt.prepare(this,displayed.toString());
        if(action!=null)startActivity(action);
    }
    private void save(){
        if(busy||draft==null)return;
        PdfTextDocx.Draft original=draft;boolean[] choices=headings.clone();
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_preparing_editable_word_paragraphs));
        worker.execute(()->{
            try{
                byte[] copy=PdfTextDocx.encode(PdfTextDocx.withFirstLinesAsHeadings(original,choices));
                runOnUiThread(()->{
                    if(closed)return;
                    if(ToolOutput.available(this)){
                        produce(()->ToolOutput.save(this,title(),".docx",output->output.write(copy)),()->{lastSavedDraft=original;lastSavedHeadings=choices;});
                        return;
                    }
                    pending=copy;writingDraft=original;writingHeadings=choices;open(SAVE);
                });
            }catch(IOException failure){
                runOnUiThread(()->{if(!closed)working(false,error(failure,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_word_draft_could_not_be_made)));});
            }
        });
    }
    private void clearPendingSave(){pending=null;writingDraft=null;writingHeadings=null;}
    private boolean hasUnsavedCorrections(){
        if(draft==null)return false;
        if(draft==lastSavedDraft&&java.util.Arrays.equals(headings,lastSavedHeadings))return false;
        if(draft!=originalDraft)return true;
        for(boolean heading:headings)if(heading)return true;
        return false;
    }
    private void replaceSource(Runnable action){
        if(busy)return;
        if(!hasUnsavedCorrections()){action.run();return;}
        confirmDiscard(PdfToWordActivity.this.getString(R.string.pdf_word_choose_a_different_pdf), PdfToWordActivity.this.getString(R.string.pdf_word_your_unsaved_corrections_stay_until_a_different_pdf_opens),PdfToWordActivity.this.getString(R.string.pdf_word_choose_pdf),action);
    }
    private void closeTool(){
        if(recognition!=null){cancelOcr(false);return;}
        if(busy)return;
        if(!hasUnsavedCorrections()){finish();return;}
        confirmDiscard(PdfToWordActivity.this.getString(R.string.pdf_word_leave_this_word_draft),PdfToWordActivity.this.getString(R.string.pdf_word_you_have_unsaved_corrections_save_a_word_copy_to),PdfToWordActivity.this.getString(R.string.pdf_word_discard_corrections),this::finish);
    }
    private void confirmDiscard(String title,String message,String positive,Runnable go){
        if(discardDialog!=null)return;
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton(PdfToWordActivity.this.getString(R.string.pdf_to_word_keep_editing),null).setPositiveButton(positive,(d,w)->go.run()).create();
        discardDialog=dialog;dialog.setOnDismissListener(d->{if(discardDialog==dialog)discardDialog=null;});dialog.show();
    }
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){closeTool();}
    @Override protected void onStart(){
        super.onStart();
        if(android.os.Build.VERSION.SDK_INT>=33){
            backCallback=this::closeTool;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);
        }
    }
    @Override protected void onStop(){
        if(android.os.Build.VERSION.SDK_INT>=33&&backCallback!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);backCallback=null;
        }
        super.onStop();
    }
    private void openVerifiedCopy(){
        if(busy||verified==null)return;
        VerifiedCopy copy=verified;
        working(true,PdfToWordActivity.this.getString(R.string.pdf_to_word_checking_the_saved_word_copy));
        worker.execute(()->{
            String failure=null;Uri snapshot=null;
            try{snapshot=PdfWordFiles.verifiedPreview(getApplicationContext(),copy.uri,copy.name,copy.bytes,copy.fingerprint);}
            catch(Exception unavailable){failure=error(unavailable,PdfToWordActivity.this.getString(R.string.pdf_to_word_ui_the_saved_word_copy_couldn_t_be_reopened));}
            final String message=failure;final Uri privatePreview=snapshot;
            main.post(()->{
                if(closed){ArchivePreviewSources.release(privatePreview);return;}
                if(message!=null){verified=null;working(false,message);return;}
                working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_saved_and_verified, copy.name));
                try{startActivity(FileViewerActivity.intent(this,privatePreview,copy.name,null,copy.bytes));}
                catch(RuntimeException unavailable){
                    ArchivePreviewSources.release(privatePreview);
                    working(false,PdfToWordActivity.this.getString(R.string.pdf_to_word_the_copy_is_saved_open_it_from_android));
                }
            });
        });
    }
    private void showPage(boolean resetScroll){
        recent.setVisibility(source==null&&draft==null?View.VISIBLE:View.GONE);
        if(draft==null){pageLabel.setText("");preview.setText("");refresh();return;}
        List<PdfTextDocx.Paragraph> paragraphs=PdfTextDocx.withFirstLinesAsHeadings(draft,headings).pages.get(page);
        pageLabel.setText(getString(R.string.release_pdf_page_position,range.first+page,range.total));
        previewFile.setText(sourceName==null?"":sourceName);
        previewFile.setVisibility(sourceName==null?View.GONE:View.VISIBLE);
        if(paragraphs.isEmpty())preview.setText(ocrDraft?PdfToWordActivity.this.getString(R.string.pdf_to_word_no_readable_text_was_recognized_on_this_page):PdfToWordActivity.this.getString(R.string.pdf_to_word_no_selectable_text_on_this_page));
        else{
            SpannableStringBuilder text=new SpannableStringBuilder();
            for(PdfTextDocx.Paragraph paragraph:paragraphs){
                if(text.length()>0)text.append("\n\n");
                int begin=text.length();text.append(paragraph.text);
                if(paragraph.heading)text.setSpan(new StyleSpan(Typeface.BOLD),begin,text.length(),
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            preview.setText(text);
        }
        if(resetScroll)scroll.scrollTo(0,0);
        refresh();
    }
    private void working(boolean value,String message){
        busy=value;status.setText(message);
        loading.setVisibility(value?View.VISIBLE:View.GONE);
        feedback.setVisibility(value||message!=null&&!message.isEmpty()?View.VISIBLE:View.GONE);
        refresh();
    }
    private void refresh(){
        boolean ready=draft!=null,hasText=ready&&!draft.pages.get(page).isEmpty(),supported=available();
        boolean textLayer=PdfNativeText.available(),scans=scannedTextAvailable();
        if(dock==null)return;
        empty.setVisibility(ready?View.GONE:View.VISIBLE);
        previewPanel.setVisibility(ready?View.VISIBLE:View.GONE);
        reviewControls.setVisibility(ready?View.VISIBLE:View.GONE);
        emptyTitle.setText(!supported?getString(R.string.pdf_to_word_word_conversion_is_unavailable):sourcePages>0?sourceName==null?getString(R.string.picker_profile_pdf):sourceName:getString(R.string.pdf_start));
        emptyText.setText(!supported?PdfOcrRaster.supported()?getString(R.string.pdf_to_word_this_device_can_view_pdfs_but_it_has):getString(R.string.pdf_to_word_pdf_viewing_still_works,PdfOcrRaster.UNSUPPORTED)
                :sourcePages>0?getString(R.string.pdf_pages,sourcePages):getString(R.string.pdf_start_detail));
        List<ToolDock.Item> steps=new ArrayList<>();
        ToolDock.Item main=null;
        if(recognition!=null)main=new ToolDock.Item(R.drawable.ic_stop,getString(R.string.pdf_to_word_cancel_text_recognition),()->cancelOcr(false));
        else{
            steps.add(step(R.drawable.ic_folder,sourcePages>0?R.string.pdf_other:R.string.pdf_browse,()->replaceSource(this::browsePdf)));
            if(sourcePages==0)steps.add(step(R.drawable.ic_photo,R.string.pdf_from_photos,this::pickPhotos));
            else{
                if(textLayer)steps.add(step(R.drawable.ic_type_slides,R.string.pdf_step_pages,this::chooseRange));
                if(ready)steps.add(step(R.drawable.ic_rename,R.string.pdf_step_edit,this::editPage));
                if(hasText&&(headings[page]||!draft.pages.get(page).get(0).heading))
                    steps.add(new ToolDock.Item(R.drawable.ic_edit_text,getString(R.string.pdf_step_heading),headings[page],()->{if(!busy){headings[page]=!headings[page];showPage(false);}}));
                if(ready)steps.add(step(R.drawable.ic_type_text,R.string.pdf_step_text,this::saveText));
                steps.add(step(R.drawable.ic_photo,R.string.pdf_step_pictures,this::savePictures));
                if(scans)steps.add(step(R.drawable.ic_preview_focus,R.string.pdf_step_scan,()->chooseRange(true)));
                if(hasText)steps.add(step(R.drawable.ic_type_book,R.string.pdf_step_study,this::draftStudy));
            }
            if(ready)main=new ToolDock.Item(R.drawable.ic_type_word,getString(R.string.pdf_step_word),()->{if(!busy)save();});
        }
        dock.show(main,steps);
        previous.setEnabled(!busy&&ready&&page>0);next.setEnabled(!busy&&ready&&page+1<draft.pages.size());
    }
    @Override protected void onDestroy(){
        closed=true;draft=null;originalDraft=null;headings=null;clearPendingSave();source=null;sourceName=null;sourceIdentity=null;verified=null;
        lastSavedDraft=null;lastSavedHeadings=null;
        if(discardDialog!=null)discardDialog.dismiss();
        if(recognition!=null){recognition.cancel();recognition=null;}
        if(ocrTimeout!=null){main.removeCallbacks(ocrTimeout);ocrTimeout=null;}
        if(pageDialog!=null)pageDialog.dismiss();
        if(editDialog!=null)editDialog.dismiss();
        client.close();worker.shutdownNow();super.onDestroy();
    }
    private String error(Exception failure,String otherwise){
        return failure instanceof IOException&&failure.getMessage()!=null?FailureText.display(this, failure.getMessage()):otherwise;
    }
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private Button button(String label,Runnable run){return ui.button(label,false,run);}
    private TextView text(String value,int size,int color){return ui.text(value,size,color);}
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
