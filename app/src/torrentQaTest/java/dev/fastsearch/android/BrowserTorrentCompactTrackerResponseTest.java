package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Standalone host entry point for the optional decoder. Synthetic bytes only; no tracker, DNS,
 * socket, Android context, system properties, or device. Kept outside Gradle's default host tests
 * because the class under test exists only when torrent QA sources are opted in.
 */
public final class BrowserTorrentCompactTrackerResponseTest {
    private static final byte[] IPV4 = bytes(8, 8, 4, 4);
    private static final byte[] IPV6 = bytes(0x26, 0x06, 0x47, 0, 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 7);
    private static int checks;

    public static void main(String[] ignored) throws IOException {
        verifiesDecodingAndImmutability();
        verifiesAddressExclusions();
        verifiesSizeLimits();
        verifiesMalformedResponses();
        System.out.println("Compact tracker host fixture checks passed: " + checks);
    }

    private static void verifiesDecodingAndImmutability() throws IOException {
        byte[] body = fixture(concat(tuple(IPV4, 6881), tuple(IPV4, 6881), tuple(IPV4, 65535),
                tuple(IPV4, 0)), tuple(IPV6, 49152), null);
        BrowserTorrentCompactTrackerResponse.Result result = decode(body);
        require(result.entriesRead == 5 && result.duplicates == 1 && result.nonPublicOrZeroPort == 1,
                "duplicate and port-zero accounting");
        require(result.candidates.size() == 3, "only unique usable endpoints");
        BrowserTorrentCompactTrackerResponse.Endpoint ipv4 = result.candidates.get(0);
        require(!ipv4.isIpv6() && ipv4.port == 6881 && ipv4.displayLabel().equals("8.8.4.4:6881"),
                "IPv4 / network-order port");
        require(result.candidates.get(1).port == 65535, "unsigned maximum port");
        BrowserTorrentCompactTrackerResponse.Endpoint ipv6 = result.candidates.get(2);
        require(ipv6.isIpv6() && ipv6.port == 49152 && ipv6.displayLabel().endsWith("]:49152")
                && Arrays.equals(ipv6.numericBytes(), IPV6), "IPv6 family and bytes");

        body[0] = 'x';
        byte[] mutableCopy = ipv4.numericBytes();
        mutableCopy[0] = 0;
        require(Arrays.equals(ipv4.numericBytes(), IPV4), "original body and returned copy isolated");
        try {
            result.candidates.clear();
            throw new AssertionError("candidate list must be immutable");
        } catch (UnsupportedOperationException expected) {
            checks++;
        }

        result = decode(fixture(null, new byte[0], ascii("d1:ali1ee1:z3:xyze")));
        require(result.entriesRead == 0 && result.candidates.isEmpty(), "IPv6-only empty list");
        result = decode(fixture(tuple(IPV4, 1), null, null));
        require(result.candidates.size() == 1 && result.candidates.get(0).port == 1,
                "candidate data only; a nonzero port is not approval");
    }

    private static void verifiesAddressExclusions() throws IOException {
        byte[] forbidden4 = concat(
                tuple(bytes(0, 0, 0, 0), 1), tuple(bytes(10, 0, 0, 1), 1),
                tuple(bytes(100, 64, 0, 1), 1), tuple(bytes(127, 0, 0, 2), 1),
                tuple(bytes(169, 254, 169, 254), 1), tuple(bytes(172, 16, 0, 1), 1),
                tuple(bytes(192, 0, 0, 9), 1), tuple(bytes(192, 0, 2, 1), 1),
                tuple(bytes(192, 31, 196, 1), 1), tuple(bytes(192, 52, 193, 1), 1),
                tuple(bytes(192, 88, 99, 1), 1), tuple(bytes(192, 175, 48, 1), 1),
                tuple(bytes(192, 168, 1, 1), 1), tuple(bytes(198, 19, 0, 1), 1),
                tuple(bytes(198, 51, 100, 1), 1), tuple(bytes(203, 0, 113, 1), 1),
                tuple(bytes(224, 0, 0, 1), 1), tuple(bytes(240, 0, 0, 1), 1),
                tuple(bytes(255, 255, 255, 255), 1));
        byte[] mapped = ipv6(0, 0);
        mapped[10] = (byte) 255;
        mapped[11] = (byte) 255;
        System.arraycopy(IPV4, 0, mapped, 12, 4);
        byte[] forbidden6 = concat(
                tuple(new byte[16], 1), tuple(ipv6(0, 0), 1), tuple(mapped, 1),
                tuple(ipv6(0xfc, 0), 1), tuple(ipv6(0xfe, 0x80), 1),
                tuple(ipv6(0xff, 2), 1), tuple(ipv6(0x20, 1, 0, 0), 1),
                tuple(ipv6(0x20, 1, 0x0d, 0xb8), 1), tuple(ipv6(0x20, 2), 1),
                tuple(ipv6(0x26, 0x20, 0, 0x4f, 0x80, 0), 1),
                tuple(ipv6(0x3f, 0xff, 0), 1), tuple(ipv6(0, 0x64, 0xff, 0x9b), 1));
        BrowserTorrentCompactTrackerResponse.Result result = decode(fixture(forbidden4, forbidden6, null));
        require(result.candidates.isEmpty() && result.entriesRead == 31
                && result.nonPublicOrZeroPort == 31 && result.duplicates == 0,
                "special-use, IPv4-mapped and non-global endpoints are dropped");
    }

    private static void verifiesSizeLimits() throws IOException {
        int family = BrowserTorrentCompactTrackerResponse.MAX_PEERS_PER_FAMILY;
        int total = BrowserTorrentCompactTrackerResponse.MAX_PEERS_TOTAL;
        byte[] v4 = repeat(tuple(IPV4, 123), family);
        byte[] v6 = repeat(tuple(IPV6, 123), total - family);
        BrowserTorrentCompactTrackerResponse.Result result = decode(fixture(v4, v6, null));
        require(result.entriesRead == total && result.duplicates == total - 2,
                "raw total cap counts repeated entries before dedup");
        result = decode(fixture(null, repeat(tuple(IPV6, 123), family), null));
        require(result.entriesRead == family && result.duplicates == family - 1, "IPv6 family max");
        rejects(fixture(concat(v4, tuple(IPV4, 0)), null, null), "IPv4 family overflow");
        rejects(fixture(null, repeat(tuple(IPV6, 0), family + 1), null), "IPv6 family overflow");
        rejects(fixture(v4, concat(v6, tuple(IPV6, 0)), null), "total raw overflow");
        byte[] pad = new byte[BrowserTorrentCompactTrackerResponse.MAX_BODY_BYTES];
        int overhead = fixture(new byte[0], null, string(pad)).length - pad.length;
        byte[] max = fixture(new byte[0], null, string(Arrays.copyOf(pad, pad.length - overhead)));
        require(max.length == BrowserTorrentCompactTrackerResponse.MAX_BODY_BYTES
                && decode(max).candidates.isEmpty(), "exact body limit");
        rejects(concat(max, bytes(0)), "body limit plus one");
        rejects(fixture(new byte[0], null, concat(ascii("l"), repeat(ascii("i1e"), 256), ascii("e"))),
                "retained and skipped token counts are bounded");
        rejects(fixture(new byte[0], null, concat(repeat(ascii("l"), 9), repeat(ascii("e"), 9))),
                "extension nesting depth is bounded");
    }

    private static void verifiesMalformedResponses() {
        rejects(null, "null body");
        for (String bad : new String[] {
                "", "de", "le", "d8:intervali1ee", "d5:peers0:e", "d8:intervali0e5:peers0:e",
                "d8:intervali-1e5:peers0:e", "d8:intervali01e5:peers0:e",
                "d8:intervali9223372036854775808e5:peers0:e", "d5:peers0:8:intervali1ee",
                "d8:intervali1e8:intervali2e5:peers0:e", "d8:intervali1e5:peersleee",
                "d8:intervali1e5:peers00:e", "d8:intervali1e5:peers99999999999999999:e",
                "d8:intervali1e5:peers0:eagain", "d8:intervali1e5:peers0:",
                "d8:intervali1e5:peers6:abcde", "d14:failure reason4:priv8:intervali1e5:peers0:e",
                "d14:failure reason4:prive", "d8:intervali1e5:peers0:1:zd1:w0:1:w0:ee"
        }) rejects(ascii(bad), "malformed bencode");
        rejects(fixture(new byte[5], null, null), "IPv4 incomplete tuple");
        rejects(fixture(new byte[0], new byte[17], null), "IPv6 incomplete tuple after usable list");
        try {
            decode(ascii("d14:failure reason17:DO-NOT-ECHO-TEXTE8:intervali1e5:peers0:e"));
            throw new AssertionError("Failure response returned candidates");
        } catch (IOException expected) {
            require(!expected.getMessage().contains("DO-NOT-ECHO"), "failure text stays private");
        }
    }

    private static BrowserTorrentCompactTrackerResponse.Result decode(byte[] body) throws IOException {
        return BrowserTorrentCompactTrackerResponse.decodeReviewedFixture(body);
    }

    private static void rejects(byte[] body, String label) {
        try {
            decode(body);
            throw new AssertionError("Expected rejection: " + label);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }

    private static byte[] fixture(byte[] ipv4, byte[] ipv6, byte[] unknownValue) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        append(output, ascii("d8:intervali1800e"));
        if (ipv4 != null) append(output, concat(ascii("5:peers"), string(ipv4)));
        if (ipv6 != null) append(output, concat(ascii("6:peers6"), string(ipv6)));
        if (unknownValue != null) append(output, concat(ascii("1:z"), unknownValue));
        append(output, ascii("e"));
        return output.toByteArray();
    }

    private static byte[] string(byte[] raw) { return concat(ascii(raw.length + ":"), raw); }

    private static byte[] tuple(byte[] ip, int port) {
        return concat(ip, bytes(port >>> 8, port & 255));
    }

    private static byte[] ipv6(int... prefix) {
        byte[] data = Arrays.copyOf(bytes(prefix), 16);
        data[15] = 1;
        return data;
    }

    private static byte[] repeat(byte[] item, int count) {
        ByteArrayOutputStream output = new ByteArrayOutputStream(item.length * count);
        for (int i = 0; i < count; i++) append(output, item);
        return output.toByteArray();
    }

    private static byte[] concat(byte[]... values) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] value : values) append(output, value);
        return output.toByteArray();
    }

    private static void append(ByteArrayOutputStream output, byte[] bytes) {
        output.write(bytes, 0, bytes.length);
    }

    private static byte[] bytes(int... values) {
        byte[] data = new byte[values.length];
        for (int i = 0; i < values.length; i++) data[i] = (byte) values[i];
        return data;
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }

    private BrowserTorrentCompactTrackerResponseTest() {}
}
