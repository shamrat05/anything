package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Strict response/packet checks for a possible staged HLS worker. Packet framing alone is
 * not continuity, codec, or playback verification. No network or publication happens here.
 */
final class BrowserHlsEnvelope {
    static final int PACKET_BYTES=188;
    private static final int BLOCK_BYTES=PACKET_BYTES*128;
    private static final long MAX_SEGMENT_BYTES=16L*1024*1024;
    private static final int MAX_IMAGE_PREFIX=64*1024, SYNCS_TO_PROBE=6;
    private static final String BAD_ADAPTATION="The MPEG-TS packet contains an invalid adaptation field";
    private static final byte[] PLAYLIST_HEADER={'#','E','X','T','M','3','U'};
    private static final byte[] PNG_SIGNATURE={(byte)0x89,'P','N','G',13,10,26,10};

    private BrowserHlsEnvelope(){}

    static int playlistLength(BrowserDownloadProtocol.Head head)throws IOException {
        return playlistLength(head,false);
    }

    static int playlistLength(BrowserDownloadProtocol.Head head,boolean captured)throws IOException {
        long size=BrowserDownloadProtocol.initial(head,captured,BrowserHlsPlan.MAX_PLAYLIST_BYTES).length;
        if(size<=0||size>BrowserHlsPlan.MAX_PLAYLIST_BYTES)
            throw BrowserDownloadProtocol.reject("Unsupported playlist response.");
        requirePlaylistMime(head,captured);
        return (int)size;
    }

    static void requirePlaylistMime(BrowserDownloadProtocol.Head head)throws IOException {
        requirePlaylistMime(head,false);
    }

    static void requirePlaylistMime(BrowserDownloadProtocol.Head head,boolean captured)throws IOException {
        String mime=mime(head);
        if(!("application/vnd.apple.mpegurl".equals(mime)||"audio/mpegurl".equals(mime)
                        ||"application/x-mpegurl".equals(mime)||"audio/x-mpegurl".equals(mime)
                        ||captured&&("text/plain".equals(mime)||"application/octet-stream".equals(mime)
                                ||imageLabel(mime))))
            throw BrowserDownloadProtocol.reject("Unsupported playlist response.");
    }

    static void requireCapturedPlaylistHeader(BrowserDownloadProtocol.Head head,byte[] bytes)throws IOException {
        if(!imageLabel(mime(head)))return;
        int end=PLAYLIST_HEADER.length;
        if(bytes.length>end&&Arrays.equals(PLAYLIST_HEADER,Arrays.copyOf(bytes,end))
                &&(bytes[end]=='\n'||bytes[end]=='\r'&&bytes.length>end+1&&bytes[end+1]=='\n'))return;
        throw BrowserDownloadProtocol.reject("Unsupported playlist response.");
    }

    private static boolean imageLabel(String mime){
        return "image/jpeg".equals(mime)||"image/png".equals(mime);
    }

    static long segmentLength(BrowserDownloadProtocol.Head head,long stagedBytes)throws IOException {
        return segmentLength(head,stagedBytes,false);
    }

    static long segmentLength(BrowserDownloadProtocol.Head head,long stagedBytes,boolean captured)throws IOException {
        long size=BrowserDownloadProtocol.initial(head,captured,captured?Long.MAX_VALUE:BrowserDownloadProtocol.MAX_BYTES).length;
        String mime=mime(head);
        if(!captured&&!"video/mp2t".equals(mime)&&!"application/octet-stream".equals(mime))
            throw BrowserDownloadProtocol.reject("The server did not return an MPEG-TS segment.");
        if(captured){
            if(size<=0)throw BrowserDownloadProtocol.reject("The server returned an empty segment.");
        }else checkLength(size,stagedBytes,false);
        return size;
    }

    private static String mime(BrowserDownloadProtocol.Head response) {
        String raw=response.get("content-type");
        if(raw==null)return "";
        int param=raw.indexOf(';');
        return (param<0?raw:raw.substring(0,param)).trim().toLowerCase(Locale.ROOT);
    }

    private static void checkLength(long length,long stagedBytes,boolean captured)throws IOException {
        long limit=captured?Long.MAX_VALUE:BrowserDownloadProtocol.MAX_BYTES;
        if(stagedBytes<0||stagedBytes>limit||length<=0
                ||(!captured&&length>MAX_SEGMENT_BYTES)||length>limit-stagedBytes
                ||length%PACKET_BYTES!=0)
            throw BrowserDownloadProtocol.reject("Unsupported segment size or download limit reached.");
    }

    /** Writes to private staging only. Caller must discard the entire stage on any failure. */
    static void copySegment(InputStream source,OutputStream privateStage,long length,long stagedBytes,
            BrowserDownloadProtocol.Gate gate)throws IOException {
        copySegment(source,privateStage,length,stagedBytes,gate,false);
    }

    static long copySegment(InputStream source,OutputStream privateStage,long length,long stagedBytes,
            BrowserDownloadProtocol.Gate gate,boolean captured)throws IOException {
        if(captured&&length>=PNG_SIGNATURE.length){
            byte[] first=new byte[PNG_SIGNATURE.length];
            readFully(source,first,0,first.length,gate);
            int skip=0;
            byte[] prefix=first;
            if(Arrays.equals(first,PNG_SIGNATURE)){
                prefix=Arrays.copyOf(first,(int)Math.min(length,MAX_IMAGE_PREFIX+SYNCS_TO_PROBE*PACKET_BYTES));
                readFully(source,prefix,first.length,prefix.length-first.length,gate);
                skip=wrappedTransportOffset(prefix,length);
            }
            source=new SequenceInputStream(new ByteArrayInputStream(prefix,skip,prefix.length-skip),source);
            length-=skip;
        }
        checkLength(length,stagedBytes,captured);
        byte[] buffer=new byte[BLOCK_BYTES];
        for(long remaining=length;remaining>0;){
            int want=(int)Math.min(remaining,buffer.length);
            readFully(source,buffer,0,want,gate);
            for(int p=0;p<want;p+=PACKET_BYTES)packet(buffer,p,(length-remaining+p)/PACKET_BYTES+1);
            gate.check();
            privateStage.write(buffer,0,want);
            remaining-=want;
        }
        return length;
    }

    private static void readFully(InputStream source,byte[] bytes,int offset,int length,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        while(length>0){
            gate.check();
            int count=source.read(bytes,offset,length);
            if(count<=0)throw new EOFException("Truncated MPEG-TS segment.");
            offset+=count;
            length-=count;
        }
    }

    private static int wrappedTransportOffset(byte[] bytes,long wireLength)throws IOException{
        int imageEnd=pngEnd(bytes);
        int max=Math.min(MAX_IMAGE_PREFIX,bytes.length-SYNCS_TO_PROBE*PACKET_BYTES);
        int start=wireLength<0?imageEnd:imageEnd+(int)Math.floorMod(wireLength-imageEnd,(long)PACKET_BYTES);
        int step=wireLength<0?1:PACKET_BYTES;
        for(int offset=start;offset<=max;offset+=step){
            boolean found=true;
            for(int i=0;i<SYNCS_TO_PROBE;i++){
                if(!validPacket(bytes,offset+i*PACKET_BYTES)){found=false;break;}
            }
            if(found)return offset;
        }
        throw BrowserDownloadProtocol.reject("The image response did not contain aligned MPEG-TS packets.");
    }

    static long copyStreamedSegment(InputStream source,OutputStream stage,BrowserDownloadProtocol.Gate gate)throws IOException{
        byte[] first=new byte[PNG_SIGNATURE.length];
        readFully(source,first,0,first.length,gate);
        byte[] prefix=first;
        int skip=0,used=first.length;
        if(Arrays.equals(first,PNG_SIGNATURE)){
            prefix=Arrays.copyOf(first,MAX_IMAGE_PREFIX+SYNCS_TO_PROBE*PACKET_BYTES);
            used=readUpTo(source,prefix,first.length,gate);
            skip=wrappedTransportOffset(Arrays.copyOf(prefix,used),-1);
        }
        InputStream content=new SequenceInputStream(new ByteArrayInputStream(prefix,skip,used-skip),source);
        byte[] block=new byte[BLOCK_BYTES];
        long written=0;
        for(int count;(count=readUpTo(content,block,0,gate))>0;){
            if(count%PACKET_BYTES!=0)throw BrowserDownloadProtocol.reject("The streamed segment ended inside a packet.");
            for(int offset=0;offset<count;offset+=PACKET_BYTES)
                packet(block,offset,(written+offset)/PACKET_BYTES+1);
            gate.check();
            stage.write(block,0,count);
            written+=count;
        }
        if(written==0)throw BrowserDownloadProtocol.reject("The server returned an empty segment.");
        return written;
    }

    private static int readUpTo(InputStream source,byte[] bytes,int offset,BrowserDownloadProtocol.Gate gate)throws IOException{
        while(offset<bytes.length){
            gate.check();
            int count=source.read(bytes,offset,bytes.length-offset);
            if(count<0)break;
            if(count==0)throw new EOFException("The media stream did not advance.");
            offset+=count;
        }
        return offset;
    }

    private static int pngEnd(byte[] bytes)throws IOException{
        int offset=PNG_SIGNATURE.length;
        boolean header=false,data=false;
        CRC32 crc=new CRC32();
        while(offset<=Math.min(bytes.length,MAX_IMAGE_PREFIX)-12){
            long size=unsignedInt(bytes,offset);
            if(size>Math.min(bytes.length,MAX_IMAGE_PREFIX)-offset-12)break;
            int type=offset+4,end=type+4+(int)size;
            long kind=unsignedInt(bytes,type);
            crc.reset();
            crc.update(bytes,type,(int)size+4);
            if(crc.getValue()!=unsignedInt(bytes,end))break;
            if(!header){
                if(kind!=0x49484452L||size!=13)break; // IHDR
                header=true;
            }else if(kind==0x49444154L){ // IDAT
                data=true;
            }else if(kind==0x49454e44L){ // IEND
                if(size==0&&data)return end+4;
                break;
            }
            offset=end+4;
        }
        throw BrowserDownloadProtocol.reject("The segment has an invalid or oversized PNG prefix.");
    }

    private static long unsignedInt(byte[] bytes,int offset){
        return (bytes[offset]&255L)<<24|(bytes[offset+1]&255L)<<16
                |(bytes[offset+2]&255L)<<8|(bytes[offset+3]&255L);
    }

    private static void packet(byte[] bytes,int p,long index)throws IOException {
        String issue=packetIssue(bytes,p);
        if(issue==null)return;
        if(BAD_ADAPTATION.equals(issue)){
            // Sync, TEI, scrambling and reserved header modes have already passed.
            // Only repair null stuffing (PID 0x1FFF), never a media or timing packet.
            if((bytes[p+1]&0x5f)==0x1f&&(bytes[p+2]&255)==0xff){
                bytes[p+3]=(byte)(0x10|(bytes[p+3]&0x0f));
                Arrays.fill(bytes,p+4,p+PACKET_BYTES,(byte)0xff);
                return;
            }
            int control=(bytes[p+3]>>>4)&3;
            int size=bytes[p+4]&255;
            if(control==3&&size==PACKET_BYTES-5&&(bytes[p+1]&0x40)==0){
                // The declared adaptation field fills the packet, so there is no payload.
                // Correct only the payload-present bit; keep timing, flags and byte offsets.
                bytes[p+3]=(byte)(bytes[p+3]&~0x10);
                return;
            }
            issue+=" [mode "+control+", length "+size+"]";
        }
        throw BrowserDownloadProtocol.reject(issue+" (packet "+index+" of this segment).");
    }

    private static boolean validPacket(byte[] bytes,int p){return packetIssue(bytes,p)==null;}

    private static String packetIssue(byte[] bytes,int p){
        int flags=bytes[p+3]&255, adaptation=(flags>>>4)&3;
        if((bytes[p]&255)!=0x47)return "MPEG-TS packet alignment was lost";
        if((bytes[p+1]&128)!=0)return "The sender marked this MPEG-TS packet as damaged";
        if((flags&192)!=0)return "The MPEG-TS packet is flagged as scrambled";
        if(adaptation==0)return "The MPEG-TS packet header uses a reserved layout";
        if((adaptation&2)!=0){
            int size=bytes[p+4]&255;
            if(adaptation==2?size!=183:size>182)return BAD_ADAPTATION;
        }
        return null;
    }
}
