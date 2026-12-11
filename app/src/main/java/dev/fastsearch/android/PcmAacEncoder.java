package dev.fastsearch.android;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;

/** Explicit, lossy AAC-LC conversion; only the Android platform encoder is used. */
final class PcmAacEncoder {
    static final String MIME="audio/mp4a-latm";
    private static final long MAX_US=10L*60*1_000_000,WAIT_US=10_000;
    private static final int FRAMES_PER_FEED=1024;
    private PcmAacEncoder(){}

    static boolean supports(PcmWavStage.Layout pcm){
        return pcm!=null&&(pcm.rate==44100||pcm.rate==48000)
                &&(pcm.bits==8||pcm.bits==16)&&(pcm.channels==1||pcm.channels==2)
                &&pcm.frames()*1_000_000L/pcm.rate<=MAX_US
                &&pcm.frames()>=1024;
    }
    static File encode(File input,File folder)throws Exception{
        return encode(input,folder,Long.MAX_VALUE);
    }
    static File encode(File input,File folder,long outputLimitUs)throws Exception{
        PcmWavStage.Layout layout=PcmWavStage.inspect(input);
        if(!supports(layout))
            throw new IOException("AAC conversion needs 44.1 or 48 kHz mono/stereo PCM WAV, from one AAC frame to 10 minutes.");
        stop();
        File staged=File.createTempFile("pcm-aac-", ".m4a", folder);
        boolean keep=false;
        MediaCodec codec=null;
        MediaMuxer muxer=null;
        try(RandomAccessFile pcm=new RandomAccessFile(input,"r")){
            int rate=(int)layout.rate,channels=layout.channels;
            MediaFormat config=MediaFormat.createAudioFormat(MIME,rate,channels);
            config.setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            config.setInteger(MediaFormat.KEY_BIT_RATE,channels==1?96000:160000);
            config.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_16BIT);
            try{
                codec=MediaCodec.createEncoderByType(MIME);
                codec.configure(config,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
            }catch(RuntimeException|IOException failure){
                throw new IOException("This Android device could not start an AAC-LC encoder for these settings.",failure);
            }
            muxer=new MediaMuxer(staged.getPath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            pcm.seek(layout.offset);
            byte[] block=new byte[FRAMES_PER_FEED*layout.frameBytes];
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            MessageDigest wanted=MessageDigest.getInstance("SHA-256");
            ByteBuffer head=ByteBuffer.allocate(16);
            int muxTrack=-1,samples=0;
            boolean inputDone=false,outputDone=false;
            long fed=0,origin=Long.MIN_VALUE,last=-1,start=SystemClock.elapsedRealtime(),lastWork=start;
            long duration=time(layout.frames(),rate);
            while(!outputDone){
                stop();
                long now=SystemClock.elapsedRealtime();
                if(now-start>180_000||now-lastWork>8_000)throw new IOException("The Android audio converter stopped responding.");
                boolean progressed=false;
                if(!inputDone){
                    int index=codec.dequeueInputBuffer(0);
                    if(index>=0){
                        ByteBuffer slot=codec.getInputBuffer(index);
                        if(slot==null)throw bad();
                        slot.clear();
                        int frameCount=(int)Math.min(layout.frames()-fed,Math.min(FRAMES_PER_FEED,slot.remaining()/(2*channels)));
                        if(fed==layout.frames()){
                            codec.queueInputBuffer(index,0,0,duration,MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone=true;
                        }else{
                            if(frameCount<=0)throw bad();
                            int raw=frameCount*layout.frameBytes;
                            pcm.readFully(block,0,raw);
                            if(layout.bits==16)slot.put(block,0,raw);
                            else for(int i=0;i<raw;i++){slot.put((byte)0);slot.put((byte)((block[i]&255)-128));}
                            codec.queueInputBuffer(index,0,frameCount*channels*2,time(fed,rate),0);
                            fed+=frameCount;
                        }
                        progressed=true;
                    }
                }
                int out=codec.dequeueOutputBuffer(info,WAIT_US);
                if(out==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    if(muxTrack>=0)throw bad();
                    MediaFormat outFmt=codec.getOutputFormat();
                    requireAudio(outFmt,rate,channels);
                    muxTrack=muxer.addTrack(outFmt);muxer.start();progressed=true;
                }else if(out>=0){
                    boolean end=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    try{
                        if(info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0){
                            if(muxTrack<0)throw bad();
                            ByteBuffer slot=codec.getOutputBuffer(out);
                            if(slot==null||info.size>=65536||info.offset<0||info.offset>slot.capacity()
                                    ||info.size>slot.capacity()-info.offset)
                                throw bad();
                            long raw=info.presentationTimeUs;
                            if(raw< -150_000||raw>duration+150_000)throw bad();
                            if(origin==Long.MIN_VALUE)origin=raw;
                            long at=raw-origin;
                            if(at<=last)throw bad();
                            last=at;
                            if(VideoMixRules.fitsPacket(at,outputLimitUs,rate)){
                                if(++samples>33000)throw bad();
                                int flags=info.flags&MediaCodec.BUFFER_FLAG_KEY_FRAME;
                                info.set(info.offset,info.size,at,flags);
                                slot.position(info.offset);slot.limit(info.offset+info.size);
                                MediaAppendRules.digestPacket(wanted,head,slot.slice(),info.size,0,false);
                                muxer.writeSampleData(muxTrack,slot,info);
                            }
                        }
                    }finally{codec.releaseOutputBuffer(out,false);}
                    progressed=true;outputDone=end;
                }
                if(progressed)lastWork=SystemClock.elapsedRealtime();
            }
            if(!inputDone||samples==0||muxTrack<0)throw bad();
            muxer.stop();
            try(RandomAccessFile fd=new RandomAccessFile(staged,"rw")){fd.getFD().sync();}
            verify(staged,rate,channels,Math.min(duration,outputLimitUs),outputLimitUs,samples,wanted.digest());
            stop();
            keep=true;
            return staged;
        }finally{
            if(codec!=null)try{codec.release();}catch(RuntimeException ignored){}
            if(muxer!=null)try{muxer.release();}catch(RuntimeException ignored){}
            if(!keep)Files.deleteIfExists(staged.toPath());
        }
    }
    private static long time(long frame,int rate){return frame*1_000_000L/rate;}
    private static void verify(File file,int rate,int channels,long duration,long limit,int expected,byte[] digest)throws Exception{
        MessageDigest observed=MessageDigest.getInstance("SHA-256");
        ByteBuffer data=ByteBuffer.allocateDirect(65536),head=ByteBuffer.allocate(16);
        MediaExtractor reader=new MediaExtractor();
        try{
            reader.setDataSource(file.getPath());
            if(reader.getTrackCount()!=1)throw bad();
            MediaFormat media=reader.getTrackFormat(0);requireAudio(media,rate,channels);
            if(!media.containsKey(MediaFormat.KEY_DURATION)||media.getLong(MediaFormat.KEY_DURATION)>limit
                    ||Math.abs(media.getLong(MediaFormat.KEY_DURATION)-duration)>150_000)
                throw bad();
            reader.selectTrack(0);
            long last=-1;int count=0;
            while(reader.getSampleTrackIndex()>=0){
                stop();
                long time=reader.getSampleTime();
                if(time<=last||count==0&&time>2000||++count>expected
                        ||(reader.getSampleFlags()&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0)
                    throw bad();
                data.clear();int size=reader.readSampleData(data,0);
                if(size<=0||size>=65536)throw bad();
                MediaAppendRules.digestPacket(observed,head,data,size,0,false);
                last=time;
                if(!reader.advance())break;
            }
            if(count!=expected||!MessageDigest.isEqual(digest,observed.digest()))throw bad();
        }finally{reader.release();}
    }
    private static void requireAudio(MediaFormat f,int rate,int channels)throws IOException{
        if(!MIME.equals(f.getString(MediaFormat.KEY_MIME))
                ||!f.containsKey(MediaFormat.KEY_SAMPLE_RATE)||f.getInteger(MediaFormat.KEY_SAMPLE_RATE)!=rate
                ||!f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)||f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)!=channels
                ||f.getByteBuffer("csd-0")==null)throw bad();
    }
    private static IOException bad(){return new IOException("The AAC result couldn’t be verified. No output was saved.");}
    private static void stop()throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Conversion canceled.");
    }
}
