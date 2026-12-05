package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

public final class BrowserDownloadProtocolTest {
    private static int checks;
    private static final String BASE="Content-Length: 10\r\nAccept-Ranges: bytes\r\nETag: \"v1\"\r\n";
    private static final String RANGE="Content-Length: 6\r\nContent-Range: bytes 4-9/10\r\nETag: \"v1\"\r\n";
    public static void main(String[] args)throws Exception{
        addresses();rules();capturedVideo();pauseAndResume();checkOverlap();
        System.out.println("PASS "+checks+" browser direct download checks");
    }
    private static void capturedVideo()throws Exception{
        URI ordinary=URI.create("https://cdn.example.com/report.zip");
        String agent="Fixture Browser";
        String request=new String(BrowserDownloadProtocol.request(ordinary,0,null,agent),StandardCharsets.US_ASCII);
        String part=new String(BrowserDownloadProtocol.rangeRequest(ordinary,null,
                new BrowserDownloadProtocol.Identity(10,"\"v1\""),0,4,agent),StandardCharsets.US_ASCII);
        check(request.contains("User-Agent: Fixture Browser\r\n")&&part.contains("User-Agent: Fixture Browser\r\n"),
                "Browser download user agent matches on initial and parallel range requests");
        String unsafe=new String(BrowserDownloadProtocol.request(ordinary,0,null,"Browser\r\nCookie: x"),StandardCharsets.US_ASCII);
        check(unsafe.contains("User-Agent: Anything-Downloads/1.0\r\n")&&!unsafe.contains("Cookie:"),
                "Invalid user agent cannot add request headers");
        URI source=URI.create("https://cdn.example.com/clip.mp4?expiry=fixture&signature=a%2Fb");
        BrowserDownloadProtocol.PlaybackContext context=new BrowserDownloadProtocol.PlaybackContext(
                URI.create("https://player.example.com/page?session=hidden"),"Fixture Browser");
        String wire=new String(BrowserDownloadProtocol.capturedRequest(source,context,true,0,null),
                StandardCharsets.US_ASCII);
        check(wire.startsWith("GET /clip.mp4?expiry=fixture&signature=a%2Fb HTTP/1.1\r\n")
                &&wire.contains("Range: bytes=0-")&&wire.contains("Referer: https://player.example.com/\r\n")
                &&!wire.contains("session=")&&!wire.contains("Cookie:")&&!wire.contains("Authorization:"),
                "only the selected file query and browser origin are sent");
        BrowserDownloadProtocol.PlaybackContext observedReferer=new BrowserDownloadProtocol.PlaybackContext(
                URI.create("https://player.example.com"),agent,URI.create("https://player.example.com/watch/title?secret=fixture#chapter"));
        String sameSite=new String(BrowserDownloadProtocol.capturedRequest(
                URI.create("https://player.example.com/quality.m3u8"),observedReferer,false,0,null),StandardCharsets.US_ASCII);
        String crossSite=new String(BrowserDownloadProtocol.capturedRequest(source,observedReferer,true,0,null),
                StandardCharsets.US_ASCII);
        check(sameSite.contains("Referer: https://player.example.com/watch/title\r\n")&&!sameSite.contains("secret=")
                &&crossSite.contains("Referer: https://player.example.com/\r\n")&&!crossSite.contains("/watch/"),
                "Only the same origin receives the observed page path, with its query and fragment removed");
        reject(()->BrowserDownloadProtocol.capturedRequest(source,context,true,0,"\"a\r\nb\""),"reject a forged validator");
        String headers="Content-Type: video/mp4\r\nContent-Range: bytes 0-9/10\r\nVary: Origin\r\n";
        String metadata=new String(BrowserDownloadProtocol.capturedMetadataRequest(source,context),StandardCharsets.US_ASCII);
        check(metadata.startsWith("HEAD /clip.mp4?")&&!metadata.contains("Range:"),
                "Metadata requests do not download the video body or request a range");
        String sizeProbe=new String(BrowserDownloadProtocol.capturedSizeRangeRequest(source,context),StandardCharsets.US_ASCII);
        check(sizeProbe.startsWith("GET /clip.mp4?")&&sizeProbe.contains("Range: bytes=0-0\r\n"),
                "File-size fallback asks for just one byte");
        check(BrowserDownloadProtocol.mediaRangeLength(head(206,"Content-Length: 1\r\n"
                +"Content-Range: bytes 0-0/7123\r\nContent-Type: video/mp4\r\n"),false)==7123
                &&BrowserDownloadProtocol.mediaRangeLength(head(206,"Content-Length: 1\r\n"
                +"Content-Range: bytes 7-7/7123\r\nContent-Type: video/mp4\r\n"),false)==-1,
                "File-size fallback requires the exact requested range and uses the total object length");
        check(BrowserDownloadProtocol.redirectTarget(ordinary,"/delivery/file.mp4?sig=abc",true)
                        .equals(URI.create("https://cdn.example.com/delivery/file.mp4?sig=abc"))
                &&BrowserDownloadProtocol.redirectTarget(ordinary,"//media.example.org/file.mp4",true)
                        .equals(URI.create("https://media.example.org/file.mp4")),
                "Verified HTTPS redirects preserve the destination and exact query");
        reject(()->BrowserDownloadProtocol.redirectTarget(ordinary,"http://cdn.example.com/clip.mp4",true),
                "A direct capture cannot downgrade an HTTPS redirect");
        reject(()->BrowserDownloadProtocol.redirectTarget(ordinary,"https://127.0.0.1/media.mp4",true),
                "A direct capture cannot redirect to a private address");
        reject(()->BrowserDownloadProtocol.redirectTarget(ordinary,"https://user@cdn.example.com/media.mp4",true),
                "A direct capture cannot redirect with credentials");
        check(BrowserDownloadProtocol.initialVideo(head(200,BASE+"Content-Type: video/webm\r\n")).length==10
                &&BrowserDownloadProtocol.mediaMimeForName("recording.m4a").equals("audio/mp4"),
                "The managed reader recognizes supported native containers independent of filename");
        check(BrowserDownloadProtocol.mediaLength(head(200,BASE+"Content-Type: video/mp4\r\n"),false)==10
                &&BrowserDownloadProtocol.mediaLength(head(206,BASE+headers),false)==-1
                &&BrowserDownloadProtocol.mediaLength(head(200,BASE+"Content-Type: text/html\r\n"),false)==-1,
                "Only a whole response with a matching media type establishes size");
        check(BrowserDownloadProtocol.initialSubtitle(head(200,"Content-Length: 7\r\nContent-Type: text/vtt\r\n")).length==7
                &&BrowserDownloadProtocol.isWebVtt("WEBVTT\n".getBytes(StandardCharsets.UTF_8))
                &&BrowserDownloadProtocol.isWebVtt("\uFEFFWEBVTT\r\n".getBytes(StandardCharsets.UTF_8))
                &&!BrowserDownloadProtocol.isWebVtt("<html>denied".getBytes(StandardCharsets.UTF_8)),
                "Signed subtitle path still checks MIME, length and WebVTT prefix");
        reject(()->BrowserDownloadProtocol.initialSubtitle(head(200,"Content-Length: 7\r\nContent-Type: text/html\r\n")),
                "HTML or login body cannot be saved as a captured subtitle");
        check(BrowserDownloadProtocol.initialVideo(head(206,BASE+headers)).length==10,"complete first range is a full file");
        reject(()->BrowserDownloadProtocol.initialVideo(head(206,BASE+headers.replace("0-9/10","0-9/20"))),"reject truncated range");
        reject(()->BrowserDownloadProtocol.initialVideo(head(206,BASE+headers.replace("video/mp4","text/html"))),"reject HTML");
        reject(()->BrowserDownloadProtocol.initialVideo(head(302,BASE+headers)),"reject redirect");
    }
    private static void addresses()throws Exception{
        for(String value:new String[]{"127.0.0.1","10.0.0.1","192.168.1.5","172.31.0.1","169.254.3.0",
                "100.64.0.1","198.18.0.5","203.0.113.2","255.255.255.255","::1","fc00::1","fe80::7",
                "::ffff:192.168.0.3","2001:db8::45","2002:808:808::1","64:ff9b::1","3fff::1"})
            check(!BrowserDownloadProtocol.publicAddress(InetAddress.getByName(value)),"reject special/local IP "+value);
        check(BrowserDownloadProtocol.publicAddress(InetAddress.getByName("8.8.8.8")),"public v4");
        check(BrowserDownloadProtocol.publicAddress(InetAddress.getByName("2606:4700::1111")),"public v6");
        for(String address:new String[]{"http://example.com/file","https://user:pw@example.com/file",
                "https://example.com/file?secret=token","https://example.com/file#fragment","https://127.0.0.1/file"})
            check(BrowserDownloadProtocol.direct(address)==null,"do not accept non-public or credential-bearing link");
        URI safe=BrowserDownloadProtocol.direct("https://example.com/a%20b.zip");
        String request=new String(BrowserDownloadProtocol.request(safe,4,"\"v1\""),StandardCharsets.US_ASCII);
        check(request.startsWith("GET /a%20b.zip HTTP/1.1\r\nHost: example.com\r\n")
                &&request.contains("\r\nRange: bytes=4-\r\nIf-Range: \"v1\"\r\n")
                &&!request.contains("Cookie:")&&!request.contains("Authorization:")&&!request.contains("Referer:"),
                "explicit range and validator; no browser headers");
        check(new String(BrowserDownloadProtocol.request(safe,0,"\"v1\""),StandardCharsets.US_ASCII)
                .contains("Range: bytes=0-"),"resuming a small partial is still a range request");
        reject(()->BrowserDownloadProtocol.request(safe,2,"W/\"v1\""),"weak validator in wire request");
        reject(()->BrowserDownloadProtocol.request(safe,2,"\"a\r\nb\""),"no control injection");
        reject(()->BrowserDownloadProtocol.request(URI.create("https://example.com//path"),0,null),"no ambiguous origin path");
    }
    private static void rules()throws Exception{
        BrowserDownloadProtocol.Identity proof=BrowserDownloadProtocol.initial(head(200,BASE));
        check(proof.length==10&&proof.canPause(),"known strong validator and declared range");
        check(!BrowserDownloadProtocol.initial(head(200,BASE.replace("\"v1\"","W/\"v1\""))).canPause(),"weak tag download cannot pause");
        check(!BrowserDownloadProtocol.initial(head(200,BASE.replace("Accept-Ranges: bytes\r\n",""))).canPause(),"server without range cannot pause");
        check(!BrowserDownloadProtocol.initial(head(200,BASE.replace("ETag: \"v1\"\r\n",""))).canPause(),"missing identity cannot pause");
        check(BrowserDownloadProtocol.initial(head(200,"Content-Length: 0\r\n")).length==0,"empty file exact length");
        BrowserDownloadProtocol.resumed(head(206,RANGE),proof,4);checks++;
        String partRequest=new String(BrowserDownloadProtocol.rangeRequest(
                URI.create("https://example.com/download.zip"),null,proof,4,6),StandardCharsets.US_ASCII);
        check(partRequest.contains("Range: bytes=4-6\r\n")&&partRequest.contains("If-Range: \"v1\"\r\n"),
                "Parallel requests send an exact range and the same strong ETag");
        String partHeaders="Content-Length: 3\r\nContent-Range: bytes 4-6/10\r\nETag: \"v1\"\r\n";
        BrowserDownloadProtocol.validateRangePart(head(206,partHeaders),proof,4,6,false);checks++;
        reject(()->BrowserDownloadProtocol.validateRangePart(head(200,partHeaders),proof,4,6,false),"server ignored range");
        reject(()->BrowserDownloadProtocol.validateRangePart(head(206,partHeaders.replace("4-6","5-7")),proof,4,6,false),
                "parallel chunk positions must match");
        reject(()->BrowserDownloadProtocol.validateRangePart(head(206,partHeaders.replace("v1","v2")),proof,4,6,false),
                "changed content identity must stop assembly");
        for(int status:new int[]{206,302,401,403,404,407,500})
            reject(()->BrowserDownloadProtocol.initial(head(status,BASE)),"initial state "+status);
        for(int status:new int[]{200,301,304,416})
            reject(()->BrowserDownloadProtocol.resumed(head(status,RANGE),proof,4),"must not append status "+status);
        for(String line:new String[]{"Content-Range: bytes 5-9/10","Content-Range: bytes 4-8/10",
                "Content-Range: bytes 4-9/11","Content-Range: items 4-9/10","Content-Range: bytes 4-9/*",
                "Content-Range: bytes 4-9/10, 9-10/10","Content-Range: bytes 4-9/1000000000000"})
            reject(()->BrowserDownloadProtocol.resumed(head(206,RANGE.replace("Content-Range: bytes 4-9/10",line)),proof,4),line);
        reject(()->BrowserDownloadProtocol.resumed(head(206,RANGE.replace("\"v1\"","\"changed\"")),proof,4),"changed ETag");
        reject(()->BrowserDownloadProtocol.resumed(head(206,RANGE.replace("Content-Length: 6","Content-Length: 5")),proof,4),"wrong length");
        reject(()->BrowserDownloadProtocol.initial(head(200,BASE+"Content-Length: 10\r\n")),"duplicate length even identical");
        reject(()->BrowserDownloadProtocol.initial(head(200,BASE+"ETag: \"v1\"\r\n")),"duplicate ETag");
        for(String line:new String[]{"Content-Encoding: gzip","Transfer-Encoding: chunked","Content-Type: multipart/byteranges",
                "Set-Cookie: session=value","WWW-Authenticate: Basic","Vary: Authorization","Vary: Cookie","Vary: *"})
            reject(()->BrowserDownloadProtocol.initial(head(200,BASE+line+"\r\n")),line);
        check(BrowserDownloadProtocol.initial(head(200,"Content-Length: 5000000000\r\n")).length==5_000_000_000L,
                "A 5 GB direct response uses full-width byte counters.");
        reject(()->BrowserDownloadProtocol.initial(head(200,"Content-Length: 5000000001\r\n")),"hard byte cap");
        reject(()->BrowserDownloadProtocol.initial(head(200,"")),"unknown size");
        try{
            BrowserDownloadProtocol.initial(head(403,"Transfer-Encoding: chunked\r\n"));
            throw new AssertionError("Forbidden response accepted");
        }catch(BrowserDownloadProtocol.Rejected expected){
            check(expected.status==403&&expected.canRefresh()&&expected.refreshMessage().contains("HTTP 403")
                    &&!expected.refreshMessage().contains("expired"),"denial is not mistaken for framing or link expiry");
        }
        try{
            BrowserDownloadProtocol.initial(head(200,"Transfer-Encoding: chunked\r\n"));
            throw new AssertionError("Unsupported framing accepted");
        }catch(BrowserDownloadProtocol.Rejected expected){
            check(expected.status==0&&expected.getMessage().contains("fixed-length"),
                    "successful response with unsupported framing has its own explanation");
        }
        String chunked="Transfer-Encoding: chunked\r\n";
        byte[] framing="4\r\n#EXT\r\n3\r\nM3U\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        check(Arrays.equals(BrowserDownloadProtocol.readChunkedPlaylist(head(200,chunked),
                new ByteArrayInputStream(framing),7,()->{}),"#EXTM3U".getBytes(StandardCharsets.US_ASCII)),
                "bounded public playlist decodes exactly");
        check(Arrays.equals(BrowserDownloadProtocol.readChunkedPlaylist(head(200,chunked+"Set-Cookie: ignored=x\r\n"),
                new ByteArrayInputStream(framing),7,()->{}),"#EXTM3U".getBytes(StandardCharsets.US_ASCII)),
                "a cookie on an anonymous media response does not affect payload decoding");
        for(String invalid:new String[]{chunked+"Content-Length: 7\r\n",
                chunked+"Vary: Cookie\r\n",chunked+"Transfer-Encoding: chunked\r\n",
                chunked+"Content-Range: bytes 0-6/7\r\n", "Transfer-Encoding: gzip, chunked\r\n"}){
            reject(()->BrowserDownloadProtocol.readChunkedPlaylist(head(200,invalid),
                    new ByteArrayInputStream(framing),7,()->{}),"chunked playlist refuses ambiguous or stateful headers");
        }
        reject(()->BrowserDownloadProtocol.readChunkedPlaylist(head(200,chunked),
                new ByteArrayInputStream(framing),6,()->{}),"chunked playlist obeys decoded size bound");
        reject(()->BrowserDownloadProtocol.readChunkedPlaylist(head(206,chunked),
                new ByteArrayInputStream(framing),7,()->{}),"chunked partial responses are refused");
        reject(()->BrowserDownloadProtocol.readChunkedPlaylist(head(403,chunked),
                new ByteArrayInputStream(framing),7,()->{}),"chunked permission denial stays a denial");
        reject(()->BrowserDownloadProtocol.readChunkedPlaylist(head(200,chunked),
                new ByteArrayInputStream("1\r\nx\r\n0\r\nX-Trailer: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII)),
                7,()->{}),"trailers are refused");

        reject(()->BrowserDownloadProtocol.readHead(new ByteArrayInputStream(("HTTP/1.1 200 OK\n\n").getBytes(StandardCharsets.US_ASCII))),"lone LF header");
        char[] huge=new char[4100];Arrays.fill(huge,'x');
        reject(()->head(200,"X-Large: "+new String(huge)+"\r\n"),"oversized header rejected before body");
    }
    private static void pauseAndResume()throws Exception{
        BrowserDownloadProtocol.Identity proof=BrowserDownloadProtocol.initial(head(200,BASE));
        Path path=Files.createTempFile("browser-protocol-synthetic",".part");
        byte[] content="0123456789".getBytes(StandardCharsets.US_ASCII);
        try(RandomAccessFile stage=new RandomAccessFile(path.toFile(),"rw")){
            long[] seen={0};
            FilterInputStream small=new FilterInputStream(new ByteArrayInputStream(content)){
                @Override public int read(byte[] b,int off,int len)throws IOException{return super.read(b,off,Math.min(4,len));}
            };
            try{
                BrowserDownloadProtocol.append(small,stage,proof,0,()->{if(seen[0]>=4)throw new InterruptedIOException();},n->seen[0]=n);
                throw new AssertionError("Pause gate ignored");
            }catch(InterruptedIOException expected){checks++;}
            check(stage.length()==4&&seen[0]==4,"pause stops at persisted byte offset");
            reject(()->BrowserDownloadProtocol.resumed(head(200,BASE),proof,4),"validator failure leaves partial untouched");
            check(Arrays.equals(Files.readAllBytes(path),Arrays.copyOf(content,4)),"unsafe resume left original exact bytes");
            BrowserDownloadProtocol.resumed(head(206,RANGE),proof,4);
            BrowserDownloadProtocol.append(new ByteArrayInputStream(Arrays.copyOfRange(content,4,10)),stage,proof,4,()->{},n->seen[0]=n);
            check(Arrays.equals(Files.readAllBytes(path),content)&&seen[0]==10,"resume reconstructs byte-exact original");
            reject(()->BrowserDownloadProtocol.append(new ByteArrayInputStream(content),stage,proof,0,()->{},n->{}),"existing partial never overwritten");
            stage.setLength(0);
            try{BrowserDownloadProtocol.append(new ByteArrayInputStream(new byte[]{1}),stage,proof,0,()->{},n->{});
                throw new AssertionError("short body accepted");}catch(EOFException expected){checks++;}
            check(stage.length()==1,"connection loss does not masquerade as finished data");
        }finally{Files.deleteIfExists(path);}
    }
    private static void checkOverlap()throws Exception{
        long cached=BrowserDownloadProtocol.RESUME_OVERLAP+16384;
        long offset=BrowserDownloadProtocol.resumeStart(cached);
        byte[] data=new byte[(int)cached+2048];new java.util.Random(921).nextBytes(data);
        Path path=Files.createTempFile("resume-body-proof",".part");
        try(RandomAccessFile stage=new RandomAccessFile(path.toFile(),"rw")){
            stage.write(data,0,(int)cached);
            byte[] suffix=Arrays.copyOfRange(data,(int)offset,data.length);
            byte[] bad=suffix.clone();bad[113]^=34;
            reject(()->BrowserDownloadProtocol.verifySavedOverlap(new ByteArrayInputStream(bad),stage,cached,offset,()->{}),
                    "changed bytes are refused even when response headers passed");
            check(Arrays.equals(Files.readAllBytes(path),Arrays.copyOf(data,(int)cached)),"overlap validation never changes stage");
            reject(()->BrowserDownloadProtocol.verifySavedOverlap(new ByteArrayInputStream(suffix),stage,cached,offset+1,()->{}),
                    "offset must cover the prescribed overlap");
            ByteArrayInputStream exact=new ByteArrayInputStream(suffix);
            BrowserDownloadProtocol.verifySavedOverlap(exact,stage,cached,offset,()->{});
            check(exact.available()==data.length-cached,"only undownloaded response bytes remain after compare");
            BrowserDownloadProtocol.append(exact,stage,new BrowserDownloadProtocol.Identity(data.length,"\"v1\""),cached,()->{},n->{});
            check(Arrays.equals(data,Files.readAllBytes(path)),"verified overlap resumes without storing duplicate bytes");
            check(BrowserDownloadProtocol.resumeStart(4)==0,"small resume checks all saved bytes");
        }finally{Files.deleteIfExists(path);}
    }

    private static BrowserDownloadProtocol.Head head(int status,String fields)throws IOException{
        return BrowserDownloadProtocol.readHead(new ByteArrayInputStream(("HTTP/1.1 "+status+" X\r\n"+fields+"\r\n").getBytes(StandardCharsets.US_ASCII)));
    }
    private interface Test {void run()throws Exception;}
    private static void reject(Test call,String label)throws Exception{
        try{call.run();throw new AssertionError("Not rejected: "+label);}
        catch(BrowserDownloadProtocol.Rejected expected){checks++;}
    }
    private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
}
