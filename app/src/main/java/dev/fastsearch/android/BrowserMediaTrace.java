package dev.fastsearch.android;

import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

/** Opt-in local report for one media choice: only code-owned enums and bounded integers cross this API. */
final class BrowserMediaTrace {
    private static final int MAX_EVENTS = 32, MAX_COUNT = 4096;
    private static final long LIFETIME = TimeUnit.MINUTES.toNanos(30);

    enum Stage { DETECTION, INSPECT_ENTRY, INSPECT_MASTER, INSPECT_VARIANT, INSPECT_AUDIO, REVIEW, TRANSFER, VERIFY, SAVE }
    enum Code {
        CAPTURED_HLS, CAPTURED_FILES, DECLARED_FILES, NO_CANDIDATES, PAGE_SCRIPT_DISABLED, SCRIPT_FAILED,
        HLS_SELECTED, DIRECT_HANDOFF, SUBTITLE_HANDOFF, CANDIDATES, NO_OBSERVED_PLAYLIST,
        STARTED, PUBLIC_RETRY, WEBVIEW_PLAYLIST, MASTER, MEDIA_TS, MEDIA_FMP4, WAITING_CONFIRMATION, APPROVED, QUEUED,
        CAPTURED_FMP4, UNSAFE_ADDRESS, MALFORMED, UNSUPPORTED, PROTECTED, LIVE, LIMIT,
        HTTP, ACCESS_DENIED, NOT_AVAILABLE, RATE_LIMITED, REDIRECT, TIMED_OUT, CONNECTION,
        CANCELLED, PAUSED, VERIFIED, SAVE_NOT_CONFIRMED, FAILED, SAVED, BUSY, NO_EXACT_PUBLIC_QUALITY
    }

    private static final class Event {
        final Stage stage;
        final Code code;
        final int status, count;
        Event(Stage stage, Code code, int status, int count) {
            this.stage = stage; this.code = code; this.status = status; this.count = count;
        }
    }

    private final long until = System.nanoTime() + LIFETIME;
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private int omitted;
    private boolean erased;

    synchronized void note(Stage stage, Code code) { add(stage, code, 0, -1); }
    synchronized void count(Stage stage, Code code, int count) {
        add(stage, code, 0, Math.max(0, Math.min(MAX_COUNT, count)));
    }
    synchronized void http(Stage stage, int status) {
        if (status < 100 || status > 599) return;
        Code code = status == 401 || status == 403 ? Code.ACCESS_DENIED
                : status == 404 || status == 410 ? Code.NOT_AVAILABLE
                : status == 429 ? Code.RATE_LIMITED
                : status >= 300 && status < 400 ? Code.REDIRECT : Code.HTTP;
        add(stage, code, status, -1);
    }

    private void add(Stage stage, Code code, int status, int count) {
        if (stage == null || code == null || !active()) return;
        Event last = events.peekLast();
        if (last != null && last.stage == stage && last.code == code
                && last.status == status && last.count == count) return;
        if (events.size() == MAX_EVENTS) {
            // Keep the earliest capture counts so later network handling cannot hide "nothing found".
            Event first = events.removeFirst();
            events.removeFirst();
            events.addFirst(first);
            omitted = Math.min(MAX_COUNT, omitted + 1);
        }
        events.addLast(new Event(stage, code, status, count));
    }

    synchronized boolean active() {
        if (!erased && System.nanoTime() - until >= 0) erase();
        return !erased;
    }

    synchronized void erase() {
        events.clear(); omitted = 0; erased = true;
    }

    synchronized String report() {
        if (!active() || events.isEmpty()) return "";
        StringBuilder text = new StringBuilder("Anything media diagnostics v1\n");
        for (Event event : events) {
            text.append(event.stage.name()).append(' ').append(event.code.name());
            if (event.status != 0) text.append(" http=").append(event.status);
            if (event.count >= 0) text.append(" count=").append(event.count);
            text.append('\n');
        }
        if (omitted > 0) text.append("OMITTED count=").append(omitted).append('\n');
        return text.toString();
    }
}
