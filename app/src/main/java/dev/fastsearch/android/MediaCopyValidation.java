package dev.fastsearch.android;

import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;

/** Fail-closed checks for what the framework's copy-only MP4 path can represent. */
final class MediaCopyValidation {
    private static final int FTYP=0x66747970, MOOV=0x6D6F6F76, TRAK=0x7472616B, EDTS=0x65647473;
    private static final int MOOF=0x6D6F6F66, MVEX=0x6D766578;
    private static final int MAX_BOXES=4096;
    private static final int MAX_PACKETS=2_000_000;
    private static final long TOLERANCE_US=2_000;

    private MediaCopyValidation(){}

    // Android 8's extractor presented a priming/edited AAC packet 21.333 ms later than its
    // container presentation time. Don't infer its physical trim boundary from that timeline.
    static void requirePlainMp4(FileDescriptor fd,long size)throws IOException{
        checkBoxes(fd,size,0);
    }
    static void requireSingleAvcDescription(FileDescriptor fd,long size)throws IOException{
        checkBoxes(fd,size,BoxCheck.AVC1);
    }
    static void requireSingleAacDescription(FileDescriptor fd,long size)throws IOException{
        checkBoxes(fd,size,0x6d703461); // mp4a; reject multiple descriptions, encrypted entries, and reordered timing.
    }
    private static void checkBoxes(FileDescriptor fd,long size,int descriptionType)throws IOException{
        try(ParcelFileDescriptor.AutoCloseInputStream view=new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd))){
            BoxCheck check=new BoxCheck(view.getChannel(),descriptionType);
            check.scan(0,size,0);
            if(!check.ftyp||!check.moov||check.tracks<1)
                throw new IOException("A complete, non-fragmented MP4 or M4A container is required.");
            if(descriptionType!=0&&(check.tracks!=1||check.descriptions!=1))throw check.incompatible();
        }
    }

    private static final class BoxCheck {
        final FileChannel channel;
        final ByteBuffer header=ByteBuffer.allocate(8);
        static final int MDIA=0x6d646961,MINF=0x6d696e66,STBL=0x7374626c,
                STSD=0x73747364,CTTS=0x63747473,AVC1=0x61766331;
        int boxes,tracks,descriptions;
        boolean ftyp,moov;
        final int descriptionType;
        BoxCheck(FileChannel channel,int descriptionType){this.channel=channel;this.descriptionType=descriptionType;}
        void scan(long at,long end,int depth)throws IOException{
            while(at<end){
                if(Thread.currentThread().isInterrupted())throw new IOException("Media export canceled.");
                if(++boxes>MAX_BOXES||end-at<8)throw invalid();
                read(at);
                long size=Integer.toUnsignedLong(header.getInt());
                int type=header.getInt(),bytes=8;
                if(size==1){
                    if(end-at<16)throw invalid();
                    read(at+8);size=header.getLong();bytes=16;
                }else if(size==0)size=end-at;
                if(size<bytes||size>end-at)throw invalid();
                long next=at+size;
                if(depth==0&&type==FTYP){
                    if(ftyp||size<bytes+8)throw invalid();
                    ftyp=true;
                }else if(depth==0&&type==MOOV){
                    if(moov)throw invalid();moov=true;
                    scan(at+bytes,next,1);
                }else if(depth==0&&type==MOOF||depth==1&&type==MVEX){
                    throw new IOException("Fragmented MP4 timelines cannot be verified for copy-only editing.");
                }else if(depth==1&&type==TRAK){
                    tracks++;scan(at+bytes,next,2);
                }else if(depth==2&&type==EDTS){
                    throw new IOException("This file contains a timing edit list. Copy-only editing cannot verify exactly which samples to keep.");
                }else if(descriptionType!=0){
                    if(depth==2&&type==MDIA||depth==3&&type==MINF||depth==4&&type==STBL){
                        scan(at+bytes,next,depth+1);
                    }else if(depth==5&&type==CTTS){
                        throw incompatible();
                    }else if(depth==5&&type==STSD){
                        if(++descriptions!=1||size<bytes+16)throw incompatible();
                        read(at+bytes);
                        if(header.getInt()!=0||header.getInt()!=1)throw incompatible();
                        read(at+bytes+8);
                        if(Integer.toUnsignedLong(header.getInt())!=size-bytes-8||header.getInt()!=descriptionType)
                            throw incompatible();
                    }
                }
                at=next;
            }
        }
        void read(long at)throws IOException{
            header.clear();
            while(header.hasRemaining()){
                int read=channel.read(header,at+header.position());
                if(read<=0)throw invalid();
            }
            header.flip();
        }
        private IOException incompatible(){
            return descriptionType==AVC1?MediaAppendRules.incompatible()
                    :AudioClipJoin.incompatible();
        }
        private static IOException invalid(){return new IOException("Could not verify the media container's timing structure.");}
    }

    /** Compares each packet timestamp after muxing against the same common source origin. */
    static final class Timing {
        final long[][] expected;
        final int[] counts;
        long min=Long.MAX_VALUE,max=Long.MIN_VALUE;
        int total;
        Timing(int tracks){
            expected=new long[tracks][];
            counts=new int[tracks];
            for(int i=0;i<tracks;i++)expected[i]=new long[64];
        }
        void record(int track,long time)throws IOException{
            if(total>=MAX_PACKETS)throw new IOException("This range has too many packets to verify. Try a shorter cut.");
            int at=counts[track];
            if(at==expected[track].length)expected[track]=Arrays.copyOf(expected[track],Math.min(MAX_PACKETS,at*2));
            expected[track][at]=time;
            counts[track]=at+1;total++;
        }
        void compare(int track,int packet,long actual)throws IOException{
            if(packet>=counts[track]||actual<0||actual>6L*60*60*1_000_000)
                throw new IOException("The saved sample timing could not be verified. No new clips were saved.");
            long offset=actual-expected[track][packet];
            min=Math.min(min,offset);max=Math.max(max,offset);
            if(max-min>TOLERANCE_US)
                throw new IOException("This device shifted the video or audio timing. No new clips were saved.");
        }
    }
}
