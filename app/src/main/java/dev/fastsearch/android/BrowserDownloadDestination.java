package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.net.URI;
import org.json.JSONObject;
import org.json.JSONException;

/** Owns only the precise newly returned pending Downloads row. No raw writes to public paths. */
final class BrowserDownloadDestination implements AutoCloseable {
    static final String RESERVE_SPACE="reserveDownloadSpace";
    static final String ANDROID_COMPATIBILITY="preferAndroidDownloads";
    static boolean hasVideoSample(Path file,BrowserDownloadProtocol.Gate gate)throws IOException{
        return hasMediaSample(file,"video/",gate);
    }

    static boolean hasMediaSample(Path file,String prefix,BrowserDownloadProtocol.Gate gate)throws IOException{
        if(Build.VERSION.SDK_INT<28)throw new IOException("Media verification requires Android 9 or newer.");
        MediaExtractor media=new MediaExtractor();
        try{
            gate.check();media.setDataSource(file.toString());gate.check();
            int tracks=media.getTrackCount();
            if(tracks<=0||tracks>32)return false;
            for(int i=0;i<tracks;i++){
                gate.check();
                MediaFormat format=media.getTrackFormat(i);
                String mime=format.getString(MediaFormat.KEY_MIME);
                if(mime!=null&&mime.startsWith(prefix)){
                    media.selectTrack(i);
                    return media.getSampleTrackIndex()==i&&media.getSampleTime()>=0&&media.getSampleSize()>0;
                }
            }
            return false;
        }finally{media.release();}
    }

    static final class MediaDetails{
        int width,height,channels;
        long durationUs;
        String audio;
    }

    static MediaDetails mediaDetails(Context context,Uri item)throws IOException{
        MediaDetails result=new MediaDetails();
        MediaExtractor media=new MediaExtractor();
        try(ParcelFileDescriptor file=context.getContentResolver().openFileDescriptor(item,"r")){
            if(file==null)throw new IOException("File unavailable.");
            media.setDataSource(file.getFileDescriptor());
            for(int i=0;i<Math.min(32,media.getTrackCount());i++){
                MediaFormat format=media.getTrackFormat(i);
                String type=format.getString(MediaFormat.KEY_MIME);
                if(type==null)continue;
                if(type.startsWith("video/")&&result.width==0){
                    if(format.containsKey(MediaFormat.KEY_WIDTH))result.width=format.getInteger(MediaFormat.KEY_WIDTH);
                    if(format.containsKey(MediaFormat.KEY_HEIGHT))result.height=format.getInteger(MediaFormat.KEY_HEIGHT);
                }
                if(type.startsWith("audio/")&&result.audio==null){
                    result.audio=type;
                    if(format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))result.channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
                if(format.containsKey(MediaFormat.KEY_DURATION))
                    result.durationUs=Math.max(result.durationUs,format.getLong(MediaFormat.KEY_DURATION));
            }
            return result;
        }finally{media.release();}
    }

    private static final String PATH=Environment.DIRECTORY_DOWNLOADS+"/";

    /** Avoid resolving MediaStore.Downloads when older Android only uses browser settings. */
    @androidx.annotation.RequiresApi(29)
    private static final class ScopedStorage {
        static final Uri COLLECTION=MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        static final String[] COLUMNS={MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.RELATIVE_PATH,MediaStore.MediaColumns.IS_PENDING};
    }
    private final ContentResolver resolver;
    private final Uri item;
    private final String owner;
    private String display;
    private final String relativePath;
    private final long id;
    private ParcelFileDescriptor pinned;
    private StructStat writtenStamp;
    private boolean newlyEmpty,verified,committed;
    private BrowserFinishedDownloadReceipt savedFile;

    BrowserFinishedDownloadReceipt savedFile(){return savedFile;}

    static Uri verifiedSavedUri(Context context,BrowserFinishedDownloadReceipt result){
        if(Build.VERSION.SDK_INT<29||result==null)return null;
        Uri uri=ContentUris.withAppendedId(ScopedStorage.COLLECTION,result.rowId);
        ContentResolver resolver=context.getContentResolver();
        try{
            Row row=query(resolver,uri,result.rowId,context.getPackageName());
            if(row==null||!result.matchesRow(result.rowId,row.display,row.path,true,row.pending))return null;
            try(ParcelFileDescriptor file=resolver.openFileDescriptor(uri,"r")){
                if(file==null)return null;
                StructStat stat=Os.fstat(file.getFileDescriptor());
                return result.matchesFile(regular(stat),stat.st_dev,stat.st_ino,stat.st_size,
                        stat.st_mtim.tv_sec,stat.st_mtim.tv_nsec)?uri:null;
            }
        }catch(IOException|android.system.ErrnoException|RuntimeException unavailable){return null;}
    }

    static BrowserDownloadDestination reserve(Context context,String filename)throws IOException{
        return reserve(context,filename,"application/octet-stream");
    }

    static BrowserDownloadDestination reserve(Context context,String filename,String mime)throws IOException{
        return reserve(context,filename,mime,PATH);
    }

    static BrowserDownloadDestination reserve(Context context,String filename,String mime,String relativePath)throws IOException{
        if(Build.VERSION.SDK_INT<29)throw new IOException("Managed downloads require Android 10 or newer.");
        if(!isDownloadPath(relativePath))throw new IOException("Invalid download folder.");
        ContentResolver resolver=context.getContentResolver();
        ContentValues values=new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE,mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,relativePath);
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri item=resolver.insert(ScopedStorage.COLLECTION,values);
        long id=exactId(item);
        if(id<=0)throw new IOException("Android Downloads did not assign a fresh file.");
        Row row=query(resolver,item,id,context.getPackageName());
        if(row==null||!row.pending||!relativePath.equals(row.path))
            throw new IOException("Android Downloads did not verify its pending file.");
        return new BrowserDownloadDestination(resolver,item,id,context.getPackageName(),row.display,row.path);
    }

    private BrowserDownloadDestination(ContentResolver resolver,Uri item,long id,String owner,String display,String relativePath){
        this.resolver=resolver;this.item=item;this.id=id;this.owner=owner;this.display=display;
        this.relativePath=relativePath;
    }

    private static boolean isDownloadPath(String path){
        if(PATH.equals(path))return true;
        if(path==null||!path.startsWith(PATH)||!path.endsWith("/"))return false;
        String[] folders=path.substring(PATH.length(),path.length()-1).split("/",-1);
        if(folders.length>BrowserDownloadFolder.MAX_DEPTH+1)return false;
        for(String folder:folders)if(!BrowserRules.validDownloadName(folder))return false;
        return true;
    }

    /** Snapshot the destination preference for a job before it starts. */
    static final class Location{
        final String folder;
        final boolean catalog;
        private final String pickedFolder;

        Location(String folder,boolean catalog){
            this(folder,catalog,null);
        }

        private Location(String folder,boolean catalog,String pickedFolder){
            this.folder=BrowserRules.validDownloadName(folder)?folder:"";
            this.catalog=catalog;
            this.pickedFolder=pickedFolder;
        }

        static Location current(Context context){
            SharedPreferences preferences=context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
            return new Location(preferences.getString("folder",""),preferences.getBoolean("catalog",false),
                    preferences.getString(BrowserDownloadFolder.PREFERENCE,null));
        }

        static Location read(JSONObject record){
            return new Location(record.optString("folder",""),record.optBoolean("catalog",false),
                    record.optString(BrowserDownloadFolder.PREFERENCE,null));
        }

        JSONObject write(JSONObject record)throws JSONException{
            return record.put("folder",folder).put("catalog",catalog).put(BrowserDownloadFolder.PREFERENCE,pickedFolder);
        }

        boolean save(Context context){
            return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE).edit()
                    .putString("folder",folder).putBoolean("catalog",catalog).commit();
        }

        String path(String filename){
            return catalogued(basePath(),filename);
        }

        String path(Context context,String filename)throws IOException{
            return pickedFolder==null?path(filename):catalogued(requireFolderPermission(context),filename);
        }

        boolean usesPickedFolder(){return pickedFolder!=null;}

        String pickedFolderLabel(){return BrowserDownloadFolder.label(pickedFolder);}

        String requireFolderPermission(Context context)throws IOException{
            if(pickedFolder==null)return basePath();
            try{return BrowserDownloadFolder.writablePath(context,pickedFolder);}
            catch(IOException denied){throw BrowserDownloadProtocol.reject(denied.getMessage());}
        }

        private String catalogued(String base,String filename){
            return catalog?base+BrowserRules.DOWNLOAD_TYPES[BrowserRules.downloadFileType(filename)]+"/":base;
        }

        String basePath(){return folder.isEmpty()?PATH:PATH+folder+"/";}
    }

    Uri uri(){return item;}
    String displayName(){return display;}

    void storeSource(Context context,URI source){
        if(!committed)return;
        try{
            if(source!=null)context.getSharedPreferences("browser-download-sources",Context.MODE_PRIVATE)
                    .edit().putString(item.toString(),source.toASCIIString()).apply();
            if(removeOnCompletion(context))hideFromQueue(context,item.toString());
        }catch(RuntimeException unavailable){/* The finished file remains available. */}
    }

    static boolean removeOnCompletion(Context context){
        return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getBoolean("removeCompleted",false);
    }

    static void setRemoveOnCompletion(Context context,boolean enabled){
        context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .edit().putBoolean("removeCompleted",enabled).apply();
    }

    static boolean hideFromQueue(Context context,String key){
        return hideFromQueue(context,java.util.Collections.singletonList(key));
    }

    static boolean hideFromQueue(Context context,Iterable<String> keys){
        SharedPreferences.Editor edit=context.getSharedPreferences("browser-download-history",Context.MODE_PRIVATE).edit();
        for(String key:keys)edit.putBoolean(key,true);
        return edit.commit();
    }

    static boolean hiddenFromQueue(Context context,String key){
        return context.getSharedPreferences("browser-download-history",Context.MODE_PRIVATE).getBoolean(key,false);
    }

    static URI sourceFor(Context context,Uri item){
        if(item==null)return null;
        String saved=context.getSharedPreferences("browser-download-sources",Context.MODE_PRIVATE)
                .getString(item.toString(),null);
        return BrowserRules.browsingHttps(saved);
    }

    static boolean fastMode(Context context){
        return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getBoolean("fastMode",true);
    }

    static boolean preferAndroidDownloads(Context context){
        return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getBoolean(ANDROID_COMPATIBILITY,false);
    }

    static boolean canPreview(Context context,Uri item){
        long id=exactId(item);
        if(id<0)return false;
        try{
            Row row=query(context.getContentResolver(),item,id,context.getPackageName());
            return row!=null&&!row.pending;
        }catch(IOException|RuntimeException unavailable){return false;}
    }

    static String renamePublishedDownload(Context context,Uri item,String name)throws IOException{
        if(!canPreview(context,item))throw new IOException("This file is unavailable.");
        ContentValues change=new ContentValues();
        change.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        ContentResolver resolver=context.getContentResolver();
        if(resolver.update(item,change,null,null)!=1)throw new IOException("Android did not rename this file.");
        Row updated=query(resolver,item,exactId(item),context.getPackageName());
        if(updated==null||updated.pending)throw new IOException("Android did not confirm the new name.");
        return updated.display;
    }

    /** Pin a proven empty pending item immediately, before the next cancellable copy step. */
    void prepareOwnedEmpty()throws Exception{
        assertPending();
        // rw never truncates a file. Refuse anything other than the newly allocated empty inode.
        if(pinned!=null)throw new IOException("This pending file was already opened.");
        pinned=resolver.openFileDescriptor(item,"rw");
        if(pinned==null)throw new IOException("Android Downloads could not open its pending file.");
        StructStat initial=Os.fstat(pinned.getFileDescriptor());
        if(!regular(initial)||initial.st_size!=0)throw new IOException("The output was not a new empty Downloads file.");
        assertPending();newlyEmpty=true;
    }

    void verifyCopy(File stage,long size,BrowserDownloadProtocol.Gate gate)throws Exception{
        verifyCopy(stage,size,gate,BrowserDownloadProtocol.MAX_BYTES);
    }

    void writeMergedMp4(java.nio.file.Path video,java.nio.file.Path audio,
            BrowserDownloadProtocol.Gate gate,long limit,long expectedDurationUs)throws IOException,android.system.ErrnoException{
        writeMergedMp4(video,audio,gate,limit,expectedDurationUs,false);
    }

    void writeMergedMp4(java.nio.file.Path video,java.nio.file.Path audio,BrowserDownloadProtocol.Gate gate,long limit,
            long expectedDurationUs,boolean requireEmbeddedAudio)throws IOException,android.system.ErrnoException{
        if(verified||committed||!newlyEmpty||pinned==null)throw new IOException("The MP4 output was not prepared.");
        gate.check();assertPending();
        java.io.FileDescriptor output=pinned.getFileDescriptor();
        StructStat initial=Os.fstat(output);
        if(!regular(initial)||initial.st_size!=0)throw new IOException("The MP4 output was not empty.");
        BrowserHlsMuxer.combine(video,audio,output,expectedDurationUs,requireEmbeddedAudio,gate);
        gate.check();
        Os.fsync(output);
        StructStat written=Os.fstat(output);
        if(!sameInode(initial,written)||!regular(written)||written.st_size<=0||written.st_size>limit)
            throw new IOException("Android could not confirm the MP4 output.");
        assertPending();gate.check();writtenStamp=written;verified=true;
    }

    void verifyCopy(File stage,long size,BrowserDownloadProtocol.Gate gate,long limit)throws Exception{
        if(Build.VERSION.SDK_INT<29||verified||committed||stage==null||size<0||size>limit)
            throw new IOException("Invalid private download stage.");
        gate.check();assertPending();
        if(pinned==null)prepareOwnedEmpty();
        if(!newlyEmpty)throw new IOException("The pending Downloads identity was not proven.");
        ParcelFileDescriptor fd=pinned;
        try(FileInputStream source=new FileInputStream(stage)){
            StructStat original=Os.fstat(fd.getFileDescriptor());
            StructStat staged=Os.fstat(source.getFD());
            if(!regular(original)||original.st_size!=0||!regular(staged)||staged.st_size!=size
                    ||sameInode(staged,original))
                throw new IOException("The output was not a new empty Downloads file.");
            MessageDigest expected=MessageDigest.getInstance("SHA-256"),actual=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[64*1024];
            assertPending();
            try(ParcelFileDescriptor.AutoCloseOutputStream sink=new ParcelFileDescriptor.AutoCloseOutputStream(
                    ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
                for(long written=0;written<size;){
                    gate.check();
                    int n=source.read(buffer,0,(int)Math.min(buffer.length,size-written));
                    if(n<=0)throw new EOFException("Temporary download ended early.");
                    sink.write(buffer,0,n);expected.update(buffer,0,n);written+=n;
                }
                if(source.read()!=-1)throw new IOException("Temporary download grew.");
                sink.getFD().sync();
            }
            StructStat written=Os.fstat(fd.getFileDescriptor());
            if(!sameInode(original,written)||!regular(written)||written.st_size!=size)
                throw new IOException("The saved file size or identity did not match.");
            for(long offset=0;offset<size;){
                gate.check();
                int count=Os.pread(fd.getFileDescriptor(),buffer,0,(int)Math.min(buffer.length,size-offset),offset);
                if(count<=0)throw new EOFException("Could not verify the Downloads bytes.");
                actual.update(buffer,0,count);offset+=count;
            }
            StructStat read=Os.fstat(fd.getFileDescriptor());
            if(!sameRevision(written,read)||read.st_size!=size
                    ||!MessageDigest.isEqual(expected.digest(),actual.digest()))
                throw new IOException("Downloads readback did not match. The partial copy stayed private.");
            assertPending();gate.check();writtenStamp=read;verified=true;
        }
    }

    /** Explicit final commit. A missing receipt is reported as uncertain, never as success. */
    boolean publish(){
        if(Build.VERSION.SDK_INT<29||!verified||committed)throw new IllegalStateException("Unverified pending download");
        try{
            assertPending();
            if(!sameRevision(writtenStamp,Os.fstat(pinned.getFileDescriptor())))return false;
            try(ParcelFileDescriptor current=resolver.openFileDescriptor(item,"r")){
                if(current==null||!sameRevision(writtenStamp,Os.fstat(current.getFileDescriptor())))return false;
            }
            ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            int count=resolver.update(item,values,null,null);
            if(count==1)committed=true;
            Row row=query(resolver,item,id,owner);
            if(row!=null&&!row.pending){
                committed=true;
                if(!relativePath.equals(row.path))return false;
                // MediaStore can assign a collision suffix when the pending item becomes public.
                // Confirm that the renamed row still points to the exact file we verified.
                try(ParcelFileDescriptor published=resolver.openFileDescriptor(item,"r")){
                    if(published==null)return false;
                    StructStat actual=Os.fstat(published.getFileDescriptor());
                    if(!regular(actual)||!sameInode(writtenStamp,actual)||actual.st_size!=writtenStamp.st_size
                            ||!actual.st_mtim.equals(writtenStamp.st_mtim))return false;
                    display=row.display;
                    savedFile=BrowserFinishedDownloadReceipt.create(id,display,relativePath,actual.st_dev,actual.st_ino,
                            actual.st_size,actual.st_mtim.tv_sec,actual.st_mtim.tv_nsec);
                    return true;
                }
            }
        }catch(IOException|android.system.ErrnoException|RuntimeException unknown){
            // Android may have accepted it before a provider/connection failure. Never infer a success.
        }
        return false;
    }

    @Override public void close(){
        try{
            if(newlyEmpty&&!committed){
                Row row=query(resolver,item,id,owner);
                // Do not delete an unproven occupied slot, or a final row after uncertain publish.
                if(row!=null&&row.pending&&display.equals(row.display)&&relativePath.equals(row.path)){
                    try(ParcelFileDescriptor current=resolver.openFileDescriptor(item,"r")){
                        if(current!=null&&sameInode(Os.fstat(pinned.getFileDescriptor()),Os.fstat(current.getFileDescriptor())))
                            resolver.delete(item,null,null);
                    }
                }
            }
        }catch(IOException|android.system.ErrnoException|RuntimeException unknown){/* Leave it pending; Android expires these rows. */}
        finally{if(pinned!=null)try{pinned.close();}catch(IOException ignored){}pinned=null;}
    }

    private void assertPending()throws IOException{
        Row row=query(resolver,item,id,owner);
        if(row==null||!row.pending||!display.equals(row.display)||!relativePath.equals(row.path))
            throw new IOException("The pending Downloads file could not be verified.");
    }
    private static Row query(ContentResolver resolver,Uri item,long id,String owner)throws IOException{
        if(Build.VERSION.SDK_INT<29)return null;
        try(Cursor row=queryPending(resolver,item)){
            if(row==null||!row.moveToFirst()||row.getLong(0)!=id||!owner.equals(row.getString(2))
                    ||!isDownloadPath(row.getString(3))||row.isNull(4))return null;
            String name=row.getString(1);
            String path=row.getString(3);
            int pending=row.getInt(4);
            if(name==null||name.isEmpty()||name.contains("/")||name.contains("\\")||pending<0||pending>1||row.moveToNext())
                return null;
            return new Row(name,path,pending==1);
        }
    }
    @androidx.annotation.RequiresApi(29)
    @SuppressWarnings("deprecation")
    private static Cursor queryPending(ContentResolver resolver,Uri item){
        if(Build.VERSION.SDK_INT>=30){
            Bundle args=new Bundle();
            args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE);
            return resolver.query(item,ScopedStorage.COLUMNS,args,null);
        }
        return resolver.query(MediaStore.setIncludePending(item),ScopedStorage.COLUMNS,null,null,null);
    }
    private static long exactId(Uri item){
        if(Build.VERSION.SDK_INT<29||item==null||item.getQuery()!=null||item.getFragment()!=null)return -1;
        try{
            long id=ContentUris.parseId(item);
            return id>0&&ContentUris.withAppendedId(ScopedStorage.COLLECTION,id).equals(item)?id:-1;
        }catch(RuntimeException invalid){return -1;}
    }
    private static boolean regular(StructStat value){return OsConstants.S_ISREG(value.st_mode)&&value.st_nlink==1;}
    private static boolean sameInode(StructStat one,StructStat two){return one.st_dev==two.st_dev&&one.st_ino==two.st_ino;}
    @androidx.annotation.RequiresApi(27)
    private static boolean sameRevision(StructStat one,StructStat other){
        return one!=null&&regular(other)&&sameInode(one,other)&&one.st_size==other.st_size
                &&one.st_mtim.equals(other.st_mtim)&&one.st_ctim.equals(other.st_ctim);
    }
    private static final class Row{
        final String display,path;
        final boolean pending;
        Row(String name,String path,boolean pending){this.display=name;this.path=path;this.pending=pending;}
    }
}
