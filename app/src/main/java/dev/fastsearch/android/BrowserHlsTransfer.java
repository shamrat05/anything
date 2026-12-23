package dev.fastsearch.android;

import java.io.Closeable;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;

/**
 * Unpublished synchronous prototype. The caller owns consent, worker threading, deadline,
 * socket cancellation, and transactional storage. No start, retry, or retry-with-cookies policy.
 */
final class BrowserHlsTransfer {
    private static final long INSPECTION_NANOS=TimeUnit.SECONDS.toNanos(30);
    private static final long TRANSFER_NANOS=TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_REDIRECTS=5;
    private static final int SEGMENT_CONNECTIONS=3, MAX_BUFFERED_SEGMENT=4*1024*1024;

    interface Client {
        Response open(URI uri,BrowserDownloadProtocol.Gate gate)throws IOException;
    }
    static final class Response implements Closeable {
        final BrowserDownloadProtocol.Head head;
        final InputStream body;
        final URI finalAddress;
        final boolean observedPlaylist;
        private final Closeable owner;
        Response(BrowserDownloadProtocol.Head head,InputStream body,Closeable owner){
            this(head,body,owner,null);
        }
        private Response(BrowserDownloadProtocol.Head head,InputStream body,Closeable owner,URI finalAddress){
            this(head,body,owner,finalAddress,false);
        }
        private Response(BrowserDownloadProtocol.Head head,InputStream body,Closeable owner,URI finalAddress,
                boolean observedPlaylist){
            this.head=head;this.body=body;this.owner=owner;this.finalAddress=finalAddress;
            this.observedPlaylist=observedPlaylist;
        }
        Response withBody(InputStream wrapped){return new Response(head,wrapped,this,finalAddress);}
        /** Every byte of the answer was read, so its connection may be used again. */
        void finish(){if(owner instanceof StreamLinks.Lent)((StreamLinks.Lent)owner).finished=true;else if(owner instanceof Response)((Response)owner).finish();}
        @Override public void close()throws IOException{owner.close();}
    }

    interface Stage {
        /** Private scratch, never a final/shared name. Each transfer begins an empty stage. */
        OutputStream begin()throws IOException;
        default OutputStream beginAt(long bytes)throws IOException{
            if(bytes!=0)throw new IOException("Cannot resume this staging file.");
            return begin();
        }
        /** Verify actual staged size and playable declared container/tracks before publishing. */
        void verify(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException;
        /** Atomically publish or throw without publishing; recheck cancellation inside that transaction. */
        void publish(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException;
        /** Discard incomplete scratch. Must be safe even if begin() itself failed. */
        void discard()throws IOException;
    }
    interface Progress {void completed(int segmentCount,int totalSegments,long stagedBytes)throws IOException;}

    static final class Checkpoint {
        int segments;
        long bytes;
        long lastStart;
        long initializationBytes;
        String initializationHash,lastHash;
    }

    static final class RateLimited extends IOException{
        final long retryMillis;
        RateLimited(String retryAfter){
            super("Server rate limit (HTTP 429).");
            retryMillis=BrowserDownloadProtocol.retryAfterMillis(retryAfter);
        }
    }

    private BrowserHlsTransfer(){}

    static Client publicClient(BrowserPublicTls.Lease lease){
        return publicClient(lease,null);
    }

    static Client publicClient(BrowserPublicTls.Lease lease,BrowserDownloadProtocol.PlaybackContext playback){
        return publicClient(lease,playback,null);
    }

    static Client publicClient(BrowserPublicTls.Lease lease,BrowserDownloadProtocol.PlaybackContext playback,
            BrowserPublicTls.Route route){
        return publicClient(lease,playback,route,null,null);
    }

    static Client publicClient(BrowserPublicTls.Lease lease,BrowserDownloadProtocol.PlaybackContext playback,
            BrowserPublicTls.Route route,BrowserDownloadDataBudget budget,String jobId){
        return client(lease,playback,route,budget,jobId,true);
    }

    static Client client(BrowserPublicTls.Lease lease,BrowserDownloadProtocol.PlaybackContext playback,
            BrowserPublicTls.Route route,BrowserDownloadDataBudget budget,String jobId,boolean allowRedirects){
        boolean captured=playback!=null;
        Client requestClient=(uri,gate)->{
            if(captured?BrowserHlsPlan.capturedAddress(uri)==null:!BrowserHlsPlan.isTransportAddress(uri))
                throw BrowserDownloadProtocol.reject("Unsafe HLS transport address.");
            byte[] request=captured?BrowserDownloadProtocol.capturedRequest(uri,playback,false,0,null)
                    :BrowserDownloadProtocol.request(uri,0,null);
            URI socketTarget=captured?BrowserDownloadProtocol.capturedTlsAddress(uri):uri;
            BrowserPublicTls.Link link=BrowserPublicTls.open(socketTarget,gate,lease,route,budget,jobId);
            try {
                link.output().write(request);
                link.output().flush();
                BrowserDownloadProtocol.Head head=BrowserDownloadProtocol.readHead(new FilterInputStream(link.input){
                    @Override public int read()throws IOException{gate.check();return super.read();}
                });
                link.checkFixtureResponse(head);
                return new Response(head,link.input,link);
            }catch(IOException|RuntimeException failure){link.close();throw failure;}
        };
        return captured&&allowRedirects?followPublicRedirects(requestClient):requestClient;
    }

    static void requireClearCaptureResponse(BrowserDownloadProtocol.Head head)throws IOException{
        if(head.status!=200)return; // Let the HTTP status be classified by the caller.
        if(head.get("set-cookie")!=null||head.get("set-cookie2")!=null
                ||head.get("www-authenticate")!=null||head.get("proxy-authenticate")!=null)
            throw BrowserDownloadProtocol.reject("The fragmented HLS response requires unsupported session state.");
        String vary=head.get("vary");
        if(vary!=null)for(String field:vary.split(",",-1)){
            String name=field.trim().toLowerCase(java.util.Locale.ROOT);
            if(!"origin".equals(name)&&!BrowserDownloadProtocol.plainVariation(name))
                throw BrowserDownloadProtocol.reject("The fragmented HLS response varies by unsupported request state.");
        }
    }

    static Response observedPlaylist(byte[] bytes){
        java.util.Map<String,String> headers=new java.util.HashMap<>();
        headers.put("content-type","application/vnd.apple.mpegurl");
        headers.put("content-length",Integer.toString(bytes.length));
        return new Response(new BrowserDownloadProtocol.Head(200,headers),
                new java.io.ByteArrayInputStream(bytes),()->{},null,true);
    }

    static Client followPublicRedirects(Client request){
        return (original,gate)->{
            URI address=original;
            Set<URI> visited=new HashSet<>();
            for(int hops=0;hops<=MAX_REDIRECTS;hops++){
                if(BrowserHlsPlan.capturedAddress(address)==null||!visited.add(address))
                    throw BrowserDownloadProtocol.reject("The media redirect could not be verified.");
                gate.check();
                Response reply=request.open(address,gate);
                int status=reply.head.status;
                if(status!=301&&status!=302&&status!=303&&status!=307&&status!=308)
                    return new Response(reply.head,reply.body,reply,address);
                try(Response redirect=reply){
                    String target=redirect.head.get("location");
                    if(target==null||target.isEmpty()||target.length()>8192||target.startsWith("//"))
                        throw BrowserDownloadProtocol.reject("The server returned an invalid media redirect.");
                    try{address=address.resolve(URI.create(target));}
                    catch(IllegalArgumentException invalid){
                        throw BrowserDownloadProtocol.reject("The server returned an invalid media redirect.");
                    }
                }
            }
            throw BrowserDownloadProtocol.reject("The media server redirected too many times.");
        };
    }

    /** Invoke only after the person asks to inspect the individual public playlist. */
    static BrowserHlsPlan.Playlist inspect(URI selected,Client client,BrowserDownloadProtocol.Gate gate)
            throws IOException,BrowserHlsPlan.Rejected {
        return inspect(selected,client,gate,false);
    }

    static BrowserHlsPlan.Playlist inspect(URI selected,Client client,BrowserDownloadProtocol.Gate gate,boolean captured)
            throws IOException,BrowserHlsPlan.Rejected {
        return inspect(selected,client,gate,captured,false);
    }

    static BrowserHlsPlan.Playlist inspect(URI selected,Client client,BrowserDownloadProtocol.Gate gate,
            boolean captured,boolean reviewedCapture)throws IOException,BrowserHlsPlan.Rejected {
        URI approved=BrowserHlsPlan.entryAddress(selected,captured);
        if(approved==null)throw BrowserDownloadProtocol.reject("Unsafe playlist address.");
        PlaylistBody body=readPlaylist(approved,client,withDeadline(gate,INSPECTION_NANOS),captured);
        return BrowserHlsPlan.parseEntry(body.address,body.bytes,captured,reviewedCapture&&approved.equals(body.address));
    }

    /** Invoke only after the person chooses an explicitly declared variant from this master. */
    static BrowserHlsPlan.Playlist inspectVariant(BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            Client client,BrowserDownloadProtocol.Gate gate)throws IOException,BrowserHlsPlan.Rejected {
        return inspectVariant(master,variant,client,gate,false);
    }

    static BrowserHlsPlan.Playlist inspectVariant(BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            Client client,BrowserDownloadProtocol.Gate gate,boolean reviewedCapture)throws IOException,BrowserHlsPlan.Rejected {
        if(master==null||variant==null||!master.variants.contains(variant))
            throw BrowserDownloadProtocol.reject("Unapproved playlist variant.");
        PlaylistBody body=readPlaylist(variant.uri,client,withDeadline(gate,INSPECTION_NANOS),master.captured);
        BrowserHlsPlan.Playlist video=BrowserHlsPlan.parseVariant(master,variant,body.address,body.bytes,reviewedCapture);
        URI audio=master.audioAddress(variant);
        if(audio==null)return video;
        if(!master.captured&&(!video.fragmented()||audio.equals(video.uri)))
            throw new BrowserHlsPlan.Rejected(BrowserHlsPlan.Why.UNSUPPORTED,
                    "Separate public audio is supported only for paired fragmented MP4 tracks.");
        PlaylistBody audioBody=readPlaylist(audio,client,withDeadline(gate,INSPECTION_NANOS),master.captured);
        if(video.fragmented()&&!audio.equals(audioBody.address))
            throw BrowserDownloadProtocol.reject("The fragmented audio playlist redirected.");
        return video.withAudio(BrowserHlsPlan.parseEntry(audioBody.address,audioBody.bytes,master.captured,
                reviewedCapture&&video.fragmented()));
    }

    private static BrowserDownloadProtocol.Gate withDeadline(BrowserDownloadProtocol.Gate caller,long nanos){
        long end=System.nanoTime()+nanos;
        return ()->{
            caller.check();
            if(System.nanoTime()-end>=0)throw new SocketTimeoutException("HLS download timed out.");
        };
    }

    static final class PlaylistBody {
        final URI address;
        final byte[] bytes;
        PlaylistBody(URI address,byte[] bytes){this.address=address;this.bytes=bytes;}
    }

    static PlaylistBody probePlaylist(URI address,Client client,BrowserDownloadProtocol.Gate gate)throws IOException{
        return readPlaylist(address,client,withDeadline(gate,TimeUnit.SECONDS.toNanos(8)),true);
    }

    private static PlaylistBody readPlaylist(URI url,Client client,BrowserDownloadProtocol.Gate gate,boolean captured)throws IOException {
        gate.check();
        try(Response reply=client.open(url,gate)){
            byte[] bytes;
            if(captured&&reply.head.status==200&&reply.head.get("transfer-encoding")!=null){
                BrowserHlsEnvelope.requirePlaylistMime(reply.head,true);
                bytes=BrowserDownloadProtocol.readChunkedPlaylist(
                        reply.head,reply.body,BrowserHlsPlan.MAX_PLAYLIST_BYTES,gate);
            }else{
                int count=BrowserHlsEnvelope.playlistLength(reply.head,captured);
                bytes=new byte[count];
                for(int p=0;p<count;){
                    gate.check();
                    int got=reply.body.read(bytes,p,Math.min(8192,count-p));
                    if(got<=0)throw new EOFException("Truncated HLS playlist.");
                    p+=got;
                }
            }
            gate.check();
            if(captured)BrowserHlsEnvelope.requireCapturedPlaylistHeader(reply.head,bytes);
            return new PlaylistBody(captured&&reply.finalAddress!=null?reply.finalAddress:url,bytes);
        }
    }

    /** Invoke only after explicit download approval of this exact immutable finite plan. */
    static long save(BrowserHlsPlan.Playlist plan,Client client,Stage stage,BrowserDownloadProtocol.Gate gate,
            Progress progress)throws IOException {
        Checkpoint checkpoint=new Checkpoint();
        try{
            transfer(plan,client,stage,gate,progress,checkpoint,()->false);
            return checkpoint.bytes;
        }catch(IOException|RuntimeException|Error failure){
            try{stage.discard();}catch(IOException|RuntimeException|Error cleanup){if(cleanup!=failure)failure.addSuppressed(cleanup);}
            throw failure;
        }
    }

    static boolean transfer(BrowserHlsPlan.Playlist plan,Client client,Stage stage,BrowserDownloadProtocol.Gate gate,
            Progress progress,Checkpoint checkpoint,BooleanSupplier pauseRequested)throws IOException{
        return transfer(plan,client,stage,gate,progress,checkpoint,pauseRequested,false);
    }

    static boolean transfer(BrowserHlsPlan.Playlist plan,Client client,Stage stage,BrowserDownloadProtocol.Gate gate,
            Progress progress,Checkpoint checkpoint,BooleanSupplier pauseRequested,boolean concurrent)throws IOException{
        if(plan!=null&&plan.fragmented())throw BrowserDownloadProtocol.reject("Fragmented HLS requires validated MP4 assembly.");
        if(plan==null||plan.isMaster()||plan.segments.isEmpty())
            throw BrowserDownloadProtocol.reject("Choose a finite HLS variant first.");
        if(!plan.captured)gate=withDeadline(gate,TRANSFER_NANOS);
        gate.check();
        int total=plan.segments.size();
        progress.completed(checkpoint.segments,total,checkpoint.bytes);
        try(OutputStream output=stage.beginAt(checkpoint.bytes)){
            if(concurrent&&total-checkpoint.segments>=SEGMENT_CONNECTIONS
                    &&!prefetchSegments(plan,client,output,gate,progress,checkpoint,pauseRequested))return false;
            while(checkpoint.segments<total){
                gate.check();
                if(pauseRequested.getAsBoolean())return false;
                BrowserHlsPlan.Segment part=plan.segments.get(checkpoint.segments);
                long length=copySegment(part,client,output,checkpoint.bytes,plan.captured,gate);
                checkpoint.lastStart=checkpoint.bytes;
                checkpoint.bytes+=length;
                progress.completed(++checkpoint.segments,total,checkpoint.bytes);
            }
        }
        gate.check();
        if(pauseRequested.getAsBoolean())return false;
        stage.verify(checkpoint.bytes,gate);
        gate.check();
        stage.publish(checkpoint.bytes,gate);
        return true;
    }

    private static boolean prefetchSegments(BrowserHlsPlan.Playlist plan,Client client,OutputStream output,
            BrowserDownloadProtocol.Gate gate,Progress progress,Checkpoint checkpoint,BooleanSupplier pause)throws IOException{
        ExecutorService fetchers=Executors.newFixedThreadPool(SEGMENT_CONNECTIONS,task->{
            Thread thread=new Thread(task,"browser-hls-segment");thread.setDaemon(true);return thread;
        });
        ArrayDeque<Future<ByteArrayOutputStream>> pending=new ArrayDeque<>();
        int total=plan.segments.size(),next=checkpoint.segments;
        try{
            while(checkpoint.segments<total){
                gate.check();
                if(pause.getAsBoolean())return false;
                while(next<total&&pending.size()<SEGMENT_CONNECTIONS){
                    BrowserHlsPlan.Segment segment=plan.segments.get(next++);
                    pending.addLast(fetchers.submit(()->bufferSegment(segment,client,plan.captured,gate)));
                }
                ByteArrayOutputStream bytes=pending.removeFirst().get();
                gate.check();
                if(pause.getAsBoolean())return false;
                long limit=plan.captured?Long.MAX_VALUE:BrowserDownloadProtocol.MAX_BYTES;
                if(bytes.size()>limit-checkpoint.bytes)
                    throw BrowserDownloadProtocol.reject("The download reached its size limit.");
                bytes.writeTo(output);
                checkpoint.lastStart=checkpoint.bytes;
                checkpoint.bytes+=bytes.size();
                progress.completed(++checkpoint.segments,total,checkpoint.bytes);
            }
            return true;
        }catch(InterruptedException interruption){
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        }catch(ExecutionException incomplete){
            gate.check();
            if(incomplete.getCause() instanceof RateLimited)throw (RateLimited)incomplete.getCause();
            if(incomplete.getCause() instanceof BrowserDownloadDataBudget.LimitExceeded
                    ||incomplete.getCause() instanceof BrowserDownloadDataBudget.Unavailable)
                throw (IOException)incomplete.getCause();
            // Retry the first uncommitted segment using the streaming path.
            return !pause.getAsBoolean();
        }finally{
            for(Future<?> request:pending)request.cancel(true);
            fetchers.shutdownNow();
        }
    }

    private static ByteArrayOutputStream bufferSegment(BrowserHlsPlan.Segment segment,Client client,boolean captured,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        OutputStream bounded=new OutputStream(){
            @Override public void write(int value)throws IOException{
                if(bytes.size()>=MAX_BUFFERED_SEGMENT)throw new IOException("Segment needs streaming.");
                bytes.write(value);
            }
            @Override public void write(byte[] values,int offset,int count)throws IOException{
                if(count>MAX_BUFFERED_SEGMENT-bytes.size())throw new IOException("Segment needs streaming.");
                bytes.write(values,offset,count);
            }
        };
        copySegment(segment,client,bounded,0,captured,gate);
        return bytes;
    }

    private static long copySegment(BrowserHlsPlan.Segment part,Client client,OutputStream output,long stored,
            boolean captured,BrowserDownloadProtocol.Gate gate)throws IOException{
        try(Response reply=client.open(part.uri,gate)){
            if(reply.head.status==429)throw new RateLimited(reply.head.get("retry-after"));
            if(captured&&reply.head.status==200&&reply.head.get("transfer-encoding")!=null){
                InputStream decoded=BrowserDownloadProtocol.chunkedMediaBody(reply.head,reply.body,gate);
                return BrowserHlsEnvelope.copyStreamedSegment(decoded,output,gate);
            }
            long wireLength=BrowserHlsEnvelope.segmentLength(reply.head,stored,captured);
            return BrowserHlsEnvelope.copySegment(reply.body,output,wireLength,stored,gate,captured);
        }
    }

    static boolean waitForRetry(long timeoutMillis,BrowserDownloadProtocol.Gate gate,BooleanSupplier pause)throws IOException{
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while(System.nanoTime()<deadline){
            gate.check();
            if(pause.getAsBoolean())return false;
            long remaining=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
            try{Thread.sleep(Math.max(1,Math.min(remaining,200)));}
            catch(InterruptedException cancelled){
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException();
            }
        }
        return true;
    }

    static void verifyPrefix(BrowserHlsPlan.Playlist replacement,Client client,InputStream saved,
            Checkpoint checkpoint,BrowserDownloadProtocol.Gate gate)throws IOException{
        OutputStream compare=compareSaved(saved,gate);
        long verified=0;
        for(int i=0;i<checkpoint.segments;i++){
            verified+=copySegment(replacement.segments.get(i),client,compare,verified,replacement.captured,gate);
        }
        if(verified!=checkpoint.bytes||saved.read()!=-1)throw changedMedia();
    }

    static void verifyLastSegment(BrowserHlsPlan.Playlist plan,Client client,java.io.File file,
            Checkpoint checkpoint,BrowserDownloadProtocol.Gate gate)throws IOException{
        if(checkpoint.segments==0)return;
        try(java.io.FileInputStream saved=new java.io.FileInputStream(file)){
            saved.getChannel().position(checkpoint.lastStart);
            long count=copySegment(plan.segments.get(checkpoint.segments-1),client,compareSaved(saved,gate),
                    checkpoint.lastStart,plan.captured,gate);
            if(count!=checkpoint.bytes-checkpoint.lastStart||saved.read()!=-1)throw changedMedia();
        }
    }

    private static OutputStream compareSaved(InputStream saved,BrowserDownloadProtocol.Gate gate){
        return new OutputStream(){
            private final byte[] buffer=new byte[8192];
            @Override public void write(int value)throws IOException{
                gate.check();
                if(saved.read()!=value)throw changedMedia();
            }
            @Override public void write(byte[] data,int offset,int length)throws IOException{
                while(length>0){
                    gate.check();
                    int count=saved.read(buffer,0,Math.min(buffer.length,length));
                    if(count<=0)throw changedMedia();
                    for(int i=0;i<count;i++)if(buffer[i]!=data[offset+i])throw changedMedia();
                    offset+=count;
                    length-=count;
                }
            }
        };
    }

    private static IOException changedMedia(){
        return BrowserDownloadProtocol.reject("The refreshed stream contains different video bytes.");
    }
}
