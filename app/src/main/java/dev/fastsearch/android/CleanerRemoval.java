package dev.fastsearch.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import dev.fastsearch.core.CleanerRules;
import dev.fastsearch.core.FileEntry;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Explicit, non-root removal of ordinary review hits, separate from exact duplicate Trash. */
final class CleanerRemoval {
    static boolean eligible(CleanerSheet.Mode mode,CleanerSheet.Row row,Collection<String> roots,String scope,
                            Collection<String> excluded){
        if(row.group!=null||row.member!=null||mode==CleanerSheet.Mode.DUPLICATES||mode==CleanerSheet.Mode.BACKUPS
                ||mode==CleanerSheet.Mode.ARCHIVES||mode==CleanerSheet.Mode.SOCIAL
                ||!CleanerPreviewAccess.eligible(row.entry,roots,scope,excluded))return false;
        if(mode==CleanerSheet.Mode.TEMP_CACHE&&!row.suggestedReview)return false;
        FileEntry file=row.entry;
        for(String parent:file.parent.toLowerCase(Locale.ROOT).split("/")){
            switch(parent){
                case "original":case "originals":case "archive":case "archives":case "vault":
                case "keep":case "important":case "backup":case "backups":case "restore":
                case "android":case "whatsapp":case "whatsapp business":case "telegram":case "signal":
                    return false;
            }
        }
        CleanerRules.Match clue=CleanerRules.classify(file,System.currentTimeMillis(),new CleanerRules.Filter(roots,0,0,scope,"",excluded));
        return clue==null||clue.category!=CleanerRules.Category.BACKUP&&clue.category!=CleanerRules.Category.ARCHIVE
                &&clue.category!=CleanerRules.Category.SOCIAL_MEDIA;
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

    static FileClipboard.Snapshot prepare(Context context,List<FileEntry> files,Collection<String> roots,String scope,
                                          Collection<String> excluded)throws Exception{
        Map<String,Evidence> checked=new HashMap<>();
        for(FileEntry file:files){
            if(Thread.currentThread().isInterrupted())throw new IOException("Check canceled.");
            checked.put(file.path(),evidence(file,roots,scope,excluded));
        }
        FileClipboard.Snapshot captured=FileClipboard.capture(context,files,true,false);
        if(captured.entries.length()!=checked.size())throw new IOException("The selection changed. Scan again.");
        for(int i=0;i<captured.entries.length();i++){
            JSONObject record=captured.entries.getJSONObject(i);
            Evidence verified=checked.get(record.getString("path"));
            if(verified==null||record.getBoolean("directory")||record.getLong("device")!=verified.device
                    ||record.getLong("inode")!=verified.inode)throw new IOException("A file changed. Scan again.");
            record.put("cleanerRevision",verified.revision);
        }
        return captured;
    }

    private CleanerRemoval(){}
}
