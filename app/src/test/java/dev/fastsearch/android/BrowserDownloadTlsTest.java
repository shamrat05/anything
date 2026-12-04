package dev.fastsearch.android;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.*;

/** Local TLS only. Private fixture CA is never added to Android or production trust. */
public final class BrowserDownloadTlsTest {
    private static final URI REQUEST=URI.create("https://download.example.com/owned.bin");
    private static final String TAG="\"fixture-1\"";
    private static final char[] PASS="fixture-test".toCharArray();
    private static final int CUT=98*1024;
    private static final byte[] BYTES=new byte[190*1024];

    public static void main(String[] args)throws Exception{
        new Random(813).nextBytes(BYTES);
        KeyStore key=KeyStore.getInstance("PKCS12");
        try(InputStream input=Files.newInputStream(Paths.get(args[0]))){key.load(input,PASS);}
        KeyManagerFactory km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());km.init(key,PASS);
        TrustManagerFactory tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());tm.init(key);
        SSLContext server=SSLContext.getInstance("TLS");server.init(km.getKeyManagers(),null,null);
        SSLContext client=SSLContext.getInstance("TLS");client.init(null,tm.getTrustManagers(),null);
        for(String variant:Arrays.asList("match","same-tag-changed-overlap","changed-tag","full-new-representation"))
            exercise(server,client,variant);
        System.out.println("PASS 4 controlled loopback TLS pause/resume flows (exact wire bytes; no external host)");
        exerciseAddressFallback(server,client);
        System.out.println("PASS production TLS checks (address fallback, hostname, trust, public addresses and response budget)");
    }

    private static void exerciseAddressFallback(SSLContext server,SSLContext trusted)throws Exception{
        SSLContext original=SSLContext.getDefault();
        InetAddress refused=InetAddress.getByAddress(new byte[]{1,1,1,1});
        InetAddress reachable=InetAddress.getByAddress(new byte[]{8,8,8,8});
        InetAddress loopback=InetAddress.getByName("127.0.0.1");
        try{
            SSLContext.setDefault(trusted);
            addressAttempt(server,REQUEST,loopback,refused,reachable,true);
            addressAttempt(server,URI.create("https://unrelated.example.com/owned.bin"),loopback,
                    refused,reachable,false);
            SSLContext.setDefault(original);
            addressAttempt(server,REQUEST,loopback,refused,reachable,false);
            try(BrowserPublicTls.Link ignored=BrowserPublicTls.open(REQUEST,()->{},socket->{},
                    route(REQUEST,reachable,loopback),()->{throw new AssertionError("Connected before checking all DNS answers");})){
                throw new AssertionError("Accepted a DNS answer containing a private address");
            }catch(BrowserDownloadProtocol.Rejected expected){}
        }finally{SSLContext.setDefault(original);}
    }

    private static BrowserPublicTls.Route route(URI expected,InetAddress... addresses){
        return new BrowserPublicTls.Route(){
            @Override public InetAddress[] resolve(String host){
                require(expected.getHost().equals(host),"resolved original hostname");
                return addresses;
            }
            @Override public void bind(Socket socket){}
        };
    }

    private static void addressAttempt(SSLContext server,URI request,InetAddress loopback,
            InetAddress refused,InetAddress reachable,boolean accepted)throws Exception{
        BrowserDownloadDataBudget meter=new BrowserDownloadDataBudget(new BrowserDownloadDataBudget.Store(){
            @Override public BrowserDownloadDataBudget.Snapshot read(){return null;}
            @Override public void write(BrowserDownloadDataBudget.Snapshot snapshot){}
        },()->new BrowserDownloadDataBudget.Limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD,1),()->1L);
        AtomicReference<Throwable> serverError=new AtomicReference<>();
        List<InetAddress> attempts=new ArrayList<>();
        List<Socket> opened=new ArrayList<>();
        try(SSLServerSocket listener=(SSLServerSocket)server.getServerSocketFactory()
                .createServerSocket(0,1,loopback)){
            listener.setSoTimeout(8000);
            Thread fixture=new Thread(()->{
                try(SSLSocket peer=(SSLSocket)listener.accept()){
                    peer.setSoTimeout(8000);
                    try{peer.startHandshake();}
                    catch(SSLException|SocketException canceled){
                        if(accepted)throw canceled;
                        return;
                    }
                    peer.getOutputStream().write(new byte[]{73,74});
                }catch(IOException error){serverError.set(error);}
            },"address fallback TLS fixture");
            fixture.setDaemon(true);
            fixture.start();
            // Keep the checked DNS answers distinct while confining the successful wire connection to this process.
            try(BrowserPublicTls.Link link=BrowserPublicTls.open(request,()->{},opened::add,
                    route(request,refused,reachable),()->new Socket(Proxy.NO_PROXY){
                        @Override public void connect(SocketAddress socketAddress,int timeout)throws IOException{
                            InetSocketAddress endpoint=(InetSocketAddress)socketAddress;
                            require(endpoint.getPort()==443,"HTTPS destination port");
                            attempts.add(endpoint.getAddress());
                            if(refused.equals(endpoint.getAddress()))throw new ConnectException("Fixture refused connection");
                            require(reachable.equals(endpoint.getAddress()),"connected to a resolved candidate");
                            super.connect(new InetSocketAddress(loopback,listener.getLocalPort()),timeout);
                        }
                    },meter,"tls-fixture")){
                require(accepted,"Accepted an invalid TLS identity");
                require(link.input.read()==73&&meter.jobBytes("tls-fixture")==1,
                        "production TLS reader charges decrypted response bytes before buffering");
                try{
                    link.input.read();
                    throw new AssertionError("The TLS buffer read past its configured limit");
                }catch(BrowserDownloadDataBudget.LimitExceeded expected){
                    require(meter.dailyBytes()==1,"the response cap did not charge the extra byte");
                }
                try(BrowserPublicTls.Link blocked=BrowserPublicTls.open(request,()->{},opened::add,
                        route(request,refused,reachable),()->{throw new AssertionError("Connected after the data cap");},
                        meter,"tls-fixture")){
                    throw new AssertionError("Opened a new connection after the data cap");
                }catch(BrowserDownloadDataBudget.LimitExceeded expected){
                    require(meter.jobBytes("tls-fixture")==1,"the retry opened no socket");
                }
            }catch(SSLHandshakeException rejected){
                if(accepted)throw rejected;
                require(rejected.getCause() instanceof CertificateException,"certificate check rejected the identity");
            }
            require(attempts.equals(Arrays.asList(refused,reachable)),"tried both DNS answers in order");
            require(opened.size()==2&&opened.stream().allMatch(Socket::isClosed),"all candidate sockets closed");
            fixture.join(8000);
            if(serverError.get()!=null)throw new AssertionError("address TLS fixture failure",serverError.get());
            require(!fixture.isAlive(),"address TLS fixture closed");
        }
    }

    private static void exercise(SSLContext server,SSLContext client,String variant)throws Exception{
        Path part=Files.createTempFile("owned-browser-tls-", ".part");
        long start=BrowserDownloadProtocol.resumeStart(CUT);
        AtomicReference<Throwable> serverError=new AtomicReference<>();
        try(SSLServerSocket local=(SSLServerSocket)server.getServerSocketFactory().createServerSocket(0,2,InetAddress.getByName("127.0.0.1"));
            RandomAccessFile stage=new RandomAccessFile(part.toFile(),"rw")){
            local.setSoTimeout(10000);
            Thread fixture=new Thread(()->{
                try{
                    respond(local,null,200,BYTES.length,0,TAG,false,CUT);
                    respond(local,start,variant.equals("full-new-representation")?200:206,
                            variant.equals("full-new-representation")?BYTES.length:BYTES.length-start,
                            start,variant.equals("changed-tag")?"\"replacement\"":TAG,
                            variant.equals("same-tag-changed-overlap"),BYTES.length);
                }catch(Throwable error){serverError.set(error);}
            },"owned TLS fixture");
            fixture.setDaemon(true);fixture.start();
            BrowserDownloadProtocol.Identity identity;
            try(SSLSocket link=connect(client,local.getLocalPort())){
                link.getOutputStream().write(BrowserDownloadProtocol.request(REQUEST,0,null));link.getOutputStream().flush();
                InputStream in=new BufferedInputStream(link.getInputStream());
                identity=BrowserDownloadProtocol.initial(BrowserDownloadProtocol.readHead(in));
                long[] seen={0};
                try{
                    BrowserDownloadProtocol.append(in,stage,identity,0,()->{if(seen[0]>=CUT)throw new InterruptedIOException();},n->seen[0]=n);
                    throw new AssertionError("pause did not stop");
                }catch(InterruptedIOException expected){}
                require(seen[0]==CUT&&stage.length()==CUT,"exact pause boundary");
            }
            try(SSLSocket link=connect(client,local.getLocalPort())){
                link.getOutputStream().write(BrowserDownloadProtocol.request(REQUEST,start,TAG));link.getOutputStream().flush();
                InputStream in=new BufferedInputStream(link.getInputStream());
                try{
                    BrowserDownloadProtocol.resumed(BrowserDownloadProtocol.readHead(in),identity,start);
                    BrowserDownloadProtocol.verifySavedOverlap(in,stage,CUT,start,()->{});
                    BrowserDownloadProtocol.append(in,stage,identity,CUT,()->{},n->{});
                    require(variant.equals("match"),"bad response was appended");
                    require(Arrays.equals(BYTES,Files.readAllBytes(part)),"TLS reconstructed exact file");
                }catch(BrowserDownloadProtocol.Rejected changed){
                    require(!variant.equals("match"),"correct server refused: "+changed.getMessage());
                    require(Arrays.equals(Arrays.copyOf(BYTES,CUT),Files.readAllBytes(part)),"unsafe server response changed no byte");
                }
            }
            fixture.join(8000);
            if(serverError.get()!=null)throw new AssertionError(variant+" fixture failure",serverError.get());
            require(!fixture.isAlive(),"fixture closed");
        }finally{Files.deleteIfExists(part);}
    }
    private static SSLSocket connect(SSLContext context,int port)throws IOException{
        SSLSocket link=(SSLSocket)context.getSocketFactory().createSocket("127.0.0.1",port);
        SSLParameters p=link.getSSLParameters();p.setEndpointIdentificationAlgorithm("HTTPS");link.setSSLParameters(p);
        link.setSoTimeout(8000);link.startHandshake();return link;
    }
    private static void respond(SSLServerSocket listener,Long requested,int status,long length,long offset,String tag,
                                boolean changed,int limit)throws Exception{
        try(SSLSocket accepted=(SSLSocket)listener.accept()){
            accepted.setSoTimeout(8000);
            BufferedReader request=new BufferedReader(new InputStreamReader(accepted.getInputStream(),StandardCharsets.US_ASCII));
            require("GET /owned.bin HTTP/1.1".equals(request.readLine()),"fixture only");
            boolean range=false,etag=false;
            for(String row;(row=request.readLine())!=null&&!row.isEmpty();){
                if(row.startsWith("Range:"))range=requested!=null&&row.equals("Range: bytes="+requested+"-");
                if(row.startsWith("If-Range:"))etag=row.equals("If-Range: "+TAG);
                require(!row.startsWith("Authorization:")&&!row.startsWith("Cookie:"),"no credentials");
            }
            require(requested==null?!range&&!etag:range&&etag,"real Range/If-Range wire request");
            String head="HTTP/1.1 "+status+" Fixture\r\nContent-Length: "+length+"\r\nETag: "+tag
                    +"\r\nAccept-Ranges: bytes\r\n"
                    +(status==206?"Content-Range: bytes "+offset+"-"+(BYTES.length-1)+"/"+BYTES.length+"\r\n":"")+"\r\n";
            OutputStream out=accepted.getOutputStream();
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            int from=status==206?(int)offset:0;
            byte[] body=Arrays.copyOfRange(BYTES,from,limit);
            if(changed)body[231]^=13;
            // Invalid headers are expected to close the TLS stream without reading their full body.
            try{out.write(body);out.flush();}
            catch(SocketException blocked){if(requested==null||status==206&&tag.equals(TAG)&&!changed)throw blocked;}
        }
    }
    private static void require(boolean ok,String label){if(!ok)throw new AssertionError(label);}
}
