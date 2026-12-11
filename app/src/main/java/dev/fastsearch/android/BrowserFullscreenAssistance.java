package dev.fastsearch.android;

/** Explicit native opt-in may open only one approval, never grant fullscreen by itself. */
final class BrowserFullscreenAssistance<T> {
    static final long ARM_MILLIS=15_000, REVIEW_MILLIS=20_000;
    private T selected;
    private long armedAt;

    void arm(T current,long now){
        clear();
        if(current!=null&&now>=0){selected=current;armedAt=now;}
    }

    T take(long now){
        T result=selected!=null&&now>=armedAt&&now-armedAt<ARM_MILLIS?selected:null;
        clear();
        return result;
    }

    void clear(){selected=null;}
}
