package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Small synthetic boxes and one bounded sparse payload. No fixture tries to decode or play. */
public final class BrowserDashFragmentTest {
    private static int checks;
    private static final long ID = 7, SCALE = 90_000;
    private static final int MIB = 1024 * 1024;

    public static void main(String[] ignored) throws Exception {
        byte[] visual = visual("avc1", box("avcC", bytes(1, 100, 0, 31, 255, 225,
                0, 2, 103, 0, 1, 0, 2, 104, 0, 253, 248, 248, 0)));
        byte[] sound = audio("mp4a", esds(bytes(0x12, 0x10, 0x56, 0xe5, 0)), new byte[0]);
        byte[] initBytes = init(visual, ID, SCALE, 1200, 3, "vide", "", new byte[0], new byte[0]);
        BrowserDashFragment.Init video = readInit(initBytes, BrowserDashFragment.Kind.VIDEO);
        check(video.trackId == ID && video.timescale == SCALE && video.kind == BrowserDashFragment.Kind.VIDEO);
        check(video.defaultDuration == 1200 && video.defaultSize == 3);
        BrowserDashFragment.Init aac = readInit(init(sound, 2, 44100, 1024, 2, "soun", "",
                new byte[0], new byte[0]), BrowserDashFragment.Kind.AUDIO);
        check(aac.trackId == 2 && aac.timescale == 44100 && aac.kind == BrowserDashFragment.Kind.AUDIO);

        byte[] base = fragment(ID, 0, 4, 2, 0, 0, 0, 0, 0, new byte[0], blanks(6));
        BrowserDashFragment.Fragment f = readFragment(base, video);
        check(f.sequence == 4 && f.samples == 2);
        check(f.decodeStart == 0 && f.decodeEnd == 2400 && f.presentationStart == 0 && f.presentationEnd == 2400);
        check(f.moofStart == 0 && f.mdatStart == f.moofEnd && f.payloadStart == f.moofEnd + 8);
        check(f.end == base.length);

        byte[] reordered = fragment(ID, 6000, 5, 2, 1500, 3, 0xf00, 1, 0,
                words(900, 3, 0, 300, 1500, 6, 0, -200), blanks(9));
        BrowserDashFragment.Fragment rf = readFragment(reordered, video);
        check(rf.decodeStart == 6000 && rf.decodeEnd == 8400);
        check(rf.presentationStart == 6300 && rf.presentationEnd == 8200);
        check(rf.samples == 2 && rf.sequence == 5);
        byte[] styp = box("styp", combine(ascii("msdh"), words(0), ascii("msix")));
        byte[] indexed = combine(styp, index(ID, SCALE, 0, base.length, 2400), base);
        check(readFragment(indexed, video).moofStart == (styp.length + 44));
        check(readFragment(indexed, video).end == indexed.length);

        byte[] extended = extendedMdat(base, ID);
        BrowserDashFragment.Fragment ef = readFragment(extended, video);
        check(ef.payloadStart == ef.moofEnd + 16 && ef.end == extended.length);
        check(readFragment(fragment(2, 0, 1, 2, 0, 0, 0, 0, 0, new byte[0], blanks(4)), aac).decodeEnd == 2048);
        verifySparsePayload(video);

        expectInitReject(initBytes, BrowserDashFragment.Kind.AUDIO, BrowserDashFragment.Why.TRACK);
        expectInitReject(init(visual("encv", box("avcC", blanks(6))), ID, SCALE, 0, 0, "vide",
                "", new byte[0], new byte[0]), BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.PROTECTED);
        expectInitReject(init(audio("enca", esds(bytes(0x12, 0x10)), new byte[0]), 1, 44100, 0, 0, "soun",
                "", new byte[0], new byte[0]), BrowserDashFragment.Kind.AUDIO, BrowserDashFragment.Why.PROTECTED);
        expectInitReject(init(visual("avc1", box("sinf", blanks(8))), ID, SCALE, 0, 0, "vide",
                "", new byte[0], new byte[0]), BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.PROTECTED);
        expectInitReject(init(visual, ID, SCALE, 0, 0, "vide", "", box("pssh", blanks(8)), new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.PROTECTED);
        expectInitReject(init(visual, ID, SCALE, 0, 0, "vide", "", box("edts", blanks(8)), new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.UNSUPPORTED);
        expectInitReject(init(visual, ID, SCALE, 0, 0, "vide", "external", new byte[0], new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.UNSUPPORTED);
        expectInitReject(init(visual, 0, SCALE, 0, 0, "vide", "", new byte[0], new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.FORMAT);
        expectInitReject(init(visual, ID, 1_000_001, 0, 0, "vide", "", new byte[0], new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.LIMIT);
        expectInitReject(init(visual, ID, SCALE, 0, 16 * MIB + 1, "vide", "", new byte[0], new byte[0]),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.LIMIT);
        expectInitReject(init(visual, ID, SCALE, 0, 0, "vide", "", new byte[0], box("sbgp", blanks(8))),
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.UNSUPPORTED);
        expectInitReject(init(audio("mp4a", esds(bytes(0x2a, 0x10)), new byte[0]), 2, 44100, 0, 0, "soun",
                "", new byte[0], new byte[0]), BrowserDashFragment.Kind.AUDIO, BrowserDashFragment.Why.UNSUPPORTED);
        expectInitReject(init(audio("mp4a", esds(bytes(0x12, 0x10, 0x56, 0xe5, 0x80)), new byte[0]),
                2, 44100, 0, 0, "soun", "", new byte[0], new byte[0]),
                BrowserDashFragment.Kind.AUDIO, BrowserDashFragment.Why.UNSUPPORTED);
        expectInitReject(combine(initBytes, box("mdat", blanks(3))), BrowserDashFragment.Kind.VIDEO,
                BrowserDashFragment.Why.FORMAT);
        expectInitReject(Arrays.copyOf(initBytes, initBytes.length - 1), BrowserDashFragment.Kind.VIDEO,
                BrowserDashFragment.Why.FORMAT);
        expectInitReject(new byte[(int) BrowserDashFragment.MAX_INIT_BYTES + 1],
                BrowserDashFragment.Kind.VIDEO, BrowserDashFragment.Why.LIMIT);

        bad(fragment(8, 0, 1, 2, 0, 0, 0, 0, 0, new byte[0], blanks(6)), video,
                BrowserDashFragment.Why.TRACK);
        bad(fragment(ID, 0, 1, 2, 0, 0, 0, 0, 1, new byte[0], blanks(6)), video,
                BrowserDashFragment.Why.RANGE);
        bad(fragment(ID, 0, 1, 2, 0, 0, 0, 0, 0, new byte[0], blanks(5)), video,
                BrowserDashFragment.Why.RANGE);
        bad(fragment(ID, 0, 1, 2, 0, 0, 0, 0, 0, new byte[0], blanks(7)), video,
                BrowserDashFragment.Why.RANGE);
        bad(fragment(ID, 0, 1, 0, 0, 0, 0, 0, 0, new byte[0], blanks(1)), video,
                BrowserDashFragment.Why.FORMAT);
        bad(fragment(ID, 0, 1, 32769, 0, 0, 0, 0, 0, new byte[0], blanks(1)), video,
                BrowserDashFragment.Why.LIMIT);
        bad(fragment(ID, 0, 1, 1, 0, 0, 0x200, 0, 0, words(16 * MIB + 1), blanks(1)), video,
                BrowserDashFragment.Why.LIMIT);
        bad(fragment(ID, 0, 1, 1, 0, 0, 0x800, 1, 0, words(-1), blanks(3)), video,
                BrowserDashFragment.Why.RANGE);
        bad(fragment(ID, 0, 1, 1, 0, 0, 0, 0, 0, words(1), blanks(3)), video,
                BrowserDashFragment.Why.FORMAT);
        bad(fragment(ID, Long.MAX_VALUE, 1, 1, 0, 0, 0, 0, 0, new byte[0], blanks(3)), video,
                BrowserDashFragment.Why.LIMIT);
        bad(fragment(ID, -1, 1, 1, 0, 0, 0, 0, 0, new byte[0], blanks(3)), video,
                BrowserDashFragment.Why.LIMIT);
        bad(fragment(ID, 0, 0, 2, 0, 0, 0, 0, 0, new byte[0], blanks(6)), video,
                BrowserDashFragment.Why.FORMAT);
        for (String rejected : new String[] {"senc", "saio", "saiz", "tenc", "pssh"}) {
            int size = (int) f.moofEnd;
            byte[] encrypted = insertTraf(base, size, box(rejected, blanks(4)));
            bad(encrypted, video, BrowserDashFragment.Why.PROTECTED);
        }
        bad(insertTraf(base, (int) f.moofEnd, box("uuid", blanks(16))), video,
                BrowserDashFragment.Why.UNSUPPORTED);
        bad(insertTraf(base, (int) f.moofEnd, box("sgpd", blanks(16))), video,
                BrowserDashFragment.Why.UNSUPPORTED);
        bad(combine(index(ID, SCALE + 1, 0, base.length, 2400), base), video,
                BrowserDashFragment.Why.TRACK);
        bad(combine(index(ID, SCALE, 0, base.length - 1, 2400), base), video,
                BrowserDashFragment.Why.RANGE);
        bad(combine(index(ID, SCALE, 1, base.length, 2400), base), video,
                BrowserDashFragment.Why.UNSUPPORTED);
        bad(combine(index(ID, SCALE, 0, base.length | 0x80000000L, 2400), base), video,
                BrowserDashFragment.Why.UNSUPPORTED);
        bad(combine(box("styp", combine(ascii("msdh"), words(0), ascii("cenc"))), base), video,
                BrowserDashFragment.Why.PROTECTED);
        bad(combine(base, base), video, BrowserDashFragment.Why.FORMAT);
        bad(Arrays.copyOf(base, base.length - 1), video, BrowserDashFragment.Why.FORMAT);
        byte[] zeroLength = base.clone();
        System.arraycopy(words(0), 0, zeroLength, 0, 4);
        bad(zeroLength, video, BrowserDashFragment.Why.FORMAT);
        byte[] negativeExtended = combine(Arrays.copyOf(extended, (int) ef.mdatStart),
                words(1), ascii("mdat"), longs(-1), blanks(6));
        bad(negativeExtended, video, BrowserDashFragment.Why.LIMIT);

        System.out.println("PASS " + checks + " bounded DASH fMP4 initialization and fragment checks");
    }

    /** Clear synthetic sample entries for private whole-track stage regression coverage. */
    static byte[] stageInit(long id, long scale) {
        byte[] video = visual("avc1", box("avcC", bytes(1, 66, 0, 31, 255, 225, 0, 2, 103, 0, 1, 0, 2, 104, 0)));
        return init(video, id, scale, 0, 0, "vide", "", new byte[0], new byte[0]);
    }

    static byte[] stagePiece(long id, long scale, long start, int sequence, int duration, int offset, boolean indexed) {
        byte[] media = fragment(id, start, sequence, 1, duration, 3, offset != 0 ? 0x800 : 0, 1, 0,
                offset != 0 ? words(offset) : new byte[0], bytes(3, 2, 1));
        if (!indexed) return media;
        byte[] styp = box("styp", combine(ascii("msdh"), words(0), ascii("msix")));
        return combine(styp, index(id, scale, 0, media.length, duration), media);
    }

    private static byte[] extendedMdat(byte[] normal, long id) {
        byte[] bumped = fragment(id, 0, 1, 2, 0, 0, 0, 0, 8, new byte[0], blanks(6));
        int moof = ((bumped[2] & 255) << 8) | bumped[3] & 255;
        return combine(Arrays.copyOf(bumped, moof), words(1), ascii("mdat"),
                longs(22), Arrays.copyOfRange(normal, normal.length - 6, normal.length));
    }

    private static void verifySparsePayload(BrowserDashFragment.Init track) throws Exception {
        int count = 4, size = 12 * MIB, total = count * size;
        byte[] early = fragment(track.trackId, 0, 1, count, 0, size, 0, 0, 0, new byte[0], new byte[0]);
        File temp = File.createTempFile("anything-dash-sparse-", ".m4s");
        try {
            try (RandomAccessFile out = new RandomAccessFile(temp, "rw")) {
                out.write(early, 0, early.length - 8);
                out.writeInt(total + 8);
                out.writeBytes("mdat");
                out.setLength(early.length + total);
            }
            BrowserDashFragment.Fragment parsed = BrowserDashFragment.readFragment(temp, track);
            check(parsed.end - parsed.payloadStart == total && parsed.samples == count);
        } finally { Files.delete(temp.toPath()); }
    }

    private static byte[] init(byte[] entry, long id, long scale, long duration, long size, String handler,
            String reference, byte[] extraTrack, byte[] extraTable) {
        byte[] ftyp = box("ftyp", combine(ascii("iso6"), words(0), ascii("dash")));
        byte[] mvhd = box("mvhd", combine(words(0, 0, 0, 1000), blanks(84)));
        byte[] tkhd = box("tkhd", combine(words(3, 0, 0, id, 0), blanks(64)));
        byte[] mdhd = box("mdhd", combine(words(0, 0, 0, scale), blanks(8)));
        byte[] hdlr = box("hdlr", combine(words(0, 0), ascii(handler), blanks(12)));
        byte[] self = box("url ", reference.isEmpty() ? words(1) : combine(words(0), ascii(reference)));
        byte[] dinf = box("dinf", box("dref", combine(words(0, 1), self)));
        byte[] stsd = box("stsd", combine(words(0, 1), entry));
        byte[] stbl = box("stbl", combine(stsd, box("stts", words(0, 0)), box("stsc", words(0, 0)),
                box("stsz", words(0, 0, 0)), box("stco", words(0, 0)), extraTable));
        byte[] properties = "vide".equals(handler) ? box("vmhd", words(1, 0, 0)) : box("smhd", words(0, 0));
        byte[] minf = box("minf", combine(properties, dinf, stbl));
        byte[] trak = box("trak", combine(tkhd, box("mdia", combine(mdhd, hdlr, minf)), extraTrack));
        byte[] mvex = box("mvex", box("trex", words(0, id, 1, duration, size, 0)));
        return combine(ftyp, box("moov", combine(mvhd, trak, mvex)));
    }

    private static byte[] visual(String name, byte[] children) {
        return box(name, combine(blanks(6), shorts(1), blanks(16), shorts(640, 360), blanks(50), children));
    }

    private static byte[] audio(String name, byte[] esds, byte[] children) {
        return box(name, combine(blanks(6), shorts(1), blanks(8), shorts(2, 16), words(0, 44100L << 16),
                esds, children));
    }

    private static byte[] descriptor(int tag, byte[] payload) {
        return combine(bytes(tag, 0x80, 0x80, 0x80, payload.length), payload);
    }

    private static byte[] esds(byte[] config) {
        byte[] dc = descriptor(4, combine(bytes(0x40, 0x15), blanks(11), descriptor(5, config)));
        return box("esds", combine(words(0), descriptor(3, combine(shorts(1), bytes(0), dc, descriptor(6, bytes(2))))));
    }

    private static byte[] fragment(long id, long start, int sequence, int count, long defaultDuration,
            long defaultSize, int flags, int version, int offsetDelta, byte[] entries, byte[] data) {
        int f = 0x020000;
        if (defaultDuration != 0) f |= 8;
        if (defaultSize != 0) f |= 16;
        byte[] defaults = combine(words(f, id), defaultDuration != 0 ? words(defaultDuration) : new byte[0],
                defaultSize != 0 ? words(defaultSize) : new byte[0]);
        byte[] mfhd = box("mfhd", words(0, sequence)), tfhd = box("tfhd", defaults);
        byte[] tfdt = box("tfdt", combine(words(1 << 24), longs(start)));
        int runFlags = (version << 24) | flags | 1;
        byte[] placeholder = box("trun", combine(words(runFlags, count, 0), entries));
        int target = 8 + mfhd.length + 8 + tfhd.length + tfdt.length + placeholder.length + 8 + offsetDelta;
        byte[] trun = box("trun", combine(words(runFlags, count, target), entries));
        return combine(box("moof", combine(mfhd, box("traf", combine(tfhd, tfdt, trun)))), box("mdat", data));
    }

    private static byte[] insertTraf(byte[] original, int moofSize, byte[] extra) {
        byte[] patched = combine(Arrays.copyOf(original, moofSize), extra,
                Arrays.copyOfRange(original, moofSize, original.length));
        System.arraycopy(words(moofSize + extra.length), 0, patched, 0, 4);
        // moof header (8) then mfhd (16); traf starts at 24.
        System.arraycopy(words(moofSize - 24 + extra.length), 0, patched, 24, 4);
        return patched;
    }

    private static byte[] index(long id, long scale, int offset, long length, int duration) {
        return box("sidx", combine(words(0, id, scale, 0, offset), shorts(0, 1), words(length, duration, 0)));
    }

    private static byte[] box(String type, byte[] body) {
        return combine(words(body.length + 8), ascii(type), body);
    }

    private static byte[] ascii(String text) { return text.getBytes(StandardCharsets.US_ASCII); }
    private static byte[] blanks(int size) { return new byte[size]; }
    private static byte[] bytes(int... values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) result[i] = (byte) values[i];
        return result;
    }
    private static byte[] shorts(int... vals) {
        return output(out -> { for (int val : vals) out.writeShort(val); });
    }
    private static byte[] words(long... vals) {
        return output(out -> { for (long val : vals) out.writeInt((int) val); });
    }
    private static byte[] longs(long... vals) {
        return output(out -> { for (long val : vals) out.writeLong(val); });
    }
    private static byte[] combine(byte[]... arrays) {
        return output(out -> { for (byte[] bytes : arrays) out.write(bytes); });
    }
    private interface Writer { void run(DataOutputStream stream) throws IOException; }
    private static byte[] output(Writer writer) {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buf)) { writer.run(out); }
        catch (IOException impossible) { throw new AssertionError(impossible); }
        return buf.toByteArray();
    }

    private static BrowserDashFragment.Init readInit(byte[] bytes, BrowserDashFragment.Kind type)
            throws IOException {
        File tmp = File.createTempFile("anything-dash-init-", ".mp4");
        try {
            Files.write(tmp.toPath(), bytes);
            return BrowserDashFragment.readInit(tmp, type);
        } finally { Files.delete(tmp.toPath()); }
    }

    private static BrowserDashFragment.Fragment readFragment(byte[] bytes, BrowserDashFragment.Init init)
            throws IOException {
        File tmp = File.createTempFile("anything-dash-frag-", ".m4s");
        try {
            Files.write(tmp.toPath(), bytes);
            return BrowserDashFragment.readFragment(tmp, init);
        } finally { Files.delete(tmp.toPath()); }
    }

    private static void expectInitReject(byte[] data, BrowserDashFragment.Kind type, BrowserDashFragment.Why why)
            throws IOException {
        try { readInit(data, type); }
        catch (BrowserDashFragment.Rejected rejected) {
            if (why != rejected.reason) throw new AssertionError("Expected " + why + " got " + rejected.reason, rejected);
            check(true);
            return;
        }
        throw new AssertionError("Expected init rejection " + why);
    }

    private static void bad(byte[] data, BrowserDashFragment.Init init, BrowserDashFragment.Why why) throws IOException {
        try { readFragment(data, init); }
        catch (BrowserDashFragment.Rejected rejected) {
            if (why != rejected.reason) throw new AssertionError("Expected " + why + " got " + rejected.reason, rejected);
            check(true);
            return;
        }
        throw new AssertionError("Expected fragment rejection " + why);
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError("DASH fragment assertion " + (checks + 1));
        checks++;
    }
}
