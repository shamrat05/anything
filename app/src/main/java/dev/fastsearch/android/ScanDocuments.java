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
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Locale;

final class ScanDocuments {
    static final int MAX_PAGES=32;
    static final long MAX_DRAFT_SOURCE=160L<<20;
    static final long MAX_DRAFT_MARKS=5L<<20;
    static final long RESERVED_CACHE=16L<<20;
    static final class DraftFull extends IOException {
        DraftFull(){super("The scan draft is out of image space. Remove a page or start another scan.");}
    }
    static long sourceRoom(long current,long free){
        return Math.max(0,Math.min(MAX_DRAFT_SOURCE-Math.max(0,current),Math.max(0,free)-RESERVED_CACHE));
    }
    private static final long MAX_IMAGE=20L<<20, MAX_PDF=64L<<20;
    private static final int BUFFER=64*1024;
    private ScanDocuments(){}
    static Intent camera(Context app){
        Intent request=new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        for(ResolveInfo match:app.getPackageManager().queryIntentActivities(request,
                PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY)){
            if(allowed(match))return request.setComponent(new ComponentName(match.activityInfo.packageName,match.activityInfo.name));
        }
        return null;
    }
    static Intent picker(Context app,boolean output){
        return picker(app,output,output?"application/pdf":"image/*",output?"Scanned document.pdf":null,false);
    }
    static Intent pngPicker(Context app){return picker(app,true,"image/png","Lifted mark.png",false);}
    static ToolInputPicker.Profile pageProfile(){
        return ScanPdf.supportsStillWebP()?ToolInputPicker.Profile.SCAN_IMAGES:ToolInputPicker.Profile.JPEG_PNG;
    }
    static boolean supportsPageImage(String name,long size){
        if(OfflineOcr.supportsImage(name,size))return true;
        if(name==null||size<=0||size>MAX_IMAGE)return false;
        String lower=name.toLowerCase(Locale.ROOT);
        if(lower.endsWith(".webp"))return ScanPdf.supportsStillWebP();
        return (lower.endsWith(".heic")||lower.endsWith(".heif"))&&ScanPdf.supportsHeif();
    }
    static Intent pagePicker(Context app){return picker(app,false,"image/*",null,true);}
    private static Intent picker(Context app,boolean output,String mime,String title,boolean pageFormats){
        Intent request=new Intent(output?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT)
                .setType(mime).addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        if(output)request.putExtra(Intent.EXTRA_TITLE,title);
        else {
            java.util.ArrayList<String> types=new java.util.ArrayList<>(java.util.Arrays.asList("image/jpeg","image/png"));
            if(pageFormats&&ScanPdf.supportsStillWebP())types.add("image/webp");
            if(pageFormats&&ScanPdf.supportsHeif()){types.add("image/heic");types.add("image/heif");}
            request.putExtra(Intent.EXTRA_MIME_TYPES,types.toArray(new String[0]))
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
        }
        for(String pkg:new String[]{"com.android.documentsui","com.google.android.documentsui"}){
            Intent scoped=new Intent(request).setPackage(pkg);
            ResolveInfo match=app.getPackageManager().resolveActivity(scoped,PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
            if(allowed(match)&&pkg.equals(match.activityInfo.packageName))
                return scoped.setComponent(new ComponentName(pkg,match.activityInfo.name));
        }
        return null;
    }
    private static boolean allowed(ResolveInfo info){
        return info!=null&&info.activityInfo!=null&&info.activityInfo.exported&&system(info.activityInfo.applicationInfo);
    }
    private static boolean system(ApplicationInfo info){
        return info!=null&&(info.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;
    }
    static Intent textPicker(Context app){
        // Reuse the same built-in, local-only DocumentsUI destination restrictions.
        return SmaliDocumentExport.localPicker(app,"Recognized text.txt");
    }
    static String publishText(Context app,Uri uri,String edited)throws Exception{
        if(edited==null||edited.trim().isEmpty()||edited.length()>OfflineOcr.MAX_TEXT_CHARS)
            throw new IOException("Enter a non-empty text result within the export limit.");
        byte[] bytes=edited.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,uri);
        String name;
        try(Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("The new filename is unavailable.");
            name=row.getString(0);
            if(!name.toLowerCase(Locale.ROOT).endsWith(".txt"))throw new IOException("Choose a new .txt file.");
        }
        try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"rw")){
            if(fd==null)throw new IOException("The new text file could not be opened.");
            publishTextCopy(fd,bytes);
        }
        return name;
    }
    static void publishTextCopy(ParcelFileDescriptor fd,byte[] bytes)throws Exception{
        checkInterrupted();
        if(bytes==null||bytes.length==0||bytes.length>4*OfflineOcr.MAX_TEXT_CHARS)
            throw new IOException("Enter a non-empty text result within the export limit.");
        StructStat before=Os.fstat(fd.getFileDescriptor());
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=0)
            throw new IOException("Choose a new empty file. No existing data was replaced.");
        try(ParcelFileDescriptor.AutoCloseOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(
                ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
            out.write(bytes);out.getFD().sync();
            if(Os.fstat(fd.getFileDescriptor()).st_size!=bytes.length)throw new IOException("The text file size did not match.");
            byte[] block=new byte[Math.min(8192,bytes.length)];
            for(int offset=0;offset<bytes.length;){
                checkInterrupted();
                int count=Os.pread(fd.getFileDescriptor(),block,0,Math.min(block.length,bytes.length-offset),offset);
                if(count<=0)throw new IOException("Could not verify the saved text.");
                for(int i=0;i<count;i++)if(block[i]!=bytes[offset+i])throw new IOException("Saved text did not match the result.");
                offset+=count;
            }
        }
    }
    static ScanPdf.Page importImage(Context app,Uri uri,File workspace)throws Exception{
        return importImage(app,uri,workspace,MAX_DRAFT_SOURCE);
    }
    static ScanPdf.Page importImage(Context app,Uri uri,File workspace,long remaining)throws Exception{
        return importImage(app,uri,workspace,remaining,false);
    }
    static ScanPdf.Page importPageImage(Context app,Uri uri,File workspace,long remaining)throws Exception{
        return importImage(app,uri,workspace,remaining,true);
    }
    private static ScanPdf.Page importImage(Context app,Uri uri,File workspace,long remaining,
            boolean pageFormats)throws Exception{
        String authority=uri==null?null:uri.getAuthority();
        if(uri==null||!"content".equals(uri.getScheme())||uri.getQuery()!=null||uri.getFragment()!=null
                ||(!SmaliExportPlan.localAuthority(authority)&&!"com.android.providers.media.documents".equals(authority))
                ||!DocumentsContract.isDocumentUri(app,uri))
            throw new IOException(pageFormats?"Choose a supported image from local Files.":"Choose a JPEG or PNG from local Files.");
        ProviderInfo provider=app.getPackageManager().resolveContentProvider(authority,0);
        if(provider==null||!system(provider.applicationInfo)||app.checkUriPermission(uri,android.os.Process.myPid(),
                android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED)
            throw new IOException("Android did not grant access to this local image.");
        try(InputStream input=app.getContentResolver().openInputStream(uri)){return snapshot(input,workspace,remaining,pageFormats);}
    }
    static ScanPdf.Page importLocal(ToolInputPicker.Selection input,File workspace)throws Exception{
        return importLocal(input,workspace,MAX_DRAFT_SOURCE);
    }
    static ScanPdf.Page importLocal(ToolInputPicker.Selection input,File workspace,long remaining)throws Exception{
        return importLocal(input,workspace,remaining,false);
    }
    static ScanPdf.Page importPageLocal(ToolInputPicker.Selection input,File workspace,long remaining)throws Exception{
        return importLocal(input,workspace,remaining,true);
    }
    private static ScanPdf.Page importLocal(ToolInputPicker.Selection input,File workspace,long remaining,
            boolean pageFormats)throws Exception{
        ScanPdf.Page page=null;boolean accepted=false;
        try(ParcelFileDescriptor source=input.open()){
            StructStat before=Os.fstat(source.getFileDescriptor());
            if(!(pageFormats?supportsPageImage(input.name,before.st_size):OfflineOcr.supportsImage(input.name,before.st_size)))
                throw new IOException(pageFormats?"Choose a supported still photo no larger than 20 MiB."
                        :"Choose a JPEG or PNG no larger than 20 MiB.");
            if(before.st_size>remaining)throw new DraftFull();
            try(InputStream stream=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(source.getFileDescriptor()))){
                page=snapshot(stream,workspace,remaining,pageFormats);
            }
            input.verify(source);checkInterrupted();accepted=true;return page;
        }finally{if(!accepted&&page!=null){page.thumbnail.recycle();page.source.delete();}}
    }
    static ScanPdf.Page snapshotVerifiedPreview(String path,String identity,File workspace)throws Exception{
        if(path==null||identity==null||identity.length()>256)throw new IOException("Reopen the local image before extracting text.");
        ScanPdf.Page image=null;
        boolean kept=false;
        try(ParcelFileDescriptor source=SafeFileAccess.openLocal(path)){
            StructStat before=Os.fstat(source.getFileDescriptor());
            if(!OsConstants.S_ISREG(before.st_mode)||!OfflineOcr.supportsImage(path,before.st_size)
                    ||!identity.equals(RootFileProvider.identity(before)))
                throw new IOException("This image changed or is not a supported JPEG or PNG. Reopen it first.");
            try(InputStream stream=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(source.getFileDescriptor()))){
                image=snapshot(stream,workspace);
            }
            if(!identity.equals(RootFileProvider.identity(Os.fstat(source.getFileDescriptor()))))
                throw new IOException("This image changed during import. Reopen it first.");
            checkInterrupted();kept=true;return image;
        }finally{
            if(!kept&&image!=null){image.thumbnail.recycle();image.source.delete();}
        }
    }
    static ScanPdf.Page snapshot(InputStream input,File workspace)throws Exception{
        return snapshot(input,workspace,MAX_DRAFT_SOURCE);
    }
    static ScanPdf.Page snapshot(InputStream input,File workspace,long remaining)throws Exception{
        return snapshot(input,workspace,remaining,false);
    }
    static ScanPdf.Page snapshotPage(InputStream input,File workspace,long remaining)throws Exception{
        return snapshot(input,workspace,remaining,true);
    }
    private static ScanPdf.Page snapshot(InputStream input,File workspace,long remaining,
            boolean pageFormats)throws Exception{
        long room=Math.min(remaining,sourceRoom(0,workspace.getUsableSpace()));
        if(room<=0)throw new DraftFull();
        if(input==null)throw new IOException("The image could not be opened.");
        File raw=File.createTempFile("scan-page-", ".img",workspace);
        boolean keep=false;
        try{
            try(FileOutputStream out=new FileOutputStream(raw)){
                byte[] buffer=new byte[BUFFER];long total=0;
                for(int count;(count=input.read(buffer))!=-1;){
                    checkInterrupted();
                    if(count==0||total+count>MAX_IMAGE)throw new IOException("Choose images no larger than 20 MiB each.");
                    if(total+count>room)throw new DraftFull();
                    total+=count;out.write(buffer,0,count);
                }
            }
            // Preview and export decode the same protected snapshot. Do not keep the selected input URI.
            ScanPdf.Page page=pageFormats?ScanPdf.openPage(raw):ScanPdf.openLegacyPage(raw);keep=true;return page;
        }catch(OutOfMemoryError tooBig){
            throw new IOException("Not enough memory to read that image. Try a smaller copy.",tooBig);
        }finally{if(!keep)raw.delete();}
    }
    static final class Published {
        final Uri uri;
        final String name;
        final long size;
        final byte[] digest;
        final boolean readable;
        private Published(Uri uri,String name,long size,byte[] digest,boolean readable){
            this.uri=uri;this.name=name;this.size=size;this.digest=digest.clone();this.readable=readable;
        }
    }
    static Published publish(Context app,Uri uri,File staged)throws Exception{
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,uri);String name;
        try(Cursor result=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(result==null||!result.moveToFirst()||result.isNull(0))throw new IOException("The new filename is unavailable.");
            name=result.getString(0);
            if(!name.toLowerCase(Locale.ROOT).endsWith(".pdf"))throw new IOException("Choose a new file ending in .pdf.");
        }
        try(ParcelFileDescriptor output=resolver.openFileDescriptor(uri,"rw")){
            if(output==null)throw new IOException("The new PDF could not be opened.");
            byte[] digest=publishCopy(staged,output);
            boolean readable=app.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)==PackageManager.PERMISSION_GRANTED;
            return new Published(uri,name,staged.length(),digest,readable);
        }
    }
    static byte[] publishCopy(File staged,ParcelFileDescriptor output)throws Exception{
        StructStat before=Os.fstat(output.getFileDescriptor());
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=0)
            throw new IOException("Choose a new empty file. No existing file was overwritten.");
        long expected=staged.length();
        if(expected<5||expected>MAX_PDF)throw new IOException("The new PDF exceeds the local export limit.");
        byte[] bytes=new byte[BUFFER],verify=new byte[BUFFER];
        java.security.MessageDigest sha=java.security.MessageDigest.getInstance("SHA-256");
        try(FileInputStream source=new FileInputStream(staged);
                ParcelFileDescriptor.AutoCloseOutputStream sink=new ParcelFileDescriptor.AutoCloseOutputStream(
                        ParcelFileDescriptor.dup(output.getFileDescriptor()))){
            for(int count;(count=source.read(bytes))!=-1;){checkInterrupted();sink.write(bytes,0,count);}
            sink.getFD().sync();
            if(Os.fstat(output.getFileDescriptor()).st_size!=expected)throw new IOException("The output size did not match.");
            source.getChannel().position(0);long offset=0;
            for(int count;(count=source.read(bytes))!=-1;){
                checkInterrupted();sha.update(bytes,0,count);
                for(int start=0;start<count;){
                    int n=Os.pread(output.getFileDescriptor(),verify,0,count-start,offset);
                    if(n<=0)throw new IOException("Could not verify the saved PDF.");
                    for(int i=0;i<n;i++)if(verify[i]!=bytes[start+i])throw new IOException("Saved PDF does not match the verified draft.");
                    offset+=n;start+=n;
                }
            }
        }
        return sha.digest();
    }
    static void verifyPublishedCopy(ParcelFileDescriptor file,long expected,byte[] digest)throws Exception{
        StructStat stat=Os.fstat(file.getFileDescriptor());
        if(digest==null||digest.length!=32||expected<5||expected>MAX_PDF
                ||!OsConstants.S_ISREG(stat.st_mode)||stat.st_size!=expected)
            throw new IOException("The saved PDF changed. Open it from Files to review the current copy.");
        java.security.MessageDigest sha=java.security.MessageDigest.getInstance("SHA-256");
        byte[] chunk=new byte[BUFFER];
        long count=0;
        while(count<expected){
            checkInterrupted();
            int read=Os.pread(file.getFileDescriptor(),chunk,0,(int)Math.min(BUFFER,expected-count),count);
            if(read<=0)throw new IOException("The saved PDF is incomplete.");
            sha.update(chunk,0,read);count+=read;
        }
        if(!java.security.MessageDigest.isEqual(digest,sha.digest())
                ||Os.fstat(file.getFileDescriptor()).st_size!=expected)
            throw new IOException("The saved PDF changed. Open it from Files to review the current copy.");
    }
    static void checkInterrupted()throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Canceled.");
    }
}
