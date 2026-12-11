package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Bounded, local review recipe. It contains no file bytes, duplicate proof, or deletion consent. */
final class CleanerReviewState {
    static final int MAX_MARKS=512;
    private static final int MAX_BYTES=1024*1024;
    final CleanerSheet.Mode mode;
    final String scope,extensions,query;
    final int age,size,view,sort;
    final boolean onlySelected;
    final List<String> excluded;
    final List<Mark> marks;

    static final class Mark {
        final String path,identity,keeper,keeperIdentity;
        final boolean selected;
        Mark(String path,String identity,String keeper,String keeperIdentity,boolean selected){
            this.path=path;this.identity=identity;this.keeper=keeper;this.keeperIdentity=keeperIdentity;this.selected=selected;
        }
    }

    CleanerReviewState(CleanerSheet.Mode mode,String scope,int age,int size,String extensions,List<String> excluded,
                       String query,int view,int sort,boolean onlySelected,List<Mark> marks){
        this.mode=mode;this.scope=scope;this.age=age;this.size=size;this.extensions=extensions;this.query=query;
        this.view=view;this.sort=sort;this.onlySelected=onlySelected;
        this.excluded=Collections.unmodifiableList(new ArrayList<>(excluded));
        this.marks=Collections.unmodifiableList(new ArrayList<>(marks));
    }

    private static AtomicFile file(Context context,boolean duplicates){
        return new AtomicFile(new File(context.getNoBackupFilesDir(),
                duplicates?"duplicate-review-v1.json":"cleaner-review-v1.json"));
    }

    static synchronized boolean exists(Context context,boolean duplicates){return file(context,duplicates).getBaseFile().isFile();}

    static synchronized void save(Context context,boolean duplicates,CleanerReviewState state)throws Exception{
        if(state.marks.size()>MAX_MARKS)throw new IOException("Save up to "+MAX_MARKS+" choices.");
        JSONArray marks=new JSONArray();
        for(Mark mark:state.marks){
            JSONObject value=new JSONObject().put("path",mark.path).put("identity",mark.identity)
                    .put("selected",mark.selected);
            if(mark.keeper!=null)value.put("keeper",mark.keeper).put("keeperIdentity",mark.keeperIdentity);
            marks.put(value);
        }
        byte[] bytes=new JSONObject().put("v",1).put("mode",state.mode.name())
                .put("scope",state.scope==null?JSONObject.NULL:state.scope)
                .put("extensions",state.extensions).put("excluded",new JSONArray(state.excluded))
                .put("age",state.age).put("size",state.size).put("view",state.view).put("sort",state.sort)
                .put("query",state.query).put("selectedOnly",state.onlySelected).put("marks",marks)
                .toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length>MAX_BYTES)throw new IOException("The saved review is too large.");
        AtomicFile destination=file(context,duplicates);
        FileOutputStream write=destination.startWrite();
        try{write.write(bytes);destination.finishWrite(write);}
        catch(IOException failure){destination.failWrite(write);throw failure;}
    }

    static synchronized CleanerReviewState read(Context context,boolean duplicates)throws Exception{
        try(java.io.FileInputStream input=file(context,duplicates).openRead();
            java.io.ByteArrayOutputStream buffer=new java.io.ByteArrayOutputStream()){
            byte[] block=new byte[8192];
            int count;
            while((count=input.read(block))!=-1){
                if(buffer.size()>MAX_BYTES-count)throw new IOException("The saved review is too large.");
                buffer.write(block,0,count);
            }
            JSONObject value=new JSONObject(new String(buffer.toByteArray(),StandardCharsets.UTF_8));
            if(value.getInt("v")!=1)throw new IOException("Saved review format is unavailable.");
            JSONArray exclusions=value.getJSONArray("excluded"),rows=value.getJSONArray("marks");
            if(exclusions.length()>24||rows.length()>MAX_MARKS)throw new IOException("Invalid saved review.");
            List<String> excluded=new ArrayList<>();
            for(int i=0;i<exclusions.length();i++)excluded.add(exclusions.getString(i));
            List<Mark> marks=new ArrayList<>();
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.getJSONObject(i);
                marks.add(new Mark(row.getString("path"),row.getString("identity"),row.optString("keeper",null),
                        row.optString("keeperIdentity",null),row.getBoolean("selected")));
            }
            String query=value.getString("query"), extensions=value.getString("extensions");
            if(query.length()>120||extensions.length()>400)throw new IOException("Invalid saved filter.");
            return new CleanerReviewState(CleanerSheet.Mode.valueOf(value.getString("mode")),
                    value.isNull("scope")?null:value.getString("scope"),value.getInt("age"),value.getInt("size"),
                    extensions,excluded,query,value.getInt("view"),value.getInt("sort"),
                    value.getBoolean("selectedOnly"),marks);
        }
    }
}
