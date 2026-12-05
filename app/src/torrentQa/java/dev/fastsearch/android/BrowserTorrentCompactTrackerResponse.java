package dev.fastsearch.android;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Offline compact-announce fixture decoder: https://www.bittorrent.org/beps/bep_0023.html
 * and https://www.bittorrent.org/beps/bep_0007.html. Numeric candidates are not permission to
 * connect or proof of routing. No sockets, DNS, URL handling, credentials or reannounce.
 */
final class BrowserTorrentCompactTrackerResponse {
    static final int MAX_BODY_BYTES = 16 * 1024;
    static final int MAX_PEERS_PER_FAMILY = 128;
    static final int MAX_PEERS_TOTAL = 192;
    private static final int MAX_DEPTH = 8, MAX_VALUES = 256, MAX_KEY_BYTES = 128;
    private static final int V4_WIDTH = 6, V6_WIDTH = 18;

    private BrowserTorrentCompactTrackerResponse() {}

    /** Canonical bencoded dictionary, compact byte strings only; ordinary peer lists are unsupported. */
    static Result decodeReviewedFixture(byte[] body) throws IOException {
        if (body == null || body.length < 2 || body.length > MAX_BODY_BYTES)
            throw reject("Tracker fixture is outside the body limits.");
        Reader reader = new Reader(body.clone());
        reader.expect('d');
        Slice previous = null, ipv4 = null, ipv6 = null;
        boolean failure = false, interval = false;
        while (!reader.consume('e')) {
            Slice key = reader.readKey(previous);
            previous = key;
            if (reader.matches(key, "peers")) {
                ipv4 = reader.compact(V4_WIDTH);
            } else if (reader.matches(key, "peers6")) {
                ipv6 = reader.compact(V6_WIDTH);
            } else if (reader.matches(key, "failure reason")) {
                reader.string(MAX_BODY_BYTES);
                failure = true;
            } else if (reader.matches(key, "interval")) {
                if (reader.integer() <= 0) throw reject("Invalid tracker fixture interval.");
                interval = true; // The tracker does not control our schedule.
            } else {
                reader.skip(1); // Do not expose tracker IDs, warning text or unknown values.
            }
        }
        if (reader.pos != reader.data.length) throw reject("Trailing bytes after tracker fixture.");
        if (failure) throw reject("Tracker fixture indicates a tracker failure.");
        if (!interval || (ipv4 == null && ipv6 == null))
            throw reject("Tracker fixture lacks a compact list or positive interval.");
        int entries = (ipv4 == null ? 0 : ipv4.length / V4_WIDTH)
                + (ipv6 == null ? 0 : ipv6.length / V6_WIDTH);
        if (entries > MAX_PEERS_TOTAL) throw reject("Too many total peer entries.");
        Set<Endpoint> endpoints = new LinkedHashSet<>();
        int rejected = append(reader.data, ipv4, 4, endpoints)
                + append(reader.data, ipv6, 16, endpoints);
        return new Result(endpoints, entries, rejected);
    }

    private static int append(byte[] data, Slice slice, int ipSize, Set<Endpoint> endpoints) {
        if (slice == null) return 0;
        int rejected = 0;
        for (int at = slice.start; at < slice.start + slice.length; at += ipSize + 2) {
            int port = ((data[at + ipSize] & 255) << 8) | (data[at + ipSize + 1] & 255);
            byte[] ip = Arrays.copyOfRange(data, at, at + ipSize);
            if (port == 0 || !isGlobalUnicastCandidate(ip)) rejected++;
            else endpoints.add(new Endpoint(ip, port));
        }
        return rejected;
    }

    private static boolean isGlobalUnicastCandidate(byte[] ip) {
        try {
            if (!BrowserDownloadProtocol.publicAddress(numeric(ip))) return false;
        } catch (UnknownHostException invalid) {
            return false;
        }
        // In addition to the shared policy, exclude remaining special-use anycast/relay blocks.
        // https://www.iana.org/assignments/iana-ipv4-special-registry/
        // https://www.iana.org/assignments/iana-ipv6-special-registry/
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        if (ip.length == 4) return !(a == 192 && ((b == 31 && c == 196)
                || (b == 52 && c == 193) || (b == 175 && c == 48)));
        return !(a == 0x26 && b == 0x20 && c == 0 && (ip[3] & 255) == 0x4f
                && (ip[4] & 255) == 0x80 && ip[5] == 0);
    }

    // Preserve IPv6 family for IPv4-mapped values so the public check fails closed.
    private static InetAddress numeric(byte[] ip) throws UnknownHostException {
        return ip.length == 16 ? Inet6Address.getByAddress(null, ip, -1)
                : InetAddress.getByAddress(ip);
    }

    static final class Result {
        final List<Endpoint> candidates;
        final int entriesRead, nonPublicOrZeroPort, duplicates;

        private Result(Set<Endpoint> endpoints, int entries, int rejected) {
            candidates = Collections.unmodifiableList(new ArrayList<>(endpoints));
            entriesRead = entries;
            nonPublicOrZeroPort = rejected;
            duplicates = entries - rejected - candidates.size();
        }
    }

    static final class Endpoint {
        private final byte[] ip;
        final int port;

        private Endpoint(byte[] ownedAddress, int port) {
            ip = ownedAddress;
            this.port = port;
        }

        boolean isIpv6() { return ip.length == 16; }
        byte[] numericBytes() { return ip.clone(); }

        String displayLabel() {
            try {
                String host = numeric(ip).getHostAddress();
                return isIpv6() ? "[" + host + "]:" + port : host + ":" + port;
            } catch (UnknownHostException invalid) {
                throw new IllegalStateException("Validated numeric address was not representable.");
            }
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Endpoint)) return false;
            Endpoint endpoint = (Endpoint) other;
            return port == endpoint.port && Arrays.equals(ip, endpoint.ip);
        }

        @Override public int hashCode() { return 31 * Arrays.hashCode(ip) + port; }
    }

    private static final class Slice {
        final int start, length;
        Slice(int start, int length) { this.start = start; this.length = length; }
    }

    private static final class Reader {
        final byte[] data;
        int pos;
        private int values;

        Reader(byte[] data) { this.data = data; }

        int peek() throws IOException {
            if (pos >= data.length) throw reject("Truncated tracker fixture.");
            return data[pos] & 255;
        }

        boolean consume(char expected) throws IOException {
            if (peek() != expected) return false;
            pos++;
            return true;
        }

        void expect(char expected) throws IOException {
            if (!consume(expected)) throw reject("Malformed tracker fixture bencode.");
        }

        void count() throws IOException {
            if (++values > MAX_VALUES) throw reject("Too many tracker fixture fields.");
        }

        Slice readKey(Slice previous) throws IOException {
            Slice key = string(MAX_KEY_BYTES);
            if (previous != null && compare(previous, key) >= 0)
                throw reject("Duplicate or unsorted tracker keys.");
            return key;
        }

        Slice compact(int width) throws IOException {
            Slice value = string(MAX_PEERS_PER_FAMILY * width);
            if (value.length % width != 0) throw reject("Incomplete compact tracker entry.");
            return value;
        }

        Slice string(int maxLength) throws IOException {
            count();
            if (!digit(peek())) throw reject("Expected a tracker fixture byte string.");
            if (consume('0')) {
                expect(':');
                return new Slice(pos, 0);
            }
            int ch, size = 0;
            while (digit(ch = peek())) {
                size = size * 10 + ch - '0';
                if (size > maxLength) throw reject("Tracker fixture byte string is oversized.");
                pos++;
            }
            expect(':');
            if (size > data.length - pos) throw reject("Truncated tracker fixture string.");
            Slice slice = new Slice(pos, size);
            pos += size;
            return slice;
        }

        long integer() throws IOException {
            count();
            expect('i');
            int start = pos;
            boolean negative = consume('-');
            if (!digit(peek())) throw reject("Malformed tracker fixture integer.");
            if (consume('0')) {
                if (negative) throw reject("Invalid tracker fixture integer.");
                expect('e'); // Also rejects leading zeroes.
                return 0;
            }
            int digits = 0;
            while (digit(peek())) {
                if (++digits > 19) throw reject("Tracker fixture integer is oversized.");
                pos++;
            }
            int length = pos - start;
            expect('e');
            try {
                return Long.parseLong(new String(data, start, length, StandardCharsets.US_ASCII));
            } catch (NumberFormatException invalid) {
                throw reject("Tracker fixture integer outside supported range.");
            }
        }

        void skip(int depth) throws IOException {
            if (depth > MAX_DEPTH) throw reject("Tracker fixture nesting is too deep.");
            switch (peek()) {
                case 'd':
                    count();
                    expect('d');
                    Slice previous = null;
                    while (!consume('e')) {
                        previous = readKey(previous);
                        skip(depth + 1);
                    }
                    break;
                case 'l':
                    count();
                    expect('l');
                    while (!consume('e')) skip(depth + 1);
                    break;
                case 'i':
                    integer();
                    break;
                default:
                    string(MAX_BODY_BYTES);
            }
        }

        boolean matches(Slice key, String ascii) {
            if (key.length != ascii.length()) return false;
            for (int i = 0; i < key.length; i++)
                if ((data[key.start + i] & 255) != ascii.charAt(i)) return false;
            return true;
        }

        int compare(Slice a, Slice b) {
            for (int i = 0; i < Math.min(a.length, b.length); i++) {
                int difference = (data[a.start + i] & 255) - (data[b.start + i] & 255);
                if (difference != 0) return difference;
            }
            return a.length - b.length;
        }

        private static boolean digit(int ch) { return ch >= '0' && ch <= '9'; }
    }

    private static IOException reject(String message) { return new IOException(message); }
}
