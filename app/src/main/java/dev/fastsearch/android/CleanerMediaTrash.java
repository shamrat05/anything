package dev.fastsearch.android;

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Bounded, no-mutation mapping into Android's own media Trash confirmation. */
final class CleanerMediaTrash {
    static final int REQUEST=1735;

    // Loading the guarded facade and its result types must not require the newer provider.
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static final class Columns {
        private static final String[] LIVE={
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.GENERATION_ADDED,
                MediaStore.MediaColumns.GENERATION_MODIFIED, MediaStore.MediaColumns.IS_PENDING,
                MediaStore.MediaColumns.IS_TRASHED, MediaStore.MediaColumns.IS_FAVORITE,
                MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.VOLUME_NAME};
        private static final String[] TRASH=java.util.Arrays.copyOf(LIVE,LIVE.length+1);
        static {TRASH[LIVE.length]=MediaStore.MediaColumns.DATE_EXPIRES;}
    }

    private static final class Row {
        final long id,size,added,updated,expires;
        final int pending,trashed,favorite;
        final String path,name,mime,volume;
        @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
        Row(Cursor c,boolean includeExpiry){
            for(int i=0;i<Columns.LIVE.length;i++)if(c.isNull(i))
                throw new IllegalArgumentException("Missing MediaStore metadata");
            id=c.getLong(0);path=c.getString(1);name=c.getString(2);size=c.getLong(3);
            added=c.getLong(4);updated=c.getLong(5);pending=c.getInt(6);trashed=c.getInt(7);
            favorite=c.getInt(8);mime=c.getString(9);volume=c.getString(10);
            expires=includeExpiry&&!c.isNull(Columns.LIVE.length)?c.getLong(Columns.LIVE.length):0;
        }
        boolean same(Row other){
            return other!=null&&id==other.id&&size==other.size&&added==other.added&&updated==other.updated
                    &&pending==other.pending&&trashed==other.trashed&&favorite==other.favorite&&expires==other.expires
                    &&path.equals(other.path)&&name.equals(other.name)&&mime.equals(other.mime)&&volume.equals(other.volume);
        }
    }
    private static final class Bound {
        final DuplicateReview.Choice choice;
        final Uri uri;
        final String version,volumeRoot;
        final Row row;
        Bound(DuplicateReview.Choice choice,Uri uri,String version,String volumeRoot,Row row){this.choice=choice;this.uri=uri;this.version=version;this.volumeRoot=volumeRoot;this.row=row;}
        boolean same(Bound other){return other!=null&&uri.equals(other.uri)&&version.equals(other.version)&&volumeRoot.equals(other.volumeRoot)&&row.same(other.row);}
    }
    static final class Plan {
        private final List<Bound> rows;
        final int supported, unavailable;
        Plan(List<Bound> rows,int unavailable){
            this.rows=Collections.unmodifiableList(new ArrayList<>(rows));
            supported=rows.size();this.unavailable=unavailable;
        }
        Set<String> paths(){Set<String> paths=new HashSet<>();for(Bound item:rows)paths.add(item.choice.target.entry.path());return paths;}
        String eligiblePath(DuplicateReview.Choice choice){
            for(Bound item:rows)if(item.choice==choice)return item.row.path;
            return null;
        }
    }
    static final class Request {
        final PendingIntent confirm;
        private final List<Bound> rows;
        final int count;
        private final long prepared;
        boolean fresh(){return android.os.SystemClock.elapsedRealtime()-prepared<=1500;}
        Request(PendingIntent confirm,List<Bound> rows,long prepared){
            this.confirm=confirm;this.rows=Collections.unmodifiableList(new ArrayList<>(rows));count=rows.size();this.prepared=prepared;
        }
        List<String> paths(){
            List<String> paths=new ArrayList<>(count);
            for(Bound binding:rows)paths.add(binding.choice.target.entry.path());
            return paths;
        }
    }
    static final class Receipt {
        final boolean canceled;
        final int requested, verified, keeperChanged;
        final long verifiedBytes;
        Receipt(boolean canceled,int requested,int verified,int keeperChanged){
            this(canceled,requested,verified,keeperChanged,0);
        }
        Receipt(boolean canceled,int requested,int verified,int keeperChanged,long verifiedBytes){
            this.canceled=canceled;this.requested=requested;this.verified=verified;this.keeperChanged=keeperChanged;
            this.verifiedBytes=verifiedBytes;
        }
    }
    private CleanerMediaTrash(){}

    static boolean available(){return Build.VERSION.SDK_INT>=Build.VERSION_CODES.R;}

    /** Only already rechecked exact matches can be considered. Nothing is sent to Android yet. */
    static Plan inspect(Context context,DuplicateCleanupPreflight.Report report,BooleanSupplier cancel)throws IOException{
        return inspect(context,report,cancel,null);
    }

    /** Only the pinned disposable debug probe may observe decisions; no file/row data leaves here. */
    static Plan inspectSyntheticProbe(Context context,DuplicateCleanupPreflight.Report report,
                                      BooleanSupplier cancel,Consumer<String> trace)throws IOException{
        if(!BuildConfig.DEBUG||Build.VERSION.SDK_INT!=35||!"ranchu".equals(Build.HARDWARE)
                ||!"Android/sdk_phone64_x86_64/emu64x:15/AE3A.240806.019/12368160:userdebug/test-keys".equals(Build.FINGERPRINT)
                ||!"com.callcraftstudio.anything.cleanertrash.fresh".equals(context.getPackageName()))
            throw unsupported();
        return inspect(context,report,cancel,trace);
    }

    private static Plan inspect(Context context,DuplicateCleanupPreflight.Report report,
                                BooleanSupplier cancel,Consumer<String> trace)throws IOException{
        List<Bound> supported=new ArrayList<>();
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R)return new Plan(supported,0);
        int unavailable=0;
        Set<Uri> ids=new HashSet<>();
        for(DuplicateCleanupPreflight.Check check:report.checks){
            stop(cancel);
            if(check.status!=DuplicateCleanupPreflight.Status.MATCHED_AT_CHECK){
                trace(trace,"content_preflight_not_matched");continue;
            }
            Bound binding=tryBind(context,check.choice,trace);
            if(binding==null){unavailable++;continue;}
            if(!ids.add(binding.uri)){trace(trace,"duplicate_exact_uri");unavailable++;continue;}
            trace(trace,"supported");
            supported.add(binding);
        }
        stop(cancel);
        return new Plan(supported,unavailable);
    }

    /**
     * Immediately before handoff, repeat exact file-content preflight and provider identity checks.
     * If even one displayed row changed, do not silently send a subset: request a fresh review.
     */
    static Request prepare(Context context,Plan plan,BooleanSupplier cancel)throws IOException{
        stop(cancel);
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R||plan.rows.isEmpty())throw unsupported();
        List<DuplicateReview.Choice> choices=new ArrayList<>(plan.supported);
        for(Bound row:plan.rows)choices.add(row.choice);
        DuplicateCleanupPreflight.Report report=CleanerDuplicates.preflight(choices,cancel);
        if(report.limitReached||report.checks.size()!=plan.supported)throw stale();
        List<Bound> verified=new ArrayList<>(plan.supported);
        List<Uri> uris=new ArrayList<>(plan.supported);
        Set<Uri> ids=new HashSet<>();
        for(int i=0;i<report.checks.size();i++){
            stop(cancel);
            DuplicateCleanupPreflight.Check check=report.checks.get(i);
            if(check.status!=DuplicateCleanupPreflight.Status.MATCHED_AT_CHECK)throw stale();
            Bound again=tryBind(context,check.choice),before=plan.rows.get(i);
            if(!before.same(again)||!ids.add(again.uri))throw stale();
            verified.add(again);uris.add(again.uri);
        }
        for(Bound row:verified){
            stop(cancel);
            if(!latest(context,row))throw stale();
        }
        stop(cancel);
        long prepared=android.os.SystemClock.elapsedRealtime();
        try{
            PendingIntent pending=MediaStore.createTrashRequest(context.getContentResolver(),uris,true);
            if(pending==null)throw unsupported();
            // MediaProvider owns this PendingIntent. Dropping an unsent reference is sufficient.
            stop(cancel);
            return new Request(pending,verified,prepared);
        }catch(RuntimeException unavailable){throw unsupported();}
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static boolean latest(Context context,Bound bound){
        try{
            ContentResolver resolver=context.getContentResolver();
            return bound.row.same(one(resolver,bound.uri,false))
                    &&mediaVisible(bound.row.path,bound.volumeRoot)
                    &&bound.version.equals(MediaStore.getVersion(context,bound.row.volume))
                    &&CleanerDuplicates.stillMatches(bound.choice.keeper)
                    &&CleanerDuplicates.matchesProviderDescriptor(resolver,bound.uri,bound.choice.target,null)
                    &&bound.row.same(one(resolver,bound.uri,false));
        }catch(IOException|RuntimeException error){return false;}
    }

    /** RESULT_OK means Android finished; count only rows whose requested transition can be confirmed. */
    static Receipt confirm(Context context,Request request,boolean approved){
        if(!approved)return new Receipt(true,request.count,0,0);
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R)return new Receipt(false,request.count,0,0);
        int verified=0,keeperChanged=0;
        long verifiedBytes=0;
        Set<String> keepers=new HashSet<>();
        ContentResolver resolver=context.getContentResolver();
        long receiptBudget=CleanerTrashReceiptProof.MAX_TOTAL_BYTES;
        for(Bound item:request.rows){
            long size=item.choice.target.evidence.size;
            long budget=receiptBudget;
            if(size>0&&size<=receiptBudget)receiptBudget-=size;
            try{
                Row now=one(resolver,item.uri,true);
                if(size>0&&size<=budget&&now!=null&&item.row.volume.equals(now.volume)&&CleanerMediaRules.verifiedTrash(item.version,
                        MediaStore.getVersion(context,item.row.volume),item.row.added,now.added,item.row.id,now.id,
                        item.row.path,now.path,now.pending,now.trashed)
                        &&now.size==item.row.size&&now.mime.equals(item.row.mime)
                        &&now.updated>=item.row.updated
                        &&CleanerDuplicates.matchesMovedProviderDescriptor(resolver,item.uri,item.choice.target,
                                item.volumeRoot,item.row.path,now.path,now.name,now.expires,item.choice.proof.sha256,budget)
                        &&CleanerMediaRules.receiptObservationUnchanged(now.same(one(resolver,item.uri,true)),
                                item.version,MediaStore.getVersion(context,item.row.volume))){
                    verified++;
                    verifiedBytes=DuplicateReview.add(verifiedBytes,item.choice.target.evidence.size);
                }
            }catch(RuntimeException unavailable){/* Can't verify this row, never claim it was moved. */}
            if(keepers.add(item.choice.keeper.evidence.objectKey))try{
                if(!CleanerDuplicates.stillMatches(item.choice.keeper))keeperChanged++;
            }catch(IOException|RuntimeException unavailable){keeperChanged++;}
        }
        return new Receipt(false,request.count,verified,keeperChanged,verifiedBytes);
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Bound tryBind(Context context,DuplicateReview.Choice choice){
        return tryBind(context,choice,null);
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Bound tryBind(Context context,DuplicateReview.Choice choice,Consumer<String> trace){
        String stage="candidate_flags";
        try{
            if(choice.target.entry.hidden||choice.target.protectedCopy||choice.target.evidence.linkCount!=1)
                return rejected(trace,stage);
            stage="ordinary_target_path";
            String path=CleanerDuplicates.ordinaryPath(choice.target.entry);
            stage="storage_volume_lookup";
            StorageManager storage=context.getSystemService(StorageManager.class);
            StorageVolume storageVolume=storage==null?null:storage.getStorageVolume(new File(path));
            if(storageVolume==null)return rejected(trace,stage);
            stage="storage_volume_listing";
            File root=storageVolume.getDirectory();
            String volume=storageVolume.getMediaStoreVolumeName();
            if(root==null||volume==null||!MediaStore.getExternalVolumeNames(context).contains(volume))
                return rejected(trace,stage);
            stage="canonical_volume_root";
            String volumeRoot=root.getCanonicalPath();
            stage="public_media_path";
            if(!CleanerMediaRules.publicMediaPath(path,volumeRoot))return rejected(trace,stage);
            stage="nomedia_or_visibility";
            if(!mediaVisible(path,volumeRoot))return rejected(trace,stage);
            stage="keeper_final_stamp";
            if(!CleanerDuplicates.stillMatches(choice.keeper))return rejected(trace,stage);
            stage="provider_version";
            String version=MediaStore.getVersion(context,volume);
            if(version==null||version.isEmpty())return rejected(trace,stage);
            ContentResolver resolver=context.getContentResolver();
            stage="files_exact_query_or_projection";
            Row listed;
            Bundle selection=args(false);
            selection.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,MediaStore.MediaColumns.DATA+"=?");
            selection.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,new String[]{path});
            try(Cursor rows=resolver.query(MediaStore.Files.getContentUri(volume),Columns.LIVE,selection,null)){
                listed=readUnique(rows,false);
            }
            if(listed==null)return rejected(trace,stage);
            stage="files_exact_row_policy";
            if(!volume.equals(listed.volume)||!CleanerMediaRules.usableRow(path,listed.path,
                    choice.target.entry.name,listed.name,choice.target.evidence.size,listed.size,listed.id,
                    listed.added,listed.updated,listed.pending,listed.trashed,listed.favorite,true))
                return rejected(trace,stage);
            stage="derived_media_collection";
            Uri collection=collection(volume,listed.mime);
            if(collection==null)return rejected(trace,stage);
            Uri specific=ContentUris.withAppendedId(collection,listed.id);
            stage="derived_uri_query_or_projection";
            Row row=one(resolver,specific,false);
            if(row==null)return rejected(trace,stage);
            stage="files_and_derived_uri_same_row";
            if(!listed.same(row))return rejected(trace,stage);
            // The typed URI and secured direct handle must concurrently identify the same
            // exact object. An alias with different fstat evidence still fails closed.
            stage="concurrent_provider_descriptor_proof";
            if(!CleanerDuplicates.matchesProviderDescriptor(resolver,specific,choice.target,trace))
                return rejected(trace,stage);
            stage="provider_binding_stable_after_fd";
            if(!row.same(one(resolver,specific,false))||!version.equals(MediaStore.getVersion(context,volume))
                    ||!CleanerDuplicates.stillMatches(choice.keeper))return rejected(trace,stage);
            return new Bound(choice,specific,version,volumeRoot,row);
        }catch(IOException|RuntimeException unavailable){
            return rejected(trace,trace==null?stage:stage+"_error_"+unavailable.getClass().getSimpleName());
        }
    }

    private static Bound rejected(Consumer<String> trace,String stage){
        trace(trace,stage);return null;
    }

    private static void trace(Consumer<String> trace,String stage){
        if(trace!=null)trace.accept(stage);
    }

    private static boolean mediaVisible(String file,String volumeRoot){
        File dir=new File(file).getParentFile();
        for(int depth=0;dir!=null&&depth<49;depth++,dir=dir.getParentFile()){
            String path=dir.getPath();
            if(!path.equals(volumeRoot)&&!path.startsWith(volumeRoot+"/"))return false;
            try{
                android.system.Os.lstat(new File(dir,".nomedia").getPath());
                return false;
            }catch(android.system.ErrnoException error){
                if(error.errno!=android.system.OsConstants.ENOENT)return false;
            }
            if(path.equals(volumeRoot))return true;
        }
        return false;
    }

    private static Uri collection(String volume,String mime){
        if(mime.startsWith("image/"))return MediaStore.Images.Media.getContentUri(volume);
        if(mime.startsWith("video/"))return MediaStore.Video.Media.getContentUri(volume);
        if(mime.startsWith("audio/"))return MediaStore.Audio.Media.getContentUri(volume);
        return null;
    }
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Row one(ContentResolver resolver,Uri uri,boolean trashed){
        try(Cursor rows=resolver.query(uri,trashed?Columns.TRASH:Columns.LIVE,args(trashed),null)){
            return readUnique(rows,trashed);
        }
    }
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Row readUnique(Cursor rows,boolean includeExpiry){
        if(rows==null||!rows.moveToFirst())return null;
        Row row=new Row(rows,includeExpiry);
        return rows.moveToNext()?null:row;
    }
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private static Bundle args(boolean trashed){
        Bundle bundle=new Bundle();
        bundle.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_EXCLUDE);
        bundle.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED,trashed?MediaStore.MATCH_INCLUDE:MediaStore.MATCH_EXCLUDE);
        return bundle;
    }
    private static void stop(BooleanSupplier cancel)throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted()||cancel.getAsBoolean())
            throw new InterruptedIOException("Duplicate cleanup canceled.");
    }
    private static IOException stale(){return new IOException("A copy or keeper changed. Recheck the selection. Nothing was sent to Trash.");}
    private static IOException unsupported(){return new IOException("Android Trash isn’t available for this selection. No files changed.");}
}
