package dev.fastsearch.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.graphics.Color;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static android.provider.DocumentsContract.Document;

/** User-picked Android document-provider locations; edits are session-only and opt-in. */
final class CloudDocuments {
    static final int FOLDER_REQUEST=1742, FILE_REQUEST=1743, EDIT_REQUEST=1744, UPLOAD_REQUEST=1745, LOCAL_COPY_REQUEST=1746;
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION,WRITE=Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final int REMEMBER=Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    private static final int MAX_FOLDERS=12, MAX_ROWS=500, MAX_DEPTH=64;
    private static final java.util.concurrent.ThreadPoolExecutor MUTATIONS=new java.util.concurrent.ThreadPoolExecutor(
            0,1,20,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.SynchronousQueue<>(),
            task->{Thread t=new Thread(task,"connected-folder-write");t.setDaemon(true);return t;});
    private static final String PREFS="connected-folders", BOOKMARKS="read-only-tree-grants";
    private static final String[] FIELDS={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,Document.COLUMN_FLAGS,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED};

    static final class Item {
        final String id,name,mime;
        final boolean unnamed;
        String label(Context context){return unnamed?context.getString(R.string.cloud_unnamed):name;}
        final int flags;
        final long size,modified;
        Item(String id,String name,String mime,int flags,long size,long modified){
            this.id=id;this.unnamed=name==null||name.isEmpty();this.name=unnamed?"Unnamed item":name;this.mime=mime;this.flags=flags;this.size=size;this.modified=modified;
        }
        boolean folder(){return Document.MIME_TYPE_DIR.equals(mime);}
        boolean virtual(){return (flags&Document.FLAG_VIRTUAL_DOCUMENT)!=0
                ||mime.startsWith("application/vnd.google-apps.");}
    }
    static final class Listing {
        final List<Item> children=new ArrayList<>();
        boolean limited,loading,providerError,malformed;
        boolean complete(){return !limited&&!loading&&!providerError&&!malformed;}
    }

    private final Activity activity;
    private final ContentResolver resolver;
    private final ExecutorService worker;
    private final AppSheet sheet;
    private final ToolSurface ui;
    private final TextView location, status, emptyTitle, emptyDetail;
    private final LinearLayout editBar, navigation;
    private final Button up, refresh, disconnect, edit, create, upload, cancelCopy, addFolder, pickFile, locations;
    private final ListView list;
    private final FolderRows rows;
    private final List<Item> stack=new ArrayList<>();
    private Uri tree;
    private boolean closed,remembered,sessionWrite,mutating;
    private String uploadTarget;
    private Uri editTarget;
    private CancellationSignal pending, localCopySignal;
    private byte[] localCopyBytes;
    private Uri localCopySource;
    private String localCopyPreviousStatus;
    private int sequence;

    private CloudDocuments(Activity activity,ExecutorService worker,Consumer<AppSheet> dismissed){
        this.activity=activity;this.worker=worker;resolver=activity.getContentResolver();
        sheet=new AppSheet(activity,activity.getString(R.string.cloud_documents_connected_folders),true);
        ui=new ToolSurface(activity,sheet.theme);
        navigation=new LinearLayout(activity);
        up=ui.action(activity.getString(R.string.cloud_documents_up),false,this::back);
        refresh=ui.action(activity.getString(R.string.cloud_documents_refresh),false,this::refresh);
        disconnect=ui.action(activity.getString(R.string.cloud_documents_disconnect),false,this::confirmDisconnect);
        SheetSpacing.below(navigation,ui.dp(8),sheet.content);
        editBar=new LinearLayout(activity);
        edit=ui.action(activity.getString(R.string.cloud_documents_allow_edits),false,this::enableEdits);
        create=ui.action(activity.getString(R.string.cloud_documents_new_folder),false,this::newFolder);
        upload=ui.action(activity.getString(R.string.cloud_documents_save_copy_here),false,this::pickUpload);
        ui.addAction(editBar,edit);ui.addAction(editBar,create);ui.addAction(editBar,upload);

        LinearLayout summary=ui.column();
        summary.setPaddingRelative(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10));
        summary.setBackground(ui.panel());
        location=ui.text("",16,sheet.theme.ink,true);
        location.setMaxLines(2);location.setEllipsize(TextUtils.TruncateAt.END);ui.heading(location);
        summary.addView(location);
        status=ui.text("",13,sheet.theme.muted,false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);summary.addView(status);
        SheetSpacing.below(summary,ui.dp(8),sheet.content);
        SheetSpacing.below(editBar,ui.dp(8),sheet.content);
        cancelCopy=ui.action(activity.getString(R.string.cloud_documents_cancel_local_copy),false,this::cancelLocalCopy);
        cancelCopy.setVisibility(View.GONE);
        SheetSpacing.below(cancelCopy,ui.dp(8),sheet.content);

        android.widget.FrameLayout results=new android.widget.FrameLayout(activity);
        list=new ListView(activity);
        GroupedSurface.list(list,sheet.theme);
        android.graphics.drawable.GradientDrawable focusedRow=AppSheet.shape(Color.TRANSPARENT,ui.dp(14));
        focusedRow.setStroke(ui.dp(1),sheet.theme.selectionLine());
        android.graphics.drawable.StateListDrawable selector=new android.graphics.drawable.StateListDrawable();
        selector.addState(new int[]{android.R.attr.state_focused},focusedRow);
        selector.addState(new int[0],new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        list.setDrawSelectorOnTop(true);list.setSelector(selector);
        list.setClipToPadding(false);list.setPadding(0,0,0,ui.dp(4));
        rows=new FolderRows();
        list.setAdapter(rows);
        results.addView(list,new android.widget.FrameLayout.LayoutParams(-1,-1));
        android.widget.ScrollView emptyScroll=new android.widget.ScrollView(activity);
        emptyScroll.setFillViewport(true);emptyScroll.setVisibility(View.GONE);
        results.addView(emptyScroll,new android.widget.FrameLayout.LayoutParams(-1,-1));
        LinearLayout emptyState=ui.column();
        emptyState.setGravity(Gravity.CENTER);
        emptyState.setPaddingRelative(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(12));
        emptyScroll.addView(emptyState,new android.widget.ScrollView.LayoutParams(-1,-2));
        ImageView emptyIcon=ui.icon(0,Color.TRANSPARENT);
        emptyIcon.setImageDrawable(UiTheme.fileGlyph(activity,2));
        emptyState.addView(emptyIcon,new LinearLayout.LayoutParams(ui.dp(36),ui.dp(36)));
        emptyTitle=ui.text("",16,sheet.theme.ink,true);emptyTitle.setGravity(Gravity.CENTER);
        emptyTitle.setPadding(0,ui.dp(8),0,ui.dp(3));emptyState.addView(emptyTitle);
        emptyDetail=ui.text("",13,sheet.theme.muted,false);emptyDetail.setGravity(Gravity.CENTER);emptyState.addView(emptyDetail);
        list.setEmptyView(emptyScroll);
        sheet.content.addView(results,new LinearLayout.LayoutParams(-1,0,1));
        addFolder=ui.action(activity.getString(R.string.cloud_documents_add_folder),true,()->{sheet.dismiss();pick(activity,true);});
        pickFile=ui.action(activity.getString(R.string.cloud_documents_pick_one_file),false,()->{sheet.dismiss();pick(activity,false);});
        locations=ui.action(activity.getString(R.string.cloud_documents_back_to_saved_locations),true,()->{if(!mutating)showRoots("");});
        sheet.setBackNavigation(this::back);
        sheet.setOnDismissListener(dialog->{
            closed=true;uploadTarget=null;editTarget=null;cancel();
            if(localCopySignal!=null)localCopySignal.cancel();
            localCopyBytes=null;localCopySource=null;dismissed.accept(sheet);
        });
    }

    static CloudDocuments open(Activity activity,ExecutorService worker,Uri picked,boolean pickedTree,boolean editGrant,Consumer<AppSheet> dismissed){
        CloudDocuments browser=new CloudDocuments(activity,worker,dismissed);
        browser.sheet.show();
        if(picked==null){
            browser.showRoots("");
        }else if(pickedTree){
            browser.enter(picked,editGrant);
        }else{
            browser.showRoots("");
            browser.queryOne(picked);
        }
        return browser;
    }
    AppSheet dialog(){return sheet;}
    boolean awaitingPicker(){return !closed&&(localCopyBytes!=null||editTarget!=null||uploadTarget!=null);}

    static Intent picker(boolean folder){
        Intent intent=new Intent(folder?Intent.ACTION_OPEN_DOCUMENT_TREE:Intent.ACTION_OPEN_DOCUMENT);
        if(!folder)intent.setType("*/*"); // No CATEGORY_OPENABLE: allow virtual documents to be shown.
        intent.addFlags(READ|(folder?REMEMBER:0));
        return intent;
    }

    private static void pick(Activity owner,boolean folder){
        try{owner.startActivityForResult(picker(folder),folder?FOLDER_REQUEST:FILE_REQUEST);}
        catch(ActivityNotFoundException unavailable){Toast.makeText(owner,owner.getString(R.string.cloud_documents_android_s_file_picker_is_unavailable),Toast.LENGTH_LONG).show();}
    }

    static boolean accepted(Uri uri,int flags,boolean folder){
        if(uri==null||!"content".equals(uri.getScheme())||uri.getAuthority()==null||(flags&READ)==0)return false;
        List<String> parts=uri.getPathSegments();
        if(uri.getQuery()!=null||uri.getFragment()!=null||parts.size()!=2||parts.get(1).isEmpty())return false;
        return (folder?"tree":"document").equals(parts.get(0));
    }

    static void remember(Context context,Uri uri,int flags){
        if(!accepted(uri,flags,true)||(flags&REMEMBER)==0)return;
        SharedPreferences prefs=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
        Set<String> bookmarks=new LinkedHashSet<>(validGrants(context));
        if(bookmarks.size()>=MAX_FOLDERS&&!bookmarks.contains(uri.toString()))return;
        try{
            // Never take the write flag even if an installed provider returns one.
            context.getContentResolver().takePersistableUriPermission(uri,READ);
            bookmarks.add(uri.toString());
            prefs.edit().putStringSet(BOOKMARKS,bookmarks).apply();
        }catch(SecurityException unsupported){/* A non-persisted tree can be browsed in this session. */}
    }

    private static Set<String> validGrants(Context context){
        Set<String> chosen=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getStringSet(BOOKMARKS,Collections.emptySet());
        Set<String> confirmed=new LinkedHashSet<>();
        for(UriPermission grant:context.getContentResolver().getPersistedUriPermissions()){
            Uri uri=grant.getUri();
            if(grant.isReadPermission()&&chosen.contains(uri.toString())&&accepted(uri,READ,true))confirmed.add(uri.toString());
        }
        return confirmed;
    }

    static boolean hasReadBookmark(Context context,Uri tree){
        return context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
                .getStringSet(BOOKMARKS,Collections.emptySet()).contains(tree.toString());
    }

    private void showRoots(String prefix){
        cancel();tree=null;stack.clear();remembered=false;sessionWrite=false;uploadTarget=null;editTarget=null;
        setTools(false,false,false);
        List<String> grants=new ArrayList<>(validGrants(activity));
        setNavigation(false,false,!grants.isEmpty());
        List<String> names=new ArrayList<>();
        for(String grant:grants){
            // Provider name/ID is not a portable folder name; replace these placeholders asynchronously.
            names.add("Connected folder "+(names.size()+1));
        }
        showStatus(CloudDocuments.this.activity.getString(R.string.cloud_documents_ui_saved_locations),prefix+(grants.isEmpty()?activity.getString(R.string.cloud_read_only_by_default)
                :activity.getResources().getQuantityString(R.plurals.cloud_saved_folders,grants.size(),grants.size())));
        showEmpty(CloudDocuments.this.activity.getString(R.string.cloud_documents_no_connected_folders_yet),CloudDocuments.this.activity.getString(R.string.cloud_documents_add_a_folder_in_android_s_picker_if));
        showRows(savedRows(names),position->enter(Uri.parse(grants.get(position)),false));
        if(grants.isEmpty())return;
        run(signal->{
            List<String> labels=new ArrayList<>(names);
            for(int i=0;i<grants.size();i++){
                signal.throwIfCanceled();
                Uri root=Uri.parse(grants.get(i));
                try{
                    Item item=single(resolver,DocumentsContract.buildDocumentUriUsingTree(root,DocumentsContract.getTreeDocumentId(root)),signal);
                    labels.set(i,item.label(activity));
                }catch(IOException|SecurityException unavailable){labels.set(i,names.get(i)+" · unavailable");}
            }
            return ()->showRows(savedRows(labels),position->enter(Uri.parse(grants.get(position)),false));
        });
    }

    private void enter(Uri root,boolean writeChosen){
        if(!accepted(root,READ,true))return;
        tree=root;sessionWrite=writeChosen;stack.clear();remembered=validGrants(activity).contains(root.toString());
        String id=DocumentsContract.getTreeDocumentId(root);
        stack.add(new Item(id,activity.getString(R.string.cloud_selected_folder),Document.MIME_TYPE_DIR,0,-1,-1));
        load(true);
    }

    private void load(boolean refreshTitle){
        setNavigation(true,remembered,true);
        uploadTarget=null;
        setTools(false,false,false);
        Item parent=stack.get(stack.size()-1);
        Uri granted=tree;
        boolean enabledForThisTree=sessionWrite;
        Set<String> ancestors=new HashSet<>();
        for(Item node:stack)ancestors.add(node.id);
        showStatus(parent.label(activity),CloudDocuments.this.activity.getString(R.string.cloud_documents_ui_reading_folder));
        showEmpty(CloudDocuments.this.activity.getString(R.string.cloud_documents_loading_folder),CloudDocuments.this.activity.getString(R.string.cloud_documents_waiting_for_the_selected_provider));
        showRows(Collections.emptyList(),position->{});
        run(signal->{
            Item named=refreshTitle
                    ?single(resolver,DocumentsContract.buildDocumentUriUsingTree(granted,parent.id),signal)
                    :parent;
            if(!named.folder()||!named.id.equals(parent.id))throw new IOException("Expected the selected folder.");
            Listing found=children(resolver,granted,parent.id,ancestors,signal);
            boolean writable=enabledForThisTree&&CloudDocumentActions.grant(activity,
                    DocumentsContract.buildDocumentUriUsingTree(granted,parent.id),READ|WRITE);
            return ()->{
                stack.set(stack.size()-1,named);
                List<FolderRow> labels=new ArrayList<>();
                for(Item item:found.children)labels.add(new FolderRow(item.label(activity),rowDetail(item),rowIcon(item),item.folder()));
                String note=found.providerError?activity.getString(R.string.cloud_the_provider_couldn_t_finish_loading_tap_refresh)
                        :found.limited?activity.getResources().getQuantityString(R.plurals.cloud_limited,MAX_ROWS,MAX_ROWS)
                        :found.loading?activity.getString(R.string.cloud_provider_is_still_loading_tap_refresh)
                        :found.malformed?activity.getString(R.string.cloud_some_entries_could_not_be_verified_edits_are_unavailable):"";
                boolean complete=found.complete();
                boolean mayCreate=writable&&complete&&CloudDocumentActions.creatable(named);
                setTools(!writable,mayCreate,mayCreate);
                String access=writable?activity.getString(R.string.cloud_edits_allowed_this_session):activity.getString(R.string.cloud_read_only);
                showStatus(named.label(activity),note.isEmpty()?access:access+"\n"+note);
                showEmpty(complete?CloudDocuments.this.activity.getString(R.string.cloud_documents_this_folder_is_empty):found.loading?CloudDocuments.this.activity.getString(R.string.cloud_documents_still_loading):CloudDocuments.this.activity.getString(R.string.cloud_documents_no_items_could_be_shown),
                        complete?(mayCreate?CloudDocuments.this.activity.getString(R.string.cloud_documents_create_a_folder_or_save_a_copy_here):CloudDocuments.this.activity.getString(R.string.cloud_documents_go_up_or_refresh_to_check_again))
                                :found.loading?CloudDocuments.this.activity.getString(R.string.cloud_documents_refresh_once_the_provider_has_loaded_this_folder):CloudDocuments.this.activity.getString(R.string.cloud_documents_refresh_or_use_the_provider_s_app));
                showRows(labels,position->{
                    Item item=found.children.get(position);
                    if(mutating)return;
                    if(item.folder()){
                        if(stack.size()>=MAX_DEPTH){toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_open_this_deeper_folder_in_your_provider_s));return;}
                        stack.add(item);load(false);
                    }else details(item,DocumentsContract.buildDocumentUriUsingTree(granted,item.id),writable&&complete,
                            mayCreate&&CloudDocumentActions.editableText(item));
                });
                list.setOnItemLongClickListener((p,v,position,id)->{
                    Item item=found.children.get(position);
                    if(mutating||!writable||!complete||!CloudDocumentActions.renameable(item))return false;
                    renameItem(item);return true;
                });
            };
        });
    }

    private void queryOne(Uri uri){
        if(!accepted(uri,READ,false))return;
        run(signal->{
            Item item=single(resolver,uri,signal);
            return ()->{
                if(item.folder())toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_use_add_folder_to_browse_a_folder));else details(item,uri,false,false);
            };
        });
    }

    private boolean back(){
        if(mutating)return true;
        if(tree==null)return false;
        if(stack.size()>1){stack.remove(stack.size()-1);load(false);}
        else showRoots("");
        return true;
    }

    private void refresh(){
        if(mutating)return;
        if(tree==null)showRoots("");else load(true);
    }

    private void confirmDisconnect(){
        if(tree==null||!remembered||mutating)return;
        Uri target=tree;
        AppSheet dialog=prompt(CloudDocuments.this.activity.getString(R.string.cloud_documents_disconnect_this_folder),CloudDocuments.this.activity.getString(R.string.cloud_documents_remove_this_folder_from_connected_folders));
        addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_cancel),false,dialog::dismiss);
        addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_disconnect),true,()->{
            dialog.dismiss();
            try{if(!BrowserDownloadFolder.retainSharedReadGrant(activity,target))resolver.releasePersistableUriPermission(target,READ);}
            catch(SecurityException unavailable){/* Permission already revoked. */}
            SharedPreferences prefs=activity.getSharedPreferences(PREFS,Context.MODE_PRIVATE);
            Set<String> all=new LinkedHashSet<>(prefs.getStringSet(BOOKMARKS,Collections.emptySet()));
            all.remove(target.toString());prefs.edit().putStringSet(BOOKMARKS,all).apply();
            showRoots(activity.getString(R.string.cloud_folder_disconnected));
        });
        dialog.show();
    }

    private void details(Item item,Uri uri,boolean allowRename,boolean allowEdit){
        String meta=item.virtual()?CloudDocuments.this.activity.getString(R.string.cloud_documents_provider_document_native_items_such_as_docs_and):item.mime;
        if(item.size>=0)meta+="\n"+android.text.format.Formatter.formatFileSize(activity,item.size);
        if(item.modified>0)meta+="\nModified "+java.text.DateFormat.getDateTimeInstance().format(new java.util.Date(item.modified));
        AppSheet dialog=prompt(item.label(activity),meta);
        boolean localCopy=ConnectedLocalCopy.eligible(item);
        if(!localCopy){
            String reason=!ConnectedLocalCopy.supported()?activity.getString(R.string.cloud_copy_os_requirement)
                    :item.virtual()?activity.getString(R.string.cloud_provider_native_documents_have_no_local_file_bytes_export)
                    :(item.flags&Document.FLAG_PARTIAL)!=0?CloudDocuments.this.activity.getString(R.string.cloud_documents_this_provider_file_is_incomplete_refresh_or_open)
                    :item.size<0?CloudDocuments.this.activity.getString(R.string.cloud_documents_this_provider_did_not_report_a_file_size)
                    :CloudDocuments.this.activity.getString(R.string.cloud_documents_this_file_is_larger_than_the_8_mi);
            SheetSpacing.below(ui.text(reason,13,sheet.theme.muted,false),ui.dp(8),dialog.content);
        }
        Runnable open=()->{dialog.dismiss();openExternal(item,uri);};
        if(allowEdit)SheetSpacing.below(ui.action(CloudDocuments.this.activity.getString(R.string.cloud_documents_edit_as_copy),false,()->{dialog.dismiss();beginDraft(item);}),ui.dp(6),dialog.content);
        if(allowRename&&CloudDocumentActions.renameable(item))
            SheetSpacing.below(ui.action(CloudDocuments.this.activity.getString(R.string.cloud_documents_rename),false,()->{dialog.dismiss();renameItem(item);}),ui.dp(6),dialog.content);
        if(localCopy){
            addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_open_with),false,open);
            addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_save_local_copy),true,()->{dialog.dismiss();confirmLocalCopy(item,uri);});
        }else{
            addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_close),false,dialog::dismiss);
            addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_open_with),true,open);
        }
        dialog.show();
    }

    private void confirmLocalCopy(Item file,Uri source){
        if(closed||mutating||!ConnectedLocalCopy.eligible(file))return;
        AppSheet confirmation=prompt(CloudDocuments.this.activity.getString(R.string.cloud_documents_save_a_local_copy),
                CloudDocuments.this.activity.getString(R.string.cloud_documents_anything_reads_this_file_from_its_provider_and, file.label(activity), android.text.format.Formatter.formatFileSize(activity,file.size)));
        addPromptAction(confirmation,CloudDocuments.this.activity.getString(R.string.cloud_documents_cancel),false,confirmation::dismiss);
        addPromptAction(confirmation,CloudDocuments.this.activity.getString(R.string.cloud_documents_choose_local_location),true,()->{
            confirmation.dismiss();prepareLocalCopy(file,source);
        });
        confirmation.show();
    }

    private void prepareLocalCopy(Item file,Uri source){
        if(closed||mutating)return;
        if(!ConnectedLocalCopy.supported()){toast(activity.getString(R.string.cloud_copy_os_requirement));return;}
        Intent picker=ConnectedLocalCopy.picker(activity,file.name);
        if(picker==null){toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_trusted_android_files_is_unavailable_nothing_was_saved));return;}
        cancel();mutating=true;setControlsEnabled(false);
        localCopyPreviousStatus=status.getText().toString();
        status.setText(R.string.ui_reading_the_selected_provider_file);
        cancelCopy.setVisibility(View.VISIBLE);
        CancellationSignal ticket=new CancellationSignal();localCopySignal=ticket;
        Context app=activity.getApplicationContext();
        try{worker.execute(()->{
            try{
                byte[] snapshot=ConnectedLocalCopy.snapshot(app,source,file,ticket);
                activity.runOnUiThread(()->{
                    if(!localCopyCurrent(ticket))return;
                    cancelCopy.setVisibility(View.GONE);
                    localCopyBytes=snapshot;localCopySource=source;status.setText(R.string.ui_choose_a_new_file_in_local_android_files);
                    try{activity.startActivityForResult(picker,LOCAL_COPY_REQUEST);}
                    catch(RuntimeException unavailable){finishLocalCopy(activity.getString(R.string.cloud_android_files_could_not_open_nothing_was_saved),null);}
                });
            }catch(Exception failed){
                activity.runOnUiThread(()->{
                    if(localCopyCurrent(ticket))finishLocalCopy(localCopyError(failed,
                            activity.getString(R.string.cloud_the_provider_file_could_not_be_read_nothing_was)),null);
                });
            }
        });}catch(RejectedExecutionException busy){finishLocalCopy(activity.getString(R.string.cloud_file_browser_is_busy_nothing_was_saved),null);}
    }

    void onLocalCopyResult(int result,Intent data){
        CancellationSignal ticket=localCopySignal;
        byte[] snapshot=localCopyBytes;localCopyBytes=null;
        Uri source=localCopySource;localCopySource=null;
        if(ticket==null||snapshot==null||source==null||!localCopyCurrent(ticket))return;
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null){
            finishLocalCopy(activity.getString(R.string.cloud_local_copy_canceled_nothing_was_saved),null);return;
        }
        Uri local=data.getData();int flags=data.getFlags();
        Context app=activity.getApplicationContext();
        status.setText(R.string.ui_saving_and_verifying_the_new_local_copy);
        try{worker.execute(()->{
            try{
                ConnectedLocalCopy.Receipt copy=ConnectedLocalCopy.save(app,source,local,flags,snapshot,ticket);
                activity.runOnUiThread(()->{if(localCopyCurrent(ticket))finishLocalCopy(null,copy);});
            }catch(Exception failed){
                activity.runOnUiThread(()->{
                    if(localCopyCurrent(ticket))finishLocalCopy(localCopyError(failed,
                            activity.getString(R.string.cloud_could_not_verify_the_new_local_copy_check_android)),null);
                });
            }
        });}catch(RejectedExecutionException busy){finishLocalCopy(activity.getString(R.string.cloud_nothing_was_written_check_the_folder_you_selected_in),null);}
    }

    private boolean localCopyCurrent(CancellationSignal ticket){
        return !closed&&!activity.isDestroyed()&&localCopySignal==ticket&&!ticket.isCanceled();
    }
    private String localCopyError(Exception failed,String fallback){
        String message=failed instanceof IOException?FailureText.display(activity, failed.getMessage()):null;
        return message==null||message.length()>500?fallback:message;
    }
    private void cancelLocalCopy(){
        if(localCopySignal==null)return;
        CancellationSignal ticket=localCopySignal;
        // Detach first, so an already-queued callback cannot open Android Files.
        finishLocalCopy(activity.getString(R.string.cloud_local_copy_canceled_nothing_was_saved),null);
        ticket.cancel();
    }
    private void finishLocalCopy(String error,ConnectedLocalCopy.Receipt receipt){
        localCopySignal=null;localCopyBytes=null;localCopySource=null;cancelCopy.setVisibility(View.GONE);
        mutating=false;setControlsEnabled(true);
        if(localCopyPreviousStatus!=null)status.setText(localCopyPreviousStatus);
        localCopyPreviousStatus=null;
        if(error!=null){status.setText(error);return;}
        AppSheet saved=prompt(CloudDocuments.this.activity.getString(R.string.cloud_documents_local_copy_saved),CloudDocuments.this.activity.getString(R.string.cloud_documents_was_verified_in_android_files_the_original_is, receipt.name, (receipt.path==null?activity.getString(R.string.cloud_local_copy_location):"")));
        addPromptAction(saved,CloudDocuments.this.activity.getString(R.string.cloud_documents_done),receipt.path==null,saved::dismiss);
        if(receipt.path!=null)addPromptAction(saved,CloudDocuments.this.activity.getString(R.string.cloud_documents_show_in_anything_files),true,()->{
            Intent reveal=receipt.reveal(activity);
            if(reveal==null||closed)return;
            try{activity.startActivity(reveal);saved.dismiss();sheet.dismiss();}
            catch(RuntimeException unavailable){toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_couldn_t_show_the_file_find_it_in));}
        });
        saved.show();
    }

    private AppSheet prompt(String title,String message){
        AppSheet dialog=new AppSheet(activity,title);
        TextView body=ui.text(message,14,sheet.theme.muted,false);
        SheetSpacing.below(body,ui.dp(10),dialog.content);
        return dialog;
    }
    private void addPromptAction(AppSheet owner,String label,boolean primary,Runnable action){
        ui.addAction(owner.actions,ui.action(label,primary,action));
    }
    private void addPromptInput(AppSheet dialog,EditText input){
        input.setTypeface(activity.getResources().getFont(R.font.inter));
        input.setTextColor(sheet.theme.ink);input.setHintTextColor(sheet.theme.muted);input.setTextSize(15);
        input.setPaddingRelative(ui.dp(12),ui.dp(8),ui.dp(12),ui.dp(8));
        input.setMinHeight(ui.dp(48));
        input.setBackgroundTintList(null);
        input.setBackground(sheet.theme.searchFieldBackground(ui.dp(14),ui.dp(1)));
        dialog.content.addView(input,new LinearLayout.LayoutParams(-1,-2));
        if(dialog.getWindow()!=null)dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private void beginDraft(Item source){
        Item parent=currentFolder();Uri root=tree;
        if(closed||mutating||!sessionWrite||parent==null||!CloudDocumentActions.creatable(parent)
                ||!CloudDocumentActions.editableText(source))return;
        status.setText(R.string.ui_opening_a_read_only_copy_of_the_text);
        run(signal->{
            ProviderTextDraft draft=CloudDocumentActions.readText(activity.getApplicationContext(),root,parent.id,source,signal);
            return ()->{status.setText(activity.getString(R.string.release_provider_edits_session,parent.label(activity)));showDraft(root,parent,source,draft);};
        });
    }

    private void showDraft(Uri root,Item parent,Item source,ProviderTextDraft draft){
        if(closed)return;
        EditText body=new EditText(activity);
        body.setSaveEnabled(false);
        body.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                |android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        body.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                |android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        body.setGravity(android.view.Gravity.TOP|android.view.Gravity.START);
        body.setMinLines(5);body.setMaxLines(12);
        body.setHint(CloudDocuments.this.activity.getString(R.string.cloud_documents_plain_text));body.setContentDescription(CloudDocuments.this.activity.getString(R.string.cloud_documents_revised_text));
        body.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(ProviderTextDraft.MAX_BYTES)});
        body.setText(draft.text);
        AppSheet editor=prompt(CloudDocuments.this.activity.getString(R.string.cloud_documents_edit_copy_of, source.label(activity)),CloudDocuments.this.activity.getString(R.string.cloud_documents_the_original_is_read_only_nothing_is_saved));
        addPromptInput(editor,body);
        addPromptAction(editor,CloudDocuments.this.activity.getString(R.string.cloud_documents_discard_draft),false,editor::dismiss);
        addPromptAction(editor,CloudDocuments.this.activity.getString(R.string.cloud_documents_review_copy),true,()->{
            try{
                byte[] revised=draft.revise(body.getText().toString());
                askName(CloudDocuments.this.activity.getString(R.string.cloud_documents_save_revised_copy),CloudDocuments.this.activity.getString(R.string.cloud_documents_save_a_new_text_file_in_the_provider, parent.label(activity)),
                        ProviderTextDraft.copyName(source.name),CloudDocuments.this.activity.getString(R.string.cloud_documents_save_revised_copy_2),name->{
                    change(root,parent,CloudDocuments.this.activity.getString(R.string.cloud_documents_checking_original_and_saving_a_new_copy),CloudDocuments.this.activity.getString(R.string.cloud_documents_revised_copy_saved_and_read_back),()->
                            CloudDocumentActions.saveRevisedText(activity.getApplicationContext(),root,parent.id,source,draft,name,revised));
                    editor.dismiss();
                });
            }catch(IOException invalid){body.setError(FailureText.display(CloudDocuments.this.activity, invalid.getMessage()));}
        });
        editor.show();
    }

    static Intent viewIntent(Item item,Uri uri){
        Intent view=new Intent(Intent.ACTION_VIEW).setDataAndType(uri,item.mime);
        view.setClipData(new ClipData(item.name,new String[]{item.mime},new ClipData.Item(uri)));
        view.addFlags(READ);
        return view;
    }

    private void openExternal(Item item,Uri uri){
        try{
            Intent view=viewIntent(item,uri);
            Intent chooser=Intent.createChooser(view,CloudDocuments.this.activity.getString(R.string.cloud_documents_ui_open_with));
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,new ComponentName[]{new ComponentName(activity,IncomingFileActivity.class)});
            activity.startActivity(chooser);
        }catch(ActivityNotFoundException|SecurityException unavailable){
            toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_no_app_can_open_this_provider_file_open));
        }
    }

    static Listing children(ContentResolver resolver,Uri tree,String id,CancellationSignal signal)throws IOException{
        return children(resolver,tree,id,Collections.singleton(id),signal);
    }
    private static Listing children(ContentResolver resolver,Uri tree,String id,Set<String> ancestors,CancellationSignal signal)throws IOException{
        Uri uri=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id);
        try(Cursor values=resolver.query(uri,FIELDS,null,null,null,signal)){
            if(values==null)throw new IOException("Folder unavailable.");
            return parse(values,ancestors,signal);
        }
    }
    static Item single(ContentResolver resolver,Uri uri,CancellationSignal signal)throws IOException{
        try(Cursor values=resolver.query(uri,FIELDS,null,null,null,signal)){
            if(values==null||!values.moveToFirst())throw new IOException("Item unavailable.");
            Item result=item(values);
            if(result==null)throw new IOException("No document metadata.");
            return result;
        }
    }

    static Listing parse(Cursor cursor,Set<String> ancestors,CancellationSignal signal){
        Listing result=new Listing();
        Set<String> seen=new HashSet<>(ancestors);
        int count=0;
        while(cursor.moveToNext()){
            signal.throwIfCanceled();
            if(count++>=MAX_ROWS){result.limited=true;break;} // Cap work even on duplicate/malformed rows.
            Item item=item(cursor);
            if(item!=null&&seen.add(item.id))result.children.add(item);
            else result.malformed=true;
        }
        android.os.Bundle extras=cursor.getExtras();
        if(extras!=null){
            result.loading=extras.getBoolean(DocumentsContract.EXTRA_LOADING);
            result.providerError=extras.containsKey(DocumentsContract.EXTRA_ERROR);
        }
        result.children.sort(Comparator.comparing((Item entry)->!entry.folder())
                .thenComparing(entry->entry.name,String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    private static Item item(Cursor cursor){
        String id=text(cursor,Document.COLUMN_DOCUMENT_ID),mime=text(cursor,Document.COLUMN_MIME_TYPE);
        if(id==null||id.isEmpty()||mime==null||mime.isEmpty())return null;
        String label=text(cursor,Document.COLUMN_DISPLAY_NAME);
        return new Item(id,label==null?null:label.replace('\n',' ').replace('\r',' '),mime,(int)number(cursor,Document.COLUMN_FLAGS,0),
                number(cursor,Document.COLUMN_SIZE,-1),number(cursor,Document.COLUMN_LAST_MODIFIED,-1));
    }

    private static String text(Cursor cursor,String key){int i=cursor.getColumnIndex(key);return i<0||cursor.isNull(i)?null:cursor.getString(i);}
    private static long number(Cursor cursor,String key,long fallback){int i=cursor.getColumnIndex(key);return i<0||cursor.isNull(i)?fallback:cursor.getLong(i);}
    private static final class SheetSpacing {
        static void below(View child,int gap,LinearLayout parent){
            LinearLayout.LayoutParams placement=new LinearLayout.LayoutParams(-1,-2);
            placement.bottomMargin=gap;parent.addView(child,placement);
        }
    }

    private void showStatus(String title,String text){location.setText(title);status.setText(text);}
    private void showEmpty(String title,String text){emptyTitle.setText(title);emptyDetail.setText(text);}
    private void setNavigation(boolean inFolder,boolean canDisconnect,boolean canRefresh){
        navigation.removeAllViews();
        if(inFolder)ui.addAction(navigation,up);
        if(canRefresh)ui.addAction(navigation,refresh);
        if(canDisconnect)ui.addAction(navigation,disconnect);
        navigation.setVisibility(navigation.getChildCount()==0?View.GONE:View.VISIBLE);
        sheet.actions.removeAllViews();
        if(inFolder)ui.addAction(sheet.actions,locations);
        else{ui.addAction(sheet.actions,addFolder);ui.addAction(sheet.actions,pickFile);}
    }
    private void setTools(boolean allow,boolean newFolder,boolean save){
        edit.setVisibility(allow?View.VISIBLE:View.GONE);
        create.setVisibility(newFolder?View.VISIBLE:View.GONE);
        upload.setVisibility(save?View.VISIBLE:View.GONE);
        // The first visible action should align with the other sections.
        int shown=0;
        for(Button button:new Button[]{edit,create,upload})if(button.getVisibility()==View.VISIBLE){
            LinearLayout.LayoutParams lp=(LinearLayout.LayoutParams)button.getLayoutParams();
            lp.setMarginStart(shown++==0?0:ui.dp(6));button.setLayoutParams(lp);
        }
        editBar.setVisibility(shown==0?View.GONE:View.VISIBLE);
    }
    private List<FolderRow> savedRows(List<String> values){
        List<FolderRow> ready=new ArrayList<>(values.size());
        for(String value:values)ready.add(new FolderRow(value,activity.getString(R.string.cloud_saved_location),UiTheme.fileIcon(activity,2),true));
        return ready;
    }
    private int rowIcon(Item item){
        if(item.folder())return UiTheme.fileIcon(activity,2);
        if(item.mime.startsWith("image/"))return R.drawable.ic_type_photo;
        if(item.mime.startsWith("audio/"))return R.drawable.ic_type_audio;
        if(item.mime.startsWith("video/"))return R.drawable.ic_type_video;
        if("application/pdf".equals(item.mime))return R.drawable.ic_type_pdf;
        if("application/vnd.android.package-archive".equals(item.mime))return R.drawable.ic_type_apk;
        if("application/zip".equals(item.mime)||"application/x-7z-compressed".equals(item.mime))return R.drawable.ic_type_archive;
        if("text/plain".equals(item.mime))return R.drawable.ic_type_text;
        return item.virtual()||item.mime.startsWith("text/")?R.drawable.ic_type_document:R.drawable.ic_type_file;
    }
    private String rowDetail(Item item){
        if(item.folder())return CloudDocuments.this.activity.getString(R.string.cloud_documents_folder);
        if(item.virtual())return CloudDocuments.this.activity.getString(R.string.cloud_documents_provider_document);
        return item.size<0?CloudDocuments.this.activity.getString(R.string.cloud_documents_file):android.text.format.Formatter.formatFileSize(activity,item.size);
    }
    private void showRows(List<FolderRow> values,Consumer<Integer> chosen){
        rows.values=values;rows.notifyDataSetChanged();
        list.setOnItemLongClickListener(null);
        list.setOnItemClickListener((parent,view,position,id)->chosen.accept(position));
    }
    private static final class FolderRow {
        final String name,summary;
        final int icon;
        final boolean folder;
        FolderRow(String name,String summary,int icon,boolean folder){
            this.name=name;this.summary=summary;this.icon=icon;this.folder=folder;
        }
    }
    private final class FolderRows extends BaseAdapter {
        List<FolderRow> values=Collections.emptyList();
        @Override public int getCount(){return values.size();}
        @Override public FolderRow getItem(int position){return values.get(position);}
        @Override public long getItemId(int position){return position;}
        @Override public View getView(int position,View old,ViewGroup parent){
            FolderRow model=getItem(position);
            RowView row=old instanceof RowView?(RowView)old:new RowView();
            row.icon.setImageTintList(null);
            row.icon.setImageDrawable(UiTheme.styleFileGlyph(activity,activity.getDrawable(model.icon),model.folder?2:model.icon==R.drawable.ic_type_file?1:4));
            row.title.setText(model.name);row.subtitle.setText(model.summary);
            row.chevron.setVisibility(model.folder?View.VISIBLE:View.INVISIBLE);
            // Keep the ListView responsible for selection and long-press; expose one complete label.
            row.setContentDescription(model.name);
            if(android.os.Build.VERSION.SDK_INT>=30)row.setStateDescription(model.summary);
            GroupedSurface.bind(row,sheet.theme,GroupedSurface.position(position,getCount()),false);
            return row;
        }
    }
    private final class RowView extends LinearLayout {
        final ImageView icon,chevron;
        final TextView title,subtitle;
        RowView(){
            super(activity);setGravity(Gravity.CENTER_VERTICAL);setMinimumHeight(ui.dp(56));
            setPaddingRelative(ui.dp(12),ui.dp(6),ui.dp(12),ui.dp(6));
            icon=ui.icon(R.drawable.ic_type_file,Color.TRANSPARENT);
            addView(icon,new LinearLayout.LayoutParams(ui.dp(26),ui.dp(26)));
            LinearLayout labels=ui.column();labels.setPaddingRelative(ui.dp(10),0,ui.dp(8),0);
            if(android.os.Build.VERSION.SDK_INT>=30)labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            title=ui.text("",15,sheet.theme.ink,true);title.setMaxLines(2);title.setEllipsize(TextUtils.TruncateAt.END);
            title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            subtitle=ui.text("",12,sheet.theme.muted,false);
            labels.addView(title);labels.addView(subtitle);addView(labels,new LinearLayout.LayoutParams(0,-2,1));
            chevron=ui.icon(R.drawable.ic_chevron_right,sheet.theme.muted);
            addView(chevron,new LinearLayout.LayoutParams(ui.dp(18),ui.dp(18)));
        }
        @Override public void onRtlPropertiesChanged(int direction){
            super.onRtlPropertiesChanged(direction);
            if(chevron!=null)chevron.setScaleX(direction==View.LAYOUT_DIRECTION_RTL?-1:1);
        }
    }
    private Item currentFolder(){return stack.isEmpty()?null:stack.get(stack.size()-1);}
    private void enableEdits(){
        if(tree==null||mutating||editTarget!=null)return;
        Uri initial=tree;
        AppSheet dialog=prompt(CloudDocuments.this.activity.getString(R.string.cloud_documents_allow_edits_this_session),
                CloudDocuments.this.activity.getString(R.string.cloud_documents_choose_this_same_connected_folder_in_android_s));
        addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_cancel),false,dialog::dismiss);
        addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_choose_folder),true,()->{
            dialog.dismiss();
            if(closed||!initial.equals(tree))return;
            editTarget=initial;
            try{activity.startActivityForResult(editPicker(initial),EDIT_REQUEST);}
            catch(ActivityNotFoundException unavailable){editTarget=null;toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_android_s_file_picker_is_unavailable));}
        });
        dialog.show();
    }
    static Intent editPicker(Uri root){
        return new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).setFlags(READ|WRITE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI,root);
    }
    Uri acceptEditResult(int result,Intent data){
        Uri expected=editTarget;editTarget=null;
        if(closed||mutating||expected==null||!expected.equals(tree)||result!=Activity.RESULT_OK||data==null)return null;
        Uri selected=data.getData();
        if(!accepted(selected,data.getFlags(),true)||!expected.getAuthority().equals(selected.getAuthority())
                ||!DocumentsContract.getTreeDocumentId(expected).equals(DocumentsContract.getTreeDocumentId(selected))){
            toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_choose_the_same_connected_folder_to_allow_edits));return null;
        }
        if((data.getFlags()&WRITE)==0){toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_the_provider_only_granted_read_access));return null;}
        return selected;
    }
    private interface Named {void accept(String name)throws IOException;}
    private void askName(String title,String message,String initial,String action,Named selected){
        if(closed||mutating)return;
        EditText input=new EditText(activity);input.setSingleLine(true);input.setContentDescription(CloudDocuments.this.activity.getString(R.string.cloud_documents_name));input.setText(initial);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSelectAllOnFocus(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(120)});
        AppSheet dialog=prompt(title,message);
        addPromptInput(dialog,input);
        addPromptAction(dialog,CloudDocuments.this.activity.getString(R.string.cloud_documents_cancel),false,dialog::dismiss);
        addPromptAction(dialog,action,true,()->{
            try{selected.accept(CloudDocumentActions.name(input.getText().toString()));dialog.dismiss();}
            catch(IOException invalid){input.setError(FailureText.display(CloudDocuments.this.activity, invalid.getMessage()));}
        });
        dialog.show();
    }
    private void newFolder(){
        Item parent=currentFolder();Uri root=tree;
        if(parent==null||!sessionWrite||!CloudDocumentActions.creatable(parent))return;
        askName(CloudDocuments.this.activity.getString(R.string.cloud_documents_new_folder_2),CloudDocuments.this.activity.getString(R.string.cloud_documents_create_an_empty_folder_in, parent.label(activity)),"",CloudDocuments.this.activity.getString(R.string.cloud_documents_create_folder),name->
                change(root,parent,CloudDocuments.this.activity.getString(R.string.cloud_documents_creating_folder),CloudDocuments.this.activity.getString(R.string.cloud_documents_folder_created),()->CloudDocumentActions.create(
                        activity.getApplicationContext(),root,parent.id,name,Document.MIME_TYPE_DIR,null)));
    }
    private void renameItem(Item item){
        Item parent=currentFolder();Uri root=tree;
        if(parent==null||!sessionWrite||!CloudDocumentActions.renameable(item))return;
        askName(CloudDocuments.this.activity.getString(R.string.cloud_documents_rename_2, item.label(activity)),CloudDocuments.this.activity.getString(R.string.cloud_documents_change_the_name_in_file_contents_won_t, parent.label(activity)),item.name,
                CloudDocuments.this.activity.getString(R.string.cloud_documents_rename_3),name->change(root,parent,CloudDocuments.this.activity.getString(R.string.cloud_documents_renaming),CloudDocuments.this.activity.getString(R.string.cloud_documents_renamed),()->CloudDocumentActions.rename(
                        activity.getApplicationContext(),root,parent.id,item,name)));
    }
    private void pickUpload(){
        Item parent=currentFolder();
        if(parent==null||!sessionWrite||!CloudDocumentActions.creatable(parent)||closed||mutating||uploadTarget!=null)return;
        Intent picker=StudyFiles.pick(activity,false);
        if(picker==null){toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_the_trusted_local_files_picker_is_unavailable));return;}
        uploadTarget=parent.id;
        try{activity.startActivityForResult(picker,UPLOAD_REQUEST);}
        catch(ActivityNotFoundException unavailable){uploadTarget=null;toast(CloudDocuments.this.activity.getString(R.string.cloud_documents_android_s_file_picker_is_unavailable));}
    }
    void onUploadResult(int result,Intent data){
        String expected=uploadTarget;uploadTarget=null;
        Item parent=currentFolder();Uri root=tree;
        if(closed||mutating||!sessionWrite||expected==null||parent==null||!expected.equals(parent.id)
                ||result!=Activity.RESULT_OK||data==null||!accepted(data.getData(),data.getFlags(),false))return;
        Uri source=data.getData();
        run(signal->{
            CloudDocuments.Item item=CloudDocumentActions.source(activity.getApplicationContext(),source);
            return ()->askName(CloudDocuments.this.activity.getString(R.string.cloud_documents_save_a_copy_here),CloudDocuments.this.activity.getString(R.string.cloud_documents_copy_to_the_provider_will_receive_a_copy, item.name, parent.label(activity)),item.name,
                    CloudDocuments.this.activity.getString(R.string.cloud_documents_save_copy),name->change(root,parent,CloudDocuments.this.activity.getString(R.string.cloud_documents_saving_and_checking_a_new_copy),CloudDocuments.this.activity.getString(R.string.cloud_documents_copy_saved_and_read_back),()->
                            CloudDocumentActions.saveCopy(activity.getApplicationContext(),root,parent.id,source,item,name)));
        });
    }
    private interface Change { void commit()throws IOException; }
    private void change(Uri root,Item parent,String running,String success,Change action)throws IOException{
        if(closed||mutating||!sessionWrite||!root.equals(tree)||currentFolder()==null||!currentFolder().id.equals(parent.id))
            throw new IOException("The selected folder changed. Open it again.");
        cancel();mutating=true;status.setText(running);
        setControlsEnabled(false);
        try{
            MUTATIONS.execute(()->{
                String result;
                try{action.commit();result=success;}
                catch(IOException problem){result=FailureText.display(CloudDocuments.this.activity, problem.getMessage());}
                catch(RuntimeException unavailable){result=activity.getString(R.string.cloud_the_provider_did_not_confirm_the_change_refresh_and);}
                String notice=result;
                activity.runOnUiThread(()->{if(!activity.isDestroyed()){toast(notice);if(!closed){endChange();load(true);}}});
            });
        }catch(RejectedExecutionException busy){endChange();throw new IOException("File browser busy. No change was made.");}
    }
    private void endChange(){
        mutating=false;
        setControlsEnabled(true);
    }
    private void setControlsEnabled(boolean enabled){
        for(Button button:new Button[]{up,refresh,disconnect,edit,create,upload})button.setEnabled(enabled);
        for(int i=0;i<sheet.actions.getChildCount();i++)sheet.actions.getChildAt(i).setEnabled(enabled);
    }
    private void toast(String text){Toast.makeText(activity,text,Toast.LENGTH_LONG).show();}
    private interface Query {Runnable read(CancellationSignal signal)throws IOException;}
    private void cancel(){sequence++;if(pending!=null){pending.cancel();pending=null;}}
    private void run(Query query){
        cancel();
        int ticket=sequence;
        CancellationSignal signal=new CancellationSignal();
        pending=signal;
        try{worker.execute(()->{
            Runnable done;
            try{done=query.read(signal);}
            catch(OperationCanceledException cancelled){return;}
            catch(IOException|RuntimeException unavailable){
                done=()->{
                    status.setText(R.string.ui_couldn_t_read_this_location);
                    if(tree!=null&&rows.getCount()==0)showEmpty(CloudDocuments.this.activity.getString(R.string.cloud_documents_folder_unavailable),
                            CloudDocuments.this.activity.getString(R.string.cloud_documents_check_provider_access_tap_refresh_or_go_up));
                    else status.setText(R.string.ui_couldn_t_read_this_location_check_provider_access_and_try);
                };
            }
            Runnable delivery=done;
            activity.runOnUiThread(()->{if(!closed&&ticket==sequence&&!activity.isDestroyed()){pending=null;delivery.run();}});
        });}catch(RejectedExecutionException busy){if(!closed)status.setText(R.string.ui_file_browser_busy_tap_refresh);}
    }
}
