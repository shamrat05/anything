package dev.fastsearch.android;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Offline piece accounting for bounded, explicitly reviewed v1 fixtures. No transport or file I/O. */
final class BrowserTorrentPiecePlan {
    private static final int MAX_PIECE_BYTES = 1024 * 1024;
    private static final int MAX_PIECES = 256;
    private static final long MAX_BYTES = 8L * 1024 * 1024;

    static final class Span {
        final int fileIndex;
        final long fileOffset;
        final int pieceOffset;
        final int length;

        private Span(int fileIndex, long fileOffset, int pieceOffset, int length) {
            this.fileIndex = fileIndex;
            this.fileOffset = fileOffset;
            this.pieceOffset = pieceOffset;
            this.length = length;
        }
    }

    static final class VerifiedSpan {
        final int fileIndex;
        final long fileOffset;
        private final byte[] bytes;

        private VerifiedSpan(Span span, byte[] piece) {
            fileIndex = span.fileIndex;
            fileOffset = span.fileOffset;
            bytes = Arrays.copyOfRange(piece, span.pieceOffset, span.pieceOffset + span.length);
        }

        byte[] copyBytes() { return bytes.clone(); }
    }

    private final BrowserTorrentIntake.Torrent torrent;
    private final BitSet files;
    private final BitSet pieces;

    BrowserTorrentPiecePlan(BrowserTorrentIntake.Torrent torrent, int[] selectedFiles) {
        this.torrent = Objects.requireNonNull(torrent);
        if (selectedFiles == null || selectedFiles.length == 0 || selectedFiles.length > torrent.files.size()
                || torrent.pieceLength > MAX_PIECE_BYTES || torrent.pieceCount > MAX_PIECES
                || torrent.totalLength > MAX_BYTES) throw new IllegalArgumentException("Fixture exceeds piece planning bounds.");
        files = new BitSet(torrent.files.size());
        pieces = new BitSet(torrent.pieceCount);
        for (int fileIndex : selectedFiles) {
            if (fileIndex < 0 || fileIndex >= torrent.files.size() || files.get(fileIndex))
                throw new IllegalArgumentException("Invalid selected file index.");
            files.set(fileIndex);
            BrowserTorrentIntake.FileEntry file = torrent.files.get(fileIndex);
            if (file.length == 0) continue;
            int first = (int) (file.offset / torrent.pieceLength);
            int last = (int) ((file.offset + file.length - 1) / torrent.pieceLength);
            pieces.set(first, last + 1);
        }
    }

    BitSet requiredPieces() { return (BitSet) pieces.clone(); }

    int pieceSize(int index) {
        if (index < 0 || index >= torrent.pieceCount) throw new IndexOutOfBoundsException();
        return (int) Math.min(torrent.pieceLength, torrent.totalLength - (long) index * torrent.pieceLength);
    }

    /**
     * Sequential mode waits for the lowest missing required piece. Otherwise another available
     * piece may be chosen. Both modes must still verify the whole piece before exposing slices.
     */
    int nextPiece(BitSet available, BitSet verified, boolean sequential) {
        Objects.requireNonNull(available);
        BitSet outstanding = requiredPieces();
        outstanding.andNot(Objects.requireNonNull(verified));
        if (sequential) {
            int first = outstanding.nextSetBit(0);
            return first >= 0 && available.get(first) ? first : -1;
        }
        outstanding.and(available);
        return outstanding.nextSetBit(0);
    }

    List<Span> selectedSpans(int index) {
        int length = pieceSize(index);
        if (!pieces.get(index)) return Collections.emptyList();
        long start = (long) index * torrent.pieceLength, end = start + length;
        List<Span> result = new ArrayList<>();
        for (int i = files.nextSetBit(0); i >= 0; i = files.nextSetBit(i + 1)) {
            BrowserTorrentIntake.FileEntry file = torrent.files.get(i);
            long from = Math.max(start, file.offset), to = Math.min(end, file.offset + file.length);
            if (from < to) result.add(new Span(i, from - file.offset, (int) (from - start), (int) (to - from)));
        }
        return Collections.unmodifiableList(result);
    }

    /** Verify all boundary bytes too, but return only bytes belonging to selected files. */
    List<VerifiedSpan> verify(int index, byte[] candidate) {
        int length = pieceSize(index);
        if (!pieces.get(index) || candidate == null || candidate.length != length)
            throw new IllegalArgumentException("Unexpected torrent piece.");
        byte[] stable = candidate.clone();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(stable);
            if (!MessageDigest.isEqual(digest, torrent.pieceHash(index)))
                throw new IllegalArgumentException("Torrent piece hash mismatch.");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("Torrent piece hashing is unavailable.", missing);
        }
        List<VerifiedSpan> result = new ArrayList<>();
        for (Span span : selectedSpans(index)) result.add(new VerifiedSpan(span, stable));
        return Collections.unmodifiableList(result);
    }
}
