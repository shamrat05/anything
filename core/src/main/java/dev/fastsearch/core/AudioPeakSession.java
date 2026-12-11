package dev.fastsearch.core;

import java.util.Objects;
import java.util.concurrent.Executor;

/** Lab-only lifecycle controller for a zero-makeup-gain playback-session limiter. */
public final class AudioPeakSession implements AutoCloseable {
    public enum Choice {ORIGINAL,TAME_PEAKS}
    public enum Status {ORIGINAL,WAITING_FOR_PLAYER,NOT_SUPPORTED,ACTIVE,UNAVAILABLE,CONTROL_LOST}
    public static final class Preset{
        public final float thresholdDbfs=-5f,ratio=20f,attackMs=1f,releaseMs=80f;
        public final float inputGainDb=0f,makeupGainDb=0f;
        public final int linkGroup=0;
        private Preset(){}
        /** Static transfer only; not a prediction of transient/true-peak Android output. */
        public float steadyOutputDbfs(float inputDbfs){
            return inputDbfs<=thresholdDbfs?inputDbfs:thresholdDbfs+(inputDbfs-thresholdDbfs)/ratio;
        }
    }
    public static final Preset PRESET=new Preset();

    public interface Effect extends AutoCloseable{
        boolean healthy();
        @Override void close();
    }
    public interface Factory{
        boolean supported();
        Effect attach(int ownedPositiveSession, int channelHint, Preset preset, Runnable controlLost);
    }

    private final Factory factory;
    private final Executor serial;
    private volatile Status status=Status.ORIGINAL;
    private Choice choice=Choice.ORIGINAL;
    private Effect attached;
    private int sessionId,channels;
    private boolean knownLabRoute,closed;
    private int generation;
    /** The owner supplies a non-inline serial control executor; call lifecycle methods on it. */
    public AudioPeakSession(Factory factory,Executor serial){
        this.factory=Objects.requireNonNull(factory);this.serial=Objects.requireNonNull(serial);
    }
    /** Non-blocking UI status. With any value except ACTIVE, present Original, with a reason if needed. */
    public Status status(){return status;}

    /** Explicit per-track opt-in; no automatic carryover to unrelated playback. */
    public void select(Choice next){
        Objects.requireNonNull(next);if(closed)return;
        if(next==Choice.TAME_PEAKS&&next==choice&&attached!=null)return;
        choice=next;releaseAttachment();reconcile();
    }

    /**
     * Call only for a prepared player exclusively owned by this slot. No output-mix (zero)
     * session ID. Pass 0 on detach. A route must be known local PCM and lab-qualified by the owner.
     */
    public void player(int ownedPositiveSession,int channelCount,boolean labRoute){
        if(closed)return;
        if(ownedPositiveSession==sessionId&&channelCount==channels&&labRoute==knownLabRoute)return;
        releaseAttachment();
        sessionId=ownedPositiveSession;channels=channelCount;knownLabRoute=labRoute;
        reconcile();
    }

    /** On start/resume and known route/native status changes; not per audio buffer. */
    public void health(){
        if(closed||attached==null)return;
        try{if(attached.healthy())return;}catch(RuntimeException|LinkageError broken){/* fallback */}
        lost(generation);
    }

    private void reconcile(){
        if(choice==Choice.ORIGINAL){status=Status.ORIGINAL;return;}
        if(sessionId<=0){status=Status.WAITING_FOR_PLAYER;return;}
        if(!knownLabRoute||channels<1||channels>2){status=Status.NOT_SUPPORTED;return;}
        try{
            if(!factory.supported()){status=Status.NOT_SUPPORTED;return;}
            final int ticket=++generation;
            attached=factory.attach(sessionId,channels,PRESET,()->{
                try{serial.execute(()->lost(ticket));}catch(java.util.concurrent.RejectedExecutionException ended){/* owner ended */}
            });
            if(attached!=null&&attached.healthy()){status=Status.ACTIVE;return;}
        }catch(RuntimeException|LinkageError unavailable){/* native absence never blocks playback */}
        releaseAttachment();status=Status.UNAVAILABLE;
    }
    private void lost(int ticket){
        if(closed||ticket!=generation||attached==null)return;
        releaseAttachment();
        choice=Choice.ORIGINAL;status=Status.CONTROL_LOST; // don't automatically fight another controller
    }
    private void releaseAttachment(){
        generation++;
        Effect stale=attached;attached=null;
        if(stale!=null)try{stale.close();}catch(RuntimeException|LinkageError gone){/* audioserver gone */}
    }

    @Override public void close(){
        if(closed)return;
        closed=true;releaseAttachment();sessionId=0;status=Status.ORIGINAL;choice=Choice.ORIGINAL;
    }
}
