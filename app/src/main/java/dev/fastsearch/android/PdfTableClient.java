package dev.fastsearch.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.util.function.BiConsumer;

/** UI-thread owner of one bound isolated extraction. Timeout and Activity disposal unbind immediately. */
final class PdfTableClient implements ServiceConnection {
    private final Context app;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Messenger replies=new Messenger(new Handler(Looper.getMainLooper(),this::answer));
    private final Runnable timeout=()->complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_pdf_table_analysis_timed_out_nothing_was_exported));
    private ParcelFileDescriptor input;
    private BiConsumer<PdfTableIsolatedService.Result,String> completion;
    private boolean bound;
    private int generation,page;

    PdfTableClient(Context context){app=context.getApplicationContext();}
    void read(ParcelFileDescriptor readOnly,int page,BiConsumer<PdfTableIsolatedService.Result,String> callback){
        close();
        generation++;this.page=page;input=readOnly;completion=callback;
        // The table reader and the isolated reply UID check both require Android 15.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            complete(null, PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_pdf_table_extraction_requires_android_15_or_newer));return;
        }
        try{
            int flags=android.system.Os.fcntlInt(readOnly.getFileDescriptor(),android.system.OsConstants.F_GETFL,0);
            if((flags&android.system.OsConstants.O_ACCMODE)!=android.system.OsConstants.O_RDONLY){
                complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_only_read_only_pdf_descriptors_are_supported));return;
            }
            bound=app.bindService(new Intent(app,PdfTableIsolatedService.class),this,Context.BIND_AUTO_CREATE);
            if(!bound){complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_android_could_not_start_the_private_pdf_reader));return;}
        }catch(android.system.ErrnoException|RuntimeException refused){complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_android_could_not_start_the_private_pdf_reader));return;}
        main.postDelayed(timeout,12_000);
    }
    @Override public void onServiceConnected(ComponentName service,IBinder binder){
        if(!bound||input==null)return;
        try{
            Message message=Message.obtain();message.what=PdfTableIsolatedService.EXTRACT;
            message.arg1=generation;message.arg2=page;message.replyTo=replies;
            Bundle data=new Bundle();data.putParcelable("input",input);message.setData(data);
            new Messenger(binder).send(message);
        }catch(Exception refused){complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_the_private_pdf_reader_could_not_start_extraction));}
        finally{discard(input);input=null;}
    }
    @Override public void onServiceDisconnected(ComponentName service){complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_the_private_pdf_reader_stopped_nothing_was_exported));}
    @Override public void onBindingDied(ComponentName service){onServiceDisconnected(service);}
    @Override public void onNullBinding(ComponentName service){onServiceDisconnected(service);}
    private boolean answer(Message message){
        if(!bound||message.what!=PdfTableIsolatedService.RESULT||message.arg1!=generation||message.arg2!=page)return false;
        if(android.os.Build.VERSION.SDK_INT<35||!android.os.Process.isIsolatedUid(message.sendingUid)){
            complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_ui_the_pdf_reader_did_not_use_the_isolated));return true;
        }
        try{complete(PdfTableIsolatedService.unpack(message.getData(),page),null);}
        catch(IOException|RuntimeException rejected){complete(null,PdfTableClient.this.app.getString(R.string.pdf_table_client_detail_the_private_pdf_reader_could_not_verify_this_page)
                +(rejected instanceof IOException&&rejected.getMessage()!=null?" "+FailureText.display(PdfTableClient.this.app, rejected.getMessage()):""));}
        return true;
    }
    private void complete(PdfTableIsolatedService.Result result,String problem){
        BiConsumer<PdfTableIsolatedService.Result,String> callback=completion;
        close();
        if(callback!=null)callback.accept(result,problem);
    }
    void close(){
        main.removeCallbacks(timeout);completion=null;discard(input);input=null;
        if(bound){bound=false;try{app.unbindService(this);}catch(RuntimeException ignored){}}
    }
    private static void discard(ParcelFileDescriptor fd){
        if(fd!=null)try{fd.close();}catch(IOException ignored){}
    }
}
