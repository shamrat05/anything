package dev.fastsearch.android;

import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Shallow, bounded read-only discovery around an already opened ordinary shared-storage video. */
final class LocalSubtitleDiscovery {
    static final int MAX_RESULTS=12;
    private static final int[] BUDGETS={256,128,96};
    private static final class Folder {
        final String path,label;
        final int rank;
        Folder(String path,String label,int rank){this.path=path;this.label=label;this.rank=rank;}
    }
    static final class Candidate {
        final String name,location,language;
        final int score;
        private final int rank;
        private final String path,identity,folderIdentity,primary,videoPath,videoIdentity;
        private Candidate(String name,Folder folder,SubtitleNameMatch.Match match,StructStat stat,
                          StructStat dir,String primary,String videoPath,String videoIdentity){
            this.name=name;location=folder.label;language=match.language;score=match.score;rank=folder.rank;
            path=folder.path+"/"+name;identity=RootFileProvider.identity(stat);folderIdentity=directoryIdentity(dir);
            this.primary=primary;this.videoPath=videoPath;this.videoIdentity=videoIdentity;
        }
        boolean sameSource(Candidate other){
            return other!=null&&path.equals(other.path)&&identity.equals(other.identity)
                    &&folderIdentity.equals(other.folderIdentity)&&videoPath.equals(other.videoPath)
                    &&videoIdentity.equals(other.videoIdentity);
        }
    }
    static final class Result {
        final List<Candidate> matches;
        final boolean partial,available;
        Result(List<Candidate> matches,boolean partial,boolean available){
            this.matches=Collections.unmodifiableList(new ArrayList<>(matches));this.partial=partial;this.available=available;
        }
        boolean singleExact(){
            return available&&!partial&&matches.size()==1&&matches.get(0).score==SubtitleNameMatch.EXACT;
        }
    }
    private LocalSubtitleDiscovery(){}
    static Result scan(String videoPath,String videoIdentity,LocalSubtitleTrack.Guard guard)throws Exception{
        guard.check();
        String primary=Environment.getExternalStorageDirectory().getCanonicalPath();
        File video=new File(videoPath);
        String parent=video.getParent(),videoName=video.getName();
        if(!SubtitleNameMatch.safeName(videoName)||!ordinaryScope(primary,videoPath)||!sameVideo(videoPath,videoIdentity))
            return new Result(Collections.emptyList(),false,false);
        String downloads=primary+"/"+Environment.DIRECTORY_DOWNLOADS;
        Map<String,Folder> folders=new LinkedHashMap<>();
        folders.put(parent,new Folder(parent,"Video folder",0));
        folders.putIfAbsent(downloads,new Folder(downloads,"Downloads",1));
        folders.putIfAbsent(downloads+"/subtitles",new Folder(downloads+"/subtitles","Downloads / subtitles",2));
        List<Candidate> all=new ArrayList<>();
        boolean partial=false;
        for(Folder folder:folders.values()){
            guard.check();
            if(!ordinaryScope(primary,folder.path))continue;
            List<Candidate> local=new ArrayList<>();
            try{
                partial|=scanFolder(folder,videoName,primary,videoPath,videoIdentity,local,guard);
                all.addAll(local);
            }catch(java.io.InterruptedIOException canceled){throw canceled;}
            catch(android.os.OperationCanceledException canceled){throw canceled;}
            catch(Exception unavailable){partial=true;}
        }
        guard.check();
        if(!sameVideo(videoPath,videoIdentity))return new Result(Collections.emptyList(),false,false);
        all.sort(Comparator.<Candidate>comparingInt(c->-c.score).thenComparingInt(c->c.rank)
                .thenComparing(c->c.name.toLowerCase(Locale.ROOT)).thenComparing(c->c.name));
        if(all.size()>MAX_RESULTS){partial=true;all=new ArrayList<>(all.subList(0,MAX_RESULTS));}
        return new Result(all,partial,true);
    }
    private static boolean scanFolder(Folder folder,String videoName,String primary,String videoPath,String videoIdentity,
                                      List<Candidate> matches,LocalSubtitleTrack.Guard guard)throws Exception{
        StructStat expected;
        try{expected=Os.lstat(folder.path);}
        catch(android.system.ErrnoException unavailable){
            if(unavailable.errno==OsConstants.ENOENT)return false;
            throw unavailable;
        }
        if(!OsConstants.S_ISDIR(expected.st_mode)||!direct(folder.path))return true;
        FileDescriptor raw=Os.open(folder.path,OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK,0);
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.dup(raw)){
            String anchor="/proc/self/fd/"+fd.getFd();
            if(!folder.path.equals(Os.readlink(anchor))||!sameDirectory(expected,Os.fstat(fd.getFileDescriptor())))return true;
            int scanned=0;
            boolean capped=false;
            try(DirectoryStream<Path> stream=Files.newDirectoryStream(Paths.get(anchor))){
                for(Path entry:stream){
                    guard.check();
                    if(scanned++>=BUDGETS[folder.rank]){capped=true;break;}
                    String name=entry.getFileName().toString();
                    SubtitleNameMatch.Match match=SubtitleNameMatch.match(videoName,name);
                    if(match==null)continue;
                    try{
                        StructStat stat=Os.lstat(anchor+"/"+name);
                        if(eligible(stat))matches.add(new Candidate(name,folder,match,stat,expected,primary,videoPath,videoIdentity));
                    }catch(android.system.ErrnoException disappeared){capped=true;}
                }
            }
            if(!folder.path.equals(Os.readlink(anchor))||!direct(folder.path)||!sameDirectory(expected,Os.lstat(folder.path))){
                matches.clear();return true;
            }
            return capped;
        }finally{Os.close(raw);}
    }
    static LocalSubtitleTrack read(Candidate candidate,LocalSubtitleTrack.Guard guard)throws Exception{
        guard.check();
        if(!ordinaryScope(candidate.primary,candidate.path)||!sameVideo(candidate.videoPath,candidate.videoIdentity)
                ||!sameParent(candidate))
            throw changed();
        try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(SafeFileAccess.openLocal(candidate.path))){
            StructStat stat=Os.fstat(input.getFD());
            if(!eligible(stat)||!candidate.identity.equals(RootFileProvider.identity(stat))||!sameParent(candidate))
                throw changed();
            LocalSubtitleTrack track=LocalSubtitleTrack.read(input,guard);
            guard.check();
            if(!candidate.identity.equals(RootFileProvider.identity(Os.fstat(input.getFD())))||!sameParent(candidate)||!direct(candidate.path)
                    ||!candidate.identity.equals(RootFileProvider.identity(Os.lstat(candidate.path)))
                    ||!sameVideo(candidate.videoPath,candidate.videoIdentity))throw changed();
            return track;
        }
    }
    private static boolean eligible(StructStat stat){
        return OsConstants.S_ISREG(stat.st_mode)&&stat.st_size>0&&stat.st_size<=LocalSubtitleTrack.MAX_BYTES;
    }
    private static boolean sameVideo(String videoPath,String expected){
        if(expected==null)return false;
        try{
            if(!direct(videoPath))return false;
            StructStat actual=Os.lstat(videoPath);
            return OsConstants.S_ISREG(actual.st_mode)&&expected.equals(RootFileProvider.identity(actual));
        }catch(Exception unavailable){return false;}
    }
    private static boolean sameParent(Candidate candidate){
        String parent=new File(candidate.path).getParent();
        try{
            if(!direct(parent))return false;
            StructStat actual=Os.lstat(parent);
            return OsConstants.S_ISDIR(actual.st_mode)&&candidate.folderIdentity.equals(directoryIdentity(actual));
        }catch(Exception unavailable){return false;}
    }
    private static boolean direct(String path)throws IOException{return path.equals(new File(path).getCanonicalPath());}
    private static boolean sameDirectory(StructStat expected,StructStat stat){
        return OsConstants.S_ISDIR(stat.st_mode)&&directoryIdentity(expected).equals(directoryIdentity(stat));
    }
    private static String directoryIdentity(StructStat stat){return stat.st_dev+":"+stat.st_ino;}
    private static boolean ordinaryScope(String primary,String path){
        if(primary==null||!primary.matches("/storage/emulated/[0-9]+")||path==null)return false;
        if(path.equals(primary))return true;
        if(!path.startsWith(primary+"/"))return false;
        String rest=path.substring(primary.length()+1);
        String[] segments=rest.split("/",-1);
        if(segments.length==0||"android".equalsIgnoreCase(segments[0]))return false;
        for(String part:segments)if(!SubtitleNameMatch.safeName(part))return false;
        return true;
    }
    private static IOException changed(){return new IOException("This subtitle or video changed. Find matches again.");}
}
