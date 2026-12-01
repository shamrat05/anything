package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.TimeUnit;

/** Paces socket payload across every connection using the same budget. */
final class BrowserTransferRate {
    static final int[] CHOICES_KIB={0,512,1024,2048,5120};
    private static final Budget SHARED=new Budget();
    private final SharedPreferences settings;
    private final Budget own=new Budget();
    final int kibPerSecond;

    BrowserTransferRate(Context context,int initial){
        settings=preferences(context);
        kibPerSecond=sanitize(initial);
    }

    private static SharedPreferences preferences(Context context){
        return context.getSharedPreferences("browser-download-options",Context.MODE_PRIVATE);
    }

    private static int sanitize(int value){
        for(int choice:CHOICES_KIB)if(choice==value)return choice;
        return 0;
    }

    static int configured(Context context){return sanitize(preferences(context).getInt("speedLimitKiB",0));}
    static boolean shared(Context context){return preferences(context).getBoolean("sharedSpeedLimit",false);}
    static void configure(Context context,int kib,boolean shared){
        preferences(context).edit().putInt("speedLimitKiB",sanitize(kib)).putBoolean("sharedSpeedLimit",shared).apply();
    }

    InputStream wrap(InputStream source,BrowserDownloadProtocol.Gate gate){
        return new FilterInputStream(source){
            @Override public int read()throws IOException{
                gate.check();
                boolean shared=settings.getBoolean("sharedSpeedLimit",false);
                int rate=rate(shared);
                int value=in.read();
                if(value!=-1&&rate>0)account(1,rate,shared,gate);
                return value;
            }

            @Override public int read(byte[] bytes,int offset,int length)throws IOException{
                gate.check();
                boolean shared=settings.getBoolean("sharedSpeedLimit",false);
                int rate=rate(shared);
                // Bound read-ahead even with several parallel range or segment sockets.
                int count=in.read(bytes,offset,rate==0?length:Math.min(length,32*1024));
                if(count>0&&rate>0)account(count,rate,shared,gate);
                return count;
            }
        };
    }

    private int rate(boolean shared){
        return shared?sanitize(settings.getInt("speedLimitKiB",0)):kibPerSecond;
    }

    private void account(int bytes,int rate,boolean shared,BrowserDownloadProtocol.Gate gate)throws IOException{
        long due=(shared?SHARED:own).reserve(bytes,rate,System.nanoTime());
        for(;;){
            gate.check();
            long remaining=due-System.nanoTime();
            if(remaining<=0)return;
            try{TimeUnit.NANOSECONDS.sleep(Math.min(remaining,100_000_000L));}
            catch(InterruptedException interrupted){
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("The download was interrupted.");
            }
        }
    }

    static final class Budget {
        private boolean initialized;
        private long last;
        synchronized long reserve(int bytes,int kib,long now){
            long base=initialized&&last-now>0?last:now;
            long nanos=(bytes*1_000_000_000L+kib*1024L-1)/(kib*1024L);
            initialized=true;
            return last=base+nanos;
        }
    }
}
