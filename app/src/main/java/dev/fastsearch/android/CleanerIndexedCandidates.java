package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.Predicate;

/** Read-only index candidates, never evidence that a path is safe to delete. */
final class CleanerIndexedCandidates {
    static final long FRESH_MILLIS=120_000,WARM_MILLIS=20*60_000L;
    static final int MAX_WARM_DIRECTORIES=128;
    static boolean fresh(long completed,long now){
        return completed>0&&now>=completed&&now-completed<=FRESH_MILLIS;
    }
    static boolean warm(long completed,long now){
        return completed>0&&now>=completed&&now-completed<=WARM_MILLIS;
    }
    static boolean sameWarmStamps(long[] previous,long[] current){
        if(previous.length==0||previous.length>MAX_WARM_DIRECTORIES||previous.length!=current.length)return false;
        for(int i=0;i<previous.length;i++)if(previous[i]<0||previous[i]!=current[i])return false;
        return true;
    }
    static boolean covers(List<String> scopes,Collection<String> roots,Collection<String> readable,
                          Collection<String> denied,Predicate<String> allowed){
        if(scopes.isEmpty())return false;
        for(String scope:scopes){
            if(!allowed.test(scope)||!readable.contains(scope))return false;
            boolean inRoot=false;
            for(String root:roots)if(inside(scope,root)){inRoot=true;break;}
            if(!inRoot)return false;
        }
        for(String path:denied){
            if(!allowed.test(path))continue;
            for(String scope:scopes)if(inside(path,scope)||inside(scope,path))return false;
        }
        return true;
    }
    /** A completed and unchanged metadata lease is meaningful even when it yields zero matches. */
    static boolean retryDirect(boolean limited,boolean leaseCurrent,int checkedHits,int remainingHits){
        return !limited&&(!leaseCurrent||checkedHits>0&&remainingHits==0);
    }
    static boolean directScopes(List<String> scopes){
        for(String name:scopes)try{
            Path path=Paths.get(name);
            if(!path.isAbsolute()||!path.equals(path.normalize())
                    ||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)||!path.equals(path.toRealPath()))return false;
        }catch(IOException|SecurityException denied){return false;}
        return true;
    }
    static final class Counts {
        long visited;
        boolean limited;
    }
    static Counts visit(List<FileEntry> entries,List<String> scopes,Predicate<String> allowed,
                        int limit,long deadline,BooleanSupplier cancelled,Consumer<FileEntry> consumer,
                        LongConsumer progress)throws IOException {
        Counts result=new Counts();
        int inspected=0;
        for(FileEntry row:entries){
            if((inspected++&255)==0){
                CleanerScopedWalk.checkpoint(cancelled);
                if(System.nanoTime()-deadline>=0){result.limited=true;break;}
            }
            String scope=null;
            for(String candidate:scopes)if(inside(row.parent,candidate)){scope=candidate;break;}
            if(scope==null||!allowed.test(row.parent))continue;
            int depth=1;
            for(int i=scope.length();i<row.parent.length();i++)if(row.parent.charAt(i)=='/')depth++;
            // Direct Cleaner skips directory descent at depth 48 but may return a file at that depth.
            if(depth>CleanerScopedWalk.MAX_DEPTH||row.directory&&depth==CleanerScopedWalk.MAX_DEPTH){
                result.limited=true;continue;
            }
            // Also check the leaf itself when an excluded folder name was replaced with a file.
            if(!allowed.test(row.path()))continue;
            if(result.visited>=limit){result.limited=true;break;}
            result.visited++;
            if(!row.directory)consumer.accept(row);
            if((result.visited&255)==0)progress.accept(result.visited);
        }
        CleanerScopedWalk.checkpoint(cancelled);
        return result;
    }
    static boolean stillCurrent(FileEntry row,boolean secondPrecision){
        try {
            Path path=Paths.get(row.path());
            if(!path.isAbsolute()||!path.equals(path.normalize())||!path.equals(path.toRealPath()))return false;
            BasicFileAttributes stat=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            long modified=stat.lastModifiedTime().toMillis();
            if(secondPrecision)modified=(modified/1000)*1000;
            return stat.isRegularFile()&&row.size==stat.size()&&row.modified==modified;
        }catch(IOException|SecurityException|IllegalArgumentException changed){return false;}
    }
    static boolean inside(String path,String directory){
        return path.equals(directory)||(path.startsWith(directory)&&path.length()>directory.length()
                &&path.charAt(directory.length())=='/');
    }
    private CleanerIndexedCandidates(){}
}
