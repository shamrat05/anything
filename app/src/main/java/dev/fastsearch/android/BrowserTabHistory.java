package dev.fastsearch.android;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.IntFunction;

/** A bounded view of WebView's current navigation stack, not a second browsing log. */
final class BrowserTabHistory {
    static final int LIMIT_PER_DIRECTION=8;

    static final class Entry {
        final int from,to;
        final String address,label;
        private Entry(int from,int to,String address,String label){
            this.from=from;this.to=to;this.address=address;this.label=label;
        }

        int offset(int current,int size,IntFunction<String> lookup){
            if(current!=from||to<0||to>=size||current>=size||!address.equals(lookup.apply(to)))return 0;
            return to-from;
        }
    }

    private BrowserTabHistory(){}

    static List<Entry> snapshot(int current,int size,IntFunction<String> lookup){
        if(current<0||current>=size)return Collections.emptyList();
        List<Entry> entries=new ArrayList<>();
        for(int distance=1;distance<=LIMIT_PER_DIRECTION;distance++){
            if(distance<=current)add(entries,current,current-distance,lookup);
            if(distance<size-current)add(entries,current,current+distance,lookup);
        }
        return Collections.unmodifiableList(entries);
    }

    private static void add(List<Entry> entries,int current,int target,IntFunction<String> lookup){
        String raw=lookup.apply(target);
        URI url=BrowserRules.browsingHttps(raw);
        if(url==null)return;
        String path=url.getRawPath();
        String label=url.getHost()+(url.getPort()==-1||url.getPort()==443?"":":"+url.getPort());
        if(path!=null&&path.length()>1)label+=path.length()>104?path.substring(0,101)+"…":path;
        // Do not surface query text or fragment tokens in a navigation chooser.
        entries.add(new Entry(current,target,raw,label));
    }
}
