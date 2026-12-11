package dev.fastsearch.android;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Name/type/content comparison engine; all filesystem access is through the two pinned folders. */
final class FolderComparison {
    static final int MAX_ENTRIES=4096, MAX_DEPTH=16, MAX_ROWS=200;
    static final long MAX_BYTES=256L*1024*1024, MAX_SECONDS=25;
    private static final int BLOCK=64*1024;

    enum Type { FILE, FOLDER, EXCLUDED }
    enum Kind { ADDED, REMOVED, TYPE_CHANGED, CONTENT_CHANGED }
    enum Reason { SCOPE, SAME_FOLDER, CHANGED, ENTRIES, DEPTH, BYTES, TIME }
    static final class Refused extends IOException {
        private static final long serialVersionUID=1;
        final Reason reason;
        Refused(Reason reason){super(reason.name());this.reason=reason;}
    }

    static final class Entry {
        final String name;
        final Type type;
        final long size;
        final String token;
        Entry(String name,Type type,long size,String token){
            this.name=name;this.type=type;this.size=size;this.token=token;
        }
    }
    interface Visitor { void add(Entry entry)throws IOException; }
    interface Dir extends AutoCloseable {
        void visit(Visitor visitor)throws IOException;
        Dir descend(Entry entry)throws IOException;
        Data open(Entry entry)throws IOException;
        void verify()throws IOException;
        void verify(Entry entry)throws IOException;
        @Override void close()throws IOException;
    }
    interface Data extends AutoCloseable {
        int read(byte[] buffer,int start,int length)throws IOException;
        void verify()throws IOException;
        @Override void close()throws IOException;
    }
    static final class Row {
        final Kind kind;
        final Type before,after;
        final String path;
        Row(Kind kind,Type before,Type after,String path){
            this.kind=kind;this.before=before;this.after=after;this.path=path;
        }
    }
    static final class Result {
        final int added,removed,changed,excluded,visited;
        final List<Row> rows;
        private Result(Walk walk){
            added=walk.added;removed=walk.removed;changed=walk.changed;
            excluded=walk.excluded;visited=walk.visited;
            rows=Collections.unmodifiableList(new ArrayList<>(walk.rows));
        }
        int differences(){return added+removed+changed;}
    }

    static boolean allowed(String path,Iterable<String> roots){
        if(path==null||path.length()>4096)return false;
        try{
            Path chosen=Paths.get(path);
            if(!chosen.isAbsolute()||!chosen.toString().equals(path)||!chosen.normalize().equals(chosen))return false;
            for(String value:roots){
                Path root=Paths.get(value);
                if(chosen.startsWith(root)&&!chosen.equals(root)){
                    Path rel=root.relativize(chosen);
                    // Do not traverse Android's private storage aliases even on a privileged device.
                    return !"Android".equalsIgnoreCase(rel.getName(0).toString());
                }
            }
        }catch(InvalidPathException invalid){return false;}
        return false;
    }

    static boolean overlapping(String first,String second){
        Path a=Paths.get(first),b=Paths.get(second);
        return a.startsWith(b)||b.startsWith(a);
    }

    static Result compare(Dir left,Dir right,BooleanSupplier canceled)throws IOException{
        return compare(left,right,canceled,MAX_ENTRIES,MAX_DEPTH,MAX_BYTES,System.nanoTime()+TimeUnit.SECONDS.toNanos(MAX_SECONDS));
    }

    static Result compare(Dir left,Dir right,BooleanSupplier canceled,int entries,int depth,long bytes,long deadline)throws IOException{
        Walk walk=new Walk(canceled,entries,depth,bytes,deadline);
        walk.directory(left,right,"",0);
        walk.check();
        return new Result(walk);
    }

    private static final class Walk {
        final BooleanSupplier canceled;
        final int entryCap,depthCap;
        final long deadline;
        long remaining;
        int added,removed,changed,excluded,visited;
        final List<Row> rows=new ArrayList<>();
        final byte[] a=new byte[BLOCK],b=new byte[BLOCK];

        Walk(BooleanSupplier canceled,int entryCap,int depthCap,long bytes,long deadline){
            this.canceled=canceled;this.entryCap=entryCap;this.depthCap=depthCap;this.remaining=bytes;this.deadline=deadline;
        }
        void check()throws IOException{
            if(Thread.currentThread().isInterrupted()||canceled.getAsBoolean())throw new InterruptedIOException("Folder comparison canceled.");
            if(System.nanoTime()-deadline>=0)throw new Refused(Reason.TIME);
        }
        Map<String,Entry> inventory(Dir folder)throws IOException{
            Map<String,Entry> found=new TreeMap<>();
            folder.visit(entry->{
                check();
                if(visited==entryCap)throw new Refused(Reason.ENTRIES);
                visited++;
                if(!safeLeaf(entry.name)||entry.size<0||found.put(entry.name,entry)!=null)throw new Refused(Reason.CHANGED);
                if(entry.type==Type.EXCLUDED)excluded++;
            });
            folder.verify();
            return found;
        }

        void directory(Dir left,Dir right,String prefix,int depth)throws IOException{
            check();
            if(depth>depthCap)throw new Refused(Reason.DEPTH);
            Map<String,Entry> l=inventory(left),r=inventory(right);
            TreeSet<String> names=new TreeSet<>(l.keySet());names.addAll(r.keySet());
            for(String name:names){
                check();
                Entry before=l.get(name),after=r.get(name);
                Type first=before==null?null:before.type,last=after==null?null:after.type;
                if(first==Type.EXCLUDED||last==Type.EXCLUDED)continue;
                String path=prefix+name;
                if(before==null){right.verify(after);row(Kind.ADDED,first,last,path);continue;}
                if(after==null){left.verify(before);row(Kind.REMOVED,first,last,path);continue;}
                if(first!=last){left.verify(before);right.verify(after);row(Kind.TYPE_CHANGED,first,last,path);continue;}
                if(first==Type.FOLDER){
                    if(depth==depthCap)throw new Refused(Reason.DEPTH);
                    try(Dir nextLeft=left.descend(before);Dir nextRight=right.descend(after)){
                        directory(nextLeft,nextRight,path+"/",depth+1);
                    }
                    left.verify(before);right.verify(after);
                }else if(!same(left,before,right,after))row(Kind.CONTENT_CHANGED,first,last,path);
            }
            left.verify();right.verify();
        }

        boolean same(Dir left,Entry before,Dir right,Entry after)throws IOException{
            left.verify(before);right.verify(after);
            if(before.size!=after.size)return false;
            try(Data x=left.open(before);Data y=right.open(after)){
                boolean equal=true;
                for(long offset=0;offset<before.size;){
                    check();
                    int amount=(int)Math.min(BLOCK,before.size-offset);
                    if(remaining<2L*amount)throw new Refused(Reason.BYTES);
                    remaining-=2L*amount;
                    read(x,a,amount);read(y,b,amount);
                    for(int i=0;i<amount;i++)if(a[i]!=b[i]){equal=false;break;}
                    if(!equal)break;
                    offset+=amount;
                }
                x.verify();y.verify();
                left.verify(before);right.verify(after);
                return equal;
            }
        }
        void read(Data source,byte[] target,int length)throws IOException{
            for(int at=0;at<length;){
                check();
                int done=source.read(target,at,length-at);
                if(done<=0||done>length-at)throw new Refused(Reason.CHANGED);
                at+=done;
            }
        }
        void row(Kind kind,Type before,Type after,String path){
            if(kind==Kind.ADDED)added++;
            else if(kind==Kind.REMOVED)removed++;
            else changed++;
            if(rows.size()<MAX_ROWS)rows.add(new Row(kind,before,after,path));
        }
    }

    static boolean safeLeaf(String name){
        return name!=null&&!name.isEmpty()&&name.length()<=1024&&!".".equals(name)&&!"..".equals(name)
                &&name.indexOf('/')<0&&name.indexOf('\0')<0;
    }
    private FolderComparison(){}
}
