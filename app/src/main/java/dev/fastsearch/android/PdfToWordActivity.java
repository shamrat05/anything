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
import android.widget.CheckBox;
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
    private static final int OPEN=61,SAVE=62,PICK_PDF=63;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private PdfTextClient client;
    private final Handler main=new Handler(Looper.getMainLooper());
    private OcrCancellation recognition;
    private Runnable ocrTimeout;
    private boolean timedOut,ocrDraft;
    private Button ocrAction,ocrCancel,openCopy;
    private VerifiedCopy verified;
    private PdfTextDocx.Draft lastSavedDraft,writingDraft;
    private boolean[] lastSavedHeadings,writingHeadings;
    private AlertDialog discardDialog;
    private android.window.OnBackInvokedCallback backCallback;
    private UiTheme theme;
    private ToolScreenStyle ui;
    private LinearLayout feedback,previewPanel,empty,reviewControls,reviewActions;
    private ProgressBar loading;
    private TextView emptyTitle,emptyText;
    private TextView status,pageLabel,preview;
    private Button study,edit;
    private Button select,rangeButton,save,previous,next;
    private ScrollView scroll;
    private CheckBox heading;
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
        LinearLayout header=ui.header(root,ui.back(this::closeTool),ui.title("PDF to Word",20));
        android.widget.ImageButton info=new android.widget.ImageButton(this);
        info.setImageResource(R.drawable.ic_more);info.setImageTintList(android.content.res.ColorStateList.valueOf(theme.glyphInk()));
        info.setContentDescription("PDF options");
        android.util.TypedValue ripple=new android.util.TypedValue();
        if(getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless,ripple,true))
            info.setBackgroundResource(ripple.resourceId);
        info.setOnClickListener(v->conversionInfo());
        header.addView(info,new LinearLayout.LayoutParams(dp(48),dp(48)));
        scroll=new ScrollView(this);scroll.setFillViewport(true);
        LinearLayout content=column();ui.inset(content,16,12);scroll.addView(content);
        empty=column();empty.setBackground(ui.panel());ui.inset(empty,16,14);
        emptyTitle=ui.title("",18);emptyText=ui.text("",14,theme.muted);
        ui.add(empty,emptyTitle,0);ui.add(empty,emptyText,6);ui.add(content,empty,0);
        reviewControls=column();
        previewFile=ui.text("",13,theme.muted);previewFile.setMaxLines(2);
        previewFile.setEllipsize(android.text.TextUtils.TruncateAt.END);ui.add(reviewControls,previewFile,0);
        LinearLayout nav=ui.row();
        previous=button("Previous",()->{if(page>0){page--;showPage(true);}});
        next=button("Next",()->{if(draft!=null&&page+1<draft.pages.size()){page++;showPage(true);}});
        pageLabel=ui.title("",14);pageLabel.setGravity(android.view.Gravity.CENTER);
        ui.weight(nav,previous);ui.weight(nav,pageLabel);ui.weight(nav,next);ui.add(reviewControls,nav,8);
        heading=new CheckBox(this);heading.setText(R.string.ui_use_this_page_s_first_line_as_a_heading);heading.setTextColor(theme.ink);
        heading.setMinHeight(dp(48));
        heading.setOnClickListener(v->{if(draft!=null){headings[page]=heading.isChecked();showPage(false);}});
        ui.add(reviewControls,heading,6);ui.add(content,reviewControls,0);
        previewPanel=column();previewPanel.setBackground(ui.panel());ui.inset(previewPanel,14,12);
        preview=ui.text("",16,theme.ink);preview.setTextIsSelectable(true);
        preview.setLineSpacing(dp(3),1.05f);
        ui.add(previewPanel,preview,0);ui.add(content,previewPanel,8);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        ui.divider(root);
        LinearLayout footer=column();footer.setBackgroundColor(theme.chrome);ui.inset(footer,16,8);
        feedback=ui.row();loading=ui.spinner();
        LinearLayout.LayoutParams indicator=new LinearLayout.LayoutParams(dp(20),dp(20));indicator.setMarginEnd(dp(10));feedback.addView(loading,indicator);
        status=ui.text("",13,theme.muted);status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        feedback.addView(status,new LinearLayout.LayoutParams(0,-2,1));ui.add(footer,feedback,0);
        reviewActions=getResources().getConfiguration().fontScale>=1.3f?column():ui.row();
        study=button("Use page text for a study card",this::draftStudy);
        edit=button("Edit page text",this::editPage);
        addPair(reviewActions,edit,study);ui.add(footer,reviewActions,8);
        LinearLayout sourceActions=getResources().getConfiguration().fontScale>=1.3f?column():ui.row();
        select=ui.button("Choose local PDF",true,()->replaceSource(this::browsePdf));
        rangeButton=button("Page range",this::chooseRange);
        addPair(sourceActions,select,rangeButton);ui.add(footer,sourceActions,8);
        ocrAction=button("Recognize scanned text",()->chooseRange(true));ui.add(footer,ocrAction,8);
        ocrCancel=button("Cancel text recognition",()->cancelOcr(false));ui.add(footer,ocrCancel,8);
        save=ui.button("Save new Word copy",true,this::save);ui.add(footer,save,8);
        openCopy=button("Preview saved Word copy",this::openVerifiedCopy);ui.add(footer,openCopy,8);root.addView(footer);
        setContentView(root);
        working(false,"");
        showPage(true);
        ToolContextFile incoming=ToolContextFile.take(getIntent());
        if(incoming!=null&&available())offerIncoming(incoming);
    }

    private void offerIncoming(ToolContextFile incoming){
        working(true,"Checking the selected PDF…");
        worker.execute(()->{
            try{
                ToolInputPicker.Selection file=incoming.capture(getApplicationContext(),ToolInputPicker.Profile.PDF);
                runOnUiThread(()->{
                    if(closed)return;
                    startFolder=new java.io.File(file.path).getParent();
                    inspectSource(file::open,file.name,false);
                });
            }catch(Exception rejected){
                String message=error(rejected,"This PDF can’t be opened here. Choose it again.");
                runOnUiThread(()->{if(!closed)working(false,message);});
            }
        });
    }

    private void addPair(LinearLayout row,View first,View second){
        if(row.getOrientation()==LinearLayout.VERTICAL){ui.add(row,first,0);ui.add(row,second,6);}
        else{ui.weight(row,first);ui.weight(row,second);}
    }
    private void conversionInfo(){
        AppSheet sheet=new AppSheet(this,"PDF options");
        if(!busy&&available())ui.add(sheet.content,button("Choose from Android Files",()->{
            sheet.dismiss();replaceSource(()->open(OPEN));
        }),0);
        ui.add(sheet.content,ui.text("Creates an editable Word copy without changing the original PDF.",15,theme.ink),0);
        ui.add(sheet.content,ui.text("Check reading order in columns and forms. Edit page text before saving if needed. Images, tables, and layout aren’t copied.",14,theme.muted),8);
        if(scannedTextAvailable())
            ui.add(sheet.content,ui.text("Offline scan recognition supports English or Bengali and up to 5 pages at once.",14,theme.muted),8);
        else if(!PdfOcrRaster.supported())
            ui.add(sheet.content,ui.text(PdfOcrRaster.UNSUPPORTED,14,theme.muted),8);
        sheet.action("Done",true,false,null);sheet.show();
    }
    private void browsePdf(){
        if(busy||!available())return;
        working(true,"Choose a PDF in Anything.");
        try{startActivityForResult(ToolInputPicker.pick(this,ToolInputPicker.Profile.PDF,1,startFolder,
                PdfWordFiles.picker(this,false)!=null),PICK_PDF);}
        catch(RuntimeException failed){working(false,"Couldn’t open Anything’s file picker. Try Android Files in PDF options.");}
    }
    private void open(int request){
        Intent picker=PdfWordFiles.picker(this,request==SAVE);
        if(picker!=null&&request==SAVE&&range!=null)picker.putExtra(Intent.EXTRA_TITLE,range.copyTitle(sourceName));
        if(picker==null){clearPendingSave();working(false,"No trusted local Files picker is available.");return;}
        working(true,request==SAVE?"Choose where to save the new .docx.":"Choose a PDF from local Files.");
        try{startActivityForResult(picker,request);}
        catch(RuntimeException failed){clearPendingSave();working(false,"Android could not open local Files.");}
    }

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==PICK_PDF){
            if(ToolInputPicker.requestedAndroidFiles(outcome,result)){open(OPEN);return;}
            if(outcome!=RESULT_OK||result==null){working(false,"No PDF was selected.");return;}
            try{
                List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,ToolInputPicker.Profile.PDF,1);
                if(files==null||files.size()!=1)throw new IOException("Choose one PDF.");
                ToolInputPicker.Selection selected=files.get(0);
                startFolder=new java.io.File(selected.path).getParent();
                inspectSource(selected::open,selected.name,true);
            }catch(IOException badSelection){working(false,"That selection could not be verified. Choose the PDF again.");}
            return;
        }
        if(request!=OPEN&&request!=SAVE)return;
        Uri selected=result==null?null:result.getData();
        if(outcome!=RESULT_OK||selected==null){
            clearPendingSave();working(false,request==SAVE?"No Word copy was saved.":"No PDF was selected.");return;
        }
        if(request==OPEN)inspectSource(()->PdfWordFiles.openInput(getApplicationContext(),selected),null,true);
        else{
            byte[] data=pending;PdfTextDocx.Draft transfer=writingDraft;boolean[] choices=writingHeadings;clearPendingSave();
            if(data==null){working(false,"The Word draft expired. No data was written; Files may have created an empty copy.");return;}
            working(true,"Saving and verifying the Word copy…");
            worker.execute(()->{
                String message;VerifiedCopy completed=null;
                try{
                    String name=PdfWordFiles.publish(getApplicationContext(),selected,data);
                    completed=new VerifiedCopy(selected,name,data);
                    message="Saved and verified: "+name;
                }catch(Exception failure){message=error(failure,"The Word copy could not be saved. Check the new file in Files.");}
                String feedback=message;VerifiedCopy output=completed;
                runOnUiThread(()->{
                    if(closed)return;
                    if(output!=null){verified=output;lastSavedDraft=transfer;lastSavedHeadings=choices;}
                    working(false,feedback);
                });
            });
        }
    }

    private void inspectSource(PdfInput selected,String label,boolean showRange){
        if(!available()){working(false,"Text conversion is unavailable on this device.");return;}
        working(true,"Checking the local PDF page count…");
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
                        range=null;draft=null;originalDraft=null;headings=null;ocrDraft=false;verified=null;lastSavedDraft=null;lastSavedHeadings=null;showPage(true);
                        working(false,"PDF has "+total+" "+(total==1?"page":"pages")+". Choose the pages to convert.");
                        if(showRange&&PdfNativeText.available())chooseRange();
                    });
                });
            }catch(Exception failure){
                String message=error(failure,"The selected PDF could not be opened.");
                runOnUiThread(()->{if(!closed)working(false,message);});
            }finally{PdfWordFiles.close(input);}
        });
    }
    private void chooseRange(){chooseRange(false);}
    private void chooseRange(boolean ocr){
        if(busy||source==null||sourcePages<1||pageDialog!=null
                ||(ocr?!scannedTextAvailable():!PdfNativeText.available()))return;
        LinearLayout fields=column();fields.setPadding(dp(20),dp(6),dp(20),dp(10));
        TextView info=text("This PDF has "+sourcePages+" "+(sourcePages==1?"page":"pages")
                +". Enter one page or a range (up to "+(ocr?PdfOcrPlan.MAX_PAGES:PdfSelectableText.MAX_PAGES)+" pages).\nFor example: 2 or 2-5.",14,theme.ink);
        fields.addView(info);
        if(hasUnsavedCorrections())
            fields.addView(text("A successful new draft will replace your unsaved corrections. Canceling or failure keeps them.",13,theme.muted));
        EditText input=new EditText(this);input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(24)});
        input.setHint("Page or range");input.setContentDescription("Page or range");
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
            language.setAdapter(adapter);language.setMinimumHeight(dp(48));language.setContentDescription("Recognition language");
            fields.addView(text("Recognition language",14,theme.ink));fields.addView(language);
            fields.addView(text("Runs on this device. Review text for mistakes before saving.",13,theme.muted));
        }
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(ocr?"Recognize scanned text":"Choose PDF pages").setView(fields)
                .setNegativeButton("Cancel",null).setPositiveButton(ocr?"Recognize pages":"Review pages",null).create();
        pageDialog=dialog;
        dialog.setOnDismissListener(d->{if(pageDialog==dialog)pageDialog=null;});
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            PdfWordRange chosen;
            try{chosen=PdfWordRange.parse(input.getText().toString(),sourcePages);if(ocr)PdfOcrPlan.checkRange(chosen);}
            catch(IOException rejected){input.setError(rejected.getMessage());input.requestFocus();return;}
            dialog.dismiss();
            if(ocr)recognize(chosen,languages[Math.max(0,language.getSelectedItemPosition())]);
            else extract(chosen);
        });
    }
    private void recognize(PdfWordRange selected,OfflineOcr.Language language){
        if(!scannedTextAvailable()){
            working(false,PdfOcrRaster.supported()?"Offline scan recognition is unavailable on this device.":PdfOcrRaster.UNSUPPORTED);
            return;
        }
        final PdfInput current=source;final String identity=sourceIdentity;
        OcrCancellation job=new OcrCancellation();
        recognition=job;timedOut=false;
        long deadline=SystemClock.elapsedRealtime()+PdfOcrPlan.TIME_MILLIS;
        ocrTimeout=()->cancelOcr(true);main.postDelayed(ocrTimeout,PdfOcrPlan.TIME_MILLIS);
        working(true,"Preparing on-device text recognition…");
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
                                    working(true,"Recognizing page "+pageNumber+" of this PDF…");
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
            }catch(Exception failure){problem=error(failure,"Couldn’t recognize this scan. Try a smaller or clearer PDF.");}
            catch(OutOfMemoryError exhausted){problem="Not enough memory for text recognition. Try a smaller PDF.";}
            catch(LinkageError unavailable){problem="The offline text engine could not finish on this device.";}
            finally{job.end();Thread.interrupted();}
            final PdfTextDocx.Draft proposal=converted;final String failure=problem;
            main.post(()->{
                if(closed||recognition!=job)return;
                main.removeCallbacks(ocrTimeout);ocrTimeout=null;recognition=null;
                if(job.canceled()){
                    working(false,(timedOut?"Text recognition timed out.":"Text recognition canceled.")+" The PDF and any existing draft are unchanged.");return;
                }
                if(failure!=null||proposal==null){
                    working(false,(failure==null?"No text recognition result was produced.":failure)+" The PDF and any existing draft are unchanged.");return;
                }
                range=selected;draft=proposal;originalDraft=proposal;headings=new boolean[proposal.pages.size()];page=0;ocrDraft=true;
                working(false,proposal.blank==0?"Review the recognized text before saving. OCR can misread characters or reading order."
                        :proposal.blank+" selected "+(proposal.blank==1?"page returned":"pages returned")+" no readable text. Review before saving.");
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
        working(true,timeout?"Text recognition timed out. Waiting for the current page to stop…"
                :"Canceling text recognition. Waiting for the current page to stop…");
    }
    private void extract(PdfWordRange selected){
        final PdfInput current=source;final String identity=sourceIdentity;
        working(true,"Reading selectable text from "+rangeDescription(selected)+"…");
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
                String message=error(failure,"The selected PDF could not be reopened. Choose it again.");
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
                    working(false,draft.blank==0?"Review "+rangeDescription(selected)+" before saving."
                            :draft.blank+" selected "+(draft.blank==1?"page has":"pages have")
                            +" no selectable text and will be blank in the copy. No OCR was run.");
                    showPage(true);
                });
            }catch(Exception problemWhileReading){
                String message=error(problemWhileReading,"The source PDF is no longer available. Choose it again.");
                if(message!=null&&message.startsWith("No selectable text"))
                    message="No selectable text in "+rangeDescription(selected)+". "+(OfflineOcr.unavailable()==null?"Use Recognize scanned text to read the scans on this device.":"This build or device cannot recognize scanned text offline.");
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
        fields.addView(text("Rearrange or correct this page for the Word copy. Separate paragraphs with a blank line. The PDF stays unchanged.",14,theme.muted));
        EditText input=new EditText(this);input.setMinLines(3);input.setMaxLines(9);
        input.setGravity(android.view.Gravity.TOP|android.view.Gravity.START);
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(PdfSelectableText.MAX_CHARS+1)});
        input.setContentDescription("Word page text");
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                |android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setText(PdfTextDocx.pageText(draft,at));input.setSelection(0);fields.addView(input);
        AlertDialog.Builder builder=new AlertDialog.Builder(this)
                .setTitle("Edit text for PDF page "+(range.first+at)).setView(fields)
                .setNegativeButton("Cancel",null).setPositiveButton("Apply to draft",null);
        if(draft.pages.get(at)!=originalDraft.pages.get(at))builder.setNeutralButton("Restore extracted",null);
        AlertDialog dialog=builder.create();editDialog=dialog;
        dialog.setOnDismissListener(d->{if(editDialog==dialog)editDialog=null;});
        dialog.show();input.requestFocus();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try{
                draft=PdfTextDocx.replacePageText(draft,at,input.getText().toString());
                dialog.dismiss();showPage(true);working(false,"Page text updated in the Word draft.");
            }catch(IOException limit){input.setError(limit.getMessage());}
        });
        Button restore=dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        if(restore!=null)restore.setOnClickListener(v->{
            try{
                draft=PdfTextDocx.restorePage(draft,originalDraft,at);
                dialog.dismiss();showPage(true);working(false,"Restored text extracted from the PDF.");
            }catch(IOException limit){input.setError(limit.getMessage());}
        });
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
        working(true,"Preparing editable Word paragraphs…");
        worker.execute(()->{
            try{
                byte[] copy=PdfTextDocx.encode(PdfTextDocx.withFirstLinesAsHeadings(original,choices));
                runOnUiThread(()->{
                    if(closed)return;
                    pending=copy;writingDraft=original;writingHeadings=choices;open(SAVE);
                });
            }catch(IOException failure){
                runOnUiThread(()->{if(!closed)working(false,error(failure,"The Word draft could not be made."));});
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
        confirmDiscard("Choose a different PDF?", "Your unsaved corrections stay until a different PDF opens successfully.","Choose PDF",action);
    }
    private void closeTool(){
        if(recognition!=null){cancelOcr(false);return;}
        if(busy)return;
        if(!hasUnsavedCorrections()){finish();return;}
        confirmDiscard("Leave this Word draft?","You have unsaved corrections. Save a Word copy to keep them.","Discard corrections",this::finish);
    }
    private void confirmDiscard(String title,String message,String positive,Runnable go){
        if(discardDialog!=null)return;
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("Keep editing",null).setPositiveButton(positive,(d,w)->go.run()).create();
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
        working(true,"Checking the saved Word copy…");
        worker.execute(()->{
            String failure=null;Uri snapshot=null;
            try{snapshot=PdfWordFiles.verifiedPreview(getApplicationContext(),copy.uri,copy.name,copy.bytes,copy.fingerprint);}
            catch(Exception unavailable){failure=error(unavailable,"The saved Word copy couldn’t be reopened. Find it in Android Files.");}
            final String message=failure;final Uri privatePreview=snapshot;
            main.post(()->{
                if(closed){ArchivePreviewSources.release(privatePreview);return;}
                if(message!=null){verified=null;working(false,message);return;}
                working(false,"Saved and verified: "+copy.name);
                try{startActivity(FileViewerActivity.intent(this,privatePreview,copy.name,null,copy.bytes));}
                catch(RuntimeException unavailable){
                    ArchivePreviewSources.release(privatePreview);
                    working(false,"The copy is saved. Open it from Android Files.");
                }
            });
        });
    }
    private void showPage(boolean resetScroll){
        if(draft==null){pageLabel.setText("");preview.setText("");refresh();return;}
        List<PdfTextDocx.Paragraph> paragraphs=PdfTextDocx.withFirstLinesAsHeadings(draft,headings).pages.get(page);
        pageLabel.setText(getString(R.string.release_pdf_page_position,range.first+page,range.total));
        previewFile.setText(sourceName==null?"":sourceName);
        previewFile.setVisibility(sourceName==null?View.GONE:View.VISIBLE);
        if(paragraphs.isEmpty())preview.setText(ocrDraft?"No readable text was recognized on this page.":"No selectable text on this page.");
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
        heading.setChecked(!paragraphs.isEmpty()&&(headings[page]||paragraphs.get(0).heading));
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
        ocrAction.setVisibility(sourcePages>0&&scans&&recognition==null?View.VISIBLE:View.GONE);
        ocrAction.setEnabled(!busy);ocrCancel.setVisibility(recognition!=null?View.VISIBLE:View.GONE);
        ocrCancel.setEnabled(recognition!=null&&!recognition.canceled());
        openCopy.setVisibility(verified!=null&&!busy?View.VISIBLE:View.GONE);
        openCopy.setText(draft!=lastSavedDraft||!java.util.Arrays.equals(headings,lastSavedHeadings)
                ?"Preview last saved Word copy":"Preview saved Word copy");
        empty.setVisibility(ready?View.GONE:View.VISIBLE);
        previewPanel.setVisibility(ready?View.VISIBLE:View.GONE);
        reviewControls.setVisibility(ready?View.VISIBLE:View.GONE);
        reviewActions.setVisibility(ready?View.VISIBLE:View.GONE);
        emptyTitle.setText(!supported?"Word conversion is unavailable":sourcePages>0?"Choose pages to review":"Make an editable Word copy");
        emptyText.setText(!supported?(!PdfOcrRaster.supported()?"PDF viewing still works. "+PdfOcrRaster.UNSUPPORTED
                    :"This device can view PDFs, but it has neither the PDF text system feature nor offline OCR.")
                :sourcePages>0?(sourceName==null?"":sourceName+"\n")+(textLayer?(scans?"Choose pages or recognize scanned text.":"Choose pages to review selectable text.")
                    :"Use Recognize scanned text to choose up to 5 pages.")+" Nothing has been converted or saved."
                :"Choose a local PDF up to 16 MiB. "+(textLayer?(scans?"Review selectable text or recognize a scan.":"Review selectable text.")
                    :"Recognize English or Bengali text offline."));
        select.setText(sourcePages>0?"Choose another PDF":"Choose local PDF");
        rangeButton.setVisibility(sourcePages>0&&textLayer?View.VISIBLE:View.GONE);
        save.setVisibility(ready?View.VISIBLE:View.GONE);
        study.setEnabled(!busy&&hasText);edit.setEnabled(!busy&&ready);
        select.setEnabled(!busy&&supported);save.setEnabled(!busy&&ready);
        rangeButton.setEnabled(!busy&&sourcePages>0);rangeButton.setText(range==null?"Page range":
                (range.count()==1?"Page ":"Pages ")+range.inputLabel());
        previous.setEnabled(!busy&&ready&&page>0);next.setEnabled(!busy&&ready&&page+1<draft.pages.size());
        heading.setEnabled(!busy&&hasText&&!draft.pages.get(page).get(0).heading);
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
    private static String error(Exception failure,String otherwise){
        return failure instanceof IOException&&failure.getMessage()!=null?failure.getMessage():otherwise;
    }
    private LinearLayout column(){LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);return l;}
    private Button button(String label,Runnable run){return ui.button(label,false,run);}
    private TextView text(String value,int size,int color){return ui.text(value,size,color);}
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
}
