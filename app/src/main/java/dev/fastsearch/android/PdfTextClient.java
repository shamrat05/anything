package dev.fastsearch.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.util.List;
import java.util.function.BiConsumer;

/** Main-thread lifecycle owner. Closing/timing out drops the isolated service binding and draft. */
final class PdfTextClient implements ServiceConnection {
    private final Context app;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Messenger answers=new Messenger(new Handler(Looper.getMainLooper(),this::received));
    private final Runnable timeout=()->finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_reading_the_pdf_took_too_long_try_a));
    private ParcelFileDescriptor input,raster;
    private int operation,page,total;
    private BiConsumer<Bundle,String> done;
    private PdfWordRange range;
    private boolean bound;
    private int generation;

    PdfTextClient(Context context){app=context.getApplicationContext();}
    void inspect(ParcelFileDescriptor descriptor,BiConsumer<Integer,String> completion){
        inspect(descriptor,false,completion);
    }
    void inspect(ParcelFileDescriptor descriptor,boolean renderable,BiConsumer<Integer,String> completion){
        request(descriptor,null,0,0,null,renderable?PdfTextIsolatedService.INSPECT_RASTER:PdfTextIsolatedService.INSPECT,(data,problem)->{
            if(problem!=null){completion.accept(null,problem);return;}
            int total;
            try{total=PdfWordRange.validateCount(data.getInt("total"));}
            catch(IOException|RuntimeException rejected){completion.accept(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_detail_android_could_not_verify_the_pdf_page_count));return;}
            completion.accept(total,null);
        });
    }
    void extract(ParcelFileDescriptor descriptor,PdfWordRange selected,BiConsumer<List<PdfSelectableText.Page>,String> completion){
        if(selected==null){PdfWordFiles.close(descriptor);completion.accept(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_detail_choose_the_pages_to_convert));return;}
        request(descriptor,null,0,0,selected,PdfTextIsolatedService.EXTRACT,(data,problem)->{
            if(problem!=null){completion.accept(null,problem);return;}
            List<PdfSelectableText.Page> pages;
            try{
                pages=PdfTextIsolatedService.unpack(data);
                if(pages.size()!=selected.count())throw new IOException("Android did not return every selected page.");
            }catch(IOException rejected){completion.accept(null,FailureText.display(PdfTextClient.this.app, rejected.getMessage()));return;}
            catch(RuntimeException rejected){completion.accept(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_detail_the_pdf_page_result_could_not_be_read));return;}
            completion.accept(pages,null);
        });
    }
    void render(ParcelFileDescriptor descriptor,ParcelFileDescriptor output,int number,int count,BiConsumer<int[],String> completion){
        request(descriptor,output,number,count,null,PdfTextIsolatedService.RENDER_OCR,(data,problem)->{
            if(problem!=null){completion.accept(null,problem);return;}
            int[] dimensions;
            try{dimensions=data.getIntArray("rasterSize");}catch(RuntimeException malformed){dimensions=null;}
            if(dimensions==null||dimensions.length!=2){completion.accept(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_detail_no_verified_raster_was_returned));return;}
            completion.accept(dimensions,null);
        });
    }
    private void request(ParcelFileDescriptor descriptor,ParcelFileDescriptor output,int number,int count,PdfWordRange selected,
                         int action,BiConsumer<Bundle,String> completion){
        close();generation++;input=descriptor;raster=output;done=completion;range=selected;
        operation=action;page=number;total=count;
        try{
            bound=app.bindService(new Intent(app,PdfTextIsolatedService.class),this,Context.BIND_AUTO_CREATE);
            if(!bound){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_android_could_not_start_the_private_pdf_reader));return;}
        }catch(RuntimeException unavailable){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_android_could_not_start_the_private_pdf_reader));return;}
        main.postDelayed(timeout,22_000);
    }
    @Override public void onServiceConnected(ComponentName name,IBinder channel){
        if(!bound||input==null)return;
        try{
            Message message=Message.obtain();message.what=action();message.arg1=generation;message.replyTo=answers;
            Bundle data=new Bundle();data.putParcelable("input",input);
            if(raster!=null){data.putParcelable("raster",raster);data.putInt("page",page);data.putInt("total",total);}
            if(range!=null){data.putInt("first",range.first);data.putInt("last",range.last);data.putInt("total",range.total);}
            message.setData(data);
            new Messenger(channel).send(message);
        }catch(Exception unavailable){
            finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_private_pdf_reader_could_not_start_extraction));
        }finally{PdfWordFiles.close(input);input=null;PdfWordFiles.close(raster);raster=null;}
    }
    @Override public void onServiceDisconnected(ComponentName name){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_private_pdf_reader_stopped));}
    @Override public void onBindingDied(ComponentName name){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_private_pdf_reader_stopped));}
    @Override public void onNullBinding(ComponentName name){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_private_pdf_reader_is_unavailable));}
    private int action(){return operation;}
    private boolean received(Message message){
        if(message.what!=PdfTextIsolatedService.RESULT||!bound||message.arg1!=generation||message.arg2!=action())return false;
        if(android.os.Build.VERSION.SDK_INT>=34&&!android.os.Process.isIsolatedUid(message.sendingUid)){
            finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_pdf_reader_did_not_use_the_isolated));return true;
        }
        Bundle data;
        String error;
        try{data=message.getData();error=data.getString("error");}
        catch(RuntimeException rejected){finish(null,PdfTextClient.this.app.getString(R.string.pdf_text_client_ui_the_extraction_result_could_not_be_read));return true;}
        finish(error==null?data:null,error);
        return true;
    }
    private void finish(Bundle data,String issue){
        BiConsumer<Bundle,String> callback=done;
        close();if(callback!=null)callback.accept(data,issue);
    }
    void close(){
        main.removeCallbacks(timeout);done=null;range=null;PdfWordFiles.close(input);input=null;PdfWordFiles.close(raster);raster=null;
        if(bound){bound=false;try{app.unbindService(this);}catch(RuntimeException ignored){}}
    }
}
