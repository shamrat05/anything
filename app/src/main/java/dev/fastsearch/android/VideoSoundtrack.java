package dev.fastsearch.android;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Substitute one complete AAC soundtrack without re-encoding, mixing or modifying the inputs. */
final class VideoSoundtrack {
    private static final int LIMIT=16<<20;
    private VideoSoundtrack(){}
    static final class Plan {
        final MediaLosslessTrim.Source video,audio;
        final long videoUs,audioUs;
        Plan(MediaLosslessTrim.Source video,MediaLosslessTrim.Source audio,long videoUs,long audioUs){
            this.video=video;this.audio=audio;this.videoUs=videoUs;this.audioUs=audioUs;
        }
    }
    static boolean supportsAudio(String path){
        return MediaLosslessTrim.supportsPath(path)&&path.toLowerCase(Locale.ROOT).endsWith(".m4a");
    }
    static List<String> siblings(String video)throws IOException{
        File dir=new File(video).getParentFile();
        if(dir==null||!dir.getPath().equals(dir.getCanonicalPath()))throw new IOException("The video folder is not directly accessible.");
        List<String> result=new ArrayList<>();
        int checked=0;
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(dir.toPath())){
            for(Path entry:entries){
                stop();
                if(++checked>2048)throw new IOException("This folder has too many entries. Use a smaller folder.");
                if(entry.getFileName().toString().startsWith(".")||!supportsAudio(entry.toString())
                        ||!Files.isRegularFile(entry,LinkOption.NOFOLLOW_LINKS))continue;
                if(result.size()>=64)throw new IOException("This folder has too many M4A files. Use a smaller folder.");
                result.add(entry.toString());
            }
        }
        result.sort(Comparator.comparing(v->new File(v).getName().toLowerCase(Locale.ROOT)));
        return result;
    }
    static Plan prepare(String video,String identity,String audio)throws Exception{
        if(!MediaClipAppend.supports(video)||!supportsAudio(audio)
                ||!Objects.equals(new File(video).getParent(),new File(audio).getParent()))throw unsupported();
        MediaLosslessTrim.Source v=MediaLosslessTrim.inspect(video,identity),a=MediaLosslessTrim.inspect(audio,null);
        if(!v.video||a.video||a.tracks.size()!=1||v.identity.equals(a.identity))throw unsupported();
        long visual=plannedDuration(v.tracks.get(v.reference)),sound=plannedDuration(a.tracks.get(0));
        requireFit(visual,sound);
        return new Plan(v,a,visual,sound);
    }
    static void requireFit(long visual,long sound)throws IOException{
        if(visual<=0||sound<=0||visual>MediaAppendRules.MAX_DURATION_US)
            throw new IOException("Choose supported clips up to 30 minutes.");
        if(sound>visual)throw new IOException("The audio is longer than the video. Trim the audio first.");
    }
    static boolean canMix(Plan plan){
        if(plan.video.tracks.size()!=2||plan.videoUs>VideoMixRules.MAX_US)return false;
        MediaFormat original=plan.video.tracks.get(1-plan.video.reference),added=plan.audio.tracks.get(0);
        try{
            long originalUs=plannedDuration(original);
            int rate=original.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=original.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            return originalUs>0&&originalUs<=plan.videoUs
                    &&plan.audioUs>0&&plan.audioUs<=plan.videoUs
                    &&rate==added.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    &&channels==added.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    &&VideoMixRules.config(original.getByteBuffer("csd-0"),rate,channels)
                    &&VideoMixRules.config(added.getByteBuffer("csd-0"),rate,channels);
        }catch(IOException|RuntimeException invalid){return false;}
    }
    static void mix(android.content.Context context,Plan plan,int originalPercent,FileDescriptor video,FileDescriptor chosen,FileDescriptor output,
                    File cache,java.util.function.Consumer<String> progress)throws Exception{
        if(!canMix(plan)||originalPercent<0||originalPercent>100)throw unsupported();
        stop();
        File work=Files.createTempDirectory(cache.toPath(),"video-mix-").toFile();
        try{
            MediaClipAppend.requireIdentity(video,plan.video);MediaClipAppend.requireIdentity(chosen,plan.audio);
            MediaCopyValidation.requirePlainMp4(video,Os.fstat(video).st_size);
            MediaCopyValidation.requirePlainMp4(chosen,Os.fstat(chosen).st_size);
            progress.accept(context.getString(R.string.soundtrack_phase_decoding_the_video_s_original_aac));
            int originalIndex=1-plan.video.reference;
            File original=VideoAacDecoder.decode(video,originalIndex,plan.video.tracks.get(originalIndex),work);
            progress.accept(context.getString(R.string.soundtrack_phase_decoding_the_selected_aac));
            File added=VideoAacDecoder.decode(chosen,0,plan.audio.tracks.get(0),work);
            progress.accept(context.getString(R.string.soundtrack_phase_mixing_pcm_and_encoding_fresh_aac));
            File mixed=PcmWavStage.mix(original,added,originalPercent,work);
            File encoded=PcmAacEncoder.encode(mixed,work,plan.videoUs);
            MediaLosslessTrim.Source aac=MediaLosslessTrim.inspect(encoded.getCanonicalPath(),null);
            if(aac.video||aac.tracks.size()!=1)throw unsupported();
            requireFit(plan.videoUs,aac.duration);
            progress.accept(context.getString(R.string.soundtrack_phase_copying_the_original_video_and_verifying_the_new_tracks));
            try(ParcelFileDescriptor temp=SafeFileAccess.openLocal(aac.path)){
                write(new Plan(plan.video,aac,plan.videoUs,aac.duration),video,temp.getFileDescriptor(),output);
            }
            MediaClipAppend.requireIdentity(video,plan.video);MediaClipAppend.requireIdentity(chosen,plan.audio);
        }finally{
            File[] files=work.listFiles();
            if(files!=null)for(File item:files)if(item.isFile())item.delete();
            work.delete();
        }
    }
    private static long plannedDuration(MediaFormat f)throws IOException{
        if(!f.containsKey(MediaFormat.KEY_DURATION))throw unsupported();
        return f.getLong(MediaFormat.KEY_DURATION);
    }
    static void write(Plan plan,FileDescriptor video,FileDescriptor audio,FileDescriptor output)throws Exception{
        MediaClipAppend.requireIdentity(video,plan.video);MediaClipAppend.requireIdentity(audio,plan.audio);
        MediaCopyValidation.requirePlainMp4(video,Os.fstat(video).st_size);
        MediaCopyValidation.requirePlainMp4(audio,Os.fstat(audio).st_size);
        MediaFormat v=plan.video.tracks.get(plan.video.reference),a=plan.audio.tracks.get(0);
        ByteBuffer sample=ByteBuffer.allocateDirect(LIMIT);
        MediaCopyValidation.Timing timing=new MediaCopyValidation.Timing(2);
        MessageDigest videoDigest=MessageDigest.getInstance("SHA-256"),audioDigest=MessageDigest.getInstance("SHA-256");
        MediaMuxer muxer=new MediaMuxer(output,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try{
            int vi=muxer.addTrack(v),ai=muxer.addTrack(a);
            muxer.setOrientationHint(plan.video.rotation);
            muxer.start();
            try(PacketReader visual=new PacketReader(video,plan.video.reference,v,true,plan.videoUs,plan.video.rotation,false);
                PacketReader sound=new PacketReader(audio,0,a,false,plan.audioUs,0,false)){
                while(visual.has()||sound.has()){
                    stop();
                    if(visual.has()&&(!sound.has()||visual.time()<=sound.time()))
                        visual.copy(sample,timing,0,videoDigest,muxer,vi);
                    else sound.copy(sample,timing,1,audioDigest,muxer,ai);
                }
                visual.requireComplete(timing,0);sound.requireComplete(timing,1);
            }
            end(muxer,vi,plan.videoUs,sample);end(muxer,ai,plan.audioUs,sample);
            muxer.stop();
        }finally{try{muxer.release();}catch(RuntimeException ignored){}}
        byte[] expectedVideo=videoDigest.digest(),expectedAudio=audioDigest.digest();
        MediaClipAppend.requireIdentity(video,plan.video);MediaClipAppend.requireIdentity(audio,plan.audio);
        Os.fsync(output);
        MediaCopyValidation.requirePlainMp4(output,Os.fstat(output).st_size);
        requirePairTracks(output);
        walk(output,0,v,true,plan.videoUs,plan.video.rotation,sample,timing,0,videoDigest);
        walk(output,1,a,false,plan.audioUs,0,sample,timing,1,audioDigest);
        if(!MessageDigest.isEqual(expectedVideo,videoDigest.digest())||!MessageDigest.isEqual(expectedAudio,audioDigest.digest()))
            throw new IOException("The saved encoded samples couldn’t be verified. No copy was published.");
    }
    private static void end(MediaMuxer m,int track,long duration,ByteBuffer buffer){
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        info.set(0,0,duration,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        buffer.clear();m.writeSampleData(track,buffer,info);
    }
    private static void requirePairTracks(FileDescriptor file)throws IOException{
        MediaExtractor verify=new MediaExtractor();
        try{verify.setDataSource(file);if(verify.getTrackCount()!=2)throw unsupported();}
        finally{verify.release();}
    }
    private static void walk(FileDescriptor file,int index,MediaFormat format,boolean video,long duration,int rotation,
                             ByteBuffer data,MediaCopyValidation.Timing timing,int slot,MessageDigest digest)throws Exception{
        try(PacketReader reader=new PacketReader(file,index,format,video,duration,rotation,true)){
            while(reader.has()){
                stop();reader.copy(data,timing,slot,digest,null,0);
            }
            reader.requireComplete(timing,slot);
        }
    }
    private static final class PacketReader implements AutoCloseable {
        private final MediaExtractor reader=new MediaExtractor();
        private final ByteBuffer head=ByteBuffer.allocate(16);
        private final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        private final boolean video,verification;
        private final long duration;
        private final int source;
        private int visits;
        private long last=-1;
        PacketReader(FileDescriptor file,int index,MediaFormat expected,boolean video,long duration,int rotation,
                     boolean verification)throws Exception{
            this.source=index;this.video=video;this.duration=duration;this.verification=verification;
            try{
                reader.setDataSource(file);
                MediaFormat read=reader.getTrackFormat(index);
                requireConfiguration(expected,read,video,rotation);
                long actual=plannedDuration(read);
                if(actual<=0||actual>MediaAppendRules.MAX_DURATION_US||Math.abs(actual-duration)>(verification?2_000:0))
                    throw unsupported();
                reader.selectTrack(index);
            }catch(Exception error){reader.release();throw error;}
        }
        boolean has(){return reader.getSampleTrackIndex()>=0;}
        long time(){return reader.getSampleTime();}
        void copy(ByteBuffer data,MediaCopyValidation.Timing timing,int slot,MessageDigest digest,
                  MediaMuxer muxer,int target)throws Exception{
            final long t=time();
            int flags=reader.getSampleFlags();
            boolean sync=(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0;
            if(reader.getSampleTrackIndex()!=source||t<=last||t>=duration||visits>=MediaAppendRules.MAX_PACKETS
                    ||(flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0
                    ||(visits==0&&(t>(verification?2_000:0)||video&&!sync))
                    ||(Build.VERSION.SDK_INT>=28&&reader.getSampleSize()>=LIMIT))throw unsupported();
            last=t;data.clear();int size=reader.readSampleData(data,0);
            if(size<=0||size>=LIMIT)throw unsupported();
            data.position(0);data.limit(size);
            if(video)MediaAppendRules.requireAccessUnit(data,size,sync);
            MediaAppendRules.digestPacket(digest,head,data,size,0,video&&sync);
            if(!verification){
                timing.record(slot,t);info.set(0,size,t,sync?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
                muxer.writeSampleData(target,data,info);
            }else timing.compare(slot,visits,t);
            visits++;reader.advance();
        }
        void requireComplete(MediaCopyValidation.Timing timing,int slot)throws IOException{
            if(visits==0||verification&&visits!=timing.counts[slot])throw unsupported();
        }
        @Override public void close(){reader.release();}
    }
    private static void requireConfiguration(MediaFormat expected,MediaFormat read,boolean video,int rotation)throws IOException{
        String mime=video?"video/avc":"audio/mp4a-latm";
        if(!mime.equals(expected.getString(MediaFormat.KEY_MIME))||!mime.equals(read.getString(MediaFormat.KEY_MIME)))
            throw unsupported();
        for(String key:video?new String[]{MediaFormat.KEY_WIDTH,MediaFormat.KEY_HEIGHT}
                :new String[]{MediaFormat.KEY_SAMPLE_RATE,MediaFormat.KEY_CHANNEL_COUNT})
            if(!expected.containsKey(key)||!read.containsKey(key)||expected.getInteger(key)!=read.getInteger(key))throw unsupported();
        for(String key:video?new String[]{"csd-0","csd-1"}:new String[]{"csd-0"}){
            ByteBuffer left=expected.getByteBuffer(key),right=read.getByteBuffer(key);
            if(left==null||right==null||left.remaining()==0||left.remaining()>262144||!left.equals(right))throw unsupported();
        }
        if(video&&((read.containsKey(MediaFormat.KEY_ROTATION)?read.getInteger(MediaFormat.KEY_ROTATION):0)!=rotation
                ||expected.containsKey("hdr-static-info")||expected.containsKey("csd-2")))throw unsupported();
    }
    private static void stop()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new IOException("Soundtrack export canceled.");
    }
    private static IOException unsupported(){
        return new IOException("Use a simple H.264 MP4/M4V and a single-track AAC M4A, both starting at zero. Edit lists, encryption and additional video tracks are not supported.");
    }
}
