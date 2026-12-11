package dev.fastsearch.android;

import android.content.Context;
import android.os.StatFs;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Public HTTPS transfer with a resumable, contiguous private staging file. */
final class BrowserDirectDownload implements AutoCloseable {
    enum State{CONNECTING,DOWNLOADING,PAUSING,PAUSED,SAVING,COMPLETE,CANCELLING,CANCELLED,FAILED,REVIEW_DOWNLOADS}
    static final String PAUSED_RESTART="Paused; the connection must restart";
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1),task->{Thread t=new Thread(task,"browser-download");t.setDaemon(true);return t;},
            new ThreadPoolExecutor.AbortPolicy());
    static{WORK.allowCoreThreadTimeOut(true);}
    private static final long FREE_FLOOR=32L*1024*1024;
    private static final int PART_BYTES=2*1024*1024;
    private static final int CONNECTIONS=4;
    private static final long CHECKPOINT_BYTES=4L*1024*1024;
    private static final String TEMP_PREFIX="browser-transfer-";
    private static final Object LEASE=new Object();
    // The lease holds only an application-context transfer, never an Activity.
    @SuppressWarnings("StaticFieldLeak")
    private static BrowserDirectDownload owner;
    private static boolean cleaned;
    private final Context app;
    private BrowserDownloadProtocol.PlaybackContext playback,replacementPlayback;
    private final long maxBytes;
    private final boolean subtitle;
    volatile String name;
    private URI uri,replacement;
    private volatile URI downloadLink;
    private File stage;
    private boolean spaceReserved;
    private Socket active;
    private final Set<Socket> partSockets=new HashSet<>();
    private volatile BrowserDownloadProtocol.Identity identity;
    private volatile long received;
    private volatile State state=State.CONNECTING;
    private volatile BrowserMediaTrace mediaTrace;
    private volatile BrowserMediaTrace.Stage traceStage=BrowserMediaTrace.Stage.TRANSFER;

    BrowserDirectDownload withDiagnostics(BrowserMediaTrace trace){
        mediaTrace=trace;
        return this;
    }
    private void trace(BrowserMediaTrace.Code code){
        BrowserMediaTrace current=mediaTrace;
        if(current!=null)current.note(traceStage,code);
    }
    private void traceHttp(int status){
        BrowserMediaTrace current=mediaTrace;
        if(current!=null)current.http(traceStage,status);
    }

    private volatile BrowserFinishedDownloadReceipt completedFile;
    BrowserFinishedDownloadReceipt completedFile(){return completedFile;}
    private volatile String message="Connecting over HTTPS…";
    private volatile boolean pause,cancel;
    private volatile boolean needsLink;
    private volatile boolean waitingForServer;
    private long retryNotBefore;
    private boolean useSingleConnection;
    private boolean running;
    private long deadline;
    private boolean closed;
    private BrowserDownloadCheckpoint checkpoint;
    private boolean managed;
    private BrowserDownloadDestination.Location destination;
    private BrowserTransferRate transferRate;
    private BrowserTransferConditions conditions;
    private String checkpointId;
    private BrowserDownloadDataBudget dataBudget;
    private URI sourcePage;
    private long durableBytes;
    private String userAgent;
    BrowserDirectDownload(Context app,URI uri,String name){this(app,uri,name,null);}
    BrowserDirectDownload(Context app,URI uri,String name,BrowserDownloadProtocol.PlaybackContext playback){
        this(app,uri,name,playback,false);
    }
    BrowserDirectDownload(Context app,URI uri,String name,BrowserDownloadProtocol.PlaybackContext playback,boolean subtitle){
        // Pure host lifecycle fixtures have no Context and never enter Android I/O.
        this.app=app==null?null:app.getApplicationContext();this.uri=uri;this.downloadLink=uri;this.name=name;this.playback=playback;
        this.subtitle=subtitle;
        maxBytes=subtitle?BrowserDownloadProtocol.MAX_SUBTITLE_BYTES
                :playback==null?BrowserDownloadProtocol.MAX_BYTES:BrowserDownloadProtocol.MAX_CAPTURED_BYTES;
    }

    BrowserDirectDownload withUserAgent(String agent){
        userAgent=BrowserDownloadProtocol.validUserAgent(agent);
        return this;
    }

    void attachCheckpoint(String id,URI page){
        if(managed)throw new IllegalStateException("The direct download has a managed checkpoint.");
        attach(id,page,new BrowserDownloadCheckpoint(app));
    }

    private void attach(String id,URI page,BrowserDownloadCheckpoint store){
        destination=BrowserDownloadDestination.Location.current(app);
        transferRate=new BrowserTransferRate(app,BrowserTransferRate.configured(app));
        conditions=BrowserTransferConditions.current(app);
        checkpoint=store;
        checkpointId=id;sourcePage=page;
    }

    /** Persist a new queued job before admission; use a background I/O thread. */
    synchronized void attachManagedCheckpoint(String id,URI page,BrowserDownloadCheckpoint store)throws IOException{
        if(checkpoint!=null||running||closed||state!=State.CONNECTING)
            throw new IllegalStateException("The direct download is no longer new.");
        requireManagedCheckpoint(id,store);
        attach(id,page,store);
        managed=true;
        saveCheckpoint(null,false);
    }

    static void requireManagedCheckpoint(String id,BrowserDownloadCheckpoint store){
        if(!BrowserDownloadCheckpoint.validId(id)||store==null||store.getClass()==BrowserDownloadCheckpoint.class)
            throw new IllegalArgumentException("A managed download requires a per-job checkpoint.");
        // Check the bound adapter's owner without opening or creating a stage.
        store.stage(id);
    }

    static BrowserDirectDownload restoreManaged(Context app,BrowserDownloadCheckpoint store,BrowserDownloadCheckpoint.Saved saved){
        requireManagedCheckpoint(saved.id,store);
        BrowserDirectDownload download=restore(app,store,saved);
        if(download!=null)download.managed=true;
        return download;
    }

    static BrowserDirectDownload restore(Context app,BrowserDownloadCheckpoint store,BrowserDownloadCheckpoint.Saved saved){
        BrowserDirectDownload download=new BrowserDirectDownload(app,saved.url,saved.name,saved.playback,saved.subtitle);
        download.userAgent=saved.userAgent;
        if(!BrowserRules.preferredDownloadName(saved.name,"recovered").equals(saved.name)
                ||saved.offset<0||saved.retry<0
                ||saved.offset>0&&(saved.offset>=saved.length||saved.length>download.maxBytes
                        ||!BrowserDownloadProtocol.strong(saved.tag)))return null;
        download.checkpoint=store;
        download.destination=saved.destination;
        download.transferRate=new BrowserTransferRate(app,saved.rate);
        download.conditions=new BrowserTransferConditions(app,saved.wifiOnly,saved.minimumBattery,saved.startOnCharger);
        download.checkpointId=saved.id;
        download.sourcePage=saved.page;
        if(saved.publishing){
            store.clear(saved.id);
            download.state=State.REVIEW_DOWNLOADS;
            download.message="Check Downloads for the saved file.";
            return download;
        }
        try{
            store.recoverStage(saved);
        }catch(IOException missing){
            store.clear(saved.id);
            download.state=State.FAILED;
            download.message="The partial file is unavailable. Add the link again to restart.";
            return download;
        }
        if(saved.offset>0){
            download.stage=store.stage(saved.id);
            download.identity=new BrowserDownloadProtocol.Identity(saved.length,saved.tag);
            download.received=saved.offset;
            download.durableBytes=saved.offset;
        }
        download.retryNotBefore=saved.retry;
        download.useSingleConnection=saved.retry>0;
        download.needsLink=saved.needsLink;
        download.state=State.PAUSED;
        download.message=BrowserDownloadDataBudget.pauseMessage(saved.dataPause,
                saved.needsLink?"Refresh the link to continue.":"Interrupted. Tap Resume to continue.");
        return download;
    }
    State state(){return state;}
    String message(){return message;}
    long total(){BrowserDownloadProtocol.Identity proof=identity;return proof==null?-1:proof.length;}
    long received(){return received;}
    URI downloadLink(){return downloadLink;}
    boolean isSubtitle(){return subtitle;}
    synchronized boolean pauseAvailable(){
        return running&&(state==State.CONNECTING||state==State.DOWNLOADING)
                &&(identity==null||received<identity.length);
    }
    synchronized boolean acceptsManualRefresh(){return state==State.PAUSED&&playback==null;}
    boolean finished(){State now=state;return now==State.COMPLETE||now==State.CANCELLED||now==State.FAILED||now==State.REVIEW_DOWNLOADS;}
    boolean needsLink(){return state==State.PAUSED&&needsLink;}
    private boolean canStart(){
        return !closed&&!running&&!finished()&&(state==State.CONNECTING||state==State.PAUSED);
    }

    private void beginWorker(){
        pause=false;running=true;deadline=System.nanoTime()+TimeUnit.HOURS.toNanos(5);
        conditions.beginRun();
        needsLink=false;
        state=State.CONNECTING;message=received>0?"Checking the saved bytes…":"Connecting over HTTPS…";
    }

    synchronized void start(){
        if(managed||!canStart())return;
        synchronized(LEASE){
            if(owner!=null&&owner!=this){fail("Close the other direct download first.");return;}
            owner=this;
        }
        beginWorker();
        try{WORK.execute(this::transfer);}
        catch(java.util.concurrent.RejectedExecutionException busy){running=false;fail("Another direct download is finishing. Try again.");}
    }

    synchronized boolean startManaged(BrowserManagedDownloadDispatch.Slot slot){
        if(!managed||!canStart()||(needsLink&&replacement==null)||slot==null)return false;
        // A successful submission crosses this monitor after beginWorker. On
        // rejection the engine state is unchanged and the caller closes the slot.
        if(!slot.launch(checkpointId,()->{
            synchronized(this){if(!running)return;}
            transfer();
        }))return false;
        beginWorker();
        return true;
    }

    synchronized void pause(){
        if(!pauseAvailable())return;
        pause=true;state=State.PAUSING;message="Pausing…";
        closeConnections();
    }
    synchronized boolean refresh(URI candidate,BrowserDownloadProtocol.PlaybackContext context){
        if(managed||!prepareRefresh(candidate,context))return false;
        start();
        return true;
    }

    synchronized boolean prepareManagedRefresh(URI candidate,BrowserDownloadProtocol.PlaybackContext context){
        return managed&&prepareRefresh(candidate,context);
    }

    private boolean prepareRefresh(URI candidate,BrowserDownloadProtocol.PlaybackContext context){
        if(state!=State.PAUSED||running||candidate==null||(playback==null)!=(context==null))return false;
        URI selected=context==null?BrowserDownloadProtocol.direct(candidate.toASCIIString())
                :BrowserDownloadProtocol.capturedAddress(candidate);
        if(selected==null)return false;
        replacement=selected;replacementPlayback=context;
        return true;
    }
    synchronized void background(){
        if(pauseAvailable())pause();
        else if(state==State.CONNECTING||state==State.DOWNLOADING||state==State.SAVING)cancel();
    }
    synchronized void cancel(){
        if(finished())return;
        cancel=true;state=State.CANCELLING;message="Cancelling…";
        closeConnections();
        if(!running)end(State.CANCELLED,"Cancelled",true);
    }
    @Override public synchronized void close(){closed=true;cancel();}

    private void transfer(){
        traceStage=BrowserMediaTrace.Stage.TRANSFER;
        trace(BrowserMediaTrace.Code.STARTED);
        Exception outcome=null;
        try{
            int consecutive=0,networkRetries=0;
            long savedBeforeLimit=-1;
            destination.requireFolderPermission(app);
            saveCheckpoint(null,false);
            if(checkpointId!=null)dataBudget=BrowserDownloadDataSettings.forTransfer(app);
            waitForServer();
            for(;;){
                DirectRateLimit throttled;
                try{
                    download(!useSingleConnection&&BrowserDownloadDestination.fastMode(app));
                    break;
                }catch(BatteryWait lowBattery){
                    saveCheckpoint(null,false);
                    continue;
                }catch(RangeFallback parallelUnavailable){
                    useSingleConnection=true;
                    check();
                    if(!(parallelUnavailable.getCause() instanceof DirectRateLimit))continue;
                    throttled=(DirectRateLimit)parallelUnavailable.getCause();
                }catch(DirectRateLimit limited){throttled=limited;}
                catch(EOFException|SocketTimeoutException|SocketException|java.net.UnknownHostException disconnected){
                    check();
                    if(disconnected instanceof java.net.UnknownHostException&&!conditions.wifiOnly)throw disconnected;
                    if(networkRetries>=BrowserDownloadProtocol.NETWORK_RETRIES)throw disconnected;
                    android.content.SharedPreferences options=app.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
                    if(!prepareNetworkRetry(conditions.canRetryWhenInterrupted()
                                    ||options.getBoolean("retryTransferConnections",false),
                            options.getBoolean("restartNonResumable",false)))throw disconnected;
                    retryNotBefore=System.currentTimeMillis()+(1000L<<networkRetries++);
                    saveCheckpoint(null,false);
                    waitForServer();
                    continue;
                }
                useSingleConnection=true;
                consecutive=received==savedBeforeLimit?Math.min(consecutive+1,3):0;
                savedBeforeLimit=received;
                retryNotBefore=System.currentTimeMillis()+BrowserDownloadProtocol.rateLimitDelayMillis(throttled.delay,consecutive);
                saveCheckpoint(null,false);
                waitForServer();
            }
            synchronized(this){check();state=State.SAVING;message="Saving completed file…";}
            save();
        }catch(Exception failure){
            outcome=failure;
            if(failure instanceof SocketTimeoutException)trace(BrowserMediaTrace.Code.TIMED_OUT);
            else if(failure instanceof BrowserDownloadDataBudget.LimitExceeded)trace(BrowserMediaTrace.Code.LIMIT);
            else if(failure instanceof EOFException||failure instanceof SocketException
                    ||failure instanceof java.net.UnknownHostException)trace(BrowserMediaTrace.Code.CONNECTION);
        }finally{
            finishTransfer(outcome,replacement!=null);
            if(state==State.PAUSED)trace(BrowserMediaTrace.Code.PAUSED);
            if(!finished())BrowserDownloadDataSettings.flush(dataBudget,checkpointId,false);
        }
    }

    boolean prepareNetworkRetry(boolean retryConnections,boolean restartNonResumable)throws IOException{
        if(replacement!=null)return false;
        boolean restart=received>0&&identity!=null&&!identity.canPause();
        if(restart){
            if(!restartNonResumable)return false;
            try(RandomAccessFile partial=new RandomAccessFile(stage,"rw")){partial.setLength(0);partial.getFD().sync();}
            received=0;
            spaceReserved=false;
        }else if(!retryConnections)return false;
        useSingleConnection=true;
        return true;
    }

    private void waitForServer()throws IOException{
        if(System.currentTimeMillis()>=retryNotBefore)return;
        synchronized(this){
            check();
            waitingForServer=true;
            state=State.DOWNLOADING;
            message="Waiting for server";
        }
        for(long remaining;(remaining=retryNotBefore-System.currentTimeMillis())>0;){
            check();
            try{Thread.sleep(Math.min(remaining,200));}
            catch(InterruptedException cancelled){
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
        }
        check();
        waitingForServer=false;
        retryNotBefore=0;
    }

    private void download(boolean allowRanges)throws Exception{
            BrowserPublicTls.Route route=conditions.awaitRoute(this::check,this::waitingOnCondition);
            synchronized(this){
                check();
                waitingForServer=false;
                state=State.CONNECTING;message="Connecting over HTTPS…";
            }
            boolean checkingReplacement=replacement!=null;
            long start=received;
            long requested=start==0?0:BrowserDownloadProtocol.resumeStart(start,maxBytes);
            URI target;
            BrowserDownloadProtocol.PlaybackContext requestContext;
            synchronized(this){
                target=checkingReplacement?replacement:uri;
                requestContext=checkingReplacement?replacementPlayback:playback;
            }
            check();
            String tag=start==0?null:identity.tag;
            try(BrowserPublicTls.HttpResponse response=BrowserPublicTls.openDownload(target,this::check,this::attachSocket,
                    route,dataBudget,checkpointId,requestContext!=null,address->requestContext==null
                            ?BrowserDownloadProtocol.request(address,requested,tag,userAgent)
                            :BrowserDownloadProtocol.capturedRequest(address,requestContext,true,requested,tag))){
                BrowserPublicTls.Link socket=response.link;
                BrowserDownloadProtocol.Head head=response.head;
                traceHttp(head.status);
                if(head.status==429)throw new DirectRateLimit(head.get("retry-after"));
                if(start==0){
                    boolean newFile=identity==null;
                    BrowserDownloadProtocol.Identity initial=subtitle?BrowserDownloadProtocol.initialSubtitle(head)
                            :requestContext==null?BrowserDownloadProtocol.initial(head)
                            :BrowserDownloadProtocol.initialVideo(head);
                    check();
                    if(stage==null)openStage(initial.length);
                    else if(stage.length()!=0||identity==null||initial.length!=identity.length)
                        throw BrowserDownloadProtocol.reject("The file changed between download attempts.");
                    identity=initial;
                    String disposition=head.get("content-disposition");
                    if(newFile&&disposition!=null&&disposition.length()<=1024
                            &&disposition.toLowerCase(java.util.Locale.ROOT).contains("filename")){
                        String reported=android.webkit.URLUtil.guessFileName(
                                response.address.toASCIIString(),disposition,head.get("content-type"));
                        String token=java.util.UUID.randomUUID().toString().replace("-","").substring(0,12);
                        name=BrowserRules.preferredDownloadName(reported,token);
                    }
                    if(requestContext!=null&&!subtitle){
                        String mime=BrowserDownloadProtocol.mediaMime(head.get("content-type"));
                        if(!mime.isEmpty()&&!mime.equals(BrowserDownloadProtocol.mediaMimeForName(name))){
                            String stem=BrowserDownloadProtocol.mediaMimeForName(name).isEmpty()?name
                                    :name.substring(0,name.lastIndexOf('.'));
                            name=BrowserRules.preferredDownloadName(stem+"."+BrowserDownloadProtocol.mediaExtension(mime),"media");
                        }
                    }
                }else BrowserDownloadProtocol.resumed(head,identity,requested,requestContext!=null);
                reserveStageSpace();
                try(RandomAccessFile data=new RandomAccessFile(stage,"rw")){
                    java.io.InputStream body=transferRate.wrap(socket.input,this::checkPayload);
                    if(start>0)BrowserDownloadProtocol.verifySavedOverlap(body,data,start,requested,this::check,maxBytes);
                    synchronized(this){
                        check();
                        if(checkingReplacement){
                            uri=target;downloadLink=target;playback=requestContext;replacement=null;replacementPlayback=null;
                        }
                        state=State.DOWNLOADING;message="Downloading";
                    }
                    if(allowRanges&&identity.canPause()&&identity.length-start>=PART_BYTES*4L){
                        socket.close();
                        message="Downloading with multiple connections";
                        URI finalAddress=response.address;
                        URI socketTarget=requestContext==null?finalAddress:BrowserDownloadProtocol.capturedTlsAddress(finalAddress);
                        copyRanges(data,finalAddress,socketTarget,requestContext,identity,start,route);
                    }else BrowserDownloadProtocol.append(body,data,identity,start,this::check,written->advanced(data,written));
                }
            }
    }

    private void copyRanges(RandomAccessFile data,URI target,URI socketTarget,
            BrowserDownloadProtocol.PlaybackContext context,BrowserDownloadProtocol.Identity file,long start,
            BrowserPublicTls.Route route)throws IOException{
        ExecutorService pool=Executors.newFixedThreadPool(CONNECTIONS,task->{
            Thread thread=new Thread(task,"browser-download-range");thread.setDaemon(true);return thread;
        });
        ArrayDeque<Future<byte[]>> underway=new ArrayDeque<>();
        long scheduled=start;
        data.seek(start);
        try{
            while(received<file.length){
                check();
                while(underway.size()<CONNECTIONS&&scheduled<file.length){
                    long first=scheduled,last=Math.min(file.length,first+PART_BYTES)-1;
                    underway.addLast(pool.submit(()->readPart(target,socketTarget,context,file,first,last,route)));
                    scheduled=last+1;
                }
                byte[] part=underway.removeFirst().get();
                check();
                data.write(part);
                advanced(data,received+part.length);
            }
            data.getFD().sync();
        }catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        }catch(ExecutionException failedPart){
            check();
            if(failedPart.getCause() instanceof BatteryWait)throw (BatteryWait)failedPart.getCause();
            if(failedPart.getCause() instanceof BrowserDownloadDataBudget.LimitExceeded
                    ||failedPart.getCause() instanceof BrowserDownloadDataBudget.Unavailable)
                throw (IOException)failedPart.getCause();
            throw new RangeFallback(failedPart.getCause());
        }finally{
            pool.shutdownNow();
            synchronized(this){closePartConnections();}
        }
    }

    private byte[] readPart(URI target,URI socketTarget,BrowserDownloadProtocol.PlaybackContext context,
            BrowserDownloadProtocol.Identity file,long start,long end,BrowserPublicTls.Route route)throws IOException{
        AtomicReference<Socket> raw=new AtomicReference<>();
        try(BrowserPublicTls.Link link=BrowserPublicTls.open(socketTarget,this::check,socket->{
            synchronized(this){
                check();
                partSockets.remove(raw.getAndSet(socket));
                partSockets.add(socket);
            }
        },route,dataBudget,checkpointId)){
            link.output().write(BrowserDownloadProtocol.rangeRequest(target,context,file,start,end,userAgent));
            link.output().flush();
            BrowserDownloadProtocol.Head response=BrowserDownloadProtocol.readHead(link.input);
            traceHttp(response.status);
            link.checkFixtureResponse(response);
            if(response.status==429)throw new DirectRateLimit(response.get("retry-after"));
            BrowserDownloadProtocol.validateRangePart(response,file,start,end,context!=null);
            byte[] bytes=new byte[(int)(end-start+1)];
            java.io.InputStream body=transferRate.wrap(link.input,this::checkPayload);
            for(int offset=0;offset<bytes.length;){
                check();
                int count=body.read(bytes,offset,bytes.length-offset);
                if(count<=0)throw new EOFException("Truncated download part.");
                offset+=count;
            }
            return bytes;
        }finally{
            synchronized(this){partSockets.remove(raw.get());}
        }
    }

    private void closeConnections(){
        BrowserPublicTls.shut(active);
        closePartConnections();
    }

    private void closePartConnections(){
        for(Socket socket:partSockets)BrowserPublicTls.shut(socket);
        partSockets.clear();
    }

    private static final class RangeFallback extends IOException{
        RangeFallback(Throwable cause){super(cause);}
    }

    private static final class BatteryWait extends IOException{
        private static final long serialVersionUID=1L;
    }

    private static final class DirectRateLimit extends IOException{
        final long delay;
        DirectRateLimit(String retryAfter){delay=BrowserDownloadProtocol.retryAfterMillis(retryAfter);}
    }

    private void advanced(RandomAccessFile data,long offset)throws IOException{
        received=offset;
        if(checkpoint!=null&&identity.canPause()&&offset<identity.length&&offset-durableBytes>=CHECKPOINT_BYTES)
            saveCheckpoint(data,false);
    }

    private void saveCheckpoint(RandomAccessFile opened,boolean publishing)throws IOException{
        if(checkpoint==null)return;
        long offset=identity!=null&&identity.canPause()?Math.min(received,identity.length-1):0;
        if(offset<0)offset=0;
        if(offset>durableBytes){
            if(opened!=null)opened.getFD().sync();
            else try(RandomAccessFile partial=new RandomAccessFile(stage,"rw")){partial.getFD().sync();}
        }
        checkpoint.save(checkpointId,uri,sourcePage,name,playback,subtitle,identity,offset,retryNotBefore,
                needsLink,publishing,destination,transferRate.kibPerSecond,conditions,BrowserDownloadDataBudget.pauseCode(message),userAgent);
        durableBytes=offset;
    }

    /** Publish a stable resumable state only after this run relinquishes its socket and worker flag. */
    private synchronized void finishTransfer(Exception failure,boolean checkingReplacement){
        closeConnections();active=null;running=false;
        // Cancel may arrive while the previous transfer is unwinding, including after a pause.
        if(finished())return;
        if(cancel){
            end(State.CANCELLED,"Cancelled",true);
        }else if(failure!=null){
            boolean expired=failure instanceof BrowserDownloadProtocol.Rejected
                    &&((BrowserDownloadProtocol.Rejected)failure).canRefresh();
            boolean resumable=identity!=null&&identity.canPause()&&received>0&&received<identity.length
                    &&stage!=null&&stage.length()==received;
            boolean dataLimit=failure instanceof BrowserDownloadDataBudget.LimitExceeded;
            if((pause||dataLimit)&&(identity==null||received<identity.length)){
                boolean restart=received>0&&!resumable;
                if(!resumable){
                    try{if(stage!=null)java.nio.file.Files.deleteIfExists(stage.toPath());}
                    catch(IOException cleanup){fail("The partial download could not be reset.");return;}
                    stage=null;
                    identity=null;
                    received=durableBytes=0;
                    spaceReserved=false;
                }
                replacement=null;replacementPlayback=null;needsLink=checkingReplacement;
                message=dataLimit?BrowserDownloadDataBudget.pauseMessage(restart,needsLink)
                        :needsLink?"Refresh the link to continue.":restart?PAUSED_RESTART:"Paused. Tap Resume to continue.";
                if(persistPaused())state=State.PAUSED;
                return;
            }
            if((checkingReplacement||expired)&&(received==0||resumable)){
                if(received==0&&stage!=null){
                    try{java.nio.file.Files.deleteIfExists(stage.toPath());}
                    catch(IOException cleanup){fail("The partial download could not be reset.");return;}
                    stage=null;identity=null;spaceReserved=false;
                }
                replacement=null;replacementPlayback=null;
                message=checkingReplacement?"The refreshed link could not be verified. Your download is still paused."
                        :((BrowserDownloadProtocol.Rejected)failure).refreshMessage();
                needsLink=true;
                if(!persistPaused())return;
                state=State.PAUSED;
            }else if((failure instanceof EOFException||failure instanceof SocketTimeoutException
                    ||failure instanceof SocketException)&&resumable){
                message="Connection stopped. Tap Resume to verify and continue.";
                if(!persistPaused())return;
                state=State.PAUSED;
            }else fail(failure instanceof BrowserDownloadProtocol.Rejected
                    ||failure instanceof BrowserDownloadDataBudget.Unavailable?failure.getMessage()
                    :"Couldn’t finish this direct download. No file was published.");
        }
    }

    private boolean persistPaused(){
        try{saveCheckpoint(null,false);return true;}
        catch(IOException failure){
            fail("Couldn’t save the interrupted download.");
            return false;
        }
    }

    private void openStage(long length)throws Exception{
        File dir=checkpoint==null?app.getCacheDir():app.getNoBackupFilesDir();
        long free=new StatFs(dir.getPath()).getAvailableBytes();
        if(length>free-FREE_FLOOR)throw BrowserDownloadProtocol.reject("Not enough space for this download.");
        if(checkpoint!=null){stage=checkpoint.createStage(checkpointId);return;}
        if(!cleaned){
            try(java.nio.file.DirectoryStream<java.nio.file.Path> stale=java.nio.file.Files.newDirectoryStream(
                    dir.toPath(),TEMP_PREFIX+"*.part")){
                for(java.nio.file.Path old:stale)java.nio.file.Files.deleteIfExists(old);
            }
            cleaned=true;
        }
        stage=File.createTempFile(TEMP_PREFIX,".part",dir);
    }

    private void reserveStageSpace()throws IOException{
        if(spaceReserved||identity.length==0||!app.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                .getBoolean(BrowserDownloadDestination.RESERVE_SPACE,false))return;
        try(android.os.ParcelFileDescriptor file=android.os.ParcelFileDescriptor.open(stage,android.os.ParcelFileDescriptor.MODE_READ_WRITE)){
            int error=NativeDiscovery.reserveFileSpace(file.getFd(),identity.length);
            if(error==android.system.OsConstants.ENOSPC||error==android.system.OsConstants.EDQUOT)
                throw BrowserDownloadProtocol.reject(app.getString(R.string.browser_download_reserve_no_space));
            if(error!=0)throw BrowserDownloadProtocol.reject(app.getString(R.string.browser_download_reserve_failed));
        }catch(java.io.FileNotFoundException unavailable){
            throw BrowserDownloadProtocol.reject(app.getString(R.string.browser_download_reserve_failed));
        }
        spaceReserved=true;
    }
    private synchronized void fail(String detail){end(State.FAILED,detail,true);}
    private void end(State result,String detail,boolean cleanup){
        if(result==State.COMPLETE)trace(BrowserMediaTrace.Code.SAVED);
        else if(result==State.REVIEW_DOWNLOADS)trace(BrowserMediaTrace.Code.SAVE_NOT_CONFIRMED);
        else if(result==State.CANCELLED)trace(BrowserMediaTrace.Code.CANCELLED);
        else if(result==State.FAILED)trace(BrowserMediaTrace.Code.FAILED);
        if(cleanup&&checkpoint!=null)checkpoint.clear(checkpointId);
        if(cleanup)BrowserDownloadDataSettings.flush(dataBudget,checkpointId,true);
        if(cleanup&&stage!=null){
            try{java.nio.file.Files.deleteIfExists(stage.toPath());}
            catch(Exception ignored){cleaned=false;/* Reconcile before the next job. */}
            stage=null;
        }
        state=result;message=detail;uri=null;
        replacement=null;replacementPlayback=null;playback=null;
        synchronized(LEASE){if(owner==this)owner=null;}
    }
    private void check()throws IOException{
        if(cancel||pause||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
        if(System.nanoTime()-deadline>=0)throw new SocketTimeoutException("Direct request timed out.");
    }

    private synchronized void waitingOnCondition(String status){
        if(pause||cancel)return;
        waitingForServer=true;state=State.DOWNLOADING;message=status;
    }

    private void checkPayload()throws IOException{
        check();
        // Release resumable sockets before waiting. The next request verifies the saved offset.
        BrowserDownloadProtocol.Identity current=identity;
        if(current!=null&&current.canPause()){
            if(conditions.belowBatteryMinimum())throw new BatteryWait();
            return;
        }
        if(conditions.awaitBattery(this::check,this::waitingOnCondition)){
            synchronized(this){
                check();
                waitingForServer=false;message="Downloading";
            }
        }
    }

    private synchronized void attachSocket(Socket socket)throws IOException{
        check();active=socket;
    }

    private void save()throws Exception{
        traceStage=BrowserMediaTrace.Stage.VERIFY;
        trace(BrowserMediaTrace.Code.STARTED);
        if(stage==null||identity==null||stage.length()!=identity.length)throw new IOException("Incomplete private download.");
        check();
        String mediaType=BrowserDownloadProtocol.mediaMimeForName(name);
        if(subtitle){
            byte[] prefix=new byte[(int)Math.min(12,stage.length())];
            try(RandomAccessFile subtitleFile=new RandomAccessFile(stage,"r")){subtitleFile.readFully(prefix);}
            if(!BrowserDownloadProtocol.isWebVtt(prefix))throw BrowserDownloadProtocol.reject("The file is not a WebVTT subtitle.");
        }else if(playback!=null&&!BrowserDownloadDestination.hasMediaSample(stage.toPath(),
                mediaType.startsWith("audio/")?"audio/":"video/",this::check))
            throw BrowserDownloadProtocol.reject("The received file could not be read as the selected media.");
        trace(BrowserMediaTrace.Code.VERIFIED);
        traceStage=BrowserMediaTrace.Stage.SAVE;
        trace(BrowserMediaTrace.Code.STARTED);
        String mime=playback==null?"application/octet-stream":subtitle?"text/vtt":mediaType.isEmpty()?"video/mp4":mediaType;
        try(BrowserDownloadDestination output=BrowserDownloadDestination.reserve(app,name,mime,destination.path(app,name))){
            output.verifyCopy(stage,identity.length,this::check,maxBytes);
            destination.requireFolderPermission(app);
            synchronized(this){
                check();
                saveCheckpoint(null,true);
                if(output.publish()){
                    completedFile=output.savedFile();
                    output.storeSource(app,downloadLink);
                    end(State.COMPLETE,"Saved to Downloads as "+output.displayName(),true);
                }
                else end(State.REVIEW_DOWNLOADS,"Android could not confirm the final file. Check Downloads.",true);
            }
        }
    }
}
