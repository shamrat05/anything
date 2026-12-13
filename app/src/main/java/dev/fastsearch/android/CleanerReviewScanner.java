package dev.fastsearch.android;

import dev.fastsearch.core.CleanerRules;
import dev.fastsearch.core.CleanerRecommendations;
import dev.fastsearch.core.DuplicateFinder;
import dev.fastsearch.core.FileEntry;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.BooleanSupplier;

/** Local review adapter. Its only content reads are explicitly requested exact comparisons. */
final class CleanerReviewScanner implements CleanerSheet.Scanner {
    private static final int MAX_ROWS=5000;
    private static final int MAX_DUPLICATE_PATH_CHARS=8*1024*1024;
    private static final Comparator<CleanerSheet.Row> INTEREST=Comparator
            .comparing((CleanerSheet.Row row)->!row.suggestedReview)
            .thenComparing(Comparator.comparingLong((CleanerSheet.Row row)->row.entry.size).reversed())
            .thenComparing((a,b)->a.entry.comparePath(b.entry));
    private final FileIndex index;
    static final CleanerReviewScanner INSTANCE=new CleanerReviewScanner(null);
    static CleanerReviewScanner using(FileIndex index){return new CleanerReviewScanner(index);}

    @Override public CleanerSheet.Result scan(CleanerSheet.Request request,BooleanSupplier cancelled,
                                              CleanerSheet.Progress progress)throws IOException {
        return scan(request,cancelled,progress,request.forceDirect);
    }

    private CleanerSheet.Result scan(CleanerSheet.Request request,BooleanSupplier cancelled,
            CleanerSheet.Progress progress,boolean direct)throws IOException{
        String selected=CleanerSheet.normalize(request.scope);
        if(request.sharedRoots.isEmpty()||request.scope!=null
                &&(!request.scope.equals(selected)||!CleanerSheet.allowedScope(request.sharedRoots,selected)))
            throw new IOException("Choose an accessible shared storage folder.");
        CleanerRules.Filter filter=new CleanerRules.Filter(request.sharedRoots,request.minimumAgeMillis,
                request.minimumBytes,selected,request.extensions,request.excludedFolders);
        long now=System.currentTimeMillis();
        List<String> scopes=selected==null?request.sharedRoots:java.util.Collections.singletonList(selected);
        java.util.function.Predicate<String> allowed=path->{
            if(!CleanerSheet.allowedScope(request.sharedRoots,path))return false;
            for(String excluded:request.excludedFolders)
                if(CleanerIndexedCandidates.inside(path,excluded))return false;
            return true;
        };
        FileIndex.CleanerSnapshot saved=index==null||direct?null:index.cleanerSnapshot(scopes,allowed,cancelled);
        if(saved!=null&&(!CleanerIndexedCandidates.directScopes(scopes)||!index.checkCleanerSnapshot(saved)))saved=null;
        final FileIndex.CleanerSnapshot candidateSource=saved;
        if(request.mode==CleanerSheet.Mode.DUPLICATES){
            ArrayList<FileEntry> candidates=new ArrayList<>();
            int[] characters={0};
            boolean[] clipped={false};
            WalkTotals visited=discover(candidateSource,scopes,allowed,cancelled,progress,entry->{
                if(!filter.accepts(entry,now))return;
                int retained=entry.parent.length()+2*entry.name.length();
                if(candidates.size()>=DuplicateFinder.Limits.DEFAULT.maxRows
                        ||retained>MAX_DUPLICATE_PATH_CHARS-characters[0]){clipped[0]=true;return;}
                characters[0]+=retained;
                candidates.add(entry);
            });
            CleanerScopedWalk.checkpoint(cancelled);
            visited.limited|=clipped[0];
            if(candidateSource!=null&&!currentLease(candidateSource)){
                if(CleanerIndexedCandidates.retryDirect(visited.limited,false,0,0))
                    return scan(request,cancelled,progress,true);
                visited.limited=true;
            }
            progress.changed("Comparing files",visited.visited);
            DuplicateFinder.Result checked=candidateSource==null?CleanerDuplicates.scan(candidates,cancelled)
                    :CleanerDuplicates.scanIndexed(candidates,cancelled);
            // Use live byte verification for groups, not index equality. Events can change
            // inventory while hashing; retain verified groups but flag that the scan is partial.
            if(candidateSource!=null&&!currentLease(candidateSource))visited.limited=true;
            return duplicates(checked,visited,cancelled);
        }

        PriorityQueue<CleanerSheet.Row> best=new PriorityQueue<>(64,INTEREST.reversed());
        long[] matched={0};
        ReviewHints hints=new ReviewHints();
        WalkTotals visited=discover(candidateSource,scopes,allowed,cancelled,progress,entry->{
            if(request.mode==CleanerSheet.Mode.THUMBNAILS){
                if(!entry.generatedThumbnail()||!filter.accepts(entry,now))return;
                matched[0]++;
                addCandidate(best,new CleanerSheet.Row(entry,"Thumbnail cache folder",false));
                return;
            }
            if(request.mode==CleanerSheet.Mode.LARGE||request.mode==CleanerSheet.Mode.SCREENSHOTS){
                if(!filter.accepts(entry,now)||!inReviewCategory(request.mode,entry))return;
                matched[0]++;
                addCandidate(best,new CleanerSheet.Row(entry,request.mode==CleanerSheet.Mode.LARGE
                        ?"Large file":"Image in a Screenshots folder",false));
                return;
            }
            CleanerRules.Match match=CleanerRules.classify(entry,now,filter);
            CleanerRecommendations.Item recommendation=CleanerRecommendations.classify(entry,now,filter,false);
            boolean junk=CleanerRecommendations.isLikelyJunk(recommendation);
            if(request.mode==CleanerSheet.Mode.TEMP_CACHE&&!junk){
                if(filter.accepts(entry,now))hints.add(entry,isDownloadReview(entry,match,recommendation,request.sharedRoots));
                return;
            }
            boolean downloadInstaller=request.mode==CleanerSheet.Mode.DOWNLOADS
                    &&isDownloadReview(entry,match,recommendation,request.sharedRoots);
            if(request.mode!=CleanerSheet.Mode.TEMP_CACHE&&!downloadInstaller&&(match==null||!matches(request.mode,match)))return;
            matched[0]++;
            CleanerSheet.Row row=new CleanerSheet.Row(entry,recommendation==null?match.reason.label:recommendation.reason,
                    request.mode==CleanerSheet.Mode.TEMP_CACHE&&junk);
            addCandidate(best,row);
        });
        CleanerScopedWalk.checkpoint(cancelled);
        ArrayList<CleanerSheet.Row> rows=new ArrayList<>(best);rows.sort(INTEREST);
        if(candidateSource!=null){
            int checkedHits=rows.size();
            boolean verificationTimedOut=false;
            boolean discoveryLimited=visited.limited||matched[0]>MAX_ROWS;
            if(checkedHits>0){
                progress.changed("Checking files",visited.visited);
                boolean secondPrecision=android.os.Build.VERSION.SDK_INT<27;
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(6);
                java.util.Iterator<CleanerSheet.Row> selectedRows=rows.iterator();
                while(selectedRows.hasNext()){
                    CleanerScopedWalk.checkpoint(cancelled);
                    CleanerSheet.Row row=selectedRows.next();
                    verificationTimedOut|=System.nanoTime()-deadline>=0;
                    if(verificationTimedOut||!CleanerIndexedCandidates.stillCurrent(row.entry,secondPrecision)){
                        selectedRows.remove();visited.skipped++;visited.limited=true;
                    }
                }
            }
            boolean leaseCurrent=currentLease(candidateSource);
            if(CleanerIndexedCandidates.retryDirect(discoveryLimited||verificationTimedOut,leaseCurrent,
                    checkedHits,rows.size()))return scan(request,cancelled,progress,true);
            visited.limited|=!leaseCurrent;
        }
        return new CleanerSheet.Result(rows,java.util.Collections.emptyList(),visited.visited,visited.skipped,
                visited.limited||matched[0]>MAX_ROWS,visited.indexed,hints.large,hints.downloads,hints.screenshots);
    }

    private static boolean isDownloadReview(FileEntry entry,CleanerRules.Match match,
            CleanerRecommendations.Item recommendation,List<String> roots){
        if(match!=null&&matches(CleanerSheet.Mode.DOWNLOADS,match))return true;
        if(recommendation==null)return false;
        String name=entry.name.toLowerCase(java.util.Locale.ROOT);
        return (name.endsWith(".apk")||name.endsWith(".apks")||name.endsWith(".apkm")||name.endsWith(".xapk"))
                &&roots.stream().anyMatch(root->entry.parent.equalsIgnoreCase(root+"/Download")
                    ||entry.parent.equalsIgnoreCase(root+"/Downloads"));
    }

    private static final class ReviewHints {
        int large,downloads,screenshots;
        void add(FileEntry entry,boolean download){
            if(inReviewCategory(CleanerSheet.Mode.LARGE,entry))large++;
            if(download)downloads++;
            if(inReviewCategory(CleanerSheet.Mode.SCREENSHOTS,entry))screenshots++;
        }
    }

    private static void addCandidate(PriorityQueue<CleanerSheet.Row> best,CleanerSheet.Row row){
        if(best.size()<MAX_ROWS)best.add(row);
        else if(INTEREST.compare(row,best.peek())<0){best.poll();best.add(row);}
    }

    static boolean inReviewCategory(CleanerSheet.Mode mode,FileEntry entry){
        if(entry.directory)return false;
        if(mode==CleanerSheet.Mode.LARGE)return entry.size>=100L*1024*1024;
        if(mode!=CleanerSheet.Mode.SCREENSHOTS||FileTypes.category(entry)!=6)return false;
        for(String segment:entry.parent.split("/"))if(segment.equalsIgnoreCase("Screenshots"))return true;
        return false;
    }

    static final class WalkTotals {
        long visited,skipped;
        boolean limited,indexed;
    }

    private boolean currentLease(FileIndex.CleanerSnapshot saved)throws IOException{
        if(!index.cleanerScopeCurrent(saved.version))
            throw new IOException("File access changed. Scan the current folder again.");
        boolean current=index.checkCleanerSnapshot(saved);
        if(!current&&!index.cleanerScopeCurrent(saved.version))
            throw new IOException("File access changed. Scan the current folder again.");
        return current;
    }

    private static WalkTotals discover(FileIndex.CleanerSnapshot saved,List<String> scopes,
            java.util.function.Predicate<String> allowed,BooleanSupplier cancelled,
            CleanerSheet.Progress progress,java.util.function.Consumer<FileEntry> consumer)throws IOException{
        if(saved==null)return walk(scopes,allowed,cancelled,progress,consumer);
        progress.changed("Checking index",0);
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(25);
        CleanerIndexedCandidates.Counts reviewed=CleanerIndexedCandidates.visit(saved.entries,scopes,allowed,
                CleanerScopedWalk.MAX_NODES,deadline,cancelled,consumer,
                count->progress.changed("Checking index",count));
        WalkTotals total=new WalkTotals();
        total.indexed=true;total.visited=reviewed.visited;total.limited=reviewed.limited;
        return total;
    }

    private static WalkTotals walk(List<String> scopes,java.util.function.Predicate<String> allowed,
                                   BooleanSupplier cancelled,CleanerSheet.Progress progress,
                                   java.util.function.Consumer<FileEntry> consumer)throws IOException {
        WalkTotals total=new WalkTotals();
        progress.changed("Scanning folders",0);
        boolean readable=false;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(25);
        for(String scope:scopes){
            CleanerScopedWalk.checkpoint(cancelled);
            int remaining=CleanerScopedWalk.MAX_NODES-(int)total.visited;
            if(remaining<=0||System.nanoTime()-deadline>=0){total.limited=true;break;}
            try{
                CleanerScopedWalk volume=CleanerScopedWalk.scan(Paths.get(scope),remaining,deadline,path->{
                    return allowed.test(path)&&CleanerIndexedCandidates.inside(path,scope);
                },cancelled,consumer,count->progress.changed("Scanning folders",total.visited+count));
                total.visited+=volume.visited;
                total.skipped+=volume.skipped;
                total.limited|=volume.limited;
                readable=true;
            }catch(java.io.InterruptedIOException canceled){throw canceled;}
            catch(IOException|SecurityException denied){total.skipped++;total.limited=true;}
        }
        if(!readable)throw new IOException("Android has not granted access to readable shared storage.");
        return total;
    }

    static boolean matches(CleanerSheet.Mode mode,CleanerRules.Match match) {
        switch(mode){
            case DOWNLOADS: return match.reason==CleanerRules.Reason.DOWNLOAD_MARKER;
            case TEMP_CACHE: return false; // Default mode uses the stricter evidence policy above.
            case BACKUPS: return match.category==CleanerRules.Category.BACKUP;
            case ARCHIVES: return match.category==CleanerRules.Category.ARCHIVE;
            case SOCIAL: return match.category==CleanerRules.Category.SOCIAL_MEDIA;
            case CUSTOM: return true; // User's extension, age, size and path filter has already run.
            default: return false;
        }
    }

    static CleanerSheet.Result duplicates(DuplicateFinder.Result verified,WalkTotals visited,
                                          BooleanSupplier cancelled)throws IOException {
        List<CleanerSheet.Row> display=new ArrayList<>();
        List<DuplicateReview.Group> reviews=new ArrayList<>();
        boolean clipped=false;
        int groupNumber=0;
        for(DuplicateFinder.Group group:verified.groups){
            CleanerScopedWalk.checkpoint(cancelled);
            int budget=MAX_ROWS-display.size();
            if(budget<2){clipped=true;break;}
            int shown=Math.min(group.members.size(),budget);
            clipped|=shown<group.members.size();
            String label="Exact match "+(++groupNumber);
            DuplicateReview.Group review=new DuplicateReview.Group(label,group,shown);
            reviews.add(review);
            for(DuplicateFinder.Member member:review.visible){
                boolean keep=member==group.keep;
                String reason=keep?keepReason(group.keepReason)
                        :member.role==DuplicateFinder.Role.BACKUP_FOLDER?"Backup folder · excluded from selection."
                        :member.role==DuplicateFinder.Role.BACKUP_FILE?"Backup filename · excluded from selection."
                        :member.protectedCopy?"Protected folder · excluded from selection."
                        :member.evidence.linkCount!=1?"Multiple hard links · excluded from selection."
                        :member.looksRenamedCopy?"Exact bytes and a copy-style filename."
                        :member.role==DuplicateFinder.Role.TEMPORARY_FOLDER?"Exact bytes in a temporary folder."
                        :"The scanner verified that this file’s bytes match the other copy.";
                display.add(new CleanerSheet.Row(member.entry,reason,label,keep,review,member));
            }
        }
        long skipped=visited.skipped+verified.inaccessible+verified.changed+verified.outOfScope;
        return new CleanerSheet.Result(display,reviews,visited.visited,skipped,
                clipped||visited.limited||verified.isPartial()||verified.outOfScope>0,visited.indexed);
    }

    private static String keepReason(DuplicateFinder.KeepReason reason){
        switch(reason){
            case PROTECTED_FOLDER:return "Suggested because this copy is in a protected folder.";
            case PRIMARY_FOLDER:return "Suggested because this copy is in a primary folder.";
            case BACKUP_FOLDER:return "Suggested because this copy is in a backup folder.";
            case BACKUP_FILE:return "Suggested because this copy has a backup filename.";
            case ORIGINAL_NAME:return "Suggested because the filename looks like the original.";
            case OLDER_COPY:return "Suggested because this is the older copy.";
            case OUTSIDE_TEMPORARY_FOLDER:return "Suggested because this copy is outside temporary folders.";
            default:return "Suggested as the first copy by path. Check the folder before relying on this choice.";
        }
    }

    private CleanerReviewScanner(FileIndex index){this.index=index;}
}
