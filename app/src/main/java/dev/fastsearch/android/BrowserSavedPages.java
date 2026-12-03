package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Browser text snapshots and optional web archives live in app-private storage. */
final class BrowserSavedPages {
    static final int TEXT_LIMIT=80_000;
    private static final int MAX_BYTES=512*1024, MAX_PAGES=40;
    private static final long ARCHIVE_LIMIT=8L*1024*1024;
    private static final Object LOCK=new Object();
    private final File directory;
    private final File archiveDirectory;

    BrowserSavedPages(Context context){
        directory=new File(context.getNoBackupFilesDir(),"browser-saved-pages-v1");
        archiveDirectory=new File(context.getNoBackupFilesDir(),"browser-saved-layout-v1");
    }

    static final class Page {
        final URI address;
        final String title,text;
        final String archive;
        final long time;

        Page(URI address,String title,String text,long time,String archive){
            this.address=address;this.title=title;this.text=text;this.time=time;this.archive=archive;
        }
    }

    void save(URI address,String title,String text)throws IOException{
        save(address,title,text,null);
    }

    File archiveDraft()throws IOException{
        if(!archiveDirectory.isDirectory()&&!archiveDirectory.mkdirs()&&!archiveDirectory.isDirectory())
            throw new IOException("Could not open saved page storage.");
        return new File(archiveDirectory,UUID.randomUUID()+".mhtml");
    }

    File archive(String name){
        if(name==null||!name.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.mhtml"))return null;
        File file=new File(archiveDirectory,name);
        try{
            if(!archiveDirectory.getCanonicalFile().equals(file.getCanonicalFile().getParentFile()))return null;
        }catch(IOException unavailable){return null;}
        return file.isFile()&&file.length()>0&&file.length()<=ARCHIVE_LIMIT?file:null;
    }

    void save(URI address,String title,String text,File draft)throws IOException{
        if(address==null||BrowserRules.browsingHttps(address.toASCIIString())==null
                ||text.trim().isEmpty()||text.length()>TEXT_LIMIT)throw new IOException("Invalid offline page.");
        String newArchive=draft==null?null:draft.getName();
        if(draft!=null&&!draft.equals(archive(newArchive)))throw new IOException("The page layout could not be saved within 8 MiB.");
        synchronized(LOCK){
            if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("Could not open saved pages.");
            AtomicFile destination=file(address);
            Page existing=read(destination.getBaseFile());
            if(!destination.getBaseFile().exists()&&files().length>=MAX_PAGES)
                throw new IOException("Remove a saved page to make room.");
            byte[] bytes;
            try{
                bytes=new JSONObject().put("url",address.toASCIIString()).put("title",title)
                        .put("text",text).put("time",System.currentTimeMillis())
                        .put("archive",newArchive!=null?newArchive:existing==null?null:existing.archive)
                        .toString().getBytes(StandardCharsets.UTF_8);
            }catch(JSONException invalid){throw new IOException("Could not prepare the offline page.",invalid);}
            if(bytes.length>MAX_BYTES)throw new IOException("This page is too large to save offline.");
            FileOutputStream out=destination.startWrite();
            try{
                out.write(bytes);
                out.getFD().sync();
                destination.finishWrite(out);
            }catch(IOException problem){destination.failWrite(out);throw problem;}
            if(newArchive!=null&&existing!=null&&!newArchive.equals(existing.archive))discardArchive(existing.archive);
        }
    }

    List<Page> list(){
        synchronized(LOCK){
            List<Page> pages=new ArrayList<>();
            for(File snapshot:files()){
                Page page=read(snapshot);
                if(page!=null)pages.add(page);
            }
            pages.sort(Comparator.comparingLong((Page page)->page.time).reversed());
            return pages;
        }
    }

    boolean remove(Page page){
        synchronized(LOCK){
            AtomicFile snapshot=file(page.address);
            Page current=read(snapshot.getBaseFile());
            if(current==null||current.time!=page.time)return false;
            snapshot.delete();
            if(!snapshot.getBaseFile().exists())discardArchive(current.archive);
            return !snapshot.getBaseFile().exists();
        }
    }

    private File[] files(){
        File[] matches=directory.listFiles((parent,name)->name.matches("[a-f0-9-]{36}\\.json"));
        return matches==null?new File[0]:matches;
    }

    private AtomicFile file(URI address){
        String name=UUID.nameUUIDFromBytes(address.toASCIIString().getBytes(StandardCharsets.UTF_8)).toString();
        return new AtomicFile(new File(directory,name+".json"));
    }

    private Page read(File snapshot){
        if(snapshot.length()>MAX_BYTES)return null;
        try(InputStream input=new AtomicFile(snapshot).openRead()){
            byte[] bytes=new byte[(int)snapshot.length()];
            int at=0;
            while(at<bytes.length){
                int count=input.read(bytes,at,bytes.length-at);
                if(count<=0)return null;
                at+=count;
            }
            if(input.read()!=-1)return null;
            JSONObject body=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
            URI address=BrowserRules.browsingHttps(body.getString("url"));
            String text=body.getString("text"),title=body.getString("title");
            long time=body.getLong("time");
            if(address==null||!snapshot.equals(file(address).getBaseFile())||text.trim().isEmpty()
                    ||text.length()>TEXT_LIMIT||title.isEmpty()||title.length()>180||time<=0)return null;
            String name=body.optString("archive",null);
            return new Page(address,title,text,time,archive(name)!=null?name:null);
        }catch(IOException|JSONException|RuntimeException unreadable){return null;}
    }

    private void discardArchive(String name){
        File previous=archive(name);
        if(previous!=null)previous.delete();
    }
}
