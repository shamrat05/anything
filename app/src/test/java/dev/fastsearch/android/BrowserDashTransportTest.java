package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;

public final class BrowserDashTransportTest {
    private static int checks;
    private static final URI PAGE = URI.create("https://example.com/qa/source.mpd");
    private static final byte[] BODY = {1, 2, 3};
    private static final BrowserDownloadProtocol.Gate ACTIVE = () -> {};

    public static void main(String[] args) throws Exception {
        expectRejected(() -> BrowserDashTransport.inspect(URI.create("http://example.com/x.mpd"),
                (uri, gate) -> { throw new AssertionError("Unapproved URL was requested"); }, ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(302, "application/dash+xml", "3", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(401, "application/dash+xml", "3", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "text/html", "3", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "0", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "262145", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "4", null), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "3", "set-cookie"), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "3", "transfer-encoding"), ACTIVE));
        expectRejected(() -> BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "3", null),
                () -> { throw new IOException("Cancelled"); }));
        expectRejected(() -> BrowserDashTransport.copyPiece(null, null, -1,
                (uri, gate) -> { throw new AssertionError("Unreviewed object was requested"); }, ACTIVE,
                new ByteArrayOutputStream()));
        try {
            BrowserDashTransport.inspect(PAGE, client(200, "application/dash+xml", "3", null), ACTIVE);
            throw new AssertionError("Non-XML response passed");
        } catch (BrowserDashPlan.Rejected expected) { checks++; }
        String xml = "<MPD xmlns='urn:mpeg:dash:schema:mpd:2011' type='static' mediaPresentationDuration='PT4S'>"
                + "<Period><AdaptationSet mimeType='video/mp4' codecs='avc1.64001f'>"
                + "<SegmentTemplate duration='2' initialization='init.mp4' media='piece-$Number$.m4s'/>"
                + "<Representation id='v1' bandwidth='150000' width='320' height='240'/>"
                + "</AdaptationSet></Period></MPD>";
        byte[] manifest = xml.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        BrowserDashPlan.Presentation approved = BrowserDashTransport.inspect(PAGE, (uri, gate) -> {
            if (!PAGE.equals(uri)) throw new AssertionError("Unexpected manifest URI");
            return response("application/dash+xml; charset=utf-8", manifest);
        }, ACTIVE);
        BrowserDashPlan.Track video = approved.video.get(0);
        ByteArrayOutputStream scratch = new ByteArrayOutputStream();
        long copied = BrowserDashTransport.copyPiece(approved, video, -1, (uri, gate) -> {
            if (!PAGE.resolve("init.mp4").equals(uri)) throw new AssertionError("Wrong init URI");
            return response("video/mp4", BODY);
        }, ACTIVE, scratch);
        if (copied != BODY.length || !java.util.Arrays.equals(BODY, scratch.toByteArray()))
            throw new AssertionError("Initialization bytes changed");
        checks++;
        scratch.reset();
        BrowserDashTransport.copyPiece(approved, video, 0, (uri, gate) -> {
            if (!PAGE.resolve("piece-1.m4s").equals(uri)) throw new AssertionError("Wrong fragment URI");
            return response("video/iso.segment", BODY);
        }, ACTIVE, scratch);
        if (!java.util.Arrays.equals(BODY, scratch.toByteArray()))
            throw new AssertionError("Segment bytes changed");
        checks++;
        expectRejected(() -> BrowserDashTransport.copyPiece(approved, video, 2,
                (uri, gate) -> { throw new AssertionError("Out-of-range fragment requested"); }, ACTIVE, scratch));
        BrowserDashPlan.Presentation other = BrowserDashPlan.parse(PAGE, manifest);
        expectRejected(() -> BrowserDashTransport.copyPiece(other, video, 0,
                (uri, gate) -> { throw new AssertionError("Foreign selection requested"); }, ACTIVE, scratch));
        System.out.println("PASS " + checks + " offline DASH transport boundary checks");
    }

    private static BrowserHlsTransfer.Response response(String mime, byte[] data) {
        Map<String,String> headers = new HashMap<>();
        headers.put("content-type", mime);
        headers.put("content-length", Integer.toString(data.length));
        return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(200, headers),
                new ByteArrayInputStream(data), () -> {});
    }

    private static BrowserHlsTransfer.Client client(int status, String mime, String length, String extra) {
        return (uri, gate) -> {
            if (!PAGE.equals(uri)) throw new AssertionError("Request origin changed");
            Map<String,String> fields = new HashMap<>();
            fields.put("content-type", mime);
            fields.put("content-length", length);
            if (extra != null) fields.put(extra, "chunked");
            return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(status, fields),
                    new ByteArrayInputStream(BODY), () -> {});
        };
    }

    private interface Attempt { void run() throws Exception; }

    private static void expectRejected(Attempt action) throws Exception {
        try { action.run(); } catch (IOException expected) { checks++; return; }
        throw new AssertionError("Invalid DASH transport case passed at " + (checks + 1));
    }
}
