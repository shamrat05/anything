package dev.fastsearch.android;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Pin each connection to its checked public DNS answer, with normal HTTPS identity checks. */
final class BrowserPublicTls {
    private static final int CONNECT_TIMEOUT=6500;
    private static final Map<String,InetAddress> LAST_CONNECTED=new LinkedHashMap<String,InetAddress>(16,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,InetAddress> entry){return size()>32;}
    };
    interface Lease {void attach(Socket raw)throws IOException;}
    interface Route {
        InetAddress[] resolve(String host)throws IOException;
        void bind(Socket raw)throws IOException;
    }
    private static final Route DEFAULT_ROUTE=new Route(){
        @Override public InetAddress[] resolve(String host)throws IOException{return InetAddress.getAllByName(host);}
        @Override public void bind(Socket raw){}
    };

    static Link open(URI supplied,BrowserDownloadProtocol.Gate gate,Lease lease)throws IOException {
        return open(supplied,gate,lease,null);
    }

    static Link open(URI supplied,BrowserDownloadProtocol.Gate gate,Lease lease,Route network)throws IOException {
        return open(supplied,gate,lease,network,null,null);
    }

    static Link open(URI supplied,BrowserDownloadProtocol.Gate gate,Lease lease,Route network,
            BrowserDownloadDataBudget budget,String jobId)throws IOException {
        return open(supplied,gate,lease,network,()->new Socket(Proxy.NO_PROXY),budget,jobId);
    }

    static Link open(URI supplied,BrowserDownloadProtocol.Gate gate,Lease lease,Route network,
            Supplier<Socket> sockets)throws IOException {
        return open(supplied,gate,lease,network,sockets,null,null);
    }

    static Link open(URI supplied,BrowserDownloadProtocol.Gate gate,Lease lease,Route network,
            Supplier<Socket> sockets,BrowserDownloadDataBudget budget,String jobId)throws IOException {
        URI target=BrowserDownloadProtocol.direct(supplied==null?null:supplied.toASCIIString());
        if(target==null)throw BrowserDownloadProtocol.reject("Unsafe download address.");
        gate.check();
        if(budget!=null)budget.checkBeforeConnect(jobId);
        ProxySelector proxies=ProxySelector.getDefault();
        List<Proxy> choices=proxies==null?null:proxies.select(target);
        if(choices!=null)for(Proxy proxy:choices)if(proxy!=null&&proxy.type()!=Proxy.Type.DIRECT)
            throw BrowserDownloadProtocol.reject("This network uses a proxy. Choose Android download instead.");
        Route route=network==null?DEFAULT_ROUTE:network;
        InetAddress[] addresses=route.resolve(target.getHost());
        if(addresses.length==0||addresses.length>32)
            throw BrowserDownloadProtocol.reject("Couldn’t verify a public server address.");
        for(InetAddress address:addresses)if(!BrowserDownloadProtocol.publicAddress(address))
            throw BrowserDownloadProtocol.reject("The address is not a public HTTPS server.");
        gate.check();
        Socket raw=connect(target.getHost(),addresses,gate,lease,route,sockets);
        SSLSocket tls=null;
        try {
            raw.setSoTimeout(CONNECT_TIMEOUT);
            gate.check();
            SSLSocketFactory factory=(SSLSocketFactory)SSLSocketFactory.getDefault();
            tls=(SSLSocket)factory.createSocket(raw,target.getHost(),443,true);
            SSLParameters params=tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(params);
            List<String> secure=new ArrayList<>();
            for(String version:tls.getSupportedProtocols())
                if("TLSv1.3".equals(version)||"TLSv1.2".equals(version))secure.add(version);
            if(secure.isEmpty())throw new IOException("TLS 1.2 or newer is required.");
            tls.setEnabledProtocols(secure.toArray(new String[0]));
            tls.setSoTimeout(CONNECT_TIMEOUT);
            tls.startHandshake();
            gate.check();
            synchronized(LAST_CONNECTED){LAST_CONNECTED.put(target.getHost(),raw.getInetAddress());}
            return new Link(tls,gate,budget,jobId);
        } catch(IOException|RuntimeException failure){shut(tls);shut(raw);throw failure;}
    }

    private static Socket connect(String host,InetAddress[] addresses,BrowserDownloadProtocol.Gate gate,
            Lease lease,Route route,Supplier<Socket> sockets)throws IOException{
        List<InetAddress> ordered=new ArrayList<>(java.util.Arrays.asList(addresses));
        InetAddress previous;
        synchronized(LAST_CONNECTED){previous=LAST_CONNECTED.get(host);}
        if(previous!=null&&ordered.remove(previous))ordered.add(0,previous);
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT*2L);
        IOException last=null;
        for(InetAddress address:ordered){
            gate.check();
            long remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
            if(remaining<=0)break;
            Socket socket=sockets.get();
            try{
                lease.attach(socket);
                route.bind(socket);
                socket.connect(new InetSocketAddress(address,443),(int)Math.min(CONNECT_TIMEOUT,remaining));
                return socket;
            }catch(IOException failure){
                shut(socket);last=failure;
            }catch(RuntimeException failure){
                shut(socket);throw failure;
            }
        }
        gate.check();
        throw last==null?new java.net.SocketTimeoutException("Could not connect to the public HTTPS server."):last;
    }

    private BrowserPublicTls(){}

    static void shut(Closeable close){if(close!=null)try{close.close();}catch(IOException ignored){}}

    static final class Link implements Closeable {
        private final SSLSocket socket;
        final BufferedInputStream input;
        private Link(SSLSocket socket,BrowserDownloadProtocol.Gate gate,
                BrowserDownloadDataBudget budget,String jobId)throws IOException{
            this.socket=socket;
            InputStream response=socket.getInputStream();
            input=new BufferedInputStream(budget==null?response:budget.meter(jobId,response,gate),32*1024);
        }
        OutputStream output()throws IOException{return socket.getOutputStream();}
        @Override public void close(){shut(socket);}
    }
}
