package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;
import android.provider.MediaStore;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** API 30+ provider hints. Only the index worker may consume or commit a batch. */
final class MediaChanges {
    private static final int LIMIT=512;
    private static final String GENERATION=MediaStore.MediaColumns.GENERATION_MODIFIED;
    private final Map<String,Long> checkpoints=new LinkedHashMap<>();
    final Set<String> paths=new LinkedHashSet<>();
    boolean gap;

    @androidx.annotation.RequiresApi(30)
    static MediaChanges beforeScan(Context context){
        MediaChanges changes=new MediaChanges();
        try{
            for(String volume:MediaStore.getExternalVolumeNames(context)){
                String version=MediaStore.getVersion(context,volume);
                if(version!=null)changes.checkpoints.put("media:"+volume+":"+version,
                        MediaStore.getGeneration(context,volume));
            }
        }catch(SecurityException|IllegalArgumentException|IllegalStateException unavailable){
            // The normal filesystem scan remains usable without a provider.
        }
        return changes;
    }

    @androidx.annotation.RequiresApi(30)
    static MediaChanges read(Context context,SQLiteDatabase db,Runnable check){
        MediaChanges changes=new MediaChanges();
        try{
            for(String volume:MediaStore.getExternalVolumeNames(context)){
                check.run();
                changes.readVolume(context,db,volume,check);
            }
        }catch(SecurityException|IllegalArgumentException|IllegalStateException unavailable){
            // A disappearing volume or denied provider must not disable ordinary discovery.
            if(unavailable instanceof java.util.concurrent.CancellationException)throw unavailable;
        }
        return changes;
    }

    @androidx.annotation.RequiresApi(30)
    private void readVolume(Context context,SQLiteDatabase db,String volume,Runnable check){
        String version=MediaStore.getVersion(context,volume);
        if(version==null)return;
        String key="media:"+volume+":"+version;
        long high=MediaStore.getGeneration(context,volume);
        long after=-1;
        try(Cursor c=db.rawQuery("SELECT value FROM metadata WHERE name=?",new String[]{key})){
            if(c.moveToFirst())after=c.getLong(0);
        }
        if(high==after)return;
        // On first use the existing scan/reconciliation is the baseline. A provider reset
        // invalidates generation numbers and must never trigger an unbounded media query.
        if(after<0||after>high){
            if(after>high||hasPriorVersion(db,volume))gap=true;
            checkpoints.put(key,high);
            return;
        }
        Bundle args=new Bundle();
        args.putString(ContentResolver.QUERY_ARG_SQL_SELECTION,GENERATION+">? AND "+GENERATION+"<=? AND is_pending=0 AND is_trashed=0");
        args.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                new String[]{Long.toString(after),Long.toString(high)});
        args.putInt(ContentResolver.QUERY_ARG_LIMIT,LIMIT+1);
        String[] columns={MediaStore.MediaColumns.DATA};
        try(Cursor c=context.getContentResolver().query(MediaStore.Files.getContentUri(volume),columns,args,null)){
            if(c==null)return;
            int count=0;
            while(c.moveToNext()){
                check.run();
                if(++count>LIMIT){gap=true;break;}
                String path=c.getString(0);
                if(path!=null&&path.startsWith("/")&&path.length()>1)paths.add(path);
            }
        }
        if(version.equals(MediaStore.getVersion(context,volume)))checkpoints.put(key,high);
        else gap=true;
    }

    private static boolean hasPriorVersion(SQLiteDatabase db,String volume){
        String prefix="media:"+volume+":";
        try(Cursor c=db.rawQuery("SELECT 1 FROM metadata WHERE substr(name,1,?)=? LIMIT 1",
                new String[]{Integer.toString(prefix.length()),prefix})){
            return c.moveToFirst();
        }
    }

    boolean changed(){return !checkpoints.isEmpty();}
    void commit(SQLiteDatabase db){
        for(Map.Entry<String,Long> checkpoint:checkpoints.entrySet()){
            db.execSQL("INSERT OR REPLACE INTO metadata(name,value) VALUES(?,?)",
                    new Object[]{checkpoint.getKey(),checkpoint.getValue()});
        }
    }
}
