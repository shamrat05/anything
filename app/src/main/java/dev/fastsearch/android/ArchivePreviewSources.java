package dev.fastsearch.android;

import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Short-lived private read-only descriptors; never stage decoded archive member paths. */
final class ArchivePreviewSources {
    static final int MAX_DEPTH=4;
    private static final long BUDGET=80L*1024*1024;
    private static final String AUTHORITY=BuildConfig.APPLICATION_ID+".files";
    private static final String PREFIX="local-archive-view",INCOMING="local-incoming-view";
    private static final Map<Uri,Source> OPEN=new LinkedHashMap<>();
    private static long bytes;
    private static final class Source{
        final ParcelFileDescriptor file;
        final IncomingPreviewSpool.Snapshot spool;
        final int depth;
        final long size;
        Source(ParcelFileDescriptor file,IncomingPreviewSpool.Snapshot spool,long size,int depth){
            this.file=file;this.spool=spool;this.size=size;this.depth=depth;
        }
    }

    static boolean matches(Uri uri){
        return uri!=null&&"content".equals(uri.getScheme())&&AUTHORITY.equals(uri.getAuthority())
                &&uri.getPathSegments().size()==3&&(PREFIX.equals(uri.getPathSegments().get(0))||incoming(uri));
    }
    static boolean incoming(Uri uri){
        return uri!=null&&"content".equals(uri.getScheme())&&AUTHORITY.equals(uri.getAuthority())
                &&uri.getPathSegments().size()==3&&INCOMING.equals(uri.getPathSegments().get(0));
    }
    static synchronized int depth(Uri uri)throws IOException{
        if(!matches(uri))return 0;
        Source source=OPEN.get(uri);
        if(source==null)throw new IOException("This archive entry expired. Reopen it from the outer archive.");
        return source.depth;
    }

    static synchronized Uri publish(ParcelFileDescriptor file,long size,String name,int depth)throws IOException{
        if(depth<1||depth>MAX_DEPTH)throw new IOException("Nested previews are limited to four levels.");
        return publish(file,null,size,name,depth,PREFIX);
    }
    static synchronized Uri publishIncoming(IncomingPreviewSpool.Snapshot spool,String name)throws IOException{
        if(spool.expired())throw new IOException("The private preview expired before opening.");
        Uri uri=publish(null,spool,spool.size,name,0,INCOMING);
        spool.arm(uri);
        return uri;
    }
    private static Uri publish(ParcelFileDescriptor file,IncomingPreviewSpool.Snapshot spool,long size,String name,int depth,String prefix)throws IOException{
        if(size<0||size>ArchiveEntryFile.MAX_BYTES||OPEN.size()>=MAX_DEPTH+1||size>BUDGET-bytes)
            throw new IOException("Close a preview first. Temporary previews are limited to 80 MiB total.");
        if(file!=null&&file.getStatSize()!=size)throw new IOException("The verified file size changed.");
        Uri uri=new Uri.Builder().scheme("content").authority(AUTHORITY)
                .appendPath(prefix).appendPath(UUID.randomUUID().toString()).appendPath(name).build();
        OPEN.put(uri,new Source(file,spool,size,depth));bytes+=size;
        return uri;
    }

    static synchronized ParcelFileDescriptor open(Uri uri)throws FileNotFoundException{
        Source source=OPEN.get(uri);
        if(source==null)throw new FileNotFoundException("This archive entry expired. Reopen it from the outer archive.");
        if(source.spool!=null){
            try{return source.spool.open();}
            catch(FileNotFoundException unavailable){release(uri);throw unavailable;}
        }
        // Archive members keep their existing anonymous backing and independent seek offsets.
        return ParcelFileDescriptor.open(new File("/proc/self/fd/"+source.file.getFd()),
                ParcelFileDescriptor.MODE_READ_ONLY);
    }

    static synchronized void release(Uri uri){
        if(!matches(uri))return;
        Source source=OPEN.remove(uri);
        if(source!=null){
            bytes-=source.size;
            if(source.spool!=null)source.spool.close();
            else try{source.file.close();}catch(IOException ignored){}
        }
    }
    private ArchivePreviewSources(){}
}
