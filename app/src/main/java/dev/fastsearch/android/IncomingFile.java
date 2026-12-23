package dev.fastsearch.android;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.Process;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Untrusted Open/Share intents are never converted to roots, paths, or persisted URI grants. */
final class IncomingFile {
    static final String EXTRA_ROUTE="anything.incoming.oneTime";
    private static final String STORAGE_DOCUMENTS="com.android.externalstorage.documents";
    private static final long MAX_PREVIEW=ArchiveEntryFile.MAX_BYTES;
    private static final Map<String,Route> ROUTES=new LinkedHashMap<>();
    private IncomingFile(){}

    static Uri received(Intent intent){
        if(intent==null||(intent.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)==0)return null;
        try{
            Uri selected;
            String action=intent.getAction();
            if(Intent.ACTION_VIEW.equals(action))selected=intent.getData();
            else if(Intent.ACTION_SEND.equals(action)){
                Parcelable value=intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if(value!=null&&!(value instanceof Uri))return null;
                selected=(Uri)value;

            }else return null;
            ClipData clip=intent.getClipData();
            if(clip!=null){
                if(clip.getItemCount()!=1)return null;
                ClipData.Item item=clip.getItemAt(0);
                if(item.getIntent()!=null)return null;
                Uri attached=item.getUri();
                if(attached!=null&&selected!=null&&!selected.equals(attached))return null;
                if(selected==null&&Intent.ACTION_SEND.equals(action))selected=attached;
            }
            if(Intent.ACTION_SEND.equals(action)&&intent.getData()!=null&&!intent.getData().equals(selected))return null;
            if(selected==null||!"content".equals(selected.getScheme())||selected.isOpaque()
                    ||selected.getFragment()!=null||selected.toString().length()>4096)return null;
            String authority=selected.getAuthority();
            if(authority==null||authority.length()>240||!authority.matches("[A-Za-z0-9_.-]+"))return null;
            return selected;
        }catch(RuntimeException malformed){return null;}
    }

    static Verified verify(Context context,Intent intent,CancellationSignal signal) throws Exception {
        Uri uri=received(intent);
        if(uri==null||uri.getAuthority().equals(context.getPackageName()+".files")
                ||uri.getAuthority().equals(context.getPackageName()+".apk")
                ||context.checkUriPermission(uri,Process.myPid(),Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)
                !=PackageManager.PERMISSION_GRANTED)
            throw new IOException("The other app did not share a file with read access.");
        try(ParcelFileDescriptor original=context.getContentResolver().openFileDescriptor(uri,"r",signal)){
            if(original==null)throw unusable();
            signal.throwIfCanceled();
            StructStat stat=Os.fstat(original.getFileDescriptor());
            if(!OsConstants.S_ISREG(stat.st_mode)||stat.st_size<0)throw unusable();
            String identity=RootFileProvider.identity(stat);
            String exact=exactSharedPath(context,uri,original,identity),place=identity;
            if(exact==null){
                exact=storedPath(context,uri,original,stat,signal);
                if(exact!=null)try(ParcelFileDescriptor local=SafeFileAccess.openLocal(exact)){
                    place=RootFileProvider.identity(Os.fstat(local.getFileDescriptor()));
                }
            }
            String name=exact==null?displayName(context,uri,signal):safeName(new File(exact).getName());
            if(name==null)throw unusable();
            String mime=null;
            if(stat.st_size<=MAX_PREVIEW)try{mime=context.getContentResolver().getType(uri);}
            catch(RuntimeException unavailable){/* No type metadata; supported extension remains necessary. */}
            signal.throwIfCanceled();
            ParcelFileDescriptor preview=null;
            if(stat.st_size<=MAX_PREVIEW&&FileViewerActivity.supportsIncomingPreview(name,mime)){
                preview=ParcelFileDescriptor.dup(original.getFileDescriptor());
            }
            return new Verified(name,exact,identity,place,stat.st_size,preview);
        }
    }

    private static String displayName(Context context,Uri uri,CancellationSignal signal){
        try(Cursor cursor=context.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},
                null,null,null,signal)){
            if(cursor==null||!cursor.moveToFirst())return null;
            int column=cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            return column<0?null:safeName(cursor.getString(column));
        }catch(RuntimeException unavailable){return null;}
    }

    static String safeName(String name){
        if(name==null||name.isEmpty()||name.length()>255||name.trim().isEmpty()||".".equals(name)||"..".equals(name))return null;
        for(int i=0;i<name.length();i++){
            char c=name.charAt(i);
            if(c=='/'||c=='\\'||c==0xFEFF||c==0x061C||c==0x200E||c==0x200F
                    ||Character.isISOControl(c)||c>=0x202A&&c<=0x202E||c>=0x2066&&c<=0x2069)return null;
            if(Character.isHighSurrogate(c)){
                if(++i>=name.length()||!Character.isLowSurrogate(name.charAt(i)))return null;
            }else if(Character.isLowSurrogate(c))return null;
        }
        return name;
    }

    static String exactSharedPath(Context context,Uri uri,ParcelFileDescriptor original,String identity){
        // The descriptor path comes from the kernel, not from provider-controlled _data or Intent extras.
        String candidate=null;
        try{candidate=Os.readlink("/proc/self/fd/"+original.getFd());}
        catch(Exception hidden){/* Some providers hide underlying paths. */}
        if(sameSharedFile(context,candidate,identity))return candidate;
        if(STORAGE_DOCUMENTS.equals(uri.getAuthority())&&DocumentsContract.isDocumentUri(context,uri)){
            try{
                String id=DocumentsContract.getDocumentId(uri);
                if(id.startsWith("primary:")&&safeRelative(id.substring(8))){
                    String path=new File(Environment.getExternalStorageDirectory(),id.substring(8)).getPath();
                    if(sameSharedFile(context,path,identity))return path;
                }
            }catch(RuntimeException ignored){/* Untrusted or no longer available document ID. */}
        }
        return null;
    }

    /**
     * Android's own media library may hand over the file under its inner name, where device and inode numbers differ.
     * The place comes from the kernel or from the system library, never from another app, and size and time must agree.
     */
    private static String storedPath(Context context,Uri uri,ParcelFileDescriptor original,StructStat stat,CancellationSignal signal){
        String inner=null,listed=null;
        try{inner=Os.readlink("/proc/self/fd/"+original.getFd());}
        catch(Exception hidden){/* The library is asked below. */}
        if(inner!=null&&inner.matches("/data/media/\\d+/.+"))inner="/storage/emulated/"+inner.substring("/data/media/".length());
        else inner=null;
        if(android.provider.MediaStore.AUTHORITY.equals(uri.getAuthority()))
            try(Cursor cursor=context.getContentResolver().query(uri,new String[]{"_data"},null,null,null,signal)){
                if(cursor!=null&&cursor.moveToFirst())listed=cursor.getString(0);
            }catch(RuntimeException unavailable){/* Opened as a copy instead. */}
        for(String path:new String[]{inner,listed}){
            if(path==null||path.length()>4096)continue;
            try{
                if(!isSharedPath(context,path))continue;
                try(ParcelFileDescriptor local=SafeFileAccess.openLocal(path)){
                    StructStat here=Os.fstat(local.getFileDescriptor());
                    if(here.st_size==stat.st_size&&here.st_mtime==stat.st_mtime)return path;
                }
            }catch(Exception unavailable){/* Opened as a copy instead. */}
        }
        return null;
    }

    static boolean sameSharedFile(Context context,String path,String identity){
        if(path==null||identity==null||path.length()>4096)return false;
        try{
            if(!isSharedPath(context,path))return false;
            try(ParcelFileDescriptor local=SafeFileAccess.openLocal(path)){
                return identity.equals(RootFileProvider.identity(Os.fstat(local.getFileDescriptor())));
            }
        }catch(Exception unavailable){return false;}
    }

    private static boolean isSharedPath(Context context,String path)throws Exception{
        File file=new File(path);
        String primary=Environment.getExternalStorageDirectory().getCanonicalPath();
        if(path.startsWith(primary+"/"))return safeRelative(path.substring(primary.length()+1))
                &&path.equals(file.getCanonicalPath());
        String[] parts=path.split("/",4);
        if(parts.length!=4||!"storage".equals(parts[1])||!parts[2].matches("[A-Fa-f0-9]{4}-[A-Fa-f0-9]{4}")
                ||!safeRelative(parts[3])||!path.equals(file.getCanonicalPath()))return false;
        StorageManager manager=context.getSystemService(StorageManager.class);
        StorageVolume volume=manager==null?null:manager.getStorageVolume(file);
        return volume!=null&&volume.isRemovable()&&parts[2].equalsIgnoreCase(volume.getUuid());
    }

    private static boolean safeRelative(String path){
        if(path.length()>4096)return false;
        String[] parts=path.split("/",-1);
        if(parts.length>64)return false;
        for(String p:parts)if(safeName(p)==null)return false;
        return parts.length<2||!"Android".equalsIgnoreCase(parts[0])
                ||!"data".equalsIgnoreCase(parts[1])&&!"obb".equalsIgnoreCase(parts[1])&&!"sandbox".equalsIgnoreCase(parts[1]);
    }

    static String literalNameQuery(String name){
        if(safeName(name)==null)throw new IllegalArgumentException("Missing display name");
        // RE2 literal escape plus parser entity escaping, so *, ? and quoted search operators are never evaluated.
        return "file:nopath:regex:\"^\\Q"+name.replace("&","&#38:").replace("\"","&quot:")+"\\E$\"";
    }

    static final class Verified implements AutoCloseable{
        final String name,path,identity,place;
        final long size;
        private ParcelFileDescriptor preview;
        /** The identity is that of the file as it was handed over; the place is the same file as this app opens it. */
        Verified(String name,String path,String identity,String place,long size,ParcelFileDescriptor preview){
            this.name=name;this.path=path;this.identity=identity;this.place=place;this.size=size;this.preview=preview;
        }
        boolean canPreview(){return preview!=null;}
        Uri openPreview(Context context,CancellationSignal signal)throws Exception{
            if(preview==null)throw unusable();
            IncomingPreviewSpool.Snapshot transfer=null;
            try(ParcelFileDescriptor.AutoCloseInputStream source=new ParcelFileDescriptor.AutoCloseInputStream(
                    ParcelFileDescriptor.dup(preview.getFileDescriptor()))){
                if(!identity.equals(RootFileProvider.identity(Os.fstat(source.getFD()))))throw unusable();
                transfer=IncomingPreviewSpool.write(context,size,output->{
                    java.nio.channels.FileChannel input=source.getChannel();
                    byte[] buffer=new byte[64*1024];
                    for(long position=0;position<size;){
                        signal.throwIfCanceled();PreviewText.cancelled();
                        int count=input.read(java.nio.ByteBuffer.wrap(buffer,0,(int)Math.min(buffer.length,size-position)),position);
                        if(count<=0)throw unusable();
                        output.write(buffer,0,count);position+=count;
                    }
                    if(!identity.equals(RootFileProvider.identity(Os.fstat(source.getFD()))))throw unusable();
                });
                signal.throwIfCanceled();
                Uri uri=ArchivePreviewSources.publishIncoming(transfer,name);
                transfer=null;
                return uri;
            }finally{if(transfer!=null)transfer.close();}
        }
        @Override public void close(){IncomingFile.close(preview);preview=null;}
    }
    static final class Route{
        final String name,path,identity;
        final long until;
        Route(String name,String path,String identity){
            this.name=name;this.path=path;this.identity=identity;until=SystemClock.elapsedRealtime()+30_000;
        }
    }
    static synchronized Intent route(Context context,Verified file,boolean locate){
        if(locate&&file.path==null)throw new IllegalArgumentException("Exact file not proven");
        long now=SystemClock.elapsedRealtime();
        ROUTES.entrySet().removeIf(entry->entry.getValue().until<now);
        if(ROUTES.size()>=4)ROUTES.remove(ROUTES.keySet().iterator().next());
        String token=UUID.randomUUID().toString();
        ROUTES.put(token,new Route(file.name,locate?file.path:null,locate?file.place:null));
        return new Intent(context,MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_ROUTE,token);
    }
    static synchronized Route takeRoute(Intent intent){
        if(intent==null)return null;
        try{
            String token=intent.getStringExtra(EXTRA_ROUTE);
            if(token==null||token.length()!=36)return null;
            Route route=ROUTES.remove(token);
            return route!=null&&SystemClock.elapsedRealtime()<route.until?route:null;
        }catch(RuntimeException malformed){return null;}
    }
    private static IOException unusable(){return new IOException("The other app did not provide a usable file. Save or download it, then open it in Anything.");}
    private static void close(ParcelFileDescriptor file){if(file!=null)try{file.close();}catch(IOException ignored){}}
}
