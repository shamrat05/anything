package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Menu;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ListView;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Offline document scanner: standard camera/import, page review, verified PDF copies. */
public final class DocumentScanActivity extends Activity {
    private static final int CAPTURE=71,IMPORT=72,CREATE=73,CREATE_TEXT=75,SAVE_LIFT=76,IMPORT_LOCAL=77,IMPORT_MARK_LOCAL=78;
    private static final int REPLACE_LOCAL=81,REPLACE_PROVIDER=82;
    private static final int GRANTS=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final List<ScanPdf.Page> pages=new ArrayList<>();
    private Future<?> active;
    private boolean closed,busy,dirty;
    private File workspace,pdf;
    private boolean fullPdfDraft;
    private String pendingPdfTextNote;
    private Uri photo;
    private ScanPageReplacement<ScanPdf.Page> cameraReplacement,pickerReplacement;
    private boolean abandonedCameraRetake,abandonedPickerRetake;
    private AppSheet replacementReview;
    private final ScanCameraReturn cameraReturn=new ScanCameraReturn();
    private Button take,insert,save,openSaved,cancelRecognition;
    private ScanDocuments.Published savedCopy;
    private ImageButton options;
    private LinearLayout empty;
    private LinearLayout pagesHeading;
    private Button emptyDrafts;
    private TextView stageName;
    private ListView list;
    private PageRows pageRows;
    private MenuDialog scanOptions;
    private AppSheet pageActions,smartReview;
    private Button smartCrop,undoSmart,batchButton;
    private ScanBatchEditSheet batchEditor;
    private List<ScanBatchEditSheet.Edit> lastBatch=Collections.emptyList();
    private boolean runningBatch;
    private LinearLayout smartActions;
    private TextView smartInfo;
    private final java.util.IdentityHashMap<ScanPdf.Page,SmartFinding> smartFindings=new java.util.IdentityHashMap<>();
    private final java.util.Set<ScanPdf.Page> manualRecipe=Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private List<SmartEdit> lastSmartBatch=Collections.emptyList();
    private Object smartToken;
    private Future<?> smartFuture;
    private boolean protectingSmartDraft;
    private String smartProgress;
    private static final long DETECTION_MS=2400,PREVIEW_MS=3600,PREVIEW_BYTES=16L<<20;
    private String lastImageFolder,lastKeptDraftId;
    private AppSheet savedDrafts,draftNameSheet;
    private Button resumeDraft;
    private Intent returningLocalImport;
    private boolean returningAndroidFiles;
    private TextView status,pageCount;
    private UiTheme theme;
    private ScanMarkEditor markEditor;
    private ScanAdjustDialog adjustment;
    private ScanMarkEditor outstandingMarkImport;
    private boolean liftMarkImport;
    private OfflineOcr.Session ocr;  // owned by the single scanner worker
    private OcrCancellation recognition;
    static final String SCAN_LABEL="Scan to PDF";
    static final String SCAN_BATCH_LABEL="Scan images to PDF";
    private static final String SCAN_FILES="dev.fastsearch.android.SCAN_FILES";
    private static final ToolInputPicker.Profile IMAGES=ToolInputPicker.Profile.JPEG_PNG;
    private static final ToolInputPicker.Profile PAGE_IMAGES=ScanDocuments.pageProfile();
    static Intent openFrom(Context context,String folder){
        return new Intent(context,DocumentScanActivity.class).putExtra("scan_start_folder",folder);
    }
    static boolean offers(Context context,dev.fastsearch.core.FileEntry entry){
        return entry!=null&&!entry.directory&&ToolInputPicker.offer(context,entry.path(),PAGE_IMAGES);
    }
    static Intent scanFiles(Context context,List<dev.fastsearch.core.FileEntry> entries){
        ArrayList<String> paths=new ArrayList<>();
        for(dev.fastsearch.core.FileEntry entry:entries){
            if(paths.size()>=ScanDocuments.MAX_PAGES||!offers(context,entry))
                throw new IllegalArgumentException("Select up to "+ScanDocuments.MAX_PAGES+" supported image files.");
            paths.add(entry.path());
        }
        return new Intent(context,DocumentScanActivity.class).setAction(SCAN_FILES)
                .putStringArrayListExtra("scan_paths",paths);
    }
    static Intent scanPreview(Context context,String path,String identity){
        ArrayList<String> paths=new ArrayList<>();paths.add(path);
        return new Intent(context,DocumentScanActivity.class).setAction(SCAN_FILES)
                .putStringArrayListExtra("scan_paths",paths).putExtra("preview_identity",identity);
    }
    private static final String OCR_PREVIEW="dev.fastsearch.android.OCR_PREVIEW";
    private static final String OPEN_DRAFT="dev.fastsearch.android.OPEN_SCAN_DRAFT";
    static Intent extractPreview(Context context,String path,String identity){
        return new Intent(context,DocumentScanActivity.class).setAction(OCR_PREVIEW)
                .putExtra("preview_path",path).putExtra("preview_identity",identity);
    }
    private String pendingRecognizedText;
    private OcrReview textResult;
    private android.graphics.Bitmap pendingLiftPng;
    private ScanMarkEditor pendingLiftEditor;

    @Override protected void onCreate(Bundle state){
        theme=UiTheme.apply(this);super.onCreate(state);
        if(state!=null){
            lastImageFolder=state.getString("lastImageFolder");
            lastKeptDraftId=state.getString("lastKeptDraftId");
            abandonedPickerRetake=state.getBoolean("pendingPickerRetake");
            String token=state.getString("pendingCamera");
            if(token!=null){
                Uri restored=Uri.parse(token);
                try{
                    ScanCaptureProvider.slot(this,restored);photo=restored;
                    // The old page identity cannot be reconstructed from an index after process death.
                    abandonedCameraRetake=state.getBoolean("pendingCameraRetake");
                    if(state.getBoolean("pendingCameraReturned"))cameraReturn.returned();
                }catch(IOException unknown){/* Invalid or unrelated URI is never touched. */}
            }
        }
        build();
        Intent entry=getIntent();
        if(state==null&&entry!=null)lastImageFolder=entry.getStringExtra("scan_start_folder");
        String previewPath=state==null&&entry!=null&&OCR_PREVIEW.equals(entry.getAction())
                ?entry.getStringExtra("preview_path"):null;
        List<String> initial=state==null&&entry!=null&&SCAN_FILES.equals(entry.getAction())
                ?entry.getStringArrayListExtra("scan_paths"):Collections.emptyList();
        String previewIdentity=entry==null?null:entry.getStringExtra("preview_identity");
        String storedDraft=lastKeptDraftId!=null?lastKeptDraftId:
                entry!=null&&OPEN_DRAFT.equals(entry.getAction())?entry.getStringExtra("scan_draft_id"):null;
        runTask("Preparing a private scan draft…",()->{
            try{
                List<ScanPdf.Page> recovered=Collections.emptyList();
                String draftIssue=null;
                if(storedDraft!=null){
                    try{
                        ScanDrafts.Opened restored=ScanDrafts.open(getApplicationContext(),storedDraft);
                        workspace=restored.working;recovered=restored.pages;
                    }catch(IOException unavailable){
                        ScanDocuments.checkInterrupted();
                        draftIssue=message(unavailable,"The saved draft could not be opened. No saved data was changed.");
                    }
                }
                if(workspace==null)workspace=Files.createTempDirectory(getCacheDir().toPath(),"document-scan-").toFile();
                ScanPdf.Page preview=null;
                String previewIssue=null;
                if(previewPath!=null){
                    if(OfflineOcr.unavailable()!=null)previewIssue=OfflineOcr.unavailable();
                    else try{preview=ScanDocuments.snapshotVerifiedPreview(previewPath,previewIdentity,workspace);}
                    catch(Exception failure){previewIssue=message(failure,"Could not import this local image. Reopen it from Files.");}
                }
                int total=initial==null?0:initial.size();
                final ImageBatch initialPages;
                if(total>0&&total<=ScanDocuments.MAX_PAGES){
                    java.util.HashSet<String> unique=new java.util.HashSet<>();
                    initialPages=readBatch(initial,0,(path,room)->{
                        if(!unique.add(path))throw new IOException("Image already chosen.");
                        return ScanDocuments.importPageLocal(ToolInputPicker.capture(
                                getApplicationContext(),path,PAGE_IMAGES,total==1?previewIdentity:null),workspace,room);
                    });
                }else initialPages=new ImageBatch();
                final ScanPdf.Page selected=preview;
                final String issue=previewIssue;
                final String restoreIssue=draftIssue;
                final List<ScanPdf.Page> resumed=recovered;
                return ()->{
                    cameraReturn.workspaceReady();
                    if(!resumed.isEmpty()){
                        pages.addAll(resumed);lastKeptDraftId=storedDraft;
                        // Saved user adjustments take priority over any later automated suggestions.
                        for(ScanPdf.Page page:resumed)if(!page.tuning.unchanged())manualRecipe.add(page);
                    }else if(restoreIssue!=null)lastKeptDraftId=null;
                    render();
                    if(selected!=null){
                        pages.add(selected);dirty=true;render();status.setText(R.string.ui_image_ready_for_offline_text_recognition);
                        chooseOcrLanguage(selected,1);
                    }else if(total>0){
                        if(!initialPages.pages.isEmpty()){
                            pages.addAll(initialPages.pages);dirty=true;render();
                            if(initial!=null&&!initial.isEmpty())lastImageFolder=new File(initial.get(0)).getParent();
                        }
                        status.setText(importSummary(initialPages.pages.size(),total,initialPages.full));
                        if(!initialPages.pages.isEmpty())findSmartCrops(false);
                    }else if(issue!=null)status.setText(issue);
                    else if(returningAndroidFiles){
                        returningAndroidFiles=false;pickProviderImages();
                    }else if(returningLocalImport!=null){
                        Intent result=returningLocalImport;returningLocalImport=null;finishLocalImport(RESULT_OK,result);
                    }else if(photo!=null){
                        if(cameraReturn.confirmed())acceptReturnedPhoto();
                        else status.setText(R.string.ui_waiting_for_the_camera_to_return);
                    }else if(restoreIssue!=null){
                        status.setText(restoreIssue);
                    }else if(abandonedPickerRetake){
                        status.setText(R.string.ui_replacement_not_applied_after_the_scanner_reopened_the_saved_draft);
                    }else if(!resumed.isEmpty()){
                        status.setText(state!=null&&state.getInt("priorPages")>0
                                ?"Reopened the last saved copy. Edits made after saving were not kept."
                                :"Draft opened. Changes here won't alter the saved copy.");
                    }else status.setText(state!=null&&state.getInt("priorPages")>0
                            ?"Android reopened the scanner. Unsaved pages were not kept."
                            :"");
                };
            }catch(Exception unavailable){
                return ()->{releasePhoto(photo);status.setText(R.string.ui_the_private_scan_draft_could_not_open_close_the_scanner);};
            }
        });
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        state.putString("lastImageFolder",lastImageFolder);state.putInt("priorPages",pages.size());
        state.putString("lastKeptDraftId",lastKeptDraftId);
        state.putBoolean("pendingPickerRetake",pickerReplacement!=null||replacementReview!=null||abandonedPickerRetake);
        if(photo!=null){
            state.putString("pendingCamera",photo.toString());
            state.putBoolean("pendingCameraReturned",cameraReturn.confirmed());
            state.putBoolean("pendingCameraRetake",cameraReplacement!=null||abandonedCameraRetake);
        }
    }
    private void build(){
        theme.bars(this);
        LinearLayout root=column();root.setBackgroundColor(theme.surface);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);header.setBackgroundColor(theme.chrome);
        header.setPaddingRelative(dp(8),0,dp(8),0);
        ImageButton back=icon(R.drawable.ic_back,getString(R.string.scan_ui_back));
        back.setBackground(DesignSystem.iconSurface(this,theme,false));
        back.setOnClickListener(v->requestClose());
        header.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView title=text("Document scanner",18,theme.ink);title.setGravity(Gravity.CENTER_VERTICAL);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        header.addView(title,new LinearLayout.LayoutParams(0,dp(52),1));
        options=icon(R.drawable.ic_nav_more,getString(R.string.scan_ui_options));
        options.setBackground(DesignSystem.iconSurface(this,theme,false));
        options.setOnClickListener(this::openScanOptions);
        header.addView(options,new LinearLayout.LayoutParams(dp(48),dp(48)));
        root.addView(header);
        LinearLayout body=column();body.setPaddingRelative(dp(14),dp(8),dp(14),dp(7));
        LinearLayout heading=pagesHeading=new LinearLayout(this);heading.setGravity(Gravity.CENTER_VERTICAL);
        stageName=text("",14,theme.ink);stageName.setTypeface(getResources().getFont(R.font.inter_semibold));
        pageCount=text("",13,theme.muted);pageCount.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        heading.addView(stageName,new LinearLayout.LayoutParams(0,dp(28),1));heading.addView(pageCount);
        batchButton=button("Batch edit",v->openBatchEditor());
        batchButton.setTextSize(13);batchButton.setPaddingRelative(dp(8),0,dp(8),0);
        GroupedSurface.bind(batchButton,theme,GroupedSurface.SINGLE,false);
        LinearLayout.LayoutParams batchSize=new LinearLayout.LayoutParams(-2,dp(48));batchSize.setMarginStart(dp(8));
        heading.addView(batchButton,batchSize);body.addView(heading);
        empty=column();empty.setPaddingRelative(dp(4),dp(12),dp(4),dp(8));
        TextView headline=text(getString(R.string.scan_ui_add_first),17,theme.ink);
        headline.setTypeface(getResources().getFont(R.font.inter_medium));
        if(android.os.Build.VERSION.SDK_INT>=28)headline.setAccessibilityHeading(true);
        empty.addView(headline);
        body.addView(empty);
        LinearLayout choices=new LinearLayout(this);
        take=scanChoice(R.string.scan_ui_camera,R.drawable.ic_scan_camera,true,this::takePhoto);
        insert=scanChoice(R.string.scan_ui_import,R.drawable.ic_photo,false,this::pickImages);
        choices.addView(take,new LinearLayout.LayoutParams(0,-2,1));
        LinearLayout.LayoutParams second=new LinearLayout.LayoutParams(0,-2,1);
        second.setMarginStart(dp(8));choices.addView(insert,second);
        body.addView(choices);
        Button drafts=DesignSystem.action(this,theme,false);
        drafts.setText(R.string.scan_ui_saved_drafts);
        drafts.setOnClickListener(view->browseSavedDrafts());
        emptyDrafts=drafts;
        body.addView(drafts,new LinearLayout.LayoutParams(-1,-2));
        smartActions=new LinearLayout(this);
        smartCrop=button("Find smart crops",view->smartControl());
        GroupedSurface.bind(smartCrop,theme,GroupedSurface.SINGLE,false);
        smartActions.addView(smartCrop,new LinearLayout.LayoutParams(0,dp(48),1));
        undoSmart=button("Undo crops",view->undoSmartBatch());
        smartActions.addView(undoSmart,new LinearLayout.LayoutParams(-2,dp(48)));
        body.addView(smartActions);
        smartInfo=text("",13,theme.muted);smartInfo.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        smartInfo.setMaxLines(2);smartInfo.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.addView(smartInfo);
        root.addView(body);

        list=new ListView(this);pageRows=new PageRows();list.setAdapter(pageRows);
        list.setItemsCanFocus(true);GroupedSurface.list(list,theme);
        list.setPaddingRelative(dp(14),0,dp(14),dp(8));list.setClipToPadding(false);
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));

        LinearLayout footer=column();footer.setBackgroundColor(theme.chrome);footer.setPaddingRelative(dp(14),dp(3),dp(14),dp(4));
        save=button("Save PDF copy",v->savePdf());primary(save);
        footer.addView(save,new LinearLayout.LayoutParams(-1,dp(48)));
        openSaved=button("Open last saved PDF",v->openSavedCopy());
        openSaved.setVisibility(View.GONE);footer.addView(openSaved,new LinearLayout.LayoutParams(-1,dp(48)));
        cancelRecognition=button("Cancel text recognition",v->cancelOcr());
        cancelRecognition.setVisibility(View.GONE);footer.addView(cancelRecognition);
        status=text("",13,theme.muted);status.setPadding(0,dp(3),0,dp(5));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);footer.addView(status);root.addView(footer);
        setContentView(root);render();
    }
    private void render(){
        String count=pages.size()+" of "+ScanDocuments.MAX_PAGES+" pages";
        pageCount.setText(count);
        stageName.setText(R.string.scan_ui_pages);
        pagesHeading.setVisibility(pages.isEmpty()?View.GONE:View.VISIBLE);
        emptyDrafts.setVisibility(pages.isEmpty()?View.VISIBLE:View.GONE);
        empty.setVisibility(pages.isEmpty()?View.VISIBLE:View.GONE);
        list.setVisibility(pages.isEmpty()?View.INVISIBLE:View.VISIBLE);
        pageRows.notifyDataSetChanged();updateControls();
    }
    private static String pageSummary(ScanPdf.Page page,int index){
        return "Page "+(index+1)+" · "+page.tuning.mode.label+
                (page.tuning.straightened()?" · straightened":page.tuning.cropped()?" · cropped":"")+(page.mark!=null?" · marked":"");
    }
    private final class PageRows extends BaseAdapter{
        @Override public int getCount(){return pages.size();}
        @Override public Object getItem(int position){return pages.get(position);}
        @Override public long getItemId(int position){return position;}
        @Override public View getView(int position,View recycled,ViewGroup parent){
            PageRow row=recycled instanceof PageRow?(PageRow)recycled:new PageRow();
            row.bind(pages.get(position),position);return row;
        }
    }
    private final class PageRow extends LinearLayout{
        final ImageView preview;
        final TextView title;
        final Button edit;
        final ImageButton more;
        ScanPdf.Page page;
        PageRow(){
            super(DocumentScanActivity.this);setGravity(Gravity.CENTER_VERTICAL);
            setPaddingRelative(dp(9),dp(5),dp(5),dp(5));setMinimumHeight(dp(85));
            GroupedSurface.bind(this,theme,GroupedSurface.SINGLE,false);
            preview=new ImageView(DocumentScanActivity.this);preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(preview,new LayoutParams(dp(62),dp(64)));
            LinearLayout words=column();words.setPaddingRelative(dp(9),0,dp(3),0);
            title=text("",14,theme.ink);words.addView(title);title.setTypeface(getResources().getFont(R.font.inter_medium));
            title.setMaxLines(3);
            edit=button("Crop & cleanup",view->{int index=pages.indexOf(page);if(index>=0)adjustPage(page,index+1);});
            edit.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);edit.setPaddingRelative(dp(1),0,dp(6),0);
            edit.setTextColor(theme.accent);words.addView(edit,new LayoutParams(-1,dp(48)));
            addView(words,new LayoutParams(0,-2,1));
            more=icon(R.drawable.ic_more,"Page actions");
            more.setOnClickListener(view->openPageActions(page));
            addView(more,new LayoutParams(dp(48),dp(48)));
            preview.setOnClickListener(view->openPageActions(page));
        }
        void bind(ScanPdf.Page value,int index){
            page=value;
            SmartFinding finding=currentFinding(page);
            String hint=finding==null?"":finding.crop==null?" · unclear edges":" · crop suggested";
            title.setText(pageSummary(page,index)+hint);
            preview.setImageBitmap(page.displayThumbnail());preview.setRotation(page.quarterTurns*90);
            preview.setContentDescription("Preview and edit page "+(index+1));
            more.setContentDescription("Actions for page "+(index+1));
            enabled(!busy&&!protectingSmartDraft);
        }
        void enabled(boolean enabled){preview.setEnabled(enabled);edit.setEnabled(enabled);more.setEnabled(enabled);}
    }
    private ImageButton icon(int icon,String label){
        ImageButton button=new ImageButton(this);button.setImageResource(icon);button.setContentDescription(label);
        button.setTooltipText(label);button.setImageTintList(android.content.res.ColorStateList.valueOf(theme.glyphInk()));
        button.setPadding(dp(14),dp(14),dp(14),dp(14));
        GroupedSurface.bind(button,theme,GroupedSurface.SINGLE,false);return button;
    }
    private void primary(Button button){
        button.setTextColor(theme.primaryInk());button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(theme.line),theme.primaryAction(dp(15)),null));
    }
    private Button scanChoice(int label,int glyph,boolean key,Runnable action){
        Button control=DesignSystem.action(this,theme,key);
        control.setText(label);control.setGravity(Gravity.CENTER);
        android.graphics.drawable.Drawable mark=getDrawable(glyph);
        if(mark!=null){
            mark=mark.mutate();mark.setTint(key?theme.keyActionInk():theme.glyphInk());
            mark.setBounds(0,0,dp(20),dp(20));control.setCompoundDrawablesRelative(mark,null,null,null);
            control.setCompoundDrawablePadding(dp(6));
        }
        if(!key)GroupedSurface.bind(control,theme,GroupedSurface.SINGLE,false);
        control.setOnClickListener(view->action.run());
        return control;
    }

    private void openScanOptions(View anchor){
        if(busy||scanOptions!=null)return;
        Menu menu=theme.popup(this,anchor).getMenu();
        menu.add(getString(R.string.navigation_back_to_anything)).setIcon(R.drawable.ic_all);
        menu.add("Choose from Android Files").setIcon(R.drawable.ic_folder)
                .setEnabled(cameraReturn.ready()&&workspace!=null&&pages.size()<ScanDocuments.MAX_PAGES);
        menu.add("Saved scan drafts").setIcon(R.drawable.ic_folder);
        if(!pages.isEmpty())menu.add("Keep a draft copy").setIcon(R.drawable.ic_document);
        if(!pages.isEmpty())menu.add("Find smart crops").setIcon(R.drawable.ic_photo);
        if(!pages.isEmpty())menu.add("Batch edit pages").setIcon(R.drawable.ic_photo);
        if(!batchUndo().isEmpty())menu.add("Undo last batch edit").setIcon(R.drawable.ic_photo);
        menu.add("Scan and export limits").setIcon(R.drawable.ic_document);
        MenuDialog optionsSheet=new MenuDialog(this,theme,anchor,menu,"Scanner options",label->{
            if(label.equals(getString(R.string.navigation_back_to_anything)))AnythingNavigation.home(this);
            else if(label.equals("Choose from Android Files"))pickProviderImages();
            else if(label.equals("Saved scan drafts"))browseSavedDrafts();
            else if(label.equals("Keep a draft copy"))nameDraft(false);
            else if(label.equals("Batch edit pages"))openBatchEditor();
            else if(label.equals("Undo last batch edit"))applyBatch(batchUndo(),true);
            else if(label.equals("Find smart crops"))findSmartCrops(true);
            else new AlertDialog.Builder(this).setTitle("Scan and export limits")
                    .setMessage("A scan can contain up to "+ScanDocuments.MAX_PAGES+
                            " pages, 20 MiB per image, and 160 MiB of source images. The exported PDF must fit in 64 MiB. "+
                            "If it doesn't fit, save smaller groups of pages. Original photos are never changed.")
                    .setPositiveButton("OK",null).show();
        });
        scanOptions=optionsSheet;optionsSheet.setOnDismissListener(dialog->{if(scanOptions==optionsSheet)scanOptions=null;});
        optionsSheet.show();
    }
    private void browseSavedDrafts(){
        if(busy||protectingSmartDraft||photo!=null||workspace==null||savedDrafts!=null)return;
        runTask("Looking for saved drafts…",()->{
            List<ScanDraftPacket.Summary> library=ScanDrafts.list(getApplicationContext());
            return ()->showSavedDrafts(library);
        });
    }
    private void showSavedDrafts(List<ScanDraftPacket.Summary> library){
        if(library.isEmpty()){status.setText(R.string.ui_no_saved_scan_drafts_yet_use_keep_a_draft_copy);return;}
        AppSheet sheet=new AppSheet(this,"Saved scan drafts",true);
        savedDrafts=sheet;
        sheet.content.addView(sheet.text("These drafts stay on this device. Opening one makes a working copy.",13,theme.muted));
        java.text.DateFormat dates=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT);
        for(ScanDraftPacket.Summary item:library){
            TextView name=sheet.text(item.name,16,theme.ink);
            name.setPaddingRelative(0,dp(12),0,dp(2));
            sheet.content.addView(name);
            String details=item.damaged?"Scanner couldn't read this draft":
                    item.pages+(item.pages==1?" page":" pages")+" · "+dates.format(new java.util.Date(item.timestamp));
            sheet.content.addView(sheet.text(details,13,theme.muted));
            LinearLayout actions=new LinearLayout(this);
            if(!item.damaged){
                Button open=button("Open",view->{
                    if(dirty&&!pages.isEmpty()){
                        new AlertDialog.Builder(this).setTitle("Keep this scan before switching?")
                                .setMessage("There are unsaved changes in the scanner. Keep a draft first, or return to the current scan.")
                                .setNegativeButton("Cancel",null).setPositiveButton("Keep a draft",(dialog,which)->{
                                    sheet.dismiss();nameDraft(false);
                                }).show();
                        return;
                    }
                    sheet.dismiss();
                    Intent intent=new Intent(this,DocumentScanActivity.class).setAction(OPEN_DRAFT)
                            .putExtra("scan_draft_id",item.id);
                    startActivity(intent);
                    finish();
                });
                open.setContentDescription("Open "+item.name);
                GroupedSurface.bind(open,theme,GroupedSurface.SINGLE,false);
                actions.addView(open,new LinearLayout.LayoutParams(0,dp(48),1));
            }
            Button delete=button("Delete draft",view->{
                new AlertDialog.Builder(this).setTitle("Delete this saved draft?")
                        .setMessage("Only this private draft copy will be removed. Original photos and exported PDFs will stay.")
                        .setNegativeButton("Cancel",null).setPositiveButton("Delete draft",(dialog,which)->{
                            sheet.dismiss();
                            runTask("Deleting the saved draft…",()->{
                                ScanDrafts.delete(getApplicationContext(),item.id);
                                return ()->{
                                    if(item.id.equals(lastKeptDraftId))lastKeptDraftId=null;
                                    status.setText(R.string.ui_saved_draft_deleted_originals_and_exported_pdfs_are_unchanged);
                                };
                            });
                        }).show();
            });
            delete.setContentDescription("Delete saved draft "+item.name);
            actions.addView(delete,new LinearLayout.LayoutParams(0,dp(48),1));
            sheet.content.addView(actions);
        }
        sheet.action("Done",true,false,null);
        sheet.setOnDismissListener(dialog->{if(savedDrafts==sheet)savedDrafts=null;});
        sheet.show();
    }
    private void nameDraft(boolean close){
        if(busy||protectingSmartDraft||workspace==null||pages.isEmpty()||photo!=null||draftNameSheet!=null)return;
        AppSheet sheet=new AppSheet(this,close?"Keep draft and close":"Keep a draft copy");
        draftNameSheet=sheet;
        EditText title=new EditText(this);
        title.setSingleLine(true);title.setTextColor(theme.ink);title.setHintTextColor(theme.muted);
        title.setHint("Draft name");title.setContentDescription("Draft name");
        title.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(48)});
        title.setMinHeight(dp(48));
        title.setText("Scan "+new java.text.SimpleDateFormat("MMM d, HH:mm",java.util.Locale.getDefault())
                .format(new java.util.Date()));
        title.selectAll();
        sheet.content.addView(title);
        sheet.content.addView(sheet.text("Keeps an editable copy on this device, including your page order, crop, cleanup and marks. "
                +"Original photos and exported files aren't changed.",13,theme.muted));
        sheet.action("Cancel",false,false,null);
        Button keep=sheet.action(close?"Keep and close":"Keep draft",true,false,null);
        keep.setOnClickListener(view->{
            String name=title.getText().toString().trim();
            if(name.isEmpty()){title.setError("Enter a draft name.");title.requestFocus();return;}
            sheet.dismiss();
            List<ScanPdf.Page> snapshot=new ArrayList<>(pages);
            runTask("Verifying the saved draft copy…",()->{
                ScanDraftPacket.Summary saved=ScanDrafts.keep(getApplicationContext(),workspace,name,snapshot);
                return ()->{
                    lastKeptDraftId=saved.id;dirty=false;
                    if(close)finish();
                    else status.setText(R.string.ui_draft_kept_on_this_device_open_it_from_saved_scan);
                };
            });
        });
        sheet.setOnDismissListener(dialog->{if(draftNameSheet==sheet)draftNameSheet=null;});
        sheet.show();
    }
    private void openPageActions(ScanPdf.Page page){
        int index=pages.indexOf(page);
        if(busy||index<0||pageActions!=null)return;
        int number=index+1;
        AppSheet sheet=new AppSheet(this,"Page "+number);
        pageActions=sheet;sheet.setOnDismissListener(dialog->{if(pageActions==sheet)pageActions=null;});
        ImageView photo=new ImageView(this);photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        photo.setImageBitmap(page.displayThumbnail());photo.setRotation(page.quarterTurns*90);
        photo.setContentDescription("Preview of page "+number);
        sheet.content.addView(photo,new LinearLayout.LayoutParams(-1,dp(144)));
        TextView details=sheet.text(pageSummary(page,index),14,theme.muted);
        details.setPadding(0,dp(6),0,dp(6));sheet.content.addView(details);
        pagePair(sheet,"Crop & cleanup",()->adjustPage(page,number),"Rotate clockwise",()->{
            page.quarterTurns=(page.quarterTurns+1)%4;discardBatchRecord(page);
            dirty=true;render();status.setText("Page "+number+" rotated.");
        });
        pagePair(sheet,"Extract text",()->{
            String why=OfflineOcr.unavailable();
            if(why==null)chooseOcrLanguage(page,number);else status.setText(why);
        },page.mark==null?"Add visual mark":"Edit visual mark",()->editMark(page,number));
        pagePair(sheet,"Retake photo",()->retakePhoto(page),
                "Replace from images",()->pickReplacement(page));
        if(pages.size()>1)pagePair(sheet,"Move earlier",index==0?null:()->move(index,index-1),
                "Move later",index+1>=pages.size()?null:()->move(index,index+1));
        pagePair(sheet,"Remove page",()->removePage(page,number),
                page.hasMarkUndo?"Undo mark change":null,page.hasMarkUndo?()->{page.undoMark();dirty=true;render();}:null);
        sheet.show();
    }
    private void pagePair(AppSheet sheet,String first,Runnable a,String second,Runnable b){
        LinearLayout row=new LinearLayout(this);
        pageOption(sheet,row,first,a);pageOption(sheet,row,second,b);sheet.content.addView(row);
    }
    private void pageOption(AppSheet sheet,LinearLayout row,String label,Runnable action){
        LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,dp(52),1);
        if(row.getChildCount()>0)size.setMarginStart(dp(7));
        size.bottomMargin=dp(4);
        if(label==null){row.addView(new View(this),size);return;}
        Button option=button(label,view->{if(action!=null){sheet.dismiss();action.run();}});
        option.setTextSize(13);option.setMaxLines(2);option.setEnabled(action!=null);option.setAlpha(action==null?.45f:1f);
        GroupedSurface.bind(option,theme,GroupedSurface.SINGLE,false);row.addView(option,size);
    }
    private void move(int from,int to){
        if(busy||from<0||to<0||from>=pages.size()||to>=pages.size())return;
        Collections.swap(pages,from,to);dirty=true;render();list.smoothScrollToPosition(to);
        status.setText("Moved page "+(from+1)+" to position "+(to+1)+".");
    }
    private void removePage(ScanPdf.Page page,int number){
        new AlertDialog.Builder(this).setTitle("Remove page "+number+"?")
                .setMessage("This only removes the page from this scan. The original image stays unchanged.")
                .setNegativeButton("Keep page",null).setPositiveButton("Remove page",(dialog,which)->{
                    int index=pages.indexOf(page);if(index>=0&&!busy){remove(index);status.setText(R.string.ui_page_removed_from_the_draft);}
                }).show();
    }
    private void openBatchEditor(){
        if(pages.isEmpty()||busy||protectingSmartDraft||closed||batchEditor!=null)return;
        batchEditor=new ScanBatchEditSheet(this,pages,worker,edits->applyBatch(edits,false),()->batchEditor=null);
        batchEditor.show();
    }
    private void discardBatchRecord(ScanPdf.Page page){
        if(lastBatch.isEmpty())return;
        List<ScanBatchEditSheet.Edit> kept=new ArrayList<>(lastBatch);
        kept.removeIf(edit->edit.page==page);
        lastBatch=kept;
    }
    private List<ScanBatchEditSheet.Edit> batchUndo(){
        List<ScanBatchEditSheet.Edit> undo=new ArrayList<>();
        for(ScanBatchEditSheet.Edit applied:lastBatch){
            ScanBatchEditSheet.Edit reversed=applied.reversed();
            if(pages.contains(reversed.page)&&reversed.expected())undo.add(reversed);
        }
        return undo;
    }
    private void applyBatch(List<ScanBatchEditSheet.Edit> edits,boolean undo){
        if(edits.isEmpty()||busy||protectingSmartDraft||closed)return;
        for(ScanBatchEditSheet.Edit change:edits)if(!pages.contains(change.page)||!change.expected()){
            status.setText(R.string.ui_a_page_changed_the_batch_was_not_applied);return;
        }
        if(smartToken!=null)cancelSmart();
        runningBatch=true;
        runSmart(undo?"Preparing batch undo…":"Preparing batch previews…",true,()->{
            List<android.graphics.Bitmap> previews=new ArrayList<>();
            long bytes=0,deadline=android.os.SystemClock.elapsedRealtime()+PREVIEW_MS;
            boolean ready=false;
            Runnable discard=()->{
                for(int i=0;i<previews.size();i++){
                    android.graphics.Bitmap prepared=previews.get(i);
                    if(prepared!=null&&prepared!=edits.get(i).page.thumbnail)prepared.recycle();
                }
            };
            try{
                for(ScanBatchEditSheet.Edit change:edits){
                    ScanDocuments.checkInterrupted();
                    if(android.os.SystemClock.elapsedRealtime()>=deadline)
                        throw new IOException("This batch took too long. No pages changed. Try fewer pages.");
                    android.graphics.Bitmap prepared=change.after==change.before?null:
                            ScanPdf.applyTuning(change.page.thumbnail,change.after);
                    previews.add(prepared);
                    if(prepared!=null&&prepared!=change.page.thumbnail)bytes+=prepared.getAllocationByteCount();
                    if(bytes>PREVIEW_BYTES)
                        throw new IOException("Not enough room to prepare this batch. No pages changed. Try fewer pages.");
                }
                ScanDocuments.checkInterrupted();
                if(android.os.SystemClock.elapsedRealtime()>=deadline)
                    throw new IOException("This batch took too long. No pages changed. Try fewer pages.");
                ready=true;
                return new SmartOutcome(()->{
                    for(ScanBatchEditSheet.Edit change:edits)if(!pages.contains(change.page)||!change.expected()){
                        discard.run();smartProgress="A page changed. The batch was not applied.";render();return;
                    }
                    for(int i=0;i<edits.size();i++){
                        ScanBatchEditSheet.Edit change=edits.get(i);
                        if(previews.get(i)!=null){
                            SmartFinding finding=currentFinding(change.page);
                            change.page.installAdjustment(change.after,previews.get(i));
                            // Filter changes preserve geometry, so proposals can still be reviewed.
                            if(finding!=null)smartFindings.put(change.page,new SmartFinding(change.after,finding.crop));
                        }
                        change.page.quarterTurns=change.newTurns;
                    }
                    lastBatch=undo?Collections.emptyList():new ArrayList<>(edits);
                    dirty=true;
                    smartProgress=(undo?"Batch edit restored ":"Batch edit updated ")+edits.size()
                            +(edits.size()==1?" page.":" pages.");
                    if(!undo)smartProgress+=" Undo in Scanner options.";
                    render();
                },discard);
            }finally{if(!ready)discard.run();}
        });
    }
    private static final class SmartFinding{
        final ScanPageTuning.Recipe base;
        final ScanSmartCrop.Crop crop;
        SmartFinding(ScanPageTuning.Recipe base,ScanSmartCrop.Crop crop){this.base=base;this.crop=crop;}
    }
    private static final class SmartEdit{
        final ScanPdf.Page page;
        final ScanPageTuning.Recipe source,target;
        SmartEdit(ScanPdf.Page page,ScanPageTuning.Recipe source,ScanPageTuning.Recipe target){
            this.page=page;this.source=source;this.target=target;
        }
    }
    private static final class SmartOutcome{
        final Runnable use,discard;
        SmartOutcome(Runnable use,Runnable discard){this.use=use;this.discard=discard;}
    }
    private interface SmartWork{SmartOutcome work()throws Exception;}
    private SmartFinding currentFinding(ScanPdf.Page page){
        SmartFinding finding=smartFindings.get(page);
        return page.tuning.cropped()||manualRecipe.contains(page)||finding==null||finding.base!=page.tuning?null:finding;
    }
    private int smartCount(){
        int count=0;
        for(ScanPdf.Page page:pages){SmartFinding found=currentFinding(page);if(found!=null&&found.crop!=null)count++;}
        return count;
    }
    private int undoCount(){
        int count=0;
        for(SmartEdit edit:lastSmartBatch)if(pages.contains(edit.page)&&edit.page.tuning==edit.target)count++;
        return count;
    }
    private void updateSmartControls(){
        if(smartCrop==null)return;
        boolean hasPages=!pages.isEmpty();
        smartActions.setVisibility(hasPages?View.VISIBLE:View.GONE);
        undoSmart.setVisibility(undoCount()>0?View.VISIBLE:View.GONE);
        undoSmart.setEnabled(smartToken==null&&!busy&&!closed);
        int choices=smartCount(),unclear=0;
        for(ScanPdf.Page page:pages){SmartFinding found=currentFinding(page);if(found!=null&&found.crop==null)unclear++;}
        smartCrop.setText(smartToken!=null?(runningBatch?"Cancel batch edit":"Cancel smart crop"):choices==0?"Find smart crops":
                "Review "+choices+(choices==1?" crop":" crops"));
        smartCrop.setEnabled(smartToken!=null||hasPages&&!busy&&!closed);
        String note=smartProgress;
        if(smartToken==null&&note==null&&choices+unclear>0)
            note=choices+" suggested"+(unclear==0?"":" · "+unclear+" unclear");
        smartInfo.setVisibility(hasPages&&note!=null?View.VISIBLE:View.GONE);
        smartInfo.setText(note);
    }
    private void smartControl(){
        if(smartToken!=null){cancelSmart();return;}
        if(busy||pages.isEmpty())return;
        if(smartCount()>0)reviewSmartCrops();else findSmartCrops(true);
    }
    private void cancelSmart(){
        if(smartToken==null)return;
        smartToken=null;
        if(smartFuture!=null)smartFuture.cancel(true);
        smartFuture=null;protectingSmartDraft=false;
        smartProgress=(runningBatch?"Batch edit":"Smart crop")+" canceled. Your draft is unchanged.";
        runningBatch=false;render();
    }
    private void findSmartCrops(boolean repeat){
        findSmartCrops(repeat,new ArrayList<>());
    }

    private void findSmartCrops(boolean repeat,List<SmartEdit> batchHistory){
        if(busy||closed||protectingSmartDraft||pages.isEmpty())return;
        if(smartToken!=null){
            if(repeat)return;
            smartToken=null;if(smartFuture!=null)smartFuture.cancel(true);smartFuture=null;
        }
        java.util.LinkedHashMap<ScanPdf.Page,ScanPageTuning.Recipe> entries=new java.util.LinkedHashMap<>();
        for(ScanPdf.Page page:pages)
            if(!manualRecipe.contains(page)&&!page.tuning.cropped()&&currentFinding(page)==null)
                entries.put(page,page.tuning);
        if(repeat)for(ScanPdf.Page page:pages)
            if(!manualRecipe.contains(page)&&!page.tuning.cropped())entries.putIfAbsent(page,page.tuning);

        if(entries.isEmpty()){
            if(repeat){smartProgress="Edited pages stay unchanged.";render();}
            return;
        }
        runSmart("Looking for page edges…",false,()->{
            long deadline=android.os.SystemClock.elapsedRealtime()+DETECTION_MS;
            java.util.LinkedHashMap<ScanPdf.Page,SmartFinding> checked=new java.util.LinkedHashMap<>();
            for(java.util.Map.Entry<ScanPdf.Page,ScanPageTuning.Recipe> entry:entries.entrySet()){
                ScanDocuments.checkInterrupted();
                if(!checked.isEmpty()&&(android.os.SystemClock.elapsedRealtime()>=deadline
                        ||!repeat&&checked.size()>=8))break;
                ScanPdf.Page page=entry.getKey();
                android.graphics.Bitmap photo=page.thumbnail;
                int w=photo.getWidth(),h=photo.getHeight();
                ScanSmartCrop.Crop crop=null;
                if(w>=48&&h>=48&&(long)w*h<=100_000){
                    int[] pixels=new int[w*h];photo.getPixels(pixels,0,w,0,0,w,h);
                    crop=ScanSmartCrop.suggest(pixels,w,h);
                }
                checked.put(page,new SmartFinding(entry.getValue(),crop));
            }
            ScanDocuments.checkInterrupted();
            int deferred=entries.size()-checked.size();
            return new SmartOutcome(()->{
                List<SmartEdit> automatic=new ArrayList<>();
                for(java.util.Map.Entry<ScanPdf.Page,SmartFinding> entry:checked.entrySet()){
                    ScanPdf.Page page=entry.getKey();
                    SmartFinding found=entry.getValue();
                    if(pages.contains(page)&&page.tuning==found.base&&!manualRecipe.contains(page)){
                        smartFindings.put(page,found);
                        if(!repeat&&!busy&&photo==null&&found.crop!=null&&found.crop.canApplyAutomatically()){
                            ScanPageTuning.Recipe next=found.crop.applyTo(found.base,true);
                            if(next!=found.base)automatic.add(new SmartEdit(page,found.base,next));
                        }
                    }
                }
                Runnable next=(!repeat&&deferred>0)?()->findSmartCrops(false,batchHistory):null;
                smartProgress=repeat&&deferred>0?deferred+" not checked yet. Choose Find smart crops to continue.":null;
                if(automatic.isEmpty()){
                    render();
                    if(next!=null)next.run();
                }else prepareSmartEdits(automatic,false,batchHistory,next);
            },()->{});
        });
    }
    private void reviewSmartCrops(){
        if(busy||smartToken!=null||smartReview!=null)return;
        List<ScanSmartCropReview.Suggestion> choices=new ArrayList<>();
        int unclear=0,protectedCount=0,unprocessed=0;
        for(int i=0;i<pages.size();i++){
            ScanPdf.Page page=pages.get(i);
            SmartFinding found=currentFinding(page);
            if(manualRecipe.contains(page)||page.tuning.cropped())protectedCount++;
            else if(found==null)unprocessed++;
            else if(found.crop==null)unclear++;
            else choices.add(new ScanSmartCropReview.Suggestion(page,i+1,found.base,found.crop));
        }
        if(choices.isEmpty())return;
        smartReview=ScanSmartCropReview.create(this,choices,unclear,protectedCount,unprocessed,
                this::applySmartCrops,()->smartReview=null);
        smartReview.show();
    }
    private void applySmartCrops(List<ScanSmartCropReview.Suggestion> choices,boolean withCleanup){
        if(busy||smartToken!=null||closed)return;
        List<SmartEdit> edits=new ArrayList<>();
        for(ScanSmartCropReview.Suggestion option:choices)
            if(pages.contains(option.page)&&option.page.tuning==option.before&&!manualRecipe.contains(option.page)){
                ScanPageTuning.Recipe next=option.crop.applyTo(option.before,withCleanup);
                if(next!=option.before)edits.add(new SmartEdit(option.page,option.before,next));
            }
        prepareSmartEdits(edits,false);
    }
    private void undoSmartBatch(){
        if(busy||smartToken!=null||closed)return;
        List<SmartEdit> undo=new ArrayList<>();
        for(SmartEdit original:lastSmartBatch)
            if(pages.contains(original.page)&&original.page.tuning==original.target)
                undo.add(new SmartEdit(original.page,original.target,original.source));
        prepareSmartEdits(undo,true);
    }
    private void prepareSmartEdits(List<SmartEdit> edits,boolean undo){
        prepareSmartEdits(edits,undo,null,null);
    }

    private void prepareSmartEdits(List<SmartEdit> edits,boolean undo,List<SmartEdit> batchHistory,Runnable continuation){
        if(edits.isEmpty()){smartProgress="No matching pages changed.";render();return;}
        runSmart(undo?"Restoring page previews…":"Preparing the cropped page previews…",true,()->{
            List<android.graphics.Bitmap> previews=new ArrayList<>();
            boolean ready=false;
            long bytes=0,deadline=android.os.SystemClock.elapsedRealtime()+PREVIEW_MS;
            Runnable discard=()->{
                for(int i=0;i<previews.size();i++)
                    if(previews.get(i)!=edits.get(i).page.thumbnail)previews.get(i).recycle();
            };
            try{
                for(SmartEdit change:edits){
                    ScanDocuments.checkInterrupted();
                    if(android.os.SystemClock.elapsedRealtime()>=deadline)
                        throw new IOException("Preparing these pages took too long. No changes were applied. Try fewer pages.");
                    android.graphics.Bitmap next=ScanPdf.applyTuning(change.page.thumbnail,change.target);
                    previews.add(next);
                    if(next!=change.page.thumbnail)bytes+=next.getAllocationByteCount();
                    if(bytes>PREVIEW_BYTES)throw new IOException("Too many previews at once. No changes were applied. Try fewer pages.");
                    if(android.os.SystemClock.elapsedRealtime()>=deadline)
                        throw new IOException("Preparing these pages took too long. No changes were applied. Try fewer pages.");
                }
                ScanDocuments.checkInterrupted();ready=true;
                return new SmartOutcome(()->{
                    for(SmartEdit change:edits)if(!pages.contains(change.page)||change.page.tuning!=change.source){
                        discard.run();smartProgress="A page changed. Crops were not applied.";render();return;
                    }
                    for(int i=0;i<edits.size();i++){
                        SmartEdit change=edits.get(i);
                        change.page.installAdjustment(change.target,previews.get(i));
                        smartFindings.remove(change.page);
                        if(undo)manualRecipe.add(change.page);
                    }
                    if(batchHistory!=null)batchHistory.addAll(edits);
                    lastSmartBatch=undo?Collections.emptyList():batchHistory==null?edits:new ArrayList<>(batchHistory);
                    int updated=batchHistory==null?edits.size():batchHistory.size();
                    dirty=true;
                    smartProgress=(undo?"Restored ":"Applied crops to ")+updated+(updated==1?" page.":" pages.");
                    render();
                    if(continuation!=null)continuation.run();
                },discard);
            }finally{if(!ready)discard.run();}
        });
    }
    private void runSmart(String progress,boolean protect,SmartWork work){
        if(smartToken!=null||closed)return;
        Object token=new Object();smartToken=token;protectingSmartDraft=protect;smartProgress=progress;updateControls();
        smartFuture=worker.submit(()->{
            SmartOutcome result=null;String issue=null;
            try{result=work.work();}
            catch(OutOfMemoryError unavailable){issue="Not enough memory for these previews. Your draft is unchanged.";}
            catch(Exception unavailable){issue=message(unavailable,"The scan operation could not finish. Your draft is unchanged.");}
            SmartOutcome answer=result;String problem=issue;
            runOnUiThread(()->{
                if(closed||isFinishing()||smartToken!=token){if(answer!=null)answer.discard.run();return;}
                smartToken=null;smartFuture=null;protectingSmartDraft=false;runningBatch=false;
                smartProgress=problem;
                if(answer!=null)answer.use.run();else render();
            });
        });
    }
    private void adjustPage(ScanPdf.Page page,int number){
        if(busy||markEditor!=null||adjustment!=null)return;
        adjustment=new ScanAdjustDialog(this,theme,page,number,worker,recipe->{
            if(!pages.contains(page))return;
            page.adjust(recipe);discardBatchRecord(page);manualRecipe.add(page);smartFindings.remove(page);dirty=true;render();
            status.setText("Page "+number+" adjustments applied to PDF and text extraction.");
        },()->adjustment=null);
        adjustment.show();
    }
    private void remove(int index){
        ScanPdf.Page removed=pages.remove(index);forgetPageEdits(removed);
        dirty=true;render();
        worker.execute(removed.source::delete);
    }
    private void forgetPageEdits(ScanPdf.Page page){
        discardBatchRecord(page);manualRecipe.remove(page);smartFindings.remove(page);
        if(!lastSmartBatch.isEmpty()){
            List<SmartEdit> remaining=new ArrayList<>(lastSmartBatch);
            remaining.removeIf(edit->edit.page==page);lastSmartBatch=remaining;
        }
    }
    private void updateControls(){
        boolean ready=cameraReturn.ready()&&workspace!=null&&!busy&&!protectingSmartDraft&&photo==null;
        boolean add=ready&&pages.size()<ScanDocuments.MAX_PAGES;
        take.setEnabled(add);take.setAlpha(add?1f:.55f);insert.setEnabled(add);
        options.setEnabled(ready);
        if(resumeDraft!=null)resumeDraft.setEnabled(ready);
        batchButton.setVisibility(pages.isEmpty()?View.GONE:View.VISIBLE);
        batchButton.setEnabled(ready);
        openSaved.setEnabled(!busy&&!protectingSmartDraft&&savedCopy!=null);
        save.setVisibility(pages.isEmpty()?View.GONE:View.VISIBLE);
        save.setEnabled(ready&&smartToken==null&&!pages.isEmpty());save.setAlpha(save.isEnabled()?1f:.52f);
        emptyDrafts.setEnabled(ready);
        if(list!=null)for(int i=0;i<list.getChildCount();i++)if(list.getChildAt(i) instanceof PageRow)
            ((PageRow)list.getChildAt(i)).enabled(!busy&&!protectingSmartDraft);
        updateSmartControls();
        if(cancelRecognition!=null){
            cancelRecognition.setVisibility(recognition==null?View.GONE:View.VISIBLE);
            cancelRecognition.setEnabled(recognition!=null&&!recognition.canceled());
        }
    }
    private void takePhoto(){takePhoto(null);}
    private void retakePhoto(ScanPdf.Page original){
        ScanPageReplacement<ScanPdf.Page> target=ScanPageReplacement.track(pages,original);
        if(target!=null)takePhoto(target);
    }
    private void takePhoto(ScanPageReplacement<ScanPdf.Page> replacement){
        if(busy||photo!=null||protectingSmartDraft||workspace==null||!cameraReturn.ready()
                ||(replacement==null?pages.size()>=ScanDocuments.MAX_PAGES:!replacement.valid(pages)))return;
        Intent camera=ScanDocuments.camera(this);
        if(camera==null){status.setText(R.string.ui_no_trusted_system_camera_is_available_choose_an_image_instead);return;}
        try{
            photo=ScanCaptureProvider.create(this);cameraReplacement=replacement;
            camera.putExtra(MediaStore.EXTRA_OUTPUT,photo).addFlags(GRANTS);
            camera.setClipData(ClipData.newRawUri("Scan camera slot",photo));
            if(!open(camera,CAPTURE))releasePhoto(photo);
        }catch(IOException failure){status.setText(R.string.ui_could_not_create_a_private_camera_slot);}
    }
    private void releasePhoto(Uri uri){
        if(uri==null||!uri.equals(photo))return;
        photo=null;cameraReplacement=null;abandonedCameraRetake=false;cameraReturn.clear();
        try{
            File slot=ScanCaptureProvider.slot(this,uri);
            revokeUriPermission(uri,GRANTS);slot.delete();
        }catch(IOException invalid){/* never delete any other file */}
        updateControls();
    }

    private void cameraResult(int outcome){
        if(photo==null)return;
        // Only one system result per slot. In particular, a later callback must not discard an
        // already-confirmed capture that is waiting for a workspace or being checked.
        if(cameraReturn.confirmed())return;
        if(outcome!=RESULT_OK){
            if(cameraReturn.ready())busy=false;
            releasePhoto(photo);
            status.setText(R.string.ui_canceled_originals_were_not_changed);
            return;
        }
        cameraReturn.returned();
        revokeUriPermission(photo,GRANTS);
        if(cameraReturn.ready())acceptReturnedPhoto();
    }

    private void acceptReturnedPhoto(){
        final Uri slot=photo;
        if(workspace==null||!cameraReturn.begin(slot!=null))return;
        final ScanPageReplacement<ScanPdf.Page> replacement=cameraReplacement;
        if(abandonedCameraRetake||(replacement!=null&&!replacement.valid(pages))){
            boolean reopened=abandonedCameraRetake;
            busy=false;releasePhoto(slot);
            status.setText(reopened?"Retake not applied after the scanner reopened. The saved draft was not changed.":
                    "The page changed. No retake was applied.");
            return;
        }
        if(replacement==null&&pages.size()>=ScanDocuments.MAX_PAGES){
            busy=false;releasePhoto(slot);status.setText("The scan already has "+ScanDocuments.MAX_PAGES+" pages.");return;
        }
        // Before a reviewed swap, the image is always a separate private snapshot.
        final long remaining=replacement==null?ScanDocuments.MAX_DRAFT_SOURCE-sourceBytes():replacementRoom(replacement);
        runTask("Checking the captured photo…",()->{
            try(InputStream input=getContentResolver().openInputStream(slot)){
                ScanPdf.Page prepared=ScanDocuments.snapshot(input,workspace,remaining);
                return ()->{
                    if(!slot.equals(photo)){dropReplacement(prepared);return;}
                    releasePhoto(slot);
                    if(replacement!=null){reviewReplacement(replacement,prepared);return;}
                    pages.add(prepared);dirty=true;render();status.setText(R.string.ui_photo_added);
                    findSmartCrops(false);
                };
            }catch(Exception invalid){
                return ()->{releasePhoto(slot);status.setText(message(invalid,"Camera output unavailable.")
                        +(replacement==null?"":" The current page is unchanged."));};
            }
        });
    }
    private long replacementRoom(ScanPageReplacement<ScanPdf.Page> target){
        return ScanPageReplacement.remaining(sourceBytes(),target.original.sourceLength,ScanDocuments.MAX_DRAFT_SOURCE);
    }
    private void pickReplacement(ScanPdf.Page original){
        if(busy||protectingSmartDraft||photo!=null||workspace==null||replacementReview!=null)return;
        ScanPageReplacement<ScanPdf.Page> target=ScanPageReplacement.track(pages,original);
        if(target==null)return;
        pickerReplacement=target;abandonedPickerRetake=false;
        if(!open(ToolInputPicker.pick(this,PAGE_IMAGES,1,lastImageFolder,
                ScanDocuments.pagePicker(this)!=null),REPLACE_LOCAL))pickerReplacement=null;
    }
    private void finishReplacementPicker(int request,int outcome,Intent result){
        final ScanPageReplacement<ScanPdf.Page> target=pickerReplacement;
        pickerReplacement=null;
        // If Android recreated the Activity it cannot prove this result targets the same old page.
        if(target==null){
            if(abandonedPickerRetake&&!busy)status.setText(
                    "Replacement not applied after the scanner reopened. The saved draft was not changed.");
            return;
        }
        busy=false;updateControls();
        if(!target.valid(pages)){
            target.cancel();status.setText(R.string.ui_the_page_changed_no_replacement_was_applied);return;
        }
        if(request==REPLACE_LOCAL&&ToolInputPicker.requestedAndroidFiles(outcome,result)){
            Intent picker=ScanDocuments.pagePicker(this);
            if(picker==null){target.cancel();status.setText(
                    "No trusted local Files picker is available. The current page is unchanged.");return;}
            picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,false);
            pickerReplacement=target;
            if(!open(picker,REPLACE_PROVIDER)){pickerReplacement=null;target.cancel();}
            return;
        }
        if(outcome!=RESULT_OK){
            target.cancel();status.setText(R.string.ui_no_replacement_applied_the_current_page_is_unchanged);return;
        }
        final long remaining=replacementRoom(target);
        final Uri uri;
        final ToolInputPicker.Selection local;
        try{
            if(request==REPLACE_LOCAL){
                List<ToolInputPicker.Selection> selected=ToolInputPicker.readResult(result,PAGE_IMAGES,1);
                local=selected.size()==1?selected.get(0):null;uri=null;
            }else{
                if(result!=null&&result.getClipData()!=null&&result.getClipData().getItemCount()>1)
                    throw new IOException("Choose one image for this page.");
                List<Uri> selections=photos(result,2);
                uri=selections.size()==1?selections.get(0):null;local=null;
            }
        }catch(IOException invalid){
            target.cancel();status.setText(R.string.ui_that_image_is_unavailable_the_current_page_is_unchanged);return;
        }
        if(local==null&&uri==null){
            target.cancel();status.setText(R.string.ui_no_image_selected_the_current_page_is_unchanged);return;
        }
        runTask("Checking the replacement image…",()->{
            try{
                ScanPdf.Page prepared=local!=null?ScanDocuments.importPageLocal(local,workspace,remaining):
                        ScanDocuments.importPageImage(this,uri,workspace,remaining);
                return ()->{if(local!=null)lastImageFolder=new File(local.path).getParent();reviewReplacement(target,prepared);};
            }catch(Exception invalid){
                return ()->{target.cancel();status.setText(message(invalid,"Could not open this image.")
                        +" The current page is unchanged.");};
            }
        });
    }
    private void reviewReplacement(ScanPageReplacement<ScanPdf.Page> target,ScanPdf.Page candidate){
        if(!target.valid(pages)||replacementReview!=null){
            target.cancel();dropReplacement(candidate);status.setText(R.string.ui_replacement_not_applied_the_current_draft_is_unchanged);return;
        }
        AppSheet sheet=new AppSheet(this,"Review replacement for page "+target.number());
        replacementReview=sheet;
        LinearLayout previews=new LinearLayout(this);
        replacementPreview(sheet,previews,"Current",target.original);
        replacementPreview(sheet,previews,"New image",candidate);
        sheet.content.addView(previews);
        sheet.content.addView(sheet.text("The new image keeps this page's place. Crop and rotation start fresh for its new framing.",13,theme.muted));
        boolean hasCleanup=target.original.tuning.mode!=ScanPageTuning.Mode.ORIGINAL,hasMark=target.original.mark!=null;
        boolean hasEdits=hasCleanup||hasMark;
        android.widget.CheckBox keep=new android.widget.CheckBox(this);
        keep.setTextColor(theme.ink);keep.setMinHeight(dp(48));
        keep.setText(hasCleanup&&hasMark?"Keep cleanup and visual mark":hasCleanup?"Keep cleanup settings":"Keep visual mark");
        if(hasEdits){
            sheet.content.addView(keep);
            sheet.content.addView(sheet.text("The preview shows the new image before these optional edits.",12,theme.muted));
        }
        else sheet.content.addView(sheet.text("The new image starts with no cleanup or visual mark.",13,theme.muted));
        boolean[] accepted={false};
        sheet.setOnDismissListener(dialog->{
            if(replacementReview==sheet)replacementReview=null;
            if(!accepted[0]){
                target.cancel();dropReplacement(candidate);
                if(!closed)status.setText(R.string.ui_current_page_kept_no_replacement_was_applied);
            }
        });
        sheet.action("Keep current",false,false,null);
        Button replace=sheet.action("Use new image",true,false,null);
        replace.setOnClickListener(view->{
            accepted[0]=true;
            boolean preserve=hasEdits&&keep.isChecked();
            sheet.dismiss();applyReplacement(target,candidate,preserve);
        });
        sheet.show();
    }
    private void replacementPreview(AppSheet sheet,LinearLayout row,String title,ScanPdf.Page page){
        LinearLayout column=column();
        column.setPaddingRelative(dp(4),0,dp(4),dp(6));
        row.addView(column,new LinearLayout.LayoutParams(0,-2,1));
        column.addView(sheet.text(title,13,theme.muted));
        ImageView thumb=new ImageView(this);thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumb.setImageBitmap(page.displayThumbnail());thumb.setRotation(page.quarterTurns*90);
        thumb.setContentDescription(title+" page preview");
        column.addView(thumb,new LinearLayout.LayoutParams(-1,dp(115)));
    }
    private void applyReplacement(ScanPageReplacement<ScanPdf.Page> target,ScanPdf.Page candidate,boolean preserve){
        runTask("Preparing the replacement…",()->{
            try{
                ScanDocuments.checkInterrupted();
                ScanPdf.configureReplacement(target.original,candidate,preserve);
                ScanDocuments.checkInterrupted();
            }catch(Exception|OutOfMemoryError failure){
                return ()->{target.cancel();dropReplacement(candidate);
                    status.setText(R.string.ui_couldn_t_prepare_the_replacement_the_current_page_is_unchanged);};
            }
            return ()->{
                if(!target.commit(pages,candidate)){
                    target.cancel();dropReplacement(candidate);status.setText(R.string.ui_the_page_changed_no_replacement_was_applied);return;
                }
                forgetPageEdits(target.original);
                if(preserve&&!candidate.tuning.unchanged())manualRecipe.add(candidate);
                dirty=true;render();list.smoothScrollToPosition(target.number()-1);
                worker.execute(target.original.source::delete);
                status.setText("Page "+target.number()+" replaced. Saved drafts and original files were not changed.");
            };
        });
    }
    private void dropReplacement(ScanPdf.Page candidate){
        if(!worker.isShutdown())worker.execute(candidate.source::delete);
        // On Activity destruction the private workspace cleanup handles any undelivered candidate.
    }
    private void pickImages(){
        int slots=ScanDocuments.MAX_PAGES-pages.size();
        if(!busy&&slots>0)open(ToolInputPicker.pick(this,PAGE_IMAGES,slots,lastImageFolder,ScanDocuments.pagePicker(this)!=null),IMPORT_LOCAL);
    }
    private void pickProviderImages(){
        if(busy||pages.size()>=ScanDocuments.MAX_PAGES)return;
        Intent picker=ScanDocuments.pagePicker(this);
        if(picker==null){status.setText(R.string.ui_no_trusted_local_files_picker_is_available);return;}open(picker,IMPORT);
    }
    private boolean open(Intent intent,int signal){
        busy=true;updateControls();
        try{startActivityForResult(intent,signal);return true;}
        catch(RuntimeException missing){busy=false;updateControls();status.setText(R.string.ui_android_could_not_open_the_system_activity);return false;}
    }
    private void editMark(ScanPdf.Page page,int number){
        if(busy||markEditor!=null)return;
        markEditor=new ScanMarkEditor(this,theme,page,number,pages.size(),(mark,selected)->{
            if(!pages.contains(page))return false;
            if(!marksFit(mark,selected))return false;
            int count=0;
            for(int i=0;i<pages.size()&&i<selected.length;i++)if(selected[i]){
                pages.get(i).setMark(mark);count++;
            }
            dirty=true;render();
            status.setText(mark==null?"Visual mark removed.":count==1?"Visual mark added to one page."
                    :"Visual mark added to "+count+" pages.");
            return true;
        },this::importMark,this::saveLiftPng,()->markEditor=null);
        markEditor.show();
    }

    private void importMark(boolean lift){
        ScanMarkEditor editor=markEditor;
        if(editor==null||busy)return;
        outstandingMarkImport=editor;liftMarkImport=lift;
        editor.importing(true,lift?"Choose a local photo with a mark you own or may use.":"Choose a local JPEG or PNG.");
        if(!open(ToolInputPicker.pick(this,IMAGES,1,lastImageFolder),IMPORT_MARK_LOCAL)){
            outstandingMarkImport=null;editor.importing(false,"The local Files picker could not open.");
        }
    }

    private void finishMarkImport(int outcome,Intent result){
        ScanMarkEditor editor=outstandingMarkImport;outstandingMarkImport=null;
        boolean lift=liftMarkImport;liftMarkImport=false;
        busy=false;updateControls();
        if(editor==null||editor!=markEditor)return;
        if(outcome!=RESULT_OK||workspace==null){
            editor.importing(false,"No image was imported.");return;
        }
        final ToolInputPicker.Selection selection;
        try{
            List<ToolInputPicker.Selection> files=ToolInputPicker.readResult(result,IMAGES,1);
            if(files.size()!=1){editor.importing(false,"No image was imported.");return;}
            selection=files.get(0);lastImageFolder=new File(selection.path).getParent();
        }catch(IOException malformed){editor.importing(false,"The selected image is no longer available.");return;}
        editor.importing(true,"Checking the local image…");
        runTask("Checking visual mark…",()->{
            ScanPdf.Page asset=null;
            try{
                asset=ScanDocuments.importLocal(selection,workspace);
                android.graphics.Bitmap mark=ScanPdf.markImage(asset);
                return ()->{
                    if(markEditor!=editor){mark.recycle();return;}
                    if(lift)editor.reviewLift(mark);else editor.acceptImage(mark);
                };
            }catch(Exception unavailable){
                return ()->{if(markEditor==editor)editor.importing(false,
                        "Choose a readable JPEG or PNG from local Files.");};
            }finally{if(asset!=null){asset.thumbnail.recycle();asset.source.delete();}}
        });
    }

    private void chooseOcrLanguage(ScanPdf.Page page,int number){
        if(busy||OfflineOcr.unavailable()!=null||textResult!=null)return;
        chooseOcrLanguage(page,number,null);
    }

    private void chooseOcrLanguage(ScanPdf.Page page,int number,OcrReview retry){
        OfflineOcr.Language[] languages=OfflineOcr.Language.values();
        String[] options=new String[languages.length];
        for(int i=0;i<languages.length;i++)options[i]=languages[i].label;
        new AlertDialog.Builder(this).setTitle("Text language for page "+number)
                .setItems(options,(dialog,which)->{
                    OfflineOcr.Language language=languages[which];
                    if(retry!=null&&retry.transcript.changed(retry.editor.getText())){
                        new AlertDialog.Builder(this).setTitle("Read this page again?")
                                .setMessage("If recognition succeeds, it will replace your edits. If it fails or you cancel, your edits stay.")
                                .setNegativeButton("Keep editing",null)
                                .setPositiveButton("Read again",(confirm,button)->extractPage(page,number,language,retry)).show();
                    }else extractPage(page,number,language,retry);
                }).setNegativeButton("Cancel",null).show();
    }

    private void extractPage(ScanPdf.Page page,int number,OfflineOcr.Language language,OcrReview retry){
        if(busy||OfflineOcr.unavailable()!=null||!pages.contains(page)||textResult!=retry)return;
        OcrCancellation operation=new OcrCancellation();
        Object token=retry==null?null:retry.transcript.beginRetry();
        recognition=operation;busy=true;updateControls();
        String reading="Reading page "+number+" in "+language.label+" on this device…";
        status.setText(reading);
        if(retry!=null){retry.updateActions();ocrStatus(reading);}
        active=worker.submit(()->{
            String recognized="",problem=null;
            android.graphics.Bitmap image=null,preview=null;
            try{
                if(operation.begin()){
                    if(ocr==null)ocr=OfflineOcr.load(getApplicationContext());
                    ScanDocuments.checkInterrupted();
                    image=ScanPdf.ocrImage(page);
                    ScanDocuments.checkInterrupted();
                    recognized=OfflineOcr.bounded(ocr.read(image,language));
                    ScanDocuments.checkInterrupted();
                    if(!recognized.trim().isEmpty())try{
                        preview=ScanPdf.ocrReviewPreview(image);
                    }catch(OutOfMemoryError previewOnly){/* Keep usable text if the preview does not fit. */}
                }
            }catch(OutOfMemoryError tooLarge){
                problem="Not enough memory for this page. Try a smaller scan.";
            }catch(Exception failure){
                problem=message(failure,"Offline text recognition could not finish. Try a clearer or smaller image.");
                if(!operation.canceled()&&ocr!=null){
                    OfflineOcr.Session failed=ocr;ocr=null;
                    try{failed.close();}catch(LinkageError|RuntimeException unavailable){/* Next attempt loads a new session. */}
                }
            }finally{
                if(image!=null)image.recycle();operation.end();
                Thread.interrupted(); // The next independent scan task must not inherit a canceled request.
            }
            final String result=recognized,error=problem;
            final android.graphics.Bitmap source=preview;
            runOnUiThread(()->{
                if(closed||isFinishing()||recognition!=operation||textResult!=retry){
                    if(source!=null)source.recycle();return;
                }
                recognition=null;busy=false;updateControls();
                String issue=operation.canceled()?"Text recognition canceled.":error;
                if(issue==null&&result.trim().isEmpty())
                    issue="No readable text found. Try better light, straighten the page, or change the language.";
                if(retry!=null){
                    boolean accepted=retry.transcript.completeRetry(token,issue==null?result:null);
                    retry.updateActions();
                    if(!accepted){
                        if(source!=null)source.recycle();
                        ocrStatus(issue==null?"Recognition did not finish. Your text is unchanged.":issue+" Your text is unchanged.");
                        return;
                    }
                    retry.bindSource(source);retry.showSource(false);
                    retry.restoreRecognized();
                    ocrStatus("New text ready to review. The scan is unchanged.");
                    return;
                }
                if(issue!=null){if(source!=null)source.recycle();ocrStatus(issue);return;}
                status.setText("Page "+number+" text ready to review.");
                textResult=new OcrReview(page,number,result,source);
                textResult.panel.show();
            });
        });
    }

    private void cancelOcr(){
        OcrCancellation work=recognition;
        if(work==null||work.canceled())return;
        work.cancel();updateControls();
        if(textResult!=null)textResult.updateActions();
        ocrStatus("Canceling text recognition. You can keep editing when this page stops.");
    }

    final class OcrReview {
        final ScanTextReview transcript;
        final AppSheet panel;
        final EditText editor;
        final ImageView sourceView;
        final TextView feedback;
        final Button toggle,reset,retry,copy,save,study;
        android.graphics.Bitmap source;
        boolean showingSource;
        int selectionStart,selectionEnd,editorScrollY;

        OcrReview(ScanPdf.Page page,int number,String text,android.graphics.Bitmap preview){
            transcript=new ScanTextReview(text);
            panel=new AppSheet(DocumentScanActivity.this,"Page "+number+" text",true);
            panel.setCanceledOnTouchOutside(false);
            panel.setUserCloseAction(this::close);
            panel.setBackNavigation(()->{close();return true;});
            panel.content.setFocusableInTouchMode(true);
            feedback=panel.text("Compare the page, then correct the text. Nothing is sent online.",13,theme.muted);
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            feedback.setPadding(dp(6),0,dp(6),dp(4));
            panel.content.addView(feedback,new LinearLayout.LayoutParams(-1,-2));

            LinearLayout tools=new LinearLayout(DocumentScanActivity.this);
            toggle=button("Show page",v->showSource(!showingSource));
            reset=button("Reset text",v->{
                if(busy||!transcript.changed(editor().getText()))return;
                new AlertDialog.Builder(DocumentScanActivity.this).setTitle("Reset text?")
                        .setMessage("This restores the last recognized text. It does not run recognition again.")
                        .setNegativeButton("Keep edits",null).setPositiveButton("Reset text",(confirm,choice)->{
                            showSource(false);restoreRecognized();ocrStatus("Recognized text restored.");
                        }).show();
            });
            retry=button("Read again",v->{
                if(recognition!=null){cancelOcr();return;}
                if(!busy)chooseOcrLanguage(page,number,this);
            });
            for(Button item:new Button[]{toggle,reset,retry}){
                item.setTextSize(13);item.setPadding(dp(4),0,dp(4),0);
                tools.addView(item,new LinearLayout.LayoutParams(0,dp(48),1));
            }
            panel.content.addView(tools,new LinearLayout.LayoutParams(-1,-2));

            editor=new EditText(DocumentScanActivity.this);
            editor.setSaveEnabled(false);
            editor.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            editor.setContentDescription("Recognized text, editable");
            editor.setTextColor(theme.ink);editor.setTextSize(16);
            editor.setGravity(Gravity.TOP|Gravity.START);
            editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    |android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            editor.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(OfflineOcr.MAX_TEXT_CHARS)});
            editor.setPadding(dp(12),dp(8),dp(12),dp(8));
            editor.setBackground(AppSheet.shape(theme.chrome,dp(10)));
            editor.setText(text);
            panel.content.addView(editor,new LinearLayout.LayoutParams(-1,0,1));
            sourceView=new ImageView(DocumentScanActivity.this);
            sourceView.setScaleType(ImageView.ScaleType.FIT_CENTER);
            sourceView.setContentDescription("Page "+number+" as read, with crop, cleanup and rotation applied");
            sourceView.setVisibility(View.GONE);
            panel.content.addView(sourceView,new LinearLayout.LayoutParams(-1,0,1));

            study=button("Use text for a study card",v->{
                if(busy)return;
                Intent draft=StudyExcerpt.prepare(DocumentScanActivity.this,editor.getText().toString());
                if(draft==null){ocrStatus("There is no text to use.");return;}
                startActivity(draft);
            });
            panel.content.addView(study,new LinearLayout.LayoutParams(-1,dp(48)));
            copy=panel.action("Copy text",false,false,null);
            save=panel.action("Save TXT",true,false,null);
            copy.setOnClickListener(v->{if(!busy)copyOcr(editor.getText().toString());});
            save.setOnClickListener(v->saveOcr(editor.getText().toString()));
            panel.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                    |android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            panel.setOnDismissListener(ignored->{
                bindSource(null);
                if(textResult==this){
                    textResult=null;
                    if(recognition!=null)cancelOcr();
                }
            });
            bindSource(preview);
            if(preview==null)feedback.setText(R.string.ui_page_preview_unavailable_you_can_still_review_and_save_the);
            panel.content.requestFocus();
            updateActions();
        }

        private EditText editor(){return editor;}

        void restoreRecognized(){
            editor.setText(transcript.original());editor.setSelection(0);editor.scrollTo(0,0);
        }

        void bindSource(android.graphics.Bitmap replacement){
            sourceView.setImageBitmap(replacement);
            // Replacing the view also releases its old drawable. Let the VM reclaim the old bitmap
            // after Android's renderer has finished drawing it.
            source=replacement;
            toggle.setEnabled(source!=null);
        }

        void showSource(boolean show){
            boolean open=show&&source!=null;
            if(open==showingSource)return;
            showingSource=open;
            if(showingSource){
                selectionStart=editor.getSelectionStart();selectionEnd=editor.getSelectionEnd();editorScrollY=editor.getScrollY();
                editor.clearFocus();
                android.view.inputmethod.InputMethodManager keyboard=getSystemService(android.view.inputmethod.InputMethodManager.class);
                if(keyboard!=null)keyboard.hideSoftInputFromWindow(editor.getWindowToken(),0);
                panel.content.requestFocus();
            }
            editor.setVisibility(showingSource?View.GONE:View.VISIBLE);
            sourceView.setVisibility(showingSource?View.VISIBLE:View.GONE);
            toggle.setText(showingSource?"Show text":"Show page");
            if(!showingSource){
                int length=editor.length();
                if(selectionStart>=0&&selectionEnd>=0)editor.setSelection(Math.min(length,selectionStart),Math.min(length,selectionEnd));
                editor.scrollTo(0,editorScrollY);
            }
        }

        void updateActions(){
            retry.setText(recognition!=null?"Cancel reading":"Read again");
            retry.setEnabled(recognition!=null?!recognition.canceled():!busy);
            reset.setEnabled(!busy);copy.setEnabled(!busy);save.setEnabled(!busy);study.setEnabled(!busy);
            editor.setEnabled(!busy);
        }

        void close(){
            if(recognition!=null){cancelOcr();return;}
            if(busy)return;
            if(!transcript.changed(editor.getText())){panel.dismiss();return;}
            new AlertDialog.Builder(DocumentScanActivity.this).setTitle("Close the text review?")
                    .setMessage("Edits still in this review will be discarded. Saved copies and the scan stay as they are.")
                    .setNegativeButton("Keep editing",null).setPositiveButton("Close review",(dialog,choice)->panel.dismiss()).show();
        }
    }

    private void copyOcr(String text){
        if(text.trim().isEmpty()){ocrStatus("There is no text to copy.");return;}
        ClipboardManager clipboard=getSystemService(ClipboardManager.class);
        if(clipboard==null){ocrStatus("Clipboard unavailable.");return;}
        ClipData clip=ClipData.newPlainText("Recognized text",text);
        if(android.os.Build.VERSION.SDK_INT>=33){
            PersistableBundle sensitive=new PersistableBundle();
            sensitive.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE,true);
            clip.getDescription().setExtras(sensitive);
        }
        clipboard.setPrimaryClip(clip);
        ocrStatus("Text copied.");
    }

    private void ocrStatus(String text){
        if(textResult!=null)textResult.feedback.setText(text);
        status.setText(text);
    }

    private void saveOcr(String text){
        if(busy)return;
        if(text.trim().isEmpty()||text.length()>OfflineOcr.MAX_TEXT_CHARS){ocrStatus("Enter a non-empty text result.");return;}
        Intent picker=ScanDocuments.textPicker(this);
        if(picker==null){ocrStatus("No trusted local Files picker is available.");return;}
        pendingRecognizedText=text;
        if(!open(picker,CREATE_TEXT)){pendingRecognizedText=null;ocrStatus("Android could not open the local Files picker.");}
        if(textResult!=null)textResult.updateActions();
    }

    private void completeOcrSave(int outcome,Intent result){
        String edited=pendingRecognizedText;pendingRecognizedText=null;
        busy=false;updateControls();
        if(textResult!=null)textResult.updateActions();
        Uri uri=result==null?null:result.getData();
        if(outcome!=RESULT_OK||uri==null){
            ocrStatus(textResult!=null?"Text not saved. Your edits are still here.":"Text not saved.");
            return;
        }
        if(edited==null){ocrStatus("The text result expired. Extract it again.");return;}
        ocrStatus("Verifying the local TXT copy…");
        runTask("Verifying the local TXT copy…",()->{
            try{
                String filename=ScanDocuments.publishText(getApplicationContext(),uri,edited);
                return ()->{if(textResult!=null)textResult.updateActions();ocrStatus("Saved and verified: "+filename);};
            }catch(Exception failure){
                return ()->{if(textResult!=null)textResult.updateActions();
                    ocrStatus(message(failure,"Could not save this TXT copy.")+" The original scan is unchanged.");};
            }
        });
        if(textResult!=null)textResult.updateActions();
    }

    private void saveLiftPng(android.graphics.Bitmap reviewed){
        ScanMarkEditor editor=markEditor;
        if(editor==null||busy)return;
        Intent picker=ScanDocuments.pngPicker(this);
        if(picker==null){editor.savingLift(false,"No trusted local Files picker is available.");return;}
        pendingLiftEditor=editor;pendingLiftPng=reviewed;
        editor.savingLift(true,"Choose a location for the local PNG copy.");
        if(!open(picker,SAVE_LIFT)){
            pendingLiftEditor=null;pendingLiftPng=null;
            editor.savingLift(false,"The local Files picker could not open.");
        }
    }
    private void finishLiftSave(int outcome,Intent result){
        ScanMarkEditor editor=pendingLiftEditor;pendingLiftEditor=null;
        android.graphics.Bitmap image=pendingLiftPng;pendingLiftPng=null;
        busy=false;updateControls();
        if(editor==null||image==null||editor!=markEditor){
            if(outcome==RESULT_OK)status.setText(R.string.ui_the_mark_draft_expired_no_pixels_were_written_files_may);
            return;
        }
        Uri destination=result==null?null:result.getData();
        if(outcome!=RESULT_OK||destination==null){
            editor.savingLift(false,"No PNG copy was saved.");return;
        }
        runTask("Saving the local PNG copy…",()->{
            String notice;
            try{
                byte[] png=ScanLiftPng.encode(image);
                String name=ScanLiftPng.publish(getApplicationContext(),destination,png);
                notice="Saved and verified: "+name+". Import this PNG to use it in another scan.";
            }catch(Exception failure){
                notice=message(failure,"The PNG could not be saved. Check the selected copy in Files.");
            }
            String feedback=notice;
            return ()->{if(markEditor==editor)editor.savingLift(false,feedback);status.setText(feedback);};
        });
    }

    private void savePdf(){
        if(smartToken!=null)return;
        if(busy||pages.isEmpty()||workspace==null)return;
        AppSheet sheet=new AppSheet(this,"Save PDF copy");
        List<ScanPdf.Page> source=new ArrayList<>(pages);
        boolean[] exportPages=new boolean[source.size()];
        java.util.Arrays.fill(exportPages,true);
        Button pageChoice=DesignSystem.action(this,theme,false);
        GroupedSurface.bind(pageChoice,sheet.theme,GroupedSurface.SINGLE,false);
        pageChoice.setText(getString(R.string.scan_ui_export_all,source.size()));
        pageChoice.setOnClickListener(view->selectExportPages(source,exportPages,()->{
            int count=0;for(boolean selected:exportPages)if(selected)count++;
            pageChoice.setText(getString(count==source.size()?R.string.scan_ui_export_all:R.string.scan_ui_export_selected,count));
        }));
        sheet.content.addView(pageChoice);
        android.widget.Spinner paper=exportChoice(sheet,"Paper size",ScanExportPlan.Paper.values(),0);
        android.widget.Spinner quality=exportChoice(sheet,"Image detail",ScanExportPlan.Quality.values(),1);
        android.widget.CheckBox wide=new android.widget.CheckBox(this);
        wide.setMinHeight(dp(48));wide.setText(R.string.ui_landscape);wide.setTextColor(theme.ink);
        sheet.content.addView(wide);
        String ocrUnavailable=OfflineOcr.unavailable();
        android.widget.Spinner format=ocrUnavailable==null?exportChoice(sheet,"PDF format",
                new String[]{"Image PDF","Searchable PDF · English","Searchable PDF · Bengali (বাংলা)"},0):null;
        if(format!=null)sheet.content.addView(sheet.text(
                "Searchable PDFs add an invisible text layer offline. Use one recognition language per export. "
                +"The scan and visual marks look the same. Marks do not redact underlying text.",13,theme.muted));
        else sheet.content.addView(sheet.text(ocrUnavailable,13,theme.muted));
        sheet.content.addView(sheet.text("The scan stays unchanged. Visual marks keep their shape; their position can shift when paper size changes.",13,theme.muted));
        sheet.action("Cancel",false,false,null);
        Button choose=sheet.action("Choose location",true,false,null);
        choose.setOnClickListener(v->{
            if(!source.equals(pages)){sheet.dismiss();status.setText(R.string.scan_ui_pages_changed);return;}
            List<ScanPdf.Page> selectedPages=new ArrayList<>();
            for(int i=0;i<source.size();i++)if(exportPages[i])selectedPages.add(source.get(i));
            if(selectedPages.isEmpty())return;
            ScanExportPlan plan=ScanExportPlan.create("",selectedPages.size(),
                    (ScanExportPlan.Paper)paper.getSelectedItem(),(ScanExportPlan.Quality)quality.getSelectedItem(),wide.isChecked());
            int selected=format==null?0:format.getSelectedItemPosition();
            OfflineOcr.Language language=selected==1?OfflineOcr.Language.ENGLISH:
                    selected==2?OfflineOcr.Language.BENGALI:null;
            sheet.dismiss();stagePdf(plan,language,selectedPages);
        });
        sheet.show();
    }
    private AppSheet selectExportPages(List<ScanPdf.Page> source,boolean[] chosen,Runnable applied){
        AppSheet picker=new AppSheet(this,getString(R.string.scan_ui_pick_pages));
        boolean[] draft=chosen.clone();
        List<android.widget.CheckBox> boxes=new ArrayList<>();
        Button all=DesignSystem.action(this,picker.theme,false);
        picker.content.addView(all);
        Runnable updateAll=()->{
            boolean every=true;
            for(boolean selected:draft)if(!selected){every=false;break;}
            all.setText(every?R.string.scan_ui_clear_pages:R.string.scan_ui_select_all);
        };
        picker.action(getString(android.R.string.cancel),false,false,null);
        Button use=picker.action(getString(R.string.scan_ui_use_selection),true,false,()->{
            System.arraycopy(draft,0,chosen,0,draft.length);
            applied.run();
        });
        for(int i=0;i<source.size();i++){
            int index=i;
            android.widget.CheckBox box=new android.widget.CheckBox(this);
            box.setText(getString(R.string.scan_ui_page_number,i+1));
            box.setTextColor(picker.theme.ink);
            box.setMinHeight(dp(48));
            android.graphics.drawable.BitmapDrawable preview=new android.graphics.drawable.BitmapDrawable(getResources(),source.get(i).displayThumbnail());
            preview.setBounds(0,0,dp(42),dp(42));
            box.setCompoundDrawablesRelative(null,null,preview,null);
            box.setCompoundDrawablePadding(dp(8));
            box.setChecked(draft[i]);
            box.setOnCheckedChangeListener((button,selected)->{
                draft[index]=selected;
                boolean any=false;for(boolean item:draft)if(item){any=true;break;}
                use.setEnabled(any);
                updateAll.run();
            });
            boxes.add(box);
            picker.content.addView(box);
        }
        all.setOnClickListener(view->{
            boolean every=true;for(boolean selected:draft)if(!selected){every=false;break;}
            for(android.widget.CheckBox box:boxes)box.setChecked(!every);
        });
        updateAll.run();
        picker.show();
        return picker;
    }

    private android.widget.Spinner exportChoice(AppSheet sheet,String label,Object[] options,int selected){
        TextView title=sheet.text(label,13,theme.muted);
        title.setPadding(0,dp(8),0,0);sheet.content.addView(title);
        android.widget.Spinner choice=new android.widget.Spinner(this);
        android.widget.ArrayAdapter<Object> adapter=new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        choice.setAdapter(adapter);choice.setSelection(selected);choice.setContentDescription(label);
        sheet.content.addView(choice,new LinearLayout.LayoutParams(-1,dp(48)));
        return choice;
    }
    private void stagePdf(ScanExportPlan plan,OfflineOcr.Language language,List<ScanPdf.Page> selectedPages){
        if(busy||pages.isEmpty()||workspace==null)return;
        Intent picker=ScanDocuments.picker(this,true);
        if(picker==null){status.setText(R.string.ui_no_trusted_local_files_picker_is_available);return;}
        List<ScanPdf.Page> snapshot=new ArrayList<>(selectedPages);
        final boolean allPages=snapshot.equals(pages);
        if(language==null){
            runTask("Building and verifying "+plan.count()+(plan.count()==1?" PDF page…":" PDF pages…"),()->{
                File staged=ScanPdf.stage(snapshot,workspace,plan);
                return ()->offerStagedPdf(staged,allPages,null,picker);
            });
            return;
        }
        OcrCancellation operation=new OcrCancellation();
        recognition=operation;busy=true;updateControls();
        status.setText("Reading "+plan.count()+(plan.count()==1?" page":" pages")+" offline for a searchable PDF…");
        active=worker.submit(()->{
            ScanPdf.Staged staged=null;
            String problem=null;
            try{
                if(operation.begin()){
                    OfflineOcr.Session engine=OfflineOcr.load(getApplicationContext());
                    try{staged=ScanPdf.stage(snapshot,workspace,plan,engine,language);}
                    finally{engine.close();}
                }
            }catch(Exception failure){
                problem=message(failure,"Could not add searchable text. The draft is unchanged.");
            }finally{
                operation.end();
                Thread.interrupted(); // Do not cancel the next scanner task.
            }
            ScanPdf.Staged result=staged;
            String error=problem;
            runOnUiThread(()->{
                if(closed||isFinishing()||recognition!=operation)return;
                recognition=null;busy=false;updateControls();
                if(operation.canceled()||error!=null||result==null){
                    if(result!=null)worker.execute(result.file::delete);
                    status.setText(operation.canceled()?"Searchable PDF canceled. The draft is unchanged.":
                            error!=null?error:"Could not add searchable text. The draft is unchanged.");
                    return;
                }
                String note="Searchable text: "+result.pagesWithText+" of "+plan.count()+" pages."
                        +(result.pagesWithText<plan.count()?" No readable text was found on the other pages.":"");
                offerStagedPdf(result.file,allPages,note,picker);
            });
        });
    }
    private void offerStagedPdf(File staged,boolean allPages,String note,Intent picker){
        pdf=staged;fullPdfDraft=allPages;pendingPdfTextNote=note;
        if(note!=null)status.setText(note+" Choose a location for the PDF copy.");
        if(!open(picker,CREATE))discardPdf();
    }
    private void openSavedCopy(){
        ScanDocuments.Published current=savedCopy;
        if(busy||current==null)return;
        if(current.readable&&checkUriPermission(current.uri,android.os.Process.myPid(),android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)==android.content.pm.PackageManager.PERMISSION_GRANTED){
            startActivity(FileViewerActivity.scannerCopyIntent(this,current));return;
        }
        openSaved.setVisibility(View.GONE);
        status.setText(R.string.ui_this_saved_copy_is_no_longer_available_here_open_it);
    }
    private void discardPdf(){File stale=pdf;pdf=null;fullPdfDraft=false;pendingPdfTextNote=null;if(stale!=null)worker.execute(stale::delete);}

    @Override protected void onActivityResult(int request,int outcome,Intent result){
        super.onActivityResult(request,outcome,result);
        if(request==REPLACE_LOCAL||request==REPLACE_PROVIDER){finishReplacementPicker(request,outcome,result);return;}
        if(request==SAVE_LIFT){finishLiftSave(outcome,result);return;}
        if(request==IMPORT_MARK_LOCAL){finishMarkImport(outcome,result);return;}
        if(request==IMPORT_LOCAL){
            if(ToolInputPicker.requestedAndroidFiles(outcome,result)){
                if(!cameraReturn.ready()&&busy){returningAndroidFiles=true;return;}
                busy=false;updateControls();pickProviderImages();
            }else finishLocalImport(outcome,result);
            return;
        }
        if(request==CREATE_TEXT){completeOcrSave(outcome,result);return;}
        if(request==CAPTURE){cameraResult(outcome);return;}
        if(request!=IMPORT&&request!=CREATE)return;
        busy=false;updateControls();
        if(outcome!=RESULT_OK){
            if(request==CREATE)discardPdf();
            status.setText(R.string.ui_canceled_originals_were_not_changed);return;
        }
        if(!cameraReturn.ready()||workspace==null){status.setText(R.string.ui_the_draft_expired_try_again);return;}
        if(request==IMPORT){
            int slots=ScanDocuments.MAX_PAGES-pages.size();
            List<Uri> selected=photos(result,slots);
            if(selected.isEmpty()){status.setText(R.string.ui_no_images_selected_or_the_page_limit_was_reached);return;}
            final long occupied=sourceBytes();
            runTask("Checking the selected images…",()->acceptBatch(
                    readBatch(selected,occupied,(image,room)->ScanDocuments.importPageImage(this,image,workspace,room)),selected.size()));
        }else{
            Uri destination=result==null?null:result.getData();
            File staged=pdf;pdf=null;final boolean allPages=fullPdfDraft;fullPdfDraft=false;
            String textNote=pendingPdfTextNote;pendingPdfTextNote=null;
            if(destination==null||staged==null){
                if(staged!=null)worker.execute(staged::delete);status.setText(R.string.ui_the_pdf_draft_expired_save_again);return;
            }
            runTask("Saving and verifying the PDF copy…",()->{
                try{
                    ScanDocuments.Published copy=ScanDocuments.publish(this,destination,staged);
                    return ()->{
                        if(allPages)dirty=false;
                        savedCopy=copy;
                        openSaved.setEnabled(copy.readable);openSaved.setVisibility(copy.readable?View.VISIBLE:View.GONE);
                        status.setText("Saved and verified: "+copy.name+(textNote==null?"":" "+textNote));
                    };
                }catch(Exception failure){
                    throw new IOException(message(failure,"The PDF could not be saved.")
                            +" Originals are unchanged. Check the chosen copy if it was created.",failure);
                }finally{staged.delete();}
            });
        }
    }
    private void finishLocalImport(int outcome,Intent result){
        if(outcome==RESULT_OK&&!cameraReturn.ready()&&busy){returningLocalImport=result;return;}
        if(!cameraReturn.ready()&&busy)return;
        busy=false;updateControls();
        if(outcome!=RESULT_OK){status.setText(R.string.ui_no_images_added_the_draft_is_unchanged);return;}
        if(workspace==null){status.setText(R.string.ui_the_draft_expired_choose_the_images_again);return;}
        final List<ToolInputPicker.Selection> selected;
        try{selected=ToolInputPicker.readResult(result,PAGE_IMAGES,ScanDocuments.MAX_PAGES-pages.size());}
        catch(IOException invalid){status.setText(R.string.ui_the_selected_images_are_unavailable_choose_them_again);return;}
        if(selected.isEmpty())return;
        lastImageFolder=new File(selected.get(0).path).getParent();
        final long occupied=sourceBytes();
        runTask("Checking the selected images…",()->acceptBatch(
                readBatch(selected,occupied,(image,room)->ScanDocuments.importPageLocal(image,workspace,room)),selected.size()));
    }
    private long sourceBytes(){
        long sum=0;for(ScanPdf.Page item:pages)sum+=item.sourceLength;return sum;
    }
    private interface ImageInput<T>{ScanPdf.Page open(T input,long room)throws Exception;}
    private static final class ImageBatch {
        final List<ScanPdf.Page> pages=new ArrayList<>();
        int full;
    }
    private <T> ImageBatch readBatch(List<T> inputs,long existing,ImageInput<T> loader)throws IOException{
        long accepted=0;
        ImageBatch batch=new ImageBatch();
        for(T item:inputs){
            ScanDocuments.checkInterrupted();
            try{
                ScanPdf.Page page=loader.open(item,ScanDocuments.MAX_DRAFT_SOURCE-existing-accepted);
                batch.pages.add(page);accepted+=page.sourceLength;
            }catch(ScanDocuments.DraftFull full){batch.full++;}
            catch(Exception ignored){/* Keep good pages even if an input is unreadable. */}
        }
        ScanDocuments.checkInterrupted();return batch;
    }
    private Runnable acceptBatch(ImageBatch batch,int total){
        return ()->{
            pages.addAll(batch.pages);dirty=dirty||!batch.pages.isEmpty();render();
            status.setText(importSummary(batch.pages.size(),total,batch.full));
            if(!batch.pages.isEmpty())findSmartCrops(false);
        };
    }
    private static String importSummary(int added,int total,int full){
        int skipped=total-added-full;
        return added+(added==1?" page added.":" pages added.")
                +(skipped==0?"":" "+skipped+" skipped: changed, unreadable, or an unsupported image format.")
                +(full==0?"":" "+full+" did not fit. Remove a page or start another scan.");
    }
    private boolean marksFit(ScanMark proposed,boolean[] targets){
        java.util.IdentityHashMap<android.graphics.Bitmap,Boolean> seen=new java.util.IdentityHashMap<>();
        long total=0;
        for(int i=0;i<pages.size();i++){
            ScanPdf.Page item=pages.get(i);
            boolean replacing=i<targets.length&&targets[i];
            ScanMark current=replacing?proposed:item.mark,previous=replacing?item.mark:item.previousMark;
            if(current!=null&&seen.put(current.image,Boolean.TRUE)==null)total+=current.image.getAllocationByteCount();
            if(previous!=null&&seen.put(previous.image,Boolean.TRUE)==null)total+=previous.image.getAllocationByteCount();
            if(total>ScanDocuments.MAX_DRAFT_MARKS)return false;
        }
        return true;
    }
    private static List<Uri> photos(Intent result,int max){
        LinkedHashSet<Uri> values=new LinkedHashSet<>();
        if(result!=null&&max>0){
            ClipData multiple=result.getClipData();
            if(multiple!=null)for(int i=0;i<multiple.getItemCount()&&i<ScanDocuments.MAX_PAGES&&values.size()<max;i++){
                Uri uri=multiple.getItemAt(i).getUri();if(uri!=null)values.add(uri);
            }
            if(values.isEmpty()&&result.getData()!=null)values.add(result.getData());
        }
        return new ArrayList<>(values);
    }
    private interface Task {Runnable work()throws Exception;}
    private void runTask(String text,Task task){
        busy=true;updateControls();status.setText(text);
        active=worker.submit(()->{
            Runnable answer;
            try{answer=task.work();}
            catch(Exception failure){answer=()->status.setText(message(failure,"The scan operation could not finish."));}
            Runnable delivery=answer;
            runOnUiThread(()->{if(closed||isFinishing())return;busy=false;updateControls();delivery.run();});
        });
    }
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){requestClose();}
    private android.window.OnBackInvokedCallback back;
    @Override protected void onStart(){
        super.onStart();
        if(android.os.Build.VERSION.SDK_INT>=33){
            back=this::requestClose;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back);
        }
    }
    @Override protected void onStop(){
        if(android.os.Build.VERSION.SDK_INT>=33&&back!=null){getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);back=null;}
        super.onStop();
    }
    private void requestClose(){
        if(!dirty&&!busy&&photo==null){finish();return;}
        AlertDialog.Builder exit=new AlertDialog.Builder(this).setTitle("Close this scan?")
                .setMessage("Keep an editable draft to continue later, or discard the unsaved work. Original photos are untouched.")
                .setNegativeButton("Keep editing",null).setPositiveButton("Discard",(dialog,which)->finish());
        if(!busy&&!protectingSmartDraft&&photo==null&&!pages.isEmpty()&&workspace!=null)
            exit.setNeutralButton("Keep draft",(dialog,which)->nameDraft(true));
        exit.show();
    }
    @Override protected void onDestroy(){
        closed=true;pendingLiftPng=null;pendingLiftEditor=null;
        if(smartFuture!=null)smartFuture.cancel(true);
        smartToken=null;smartFuture=null;
        if(smartReview!=null)smartReview.dismiss();
        if(batchEditor!=null)batchEditor.dismiss();
        if(scanOptions!=null)scanOptions.dismiss();
        if(savedDrafts!=null)savedDrafts.dismiss();
        if(replacementReview!=null)replacementReview.dismiss();
        if(draftNameSheet!=null)draftNameSheet.dismiss();
        if(pageActions!=null)pageActions.dismiss();
        if(markEditor!=null)markEditor.dismiss();
        if(adjustment!=null)adjustment.dismiss();
        if(textResult!=null)textResult.panel.dismiss();
        pendingRecognizedText=null;
        if(photo!=null&&!isChangingConfigurations())releasePhoto(photo);
        if(recognition!=null){recognition.cancel();recognition=null;}
        if(active!=null)active.cancel(true);
        worker.execute(()->{
            OfflineOcr.Session engine=ocr;ocr=null;
            try{if(engine!=null)engine.close();}
            finally{
                File[] contents=workspace==null?null:workspace.listFiles();
                if(contents!=null)for(File item:contents)item.delete();
                if(workspace!=null)workspace.delete();
            }
        });
        worker.shutdown();super.onDestroy();
    }
    private static String message(Exception error,String backup){
        return error instanceof IOException&&error.getMessage()!=null?error.getMessage():backup;
    }
    private LinearLayout column(){LinearLayout c=new LinearLayout(this);c.setOrientation(LinearLayout.VERTICAL);return c;}
    private Button button(String name,View.OnClickListener click){
        Button b=new Button(this);b.setText(name);b.setAllCaps(false);b.setTextColor(theme.accent);b.setMinHeight(dp(48));
        b.setOnClickListener(click);return b;
    }
    private TextView text(String name,int size,int color){TextView v=new TextView(this);v.setText(name);v.setTextSize(size);v.setTextColor(color);return v;}
    private int dp(int amount){return Math.round(amount*getResources().getDisplayMetrics().density);}
}
