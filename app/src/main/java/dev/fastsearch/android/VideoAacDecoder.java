package dev.fastsearch.android;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;

/** Bounded AAC-LC-to-PCM decode in a newly allocated app-private directory. */
final class VideoAacDecoder {
    private static final int PACKET_LIMIT=65536;
    private VideoAacDecoder(){}
    static File decode(FileDescriptor input,int track,MediaFormat format,File work)throws Exception{
        int rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        if(!VideoMixRules.config(format.getByteBuffer("csd-0"),rate,channels))throw unsupported();
        checkCanceled();
        File wav=File.createTempFile("mix-source-", ".wav", work);
        boolean keep=false;
        MediaExtractor reader=new MediaExtractor();
        MediaCodec decoder=null;
        try(RandomAccessFile out=new RandomAccessFile(wav,"rw")){
            reader.setDataSource(input);reader.selectTrack(track);
            decoder=MediaCodec.createDecoderByType(PcmAacEncoder.MIME);
            decoder.configure(format,null,null,0);decoder.start();
            out.seek(44);
            byte[] bytes=new byte[PACKET_LIMIT];
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            int frameBytes=channels*2;
            long fed=0,decoded=0,lastEncoded=-1,start=SystemClock.elapsedRealtime(),lastWork=start;
            long maxFrames=rate*VideoMixRules.MAX_US/1_000_000L+2L*VideoMixRules.PACKET_FRAMES;
            boolean inputDone=false,outputDone=false,layoutKnown=false;
            while(!outputDone){
                checkCanceled();
                long now=SystemClock.elapsedRealtime();
                if(now-start>90_000||now-lastWork>8_000)throw new IOException("Android’s AAC decoder stopped responding.");
                boolean progressed=false;
                if(!inputDone){
                    int slot=decoder.dequeueInputBuffer(0);
                    if(slot>=0){
                        if(reader.getSampleTrackIndex()<0){
                            decoder.queueInputBuffer(slot,0,0,VideoMixRules.time(fed,rate),MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone=true;
                        }else{
                            long pts=reader.getSampleTime();
                            if(reader.getSampleTrackIndex()!=track||pts<=lastEncoded||fed>=maxFrames
                                    ||(reader.getSampleFlags()&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0)throw unsupported();
                            VideoMixRules.requireTiming(pts,fed,rate);
                            lastEncoded=pts;
                            ByteBuffer compressed=decoder.getInputBuffer(slot);
                            if(compressed==null)throw unsupported();
                            compressed.clear();
                            if(android.os.Build.VERSION.SDK_INT>=28&&reader.getSampleSize()>Math.min(PACKET_LIMIT,compressed.remaining()))
                                throw unsupported();
                            int len=reader.readSampleData(compressed,0);
                            if(len<=0||len>Math.min(PACKET_LIMIT,compressed.capacity()))throw unsupported();
                            decoder.queueInputBuffer(slot,0,len,pts,0);
                            fed+=VideoMixRules.PACKET_FRAMES;
                            reader.advance();
                        }
                        progressed=true;
                    }
                }
                int result=decoder.dequeueOutputBuffer(info,10000);
                if(result==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    requirePcm(decoder.getOutputFormat(),rate,channels);
                    layoutKnown=true;progressed=true;
                }else if(result>=0){
                    boolean end=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    try{
                        if(info.size>0){
                            if(!layoutKnown||info.size%frameBytes!=0
                                    ||(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0)throw unsupported();
                            VideoMixRules.requireTiming(info.presentationTimeUs,decoded,rate);
                            ByteBuffer pcm=decoder.getOutputBuffer(result);
                            if(pcm==null||info.offset<0||info.offset>pcm.capacity()||info.size>pcm.capacity()-info.offset)
                                throw unsupported();
                            decoded+=info.size/frameBytes;
                            if(decoded>maxFrames)throw unsupported();
                            pcm.position(info.offset);pcm.limit(info.offset+info.size);
                            while(pcm.hasRemaining()){
                                checkCanceled();int count=Math.min(bytes.length,pcm.remaining());
                                pcm.get(bytes,0,count);out.write(bytes,0,count);
                            }
                        }
                    }finally{decoder.releaseOutputBuffer(result,false);}
                    outputDone=end;progressed=true;
                }
                if(progressed)lastWork=SystemClock.elapsedRealtime();
            }
            if(!inputDone||fed<VideoMixRules.PACKET_FRAMES||decoded!=fed)throw unsupported();
            long size=decoded*frameBytes;
            out.seek(0);PcmWavStage.header(out,new PcmWavStage.Layout(rate,channels,16,44,size),size);
            out.getFD().sync();
            PcmWavStage.Layout verified=PcmWavStage.inspect(wav);
            if(verified.frames()!=decoded||verified.rate!=rate||verified.channels!=channels||verified.bits!=16)
                throw unsupported();
            checkCanceled();keep=true;return wav;
        }finally{
            if(decoder!=null)try{decoder.release();}catch(RuntimeException ignored){}
            reader.release();
            if(!keep)Files.deleteIfExists(wav.toPath());
        }
    }
    private static void requirePcm(MediaFormat f,int rate,int channels)throws IOException{
        if(!"audio/raw".equals(f.getString(MediaFormat.KEY_MIME))||f.getInteger(MediaFormat.KEY_SAMPLE_RATE)!=rate
                ||f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)!=channels
                ||(f.containsKey(MediaFormat.KEY_PCM_ENCODING)&&f.getInteger(MediaFormat.KEY_PCM_ENCODING)!=AudioFormat.ENCODING_PCM_16BIT))
            throw unsupported();
    }
    private static void checkCanceled()throws InterruptedIOException{
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException("Audio mix canceled.");
    }
    private static IOException unsupported(){
        return new IOException("This device could not verify continuous AAC-LC audio as matching 16-bit PCM. No output was published.");
    }
}
