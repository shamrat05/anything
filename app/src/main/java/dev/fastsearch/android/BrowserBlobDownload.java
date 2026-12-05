package dev.fastsearch.android;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONObject;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/** Exports one approved, document-owned Blob through a bounded, pull-based reader. */
@androidx.annotation.RequiresApi(29)
final class BrowserBlobDownload {
    static final int MAX_BYTES=16*1024*1024;
    private static final int CHUNK_BYTES=128*1024;
    private static final String READER="window[Symbol.for('anything.blob.download')]";

    final String id=UUID.randomUUID().toString();
    final String address,name,mime;
    final int size;
    private final byte[] inline;
    private final ArrayBlockingQueue<String> chunks=new ArrayBlockingQueue<>(1);
    private volatile boolean cancelled;
    private volatile int requestedOffset=-1;

    BrowserBlobDownload(String address,String name,String mime,int size){
        this(address,name,mime,size,null);
    }

    private BrowserBlobDownload(String address,String name,String mime,int size,byte[] inline){
        this.address=address;this.name=name;this.mime=mime;this.size=size;
        this.inline=inline;
    }

    static final class InlineFile {
        final String mime;
        final byte[] bytes;

        InlineFile(String mime,byte[] bytes){this.mime=mime;this.bytes=bytes;}
        BrowserBlobDownload named(String name){return new BrowserBlobDownload(null,name,mime,bytes.length,bytes);}
    }

    static InlineFile parseDataUrl(String url)throws IOException{
        if(url==null||!url.startsWith("data:")||url.length()>3L*MAX_BYTES+256)
            throw new IOException("Invalid inline download.");
        int comma=url.indexOf(',');
        if(comma<5||comma>256)throw new IOException("Invalid inline download metadata.");
        String[] fields=url.substring(5,comma).split(";",-1);
        String mime=fields[0].isEmpty()?"text/plain":mimeOrBinary(fields[0]);
        boolean base64=fields.length>1&&fields[fields.length-1].equalsIgnoreCase("base64");
        int bound=base64?(MAX_BYTES+2)/3*4:MAX_BYTES;
        ByteArrayOutputStream data=new ByteArrayOutputStream(Math.min(64*1024,url.length()-comma));
        for(int index=comma+1;index<url.length();){
            int value=url.codePointAt(index);
            if(value=='#')break;
            index+=Character.charCount(value);
            if(value=='%'){
                if(index+1>=url.length())throw new IOException("Invalid percent encoding.");
                int hi=Character.digit(url.charAt(index++),16),lo=Character.digit(url.charAt(index++),16);
                if(hi<0||lo<0)throw new IOException("Invalid percent encoding.");
                data.write((hi<<4)|lo);
            }else if(value<128)data.write(value);
            else {
                byte[] encoded=new String(Character.toChars(value)).getBytes(StandardCharsets.UTF_8);
                data.write(encoded,0,encoded.length);
            }
            if(data.size()>bound)throw new IOException("Page-generated file is too large.");
        }
        byte[] bytes=data.toByteArray();
        if(base64)try{bytes=java.util.Base64.getDecoder().decode(bytes);}
        catch(IllegalArgumentException invalid){throw new IOException("Invalid base64 file.",invalid);}
        if(bytes.length>MAX_BYTES)throw new IOException("Page-generated file is too large.");
        return new InlineFile(mime,bytes);
    }

    static String mimeOrBinary(String mime){
        return mime!=null&&mime.matches("[A-Za-z0-9!#$&^_.+-]{1,63}/[A-Za-z0-9!#$&^_.+-]{1,63}")
                ?mime:"application/octet-stream";
    }

    static boolean isAttachment(String disposition){
        if(disposition==null||disposition.length()>1024)return false;
        int separator=disposition.indexOf(';');
        String type=separator<0?disposition:disposition.substring(0,separator);
        return "attachment".equalsIgnoreCase(type.trim());
    }

    static boolean fromPage(String address,java.net.URI page){
        if(address==null||page==null)return false;
        String prefix="blob:https://"+page.getRawAuthority()+"/";
        return address.startsWith(prefix)&&address.substring(prefix.length()).matches(
                "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    }

    static String inspectScript(String address){
        return READER+"?.("+JSONObject.quote(address)+")";
    }

    String readScript(int offset,int size){
        return READER+"?.("+JSONObject.quote(address)+","+JSONObject.quote(id)+","+offset+","+size+")";
    }

    void receive(String job,int offset,String data){
        if(!cancelled&&id.equals(job)&&requestedOffset==offset&&data.length()<=(CHUNK_BYTES+2)/3*4)
            chunks.offer(data);
    }

    void cancel(){cancelled=true;}

    Uri save(Context app,BrowserDownloadDestination.Location location,BiConsumer<Integer,Integer> request)
            throws Exception{
        if(size<0||size>MAX_BYTES)throw new IOException("Invalid page file size.");
        check();
        location.requireFolderPermission(app);
        File staging=File.createTempFile("browser-blob-",".part",app.getCacheDir());
        try{
            try(FileOutputStream output=new FileOutputStream(staging)){
                for(int offset=0;offset<size;){
                    check();
                    int count=Math.min(CHUNK_BYTES,size-offset);
                    if(inline!=null)output.write(inline,offset,count);
                    else{
                        requestedOffset=offset;
                        request.accept(offset,count);
                        byte[] bytes=awaitChunk();
                        requestedOffset=-1;
                        if(bytes.length!=count)throw new IOException("Incomplete browser file chunk.");
                        output.write(bytes);
                    }
                    offset+=count;
                }
            }
            check();
            try(BrowserDownloadDestination output=BrowserDownloadDestination.reserve(app,name,mime,location.path(app,name))){
                output.verifyCopy(staging,size,this::check,MAX_BYTES);
                location.requireFolderPermission(app);
                check();
                if(!output.publish())throw new IOException("Android could not confirm the saved file.");
                return output.uri();
            }
        }finally{
            staging.delete();
        }
    }

    private byte[] awaitChunk()throws IOException,InterruptedException{
        for(int attempt=0;attempt<32;attempt++){
            check();
            String data=chunks.poll(250,TimeUnit.MILLISECONDS);
            if(data!=null)return Base64.decode(data,Base64.NO_WRAP);
        }
        throw new IOException("WebView did not supply the approved file.");
    }

    private void check()throws InterruptedIOException{
        if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException();
    }
}
