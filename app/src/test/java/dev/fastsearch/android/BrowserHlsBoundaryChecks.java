package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Uses a virtual resume prefix and a real TS tail to test the exact transport boundary. */
final class BrowserHlsBoundaryChecks {
    private static final URI PLAYLIST=URI.create("https://media.example.com/anything-fixture/media.m3u8");
    private static final long LIMIT=5_000_000_000L;
    private static final int PACKET=188;
    private static final long LAST_ALIGNED=4_999_999_872L;

    static int run(byte[] manifest,byte[] lastSegment)throws Exception{
        return new BrowserHlsBoundaryChecks().exercise(manifest,lastSegment);
    }

    public static void main(String[] args)throws Exception{
        int passed=run(Files.readAllBytes(Paths.get(args[0])),Files.readAllBytes(Paths.get(args[1])));
        System.out.println("PASS "+passed+" HLS boundary guards (virtual prefix, real TS tail; no full large file)");
    }

    private int checks;

    private int exercise(byte[] manifest,byte[] tail)throws Exception{
        expect(BrowserDownloadProtocol.MAX_BYTES==LIMIT&&BrowserHlsEnvelope.PACKET_BYTES==PACKET,
                "the protocol cap is decimal 5 GB and the TS packet size is 188 bytes");
        expect(LIMIT-LIMIT%PACKET==LAST_ALIGNED&&LAST_ALIGNED+PACKET==5_000_000_060L,
                "the closest valid packet boundaries bracket decimal 5 GB");
        expect(tail.length>0&&tail.length<=128*1024&&tail.length%PACKET==0,
                "the TS tail comes from the small packet-aligned Android fixture");
        BrowserHlsPlan.Playlist regular=BrowserHlsPlan.parseEntry(PLAYLIST,manifest,false);
        BrowserHlsPlan.Playlist captured=BrowserHlsPlan.parseEntry(PLAYLIST,manifest,true);
        expect(regular.segments.size()==2&&!regular.captured&&captured.captured,
                "the fixture yields a finite plan in both transport modes");

        int size=tail.length;
        accepted(regular,tail,LAST_ALIGNED-size,LAST_ALIGNED,false);
        rejected(regular,tail,LAST_ALIGNED-size+PACKET,false);
        // The guard itself is also inclusive at exact equality. A real TS stage cannot have this unaligned prefix.
        BrowserDownloadProtocol.Head head=segmentHeaders(tail.length);
        expect(BrowserHlsEnvelope.segmentLength(head,LIMIT-size)==size,
                "the length guard accepts equality even for a hypothetical unaligned prefix");
        try{
            BrowserHlsEnvelope.segmentLength(head,LIMIT-size+1);
            throw new AssertionError("the length guard accepted cap plus one byte");
        }catch(BrowserDownloadProtocol.Rejected expected){
            expect(expected.getMessage().contains("download limit"),"the length guard refuses cap plus one byte");
        }
        accepted(captured,tail,LAST_ALIGNED-size+PACKET,LAST_ALIGNED+PACKET,false);

        byte[] extended=new String(manifest,StandardCharsets.UTF_8)
                .replace("#EXT-X-ENDLIST","#EXTINF:1.000000,\nclip02.ts\n#EXTINF:1.000000,\nclip03.ts\n#EXT-X-ENDLIST")
                .getBytes(StandardCharsets.UTF_8);
        BrowserHlsPlan.Playlist parallel=BrowserHlsPlan.parseEntry(PLAYLIST,extended,false);
        expect(parallel.segments.size()==4,"parallel fixture has three remaining segments");
        long start=LAST_ALIGNED-3L*size;
        accepted(parallel,tail,start,LAST_ALIGNED,true);
        rejected(parallel,tail,start+PACKET,true);
        return checks;
    }

    private void accepted(BrowserHlsPlan.Playlist plan,byte[] tail,long start,long total,
            boolean concurrent)throws Exception{
        BrowserHlsTransfer.Checkpoint checkpoint=at(start);
        TailStage stage=new TailStage(start);
        AtomicInteger bodyReads=new AtomicInteger();
        expect(BrowserHlsTransfer.transfer(plan,client(plan,tail,bodyReads),stage,()->{},
                (done,count,bytes)->{},checkpoint,()->false,concurrent),"legal tail reaches the stage's publish hook");
        expect(checkpoint.segments==plan.segments.size()&&checkpoint.bytes==total
                &&checkpoint.lastStart==total-tail.length&&stage.published,
                "accepted continuation uses a full-width checkpoint and publication length");
        byte[] actual=stage.writes.toByteArray();
        expect(bodyReads.get()>0&&actual.length==(plan.segments.size()-1)*tail.length,
                "only the small real fixture suffix is read or written");
        for(int offset=0;offset<actual.length;offset+=tail.length){
            expect(Arrays.equals(tail,Arrays.copyOfRange(actual,offset,offset+tail.length)),
                    "each written segment preserves exact fixture bytes");
        }
    }

    private void rejected(BrowserHlsPlan.Playlist plan,byte[] tail,long start,boolean concurrent)throws Exception{
        BrowserHlsTransfer.Checkpoint checkpoint=at(start);
        TailStage stage=new TailStage(start);
        AtomicInteger bodyReads=new AtomicInteger();
        try{
            BrowserHlsTransfer.transfer(plan,client(plan,tail,bodyReads),stage,()->{},
                    (done,count,bytes)->{},checkpoint,()->false,concurrent);
            throw new AssertionError("the next aligned position past 5 GB was accepted");
        }catch(BrowserDownloadProtocol.Rejected expected){
            expect(expected.getMessage().contains("limit"),"the crossing is refused by the production limit");
        }
        if(concurrent){
            expect(bodyReads.get()>0&&checkpoint.segments==plan.segments.size()-1
                    &&checkpoint.bytes==start+2L*tail.length&&stage.writes.size()==2*tail.length,
                    "parallel path commits only the eligible preceding tails");
        }else{
            expect(bodyReads.get()==0&&checkpoint.segments==1&&checkpoint.bytes==start&&stage.writes.size()==0,
                    "sequential limit rejects from headers without reading the offending body");
        }
        expect(!stage.verified&&!stage.published,"the rejected transfer cannot reach verification or publication");
    }

    private static BrowserHlsTransfer.Checkpoint at(long start){
        BrowserHlsTransfer.Checkpoint result=new BrowserHlsTransfer.Checkpoint();
        result.segments=1;
        result.bytes=start;
        result.lastStart=0;
        return result;
    }

    private static BrowserHlsTransfer.Client client(BrowserHlsPlan.Playlist plan,byte[] tail,AtomicInteger bodyReads){
        return (url,gate)->{
            gate.check();
            boolean match=false;
            for(int index=1;index<plan.segments.size();index++){
                if(plan.segments.get(index).uri.equals(url))match=true;
            }
            if(!match)throw new IOException("Unexpected fixture URL");
            InputStream body=new ByteArrayInputStream(tail){
                @Override public synchronized int read(byte[] bytes,int offset,int length){
                    bodyReads.incrementAndGet();
                    return super.read(bytes,offset,length);
                }
                @Override public synchronized int read(){
                    bodyReads.incrementAndGet();
                    return super.read();
                }
            };
            return new BrowserHlsTransfer.Response(segmentHeaders(tail.length),body,body);
        };
    }

    private static BrowserDownloadProtocol.Head segmentHeaders(int bytes){
        Map<String,String> headers=new HashMap<>();
        headers.put("content-length",Integer.toString(bytes));
        headers.put("content-type","video/mp2t");
        return new BrowserDownloadProtocol.Head(200,headers);
    }

    private void expect(boolean condition,String label){
        if(!condition)throw new AssertionError(label);
        checks++;
    }

    private static final class TailStage implements BrowserHlsTransfer.Stage {
        final long virtualPrefix;
        final ByteArrayOutputStream writes=new ByteArrayOutputStream();
        boolean verified,published;

        TailStage(long virtualPrefix){this.virtualPrefix=virtualPrefix;}
        @Override public OutputStream begin(){throw new AssertionError("Expected virtual resumed stage");}
        @Override public OutputStream beginAt(long position){
            if(position!=virtualPrefix)throw new AssertionError("Incorrect virtual resume offset");
            return writes;
        }
        @Override public void verify(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            if(bytes!=virtualPrefix+writes.size())throw new AssertionError("Incorrect virtual staged length");
            verified=true;
        }
        @Override public void publish(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            if(!verified||bytes!=virtualPrefix+writes.size())throw new AssertionError("Invalid virtual publication");
            published=true;
        }
        @Override public void discard(){writes.reset();}
    }

    private BrowserHlsBoundaryChecks(){}
}
