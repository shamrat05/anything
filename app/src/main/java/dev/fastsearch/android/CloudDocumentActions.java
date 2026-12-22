package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import static android.provider.DocumentsContract.Document;

/** Narrow SAF writer: verified new file copy, empty folder creation, and explicit metadata rename. */
final class CloudDocumentActions {
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION, WRITE=Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final int CAP=8*1024*1024;
    private CloudDocumentActions(){}

    static boolean grant(Context app,Uri uri,int flags){
        return app.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),flags)
                ==PackageManager.PERMISSION_GRANTED;
    }
    static boolean creatable(CloudDocuments.Item folder){
        return folder.folder()&&!folder.virtual()&&(folder.flags&Document.FLAG_DIR_SUPPORTS_CREATE)!=0;
    }
    // FLAG_PARTIAL is an inlined document-protocol bit, not a runtime API call.
    // Honor it even for a provider on an older OS rather than accepting partial data.
    @android.annotation.SuppressLint("InlinedApi")
    static boolean renameable(CloudDocuments.Item item){
        return !item.virtual()&&(item.flags&(Document.FLAG_PARTIAL|Document.FLAG_SUPPORTS_RENAME))==Document.FLAG_SUPPORTS_RENAME;
    }
    @android.annotation.SuppressLint("InlinedApi") // Same protocol-bit check as renameable().
    static boolean eligibleSource(CloudDocuments.Item item){
        return !item.folder()&&!item.virtual()&&(item.flags&Document.FLAG_PARTIAL)==0
                &&item.size>=0&&item.size<=CAP&&item.mime.matches("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+");
    }
    static String name(String raw)throws IOException{
        if(raw==null||raw.isEmpty()||!raw.equals(raw.trim())||raw.equals(".")||raw.equals("..")||raw.length()>120)
            throw new IOException("Use a filename of 1–120 characters without leading or trailing spaces.");
        for(int i=0;i<raw.length();){
            int c=raw.codePointAt(i);i+=Character.charCount(c);
            if(c=='/'||c=='\\'||c==':'||Character.isISOControl(c)||Character.getType(c)==Character.FORMAT
                    ||c>=0xd800&&c<=0xdfff)throw new IOException("The name contains unsupported characters.");
        }
        return raw;
    }
    private static String key(String value){
        return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
    private static void free(CloudDocuments.Listing listing,String name,String except)throws IOException{
        if(!listing.complete())throw new IOException("The provider did not return a complete folder. No change was made.");
        for(CloudDocuments.Item child:listing.children)if(!child.id.equals(except)&&key(child.name).equals(key(name)))
            throw new IOException("That name is already in this folder. Nothing was replaced.");
    }
    private static Uri inTree(Uri tree,String id){return DocumentsContract.buildDocumentUriUsingTree(tree,id);}
    static boolean returnedInTree(Uri tree,Uri uri){
        if(uri==null||!"content".equals(uri.getScheme())||!tree.getAuthority().equals(uri.getAuthority())
                ||uri.getQuery()!=null||uri.getFragment()!=null)return false;
        java.util.List<String> parts=uri.getPathSegments();
        return parts.size()==4&&"tree".equals(parts.get(0))&&DocumentsContract.getTreeDocumentId(tree).equals(parts.get(1))
                &&"document".equals(parts.get(2))&&!parts.get(3).isEmpty();
    }
    static CloudDocuments.Item source(Context app,Uri uri)throws IOException{
        if(!CloudDocuments.accepted(uri,READ,false)||!SmaliExportPlan.localAuthority(uri.getAuthority())
                ||!DocumentsContract.isDocumentUri(app,uri)||!grant(app,uri,READ))
            throw new IOException("Choose an ordinary local file from Files or Downloads.");
        ProviderInfo provider=app.getPackageManager().resolveContentProvider(uri.getAuthority(),0);
        if(provider==null||provider.applicationInfo==null
                ||(provider.applicationInfo.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))==0)
            throw new IOException("This local source provider is not supported.");
        return checkedSource(app.getContentResolver(),uri);
    }
    static CloudDocuments.Item checkedSource(ContentResolver resolver,Uri uri)throws IOException{
        CloudDocuments.Item item=CloudDocuments.single(resolver,uri,new CancellationSignal());
        if(!eligibleSource(item))throw new IOException("Choose a regular local file up to 8 MiB. Provider-native documents aren't copied.");
        return item;
    }
    @android.annotation.SuppressLint("InlinedApi") // Reject partial provider data on every OS.
    static boolean editableText(CloudDocuments.Item item){
        return "text/plain".equals(item.mime)&&!item.virtual()&&(item.flags&Document.FLAG_PARTIAL)==0
                &&item.size>=0&&item.size<=ProviderTextDraft.MAX_BYTES;
    }
    static ProviderTextDraft readText(Context app,Uri tree,String parentId,CloudDocuments.Item selected,
                                      CancellationSignal signal)throws IOException{
        ContentResolver resolver=app.getContentResolver();
        Uri doc=inTree(tree,selected.id);
        Uri folder=inTree(tree,parentId);
        if(!grant(app,folder,READ|WRITE)||!grant(app,doc,READ))
            throw new IOException("This folder no longer has the access needed to edit a copy.");
        CloudDocuments.Item destination=CloudDocuments.single(resolver,folder,signal);
        if(!destination.id.equals(parentId)||!creatable(destination))
            throw new IOException("This provider doesn't allow saving a copy in this folder.");
        CloudDocuments.Item live=child(CloudDocuments.children(resolver,tree,parentId,signal),selected.id);
        if(!same(live,selected)||!editableText(live))throw new IOException("Only unchanged UTF-8 plain-text files up to 128 KiB can be edited.");
        try(android.content.res.AssetFileDescriptor incoming=resolver.openAssetFileDescriptor(doc,"r",signal)){
            if(incoming==null)throw new IOException("This provider could not open the text file.");
            try(InputStream input=incoming.createInputStream()){
                ProviderTextDraft draft=ProviderTextDraft.read(input,(int)live.size,signal::throwIfCanceled);
                CloudDocuments.Item after=CloudDocuments.single(resolver,doc,signal);
                if(!same(live,after)||!editableText(after)||!grant(app,doc,READ))
                    throw new IOException("The source changed while it was being read.");
                return draft;
            }
        }
    }
    static void saveRevisedText(Context app,Uri tree,String parent,CloudDocuments.Item selected,
                                ProviderTextDraft original,String requested,byte[] bytes)throws IOException{
        ProviderTextDraft current=readText(app,tree,parent,selected,new CancellationSignal());
        if(!original.sameSource(current))throw new IOException("The original text changed. Open it again before saving a copy.");
        create(app,tree,parent,requested,"text/plain",bytes);
    }
    private static byte[] snapshot(Context app,Uri uri,CloudDocuments.Item selected)throws IOException{
        CloudDocuments.Item current=source(app,uri);
        if(!same(current,selected))throw new IOException("The selected local file changed. Choose it again.");
        ParcelFileDescriptor fd=app.getContentResolver().openFileDescriptor(uri,"r");
        if(fd==null)throw new IOException("Files could not open the local source.");
        try(InputStream input=new ParcelFileDescriptor.AutoCloseInputStream(fd)){
            StructStat before=Os.fstat(fd.getFileDescriptor());
            if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=current.size)throw new IOException("Choose an unchanged regular local file.");
            byte[] bytes=new byte[(int)before.st_size];
            for(int at=0;at<bytes.length;){
                int n=input.read(bytes,at,bytes.length-at);
                if(n<=0)throw new IOException("The selected local file changed while reading.");
                at+=n;
            }
            if(input.read()!=-1||!RootFileProvider.identity(before).equals(RootFileProvider.identity(Os.fstat(fd.getFileDescriptor()))))
                throw new IOException("The selected local file changed while reading.");
            return bytes;
        }catch(android.system.ErrnoException unavailable){throw new IOException("Couldn’t verify the local source.",unavailable);}
    }
    static boolean same(CloudDocuments.Item a,CloudDocuments.Item b){
        return a.id.equals(b.id)&&a.name.equals(b.name)&&a.mime.equals(b.mime)&&a.size==b.size&&a.modified==b.modified;
    }
    interface Backend {
        boolean permits(Uri document);
        CloudDocuments.Item item(Uri uri)throws IOException;
        CloudDocuments.Listing list(Uri tree,String parent)throws IOException;
        Uri create(Uri parent,String mime,String name)throws IOException;
        Uri rename(Uri uri,String name)throws IOException;
        InputStream read(Uri uri)throws IOException;
        OutputStream write(Uri uri)throws IOException;
    }
    private static Backend saf(Context app){
        ContentResolver r=app.getContentResolver();
        return new Backend(){
            public boolean permits(Uri uri){return grant(app,uri,READ|WRITE);}
            public CloudDocuments.Item item(Uri uri)throws IOException{return CloudDocuments.single(r,uri,new CancellationSignal());}
            public CloudDocuments.Listing list(Uri tree,String parent)throws IOException{return CloudDocuments.children(r,tree,parent,new CancellationSignal());}
            public Uri create(Uri parent,String mime,String name)throws IOException{return DocumentsContract.createDocument(r,parent,mime,name);}
            public Uri rename(Uri uri,String name)throws IOException{return DocumentsContract.renameDocument(r,uri,name);}
            public InputStream read(Uri uri)throws IOException{return r.openInputStream(uri);}
            public OutputStream write(Uri uri)throws IOException{return r.openOutputStream(uri,"w");}
        };
    }
    private static Uri parent(Backend backend,Uri tree,String id)throws IOException{
        Uri parent=inTree(tree,id);
        if(!backend.permits(parent))throw new IOException("Android no longer grants permission to edit this folder.");
        return parent;
    }
    static void savePicked(Context app,Uri tree,String parent,ToolInputPicker.Selection file,String mime,String requested)throws IOException{
        byte[] bytes;
        try(android.os.ParcelFileDescriptor opened=file.open();java.io.FileInputStream input=new java.io.FileInputStream(opened.getFileDescriptor())){
            long size=input.getChannel().size();
            if(size>CAP)throw new IOException("Choose a regular local file up to 8 MiB. Provider-native documents aren't copied.");
            bytes=new byte[(int)size];
            new java.io.DataInputStream(input).readFully(bytes);
            file.verify(opened);
        }catch(IOException known){throw known;}
        catch(Exception unavailable){throw new IOException("The selected file could not be read.",unavailable);}
        create(app,tree,parent,requested,mime,bytes);
    }
    static void saveCopy(Context app,Uri tree,String parent,Uri from,CloudDocuments.Item selected,String requested)throws IOException{
        byte[] bytes=snapshot(app,from,selected);
        create(app,tree,parent,requested,selected.mime,bytes);
    }
    static void create(Context app,Uri tree,String parentId,String requested,String mime,byte[] bytes)throws IOException{
        create(saf(app),tree,parentId,requested,mime,bytes);
    }
    static void create(Backend backend,Uri tree,String parentId,String requested,String mime,byte[] bytes)throws IOException{
        requested=name(requested);
        if(bytes==null&&!Document.MIME_TYPE_DIR.equals(mime)||bytes!=null&&(bytes.length>CAP||Document.MIME_TYPE_DIR.equals(mime)))
            throw new IOException("This cannot be saved as a new item.");
        Uri parent=parent(backend,tree,parentId);
        CloudDocuments.Item live=backend.item(parent);
        if(!parentId.equals(live.id)||!creatable(live))throw new IOException("This provider does not allow creating items here.");
        CloudDocuments.Listing before=backend.list(tree,parentId);
        free(before,requested,null);
        Set<String> existing=new HashSet<>();
        for(CloudDocuments.Item item:before.children)existing.add(item.id);
        if(!backend.permits(parent))throw new IOException("Write access changed. No change was made.");
        try{
            Uri made=backend.create(parent,mime,requested);
            if(!returnedInTree(tree,made))throw new IOException();
            String id=DocumentsContract.getDocumentId(made);
            if(id.equals(parentId)||id.equals(DocumentsContract.getTreeDocumentId(tree))||existing.contains(id))throw new IOException();
            CloudDocuments.Item item=child(backend,tree,parentId,id);
            if(!requested.equals(item.name)||!mime.equals(item.mime)||item.virtual())throw new IOException();
            if(bytes==null){if(!item.folder())throw new IOException();return;}
            if((item.flags&Document.FLAG_SUPPORTS_WRITE)==0||!backend.permits(made)||item.size!=0)throw new IOException();
            // Open without truncation, and only the just-created, independently verified empty document.
            try(OutputStream out=backend.write(made)){
                if(out==null)throw new IOException();
                out.write(bytes);out.flush();
            }
            try(InputStream check=backend.read(made)){
                if(check==null)throw new IOException();
                byte[] block=new byte[32768];int at=0;
                while(at<bytes.length){
                    int n=check.read(block,0,Math.min(block.length,bytes.length-at));
                    if(n<=0)throw new IOException();
                    for(int i=0;i<n;i++)if(bytes[at+i]!=block[i])throw new IOException();
                    at+=n;
                }
                if(check.read()!=-1)throw new IOException();
            }
        }catch(IOException|RuntimeException failure){
            // No cleanup mutation on a provider whose response we could not verify.
            throw new IOException("Couldn’t verify the new item. Refresh and check for an empty or incomplete copy before retrying.",failure);
        }
    }
    private static CloudDocuments.Item child(Backend backend,Uri tree,String parent,String id)throws IOException{
        return child(backend.list(tree,parent),id);
    }
    private static CloudDocuments.Item child(CloudDocuments.Listing found,String id)throws IOException{
        if(!found.complete())throw new IOException("The provider did not return a complete folder.");
        for(CloudDocuments.Item item:found.children)if(item.id.equals(id))return item;
        throw new IOException("The item is no longer in this folder.");
    }
    static void rename(Context app,Uri tree,String parentId,CloudDocuments.Item selected,String requested)throws IOException{
        rename(saf(app),tree,parentId,selected,requested);
    }
    static void rename(Backend backend,Uri tree,String parentId,CloudDocuments.Item selected,String requested)throws IOException{
        requested=name(requested);
        if(requested.equals(selected.name))throw new IOException("Enter a different name.");
        parent(backend,tree,parentId);
        CloudDocuments.Listing before=backend.list(tree,parentId);
        CloudDocuments.Item live=child(before,selected.id);
        Uri doc=inTree(tree,live.id);
        if(!same(live,selected)||!renameable(live)||!backend.permits(doc))
            throw new IOException("This item changed or can’t be renamed. Refresh and try again.");
        free(before,requested,live.id);
        try{
            Uri changed=backend.rename(doc,requested);
            if(!returnedInTree(tree,changed))throw new IOException();
            String id=DocumentsContract.getDocumentId(changed);
            if(!live.id.equals(id))for(CloudDocuments.Item item:before.children)if(item.id.equals(id))throw new IOException();
            CloudDocuments.Item after=child(backend,tree,parentId,id);
            if(!after.name.equals(requested)||!after.mime.equals(live.mime)||after.virtual())throw new IOException();
        }catch(IOException|RuntimeException failure){
            throw new IOException("Couldn’t verify the rename. Refresh and check the current name before retrying.",failure);
        }
    }
}
