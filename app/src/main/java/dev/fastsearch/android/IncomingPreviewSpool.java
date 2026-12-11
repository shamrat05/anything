package dev.fastsearch.android;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.StatFs;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Temporary local cache for explicit incoming previews only; never exposes the backing path. */
final class IncomingPreviewSpool {
    private static final long BUDGET=80L*1024*1024,FREE_FLOOR=32L*1024*1024;
    private static final long LIFETIME_MILLIS=30L*60*1000;
    private static final int MAX_FILES=5;
    private static final String DIRECTORY="incoming-preview-private";
    private static final Object LOCK=new Object();
    private static final ScheduledThreadPoolExecutor CLEANUP=new ScheduledThreadPoolExecutor(1,task->{
        Thread thread=new Thread(task,"incoming-preview-cleanup");thread.setDaemon(true);return thread;
    });
    static { CLEANUP.setRemoveOnCancelPolicy(true); }
    private static File readyDirectory;
    private static int active;
    private static long used;
    private IncomingPreviewSpool(){}

    static void cleanupAfterRestart(Context context){
        Context app=context.getApplicationContext();
        if(app==null)app=context;
        Context owner=app;
        CLEANUP.execute(()->{
            try {
                if(new File(owner.getCacheDir(),DIRECTORY).exists())ready(owner);
            }catch(Exception unavailable){/* Preview preparation retries cleanup before any new use. */}
        });
    }

    private static File ready(Context context)throws Exception{
        synchronized(LOCK){
            if(readyDirectory!=null)return readyDirectory;
            File dir=new File(context.getCacheDir(),DIRECTORY);
            try{Os.mkdir(dir.getPath(),0700);}
            catch(ErrnoException exists){if(exists.errno!=OsConstants.EEXIST)throw exists;}
            StructStat stat=Os.lstat(dir.getPath());
            if(!OsConstants.S_ISDIR(stat.st_mode)||stat.st_uid!=Process.myUid()||(stat.st_mode&0077)!=0)
                throw new IOException("Could not prepare private preview storage.");
            try(DirectoryStream<Path> entries=Files.newDirectoryStream(dir.toPath(),"preview-*.spool")){
                for(Path entry:entries){
                    PreviewText.cancelled();
                    String leaf=entry.getFileName().toString();
                    if(leaf.matches("preview-[0-9a-f-]{36}\\.spool"))
                        Files.deleteIfExists(entry);
                }
            }
            readyDirectory=dir;
            return dir;
        }
    }

    static Snapshot write(Context context,long size,ArchiveEntryFile.Writer writer)throws Exception{
        if(size<0||size>ArchiveEntryFile.MAX_BYTES)throw new IOException("The shared file exceeds the preview limit.");
        File dir=ready(context);
        synchronized(LOCK){
            long available=new StatFs(dir.getPath()).getAvailableBytes();
            if(active>=MAX_FILES||size>BUDGET-used||size>available-FREE_FLOOR)
                throw new IOException("Not enough private preview space. Close another preview and try again.");
            active++;used+=size;
        }
        File file=new File(dir,"preview-"+UUID.randomUUID()+".spool");
        boolean created=false,owned=false;
        try {
            FileDescriptor writable=Os.open(file.getPath(),OsConstants.O_RDWR|OsConstants.O_CREAT|OsConstants.O_EXCL
                    |OsConstants.O_NOFOLLOW|closeOnExec(),0600);
            created=true;
            StructStat completed;
            try {
                try(ParcelFileDescriptor.AutoCloseOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(
                        ParcelFileDescriptor.dup(writable))){
                    writer.write(new java.io.OutputStream(){
                        private long remaining=size;
                        @Override public void write(int value)throws IOException{
                            if(remaining<1)throw new IOException("The preview copy exceeded its requested size.");
                            out.write(value);remaining--;
                        }
                        @Override public void write(byte[] bytes,int offset,int count)throws IOException{
                            if(count<0||count>remaining)throw new IOException("The preview copy exceeded its requested size.");
                            out.write(bytes,offset,count);remaining-=count;
                        }
                    });
                }
                completed=Os.fstat(writable);
                if(!privateRegular(completed)||completed.st_size!=size)throw new IOException("The preview copy size changed.");
            }finally{Os.close(writable);}
            Snapshot snapshot=new Snapshot(file,size,RootFileProvider.identity(completed));
            try(ParcelFileDescriptor validated=snapshot.open()){
                if(validated.getStatSize()!=size)throw new IOException("Could not reopen the private preview.");
            }
            owned=true;
            return snapshot;
        }finally{
            if(!owned&&(!created||unlink(file)))releaseReservation(size);
        }
    }

    private static boolean privateRegular(StructStat stat){
        return OsConstants.S_ISREG(stat.st_mode)&&stat.st_uid==Process.myUid()
                &&(stat.st_mode&0077)==0&&stat.st_nlink==1;
    }
    private static int closeOnExec(){return Build.VERSION.SDK_INT>=27?OsConstants.O_CLOEXEC:0;}
    private static boolean unlink(File file){
        try{Files.deleteIfExists(file.toPath());return true;}
        catch(IOException|RuntimeException failure){return false;}
    }
    private static void releaseReservation(long size){
        synchronized(LOCK){active--;used-=size;}
    }

    static final class Snapshot implements AutoCloseable{
        final long size;
        private final File file;
        private final String identity;
        private final long until=SystemClock.elapsedRealtime()+LIFETIME_MILLIS;
        private ScheduledFuture<?> expiration;
        private boolean closed;
        Snapshot(File file,long size,String identity){this.file=file;this.size=size;this.identity=identity;}
        synchronized boolean expired(){return closed||SystemClock.elapsedRealtime()>=until;}
        synchronized void arm(Uri uri){
            if(!closed)expiration=CLEANUP.schedule(()->ArchivePreviewSources.release(uri),
                    Math.max(0,until-SystemClock.elapsedRealtime()),TimeUnit.MILLISECONDS);
        }
        synchronized ParcelFileDescriptor open()throws FileNotFoundException{
            if(expired())throw new FileNotFoundException("This shared preview expired. Open it again from the source app.");
            FileDescriptor opened=null;
            try{
                opened=Os.open(file.getPath(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK|closeOnExec(),0);
                StructStat actual=Os.fstat(opened);
                if(!privateRegular(actual)||actual.st_size!=size||!identity.equals(RootFileProvider.identity(actual)))
                    throw new IOException("Private preview changed.");
                // Opening by the verified app-private name gives each client its own seek offset.
                return ParcelFileDescriptor.dup(opened);
            }catch(Exception unavailable){
                throw new FileNotFoundException("Could not reopen the private preview.");
            }finally{
                if(opened!=null)try{Os.close(opened);}catch(ErrnoException ignored){}
            }
        }
        @Override public synchronized void close(){
            if(closed)return;
            closed=true;
            if(expiration!=null)expiration.cancel(false);
            // Keep a failed cleanup charged until the next process reconciles private cache orphans.
            if(unlink(file))releaseReservation(size);
        }
    }
}
