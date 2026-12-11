package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.Socket;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One reviewed fresh response, never a reconstruction of the WebView navigation. */
final class BrowserPublicPageSource {
    static final int MAX_BODY_BYTES = 80_000;
    private static final long TIME_LIMIT = TimeUnit.SECONDS.toNanos(20);
    private static final Pattern PATH = Pattern.compile("/[A-Za-z0-9._~/-]*");
    private static final Pattern CONTENT_TYPE = Pattern.compile(
            "(?i)^(?:text/html|application/xhtml\\+xml)(?:[ \\t]*;[ \\t]*charset[ \\t]*=[ \\t]*(?:"
                    + "\"([a-z0-9-]{1,24})\"|([a-z0-9-]{1,24})))?$");

    private BrowserPublicPageSource() {}

    /** The exact URL must be shown before Read. Do not strip a query or replay other requests. */
    static URI reviewAddress(URI supplied) {
        if (supplied == null || !supplied.toString().equals(supplied.toASCIIString())) return null;
        URI target = BrowserDownloadProtocol.direct(supplied.toASCIIString());
        if (target == null || !"https".equals(target.getScheme())
                || !target.getHost().equals(target.getHost().toLowerCase(Locale.ROOT))) return null;
        String path = target.getRawPath();
        // Only unreserved ASCII path characters and ordinary separators. No encoded or matrix parameters.
        if (path == null || path.length() > 2048 || path.contains("//") || path.contains("/../") || path.endsWith("/..")
                || (!path.isEmpty() && !PATH.matcher(path).matches()) || !target.normalize().equals(target)) return null;
        return target;
    }

    /** Construct only after the review is accepted; run read() once on a worker. */
    static final class Request implements AutoCloseable {
        private final URI target;
        private Socket socket;
        private boolean started;
        private boolean closed;
        private long deadline;

        Request(URI approved) {
            target = reviewAddress(approved);
            if (target == null) throw new IllegalArgumentException("Unreviewable page source address.");
        }

        String read() throws IOException {
            synchronized (this) {
                if (started || closed) throw stopped();
                started = true;
                deadline = System.nanoTime() + TIME_LIMIT;
            }
            try (BrowserPublicTls.Link link = BrowserPublicTls.open(target, this::check, this::attach)) {
                check();
                link.output().write(BrowserDownloadProtocol.request(target, 0, null));
                link.output().flush();
                return readResponse(link.input, this::check);
            } finally {
                close();
            }
        }

        private synchronized void attach(Socket candidate) throws IOException {
            check();
            socket = candidate;
        }

        private synchronized void check() throws IOException {
            if (closed || Thread.currentThread().isInterrupted()) throw stopped();
            if (System.nanoTime() - deadline >= 0) throw new InterruptedIOException("Page source request timed out.");
        }

        @Override public void close() {
            Socket active;
            synchronized (this) {
                closed = true;
                active = socket;
                socket = null;
            }
            try { BrowserPublicTls.shut(active); } catch (RuntimeException ignored) { /* Best effort on dismiss. */ }
        }
    }

    private static InterruptedIOException stopped() {
        return new InterruptedIOException("Page source request stopped.");
    }

    /** Package-visible for offline byte/HTTP framing fixtures. Does not open a connection. */
    static String readResponse(InputStream response, BrowserDownloadProtocol.Gate gate) throws IOException {
        InputStream checked = new FilterInputStream(response) {
            @Override public int read() throws IOException {
                gate.check();
                return super.read();
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                gate.check();
                return super.read(bytes, offset, length);
            }
        };
        BrowserDownloadProtocol.Head head = BrowserDownloadProtocol.readHead(checked);
        if (head.status != 200 || head.get("location") != null || head.get("set-cookie") != null
                || head.get("set-cookie2") != null || head.get("www-authenticate") != null
                || head.get("proxy-authenticate") != null || head.get("content-transfer-encoding") != null
                || head.get("trailer") != null)
            throw BrowserDownloadProtocol.reject("Could not read a direct anonymous HTML response.");
        String vary = head.get("vary");
        if (vary != null) {
            for (String field : vary.split(",", -1)) {
                String name = field.trim().toLowerCase(Locale.ROOT);
                if (!name.equals("accept") && !name.equals("accept-encoding") && !name.equals("user-agent"))
                    throw BrowserDownloadProtocol.reject("The HTML response depends on unsupported request information.");
            }
        }
        Charset charset = charset(head.get("content-type"));
        byte[] bytes;
        if (head.get("transfer-encoding") != null) {
            InputStream decoded = BrowserDownloadProtocol.chunkedMediaBody(head, checked, gate);
            ByteArrayOutputStream result = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            for (int count; (count = decoded.read(buffer, 0, Math.min(buffer.length,
                    MAX_BODY_BYTES - result.size() + 1))) != -1;) {
                if (count > MAX_BODY_BYTES - result.size())
                    throw BrowserDownloadProtocol.reject("The HTML source exceeds the preview limit.");
                result.write(buffer, 0, count);
            }
            bytes = result.toByteArray();
        } else {
            int length = (int) BrowserDownloadProtocol.initial(head, false, MAX_BODY_BYTES).length;
            bytes = new byte[length];
            for (int offset = 0; offset < length;) {
                int count = checked.read(bytes, offset, Math.min(8192, length - offset));
                if (count <= 0) throw new EOFException("Incomplete HTML source.");
                offset += count;
            }
        }
        if (bytes.length == 0) throw BrowserDownloadProtocol.reject("The HTML response was empty.");
        gate.check();
        return decode(bytes, charset);
    }

    private static Charset charset(String type) throws IOException {
        Matcher match = CONTENT_TYPE.matcher(type == null ? "" : type);
        if (!match.matches()) throw BrowserDownloadProtocol.reject("Only textual HTML page source is supported.");
        String declared = match.group(1) != null ? match.group(1) : match.group(2);
        if (declared == null) return null;
        if ("UTF-8".equalsIgnoreCase(declared)) return StandardCharsets.UTF_8;
        if ("US-ASCII".equalsIgnoreCase(declared)) return StandardCharsets.US_ASCII;
        throw BrowserDownloadProtocol.reject("The HTML response uses an unsupported character encoding.");
    }

    private static String decode(byte[] bytes, Charset charset) throws IOException {
        if (charset == null) {
            // ASCII is unambiguous without a declaration; also recognize an explicit UTF-8 BOM.
            boolean utf8Bom = bytes.length >= 3 && (bytes[0] & 255) == 0xef
                    && (bytes[1] & 255) == 0xbb && (bytes[2] & 255) == 0xbf;
            charset = utf8Bom ? StandardCharsets.UTF_8 : StandardCharsets.US_ASCII;
        }
        String text;
        try {
            text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException invalid) {
            throw BrowserDownloadProtocol.reject("The HTML response could not be decoded safely.");
        }
        if (text.indexOf('\0') >= 0) throw BrowserDownloadProtocol.reject("The HTML response contained binary data.");
        return text;
    }
}
