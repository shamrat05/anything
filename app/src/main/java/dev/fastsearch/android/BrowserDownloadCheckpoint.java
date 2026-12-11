package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Durable state for the browser's single active transfer slot. */
class BrowserDownloadCheckpoint {
    private static final int MAX_RECORD_BYTES=BrowserDownloadRecordStore.MAX_RECORD_BYTES;
    private final File directory;
    private final AtomicFile record;

    BrowserDownloadCheckpoint(Context context){
        directory=new File(context.getNoBackupFilesDir(),"browser-transfer-v1");
        record=new AtomicFile(new File(directory,"current.json"));
    }

    File stage(String id){
        return stage(id,"");
    }

    File stage(String id,String part){
        if(!validId(id))throw new IllegalArgumentException("Invalid download ID.");
        if(!part.isEmpty()&&!part.equals("-video")&&!part.equals("-audio"))
            throw new IllegalArgumentException("Invalid download part.");
        return new File(directory,id+part+".part");
    }

    File createStage(String id)throws IOException{
        return createStage(id,"");
    }

    File createStage(String id,String part)throws IOException{
        File next=stage(id,part);
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("Could not open download storage.");
        if(!next.createNewFile())throw new IOException("The download staging file already exists.");
        return next;
    }

    void save(String id,URI source,URI page,String name,BrowserDownloadProtocol.PlaybackContext context,
            boolean subtitle,BrowserDownloadProtocol.Identity identity,long offset,long retry,
            boolean needsLink,boolean publishing,BrowserDownloadDestination.Location destination,int rate,
            BrowserTransferConditions conditions,int dataPause)throws IOException{
        save(id,source,page,name,context,subtitle,identity,offset,retry,needsLink,publishing,
                destination,rate,conditions,dataPause,null);
    }

    void save(String id,URI source,URI page,String name,BrowserDownloadProtocol.PlaybackContext context,
            boolean subtitle,BrowserDownloadProtocol.Identity identity,long offset,long retry,
            boolean needsLink,boolean publishing,BrowserDownloadDestination.Location destination,int rate,
            BrowserTransferConditions conditions,int dataPause,String userAgent)throws IOException{
        if(!validId(id)||source==null)throw new IOException("Invalid download checkpoint.");
        try{
            JSONObject fields=new JSONObject().put("id",id).put("url",source.toASCIIString()).put("name",name)
                    .put("page",page==null?null:page.toASCIIString()).put("captured",context!=null)
                    .put("subtitle",subtitle).put("offset",offset).put("retry",retry)
                    .put("needsLink",needsLink).put("publishing",publishing).put("rateKiB",rate)
                    .put("wifiOnly",conditions.wifiOnly).put("minimumBattery",conditions.minimumBattery)
                    .put("startOnCharger",conditions.startOnCharger).put("dataPause",dataPause);
            if(context!=null){
                fields.put("origin",context.origin).put("agent",context.userAgent).put("referer",context.referer);
            }
            if(userAgent!=null)fields.put("fileAgent",userAgent);
            if(offset>0&&identity!=null)fields.put("length",identity.length).put("etag",identity.tag);
            write(destination.write(fields));
        }catch(JSONException invalid){throw new IOException("Could not encode the download checkpoint.",invalid);}
    }

    void write(JSONObject fields)throws IOException{
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("Could not open download storage.");
        byte[] encoded=fields.toString().getBytes(StandardCharsets.UTF_8);
        if(encoded.length>MAX_RECORD_BYTES)throw new IOException("The download checkpoint is too large.");
        FileOutputStream output=record.startWrite();
        try{
            output.write(encoded);
            output.getFD().sync();
            record.finishWrite(output);
        }catch(IOException|RuntimeException failure){
            record.failWrite(output);
            throw failure;
        }
    }

    Saved read(){
        return parseDirect(readFields());
    }

    static Saved parseDirect(JSONObject fields){
        if(fields==null||"hls".equals(fields.optString("kind")))return null;
        try{
            String id=fields.getString("id");
            if(!validId(id))return null;
            boolean captured=fields.getBoolean("captured");
            URI candidate=URI.create(fields.getString("url"));
            URI url=captured?BrowserDownloadProtocol.capturedAddress(candidate):BrowserDownloadProtocol.direct(candidate.toASCIIString());
            if(url==null)return null;
            return new Saved(id,url,BrowserRules.browsingHttps(fields.optString("page",null)),playback(fields,captured),fields);
        }catch(JSONException|RuntimeException invalid){return null;}
    }

    // Strict raw AtomicFile handoff for queue opt-in only. v1 recovery below
    // intentionally keeps its existing nullable behavior.
    byte[] readLegacyEncoded() throws IOException {
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
        requireLegacyDirectory();
        for (String suffix : new String[]{"", ".bak", ".new"}) {
            java.nio.file.Path file = legacyFile(suffix).toPath();
            if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Legacy checkpoint is not a regular file.");
            }
        }
        try (InputStream input = record.openRead()) {
            byte[] bytes = new byte[MAX_RECORD_BYTES + 1];
            int length = 0;
            for (int count; length < bytes.length
                    && (count = input.read(bytes, length, bytes.length - length)) > 0;) {
                length += count;
            }
            if (length == 0 || length > MAX_RECORD_BYTES) throw new IOException("Invalid legacy checkpoint size.");
            return Arrays.copyOf(bytes, length);
        } catch (FileNotFoundException absent) {
            if (hasLegacyFiles()) throw new IOException("Legacy checkpoint is unavailable.");
            return null;
        }
    }

    void retireLegacyEncoded(byte[] expected) throws IOException {
        if (expected == null || !Arrays.equals(expected, readLegacyEncoded())) {
            throw new IOException("Legacy checkpoint changed during queue migration.");
        }
        // Remove only current.json and its AtomicFile metadata, never staged parts.
        record.delete();
        confirmLegacyRetired();
    }

    void confirmLegacyRetired() throws IOException {
        if (Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return;
        requireLegacyDirectory();
        if (hasLegacyFiles()) throw new IOException("Could not retire the legacy download checkpoint.");
        // Ensure an earlier successful unlink cannot reappear after a crash.
        try (FileChannel channel = FileChannel.open(directory.toPath(), StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private void requireLegacyDirectory() throws IOException {
        if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Legacy download storage is not a directory.");
        }
    }

    private File legacyFile(String suffix) {
        return new File(record.getBaseFile().getPath() + suffix);
    }

    private boolean hasLegacyFiles() {
        for (String suffix : new String[]{"", ".bak", ".new"}) {
            if (!Files.notExists(legacyFile(suffix).toPath(), LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    JSONObject readFields(){
        try(InputStream input=record.openRead()){
            byte[] bytes=new byte[MAX_RECORD_BYTES+1];
            int length=0;
            for(int count;length<bytes.length&&(count=input.read(bytes,length,bytes.length-length))>0;)length+=count;
            if(length>MAX_RECORD_BYTES)return null;
            return new JSONObject(new String(bytes,0,length,StandardCharsets.UTF_8));
        }catch(IOException|JSONException|RuntimeException invalid){return null;}
    }

    void clear(String id){
        JSONObject saved=readFields();
        if(saved!=null&&id.equals(saved.optString("id")))record.delete();
        for(String part:new String[]{"","-video","-audio"})
            try{Files.deleteIfExists(stage(id,part).toPath());}catch(IOException ignored){}
    }

    void recoverStage(Saved saved)throws IOException{
        recoverStage(stage(saved.id),saved.offset);
    }

    static void recoverStage(File file,long offset)throws IOException{
        if(offset==0){
            Files.deleteIfExists(file.toPath());
            return;
        }
        if(!file.isFile()||file.length()<offset)throw new IOException("The partial download is missing.");
        if(file.length()>offset)try(RandomAccessFile partial=new RandomAccessFile(file,"rw")){
            partial.setLength(offset);
        }
    }

    static BrowserDownloadProtocol.PlaybackContext playback(JSONObject fields,boolean captured){
        if(!captured)return null;
        URI origin=BrowserRules.browsingHttps(fields.optString("origin",null));
        return new BrowserDownloadProtocol.PlaybackContext(origin,fields.optString("agent",null),
                BrowserRules.browsingHttps(fields.optString("referer",null)));
    }

    static boolean validId(String id){
        return id!=null&&id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    static final class Saved{
        final String userAgent;
        final String id,name,tag;
        final URI url,page;
        final BrowserDownloadProtocol.PlaybackContext playback;
        final BrowserDownloadDestination.Location destination;
        final int rate,minimumBattery,dataPause;
        final boolean subtitle,needsLink,publishing,wifiOnly,startOnCharger;
        final long offset,length,retry;

        Saved(String id,URI url,URI page,BrowserDownloadProtocol.PlaybackContext playback,JSONObject fields)throws JSONException{
            this.id=id;this.url=url;this.page=page;this.playback=playback;
            name=fields.getString("name");
            userAgent=BrowserDownloadProtocol.validUserAgent(fields.optString("fileAgent",null));
            destination=BrowserDownloadDestination.Location.read(fields);
            rate=fields.optInt("rateKiB",0);
            dataPause=fields.optInt("dataPause",0);
            wifiOnly=fields.optBoolean("wifiOnly");
            startOnCharger=fields.optBoolean("startOnCharger");
            minimumBattery=fields.optInt("minimumBattery",0);
            subtitle=fields.getBoolean("subtitle");
            offset=fields.getLong("offset");
            length=fields.optLong("length",-1);
            tag=fields.optString("etag",null);
            retry=fields.optLong("retry",0);
            needsLink=fields.optBoolean("needsLink");
            publishing=fields.optBoolean("publishing");
        }
    }
}
