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

/** Non-exported isolated process. Only a bounded read-only descriptor goes into the native parser. */
public final class PdfTextIsolatedService extends Service {
    static final int EXTRACT=1,RESULT=2,INSPECT=3,INSPECT_RASTER=4,RENDER_OCR=5;
    private HandlerThread thread;
    private Messenger worker;
    @Override public void onCreate(){
        super.onCreate();
        thread=new HandlerThread("pdf-selectable-text");thread.start();
        worker=new Messenger(new Handler(thread.getLooper(),this::extract));
    }
    @Override public IBinder onBind(Intent request){return worker.getBinder();}
    @Override public void onDestroy(){thread.quitSafely();super.onDestroy();}
    private boolean extract(Message incoming){
        if(incoming.what!=EXTRACT&&incoming.what!=INSPECT&&incoming.what!=INSPECT_RASTER&&incoming.what!=RENDER_OCR)return false;
        Bundle reply;
        try(ParcelFileDescriptor input=incoming.getData().getParcelable("input")){
            if(input==null)throw new IOException("No PDF was opened.");
            if(incoming.what==INSPECT||incoming.what==INSPECT_RASTER){
                reply=new Bundle();reply.putInt("total",incoming.what==INSPECT?PdfNativeText.inspect(input):PdfOcrRaster.inspect(input));
            }else if(incoming.what==RENDER_OCR){
                Bundle request=incoming.getData();
                try(ParcelFileDescriptor raster=request.getParcelable("raster")){
                    int[] dimensions=PdfOcrRaster.render(input,raster,request.getInt("page"),request.getInt("total"));
                    reply=new Bundle();reply.putIntArray("rasterSize",dimensions);
                }
            }else{
                Bundle request=incoming.getData();
                PdfWordRange range=PdfWordRange.of(request.getInt("first"),request.getInt("last"),request.getInt("total"));
                reply=pack(PdfNativeText.extract(input,range));
            }
        }catch(SecurityException denied){
            reply=error(PdfTextIsolatedService.this.getString(R.string.pdf_text_isolated_service_ui_locked_or_unsupported_protected_pdfs_are_not_converted));
        }catch(IOException refused){
            reply=error(refused.getMessage()==null?PdfTextIsolatedService.this.getString(R.string.pdf_text_isolated_service_ui_the_pdf_could_not_be_read):refused.getMessage());
        }catch(OutOfMemoryError exhausted){
            reply=error(PdfTextIsolatedService.this.getString(R.string.pdf_text_isolated_service_ui_the_private_pdf_reader_ran_out_of_memory));
        }catch(Exception|LinkageError refused){
            reply=error(PdfTextIsolatedService.this.getString(R.string.pdf_text_isolated_service_ui_this_pdf_or_android_s_text_extraction_is));
        }
        Message answer=Message.obtain();answer.what=RESULT;answer.arg1=incoming.arg1;answer.arg2=incoming.what;answer.setData(reply);
        if(incoming.replyTo!=null)try{incoming.replyTo.send(answer);}catch(RemoteException canceled){/* caller closed */}
        return true;
    }
    private static Bundle error(String text){Bundle b=new Bundle();b.putString("error",text);return b;}

    private static Bundle pack(List<PdfSelectableText.Page> pages){
        int[] sizes=new int[pages.size()];
        ArrayList<String> text=new ArrayList<>();
        ArrayList<float[]> bounds=new ArrayList<>();
        for(int p=0;p<pages.size();p++){
            sizes[p]=pages.get(p).chunks.size();
            for(PdfSelectableText.Chunk c:pages.get(p).chunks){
                text.add(c.text);
                float[] b=new float[c.boxes.size()*4];int i=0;
                for(PdfSelectableText.Box r:c.boxes){b[i++]=r.left;b[i++]=r.top;b[i++]=r.right;b[i++]=r.bottom;}
                bounds.add(b);
            }
        }
        // Write only flat platform primitives, never serialized library-specific objects.
        int total=0;int[] boxSizes=new int[bounds.size()];
        for(int i=0;i<bounds.size();i++){boxSizes[i]=bounds.get(i).length;total+=boxSizes[i];}
        float[] combined=new float[total];int offset=0;
        for(float[] rects:bounds){System.arraycopy(rects,0,combined,offset,rects.length);offset+=rects.length;}
        Bundle b=new Bundle();b.putIntArray("sizes",sizes);b.putStringArrayList("text",text);
        b.putIntArray("boxes",boxSizes);b.putFloatArray("coords",combined);return b;
    }

    static List<PdfSelectableText.Page> unpack(Bundle b)throws IOException{
        String error=b.getString("error");
        if(error!=null)throw new IOException(error);
        int[] sizes=b.getIntArray("sizes"),boxSizes=b.getIntArray("boxes");
        List<String> text=b.getStringArrayList("text");
        float[] coords=b.getFloatArray("coords");
        if(sizes==null||boxSizes==null||text==null||coords==null||text.size()!=boxSizes.length||coords.length%4!=0)
            throw new IOException("The extraction result was incomplete.");
        PdfSelectableText.limits(sizes.length,text.size(),coords.length/4,0);
        List<PdfSelectableText.Page> pages=new ArrayList<>();
        int chunk=0,index=0,chars=0;
        for(int size:sizes){
            if(size<0||size>text.size()-chunk)throw new IOException("The extraction result was incomplete.");
            List<PdfSelectableText.Chunk> entries=new ArrayList<>();
            for(int n=0;n<size;n++){
                int length=boxSizes[chunk];
                String s=text.get(chunk++);
                if(s==null||s.length()>PdfSelectableText.MAX_CHARS-chars||length<0||length%4!=0||length>coords.length-index)
                    throw new IOException("The extraction result was incomplete.");
                chars+=s.length();List<PdfSelectableText.Box> bounds=new ArrayList<>();
                for(int r=0;r<length;r+=4){
                    bounds.add(new PdfSelectableText.Box(coords[index],coords[index+1],coords[index+2],coords[index+3]));
                    index+=4;
                }
                entries.add(new PdfSelectableText.Chunk(s,bounds));
            }
            pages.add(new PdfSelectableText.Page(entries));
        }
        if(chunk!=text.size()||index!=coords.length)throw new IOException("The extraction result was incomplete.");
        return pages;
    }
}
