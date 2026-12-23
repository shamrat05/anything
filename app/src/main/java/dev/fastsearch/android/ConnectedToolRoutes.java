package dev.fastsearch.android;

import android.content.Context;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.StructStat;
import android.view.Menu;
import dev.fastsearch.core.FileEntry;
import java.io.IOException;

/** Opens a review without converting, saving, importing, sending, or executing anything. */
final class ConnectedToolRoutes {
    static final String PDF="Open in PDF to Word", STUDY="Open in Study";
    private ConnectedToolRoutes(){}
    static String offer(Context context,FileEntry entry){
        if(entry==null||entry.directory)return null;
        if(ToolInputPicker.offer(context,entry.path(),ToolInputPicker.Profile.PDF))
            return PdfToWordActivity.available()?PDF:null;
        return studyProfile(context,entry.path())==null?null:STUDY;
    }
    static void add(Menu menu,Context context,FileEntry file){
        String action=offer(context,file);
        if(action!=null)menu.add(action).setIcon(R.drawable.ic_document);
    }
    static Intent prepare(Context context,FileEntry entry,String action)throws Exception{
        if(!action.equals(offer(context,entry)))throw new IOException("Choose a supported readable file from local storage.");
        ToolInputPicker.Profile profile=PDF.equals(action)?ToolInputPicker.Profile.PDF:studyProfile(context,entry.path());
        ToolInputPicker.Selection selected=ToolInputPicker.capture(context,entry.path(),profile,null);
        try(ParcelFileDescriptor open=selected.open()){
            StructStat info=Os.fstat(open.getFileDescriptor());
            if((entry.size>=0&&entry.size!=info.st_size)
                    ||(entry.modified>0&&entry.modified/1000!=NativeDiscovery.modified(info)/1000))
                throw new IOException("This file changed. Refresh Files and try again.");
        }
        Intent intent=preview(context,entry,selected.identity,action);
        if(intent==null)throw new IOException("Can’t open the file in the requested tool.");
        return intent;
    }
    static Intent preview(Context context,FileEntry entry,String identity,String action){
        if(!action.equals(offer(context,entry)))return null;
        return PDF.equals(action)?PdfToWordActivity.fromFile(context,entry.path(),identity):
            StudyActivity.fromFile(context,entry.path(),identity);
    }
    private static ToolInputPicker.Profile studyProfile(Context context,String path){
        for(ToolInputPicker.Profile profile:new ToolInputPicker.Profile[]{ToolInputPicker.Profile.ANKI,ToolInputPicker.Profile.TSV,
                ToolInputPicker.Profile.STUDY_BACKUP})
            if(ToolInputPicker.offer(context,path,profile))return profile;
        return null;
    }
}
