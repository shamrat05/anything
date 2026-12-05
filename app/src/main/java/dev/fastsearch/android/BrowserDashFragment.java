package dev.fastsearch.android;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.HashMap;
import java.util.Map;

/**
 * Structure check for clear, single-track fragmented MP4 in app-owned staging.
 * No network, decryption, media writes, or reads of mdat payloads. This does not prove
 * samples decode, that all fragments were fetched, or that the presentation is complete.
 */
final class BrowserDashFragment {
    static final long MAX_INIT_BYTES = 2 * 1024 * 1024L;
    static final long MAX_FRAGMENT_BYTES = 512 * 1024 * 1024L;
    private static final long MAX_SAMPLE_BYTES = 16 * 1024 * 1024L;
    private static final int MAX_BOXES = 128, MAX_SAMPLES_PER_FRAGMENT = 32768;
    private static final long MAX_TIMESCALE = 1_000_000L;

    enum Kind { VIDEO, AUDIO }
    enum Why { FORMAT, UNSUPPORTED, PROTECTED, LIMIT, TRACK, RANGE }

    static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;
        final Why reason;
        private Rejected(Why reason) { super("Unsupported DASH media (" + reason.name() + ")."); this.reason = reason; }
    }

    static final class Init {
        final Kind kind;
        final long trackId, timescale, defaultDuration, defaultSize;

        private Init(Kind kind, long trackId, long timescale, long defaultDuration, long defaultSize) {
            this.kind = kind;
            this.trackId = trackId;
            this.timescale = timescale;
            this.defaultDuration = defaultDuration;
            this.defaultSize = defaultSize;
        }
    }

    static final class Fragment {
        final long sequence, decodeStart, decodeEnd, presentationStart, presentationEnd;
        final long moofStart, moofEnd, mdatStart, payloadStart, end;
        final int samples;

        private Fragment(long sequence, long decodeStart, long decodeEnd, long presentationStart,
                long presentationEnd, Box moof, Box mdat, int samples) {
            this.sequence = sequence;
            this.decodeStart = decodeStart;
            this.decodeEnd = decodeEnd;
            this.presentationStart = presentationStart;
            this.presentationEnd = presentationEnd;
            this.moofStart = moof.start;
            this.moofEnd = moof.end;
            this.mdatStart = mdat.start;
            this.payloadStart = mdat.payload;
            this.end = mdat.end;
            this.samples = samples;
        }
    }

    private BrowserDashFragment() {}

    static Init readInit(File file, Kind expected) throws IOException {
        if (file == null || expected == null) throw error(Why.FORMAT);
        try (Reader reader = new Reader(file, MAX_INIT_BYTES)) {
            Cursor entries = reader.whole();
            Box ftyp = entries.box(), moov = entries.box();
            requireType(ftyp, "ftyp");
            requireType(moov, "moov");
            entries.end();
            brand(ftyp.in(reader), false);
            Map<String, Box> movie = children(moov.in(reader), "mvhd trak mvex");
            movieHeader(required(movie, "mvhd").in(reader));
            Map<String, Box> track = children(required(movie, "trak").in(reader), "tkhd mdia");
            long id = trackHeader(required(track, "tkhd").in(reader));
            Map<String, Box> media = children(required(track, "mdia").in(reader), "mdhd hdlr minf");
            long scale = mediaHeader(required(media, "mdhd").in(reader));
            handler(required(media, "hdlr").in(reader), expected);
            Map<String, Box> info = children(required(media, "minf").in(reader), "vmhd smhd dinf stbl");
            String mediaTypeHeader = expected == Kind.VIDEO ? "vmhd" : "smhd";
            if (info.containsKey(expected == Kind.VIDEO ? "smhd" : "vmhd")) throw error(Why.TRACK);
            Cursor mediaProperties = required(info, mediaTypeHeader).in(reader);
            requireFull(mediaProperties, 0, expected == Kind.VIDEO ? 1 : 0);
            mediaProperties.skip(expected == Kind.VIDEO ? 8 : 4);
            mediaProperties.end();
            dataReference(required(info, "dinf").in(reader));
            sampleTable(required(info, "stbl").in(reader), expected);
            Map<String, Box> extension = children(required(movie, "mvex").in(reader), "mehd trex");
            Box mehd = extension.get("mehd");
            if (mehd != null) {
                Cursor duration = mehd.in(reader);
                int version = full(duration, 0);
                if (version == 0) duration.u32();
                else if (version == 1) duration.u64();
                else throw error(Why.UNSUPPORTED);
                duration.end();
            }
            Cursor defaults = required(extension, "trex").in(reader);
            requireFull(defaults, 0, 0);
            if (defaults.u32() != id) throw error(Why.TRACK);
            if (defaults.u32() != 1) throw error(Why.UNSUPPORTED);
            long defaultDuration = defaults.u32(), defaultSize = defaults.u32();
            defaults.u32();
            defaults.end();
            if (defaultSize > MAX_SAMPLE_BYTES) throw error(Why.LIMIT);
            reader.sameLength();
            return new Init(expected, id, scale, defaultDuration, defaultSize);
        }
    }

    static Fragment readFragment(File file, Init init) throws IOException {
        if (file == null || init == null) throw error(Why.FORMAT);
        try (Reader reader = new Reader(file, MAX_FRAGMENT_BYTES)) {
            Cursor top = reader.whole();
            Box next = top.box();
            if ("styp".equals(next.type)) {
                brand(next.in(reader), true);
                next = top.box();
            }
            Box sidx = null;
            if ("sidx".equals(next.type)) {
                sidx = next;
                next = top.box();
            }
            Box moof = next;
            requireType(moof, "moof");
            Box mdat = top.box();
            requireType(mdat, "mdat");
            top.end();
            Map<String, Box> header = children(moof.in(reader), "mfhd traf");
            Cursor mfhd = required(header, "mfhd").in(reader);
            requireFull(mfhd, 0, 0);
            long sequence = mfhd.u32();
            mfhd.end();
            if (sequence == 0) throw error(Why.FORMAT);

            Map<String, Box> track = children(required(header, "traf").in(reader), "tfhd tfdt trun");
            Cursor tfhd = required(track, "tfhd").in(reader);
            int full = tfhd.i32(), version = full >>> 24, flags = full & 0xffffff;
            // Require an explicit moof-relative base. No external base offset, hidden track
            // default, empty fragment, or unknown flag may silently alter sample addressing.
            if (version != 0 || (flags & ~0x02003a) != 0 || (flags & 0x020000) == 0)
                throw error(Why.UNSUPPORTED);
            if (tfhd.u32() != init.trackId) throw error(Why.TRACK);
            if ((flags & 2) != 0 && tfhd.u32() != 1) throw error(Why.UNSUPPORTED);
            long defaultDuration = (flags & 8) != 0 ? tfhd.u32() : init.defaultDuration;
            long defaultSize = (flags & 16) != 0 ? tfhd.u32() : init.defaultSize;
            if ((flags & 32) != 0) tfhd.u32();
            tfhd.end();
            if (defaultSize > MAX_SAMPLE_BYTES) throw error(Why.LIMIT);

            Cursor tfdt = required(track, "tfdt").in(reader);
            version = full(tfdt, 0);
            long decodeStart;
            if (version == 0) decodeStart = tfdt.u32();
            else if (version == 1) decodeStart = tfdt.u64();
            else throw error(Why.UNSUPPORTED);
            tfdt.end();

            Cursor trun = required(track, "trun").in(reader);
            full = trun.i32();
            version = full >>> 24;
            flags = full & 0xffffff;
            if (version > 1 || (flags & ~0x000f05) != 0 || (flags & 1) == 0
                    || (flags & 4) != 0 && (flags & 0x400) != 0) throw error(Why.UNSUPPORTED);
            long count = trun.u32();
            if (count == 0) throw error(Why.FORMAT);
            if (count > MAX_SAMPLES_PER_FRAGMENT) throw error(Why.LIMIT);
            int offset = trun.i32();
            if (offset <= 0 || add(moof.start, offset) != mdat.payload)
                throw error(Why.RANGE);
            if ((flags & 4) != 0) trun.u32();
            int stride = Integer.bitCount(flags & 0xf00) * 4;
            if (trun.left() != count * stride) throw error(Why.FORMAT);
            long decode = decodeStart, firstPresentation = Long.MAX_VALUE, lastPresentation = -1;
            long payloadBytes = 0, available = mdat.end - mdat.payload;
            long maxTime = 3 * 3600 * init.timescale;
            if (decode >= maxTime) throw error(Why.LIMIT);
            for (int i = 0; i < count; i++) {
                long duration = (flags & 0x100) != 0 ? trun.u32() : defaultDuration;
                long size = (flags & 0x200) != 0 ? trun.u32() : defaultSize;
                if ((flags & 0x400) != 0) trun.u32();
                long cto = (flags & 0x800) == 0 ? 0 : version == 0 ? trun.u32() : trun.i32();
                if (duration == 0 || size == 0) throw error(Why.FORMAT);
                if (size > MAX_SAMPLE_BYTES || duration > maxTime - decode) throw error(Why.LIMIT);
                if (size > available - payloadBytes) throw error(Why.RANGE);
                payloadBytes += size;
                long pts = decode + cto; // decode capped above; cto is at most 32 bits.
                if (pts < 0 || pts > maxTime - duration) throw error(Why.RANGE);
                firstPresentation = Math.min(firstPresentation, pts);
                lastPresentation = Math.max(lastPresentation, pts + duration);
                decode += duration;
            }
            trun.end();
            if (payloadBytes != available) throw error(Why.RANGE);
            if (sidx != null) index(sidx, moof, mdat, init, reader);
            reader.sameLength();
            return new Fragment(sequence, decodeStart, decode, firstPresentation, lastPresentation,
                    moof, mdat, (int) count);
        }
    }

    private static void index(Box sidx, Box moof, Box mdat, Init init, Reader reader) throws IOException {
        Cursor c = sidx.in(reader);
        int version = full(c, 0);
        if (version > 1) throw error(Why.UNSUPPORTED);
        if (c.u32() != init.trackId || c.u32() != init.timescale) throw error(Why.TRACK);
        long firstTime = version == 0 ? c.u32() : c.u64();
        long firstOffset = version == 0 ? c.u32() : c.u64();
        if (firstTime >= 3 * 3600 * init.timescale) throw error(Why.LIMIT);
        if (add(sidx.end, firstOffset) != moof.start || c.u16() != 0 || c.u16() != 1)
            throw error(Why.UNSUPPORTED);
        long reference = c.u32();
        if ((reference & 0x80000000L) != 0) throw error(Why.UNSUPPORTED);
        if (reference != mdat.end - moof.start) throw error(Why.RANGE);
        if (c.u32() == 0) throw error(Why.FORMAT);
        c.u32(); // SAP is informational; random access and decode must be checked by the consumer.
        c.end();
    }

    private static void brand(Cursor c, boolean segment) throws IOException {
        if (c.left() < 8 || c.left() > 128 || (c.left() & 3) != 0) throw error(Why.FORMAT);
        String major = c.fourcc();
        checkProtectedBrand(major);
        if (!allowed(major, segment ? "msdh msix cmfs cmfc iso5 iso6 dash" : "isom iso5 iso6 mp41 mp42 dash cmfc"))
            throw error(Why.UNSUPPORTED);
        c.u32();
        while (c.left() > 0) checkProtectedBrand(c.fourcc());
    }

    private static void checkProtectedBrand(String brand) throws Rejected {
        if (allowed(brand, "cenc cens cbc1 cbcs piff")) throw error(Why.PROTECTED);
    }

    private static void movieHeader(Cursor c) throws IOException {
        int version = full(c, 0);
        if (version > 1) throw error(Why.UNSUPPORTED);
        c.skip(version == 0 ? 8 : 16);
        if (c.u32() == 0) throw error(Why.FORMAT);
        c.skip(version == 0 ? 84 : 88);
        c.end();
    }

    private static long trackHeader(Cursor c) throws IOException {
        int header = c.i32(), version = header >>> 24;
        if (version > 1 || (header & 0x00fffff0) != 0) throw error(Why.UNSUPPORTED);
        c.skip(version == 0 ? 8 : 16);
        long id = c.u32();
        if (id == 0 || id > Integer.MAX_VALUE || c.u32() != 0) throw error(Why.FORMAT);
        c.skip(version == 0 ? 64 : 68);
        c.end();
        return id;
    }

    private static long mediaHeader(Cursor c) throws IOException {
        int version = full(c, 0);
        if (version > 1) throw error(Why.UNSUPPORTED);
        c.skip(version == 0 ? 8 : 16);
        long scale = c.u32();
        if (scale == 0) throw error(Why.FORMAT);
        if (scale > MAX_TIMESCALE) throw error(Why.LIMIT);
        c.skip(version == 0 ? 8 : 12);
        c.end();
        return scale;
    }

    private static void handler(Cursor c, Kind expected) throws IOException {
        requireFull(c, 0, 0);
        if (c.u32() != 0) throw error(Why.FORMAT);
        String handler = c.fourcc();
        if (!(expected == Kind.VIDEO ? "vide" : "soun").equals(handler)) throw error(Why.TRACK);
        c.skip(12);
        if (c.left() > 256) throw error(Why.LIMIT);
    }

    private static void dataReference(Cursor c) throws IOException {
        Map<String, Box> info = children(c, "dref");
        Cursor ref = required(info, "dref").in(c.reader);
        requireFull(ref, 0, 0);
        if (ref.u32() != 1) throw error(Why.UNSUPPORTED);
        Box self = ref.box();
        requireType(self, "url ");
        Cursor url = self.in(c.reader);
        requireFull(url, 0, 1);
        url.end();
        ref.end();
    }

    private static void sampleTable(Cursor c, Kind kind) throws IOException {
        Map<String, Box> boxes = children(c, "stsd stts stsc stsz stco co64 ctts stss");
        emptyTable(required(boxes, "stts").in(c.reader), false);
        emptyTable(required(boxes, "stsc").in(c.reader), false);
        emptyTable(required(boxes, "stsz").in(c.reader), true);
        boolean stco = boxes.containsKey("stco"), co64 = boxes.containsKey("co64");
        if (stco == co64) throw error(Why.UNSUPPORTED);
        emptyTable(required(boxes, stco ? "stco" : "co64").in(c.reader), false);
        for (String optional : new String[] {"ctts", "stss"}) {
            Box table = boxes.get(optional);
            if (table != null) emptyTable(table.in(c.reader), false);
        }
        Cursor desc = required(boxes, "stsd").in(c.reader);
        requireFull(desc, 0, 0);
        if (desc.u32() != 1) throw error(Why.UNSUPPORTED);
        Box sample = desc.box();
        requireType(sample, kind == Kind.VIDEO ? "avc1" : "mp4a");
        desc.end();
        Cursor entry = sample.in(c.reader);
        for (int i = 0; i < 6; i++) if (entry.u8() != 0) throw error(Why.FORMAT);
        if (entry.u16() != 1) throw error(Why.UNSUPPORTED);
        if (kind == Kind.VIDEO) {
            entry.skip(16);
            int width = entry.u16(), height = entry.u16();
            if (width == 0 || height == 0) throw error(Why.FORMAT);
            if (width > 8192 || height > 8192) throw error(Why.LIMIT);
            entry.skip(50);
            Map<String, Box> codec = children(entry, "avcC pasp btrt colr");
            checkAvc(required(codec, "avcC").in(c.reader));
            optionalLength(codec, "pasp", 8);
            optionalLength(codec, "btrt", 12);
            if (codec.containsKey("colr")) {
                Cursor color = codec.get("colr").in(c.reader);
                String type = color.fourcc();
                if ("nclx".equals(type)) color.skip(7);
                else if ("nclc".equals(type)) color.skip(6);
                else throw error(Why.UNSUPPORTED);
                color.end();
            }
        } else {
            if (entry.u16() != 0) throw error(Why.UNSUPPORTED); // no QuickTime sound descriptions
            entry.skip(6);
            int channels = entry.u16();
            if (channels == 0 || channels > 8 || entry.u16() != 16) throw error(Why.UNSUPPORTED);
            entry.skip(4);
            long rate = entry.u32();
            if ((rate & 0xffff) != 0 || rate == 0) throw error(Why.UNSUPPORTED);
            Map<String, Box> codec = children(entry, "esds btrt");
            checkAac(required(codec, "esds").in(c.reader));
            optionalLength(codec, "btrt", 12);
        }
    }

    private static void optionalLength(Map<String, Box> boxes, String name, long length) throws Rejected {
        Box box = boxes.get(name);
        if (box != null && box.end - box.payload != length) throw error(Why.FORMAT);
    }

    private static void emptyTable(Cursor c, boolean sampleSize) throws IOException {
        requireFull(c, 0, 0);
        if (sampleSize && c.u32() != 0 || c.u32() != 0) throw error(Why.UNSUPPORTED);
        c.end();
    }

    private static void checkAvc(Cursor c) throws IOException {
        if (c.left() > 64 * 1024) throw error(Why.LIMIT);
        if (c.u8() != 1) throw error(Why.UNSUPPORTED);
        int profile = c.u8();
        if (profile != 66 && profile != 77 && profile != 100) throw error(Why.UNSUPPORTED);
        c.u8();
        if (c.u8() == 0) throw error(Why.FORMAT);
        if (c.u8() != 0xff) throw error(Why.UNSUPPORTED); // 4-byte sample NAL lengths only
        int sps = c.u8();
        if ((sps & 0xe0) != 0xe0) throw error(Why.FORMAT);
        nals(c, sps & 31, 7);
        nals(c, c.u8(), 8);
        if (profile == 100 && c.left() > 0) {
            if (c.u8() != 0xfd || c.u8() != 0xf8 || c.u8() != 0xf8 || c.u8() != 0)
                throw error(Why.UNSUPPORTED); // 4:2:0, 8-bit, no extension SPS
        }
        c.end();
    }

    private static void nals(Cursor c, int count, int tag) throws IOException {
        if (count < 1 || count > 16) throw error(Why.LIMIT);
        for (int i = 0; i < count; i++) {
            int n = c.u16();
            if (n < 2 || (c.u8() & 0x9f) != tag) throw error(Why.FORMAT);
            c.skip(n - 1);
        }
    }

    private static void checkAac(Cursor c) throws IOException {
        if (c.left() > 4096) throw error(Why.LIMIT);
        requireFull(c, 0, 0);
        Cursor es = c.descriptor(3);
        if (es.u16() == 0 || es.u8() != 0) throw error(Why.UNSUPPORTED);
        Cursor dec = es.descriptor(4);
        if (dec.u8() != 0x40 || dec.u8() != 0x15) throw error(Why.UNSUPPORTED);
        dec.skip(11);
        Cursor cfg = dec.descriptor(5);
        int high = cfg.u8(), low = cfg.u8();
        int rate = (high & 7) << 1 | low >>> 7, channels = low >>> 3 & 15;
        if (high >>> 3 != 2 || rate > 12 || channels < 1 || channels > 7 || (low & 7) != 0)
            throw error(Why.UNSUPPORTED);
        // Two-byte AAC-LC config or the explicit ISO sync extension declaring SBR absent.
        if (cfg.left() != 0 && (cfg.left() != 3 || cfg.u8() != 0x56
                || cfg.u8() != 0xe5 || cfg.u8() != 0x00)) throw error(Why.UNSUPPORTED);
        cfg.end();
        dec.end();
        Cursor sl = es.descriptor(6);
        if (sl.u8() != 2) throw error(Why.UNSUPPORTED);
        sl.end();
        es.end();
        c.end();
    }

    private static int full(Cursor c, int wantedFlags) throws IOException {
        int bits = c.i32();
        if ((bits & 0xffffff) != wantedFlags) throw error(Why.UNSUPPORTED);
        return bits >>> 24;
    }

    private static void requireFull(Cursor c, int version, int wantedFlags) throws IOException {
        if (full(c, wantedFlags) != version) throw error(Why.UNSUPPORTED);
    }

    private static Map<String, Box> children(Cursor cursor, String choices) throws IOException {
        Map<String, Box> found = new HashMap<>();
        while (cursor.left() > 0) {
            Box b = cursor.box();
            if (!allowed(b.type, choices) || found.put(b.type, b) != null) throw error(Why.UNSUPPORTED);
        }
        return found;
    }

    private static boolean allowed(String word, String choices) {
        return (" " + choices + " ").contains(" " + word + " ");
    }

    private static void requireType(Box box, String type) throws Rejected {
        if (!type.equals(box.type)) throw error(Why.UNSUPPORTED);
    }

    private static Box required(Map<String, Box> boxes, String type) throws Rejected {
        Box b = boxes.get(type);
        if (b == null) throw error(Why.FORMAT);
        return b;
    }

    private static Rejected error(Why reason) { return new Rejected(reason); }

    private static long add(long a, long b) throws Rejected {
        if (a < 0 || b < 0 || a > Long.MAX_VALUE - b) throw error(Why.RANGE);
        return a + b;
    }

    private static final class Box {
        final long start, payload, end;
        final String type;

        Box(long start, long payload, long end, String type) {
            this.start = start; this.payload = payload; this.end = end; this.type = type;
        }

        Cursor in(Reader reader) { return new Cursor(reader, payload, end); }
    }

    private static final class Reader implements AutoCloseable {
        final RandomAccessFile file;
        final long length;
        long at = 0;
        int boxes;

        Reader(File source, long cap) throws IOException {
            if (!source.isFile()) throw error(Why.FORMAT);
            file = new RandomAccessFile(source, "r");
            boolean opened = false;
            try {
                length = file.length();
                if (length < 8) throw error(Why.FORMAT);
                if (length > cap) throw error(Why.LIMIT);
                opened = true;
            } finally { if (!opened) file.close(); }
        }

        Cursor whole() { return new Cursor(this, 0, length); }
        void sameLength() throws IOException { if (file.length() != length) throw error(Why.FORMAT); }

        void access(long pos) throws IOException {
            if (at == pos) return;
            file.seek(pos);
            at = pos;
        }

        @Override public void close() throws IOException { file.close(); }
    }

    private static final class Cursor {
        final Reader reader;
        final long limit;
        long at;

        Cursor(Reader reader, long start, long limit) { this.reader = reader; at = start; this.limit = limit; }

        long left() { return limit - at; }
        void end() throws Rejected { if (left() != 0) throw error(Why.FORMAT); }

        void require(long n) throws Rejected { if (n < 0 || n > left()) throw error(Why.FORMAT); }
        void skip(long n) throws Rejected { require(n); at += n; }

        void start(int n) throws IOException { require(n); reader.access(at); }
        void moved(int n) { at += n; reader.at += n; }
        int u8() throws IOException { start(1); int v = reader.file.readUnsignedByte(); moved(1); return v; }
        int u16() throws IOException { start(2); int v = reader.file.readUnsignedShort(); moved(2); return v; }
        int i32() throws IOException { start(4); int v = reader.file.readInt(); moved(4); return v; }
        long u32() throws IOException { return i32() & 0xffffffffL; }
        long u64() throws IOException {
            start(8);
            long v = reader.file.readLong();
            moved(8);
            if (v < 0) throw error(Why.LIMIT);
            return v;
        }

        String fourcc() throws IOException {
            int packed = i32();
            char[] label = new char[4];
            for (int i = 0; i < 4; i++) {
                int n = packed >>> (24 - 8 * i) & 255;
                if (n < 32 || n > 126) throw error(Why.FORMAT);
                label[i] = (char) n;
            }
            return new String(label);
        }

        Box box() throws IOException {
            if (++reader.boxes > MAX_BOXES) throw error(Why.LIMIT);
            long start = at, size = u32();
            String type = fourcc();
            if (allowed(type, "encv enca enct encs encm drms drmi pssh sinf schm schi tenc senc saiz saio"))
                throw error(Why.PROTECTED);
            if (size == 1) size = u64();
            if (size == 0 || size < at - start || size > limit - start) throw error(Why.FORMAT);
            Box child = new Box(start, at, start + size, type);
            at = child.end;
            return child;
        }

        Cursor descriptor(int tag) throws IOException {
            if (u8() != tag) throw error(Why.UNSUPPORTED);
            int length = 0;
            for (int i = 0; i < 4; i++) {
                int part = u8();
                length = length << 7 | part & 127;
                if ((part & 128) == 0) {
                    long start = at;
                    skip(length);
                    return new Cursor(reader, start, at);
                }
            }
            throw error(Why.FORMAT);
        }
    }
}
