package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class BrowserHlsPlanTest {
    private static final URI ENTRY=URI.create("https://media.example.com/demo/master.m3u8");
    private static final String HEADER="#EXTM3U\n#EXT-X-VERSION:3\n";
    private static final String MEDIA=HEADER+"#EXT-X-TARGETDURATION:8\n#EXT-X-MEDIA-SEQUENCE:428\n"
            +"#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-KEY:METHOD=NONE\n";
    private static final String MASTER=HEADER+"#EXT-X-INDEPENDENT-SEGMENTS\n"
            +"#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720,CODECS=\"avc1.4d401f,mp4a.40.2\"\n"
            +"720/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=180000,RESOLUTION=480x270,CLOSED-CAPTIONS=NONE\n270.m3u8\n";
    private static final String END="#EXT-X-ENDLIST\n";
    private static int checks;

    public static void main(String[] options)throws Exception {
        BrowserHlsPlan.Playlist master=parse(MASTER);
        require(master.isMaster()&&master.segments.isEmpty()&&master.variants.size()==2,"master variants");
        BrowserHlsPlan.Variant hd=master.variants.get(0);
        require(hd.bandwidth==1800000&&hd.width==1280&&hd.height==720
                &&"https://media.example.com/demo/720/index.m3u8".equals(hd.uri.toString()),"declared quality");
        String legacy=MASTER.replace("BANDWIDTH=1800000","PROGRAM-ID=1,BANDWIDTH=1800000");
        BrowserHlsPlan.Variant legacyHd=parse(legacy).variants.get(0);
        require(legacyHd.uri.equals(hd.uri)&&legacyHd.bandwidth==hd.bandwidth&&legacyHd.height==hd.height,
                "a legacy program identifier does not change the selected quality");
        String capturedLegacy=legacy.replace("RESOLUTION=1280x720","RESOLUTION=1280x720,NAME=\"720\"");
        require(BrowserHlsPlan.parseEntry(ENTRY,bytes(capturedLegacy),true).variants.size()==2,
                "captured legacy quality lists can include a name and program identifier");
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(legacy.replace("PROGRAM-ID=1","PROGRAM-ID=old")));
        reject(BrowserHlsPlan.Why.UNSUPPORTED,()->parse(legacy.replace("PROGRAM-ID=1","PROGRAM-ID=1,UNKNOWN=1")));
        BrowserHlsPlan.Playlist movie=BrowserHlsPlan.parseVariant(master,hd,bytes(MEDIA
                +"#EXTINF:7.9,첫 부분\none.ts\n#EXTINF:1.000001,\n/next/two.TS\n"+END));
        require(!movie.isMaster()&&movie.variants.isEmpty()&&movie.segments.size()==2
                &&movie.durationUs==8_900_001,"finite media plan preserves exact microsecond durations");
        require(movie.segments.get(0).uri.toString().endsWith("/demo/720/one.ts")
                &&movie.segments.get(1).uri.toString().endsWith("/next/two.TS"),"relative and root path resolution");
        reject(BrowserHlsPlan.Why.ADDRESS,()->BrowserHlsPlan.parseVariant(master,parse(MASTER).variants.get(0),bytes(MEDIA)));
        reject(BrowserHlsPlan.Why.UNSUPPORTED,()->BrowserHlsPlan.parseVariant(master,hd,bytes(MASTER)));
        require(parse((MEDIA+segment("a.ts")+END).replace("\n","\r\n")).segments.size()==1,"CRLF accepted");
        require(BrowserHlsPlan.candidate("HTTPS://MEDIA.example.com:443/file.M3U8").toString()
                .equals("https://media.example.com/file.M3U8"),"canonical HTTPS authority/policy");
        for(String address:new String[]{null,"","content://media.example.com/a.m3u8","https://localhost/a.m3u8",
                "https://127.0.0.1/a.m3u8","https://10.1.2.3/a.m3u8","https://host.local/a.m3u8",
                "http://media.example.com/a.m3u8","https://media.example.com:444/a.m3u8",
                "https://token@media.example.com/a.m3u8","https://media.example.com/a.m3u8?t=secret",
                "https://media.example.com/a.m3u8#x","https://media.example.com/a.m3u8?",
                "https://media.example.com/a%2Fm.m3u8","https://media.example.com/a%252e/b.m3u8",
                "https://media.example.com/a;%20/b.m3u8","https://media.example.com/a/../b.m3u8",
                "https://media.example.com//b.m3u8","https://media.example.com/a.mpd",
                "https://media.example.com/a.m3u8\u202E"})
            require(BrowserHlsPlan.candidate(address)==null,"unsafe or unsupported entry");
        for(String path:new String[]{"//media.example.com/demo/one.ts","https://alias.example.com/demo/one.ts",
                "https://media.example.com:8443/demo/one.ts","http://media.example.com/demo/one.ts",
                "https://token@media.example.com/demo/one.ts","https://192.168.1.18/demo/one.ts",
                "a.ts?token=secret","a.ts#first",".../b/../a.ts","a/%2e%2e/a.ts","a%2fb.ts","a//b.ts",
                "a.ts/","a.\rts","a.m4s","a.mp4",
                "https://media.example.com/demo/a.ts?Oauth=recorded"})
            reject(path.contains("\r")?BrowserHlsPlan.Why.FORMAT:BrowserHlsPlan.Why.ADDRESS,
                    ()->parse(MEDIA+segment(path)+END));
        reject(BrowserHlsPlan.Why.ADDRESS,()->parse(MASTER.replace("270.m3u8","//other.example.com/a.m3u8")));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(HEADER
                +"#EXT-X-STREAM-INF:BANDWIDTH=123\nhttps://MEDIA.example.com:443/demo/master.m3u8\n"));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MASTER.replace("270.m3u8","720/index.m3u8")));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MASTER.replace("BANDWIDTH=1800000","BANDWIDTH=1,BANDWIDTH=2")));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MASTER.replace("1800000","1,")));
        reject(BrowserHlsPlan.Why.UNSUPPORTED,()->parse(MASTER.replace("BANDWIDTH=1800000","BANDWIDTH=1800000,AUDIO=\"other\"")));
        reject(BrowserHlsPlan.Why.UNSUPPORTED,()->parse(MASTER.replace("CLOSED-CAPTIONS=NONE","CLOSED-CAPTIONS=\"captions\"")));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MASTER.replace("1280x720","0x720")));
        reject(BrowserHlsPlan.Why.LIMIT,()->parse(MASTER.replace("1280x720","9000x720")));
        for(String key:new String[]{"#EXT-X-KEY:METHOD=AES-128,URI=\"private.key\"",
                "#EXT-X-KEY:METHOD=SAMPLE-AES,KEYFORMAT=\"com.apple.streamingkeydelivery\",URI=\"skd://protected/1\"",
                "#EXT-X-KEY:METHOD=NONE,URI=\"never.key\"",
                "#EXT-X-SESSION-KEY:METHOD=NONE"})
            reject(BrowserHlsPlan.Why.PROTECTED,()->parse(MEDIA+key+"\n"+segment("a.ts")+END));
        for(String unsupported:new String[]{"#EXT-X-MAP:URI=\"init.mp4\"","#EXT-X-BYTERANGE:376@0",
                "#EXT-X-DISCONTINUITY","#EXT-X-PART:DURATION=0.1,URI=\"a.ts\"","#EXT-X-GAP",
                "#EXT-X-DEFINE:NAME=\"signed\",VALUE=\"hidden\"","#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"a.m3u8\""})
            reject(BrowserHlsPlan.Why.UNSUPPORTED,()->parse(MEDIA+unsupported+"\n"+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.LIVE,()->parse(MEDIA+segment("a.ts")));
        String cacheYes="#EXT-X-ALLOW-CACHE:YES\n", cacheNo="#EXT-X-ALLOW-CACHE:NO\n";
        require(parse(MEDIA+cacheYes+segment("a.ts")+END).segments.size()==1,"legacy cache YES loads finite media");
        require(parse(MEDIA+segment("a.ts")+END+cacheYes).segments.size()==1,"legacy cache YES can follow end marker");
        require(BrowserHlsPlan.parseEntry(ENTRY,(MEDIA+cacheYes+segment("a.ts")+END)
                .getBytes(StandardCharsets.UTF_8),true).segments.size()==1,"captured playlist accepts cache YES");
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+cacheYes+cacheYes+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+"#EXT-X-ALLOW-CACHE:MAYBE\n"+segment("a.ts")+END));
        try{
            parse(MEDIA+segment("a.ts")+END+cacheNo);
            throw new AssertionError("legacy cache NO was accepted");
        }catch(BrowserHlsPlan.Rejected expected){
            require(expected.reason==BrowserHlsPlan.Why.UNSUPPORTED
                    &&expected.detail.contains("EXT-X-ALLOW-CACHE:NO"),"cache NO explains why offline save is blocked");
        }
        reject(BrowserHlsPlan.Why.PROTECTED,()->parse(MEDIA+cacheYes
                +"#EXT-X-KEY:METHOD=AES-128,URI=\"private.key\"\n"+segment("a.ts")+END));
        String described=MEDIA+"#EXTINF:1,\n# ordinary producer comment\n"
                +"#EXT-X-PROGRAM-DATE-TIME:2026-11-30T05:00:00Z\na.ts\n"+END+"# final comment\n";
        require(BrowserHlsPlan.parseEntry(ENTRY,described.getBytes(StandardCharsets.UTF_8),true)
                .segments.size()==1,"comments and valid segment timestamps preserve a captured finite playlist");
        try{
            BrowserHlsPlan.parseEntry(ENTRY,(MEDIA+"#EXT-X-FIXTURE-TAG:private-argument\n"
                    +segment("a.ts")+END).getBytes(StandardCharsets.UTF_8),true);
            throw new AssertionError("unknown tag accepted");
        }catch(BrowserHlsPlan.Rejected expected){
            require(expected.reason==BrowserHlsPlan.Why.UNSUPPORTED
                    &&expected.detail.equals("Unsupported HLS tag: #EXT-X-FIXTURE-TAG."),
                    "diagnosis shows only the tag and no attribute data");
        }
        reject(BrowserHlsPlan.Why.LIVE,()->parse(MEDIA.replace("TYPE:VOD","TYPE:EVENT")+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(HEADER+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+"#EXTINF:8.5,\na.ts\n"+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+"#EXTINF:1.1e10,\na.ts\n"+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+"a.ts\n"+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+END+segment("a.ts")));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse(MEDIA+"#EXTINF:1,\n"));
        reject(BrowserHlsPlan.Why.UNSUPPORTED,()->parse(MEDIA+segment("a.ts")+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->parse("\uFEFF"+MEDIA+segment("a.ts")+END));
        reject(BrowserHlsPlan.Why.FORMAT,()->BrowserHlsPlan.parseEntry(ENTRY,new byte[]{(byte)0xff,(byte)0xfe}));
        reject(BrowserHlsPlan.Why.LIMIT,()->BrowserHlsPlan.parseEntry(ENTRY,new byte[BrowserHlsPlan.MAX_PLAYLIST_BYTES+1]));
        StringBuilder many=new StringBuilder(MEDIA);
        for(int i=0;i<=BrowserHlsPlan.MAX_SEGMENTS;i++)many.append(segment("a"+i+".ts"));
        reject(BrowserHlsPlan.Why.LIMIT,()->parse(many+END));
        StringBuilder manyVariants=new StringBuilder(HEADER);
        for(int i=0;i<=BrowserHlsPlan.MAX_VARIANTS;i++)manyVariants.append("#EXT-X-STREAM-INF:BANDWIDTH=1\nv").append(i).append(".m3u8\n");
        reject(BrowserHlsPlan.Why.LIMIT,()->parse(manyVariants.toString()));
        envelope();
        if(options.length==2)syntheticFile(Paths.get(options[0]),Paths.get(options[1]));
        System.out.println("PASS "+checks+" offline HLS plan, response envelope, and staging safety checks");
    }

    private static void syntheticFile(Path playlist,Path output)throws Exception {
        BrowserHlsTransfer.Client client=(uri,gate)->{
            gate.check();
            Path file=uri.equals(ENTRY)?playlist:playlist.getParent().resolve(uri.getPath().substring("/demo/".length()));
            BrowserDownloadProtocol.Head head=head(200,Files.size(file),uri.equals(ENTRY)
                    ?"application/vnd.apple.mpegurl":"video/mp2t");
            InputStream input=Files.newInputStream(file);
            return new BrowserHlsTransfer.Response(head,input,input);
        };
        BrowserHlsPlan.Playlist movie=BrowserHlsTransfer.inspect(ENTRY,client,()->{});
        require(!movie.isMaster()&&movie.segments.size()==3,"host-generated HLS VOD has three media segments");
        Path pending=Files.createTempFile(output.getParent(),"hls-", ".part");
        long sum=BrowserHlsTransfer.save(movie,client,new BrowserHlsTransfer.Stage(){
            @Override public OutputStream begin()throws IOException{return Files.newOutputStream(pending);}
            @Override public void verify(long size,BrowserDownloadProtocol.Gate gate)throws IOException{
                gate.check();
                if(Files.size(pending)!=size)throw new IOException("fixture size mismatch");
            }
            @Override public void publish(long size,BrowserDownloadProtocol.Gate gate)throws IOException{
                gate.check();Files.move(pending,output,StandardCopyOption.ATOMIC_MOVE);
            }
            @Override public void discard()throws IOException{Files.deleteIfExists(pending);}
        },()->{},(done,total,size)->{});
        require(sum==Files.size(output)&&movie.durationUs==3_000_000,"host-generated output preserves bytes and duration");
    }

    private static void envelope()throws Exception {
        for(int mode=0;mode<5;mode++){
            byte[] packet=new byte[188]; packet[0]=0x47; packet[3]=0x10;
            String reason;
            switch(mode){
                case 0:packet[0]=0;reason="alignment";break;
                case 1:packet[1]=(byte)0x80;reason="damaged";break;
                case 2:packet[3]=(byte)0x90;reason="scrambled";break;
                case 3:packet[3]=0;reason="reserved layout";break;
                default:packet[3]=0x30;packet[4]=(byte)184;reason="adaptation field";
            }
            ByteArrayOutputStream stage=new ByteArrayOutputStream();
            try{
                BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(packet),stage,packet.length,0,()->{});
                throw new AssertionError("invalid packet accepted");
            }catch(BrowserDownloadProtocol.Rejected expected){
                require(expected.getMessage().contains(reason)&&expected.getMessage().contains("packet 1")
                        &&stage.size()==0,"precise error without accepting, writing, or logging invalid bytes");
            }
        }
        require(BrowserHlsEnvelope.playlistLength(head(200,512,"application/vnd.apple.mpegurl;charset=UTF-8"))==512,"bounded playlist MIME");
        require(BrowserHlsEnvelope.segmentLength(head(200,376,"video/MP2T"),0)==376,"rounded packet count");
        for(int code:new int[]{206,301,401,403,407,429,500})
            rejectedIo(()->BrowserHlsEnvelope.segmentLength(head(code,188,"video/mp2t"),0));
        for(String mime:new String[]{"video/mp4","text/html","multipart/mixed","application/vnd.apple.mpegurl",""})
            rejectedIo(()->BrowserHlsEnvelope.segmentLength(head(200,188,mime),0));
        for(String field:new String[]{"www-authenticate","proxy-authenticate","set-cookie","transfer-encoding","content-encoding","vary","content-range"}){
            BrowserDownloadProtocol.Head h=head(200,188,"video/mp2t");
            h.headers.put(field,"private");
            rejectedIo(()->BrowserHlsEnvelope.segmentLength(h,0));
        }
        rejectedIo(()->BrowserHlsEnvelope.playlistLength(head(200,10,"text/html")));
        rejectedIo(()->BrowserHlsEnvelope.playlistLength(head(200,BrowserHlsPlan.MAX_PLAYLIST_BYTES+1,"application/x-mpegurl")));
        rejectedIo(()->BrowserHlsEnvelope.segmentLength(head(200,190,"video/mp2t"),0));
        rejectedIo(()->BrowserHlsEnvelope.segmentLength(head(200,188,"video/mp2t"),BrowserDownloadProtocol.MAX_BYTES-187));
        byte[] wire=new byte[376];
        for(int i:new int[]{0,188}){wire[i]=0x47;wire[i+3]=0x10;}
        ByteArrayOutputStream stage=new ByteArrayOutputStream();
        BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(wire),stage,wire.length,0,()->{});
        require(Arrays.equals(wire,stage.toByteArray()),"packet bytes preserved exactly");
        for(int offset:new int[]{0,1,3,188}){
            byte[] tampered=wire.clone();
            tampered[offset]=(byte)0xff;
            rejectedIo(()->BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(tampered),
                    new ByteArrayOutputStream(),wire.length,0,()->{}));
        }
        wire[3]=0x30;
        wire[4]=(byte)184;
        rejectedIo(()->BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(wire),
                new ByteArrayOutputStream(),wire.length,0,()->{}));
        rejectedIo(()->BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(new byte[1]),
                new ByteArrayOutputStream(),188,0,()->{}));
        ByteArrayOutputStream cancelled=new ByteArrayOutputStream();
        rejectedIo(()->BrowserHlsEnvelope.copySegment(new ByteArrayInputStream(wire),
                cancelled,188,0,()->{throw new InterruptedIOException("Cancelled");}));
        require(cancelled.size()==0,"cancellation gate prevents private staging write");
    }

    private static BrowserDownloadProtocol.Head head(int code,long size,String mime) {
        Map<String,String> h=new HashMap<>();
        h.put("content-length",Long.toString(size));h.put("content-type",mime);
        return new BrowserDownloadProtocol.Head(code,h);
    }
    private static String segment(String name){return "#EXTINF:3,\n"+name+"\n";}
    private static byte[] bytes(String value){return value.getBytes(StandardCharsets.UTF_8);}
    private static BrowserHlsPlan.Playlist parse(String playlist)throws BrowserHlsPlan.Rejected {
        return BrowserHlsPlan.parseEntry(ENTRY,bytes(playlist));
    }
    private interface Check {void run()throws Exception;}
    private static void reject(BrowserHlsPlan.Why expected,Check check)throws Exception {
        try{check.run();throw new AssertionError("Expected "+expected);}catch(BrowserHlsPlan.Rejected actual){
            require(actual.reason==expected,"expected "+expected+", got "+actual.reason);
        }
    }
    private static void rejectedIo(Check check)throws Exception {
        try{check.run();throw new AssertionError("Accepted invalid response or packet");}catch(IOException expected){checks++;}
    }
    private static void require(boolean result,String text){if(!result)throw new AssertionError(text);checks++;}
}
