package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** One optional position local to this installation, separate from authoritative schedules. */
final class StudyReviewPositionStore {
    private static final Object FILE_LOCK=new Object();
    private final AtomicFile file;

    StudyReviewPositionStore(Context context){
        this(new File(context.getNoBackupFilesDir(),"study-review-position"));
    }
    StudyReviewPositionStore(File isolatedFile){file=new AtomicFile(isolatedFile);}

    StudyReviewPosition read(){
        synchronized(FILE_LOCK){
            try(FileInputStream in=file.openRead()){
                byte[] bytes=new byte[StudyReviewPosition.MAX_LENGTH+1];
                int count=0;
                while(count<bytes.length){
                    int n=in.read(bytes,count,bytes.length-count);
                    if(n<0)break;
                    if(n==0)return null;
                    count+=n;
                }
                if(count>=bytes.length)return null;
                return StudyReviewPosition.parse(new String(bytes,0,count,StandardCharsets.US_ASCII));
            }catch(IOException ignored){return null;}
        }
    }
    boolean save(StudyReviewPosition position){
        synchronized(FILE_LOCK){
            FileOutputStream out=null;
            try{
                out=file.startWrite();
                out.write(position.encode().getBytes(StandardCharsets.US_ASCII));
                out.getFD().sync();
                file.finishWrite(out);
                StudyReviewPosition verified=read();
                return verified!=null&&verified.encode().equals(position.encode());
            }catch(IOException problem){
                if(out!=null)file.failWrite(out);
                return false;
            }
        }
    }
    void clearIfDeck(long deck){
        synchronized(FILE_LOCK){
            StudyReviewPosition current=read();
            if(current!=null&&current.deck==deck)file.delete();
        }
    }
}
