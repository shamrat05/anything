package dev.fastsearch.android;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * One private assembled fMP4 track for later decode/remux validation. No URL access or publication.
 * The supplied scratch root must be an exclusively app-controlled private cache directory.
 * Successful output also remains private and is disposable: the caller owns Track.close().
 */
final class BrowserDashTrackStage {
    static final long MAX_TRACK_BYTES = 5_000_000_000L; // exclusive, as in the MP4 remux gate
    static final int MAX_FRAGMENTS = 1024;
    private static final int BUFFER_BYTES = 64 * 1024;
    private static final long SECOND = 1_000_000L, MAX_PRESENTATION_US = 7200 * SECOND;
    private static final long MAX_END_PAD_US = 250_000L;
    private static final String SNAPSHOT = "piece.bin", RESULT = "track.mp4";

    enum Why { INPUT, LIMIT, ORDER, COVERAGE, RANGE }

    static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;
        final Why reason;
        private Rejected(Why reason) { super("DASH track could not be staged (" + reason.name() + ")."); this.reason = reason; }
    }

    interface Cancel { void check() throws IOException; }

    static final class Track implements AutoCloseable {
        final File file;
        final BrowserDashFragment.Init init;
        final long bytes, decodeEnd, presentationEnd;
        final int fragments;
        private final Path scratch;

        private Track(Path scratch, File file, BrowserDashFragment.Init init, long bytes, long decodeEnd,
                long presentationEnd, int fragments) {
            this.scratch = scratch;
            this.file = file;
            this.init = init;
            this.bytes = bytes;
            this.decodeEnd = decodeEnd;
            this.presentationEnd = presentationEnd;
            this.fragments = fragments;
        }

        @Override public void close() throws IOException { cleanup(scratch); }
    }

    private BrowserDashTrackStage() {}

    static Track assemble(File privateDirectory, File initialization, List<File> pieces,
            BrowserDashFragment.Kind kind, long expectedDurationUs, int expectedCount, Cancel cancel)
            throws IOException {
        if (privateDirectory == null || initialization == null || pieces == null || kind == null || cancel == null
                || expectedDurationUs <= 0 || expectedCount <= 0 || pieces.size() != expectedCount)
            throw reject(Why.INPUT);
        if (expectedCount > MAX_FRAGMENTS || expectedDurationUs > MAX_PRESENTATION_US) throw reject(Why.LIMIT);
        List<File> fragments = new ArrayList<>(pieces);
        if (fragments.size() != expectedCount || fragments.contains(null)) throw reject(Why.INPUT);
        Path root = privateDirectory.toPath().toAbsolutePath().normalize();
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw reject(Why.INPUT);
        check(cancel);
        Path scratch = Files.createTempDirectory(root, ".anything-dash-");
        Path snapshot = scratch.resolve(SNAPSHOT), target = scratch.resolve(RESULT);
        try {
            byte[] buffer = new byte[BUFFER_BYTES];
            long totalRead = snapshot(initialization, snapshot, BrowserDashFragment.MAX_INIT_BYTES, 0, cancel, buffer);
            BrowserDashFragment.Init init = BrowserDashFragment.readInit(snapshot.toFile(), kind);
            // Both products below are bounded by MAX_PRESENTATION_US * Fragment.MAX_TIMESCALE.
            long required = units(expectedDurationUs, init.timescale);
            long allowedEnd = required + units(MAX_END_PAD_US, init.timescale);
            long written = 0, lastSequence = 0, decodeEnd = 0, presentationEnd = 0;

            try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(target,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), BUFFER_BYTES)) {
                long initSize = Files.size(snapshot);
                written = checkedTotal(written, initSize);
                copy(snapshot, 0, initSize, output, cancel, buffer);
                Files.delete(snapshot);

                for (File piece : fragments) {
                    long size = snapshot(piece, snapshot, BrowserDashFragment.MAX_FRAGMENT_BYTES, totalRead, cancel, buffer);
                    totalRead = checkedTotal(totalRead, size);
                    BrowserDashFragment.Fragment parsed = BrowserDashFragment.readFragment(snapshot.toFile(), init);
                    // Decode and presentation intervals must be adjacent. Open GOPs, gaps, cropping,
                    // decode offsets and edit lists are outside the supported staging subset.
                    if (lastSequence != 0 && parsed.sequence != lastSequence + 1
                            || parsed.decodeStart != decodeEnd || parsed.presentationStart != presentationEnd)
                        throw reject(Why.ORDER);
                    if (parsed.decodeStart >= required || parsed.presentationStart >= required
                            || parsed.decodeEnd > allowedEnd || parsed.presentationEnd > allowedEnd)
                        throw reject(Why.COVERAGE);
                    decodeEnd = parsed.decodeEnd;
                    presentationEnd = parsed.presentationEnd;
                    lastSequence = parsed.sequence;

                    // Fragment validation requires default-base-is-moof, a single trun whose
                    // offset lands at mdat payload, and one contiguous/exact mdat. Therefore it
                    // is safe to drop only the preceding styp/sidx and keep moof+mdat verbatim.
                    if (parsed.moofStart < 0 || parsed.moofStart >= parsed.moofEnd
                            || parsed.moofEnd != parsed.mdatStart || parsed.payloadStart <= parsed.mdatStart
                            || parsed.payloadStart >= parsed.end || parsed.end != size)
                        throw reject(Why.RANGE);
                    long length = parsed.end - parsed.moofStart;
                    written = checkedTotal(written, length);
                    copy(snapshot, parsed.moofStart, length, output, cancel, buffer);
                    Files.delete(snapshot);
                }
                if (decodeEnd < required || presentationEnd < required) throw reject(Why.COVERAGE);
                check(cancel);
            }
            if (Files.size(target) != written) throw reject(Why.RANGE);
            check(cancel);
            return new Track(scratch, target.toFile(), init, written, decodeEnd, presentationEnd, expectedCount);
        } catch (IOException | RuntimeException | Error failure) {
            try { cleanup(scratch); }
            catch (IOException cleanupFailure) { failure.addSuppressed(cleanupFailure); }
            throw failure;
        }
    }

    /** Round required coverage upward; a sub-tick duration must not be counted as zero. */
    private static long units(long us, long scale) {
        return (us * scale - 1) / SECOND + 1;
    }

    static long checkedTotal(long already, long next) throws Rejected {
        if (already < 0 || next <= 0 || already >= MAX_TRACK_BYTES || next >= MAX_TRACK_BYTES - already)
            throw reject(Why.LIMIT);
        return already + next;
    }

    /** Snapshot first: validation applies to the very bytes later copied, not a reopened input. */
    private static long snapshot(File source, Path target, long perFileCap, long already, Cancel cancel,
            byte[] buffer) throws IOException {
        check(cancel);
        Path input = source.toPath();
        if (!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS)) throw reject(Why.INPUT);
        long length = Files.size(input);
        if (length == 0) throw reject(Why.INPUT);
        if (length > perFileCap) throw reject(Why.LIMIT);
        checkedTotal(already, length);
        try (InputStream stream = Files.newInputStream(input, LinkOption.NOFOLLOW_LINKS);
                OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            long remaining = length;
            while (remaining > 0) {
                check(cancel);
                int got = stream.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (got <= 0) throw reject(Why.RANGE);
                out.write(buffer, 0, got);
                remaining -= got;
            }
            check(cancel);
            if (stream.read() != -1) throw reject(Why.RANGE);
        }
        if (Files.size(target) != length) throw reject(Why.RANGE);
        return length;
    }

    private static void copy(Path snapshot, long offset, long count, OutputStream out,
            Cancel cancel, byte[] buffer) throws IOException {
        check(cancel);
        try (RandomAccessFile in = new RandomAccessFile(snapshot.toFile(), "r")) {
            long length = in.length();
            if (offset < 0 || count <= 0 || offset > length || count > length - offset)
                throw reject(Why.RANGE);
            in.seek(offset);
            long remaining = count;
            while (remaining > 0) {
                check(cancel);
                int chunk = (int) Math.min(buffer.length, remaining);
                in.readFully(buffer, 0, chunk);
                out.write(buffer, 0, chunk);
                remaining -= chunk;
            }
        }
    }

    private static void check(Cancel cancel) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("DASH staging was interrupted.");
        cancel.check();
    }

    private static void cleanup(Path scratch) throws IOException {
        IOException failure = null;
        for (Path path : new Path[] {scratch.resolve(SNAPSHOT), scratch.resolve(RESULT), scratch}) {
            try { Files.deleteIfExists(path); }
            catch (IOException blocked) {
                if (failure == null) failure = blocked;
                else failure.addSuppressed(blocked);
            }
        }
        if (failure != null) throw failure;
    }

    private static Rejected reject(Why why) { return new Rejected(why); }
}
