package dev.fastsearch.android;

import java.lang.reflect.Method;

/** Host-only privacy and format checks: no WebView, network or Android build. */
public final class BrowserMediaTraceTest {
    public static void main(String[] ignored) throws Exception {
        BrowserMediaTrace trace = new BrowserMediaTrace();
        require(trace.report().isEmpty(), "empty report");
        trace.count(BrowserMediaTrace.Stage.DETECTION, BrowserMediaTrace.Code.CAPTURED_HLS, 4);
        trace.note(BrowserMediaTrace.Stage.REVIEW, BrowserMediaTrace.Code.PUBLIC_RETRY);
        trace.http(BrowserMediaTrace.Stage.INSPECT_MASTER, 404);
        trace.http(BrowserMediaTrace.Stage.INSPECT_VARIANT, 403);
        trace.http(BrowserMediaTrace.Stage.INSPECT_AUDIO, 404);
        trace.http(BrowserMediaTrace.Stage.INSPECT_AUDIO, 404);
        trace.count(BrowserMediaTrace.Stage.TRANSFER, BrowserMediaTrace.Code.CANDIDATES, Integer.MAX_VALUE);
        trace.http(BrowserMediaTrace.Stage.TRANSFER, Integer.MAX_VALUE);
        trace.http(BrowserMediaTrace.Stage.SAVE, 99);
        String exact = trace.report();
        require(exact.contains("DETECTION CAPTURED_HLS count=4")
                && exact.contains("INSPECT_MASTER NOT_AVAILABLE http=404")
                && exact.contains("INSPECT_VARIANT ACCESS_DENIED http=403")
                && exact.contains("INSPECT_AUDIO NOT_AVAILABLE http=404"), "exact phase-specific HTTP distinction");
        require(exact.indexOf("INSPECT_AUDIO") == exact.lastIndexOf("INSPECT_AUDIO"), "duplicate response compressed");
        require(exact.contains("count=4096") && !exact.contains("2147483647") && !exact.contains("http=99"),
                "bounded counts and HTTP status only");
        for (Method method : BrowserMediaTrace.class.getDeclaredMethods()) {
            if (method.isSynthetic()) continue;
            for (Class<?> type : method.getParameterTypes())
                require(type == int.class || type.isEnum(), "no URL, header, title, throwable or string input");
        }
        Thread receiver = new Thread(() -> {
            for (int i = 0; i < 100; i++) trace.http(BrowserMediaTrace.Stage.TRANSFER, 400 + (i % 10));
        });
        receiver.start();
        for (int i = 0; i < 20; i++) trace.note(BrowserMediaTrace.Stage.VERIFY, BrowserMediaTrace.Code.STARTED);
        receiver.join();
        trace.note(BrowserMediaTrace.Stage.SAVE, BrowserMediaTrace.Code.SAVED);
        String bounded = trace.report();
        require(bounded.split("\n").length <= 34 && bounded.contains("OMITTED count=")
                && bounded.contains("SAVE SAVED") && bounded.contains("DETECTION CAPTURED_HLS"),
                "bounded concurrent report retains original detection and actual save");
        for (String line : bounded.split("\n")) {
            require(line.equals("Anything media diagnostics v1")
                    || line.matches("[A-Z_]+ [A-Z_]+(?: http=[1-5][0-9]{2})?(?: count=[0-9]{1,4})?")
                    || line.matches("OMITTED count=[0-9]{1,4}"), "serialized report has only enum names and safe numbers");
        }
        trace.erase();
        trace.note(BrowserMediaTrace.Stage.SAVE, BrowserMediaTrace.Code.SAVED);
        require(!trace.active() && trace.report().isEmpty(), "erased report cannot be revived by a late worker");
        System.out.println("PASS local media trace privacy, stage/status, capacity and erasure checks");
    }
    private static void require(boolean valid, String test) {
        if (!valid) throw new AssertionError(test);
    }
}
