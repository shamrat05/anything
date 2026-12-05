package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BrowserHlsTransferTest {
    private static final URI ENTRY=uri("index.m3u8"), VARIANT=uri("sub/v.m3u8"),
            FIRST=uri("sub/first.ts"), SECOND=uri("sub/second.ts");
    private static final byte[] MASTER=bytes("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=1280x720\nsub/v.m3u8\n");
    private static final byte[] VOD=bytes("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nfirst.ts\n"
            +"#EXTINF:1,\nsecond.ts\n#EXT-X-ENDLIST\n");
    private static final byte[] A=packets(129,15), B=packets(6,66);
    private static final BrowserDownloadProtocol.Gate RUN=()->{};
    private static int checks;

    public static void main(String[] arguments)throws Exception {
        Fake client=fixture();
        BrowserHlsPlan.Playlist master=BrowserHlsTransfer.inspect(ENTRY,client,RUN);
        require(client.opened.equals(Arrays.asList(ENTRY))&&client.closed==1,"inspect does not prefetch variants or media");
        expectIo(()->BrowserHlsTransfer.inspect(URI.create("https://127.0.0.1/unsafe.m3u8"),client,RUN));
        expectIo(()->BrowserHlsTransfer.inspectVariant(master,null,client,RUN));
        require(client.opened.size()==1,"invalid entry and declined variant contact no server");
        BrowserHlsPlan.Playlist plan=BrowserHlsTransfer.inspectVariant(master,master.variants.get(0),client,RUN);
        require(client.opened.equals(Arrays.asList(ENTRY,VARIANT))&&client.closed==2,
                "chosen playlist fetched, neither media segment requested");
        Sink stage=new Sink();
        List<Long> sizes=new ArrayList<>();
        long saved=BrowserHlsTransfer.save(plan,client,stage,RUN,(count,total,size)->{
            require(total==2&&count==sizes.size(),"ordered progress at complete segment boundaries");
            sizes.add(size);
        });
        require(sizes.equals(Arrays.asList(0L,(long)A.length,(long)A.length+B.length)),"staged progress is exact and monotonic");
        require(saved==A.length+B.length&&stage.verified&&stage.committed&&!stage.discarded,"verify before single commit");
        require(Arrays.equals(concat(A,B),stage.bytes.toByteArray()),"published transport bytes match both packets in original order");
        require(client.opened.equals(Arrays.asList(ENTRY,VARIANT,FIRST,SECOND))
                &&client.closed==4,"only reviewed playlist and segment URIs requested and all streams closed");

        parallelDataPause(plan);
        BrowserHlsTransfer.Checkpoint partial=new BrowserHlsTransfer.Checkpoint();
        Sink pausedStage=new Sink();
        Fake pausedClient=fixture();
        require(!BrowserHlsTransfer.transfer(plan,pausedClient,pausedStage,RUN,(a,b,c)->{},partial,()->partial.segments==1)
                &&!pausedStage.committed&&Arrays.equals(A,pausedStage.bytes.toByteArray())
                &&pausedClient.opened.equals(Arrays.asList(FIRST)),"pause commits exactly one private segment");
        BrowserHlsTransfer.verifyPrefix(plan,fixture(),new ByteArrayInputStream(A),partial,RUN);
        byte[] different=A.clone();
        different[7]^=1;
        expectIo(()->BrowserHlsTransfer.verifyPrefix(plan,fixture(),new ByteArrayInputStream(different),partial,RUN));
        require(BrowserHlsTransfer.transfer(plan,pausedClient,pausedStage,RUN,(a,b,c)->{},partial,()->false)
                &&pausedStage.committed&&Arrays.equals(concat(A,B),pausedStage.bytes.toByteArray())
                &&pausedClient.opened.equals(Arrays.asList(FIRST,SECOND)),"resume appends only the remaining segment");
        java.nio.file.Path resumed=java.nio.file.Files.createTempFile("browser-hls-resume-",".part");
        try{
            java.nio.file.Files.write(resumed,concat(A,B));
            Fake tail=fixture();
            BrowserHlsTransfer.verifyLastSegment(plan,tail,resumed.toFile(),partial,RUN);
            require(partial.lastStart==A.length&&tail.opened.equals(Arrays.asList(SECOND)),
                    "disk recovery validates the last segment without downloading the saved prefix");
            java.nio.file.Files.write(resumed,concat(A,different));
            expectIo(()->BrowserHlsTransfer.verifyLastSegment(plan,fixture(),resumed.toFile(),partial,RUN));
        }finally{java.nio.file.Files.deleteIfExists(resumed);}

        BrowserHlsPlan.Playlist three=BrowserHlsPlan.parseEntry(VARIANT,bytes(
                "#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nfirst.ts\n#EXTINF:1,\nsecond.ts\n"
                +"#EXTINF:1,\nthird.ts\n#EXT-X-ENDLIST\n"));
        java.util.concurrent.CountDownLatch concurrent=new java.util.concurrent.CountDownLatch(3);
        Sink parallel=new Sink();
        byte[] third=packets(12,83);
        BrowserHlsTransfer.Client simultaneous=(address,gate)->{
            if(!Thread.currentThread().getName().equals("browser-hls-segment"))
                throw new IOException("Expected parallel requests without serial fallback");
            concurrent.countDown();
            try{
                if(!concurrent.await(3,java.util.concurrent.TimeUnit.SECONDS))
                    throw new IOException("The three segment requests did not overlap");
            }catch(InterruptedException stopped){
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            byte[] data=address.equals(FIRST)?A:address.equals(SECOND)?B:third;
            Map<String,String> headers=new HashMap<>();
            headers.put("content-type","video/mp2t");headers.put("content-length",String.valueOf(data.length));
            return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(200,headers),
                    new ByteArrayInputStream(data),()->{});
        };
        require(BrowserHlsTransfer.transfer(three,simultaneous,parallel,RUN,(a,b,size)->{},
                new BrowserHlsTransfer.Checkpoint(),()->false,true)
                &&parallel.committed&&Arrays.equals(concat(concat(A,B),third),parallel.bytes.toByteArray()),
                "Overlap segment requests with ordered, byte-identical assembly");

        URI defaultAudio=uri("sub/default-audio.m3u8");
        byte[] linkedMaster=bytes("#EXTM3U\n"
                +"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"main\",NAME=\"Alternate\",DEFAULT=NO,URI=\"sub/alternate.m3u8\"\n"
                +"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"main\",NAME=\"Default\",DEFAULT=YES,URI=\"sub/default-audio.m3u8\"\n"
                +"#EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=1280x720,AUDIO=\"main\"\nsub/v.m3u8\n");
        Fake tracks=new Fake();
        tracks.put(ENTRY,200,"application/vnd.apple.mpegurl",linkedMaster.length,linkedMaster,"");
        tracks.put(VARIANT,200,"application/vnd.apple.mpegurl",VOD.length,VOD,"");
        tracks.put(defaultAudio,200,"application/vnd.apple.mpegurl",VOD.length,VOD,"");
        BrowserHlsPlan.Playlist linked=BrowserHlsTransfer.inspect(ENTRY,tracks,RUN,true);
        BrowserHlsPlan.Playlist withAudio=BrowserHlsTransfer.inspectVariant(linked,linked.variants.get(0),tracks,RUN);
        require(withAudio.audio!=null&&withAudio.audio.uri.equals(defaultAudio)
                &&withAudio.audio.segments.size()==2&&tracks.opened.equals(Arrays.asList(ENTRY,VARIANT,defaultAudio)),
                "A captured quality retains its declared default audio without downloading unselected tracks");
        BrowserHlsPlan.Playlist snapshotForChoice=BrowserHlsPlan.observedMaster(ENTRY,linkedMaster,VARIANT);
        require(snapshotForChoice!=null&&BrowserHlsPlan.observedMaster(ENTRY,linkedMaster,uri("unlisted.m3u8"))==null,
                "Browser evidence must declare the exact selected variant");
        tracks.opened.clear();
        tracks.put(ENTRY,403,"text/plain",0,new byte[0],"");
        BrowserHlsPlan.Playlist observedVariant=BrowserHlsTransfer.inspectVariant(snapshotForChoice,
                snapshotForChoice.variantAt(VARIANT),tracks,RUN);
        require(tracks.opened.equals(Arrays.asList(VARIANT,defaultAudio))&&observedVariant.audio!=null,
                "A captured master skips the duplicate request and checks the selected video and audio");
        tracks.opened.clear();
        tracks.put(VARIANT,403,"text/plain",0,new byte[0],"");
        expectIo(()->BrowserHlsTransfer.inspectVariant(snapshotForChoice,snapshotForChoice.variantAt(VARIANT),tracks,RUN));
        require(tracks.opened.equals(Arrays.asList(VARIANT)),"A refused rendition stops before audio or segment requests");
        StringBuilder extensive=new StringBuilder("#EXTM3U\n");
        String comment="#"+"a".repeat(1499)+"\n";
        for(int i=0;i<200;i++)extensive.append(comment);
        extensive.append(new String(VOD,StandardCharsets.UTF_8).substring("#EXTM3U\n".length()));
        byte[] largerMedia=bytes(extensive.toString());
        tracks.put(VARIANT,200,"application/vnd.apple.mpegurl",largerMedia.length,largerMedia,"");
        require(BrowserHlsTransfer.inspect(VARIANT,tracks,RUN,true).segments.size()==2,
                "A clear, bounded playlist over 256 KiB reaches the transfer planner");

        Fake throttledClient=fixture();
        throttledClient.put(SECOND,429,"text/plain",0,new byte[0],"Retry-After: 120\r\n");
        Sink throttledStage=new Sink();
        BrowserHlsTransfer.Checkpoint savedParts=new BrowserHlsTransfer.Checkpoint();
        try{
            BrowserHlsTransfer.transfer(plan,throttledClient,throttledStage,RUN,(one,two,bytesSoFar)->{},
                    savedParts,()->false);
            throw new AssertionError("A long Retry-After should pause the transfer.");
        }catch(BrowserHlsTransfer.RateLimited limit){
            require(limit.retryMillis==120_000&&savedParts.segments==1&&!throttledStage.committed
                    &&Arrays.equals(A,throttledStage.bytes.toByteArray()),
                    "A rate limit retains the byte-exact prefix without publishing an incomplete file.");
        }

        URI observed=URI.create(ENTRY+"?expiry=fixture");
        URI imageAddress=URI.create("https://cdn.example.com/video/part=1.webp");
        Fake capturedClient=new Fake();
        byte[] signedMaster=bytes("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,NAME=\"HD\"\nsub/v.m3u8\n");
        byte[] crossOrigin=bytes("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n"+imageAddress+"\n#EXT-X-ENDLIST\n");
        capturedClient.put(observed,200,"application/vnd.apple.mpegurl",signedMaster.length,signedMaster,"Vary: Origin\r\n");
        capturedClient.put(VARIANT,200,"application/vnd.apple.mpegurl",crossOrigin.length,crossOrigin,"");
        capturedClient.put(imageAddress,200,"image/webp",A.length,A,"");
        BrowserHlsPlan.Playlist observedMaster=BrowserHlsTransfer.inspect(observed,capturedClient,RUN,true);
        BrowserHlsPlan.Playlist observedPlan=BrowserHlsTransfer.inspectVariant(
                observedMaster,observedMaster.variants.get(0),capturedClient,RUN);
        Sink observedStage=new Sink();
        BrowserHlsTransfer.save(observedPlan,capturedClient,observedStage,RUN,(done,total,size)->{});
        require(observedStage.committed&&Arrays.equals(A,observedStage.bytes.toByteArray()),
                "captured cross-origin media keeps its exact transport bytes despite an inaccurate MIME type");
        capturedClient.put(imageAddress,200,"text/plain",A.length,A,"");
        Sink genericStage=new Sink();
        BrowserHlsTransfer.save(observedPlan,capturedClient,genericStage,RUN,(done,total,size)->{});
        require(genericStage.committed&&Arrays.equals(A,genericStage.bytes.toByteArray()),
                "captured media is validated by its packet bytes even with a generic response type");
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        require(javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(1,1,java.awt.image.BufferedImage.TYPE_INT_ARGB),
                "PNG",png),"fixture has a valid PNG prefix");
        byte[] framed=concat(concat(png.toByteArray(),new byte[135]),A);
        capturedClient.put(imageAddress,200,"image/png",framed.length,framed,"");
        Sink unwrapped=new Sink();
        BrowserHlsTransfer.save(observedPlan,capturedClient,unwrapped,RUN,(done,total,size)->{});
        require(unwrapped.committed&&Arrays.equals(A,unwrapped.bytes.toByteArray()),
                "valid PNG prefix and padding are dropped while every transport packet is preserved");
        BrowserDownloadProtocol.Head streamedHeader=BrowserDownloadProtocol.readHead(new ByteArrayInputStream(
                bytes("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Type: image/png\r\nSet-Cookie: ignored=1\r\n\r\n")));
        byte[] wire=concat(concat(bytes(Integer.toHexString(framed.length)+"\r\n"),framed),bytes("\r\n0\r\n\r\n"));
        ByteArrayOutputStream streamedSegment=new ByteArrayOutputStream();
        long streamedLength=BrowserHlsEnvelope.copyStreamedSegment(BrowserDownloadProtocol.chunkedMediaBody(
                streamedHeader,new ByteArrayInputStream(wire),RUN),streamedSegment,RUN);
        require(streamedLength==A.length&&Arrays.equals(A,streamedSegment.toByteArray()),
                "HTTP framing and image envelope are removed without changing the MPEG-TS bytes");
        URI redirectedFile=URI.create("https://other.example.com/video/part=2?signature=fixture");
        Fake redirectClient=new Fake();
        redirectClient.put(imageAddress,302,"text/plain",0,new byte[0],"Location: "+redirectedFile+"\r\n");
        redirectClient.put(redirectedFile,200,"image/png",framed.length,framed,"");
        Sink redirectedStage=new Sink();
        BrowserHlsTransfer.save(observedPlan,BrowserHlsTransfer.followPublicRedirects(redirectClient),
                redirectedStage,RUN,(done,total,size)->{});
        require(redirectClient.opened.equals(Arrays.asList(imageAddress,redirectedFile))&&redirectClient.closed==2
                &&Arrays.equals(A,redirectedStage.bytes.toByteArray()),"verified redirect preserves original transport packets");
        URI moved=URI.create("https://other.example.com/new/index.m3u8");
        Fake movedPlaylist=new Fake();
        movedPlaylist.put(observed,307,"text/plain",0,new byte[0],"Location: "+moved+"\r\n");
        movedPlaylist.put(moved,200,"application/vnd.apple.mpegurl",signedMaster.length,signedMaster,"");
        BrowserHlsPlan.Playlist movedPlan=BrowserHlsTransfer.inspect(observed,
                BrowserHlsTransfer.followPublicRedirects(movedPlaylist),RUN,true);
        require(moved.equals(movedPlan.uri)&&moved.resolve("sub/v.m3u8").equals(movedPlan.variants.get(0).uri),
                "relative renditions use the final playlist address");
        for(String target:new String[]{imageAddress.toString(),"https://127.0.0.1/private","http://cdn.example.com/clear"}){
            Fake blockedRedirect=new Fake();
            blockedRedirect.put(imageAddress,302,"text/plain",0,new byte[0],"Location: "+target+"\r\n");
            expectIo(()->BrowserHlsTransfer.followPublicRedirects(blockedRedirect).open(imageAddress,RUN));
            require(blockedRedirect.opened.size()==1&&blockedRedirect.closed==1,"unsafe redirect makes no second request");
        }
        Fake chunkedFixture=new Fake();
        chunkedFixture.putChunked(observed,signedMaster);
        chunkedFixture.put(VARIANT,200,"application/vnd.apple.mpegurl",crossOrigin.length,crossOrigin,"");
        chunkedFixture.put(imageAddress,200,"image/png",framed.length,framed,"");
        BrowserHlsPlan.Playlist chunkedMaster=BrowserHlsTransfer.inspect(observed,chunkedFixture,RUN,true);
        BrowserHlsPlan.Playlist chunkedPlan=BrowserHlsTransfer.inspectVariant(
                chunkedMaster,chunkedMaster.variants.get(0),chunkedFixture,RUN);
        Sink chunkedStage=new Sink();
        BrowserHlsTransfer.save(chunkedPlan,chunkedFixture,chunkedStage,RUN,(done,total,size)->{});
        require(chunkedStage.committed&&Arrays.equals(A,chunkedStage.bytes.toByteArray())
                &&chunkedFixture.closed==3,"chunked master uses the real media path and saves exact packet bytes");
        chunkedFixture.put(observed,403,"text/html",0,new byte[0],"Transfer-Encoding: chunked\r\n");
        try{
            BrowserHlsTransfer.inspect(observed,chunkedFixture,RUN,true);
            throw new AssertionError("forbidden response was accepted");
        }catch(BrowserDownloadProtocol.Rejected refused){
            require(refused.status==403&&chunkedFixture.closed==4,"HTTP denial closes without reading or decoding a body");
        }
        byte[] corruptPrefix=framed.clone();
        corruptPrefix[29]^=1;
        capturedClient.put(imageAddress,200,"image/png",corruptPrefix.length,corruptPrefix,"");
        assertRollback(observedPlan,capturedClient,new Sink(),RUN,(done,total,size)->{});
        capturedClient.put(imageAddress,200,"image/png",png.size(),png.toByteArray(),"");
        assertRollback(observedPlan,capturedClient,new Sink(),RUN,(done,total,size)->{});
        capturedClient.put(imageAddress,200,"image/webp",A.length,new byte[A.length],"");
        assertRollback(observedPlan,capturedClient,new Sink(),RUN,(done,total,size)->{});
        for(String address:new String[]{"https://127.0.0.1/x","https://user@cdn.example.com/x","http://cdn.example.com/x"})
            require(BrowserHlsPlan.capturedAddress(URI.create(address))==null,"captured transport rejects unsafe addresses");

        Fake malformedRoot=fixture();
        malformedRoot.put(ENTRY,302,"application/vnd.apple.mpegurl",0,new byte[0],"Location: https://other.example.com/a.m3u8\r\n");
        expectIo(()->BrowserHlsTransfer.inspect(ENTRY,malformedRoot,RUN));
        require(malformedRoot.opened.equals(Arrays.asList(ENTRY))&&malformedRoot.closed==1,"redirect to any host is never followed");
        Fake truncated=fixture();
        truncated.put(ENTRY,200,"application/vnd.apple.mpegurl",MASTER.length+7,MASTER,"");
        expectIo(()->BrowserHlsTransfer.inspect(ENTRY,truncated,RUN));
        require(truncated.closed==1,"truncated playlist socket is released");
        Fake bad=fixture();
        bad.put(SECOND,302,"video/mp2t",0,new byte[0],"Location: https://media.example.com/public/copy.ts\r\n");
        assertRollback(plan,bad,new Sink(),RUN,(a,b,c)->{});
        require(bad.opened.equals(Arrays.asList(FIRST,SECOND)),"same-origin media redirect was not followed");
        bad=fixture();
        bad.put(SECOND,200,"video/mp2t",B.length+188,B,"");
        assertRollback(plan,bad,new Sink(),RUN,(a,b,c)->{});
        bad=fixture();
        bad.put(SECOND,200,"video/mp2t",B.length,B,"Set-Cookie: guarded=1\r\n");
        assertRollback(plan,bad,new Sink(),RUN,(a,b,c)->{});
        bad=fixture();
        byte[] scramble=A.clone();
        scramble[scramble.length-188+3]=(byte)0x90;
        bad.put(FIRST,200,"video/mp2t",scramble.length,scramble,"");
        assertRollback(plan,bad,new Sink(),RUN,(a,b,c)->{});
        require(bad.opened.equals(Arrays.asList(FIRST)),"bad packet late in first segment prevents next request");
        int tail=A.length-188;
        byte[] padding=A.clone();
        padding[tail+1]=0x1f;
        padding[tail+2]=(byte)0xff;
        padding[tail+3]=0x35;
        padding[tail+4]=(byte)183;
        byte[] canonical=padding.clone();
        canonical[tail+3]=0x15;
        Arrays.fill(canonical,tail+4,canonical.length,(byte)0xff);
        for(int mode:new int[]{0x25,0x35}){
            padding[tail+3]=(byte)mode;
            padding[tail+4]=(byte)(mode==0x25?182:183);
            Fake padded=fixture();
            padded.put(FIRST,200,"video/mp2t",padding.length,padding,"");
            Sink paddedStage=new Sink();
            BrowserHlsTransfer.Checkpoint mark=new BrowserHlsTransfer.Checkpoint();
            require(!BrowserHlsTransfer.transfer(plan,padded,paddedStage,RUN,(n,t,s)->{},mark,()->mark.segments==1)
                    &&mark.bytes==A.length&&Arrays.equals(canonical,paddedStage.bytes.toByteArray()),
                    "malformed clear null stuffing is replaced in place, without altering media bytes");
            BrowserHlsTransfer.verifyPrefix(plan,padded,new ByteArrayInputStream(canonical),mark,RUN);
            require(BrowserHlsTransfer.transfer(plan,padded,paddedStage,RUN,(n,t,s)->{},mark,()->false)
                    &&Arrays.equals(concat(canonical,B),paddedStage.bytes.toByteArray()),"normalized prefix resumes exactly");
        }
        byte[] mistagged=A.clone();
        mistagged[tail+1]=0x01;
        mistagged[tail+2]=0x00;
        mistagged[tail+3]=0x35;
        mistagged[tail+4]=(byte)183;
        mistagged[tail+5]=0x10; // PCR flag; the timing bytes must be preserved.
        mistagged[tail+10]=0x7e;
        Arrays.fill(mistagged,tail+12,mistagged.length,(byte)0xff);
        byte[] corrected=mistagged.clone();
        corrected[tail+3]=0x25;
        Fake noPayload=fixture();
        noPayload.put(FIRST,200,"video/mp2t",mistagged.length,mistagged,"");
        Sink noPayloadStage=new Sink();
        BrowserHlsTransfer.Checkpoint noPayloadMark=new BrowserHlsTransfer.Checkpoint();
        require(!BrowserHlsTransfer.transfer(plan,noPayload,noPayloadStage,RUN,(n,t,s)->{},noPayloadMark,()->noPayloadMark.segments==1)
                &&noPayloadMark.bytes==A.length&&Arrays.equals(corrected,noPayloadStage.bytes.toByteArray()),
                "repair clears only the spurious payload-present bit, preserving the PCR and neighbors");
        BrowserHlsTransfer.verifyPrefix(plan,noPayload,new ByteArrayInputStream(corrected),noPayloadMark,RUN);
        require(BrowserHlsTransfer.transfer(plan,noPayload,noPayloadStage,RUN,(n,t,s)->{},noPayloadMark,()->false)
                &&Arrays.equals(concat(corrected,B),noPayloadStage.bytes.toByteArray()),"repaired packet resumes byte-for-byte");
        mistagged[tail+4]=(byte)184;
        Fake overrun=fixture();
        overrun.put(FIRST,200,"video/mp2t",mistagged.length,mistagged,"");
        assertRollback(plan,overrun,new Sink(),RUN,(n,t,s)->{});
        for(int[] flags:new int[][]{{0x41,0xff,0x35},{0x1f,0xfe,0x25},{0x5f,0xff,0x35},
                {0x9f,0xff,0x35},{0x1f,0xff,0xb5},{0x1f,0xff,0x05}}){
            byte[] invalid=padding.clone();
            invalid[tail+1]=(byte)flags[0];
            invalid[tail+2]=(byte)flags[1];
            invalid[tail+3]=(byte)flags[2];
            if(flags[2]==0x25)invalid[tail+4]=(byte)182;
            Fake refused=fixture();
            refused.put(FIRST,200,"video/mp2t",invalid.length,invalid,"");
            assertRollback(plan,refused,new Sink(),RUN,(n,t,s)->{});
        }
        AtomicBoolean stop=new AtomicBoolean();
        Fake interrupted=fixture();
        assertRollback(plan,interrupted,new Sink(),()->{
            if(stop.get())throw new InterruptedIOException("fixture cancel");
        },(n,t,s)->{
            if(n==1)stop.set(true);
        });
        require(interrupted.opened.equals(Arrays.asList(FIRST)),"cancel does not contact another segment");
        Sink invalidOutput=new Sink();
        invalidOutput.badContainer=true;
        assertRollback(plan,fixture(),invalidOutput,RUN,(a,b,c)->{});
        Sink failPublish=new Sink();
        failPublish.badPublish=true;
        assertRollback(plan,fixture(),failPublish,RUN,(a,b,c)->{});
        Sink failDuringWrite=new Sink();
        failDuringWrite.badWrite=true;
        assertRollback(plan,fixture(),failDuringWrite,RUN,(a,b,c)->{});
        for(String unsafe:new String[]{"http://media.example.com/public/clip.ts","https://127.0.0.1/clip.ts",
                "https://user@media.example.com/public/clip.ts","https://media.example.com/public/clip.ts?q=credential"}){
            expectIo(()->BrowserHlsTransfer.publicClient(s->{
                throw new AssertionError("an unsafe address must not open a socket");
            }).open(URI.create(unsafe),RUN));
        }
        String request=new String(BrowserDownloadProtocol.request(FIRST,0,null),StandardCharsets.US_ASCII);
        require(!request.contains("Cookie:")&&!request.contains("Authorization:")&&!request.contains("Range:")
                &&request.startsWith("GET /public/sub/first.ts HTTP/1.1\r\n"),"wire sends anonymous GET, no resume or session replay");
        System.out.println("PASS "+checks+" offline HLS inspection, transfer, progress, and transactional rollback checks");
    }

    private static void parallelDataPause(BrowserHlsPlan.Playlist plan)throws Exception{
        BrowserDownloadDataBudget meter=new BrowserDownloadDataBudget(new BrowserDownloadDataBudget.Store(){
            @Override public BrowserDownloadDataBudget.Snapshot read(){return null;}
            @Override public void write(BrowserDownloadDataBudget.Snapshot snapshot){}
        },()->new BrowserDownloadDataBudget.Limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD,1),()->1L);
        try(java.io.InputStream first=meter.meter("hls",new ByteArrayInputStream(new byte[]{1}),RUN)){
            require(first.read()==1,"HLS data cap fixture consumes its first response byte");
        }
        java.util.concurrent.atomic.AtomicInteger requests=new java.util.concurrent.atomic.AtomicInteger();
        BrowserHlsTransfer.Client capped=(uri,gate)->{
            requests.incrementAndGet();
            meter.checkBeforeConnect("hls");
            throw new AssertionError("opened a connection after the data cap");
        };
        Sink stage=new Sink();
        BrowserHlsTransfer.Checkpoint boundary=new BrowserHlsTransfer.Checkpoint();
        try{
            BrowserHlsTransfer.transfer(plan,capped,stage,RUN,(a,b,c)->{},boundary,()->false,true);
            throw new AssertionError("HLS parallel did not report its download data pause");
        }catch(BrowserDownloadDataBudget.LimitExceeded expected){
            require(requests.get()<=plan.segments.size()&&boundary.segments==0&&!stage.committed,
                    "parallel data cap propagates without a streaming retry or publication");
        }
    }

    private static void assertRollback(BrowserHlsPlan.Playlist plan,Fake client,Sink sink,
            BrowserDownloadProtocol.Gate gate,BrowserHlsTransfer.Progress progress)throws Exception{
        expectIo(()->BrowserHlsTransfer.save(plan,client,sink,gate,progress));
        require(sink.discarded&&!sink.committed&&sink.bytes.size()==0
                &&client.closed==client.opened.size(),"failed transaction closes all connections and discards private bytes");
    }

    private static final class Fake implements BrowserHlsTransfer.Client {
        private final Map<URI,byte[]> replies=new HashMap<>();
        final List<URI> opened=new ArrayList<>();
        int closed;
        void put(URI uri,int status,String mime,int length,byte[] body,String headers){
            replies.put(uri,concat(bytes("HTTP/1.1 "+status+" Fixture\r\nContent-Length: "+length
                    +"\r\nContent-Type: "+mime+"\r\n"+headers+"\r\n"),body));
        }
        void putChunked(URI uri,byte[] body){
            replies.put(uri,concat(concat(bytes("HTTP/1.1 200 Fixture\r\nContent-Type: application/vnd.apple.mpegurl\r\n"
                    +"Transfer-Encoding: chunked\r\n\r\n"+Integer.toHexString(body.length)+"\r\n"),body),
                    bytes("\r\n0\r\n\r\n")));
        }
        @Override public BrowserHlsTransfer.Response open(URI uri,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            opened.add(uri);
            byte[] reply=replies.get(uri);
            if(reply==null)throw new AssertionError("unexpected request");
            ByteArrayInputStream wire=new ByteArrayInputStream(reply);
            return new BrowserHlsTransfer.Response(BrowserDownloadProtocol.readHead(wire),wire,()->{closed++;wire.close();});
        }
    }

    private static final class Sink implements BrowserHlsTransfer.Stage {
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        boolean verified,committed,discarded,closed,badContainer,badPublish,badWrite;
        @Override public OutputStream beginAt(long offset)throws IOException{
            if(bytes.size()!=offset)throw new IOException("fixture checkpoint mismatch");
            return begin();
        }
        @Override public OutputStream begin(){return new OutputStream(){
            @Override public void write(int b)throws IOException{if(badWrite)throw new IOException("fixture write failure");bytes.write(b);}
            @Override public void write(byte[] b,int from,int len)throws IOException{
                if(badWrite)throw new IOException("fixture write failure");
                bytes.write(b,from,len);
            }
            @Override public void close(){closed=true;}
        };}
        @Override public void verify(long count,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            if(!closed||bytes.size()!=count||badContainer||count%188!=0)throw new IOException("fixture validation");
            verified=true;
        }
        @Override public void publish(long count,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            if(!verified||bytes.size()!=count||badPublish)throw new IOException("fixture commit failure");
            committed=true;
        }
        @Override public void discard(){discarded=true;bytes.reset();}
    }
    private static Fake fixture(){
        Fake fake=new Fake();
        fake.put(ENTRY,200,"application/vnd.apple.mpegurl",MASTER.length,MASTER,"");
        fake.put(VARIANT,200,"audio/mpegurl",VOD.length,VOD,"");
        fake.put(FIRST,200,"video/mp2t",A.length,A,"");
        fake.put(SECOND,200,"video/mp2t",B.length,B,"");
        return fake;
    }

    private static byte[] packets(int n,int value){
        byte[] packet=new byte[n*188];
        Arrays.fill(packet,(byte)value);
        for(int i=0;i<n;i++){packet[i*188]=0x47;packet[i*188+3]=(byte)(0x10+i%16);}
        return packet;
    }

    private static byte[] concat(byte[] left,byte[] right){
        byte[] joined=Arrays.copyOf(left,left.length+right.length);
        System.arraycopy(right,0,joined,left.length,right.length);
        return joined;
    }
    private static byte[] bytes(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static URI uri(String path){return URI.create("https://media.example.com/public/"+path);}
    private interface Check {void run()throws Exception;}
    private static void expectIo(Check action)throws Exception{
        try{action.run();throw new AssertionError("expected refusal");}catch(IOException expected){checks++;}
    }
    private static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);checks++;}
}
