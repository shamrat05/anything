package dev.fastsearch.android;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Offline review support for a future manually selected standard public v1 HTTPS tracker.
 * This class cannot start an announce, generate a peer ID, open a listener or authorize traffic.
 * BEP 3 defines port as the actual listen port; BEP 48 scrape returns statistics, not peers.
 * Neither a fabricated port nor a stopped-only announce is a standard read-only discovery route.
 */
final class BrowserTorrentStandardTrackerReview {
    static final int MAX_BODY_BYTES = 16 * 1024;
    private static final int MAX_ENTRIES = 192, MAX_FAMILY = 128, MAX_VALUES = 1536;
    private static final int MAX_DEPTH = 8, MAX_KEY = 96;

    private BrowserTorrentStandardTrackerReview() {}

    enum Blocked {
        NO_AUTHORIZED_LISTEN_PORT_OR_LIFECYCLE
    }

    static final class Review {
        final String exactHttpsUrl;
        final String v1InfoHash;
        final long bytesLeft;
        final String disclosure;
        final Blocked unavailable = Blocked.NO_AUTHORIZED_LISTEN_PORT_OR_LIFECYCLE;

        private Review(URI url, BrowserTorrentIntake.Torrent torrent) {
            exactHttpsUrl = url.toASCIIString();
            v1InfoHash = torrent.infoHashHex;
            bytesLeft = torrent.totalLength;
            disclosure = "A standard announce discloses your Internet address, the v1 info hash,"
                    + " a temporary peer ID and an actual listening port. The tracker can register"
                    + " and advertise the endpoint. A later stopped announce may fail and trackers"
                    + " can retain records. This offline review does not authorize or send anything.";
        }
    }

    /**
     * Only a manually entered, exact host and fixed standard announce path. Rejects alternative
     * schemes, user-info syntax, existing queries and anchors,
     * custom port spellings and path components usable as passkeys. Does not resolve DNS.
     */
    static Review reviewManuallyEnteredHttps(String exactUrl, BrowserTorrentIntake.Torrent publicV1)
            throws IOException {
        if (exactUrl == null || exactUrl.length() > 275) throw invalid("Invalid tracker URL.");
        URI uri = BrowserDownloadProtocol.direct(exactUrl);
        if (uri == null || !"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null
                || uri.getPort() != -1 || !uri.toASCIIString().equals(exactUrl)
                || !allowedPath(uri.getRawPath())) {
            throw invalid("Use a plain manually entered HTTPS /announce or /announce.php URL.");
        }
        if (publicV1 == null || publicV1.privateTorrent || publicV1.totalLength <= 0
                || !publicV1.infoHashHex.matches("[0-9a-f]{40}"))
            throw invalid("Reviewed non-private v1 metadata is required.");
        return new Review(uri, publicV1);
    }

    private static boolean allowedPath(String path) {
        return "/announce".equals(path) || "/announce.php".equals(path);
    }

    /**
     * Offline decoder for supplied fixture bytes only. Supports BEP 3 dictionary peers, BEP 23
     * compact IPv4 and BEP 7 compact IPv6. It does not authenticate tracker origin or evidence
     * of consent. DNS names advertised by legacy lists are discarded, never resolved.
     */
    static Result decodeFixture(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length < 2 || bytes.length > MAX_BODY_BYTES)
            throw invalid("Tracker fixture body exceeds its limits.");
        Reader reader = new Reader(bytes.clone());
        CandidateSet out = new CandidateSet();
        reader.begin('d');
        Slice previous = null;
        boolean interval = false, peers = false, failed = false;
        while (!reader.end()) {
            Slice key = reader.key(previous);
            previous = key;
            if (reader.is(key, "failure reason")) {
                reader.string(MAX_BODY_BYTES);
                failed = true;
            } else if (reader.is(key, "interval")) {
                if (reader.integer() <= 0) throw invalid("Invalid tracker interval.");
                interval = true; // It must not control an app schedule.
            } else if (reader.is(key, "peers")) {
                if (reader.peek() == 'l') legacy(reader, out);
                else compact(reader, out, 4);
                peers = true;
            } else if (reader.is(key, "peers6")) {
                compact(reader, out, 16);
                peers = true;
            } else {
                reader.skip(1); // Discard tracker IDs, warning text, counters or unknown values.
            }
        }
        if (reader.pos != reader.bytes.length) throw invalid("Unexpected trailing tracker bytes.");
        if (failed) throw invalid("Tracker reported failure.");
        if (!interval || !peers) throw invalid("Tracker response lacks a peer list or positive interval.");
        return new Result(out);
    }

    private static void compact(Reader reader, CandidateSet out, int addressBytes) throws IOException {
        int width = addressBytes + 2;
        Slice value = reader.string(MAX_FAMILY * width);
        if (value.length % width != 0) throw invalid("Incomplete compact tracker endpoint.");
        for (int i = value.start; i < value.start + value.length; i += width) {
            int port = ((reader.bytes[i + addressBytes] & 255) << 8)
                    | (reader.bytes[i + addressBytes + 1] & 255);
            out.add(Arrays.copyOfRange(reader.bytes, i, i + addressBytes), port);
        }
    }

    private static void legacy(Reader reader, CandidateSet out) throws IOException {
        reader.begin('l');
        while (!reader.end()) {
            if (out.entries >= MAX_ENTRIES) throw invalid("Too many tracker entries.");
            reader.begin('d');
            Slice previous = null, ip = null;
            long port = -1;
            boolean hasPort = false;
            while (!reader.end()) {
                Slice key = reader.key(previous);
                previous = key;
                if (reader.is(key, "ip")) ip = reader.string(253);
                else if (reader.is(key, "port")) {
                    port = reader.integer();
                    hasPort = true;
                } else if (reader.is(key, "peer id")) {
                    // Optional when no_peer_id is accepted; never retained or displayed.
                    if (reader.string(20).length != 20) throw invalid("Invalid tracker peer ID length.");
                } else {
                    reader.skip(2);
                }
            }
            if (ip == null || !hasPort) throw invalid("Legacy peer lacks an address or port.");
            byte[] numeric = numericLiteral(new String(reader.bytes, ip.start, ip.length,
                    StandardCharsets.ISO_8859_1));
            out.add(numeric, port < 0 || port > 65535 ? -1 : (int) port);
        }
    }

    /** A directly parsed numeric address; no Name Service/DNS APIs and no mapped IPv4 forms. */
    private static byte[] numericLiteral(String ip) {
        if (ip == null || ip.isEmpty() || ip.length() > 45 || !ip.matches("[A-Fa-f0-9:.]+"))
            return null;
        if (ip.indexOf(':') < 0) {
            String[] words = ip.split("[.]", -1);
            if (words.length != 4) return null;
            byte[] binary = new byte[4];
            for (int i = 0; i < words.length; i++) {
                if (!words[i].matches("0|[1-9][0-9]{0,2}")) return null;
                int value = Integer.parseInt(words[i]);
                if (value > 255) return null;
                binary[i] = (byte) value;
            }
            return binary;
        }
        if (ip.indexOf('.') >= 0) return null;
        int compression = ip.indexOf("::");
        if (compression >= 0 && ip.indexOf("::", compression + 2) >= 0) return null;
        String[] leading, trailing;
        if (compression >= 0) {
            leading = hextets(ip.substring(0, compression));
            trailing = hextets(ip.substring(compression + 2));
            if (leading.length + trailing.length >= 8) return null;
        } else {
            leading = hextets(ip);
            trailing = new String[0];
            if (leading.length != 8) return null;
        }
        byte[] binary = new byte[16];
        if (!packHextets(leading, 0, binary) || !packHextets(trailing, 8 - trailing.length, binary))
            return null;
        return binary;
    }

    private static String[] hextets(String input) {
        return input.isEmpty() ? new String[0] : input.split(":", -1);
    }

    private static boolean packHextets(String[] words, int start, byte[] binary) {
        for (int i = 0; i < words.length; i++) {
            if (!words[i].matches("[0-9A-Fa-f]{1,4}")) return false;
            int word = Integer.parseInt(words[i], 16);
            binary[(start + i) * 2] = (byte) (word >>> 8);
            binary[(start + i) * 2 + 1] = (byte) word;
        }
        return true;
    }

    static final class Result {
        final List<BrowserTorrentTransferCoordinator.Endpoint> unapprovedPeers;
        final int entriesRead, dropped, duplicate;

        private Result(CandidateSet out) {
            unapprovedPeers = Collections.unmodifiableList(new ArrayList<>(out.peers.values()));
            entriesRead = out.entries;
            dropped = out.dropped;
            duplicate = out.entries - out.dropped - out.peers.size();
        }
    }

    private static final class CandidateSet {
        final Map<String, BrowserTorrentTransferCoordinator.Endpoint> peers = new LinkedHashMap<>();
        int entries, dropped, ipv4, ipv6;

        void add(byte[] ip, int port) throws IOException {
            if (++entries > MAX_ENTRIES
                    || (ip != null && ((ip.length == 4 && ++ipv4 > MAX_FAMILY)
                            || (ip.length == 16 && ++ipv6 > MAX_FAMILY))))
                throw invalid("Tracker fixture exceeded its endpoint count limit.");
            if (ip == null) { dropped++; return; }
            final BrowserTorrentTransferCoordinator.Endpoint endpoint;
            try {
                // Uses the exact binary public-unicast policy adopted by the manual receive path.
                endpoint = BrowserTorrentTransferCoordinator.Endpoint.publicTcp(ip, port);
            } catch (IOException denied) {
                dropped++;
                return;
            }
            peers.putIfAbsent(endpoint.numericLabel, endpoint);
        }
    }

    private static final class Slice {
        final int start, length;
        Slice(int start, int length) { this.start = start; this.length = length; }
    }

    private static final class Reader {
        final byte[] bytes;
        int pos, values;

        Reader(byte[] bytes) { this.bytes = bytes; }

        int peek() throws IOException {
            if (pos >= bytes.length) throw invalid("Truncated tracker response.");
            return bytes[pos] & 255;
        }

        void expect(int ch) throws IOException {
            if (peek() != ch) throw invalid("Wrong tracker bencode value type.");
            pos++;
        }

        void count() throws IOException {
            if (++values > MAX_VALUES) throw invalid("Tracker response exceeds its value limits.");
        }

        void begin(int ch) throws IOException {
            count();
            expect(ch);
        }

        boolean end() throws IOException {
            if (peek() != 'e') return false;
            pos++;
            return true;
        }

        Slice key(Slice previous) throws IOException {
            Slice key = string(MAX_KEY);
            if (previous != null && compare(previous, key) >= 0)
                throw invalid("Tracker dictionary keys are not strictly ordered and unique.");
            return key;
        }

        long integer() throws IOException {
            begin('i');
            int start = pos;
            boolean negative = peek() == '-';
            if (negative) pos++;
            boolean zero = peek() == '0';
            int digits = 0;
            while (digit(peek())) {
                if (++digits > 19 || (zero && digits > 1))
                    throw invalid("Noncanonical tracker integer.");
                pos++;
            }
            if (digits == 0 || (negative && zero)) throw invalid("Invalid tracker integer.");
            int length = pos - start;
            expect('e');
            try { return Long.parseLong(new String(bytes, start, length, StandardCharsets.US_ASCII)); }
            catch (NumberFormatException invalid) { throw invalid("Tracker integer outside supported range."); }
        }

        Slice string(int cap) throws IOException {
            count();
            boolean zero = peek() == '0';
            int length = 0, digits = 0, ch;
            while (digit(ch = peek())) {
                if (++digits > 6 || (zero && digits > 1)) throw invalid("Invalid tracker string size.");
                length = length * 10 + ch - '0';
                if (length > cap) throw invalid("Tracker string exceeds its field limit.");
                pos++;
            }
            if (digits == 0) throw invalid("Expected tracker byte string.");
            expect(':');
            if (length > bytes.length - pos) throw invalid("Truncated tracker byte string.");
            Slice value = new Slice(pos, length);
            pos += length;
            return value;
        }

        void skip(int depth) throws IOException {
            if (depth > MAX_DEPTH) throw invalid("Tracker dictionary nesting exceeds its limit.");
            switch (peek()) {
                case 'd':
                    begin('d');
                    Slice previous = null;
                    while (!end()) {
                        previous = key(previous);
                        skip(depth + 1);
                    }
                    break;
                case 'l':
                    begin('l');
                    while (!end()) skip(depth + 1);
                    break;
                case 'i':
                    integer();
                    break;
                default:
                    string(MAX_BODY_BYTES);
            }
        }

        boolean is(Slice key, String name) {
            if (key.length != name.length()) return false;
            for (int i = 0; i < key.length; i++)
                if ((bytes[key.start + i] & 255) != name.charAt(i)) return false;
            return true;
        }

        int compare(Slice a, Slice b) {
            for (int i = 0; i < Math.min(a.length, b.length); i++) {
                int delta = (bytes[a.start + i] & 255) - (bytes[b.start + i] & 255);
                if (delta != 0) return delta;
            }
            return a.length - b.length;
        }

        private static boolean digit(int ch) { return ch >= '0' && ch <= '9'; }
    }

    private static IOException invalid(String detail) { return new IOException(detail); }
}
