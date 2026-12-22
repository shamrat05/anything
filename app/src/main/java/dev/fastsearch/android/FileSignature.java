package dev.fastsearch.android;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Tells what a file is from its first bytes, for names with a missing or wrong ending. */
final class FileSignature {
    static final int HEAD = 4096;
    private FileSignature() {}

    /** The usual ending for these contents, or null when they are not recognised. */
    static String ending(byte[] head, int length) {
        if (length <= 0) return null;
        if (starts(head, length, 0xFF, 0xD8, 0xFF)) return "jpg";
        if (starts(head, length, 0x89, 'P', 'N', 'G')) return "png";
        if (ascii(head, length, 0, "GIF8")) return "gif";
        if (ascii(head, length, 0, "BM") && length > 14 && head[6] == 0 && head[7] == 0 && head[8] == 0 && head[9] == 0) return "bmp";
        if (ascii(head, length, 0, "RIFF")) {
            if (ascii(head, length, 8, "WEBP")) return "webp";
            if (ascii(head, length, 8, "WAVE")) return "wav";
            if (ascii(head, length, 8, "AVI ")) return "avi";
        }
        if (ascii(head, length, 4, "ftyp")) {
            String brand = length < 12 ? "" : new String(head, 8, 4, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
            if (brand.startsWith("avif") || brand.startsWith("avis")) return "avif";
            if (brand.startsWith("hei") || brand.startsWith("hev") || brand.equals("mif1") || brand.equals("msf1")) return "heic";
            if (brand.startsWith("m4a") || brand.startsWith("m4b")) return "m4a";
            if (brand.startsWith("3g")) return "3gp";
            if (brand.startsWith("qt")) return "mov";
            return "mp4";
        }
        if (starts(head, length, 0x1A, 0x45, 0xDF, 0xA3)) return find(head, length, "webm", 64) ? "webm" : "mkv";
        if (find(head, length, "%PDF-", 1024)) return "pdf";
        if (ascii(head, length, 0, "OggS")) return "ogg";
        if (ascii(head, length, 0, "fLaC")) return "flac";
        if (ascii(head, length, 0, "#!AMR")) return "amr";
        if (ascii(head, length, 0, "MThd")) return "mid";
        if (ascii(head, length, 0, "ID3")) return "mp3";
        if (length > 4 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xF6) == 0xF0) return "aac";
        if (length > 4 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0 && (head[1] & 6) != 0
                && (head[2] & 0xF0) != 0xF0 && (head[2] & 0x0C) != 0x0C) return "mp3";
        if (starts(head, length, 'P', 'K', 3, 4)) return find(head, length, "application/epub+zip", 128) ? "epub" : "zip";
        if (starts(head, length, '7', 'z', 0xBC, 0xAF, 0x27, 0x1C)) return "7z";
        return text(head, length);
    }

    private static String text(byte[] head, int length) {
        for (int i = 0; i < length; i++) {
            int b = head[i] & 0xFF;
            if (b < 32 && b != '\n' && b != '\r' && b != '\t' && b != '\f' && b != 27) return null;
        }
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer out = CharBuffer.allocate(length);
        // The last character may be cut off by the end of the sample, which is not an error.
        CoderResult read = decoder.decode(ByteBuffer.wrap(head, 0, length), out, false);
        if (read.isError()) return null;
        out.flip();
        String start = out.toString().trim().toLowerCase(Locale.ROOT);
        if (start.startsWith("<svg") || start.startsWith("<?xml") && start.contains("<svg")) return "svg";
        if (start.startsWith("<!doctype html") || start.startsWith("<html")) return "html";
        if (start.startsWith("{\"") || start.startsWith("[{")) return "json";
        return "txt";
    }

    private static boolean starts(byte[] head, int length, int... bytes) {
        if (length < bytes.length) return false;
        for (int i = 0; i < bytes.length; i++) if ((head[i] & 0xFF) != bytes[i]) return false;
        return true;
    }
    private static boolean ascii(byte[] head, int length, int at, String value) {
        if (length < at + value.length()) return false;
        for (int i = 0; i < value.length(); i++) if (head[at + i] != value.charAt(i)) return false;
        return true;
    }
    private static boolean find(byte[] head, int length, String value, int within) {
        for (int at = 0; at < Math.min(within, length); at++) if (ascii(head, length, at, value)) return true;
        return false;
    }
}
