package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Explicit QA seed lane: upload a synthetic, fully and independently verified v1 fixture to one
 * operator-controlled public numeric peer. No listener, discovery, DNS, announce, incoming payload,
 * extension, fallback, history, automatic upload, or partial-download handoff.
 */
final class BrowserTorrentDirectPeerSeederQa {
    private static final int BLOCK = 16 * 1024, MAX_PIECE = 1024 * 1024, MAX_PIECES = 256;
    private static final int MAX_FILES = 32, HIGH_PORT = 49152, MAX_FRAMES = 1024;
    private static final long MAX_PAYLOAD = 8L * 1024 * 1024, REVIEW_MS = 30_000L, SESSION_MS = 20_000L;
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final ScheduledThreadPoolExecutor WATCHDOG = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "AnythingDirectSeedQaDeadline");
        thread.setDaemon(true);
        return thread;
    });
    static { WATCHDOG.setRemoveOnCancelPolicy(true); }

    private BrowserTorrentDirectPeerSeederQa() {}

    static boolean supportsCompleteFixture(BrowserTorrentIntake.Torrent metadata) {
        return metadata != null && !metadata.privateTorrent && metadata.totalLength >= 1
                && metadata.totalLength <= MAX_PAYLOAD && metadata.files.size() <= MAX_FILES
                && metadata.pieceCount >= 1 && metadata.pieceCount <= MAX_PIECES
                && metadata.pieceLength >= 1 && metadata.pieceLength <= MAX_PIECE;
    }

    /** Offline full-payload proof: every v1 piece hash is recomputed on an owned snapshot. */
    static CompletedFixture verifyComplete(Context context, boolean privateWindow, BooleanSupplier liveOptIn,
            BrowserTorrentIntake.Torrent metadata, byte[] completeFixtureInTorrentOrder) throws IOException {
        scope(context, privateWindow, liveOptIn);
        if (!supportsCompleteFixture(metadata) || completeFixtureInTorrentOrder == null
                || completeFixtureInTorrentOrder.length != metadata.totalLength) {
            throw denied("A complete bounded public v1 fixture is required.");
        }
        byte[] copy = completeFixtureInTorrentOrder.clone();
        boolean verified = false;
        try {
            MessageDigest sha = sha1();
            for (int piece = 0; piece < metadata.pieceCount; piece++) {
                if (!allowed(liveOptIn) || Thread.currentThread().isInterrupted()) throw stopped();
                int offset = piece * metadata.pieceLength;
                int count = Math.min(metadata.pieceLength, copy.length - offset);
                if (count <= 0) throw denied("Invalid complete fixture geometry.");
                sha.update(copy, offset, count);
                if (!MessageDigest.isEqual(sha.digest(), metadata.pieceHash(piece)))
                    throw denied("The complete fixture did not match every piece hash.");
            }
            if ((long) metadata.pieceCount * metadata.pieceLength < copy.length)
                throw denied("The complete fixture has unverified trailing data.");
            CompletedFixture proof = new CompletedFixture(metadata, copy);
            verified = true;
            return proof;
        } finally {
            if (!verified) Arrays.fill(copy, (byte) 0);
        }
    }

    /** No socket creation. One manual, controlled numeric high-port peer and one direct Network. */
    static Review review(Context context, boolean privateWindow, BooleanSupplier liveOptIn,
            CompletedFixture complete, byte[] reviewedPeerAddress, int port) throws IOException {
        return review(context, privateWindow, liveOptIn, complete, reviewedPeerAddress, port, null);
    }

    static Review review(Context context, boolean privateWindow, BooleanSupplier liveOptIn,
            CompletedFixture complete, byte[] reviewedPeerAddress, int port, Network expectedNetwork)
            throws IOException {
        Context app = scope(context, privateWindow, liveOptIn);
        if (complete == null || !complete.hasData() || port < HIGH_PORT || port > 65535)
            throw denied("Review a complete fixture and one controlled public high-port peer.");
        BrowserTorrentTransferCoordinator.Endpoint exact =
                BrowserTorrentTransferCoordinator.Endpoint.publicTcp(reviewedPeerAddress, port);
        byte[] binary = exact.copyAddress();
        InetAddress ip = binary.length == 16 ? Inet6Address.getByAddress(null, binary, -1)
                : InetAddress.getByAddress(binary);
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        Network network = cm == null ? null : cm.getActiveNetwork();
        if (expectedNetwork != null && !expectedNetwork.equals(network))
            throw denied("The exact displayed Android network changed.");
        direct(cm, network);
        return new Review(app, cm, network, exact, ip, complete, liveOptIn);
    }

    enum Consent { UPLOAD_VERIFIED_SYNTHETIC_FIXTURE_TO_THIS_ONE_PEER }

    static Permit approve(Review reviewed, Consent approval, boolean operatorConfirmedPeerAndFixture)
            throws IOException {
        if (reviewed == null || !operatorConfirmedPeerAndFixture
                || approval != Consent.UPLOAD_VERIFIED_SYNTHETIC_FIXTURE_TO_THIS_ONE_PEER)
            throw denied("Separate explicit upload approval for the exact peer and fixture is required.");
        reviewed.current();
        if (!reviewed.complete.hasData() || !reviewed.approved.compareAndSet(false, true))
            throw denied("The approved fixture or exact review is already used.");
        return new Permit(reviewed);
    }

    /** Upload only after direct approval, full hash proof, current network and exact peer handshake. */
    static UploadResult seedOnce(Permit permit) throws IOException {
        if (permit == null || permit.revoked.get() || !permit.used.compareAndSet(false, true))
            throw denied("Upload approval was missing, cancelled or already used.");
        Review review = permit.review;
        review.current();
        if (!ACTIVE.compareAndSet(false, true)) throw denied("A separate QA seed is active.");
        byte[] payload = null;
        ScheduledFuture<?> watch = null;
        Progress progress = new Progress();
        long until = Math.min(review.expires, SystemClock.elapsedRealtime() + SESSION_MS);
        try {
            permit.check(until);
            payload = review.complete.take();
            if (payload == null) throw denied("This verified complete fixture was already consumed.");
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                permit.attach(socket);
                watch = WATCHDOG.scheduleWithFixedDelay(() -> {
                    try { permit.check(until); }
                    catch (IOException | RuntimeException unavailable) { permit.cancel(); }
                }, 0, 100, TimeUnit.MILLISECONDS);
                permit.check(until);
                review.network.bindSocket(socket);
                permit.check(until);
                int timeout = (int) Math.min(3_000L, Math.max(1L, until - SystemClock.elapsedRealtime()));
                socket.connect(new InetSocketAddress(review.numeric, review.peer.port), timeout);
                if (!review.numeric.equals(socket.getInetAddress()) || review.peer.port != socket.getPort())
                    throw denied("Connected peer did not match the exact approved endpoint.");
                socket.setTcpNoDelay(true);
                permit.check(until);
                long nanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                        Math.max(0L, until - SystemClock.elapsedRealtime()));
                serve(socket, nanos, until, permit, review.complete.torrent, payload, progress);
                boolean full = progress.completedBytes == payload.length;
                return new UploadResult(progress.completedBytes, full, !full && progress.startedPayload);
            }
        } catch (IOException | RuntimeException halted) {
            if (progress.startedPayload)
                return new UploadResult(progress.completedBytes, false, true);
            if (halted instanceof IOException) throw (IOException) halted;
            throw denied("The exact QA seed route could not be verified.");
        } finally {
            if (watch != null) watch.cancel(false);
            permit.cancel();
            if (payload != null) Arrays.fill(payload, (byte) 0);
            ACTIVE.set(false);
        }
    }

    private static void serve(Socket socket, long nanos, long until, Permit permit,
            BrowserTorrentIntake.Torrent torrent, byte[] verified, Progress progress) throws IOException {
        DataInputStream in = new DataInputStream(new BrowserTorrentLoopbackReceiver.DeadlineInput(socket, nanos));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        permit.check(until);
        BrowserTorrentLoopbackReceiver.handshake(in, out,
                BrowserTorrentLoopbackReceiver.decodeHash(torrent.infoHashHex));
        permit.check(until);
        byte[] bits = new byte[(torrent.pieceCount + 7) / 8];
        for (int i = 0; i < torrent.pieceCount; i++) bits[i / 8] |= (byte) (0x80 >>> (i % 8));
        out.writeInt(bits.length + 1);
        out.writeByte(5);
        out.write(bits);
        out.flush();
        BitSet sent = new BitSet(torrent.pieceCount * (MAX_PIECE / BLOCK));
        boolean unchoked = false, first = true;
        for (int frame = 0; frame < MAX_FRAMES; frame++) {
            permit.check(until);
            final int size;
            try { size = in.readInt(); }
            catch (EOFException peerClosed) { return; }
            if (size == 0) continue;
            if (size < 1 || size > 33) throw denied("Unexpected receive-only request frame size.");
            int id = in.readUnsignedByte();
            boolean firstMessage = first;
            first = false;
            if (id == 5) {
                if (!firstMessage || size != bits.length + 1) throw denied("Invalid peer bitfield.");
                byte[] remoteBits = new byte[bits.length];
                in.readFully(remoteBits); // Availability hint only; never requests data.
                continue;
            }
            if (id == 4) {
                if (size != 5) throw denied("Invalid peer have frame.");
                int index = in.readInt();
                if (index < 0 || index >= torrent.pieceCount) throw denied("Invalid peer availability.");
                continue;
            }
            if (id == 2 || id == 3) {
                if (size != 1) throw denied("Invalid interest frame.");
                if (id == 3) return;
                if (!unchoked) {
                    permit.check(until);
                    out.writeInt(1);
                    out.writeByte(1);
                    out.flush();
                    unchoked = true;
                }
                continue;
            }
            if (id != 6 || size != 13 || !unchoked)
                throw denied("Uploads require one exact approved BEP 3 request.");
            int piece = in.readInt(), offset = in.readInt(), count = in.readInt();
            if (piece < 0 || piece >= torrent.pieceCount || offset < 0 || offset % BLOCK != 0
                    || count < 1 || count > BLOCK || offset >= torrent.pieceLength) {
                throw denied("Peer requested an invalid fixture block.");
            }
            int start = piece * torrent.pieceLength;
            int pieceSize = Math.min(torrent.pieceLength, verified.length - start);
            if (offset >= pieceSize || count != Math.min(BLOCK, pieceSize - offset)
                    || count > verified.length - progress.completedBytes) {
                throw denied("Peer exceeded the exact complete fixture or byte budget.");
            }
            int slot = piece * (MAX_PIECE / BLOCK) + offset / BLOCK;
            if (sent.get(slot)) throw denied("A repeated upload request is not allowed.");
            permit.check(until);
            // Once a block write starts a problem may leave partial bytes with the approved peer.
            progress.startedPayload = true;
            out.writeInt(9 + count);
            out.writeByte(7);
            out.writeInt(piece);
            out.writeInt(offset);
            out.write(verified, start + offset, count);
            out.flush();
            progress.completedBytes += count;
            sent.set(slot);
            if (progress.completedBytes == verified.length) return;
        }
        throw denied("The direct fixture upload reached its frame limit.");
    }

    static final class CompletedFixture implements AutoCloseable {
        private final BrowserTorrentIntake.Torrent torrent;
        private final AtomicReference<byte[]> owned;

        private CompletedFixture(BrowserTorrentIntake.Torrent torrent, byte[] verified) {
            this.torrent = torrent;
            owned = new AtomicReference<>(verified);
        }

        private boolean hasData() { return owned.get() != null; }
        private byte[] take() { return owned.getAndSet(null); }

        @Override public void close() {
            byte[] remaining = take();
            if (remaining != null) Arrays.fill(remaining, (byte) 0);
        }
    }

    static final class Review {
        final String numericPeer, infoHash, disclosure;
        final long verifiedBytes;
        private final Context app;
        private final ConnectivityManager cm;
        private final Network network;
        private final BrowserTorrentTransferCoordinator.Endpoint peer;
        private final InetAddress numeric;
        private final CompletedFixture complete;
        private final BooleanSupplier liveOptIn;
        private final AtomicBoolean approved = new AtomicBoolean();
        private final long expires = SystemClock.elapsedRealtime() + REVIEW_MS;

        private Review(Context app, ConnectivityManager cm, Network network,
                BrowserTorrentTransferCoordinator.Endpoint peer, InetAddress numeric,
                CompletedFixture complete, BooleanSupplier liveOptIn) {
            this.app = app; this.cm = cm; this.network = network; this.peer = peer; this.numeric = numeric;
            this.complete = complete; this.liveOptIn = liveOptIn;
            numericPeer = peer.numericLabel;
            infoHash = complete.torrent.infoHashHex;
            verifiedBytes = complete.torrent.totalLength;
            disclosure = "Upload only the complete verified fixture (" + verifiedBytes + " bytes maximum)"
                    + " to this exact controlled peer " + numericPeer + " on the reviewed direct Android network."
                    + " The peer sees your network address, v1 hash, and one-use peer ID and can keep bytes"
                    + " it receives. No listener, resuming, or other peer.";
        }

        long expiresAt() { return expires; }

        private void current() throws IOException {
            scope(app, false, liveOptIn);
            if (SystemClock.elapsedRealtime() >= expires) throw stopped();
            direct(cm, network);
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean(), revoked = new AtomicBoolean();
        private final AtomicReference<Socket> socket = new AtomicReference<>();

        private Permit(Review review) { this.review = review; }

        void cancel() {
            revoked.set(true);
            BrowserPublicTls.shut(socket.getAndSet(null));
        }

        private void attach(Socket socket) throws IOException {
            if (!this.socket.compareAndSet(null, socket)) throw denied("The upload already owns a socket.");
            if (revoked.get()) {
                BrowserPublicTls.shut(this.socket.getAndSet(null));
                throw stopped();
            }
        }

        private void check(long until) throws IOException {
            if (revoked.get() || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= until) throw stopped();
            review.current();
            if (revoked.get() || SystemClock.elapsedRealtime() >= until) throw stopped();
        }
    }

    private static final class Progress {
        long completedBytes;
        boolean startedPayload;
    }

    static final class UploadResult {
        /** Bytes in completed send calls, not evidence of what the peer saved. */
        final long completedSendBytes;
        final boolean fullByteBudgetSent;
        final boolean partialDeliveryPossible;

        private UploadResult(long completedSendBytes, boolean fullByteBudgetSent, boolean partialDeliveryPossible) {
            this.completedSendBytes = completedSendBytes;
            this.fullByteBudgetSent = fullByteBudgetSent;
            this.partialDeliveryPossible = partialDeliveryPossible;
        }
    }

    private static Context scope(Context supplied, boolean privateWindow, BooleanSupplier gate)
            throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (Looper.myLooper() == Looper.getMainLooper() || !BuildConfig.DEBUG
                || !BuildConfig.TORRENT_FIXTURE_LAB || !qa.equals(BuildConfig.APPLICATION_ID)
                || supplied == null || !qa.equals(supplied.getPackageName()) || Build.VERSION.SDK_INT < 29
                || privateWindow || !allowed(gate)) throw denied("Separate regular debug QA upload opt-in required.");
        Context app = supplied.getApplicationContext();
        if (app == null || !qa.equals(app.getPackageName())) throw denied("QA application context unavailable.");
        return app;
    }

    private static boolean allowed(BooleanSupplier gate) {
        try { return gate != null && gate.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static void direct(ConnectivityManager cm, Network network) throws IOException {
        if (cm == null || network == null || !network.equals(cm.getActiveNetwork())) throw stopped();
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        LinkProperties links = cm.getLinkProperties(network);
        if (caps == null || links == null || links.getHttpProxy() != null
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || !network.equals(cm.getActiveNetwork())) throw stopped();
    }

    private static MessageDigest sha1() throws IOException {
        try { return MessageDigest.getInstance("SHA-1"); }
        catch (NoSuchAlgorithmException unavailable) { throw denied("Fixture verification unavailable."); }
    }

    private static IOException denied(String detail) { return new IOException(detail); }
    private static InterruptedIOException stopped() { return new InterruptedIOException("Exact QA upload ended."); }
}
