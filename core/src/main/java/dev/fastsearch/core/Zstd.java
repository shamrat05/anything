package dev.fastsearch.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/** Reads Zstandard data (RFC 8878) without native code. Dictionaries are not supported and checksums are not compared. */
public final class Zstd {
    private static final int MAGIC = 0xFD2FB528, MAX_BLOCK = 128 * 1024, MAX_WINDOW = 128 * 1024 * 1024;
    private static final int[] LL_BASE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
    private static final int[] LL_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    private static final int[] ML_BASE = new int[53], ML_BITS = new int[53];
    static {
        for (int i = 0; i < 32; i++) ML_BASE[i] = i + 3;
        int[] base = {35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539};
        int[] bits = {1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        System.arraycopy(base, 0, ML_BASE, 32, 21);
        System.arraycopy(bits, 0, ML_BITS, 32, 21);
    }
    private static final Table LL_DEFAULT = Table.of(new int[]{4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1}, 36, 6);
    private static final Table ML_DEFAULT = Table.of(new int[]{1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1}, 53, 6);
    private static final Table OF_DEFAULT = Table.of(new int[]{1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1}, 29, 5);

    private final InputStream in;
    private final OutputStream out;
    private final long limit;
    private long written;
    private byte[] window = new byte[0];
    private int at, reach;
    private final byte[] block = new byte[MAX_BLOCK + 8], literals = new byte[MAX_BLOCK + 8];
    private Huffman huffman;
    private Table ll, of, ml;
    private final int[] repeat = new int[3];

    private Zstd(InputStream in, OutputStream out, long limit) { this.in = in; this.out = out; this.limit = limit; }

    /** Writes everything in {@code in} to {@code out}, and stops with an error past {@code limit} bytes. */
    public static long decode(InputStream in, OutputStream out, long limit) throws IOException {
        Zstd reader = new Zstd(in, out, limit);
        try { reader.frames(); }
        catch (ArrayIndexOutOfBoundsException | NegativeArraySizeException broken) { throw bad(); }
        return reader.written;
    }
    public static boolean marked(byte[] start) {
        return start.length >= 4 && (start[0] & 255) == 0x28 && (start[1] & 255) == 0xB5 && (start[2] & 255) == 0x2F && (start[3] & 255) == 0xFD;
    }

    private void frames() throws IOException {
        boolean any = false;
        while (true) {
            int first = in.read();
            if (first < 0) { if (any) return; throw bad(); }
            int magic = first | need() << 8 | need() << 16 | need() << 24;
            if ((magic & 0xFFFFFFF0) == 0x184D2A50) {
                long skip = number(4);
                while (skip-- > 0) need();
                continue;
            }
            if (magic != MAGIC) throw bad();
            frame();
            any = true;
        }
    }
    private void frame() throws IOException {
        int head = need();
        boolean single = (head & 32) != 0, checksum = (head & 4) != 0;
        if ((head & 8) != 0) throw bad();
        long size = 0;
        if (!single) {
            int shape = need(), exponent = shape >> 3;
            if (exponent > 17) throw bad();
            long base = 1L << (10 + exponent);
            size = base + (base >> 3) * (shape & 7);
        }
        int[] dictionary = {0, 1, 2, 4};
        if (number(dictionary[head & 3]) != 0) throw bad();
        int flag = head >> 6;
        long content = flag == 0 ? single ? number(1) : -1 : flag == 1 ? number(2) + 256 : number(flag == 2 ? 4 : 8);
        if (single) size = content;
        if (size < 0 || size > MAX_WINDOW) throw bad();
        int keep = (int) Math.max(size, 1024);
        // The window slides: the last "keep" bytes always stay reachable.
        int room = keep + Math.max(keep, 4 * MAX_BLOCK);
        if (window.length < room) window = new byte[room];
        at = reach = 0;
        huffman = null; ll = of = ml = null;
        repeat[0] = 1; repeat[1] = 4; repeat[2] = 8;
        boolean last;
        do {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Canceled.");
            int header = (int) number(3), type = header >> 1 & 3, length = header >> 3;
            last = (header & 1) != 0;
            if (at + MAX_BLOCK > window.length) {
                System.arraycopy(window, at - keep, window, 0, keep);
                at = keep;
            }
            int from = at;
            if (type == 0) {
                if (length > MAX_BLOCK) throw bad();
                fill(window, at, length); at += length;
            } else if (type == 1) {
                if (length > MAX_BLOCK) throw bad();
                Arrays.fill(window, at, at + length, (byte) need()); at += length;
            } else if (type == 2) {
                if (length > MAX_BLOCK || length < 2) throw bad();
                fill(block, 0, length);
                compressed(length);
            } else throw bad();
            int made = at - from;
            reach = Math.min(keep, reach + made);
            written += made;
            if (made > MAX_BLOCK || written > limit) throw new IOException("The data is larger than allowed.");
            out.write(window, from, made);
        } while (!last);
        if (checksum) number(4);
    }

    private void compressed(int end) throws IOException {
        int p = 0, b0 = block[0] & 255, type = b0 & 3, format = b0 >> 2 & 3, count;
        if (type < 2) {
            if ((format & 1) == 0) { count = b0 >> 3; p = 1; }
            else if (format == 1) { count = (b0 | (block[1] & 255) << 8) >> 4; p = 2; }
            else { count = (b0 | (block[1] & 255) << 8 | (block[2] & 255) << 16) >> 4; p = 3; }
            if (count > MAX_BLOCK) throw bad();
            if (type == 0) { if (p + count > end) throw bad(); System.arraycopy(block, p, literals, 0, count); p += count; }
            else Arrays.fill(literals, 0, count, block[p++]);
        } else {
            int packed;
            long head = 0;
            int bytes = format < 2 ? 3 : format + 2, bits = format < 2 ? 10 : format == 2 ? 14 : 18;
            for (int i = 0; i < bytes; i++) head |= (block[i] & 255L) << 8 * i;
            count = (int) (head >> 4) & (1 << bits) - 1;
            packed = (int) (head >> 4 + bits) & (1 << bits) - 1;
            p = bytes;
            int stop = p + packed;
            if (stop > end || count > MAX_BLOCK) throw bad();
            if (type == 2) { int[] used = {p}; huffman = Huffman.read(block, used, stop); p = used[0]; }
            else if (huffman == null) throw bad();
            if (format == 0) huffman.decode(block, p, stop, literals, 0, count);
            else {
                int a = two(p), b = two(p + 2), c = two(p + 4), part = (count + 3) / 4;
                p += 6;
                if (p + a + b + c > stop || part * 3 > count) throw bad();
                huffman.decode(block, p, p + a, literals, 0, part);
                huffman.decode(block, p + a, p + a + b, literals, part, part);
                huffman.decode(block, p + a + b, p + a + b + c, literals, 2 * part, part);
                huffman.decode(block, p + a + b + c, stop, literals, 3 * part, count - 3 * part);
            }
            p = stop;
        }
        if (p >= end) throw bad();
        int sequences = block[p++] & 255;
        if (sequences >= 128) {
            if (sequences == 255) { sequences = two(p) + 0x7F00; p += 2; }
            else sequences = (sequences - 128 << 8) + (block[p++] & 255);
        }
        int used = 0;
        if (sequences > 0) {
            int modes = block[p++] & 255;
            if ((modes & 3) != 0) throw bad();
            int[] place = {p};
            ll = table(modes >> 6, ll, LL_DEFAULT, 9, 35, place, end);
            of = table(modes >> 4 & 3, of, OF_DEFAULT, 8, 31, place, end);
            ml = table(modes >> 2 & 3, ml, ML_DEFAULT, 9, 52, place, end);
            Bits bits = new Bits(block, place[0], end);
            int l = bits.read(ll.log), o = bits.read(of.log), m = bits.read(ml.log);
            for (int i = 0; i < sequences; i++) {
                int oc = of.symbol[o], lc = ll.symbol[l], mc = ml.symbol[m];
                if (oc > 30) throw bad();
                int distance = (1 << oc) + bits.read(oc);
                int match = ML_BASE[mc] + bits.read(ML_BITS[mc]);
                int plain = LL_BASE[lc] + bits.read(LL_BITS[lc]);
                if (oc > 1) { distance -= 3; repeat[2] = repeat[1]; repeat[1] = repeat[0]; repeat[0] = distance; }
                else {
                    int which = distance - 1 + (plain == 0 ? 1 : 0);
                    distance = which == 3 ? repeat[0] - 1 : repeat[which];
                    if (which > 0) { if (which > 1) repeat[2] = repeat[1]; repeat[1] = repeat[0]; repeat[0] = distance; }
                }
                if (i < sequences - 1) {
                    l = ll.base[l] + bits.read(ll.bits[l]);
                    m = ml.base[m] + bits.read(ml.bits[m]);
                    o = of.base[o] + bits.read(of.bits[o]);
                }
                if (used + plain > count || at + plain + match > window.length) throw bad();
                System.arraycopy(literals, used, window, at, plain);
                used += plain; at += plain;
                if (distance <= 0 || distance > at) throw bad();
                if (distance >= match) System.arraycopy(window, at - distance, window, at, match);
                else for (int j = 0; j < match; j++) window[at + j] = window[at + j - distance];
                at += match;
            }
            if (bits.left() != 0) throw bad();
        }
        System.arraycopy(literals, used, window, at, count - used);
        at += count - used;
    }
    private Table table(int mode, Table before, Table standard, int most, int symbols, int[] place, int end) throws IOException {
        if (mode == 0) return standard;
        if (mode == 1) { int symbol = block[place[0]++] & 255; if (symbol > symbols) throw bad(); return Table.one(symbol); }
        if (mode == 3) { if (before == null) throw bad(); return before; }
        return Table.read(block, place, end, most, symbols);
    }
    private int two(int p) { return block[p] & 255 | (block[p + 1] & 255) << 8; }
    private int need() throws IOException { int value = in.read(); if (value < 0) throw new EOFException("Incomplete compressed data."); return value; }
    private long number(int bytes) throws IOException { long value = 0; for (int i = 0; i < bytes; i++) value |= (long) need() << 8 * i; return value; }
    private void fill(byte[] target, int from, int length) throws IOException {
        while (length > 0) { int n = in.read(target, from, length); if (n < 0) throw new EOFException("Incomplete compressed data."); from += n; length -= n; }
    }
    private static IOException bad() { return new IOException("The compressed data is damaged."); }

    /** A bit stream that is written forwards and read from its end. */
    private static final class Bits {
        private final byte[] data;
        private final int from;
        private long at;
        Bits(byte[] data, int from, int end) throws IOException {
            if (end <= from || data[end - 1] == 0) throw bad();
            this.data = data; this.from = from;
            at = 8L * (end - from) - 1 - (Integer.numberOfLeadingZeros(data[end - 1] & 255) - 24);
        }
        long left() { return at; }
        /** Bits past the beginning read as zero, as the format says. */
        int read(int count) {
            at -= count;
            return count == 0 ? 0 : (int) (peek(at) & (1L << count) - 1);
        }
        long peek(long bit) {
            long value = 0;
            int first = (int) (bit >> 3), shift = (int) (bit & 7);
            for (int i = 0; i < 5; i++) {
                int place = first + i;
                if (place >= 0 && from + place < data.length) value |= (data[from + place] & 255L) << 8 * i;
            }
            return value >> shift;
        }
    }

    private static final class Table {
        final int log;
        final int[] symbol, bits, base;
        private Table(int log) { this.log = log; int size = 1 << log; symbol = new int[size]; bits = new int[size]; base = new int[size]; }
        static Table one(int symbol) { Table table = new Table(0); table.symbol[0] = symbol; return table; }
        static Table of(int[] share, int count, int log) {
            Table table = new Table(log);
            int size = 1 << log, high = size - 1, step = (size >> 1) + (size >> 3) + 3, mask = size - 1, p = 0;
            int[] next = new int[count];
            for (int s = 0; s < count; s++) if (share[s] == -1) { table.symbol[high--] = s; next[s] = 1; } else next[s] = share[s];
            for (int s = 0; s < count; s++) for (int i = 0; i < share[s]; i++) {
                table.symbol[p] = s;
                do p = p + step & mask; while (p > high);
            }
            for (int i = 0; i < size; i++) {
                int state = next[table.symbol[i]]++;
                table.bits[i] = log - (31 - Integer.numberOfLeadingZeros(state));
                table.base[i] = (state << table.bits[i]) - size;
            }
            return table;
        }
        static Table read(byte[] data, int[] place, int end, int most, int symbols) throws IOException {
            long bit = 8L * place[0];
            int log = forward(data, bit, 4, end) + 5; bit += 4;
            if (log > most) throw bad();
            int left = (1 << log) + 1, count = 0;
            int[] share = new int[symbols + 1];
            while (left > 1) {
                if (count > symbols) throw bad();
                int width = 32 - Integer.numberOfLeadingZeros(left);
                int value = forward(data, bit, width, end), low = (1 << width - 1) - 1, spare = (1 << width) - 1 - left;
                if ((value & low) < spare) { value &= low; bit += width - 1; }
                else { if (value > low) value -= spare; bit += width; }
                int part = value - 1;
                share[count++] = part;
                left -= Math.abs(part);
                if (part == 0) {
                    int more;
                    do {
                        more = forward(data, bit, 2, end); bit += 2;
                        count += more;
                        if (count > symbols + 1) throw bad();
                    } while (more == 3);
                }
            }
            if (left != 1) throw bad();
            place[0] = (int) (bit + 7 >> 3);
            if (place[0] > end) throw bad();
            return of(share, count, log);
        }
        private static int forward(byte[] data, long bit, int count, int end) {
            long value = 0;
            int first = (int) (bit >> 3);
            for (int i = 0; i < 4; i++) if (first + i < end) value |= (data[first + i] & 255L) << 8 * i;
            return (int) (value >> (bit & 7)) & (1 << count) - 1;
        }
    }

    private static final class Huffman {
        private final int most;
        private final byte[] symbol, bits;
        private Huffman(int most) { this.most = most; symbol = new byte[1 << most]; bits = new byte[1 << most]; }
        static Huffman read(byte[] data, int[] place, int end) throws IOException {
            int head = data[place[0]++] & 255, count = 0;
            int[] weight = new int[256];
            if (head >= 128) {
                count = head - 127;
                for (int i = 0; i < count; i++) { int pair = data[place[0] + i / 2] & 255; weight[i] = i % 2 == 0 ? pair >> 4 : pair & 15; }
                place[0] += (count + 1) / 2;
            } else {
                int stop = place[0] + head;
                if (stop > end) throw bad();
                Table table = Table.read(data, place, stop, 6, 255);
                Bits bits = new Bits(data, place[0], stop);
                int a = bits.read(table.log), b = bits.read(table.log);
                // Two states take turns; the stream ends when one of them has no bits left for its next step.
                while (true) {
                    if (count > 253) throw bad();
                    weight[count++] = table.symbol[a];
                    if (bits.left() < table.bits[a]) { weight[count++] = table.symbol[b]; break; }
                    a = table.base[a] + bits.read(table.bits[a]);
                    weight[count++] = table.symbol[b];
                    if (bits.left() < table.bits[b]) { weight[count++] = table.symbol[a]; break; }
                    b = table.base[b] + bits.read(table.bits[b]);
                }
                place[0] = stop;
            }
            int total = 0;
            for (int i = 0; i < count; i++) { if (weight[i] > 12) throw bad(); if (weight[i] > 0) total += 1 << weight[i] - 1; }
            if (total == 0) throw bad();
            int most = 32 - Integer.numberOfLeadingZeros(total), rest = (1 << most) - total;
            if (most > 11 || Integer.bitCount(rest) != 1) throw bad();
            weight[count++] = 32 - Integer.numberOfLeadingZeros(rest);
            Huffman tree = new Huffman(most);
            int at = 0;
            for (int w = 1; w <= most; w++) for (int s = 0; s < count; s++) if (weight[s] == w) {
                int span = 1 << w - 1;
                Arrays.fill(tree.symbol, at, at + span, (byte) s);
                Arrays.fill(tree.bits, at, at + span, (byte) (most + 1 - w));
                at += span;
            }
            if (at != 1 << most) throw bad();
            return tree;
        }
        void decode(byte[] data, int from, int end, byte[] target, int at, int count) throws IOException {
            Bits stream = new Bits(data, from, end);
            int mask = (1 << most) - 1;
            for (int stop = at + count; at < stop; at++) {
                int index = (int) stream.peek(stream.at - most) & mask;
                target[at] = symbol[index];
                stream.at -= bits[index];
            }
            if (stream.at != 0) throw bad();
        }
    }
}
