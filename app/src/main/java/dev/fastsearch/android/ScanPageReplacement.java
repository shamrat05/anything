package dev.fastsearch.android;

import java.util.List;

/** One reviewed replacement may only commit to the exact page it was requested for. */
final class ScanPageReplacement<T> {
    private final int at;
    final T original;
    private boolean done;
    private ScanPageReplacement(int at,T original){this.at=at;this.original=original;}
    static <T> ScanPageReplacement<T> track(List<T> draft,T original){
        if(original==null)return null;
        for(int i=0;i<draft.size();i++)if(draft.get(i)==original)return new ScanPageReplacement<>(i,original);
        return null;
    }
    int number(){return at+1;}
    boolean valid(List<T> draft){return !done&&at<draft.size()&&draft.get(at)==original;}
    boolean commit(List<T> draft,T candidate){
        if(candidate==null||candidate==original||!valid(draft))return false;
        draft.set(at,candidate);done=true;return true;
    }
    void cancel(){done=true;}

    static long remaining(long occupied,long old,long cap){
        if(occupied<0||old<0||old>occupied||cap<0||occupied-old>cap)return 0;
        return cap-(occupied-old);
    }
    static ScanPageTuning.Recipe cleanupFrom(ScanPageTuning.Recipe source){
        if(source==null)return ScanPageTuning.ORIGINAL;
        // Crop and quarter-turn are tied to the old photograph, not to the document page.
        return new ScanPageTuning.Recipe(source.mode,source.contrast,source.threshold,0,0,0,0);
    }
}
