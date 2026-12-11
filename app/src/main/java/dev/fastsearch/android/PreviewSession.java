package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** File metadata only. Never stores a Context, View, Activity, bitmap or open descriptor. */
final class PreviewSession {
    static final String EXTRA = "preview.session";
    private static final LinkedHashMap<String, PreviewSession> ACTIVE = new LinkedHashMap<>();
    final String id = UUID.randomUUID().toString();
    private final ArrayList<FileEntry> files=new ArrayList<>();
    final List<FileEntry> entries=Collections.unmodifiableList(files);
    final boolean root;
    final LinkedHashMap<String, FileEntry> selected = new LinkedHashMap<>();
    int position;
    final long created = android.os.SystemClock.elapsedRealtime();

    private PreviewSession(List<FileEntry> entries, String path, boolean root) {
        this.root=root;
        for(FileEntry entry:entries)if(!entry.directory){if(entry.pathEquals(path))position=files.size();files.add(entry);}
    }

    /** Keep the current file if it survives; otherwise prefer the first survivor to its right. */
    boolean removeDeleted(java.util.Set<String> deleted){
        if(files.isEmpty()||deleted.isEmpty())return false;
        FileEntry current=files.get(position);
        boolean changed=deleted.contains(current.path());
        FileEntry target=current;
        if(changed){
            target=null;
            for(int i=position+1;i<files.size();i++)if(!deleted.contains(files.get(i).path())){target=files.get(i);break;}
            if(target==null)for(int i=position-1;i>=0;i--)if(!deleted.contains(files.get(i).path())){target=files.get(i);break;}
        }
        files.removeIf(entry->deleted.contains(entry.path()));
        selected.keySet().removeAll(deleted);
        position=target==null?0:files.indexOf(target);
        return changed;
    }
    static synchronized PreviewSession create(List<FileEntry> entries, String path, boolean root) {
        expire(); while (ACTIVE.size()>=8) ACTIVE.remove(ACTIVE.keySet().iterator().next());
        PreviewSession session = new PreviewSession(entries,path,root); ACTIVE.put(session.id,session); return session;
    }
    static synchronized PreviewSession get(String id) { expire(); return ACTIVE.get(id); }
    static synchronized void release(String id) { ACTIVE.remove(id); }
    private static void expire() { long now=android.os.SystemClock.elapsedRealtime();ACTIVE.values().removeIf(s->now-s.created>30*60_000L); }
    boolean toggle(FileEntry entry) {
        if(selected.remove(entry.path())!=null)return true;
        if(selected.size()>=FileClipboard.MAX_ITEMS)return false;selected.put(entry.path(),entry);return true;
    }
}
