package dev.fastsearch.android;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.StatFs;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** An explicitly approved HLS job with durable segment-boundary checkpoints. */
final class BrowserHlsJob {
    private static final String SCRATCH="browser-hls-media-";
    private static final long MiB=1024L*1024, FLOOR=32*MiB;
    private static final long CHECKPOINT_BYTES=4*MiB;
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(1,1,15,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),task->{
                Thread t=new Thread(task,"browser-hls");t.setDaemon(true);return t;
            },new ThreadPoolExecutor.AbortPolicy());
    static{WORK.allowCoreThreadTimeOut(true);}

    enum State { DOWNLOADING, PAUSING, PAUSED, VERIFYING, CANCELLING, PUBLISHING, COMPLETE, CANCELLED, FAILED, REVIEW_DOWNLOADS }
    interface Inspection {void result(Request request,BrowserHlsPlan.Playlist candidate,String error);}

    static final class Request {
        private volatile boolean cancelled;
        private final java.util.Set<Socket> active=new java.util.HashSet<>();
        synchronized void attach(Socket socket)throws IOException {
            check();active.removeIf(Socket::isClosed);active.add(socket);
        }
        synchronized void cancel(){cancelled=true;finish();}
        synchronized void finish(){for(Socket socket:active)BrowserPublicTls.shut(socket);active.clear();}
        void check()throws IOException{
            if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
        }
    }

    static Request inspect(URI uri,BrowserHlsPlan.Playlist master,BrowserHlsPlan.Variant variant,
            BrowserDownloadProtocol.PlaybackContext playback,Inspection callback) {
        Request request=new Request();
        try{
            WORK.execute(()->{
                BrowserHlsPlan.Playlist result=null;String problem="";
                try{
                    BrowserHlsTransfer.Client client=BrowserHlsTransfer.publicClient(request::attach,playback);
                    result=master==null?BrowserHlsTransfer.inspect(uri,client,request::check,playback!=null)
                            :BrowserHlsTransfer.inspectVariant(master,variant,client,request::check);
                }catch(BrowserHlsPlan.Rejected error){problem=explain(error);}
                catch(BrowserDownloadProtocol.Rejected error){problem=error.getMessage();}
                catch(IOException|RuntimeException error){problem="Could not inspect this public HLS playlist.";}
                finally{request.finish();}
                if(!request.cancelled)callback.result(request,result,problem);
            });
        }catch(RejectedExecutionException busy){callback.result(request,null,"Another HLS operation is finishing. Try again.");}
        return request;
    }

    private static String explain(BrowserHlsPlan.Rejected error){
        switch(error.reason){
            case LIVE:return "Live playlists cannot be saved here.";
            case PROTECTED:return "This playlist uses protected or encrypted video.";
            case ADDRESS:return "This playlist uses cross-site, private or unsupported URLs.";
            case LIMIT:return "This playlist exceeds the download limits.";
            case FORMAT:return "The server returned a malformed playlist or a playlist with unexpected values.";
            case UNSUPPORTED:return error.detail.isEmpty()?"This HLS playlist uses an unsupported feature.":error.detail;
            default:return "This HLS playlist could not be validated.";
        }
    }

    private final Context app;
    private BrowserHlsPlan.Playlist plan, replacement;
    private volatile URI downloadLink;
    private final Request transfer=new Request();
    private final BrowserHlsTransfer.Checkpoint checkpoint=new BrowserHlsTransfer.Checkpoint();
    private final BrowserHlsTransfer.Checkpoint audioCheckpoint=new BrowserHlsTransfer.Checkpoint();
    private final PrivateStage stage=new PrivateStage();
    private final AudioStage audioStage=new AudioStage();
    private BrowserHlsTransfer.Client runClient;
    private boolean runParallel;
    private boolean serverLimited;
    private long retryNotBefore;
    private final int segmentCount;
    final String name;
    private volatile State state=State.DOWNLOADING;
    private volatile String message="Connecting over HTTPS\u2026";
    private volatile int segments;
    private volatile long bytes;
    private boolean running;
    private volatile boolean pause;
    private volatile boolean needsLink;

    private final BrowserHlsTransfer.Client offlineClient;
    private final Consumer<Uri> pendingObserver;
    private BrowserDownloadProtocol.PlaybackContext playback,replacementPlayback;
    private BrowserDownloadCheckpoint store;
    private BrowserDownloadDestination.Location destination;
    private BrowserTransferRate transferRate;
    private BrowserTransferConditions conditions;
    private String checkpointId;
    private BrowserDownloadDataBudget dataBudget;
    private URI sourcePage;
    private long durableVideo,durableAudio;
    private boolean verifyRestored;

    BrowserHlsJob(Context app,BrowserHlsPlan.Playlist plan,String name,BrowserDownloadProtocol.PlaybackContext playback){
        this(app,plan,name,playback,null,null);
    }

    private BrowserHlsJob(Context app,BrowserHlsPlan.Playlist plan,String name,BrowserDownloadProtocol.PlaybackContext playback,
            BrowserHlsTransfer.Client offlineClient,Consumer<Uri> pendingObserver){
        if(Build.VERSION.SDK_INT<29)throw new IllegalStateException("HLS output requires Android 10.");
        this.app=app;this.plan=plan;this.downloadLink=plan.uri;this.name=name;
        this.segmentCount=plan.segments.size()+(plan.audio==null?0:plan.audio.segments.size());
        this.playback=playback;
        destination=BrowserDownloadDestination.Location.current(app);
        transferRate=new BrowserTransferRate(app,BrowserTransferRate.configured(app));
        conditions=BrowserTransferConditions.current(app);
        this.offlineClient=offlineClient;this.pendingObserver=pendingObserver;
    }

    void attachCheckpoint(String id,URI page){
        if(offlineClient!=null)return;
        store=new BrowserDownloadCheckpoint(app);
        checkpointId=id;sourcePage=page;
    }

    static BrowserHlsJob restore(Context app,BrowserDownloadCheckpoint store,org.json.JSONObject fields){
        try{
            String id=fields.getString("id"),name=fields.getString("name");
            if(!BrowserDownloadCheckpoint.validId(id)||!BrowserRules.preferredDownloadName(name,"recovered").equals(name))return null;
            BrowserHlsPlan.Playlist plan=BrowserHlsResume.readPlan(fields);
            BrowserHlsJob job=new BrowserHlsJob(app,plan,name,BrowserDownloadCheckpoint.playback(fields,plan.captured));
            job.store=store;job.checkpointId=id;job.sourcePage=BrowserRules.browsingHttps(fields.optString("page",null));
            job.destination=BrowserDownloadDestination.Location.read(fields);
            job.transferRate=new BrowserTransferRate(app,fields.optInt("rateKiB",0));
            job.conditions=new BrowserTransferConditions(app,fields.optBoolean("wifiOnly"),fields.optInt("minimumBattery",0),
                    fields.optBoolean("startOnCharger"));
            job.state=State.PAUSED;
            if(fields.optBoolean("publishing")){
                job.finishTerminal(State.REVIEW_DOWNLOADS,"Check Downloads for the saved file.");
                return job;
            }
            BrowserHlsResume.readBoundary(fields.getJSONObject("video"),plan,job.checkpoint);
            if(plan.audio!=null)BrowserHlsResume.readBoundary(fields.getJSONObject("audio"),plan.audio,job.audioCheckpoint);
            if(job.audioCheckpoint.bytes>Long.MAX_VALUE-job.checkpoint.bytes
                    ||job.audioCheckpoint.bytes>0&&job.checkpoint.segments!=plan.segments.size())return null;
            try{
                job.stage.scratch=job.recoverPart("-video",job.checkpoint.bytes);
                job.audioStage.scratch=job.recoverPart("-audio",job.audioCheckpoint.bytes);
            }catch(IOException unavailable){
                job.finishTerminal(State.FAILED,"The saved segments are unavailable. Add the video again to restart.");
                return job;
            }
            job.durableVideo=job.checkpoint.bytes;job.durableAudio=job.audioCheckpoint.bytes;
            job.bytes=job.durableVideo+job.durableAudio;
            job.segments=job.checkpoint.segments+job.audioCheckpoint.segments;
            job.retryNotBefore=Math.max(0,fields.optLong("retry",0));
            job.serverLimited=job.retryNotBefore>0;
            job.needsLink=fields.optBoolean("needsLink");
            job.verifyRestored=job.segments>0;
            job.message=BrowserDownloadDataBudget.pauseMessage(fields.optInt("dataPause",0),
                    job.needsLink?"Refresh the link to continue.":"Interrupted. Tap Resume to continue.");
            return job;
        }catch(org.json.JSONException|BrowserHlsPlan.Rejected|RuntimeException invalid){return null;}
    }

    private Path recoverPart(String part,long size)throws IOException{
        File file=store.stage(checkpointId,part);
        BrowserDownloadCheckpoint.recoverStage(file,size);
        return size==0?null:file.toPath();
    }

    private void saveCheckpoint(boolean publishing)throws IOException{
        if(store==null)return;
        if(checkpoint.bytes>durableVideo)sync(stage.scratch);
        if(audioCheckpoint.bytes>durableAudio)sync(audioStage.scratch);
        try{
            store.write(destination.write(BrowserHlsResume.record(checkpointId,name,sourcePage,plan,playback,checkpoint,
                    audioCheckpoint,retryNotBefore,needsLink,publishing))
                    .put("rateKiB",transferRate.kibPerSecond)
                    .put("wifiOnly",conditions.wifiOnly).put("minimumBattery",conditions.minimumBattery)
                    .put("startOnCharger",conditions.startOnCharger)
                    .put("dataPause",BrowserDownloadDataBudget.pauseCode(message)));
        }catch(org.json.JSONException invalid){throw new IOException("Could not encode the HLS checkpoint.",invalid);}
        durableVideo=checkpoint.bytes;durableAudio=audioCheckpoint.bytes;
    }

    private static void sync(Path path)throws IOException{
        try(RandomAccessFile file=new RandomAccessFile(path.toFile(),"rw")){file.getFD().sync();}
    }

    private void updateProgress()throws IOException{
        bytes=checkpoint.bytes+audioCheckpoint.bytes;
        segments=checkpoint.segments+audioCheckpoint.segments;
        if(store!=null&&(checkpoint.bytes-durableVideo>=CHECKPOINT_BYTES||audioCheckpoint.bytes-durableAudio>=CHECKPOINT_BYTES
                ||checkpoint.bytes>durableVideo&&checkpoint.segments==plan.segments.size()
                ||plan.audio!=null&&audioCheckpoint.bytes>durableAudio&&audioCheckpoint.segments==plan.audio.segments.size()))
            saveCheckpoint(false);
    }

    /** No offline-client override for release packages or user-supplied filenames. */
    static BrowserHlsJob syntheticFixture(Context app,BrowserHlsPlan.Playlist plan,String name,
            BrowserHlsTransfer.Client client,Consumer<Uri> observer) {
        String owner=app.getPackageName();
        if(!BuildConfig.DEBUG||(!owner.equals("com.callcraftstudio.anything.hlsspike.fresh")
                &&!owner.equals("com.callcraftstudio.anything.cleanerfollowup.fresh")
                &&!owner.equals("com.callcraftstudio.anything.followupvalidation.fresh"))
                ||!name.matches("Anything-HLS-fixture-[a-f0-9]{32}\\.ts")||client==null||observer==null)
            throw new SecurityException("Only the isolated synthetic HLS fixture can override transport.");
        return new BrowserHlsJob(app,plan,name,null,client,observer);
    }

    State state(){return state;}
    URI downloadLink(){return downloadLink;}
    String message(){return message;}
    int completedSegments(){return segments;}
    int totalSegments(){return segmentCount;}
    long bytes(){return bytes;}
    boolean canPause(){return state==State.DOWNLOADING;}
    boolean canCancel(){return canPause()||state==State.PAUSING||state==State.PAUSED||state==State.VERIFYING;}
    boolean finished(){return state==State.COMPLETE||state==State.CANCELLED||state==State.FAILED||state==State.REVIEW_DOWNLOADS;}

    synchronized void start(){
        if(running||finished()||(state!=State.DOWNLOADING&&state!=State.PAUSED))return;
        pause=false;running=true;
        conditions.beginRun();
        state=State.DOWNLOADING;
        message=replacement==null?"Connecting over HTTPS…":"Checking saved segments against the refreshed link…";
        try{WORK.execute(this::run);}
        catch(RejectedExecutionException busy){
            running=false;
            message="Another HLS operation is finishing. Tap Resume to try again.";
            state=State.PAUSED;
        }
    }

    synchronized void pause(){
        if(!running||!canPause())return;
        pause=true;state=State.PAUSING;message="Pausing after the current segment…";
    }

    synchronized boolean refresh(BrowserHlsPlan.Playlist candidate,BrowserDownloadProtocol.PlaybackContext context){
        if(state!=State.PAUSED||running||candidate==null||candidate.isMaster()
                ||plan.captured!=candidate.captured||candidate.captured!=(context!=null)
                ||!matchingParts(plan,candidate)||!matchingParts(plan.audio,candidate.audio))return false;
        replacement=candidate;replacementPlayback=context;
        start();
        return true;
    }

    private static boolean matchingParts(BrowserHlsPlan.Playlist before,BrowserHlsPlan.Playlist after){
        if(before==null||after==null)return before==after;
        if(before.segments.size()!=after.segments.size())return false;
        for(int i=0;i<before.segments.size();i++)
            if(before.segments.get(i).durationUs!=after.segments.get(i).durationUs)return false;
        return true;
    }

    synchronized void cancel(){
        if(!canCancel())return;
        state=State.CANCELLING;message="Cancelling\u2026";transfer.cancel();
        if(!running)finishTerminal(State.CANCELLED,"Cancelled");
    }

    private void run(){
        boolean checkingReplacement=replacement!=null;
        boolean completed=false;
        Exception failure=null;
        try{
            destination.requireFolderPermission(app);
            saveCheckpoint(false);
            if(checkpointId!=null)dataBudget=BrowserDownloadDataSettings.forTransfer(app);
            long retryDelay=retryNotBefore-System.currentTimeMillis();
            if(retryDelay>0){
                message="Waiting for server";
                if(!BrowserHlsTransfer.waitForRetry(retryDelay,transfer::check,()->pause))return;
            }
            BrowserDownloadProtocol.PlaybackContext requestContext=checkingReplacement?replacementPlayback:playback;
            BrowserHlsTransfer.Client upstream=BrowserHlsTransfer.publicClient(
                    transfer::attach,requestContext,null,dataBudget,checkpointId);
            BrowserHlsTransfer.Client client=offlineClient!=null?offlineClient:(address,gate)->{
                BrowserDownloadProtocol.Gate conditionGate=()->{
                    gate.check();
                    if(pause)throw new InterruptedIOException();
                };
                BrowserPublicTls.Route route=conditions.awaitRoute(conditionGate,status->message=status);
                if(BrowserTransferConditions.waiting(message))message="Connecting over HTTPS…";
                BrowserHlsTransfer.Client transport=route==null?upstream
                        :BrowserHlsTransfer.publicClient(transfer::attach,requestContext,route,dataBudget,checkpointId);
                BrowserHlsTransfer.Response response=transport.open(address,gate);
                return response.withBody(transferRate.wrap(response.body,()->{
                    gate.check();
                    if(conditions.awaitBattery(conditionGate,status->message=status))message="Downloading";
                }));
            };
            runClient=client;
            if(verifyRestored&&!checkingReplacement){
                message="Checking saved segments…";
                if(checkpoint.bytes>0)BrowserHlsTransfer.verifyLastSegment(plan,client,stage.scratch.toFile(),checkpoint,transfer::check);
                if(audioCheckpoint.bytes>0)BrowserHlsTransfer.verifyLastSegment(plan.audio,client,audioStage.scratch.toFile(),
                        audioCheckpoint,transfer::check);
                verifyRestored=false;
                needsLink=false;
            }
            if(checkingReplacement){
                if(checkpoint.bytes>0){
                    try(InputStream saved=stage.openSaved(checkpoint.bytes)){
                        BrowserHlsTransfer.verifyPrefix(replacement,client,saved,checkpoint,transfer::check);
                    }
                }
                if(audioCheckpoint.bytes>0){
                    try(InputStream saved=Files.newInputStream(audioStage.scratch)){
                        BrowserHlsTransfer.verifyPrefix(replacement.audio,client,saved,audioCheckpoint,transfer::check);
                    }
                }
                synchronized(this){
                    transfer.check();
                    plan=replacement;downloadLink=plan.uri;playback=replacementPlayback;
                    replacement=null;replacementPlayback=null;
                    verifyRestored=false;needsLink=false;
                }
                saveCheckpoint(false);
                checkingReplacement=false;
            }
            runParallel=offlineClient==null&&!serverLimited&&BrowserDownloadDestination.fastMode(app);
            int lastLimitAt=-1,consecutiveLimits=0,networkRetries=0;
            for(;;){
                try{
                    completed=BrowserHlsTransfer.transfer(plan,client,stage,transfer::check,
                            (done,total,stored)->{
                                updateProgress();
                                if(done>0&&state==State.DOWNLOADING)message="Downloading video";
                            },checkpoint,()->pause,runParallel);
                    break;
                }catch(BrowserHlsTransfer.RateLimited throttled){
                    serverLimited=true;
                    runParallel=false;
                    int saved=checkpoint.segments+audioCheckpoint.segments;
                    consecutiveLimits=saved==lastLimitAt?Math.min(consecutiveLimits+1,3):0;
                    lastLimitAt=saved;
                    long delay=BrowserDownloadProtocol.rateLimitDelayMillis(throttled.retryMillis,consecutiveLimits);
                    retryNotBefore=System.currentTimeMillis()+delay;
                    saveCheckpoint(false);
                    message="Waiting for server";
                    if(!BrowserHlsTransfer.waitForRetry(delay,transfer::check,()->pause))break;
                    retryNotBefore=0;
                }catch(EOFException|SocketTimeoutException|SocketException|java.net.UnknownHostException disconnected){
                    if(offlineClient!=null||networkRetries>=BrowserDownloadProtocol.NETWORK_RETRIES
                            ||disconnected instanceof java.net.UnknownHostException&&!conditions.wifiOnly
                            ||!conditions.canRetryWhenInterrupted()&&!app.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE)
                            .getBoolean("retryTransferConnections",false))throw disconnected;
                    transfer.check();
                    if(pause)break;
                    transfer.finish();
                    stage.truncate(checkpoint.bytes);
                    audioStage.truncate(audioCheckpoint.bytes);
                    runParallel=false;
                    long delay=1000L<<networkRetries++;
                    retryNotBefore=System.currentTimeMillis()+delay;
                    saveCheckpoint(false);
                    message="Waiting for server";
                    if(!BrowserHlsTransfer.waitForRetry(delay,transfer::check,()->pause))break;
                    retryNotBefore=0;
                }
            }
        }catch(IOException|RuntimeException error){
            failure=error;
        }finally{
            runClient=null;
            finishRun(completed,checkingReplacement,failure);
            if(!finished())BrowserDownloadDataSettings.flush(dataBudget,checkpointId,false);
        }
    }

    private synchronized void finishRun(boolean completed,boolean checkingReplacement,Exception failure){
        transfer.finish();running=false;
        if(finished())return;
        if(transfer.cancelled){finishTerminal(State.CANCELLED,"Cancelled");return;}
        if(failure instanceof UnknownPublication){
            finishTerminal(State.REVIEW_DOWNLOADS,"Android could not confirm the final file. Check Downloads.");return;
        }
        boolean expired=failure instanceof BrowserDownloadProtocol.Rejected
                &&((BrowserDownloadProtocol.Rejected)failure).canRefresh();
        boolean network=failure instanceof EOFException||failure instanceof SocketTimeoutException||failure instanceof SocketException;
        boolean throttled=failure instanceof BrowserHlsTransfer.RateLimited;
        boolean dataLimit=failure instanceof BrowserDownloadDataBudget.LimitExceeded;
        if(!completed&&(checkingReplacement||verifyRestored||pause||failure==null||expired||network||throttled||dataLimit)
                &&state!=State.PUBLISHING&&state!=State.VERIFYING){
            try{
                stage.truncate(checkpoint.bytes);
                audioStage.truncate(audioCheckpoint.bytes);
                replacement=null;replacementPlayback=null;
                if(throttled)retryNotBefore=System.currentTimeMillis()+Math.max(30_000,
                        ((BrowserHlsTransfer.RateLimited)failure).retryMillis);
                needsLink=checkingReplacement||expired||verifyRestored&&!network&&!throttled&&!dataLimit;
                message=dataLimit?BrowserDownloadDataBudget.pauseMessage(false,needsLink)
                        :checkingReplacement?"The refreshed link could not be verified. Your saved segments are still paused."
                        :expired?((BrowserDownloadProtocol.Rejected)failure).refreshMessage()
                        :throttled?"Server rate limit. Saved segments are available to resume after the retry delay."
                        :network?"Connection stopped. Tap Resume to continue."
                        :verifyRestored?"Couldn’t verify the saved segments. Refresh the link to continue.":"Paused after "+segments+" segments.";
                saveCheckpoint(false);
                state=State.PAUSED;
                return;
            }catch(IOException damaged){failure=damaged;}
        }
        finishTerminal(State.FAILED,failure instanceof BrowserDownloadProtocol.Rejected
                ||failure instanceof BrowserDownloadDataBudget.Unavailable?failure.getMessage()
                :"Could not save this HLS video. No finished file was confirmed.");
    }

    boolean needsLink(){return state==State.PAUSED&&needsLink;}

    private synchronized void finishTerminal(State terminal,String detail){
        try{stage.discard();}catch(IOException orphan){/* The next job cleans abandoned staging files. */}
        if(store!=null)store.clear(checkpointId);
        BrowserDownloadDataSettings.flush(dataBudget,checkpointId,true);
        plan=null;playback=null;replacement=null;replacementPlayback=null;
        message=detail;state=terminal;
    }

    private final class PrivateStage implements BrowserHlsTransfer.Stage {
        private Path scratch;
        private boolean shouldCombine;
        @Override public OutputStream begin()throws IOException{return beginAt(0);}
        @Override public OutputStream beginAt(long bytes)throws IOException{
            transfer.check();
            File dir=app.getCacheDir();
            if(scratch==null){
                if(bytes!=0)throw new IOException("The partial video is missing.");
                try(DirectoryStream<Path> stale=Files.newDirectoryStream(dir.toPath(),SCRATCH+"*.part")){
                    for(Path orphan:stale)Files.deleteIfExists(orphan);
                }
                ensureSpace(dir);
                scratch=store==null?Files.createTempFile(dir.toPath(),SCRATCH,".part"):
                        store.createStage(checkpointId,"-video").toPath();
            }
            ensureSpace(dir);
            if(Files.size(scratch)!=bytes)throw new IOException("The partial video changed.");
            final OutputStream output=Files.newOutputStream(scratch,StandardOpenOption.APPEND);
            return new OutputStream(){
                private long untilCheck=MiB;
                @Override public void write(int value)throws IOException{checkSpace(1);output.write(value);}
                @Override public void write(byte[] value,int first,int count)throws IOException{
                    checkSpace(count);output.write(value,first,count);
                }
                private void checkSpace(int consumed)throws IOException{
                    untilCheck-=consumed;
                    if(untilCheck<=0){ensureSpace(dir);untilCheck=MiB;}
                }
                @Override public void close()throws IOException{output.close();}
            };
        }
        InputStream openSaved(long bytes)throws IOException{
            if(scratch==null||Files.size(scratch)!=bytes)throw new IOException("The partial video changed.");
            return Files.newInputStream(scratch);
        }
        void truncate(long bytes)throws IOException{
            if(scratch==null&&bytes==0)return;
            if(scratch==null||Files.size(scratch)<bytes)throw new IOException("The partial video changed.");
            try(RandomAccessFile file=new RandomAccessFile(scratch.toFile(),"rw")){file.setLength(bytes);}
        }
        @Override public void verify(long size,BrowserDownloadProtocol.Gate gate)throws IOException{
            if(plan.audio!=null){
                message="Downloading audio";
                if(!BrowserHlsTransfer.transfer(plan.audio,runClient,audioStage,gate,
                        (done,total,stored)->updateProgress(),
                        audioCheckpoint,()->pause,runParallel))throw new InterruptedIOException();
            }
            synchronized(BrowserHlsJob.this){
                gate.check();
                if(pause)throw new InterruptedIOException();
                state=State.VERIFYING;message=plan.audio==null?"Checking the saved video…":"Combining video and audio…";
            }
            if(scratch==null||Files.size(scratch)!=size||!BrowserDownloadDestination.hasVideoSample(scratch,gate))
                throw new IOException("The staged MPEG-TS file could not be read as video.");
            shouldCombine=plan.audio!=null||offlineClient==null&&size<BrowserHlsMuxer.MP4_AUTO_LIMIT;
            if(shouldCombine){
                File dir=app.getCacheDir();
                if(new StatFs(dir.getPath()).getAvailableBytes()-FLOOR<size+audioCheckpoint.bytes)
                    throw BrowserDownloadProtocol.reject("Not enough space to combine video and audio.");
            }
        }
        @Override public void publish(long size,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            try {
                if(!shouldCombine||!publishPending(true,size,gate))publishPending(false,size,gate);
            } finally {
                try{discard();}catch(IOException orphan){/* Next job clears only worker scratch. */}
            }
        }
        private boolean publishPending(boolean mp4,long size,BrowserDownloadProtocol.Gate gate)throws IOException{
            message=mp4?(plan.audio==null?"Preparing MP4…":"Combining video and audio…"):"Saving video to Downloads…";
            String extension=mp4?".mp4":".ts";
            String outputName=name.replaceFirst("(?i)\\.(?:mp4|ts)$","")+extension;
            try(BrowserDownloadDestination pending=BrowserDownloadDestination.reserve(app,outputName,
                    mp4?"video/mp4":storageMime(),destination.path(app,outputName))){
                pending.prepareOwnedEmpty();
                if(!pending.displayName().toLowerCase(java.util.Locale.ROOT).endsWith(extension))
                    throw new IOException("Android renamed the video to an unexpected file type.");
                if(pendingObserver!=null)pendingObserver.accept(pending.uri());
                long limit=plan.captured?Long.MAX_VALUE:BrowserDownloadProtocol.MAX_BYTES;
                if(mp4){
                    try{pending.writeMergedMp4(scratch,audioStage.scratch,gate,limit);}
                    catch(IOException cannotCombine){
                        gate.check();
                        if(plan.audio!=null)throw cannotCombine;
                        return false;
                    }
                }else pending.verifyCopy(scratch.toFile(),size,gate,limit);
                // No UI monitor is held during ContentProvider I/O. This short transition
                // makes cancellation stop at the last confirmed pre-publication boundary.
                destination.requireFolderPermission(app);
                synchronized(BrowserHlsJob.this){
                    gate.check();saveCheckpoint(true);state=State.PUBLISHING;message="Finishing in Downloads\u2026";
                }
                if(!pending.publish())throw new UnknownPublication();
                pending.storeSource(app,downloadLink);
                finishTerminal(State.COMPLETE,"Saved to Downloads as "+pending.displayName());
                return true;
            }catch(IOException|RuntimeException failure){throw failure;}
            catch(Exception failure){throw new IOException("Could not verify the pending Downloads file.",failure);}
        }
        @Override public void discard()throws IOException{
            try{
                if(scratch!=null){Files.deleteIfExists(scratch);scratch=null;}
            }finally{
                audioStage.discard();
            }
        }
    }

    private final class AudioStage implements BrowserHlsTransfer.Stage{
        private Path scratch;
        @Override public OutputStream begin()throws IOException{return beginAt(0);}
        @Override public OutputStream beginAt(long bytes)throws IOException{
            File dir=app.getCacheDir();
            ensureSpace(dir);
            if(scratch==null)scratch=store==null?Files.createTempFile(dir.toPath(),SCRATCH,".part"):
                    store.createStage(checkpointId,"-audio").toPath();
            if(Files.size(scratch)!=bytes)throw new IOException("The partial audio changed.");
            return Files.newOutputStream(scratch,StandardOpenOption.APPEND);
        }
        @Override public void verify(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException{
            gate.check();
            if(scratch==null||bytes==0||Files.size(scratch)!=bytes)throw new IOException("Could not verify the saved audio.");
        }
        @Override public void publish(long bytes,BrowserDownloadProtocol.Gate gate)throws IOException{gate.check();}
        void truncate(long bytes)throws IOException{
            if(scratch==null&&bytes==0)return;
            if(scratch==null||Files.size(scratch)<bytes)throw new IOException("The partial audio changed.");
            try(RandomAccessFile file=new RandomAccessFile(scratch.toFile(),"rw")){file.setLength(bytes);}
        }
        @Override public void discard()throws IOException{
            if(scratch!=null){Files.deleteIfExists(scratch);scratch=null;}
        }
    }

    private static String storageMime(){
        // The wire media type remains video/mp2t. Android maps that spelling to
        // .m2ts, and maps .ts to video/mp2ts; ask Android to preserve the .ts name.
        String platform=MimeTypeMap.getSingleton().getMimeTypeFromExtension("ts");
        return "video/mp2t".equals(platform)||"video/mp2ts".equals(platform) ? platform : "video/mp2ts";
    }

    private static void ensureSpace(File dir)throws IOException{
        if(new StatFs(dir.getPath()).getAvailableBytes()<FLOOR)throw new IOException("Not enough private staging space.");
    }

    private static final class UnknownPublication extends IOException {
        private static final long serialVersionUID=1L;
    }
}
