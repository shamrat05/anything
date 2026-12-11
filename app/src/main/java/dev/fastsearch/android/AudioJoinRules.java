package dev.fastsearch.android;

import java.io.IOException;

/** Timeline is indexed by full 1,024-frame AAC-LC access units, not accumulated rounded times. */
final class AudioJoinRules {
    private static final int MAX_PACKETS=200_000;
    private AudioJoinRules(){}
    enum Reason { MISMATCH, PACKET_COUNT, TIMING, UNVERIFIED, CANCELED }
    static final class Failure extends IOException {
        final Reason kind;
        Failure(Reason kind){super(kind.name());this.kind=kind;}
    }
    static long time(int packets,int rate){
        if(rate!=44_100&&rate!=48_000||packets<0||packets>MAX_PACKETS)
            throw new IllegalArgumentException("Unsupported AAC sample count or rate.");
        return VideoMixRules.time((long)packets*VideoMixRules.PACKET_FRAMES,rate);
    }
    static void requireCount(int packets)throws IOException{
        if(packets<=0||packets>MAX_PACKETS)throw new Failure(Reason.PACKET_COUNT);
    }
    static void requireTime(long actual,int packets,int rate)throws IOException{
        long ideal=time(packets,rate);
        // MP4 uses integer ticks and framework implementations may floor or round microseconds.
        // One sample of audio is >20 µs; allowing one µs cannot hide one dropped audio frame.
        if(actual<0||actual<ideal-1||actual>ideal+1||(packets==0&&actual!=0))
            throw new Failure(Reason.TIMING);
    }
}
