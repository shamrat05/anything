package dev.fastsearch.android;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.IOException;
import java.util.Locale;

final class PdfWordFiles {
    private static final int MAX_OUTPUT=2*1024*1024;
    private PdfWordFiles(){}
    static Intent picker(Context context,boolean output){
        Intent intent=new Intent(output?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType(output?PdfTextDocx.MIME:"application/pdf")
                .putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        if(output)intent.putExtra(Intent.EXTRA_TITLE,"Converted PDF.docx");
        for(String pkg:new String[]{"com.android.documentsui","com.google.android.documentsui"}){
            Intent scoped=new Intent(intent).setPackage(pkg);
            ResolveInfo match=context.getPackageManager().resolveActivity(scoped,
                    PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
            if(match!=null&&match.activityInfo!=null&&match.activityInfo.exported&&pkg.equals(match.activityInfo.packageName)
                    &&system(match.activityInfo.applicationInfo))
                return scoped.setComponent(new ComponentName(pkg,match.activityInfo.name));
        }
        return null;
    }
    static ParcelFileDescriptor openInput(Context context,Uri uri)throws IOException{
        if(uri==null||!"content".equals(uri.getScheme())||uri.getQuery()!=null||uri.getFragment()!=null
                ||!SmaliExportPlan.localAuthority(uri.getAuthority())||!DocumentsContract.isDocumentUri(context,uri))
            throw new IOException("Choose a PDF from local Files or Downloads.");
        ProviderInfo provider=context.getPackageManager().resolveContentProvider(uri.getAuthority(),0);
        if(provider==null||!system(provider.applicationInfo)||context.checkUriPermission(uri,android.os.Process.myPid(),
                android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED)
            throw new IOException("Android did not provide access to the selected local PDF.");
        ParcelFileDescriptor descriptor=context.getContentResolver().openFileDescriptor(uri,"r");
        if(descriptor==null)throw new IOException("Files could not open the selected PDF.");
        return descriptor;
    }
    static String publish(Context app,Uri destination,byte[] data)throws Exception{
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,destination);
        String name;
        try(Cursor row=resolver.query(destination,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("The new filename is unavailable.");
            name=row.getString(0);
            if(!name.toLowerCase(Locale.ROOT).endsWith(".docx"))throw new IOException("Choose a new file ending in .docx.");
        }
        try(ParcelFileDescriptor descriptor=resolver.openFileDescriptor(destination,"rw")){
            if(descriptor==null)throw new IOException("Could not open the new Word file.");
            writeNew(descriptor,data);
        }
        return name;
    }

    static Uri verifiedPreview(Context app,Uri uri,String name,long size,byte[] expected)throws Exception{
        if(size<22||size>MAX_OUTPUT||expected==null||expected.length!=32)throw new IOException("No verified Word copy is available.");
        IncomingPreviewSpool.Snapshot spool=null;
        try(ParcelFileDescriptor descriptor=openInput(app,uri)){
            java.io.FileDescriptor fd=descriptor.getFileDescriptor();
            StructStat before=Os.fstat(fd);
            if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=size)
                throw new IOException("The saved Word copy changed. Open it from Android Files.");
            java.security.MessageDigest hash=java.security.MessageDigest.getInstance("SHA-256");
            spool=IncomingPreviewSpool.write(app,size,output->{
                byte[] buffer=new byte[32_768];
                for(int at=0;at<size;){
                    ScanDocuments.checkInterrupted();
                    int n=Os.pread(fd,buffer,0,(int)Math.min(buffer.length,size-at),at);
                    if(n<=0)throw new IOException("The saved Word copy couldn’t be verified.");
                    hash.update(buffer,0,n);output.write(buffer,0,n);at+=n;
                }
                if(!java.security.MessageDigest.isEqual(expected,hash.digest())
                        ||!RootFileProvider.identity(before).equals(RootFileProvider.identity(Os.fstat(fd))))
                    throw new IOException("The saved Word copy changed. Open it from Android Files.");
            });
            Uri preview=ArchivePreviewSources.publishIncoming(spool,name);
            spool=null;return preview;
        }finally{if(spool!=null)spool.close();}
    }
    static void writeNew(ParcelFileDescriptor descriptor,byte[] data)throws Exception{
        if(data==null||data.length<22||data.length>MAX_OUTPUT)throw new IOException("The Word copy exceeds the export limit.");
        java.io.FileDescriptor fd=descriptor.getFileDescriptor();
        StructStat before=Os.fstat(fd);
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=0)
            throw new IOException("Choose a new empty Word file. No existing file was overwritten.");
        byte[] read=new byte[Math.min(data.length,65536)];
        try{
            for(int at=0;at<data.length;){
                ScanDocuments.checkInterrupted();
                int n=Os.pwrite(fd,data,at,Math.min(65536,data.length-at),at);
                if(n<=0)throw new IOException("Could not write the new Word copy.");
                at+=n;
            }
            Os.fsync(fd);
            for(int at=0;at<data.length;){
                ScanDocuments.checkInterrupted();
                int n=Os.pread(fd,read,0,Math.min(read.length,data.length-at),at);
                if(n<=0)throw new IOException("Could not read the saved Word copy.");
                for(int i=0;i<n;i++)if(read[i]!=data[at+i])throw new IOException("The saved Word data did not match.");
                at+=n;
            }
            if(Os.fstat(fd).st_size!=data.length)throw new IOException("The saved Word file size did not match.");
            ScanDocuments.checkInterrupted();
        }catch(Exception failure){
            try{Os.ftruncate(fd,0);Os.fsync(fd);}
            catch(Exception rollback){
                failure.addSuppressed(rollback);
                throw new IOException("Save failed. The new file may be incomplete; check it in Files.",failure);
            }
            throw new IOException("Save failed. The chosen Word copy was left empty.",failure);
        }
    }
    static void close(ParcelFileDescriptor p){if(p!=null)try{p.close();}catch(IOException ignored){}}
    private static boolean system(ApplicationInfo info){
        return info!=null&&(info.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;
    }
}
