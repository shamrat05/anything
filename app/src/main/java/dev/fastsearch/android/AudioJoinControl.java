package dev.fastsearch.android;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

/** A cancellation request and the final no-replace publish are mutually exclusive. */
final class AudioJoinControl {
    private static final int WORKING=0, CANCELED=1, PUBLISHING=2;
    private final AtomicInteger state=new AtomicInteger();

    boolean cancel(){return state.compareAndSet(WORKING,CANCELED)||wasCanceled();}
    boolean wasCanceled(){return state.get()==CANCELED;}
    void check()throws IOException{
        if(wasCanceled()||Thread.currentThread().isInterrupted())throw canceled();
    }
    void beginPublish()throws IOException{
        check();
        if(!state.compareAndSet(WORKING,PUBLISHING))throw canceled();
    }
    private static IOException canceled(){return new AudioJoinRules.Failure(AudioJoinRules.Reason.CANCELED);}
}
