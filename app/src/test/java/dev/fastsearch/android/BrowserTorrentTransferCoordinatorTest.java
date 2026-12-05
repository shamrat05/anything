package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Consent;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Endpoint;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Gate;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Job;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.NetworkKey;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Permit;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.PieceRequest;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.PieceSession;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Review;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Selection;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.Stage;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.State;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.VerifiedReceipt;
import dev.fastsearch.android.BrowserTorrentTransferCoordinator.VerifiedSpan;

/** Synthetic Java host acceptance. Fake in-memory transport and storage only; no sockets or files. */
public final class BrowserTorrentTransferCoordinatorTest {
    private static final byte[] FIXTURE = ascii("abcdefghijk");
    private static final NetworkKey ROUTE = new NetworkKey("host-fake-route");
    private static final Consent ACCEPT = Consent.RECEIVE_ONCE_FROM_REVIEWED_ENDPOINT_WITHOUT_UPLOAD;
    private static int checks;

    public static void main(String[] ignored) throws Exception {
        approvalReplayAndVerifiedSelectedBoundary();
        rejectsCorruptUnselectedBoundaryByte();
        optOutDuringDeliveryRevokesSelection();
        networkChangeBeforeSealRevokesSelection();
        networkChangeAfterSealRevokesReceipt();
        offWhileOpenDisposesReturnedSession();
        expiryAndGenerationRejectUnusedApproval();
        System.out.println("Receive-only transfer coordinator host acceptance: " + checks + " checks.");
    }

    private static void approvalReplayAndVerifiedSelectedBoundary() throws Exception {
        Lab lab = new Lab();
        rejects(lab::review, "feature starts off");
        lab.controller.setEnabled(true);
        Review reviewed = lab.review();
        check(reviewed.selection.selectedBytes == 5 && reviewed.selection.fullPieceBytes == 8,
                "full pieces include only the necessary adjacent bytes");
        check(reviewed.selection.files.size() == 1
                && reviewed.selection.files.get(0).index == 1
                && reviewed.selection.files.get(0).path.equals(Arrays.asList("fixture", "middle.bin")),
                "exact file path and selection are captured");
        Permit approved = lab.controller.approve(reviewed, ACCEPT);
        rejects(() -> lab.controller.approve(reviewed, ACCEPT), "same review cannot be approved twice");
        Job job = lab.controller.claim(approved);
        check(job == lab.controller.claim(approved), "claim is idempotent for the same permit");
        check(lab.transport.opens == 0 && lab.sink.opens == 0, "review, approval and claim perform no I/O");

        check(lab.run(job) == State.VERIFIED_PRIVATE, "complete receive seals only the private result");
        check(lab.run(job) == State.VERIFIED_PRIVATE && lab.transport.opens == 1 && lab.sink.opens == 1,
                "execution replay does not reopen transport or sink");
        check(lab.transport.pieces.equals(Arrays.asList(0, 1))
                && lab.transport.pieceLengths.equals(Arrays.asList(4, 4)),
                "only exact full pieces intersecting selection were requested");
        check(lab.transport.closes == 1 && lab.sink.seals == 1,
                "receiver closes before the private result is available");
        check(lab.sink.fileIndexes.equals(Arrays.asList(1, 1))
                && lab.sink.offsets.equals(Arrays.asList(0L, 1L)),
                "exact selected file offsets across the piece boundary");
        check(Arrays.equals(lab.sink.contents(), ascii("defgh")),
                "private sink receives only selected slices, never neighbor bytes");
        check(lab.sink.spanAfterCallback != null, "fake sink inspected an ephemeral verified span");
        try {
            lab.sink.spanAfterCallback.copyBytes();
            throw new AssertionError("Expired span still exposes bytes");
        } catch (IllegalStateException expected) { checks++; }

        VerifiedReceipt receipt = lab.controller.verifiedSummary(job);
        check(receipt != null && receipt.bytes == 5 && receipt.files.size() == 1
                && receipt.files.get(0).index == 1 && receipt.infoHash.equals(reviewed.selection.infoHash),
                "summary matches reviewed selection and hash");
        lab.controller.cancel(job);
        check(lab.controller.state(job) == State.CANCELLED && lab.controller.verifiedSummary(job) == null
                && lab.sink.discards == 1 && lab.sink.contents().length == 0,
                "cancel revokes and clears the sealed private result");
    }

    private static void rejectsCorruptUnselectedBoundaryByte() throws Exception {
        Lab lab = new Lab();
        Job job = lab.approveAndClaim();
        lab.transport.corruptFirstPiece = true; // Mutate a byte in left.bin, not in selected middle.bin.
        rejects(() -> lab.run(job), "whole-piece verification rejects corruption in an unselected neighbor");
        check(lab.controller.state(job) == State.FAILED && lab.sink.fileIndexes.isEmpty()
                && lab.sink.seals == 0 && lab.sink.discards == 1 && lab.transport.closes == 1
                && lab.controller.verifiedSummary(job) == null,
                "corrupt piece never reaches private stage and exact resources close once");
    }

    private static void optOutDuringDeliveryRevokesSelection() throws Exception {
        Lab lab = new Lab();
        lab.controller.setEnabled(true);
        ApprovalPair pair = lab.claimReviewed();
        lab.sink.onWrite = () -> lab.controller.setEnabled(false);
        rejects(() -> lab.run(pair.job), "master-off stops a running job");
        check(lab.controller.state(pair.job) == State.CANCELLED
                && lab.sink.fileIndexes.equals(Collections.singletonList(1)) && lab.sink.contents().length == 0
                && lab.sink.discards == 1 && lab.transport.closes == 1
                && lab.controller.verifiedSummary(pair.job) == null && lab.sink.seals == 0,
                "master-off discards partial stage and closes one transport");
        rejects(lab::review, "master remains off until explicitly re-enabled");
        lab.controller.setEnabled(true);
        check(lab.controller.claim(pair.permit) == pair.job && lab.run(pair.job) == State.CANCELLED
                && lab.transport.opens == 1, "re-enabling does not revive a consumed permit");
    }

    private static void networkChangeBeforeSealRevokesSelection() throws Exception {
        Lab lab = new Lab();
        Job job = lab.approveAndClaim();
        lab.sink.onSeal = () -> lab.routeAvailable = false;
        rejects(() -> lab.run(job), "Network can change while the sink attempts a private seal");
        check(lab.controller.state(job) == State.CANCELLED && lab.sink.seals == 1
                && lab.sink.discards == 1 && lab.sink.contents().length == 0
                && lab.controller.verifiedSummary(job) == null,
                "a stale route cannot retain a private result after seal");
    }

    private static void networkChangeAfterSealRevokesReceipt() throws Exception {
        Lab lab = new Lab();
        Job job = lab.approveAndClaim();
        check(lab.run(job) == State.VERIFIED_PRIVATE && lab.controller.verifiedSummary(job) != null,
                "fixture sealed before route change");
        lab.routeAvailable = false;
        lab.controller.revokeExpiredOrChanged();
        check(lab.controller.state(job) == State.CANCELLED && lab.controller.verifiedSummary(job) == null
                && lab.sink.discards == 1 && lab.transport.closes == 1,
                "network loss revokes a sealed result without a second receiver close");
    }

    private static void offWhileOpenDisposesReturnedSession() throws Exception {
        Lab lab = new Lab();
        Job job = lab.approveAndClaim();
        lab.transport.onOpen = () -> lab.controller.setEnabled(false);
        rejects(() -> lab.run(job), "master-off can race an opening transport");
        check(lab.controller.state(job) == State.CANCELLED && lab.transport.opens == 1
                && lab.transport.closes == 1 && lab.transport.pieces.isEmpty()
                && lab.sink.discards == 1 && lab.controller.verifiedSummary(job) == null,
                "session returned after revocation is closed, never used or leaked");
    }

    private static void expiryAndGenerationRejectUnusedApproval() throws Exception {
        Lab lab = new Lab();
        lab.controller.setEnabled(true);
        Review expired = lab.review();
        lab.clock.addAndGet(30_001);
        rejects(() -> lab.controller.approve(expired, ACCEPT), "old review expires before approval");

        Permit unclaimed = lab.controller.approve(lab.review(), ACCEPT);
        lab.controller.setEnabled(false);
        lab.controller.setEnabled(true);
        rejects(() -> lab.controller.claim(unclaimed), "toggling off invalidates an unclaimed approval");
        Job idle = lab.approveAndClaim();
        lab.clock.addAndGet(30_001);
        check(lab.run(idle) == State.CANCELLED && lab.transport.opens == 0 && lab.sink.opens == 0,
                "expired claimed job does not open either I/O adapter");
    }

    private static final class Lab {
        final AtomicLong clock = new AtomicLong(10_000);
        final Endpoint point;
        final BrowserTorrentIntake.Torrent torrent;
        final BrowserTorrentTransferCoordinator controller;
        final FakeTransport transport = new FakeTransport();
        final FakeSink sink = new FakeSink();
        boolean routeAvailable = true;

        Lab() throws Exception {
            // Binary address object only; no socket, DNS, requests, network setup or filesystem.
            point = Endpoint.publicTcp(new byte[] {8, 8, 4, 4}, 51000);
            torrent = metainfo();
            controller = new BrowserTorrentTransferCoordinator(clock::get,
                    (candidate, network) -> {
                        if (!routeAvailable || candidate != point || !ROUTE.equals(network))
                            throw new IOException("Fake route changed.");
                    });
        }

        Review review() throws IOException {
            return controller.review(torrent, point, ROUTE, new int[] {1});
        }

        ApprovalPair claimReviewed() throws IOException {
            Permit permit = controller.approve(review(), ACCEPT);
            return new ApprovalPair(permit, controller.claim(permit));
        }

        Job approveAndClaim() throws IOException {
            controller.setEnabled(true);
            return claimReviewed().job;
        }

        State run(Job job) throws IOException {
            return controller.execute(job, transport, sink);
        }
    }

    private static final class ApprovalPair {
        final Permit permit;
        final Job job;
        ApprovalPair(Permit permit, Job job) { this.permit = permit; this.job = job; }
    }

    private static final class FakeTransport implements BrowserTorrentTransferCoordinator.Receiver {
        final List<Integer> pieces = new ArrayList<>(), pieceLengths = new ArrayList<>();
        int opens, closes;
        boolean corruptFirstPiece;
        Runnable onOpen = () -> {};

        @Override public PieceSession open(Selection approved, Gate gate) throws IOException {
            gate.check();
            opens++;
            onOpen.run();
            return new PieceSession() {
                boolean closed;

                @Override public byte[] read(PieceRequest request, Gate expectedGate) throws IOException {
                    if (closed || expectedGate != gate) throw new IOException("Closed or wrong fake gate.");
                    gate.check();
                    pieces.add(request.index);
                    pieceLengths.add(request.length);
                    byte[] bytes = Arrays.copyOfRange(FIXTURE, (int) request.offset,
                            (int) request.offset + request.length);
                    if (corruptFirstPiece && request.index == 0) bytes[0] ^= 1;
                    return bytes;
                }

                @Override public void close() {
                    if (closed) throw new AssertionError("Receiver was closed twice.");
                    closed = true;
                    closes++;
                }
            };
        }
    }

    private static final class FakeSink implements BrowserTorrentTransferCoordinator.VerifiedSink {
        int opens, seals, discards;
        final List<Integer> fileIndexes = new ArrayList<>();
        final List<Long> offsets = new ArrayList<>();
        final List<byte[]> privateSpans = new ArrayList<>();
        Runnable onWrite = () -> {}, onSeal = () -> {};
        VerifiedSpan spanAfterCallback;

        @Override public Stage openPrivate(Selection approved, Gate gate) throws IOException {
            gate.check();
            opens++;
            return new Stage() {
                boolean discarded;

                @Override public void writeVerified(VerifiedSpan span, Gate sameGate) throws IOException {
                    if (discarded || sameGate != gate) throw new IOException("Fake stage revoked.");
                    gate.check();
                    spanAfterCallback = span;
                    fileIndexes.add(span.fileIndex);
                    offsets.add(span.fileOffset);
                    privateSpans.add(span.copyBytes());
                    onWrite.run();
                }

                @Override public void sealPrivate(Gate sameGate) throws IOException {
                    if (discarded || sameGate != gate) throw new IOException("Fake stage revoked.");
                    gate.check();
                    seals++;
                    onSeal.run();
                }

                @Override public void discard() {
                    if (discarded) throw new AssertionError("Stage was discarded twice.");
                    discarded = true;
                    discards++;
                    for (byte[] span : privateSpans) Arrays.fill(span, (byte) 0);
                    privateSpans.clear();
                }
            };
        }

        byte[] contents() {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (byte[] span : privateSpans) bytes.write(span, 0, span.length);
            return bytes.toByteArray();
        }
    }

    private static BrowserTorrentIntake.Torrent metainfo() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-1");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        append(bytes, ascii("d4:infod5:filesl"));
        append(bytes, file(3, "left.bin"));
        append(bytes, file(5, "middle.bin"));
        append(bytes, file(3, "right.bin"));
        append(bytes, ascii("e4:name7:fixture12:piece lengthi4e6:pieces60:"));
        for (int offset = 0; offset < FIXTURE.length; offset += 4)
            append(bytes, digest.digest(Arrays.copyOfRange(FIXTURE, offset, Math.min(offset + 4, FIXTURE.length))));
        append(bytes, ascii("ee"));
        return BrowserTorrentIntake.readTorrent(bytes.toByteArray());
    }

    private static byte[] file(int length, String path) {
        return ascii("d6:lengthi" + length + "e4:pathl" + path.length() + ":" + path + "ee");
    }

    private static void append(ByteArrayOutputStream output, byte[] bytes) {
        output.write(bytes, 0, bytes.length);
    }

    private static byte[] ascii(String input) { return input.getBytes(StandardCharsets.US_ASCII); }

    private interface Operation { void run() throws IOException; }

    private static void rejects(Operation work, String description) throws IOException {
        try {
            work.run();
            throw new AssertionError("Expected rejection: " + description);
        } catch (IOException expected) {
            checks++;
        }
    }

    private static void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++;
    }

    private BrowserTorrentTransferCoordinatorTest() {}
}
