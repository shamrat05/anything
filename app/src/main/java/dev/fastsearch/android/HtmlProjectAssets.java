package dev.fastsearch.android;

import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.InputStream;

/** Separate, non-root file authority, available only after consent for this exact HTML document. */
final class HtmlProjectAssets implements HtmlOfflinePage.Reader {
    private final String directory;
    private final long device, inode;

    private HtmlProjectAssets(String directory,StructStat stat){
        this.directory=directory;device=stat.st_dev;inode=stat.st_ino;
    }

    static HtmlProjectAssets open(String source,String expectedIdentity) throws Exception {
        if(source==null||expectedIdentity==null)return null;
        File parent=new File(source).getParentFile();
        if(parent==null||parent.getParentFile()==null||!parent.getPath().equals(parent.getCanonicalPath()))return null;
        StructStat stat=Os.lstat(parent.getPath());
        if(!OsConstants.S_ISDIR(stat.st_mode))return null;
        HtmlProjectAssets scope=new HtmlProjectAssets(parent.getPath(),stat);
        try(ParcelFileDescriptor local=SafeFileAccess.openLocal(source)){
            return scope.sameRoot() && expectedIdentity.equals(RootFileProvider.identity(Os.fstat(local.getFileDescriptor())))
                    ?scope:null;
        }
    }

    @Override public byte[] read(String relative,int limit) throws Exception {
        if(relative==null||!relative.equals(HtmlOfflinePage.resolve("",relative))
                ||HtmlOfflinePage.assetMime(relative)==null||!sameRoot())return null;
        String full=directory+"/"+relative;
        try(ParcelFileDescriptor local=SafeFileAccess.openLocal(full)){
            StructStat before=Os.fstat(local.getFileDescriptor());
            if(before.st_nlink!=1||before.st_size<=0||before.st_size>limit||!sameRoot())return null;
            byte[] bytes=new byte[(int)before.st_size];
            try(InputStream input=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(local.getFileDescriptor()))){
                for(int offset=0;offset<bytes.length;){
                    if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
                    int n=input.read(bytes,offset,Math.min(32*1024,bytes.length-offset));
                    if(n<=0)return null;
                    offset+=n;
                }
                if(input.read()!=-1)return null;
            }
            StructStat after=Os.fstat(local.getFileDescriptor());
            return sameRoot()&&RootFileProvider.identity(before).equals(RootFileProvider.identity(after))?bytes:null;
        }
    }

    private boolean sameRoot() throws Exception {
        StructStat current=Os.lstat(directory);
        return OsConstants.S_ISDIR(current.st_mode)&&current.st_dev==device&&current.st_ino==inode
                &&directory.equals(new File(directory).getCanonicalPath());
    }
}
