package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/** Synthetic byte fixtures only. This suite never dials a public host. */
public final class BrowserPublicPageSourceTest {
    private static int count;

    public static void main(String[] args) throws Exception {
        String url = "https://example.org/folder/site-v1.2.html";
        URI approved = BrowserPublicPageSource.reviewAddress(URI.create(url));
        check(approved != null && approved.toASCIIString().equals(url), "review preserves exact bounded URL");
        check(BrowserPublicPageSource.reviewAddress(URI.create("https://example.org")) != null, "root is supported");
        for (String address : new String[]{"http://example.org/a", "https://example.org:8443/a",
                "https://localhost/a", "https://127.0.0.1/a", "https://name@example.org/a",
                "https://example.org/a?", "https://example.org/a#x", "https://example.org/\\test",
                "https://example.org/a//b", "https://example.org/a/../b", "https://example.org/../b",
                "https://example.org/a;b", "https://example.org/a%2Fb", "https://example.org/path-তথ্য"}) {
            URI candidate = null;
            try { candidate = URI.create(address); } catch (IllegalArgumentException ignored) { /* Not representable as a URI. */ }
            check(BrowserPublicPageSource.reviewAddress(candidate) == null, "unreviewable address is denied");
        }
        String wire = new String(BrowserDownloadProtocol.request(approved, 0, null), StandardCharsets.US_ASCII);
        check(wire.startsWith("GET /folder/site-v1.2.html HTTP/1.1\r\nHost: example.org\r\n"),
                "uses the approved host and path on one anonymous GET");
        for (String forbidden : new String[]{"Authorization:", "Proxy-Authorization:", "Cookie:", "Referer:", "Origin:"})
            check(!wire.contains(forbidden), "request omits contextual header");

        String markup = "<!doctype html>\r\n<p>উৎস &amp; text</p><!-- literal -->\n";
        byte[] utf8 = markup.getBytes(StandardCharsets.UTF_8);
        check(markup.equals(read(fixed("text/html; charset=\"UTF-8\"", utf8))), "preserves Unicode, newline, entities and comments");
        check("<p>literal</p>".equals(read(fixed("text/html", ascii("<p>literal</p>")))), "ASCII is safe without a charset");
        byte[] bomMarkup = ("\ufeff" + markup).getBytes(StandardCharsets.UTF_8);
        check(("\ufeff" + markup).equals(read(fixed("text/html", bomMarkup))), "UTF-8 BOM is recognized without losing text");
        check(markup.equals(read(chunked("text/html; charset=UTF-8", utf8))), "decodes strict entity framing");
        byte[] cap = new byte[BrowserPublicPageSource.MAX_BODY_BYTES];
        java.util.Arrays.fill(cap, (byte) 'a');
        check(read(fixed("text/html", cap)).length() == cap.length, "exact fixed-length cap succeeds");
        check(read(chunked("text/html", cap)).length() == cap.length, "exact chunked cap succeeds");
        byte[] over = java.util.Arrays.copyOf(cap, cap.length + 1);
        reject(() -> read(fixed("text/html", over)));
        reject(() -> read(chunked("text/html", over)));
        reject(() -> read(response("301 Moved", "Location: https://example.org/other\r\nContent-Type: text/html\r\nContent-Length: 1\r\n", ascii("x"))));
        reject(() -> read(response("401 Unauthorized", "WWW-Authenticate: Basic realm=\"fixture\"\r\nContent-Type: text/html\r\nContent-Length: 1\r\n", ascii("x"))));
        String length = "Content-Type: text/html\r\nContent-Length: 1\r\n";
        for (String header : new String[]{"Set-Cookie: id=not-real", "Set-Cookie2: id=not-real", "Proxy-Authenticate: Basic realm=fixture",
                "Content-Encoding: gzip", "Location: /alternative", "Vary: Cookie", "Vary: Origin",
                "Content-Range: bytes 0-0/2", "Transfer-Encoding: chunked", "Content-Type: text/plain", "Content-Length: 1"})
            reject(() -> read(response("200 OK", length + header + "\r\n", ascii("x"))));
        reject(() -> read(fixed("text/plain", ascii("x"))));
        reject(() -> read(fixed("text/html; charset=windows-1252", ascii("x"))));
        reject(() -> read(fixed("text/html; charset=UTF-8", new byte[]{(byte) 0xc0, (byte) 0x80})));
        reject(() -> read(fixed("text/html", utf8)));
        reject(() -> read(fixed("text/html", new byte[]{0})));
        reject(() -> read(fixed("text/html", new byte[0])));
        reject(() -> read(response("200 OK", length.replace("Length: 1", "Length: 3"), ascii("x"))));
        reject(() -> read(response("200 OK", "Content-Type: text/html\r\nTransfer-Encoding: chunked\r\n", ascii("1\r\nx\r\n0\r\n"))));
        reject(() -> read(response("200 OK", "Content-Type: text/html\r\n", ascii("x"))));

        try (BrowserPublicPageSource.Request stop = new BrowserPublicPageSource.Request(approved)) {
            stop.close();
            reject(stop::read);
        }
        ByteArrayInputStream input = new ByteArrayInputStream(fixed("text/html", cap));
        int original = input.available();
        reject(() -> BrowserPublicPageSource.readResponse(input, () -> {
            if (original - input.available() > 50) throw new InterruptedIOException("fixture closed");
        }));
        check(input.available() > 60_000, "gate interrupts reading long before completion");
        System.out.println("PASS " + count + " offline public page-source checks");
    }

    private static String read(byte[] response) throws IOException {
        return BrowserPublicPageSource.readResponse(new ByteArrayInputStream(response), () -> {});
    }

    private static byte[] fixed(String mime, byte[] body) throws IOException {
        return response("200 OK", "Content-Type: " + mime + "\r\nContent-Length: " + body.length + "\r\n", body);
    }

    private static byte[] chunked(String mime, byte[] body) throws IOException {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.write(ascii(Integer.toHexString(body.length) + "\r\n"));
        wire.write(body);
        wire.write(ascii("\r\n0\r\n\r\n"));
        return response("200 OK", "Content-Type: " + mime + "\r\nTransfer-Encoding: chunked\r\n", wire.toByteArray());
    }

    private static byte[] response(String status, String headers, byte[] body) throws IOException {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.write(ascii("HTTP/1.1 " + status + "\r\n" + headers + "\r\n"));
        wire.write(body);
        return wire.toByteArray();
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    private static void check(boolean yes, String message) {
        if (!yes) throw new AssertionError(message);
        count++;
    }
    private interface Read { String run() throws IOException; }
    private static void reject(Read read) throws IOException {
        try { read.run(); } catch (IOException expected) { count++; return; }
        throw new AssertionError("an unsafe or unavailable response was accepted");
    }
}
