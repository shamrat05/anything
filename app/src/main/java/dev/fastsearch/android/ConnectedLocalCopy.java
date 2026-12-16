package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Direct read of one provider file and create-only local save. No provider writes or automatic opening. */
final class ConnectedLocalCopy {
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION,WRITE=Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private ConnectedLocalCopy(){}

    static final String UNSUPPORTED="Saving a verified local copy requires Android 8.1 or newer. Use the provider’s app to save a copy.";
    static boolean supported(){return Build.VERSION.SDK_INT>=Build.VERSION_CODES.O_MR1;}
    private static void requireSupported()throws IOException{
        if(!supported())throw new IOException(UNSUPPORTED);
    }

    // Inlined protocol flag: preserving this check also rejects backported partial rows.
    @android.annotation.SuppressLint("InlinedApi")
    static boolean eligible(CloudDocuments.Item item){
        return supported()&&(item.flags&DocumentsContract.Document.FLAG_PARTIAL)==0
                &&ConnectedCopyPolicy.eligible(item.folder(),item.virtual(),item.size);
    }

    static Intent picker(Context context,String name){
        if(!supported())return null;
        Intent intent=SmaliDocumentExport.localPicker(context,ConnectedCopyPolicy.filename(name));
        // Start on Downloads where supported; the system user can choose another trusted local location.
        if(intent!=null)intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI,DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents","primary:"+Environment.DIRECTORY_DOWNLOADS));
        return intent;
    }

    static byte[] snapshot(Context app,Uri uri,CloudDocuments.Item shown,CancellationSignal signal)throws Exception{
        requireSupported();
        if(!eligible(shown))throw new IOException("Only regular, non-provider-native files up to 8 MiB can be saved.");
        ContentResolver resolver=app.getContentResolver();
        BooleanSupplier canceled=signal::isCanceled;
        verifySource(app,uri,shown,signal);
        ParcelFileDescriptor opened=resolver.openFileDescriptor(uri,"r",signal);
        if(opened==null)throw new IOException("The provider did not supply a readable file.");
        try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(opened)){
            StructStat initial=Os.fstat(opened.getFileDescriptor());
            if(!regular(initial)||initial.st_size!=shown.size)
                throw new IOException("The provider did not supply the listed regular file. Open it in the provider’s app.");
            byte[] result=ConnectedCopyPolicy.read(input,shown.size,canceled);
            if(!sameRevision(initial,Os.fstat(opened.getFileDescriptor()),shown.size))
                throw new IOException("The source changed while it was read. Refresh and try again.");
            verifySource(app,uri,shown,signal);
            return result;
        }
    }

    private static void verifySource(Context app,Uri uri,CloudDocuments.Item shown,CancellationSignal signal)throws IOException{
        ConnectedCopyPolicy.check(signal::isCanceled);
        if(!CloudDocumentActions.grant(app,uri,READ))
            throw new IOException("Read access was lost. Reopen the file from its provider.");
        CloudDocuments.Item now=CloudDocuments.single(app.getContentResolver(),uri,signal);
        if(!eligible(now)||!ConnectedCopyPolicy.sameMetadata(shown.id,shown.name,shown.mime,shown.size,shown.modified,
                now.id,now.name,now.mime,now.size,now.modified))
            throw new IOException("The source changed. Refresh and select it again. Nothing was saved.");
    }

    static final class Receipt {
        final String name,path,identity;
        final long size;
        Receipt(String name,String path,String identity,long size){
            this.name=name;this.path=path;this.identity=identity;this.size=size;
        }
        Intent reveal(Context app){
            if(path==null)return null;
            return IncomingFile.route(app,new IncomingFile.Verified(name,path,identity,size,null),true);
        }
    }

    static Receipt save(Context app,Uri source,Uri uri,int flags,byte[] bytes,CancellationSignal signal)throws Exception{
        requireSupported();
        if(bytes==null||!ConnectedCopyPolicy.eligible(false,false,bytes.length))throw new IOException("The local copy expired.");
        BooleanSupplier canceled=signal::isCanceled;
        ConnectedCopyPolicy.check(canceled);
        String name=null;
        try{
            if((flags&(READ|WRITE))!=(READ|WRITE))throw new Refusal("Android did not grant read and write access. Nothing was written.");
            ContentResolver resolver;
            try{resolver=SmaliDocumentExport.requireLocalDestination(app,uri);}
            catch(IOException rejected){throw new Refusal(rejected.getMessage()+" Nothing was written.");}
            if(!CloudDocumentActions.grant(app,uri,READ))throw new Refusal("Android did not grant readback access. Nothing was written.");
            if(uri.getAuthority().equals(source.getAuthority())&&DocumentsContract.getDocumentId(uri).equals(DocumentsContract.getDocumentId(source)))
                throw new Refusal("Choose a different new local file. The original was not changed.");
            name=displayName(resolver,uri,signal);
            StructStat written;
            try(ParcelFileDescriptor target=resolver.openFileDescriptor(uri,"rw",signal)){
                if(target==null)throw new IOException("Android could not open the new local file.");
                writeNew(target.getFileDescriptor(),bytes,canceled);
                written=Os.fstat(target.getFileDescriptor());
            }
            try(ParcelFileDescriptor reopened=resolver.openFileDescriptor(uri,"r",signal)){
                StructStat saved=reopened==null?null:Os.fstat(reopened.getFileDescriptor());
                if(saved==null||!sameRevision(written,saved,bytes.length)||!name.equals(displayName(resolver,uri,signal)))
                    throw new IOException("The destination changed after saving.");
                String identity=RootFileProvider.identity(saved);
                String path=IncomingFile.exactSharedPath(app,uri,reopened,identity);
                ConnectedCopyPolicy.check(canceled);
                return new Receipt(name,path,identity,bytes.length);
            }
        }catch(Exception uncertain){
            String problem=uncertain instanceof Occupied?app.getString(R.string.connected_local_copy_detail_android_returned_a_nonempty_or_unsafe_destination_no_existing_file)
                    :uncertain instanceof Refusal?uncertain.getMessage():app.getString(R.string.connected_local_copy_detail_couldn_t_verify_the_new_local_copy_the_original_wasn);
            String item=name==null?"the new file":"“"+name+"”";
            throw new IOException(problem+" Before retrying, check "+item
                    +" in the local folder you selected in Android Files. A new file may be empty or incomplete.",uncertain);
        }
    }

    private static String displayName(ContentResolver resolver,Uri uri,CancellationSignal signal)throws IOException{
        try(Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null,signal)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("Android did not return a local filename.");
            String name=row.getString(0);
            if(name==null||name.isEmpty()||name.length()>255||row.moveToNext()||name.indexOf('/')>=0||name.indexOf('\\')>=0
                    ||name.codePoints().anyMatch(cp->Character.isISOControl(cp)||Character.getType(cp)==Character.FORMAT))
                throw new IOException("Android did not return a verifiable local filename.");
            return name;
        }
    }

    static void writeNew(FileDescriptor target,byte[] bytes,BooleanSupplier canceled)throws Exception{
        requireSupported();
        if(bytes==null||!ConnectedCopyPolicy.eligible(false,false,bytes.length))throw new IOException("Invalid copy size.");
        ConnectedCopyPolicy.check(canceled);
        StructStat initial=Os.fstat(target);
        if(!regular(initial)||initial.st_nlink!=1||initial.st_size!=0)
            throw new Occupied();
        boolean touched=false;
        try{
            for(int at=0;at<bytes.length;){
                ConnectedCopyPolicy.check(canceled);
                int count=Os.pwrite(target,bytes,at,Math.min(ConnectedCopyPolicy.BLOCK,bytes.length-at),at);
                if(count<=0)throw new IOException("Android could not write the local copy.");
                touched=true;at+=count;
            }
            Os.fsync(target);
            StructStat written=Os.fstat(target);
            if(!regular(written)||written.st_nlink!=1||!sameInode(initial,written)||written.st_size!=bytes.length)
                throw new IOException("The local file changed while writing.");
            byte[] check=new byte[Math.min(ConnectedCopyPolicy.BLOCK,bytes.length)];
            for(int at=0;at<bytes.length;){
                ConnectedCopyPolicy.check(canceled);
                int count=Os.pread(target,check,0,Math.min(check.length,bytes.length-at),at);
                if(count<=0||!ConnectedCopyPolicy.match(bytes,at,check,count))throw new IOException("Local readback did not match.");
                at+=count;
            }
            if(!sameRevision(written,Os.fstat(target),bytes.length))throw new IOException("The local file changed during verification.");
            ConnectedCopyPolicy.check(canceled);
        }catch(Exception failure){
            if(touched)throw new IOException("Couldn’t verify the new local copy. Check the new file in Android Files before retrying. The source wasn’t changed.",failure);
            throw failure;
        }
    }

    private static final class Refusal extends IOException {
        Refusal(String message){super(message);}
    }
    private static final class Occupied extends IOException {
        Occupied(){super("Choose a new empty local file. No existing file was overwritten.");}
    }

    private static boolean regular(StructStat value){return OsConstants.S_ISREG(value.st_mode);}
    private static boolean sameInode(StructStat one,StructStat two){return one.st_dev==two.st_dev&&one.st_ino==two.st_ino;}
    private static boolean sameRevision(StructStat one,StructStat two,long expected){
        // Seconds alone on API 26 cannot prove that the exact revision is unchanged.
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.O_MR1)return false;
        return regular(two)&&sameInode(one,two)&&one.st_size==expected&&two.st_size==expected
                &&one.st_mtim.equals(two.st_mtim)&&one.st_ctim.equals(two.st_ctim);
    }
}
