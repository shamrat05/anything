package dev.fastsearch.android;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Non-exported isolated UID. Only a read-only descriptor and selected index enter PdfRenderer. */
public final class PdfTableIsolatedService extends Service {
    static final int EXTRACT=1,RESULT=2;
    private static final int MAX_WORDS=400,MAX_CHARS=24_000;
    private final Handler lifecycle=new Handler(android.os.Looper.getMainLooper());
    private final Runnable deadline=this::stopIsolatedParser;
    private volatile boolean inNativeJob;
    private HandlerThread parsing;
    private Messenger worker;
    @Override public void onCreate(){
        super.onCreate();
        parsing=new HandlerThread("pdf-table-untrusted-input");parsing.start();
        worker=new Messenger(new Handler(parsing.getLooper(),this::extract));
    }
    @Override public IBinder onBind(Intent intent){
        return android.os.Build.VERSION.SDK_INT>=35&&android.os.Process.isIsolated()?worker.getBinder():null;
    }
    @Override public void onDestroy(){
        lifecycle.removeCallbacks(deadline);
        if(parsing!=null)parsing.quitSafely();
        super.onDestroy();
        if(inNativeJob)stopIsolatedParser();
    }
    private void stopIsolatedParser(){
        if(inNativeJob&&android.os.Build.VERSION.SDK_INT>=35&&android.os.Process.isIsolated())
            android.os.Process.killProcess(android.os.Process.myPid());
    }

    private boolean extract(Message message){
        if(message.what!=EXTRACT)return false;
        Bundle reply;
        inNativeJob=true;lifecycle.postDelayed(deadline,11_000);
        try(ParcelFileDescriptor input=message.getData().getParcelable("input")){
            if(input==null||message.replyTo==null)throw new IOException("No read-only PDF was opened.");
            if(android.os.Build.VERSION.SDK_INT<android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM
                    ||!android.os.Process.isIsolated())
                throw new IOException("The private PDF parser is not available.");
            // There is no path, provider token, network or writable descriptor available here.
            int page=message.arg2;
            try(AndroidPdfWordSource source=AndroidPdfWordSource.open(input)){
                int pages=source.pageCount();
                if(pages<1||pages>4096||page<0||page>=pages)throw new IOException("This PDF page is outside the supported range.");
                reply=pack(source.read(page),pages);
            }
        }catch(SecurityException denied){reply=error(PdfTableIsolatedService.this.getString(R.string.pdf_table_isolated_service_ui_locked_or_protected_pdf_files_cannot_be_converted));}
        catch(IOException refused){reply=error(refused.getMessage()==null?PdfTableIsolatedService.this.getString(R.string.pdf_table_isolated_service_ui_the_selected_pdf_page_could_not_be_read):refused.getMessage());}
        catch(Exception|LinkageError refused){reply=error(PdfTableIsolatedService.this.getString(R.string.pdf_table_isolated_service_ui_this_pdf_or_android_s_text_analysis_is));}
        finally{inNativeJob=false;lifecycle.removeCallbacks(deadline);}
        if(message.replyTo!=null)try{
            Message answer=Message.obtain();answer.what=RESULT;answer.arg1=message.arg1;answer.arg2=message.arg2;
            answer.setData(reply);message.replyTo.send(answer);
        }catch(RemoteException unbound){/* Activity no longer wants the results. */}
        return true;
    }

    private static Bundle error(String message){Bundle value=new Bundle();value.putString("error",message);return value;}
    private static Bundle pack(PdfWordGeometry.Page page,int pages)throws IOException{
        if(page.words.size()>MAX_WORDS||!page.rulings.isEmpty())throw invalid();
        ArrayList<String> words=new ArrayList<>(page.words.size());
        double[] positions=new double[page.words.size()*4];
        int i=0,characters=0;
        for(PdfWordGeometry.Word w:page.words){
            if((characters+=w.text.length())>MAX_CHARS)throw invalid();
            words.add(w.text);positions[i++]=w.left;positions[i++]=w.top;positions[i++]=w.right;positions[i++]=w.bottom;
        }
        Bundle out=new Bundle();
        out.putStringArrayList("words",words);out.putDoubleArray("coords",positions);out.putInt("pages",pages);
        out.putDouble("width",page.width);out.putDouble("height",page.height);
        return out;
    }

    static final class Result {
        final PdfWordGeometry.Page page;
        final int pages;
        Result(PdfWordGeometry.Page page,int pages){this.page=page;this.pages=pages;}
    }

    static Result unpack(Bundle in,int requestedPage)throws IOException{
        if(in.hasFileDescriptors())throw invalid();
        String error=in.getString("error");
        if(error!=null)throw new IOException(error.length()<=200?error:"The private PDF reader could not extract the page.");
        List<String> text=in.getStringArrayList("words");
        double[] positions=in.getDoubleArray("coords");
        int pages=in.getInt("pages");
        if(text==null||text.size()>MAX_WORDS||positions==null||positions.length!=text.size()*4
                ||pages<1||pages>4096||requestedPage<0||requestedPage>=pages)throw invalid();
        int i=0,characters=0;
        List<PdfWordGeometry.Word> words=new ArrayList<>(text.size());
        for(String word:text){
            if(word==null||word.length()>200||(characters+=word.length())>MAX_CHARS)throw invalid();
            words.add(new PdfWordGeometry.Word(word,positions[i++],positions[i++],positions[i++],positions[i++]));
        }
        return new Result(new PdfWordGeometry.Page(in.getDouble("width"),in.getDouble("height"),words,
                java.util.Collections.emptyList()),pages);
    }
    private static IOException invalid(){return new IOException("The private PDF reader returned invalid page geometry.");}
}
