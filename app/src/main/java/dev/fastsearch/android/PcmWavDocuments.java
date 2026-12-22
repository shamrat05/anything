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
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.util.Locale;

/** Reads granted local sources; writes only to a newly created, empty local document. */
final class PcmWavDocuments {
    static final long SOURCE_LIMIT=64L<<20;
    private static final int BUFFER=64*1024;
    private static final String[] PICKERS={"com.android.documentsui","com.google.android.documentsui"};
    private PcmWavDocuments(){}
    static boolean wavName(String name){
        return name!=null&&name.length()>4&&name.toLowerCase(Locale.ROOT).endsWith(".wav");
    }
    static Intent inputPicker(Context context){
        Intent request=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_LOCAL_ONLY,true);
        PackageManager manager=context.getPackageManager();
        for(String name:PICKERS){
            Intent local=new Intent(request).setPackage(name);
            ResolveInfo match=manager.resolveActivity(local,PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_SYSTEM_ONLY);
            if(match!=null&&match.activityInfo!=null&&match.activityInfo.exported
                    &&name.equals(match.activityInfo.packageName)&&system(match.activityInfo.applicationInfo))
                return local.setComponent(new ComponentName(name,match.activityInfo.name));
        }
        return null;
    }

    static final class Source {
        final String name; final File file; final PcmWavStage.Layout layout;
        Source(String name,File file,PcmWavStage.Layout layout){this.name=name;this.file=file;this.layout=layout;}
    }

    static Source primary(Context context,Uri uri,String path,boolean root,String name,String identity,
            File workspace,CancellationSignal cancellation)throws Exception{
        try(ParcelFileDescriptor fd=uri!=null?context.getContentResolver().openFileDescriptor(uri,"r",cancellation)
                :SafeFileAccess.open(context,path,root)){
            return snapshot(fd,workspace,name,identity);
        }
    }

    /** A file from the in-app picker, read again and checked as it is copied. */
    static Source picked(ToolInputPicker.Selection file,File workspace)throws Exception{
        try(ParcelFileDescriptor fd=file.open()){return snapshot(fd,workspace,file.name,file.identity);}
    }
    static Source added(Context context,Uri uri,File workspace,CancellationSignal cancellation)throws Exception{
        if(uri==null||!"content".equals(uri.getScheme())||uri.getQuery()!=null||uri.getFragment()!=null
                ||!SmaliExportPlan.localAuthority(uri.getAuthority())||!DocumentsContract.isDocumentUri(context,uri))
            throw new IOException("Choose a WAV from local Files or Downloads.");
        ProviderInfo provider=context.getPackageManager().resolveContentProvider(uri.getAuthority(),0);
        if(provider==null||!system(provider.applicationInfo)
                ||context.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)!=PackageManager.PERMISSION_GRANTED)
            throw new IOException("Android did not grant access to the selected local WAV.");
        ContentResolver resolver=context.getContentResolver();
        String name=displayName(resolver,uri);
        if(!wavName(name))throw new IOException("Choose a file named .wav.");
        try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"r",cancellation)){
            return snapshot(fd,workspace,name,null);
        }
    }

    private static Source snapshot(ParcelFileDescriptor source,File workspace,String name,String expected)throws Exception{
        if(source==null)throw new IOException("The WAV could not be opened.");
        StructStat first=Os.fstat(source.getFileDescriptor());
        if(!OsConstants.S_ISREG(first.st_mode)||first.st_size<44||first.st_size>SOURCE_LIMIT)
            throw new IOException("Choose a regular WAV between 44 bytes and 64 MiB.");
        String identity=RootFileProvider.identity(first);
        if(expected!=null&&!expected.equals(identity))
            throw new IOException("The WAV changed. Reopen the preview before editing.");
        File copy=File.createTempFile("source-", ".wav", workspace);
        boolean kept=false;
        try{
            try(FileOutputStream out=new FileOutputStream(copy)){
                byte[] data=new byte[BUFFER];
                for(long offset=0;offset<first.st_size;){
                    checkInterrupted();
                    int read=Os.pread(source.getFileDescriptor(),data,0,(int)Math.min(data.length,first.st_size-offset),offset);
                    if(read<=0)throw new IOException("The source changed while opening.");
                    out.write(data,0,read);offset+=read;
                }
            }
            if(!identity.equals(RootFileProvider.identity(Os.fstat(source.getFileDescriptor()))))
                throw new IOException("The source changed while opening.");
            PcmWavStage.Layout layout=PcmWavStage.inspect(copy);
            if(layout.rate<8000||layout.rate>192000)
                throw new IOException("This editor supports PCM WAV sample rates from 8,000 to 192,000 Hz.");
            Source value=new Source(name,copy,layout);kept=true;return value;
        }finally{if(!kept)Files.deleteIfExists(copy.toPath());}
    }

    static String publish(Context app,Uri destination,File stage,String sourceName,String secondName)throws Exception{
        return publish(app,destination,stage,sourceName,secondName,false);
    }
    static String publish(Context app,Uri destination,File stage,String sourceName,String secondName,boolean aac)throws Exception{
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,destination);
        String name=displayName(resolver,destination);
        boolean suffix=aac?name!=null&&name.length()>4&&name.toLowerCase(Locale.ROOT).endsWith(".m4a"):wavName(name);
        if(!suffix||name.equalsIgnoreCase(sourceName)||(secondName!=null&&name.equalsIgnoreCase(secondName)))
            throw new IOException("Choose a new name ending in "+(aac?".m4a":".wav")+". Sources were not changed.");
        try(ParcelFileDescriptor output=resolver.openFileDescriptor(destination,"rw")){
            if(output==null)throw new IOException("The new file could not be opened.");
            publishCopy(stage,output);
        }
        return name;
    }

    static void publishCopy(File stage,ParcelFileDescriptor output)throws Exception{
        StructStat initial=Os.fstat(output.getFileDescriptor());
        if(!OsConstants.S_ISREG(initial.st_mode)||initial.st_size!=0)
            throw new IOException("Choose a new empty file. No existing file was overwritten.");
        if(stage.length()<44||stage.length()>2*SOURCE_LIMIT+44)
            throw new IOException("The verified audio copy is unavailable.");
        byte[] bytes=new byte[BUFFER],readback=new byte[BUFFER];
        try(FileInputStream source=new FileInputStream(stage);
                ParcelFileDescriptor.AutoCloseOutputStream sink=new ParcelFileDescriptor.AutoCloseOutputStream(
                        ParcelFileDescriptor.dup(output.getFileDescriptor()))){
            sink.getChannel().position(0);
            for(int count;(count=source.read(bytes))!=-1;){checkInterrupted();sink.write(bytes,0,count);}
            sink.getFD().sync();
            if(Os.fstat(output.getFileDescriptor()).st_size!=stage.length())
                throw new IOException("The destination changed during saving.");
            source.getChannel().position(0);
            long offset=0;
            for(int count;(count=source.read(bytes))!=-1;){
                checkInterrupted();
                int compared=0;
                while(compared<count){
                    int n=Os.pread(output.getFileDescriptor(),readback,0,count-compared,offset);
                    if(n<=0)throw new IOException("The new audio file could not be verified.");
                    for(int i=0;i<n;i++)if(readback[i]!=bytes[compared+i])
                        throw new IOException("The output did not match the verified audio copy.");
                    compared+=n;offset+=n;
                }
            }
        }
    }

    private static String displayName(ContentResolver resolver,Uri item)throws IOException{
        try(Cursor row=resolver.query(item,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("Android did not return the filename.");
            return row.getString(0);
        }
    }
    private static boolean system(ApplicationInfo info){
        return info!=null&&(info.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))!=0;
    }
    private static void checkInterrupted()throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Canceled.");
    }
}
