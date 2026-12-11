package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Stages an ordinary ZIP with one edited UTF-8 text member. Never publishes, replaces, extracts
 * or creates a path. Untouched member records, data, extras and comments are copied byte-for-byte.
 * A caller must provide a new, private output and must not publish any output after an exception.
 */
final class ZipTextEditStage {
    static final int MAX_TEXT_BYTES = 128 * 1024;
    static final long MAX_ARCHIVE_BYTES = 128L * 1024 * 1024;
    static final long MAX_INFLATED_BYTES = 256L * 1024 * 1024;
    private static final int BUFFER = 64 * 1024;

    private ZipTextEditStage() {}

    static void validate(FileChannel source) throws IOException {
        Plan archive = plan(source);
        verifyContents(source, archive, null, null);
    }

    static byte[] readText(FileChannel source, String name) throws IOException {
        Plan plan = plan(source);
        Record target = editable(plan, name);
        return text(source, target.entry);
    }

    static final class Receipt {
        final String originalSha256, editedSha256;
        Receipt(String originalSha256, String editedSha256) {
            this.originalSha256 = originalSha256;
            this.editedSha256 = editedSha256;
        }
    }

    /**
     * Produces a verified byte-exact backup and edited stage. Both writable channels must be
     * separately created with exclusive names and kept private until this call succeeds.
     * Does not publish either output. The Android caller still owns directory sync, identity
     * revalidation, and the eventual atomic replacement of the actual file.
     */
    static Receipt prepare(FileChannel source, FileChannel emptyBackup, FileChannel emptyStage,
                           String name, byte[] replacement) throws IOException {
        if (source == emptyBackup || emptyBackup == emptyStage || source == emptyStage
                || emptyBackup.size() != 0 || emptyStage.size() != 0)
            throw new IOException("ZIP edits require separate, empty backup and staging files.");
        validateText(replacement);
        Plan original = plan(source);
        text(source, editable(original, name).entry);
        String expected = sha256(source, original.fileSize);
        emptyBackup.position(0);
        copy(source, emptyBackup, 0, original.fileSize, ByteBuffer.allocate(BUFFER));
        emptyBackup.force(true);
        if (!expected.equals(sha256(emptyBackup, original.fileSize)))
            throw new IOException("The backup could not be verified. The original has not changed.");
        write(emptyBackup, emptyStage, name, replacement);
        if (!expected.equals(sha256(source, original.fileSize)))
            throw new IOException("The archive changed during editing. Reopen it and try again.");
        return new Receipt(expected, sha256(emptyStage, emptyStage.size()));
    }

    static String sha256(FileChannel file, long size) throws IOException {
        if (size < 0 || size != file.size() || size > MAX_ARCHIVE_BYTES)
            throw new IOException("The archive changed during editing. Reopen it and try again.");
        final java.security.MessageDigest digest;
        try { digest = java.security.MessageDigest.getInstance("SHA-256"); }
        catch (java.security.NoSuchAlgorithmException missing) { throw new IOException("Backup verification is unavailable.", missing); }
        ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
        for (long pos = 0; pos < size;) {
            PreviewText.cancelled();
            buffer.clear().limit((int) Math.min(buffer.capacity(), size - pos));
            int count = file.read(buffer, pos);
            if (count <= 0) throw invalid();
            buffer.flip();
            digest.update(buffer);
            pos += count;
        }
        if (size != file.size()) throw invalid();
        StringBuilder hex = new StringBuilder(64);
        for (byte part : digest.digest()) {
            hex.append(Character.forDigit((part >>> 4) & 15, 16)).append(Character.forDigit(part & 15, 16));
        }
        return hex.toString();
    }

    /**
     * The source is read-only; replacement is kept as supplied, including BOM or line endings.
     * Failure may leave an incomplete private output. The caller must dispose of it.
     */
    static void write(FileChannel source, FileChannel emptyStage, String name, byte[] replacement) throws IOException {
        if (source == emptyStage || emptyStage.size() != 0)
            throw new IOException("ZIP edits require a separate, empty staging file.");
        validateText(replacement);
        Plan original = plan(source);
        Record target = editable(original, name);
        text(source, target.entry);
        verifyContents(source, original, null, null);
        byte[] payload = target.entry.method == 0 ? replacement : deflate(replacement);
        CRC32 crc = new CRC32();
        crc.update(replacement);
        long change = payload.length - target.entry.compressedSize;
        if (original.fileSize + change > MAX_ARCHIVE_BYTES) throw bounded();
        long expanded = original.expandedBytes + replacement.length - target.entry.size;
        if (expanded > MAX_INFLATED_BYTES) throw bounded();

        ByteBuffer buffer = ByteBuffer.allocate(BUFFER);
        emptyStage.position(0);
        for (Record record : original.ordered) {
            PreviewText.cancelled();
            record.relocated = emptyStage.position();
            int length = record.local.length;
            if (record != target) {
                copy(source, emptyStage, record.entry.offset, record.end - record.entry.offset, buffer);
                continue;
            }
            byte[] local = record.local.clone();
            boolean descriptor = (record.entry.flags & 8) != 0;
            // For streaming ZIPs, preserve zero/known fields independently, then write the
            // corresponding descriptor in its original signed or unsigned form.
            if (!descriptor || u32(local, 14) != 0) put32(local, 14, crc.getValue());
            if (!descriptor || u32(local, 18) != 0) put32(local, 18, payload.length);
            if (!descriptor || u32(local, 22) != 0) put32(local, 22, replacement.length);
            write(emptyStage, local);
            if (emptyStage.position() != record.relocated + length) throw invalid();
            write(emptyStage, payload);
            if (descriptor) {
                byte[] footer = bytes(source, record.dataOffset + record.entry.compressedSize, record.descriptorLength);
                int start = footer.length == 16 ? 4 : 0;
                put32(footer, start, crc.getValue());
                put32(footer, start + 4, payload.length);
                put32(footer, start + 8, replacement.length);
                write(emptyStage, footer);
            }
        }
        long directoryOffset = emptyStage.position();
        for (Record record : original.centralOrder) {
            byte[] central = record.central.clone();
            put32(central, 42, record.relocated);
            if (record == target) {
                put32(central, 16, crc.getValue());
                put32(central, 20, payload.length);
                put32(central, 24, replacement.length);
            }
            write(emptyStage, central);
        }
        byte[] end = original.end.clone();
        put32(end, 16, directoryOffset);
        write(emptyStage, end);
        if (emptyStage.size() != original.fileSize + change) throw invalid();

        // Reopen and verify the staged directory, all content CRCs, and the exact edited bytes.
        Plan staged = plan(emptyStage);
        if (staged.centralOrder.size() != original.centralOrder.size()) throw invalid();
        for (int i = 0; i < original.centralOrder.size(); i++) {
            Record before = original.centralOrder.get(i), after = staged.centralOrder.get(i);
            if (!before.entry.rawName.equals(after.entry.rawName) || before.relocated != after.entry.offset) throw invalid();
            if (before != target && (!equalsExceptOffset(before.central, after.central) || !Arrays.equals(before.local, after.local)))
                throw invalid();
        }
        verifyContents(emptyStage, staged, name, replacement);
        emptyStage.force(true);
    }

    private static Record editable(Plan plan, String name) throws IOException {
        for (Record record : plan.centralOrder) {
            ZipDirectory.Entry member = record.entry;
            if (member.rawName.equals(name) && !member.directory && member.size <= MAX_TEXT_BYTES) return record;
        }
        throw new IOException("Only existing ZIP text entries up to 128 KiB can be edited.");
    }

    private static byte[] text(FileChannel file, ZipDirectory.Entry member) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream((int) member.size);
        byte[] buffer = new byte[8192];
        try (InputStream input = ZipDirectory.open(file, member)) {
            int n;
            while ((n = input.read(buffer)) >= 0) {
                PreviewText.cancelled();
                if (n > member.size - output.size()) throw invalid();
                output.write(buffer, 0, n);
            }
        }
        byte[] data = output.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(data);
        if (data.length != member.size || crc.getValue() != member.crc)
            throw new IOException("The text entry failed its ZIP integrity check.");
        validateText(data);
        return data;
    }

    private static void validateText(byte[] data) throws IOException {
        if (data == null || data.length > MAX_TEXT_BYTES)
            throw new IOException("Edited ZIP text must be at most 128 KiB.");
        String text;
        try { text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString(); }
        catch (java.nio.charset.CharacterCodingException failure) { throw new IOException("Only valid UTF-8 text is editable.", failure); }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) && c != '\t' && c != '\r' && c != '\n')
                throw new IOException("This ZIP entry is not plain UTF-8 text.");
        }
    }

    private static void verifyContents(FileChannel file, Plan plan, String replacementName, byte[] replacement) throws IOException {
        byte[] data = new byte[BUFFER];
        for (Record record : plan.centralOrder) {
            ZipDirectory.Entry entry = record.entry;
            if (entry.rawName.equals(replacementName)) {
                if (!Arrays.equals(replacement, text(file, entry))) throw invalid();
                continue;
            }
            // Directory records may use DEFLATE to represent an empty payload. Verify those too.
            ZipDirectory.Entry readable = entry.directory
                    ? new ZipDirectory.Entry(entry.name, entry.size, entry.compressedSize, false, entry.flags,
                            entry.method, entry.offset, entry.boundary, entry.rawName, entry.crc, entry.special)
                    : entry;
            try (InputStream input = ZipDirectory.open(file, readable)) {
                CRC32 crc = new CRC32();
                long remaining = entry.size;
                int n;
                while ((n = input.read(data)) >= 0) {
                    PreviewText.cancelled();
                    if (n > remaining) throw invalid();
                    remaining -= n;
                    crc.update(data, 0, n);
                }
                if (remaining != 0 || crc.getValue() != entry.crc)
                    throw new IOException("An unchanged ZIP entry failed its integrity check.");
            }
        }
    }

    private static byte[] deflate(byte[] value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length);
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        try (DeflaterOutputStream output = new DeflaterOutputStream(bytes, deflater)) {
            output.write(value);
            output.finish();
        } finally { deflater.end(); }
        return bytes.toByteArray();
    }

    private static Plan plan(FileChannel file) throws IOException {
        long fileSize = file.size();
        if (fileSize < 22 || fileSize > MAX_ARCHIVE_BYTES) throw bounded();
        byte[] tail = bytes(file, Math.max(0, fileSize - 65_557), (int) Math.min(fileSize, 65_557));
        int endAt = -1;
        for (int i = tail.length - 22; i >= 0; i--) {
            if (u32(tail, i) == 0x06054b50L && i + 22 + u16(tail, i + 20) == tail.length) {
                endAt = i;
                break;
            }
        }
        if (endAt < 0) throw invalid();
        long endOffset = fileSize - tail.length + endAt;
        int count = u16(tail, endAt + 10);
        long central = u32(tail, endAt + 16), centralSize = u32(tail, endAt + 12);
        if (count == 0 || count > ZipDirectory.MAX_ENTRIES || centralSize > ZipDirectory.MAX_DIRECTORY_BYTES
                || u16(tail, endAt + 4) != 0 || u16(tail, endAt + 6) != 0 || u16(tail, endAt + 8) != count
                || central + centralSize != endOffset)
            throw invalid(); // Classic, single-volume ZIP only; no signing blocks, ZIP64 or trailers.
        ZipDirectory.Listing listing = ZipDirectory.readForIntegrity(file);
        if (listing.truncated || listing.entries.size() != count) throw invalid();
        List<Record> centralOrder = new ArrayList<>();
        Set<String> names = new HashSet<>(), files = new HashSet<>();
        long expanded = 0;
        long at = central;
        for (ZipDirectory.Entry entry : listing.entries) {
            PreviewText.cancelled();
            if (entry.rawName == null || entry.encrypted || entry.special
                    || (entry.flags & ~(0x800 | 0xe)) != 0 || (entry.method != 0 && entry.method != 8)
                    || (entry.method == 0 && (entry.size != entry.compressedSize || (entry.flags & 6) != 0))
                    || (entry.directory && (entry.size != 0 || entry.crc != 0))
                    || entry.offset >= central || !safeName(entry.rawName, entry.directory) || jarSignatureRecord(entry.rawName)
                    || !names.add(key(entry.rawName, entry.directory))) throw invalid();
            if (!entry.directory) files.add(entry.rawName);
            if (entry.size > MAX_INFLATED_BYTES - expanded) throw bounded();
            expanded += entry.size;
            byte[] header = bytes(file, at, 46);
            int nameLength = u16(header, 28), extraLength = u16(header, 30), commentLength = u16(header, 32);
            int length = 46 + nameLength + extraLength + commentLength;
            if (at + length > endOffset) throw invalid();
            byte[] meta = bytes(file, at, length);
            validateExtras(meta, 46 + nameLength, extraLength);
            Record record = new Record(entry, meta);
            centralOrder.add(record);
            at += length;
        }
        if (at != endOffset) throw invalid();
        for (Record record : centralOrder) {
            String name = key(record.entry.rawName, record.entry.directory);
            for (int slash = name.lastIndexOf('/'); slash > 0; slash = name.lastIndexOf('/', slash - 1)) {
                if (files.contains(name.substring(0, slash))) throw invalid();
            }
        }
        List<Record> ordered = new ArrayList<>(centralOrder);
        ordered.sort(Comparator.comparingLong(record -> record.entry.offset));
        if (ordered.get(0).entry.offset != 0) throw invalid();
        long localMetadata = 0;
        for (int i = 0; i < ordered.size(); i++) {
            Record record = ordered.get(i);
            record.end = i + 1 < ordered.size() ? ordered.get(i + 1).entry.offset : central;
            parseLocal(file, record);
            localMetadata += record.local.length;
            if (localMetadata > ZipDirectory.MAX_DIRECTORY_BYTES)
                throw new IOException("ZIP member headers exceed the editing metadata limit.");
        }
        return new Plan(fileSize, expanded, centralOrder, ordered, Arrays.copyOfRange(tail, endAt, tail.length));
    }

    private static void parseLocal(FileChannel file, Record record) throws IOException {
        ZipDirectory.Entry entry = record.entry;
        if (record.end - entry.offset < 30) throw invalid();
        byte[] local = bytes(file, entry.offset, 30);
        int nameLength = u16(local, 26), extraLength = u16(local, 28);
        int headerSize = 30 + nameLength + extraLength;
        record.dataOffset = entry.offset + headerSize;
        if (u32(local, 0) != 0x04034b50L || u16(local, 6) != entry.flags || u16(local, 8) != entry.method
                || nameLength != u16(record.central, 28) || record.dataOffset > record.end
                || entry.compressedSize > record.end - record.dataOffset)
            throw invalid();
        record.local = bytes(file, entry.offset, headerSize);
        for (int n = 0; n < nameLength; n++) {
            if (record.local[30 + n] != record.central[46 + n]) throw invalid();
        }
        validateExtras(record.local, 30 + nameLength, extraLength);
        long leftover = record.end - record.dataOffset - entry.compressedSize;
        if ((entry.flags & 8) == 0) {
            if (leftover != 0 || u32(local, 14) != entry.crc || u32(local, 18) != entry.compressedSize
                    || u32(local, 22) != entry.size) throw invalid();
            return;
        }
        if ((u32(local, 14) != 0 && u32(local, 14) != entry.crc)
                || (u32(local, 18) != 0 && u32(local, 18) != entry.compressedSize)
                || (u32(local, 22) != 0 && u32(local, 22) != entry.size)
                || (leftover != 12 && leftover != 16)) throw invalid();
        record.descriptorLength = (int) leftover;
        byte[] descriptor = bytes(file, record.dataOffset + entry.compressedSize, record.descriptorLength);
        int start = leftover == 16 ? 4 : 0;
        if ((start == 4 && u32(descriptor, 0) != 0x08074b50L)
                || u32(descriptor, start) != entry.crc || u32(descriptor, start + 4) != entry.compressedSize
                || u32(descriptor, start + 8) != entry.size) throw invalid();
    }

    private static boolean jarSignatureRecord(String name) {
        String upper = name.toUpperCase(java.util.Locale.ROOT);
        if (!upper.startsWith("META-INF/")) return false;
        String record = upper.substring("META-INF/".length());
        return record.indexOf('/') < 0 && (record.startsWith("SIG-") || record.endsWith(".SF")
                || record.endsWith(".RSA") || record.endsWith(".DSA") || record.endsWith(".EC"));
    }

    private static String key(String name, boolean directory) {
        return directory ? name.substring(0, name.length() - 1) : name;
    }

    private static boolean safeName(String name, boolean directory) {
        if (name.isEmpty() || name.startsWith("/") || name.contains("\\") || name.contains(":")) return false;
        for (int i = 0; i < name.length(); i++) if (Character.isISOControl(name.charAt(i))) return false;
        String[] parts = key(name, directory).split("/", -1);
        if (parts.length > 32) return false;
        for (String part : parts) if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        return true;
    }

    private static void validateExtras(byte[] header, int offset, int length) throws IOException {
        int end = offset + length;
        while (offset < end) {
            if (end - offset < 4) throw invalid();
            int id = u16(header, offset), size = u16(header, offset + 2);
            if ((id != 0x5455 && id != 0x000a && id != 0x7875 && id != 0x7075 && id != 0x6375)
                    || size > end - offset - 4) throw invalid();
            offset += 4 + size;
        }
    }

    private static boolean equalsExceptOffset(byte[] first, byte[] second) {
        if (first.length != second.length) return false;
        for (int i = 0; i < first.length; i++) if ((i < 42 || i >= 46) && first[i] != second[i]) return false;
        return true;
    }

    private static byte[] bytes(FileChannel file, long offset, int count) throws IOException {
        if (offset < 0 || count < 0 || offset > file.size() - count) throw invalid();
        ByteBuffer buffer = ByteBuffer.allocate(count);
        while (buffer.hasRemaining()) {
            PreviewText.cancelled();
            if (file.read(buffer, offset + buffer.position()) <= 0) throw invalid();
        }
        return buffer.array();
    }

    private static void copy(FileChannel source, FileChannel output, long offset, long count, ByteBuffer buffer) throws IOException {
        while (count > 0) {
            PreviewText.cancelled();
            buffer.clear().limit((int) Math.min(buffer.capacity(), count));
            int n = source.read(buffer, offset);
            if (n <= 0) throw invalid();
            buffer.flip();
            while (buffer.hasRemaining()) if (output.write(buffer) <= 0) throw invalid();
            offset += n;
            count -= n;
        }
    }

    private static void write(FileChannel output, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) if (output.write(buffer) <= 0) throw invalid();
    }

    private static int u16(byte[] input, int offset) {
        return (input[offset] & 255) | ((input[offset + 1] & 255) << 8);
    }

    private static long u32(byte[] input, int offset) {
        return u16(input, offset) | ((long) u16(input, offset + 2) << 16);
    }

    private static void put32(byte[] input, int offset, long value) {
        for (int i = 0; i < 4; i++) input[offset + i] = (byte) (value >>> (i * 8));
    }

    private static IOException invalid() {
        return new IOException("This ZIP layout cannot be edited safely. The original has not changed.");
    }

    private static IOException bounded() {
        return new IOException("ZIP editing is limited to 128 MiB on disk and 256 MiB expanded.");
    }

    private static final class Record {
        final ZipDirectory.Entry entry;
        final byte[] central;
        byte[] local;
        long end, dataOffset, relocated;
        int descriptorLength;
        Record(ZipDirectory.Entry entry, byte[] central) { this.entry = entry; this.central = central; }
    }

    private static final class Plan {
        final long fileSize, expandedBytes;
        final List<Record> centralOrder, ordered;
        final byte[] end;
        Plan(long fileSize, long expandedBytes, List<Record> centralOrder, List<Record> ordered, byte[] end) {
            this.fileSize = fileSize;
            this.expandedBytes = expandedBytes;
            this.centralOrder = centralOrder;
            this.ordered = ordered;
            this.end = end;
        }
    }
}
