package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Read-only size projection from a committed index; it never lists, opens, or stats files. */
final class FolderScopeSizes {
    static final long UNKNOWN = -1L;
    private static final int MAX_FOLDERS = 100_000;
    static final FolderScopeSizes EMPTY = new FolderScopeSizes(Collections.emptyMap(), Collections.emptyMap(), false);

    /** Alias mapping belongs to FileIndex; display paths stay the unprivileged picker paths. */
    private final Map<String,String> roots;
    private final Map<String,Count> totals;
    final boolean limited;

    private FolderScopeSizes(Map<String,String> roots, Map<String,Count> totals, boolean limited) {
        this.roots = roots;
        this.totals = totals;
        this.limited = limited;
    }

    long bytes(String displayPath) {
        Count count=lookup(displayPath);
        return count!=null&&(count.known||count.directory&&!count.unknown&&!limited)?count.total:UNKNOWN;
    }

    boolean partial(String displayPath) {
        Count count=lookup(displayPath);
        return limited||count!=null&&count.unknown;
    }

    private Count lookup(String displayPath) {
        String winner=null, source=null;
        for (Map.Entry<String,String> root:roots.entrySet()) {
            String displayRoot=root.getKey();
            if(inside(displayPath,displayRoot)&&(winner==null||displayRoot.length()>winner.length())){
                winner=displayRoot;source=root.getValue();
            }
        }
        if(winner==null)return null;
        return totals.get(winner.equals(source)?displayPath:source+displayPath.substring(winner.length()));
    }

    static FolderScopeSizes calculate(List<FileEntry> entries, Map<String,String> rootPaths,
                                      Predicate<String> allowed, Runnable checkCanceled) {
        return new Builder(rootPaths,allowed).calculate(entries,checkCanceled);
    }

    private static final class Count {
        final Count parent;
        boolean directory, known, unknown;
        long total;
        Count(Count parent){this.parent=parent;}
    }

    private static final class Builder {
        final Map<String,String> roots;
        final Predicate<String> allowed;
        final Map<String,Count> counts=new HashMap<>();
        final List<Count> created=new ArrayList<>();
        boolean limited;

        Builder(Map<String,String> roots,Predicate<String> allowed) {
            this.roots=new LinkedHashMap<>(roots);
            this.allowed=allowed;
        }

        FolderScopeSizes calculate(List<FileEntry> entries,Runnable checkCanceled) {
            String lastParent=null;
            boolean lastInScope=false;
            int count=entries.size();
            for (int i=0;i<count;i++) {
                if ((i&255)==0) checkCanceled.run();
                FileEntry entry=entries.get(i);
                String folder=entry.parent;
                if(!folder.equals(lastParent)){
                    lastParent=folder;lastInScope=false;
                    for(String root:roots.values())if(inside(folder,root)){lastInScope=true;break;}
                }
                if(!lastInScope){
                    // A volume root's directory record belongs to a parent outside that volume.
                    if(!entry.directory)continue;
                    folder=null;
                    for(String root:roots.values())if(entry.pathEquals(root)){folder=root;break;}
                    if(folder==null)continue;
                }else if(entry.directory)folder=entry.path();
                Count stat=counts.get(folder);
                if (stat==null) stat=ensure(folder);
                if (stat==null) continue;
                if (entry.directory) stat.directory=true;
                else if (entry.size<0) stat.unknown=true;
                else {
                    stat.known=true;
                    stat.total=sum(stat.total,entry.size);
                }
            }
            // Ancestors are allocated before children. Folding in reverse order is one
            // update per retained folder, regardless of how deep its descendants are.
            for(int i=created.size()-1;i>=0;i--){
                if((i&255)==0)checkCanceled.run();
                Count child=created.get(i),parent=child.parent;
                if(parent==null)continue;
                parent.total=sum(parent.total,child.total);
                parent.known|=child.known;
                parent.unknown|=child.unknown;
            }
            checkCanceled.run();
            return new FolderScopeSizes(roots,counts,limited);
        }

        private Count ensure(String folder) {
            String indexRoot=null, displayRoot=null;
            for (Map.Entry<String,String> root:roots.entrySet()) {
                String candidate=root.getValue();
                if (inside(folder,candidate) && (indexRoot==null||candidate.length()>indexRoot.length())) {
                    indexRoot=candidate;
                    displayRoot=root.getKey();
                }
            }
            if (indexRoot==null) return null;
            String display=displayRoot.equals(indexRoot)?folder:displayRoot+folder.substring(indexRoot.length());
            if (!allowed.test(display)) return null;

            List<String> missing=new ArrayList<>();
            String part=folder;
            Count existing=null;
            for (;;) {
                existing=counts.get(part);
                if (existing!=null) break;
                if (counts.size()+missing.size()==MAX_FOLDERS) {limited=true;return null;}
                missing.add(part);
                if (part.equals(indexRoot)) break;
                int split=part.lastIndexOf('/');
                part=split==0?"/":part.substring(0,split);
            }
            for (int i=missing.size()-1;i>=0;i--) {
                existing=new Count(existing);
                counts.put(missing.get(i),existing);
                created.add(existing);
            }
            return existing;
        }
    }

    private static long sum(long a,long b){return Long.MAX_VALUE-a<b?Long.MAX_VALUE:a+b;}
    private static boolean inside(String value,String root){
        if (!value.startsWith(root)) return false;
        return value.length()==root.length()||"/".equals(root)||value.charAt(root.length())=='/';
    }

    static int compareSize(long first,long second,boolean descending) {
        if (first<0||second<0) return first<0?(second<0?0:1):-1;
        return descending?Long.compare(second,first):Long.compare(first,second);
    }

    static float barFraction(long bytes,long max) {
        if (bytes<=0||max<=0) return 0f;
        return (float)Math.min(1,Math.max(.04,Math.sqrt((double)bytes/max)));
    }
}
