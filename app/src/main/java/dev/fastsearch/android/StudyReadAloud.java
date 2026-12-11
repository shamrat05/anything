package dev.fastsearch.android;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** On-device flashcard read-aloud. Own one instance per visible Study activity. All calls use main. */
final class StudyReadAloud implements AutoCloseable {
    enum Status {IDLE, STARTING, SPEAKING, NO_VOICE, NOT_AVAILABLE, AUDIO_BUSY, TOO_LONG, EMPTY}
    static final int MAX_CHARACTERS=StudySpeechSession.MAX_CHARS;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Activity activity;
    private final StudySpeechSession session;
    private static final AudioAttributes ATTRIBUTES=new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();

    StudyReadAloud(Activity activity,Consumer<Status> onStatus){
        checkMain();this.activity=Objects.requireNonNull(activity);Objects.requireNonNull(onStatus);
        session=new StudySpeechSession(new StudySpeechSession.Driver(){
            @Override public boolean canSpeak(){return canPlayNow();}
            @Override public StudySpeechSession.Handle open(StudySpeechSession.Listener listener){return openEngine(listener);}
            @Override public StudySpeechSession.Timer later(long millis,Runnable action){
                main.postDelayed(action,millis);
                return ()->main.removeCallbacks(action);
            }
            @Override public void changed(StudySpeechSession.State state){onStatus.accept(Status.valueOf(state.name()));}
        });
    }

    /** Call only for the visible face from an explicit user Play action; never on rendering a card. */
    void play(String faceText,Locale locale){checkMain();session.play(faceText,locale);}
    boolean active(){checkMain();return session.active();}
    /** Call on flip/card change, focus loss, Back and Activity pause. No later automatic restart. */
    void stop(){checkMain();session.stop();}
    @Override public void close(){checkMain();session.close();}

    private Engine openEngine(StudySpeechSession.Listener listener){
        Engine engine=new Engine(listener);
        try {engine.open();return engine;}
        catch(RuntimeException unavailable){engine.dispose();throw unavailable;}
    }
    private boolean canPlayNow(){
        return !activity.isFinishing()&&!activity.isDestroyed()&&activity.hasWindowFocus()
                &&!BackgroundMediaService.isActive();
    }
    private static void checkMain(){
        if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("Study speech uses the main thread");
    }

    private final class Engine implements StudySpeechSession.Handle {
        private final StudySpeechSession.Listener listener;
        private final AudioManager audio=activity.getSystemService(AudioManager.class);
        private final String utterance=UUID.randomUUID().toString();
        private TextToSpeech tts;
        private AudioFocusRequest focus;
        private boolean listening,disposed;
        private final BroadcastReceiver noisy=new BroadcastReceiver(){
            @Override public void onReceive(Context context,Intent intent){
                if(!disposed&&AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction()))
                    listener.finished(StudySpeechSession.State.IDLE);
            }
        };

        Engine(StudySpeechSession.Listener listener){this.listener=listener;}
        void open(){
            // Use the user's configured Android TTS engine, never a provider chosen by the app.
            registerNoisy();
            tts=new TextToSpeech(activity.getApplicationContext(),result->
                    main.post(()->{if(!disposed)listener.ready(result==TextToSpeech.SUCCESS);}));
        }

        @Override public StudySpeechSession.Start speak(String value,Locale locale){
            try{
                if(disposed||tts==null)return StudySpeechSession.Start.ERROR;
                if(value.length()>TextToSpeech.getMaxSpeechInputLength())return StudySpeechSession.Start.ERROR;
                Voice voice=choose(tts.getVoices(),locale);
                if(voice==null||tts.setVoice(voice)!=TextToSpeech.SUCCESS)return StudySpeechSession.Start.NO_VOICE;
                Voice actual=tts.getVoice();
                if(!eligible(actual,locale)||!voice.getName().equals(actual.getName())
                        ||!voice.getLocale().equals(actual.getLocale()))return StudySpeechSession.Start.NO_VOICE;
                if(tts.setAudioAttributes(ATTRIBUTES)!=TextToSpeech.SUCCESS
                        ||tts.setOnUtteranceProgressListener(new UtteranceProgressListener(){
                    @Override public void onStart(String id){deliver(id,listener::started);}
                    @Override public void onDone(String id){done(id,StudySpeechSession.State.IDLE);}
                    @Override public void onError(String id){done(id,StudySpeechSession.State.NOT_AVAILABLE);}
                    @Override public void onError(String id,int code){
                        done(id,code==TextToSpeech.ERROR_NOT_INSTALLED_YET||code==TextToSpeech.ERROR_NETWORK
                                ||code==TextToSpeech.ERROR_NETWORK_TIMEOUT?StudySpeechSession.State.NO_VOICE
                                :StudySpeechSession.State.NOT_AVAILABLE);
                    }
                    @Override public void onStop(String id,boolean interrupted){done(id,StudySpeechSession.State.IDLE);}
                })!=TextToSpeech.SUCCESS)return StudySpeechSession.Start.ERROR;
                if(audio==null||!canPlayNow())return StudySpeechSession.Start.AUDIO_BUSY;
                focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(ATTRIBUTES).setAcceptsDelayedFocusGain(false).setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener(change->{
                            if(!disposed&&change<0)listener.finished(StudySpeechSession.State.IDLE);
                        },main).build();
                if(audio.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    return StudySpeechSession.Start.AUDIO_BUSY;

                // No setLanguage(), QUEUE_ADD, writing audio files or network fallback.
                return tts.speak(value,TextToSpeech.QUEUE_FLUSH,new Bundle(),utterance)==TextToSpeech.SUCCESS
                        ?StudySpeechSession.Start.QUEUED:StudySpeechSession.Start.ERROR;
            }catch(RuntimeException unavailable){return StudySpeechSession.Start.ERROR;}
        }

        private void done(String id,StudySpeechSession.State result){deliver(id,()->listener.finished(result));}
        private void deliver(String id,Runnable action){
            if(utterance.equals(id))main.post(()->{if(!disposed)action.run();});
        }

        @SuppressWarnings("deprecation") private void registerNoisy(){
            IntentFilter filter=new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if(Build.VERSION.SDK_INT>=33)activity.registerReceiver(noisy,filter,Context.RECEIVER_NOT_EXPORTED);
            else activity.registerReceiver(noisy,filter);
            listening=true;
        }

        @Override public void dispose(){
            if(disposed)return;
            disposed=true;
            TextToSpeech old=tts;tts=null;
            if(old!=null){
                try {old.stop();}catch(RuntimeException gone){}
                try {old.shutdown();}catch(RuntimeException gone){}
            }
            AudioFocusRequest held=focus;focus=null;
            if(held!=null&&audio!=null)try{audio.abandonAudioFocusRequest(held);}catch(RuntimeException gone){}
            if(listening){
                listening=false;
                try {activity.unregisterReceiver(noisy);}catch(RuntimeException gone){}
            }
        }
    }

    private static Voice choose(Set<Voice> voices,Locale locale){
        if(voices==null)return null;
        Voice best=null;int bestScore=0;
        for(Voice voice:voices){
            int score=score(voice,locale);
            if(score>0&&(best==null||score>bestScore||score==bestScore&&prefers(voice,best))){
                best=voice;bestScore=score;
            }
        }
        return best;
    }
    private static boolean prefers(Voice first,Voice other){
        if(first.getQuality()!=other.getQuality())return first.getQuality()>other.getQuality();
        if(first.getLatency()!=other.getLatency())return first.getLatency()<other.getLatency();
        return first.getName().compareTo(other.getName())<0;
    }
    private static boolean eligible(Voice voice,Locale locale){return score(voice,locale)>0;}
    private static int score(Voice voice,Locale locale){
        if(voice==null||voice.getName()==null||voice.getName().isEmpty())return 0;
        Set<String> features=voice.getFeatures();
        boolean installed=features!=null&&!features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
        return StudyOfflineVoicePolicy.match(locale,voice.getLocale(),voice.isNetworkConnectionRequired(),installed);
    }
}
