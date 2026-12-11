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
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** H.264 MP4, video only: preserve both encoded streams and their exact frame counts. */
final class MediaClipAppend {
    private static final int PACKET_LIMIT=16<<20;
    private static final String[] CONFIG={
            MediaFormat.KEY_WIDTH,MediaFormat.KEY_HEIGHT,MediaFormat.KEY_PROFILE,MediaFormat.KEY_LEVEL,
            MediaFormat.KEY_COLOR_STANDARD,MediaFormat.KEY_COLOR_RANGE,MediaFormat.KEY_COLOR_TRANSFER,
            MediaFormat.KEY_FRAME_RATE,"sar-width","sar-height","crop-left","crop-right","crop-top","crop-bottom"};
    private MediaClipAppend(){}

    static final class Plan {
        final MediaLosslessTrim.Source first,second;
        final MediaAppendRules.Shape left,right;
        final byte[] encodedDigest;
        Plan(MediaLosslessTrim.Source first,MediaLosslessTrim.Source second,
             MediaAppendRules.Shape left,MediaAppendRules.Shape right,byte[] digest){
            this.first=first;this.second=second;this.left=left;this.right=right;this.encodedDigest=digest;
        }
        long duration(){return left.duration+right.duration;}
    }
    static boolean supports(String path){
        if(!MediaLosslessTrim.supportsPath(path))return false;
        String lower=path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".mp4")||lower.endsWith(".m4v");
    }
    static List<String> siblings(String first)throws IOException{
        if(!supports(first))throw MediaAppendRules.incompatible();
        return siblings(first,MediaClipAppend::supports);
    }
    static List<String> siblings(String first,java.util.function.Predicate<String> eligible)throws IOException{
        File parent=new File(first).getParentFile();
        if(parent==null||!parent.getPath().equals(parent.getCanonicalPath()))
            throw new IOException("The original isn't in a directly accessible folder.");
        List<String> clips=new ArrayList<>();int inspected=0;
        try(DirectoryStream<Path> paths=Files.newDirectoryStream(parent.toPath())){
            for(Path path:paths){
                if(++inspected>2048)throw new IOException("This folder has too many entries. Place both clips in a smaller folder.");
                stop();
                File file=path.toFile();String name=file.getName(),value=file.getPath();
                if(!name.startsWith(".")&&!first.equals(value)&&eligible.test(value)
                        &&Files.isRegularFile(path,java.nio.file.LinkOption.NOFOLLOW_LINKS)){
                    if(clips.size()==64)throw new IOException("This folder has more than 64 candidate clips. Use a smaller folder.");
                    clips.add(value);
                }
            }
        }
        clips.sort(Comparator.comparing(value->new File(value).getName().toLowerCase(Locale.ROOT)));
        return clips;
    }
    static Plan prepare(String first,String expected,String second)throws Exception{
        if(!supports(first)||!supports(second)||first.equals(second)
                ||!java.util.Objects.equals(new File(first).getParent(),new File(second).getParent()))
            throw MediaAppendRules.incompatible();
        MediaLosslessTrim.Source a=MediaLosslessTrim.inspect(first,expected),b=MediaLosslessTrim.inspect(second,null);
        if(a.identity.equals(b.identity)||!a.video||!b.video||a.tracks.size()!=1||b.tracks.size()!=1
                ||a.rotation!=b.rotation||!matches(a.tracks.get(0),b.tracks.get(0)))throw MediaAppendRules.incompatible();
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        ByteBuffer sample=ByteBuffer.allocateDirect(PACKET_LIMIT),head=ByteBuffer.allocate(16);
        try(ParcelFileDescriptor one=SafeFileAccess.openLocal(first);ParcelFileDescriptor two=SafeFileAccess.openLocal(second)){
            requireIdentity(one.getFileDescriptor(),a);requireIdentity(two.getFileDescriptor(),b);
            MediaAppendRules.Shape left=walk(one.getFileDescriptor(),a.tracks.get(0),a.duration,0,sample,head,digest,null,0,a.rotation);
            MediaAppendRules.Shape right=walk(two.getFileDescriptor(),a.tracks.get(0),b.duration,left.duration,sample,head,digest,null,0,b.rotation);
            MediaAppendRules.requirePair(left,right);
            requireIdentity(one.getFileDescriptor(),a);requireIdentity(two.getFileDescriptor(),b);
            return new Plan(a,b,left,right,digest.digest());
        }
    }

    static void write(Plan plan,FileDescriptor first,FileDescriptor second,FileDescriptor output)throws Exception{
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        ByteBuffer sample=ByteBuffer.allocateDirect(PACKET_LIMIT),head=ByteBuffer.allocate(16);
        MediaFormat format=plan.first.tracks.get(0);
        requireIdentity(first,plan.first);requireIdentity(second,plan.second);
        MediaMuxer muxer=new MediaMuxer(output,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try{
            int track=muxer.addTrack(format);muxer.setOrientationHint(plan.first.rotation);muxer.start();
            MediaAppendRules.Shape left=walk(first,format,plan.left.duration,0,sample,head,digest,muxer,track,plan.first.rotation);
            MediaAppendRules.Shape right=walk(second,format,plan.right.duration,plan.left.duration,sample,head,digest,muxer,track,plan.second.rotation);
            if(!left.same(plan.left)||!right.same(plan.right))throw MediaAppendRules.incompatible();
            MediaAppendRules.requireSameDigest(plan.encodedDigest,digest.digest());
            MediaCodec.BufferInfo eos=new MediaCodec.BufferInfo();
            eos.set(0,0,plan.duration(),MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            sample.clear();muxer.writeSampleData(track,sample,eos);
            muxer.stop();
        }finally{try{muxer.release();}catch(RuntimeException ignored){}}
        requireIdentity(first,plan.first);requireIdentity(second,plan.second);
        Os.fsync(output);
        MediaCopyValidation.requirePlainMp4(output,Os.fstat(output).st_size);
        MediaAppendRules.Shape saved=walk(output,format,plan.duration(),0,sample,head,digest,null,0,plan.first.rotation);
        if(saved.period!=plan.left.period||saved.count!=plan.left.count+plan.right.count)
            throw new IOException("The joined video timing could not be verified. No copy was published.");
        MediaAppendRules.requireSameDigest(plan.encodedDigest,digest.digest());
    }
    private static MediaAppendRules.Shape walk(FileDescriptor fd,MediaFormat expected,long duration,long offset,
                                               ByteBuffer sample,ByteBuffer head,MessageDigest digest,
                                               MediaMuxer muxer,int out,int rotation)throws Exception{
        MediaExtractor reader=new MediaExtractor();
        MediaAppendRules.Clock clock=new MediaAppendRules.Clock();
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        try{
            MediaCopyValidation.requireSingleAvcDescription(fd,Os.fstat(fd).st_size);
            reader.setDataSource(fd);
            if(reader.getTrackCount()!=1)throw MediaAppendRules.incompatible();
            MediaFormat format=reader.getTrackFormat(0);
            int rotated=format.containsKey(MediaFormat.KEY_ROTATION)?format.getInteger(MediaFormat.KEY_ROTATION):0;
            if(!matches(expected,format)||rotated!=rotation||!format.containsKey(MediaFormat.KEY_DURATION)
                    ||format.getLong(MediaFormat.KEY_DURATION)!=duration)throw MediaAppendRules.incompatible();
            reader.selectTrack(0);
            while(reader.getSampleTrackIndex()>=0){
                stop();
                long pts=reader.getSampleTime();
                int flags=reader.getSampleFlags();
                boolean sync=(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0;
                if((flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0
                        ||(Build.VERSION.SDK_INT>=28&&reader.getSampleSize()>=PACKET_LIMIT))throw MediaAppendRules.incompatible();
                clock.packet(pts,sync);
                sample.clear();int size=reader.readSampleData(sample,0);
                if(size<=0||size>=PACKET_LIMIT)throw MediaAppendRules.incompatible();
                sample.position(0);sample.limit(size);
                MediaAppendRules.requireAccessUnit(sample,size,sync);
                MediaAppendRules.digestPacket(digest,head,sample,size,offset+pts,sync);
                if(muxer!=null){
                    info.set(0,size,offset+pts,sync?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
                    muxer.writeSampleData(out,sample,info);
                }
                if(!reader.advance())break;
            }
            return clock.finish(duration);
        }finally{reader.release();}
    }
    private static boolean matches(MediaFormat one,MediaFormat two){
        if(!"video/avc".equals(one.getString(MediaFormat.KEY_MIME))||!"video/avc".equals(two.getString(MediaFormat.KEY_MIME))
                ||!one.containsKey(MediaFormat.KEY_WIDTH)||!one.containsKey(MediaFormat.KEY_HEIGHT))return false;
        for(String key:CONFIG){
            boolean has=one.containsKey(key);
            if(has!=two.containsKey(key)||has&&one.getInteger(key)!=two.getInteger(key))return false;
        }
        for(String key:new String[]{"csd-0","csd-1"}){
            ByteBuffer a=one.getByteBuffer(key),b=two.getByteBuffer(key);
            if(a==null||b==null||a.remaining()==0||a.remaining()>262144||!a.duplicate().equals(b.duplicate()))return false;
        }
        // H.264 HDR metadata is not guaranteed to survive this muxer's supported keys.
        return !one.containsKey("hdr-static-info")&&!two.containsKey("hdr-static-info")
                &&!one.containsKey("csd-2")&&!two.containsKey("csd-2")
                &&one.getInteger(MediaFormat.KEY_WIDTH)>0&&one.getInteger(MediaFormat.KEY_HEIGHT)>0;
    }
    static void requireIdentity(FileDescriptor file,MediaLosslessTrim.Source source)throws Exception{
        if(!source.identity.equals(RootFileProvider.identity(Os.fstat(file))))
            throw new IOException("One of the original clips changed. Reopen it before joining.");
    }
    private static void stop()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new IOException("Video export canceled.");
    }
}
