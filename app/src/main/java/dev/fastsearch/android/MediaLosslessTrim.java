package dev.fastsearch.android;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Copies encoded samples into new MP4/M4A files. Never encodes, requests root, or replaces a file. */
final class MediaLosslessTrim {
    private static final long SOURCE_LIMIT=1L<<30;
    private static final long DURATION_LIMIT=6L*60*60*1_000_000;
    private static final int SAMPLE_LIMIT=16<<20;
    private static final String VIDEO="video/avc",AUDIO="audio/mp4a-latm";

    static final class Source {
        final String path,identity;
        final long duration;
        final int reference,rotation;
        final boolean video;
        final ArrayList<MediaFormat> tracks;
        Source(String path,String identity,long duration,int reference,int rotation,boolean video,ArrayList<MediaFormat> tracks){
            this.path=path;this.identity=identity;this.duration=duration;this.reference=reference;this.rotation=rotation;
            this.video=video;this.tracks=tracks;
        }
    }
    static final class Plan {
        final Source source;
        final long[] bounds;
        final boolean split;
        final int audioTrack;
        Plan(Source source,boolean split,long...bounds){this(source,split,-1,bounds);}
        private Plan(Source source,boolean split,int audioTrack,long...bounds){
            this.source=source;this.bounds=bounds;this.split=split;this.audioTrack=audioTrack;
        }
        boolean audioOnly(){return audioTrack>=0;}
    }
    static final class ExportException extends IOException {
        final List<String> saved;
        ExportException(String message,List<String> saved,Exception cause){super(message,cause);this.saved=saved;}
    }

    static boolean supportsPath(String path) {
        if(path==null||!path.startsWith("/")||path.startsWith("/data/media/"))return false;
        String lower=path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4")||lower.endsWith(".m4a")||lower.endsWith(".m4v");
    }

    static boolean supportsVideoAudioCopy(String path){
        if(!supportsPath(path))return false;
        String value=path.toLowerCase(Locale.ROOT);
        return value.endsWith(".mp4")||value.endsWith(".m4v");
    }

    static Plan audioCopy(String path,String expected)throws Exception{
        if(!supportsVideoAudioCopy(path))throw new IOException("Choose a local MP4 or M4V video with AAC audio.");
        Source input=inspect(path,expected);
        if(!input.video)throw new IOException("This file does not contain a supported video track.");
        for(int i=0;i<input.tracks.size();i++){
            MediaFormat audio=input.tracks.get(i);
            if(!AUDIO.equals(audio.getString(MediaFormat.KEY_MIME)))continue;
            long duration=audio.getLong(MediaFormat.KEY_DURATION);
            if(duration<=0||duration>DURATION_LIMIT||!audio.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ||!audio.containsKey(MediaFormat.KEY_CHANNEL_COUNT))throw unsupported();
            ArrayList<MediaFormat> one=new ArrayList<>();one.add(audio);
            Source output=new Source(path,input.identity,duration,0,0,false,one);
            return new Plan(output,false,i,0L,Long.MAX_VALUE);
        }
        throw new IOException("This video does not contain an AAC audio track.");
    }

    static Source inspect(String path,String expected)throws Exception {
        if(!supportsPath(path))throw new IOException("Choose an MP4 video or M4A audio file in a writable folder.");
        MediaExtractor extractor=new MediaExtractor();
        try(ParcelFileDescriptor file=SafeFileAccess.openLocal(path)){
            StructStat stat=Os.fstat(file.getFileDescriptor());
            String identity=RootFileProvider.identity(stat);
            if(expected!=null&&!expected.equals(identity))throw new IOException("The clip changed. Reopen it before editing.");
            if(stat.st_size<=0||stat.st_size>SOURCE_LIMIT)throw new IOException("Copy-only editing supports clips up to 1 GiB.");
            MediaCopyValidation.requirePlainMp4(file.getFileDescriptor(),stat.st_size);
            extractor.setDataSource(file.getFileDescriptor());
            ArrayList<MediaFormat> tracks=new ArrayList<>();int video=-1,audio=-1,rotation=0;long duration=0;
            for(int i=0;i<extractor.getTrackCount();i++){
                MediaFormat track=extractor.getTrackFormat(i);String mime=track.getString(MediaFormat.KEY_MIME);
                if(VIDEO.equals(mime)&&video==-1){video=i;rotation=track.containsKey(MediaFormat.KEY_ROTATION)?track.getInteger(MediaFormat.KEY_ROTATION):0;}
                else if(AUDIO.equals(mime)&&audio==-1)audio=i;
                else throw unsupported();
                if(!track.containsKey(MediaFormat.KEY_DURATION)||!track.containsKey("csd-0"))throw unsupported();
                duration=Math.max(duration,track.getLong(MediaFormat.KEY_DURATION));tracks.add(track);
            }
            if(tracks.isEmpty()||duration<=0||duration>DURATION_LIMIT||(rotation!=0&&rotation!=90&&rotation!=180&&rotation!=270))
                throw unsupported();
            requireIdentity(file.getFileDescriptor(),identity);
            return new Source(path,identity,duration,video>=0?video:audio,rotation,video>=0,tracks);
        }finally{extractor.release();}
    }

    static Plan plan(Source source,long from,long to,boolean split)throws Exception {
        if(from<0||from>=source.duration||!split&&(to<=from||to>source.duration))
            throw new IOException("Enter times inside the clip, with the end after the start.");
        MediaExtractor extractor=new MediaExtractor();
        try(ParcelFileDescriptor file=SafeFileAccess.openLocal(source.path)){
            requireIdentity(file.getFileDescriptor(),source.identity);
            extractor.setDataSource(file.getFileDescriptor());extractor.selectTrack(source.reference);
            long start=atOrAfter(extractor,split?0:from,source);
            long end=atOrAfter(extractor,split?from:to,source);
            if(start>=end||split&&end>=source.duration)
                throw new IOException(source.video?"No video keyframe separates those points. Move the cut.":"No complete audio sample separates those points.");
            requireIdentity(file.getFileDescriptor(),source.identity);
            return split?new Plan(source,true,start,end,source.duration):new Plan(source,false,start,end);
        }finally{extractor.release();}
    }

    // Walk the selected reference track, rather than requesting a seek that can return an earlier sync point.
    private static long atOrAfter(MediaExtractor extractor,long requested,Source source)throws IOException {
        if(requested==source.duration)return source.duration;
        extractor.seekTo(requested,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        while(extractor.getSampleTrackIndex()>=0){
            cancelled();
            long time=extractor.getSampleTime();
            int flags=extractor.getSampleFlags();
            if(time>=requested&&(!source.video||(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0))return Math.min(time,source.duration);
            if(!extractor.advance())break;
        }
        return source.duration;
    }

    static List<String> export(Context context,Plan plan)throws Exception {
        Source source=plan.source;
        File parent=new File(source.path).getParentFile();
        if(parent==null||parent.getParent()==null||!parent.getPath().equals(parent.getCanonicalPath()))throw new IOException("The clip folder is not directly writable.");
        String ext=source.video?".mp4":".m4a";
        String inputName=new File(source.path).getName();
        String base=inputName.substring(0,inputName.lastIndexOf('.'));
        if(base.isEmpty())base=source.video?"Video":"Audio";
        int glyphs=base.codePointCount(0,base.length());
        if(glyphs>32)base=base.substring(0,base.offsetByCodePoints(0,32));
        NativeMoves.load(new File(context.getApplicationInfo().nativeLibraryDir,"libfileops.so").getPath());
        ArrayList<String> saved=new ArrayList<>();
        ArrayList<Staged> stages=new ArrayList<>();
        int flags=OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK;
        FileDescriptor folder=Os.open(parent.getPath(),flags,0);
        try(ParcelFileDescriptor pinned=ParcelFileDescriptor.dup(folder);
                ParcelFileDescriptor input=SafeFileAccess.openLocal(source.path)){
            if(!OsConstants.S_ISDIR(Os.fstat(pinned.getFileDescriptor()).st_mode))throw new IOException("The clip folder changed.");
            String proc="/proc/self/fd/"+pinned.getFd();
            requireFolder(proc,parent.getPath());
            requireIdentity(input.getFileDescriptor(),source.identity);
            MediaCopyValidation.requirePlainMp4(input.getFileDescriptor(),Os.fstat(input.getFileDescriptor()).st_size);
            try{
                ArrayList<String> names=new ArrayList<>();
                for(int part=0;part<plan.bounds.length-1;part++){
                    String name=base+(plan.audioOnly()?" - audio":plan.split?" - part "+(part+1):" - trim")+ext;
                    requireFree(proc+"/"+name);names.add(name);
                }
                for(int part=0;part<names.size();part++){
                    Staged stage=new Staged(proc,names.get(part));
                    stages.add(stage);
                    copy(input.getFileDescriptor(),stage.fd,source,plan.bounds[part],plan.bounds[part+1],plan.audioTrack);
                    if(plan.audioOnly())stage.verified=RootFileProvider.identity(Os.fstat(stage.fd));
                    requireIdentity(input.getFileDescriptor(),source.identity);
                }
                requireFolder(proc,parent.getPath());
                try(ParcelFileDescriptor current=SafeFileAccess.openLocal(source.path)){
                    requireIdentity(current.getFileDescriptor(),source.identity);
                }
                for(Staged stage:stages){
                    cancelled();requireFolder(proc,parent.getPath());stage.requireStaged();
                    int error=NativeMoves.renameNoReplace(utf8(stage.path),utf8(proc+"/"+stage.output));
                    if(error!=0)throw new IOException(error==OsConstants.EEXIST
                            ?context.getString(R.string.media_lossless_trim_detail_an_output_with_that_name_already_exists_it_was_not)
                            :context.getString(R.string.media_lossless_trim_detail_could_not_safely_save_beside_the_original_the_original_was));
                    stage.published=true;
                    saved.add(new File(parent,stage.output).getPath());
                }
                return saved;
            }catch(Exception failure){
                String message=failure instanceof IOException?FailureText.display(context,failure.getMessage()):context.getString(R.string.media_copy_failed);
                if(!saved.isEmpty())message=context.getResources().getQuantityString(R.plurals.media_export_partial,saved.size(),message,saved.size());
                throw new ExportException(message,saved,failure);
            }finally{
                for(Staged stage:stages)stage.close();
            }
        }finally{Os.close(folder);}
    }

    /** Uses the existing exclusive staged-copy writer and same-directory no-overwrite publish. */
    static String exportAppend(Context context,MediaClipAppend.Plan plan)throws Exception{
        return exportPair(context,plan.first,plan.second," - joined.mp4",
                (one,two,output)->MediaClipAppend.write(plan,one,two,output));
    }

    static String exportSoundtrack(Context context,VideoSoundtrack.Plan plan)throws Exception{
        return exportPair(context,plan.video,plan.audio," - soundtrack.mp4",
                (one,two,output)->VideoSoundtrack.write(plan,one,two,output));
    }

    static String exportSoundtrackMix(Context context,VideoSoundtrack.Plan plan,int originalPercent,
                                      java.util.function.Consumer<String> progress)throws Exception{
        return exportPair(context,plan.video,plan.audio," - mixed audio.mp4",
                (one,two,output)->VideoSoundtrack.mix(context,plan,originalPercent,one,two,output,context.getCacheDir(),progress));
    }

    static String exportAudioJoin(Context context,AudioClipJoin.Plan plan,AudioJoinControl control)throws Exception{
        return exportPair(context,plan.first,plan.second," - joined.m4a",
                (one,two,output)->AudioClipJoin.write(plan,one,two,output,control),control);
    }
    private interface PairWriter {
        void write(FileDescriptor one,FileDescriptor two,FileDescriptor output)throws Exception;
    }

    private static String exportPair(Context context,Source source,Source second,String suffix,PairWriter writer)throws Exception{
        return exportPair(context,source,second,suffix,writer,null);
    }
    private static String exportPair(Context context,Source source,Source second,String suffix,PairWriter writer,
                                     AudioJoinControl control)throws Exception{
        if(control!=null)control.check();
        File parent=new File(source.path).getParentFile();
        if(parent==null||parent.getParent()==null||!parent.getPath().equals(parent.getCanonicalPath())
                ||!parent.equals(new File(second.path).getParentFile()))
            throw new IOException("The clips must be in the same writable folder.");
        String name=new File(source.path).getName();
        String base=name.substring(0,name.lastIndexOf('.'));
        int glyphs=base.codePointCount(0,base.length());
        if(glyphs>32)base=base.substring(0,base.offsetByCodePoints(0,32));
        if(base.isEmpty())base=source.video?"Video":"Audio";
        String output=base+suffix;
        NativeMoves.load(new File(context.getApplicationInfo().nativeLibraryDir,"libfileops.so").getPath());
        int flags=OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW|OsConstants.O_NONBLOCK;
        FileDescriptor dir=Os.open(parent.getPath(),flags,0);
        try(ParcelFileDescriptor pinned=ParcelFileDescriptor.dup(dir);
                ParcelFileDescriptor one=SafeFileAccess.openLocal(source.path);
                ParcelFileDescriptor two=SafeFileAccess.openLocal(second.path)){
            if(!OsConstants.S_ISDIR(Os.fstat(pinned.getFileDescriptor()).st_mode))
                throw new IOException("The clip folder changed.");
            String proc="/proc/self/fd/"+pinned.getFd();
            requireFolder(proc,parent.getPath());
            requireFree(proc+"/"+output);
            MediaClipAppend.requireIdentity(one.getFileDescriptor(),source);
            MediaClipAppend.requireIdentity(two.getFileDescriptor(),second);
            try(Staged stage=new Staged(proc,output)){
                writer.write(one.getFileDescriptor(),two.getFileDescriptor(),stage.fd);
                String clean=RootFileProvider.identity(Os.fstat(stage.fd));
                try(ParcelFileDescriptor a=SafeFileAccess.openLocal(source.path);
                    ParcelFileDescriptor b=SafeFileAccess.openLocal(second.path)){
                    MediaClipAppend.requireIdentity(a.getFileDescriptor(),source);
                    MediaClipAppend.requireIdentity(b.getFileDescriptor(),second);
                }
                cancelled();requireFolder(proc,parent.getPath());stage.requireStaged();
                if(!clean.equals(RootFileProvider.identity(Os.lstat(stage.path))))
                    throw new IOException("The verified copy changed before saving.");
                if(control!=null)control.beginPublish();
                int error=NativeMoves.renameNoReplace(utf8(stage.path),utf8(proc+"/"+output));
                if(error!=0)throw new IOException(error==OsConstants.EEXIST
                        ?context.getString(R.string.media_lossless_trim_detail_a_copy_with_this_name_already_exists_it_was_not)
                        :context.getString(R.string.media_lossless_trim_detail_could_not_safely_save_beside_the_originals_neither_original_was));
                stage.published=true;
                return new File(parent,stage.output).getPath();
            }
        }finally{Os.close(dir);}
    }

    private static void copy(FileDescriptor input,FileDescriptor output,Source source,long start,long end,int audioTrack)throws Exception {
        MessageDigest audioDigest=audioTrack<0?null:MessageDigest.getInstance("SHA-256");
        ByteBuffer hashHeader=audioDigest==null?null:ByteBuffer.allocate(16);
        MediaExtractor reader=new MediaExtractor();
        MediaMuxer muxer=null;
        int count=source.tracks.size();
        MediaCopyValidation.Timing timing=new MediaCopyValidation.Timing(count);
        long[] last=new long[count];java.util.Arrays.fill(last,-1);
        try{
            reader.setDataSource(input);
            muxer=new MediaMuxer(output,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int[] out=new int[count];
            for(int i=0;i<count;i++){reader.selectTrack(audioTrack<0?i:audioTrack);out[i]=muxer.addTrack(source.tracks.get(i));}
            if(source.video)muxer.setOrientationHint(source.rotation);
            muxer.start();
            ByteBuffer data=ByteBuffer.allocateDirect(SAMPLE_LIMIT);
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            long origin=start;
            while(true){
                cancelled();
                int track=reader.getSampleTrackIndex();
                if(track<0)break;
                if(audioTrack>=0){
                    if(track!=audioTrack)throw unsupported();
                    track=0;
                }
                long time=reader.getSampleTime();
                int flags=reader.getSampleFlags();
                if(time<0||time<=last[track]||(flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0)throw unsupported();
                last[track]=time;
                if(audioDigest!=null){
                    if(timing.total==0)origin=time;
                    if(time-origin>DURATION_LIMIT)throw unsupported();
                }
                if(time>=start&&time<end){
                    if(source.video&&track==source.reference&&timing.counts[track]==0
                            &&(time!=start||(flags&MediaExtractor.SAMPLE_FLAG_SYNC)==0))throw unsupported();
                    if(Build.VERSION.SDK_INT>=28&&reader.getSampleSize()>=SAMPLE_LIMIT)throw unsupported();
                    data.clear();int length=reader.readSampleData(data,0);
                    if(length<=0||length>=SAMPLE_LIMIT)throw unsupported();
                    data.position(0);data.limit(length);
                    info.set(0,length,time-origin,(flags&MediaExtractor.SAMPLE_FLAG_SYNC)==0?0:MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    timing.record(track,info.presentationTimeUs);
                    if(audioDigest!=null)MediaAppendRules.digestPacket(audioDigest,hashHeader,data,length,0,false);
                    muxer.writeSampleData(out[track],data,info);
                }
                if(!reader.advance())break;
            }
            for(int written:timing.counts)if(written==0)throw new IOException("The selected range doesn’t contain a complete sample for each track.");
            muxer.stop();
        }finally{
            reader.release();
            if(muxer!=null)try{muxer.release();}catch(RuntimeException ignored){}
        }
        Os.fsync(output);
        MediaCopyValidation.requirePlainMp4(output,Os.fstat(output).st_size);
        validate(output,source,timing,audioDigest==null?null:audioDigest.digest());
    }

    private static void validate(FileDescriptor output,Source source,MediaCopyValidation.Timing timing,byte[] expectedAudio)throws Exception {
        MessageDigest actualAudio=expectedAudio==null?null:MessageDigest.getInstance("SHA-256");
        ByteBuffer payload=actualAudio==null?null:ByteBuffer.allocateDirect(SAMPLE_LIMIT);
        ByteBuffer hashHeader=actualAudio==null?null:ByteBuffer.allocate(16);
        int[] written=timing.counts;
        MediaExtractor verify=new MediaExtractor();
        try{
            verify.setDataSource(output);
            if(verify.getTrackCount()!=source.tracks.size())throw new IOException("Could not verify the saved media tracks.");
            for(int i=0;i<written.length;i++){
                MediaFormat input=source.tracks.get(i),actual=verify.getTrackFormat(i);
                if(!input.getString(MediaFormat.KEY_MIME).equals(actual.getString(MediaFormat.KEY_MIME)))
                    throw new IOException("The output codec couldn’t be verified.");
                if(actualAudio!=null&&(input.getInteger(MediaFormat.KEY_SAMPLE_RATE)!=actual.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ||input.getInteger(MediaFormat.KEY_CHANNEL_COUNT)!=actual.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        ||!java.util.Objects.equals(input.getByteBuffer("csd-0"),actual.getByteBuffer("csd-0"))))
                    throw new IOException("The saved AAC configuration couldn’t be verified.");
                verify.selectTrack(i);
            }
            int[] counts=new int[written.length];long[] last=new long[written.length];java.util.Arrays.fill(last,-1);
            while(verify.getSampleTrackIndex()>=0){
                cancelled();
                int track=verify.getSampleTrackIndex();long t=verify.getSampleTime();
                if(t<=last[track]||source.video&&track==source.reference&&counts[track]==0
                        &&(verify.getSampleFlags()&MediaExtractor.SAMPLE_FLAG_SYNC)==0)
                    throw new IOException("The output sample order couldn’t be verified.");
                timing.compare(track,counts[track],t);
                if(actualAudio!=null){
                    payload.clear();int length=verify.readSampleData(payload,0);
                    if(length<=0||length>=SAMPLE_LIMIT)throw unsupported();
                    MediaAppendRules.digestPacket(actualAudio,hashHeader,payload,length,0,false);
                }
                last[track]=t;counts[track]++;
                if(!verify.advance())break;
            }
            if(!Arrays.equals(counts,written))throw new IOException("The output sample counts couldn’t be verified.");
            if(actualAudio!=null&&!MessageDigest.isEqual(expectedAudio,actualAudio.digest()))
                throw new IOException("The saved AAC samples couldn’t be verified.");
        }finally{verify.release();}
    }

    private static final class Staged implements AutoCloseable {
        final String path,output;
        final FileDescriptor fd;
        final StructStat identity;
        boolean published;
        String verified;
        Staged(String parent,String output)throws Exception{
            this.output=output;
            path=parent+"/.anything-media-"+UUID.randomUUID()+".tmp";
            fd=Os.open(path,OsConstants.O_RDWR|OsConstants.O_CREAT|OsConstants.O_EXCL|OsConstants.O_NOFOLLOW,0600);
            try{identity=Os.fstat(fd);}
            catch(ErrnoException failure){Os.close(fd);throw failure;}
        }
        void requireStaged()throws Exception{
            StructStat now=Os.lstat(path);
            if(!OsConstants.S_ISREG(now.st_mode)||identity.st_ino!=now.st_ino||identity.st_dev!=now.st_dev
                    ||verified!=null&&!verified.equals(RootFileProvider.identity(now)))
                throw new IOException("The pending output changed. It was not published.");
        }
        public void close(){
            if(!published)try{requireStaged();Os.remove(path);}catch(Exception ignored){}
            try{Os.close(fd);}catch(ErrnoException ignored){}
        }
    }
    private static void requireFree(String path)throws Exception{
        try{Os.lstat(path);}
        catch(ErrnoException error){if(error.errno==OsConstants.ENOENT)return;throw error;}
        throw new IOException("An output with that name already exists. It was not replaced.");
    }
    private static void requireFolder(String proc,String path)throws Exception{
        if(!path.equals(Os.readlink(proc)))throw new IOException("The clip folder moved. No existing file was replaced.");
    }
    private static void requireIdentity(FileDescriptor fd,String identity)throws Exception{
        if(!identity.equals(RootFileProvider.identity(Os.fstat(fd))))throw new IOException("The clip changed. Reopen it before editing.");
    }
    private static void cancelled()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new IOException("Media export canceled.");
    }
    private static byte[] utf8(String value){return value.getBytes(StandardCharsets.UTF_8);}
    private static IOException unsupported(){return new IOException("Lossless editing needs AAC audio or H.264 video with at most one AAC track, in sample order. Encrypted media and additional tracks aren’t changed.");}
}
