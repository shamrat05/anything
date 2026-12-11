package dev.fastsearch.android;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Public, finite fragmented HLS into separately validated private tracks; never publishes or sends credentials. */
// Reserve checks deliberately exclude reclaimable caches: staged tracks coexist.
@SuppressWarnings("UsableSpace")
final class BrowserHlsFmp4 {
    private static final long MAX_TOTAL = BrowserDownloadProtocol.MAX_BYTES - 1;
    private static final int MAX_INIT = 2 * 1024 * 1024, MAX_SEGMENT = 32 * 1024 * 1024;

    interface Progress {
        void report(int completed, long bytes) throws IOException;
    }

    private BrowserHlsFmp4() {}

    static final class Capture implements AutoCloseable {
        final Path file;
        final long bytes;
        final boolean audio;

        Capture(Path file,long bytes,boolean audio){this.file=file;this.bytes=bytes;this.audio=audio;}
        @Override public void close() throws IOException {Files.deleteIfExists(file);}
    }

    /** Preserve MP4 objects as received so the platform can demux interleaved video and audio. */
    static Capture stageCapture(File root,BrowserHlsPlan.Playlist plan,BrowserHlsTransfer.Client client,
            BrowserDownloadProtocol.Gate gate,Progress progress)throws IOException{
        Path stage=Files.createTempFile(root.toPath(),"hls-captured-track-",".mp4");
        boolean complete=false;
        try{
            BrowserHlsTransfer.Checkpoint checkpoint=new BrowserHlsTransfer.Checkpoint();
            boolean audio=appendCapture(stage,plan,client,gate,checkpoint,0,progress);
            complete=true;
            return new Capture(stage,checkpoint.bytes,audio);
        }finally{
            if(!complete)Files.deleteIfExists(stage);
        }
    }

    static boolean validBoundary(BrowserHlsPlan.Playlist plan,int segments,long bytes,long lastStart,long init,
            String initHash,String lastHash){
        if(segments<0||segments>plan.segments.size()||bytes<0||bytes>MAX_TOTAL||init<0||init>MAX_INIT)
            return false;
        if(bytes==0)return segments==0&&lastStart==0&&init==0&&empty(initHash)&&empty(lastHash);
        if(init<=0||!digestFormat(initHash))return false;
        if(segments==0)return bytes==init&&lastStart==0&&empty(lastHash);
        return lastStart>=init&&lastStart<bytes&&bytes-lastStart<=MAX_SEGMENT&&digestFormat(lastHash);
    }

    private static boolean empty(String hash){return hash==null||hash.isEmpty();}
    private static boolean digestFormat(String hash){return hash!=null&&hash.matches("[a-f0-9]{64}");}

    /** The caller owns the stage and synchronizes it before persisting each checkpoint. */
    static boolean appendCapture(Path stage,BrowserHlsPlan.Playlist plan,BrowserHlsTransfer.Client client,
            BrowserDownloadProtocol.Gate gate,BrowserHlsTransfer.Checkpoint checkpoint,long otherBytes,Progress progress)
            throws IOException{
        if(!plan.captured||!plan.fragmented()||plan.segments.isEmpty()||otherBytes<0
                ||!BrowserHlsPlan.canonicalPlaylistAddress(plan.uri)
                ||!validBoundary(plan,checkpoint.segments,checkpoint.bytes,checkpoint.lastStart,
                        checkpoint.initializationBytes,checkpoint.initializationHash,checkpoint.lastHash)
                ||checkpoint.bytes>MAX_TOTAL-otherBytes)
            throw BrowserDownloadProtocol.reject("Choose a reviewed fragmented HLS playlist.");
        if(Files.size(stage)!=checkpoint.bytes)
            throw BrowserDownloadProtocol.reject("The private fragmented MP4 stage changed.");
        Path piece=incomingFile(stage);
        try{
            if(Files.isSymbolicLink(piece))throw new IOException("Invalid private MP4 staging path.");
            boolean audio;
            if(checkpoint.bytes==0){
                long size=copy(plan,plan.initialization,client,piece,Math.min(MAX_INIT,MAX_TOTAL-otherBytes),gate);
                audio=validateCaptureObject(piece,true,gate);
                String hash=digest(piece,0,size,gate);
                appendObject(piece,stage,gate);
                checkpoint.initializationBytes=size;
                checkpoint.initializationHash=hash;
                checkpoint.bytes=size;
                progress.report(0,size);
            }else{
                copySavedRange(stage,piece,0,checkpoint.initializationBytes,gate);
                if(!checkpoint.initializationHash.equals(digest(piece,0,checkpoint.initializationBytes,gate))
                        ||checkpoint.segments>0&&!checkpoint.lastHash.equals(digest(stage,checkpoint.lastStart,
                                checkpoint.bytes-checkpoint.lastStart,gate)))
                    throw BrowserDownloadProtocol.reject("The private fragmented MP4 stage changed.");
                audio=validateCaptureObject(piece,true,gate);
            }
            while(checkpoint.segments<plan.segments.size()){
                gate.check();
                URI address=plan.segments.get(checkpoint.segments).uri;
                long size=copy(plan,address,client,piece,Math.min(MAX_SEGMENT,MAX_TOTAL-otherBytes-checkpoint.bytes),gate);
                validateCaptureObject(piece,false,gate);
                String hash=digest(piece,0,size,gate);
                appendObject(piece,stage,gate);
                checkpoint.lastStart=checkpoint.bytes;
                checkpoint.bytes+=size;
                checkpoint.lastHash=hash;
                progress.report(++checkpoint.segments,checkpoint.bytes);
            }
            return audio;
        }finally{
            Files.deleteIfExists(piece);
        }
    }

    static Path incomingFile(Path stage){return stage.resolveSibling(stage.getFileName()+".incoming");}

    private static void appendObject(Path piece,Path stage,BrowserDownloadProtocol.Gate gate)throws IOException{
        try(java.io.InputStream input=Files.newInputStream(piece);
                OutputStream output=Files.newOutputStream(stage,StandardOpenOption.APPEND)){
            byte[] buffer=new byte[64*1024];
            for(int count;(count=input.read(buffer))!=-1;){gate.check();output.write(buffer,0,count);}
        }
    }

    private static void copySavedRange(Path stage,Path piece,long offset,long count,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        try(RandomAccessFile input=new RandomAccessFile(stage.toFile(),"r");OutputStream output=Files.newOutputStream(piece)){
            input.seek(offset);
            byte[] buffer=new byte[32*1024];
            while(count>0){
                gate.check();
                int length=(int)Math.min(count,buffer.length);
                input.readFully(buffer,0,length);
                output.write(buffer,0,length);
                count-=length;
            }
        }
    }

    private static String digest(Path stage,long offset,long count,BrowserDownloadProtocol.Gate gate)throws IOException{
        MessageDigest digest;
        try{digest=MessageDigest.getInstance("SHA-256");}
        catch(NoSuchAlgorithmException unavailable){throw new IOException("SHA-256 unavailable.",unavailable);}
        try(RandomAccessFile input=new RandomAccessFile(stage.toFile(),"r")){
            input.seek(offset);
            byte[] buffer=new byte[32*1024];
            while(count>0){
                gate.check();
                int length=(int)Math.min(count,buffer.length);
                input.readFully(buffer,0,length);
                digest.update(buffer,0,length);
                count-=length;
            }
        }
        StringBuilder hex=new StringBuilder(64);
        for(byte value:digest.digest()){
            hex.append(Character.forDigit((value&255)>>>4,16));
            hex.append(Character.forDigit(value&15,16));
        }
        return hex.toString();
    }

    private static boolean validateCaptureObject(Path path,boolean initialization,
            BrowserDownloadProtocol.Gate gate)throws IOException{
        try(RandomAccessFile input=new RandomAccessFile(path.toFile(),"r")){
            boolean foundHeader=false,foundData=false,audio=false;
            int boxes=0;
            while(input.getFilePointer()<input.length()){
                gate.check();
                long offset=input.getFilePointer();
                long size=Integer.toUnsignedLong(input.readInt());
                byte[] type=new byte[4];
                input.readFully(type);
                String name=new String(type,StandardCharsets.US_ASCII);
                if(size==1)size=input.readLong();
                long payload=input.getFilePointer();
                if(++boxes>16||size<=payload-offset||size>input.length()-offset)
                    throw BrowserDownloadProtocol.reject("Invalid fragmented MP4 object bounds.");
                if(name.equals(initialization?"ftyp":"moof")&&!foundHeader&&!foundData)foundHeader=true;
                else if(name.equals(initialization?"moov":"mdat")&&foundHeader&&!foundData){
                    foundData=true;
                    if(initialization){
                        byte[] description=new byte[(int)(offset+size-payload)];
                        input.readFully(description);
                        String metadata=new String(description,StandardCharsets.ISO_8859_1);
                        if(metadata.contains("pssh")||metadata.contains("encv")||metadata.contains("enca"))
                            throw BrowserDownloadProtocol.reject("Protected fragmented MP4 is unsupported.");
                        audio=metadata.contains("soun");
                    }
                }else if(initialization||foundHeader||!("styp".equals(name)||"sidx".equals(name)))
                    throw BrowserDownloadProtocol.reject("Unexpected fragmented MP4 object type.");
                input.seek(offset+size);
            }
            if(!foundHeader||!foundData)throw BrowserDownloadProtocol.reject("Incomplete fragmented MP4 object.");
            return audio;
        }
    }

    /** Only the supplied, already reviewed plan's objects can be read. */
    static BrowserDashTrackStage.Track stage(File root, BrowserHlsPlan.Playlist plan,
            BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate, Progress progress) throws IOException {
        return stageTrack(root, plan, BrowserDashFragment.Kind.VIDEO, MAX_TOTAL, client, gate, progress);
    }

    static BrowserDashTrackStage.Track stageAudio(File root, BrowserHlsPlan.Playlist selected, long videoBytes,
            BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate, Progress progress) throws IOException {
        if (selected == null || !selected.fragmented() || selected.audio == null
                || selected.audio.audio != null || !selected.uri.getHost().equals(selected.audio.uri.getHost())
                || selected.uri.equals(selected.audio.uri) || videoBytes <= 0 || videoBytes >= MAX_TOTAL)
            throw BrowserDownloadProtocol.reject("The separate audio is not part of this reviewed HLS selection.");
        return stageTrack(root, selected.audio, BrowserDashFragment.Kind.AUDIO, MAX_TOTAL - videoBytes,
                client, gate, progress);
    }

    private static BrowserDashTrackStage.Track stageTrack(File root, BrowserHlsPlan.Playlist plan,
            BrowserDashFragment.Kind kind, long budget, BrowserHlsTransfer.Client client,
            BrowserDownloadProtocol.Gate gate, Progress progress) throws IOException {
        if (root == null || plan == null || !plan.fragmented() || plan.isMaster()
                || kind == BrowserDashFragment.Kind.AUDIO && plan.audio != null || plan.segments.isEmpty()
                || plan.segments.size() > BrowserDashTrackStage.MAX_FRAGMENTS
                || !BrowserHlsPlan.canonicalPlaylistAddress(plan.uri)) {
            throw BrowserDownloadProtocol.reject("Choose reviewed, public, definite fragmented HLS tracks.");
        }
        // Unlike a TS checkpoint, a partial fragmented stream has not been reviewed/validated as a whole.
        // Leave no saved playback or network state. An interrupted job restarts from the approved plan.
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(15);
        BrowserDownloadProtocol.Gate bounded = () -> {
            gate.check();
            if (System.nanoTime() - deadline >= 0) throw new java.net.SocketTimeoutException("Fragmented HLS timed out.");
        };
        List<Path> snapshots = new ArrayList<>();
        BrowserDashTrackStage.Track result = null;
        Throwable primary = null;
        try {
            Path initialization = temporary(root, snapshots, bounded);
            long size = copy(plan, plan.initialization, client, initialization, Math.min(MAX_INIT, budget), bounded);
            // Fail before making media requests if initialization has wrong track count, unsupported
            // grouping/edits, protection, or another structure this app cannot safely assemble.
            BrowserDashFragment.readInit(initialization.toFile(), kind);
            progress.report(0, size);
            List<File> fragments = new ArrayList<>();
            for (BrowserHlsPlan.Segment part : plan.segments) {
                Path target = temporary(root, snapshots, bounded);
                size += copy(plan, part.uri, client, target, Math.min(MAX_SEGMENT, budget - size), bounded);
                fragments.add(target.toFile());
                progress.report(fragments.size(), size);
            }
            bounded.check();
            // Assembly temporarily keeps both the fetched objects and a validated track copy.
            if (root.getUsableSpace() < size + MAX_SEGMENT + 32L * 1024 * 1024)
                throw BrowserDownloadProtocol.reject("Not enough free space to validate the fragmented HLS track.");
            result = BrowserDashTrackStage.assemble(root, initialization.toFile(), fragments,
                    kind, plan.durationUs, plan.segments.size(), bounded::check);
            return result;
        } catch (IOException | RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            IOException problem = null;
            for (Path path : snapshots) {
                try { Files.deleteIfExists(path); }
                catch (IOException failure) {
                    if (problem == null) problem = failure; else problem.addSuppressed(failure);
                }
            }
            if (problem != null) {
                if (result != null) try { result.close(); }
                catch (IOException cleanup) { problem.addSuppressed(cleanup); }
                if (primary == null) throw problem;
                primary.addSuppressed(problem);
            }
        }
    }

    private static Path temporary(File root, List<Path> snapshots, BrowserDownloadProtocol.Gate gate)
            throws IOException {
        gate.check();
        Path path = Files.createTempFile(root.toPath(), "hls-fmp4-object-", ".part");
        snapshots.add(path);
        return path;
    }

    private static long copy(BrowserHlsPlan.Playlist plan, URI object, BrowserHlsTransfer.Client client,
            Path path, long limit, BrowserDownloadProtocol.Gate gate) throws IOException {
        boolean imageName=plan.captured&&BrowserHlsPlan.imageNamedFragment(object);
        if (object == null || limit <= 0 || !object.getRawAuthority().equals(plan.uri.getRawAuthority())
                || !imageName&&(!BrowserHlsPlan.isTransportAddress(object)
                || !object.getRawPath().toLowerCase(Locale.ROOT).matches(".+\\.(m4s|mp4)$")))
            throw BrowserDownloadProtocol.reject("An unsafe fragmented HLS object or size was requested.");
        gate.check();
        try (BrowserHlsTransfer.Response reply = client.open(object, gate)) {
            BrowserDownloadProtocol.Head head = reply.head;
            if (reply.finalAddress != null && !reply.finalAddress.equals(object) || head.get("location") != null)
                throw BrowserDownloadProtocol.reject("Fragmented HLS redirects are not supported.");
            if (head.status == 429) throw new BrowserHlsTransfer.RateLimited(head.get("retry-after"));
            if(head.status!=200)throw BrowserDownloadProtocol.status(head.status,head.get("retry-after"));
            if (plan.captured) BrowserHlsTransfer.requireClearCaptureResponse(head);
            if (head.get("set-cookie") != null || head.get("set-cookie2") != null
                    || head.get("content-transfer-encoding") != null || head.get("trailer") != null)
                throw BrowserDownloadProtocol.reject("Fragmented HLS requires a public whole-object response.");
            String type = head.get("content-type");
            String mime = type == null ? "" : type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (!"video/mp4".equals(mime) && !"audio/mp4".equals(mime) && !"application/mp4".equals(mime)
                    && !"video/iso.segment".equals(mime) && !"audio/iso.segment".equals(mime)
                    && !"application/octet-stream".equals(mime)
                    && !(imageName&&("image/jpeg".equals(mime)||"image/png".equals(mime))))
                throw BrowserDownloadProtocol.reject("The server did not return a fragmented MP4 object.");
            String vary = head.get("vary");
            if (!plan.captured && vary != null) for (String field : vary.split(",", -1)) {
                String name = field.trim().toLowerCase(Locale.ROOT);
                if (!"accept".equals(name) && !"accept-encoding".equals(name) && !"user-agent".equals(name))
                    throw BrowserDownloadProtocol.reject("The fragmented HLS response depends on unsupported request state.");
            }
            if(plan.captured&&head.get("transfer-encoding")!=null){
                try(OutputStream output=Files.newOutputStream(path)){
                    java.io.InputStream body=BrowserDownloadProtocol.chunkedMediaBody(head,reply.body,gate);
                    byte[] buffer=new byte[32*1024];
                    long size=0;
                    for(int count;(count=body.read(buffer))!=-1;){
                        if(count>limit-size)throw BrowserDownloadProtocol.reject("The fragmented HLS object exceeds its size limit.");
                        gate.check();
                        output.write(buffer,0,count);
                        size+=count;
                    }
                    if(size==0)throw new EOFException("Empty fragmented HLS object.");
                    return size;
                }
            }
            long length = BrowserDownloadProtocol.playbackLength(head);
            if (length <= 0 || length > limit)
                throw BrowserDownloadProtocol.reject("The fragmented HLS object exceeds its size limit.");
            // Snapshots, assembled track and pending output may coexist. Stop before exhausting storage.
            if (path.getParent().toFile().getUsableSpace() < length + 32L * 1024 * 1024)
                throw BrowserDownloadProtocol.reject("Not enough free space for the fragmented HLS object.");
            try (OutputStream out = Files.newOutputStream(path)) {
                byte[] bytes = new byte[32 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    gate.check();
                    int read = reply.body.read(bytes, 0, (int) Math.min(bytes.length, remaining));
                    if (read <= 0) throw new EOFException("Truncated fragmented HLS object.");
                    gate.check();
                    out.write(bytes, 0, read);
                    remaining -= read;
                }
            }
            gate.check();
            return length;
        }
    }
}
