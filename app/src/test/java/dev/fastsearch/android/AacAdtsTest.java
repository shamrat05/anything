package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;

public final class AacAdtsTest {
    public static void main(String[] args)throws IOException{
        ByteBuffer batch=ByteBuffer.wrap(new byte[]{
                (byte)0xff,(byte)0xf1,0x4c,(byte)0x80,0x01,0x3f,(byte)0xfc,0x11,0x22,
                (byte)0xff,(byte)0xf0,0x4c,(byte)0x80,0x01,0x5f,(byte)0xfc,0x12,0x34,0x33
        });
        check(AacAdts.isPacked(batch,batch.capacity(),48000),"valid batched frames");
        check(AacAdts.headerSize(batch,0,batch.capacity(),48000)==7,"unprotected frame starts at payload");
        check(AacAdts.frameSize(batch,0)==9,"first frame ends before the next header");
        check(AacAdts.headerSize(batch,9,batch.capacity(),48000)==9,"protected frame skips CRC");
        check(!AacAdts.isPacked(batch,batch.capacity()-1,48000),"rejects a truncated final frame");
        check(!AacAdts.isPacked(batch,batch.capacity(),44100),"rejects a conflicting sample rate");
        batch.put(15,(byte)0xfd);
        check(!AacAdts.isPacked(batch,batch.capacity(),48000),"rejects unsupported multiple raw blocks per frame");
        System.out.println("PASS 7 AAC access-unit checks");
    }

    private static void check(boolean condition,String description){
        if(!condition)throw new AssertionError(description);
    }
}
