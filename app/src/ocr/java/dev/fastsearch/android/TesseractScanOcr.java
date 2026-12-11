package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import com.googlecode.tesseract.android.ResultIterator;
import com.googlecode.tesseract.android.TessBaseAPI;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** One non-thread-safe engine, owned by the scanner worker; only pinned language assets are installed. */
public final class TesseractScanOcr implements OfflineOcr.Session {
    private static final String EN="7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2";
    private static final String BN="31163084c279aaebd376216f0c3d5c17ad4b5fee8db49dae79c20000b5de5964";
    private final Context app;
    private final File data;
    private TessBaseAPI api;
    private OfflineOcr.Language current;

    public TesseractScanOcr(Context app)throws IOException{
        this.app=app;
        data=new File(app.getNoBackupFilesDir(),"offline-ocr-fast-65727574");
        File models=new File(data,"tessdata");
        Files.createDirectories(models.toPath());
        TessBaseAPI engine=new TessBaseAPI();
        try{
            if(!"5.5.1".equals(engine.getVersion())||!"standard".equals(engine.getLibraryFlavor()))
                throw new IOException("Offline OCR engine build did not match.");
            api=engine;
        }finally{if(api==null)engine.recycle();}
    }

    @Override public String read(Bitmap page,OfflineOcr.Language language)throws IOException{
        if(api==null)throw new IOException("Offline OCR is unavailable.");
        ScanDocuments.checkInterrupted();
        try{
            prepare(language);
            float tilt=0;
            try{tilt=estimatedTilt(page);}
            catch(OutOfMemoryError unavailable){/* The estimate is optional. */}
            ScanDocuments.checkInterrupted();
            Read original=recognize(page,tilt!=0);
            String source=OfflineOcr.bounded(original.text);
            if(tilt==0||source.length()>OcrDeskew.MAX_COMPARE_CHARS)return source;
            Bitmap corrected;
            try{corrected=rotatedCopy(page,-tilt);}
            catch(OutOfMemoryError unavailable){return source;}
            try{
                Read retry=recognize(corrected,true);
                boolean useRetry=OcrDeskew.preferRetry(source,original.confidence,retry.text,retry.confidence);
                ScanDocuments.checkInterrupted();
                return useRetry ? OfflineOcr.bounded(retry.text) : source;
            }finally{corrected.recycle();}
        }catch(LinkageError|IllegalStateException|OutOfMemoryError failed){
            close();
            throw new IOException("Offline OCR could not read this page. Try a smaller, clear scan.");
        }
    }

    private void prepare(OfflineOcr.Language language)throws IOException{
        if(api==null)throw new IOException("Offline OCR is unavailable.");
        if(current!=language){
            current=null;
            File model=new File(data,"tessdata/"+language.code+".traineddata");
            OcrModelStore.ensure(model.toPath(),language==OfflineOcr.Language.ENGLISH?EN:BN,
                    ()->app.getAssets().open("ocr/tessdata/"+model.getName()));
            if(!api.init(data.getAbsolutePath()+"/",language.code,TessBaseAPI.OEM_LSTM_ONLY))
                throw new IOException("The offline language model could not be opened.");
            current=language;
        }
        api.setDebug(false);
    }

    @Override public List<ScanRasterPdf.Word> readWords(Bitmap page,OfflineOcr.Language language)throws IOException{
        ScanDocuments.checkInterrupted();
        try{
            prepare(language);
            // Do not deskew a separate image: these bounds must describe the exact exported pixels.
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT);
            api.setImage(page);
            try{
                String detected=OfflineOcr.bounded(api.getUTF8Text());
                ScanDocuments.checkInterrupted();
                List<ScanRasterPdf.Word> words=new ArrayList<>();
                if(detected.isEmpty())return words;
                ResultIterator iterator=api.getResultIterator();
                if(iterator==null)throw new IOException("Offline OCR could not position the detected text.");
                try{
                    int level=TessBaseAPI.PageIteratorLevel.RIL_WORD;
                    iterator.begin();
                    do{
                        ScanDocuments.checkInterrupted();
                        String text=iterator.getUTF8Text(level);
                        if(text==null||text.trim().isEmpty())continue;
                        int[] box=iterator.getBoundingBox(level);
                        if(box==null||box.length!=4||box[0]<0||box[1]<0||box[2]>page.getWidth()
                                ||box[3]>page.getHeight()||box[2]<=box[0]||box[3]<=box[1])
                            throw new IOException("Offline OCR could not place all detected words on the scan.");
                        if(words.size()>=ScanRasterPdf.MAX_WORDS)
                            throw new IOException("This page has too many words for searchable export. Try separate scans.");
                        boolean continuesLine=!iterator.isAtFinalElement(TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE,level);
                        words.add(new ScanRasterPdf.Word(text.trim(),box[0],box[1],box[2],box[3],continuesLine));
                    }while(iterator.next(level));
                }finally{iterator.delete();}
                if(words.isEmpty())throw new IOException("Offline OCR could not position the detected text.");
                return words;
            }finally{api.clear();}
        }catch(LinkageError|IllegalStateException|OutOfMemoryError failed){
            close();
            throw new IOException("Offline OCR could not read this page. Try a smaller, clear scan.",failed);
        }
    }

    private static final class Read {
        final String text;
        final int confidence;
        Read(String text,int confidence){this.text=text;this.confidence=confidence;}
    }

    private Read recognize(Bitmap pixels,boolean score)throws IOException{
        ScanDocuments.checkInterrupted();
        try{
            // A scan can have a full block, separate lines or spaced form entries.
            api.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT);
            api.setImage(pixels);
            String text=api.getUTF8Text(); // bounded to one page; this upstream API is blocking
            ScanDocuments.checkInterrupted();
            return new Read(text==null?"":text,score ? api.meanConfidence() : 0);
        }finally{api.clear();}
    }

    private static float estimatedTilt(Bitmap page){
        int w=page.getWidth(),h=page.getHeight();
        float scale=Math.min(1f,(float)OcrDeskew.SIDE/Math.max(w,h));
        int sw=Math.round(w*scale),sh=Math.round(h*scale);
        if(sw<128||sh<100)return 0;
        Bitmap small=Bitmap.createScaledBitmap(page,sw,sh,true);
        int[] pixels;
        try{pixels=new int[sw*sh];small.getPixels(pixels,0,sw,0,0,sw,sh);}
        finally{if(small!=page)small.recycle();}
        return OcrDeskew.estimate(pixels,sw,sh);
    }

    // Expanded (not cropped) on white. Apply no changes to the original Bitmap or the scan snapshot.
    private static Bitmap rotatedCopy(Bitmap page,float degrees){
        int w=page.getWidth(),h=page.getHeight();
        double angle=Math.toRadians(Math.abs(degrees));
        double rw=w*Math.cos(angle)+h*Math.sin(angle);
        double rh=w*Math.sin(angle)+h*Math.cos(angle);
        // Leave room for integer rounding without exceeding the normal OCR page ceilings.
        double scale=Math.min(1,Math.min(2398/Math.max(rw,rh),Math.sqrt(3_195_000/(rw*rh))));
        Bitmap copy=Bitmap.createBitmap((int)Math.ceil(rw*scale),(int)Math.ceil(rh*scale),Bitmap.Config.ARGB_8888);
        try{
            Canvas canvas=new Canvas(copy);
            canvas.drawColor(Color.WHITE);
            canvas.translate(copy.getWidth()/2f,copy.getHeight()/2f);
            canvas.scale((float)scale,(float)scale);
            canvas.rotate(degrees);
            canvas.drawBitmap(page,null,new RectF(-w/2f,-h/2f,w/2f,h/2f),new Paint(Paint.FILTER_BITMAP_FLAG));
            return copy;
        }catch(RuntimeException|OutOfMemoryError e){
            copy.recycle();
            throw e;
        }
    }

    @Override public void close(){
        TessBaseAPI old=api;api=null;current=null;
        if(old!=null)old.recycle();
    }
}
