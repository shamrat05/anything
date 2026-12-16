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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

import dev.fastsearch.core.StudyText;
import dev.fastsearch.core.StudyBackup;

final class StudyFiles {
    static Intent pick(Context context,boolean export){return pick(context,export,false);}
    static Intent pick(Context context,boolean export,boolean backup){
        Intent intent=new Intent(export?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(export?"application/octet-stream":"*/*").putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        if(export)intent.putExtra(Intent.EXTRA_TITLE,backup?"Study deck.studybak":"Study cards.tsv");
        for(String pkg:new String[]{"com.android.documentsui","com.google.android.documentsui"}){
            Intent scoped=new Intent(intent).setPackage(pkg);
            ResolveInfo actual=context.getPackageManager().resolveActivity(scoped,
                    PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
            if(actual!=null&&actual.activityInfo!=null&&actual.activityInfo.exported
                    &&pkg.equals(actual.activityInfo.packageName)&&system(actual.activityInfo.applicationInfo))
                return scoped.setComponent(new ComponentName(pkg,actual.activityInfo.name));
        }
        return null;
    }
    static byte[] read(Context app,Uri uri)throws IOException{return read(app,uri,false);}
    static byte[] read(Context app,Uri uri,boolean backup)throws IOException{
        requireLocalSource(app,uri,backup?app.getString(R.string.study_files_detail_choose_a_local_study_backup_from_files_or_downloads):app.getString(R.string.study_files_detail_choose_a_local_card_text_file_from_files_or_downloads));
        try(InputStream source=app.getContentResolver().openInputStream(uri)){
            return readContents(source,backup);
        }
    }
    static byte[] read(ToolInputPicker.Selection selected,boolean backup)throws Exception{
        ParcelFileDescriptor descriptor=selected.open();
        try(InputStream source=new ParcelFileDescriptor.AutoCloseInputStream(descriptor)){
            byte[] bytes=readContents(source,backup);
            selected.verify(descriptor);
            return bytes;
        }
    }
    private static byte[] readContents(InputStream source,boolean backup)throws IOException{
        int limit=backup?StudyBackup.MAX_BYTES:StudyText.MAX_BYTES;
        try(ByteArrayOutputStream bytes=new ByteArrayOutputStream()){
            if(source==null)throw new IOException("Files could not read the selected card file.");
            byte[] scratch=new byte[16_384];
            for(int n;(n=source.read(scratch))!=-1;){
                StudyStore.checkCanceled();
                if(n<=0||bytes.size()+n>limit)throw new IOException(backup?
                        "The backup exceeds 16 MiB or could not be read.":"The card file exceeds 2 MiB or could not be read.");
                bytes.write(scratch,0,n);
            }
            return bytes.toByteArray();
        }
    }
    private static void requireLocalSource(Context app,Uri uri,String choose)throws IOException{
        if(uri==null||!"content".equals(uri.getScheme())||uri.getQuery()!=null||uri.getFragment()!=null
                ||!SmaliExportPlan.localAuthority(uri.getAuthority())||!DocumentsContract.isDocumentUri(app,uri))
            throw new IOException(choose);
        ProviderInfo provider=app.getPackageManager().resolveContentProvider(uri.getAuthority(),0);
        if(provider==null||!system(provider.applicationInfo)||app.checkUriPermission(uri,android.os.Process.myPid(),
                android.os.Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED)
            throw new IOException("Android did not grant access to this local card file.");
    }
    static String publish(Context app,Uri uri,byte[] data)throws Exception{return publish(app,uri,data,false);}
    static String publish(Context app,Uri uri,byte[] data,boolean backup)throws Exception{
        String suffix=backup?".studybak":".tsv";
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,uri);
        String name;
        try(Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("The new filename is unavailable.");
            name=row.getString(0);
            if(!name.toLowerCase(Locale.ROOT).endsWith(suffix))throw new IOException("Use a new filename ending in "+suffix+".");
        }
        try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"rw")){
            if(fd==null)throw new IOException("Files could not open the new copy.");
            writeNew(fd,data,backup?StudyBackup.MAX_BYTES:StudyText.MAX_BYTES);
        }
        return name;
    }
    static void writeNew(ParcelFileDescriptor descriptor,byte[] data)throws Exception{writeNew(descriptor,data,StudyText.MAX_BYTES);}
    static void writeNew(ParcelFileDescriptor descriptor,byte[] data,int limit)throws Exception{
        if(data==null||data.length==0||data.length>limit)throw new IOException("Study copy exceeds the export limit.");
        java.io.FileDescriptor fd=descriptor.getFileDescriptor();
        StructStat initial=Os.fstat(fd);
        if(!OsConstants.S_ISREG(initial.st_mode)||initial.st_size!=0)
            throw new IOException("Choose a new empty file. No existing file was overwritten.");
        byte[] read=new byte[Math.min(data.length,65536)];
        try{
            for(int at=0;at<data.length;){
                StudyStore.checkCanceled();
                int n=Os.pwrite(fd,data,at,Math.min(65536,data.length-at),at);
                if(n<=0)throw new IOException("The copy could not be written.");
                at+=n;
            }
            Os.fsync(fd);
            if(Os.fstat(fd).st_size!=data.length)throw new IOException("The copy size did not match.");
            for(int at=0;at<data.length;){
                StudyStore.checkCanceled();
                int n=Os.pread(fd,read,0,Math.min(read.length,data.length-at),at);
                if(n<=0)throw new IOException("The copy could not be read back.");
                for(int i=0;i<n;i++)if(read[i]!=data[at+i])throw new IOException("The copy did not match.");
                at+=n;
            }
            StudyStore.checkCanceled();
        }catch(Exception failure){
            try{Os.ftruncate(fd,0);Os.fsync(fd);}
            catch(Exception rollback){
                failure.addSuppressed(rollback);
                throw new IOException("Save failed. Check for an incomplete copy in Files.",failure);
            }
            throw new IOException("Save failed. The chosen file was left empty.",failure);
        }
    }
    private static boolean system(ApplicationInfo info){
        return info!=null&&(info.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;
    }
    private StudyFiles(){}
}
