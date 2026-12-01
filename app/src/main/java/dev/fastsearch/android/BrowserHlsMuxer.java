package dev.fastsearch.android;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.IOException;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/** Writes the downloaded audio and video into one MP4 without re-encoding. */
@android.annotation.TargetApi(29)
final class BrowserHlsMuxer {
    static final long MP4_AUTO_LIMIT=5_000_000_000L;
    private static final int MAX_SAMPLE_BYTES=16*1024*1024;

    private BrowserHlsMuxer(){}

    static void combine(Path videoFile,Path audioFile,FileDescriptor output,BrowserDownloadProtocol.Gate gate)throws IOException{
        combine(videoFile,audioFile,null,null,output,gate);
    }

    static void repairPackedAudio(FileDescriptor file,Path output,BrowserDownloadProtocol.Gate gate)throws IOException{
        combine(null,null,file,output,null,gate);
    }

    static boolean hasPackedAudio(FileDescriptor file)throws IOException{
        try(Track audio=new Track(null,file,"audio/",false)){
            return audio.adts;
        }catch(RuntimeException invalid){throw new IOException("Could not inspect the audio track.",invalid);}
    }

    private static void combine(Path videoFile,Path audioFile,FileDescriptor input,Path output,FileDescriptor outputDescriptor,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        boolean includeAudio;
        try(Track video=new Track(videoFile,input,"video/",true);
                Track audio=new Track(audioFile==null?videoFile:audioFile,input,"audio/",audioFile!=null||input!=null)){
            includeAudio=audio.format!=null;
            gate.check();
            int container=MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
            MediaMuxer mux=outputDescriptor==null?new MediaMuxer(output.toString(),container):new MediaMuxer(outputDescriptor,container);
            try{
                video.destination=mux.addTrack(video.format);
                if(includeAudio)audio.destination=mux.addTrack(audio.format);
                mux.start();
                ByteBuffer buffer=ByteBuffer.allocateDirect(256*1024);
                long videoTime=video.sampleTime(),audioTime=audio.sampleTime();
                while(videoTime>=0||audioTime>=0){
                    gate.check();
                    Track next=videoTime<0||audioTime>=0&&audioTime<=videoTime?audio:video;
                    long size=next.extractor.getSampleSize();
                    if(size<=0||size>MAX_SAMPLE_BYTES)throw new IOException("Unsupported media sample size.");
                    if(size>buffer.capacity())
                        buffer=ByteBuffer.allocateDirect((int)Math.min(MAX_SAMPLE_BYTES,Math.max(size,2L*buffer.capacity())));
                    if(next==audio)audioTime=audio.writeSample(mux,buffer,(int)size,audioTime);
                    else videoTime=video.writeSample(mux,buffer,(int)size,videoTime);
                }
                if(video.samples==0||includeAudio&&audio.samples==0)throw new IOException("A media track is empty.");
                gate.check();
                mux.stop();
            }finally{mux.release();}
        }catch(RuntimeException invalid){throw new IOException("Could not combine the video and audio.",invalid);}
        try(Track video=new Track(output,outputDescriptor,"video/",true);
                Track audio=new Track(output,outputDescriptor,"audio/",includeAudio)){
            if(video.extractor.getSampleSize()<=0||includeAudio&&(audio.extractor.getSampleSize()<=0||audio.adts))
                throw new IOException("The merged file did not contain readable video and audio.");
        }
    }

    private static final class Track implements AutoCloseable{
        final MediaExtractor extractor=new MediaExtractor();
        final MediaFormat format;
        final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        final long start;
        final boolean adts;
        final int sampleRate;
        int destination,samples;

        Track(Path path,FileDescriptor file,String prefix,boolean required)throws IOException{
            try{
                if(file!=null)extractor.setDataSource(file);
                else extractor.setDataSource(path.toString());
                int track=findTrack(prefix);
                if(track<0){
                    if(required)throw new IOException("The downloaded file did not contain the expected "+prefix.replace("/","")+" track.");
                    format=null;start=-1;adts=false;sampleRate=0;
                }else{
                    format=extractor.getTrackFormat(track);
                    extractor.selectTrack(track);
                    start=extractor.getSampleTime();
                    if(start<0)throw new IOException("The downloaded track is empty.");
                    sampleRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE,0);
                    adts="audio/mp4a-latm".equals(format.getString(MediaFormat.KEY_MIME))&&sampleRate>0&&hasAdtsSample();
                    if(adts)format.removeKey(MediaFormat.KEY_IS_ADTS);
                }
            }catch(IOException|RuntimeException invalid){
                extractor.release();
                throw invalid;
            }
        }
        private boolean hasAdtsSample()throws IOException{
            long size=extractor.getSampleSize();
            if(size<7||size>MAX_SAMPLE_BYTES)return false;
            ByteBuffer first=ByteBuffer.allocateDirect((int)size);
            return extractor.readSampleData(first,0)==size&&AacAdts.isPacked(first,(int)size,sampleRate);
        }

        private int findTrack(String prefix){
            for(int i=0;i<extractor.getTrackCount();i++){
                String mime=extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if(mime!=null&&mime.startsWith(prefix))return i;
            }
            return -1;
        }

        long sampleTime(){
            long time=format==null?-1:extractor.getSampleTime();
            return time<0?-1:Math.max(0,time-start);
        }

        long writeSample(MediaMuxer mux,ByteBuffer buffer,int expectedSize,long time)throws IOException{
            buffer.clear();
            int size=extractor.readSampleData(buffer,0);
            int flags=extractor.getSampleFlags();
            if(size<=0||size!=expectedSize||(flags&~MediaExtractor.SAMPLE_FLAG_SYNC)!=0)
                throw new IOException("Unsupported media sample.");
            int muxFlags=(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0?MediaCodec.BUFFER_FLAG_KEY_FRAME:0;
            if(adts){
                for(int offset=0,frame=0;offset<size;frame++){
                    int header=AacAdts.headerSize(buffer,offset,size,sampleRate);
                    int frameSize=AacAdts.frameSize(buffer,offset);
                    info.set(offset+header,frameSize-header,time+frame*1_024_000_000L/sampleRate,muxFlags);
                    mux.writeSampleData(destination,buffer,info);
                    samples++;
                    offset+=frameSize;
                }
            }else{
                info.set(0,size,time,muxFlags);
                mux.writeSampleData(destination,buffer,info);
                samples++;
            }
            return extractor.advance()?sampleTime():-1;
        }

        @Override public void close(){extractor.release();}
    }
}
