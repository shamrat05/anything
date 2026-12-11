package dev.fastsearch.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Optional renderer-side text projection. The player keeps its original cue objects and clock. */
public final class SubtitleTranslation {
    private static final int WINDOW_ITEMS=8,WINDOW_SCAN=24,WINDOW_CHARS=4096;
    private static final int INPUT_LIMIT=512,OUTPUT_LIMIT=1024,CACHE_ITEMS=64;
    private static final long WINDOW_NANOS=TimeUnit.MILLISECONDS.toNanos(1000);
    private static final long CUE_NANOS=TimeUnit.MILLISECONDS.toNanos(350);
    private SubtitleTranslation(){}

    public enum Readiness {READY,MODEL_NEEDED,UNSUPPORTED}
    public enum State {ORIGINAL,WAITING,AVAILABLE,MODEL_NEEDED,UNSUPPORTED}
    public static final class Pair{
        public final String source,target;
        public Pair(String source,String target){
            this.source=normalizeTag(source);this.target=normalizeTag(target);
        }
        boolean distinct(){return !source.isEmpty()&&!target.isEmpty()&&!source.equalsIgnoreCase(target);}
        private static String normalizeTag(String input){
            if(input==null||input.length()>64||!input.matches("[a-zA-Z]{2,8}(-[a-zA-Z0-9]{1,8})*"))return "";
            try{
                Locale locale=new Locale.Builder().setLanguageTag(input).build();
                return locale.getLanguage().isEmpty()?"":locale.toLanguageTag();
            }catch(java.util.IllformedLocaleException invalid){return "";}
        }
    }

    /**
     * Contract for an optional installed, vetted on-device backend. No cloud calls,
     * implicit model downloads, telemetry containing cue text, or persistent cue cache.
     * Calls and close happen on the same private worker; honor the monotonic deadlines.
     */
    public interface Backend extends AutoCloseable{
        Readiness readiness(Pair pair,long deadlineNanos)throws Exception;
        String translate(Pair pair,String original,long deadlineNanos)throws Exception;
        @Override void close();
    }

    public static final class Session implements AutoCloseable{
        private final Backend backend;
        private final Pair pair;
        private final ExecutorService worker=Executors.newSingleThreadExecutor(run->{
            Thread t=new Thread(run,"subtitle-translation");t.setDaemon(true);return t;
        });
        private final LinkedHashMap<String,String> cache=new LinkedHashMap<>(CACHE_ITEMS,.75f,true);
        private volatile Map<String,String> ready=Collections.emptyMap();
        private volatile State state=State.ORIGINAL;
        private volatile Window wanted;
        private Window submitted;
        private volatile boolean closed;
        private boolean scheduled;
        private static final class Window {
            final List<String> entries;
            final long requested=System.nanoTime();
            Window(List<String> entries){this.entries=entries;}
        }

        /** Instantiate only after the viewer user explicitly enables translation on this subtitle track. */
        public Session(Pair pair,Backend backend){this.pair=Objects.requireNonNull(pair);this.backend=Objects.requireNonNull(backend);}

        /** UI/playback-safe lookup; a miss returns the exact source value and never queues work. */
        public String textFor(String original){
            if(original==null||closed||original.length()>INPUT_LIMIT)return original;
            String translated=ready.get(original);
            return translated==null?original:translated;
        }
        public State state(){return state;}

        /**
         * Supply already parsed display text, current cue first then look-ahead. No cue times
         * or markup parsed here. At most eight unique short cues accepted; latest window wins.
         * Do not call at every animation frame: issue on cue/edit/seek changes.
         */
        public void requestWindow(List<String> originalText){
            if(closed||originalText==null)return;
            LinkedHashSet<String> unique=new LinkedHashSet<>();
            int count=0,characters=0;
            for(String cue:originalText){
                if(count++>=WINDOW_SCAN||unique.size()>=WINDOW_ITEMS)break;
                if(cue==null||cue.length()>INPUT_LIMIT||cue.trim().isEmpty()||unique.contains(cue))continue;
                if(cue.length()+characters>WINDOW_CHARS)break;
                unique.add(cue);characters+=cue.length();
            }
            if(unique.isEmpty()){cancelWindow();return;}
            List<String> copy=new ArrayList<>(unique);
            synchronized(this){
                if(closed||(submitted!=null&&submitted.entries.equals(copy)))return;
                submitted=new Window(copy);wanted=submitted;state=State.WAITING;
                if(!scheduled){scheduled=true;worker.execute(this::drain);}
            }
        }

        /** Clear visible translations immediately, including cached text; discard any late result. */
        public synchronized void cancelWindow(){
            wanted=null;submitted=null;cache.clear();ready=Collections.emptyMap();state=State.ORIGINAL;
        }
        /** Call after user-authorized model installation, when no newer track replaced this one. */
        public void retry(List<String> originalText){cancelWindow();requestWindow(originalText);}

        private void drain(){
            while(true){
                Window window;
                synchronized(this){
                    window=wanted;wanted=null;
                    if(window==null||closed){scheduled=false;return;}
                }
                if(!current(window))continue;
                try{prefetch(window);}
                catch(Exception unavailable){setState(window,hasResults(window)?State.AVAILABLE:State.ORIGINAL);}
            }
        }
        private void prefetch(Window window)throws Exception{
            long end=window.requested+WINDOW_NANOS;
            if(!pair.distinct()){setState(window,State.UNSUPPORTED);return;}
            if(expired(end)){setState(window,State.ORIGINAL);return;}
            if(allCached(window)){setState(window,State.AVAILABLE);return;}
            Readiness availability=backend.readiness(pair,end);
            if(!current(window))return;
            if(expired(end)){setState(window,hasResults(window)?State.AVAILABLE:State.ORIGINAL);return;}
            if(availability!=Readiness.READY){
                synchronized(this){
                    if(!current(window))return;
                    cache.clear();ready=Collections.emptyMap();
                    state=availability==Readiness.MODEL_NEEDED?State.MODEL_NEEDED:State.UNSUPPORTED;
                }
                return;
            }
            for(String original:window.entries){
                if(!current(window)||expired(end))break;
                synchronized(this){if(!current(window))return;if(cache.get(original)!=null)continue;}
                long perCue=Math.min(end-System.nanoTime(),CUE_NANOS);
                if(perCue<=0)break;
                long deadline=System.nanoTime()+perCue;
                String replacement;
                try{replacement=backend.translate(pair,original,deadline);}
                catch(Exception failed){continue;}
                if(expired(deadline)||expired(end)||!valid(replacement,original))continue;
                synchronized(this){
                    if(!current(window))return;
                    cache.put(original,replacement);
                    while(cache.size()>CACHE_ITEMS)cache.remove(cache.keySet().iterator().next());
                    ready=Collections.unmodifiableMap(new LinkedHashMap<>(cache));
                }
            }
            setState(window,hasResults(window)?State.AVAILABLE:State.ORIGINAL);
        }
        private static boolean valid(String result,String original){
            if(result==null||result.trim().isEmpty()||result.length()>OUTPUT_LIMIT)return false;
            for(int i=0;i<result.length();i++){
                char c=result.charAt(i);
                if(c=='\0'||(c<' '&&c!='\n'&&c!='\t'&&c!='\r'))return false;
            }
            // Do not overwrite intentional cue line breaks (e.g. two speakers).
            return lineCount(result)==lineCount(original);
        }
        private static int lineCount(String text){
            int count=1;
            for(int i=0;i<text.length();i++){
                char c=text.charAt(i);
                if(c=='\r'){count++;if(i+1<text.length()&&text.charAt(i+1)=='\n')i++;}
                else if(c=='\n')count++;
            }
            return count;
        }
        private synchronized boolean allCached(Window w){
            if(!current(w))return false;
            for(String s:w.entries)if(cache.get(s)==null)return false;
            return true;
        }
        private boolean hasResults(Window w){
            Map<String,String> snapshot=ready;
            for(String s:w.entries)if(snapshot.containsKey(s))return true;
            return false;
        }
        private static boolean expired(long deadline){return System.nanoTime()-deadline>=0;}
        private synchronized boolean current(Window w){return !closed&&submitted==w;}
        private synchronized void setState(Window w,State next){if(current(w))state=next;}
        @Override public synchronized void close(){
            if(closed)return;
            closed=true;cancelWindow();
            // Closing the backend on its owning worker avoids racing a native in-flight call.
            // A proper backend must obey the contract; player lookup already falls back.
            worker.execute(backend::close);worker.shutdown();
        }
    }
}
