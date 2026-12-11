package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Narrow, deterministic timeline and profile boundaries for Android AAC mixing. */
final class VideoMixRules {
    static final long MAX_US=90_000_000;
    static final int PACKET_FRAMES=1024;
    private VideoMixRules(){}
    static boolean config(ByteBuffer data,int rate,int channels){
        if(data==null||(rate!=44100&&rate!=48000)||channels<1||channels>2)return false;
        ByteBuffer b=data.duplicate();
        int length=b.remaining();
        if(length!=2&&length!=5)return false;
        int type=b.get()&255,tail=b.get()&255;
        if(type!=(0x10|(rate==44100?2:1))||tail!=((rate==48000?128:0)|(channels<<3)))return false;
        // A common optional sync extension explicitly sets sbrPresentFlag to zero.
        return length==2||(b.get()&255)==0x56&&(b.get()&255)==0xe5&&(b.get()&255)==0;
    }
    static long time(long frames,int rate){return frames*1_000_000L/rate;}
    static void requireTiming(long actual,long frames,int rate)throws IOException{
        if(actual<0||actual>MAX_US+100_000||Math.abs(actual-time(frames,rate))>2_000)
            throw new IOException("The audio is not a continuous AAC timeline starting at zero.");
    }
    static boolean fitsPacket(long start,long limit,int rate){
        // Keep complete AAC-LC access units and leave room for MP4 timescale rounding.
        return limit==Long.MAX_VALUE||start>=0&&start<=limit-(1_000_000L*PACKET_FRAMES+rate-1)/rate-2_000;
    }
}
