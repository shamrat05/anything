package dev.fastsearch.android;

import dev.fastsearch.core.DuplicateFinder;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Read-only assurance for an already pinned, positively identified Trash object. */
final class CleanerTrashReceiptProof {
    // Preparing a request reserves two full reads for every matching pair. A single
    // receipt read of each target cannot exceed half the preflight budget in total.
    static final long MAX_TOTAL_BYTES = DuplicateCleanupPreflight.MAX_REVIEW_BYTES / 2;

    static boolean matches(DuplicateFinder.ReadFile direct, DuplicateFinder.Stamp pinned,
                           String expectedHex, long budget) throws IOException {
        if (budget < 0 || budget > MAX_TOTAL_BYTES || pinned.size <= 0 || pinned.size > budget
                || expectedHex == null || expectedHex.length() != 64) return false;
        byte[] expected = new byte[32];
        for (int i = 0; i < expected.length; i++) {
            int first = hex(expectedHex.charAt(2*i)), next = hex(expectedHex.charAt(2*i+1));
            if (first < 0 || next < 0) return false;
            expected[i] = (byte) (first * 16 + next);
        }
        interrupt();
        if (!direct.stillSame(pinned)) return false;
        MessageDigest digest = sha256();
        byte[] buffer = new byte[(int)Math.min(64 * 1024, pinned.size)];
        InputStream source = direct.stream();
        long remaining = pinned.size;
        while (remaining > 0) {
            interrupt();
            int wanted = (int)Math.min(buffer.length, remaining);
            int count = source.read(buffer, 0, wanted);
            if (count <= 0 || count > wanted) return false;
            digest.update(buffer, 0, count);
            remaining -= count;
        }
        interrupt();
        return source.read() == -1 && direct.stillSame(pinned)
                && MessageDigest.isEqual(expected, digest.digest());
    }

    private static int hex(char ch) {
        if (ch >= '0' && ch <= '9') return ch - '0';
        if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
        return -1;
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void interrupt() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Receipt check stopped.");
    }

    private CleanerTrashReceiptProof() {}
}
