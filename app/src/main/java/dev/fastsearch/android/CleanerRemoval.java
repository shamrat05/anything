package dev.fastsearch.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import dev.fastsearch.core.FileEntry;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Explicit, non-root removal of ordinary review hits, separate from exact duplicate Trash. */
final class CleanerRemoval {
    /** Any listed file can be removed once the user picks it and confirms. Exact copies use their own review. */
    static boolean eligible(CleanerSheet.Mode mode,CleanerSheet.Row row,Collection<String> roots,String scope,
                            Collection<String> excluded){
        if(row.group!=null||row.member!=null||mode==CleanerSheet.Mode.DUPLICATES
                ||!CleanerPreviewAccess.eligible(row.entry,roots,scope,excluded))return false;
        return mode!=CleanerSheet.Mode.TEMP_CACHE||row.suggestedReview;
    }

    /** Files that may be the only copy of something. Smart select leaves these for the user to pick by hand. */
    static boolean sensitive(CleanerSheet.Mode mode,FileEntry file){
        if(mode==CleanerSheet.Mode.BACKUPS)return true;
        for(String parent:file.parent.toLowerCase(Locale.ROOT).split("/")){
            switch(parent){
                case "original":case "originals":case "archive":case "archives":case "vault":
                case "keep":case "important":case "backup":case "backups":case "restore":
                    return true;
            }
        }
        return false;
    }

    private static final class Evidence {
        final String revision;
        final long device,inode;
        Evidence(StructStat stat){revision=RootFileProvider.identity(stat);device=stat.st_dev;inode=stat.st_ino;}
    }

    private static Evidence evidence(FileEntry file,Collection<String> roots,String scope,Collection<String> excluded)throws Exception{
        String revision=CleanerPreviewAccess.check(file,null,roots,scope,excluded);
        try(ParcelFileDescriptor fd=SafeFileAccess.openLocal(file.path())){
            StructStat stat=Os.fstat(fd.getFileDescriptor());
            Evidence evidence=new Evidence(stat);
            if(stat.st_nlink!=1||!evidence.revision.equals(revision))throw new IOException("A file changed or has multiple hard links. Scan again.");
            return evidence;
        }
    }

    static String identity(FileEntry file,Collection<String> roots,String scope,Collection<String> excluded)throws Exception{
        return evidence(file,roots,scope,excluded).revision;
    }

    static final class Prepared {
        /** Null when nothing in the selection is still the file that was scanned. */
        final FileClipboard.Snapshot snapshot;
        final int skipped;
        Prepared(FileClipboard.Snapshot snapshot,int skipped){this.snapshot=snapshot;this.skipped=skipped;}
    }

    /** Changed or missing files are left out and counted; they never block the rest of the selection. */
    static Prepared prepare(Context context,List<FileEntry> files,Collection<String> roots,String scope,
                            Collection<String> excluded)throws Exception{
        Map<String,Evidence> checked=new HashMap<>();
        List<FileEntry> ready=new ArrayList<>(files.size());
        for(FileEntry file:files){
            if(Thread.currentThread().isInterrupted())throw new IOException("Check canceled.");
            try{
                checked.put(file.path(),evidence(file,roots,scope,excluded));
                ready.add(file);
            }catch(Exception stale){/* Counted below. */}
        }
        if(ready.isEmpty())return new Prepared(null,files.size());
        FileClipboard.Snapshot captured=FileClipboard.capture(context,ready,true,false);
        if(captured.entries.length()!=checked.size())throw new IOException("The selection changed. Scan again.");
        for(int i=0;i<captured.entries.length();i++){
            JSONObject record=captured.entries.getJSONObject(i);
            Evidence verified=checked.get(record.getString("path"));
            if(verified==null||record.getBoolean("directory")||record.getLong("device")!=verified.device
                    ||record.getLong("inode")!=verified.inode)throw new IOException("A file changed. Scan again.");
            record.put("cleanerRevision",verified.revision);
        }
        return new Prepared(captured,files.size()-ready.size());
    }

    private CleanerRemoval(){}
}
