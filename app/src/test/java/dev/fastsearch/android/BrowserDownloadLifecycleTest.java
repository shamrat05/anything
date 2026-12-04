package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;

/** Host-only checks on real finalization; no sockets are connected, no Android methods invoked. */
final class BrowserDownloadLifecycleTest {
    private static int checks;
    public static void main(String[] ignored)throws Exception{
        for(boolean userPause:new boolean[]{true,false}){
            Fixture f=new Fixture(99,100,userPause);
            try{
                f.finish(userPause?new InterruptedIOException():new SocketException());
                check(f.download.state()==BrowserDirectDownload.State.PAUSED,"eligible partial stays resumable");
                check(f.socket.isClosed()&&get(f.download,"active")==null&&Boolean.FALSE.equals(get(f.download,"running")),
                        "PAUSED never advertises a live previous request");
                check(f.file.exists()&&f.file.length()==99,"resume keeps only staged bytes");
                f.download.cancel();
                check(f.download.state()==BrowserDirectDownload.State.CANCELLED&&!f.file.exists(),"Cancel from paused erases private partial");
            }finally{f.dispose();}
        }
        Fixture cancelDuringUnwind=new Fixture(99,100,true);
        try{
            cancelDuringUnwind.download.cancel();
            check(cancelDuringUnwind.download.state()==BrowserDirectDownload.State.CANCELLING,
                    "running request defers cleanup to worker");
            cancelDuringUnwind.finish(new SocketException());
            check(cancelDuringUnwind.download.state()==BrowserDirectDownload.State.CANCELLED
                    &&!cancelDuringUnwind.file.exists()&&Boolean.FALSE.equals(get(cancelDuringUnwind.download,"running")),
                    "cancellation cannot be dropped while request unwinds");
        }finally{cancelDuringUnwind.dispose();}
        Fixture atEnd=new Fixture(100,100,true);
        try{
            atEnd.finish(new InterruptedIOException());
            check(atEnd.download.state()==BrowserDirectDownload.State.FAILED&&!atEnd.file.exists(),
                    "complete-but-unpublished stage does not falsely advertise resume");
        }finally{atEnd.dispose();}
        testManualPauseBeforeVerifiedBytes();
        testDataLimitPause();
        Fixture mismatch=new Fixture(99,100,false);
        try{
            mismatch.finish(BrowserDownloadProtocol.reject("validator changed"));
            check(mismatch.download.state()==BrowserDirectDownload.State.FAILED&&!mismatch.file.exists()
                    &&mismatch.download.message().contains("validator changed"),"validator failure must discard partial");
        }finally{mismatch.dispose();}
        Fixture replacement=new Fixture(99,100,false);
        try{
            replacement.finish(BrowserDownloadProtocol.reject("validator changed"),true);
            check(replacement.download.state()==BrowserDirectDownload.State.PAUSED
                    &&replacement.file.length()==99,"a mismatched replacement preserves the original partial");
        }finally{replacement.dispose();}
        BrowserTransferRate.Budget budget=new BrowserTransferRate.Budget();
        check(budget.reserve(32*1024,512,0)==62_500_000L,"a 32 KiB range uses the correct interval");
        check(budget.reserve(32*1024,512,0)==125_000_000L,"another range shares the first range's rate budget");
        check(budget.reserve(32*1024,512,1_000_000_000L)==1_062_500_000L,"an idle budget resumes from the current clock");
        testInterruptedTransferOptions();
        testRateLimitDelay();
        testScopedRoute();
        System.out.println("PASS "+checks+" direct lifecycle, transfer rate and route assertions with no network");
    }

    private static void testDataLimitPause()throws Exception{
        BrowserDownloadDataBudget budget=new BrowserDownloadDataBudget(new BrowserDownloadDataBudget.Store(){
            @Override public BrowserDownloadDataBudget.Snapshot read(){return null;}
            @Override public void write(BrowserDownloadDataBudget.Snapshot snapshot){}
        },()->new BrowserDownloadDataBudget.Limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD,1),()->1L);
        try(java.io.InputStream metered=budget.meter("direct",new ByteArrayInputStream(new byte[]{1,2}),()->{})){
            check(metered.read()==1,"cap fixture consumes its first response byte");
            try{
                metered.read();
                throw new AssertionError("expected the direct data limit");
            }catch(BrowserDownloadDataBudget.LimitExceeded limit){
                Fixture resume=new Fixture(99,100,false);
                Fixture restart=new Fixture(40,100,false);
                try{
                    set(restart.download,"identity",new BrowserDownloadProtocol.Identity(100,null));
                    resume.finish(limit);
                    restart.finish(limit);
                    check(resume.download.state()==BrowserDirectDownload.State.PAUSED&&resume.file.length()==99
                            &&resume.socket.isClosed()&&BrowserDownloadDataBudget.PAUSED.equals(resume.download.message()),
                            "a data pause preserves the resumable prefix and closes the request");
                    check(restart.download.state()==BrowserDirectDownload.State.PAUSED&&!restart.file.exists()
                            &&BrowserDownloadDataBudget.PAUSED_RESTART.equals(restart.download.message()),
                            "a data pause gives restart guidance for a non-resumable file");
                    resume.download.cancel();
                    check(resume.download.state()==BrowserDirectDownload.State.CANCELLED&&!resume.file.exists(),
                            "cancel still clears a data-paused transfer");
                }finally{resume.dispose();restart.dispose();}
            }
        }
    }

    private static void testManualPauseBeforeVerifiedBytes()throws Exception{
        Fixture connecting=new Fixture(0,100,false);
        try{
            set(connecting.download,"identity",null);
            check(connecting.download.pauseAvailable(),"a connecting transfer exposes Pause immediately");
            connecting.download.pause();
            connecting.finish(new InterruptedIOException());
            check(connecting.download.state()==BrowserDirectDownload.State.PAUSED&&connecting.socket.isClosed(),
                    "pausing before headers stops the connection and leaves a resumable request");
        }finally{connecting.dispose();}

        Fixture nonresumable=new Fixture(40,100,false);
        try{
            set(nonresumable.download,"identity",new BrowserDownloadProtocol.Identity(100,null));
            set(nonresumable.download,"state",BrowserDirectDownload.State.DOWNLOADING);
            check(nonresumable.download.pauseAvailable(),"a download without a strong validator can be paused manually");
            nonresumable.download.pause();
            nonresumable.finish(new InterruptedIOException());
            check(nonresumable.download.state()==BrowserDirectDownload.State.PAUSED
                            &&BrowserDirectDownload.PAUSED_RESTART.equals(nonresumable.download.message()),
                    "the pause explicitly reports that the next request starts at zero");
            check(!nonresumable.file.exists()&&nonresumable.download.received()==0&&nonresumable.download.total()==-1,
                    "unverified bytes are never sent as a range resume");
            check(nonresumable.download.downloadLink()!=null&&"fixture".equals(nonresumable.download.name),
                    "the fresh request keeps the approved link and file name");
        }finally{nonresumable.dispose();}
    }

    private static void testInterruptedTransferOptions()throws Exception{
        for(boolean automatic:new boolean[]{false,true}){
            Fixture resumable=new Fixture(99,100,false);
            try{
                check(resumable.download.prepareNetworkRetry(automatic,false)==automatic,
                        "a resumable transfer retries only when automatic retry is enabled");
                check(resumable.download.received()==99&&resumable.file.length()==99,
                        "a resumable transfer retains its staged prefix in both modes");
                if(!automatic){
                    resumable.finish(new EOFException("Fixture transport closed."));
                    check(resumable.download.state()==BrowserDirectDownload.State.PAUSED,
                            "with automatic retry off, the interrupted transfer offers manual resume");
                }else check(Boolean.TRUE.equals(get(resumable.download,"useSingleConnection")),
                        "automatic recovery uses one connection");
            }finally{resumable.dispose();}
        }

        byte[] payload="nonresumable download fixture".getBytes(StandardCharsets.UTF_8);
        byte[] headers=("HTTP/1.1 200 OK\r\nContent-Length: "+payload.length
                +"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        BrowserDownloadProtocol.Identity identity=BrowserDownloadProtocol.initial(
                BrowserDownloadProtocol.readHead(new ByteArrayInputStream(headers)));
        check(!identity.canPause(),"a fixed-length response without a strong validator cannot resume");
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(payload);
        for(boolean restart:new boolean[]{false,true}){
            Fixture interrupted=new Fixture(0,payload.length,false);
            try{
                set(interrupted.download,"identity",identity);
                set(interrupted.download,"spaceReserved",true);
                byte[] prefix=Arrays.copyOf(payload,8);
                try(RandomAccessFile stage=new RandomAccessFile(interrupted.file,"rw")){
                    BrowserDownloadProtocol.append(new ByteArrayInputStream(prefix),stage,identity,0,()->{},bytes->{});
                    throw new AssertionError("The truncated fixture must cause an interruption");
                }catch(EOFException expected){
                    set(interrupted.download,"received",interrupted.file.length());
                }
                boolean retry=interrupted.download.prepareNetworkRetry(!restart,restart);
                check(retry==restart,"only the restart option authorizes a nonresumable retry");
                if(!restart){
                    interrupted.finish(new EOFException("Fixture transport closed."));
                    check(interrupted.download.state()==BrowserDirectDownload.State.FAILED&&!interrupted.file.exists(),
                            "with restart off, a nonresumable failure removes the partial");
                    continue;
                }
                check(interrupted.download.received()==0&&interrupted.file.length()==0
                                &&Boolean.FALSE.equals(get(interrupted.download,"spaceReserved")),
                        "restart clears the staged bytes and previous storage reservation");
                String request=new String(BrowserDownloadProtocol.request(interrupted.download.downloadLink(),0,null),
                        StandardCharsets.US_ASCII);
                check(!request.contains("\r\nRange:")&&!request.contains("\r\nIf-Range:"),
                        "restart requests the full response");
                try(RandomAccessFile stage=new RandomAccessFile(interrupted.file,"rw")){
                    BrowserDownloadProtocol.append(new ByteArrayInputStream(payload),stage,identity,0,()->{},bytes->{});
                }
                check("fixture".equals(interrupted.download.name)&&MessageDigest.isEqual(digest,
                                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(interrupted.file.toPath()))),
                        "restart retains the name and reconstructs the exact file");
            }finally{interrupted.dispose();}
        }
    }

    private static void testRateLimitDelay(){
        long requested=BrowserDownloadProtocol.retryAfterMillis("180");
        check(requested==180_000L,"parse Retry-After in seconds");
        check(BrowserDownloadProtocol.rateLimitDelayMillis(requested,0)==requested,
                "the server delay wins even on the first HTTP 429");
        check(BrowserDownloadProtocol.rateLimitDelayMillis(requested,3)==requested,
                "the server delay takes precedence over the local cap");
        check(BrowserDownloadProtocol.rateLimitDelayMillis(0,1)==40_000L
                        &&BrowserDownloadProtocol.rateLimitDelayMillis(0,3)==120_000L,
                "missing server delay uses bounded HTTP 429 backoff");
    }

    private static void testScopedRoute()throws Exception{
        java.net.ProxySelector previous=java.net.ProxySelector.getDefault();
        java.net.ProxySelector.setDefault(null);
        final URI test=URI.create("https://example.com/test");
        try{
            BrowserPublicTls.Route privateAnswer=new BrowserPublicTls.Route(){
                @Override public java.net.InetAddress[] resolve(String host){
                    return new java.net.InetAddress[]{java.net.InetAddress.getLoopbackAddress()};
                }
                @Override public void bind(Socket raw){throw new AssertionError("Private DNS answer reached a socket");}
            };
            try{
                BrowserPublicTls.open(test,()->{},socket->{throw new AssertionError("Private DNS answer got a socket");},privateAnswer);
                throw new AssertionError("Private resolver answer accepted");
            }catch(BrowserDownloadProtocol.Rejected expected){checks++;}

            final int[] selection={0};
            BrowserPublicTls.Route publicAnswer=new BrowserPublicTls.Route(){
                @Override public java.net.InetAddress[] resolve(String host)throws IOException{
                    check(host.equals("example.com"),"the scoped resolver receives the original HTTPS host");
                    return new java.net.InetAddress[]{java.net.InetAddress.getByAddress(new byte[]{1,1,1,1})};
                }
                @Override public void bind(Socket raw)throws IOException{
                    check(selection[0]==1&&!raw.isConnected(),"route binds the leased socket before connecting");
                    throw new SocketException("fixture stops before connect");
                }
            };
            try{
                BrowserPublicTls.open(test,()->{},socket->selection[0]++,publicAnswer);
                throw new AssertionError("Binding failure was ignored");
            }catch(SocketException expected){
                check("fixture stops before connect".equals(expected.getMessage()),"route failure stops without default fallback");
            }
        }finally{java.net.ProxySelector.setDefault(previous);}
    }
    private static final class Fixture {
        final BrowserDirectDownload download=new BrowserDirectDownload(null,URI.create("https://example.com/fixture"),"fixture");
        final Socket socket=new Socket();
        final File file=Files.createTempFile("browser-host-lifecycle-",".tmp").toFile();
        Fixture(int size,int total,boolean userPause)throws Exception{
            Files.write(file.toPath(),new byte[size]);
            set(download,"active",socket);set(download,"running",true);set(download,"pause",userPause);
            set(download,"identity",new BrowserDownloadProtocol.Identity(total,"\"pinned-fixture\""));
            set(download,"stage",file);set(download,"received",(long)size);
        }
        void finish(IOException stopped)throws Exception{
            finish(stopped,false);
        }
        void finish(IOException stopped,boolean checkingReplacement)throws Exception{
            Method method=BrowserDirectDownload.class.getDeclaredMethod("finishTransfer",Exception.class,boolean.class);
            method.setAccessible(true);method.invoke(download,stopped,checkingReplacement);
        }
        void dispose()throws Exception{socket.close();Files.deleteIfExists(file.toPath());}
    }
    private static void set(Object target,String name,Object value)throws Exception{
        Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);field.set(target,value);
    }
    private static Object get(Object target,String name)throws Exception{
        Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);
    }
    private static void check(boolean pass,String name){if(!pass)throw new AssertionError(name);checks++;}
}
