package dev.fastsearch.android;

import java.util.Locale;

/** One explicitly requested face per session. The UI, timers and callbacks run on a single thread. */
final class StudySpeechSession implements AutoCloseable {
    static final int MAX_CHARS=600;
    static final long INIT_TIMEOUT_MS=8_000, SPEECH_TIMEOUT_MS=120_000;
    enum State {IDLE, STARTING, SPEAKING, NO_VOICE, NOT_AVAILABLE, AUDIO_BUSY, TOO_LONG, EMPTY}
    enum Start {QUEUED, NO_VOICE, AUDIO_BUSY, ERROR}
    interface Listener {void ready(boolean ready);void started();void finished(State result);}
    interface Handle {
        Start speak(String text,Locale locale);
        /** Stops speech, abandons focus, and releases the engine. Safe after partial startup. */
        void dispose();
    }
    interface Timer {void cancel();}
    interface Driver {
        boolean canSpeak();
        /** All listener callbacks must be posted, never called inline. */
        Handle open(Listener listener);
        Timer later(long millis,Runnable action);
        void changed(State state);
    }

    private final Driver driver;
    private Handle handle;
    private Timer deadline;
    private String pendingText;
    private Locale pendingLocale;
    private long turn;
    private boolean closed;
    private State state=State.IDLE;

    StudySpeechSession(Driver driver){this.driver=driver;}

    boolean active(){return state==State.STARTING||state==State.SPEAKING;}

    void play(String text,Locale locale){
        if(closed)return;
        clear();
        if(text==null||text.trim().isEmpty()){notifyState(State.EMPTY);return;}
        if(text.length()>MAX_CHARS){notifyState(State.TOO_LONG);return;}
        if(locale==null||locale.getLanguage().isEmpty()||"und".equals(locale.getLanguage())){
            notifyState(State.NO_VOICE);return;
        }
        if(!driver.canSpeak()){notifyState(State.AUDIO_BUSY);return;}
        long request=turn;
        pendingText=text;pendingLocale=locale;
        notifyState(State.STARTING);
        if(!current(request))return;
        try{
            handle=driver.open(new Listener(){
                @Override public void ready(boolean ready){
                    if(!current(request)||handle==null||pendingText==null)return;
                    String value=pendingText;Locale voiceLocale=pendingLocale;
                    pendingText=null;pendingLocale=null;
                    cancelDeadline();
                    if(!ready){end(State.NOT_AVAILABLE);return;}
                    if(!driver.canSpeak()){end(State.AUDIO_BUSY);return;}
                    Start result;
                    try {result=handle.speak(value,voiceLocale);}
                    catch(RuntimeException unavailable){end(State.NOT_AVAILABLE);return;}
                    switch(result){
                        case NO_VOICE:end(State.NO_VOICE);break;
                        case AUDIO_BUSY:end(State.AUDIO_BUSY);break;
                        case ERROR:end(State.NOT_AVAILABLE);break;
                        default:deadline=driver.later(SPEECH_TIMEOUT_MS,()->{
                            if(current(request))end(State.NOT_AVAILABLE);
                        });
                    }
                }
                @Override public void started(){
                    if(!current(request)||handle==null||pendingText!=null)return;
                    if(!driver.canSpeak()){end(State.AUDIO_BUSY);return;}
                    notifyState(State.SPEAKING);
                }
                @Override public void finished(State result){if(current(request))end(result);}
            });
            if(handle==null){end(State.NOT_AVAILABLE);return;}
            deadline=driver.later(INIT_TIMEOUT_MS,()->{if(current(request))end(State.NOT_AVAILABLE);});
        }catch(RuntimeException unavailable){if(current(request))end(State.NOT_AVAILABLE);}
    }
    void stop(){if(!closed)end(State.IDLE);}
    @Override public void close(){
        if(closed)return;
        closed=true;clear();state=State.IDLE;
    }
    private boolean current(long request){return request==turn&&!closed;}
    private void end(State next){clear();notifyState(next);}
    private void clear(){
        // Invalidate before stop(): Android can still deliver callbacks from an older utterance.
        turn++;
        pendingText=null;pendingLocale=null;
        cancelDeadline();
        Handle old=handle;handle=null;
        if(old!=null)old.dispose();
    }
    private void cancelDeadline(){if(deadline!=null){deadline.cancel();deadline=null;}}
    private void notifyState(State next){if(state!=next){state=next;driver.changed(next);}}
}
