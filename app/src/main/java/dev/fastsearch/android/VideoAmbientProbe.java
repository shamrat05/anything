package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** A bounded, low-rate palette sampler on a second descriptor, never on the playback thread. */
final class VideoAmbientProbe implements AutoCloseable {
    private final Handler main=new Handler(Looper.getMainLooper());
    private final LongSupplier clock;
    private final Consumer<MediaAmbientGlow.Edges> consumer;
    private final Thread worker;
    private volatile boolean closed;
    private volatile long requested=-1;
    private final Runnable poll=new Runnable(){
        @Override public void run(){
            if(closed)return;
            requested=clock.getAsLong();
            main.postDelayed(this,1250);
        }
    };

    static VideoAmbientProbe start(FileDescriptor fd,LongSupplier clock,Consumer<MediaAmbientGlow.Edges> consumer) {
        if(android.os.Build.VERSION.SDK_INT<27)return null;
        try{return new VideoAmbientProbe(ParcelFileDescriptor.dup(fd),clock,consumer);}
        catch(IOException unavailable){return null;}
    }

    @androidx.annotation.RequiresApi(27)
    private VideoAmbientProbe(ParcelFileDescriptor fd,LongSupplier clock,Consumer<MediaAmbientGlow.Edges> consumer){
        this.clock=clock;this.consumer=consumer;
        worker=new Thread(()->decode(fd),"video-edge-palette");worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();main.post(poll);
    }

    @androidx.annotation.RequiresApi(27)
    private void decode(ParcelFileDescriptor fd){
        MediaMetadataRetriever reader=new MediaMetadataRetriever();
        try(ParcelFileDescriptor source=fd){
            reader.setDataSource(source.getFileDescriptor());
            long last=-10_000;
            while(!closed){
                long timestamp=requested;
                if(timestamp>=0&&Math.abs(timestamp-last)>=850){
                    last=timestamp;
                    Bitmap b=reader.getScaledFrameAtTime(timestamp*1000,
                            MediaMetadataRetriever.OPTION_CLOSEST,64,64);
                    if(b!=null){
                        MediaAmbientGlow.Edges edges;
                        try{edges=new MediaAmbientGlow.Edges(b);}finally{b.recycle();}
                        main.post(()->{
                            if(!closed)consumer.accept(edges);
                            else{edges.top.recycle();edges.bottom.recycle();}
                        });
                    }
                }
                Thread.sleep(650);
            }
        }catch(InterruptedException done){Thread.currentThread().interrupt();}
        catch(IOException|RuntimeException unavailable){/* Leave the playback engine and fallback alone. */}
        finally{try{reader.release();}catch(IOException|RuntimeException ignored){}}
    }

    @Override public void close(){closed=true;main.removeCallbacks(poll);worker.interrupt();}
}
