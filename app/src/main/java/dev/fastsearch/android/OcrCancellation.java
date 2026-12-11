package dev.fastsearch.android;

/** Delivers cancellation even when work has not yet reached the worker queue. */
final class OcrCancellation {
    private Thread worker;
    private boolean canceled;
    synchronized boolean begin(){
        if(canceled)return false;
        worker=Thread.currentThread();
        return true;
    }
    synchronized void end(){worker=null;}
    synchronized void cancel(){
        canceled=true;
        if(worker!=null)worker.interrupt();
    }
    synchronized boolean canceled(){return canceled;}
}
