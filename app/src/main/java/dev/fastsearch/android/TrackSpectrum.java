package dev.fastsearch.android;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.concurrent.atomic.AtomicBoolean;

/** Sample the playing file on a separate worker, never the microphone or system audio. */
final class TrackSpectrum implements AutoCloseable {
    static final int BANDS=22,WINDOW=1024;
    private static final double[] HANN=new double[WINDOW];
    static{for(int i=0;i<WINDOW;i++)HANN[i]=.5-.5*Math.cos(2*Math.PI*i/(WINDOW-1));}
    static final class Sample{
        final long ms;
        final float[] bands;
        Sample(long ms,float[] bands){this.ms=ms;this.bands=bands;}
    }
    private final Sample[] samples=new Sample[24];
    private final double[] fftReal=new double[WINDOW],fftImag=new double[WINDOW];
    private int cursor;
    private Thread worker;
    private final AtomicBoolean closed=new AtomicBoolean();
    volatile long playhead=0;

    void start(FileDescriptor fd){
        try{
            ParcelFileDescriptor source=ParcelFileDescriptor.dup(fd);
            worker=new Thread(()->decode(source),"track-frequency");
            worker.setPriority(Thread.MIN_PRIORITY);worker.start();
        }catch(IOException ignored){}
    }
    synchronized Sample near(long at){
        Sample best=null; long gap=220;
        for(Sample sample:samples)if(sample!=null){
            long distance=Math.abs(at-sample.ms);
            if(distance<gap){best=sample;gap=distance;}
        }
        return best;
    }
    private synchronized void store(long ms,float[] spectrum){samples[cursor++%samples.length]=new Sample(ms,spectrum);}
    private synchronized void reset(){java.util.Arrays.fill(samples,null);cursor=0;}

    private void decode(ParcelFileDescriptor src){
        try(ParcelFileDescriptor source=src){
            try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(
                    ParcelFileDescriptor.dup(source.getFileDescriptor()))){
                if(wav(input.getChannel()))return;
            }
            compressed(source.getFileDescriptor());
        }catch(InterruptedException cancelled){Thread.currentThread().interrupt();}
        catch(IOException|RuntimeException unsupported){android.util.Log.d("AnythingTrackSpectrum",unsupported.getClass().getSimpleName());}
    }
    /** Positional reads of integer PCM need no codec and never disturb the player's file position. */
    private boolean wav(FileChannel file)throws IOException,InterruptedException{
        ByteBuffer header=ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        header.limit(12);
        if(file.read(header,0)!=12||header.getInt(0)!=0x46464952||header.getInt(8)!=0x45564157)return false;
        long length=file.size(),start=0,bytes=0;
        int rate=0,channels=0,stride=0;
        for(long pos=12,count=0;pos+8<=length&&count++<64;){
            header.clear();header.limit(8);if(file.read(header,pos)!=8)return false;
            int key=header.getInt(0);long size=Integer.toUnsignedLong(header.getInt(4));long body=pos+8;
            if(size>length-body)return false;
            if(key==0x20746d66&&size>=16){
                header.clear();if(file.read(header,body)!=16)return false;
                if(header.getShort(0)!=1||header.getShort(14)!=16)return false;
                channels=header.getShort(2);rate=header.getInt(4);stride=header.getShort(12);
            }else if(key==0x61746164){start=body;bytes=size;break;}
            pos=body+size+(size&1);
        }
        if(start==0||rate<4000||rate>384000||channels<1||channels>12||stride!=channels*2)return false;
        ByteBuffer pcm=ByteBuffer.allocate(WINDOW*stride).order(ByteOrder.LITTLE_ENDIAN);
        final float[] mono=new float[WINDOW];
        long last=-1;
        while(!closed.get()){
            long want=Math.max(playhead,0);
            if(last<0||Math.abs(want-last)>=62){
                long frame=Math.min(Math.max(0,bytes/stride-WINDOW),want*rate/1000);
                pcm.clear();int got=file.read(pcm,start+frame*stride);
                if(got>=stride){
                    pcm.flip();java.util.Arrays.fill(mono,0);
                    for(int i=0;i<WINDOW&&pcm.remaining()>=stride;i++){
                        int peak=0;
                        for(int j=0;j<channels;j++){int value=pcm.getShort();if(Math.abs(value)>Math.abs(peak))peak=value;}
                        mono[i]=peak/32768f;
                    }
                    store(want,bands(mono,rate,fftReal,fftImag));
                }
                last=want;
            }
            Thread.sleep(35);
        }
        return true;
    }
    private void compressed(FileDescriptor fd)throws IOException,InterruptedException{
        MediaExtractor source=new MediaExtractor();
        MediaCodec codec=null;
        try{
            source.setDataSource(fd);
            MediaFormat format=null;String mime=null;
            for(int i=0;i<source.getTrackCount();i++){
                MediaFormat item=source.getTrackFormat(i);String type=item.getString(MediaFormat.KEY_MIME);
                if(type!=null&&type.startsWith("audio/")){format=item;mime=type;source.selectTrack(i);break;}
            }
            if(format==null||"audio/raw".equals(mime))return;
            int rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE),channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            codec=MediaCodec.createDecoderByType(mime);codec.configure(format,null,null,0);codec.start();
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            final float[] wave=new float[WINDOW];
            int count=0;
            long sampleTime=-1,lastStored=-1000,lastWanted=-1,endTime=-1;
            boolean sentEnd=false,ended=false;
            while(!closed.get()){
                long want=playhead;
                if(lastWanted<0||Math.abs(want-lastWanted)>900){
                    source.seekTo(Math.max(0,want)*1000,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                    codec.flush();reset();count=0;
                    lastStored=want-1000;endTime=-1;sentEnd=ended=false;
                }
                lastWanted=want;
                if(ended||endTime>want+600){Thread.sleep(35);continue;}
                if(!sentEnd){
                    int index=codec.dequeueInputBuffer(6000);
                    if(index>=0){
                        ByteBuffer in=codec.getInputBuffer(index);
                        if(in==null)throw new IOException("Audio input unavailable");
                        in.clear();long micros=source.getSampleTime();int n=micros<0?-1:source.readSampleData(in,0);
                        if(n<0){codec.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM);sentEnd=true;}
                        else{codec.queueInputBuffer(index,0,n,micros,0);source.advance();}
                    }
                }
                int index=codec.dequeueOutputBuffer(info,6000);
                if(index==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    MediaFormat decoded=codec.getOutputFormat();rate=decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels=decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    if(decoded.containsKey(MediaFormat.KEY_PCM_ENCODING)&&decoded.getInteger(MediaFormat.KEY_PCM_ENCODING)!=AudioFormat.ENCODING_PCM_16BIT)return;
                }else if(index>=0){
                    ByteBuffer pcm=codec.getOutputBuffer(index);
                    if(pcm!=null&&info.size>0&&channels>0&&channels<=12&&rate>0){
                        pcm.order(ByteOrder.LITTLE_ENDIAN);pcm.position(info.offset);pcm.limit(info.offset+info.size);
                        long now=info.presentationTimeUs/1000;
                        for(int k=0;pcm.remaining()>=channels*2;k++){
                            int peak=0;
                            for(int j=0;j<channels;j++){int v=pcm.getShort();if(Math.abs(v)>Math.abs(peak))peak=v;}
                            long at=now+k*1000L/rate;
                            if(at<want-140||count==0&&at-lastStored<65)continue;
                            if(count==0)sampleTime=at;
                            wave[count++]=peak/32768f;
                            if(count==WINDOW){store(sampleTime,bands(wave,rate,fftReal,fftImag));lastStored=sampleTime;count=0;}
                        }
                        endTime=now;
                    }
                    ended=(info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0;
                    codec.releaseOutputBuffer(index,false);
                }
            }
        }finally{if(codec!=null)codec.release();source.release();}
    }
    static float[] bands(float[] signal,int rate){
        return bands(signal,rate,new double[WINDOW],new double[WINDOW]);
    }
    private static float[] bands(float[] signal,int rate,double[] real,double[] imag){
        float[] values=new float[BANDS];
        if(rate<=0||signal.length<WINDOW)return values;
        int bits=Integer.numberOfTrailingZeros(WINDOW);
        java.util.Arrays.fill(imag,0);
        for(int i=0;i<WINDOW;i++)real[Integer.reverse(i)>>>(32-bits)]=signal[i]*HANN[i];
        for(int span=2;span<=WINDOW;span*=2){
            double angle=-2*Math.PI/span,stepRe=Math.cos(angle),stepIm=Math.sin(angle);
            int half=span/2;
            for(int start=0;start<WINDOW;start+=span){
                double phaseRe=1,phaseIm=0;
                for(int k=0;k<half;k++){
                    int a=start+k,b=a+half;
                    double re=phaseRe*real[b]-phaseIm*imag[b],im=phaseRe*imag[b]+phaseIm*real[b];
                    real[b]=real[a]-re;imag[b]=imag[a]-im;real[a]+=re;imag[a]+=im;
                    double next=phaseRe*stepRe-phaseIm*stepIm;
                    phaseIm=phaseRe*stepIm+phaseIm*stepRe;phaseRe=next;
                }
            }
        }
        double hzPerBin=rate/(double)WINDOW;
        double ratio=Math.pow(180,1d/(BANDS-1));
        int last=WINDOW/2-1;
        for(int i=0;i<BANDS;i++){
            double center=55*Math.pow(ratio,i),lo=center/Math.sqrt(ratio);
            double hi=i==BANDS-1?Math.min(20_000,rate*.5):center*Math.sqrt(ratio);
            if(lo>=rate*.5)break;
            int left=Math.max(1,(int)Math.ceil(lo/hzPerBin));
            int right=Math.min(last,(int)Math.ceil(hi/hzPerBin)-1);
            double power=0;
            // Each bar owns a frequency interval. Sampling only its center missed tones between bars.
            if(left<=right){
                for(int bin=left;bin<=right;bin++)
                    power=Math.max(power,real[bin]*real[bin]+imag[bin]*imag[bin]);
            }else{
                double x=Math.max(1,Math.min(last,center/hzPerBin));
                int a=(int)x,b=Math.min(a+1,last);
                power=(1-(x-a))*(real[a]*real[a]+imag[a]*imag[a])+(x-a)*(real[b]*real[b]+imag[b]*imag[b]);
            }
            double amplitude=4*Math.sqrt(power)/WINDOW;
            values[i]=(float)Math.max(0,Math.min(1,(20*Math.log10(amplitude+1e-7)+66)/62));
        }
        return values;
    }
    @Override public void close(){closed.set(true);if(worker!=null)worker.interrupt();reset();}
}
