package dev.fastsearch.android;

import android.os.SystemClock;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Connections that a playing video uses again. A stream is hundreds of small files from the same server, and a new secure
 * connection for each would cost more time than the files themselves on a phone network.
 */
final class StreamLinks {
    private static final int IDLE = 4;
    private static final long FRESH_MILLIS = 15_000;
    private static final class Waiting { final String host; final BrowserPublicTls.Link link; final long since = SystemClock.elapsedRealtime(); Waiting(String host, BrowserPublicTls.Link link) { this.host = host; this.link = link; } }
    private static final ArrayDeque<Waiting> waiting = new ArrayDeque<>();
    private static final Map<URI, URI> led = new HashMap<>();

    /** Goes back to the others only after its answer was read to the last byte. */
    static final class Lent implements Closeable {
        private final String host;
        private final BrowserPublicTls.Link link;
        private final boolean stays;
        boolean finished;
        Lent(String host, BrowserPublicTls.Link link, boolean stays) { this.host = host; this.link = link; this.stays = stays; }
        @Override public void close() {
            if (!finished || !stays) { link.close(); return; }
            finished = false;
            synchronized (StreamLinks.class) {
                waiting.addFirst(new Waiting(host, link));
                while (waiting.size() > IDLE) waiting.removeLast().link.close();
            }
        }
    }

    private static synchronized BrowserPublicTls.Link take(String host) {
        BrowserPublicTls.Link found = null;
        long now = SystemClock.elapsedRealtime();
        for (Iterator<Waiting> all = waiting.iterator(); all.hasNext(); ) {
            Waiting one = all.next();
            if (now - one.since > FRESH_MILLIS) { all.remove(); one.link.close(); }
            else if (found == null && one.host.equals(host)) { all.remove(); found = one.link; }
        }
        return found;
    }

    /** @param from the first byte, or -1 for the whole file */
    static BrowserHlsTransfer.Response open(URI address, BrowserDownloadProtocol.PlaybackContext playback, long from, long last, BrowserDownloadProtocol.Gate gate) throws IOException {
        URI known;
        synchronized (StreamLinks.class) { known = led.get(address); }
        if (known != null) {
            BrowserHlsTransfer.Response reply = null;
            try { reply = follow(known, playback, from, last, gate); } catch (java.io.InterruptedIOException stopped) { throw stopped; } catch (IOException moved) { /* Asked again from the start below. */ }
            if (reply != null && reply.head.status < 300) return reply;
            if (reply != null) reply.close();
            synchronized (StreamLinks.class) { led.remove(address); }
        }
        BrowserHlsTransfer.Response reply = follow(address, playback, from, last, gate);
        if (reply.head.status < 300 && !address.equals(reply.finalAddress)) synchronized (StreamLinks.class) {
            if (led.size() > 64) led.clear();
            led.put(address, reply.finalAddress);
        }
        return reply;
    }
    private static BrowserHlsTransfer.Response follow(URI address, BrowserDownloadProtocol.PlaybackContext playback, long from, long last, BrowserDownloadProtocol.Gate gate) throws IOException {
        return BrowserHlsTransfer.followPublicRedirects((uri, check) -> ask(uri, playback, from, last, check)).open(address, gate);
    }

    private static BrowserHlsTransfer.Response ask(URI uri, BrowserDownloadProtocol.PlaybackContext playback, long from, long last, BrowserDownloadProtocol.Gate gate) throws IOException {
        byte[] request = BrowserDownloadProtocol.streamRequest(uri, playback, from, last);
        URI server = BrowserDownloadProtocol.capturedTlsAddress(uri);
        String host = server.getHost();
        BrowserPublicTls.Link link = take(host);
        if (link != null) {
            // The server may have closed it a moment ago; then a new one is opened without a word.
            try { return send(link, host, request, gate); }
            catch (java.io.InterruptedIOException stopped) { if (Thread.currentThread().isInterrupted()) throw stopped; }
            catch (IOException closed) { /* A new connection follows. */ }
        }
        return send(BrowserPublicTls.open(server, gate, socket -> {}, null, null, null), host, request, gate);
    }
    private static BrowserHlsTransfer.Response send(BrowserPublicTls.Link link, String host, byte[] request, BrowserDownloadProtocol.Gate gate) throws IOException {
        try {
            link.output().write(request);
            link.output().flush();
            BrowserDownloadProtocol.Head head = BrowserDownloadProtocol.readHead(new FilterInputStream(link.input) {
                @Override public int read() throws IOException { gate.check(); return super.read(); }
            });
            link.checkFixtureResponse(head);
            String connection = head.get("connection");
            boolean stays = (connection == null || !connection.toLowerCase(java.util.Locale.ROOT).contains("close")) && head.get("transfer-encoding") == null && head.get("content-length") != null;
            return new BrowserHlsTransfer.Response(head, link.input, new Lent(host, link, stays));
        } catch (IOException | RuntimeException failure) { link.close(); throw failure; }
    }

    static synchronized void close() {
        for (Waiting one : waiting) one.link.close();
        waiting.clear();
        led.clear();
    }
    private StreamLinks() {}
}
