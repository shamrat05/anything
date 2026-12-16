package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Text editor for a single verified source. The original is always opened read-only. */
public final class TextEditorActivity extends Activity {
    private static final int CREATE_COPY=51;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private EditText edit;
    private TextView status;
    private Button save;
    private TextEditDocument document;
    private String name,savedText;
    private long sourceDevice,sourceInode;
    private boolean picking,saving,closed;
    private Uri deferredDestination;
    private int initialSelection;
    private static final String AUTHORITY=BuildConfig.APPLICATION_ID+".files";

    static boolean supports(Uri source,String filename){
        return TextEditDocument.supports(filename)&&(source==null
                ||("content".equals(source.getScheme())&&AUTHORITY.equals(source.getAuthority())
                &&!ArchivePreviewSources.matches(source)&&source.getPathSegments().size()==2));
    }

    static Intent intent(Context context,Uri source,String name,String path,boolean allowedRoot,String identity){
        return new Intent(context,TextEditorActivity.class).setData(source).putExtra("name",name)
                .putExtra("path",path).putExtra("root",allowedRoot).putExtra("identity",identity);
    }

    @Override protected void onCreate(Bundle state) {
        theme=UiTheme.apply(this);
        super.onCreate(state);
        name=getIntent().getStringExtra("name");
        if(!supports(getIntent().getData(),name)||getIntent().getStringExtra("identity")==null){
            finish();return;
        }
        picking=state!=null&&state.getBoolean("picking");
        if(state!=null)initialSelection=state.getInt("caret",0);
        build();
        String draft=state==null?null:state.getString("draft");
        readSource(draft,state!=null&&state.getBoolean("draftSaved")?draft:null);
    }

    private void build(){
        theme.bars(this);
        LinearLayout column=new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);column.setBackgroundColor(theme.surface);
        column.setOnApplyWindowInsetsListener((view,insets)->{
            view.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout heading=new LinearLayout(this);
        heading.setBackgroundColor(theme.chrome);heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(dp(4),dp(2),dp(10),dp(2));
        ImageButton back=new ImageButton(this);
        back.setImageResource(R.drawable.ic_back);back.setColorFilter(theme.ink);
        back.setBackgroundResource(android.R.drawable.list_selector_background);
        back.setContentDescription(TextEditorActivity.this.getString(R.string.text_editor_back_to_preview));back.setOnClickListener(v->closeEditor());
        heading.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));
        LinearLayout label=new LinearLayout(this);label.setOrientation(LinearLayout.VERTICAL);
        TextView title=label(TextEditorActivity.this.getString(R.string.text_editor_edit_text),16,theme.ink);title.setTypeface(getResources().getFont(R.font.inter_semibold));
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        TextView filename=label(name,12,theme.muted);filename.setSingleLine(true);
        filename.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        label.addView(title);label.addView(filename);
        heading.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        save=new Button(this);save.setAllCaps(false);save.setText(R.string.audio_join_save);save.setEnabled(false);
        save.setTextColor(theme.accent);save.setPadding(dp(12),0,dp(12),0);
        save.setBackground(AppSheet.shape(theme.selected,dp(12)));
        save.setOnClickListener(v->pickDestination());
        heading.addView(save,new LinearLayout.LayoutParams(-2,dp(48)));
        column.addView(heading);
        View divider=new View(this);divider.setBackgroundColor(theme.line);
        column.addView(divider,new LinearLayout.LayoutParams(-1,dp(1)));
        edit=new EditText(this);edit.setSaveEnabled(false);edit.setEnabled(false);
        edit.setContentDescription(TextEditorActivity.this.getString(R.string.text_editor_file_contents));edit.setTextSize(15);edit.setTextColor(theme.ink);
        edit.setGravity(Gravity.TOP|Gravity.START);edit.setBackgroundColor(theme.surface);
        edit.setPadding(dp(16),dp(12),dp(16),dp(12));edit.setLineSpacing(dp(2),1);
        edit.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setTypeface(Typeface.MONOSPACE);edit.setHorizontallyScrolling(false);
        edit.setVerticalScrollBarEnabled(true);
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        edit.setFilters(new InputFilter[]{new InputFilter.LengthFilter(TextEditDocument.MAX_BYTES+1)});
        column.addView(edit,new LinearLayout.LayoutParams(-1,0,1));
        status=label(TextEditorActivity.this.getString(R.string.text_editor_opening_verified_text),12,theme.muted);
        status.setBackgroundColor(theme.chrome);status.setPadding(dp(14),dp(9),dp(14),dp(9));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        edit.addTextChangedListener(new android.text.TextWatcher(){
            @Override public void beforeTextChanged(CharSequence text,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence text,int start,int before,int count){
                if(document!=null&&!saving&&!picking)showEditing();
            }
            @Override public void afterTextChanged(android.text.Editable ignored){}
        });
        column.addView(status,new LinearLayout.LayoutParams(-1,-2));
        column.setFocusableInTouchMode(true);
        setContentView(column);column.requestFocus();
    }

    private void readSource(String draft,String previousSaved){
        Intent request=getIntent();Context app=getApplicationContext();
        io.execute(()->{
            try{
                Uri uri=request.getData();boolean root=request.getBooleanExtra("root",false);
                String path=request.getStringExtra("path"),expected=request.getStringExtra("identity");
                try(ParcelFileDescriptor fd=uri!=null?app.getContentResolver().openFileDescriptor(uri,"r")
                        :SafeFileAccess.open(app,path,root)){
                    if(fd==null)throw new IOException("The original could not be opened.");
                    StructStat before=Os.fstat(fd.getFileDescriptor());
                    if(!OsConstants.S_ISREG(before.st_mode)||!expected.equals(RootFileProvider.identity(before)))
                        throw new IOException("The original changed. Reopen it before editing.");
                    if(before.st_size>TextEditDocument.MAX_BYTES)
                        throw new IOException("Built-in editing is limited to 256 KiB. The original was not changed.");
                    byte[] bytes;
                    try(ParcelFileDescriptor.AutoCloseInputStream in=new ParcelFileDescriptor.AutoCloseInputStream(
                            ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
                        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
                        byte[] block=new byte[8192];
                        for(int n;(n=in.read(block))!=-1;){
                            if(Thread.currentThread().isInterrupted())return;
                            if(n>TextEditDocument.MAX_BYTES-buffer.size())throw new IOException("The file grew while reading. Reopen it before editing.");
                            buffer.write(block,0,n);
                        }
                        bytes=buffer.toByteArray();
                    }
                    if(bytes.length!=before.st_size||!expected.equals(RootFileProvider.identity(Os.fstat(fd.getFileDescriptor()))))
                        throw new IOException("The original changed. Reopen it before editing.");
                    TextEditDocument opened=TextEditDocument.decode(bytes);
                    runOnUiThread(()->{
                        if(closed)return;
                        sourceDevice=before.st_dev;sourceInode=before.st_ino;document=opened;savedText=previousSaved;
                        edit.setText(draft==null?opened.text:draft);
                        edit.setSelection(Math.max(0,Math.min(initialSelection,edit.length())));
                        showEditing();
                        if(deferredDestination!=null){
                            Uri queued=deferredDestination;deferredDestination=null;saveCopy(queued);
                        }
                    });
                }
            }catch(Exception failure){runOnUiThread(()->{if(!closed)status.setText(message(failure,
                    TextEditorActivity.this.getString(R.string.text_editor_ui_could_not_open_this_text_file_the_original)));});}
        });
    }

    private void showEditing(){
        edit.setEnabled(!picking&&!saving);
        save.setEnabled(!picking&&!saving);
        String caption=picking?TextEditorActivity.this.getString(R.string.text_editor_activity_detail_choose_a_location_for_the_copy):document.metadata()
                +(hasUnsavedEdits()?TextEditorActivity.this.getString(R.string.text_editor_activity_detail_edited_save_a_copy):TextEditorActivity.this.getString(R.string.text_editor_activity_detail_original_stays_unchanged));
        if(!caption.contentEquals(status.getText()))status.setText(caption);
    }

    private void pickDestination(){
        if(document==null||picking||saving)return;
        Intent picker=SmaliDocumentExport.localPicker(this,TextEditDocument.suggestedName(name));
        if(picker==null){status.setText(R.string.ui_a_supported_local_files_or_downloads_picker_is_not_available);return;}
        // Validate the entire draft before requesting an empty document.
        String draft=edit.getText().toString();TextEditDocument encoding=document;
        saving=true;edit.setEnabled(false);save.setEnabled(false);status.setText(R.string.ui_checking_edited_text);
        io.execute(()->{
            try{
                encoding.encode(draft);
                runOnUiThread(()->{
                    if(closed)return;
                    saving=false;picking=true;showEditing();
                    try{startActivityForResult(picker,CREATE_COPY);}
                    catch(RuntimeException unavailable){
                        picking=false;showEditing();status.setText(R.string.ui_the_local_file_picker_could_not_open);
                    }
                });
            }catch(Exception failure){saveFailed(failure);}
        });
    }

    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request!=CREATE_COPY||!picking)return;
        picking=false;
        Uri selected=data==null?null:data.getData();
        if(result!=RESULT_OK||selected==null){if(document!=null)showEditing();return;}
        if(document==null){deferredDestination=selected;return;}
        saveCopy(selected);
    }

    private void saveCopy(Uri selected){
        TextEditDocument encoding=document;String draft=edit.getText().toString();
        long device=sourceDevice,inode=sourceInode;Context app=getApplicationContext();
        saving=true;edit.setEnabled(false);save.setEnabled(false);status.setText(R.string.ui_saving_copy);
        io.execute(()->{
            try{
                byte[] bytes=encoding.encode(draft);
                ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,selected);
                String destinationName;
                try(Cursor row=resolver.query(selected,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
                    if(row==null||!row.moveToFirst())throw new IOException("Android did not return the new filename.");
                    destinationName=row.getString(0);
                }
                if(!TextEditDocument.validDestinationName(name,destinationName)||selected.equals(getIntent().getData()))
                    throw new IOException("Choose a different filename with the suggested extension. The original was not changed.");
                try(ParcelFileDescriptor fd=resolver.openFileDescriptor(selected,"rw")){
                    if(fd==null)throw new IOException("Android could not open the new document.");
                    writeCopy(fd,bytes,device,inode);
                }
                runOnUiThread(()->{
                    if(closed)return;
                    savedText=draft;saving=false;showEditing();status.setText(getString(R.string.release_saved_copy,destinationName));
                });
            }catch(Exception failure){saveFailed(failure);}
        });
    }

    static void writeCopy(ParcelFileDescriptor destination,byte[] bytes,long sourceDevice,long sourceInode)throws Exception{
        StructStat initial=Os.fstat(destination.getFileDescriptor());
        if(bytes.length>TextEditDocument.MAX_BYTES||!OsConstants.S_ISREG(initial.st_mode)||initial.st_size!=0
                ||(initial.st_dev==sourceDevice&&initial.st_ino==sourceInode))
            throw new IOException("Choose a new empty file. No existing data was replaced.");
        if(Thread.currentThread().isInterrupted())throw new IOException("Saving stopped. The original was not changed.");
        try(ParcelFileDescriptor.AutoCloseOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.dup(destination.getFileDescriptor()))){
            out.getChannel().position(0);out.write(bytes);out.getFD().sync();
            if(Os.fstat(destination.getFileDescriptor()).st_size!=bytes.length)
                throw new IOException("The destination changed while saving. The original was not changed.");
            byte[] verify=new byte[Math.min(8192,bytes.length)];
            for(int offset=0;offset<bytes.length;){
                int read=Os.pread(destination.getFileDescriptor(),verify,0,Math.min(verify.length,bytes.length-offset),offset);
                if(read<=0)throw new IOException("The saved copy could not be verified. The original was not changed.");
                for(int i=0;i<read;i++)if(verify[i]!=bytes[offset+i])
                    throw new IOException("The saved copy did not match the edited text. The original was not changed.");
                offset+=read;
            }
        }
    }

    private void saveFailed(Exception failure){runOnUiThread(()->{
        if(closed)return;
        saving=false;picking=false;showEditing();
        status.setText(message(failure,TextEditorActivity.this.getString(R.string.text_editor_ui_could_not_save_the_copy_the_original_was)));
    });}

    private String message(Exception failure,String fallback){
        return failure instanceof IOException&&failure.getMessage()!=null?FailureText.display(this, failure.getMessage()):fallback;
    }

    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        if(edit!=null&&document!=null){
            state.putString("draft",edit.getText().toString());
            // Only retain a matching clean marker, not a second full document in Binder state.
            if(savedText!=null&&savedText.contentEquals(edit.getText()))state.putBoolean("draftSaved",true);
            state.putInt("caret",edit.getSelectionStart());state.putBoolean("picking",picking);
        }
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){closeEditor();}
    private android.window.OnBackInvokedCallback back;
    @Override protected void onStart(){
        super.onStart();
        if(android.os.Build.VERSION.SDK_INT>=33){
            back=this::closeEditor;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back);
        }
    }
    @Override protected void onStop(){
        if(android.os.Build.VERSION.SDK_INT>=33&&back!=null){
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);back=null;
        }
        super.onStop();
    }

    private void closeEditor(){
        if(saving||picking)return;
        if(!hasUnsavedEdits()){finish();return;}
        new AlertDialog.Builder(this).setTitle(TextEditorActivity.this.getString(R.string.text_editor_discard_edits)).setMessage(TextEditorActivity.this.getString(R.string.text_editor_the_original_file_has_not_changed))
                .setNegativeButton(TextEditorActivity.this.getString(R.string.text_editor_keep_editing),null).setPositiveButton(TextEditorActivity.this.getString(R.string.text_editor_discard),(dialog,which)->finish()).show();
    }

    private boolean hasUnsavedEdits(){
        return document!=null&&!document.text.contentEquals(edit.getText())
                &&(savedText==null||!savedText.contentEquals(edit.getText()));
    }

    @Override protected void onDestroy(){closed=true;io.shutdownNow();super.onDestroy();}
    private TextView label(String value,int size,int color){TextView view=new TextView(this);view.setText(value);
        view.setTextSize(size);view.setTextColor(color);view.setGravity(Gravity.START);return view;}
    private int dp(int pixels){return Math.round(pixels*getResources().getDisplayMetrics().density);}
}
