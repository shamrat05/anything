package dev.fastsearch.android;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import java.io.IOException;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.file.Path;

/** Writes the downloaded audio and video into one MP4 without re-encoding. */
final class BrowserHlsMuxer {
    static final long MP4_AUTO_LIMIT=5_000_000_000L;
    private static final int MAX_SAMPLE_BYTES=16*1024*1024;

    private BrowserHlsMuxer(){}

    static boolean canAutoRemux(long transportBytes){
        return transportBytes>0&&transportBytes<MP4_AUTO_LIMIT;
    }

    static void combine(Path videoFile,Path audioFile,FileDescriptor output,long expectedDurationUs,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        combine(videoFile,audioFile,output,expectedDurationUs,false,gate);
    }

    static void combine(Path videoFile,Path audioFile,FileDescriptor output,long expectedDurationUs,boolean requireEmbeddedAudio,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        if(Build.VERSION.SDK_INT<29)throw new IOException("Media assembly requires Android 10 or newer.");
        combine(videoFile,audioFile,null,null,output,expectedDurationUs,requireEmbeddedAudio,gate);
    }

    static void repairPackedAudio(FileDescriptor file,Path output,BrowserDownloadProtocol.Gate gate)throws IOException{
        if(Build.VERSION.SDK_INT<29)throw new IOException("Media repair requires Android 10 or newer.");
        combine(null,null,file,output,null,0,false,gate);
    }

    static boolean hasPackedAudio(FileDescriptor file)throws IOException{
        if(Build.VERSION.SDK_INT<29)return false;
        try(Track audio=new Track(null,file,"audio/",false)){
            return audio.adts;
        }catch(RuntimeException invalid){throw new IOException("Could not inspect the audio track.",invalid);}
    }

    @androidx.annotation.RequiresApi(29)
    private static void combine(Path videoFile,Path audioFile,FileDescriptor input,Path output,FileDescriptor outputDescriptor,
            long expectedDurationUs,boolean requireEmbeddedAudio,BrowserDownloadProtocol.Gate gate)throws IOException{
        boolean includeAudio;
        // Read both tracks from a shared demuxer for a self-contained source. Two TS extractors
        // can each queue the other track until the system media extractor exhausts its memory.
        try(Track audio=new Track(audioFile==null?videoFile:audioFile,input,"audio/",audioFile!=null||input!=null||requireEmbeddedAudio);
                Track video=audioFile==null?new Track(audio.extractor,"video/",true)
                        :new Track(videoFile,input,"video/",true)){
            includeAudio=audio.format!=null;
            gate.check();
            int container=MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
            MediaMuxer mux=outputDescriptor==null?new MediaMuxer(output.toString(),container):new MediaMuxer(outputDescriptor,container);
            try{
                video.destination=mux.addTrack(video.format);
                if(includeAudio)audio.destination=mux.addTrack(audio.format);
                mux.start();
                ByteBuffer buffer=ByteBuffer.allocateDirect(256*1024);
                boolean shared=video.extractor==audio.extractor;
                long videoTime=shared?-1:video.sampleTime(),audioTime=shared?-1:audio.sampleTime();
                int current=shared?video.extractor.getSampleTrackIndex():-1;
                while(current>=0||videoTime>=0||audioTime>=0){
                    gate.check();
                    Track next;
                    long time;
                    if(shared){
                        next=current==video.index?video:audio;
                        if(current!=next.index)throw new IOException("Unexpected media track.");
                        time=next.sampleTime();
                    }else{
                        next=videoTime<0||audioTime>=0&&audioTime<=videoTime?audio:video;
                        time=next==audio?audioTime:videoTime;
                    }
                    long size=next.extractor.getSampleSize();
                    if(time<0||size<=0||size>MAX_SAMPLE_BYTES)throw new IOException("Unsupported media sample.");
                    if(size>buffer.capacity())
                        buffer=ByteBuffer.allocateDirect((int)Math.min(MAX_SAMPLE_BYTES,Math.max(size,2L*buffer.capacity())));
                    next.writeSample(mux,buffer,(int)size,time);
                    boolean more=next.extractor.advance();
                    if(shared)current=more?next.extractor.getSampleTrackIndex():-1;
                    else if(next==audio)audioTime=more?audio.sampleTime():-1;
                    else videoTime=more?video.sampleTime():-1;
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
            if(expectedDurationUs>0){
                // A failed platform extractor can report end-of-input after producing valid early samples.
                // Allow normal frame and segment rounding before rejecting a shortened publication.
                // Cap the tolerance below a typical segment so a long file cannot lose a full tail.
                long tolerance=Math.max(250_000L,Math.min(2_000_000L,expectedDurationUs/20));
                long minimum=expectedDurationUs-tolerance;
                if(video.durationUs()<minimum||includeAudio&&audio.durationUs()<minimum)
                    throw new IOException("The merged file ended before the approved playlist.");
            }
        }
    }

    @androidx.annotation.RequiresApi(29)
    private static final class Track implements AutoCloseable{
        final MediaExtractor extractor;
        private final boolean ownsExtractor;
        final int index;
        final MediaFormat format;
        final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        long start=-1;
        final boolean adts;
        final int sampleRate;
        int destination,samples;

        Track(Path path,FileDescriptor file,String prefix,boolean required)throws IOException{
            this(new MediaExtractor(),path,file,prefix,required,true);
        }

        Track(MediaExtractor extractor,String prefix,boolean required)throws IOException{
            this(extractor,null,null,prefix,required,false);
        }

        private Track(MediaExtractor extractor,Path path,FileDescriptor file,String prefix,boolean required,
                boolean ownsExtractor)throws IOException{
            this.extractor=extractor;
            this.ownsExtractor=ownsExtractor;
            try{
                if(ownsExtractor){
                    if(file!=null)extractor.setDataSource(file);
                    else extractor.setDataSource(path.toString());
                }
                index=findTrack(prefix);
                if(index<0){
                    if(required)throw new IOException("The downloaded file did not contain the expected "+prefix.replace("/","")+" track.");
                    format=null;adts=false;sampleRate=0;
                }else{
                    format=extractor.getTrackFormat(index);
                    extractor.selectTrack(index);
                    if(ownsExtractor&&sampleTime()<0)throw new IOException("The downloaded track is empty.");
                    sampleRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE,0);
                    adts="audio/mp4a-latm".equals(format.getString(MediaFormat.KEY_MIME))&&sampleRate>0&&hasAdtsSample();
                    if(adts)format.removeKey(MediaFormat.KEY_IS_ADTS);
                }
            }catch(IOException|RuntimeException invalid){
                if(ownsExtractor)extractor.release();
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

        long durationUs(){return format==null?0:format.getLong(MediaFormat.KEY_DURATION,0);}

        long sampleTime(){
            long time=format==null?-1:extractor.getSampleTime();
            if(start<0&&time>=0)start=time;
            return time<0?-1:Math.max(0,time-start);
        }

        void writeSample(MediaMuxer mux,ByteBuffer buffer,int expectedSize,long time)throws IOException{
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
        }

        @Override public void close(){if(ownsExtractor)extractor.release();}
    }
}
