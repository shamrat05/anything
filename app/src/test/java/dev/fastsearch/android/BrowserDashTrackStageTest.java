package dev.fastsearch.android;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/** Synthetic private filesystem fixtures. No Android tests, network, or actual media decoding. */
public final class BrowserDashTrackStageTest {
    private static final long ID = 7, SCALE = 1000;
    private static final BrowserDashFragment.Kind VIDEO = BrowserDashFragment.Kind.VIDEO;
    private static final BrowserDashTrackStage.Cancel ACTIVE = () -> {};
    private static int checks;

    public static void main(String[] ignored) throws Exception {
        Path root = Files.createTempDirectory("anything-dash-track-check-");
        Path scratch = Files.createDirectory(root.resolve("scratch"));
        List<Path> sources = new ArrayList<>();
        try {
            byte[] init = BrowserDashFragmentTest.stageInit(ID, SCALE);
            byte[] first = part(ID, 0, 11, 1000, 0, false);
            byte[] second = part(ID, 1000, 12, 1000, 0, false);
            byte[] indexed = part(ID, 0, 11, 1000, 0, true);
            File beginning = fixture(root, sources, init);
            File a = fixture(root, sources, indexed), b = fixture(root, sources, second);
            byte[] baseline = concat(init, first, second);
            Path success;
            try (BrowserDashTrackStage.Track output = render(scratch, beginning, 2_000_000, ACTIVE, a, b)) {
                success = output.file.toPath();
                check(success.startsWith(scratch) && Files.isRegularFile(success));
                check(Arrays.equals(Files.readAllBytes(success), baseline));
                check(output.init.trackId == ID && output.init.timescale == SCALE && output.init.kind == VIDEO);
                check(output.bytes == baseline.length && output.fragments == 2);
                check(output.decodeEnd == 2000 && output.presentationEnd == 2000);
                check(!Files.exists(success.getParent().resolve("piece.bin")));
            }
            check(!Files.exists(success));
            check(empty(scratch));
            check(Arrays.equals(Files.readAllBytes(a.toPath()), indexed));
            check(Arrays.equals(Files.readAllBytes(b.toPath()), second));
            check(Arrays.equals(Files.readAllBytes(beginning.toPath()), init));

            File padded = fixture(root, sources, part(ID, 1000, 12, 1060, 0, false));
            try (BrowserDashTrackStage.Track output = render(scratch, beginning, 1_999_999, ACTIVE, a, padded)) {
                check(output.decodeEnd == 2060 && output.presentationEnd == 2060);
            }
            check(empty(scratch));
            // Stable snapshot even if an app-side producer replaces the bytes of the first input
            // after they were copied; the stage must validate/copy its own snapshot only.
            AtomicBoolean mutated = new AtomicBoolean(false);
            byte[] poison = new byte[indexed.length];
            try (BrowserDashTrackStage.Track output = render(scratch, beginning, 2_000_000, () -> {
                try (Stream<Path> dirs = Files.list(scratch)) {
                    for (Path dir : (Iterable<Path>) dirs::iterator) {
                        Path part = dir.resolve("piece.bin");
                        if (Files.exists(dir.resolve("track.mp4")) && Files.isRegularFile(part)
                                && Files.size(part) == indexed.length && mutated.compareAndSet(false, true)) {
                            Files.write(a.toPath(), poison);
                        }
                    }
                }
            }, a, b)) {
                check(mutated.get());
                check(Arrays.equals(Files.readAllBytes(output.file.toPath()), baseline));
            }
            check(Arrays.equals(Files.readAllBytes(a.toPath()), poison));
            Files.write(a.toPath(), indexed);

            bad(scratch, BrowserDashTrackStage.Why.INPUT, () -> BrowserDashTrackStage.assemble(
                    scratch.toFile(), beginning, Arrays.asList(a, b), VIDEO, 2_000_000, 3, ACTIVE));
            bad(scratch, BrowserDashTrackStage.Why.LIMIT, () -> BrowserDashTrackStage.assemble(
                    scratch.toFile(), beginning, Collections.nCopies(1025, a), VIDEO, 2_000_000, 1025, ACTIVE));
            bad(scratch, BrowserDashTrackStage.Why.INPUT, () -> render(scratch, beginning, 0, ACTIVE, a, b));
            bad(scratch, BrowserDashTrackStage.Why.LIMIT, () -> render(scratch, beginning, 7_200_000_001L, ACTIVE, a, b));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, b, a));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, a));
            File wrongSequence = fixture(root, sources, part(ID, 1000, 13, 1000, 0, false));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, wrongSequence));
            File skippedDecode = fixture(root, sources, part(ID, 1001, 12, 1000, 0, false));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, skippedDecode));
            File beforeDecode = fixture(root, sources, part(ID, 999, 12, 1000, 0, false));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, beforeDecode));
            File shiftedPts = fixture(root, sources, part(ID, 1000, 12, 1000, 1, false));
            bad(scratch, BrowserDashTrackStage.Why.ORDER, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, shiftedPts));
            File excessive = fixture(root, sources, part(ID, 1000, 12, 1251, 0, false));
            bad(scratch, BrowserDashTrackStage.Why.COVERAGE, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, excessive));
            bad(scratch, BrowserDashTrackStage.Why.COVERAGE, () -> render(scratch, beginning, 2_000_001, ACTIVE, a, b));
            bad(scratch, BrowserDashTrackStage.Why.COVERAGE, () -> render(scratch, beginning, 2_000_000, ACTIVE, a));
            bad(scratch, BrowserDashTrackStage.Why.COVERAGE, () -> render(scratch, beginning, 1_000_000, ACTIVE, a, b));
            bad(scratch, BrowserDashTrackStage.Why.INPUT, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, null));
            File absent = root.resolve("not-present.m4s").toFile();
            bad(scratch, BrowserDashTrackStage.Why.INPUT, () -> render(scratch, beginning, 2_000_000, ACTIVE, a, absent));

            File incorrectTrack = fixture(root, sources, part(ID + 1, 1000, 12, 1000, 0, false));
            try (BrowserDashTrackStage.Track wrong = render(scratch, beginning, 2_000_000, ACTIVE, a, incorrectTrack)) {
                throw new AssertionError("Unexpected wrong-track output.");
            } catch (BrowserDashFragment.Rejected failed) {
                check(failed.reason == BrowserDashFragment.Why.TRACK);
            }
            check(empty(scratch));

            AtomicBoolean running = new AtomicBoolean(false);
            try (BrowserDashTrackStage.Track cancelled = render(scratch, beginning, 2_000_000, () -> {
                try (Stream<Path> dirs = Files.list(scratch)) {
                    for (Path dir : (Iterable<Path>) dirs::iterator) {
                        if (Files.exists(dir.resolve("track.mp4")) && Files.exists(dir.resolve("piece.bin"))) {
                            running.set(true);
                            throw new InterruptedIOException("synthetic stage cancellation");
                        }
                    }
                }
            }, a, b)) {
                throw new AssertionError("Unexpected cancelled stage output.");
            } catch (InterruptedIOException expected) { check(running.get()); }
            check(empty(scratch));

            check(BrowserDashTrackStage.checkedTotal(4_999_999_998L, 1) == 4_999_999_999L);
            budget(4_999_999_999L, 1);
            budget(0, Long.MAX_VALUE);
            budget(-1, 1);
            budget(1, 0);
            budget(1, -1);
            check(empty(scratch));
            System.out.println("PASS " + checks + " private DASH track assembly, ordering, and cleanup checks");
        } finally {
            for (Path source : sources) Files.deleteIfExists(source);
            Files.deleteIfExists(scratch);
            Files.deleteIfExists(root);
        }
    }

    private static byte[] part(long id, long start, int sequence, int duration, int offset, boolean indexed) {
        return BrowserDashFragmentTest.stagePiece(id, SCALE, start, sequence, duration, offset, indexed);
    }

    private static BrowserDashTrackStage.Track render(Path scratch, File init, long duration,
            BrowserDashTrackStage.Cancel cancel, File... parts) throws IOException {
        return BrowserDashTrackStage.assemble(scratch.toFile(), init, Arrays.asList(parts), VIDEO, duration,
                parts.length, cancel);
    }

    private static File fixture(Path root, List<Path> fixtures, byte[] payload) throws IOException {
        Path file = Files.createTempFile(root, "input-", ".bin");
        fixtures.add(file);
        Files.write(file, payload);
        return file.toFile();
    }

    private static byte[] concat(byte[] a, byte[] b, byte[] c) {
        byte[] out = Arrays.copyOf(a, a.length + b.length + c.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        System.arraycopy(c, 0, out, a.length + b.length, c.length);
        return out;
    }

    private static boolean empty(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) { return !files.findAny().isPresent(); }
    }

    private interface TryStage { BrowserDashTrackStage.Track run() throws IOException; }

    private static void bad(Path scratch, BrowserDashTrackStage.Why why, TryStage stage) throws IOException {
        try (BrowserDashTrackStage.Track unexpected = stage.run()) {
            throw new AssertionError("Expected rejection " + why);
        } catch (BrowserDashTrackStage.Rejected e) {
            if (e.reason != why) throw new AssertionError("Expected " + why + ", got " + e.reason, e);
            check(true);
        }
        check(empty(scratch));
    }

    private static void budget(long already, long next) throws IOException {
        try { BrowserDashTrackStage.checkedTotal(already, next); }
        catch (BrowserDashTrackStage.Rejected failed) {
            check(failed.reason == BrowserDashTrackStage.Why.LIMIT);
            return;
        }
        throw new AssertionError("Unexpected track budget acceptance.");
    }

    private static void check(boolean test) {
        if (!test) throw new AssertionError("DASH stage assertion " + (checks + 1));
        checks++;
    }
}
