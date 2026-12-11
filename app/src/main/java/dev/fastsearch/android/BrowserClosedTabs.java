package dev.fastsearch.android;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;

/** Activity-local recent closures, never an address history or a WebView state store. */
final class BrowserClosedTabs {
    static final int LIMIT=4;
    private static final int MAX_ADDRESS=2048;
    private final Deque<Entry> entries=new ArrayDeque<>();
    static final class Entry {
        final URI url;
        private Entry(URI url){this.url=url;}
    }

    void remember(String raw){
        URI url=permitted(raw);
        if(url==null)return;
        entries.addFirst(new Entry(url));
        while(entries.size()>LIMIT)entries.removeLast();
    }

    Entry latest(){return entries.peekFirst();}

    URI take(Entry reviewed){
        if(reviewed==null||entries.peekFirst()!=reviewed)return null;
        entries.removeFirst();
        return reviewed.url;
    }

    void clear(){entries.clear();}

    private static URI permitted(String raw){
        if(raw==null||raw.length()>MAX_ADDRESS||!raw.startsWith("https://"))return null;
        URI url=BrowserRules.browsingHttps(raw);
        // Never persist or strip/restage query or fragment state; such a closure is simply not recoverable.
        if(url==null||url.getRawQuery()!=null||url.getRawFragment()!=null
                ||url.toASCIIString().length()>MAX_ADDRESS
                ||url.getRawPath().indexOf(';')>=0||url.getRawPath().toLowerCase(java.util.Locale.ROOT).contains("%3b"))return null;
        return url;
    }
}
