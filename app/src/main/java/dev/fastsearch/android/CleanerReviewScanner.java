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
    /** Without an index, one walk of storage serves every category that is opened after it. */
    private List<FileEntry> walked;
    private List<String> walkedScopes;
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
        List<FileEntry> saved=index==null||direct?null:index.reviewFiles(cancelled);
        boolean indexed=saved!=null;
        if(!indexed&&!direct&&walked!=null&&request.excludedFolders.isEmpty()&&scopes.equals(walkedScopes))saved=walked;
        final List<FileEntry> seen=saved==null&&request.excludedFolders.isEmpty()?new ArrayList<>():null;
        if(request.mode==CleanerSheet.Mode.DUPLICATES){
            ArrayList<FileEntry> candidates=new ArrayList<>();
            int[] characters={0};
            WalkTotals visited=discover(saved,indexed,seen,request,scopes,allowed,cancelled,progress,entry->{
                if(filter.accepts(entry,now)&&entry.size>0)candidates.add(entry);
            });
            if(saved!=null&&visited.visited==0)return scan(request,cancelled,progress,true);
            // Only sizes that occur twice can be copies. The rest never needs to be opened.
            java.util.HashMap<Long,Integer> sizes=new java.util.HashMap<>();
            for(FileEntry entry:candidates)sizes.merge(entry.size,1,Integer::sum);
            candidates.removeIf(entry->sizes.get(entry.size)<2);
            candidates.sort(Comparator.comparingLong((FileEntry entry)->entry.size).reversed());
            for(int i=0;i<candidates.size();i++){
                FileEntry entry=candidates.get(i);
                characters[0]+=entry.parent.length()+2*entry.name.length();
                if(i>=DuplicateFinder.Limits.DEFAULT.maxRows||characters[0]>MAX_DUPLICATE_PATH_CHARS){
                    candidates.subList(i,candidates.size()).clear();visited.limited=true;break;
                }
            }
            CleanerScopedWalk.checkpoint(cancelled);
            progress.changed("Comparing files",candidates.size());
            DuplicateFinder.Result checked=CleanerDuplicates.scan(candidates,cancelled,
                    index==null?null:index.comparedCopies());
            return duplicates(checked,visited,cancelled);
        }

        PriorityQueue<CleanerSheet.Row> best=new PriorityQueue<>(64,INTEREST.reversed());
        long[] matched={0};
        ReviewHints hints=new ReviewHints();
        WalkTotals visited=discover(saved,indexed,seen,request,scopes,allowed,cancelled,progress,entry->{
            CleanerSheet.Row row=review(request,filter,now,entry,hints);
            if(row==null)return;
            matched[0]++;
            addCandidate(best,row);
        });
        if(saved!=null&&visited.visited==0)return scan(request,cancelled,progress,true);
        CleanerScopedWalk.checkpoint(cancelled);
        List<CleanerSheet.Row> rows=new ArrayList<>(best);
        if(saved!=null)rows=stillThere(rows,entry->review(request,filter,now,entry,null));
        CleanerScopedWalk.checkpoint(cancelled);
        rows.sort(INTEREST);
        return new CleanerSheet.Result(rows,java.util.Collections.emptyList(),visited.visited,visited.skipped,
                visited.limited||matched[0]>MAX_ROWS,visited.indexed,hints.large,hints.downloads,hints.screenshots);
    }

    /** One look at each listed file, several at a time. Gone files drop out; changed ones are judged again. */
    private static List<CleanerSheet.Row> stillThere(List<CleanerSheet.Row> rows,
            java.util.function.Function<FileEntry,CleanerSheet.Row> review){
        return rows.parallelStream().map(row->{
            FileEntry now=IndexedFiles.current(row.entry);
            return now==row.entry?row:now==null?null:review.apply(now);
        }).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    /** The row for a file that belongs in this review, or null. */
    private static CleanerSheet.Row review(CleanerSheet.Request request,CleanerRules.Filter filter,long now,
            FileEntry entry,ReviewHints hints){
        if(request.mode==CleanerSheet.Mode.THUMBNAILS)
            return entry.generatedThumbnail()&&filter.accepts(entry,now)?new CleanerSheet.Row(entry,"Thumbnail cache folder",false):null;
        if(request.mode==CleanerSheet.Mode.LARGE||request.mode==CleanerSheet.Mode.SCREENSHOTS)
            return inReviewCategory(request.mode,entry)&&filter.accepts(entry,now)?new CleanerSheet.Row(entry,
                    request.mode==CleanerSheet.Mode.LARGE?"Large file":"Image in a Screenshots folder",false):null;
        CleanerRules.Match match=CleanerRules.classify(entry,now,filter);
        CleanerRecommendations.Item recommendation=CleanerRecommendations.classify(entry,now,filter,false);
        boolean junk=CleanerRecommendations.isLikelyJunk(recommendation);
        if(request.mode==CleanerSheet.Mode.TEMP_CACHE){
            if(!junk&&!leftover(match,recommendation)){
                if(hints!=null&&filter.accepts(entry,now))hints.add(entry,isDownloadReview(entry,match,recommendation,request.sharedRoots));
                return null;
            }
        }else if((match==null||!matches(request.mode,match))&&!(request.mode==CleanerSheet.Mode.DOWNLOADS
                &&isDownloadReview(entry,match,recommendation,request.sharedRoots)))return null;
        return new CleanerSheet.Row(entry,recommendation==null?match.reason.label:recommendation.reason,
                request.mode==CleanerSheet.Mode.TEMP_CACHE);
    }

    /** Temporary files, unfinished downloads, caches and crash reports in any folder. Smart select judges their age. */
    private static boolean leftover(CleanerRules.Match match,CleanerRecommendations.Item recommendation){
        if(match==null||recommendation==null||match.category!=CleanerRules.Category.TEMPORARY
                &&match.category!=CleanerRules.Category.CACHE&&match.category!=CleanerRules.Category.LEFTOVER)return false;
        switch(recommendation.rule){
            case ACTIVE_FILE:case BACKUP_FILE:case ARCHIVE_FILE:case MESSAGING_FILE:case PROTECTED_LOCATION:return false;
            default:return true;
        }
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

    private WalkTotals discover(List<FileEntry> saved,boolean indexed,List<FileEntry> seen,CleanerSheet.Request request,List<String> scopes,
            java.util.function.Predicate<String> allowed,BooleanSupplier cancelled,
            CleanerSheet.Progress progress,java.util.function.Consumer<FileEntry> consumer)throws IOException{
        if(saved==null){
            WalkTotals total=walk(scopes,allowed,cancelled,progress,seen==null?consumer:entry->{
                if(!entry.directory)seen.add(entry);
                consumer.accept(entry);
            });
            if(seen!=null&&!total.limited){walked=seen;walkedScopes=scopes;}
            return total;
        }
        progress.changed("Checking index",0);
        WalkTotals total=new WalkTotals();
        total.indexed=indexed;
        total.visited=IndexedFiles.visit(saved,scopes,allowed,!request.excludedFolders.isEmpty(),cancelled,consumer);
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
