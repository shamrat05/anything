package dev.fastsearch.android;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bounded offline BitTorrent v1 review model (BEP 3 and 9). No file writes, peer discovery,
 * tracker/web-seed handoff, or transfer authorization. The consumer must explicitly review the
 * resolved file list before any payload transfer, verify each piece, and use a confined publisher.
 */
final class BrowserTorrentIntake {
    static final int MAX_METADATA_BYTES = 4 * 1024 * 1024;
    static final int MAX_MAGNET_CHARS = 8192;
    static final int MAX_FILES = 4096;
    private static final int MAX_CONTAINER_DEPTH = 16, MAX_NODES = 50_000;
    private static final int MAX_COMPONENT_BYTES = 255, MAX_PATH_COMPONENTS = 24;
    private static final int MAX_RELATIVE_PATH_BYTES = 1024, MAX_MAGNET_FIELDS = 64;
    private static final int HASH_BYTES = 20, MAX_PIECE_LENGTH = 64 * 1024 * 1024;
    private static final String HEX = "0123456789abcdef", BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

    enum Why { FORMAT, LIMIT, UNSUPPORTED, UNSAFE_PATH, PIECES, HASH_MISMATCH }

    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        final Why reason;

        Rejected(Why reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    static final class Magnet {
        final String infoHashHex;
        /** Unverified display hint; never a destination filename. */
        final String displayName;
        /** Includes tracker, direct peer and other untrusted/unsupported URI options. */
        final boolean ignoredOptions;
        private final byte[] infoHash;

        private Magnet(byte[] infoHash, String displayName, boolean ignoredOptions) {
            this.infoHash = infoHash;
            this.infoHashHex = hex(infoHash);
            this.displayName = displayName;
            this.ignoredOptions = ignoredOptions;
        }
    }

    static final class FileEntry {
        /** Includes the torrent's root name. Do not flatten or use as an absolute path. */
        final List<String> path;
        final long offset;
        final long length;

        private FileEntry(List<String> path, long offset, long length) {
            this.path = Collections.unmodifiableList(new ArrayList<>(path));
            this.offset = offset;
            this.length = length;
        }
    }

    static final class Torrent {
        final String name;
        final String infoHashHex;
        final boolean privateTorrent;
        final List<FileEntry> files;
        final long totalLength;
        final int pieceLength;
        final int pieceCount;
        private final byte[] hashes;

        private Torrent(String name, byte[] infoHash, boolean privateTorrent, List<FileEntry> files,
                long totalLength, int pieceLength, byte[] hashes) {
            this.name = name;
            this.infoHashHex = hex(infoHash);
            this.privateTorrent = privateTorrent;
            this.files = Collections.unmodifiableList(new ArrayList<>(files));
            this.totalLength = totalLength;
            this.pieceLength = pieceLength;
            this.hashes = hashes;
            this.pieceCount = hashes.length / HASH_BYTES;
        }

        byte[] pieceHash(int index) {
            if (index < 0 || index >= pieceCount) throw new IndexOutOfBoundsException();
            int start = index * HASH_BYTES;
            return Arrays.copyOfRange(hashes, start, start + HASH_BYTES);
        }
    }

    /** Parse the selected .torrent; outer metadata is validated as bencode, never reused as URLs. */
    static Torrent readTorrent(byte[] torrentBytes) throws Rejected {
        Decoder decoder = new Decoder(torrentBytes);
        Node info = dictionary(decoder.root()).get("info");
        dictionary(info);
        return convert(decoder.bytes, info, digest(decoder.bytes, info.from, info.to));
    }

    /** Validate BEP 9's raw info dictionary and its binary hash against the selected magnet. */
    static Torrent readMagnetMetadata(Magnet magnet, byte[] infoBytes) throws Rejected {
        if (magnet == null) throw new Rejected(Why.FORMAT);
        Decoder decoder = new Decoder(infoBytes);
        byte[] actual = digest(decoder.bytes, 0, decoder.bytes.length);
        if (!MessageDigest.isEqual(magnet.infoHash, actual)) throw new Rejected(Why.HASH_MISMATCH);
        return convert(decoder.bytes, decoder.root(), actual);
    }

    static Magnet readMagnet(String uri) throws Rejected {
        if (uri == null || uri.isEmpty()) throw new Rejected(Why.FORMAT);
        if (uri.length() > MAX_MAGNET_CHARS) throw new Rejected(Why.LIMIT);
        if (!safeDisplay(uri)) throw new Rejected(Why.FORMAT);
        final URI parsed;
        try {
            parsed = new URI(uri);
        } catch (URISyntaxException invalid) {
            throw new Rejected(Why.FORMAT);
        }
        String raw = parsed.getRawSchemeSpecificPart();
        if (!"magnet".equalsIgnoreCase(parsed.getScheme()) || !parsed.isOpaque()
                || parsed.getRawFragment() != null || raw == null || !raw.startsWith("?")
                || raw.length() == 1) throw new Rejected(Why.FORMAT);
        String[] fields = raw.substring(1).split("&", -1);
        if (fields.length > MAX_MAGNET_FIELDS) throw new Rejected(Why.LIMIT);
        byte[] infoHash = null;
        String display = null;
        boolean ignored = false;
        for (String field : fields) {
            int equals = field.indexOf('=');
            if (equals <= 0) throw new Rejected(Why.FORMAT);
            String key = unescape(field.substring(0, equals));
            String value = unescape(field.substring(equals + 1));
            if (key.isEmpty() || !safeDisplay(key)) throw new Rejected(Why.FORMAT);
            if ("xt".equals(key)) {
                if (!value.regionMatches(true, 0, "urn:btih:", 0, 9)) {
                    throw new Rejected(Why.UNSUPPORTED);
                }
                if (infoHash != null) throw new Rejected(Why.FORMAT);
                infoHash = parseInfoHash(value.substring(9));
            } else if ("dn".equals(key)) {
                if (display != null || value.isEmpty() || !safeDisplay(value)) {
                    throw new Rejected(Why.FORMAT);
                }
                if (value.getBytes(StandardCharsets.UTF_8).length > MAX_COMPONENT_BYTES) {
                    throw new Rejected(Why.LIMIT);
                }
                display = value;
            } else {
                ignored = true;
            }
        }
        if (infoHash == null) throw new Rejected(Why.FORMAT);
        return new Magnet(infoHash, display, ignored);
    }

    private static Torrent convert(byte[] source, Node node, byte[] infoHash) throws Rejected {
        Map<String, Node> info = dictionary(node);
        for (String key : info.keySet()) {
            switch (key) {
                case "name": case "piece length": case "pieces":
                case "length": case "files": case "private":
                    break;
                default:
                    // This subset rejects v2/hybrid, path aliases, attributes, and other extensions.
                    throw new Rejected(Why.UNSUPPORTED);
            }
        }
        String name = component(source, info.get("name"));
        long pieceLength = length(info.get("piece length"));
        if (pieceLength == 0 || pieceLength > MAX_PIECE_LENGTH) throw new Rejected(Why.PIECES);
        boolean privateTorrent = false;
        if (info.containsKey("private")) {
            long flag = length(info.get("private"));
            if (flag > 1) throw new Rejected(Why.FORMAT);
            privateTorrent = flag == 1;
        }
        boolean single = info.containsKey("length");
        if (single == info.containsKey("files")) throw new Rejected(Why.FORMAT);
        List<FileEntry> files = new ArrayList<>();
        long total = 0;
        if (single) {
            total = length(info.get("length"));
            files.add(new FileEntry(Collections.singletonList(name), 0, total));
        } else {
            List<Node> list = list(info.get("files"));
            if (list.isEmpty()) throw new Rejected(Why.FORMAT);
            if (list.size() > MAX_FILES) throw new Rejected(Why.LIMIT);
            PathTree paths = new PathTree();
            for (Node entry : list) {
                Map<String, Node> file = dictionary(entry);
                if (!file.containsKey("length") || !file.containsKey("path")) {
                    throw new Rejected(Why.FORMAT);
                }
                if (file.size() != 2) throw new Rejected(Why.UNSUPPORTED);
                long bytes = length(file.get("length"));
                List<Node> path = list(file.get("path"));
                if (path.isEmpty()) throw new Rejected(Why.UNSAFE_PATH);
                if (path.size() >= MAX_PATH_COMPONENTS) throw new Rejected(Why.LIMIT);
                List<String> relative = new ArrayList<>();
                relative.add(name);
                int pathBytes = name.getBytes(StandardCharsets.UTF_8).length;
                for (Node part : path) {
                    String segment = component(source, part);
                    pathBytes += 1 + segment.getBytes(StandardCharsets.UTF_8).length;
                    if (pathBytes > MAX_RELATIVE_PATH_BYTES) throw new Rejected(Why.LIMIT);
                    relative.add(segment);
                }
                paths.add(relative);
                if (bytes > Long.MAX_VALUE - total) throw new Rejected(Why.LIMIT);
                files.add(new FileEntry(relative, total, bytes));
                total += bytes;
            }
        }
        Node hashes = binary(info.get("pieces"));
        int hashLength = hashes.end - hashes.start;
        long expected = total / pieceLength + (total % pieceLength == 0 ? 0 : 1);
        if (total == 0 || hashLength % HASH_BYTES != 0 || expected != hashLength / HASH_BYTES) {
            throw new Rejected(Why.PIECES);
        }
        return new Torrent(name, infoHash, privateTorrent, files, total, (int) pieceLength,
                Arrays.copyOfRange(source, hashes.start, hashes.end));
    }

    private static final class PathTree {
        private final Map<String, PathTree> children = new LinkedHashMap<>();
        private String spelling;
        private boolean file;

        private void add(List<String> path) throws Rejected {
            PathTree current = this;
            for (String component : path) {
                if (current.file) throw new Rejected(Why.UNSAFE_PATH);
                // Keep original spelling, but reject aliases under compatibility normalization and casing.
                String key = compatible(component).toUpperCase(Locale.ROOT);
                PathTree next = current.children.get(key);
                if (next == null) {
                    next = new PathTree();
                    next.spelling = component;
                    current.children.put(key, next);
                } else if (!next.spelling.equals(component)) {
                    throw new Rejected(Why.UNSAFE_PATH);
                }
                current = next;
            }
            if (current.file || !current.children.isEmpty()) throw new Rejected(Why.UNSAFE_PATH);
            current.file = true;
        }
    }

    private static String component(byte[] data, Node node) throws Rejected {
        Node bytes = binary(node);
        if (bytes.end - bytes.start > MAX_COMPONENT_BYTES) throw new Rejected(Why.LIMIT);
        String value = utf8(data, bytes.start, bytes.end);
        if (!Normalizer.isNormalized(value, Normalizer.Form.NFC)) throw new Rejected(Why.UNSAFE_PATH);
        checkComponent(value);
        checkComponent(compatible(value));
        return value;
    }

    private static String compatible(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC);
    }

    private static void checkComponent(String value) throws Rejected {
        if (value.isEmpty() || !safeDisplay(value) || value.equals(".") || value.equals("..")
                || value.codePoints().anyMatch(c -> c < 32 || "/\\:*?\"<>|".indexOf(c) >= 0)
                || Character.isSpaceChar(value.codePointAt(0)) || value.endsWith(".")
                || Character.isSpaceChar(value.codePointBefore(value.length()))) {
            throw new Rejected(Why.UNSAFE_PATH);
        }
        String upper = value.toUpperCase(Locale.ROOT);
        int dot = upper.indexOf('.');
        String base = (dot < 0 ? upper : upper.substring(0, dot)).trim();
        if (base.equals("CON") || base.equals("PRN") || base.equals("AUX") || base.equals("NUL")
                || base.equals("CONIN$") || base.equals("CONOUT$")
                || base.matches("(COM|LPT)[0-9\u00b9\u00b2\u00b3]")) {
            throw new Rejected(Why.UNSAFE_PATH);
        }
    }

    private static boolean safeDisplay(String value) {
        return value.codePoints().noneMatch(c -> {
            int type = Character.getType(c);
            return type == Character.CONTROL || type == Character.FORMAT
                    || type == Character.SURROGATE || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR;
        });
    }

    private static byte[] parseInfoHash(String text) throws Rejected {
        byte[] hash = new byte[HASH_BYTES];
        if (text.length() == HASH_BYTES * 2) {
            for (int i = 0; i < HASH_BYTES; i++) {
                int a = hexDigit(text.charAt(i * 2)), b = hexDigit(text.charAt(i * 2 + 1));
                if (a < 0 || b < 0) throw new Rejected(Why.FORMAT);
                hash[i] = (byte) ((a << 4) | b);
            }
        } else if (text.length() == 32) {
            int buffer = 0, pending = 0, out = 0;
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch >= 'a' && ch <= 'z') ch -= ('a' - 'A');
                int digit = BASE32.indexOf(ch);
                if (digit < 0) throw new Rejected(Why.FORMAT);
                buffer = (buffer << 5) | digit;
                pending += 5;
                if (pending >= 8) {
                    pending -= 8;
                    hash[out++] = (byte) (buffer >> pending);
                    buffer &= (1 << pending) - 1;
                }
            }
        } else {
            throw new Rejected(Why.FORMAT);
        }
        return hash;
    }

    /** RFC 3986 query percent-escapes; a literal '+' is not a space. */
    private static String unescape(String input) throws Rejected {
        byte[] encoded = input.getBytes(StandardCharsets.UTF_8);
        byte[] decoded = new byte[encoded.length];
        int out = 0;
        for (int i = 0; i < encoded.length; i++) {
            int b = encoded[i] & 255;
            if (b == '%') {
                if (i + 2 >= encoded.length) throw new Rejected(Why.FORMAT);
                int a = hexDigit(encoded[++i] & 255), c = hexDigit(encoded[++i] & 255);
                if (a < 0 || c < 0) throw new Rejected(Why.FORMAT);
                b = (a << 4) | c;
            }
            decoded[out++] = (byte) b;
        }
        return utf8(decoded, 0, out);
    }

    private static int hexDigit(int ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
        if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
        return -1;
    }

    private static String utf8(byte[] data, int start, int end) throws Rejected {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, start, end - start)).toString();
        } catch (CharacterCodingException invalid) {
            throw new Rejected(Why.FORMAT);
        }
    }

    private static String hex(byte[] data) {
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte value : data) out.append(HEX.charAt((value >> 4) & 15)).append(HEX.charAt(value & 15));
        return out.toString();
    }

    private static byte[] digest(byte[] data, int from, int to) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1"); // Required v1 identity, not authenticity.
            md.update(data, from, to - from);
            return md.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static long length(Node node) throws Rejected {
        if (node == null || !(node.value instanceof Long) || (Long) node.value < 0) {
            throw new Rejected(Why.FORMAT);
        }
        return (Long) node.value;
    }

    private static Node binary(Node node) throws Rejected {
        if (node == null || node.start < 0) throw new Rejected(Why.FORMAT);
        return node;
    }

    @SuppressWarnings("unchecked") // Decoder is the sole producer of Node values.
    private static List<Node> list(Node node) throws Rejected {
        if (node == null || !(node.value instanceof List)) throw new Rejected(Why.FORMAT);
        return (List<Node>) node.value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Node> dictionary(Node node) throws Rejected {
        if (node == null || !(node.value instanceof Map)) throw new Rejected(Why.FORMAT);
        return (Map<String, Node>) node.value;
    }

    private static final class Node {
        private final int from, to, start, end;
        private final Object value;

        private Node(int from, int to, int start, int end, Object value) {
            this.from = from;
            this.to = to;
            this.start = start;
            this.end = end;
            this.value = value;
        }

        private Node(int from, int to, Object value) {
            this(from, to, -1, -1, value);
        }
    }

    /** Strict bounded bencode (canonical integers, byte-string lengths, sorted unique raw keys). */
    private static final class Decoder {
        private final byte[] bytes;
        private int pos, nodes;

        private Decoder(byte[] source) throws Rejected {
            if (source == null || source.length == 0) throw new Rejected(Why.FORMAT);
            if (source.length > MAX_METADATA_BYTES) throw new Rejected(Why.LIMIT);
            bytes = source.clone();
        }

        private Node root() throws Rejected {
            Node value = node(0);
            if (pos != bytes.length) throw new Rejected(Why.FORMAT);
            return value;
        }

        private Node node(int depth) throws Rejected {
            if (++nodes > MAX_NODES || depth > MAX_CONTAINER_DEPTH) throw new Rejected(Why.LIMIT);
            int from = pos;
            int token = next();
            if (digit(token)) return string();
            pos++;
            if (token == 'i') {
                int start = pos;
                boolean negative = next() == '-';
                if (negative) pos++;
                int first = next();
                if (!digit(first) || (negative && first == '0')) throw new Rejected(Why.FORMAT);
                pos++;
                if (first == '0' && next() != 'e') throw new Rejected(Why.FORMAT);
                while (digit(next())) {
                    pos++;
                    if (pos - start > 20) throw new Rejected(Why.LIMIT);
                }
                if (next() != 'e') throw new Rejected(Why.FORMAT);
                try {
                    long value = Long.parseLong(new String(bytes, start, pos - start, StandardCharsets.US_ASCII));
                    return new Node(from, ++pos, value);
                } catch (NumberFormatException overflow) {
                    throw new Rejected(Why.LIMIT);
                }
            }
            if (token == 'l') {
                List<Node> values = new ArrayList<>();
                while (next() != 'e') values.add(node(depth + 1));
                return new Node(from, ++pos, values);
            }
            if (token == 'd') {
                Map<String, Node> values = new LinkedHashMap<>();
                Node previous = null;
                while (next() != 'e') {
                    if (++nodes > MAX_NODES) throw new Rejected(Why.LIMIT);
                    Node key = string();
                    if (key.end - key.start > MAX_COMPONENT_BYTES) throw new Rejected(Why.LIMIT);
                    if (previous != null && compare(previous, key) >= 0) throw new Rejected(Why.FORMAT);
                    String name = utf8(bytes, key.start, key.end);
                    // Reject ambiguous/invisible field names instead of normalizing them.
                    if (name.isEmpty() || !safeDisplay(name)) throw new Rejected(Why.FORMAT);
                    values.put(name, node(depth + 1));
                    previous = key;
                }
                return new Node(from, ++pos, values);
            }
            throw new Rejected(Why.FORMAT);
        }

        private Node string() throws Rejected {
            int from = pos;
            int first = next();
            if (!digit(first)) throw new Rejected(Why.FORMAT);
            int len = first - '0';
            pos++;
            if (first == '0' && next() != ':') throw new Rejected(Why.FORMAT);
            while (digit(next())) {
                int digit = next() - '0';
                if (len > (MAX_METADATA_BYTES - digit) / 10) throw new Rejected(Why.LIMIT);
                len = len * 10 + digit;
                pos++;
            }
            if (next() != ':') throw new Rejected(Why.FORMAT);
            int start = ++pos;
            if (len > bytes.length - start) throw new Rejected(Why.FORMAT);
            pos += len;
            return new Node(from, pos, start, pos, null);
        }

        private int compare(Node a, Node b) {
            int al = a.end - a.start, bl = b.end - b.start;
            for (int i = 0; i < Math.min(al, bl); i++) {
                int delta = Integer.compare(bytes[a.start + i] & 255, bytes[b.start + i] & 255);
                if (delta != 0) return delta;
            }
            return Integer.compare(al, bl);
        }

        private int next() throws Rejected {
            if (pos >= bytes.length) throw new Rejected(Why.FORMAT);
            return bytes[pos] & 255;
        }

        private static boolean digit(int token) {
            return token >= '0' && token <= '9';
        }
    }

    private BrowserTorrentIntake() {}
}
