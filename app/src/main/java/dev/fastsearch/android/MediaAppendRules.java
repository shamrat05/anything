package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;

/** Narrow, host-testable rules for decoder-independent H.264 clip boundaries. */
final class MediaAppendRules {
    static final long MAX_DURATION_US=30L*60*1_000_000;
    static final int MAX_PACKETS=120_000;
    private MediaAppendRules(){}

    static final class Clock {
        private long period,last=-1;
        private int count;
        void packet(long time,boolean sync)throws IOException{
            if(count==MAX_PACKETS||time<0||time>MAX_DURATION_US
                    ||(count==0&&(time!=0||!sync))||(count>0&&time<=last))throw incompatible();
            if(count==1)period=time-last;
            if(count>1&&time-last!=period)throw incompatible();
            count++;last=time;
        }
        Shape finish(long duration)throws IOException{
            if(count<2||period<1_000||period>1_000_000||last+period!=duration
                    ||duration>MAX_DURATION_US)throw incompatible();
            return new Shape(period,count,duration);
        }
    }
    static final class Shape {
        final long period,duration;
        final int count;
        Shape(long period,int count,long duration){this.period=period;this.count=count;this.duration=duration;}
        boolean same(Shape other){return period==other.period&&count==other.count&&duration==other.duration;}
    }

    /** Reject in-band parameter-set changes, unknown VCL forms, and non-IDR sync samples. */
    static void requireAccessUnit(ByteBuffer data,int length,boolean sync)throws IOException{
        int code=prefix(data,0,length);
        if(code==0)throw incompatible();
        int at=code,nals=0;
        boolean idr=false,nonIdr=false;
        while(at<length){
            if(++nals>1024||at+1>=length)throw incompatible();
            int header=data.get(at)&0xff,type=header&31;
            if((header&0x80)!=0)throw incompatible();
            switch(type){
                case 1:nonIdr=true;break;
                case 5:idr=true;break;
                case 6:case 9:case 12:break; // SEI, access unit delimiter and filler
                default:throw incompatible();
            }
            int next=at+1,skip=0;
            while(next<length&&(skip=prefix(data,next,length))==0)next++;
            if(next-at<2)throw incompatible();
            if(skip==0){at=length;break;}
            at=next+skip;
            if(at>=length)throw incompatible();
        }
        if(sync?(!idr||nonIdr):(idr||!nonIdr))throw incompatible();
    }
    private static int prefix(ByteBuffer b,int at,int end){
        if(at+2>=end||b.get(at)!=0||b.get(at+1)!=0)return 0;
        if(b.get(at+2)==1)return 3;
        if(b.get(at+2)==0&&at+3<end&&b.get(at+3)==1)return 4;
        return 0;
    }
    static void digestPacket(MessageDigest digest,ByteBuffer header,ByteBuffer data,int count,long time,boolean sync){
        header.clear();header.putLong(time).putInt(count).putInt(sync?1:0).flip();
        digest.update(header);
        ByteBuffer copy=data.duplicate();copy.position(0);copy.limit(count);
        digest.update(copy);
    }
    static void requirePair(Shape left,Shape right)throws IOException{
        if(left.period!=right.period||left.duration+right.duration>MAX_DURATION_US
                ||left.count+right.count>MAX_PACKETS)throw incompatible();
    }
    static void requireSameDigest(byte[] expected,byte[] actual)throws IOException{
        if(!Arrays.equals(expected,actual))
            throw new IOException("The saved video samples could not be verified. No copy was published.");
    }
    static IOException incompatible(){
        return new IOException("These clips need matching H.264 video, no audio, and a fixed, independently decodable frame timeline.");
    }
}
