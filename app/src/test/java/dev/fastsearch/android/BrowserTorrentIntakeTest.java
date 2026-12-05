package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

import static dev.fastsearch.android.BrowserTorrentIntake.Why;

/** Synthetic-only regression for metadata review, not BitTorrent network or Android behavior. */
public final class BrowserTorrentIntakeTest {
    private static final String ZERO = "0000000000000000000000000000000000000000";
    private static final String HASH = "magnet:?xt=urn:btih:" + ZERO;
    private static int checks;

    public static void main(String[] ignored) throws Exception {
        byte[] info = single("資料.txt", 3, 2, new byte[40]);
        byte[] input = meta(info);
        BrowserTorrentIntake.Torrent single = BrowserTorrentIntake.readTorrent(input);
        check(single.infoHashHex.equals(hash(info)));
        check(single.name.equals("資料.txt") && single.files.get(0).path.get(0).equals("資料.txt"));
        check(single.totalLength == 3 && single.pieceLength == 2 && single.pieceCount == 2);
        check(single.files.get(0).offset == 0 && single.files.get(0).length == 3);
        check(!single.privateTorrent);
        byte[] mutableHash = single.pieceHash(0);
        mutableHash[0] = 1;
        Arrays.fill(input, (byte) 5);
        check(single.pieceHash(0)[0] == 0);
        try {
            single.pieceHash(single.pieceCount);
            throw new AssertionError("Out-of-range piece hash");
        } catch (IndexOutOfBoundsException expected) {
            check(true);
        }
        try {
            single.files.get(0).path.set(0, "different");
            throw new AssertionError("Path is mutable");
        } catch (UnsupportedOperationException expected) {
            check(true);
        }

        BrowserTorrentIntake.Torrent multi = BrowserTorrentIntake.readTorrent(meta(multi(
                file(0, "one"), file(2, "folder", "two"), file(3, "folder", "three"))));
        check(multi.files.size() == 3 && multi.privateTorrent);
        check(multi.files.get(1).offset == 0 && multi.files.get(1).length == 2);
        check(multi.files.get(2).offset == 2 && multi.files.get(2).length == 3);
        check(multi.files.get(1).path.equals(Arrays.asList("root", "folder", "two")));
        check(multi.totalLength == 5 && multi.pieceCount == 1);
        Map<String, byte[]> outer = new TreeMap<>();
        outer.put("announce", string("not returned, not resolved"));
        outer.put("info", info);
        outer.put("nodes", list(string("private endpoint hint"), integer(4)));
        check(BrowserTorrentIntake.readTorrent(dict(outer)).infoHashHex.equals(hash(info)));

        BrowserTorrentIntake.Magnet magnet = BrowserTorrentIntake.readMagnet(
                "MAGNET:?xt=URN%3Abtih%3A" + hash(info).toUpperCase(java.util.Locale.ROOT)
                        + "&dn=A%2BB+file%E6%96%87&tr=https%3A%2F%2Fexample.invalid%2Fx&x.pe=ignored");
        check(magnet.infoHashHex.equals(hash(info)));
        check(magnet.displayName.equals("A+B+file文") && magnet.ignoredOptions);
        check(BrowserTorrentIntake.readMagnetMetadata(magnet, info).totalLength == 3);
        check(BrowserTorrentIntake.readMagnet(HASH).displayName == null);
        check(!BrowserTorrentIntake.readMagnet(HASH).ignoredOptions);
        check(BrowserTorrentIntake.readMagnet("magnet:?xt=urn:btih:" + repeat("a", 32))
                .infoHashHex.equals(ZERO));
        check(BrowserTorrentIntake.readMagnet("magnet:?xt=urn:btih:ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")
                .infoHashHex.equals("00443214c74254b635cf84653a56d7c675be77df"));
        reject(Why.HASH_MISMATCH, () -> BrowserTorrentIntake.readMagnetMetadata(magnet,
                single("other", 3, 2, new byte[40])));
        reject(Why.HASH_MISMATCH, () -> BrowserTorrentIntake.readMagnetMetadata(magnet, meta(info)));
        byte[] invalidRaw = ascii("d2:yei+00ee");
        BrowserTorrentIntake.Magnet hashOfInvalid = BrowserTorrentIntake.readMagnet(
                "magnet:?xt=urn:btih:" + hash(invalidRaw));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readMagnetMetadata(hashOfInvalid, invalidRaw));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readMagnetMetadata(null, info));

        for (String suffix : new String[]{"&dn=first&dn=second", "&dn=", "&dn=%FF",
                "&dn=%C0%80", "&dn=%E2%80%AE", "&dn=%0a", "&dn=%00", "&dn=%", "&dn=\ud800",
                "&dn=Name#fragment", "&xt=urn:btih:" + ZERO, "&tr", "&", "&=name"}) {
            reject(Why.FORMAT, () -> BrowserTorrentIntake.readMagnet(HASH + suffix));
        }
        for (String uri : new String[]{"", "magnet:?", "magnet://local?xt=urn:btih:" + ZERO,
                "https://example.invalid/?xt=urn:btih:" + ZERO, "magnet:?dn=title",
                "magnet:?xt=urn:btih:" + repeat("g", 40),
                "magnet:?xt=urn:btih:" + repeat("1", 32)}) {
            reject(Why.FORMAT, () -> BrowserTorrentIntake.readMagnet(uri));
        }
        reject(Why.UNSUPPORTED, () -> BrowserTorrentIntake.readMagnet("magnet:?xt=urn:btmh:1220" + ZERO));
        reject(Why.UNSUPPORTED, () -> BrowserTorrentIntake.readMagnet(HASH + "&xt=urn:btmh:1220" + ZERO));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readMagnet(HASH + "&dn=" + repeat("a", 256)));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readMagnet(HASH + repeat("&tr=x", 65)));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readMagnet(HASH + "&tr=" + repeat("a", 8192)));

        for (String bad : new String[]{"", ".", "..", "/root", "x/y", "x\\y", "d:stream", "a\nb",
                "a\u202eb", "a\u0000b", " .hidden", "file.", "file ", "AUX.txt", "con.foo", "LPT\u00b2",
                "file\u2028newline", "<file>", "file|", "cafe\u0301", "．．", "a／b", "ＮＵＬ.txt"}) {
            reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(single(bad, 2, 2, new byte[20]))));
            reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(5, bad)))));
        }
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(5)))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "a"), file(4, "a", "b")))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "a", "b"), file(4, "a")))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "ab"), file(4, "AB")))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "dir", "a"), file(4, "DIR", "b")))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "same"), file(4, "same")))));
        reject(Why.UNSAFE_PATH, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(1, "A"), file(4, "Ａ")))));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(5, repeat("a", 256))))));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(5,
                Collections.nCopies(24, "a").toArray(new String[0]))))));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(5,
                Collections.nCopies(5, repeat("x", 254)).toArray(new String[0]))))));
        byte[][] tooMany = new byte[BrowserTorrentIntake.MAX_FILES + 1][];
        for (int i = 0; i < tooMany.length; i++) tooMany[i] = file(1, "file" + i);
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(meta(multi(tooMany))));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(meta(multi(file(Long.MAX_VALUE, "max"), file(1, "next")))));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(multi())));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(single("f", -1, 3, new byte[20]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", 0, 3, new byte[0]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", 3, 0, new byte[20]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", 3, Long.MAX_VALUE, new byte[20]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", 3, 3, new byte[19]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", 3, 3, new byte[40]))));
        reject(Why.PIECES, () -> BrowserTorrentIntake.readTorrent(meta(single("f", Long.MAX_VALUE, 1, new byte[20]))));
        for (String bad : new String[]{"", "i0e", "d4:info0:e", "d4:infolee", "d4:infode",
                "d4:infodeex", "d4:infode4:infodee", "d4:infode1:adee", "d04:infodee",
                "d4:infodi0ee", "d4:infod1:xi-0eee", "d4:infod1:xi03eee", "d4:infod1:xi-01eee",
                "d4:infod1:xi+3eee", "d4:infod1:x5:ae", "d4:infod0:0:ee"}) {
            reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(ascii(bad)));
        }
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(ascii("d4:infod1:xi9223372036854775808eee")));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(ascii("d4:infod1:x999999999:aee")));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(ascii(repeat("l", 18) + repeat("e", 18))));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(ascii("l" + repeat("0:", 50001) + "e")));
        reject(Why.LIMIT, () -> BrowserTorrentIntake.readTorrent(new byte[BrowserTorrentIntake.MAX_METADATA_BYTES + 1]));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(null));

        Map<String, byte[]> advanced = singleFields("ok", 2, 2, new byte[20]);
        advanced.put("meta version", integer(2));
        reject(Why.UNSUPPORTED, () -> BrowserTorrentIntake.readTorrent(meta(dict(advanced))));
        advanced.remove("meta version");
        advanced.put("files", list(file(2, "two")));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(dict(advanced))));
        advanced.remove("files");
        advanced.put("private", integer(2));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(dict(advanced))));
        advanced.remove("private");
        advanced.put("name", bytes(new byte[]{(byte) 0xC0, (byte) 0x80}));
        reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(dict(advanced))));
        Map<String, byte[]> link = new TreeMap<>();
        link.put("attr", string("l"));
        link.put("length", integer(5));
        link.put("path", list(string("link")));
        reject(Why.UNSUPPORTED, () -> BrowserTorrentIntake.readTorrent(meta(multi(dict(link)))));

        for (int prefix = 1; prefix < info.length; prefix++) {
            byte[] part = Arrays.copyOf(info, prefix);
            reject(Why.FORMAT, () -> BrowserTorrentIntake.readTorrent(meta(part)));
        }
        piecePlanning();
        System.out.println("PASS " + checks + " offline BitTorrent v1 metadata and piece checks");
    }

    private static Map<String, byte[]> singleFields(String name, long length, long pieces, byte[] hashes) {
        Map<String, byte[]> map = new TreeMap<>();
        map.put("length", integer(length));
        map.put("name", string(name));
        map.put("piece length", integer(pieces));
        map.put("pieces", bytes(hashes));
        return map;
    }

    private static void piecePlanning() throws Exception {
        byte[] p0 = ascii("ABC"), p1 = ascii("DEF"), p2 = ascii("G");
        ByteArrayOutputStream hashes = new ByteArrayOutputStream();
        for (byte[] part : new byte[][]{p0, p1, p2})
            hashes.write(MessageDigest.getInstance("SHA-1").digest(part));
        Map<String, byte[]> map = new TreeMap<>();
        map.put("files", list(file(2, "unselected"), file(4, "selected"), file(1, "end")));
        map.put("name", string("fixture"));
        map.put("piece length", integer(3));
        map.put("pieces", bytes(hashes.toByteArray()));
        BrowserTorrentIntake.Torrent torrent = BrowserTorrentIntake.readTorrent(meta(dict(map)));
        BrowserTorrentPiecePlan plan = new BrowserTorrentPiecePlan(torrent, new int[]{1});
        java.util.BitSet available = new java.util.BitSet(), verified = new java.util.BitSet();
        available.set(1, 3);
        check(plan.requiredPieces().cardinality() == 2 && !plan.requiredPieces().get(2));
        check(plan.pieceSize(2) == 1 && plan.selectedSpans(2).isEmpty());
        check(plan.nextPiece(available, verified, true) == -1);
        check(plan.nextPiece(available, verified, false) == 1);
        available.set(0);
        check(plan.nextPiece(available, verified, true) == 0);
        verified.set(0);
        check(plan.nextPiece(available, verified, true) == 1);
        BrowserTorrentPiecePlan.VerifiedSpan first = plan.verify(0, p0).get(0);
        BrowserTorrentPiecePlan.VerifiedSpan second = plan.verify(1, p1).get(0);
        check(first.fileIndex == 1 && first.fileOffset == 0 && Arrays.equals(first.copyBytes(), ascii("C")));
        check(second.fileIndex == 1 && second.fileOffset == 1 && Arrays.equals(second.copyBytes(), p1));
        first.copyBytes()[0] = 0;
        p0[2] = 0;
        check(Arrays.equals(first.copyBytes(), ascii("C")));
        try {
            plan.verify(0, ascii("XBC"));
            throw new AssertionError("Skipped bytes must still be verified");
        } catch (IllegalArgumentException expected) { check(true); }
        try {
            plan.verify(2, p2);
            throw new AssertionError("Unselected pieces must not be accepted");
        } catch (IllegalArgumentException expected) { check(true); }
    }

    private static byte[] single(String name, long length, long pieceLength, byte[] hashes) {
        return dict(singleFields(name, length, pieceLength, hashes));
    }

    private static byte[] multi(byte[]... files) {
        Map<String, byte[]> map = new TreeMap<>();
        map.put("files", list(files));
        map.put("name", string("root"));
        map.put("piece length", integer(5));
        map.put("pieces", bytes(new byte[20]));
        map.put("private", integer(1));
        return dict(map);
    }

    private static byte[] file(long length, String... path) {
        Map<String, byte[]> map = new TreeMap<>();
        map.put("length", integer(length));
        byte[][] names = new byte[path.length][];
        for (int i = 0; i < path.length; i++) names[i] = string(path[i]);
        map.put("path", list(names));
        return dict(map);
    }

    private static byte[] meta(byte[] info) {
        return dict(Collections.singletonMap("info", info));
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] integer(long value) {
        return ascii("i" + value + "e");
    }

    private static byte[] string(String value) {
        return bytes(value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] bytes(byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        append(out, ascii(value.length + ":"));
        append(out, value);
        return out.toByteArray();
    }

    private static byte[] dict(Map<String, byte[]> contents) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('d');
        for (Map.Entry<String, byte[]> entry : contents.entrySet()) {
            append(out, string(entry.getKey()));
            append(out, entry.getValue());
        }
        out.write('e');
        return out.toByteArray();
    }

    private static byte[] list(byte[]... values) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('l');
        for (byte[] value : values) append(out, value);
        out.write('e');
        return out.toByteArray();
    }

    private static void append(ByteArrayOutputStream out, byte[] bytes) {
        out.write(bytes, 0, bytes.length);
    }

    private static String repeat(String value, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) out.append(value);
        return out.toString();
    }

    private static String hash(byte[] info) throws Exception {
        StringBuilder output = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-1").digest(info)) output.append(String.format("%02x", value & 255));
        return output.toString();
    }

    private interface Call {
        void run() throws Exception;
    }

    private static void reject(Why why, Call call) throws Exception {
        try {
            call.run();
            throw new AssertionError("Expected " + why + " for check " + (checks + 1));
        } catch (BrowserTorrentIntake.Rejected result) {
            if (why != result.reason) throw new AssertionError("Expected " + why + " not " + result.reason
                    + " for check " + (checks + 1), result);
            checks++;
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Failed check " + (checks + 1));
        checks++;
    }
}
