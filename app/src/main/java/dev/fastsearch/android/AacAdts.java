package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;

/** MPEG transport extractors can return several ADTS access units in one sample. */
final class AacAdts {
    private static final int[] RATES={96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};

    private AacAdts(){}

    static boolean isPacked(ByteBuffer bytes,int size,int rate){
        if(size<7)return false;
        try{
            for(int offset=0;offset<size;){
                headerSize(bytes,offset,size,rate);
                offset+=frameSize(bytes,offset);
            }
            return true;
        }catch(IOException invalid){return false;}
    }

    static int headerSize(ByteBuffer bytes,int offset,int end,int rate)throws IOException{
        if(end-offset<7||value(bytes,offset)!=0xff||(value(bytes,offset+1)&0xf6)!=0xf0)
            throw new IOException("Invalid AAC transport header.");
        int frequency=(value(bytes,offset+2)>>2)&15;
        int length=frameSize(bytes,offset);
        int header=(value(bytes,offset+1)&1)==1?7:9;
        if(frequency>=RATES.length||RATES[frequency]!=rate||length<=header||length>end-offset
                ||(value(bytes,offset+6)&3)!=0)
            throw new IOException("Unsupported AAC transport frame.");
        return header;
    }

    static int frameSize(ByteBuffer bytes,int offset){
        return ((value(bytes,offset+3)&3)<<11)|(value(bytes,offset+4)<<3)|(value(bytes,offset+5)>>5);
    }

    private static int value(ByteBuffer bytes,int position){return bytes.get(position)&255;}
}
