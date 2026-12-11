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
    private final Runnable timeout=()->complete(null,"PDF table analysis timed out. Nothing was exported.");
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
            complete(null, "PDF table extraction requires Android 15 or newer.");return;
        }
        try{
            int flags=android.system.Os.fcntlInt(readOnly.getFileDescriptor(),android.system.OsConstants.F_GETFL,0);
            if((flags&android.system.OsConstants.O_ACCMODE)!=android.system.OsConstants.O_RDONLY){
                complete(null,"Only read-only PDF descriptors are supported.");return;
            }
            bound=app.bindService(new Intent(app,PdfTableIsolatedService.class),this,Context.BIND_AUTO_CREATE);
            if(!bound){complete(null,"Android could not start the private PDF reader.");return;}
        }catch(android.system.ErrnoException|RuntimeException refused){complete(null,"Android could not start the private PDF reader.");return;}
        main.postDelayed(timeout,12_000);
    }
    @Override public void onServiceConnected(ComponentName service,IBinder binder){
        if(!bound||input==null)return;
        try{
            Message message=Message.obtain();message.what=PdfTableIsolatedService.EXTRACT;
            message.arg1=generation;message.arg2=page;message.replyTo=replies;
            Bundle data=new Bundle();data.putParcelable("input",input);message.setData(data);
            new Messenger(binder).send(message);
        }catch(Exception refused){complete(null,"The private PDF reader could not start extraction.");}
        finally{discard(input);input=null;}
    }
    @Override public void onServiceDisconnected(ComponentName service){complete(null,"The private PDF reader stopped. Nothing was exported.");}
    @Override public void onBindingDied(ComponentName service){onServiceDisconnected(service);}
    @Override public void onNullBinding(ComponentName service){onServiceDisconnected(service);}
    private boolean answer(Message message){
        if(!bound||message.what!=PdfTableIsolatedService.RESULT||message.arg1!=generation||message.arg2!=page)return false;
        if(android.os.Build.VERSION.SDK_INT<35||!android.os.Process.isIsolatedUid(message.sendingUid)){
            complete(null,"The PDF reader did not use the isolated process.");return true;
        }
        try{complete(PdfTableIsolatedService.unpack(message.getData(),page),null);}
        catch(IOException|RuntimeException rejected){complete(null,"The private PDF reader could not verify this page."
                +(rejected instanceof IOException&&rejected.getMessage()!=null?" "+rejected.getMessage():""));}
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
