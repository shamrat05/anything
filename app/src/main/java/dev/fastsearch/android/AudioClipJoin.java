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
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Copies a continuous AAC-LC timeline into a single new M4A without encoding. */
final class AudioClipJoin {
    private static final String MIME="audio/mp4a-latm";
    private static final int PACKET_LIMIT=32*1024; // Well above an AAC-LC access unit for the supported layouts.
    private AudioClipJoin(){}

    static final class Plan {
        final MediaLosslessTrim.Source first,second;
        private final Format format;
        private final int left,right;
        private final byte[] digest;
        private Plan(MediaLosslessTrim.Source first,MediaLosslessTrim.Source second,
                     Format format,int left,int right,byte[] digest){
            this.first=first;this.second=second;this.format=format;this.left=left;this.right=right;this.digest=digest;
        }
        long duration(){return AudioJoinRules.time(left+right,format.rate);}
    }
    private static final class Format {
        final int rate,channels;
        private Format(int rate,int channels){this.rate=rate;this.channels=channels;}
        static Format read(MediaFormat f)throws IOException{
            if(!MIME.equals(f.getString(MediaFormat.KEY_MIME))||!f.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ||!f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)||!f.containsKey(MediaFormat.KEY_DURATION)
                    ||f.containsKey("csd-1")||f.containsKey("csd-2")
                    ||nonzero(f,"encoder-delay")||nonzero(f,"encoder-padding"))throw incompatible();
            int rate=f.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            if(!VideoMixRules.config(f.getByteBuffer("csd-0"),rate,channels))throw incompatible();
            return new Format(rate,channels);
        }
        private static boolean nonzero(MediaFormat f,String key){return f.containsKey(key)&&f.getInteger(key)!=0;}
        boolean matches(Format f){return rate==f.rate&&channels==f.channels;}
    }

    static boolean supports(String path){
        return MediaLosslessTrim.supportsPath(path)&&path.toLowerCase(Locale.ROOT).endsWith(".m4a");
    }
    static List<String> siblings(String first)throws IOException{
        if(!supports(first))throw incompatible();
        return MediaClipAppend.siblings(first,AudioClipJoin::supports);
    }
    static Plan prepare(String first,String expected,String second)throws Exception{
        if(!supports(first)||!supports(second)||first.equals(second)
                ||!Objects.equals(new File(first).getParent(),new File(second).getParent()))throw incompatible();
        MediaLosslessTrim.Source a=MediaLosslessTrim.inspect(first,expected),b=MediaLosslessTrim.inspect(second,null);
        if(a.identity.equals(b.identity)||a.video||b.video||a.tracks.size()!=1||b.tracks.size()!=1)throw incompatible();
        Format format=Format.read(a.tracks.get(0));
        if(!format.matches(Format.read(b.tracks.get(0))))throw incompatible();
        ByteBuffer packet=ByteBuffer.allocateDirect(PACKET_LIMIT);
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        AudioJoinControl control=new AudioJoinControl();
        try(ParcelFileDescriptor one=SafeFileAccess.openLocal(first);ParcelFileDescriptor two=SafeFileAccess.openLocal(second)){
            MediaClipAppend.requireIdentity(one.getFileDescriptor(),a);MediaClipAppend.requireIdentity(two.getFileDescriptor(),b);
            int left=walk(one.getFileDescriptor(),format,0,packet,digest,null,0,control);
            int right=walk(two.getFileDescriptor(),format,left,packet,digest,null,0,control);
            MediaClipAppend.requireIdentity(one.getFileDescriptor(),a);MediaClipAppend.requireIdentity(two.getFileDescriptor(),b);
            return new Plan(a,b,format,left,right,digest.digest());
        }
    }

    static void write(Plan plan,FileDescriptor one,FileDescriptor two,FileDescriptor output,AudioJoinControl control)throws Exception{
        ByteBuffer packet=ByteBuffer.allocateDirect(PACKET_LIMIT);
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        control.check();
        MediaMuxer muxer=new MediaMuxer(output,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try{
            MediaFormat audio=MediaFormat.createAudioFormat(MIME,plan.format.rate,plan.format.channels);
            audio.setByteBuffer("csd-0",plan.first.tracks.get(0).getByteBuffer("csd-0").duplicate());
            int track=muxer.addTrack(audio);muxer.start();
            int left=walk(one,plan.format,0,packet,digest,muxer,track,control);
            int right=walk(two,plan.format,left,packet,digest,muxer,track,control);
            if(left!=plan.left||right!=plan.right||!MessageDigest.isEqual(plan.digest,digest.digest()))throw unverified();
            control.check();
            MediaCodec.BufferInfo end=new MediaCodec.BufferInfo();
            end.set(0,0,plan.duration(),MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            packet.clear();muxer.writeSampleData(track,packet,end);
            muxer.stop();
        }finally{try{muxer.release();}catch(RuntimeException ignored){}}
        MediaClipAppend.requireIdentity(one,plan.first);MediaClipAppend.requireIdentity(two,plan.second);
        control.check();
        Os.fsync(output);
        int saved=walk(output,plan.format,0,packet,digest,null,0,control);
        if(saved!=plan.left+plan.right||!MessageDigest.isEqual(plan.digest,digest.digest()))throw unverified();
    }

    private static int walk(FileDescriptor input,Format expected,int offset,ByteBuffer packet,MessageDigest digest,
                            MediaMuxer muxer,int target,AudioJoinControl control)throws Exception{
        MediaCopyValidation.requireSingleAacDescription(input,Os.fstat(input).st_size);
        MediaExtractor reader=new MediaExtractor();
        try{
            reader.setDataSource(input);
            if(reader.getTrackCount()!=1)throw incompatible();
            MediaFormat actual=reader.getTrackFormat(0);
            if(!expected.matches(Format.read(actual)))throw incompatible();
            reader.selectTrack(0);
            ByteBuffer header=ByteBuffer.allocate(16);
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            int count=0;
            while(reader.getSampleTrackIndex()>=0){
                control.check();AudioJoinRules.requireCount(offset+count+1);
                AudioJoinRules.requireTime(reader.getSampleTime(),count,expected.rate);
                int flags=reader.getSampleFlags();
                if(reader.getSampleTrackIndex()!=0||(flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0
                        ||(Build.VERSION.SDK_INT>=28&&reader.getSampleSize()>=PACKET_LIMIT))throw incompatible();
                packet.clear();int size=reader.readSampleData(packet,0);
                if(size<=0||size>=PACKET_LIMIT)throw incompatible();
                packet.position(0);packet.limit(size);
                long pts=AudioJoinRules.time(offset+count,expected.rate);
                MediaAppendRules.digestPacket(digest,header,packet,size,pts,false);
                if(muxer!=null){
                    info.set(0,size,pts,MediaCodec.BUFFER_FLAG_KEY_FRAME);
                    muxer.writeSampleData(target,packet,info);
                }
                count++;
                if(!reader.advance())break;
            }
            AudioJoinRules.requireCount(count);
            AudioJoinRules.requireTime(actual.getLong(MediaFormat.KEY_DURATION),count,expected.rate);
            return count;
        }finally{reader.release();}
    }
    static IOException incompatible(){
        return new AudioJoinRules.Failure(AudioJoinRules.Reason.MISMATCH);
    }
    private static IOException unverified(){
        return new AudioJoinRules.Failure(AudioJoinRules.Reason.UNVERIFIED);
    }
}
