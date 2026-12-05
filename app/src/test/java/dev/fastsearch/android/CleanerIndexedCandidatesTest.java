package dev.fastsearch.android;

import dev.fastsearch.core.FileEntry;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Stream;

final class CleanerIndexedCandidatesTest {
    private static int checks;
    public static void main(String[] args)throws Exception{
        String volume="/storage/emulated/0",sd="/storage/ABCD-1234";
        String photos=volume+"/Pictures",deny=photos+"/Denied",hidden=volume+"/Android/data",other=volume+"/School";
        List<String> roots=list(volume,sd),scopes=list(photos),readable=list(photos,volume);
        Predicate<String> allowed=p->!CleanerIndexedCandidates.inside(p,hidden);
        check(CleanerIndexedCandidates.covers(scopes,roots,readable,list(hidden,other),allowed),"only scope-relevant allowed denials matter");
        check(!CleanerIndexedCandidates.covers(scopes,roots,readable,list(deny),allowed),"an allowed denied descendant makes coverage partial");
        check(!CleanerIndexedCandidates.covers(scopes,roots,readable,list(volume),allowed),"an allowed denied ancestor is not trusted");
        check(!CleanerIndexedCandidates.covers(list(volume,sd),roots,readable,list(),allowed),"partial volume index uses direct scan");
        check(!CleanerIndexedCandidates.covers(scopes,list(sd),readable,list(),allowed),"readable cached folder outside current roots");
        check(!CleanerIndexedCandidates.covers(list(),roots,readable,list(),allowed),"empty scope rejected");
        check(CleanerIndexedCandidates.covers(list(volume),roots,readable,list(hidden),allowed),"private Android exclusion does not spoil scope");
        check(!CleanerIndexedCandidates.retryDirect(false,true,0,0),
                "complete current zero-hit index result never triggers directory traversal");
        check(!CleanerIndexedCandidates.retryDirect(false,true,12,11),
                "a surviving verified result doesn't duplicate all scanning work");
        check(CleanerIndexedCandidates.retryDirect(false,false,0,0),
                "an invalidated complete index lease cannot be treated as empty");
        check(CleanerIndexedCandidates.retryDirect(false,true,3,0),
                "when all indexed hits disappeared, confirm current storage once");
        check(!CleanerIndexedCandidates.retryDirect(true,false,0,0)
                &&!CleanerIndexedCandidates.retryDirect(true,true,3,0),
                "limited discovery or verification does not start another bounded directory scan");
        check(CleanerIndexedCandidates.fresh(1,120_001)&&!CleanerIndexedCandidates.fresh(1,120_002),"freshness boundary");
        check(!CleanerIndexedCandidates.fresh(0,100)&&!CleanerIndexedCandidates.fresh(100,99),"cold and future evidence rejected");
        check(CleanerIndexedCandidates.warm(1,1+20*60_000)&&!CleanerIndexedCandidates.warm(0,1),"bounded same-process warm evidence");
        check(CleanerIndexedCandidates.sameWarmStamps(new long[]{1,3},new long[]{1,3}),"complete unchanged warm directory stamps");
        check(!CleanerIndexedCandidates.sameWarmStamps(new long[]{1,4},new long[]{1,3}),"changed directory forces fallback");
        check(!CleanerIndexedCandidates.sameWarmStamps(new long[]{1,-13},new long[]{1,-13}),"inaccessible directory forces fallback");
        List<FileEntry> cells=new ArrayList<>();
        FileEntry included=file(photos+"/capture.jpg"),sibling=file(photos+"Old/capture.jpg"),
                excluded=file(photos+"/Private/skip.jpg"),outside=file(sd+"/capture.jpg");
        cells.add(included);cells.add(sibling);cells.add(excluded);cells.add(outside);
        cells.add(file(photos+"/Private")); // A name excluded as a directory can later be a file.
        String deep=photos;
        for(int i=0;i<48;i++)deep+="/d";
        cells.add(file(deep+"/far.jpg"));
        List<FileEntry> delivered=new ArrayList<>();
        CleanerIndexedCandidates.Counts chosen=CleanerIndexedCandidates.visit(cells,scopes,
                p->!CleanerIndexedCandidates.inside(p,photos+"/Private"),10,deadline(),()->false,delivered::add,n->{});
        check(delivered.equals(Collections.singletonList(included)), "chosen scope, boundary, private and other volume filters");
        check(chosen.visited==1&&chosen.limited,"unsupported depth marked partial");
        check(CleanerIndexedCandidates.visit(cells,scopes,p->true,1,deadline(),()->false,row->{},n->{}).limited,
                "budget produces partial result");
        check(CleanerIndexedCandidates.visit(cells,scopes,p->true,5,System.nanoTime()-1,()->false,row->{},n->{}).limited,
                "time budget produces partial result");
        try{
            CleanerIndexedCandidates.visit(cells,scopes,p->true,5,deadline(),()->true,row->{},n->{});
            throw new AssertionError("ignored cancellation");
        }catch(InterruptedIOException expected){checks++;}
        Path fixture=Files.createTempDirectory("anything-cleaner-indexed-");
        try{
            Path folder=Files.createDirectory(fixture.resolve("direct"));
            Path sample=folder.resolve("candidate.tmp");
            Files.write(sample,new byte[]{1,2,3});
            long stamp=Files.getLastModifiedTime(sample).toMillis();
            FileEntry stable=new FileEntry(sample.toString(),false,3,stamp);
            check(CleanerIndexedCandidates.directScopes(list(folder.toString())),"ordinary canonical scope");
            check(CleanerIndexedCandidates.stillCurrent(stable,false),"live regular row matches inventory");
            check(CleanerIndexedCandidates.stillCurrent(new FileEntry(sample.toString(),false,3,stamp/1000*1000),true),
                    "Android 8.0 second precision");
            Files.setLastModifiedTime(sample,FileTime.fromMillis(stamp+5_000));
            check(!CleanerIndexedCandidates.stillCurrent(stable,false),"same-size changed row is withheld");
            Files.delete(sample);
            check(!CleanerIndexedCandidates.stillCurrent(stable,false),"removed cached row is withheld");
            Path alias=fixture.resolve("alias");
            Files.createSymbolicLink(alias,folder);
            Files.write(sample,new byte[]{1,2,3});
            Files.setLastModifiedTime(sample,FileTime.fromMillis(stamp));
            check(!CleanerIndexedCandidates.directScopes(list(alias.toString())),"symlink scope denied");
            check(!CleanerIndexedCandidates.stillCurrent(new FileEntry(alias.resolve(sample.getFileName()).toString(),false,3,stamp),false),
                    "ancestor symlink rejected before presenting a row");
            Path link=folder.resolve("linked");
            Files.createSymbolicLink(link,sample);
            check(!CleanerIndexedCandidates.stillCurrent(new FileEntry(link.toString(),false,3,stamp),false),"leaf symlink rejected");
            if(args.length>0&&"--benchmark".equals(args[0]))benchmark(fixture);
        }finally{try(Stream<Path> walk=Files.walk(fixture)){
            for(Path path:(Iterable<Path>)walk.sorted(Comparator.reverseOrder())::iterator)Files.deleteIfExists(path);
        }}
        System.out.println("PASS "+checks+" Cleaner indexed scope, freshness, cancellation and live-evidence assertions.");
    }
    private static void benchmark(Path fixture)throws IOException{
        Path root=Files.createDirectory(fixture.resolve("benchmark"));
        List<FileEntry> existing=new ArrayList<>();
        for(int i=0;i<80;i++){
            Path dir=Files.createDirectory(root.resolve("folder-"+i));
            existing.add(new FileEntry(dir.toString(),true,0,0));
            for(int j=0;j<150;j++){
                Path sample=dir.resolve(j==0?"recheck.tmp":"normal-"+j+".dat");
                Files.write(sample,new byte[]{1,2,3});
                existing.add(new FileEntry(sample.toString(),false,3,Files.getLastModifiedTime(sample).toMillis()));
            }
        }
        String scope=root.toString();
        List<String> scopes=list(scope);
        Predicate<String> allowed=path->CleanerIndexedCandidates.inside(path,scope);
        long[] walkTimes=new long[7],indexTimes=new long[7];
        for(int i=-2;i<walkTimes.length;i++){
            List<FileEntry> direct=new ArrayList<>(),indexed=new ArrayList<>();
            long start=System.nanoTime();
            CleanerScopedWalk.scan(root,50_000,allowed,()->false,row->{if(row.name.endsWith(".tmp"))direct.add(row);},n->{});
            long midway=System.nanoTime();
            CleanerIndexedCandidates.visit(existing,scopes,allowed,50_000,deadline(),()->false,
                    row->{if(row.name.endsWith(".tmp"))indexed.add(row);},n->{});
            indexed.removeIf(row->!CleanerIndexedCandidates.stillCurrent(row,false));
            long end=System.nanoTime();
            check(direct.size()==80&&indexed.size()==80,"same 80 candidates as direct scan");
            if(i>=0){walkTimes[i]=midway-start;indexTimes[i]=end-midway;}
        }
        Arrays.sort(walkTimes);Arrays.sort(indexTimes);
        System.out.printf(Locale.ROOT,"12,000 files + 80 folders, 80 live metadata checks: direct %.2f ms, preloaded index %.2f ms (host median, 7 trials; excludes duplicate hashing and Android UI)%n",
                walkTimes[3]/1_000_000.0,indexTimes[3]/1_000_000.0);
    }
    private static long deadline(){return System.nanoTime()+TimeUnit.SECONDS.toNanos(30);}
    private static FileEntry file(String path){return new FileEntry(path,false,1,2);}
    private static List<String> list(String... names){return Arrays.asList(names);}
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
}
