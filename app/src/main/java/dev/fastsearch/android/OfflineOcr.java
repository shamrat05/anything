package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import java.io.IOException;

/** Shared OCR entry for scanner and locally verified previews. */
final class OfflineOcr {
    static final int MAX_TEXT_CHARS=80_000;
    enum Language {
        ENGLISH("English","eng"), BENGALI("Bengali (বাংলা)","ben");
        final String label,code;
        Language(String label,String code){this.label=label;this.code=code;}
    }
    interface Session {
        String read(Bitmap page,Language language)throws IOException;
        default java.util.List<ScanRasterPdf.Word> readWords(Bitmap page,Language language)throws IOException {
            throw new IOException("This OCR engine does not provide positioned words.");
        }
        void close();
    }
    private OfflineOcr(){}
    static String unavailable(){
        if(!BuildConfig.OCR_PACKAGED)return "Offline text recognition is not included in this build.";
        if(!android.os.Process.is64Bit())return "Offline text recognition requires a 64-bit Android app process. You can still scan and save PDFs.";
        return null;
    }
    static boolean supportsImage(String name,long size){
        if(name==null||size<=0||size>(20L<<20))return false;
        String lower=name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".jpg")||lower.endsWith(".jpeg")||lower.endsWith(".png");
    }
    static Session load(Context app)throws IOException{
        String reason=unavailable();
        if(reason!=null)throw new IOException(reason);
        try{
            Class<?> backend=Class.forName("dev.fastsearch.android.TesseractScanOcr");
            return (Session)backend.getDeclaredConstructor(Context.class).newInstance(app.getApplicationContext());
        }catch(java.lang.reflect.InvocationTargetException failed){
            if(failed.getCause() instanceof IOException)throw (IOException)failed.getCause();
            if(failed.getCause() instanceof Error&&!(failed.getCause() instanceof LinkageError)
                    &&!(failed.getCause() instanceof OutOfMemoryError))throw (Error)failed.getCause();
            throw new IOException("The offline text engine could not start. Try again after reopening Anything.",failed);
        }catch(ReflectiveOperationException|LinkageError|RuntimeException unavailable){
            throw new IOException("The offline text engine is unavailable on this build or device.",unavailable);
        }
    }
    static String bounded(String text)throws IOException{
        if(text==null||text.trim().isEmpty())return "";
        if(text.length()>MAX_TEXT_CHARS)throw new IOException("This page has too much text. Try scanning a smaller section.");
        return text;
    }
}
