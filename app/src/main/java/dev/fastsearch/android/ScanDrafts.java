package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.*;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Android bitmap adapter around the app-private draft library; never changes source images. */
final class ScanDrafts {
    private static final int MARK_EDGE=900;
    private static final long MARK_PIXELS=360_000;
    private ScanDrafts(){}

    private static File library(Context context){return new File(context.getNoBackupFilesDir(),"scan-drafts-v1");}

    static List<ScanDraftPacket.Summary> list(Context app)throws IOException{
        return ScanDraftPacket.list(library(app),ScanDocuments::checkInterrupted);
    }

    static ScanDraftPacket.Summary keep(Context app,File working,String name,List<ScanPdf.Page> pages)throws IOException{
        List<ScanDraftPacket.Entry> entries=new ArrayList<>();
        List<File> temporary=new ArrayList<>();
        try{
            for(ScanPdf.Page page:pages){
                ScanDocuments.checkInterrupted();
                ScanMark mark=page.mark;File png=null;float[] placement=null;
                if(mark!=null){
                    if(!boundedMark(mark.image.getWidth(),mark.image.getHeight()))
                        throw new IOException("A visual mark is too large to keep in this draft.");
                    png=File.createTempFile("draft-mark-", ".png",working);
                    temporary.add(png);
                    try(OutputStream stream=new BufferedOutputStream(new FileOutputStream(png))){
                        if(!mark.image.compress(Bitmap.CompressFormat.PNG,100,stream))
                            throw new IOException("Could not keep a visual mark. The current scan is unchanged.");
                    }
                    placement=new float[]{mark.x,mark.y,mark.size,mark.opacity};
                }
                entries.add(new ScanDraftPacket.Entry(page.source,page.quarterTurns,page.tuning,png,placement));
            }
            ScanDocuments.checkInterrupted();
            return ScanDraftPacket.save(library(app),name,entries,ScanDocuments::checkInterrupted);
        }catch(OutOfMemoryError unavailable){
            throw new IOException("Not enough memory to keep this draft. The current scan is unchanged.",unavailable);
        }finally{for(File file:temporary)file.delete();}
    }

    static final class Opened {
        final File working;
        final List<ScanPdf.Page> pages;
        Opened(File working,List<ScanPdf.Page> pages){this.working=working;this.pages=pages;}
    }

    static Opened open(Context app,String id)throws IOException{
        ScanDraftPacket.Restored saved=ScanDraftPacket.restore(library(app),id,app.getCacheDir(),ScanDocuments::checkInterrupted);
        List<ScanPdf.Page> pages=new ArrayList<>();
        boolean success=false;
        try{
            for(ScanDraftPacket.Entry entry:saved.entries){
                ScanDocuments.checkInterrupted();
                ScanPdf.Page page=ScanPdf.openPage(entry.photo);
                pages.add(page); // also clean up if its edit can't be applied
                page.quarterTurns=entry.turns;
                page.adjust(entry.tuning);
                if(entry.markFile!=null){
                    BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
                    BitmapFactory.decodeFile(entry.markFile.getPath(),bounds);
                    if(!"image/png".equals(bounds.outMimeType)||!boundedMark(bounds.outWidth,bounds.outHeight))
                        throw new IOException("A saved visual mark is unreadable. The saved draft was not changed.");
                    BitmapFactory.Options pixels=new BitmapFactory.Options();pixels.inPreferredConfig=Bitmap.Config.ARGB_8888;
                    Bitmap image=BitmapFactory.decodeFile(entry.markFile.getPath(),pixels);
                    if(image==null)throw new IOException("A saved visual mark could not open.");
                    page.mark=new ScanMark(image,entry.mark[0],entry.mark[1],entry.mark[2],entry.mark[3]);
                    Files.delete(entry.markFile.toPath());
                }
            }
            ScanDocuments.checkInterrupted();
            success=true;return new Opened(saved.directory,pages);
        }catch(OutOfMemoryError unavailable){
            throw new IOException("Not enough memory to reopen this draft. It's still saved.",unavailable);
        }catch(IllegalArgumentException invalid){
            throw new IOException("A saved crop could not open. The saved draft was not changed.",invalid);
        }finally{
            if(!success){
                for(ScanPdf.Page page:pages){
                    Bitmap display=page.displayThumbnail();
                    if(display!=page.thumbnail)display.recycle();
                    page.thumbnail.recycle();
                    if(page.mark!=null)page.mark.image.recycle();
                }
                ScanDraftPacket.dropWorkspace(saved.directory);
            }
        }
    }

    static void delete(Context app,String id)throws IOException{
        ScanDraftPacket.delete(library(app),id);
    }
    private static boolean boundedMark(int w,int h){return w>0&&h>0&&w<=MARK_EDGE&&h<=MARK_EDGE&&(long)w*h<=MARK_PIXELS;}
}
