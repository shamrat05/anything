package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.SearchQuery;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/** Bounded, Android-independent ranking shared by local listings and eligible read-only index snapshots. */
final class ToolPickerResults {
    enum Sort {
        NAME("Name A–Z"), MODIFIED("Modified newest"), LARGEST("Largest first");
        final String label; Sort(String label){this.label=label;}
    }
    final List<FileEntry> rows;
    final boolean partial,typos;
    final int examined;
    private ToolPickerResults(List<FileEntry> rows,boolean partial,boolean typos,int examined){
        this.rows=Collections.unmodifiableList(rows);this.partial=partial;this.typos=typos;this.examined=examined;
    }
    static ToolPickerResults indexed(List<FileEntry> known,Predicate<FileEntry> eligible,SearchQuery query,
                                     Sort sort,int limit,int checks,BooleanSupplier stop){
        Collector result=new Collector(query,sort,limit,false);
        int inspected=0;boolean partial=false;
        for(FileEntry entry:known){
            if(inspected>=checks||stop.getAsBoolean()){partial=true;break;}
            inspected++;
            if(entry!=null&&!entry.directory&&!entry.hidden&&eligible.test(entry))result.offer(entry);
        }
        return result.finish(partial,inspected);
    }
    ToolPickerResults verified(Predicate<FileEntry> stillReadable,BooleanSupplier stop,boolean cachedIndexPending){
        ArrayList<FileEntry> accessible=new ArrayList<>(rows.size());
        boolean incomplete=partial||cachedIndexPending;
        for(FileEntry row:rows){
            if(stop.getAsBoolean()){incomplete=true;break;}
            if(stillReadable.test(row))accessible.add(row);
            else incomplete=true;
        }
        return new ToolPickerResults(accessible,incomplete,typos&&!accessible.isEmpty(),examined);
    }
    static final class Collector{
        private final SearchQuery query;
        private final int limit;
        private final TreeSet<FileEntry> exact,approximate;
        private boolean exactDropped,approximateDropped;
        Collector(SearchQuery query,Sort sort,int limit,boolean foldersFirst){
            this.query=query;this.limit=Math.max(1,limit);
            Comparator<FileEntry> name=(a,b)->{
                int result=a.name.compareToIgnoreCase(b.name);
                return result!=0?result:a.comparePath(b);
            };
            Comparator<FileEntry> by=sort==Sort.MODIFIED
                    ?Comparator.comparingLong((FileEntry e)->e.modified).reversed().thenComparing(name)
                    :sort==Sort.LARGEST?Comparator.comparingLong((FileEntry e)->e.size).reversed().thenComparing(name):name;
            Comparator<FileEntry> order=foldersFirst?Comparator.comparing((FileEntry e)->!e.directory).thenComparing(by):by;
            exact=new TreeSet<>(order);approximate=new TreeSet<>(order);
        }
        void offer(FileEntry entry){
            if(query.matches(entry)){
                exact.add(entry);
                if(exact.size()>limit){exact.pollLast();exactDropped=true;}
            }else if(exact.isEmpty()&&query.hasTypoFallback()&&!entry.directory&&query.matchesTypo(entry)){
                approximate.add(entry);
                if(approximate.size()>limit){approximate.pollLast();approximateDropped=true;}
            }
        }
        ToolPickerResults finish(boolean incomplete,int inspected){
            boolean typos=exact.isEmpty()&&!approximate.isEmpty();
            return new ToolPickerResults(new ArrayList<>(typos?approximate:exact),
                    incomplete||(typos?approximateDropped:exactDropped),typos,inspected);
        }
    }
}
