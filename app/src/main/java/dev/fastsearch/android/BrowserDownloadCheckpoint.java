package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Durable state for the browser's single active transfer slot. */
final class BrowserDownloadCheckpoint {
    private static final int MAX_RECORD_BYTES=768*1024;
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
        if(!validId(id)||source==null)throw new IOException("Invalid download checkpoint.");
        try{
            JSONObject fields=new JSONObject().put("id",id).put("url",source.toASCIIString()).put("name",name)
                    .put("page",page==null?null:page.toASCIIString()).put("captured",context!=null)
                    .put("subtitle",subtitle).put("offset",offset).put("retry",retry)
                    .put("needsLink",needsLink).put("publishing",publishing).put("rateKiB",rate)
                    .put("wifiOnly",conditions.wifiOnly).put("minimumBattery",conditions.minimumBattery)
                    .put("startOnCharger",conditions.startOnCharger).put("dataPause",dataPause);
            if(context!=null){
                fields.put("origin",context.origin).put("agent",context.userAgent);
            }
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
        JSONObject fields=readFields();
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
        return new BrowserDownloadProtocol.PlaybackContext(origin,fields.optString("agent",null));
    }

    static boolean validId(String id){
        return id!=null&&id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    static final class Saved{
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
