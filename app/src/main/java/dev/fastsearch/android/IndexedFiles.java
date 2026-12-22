package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Shared-storage files already known to the index, named by the path this app opens without root.
 * Good for listing at once; anything shown is checked with {@link #current}, and removal checks again.
 */
final class IndexedFiles {
    private static List<FileEntry> source;
    private static SoftReference<List<FileEntry>> prepared=new SoftReference<>(null);

    /** The same committed index is prepared once, however many reviews are opened on it. */
    static synchronized List<FileEntry> from(List<FileEntry> entries,String shared,String backing){
        List<FileEntry> known=prepared.get();
        if(source==entries&&known!=null)return known;
        ArrayList<FileEntry> files=new ArrayList<>(entries.size());
        Map<String,String> folders=new HashMap<>(),parents=new HashMap<>();
        for(FileEntry entry:entries){
            if(entry.directory)continue;
            String folder=folders.get(entry.parent);
            if(folder==null){
                // A root index lists shared storage under its backing folder.
                folder=!backing.equals(shared)&&CleanerIndexedCandidates.inside(entry.parent,backing)
                        ?shared+entry.parent.substring(backing.length())
                        :CleanerIndexedCandidates.inside(entry.parent,shared)||entry.parent.startsWith("/storage/")?entry.parent:"";
                folders.put(entry.parent,folder);
            }
            if(folder.isEmpty())continue;
            files.add(folder.equals(entry.parent)?entry
                    :new FileEntry(folder+"/"+entry.name,false,entry.size,entry.modified,parents));
        }
        source=entries;prepared=new SoftReference<>(files);
        return files;
    }

    /** Returns how many files are inside the scopes. Zero means the index does not cover them. */
    static long visit(List<FileEntry> files,List<String> scopes,Predicate<String> allowed,boolean checkNames,
                      BooleanSupplier cancelled,Consumer<FileEntry> consumer)throws IOException{
        Map<String,Boolean> folders=new HashMap<>();
        long visited=0;int inspected=0;
        for(FileEntry file:files){
            if((inspected++&1023)==0)CleanerScopedWalk.checkpoint(cancelled);
            Boolean wanted=folders.get(file.parent);
            if(wanted==null){
                wanted=false;
                for(String scope:scopes)if(CleanerIndexedCandidates.inside(file.parent,scope)){wanted=allowed.test(file.parent);break;}
                folders.put(file.parent,wanted);
            }
            if(!wanted||checkNames&&!allowed.test(file.path()))continue;
            visited++;consumer.accept(file);
        }
        return visited;
    }

    /** The file as it is on storage now: the same record, an updated one, or null when it is gone. */
    static FileEntry current(FileEntry file){
        try{
            Path path=Paths.get(file.path());
            if(!path.isAbsolute()||!path.equals(path.normalize())||!path.equals(path.toRealPath()))return null;
            BasicFileAttributes stat=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if(!stat.isRegularFile())return null;
            long modified=stat.lastModifiedTime().toMillis();
            if(android.os.Build.VERSION.SDK_INT<27)modified=modified/1000*1000;
            return file.size==stat.size()&&file.modified==modified?file
                    :new FileEntry(file.path(),false,stat.size(),modified);
        }catch(IOException|RuntimeException unavailable){return null;}
    }

    private IndexedFiles(){}
}
