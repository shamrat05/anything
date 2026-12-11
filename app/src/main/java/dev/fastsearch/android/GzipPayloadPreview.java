package dev.fastsearch.android;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/** Bounded strict RFC 1952 single-member preview. Header names never leave the decoder. */
final class GzipPayloadPreview {
    static final long MAX_BYTES=32L*1024*1024;
    private static final int MAX_HEADER=64*1024, BUFFER=32*1024;

    enum Cause { LIMIT, HEADER, TRAILER, CHECKSUM }
    static final class Refused extends IOException {
        private static final long serialVersionUID=1;
        final Cause cause;
        Refused(Cause cause){super(cause.name());this.cause=cause;}
    }
    static final class Plan {
        final long start,footer,decoded,checksum;
        private Plan(long start,long footer,long decoded,long checksum){
            this.start=start;this.footer=footer;this.decoded=decoded;this.checksum=checksum;
        }
    }

    static Plan inspect(FileChannel file)throws IOException{
        PreviewText.cancelled();
        long total=file.size();
        if(total>MAX_BYTES)throw refuse(Cause.LIMIT);
        // A complete empty DEFLATE stream still occupies two bytes.
        if(total<20)throw refuse(Cause.HEADER);
        long footer=total-8;
        Header in=new Header(file,footer);
        if(in.field()!=0x1f||in.field()!=0x8b||in.field()!=8)throw refuse(Cause.HEADER);
        int flags=in.field();
        if((flags&0xe0)!=0)throw refuse(Cause.HEADER);
        for(int n=0;n<6;n++)in.field();
        if((flags&4)!=0){
            int count=in.field()|(in.field()<<8);
            for(int n=0;n<count;n++)in.field();
        }
        if((flags&8)!=0)in.string();
        if((flags&16)!=0)in.string();
        if((flags&2)!=0){
            int expected=(int)(in.crc.getValue()&0xffff);
            if((in.next()|(in.next()<<8))!=expected)throw refuse(Cause.HEADER);
        }
        if(in.position>=footer-1)throw refuse(Cause.HEADER);
        byte[] trailer=new byte[8];
        read(file,footer,trailer,8);
        long decoded=u32(trailer,4);
        if(decoded>MAX_BYTES)throw refuse(Cause.LIMIT);
        return new Plan(in.position,footer,decoded,u32(trailer,0));
    }

    static void inflate(FileChannel file,Plan plan,OutputStream unpublished)throws IOException{
        Inflater inflater=new Inflater(true);
        CRC32 crc=new CRC32();
        long offset=plan.start,decoded=0;
        byte[] encoded=new byte[BUFFER],plain=new byte[BUFFER];
        try{
            while(!inflater.finished()){
                PreviewText.cancelled();
                if(inflater.needsInput()){
                    int amount=(int)Math.min(encoded.length,plan.footer-offset);
                    if(amount<=0)throw refuse(Cause.TRAILER);
                    read(file,offset,encoded,amount);offset+=amount;
                    inflater.setInput(encoded,0,amount);
                }
                long before=inflater.getBytesRead();
                int count=inflater.inflate(plain);
                if(count==0&&(inflater.needsDictionary()||!inflater.finished()&&!inflater.needsInput()
                        &&inflater.getBytesRead()==before))throw refuse(Cause.TRAILER);
                if(count>plan.decoded-decoded||count>MAX_BYTES-decoded)throw refuse(Cause.TRAILER);
                if(count>0){crc.update(plain,0,count);unpublished.write(plain,0,count);decoded+=count;}
            }
            if(offset!=plan.footer||inflater.getRemaining()!=0||decoded!=plan.decoded)
                throw refuse(Cause.TRAILER);
            if(crc.getValue()!=plan.checksum)throw refuse(Cause.CHECKSUM);
            if(file.size()!=plan.footer+8)throw refuse(Cause.TRAILER);
            PreviewText.cancelled();
        }catch(DataFormatException broken){throw refuse(Cause.TRAILER);}
        finally{inflater.end();}
    }

    private static final class Header {
        final FileChannel file;
        final long limit;
        final CRC32 crc=new CRC32();
        final byte[] block=new byte[BUFFER];
        int cursor,end;
        long position;
        Header(FileChannel file,long limit){this.file=file;this.limit=Math.min(limit,MAX_HEADER);}
        int field()throws IOException{int value=next();crc.update(value);return value;}
        int next()throws IOException{
            if(position>=limit)throw refuse(Cause.HEADER);
            if(cursor==end){
                end=(int)Math.min(block.length,limit-position);
                read(file,position,block,end);cursor=0;
            }
            position++;
            return block[cursor++]&255;
        }
        void string()throws IOException{while(field()!=0){/* bounded by next() */}}
    }

    private static void read(FileChannel file,long position,byte[] input,int count)throws IOException{
        ByteBuffer buffer=ByteBuffer.wrap(input,0,count);
        while(buffer.hasRemaining()){
            PreviewText.cancelled();
            if(file.read(buffer,position+buffer.position())<=0)throw refuse(Cause.TRAILER);
        }
    }

    private static long u32(byte[] data,int offset){
        return (data[offset]&255L)|((data[offset+1]&255L)<<8)|((data[offset+2]&255L)<<16)|((data[offset+3]&255L)<<24);
    }

    private static Refused refuse(Cause cause){return new Refused(cause);}
    private GzipPayloadPreview(){}
}
