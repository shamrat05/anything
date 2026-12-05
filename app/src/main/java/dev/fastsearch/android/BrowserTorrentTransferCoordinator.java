package dev.fastsearch.android;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Receive-only v1 lifecycle policy. This class has no Android, sockets, discovery, disk paths,
 * publication, uploads, persistence or restart. An independently reviewed runtime must bind its
 * own network/endpoint, enforce receive-only wire behavior, and confine its private staging.
 */
final class BrowserTorrentTransferCoordinator {
    private static final long REVIEW_MS = 30_000L, RUN_MS = 10 * 60_000L;
    private static final int MAX_PIECE_BYTES = 4 * 1024 * 1024, MAX_PIECES = 65_536;
    private static final int MAX_SELECTED_FILES = 128;
    private static final long MAX_TRANSFER_BYTES = 1024L * 1024 * 1024;
    private final Object lock = new Object();
    private final LongSupplier monotonicMillis;
    private final RoutePolicy policy;
    private boolean enabled;
    private long generation;
    private Job active;
    private int workers, pendingRevocations;

    BrowserTorrentTransferCoordinator(LongSupplier monotonicMillis, RoutePolicy policy) {
        this.monotonicMillis = Objects.requireNonNull(monotonicMillis);
        this.policy = Objects.requireNonNull(policy);
    }

    /** Must not perform network I/O. Reject changed network/policy before any subsequent socket use. */
    interface RoutePolicy {
        void requireCurrent(Endpoint endpoint, NetworkKey network) throws IOException;
    }

    /** Adapters must also independently close blocking calls on abort and enforce network deadlines. */
    interface Gate {
        void check() throws IOException;
        long remainingMillis() throws IOException;
    }

    /**
     * Only exact numeric endpoint/hash/network of plan. The adapter must never upload, announce,
     * resolve DNS, open listeners or fall back, and must check Gate before and after blocking I/O.
     * A partially opened session must be cleaned by the adapter if open throws.
     */
    interface Receiver {
        PieceSession open(Selection approved, Gate gate) throws IOException;
    }

    interface PieceSession {
        /** Return exactly the requested complete v1 piece. No speculative/payload upload channel. */
        byte[] read(PieceRequest requested, Gate gate) throws IOException;
        /** Idempotent, nonblocking revocation; safe concurrently with read. */
        void close();
    }

    /** Create a private transaction, never a publicly discoverable item. No file export here. */
    interface VerifiedSink {
        Stage openPrivate(Selection approved, Gate gate) throws IOException;
    }

    interface Stage {
        /**
         * Store one already verified selected span. No unrelated bytes are supplied. A compliant
         * sink must keep files inaccessible outside the transaction and honor the supplied gate.
         */
        void writeVerified(VerifiedSpan span, Gate gate) throws IOException;
        /** Complete private staging only; not payment, sharing, Downloads publication, or export. */
        void sealPrivate(Gate gate) throws IOException;
        /** Idempotent, prompt revocation of these staged files; safe concurrently with write/seal. */
        void discard();
    }

    enum Consent { RECEIVE_ONCE_FROM_REVIEWED_ENDPOINT_WITHOUT_UPLOAD }
    enum State { CLAIMED, RECEIVING, VERIFYING, VERIFIED_PRIVATE, CANCELLED, FAILED }

    void setEnabled(boolean on) {
        Resources obsolete = null;
        synchronized (lock) {
            if (on == enabled) return;
            enabled = on;
            generation++;
            if (!on && active != null) obsolete = stopLocked(active, State.CANCELLED);
        }
        release(obsolete);
    }

    /**
     * Review never starts work. Both the exact selected payload bytes and the full-piece network
     * requirement are available for disclosure because pieces can straddle unselected files.
     */
    Review review(BrowserTorrentIntake.Torrent verifiedMetadata, Endpoint exactEndpoint,
            NetworkKey exactNetwork, int[] selectedIndices) throws IOException {
        if (exactEndpoint == null || exactNetwork == null) throw denied("Review one route first.");
        long observed;
        synchronized (lock) {
            if (!enabled) throw denied("Torrent receive is switched off.");
            observed = generation;
        }
        Selection selection = Selection.create(verifiedMetadata, exactEndpoint, exactNetwork,
                selectedIndices);
        policy.requireCurrent(exactEndpoint, exactNetwork);
        synchronized (lock) {
            if (!enabled || observed != generation) throw stopped();
            return new Review(this, observed, after(now(), REVIEW_MS), selection);
        }
    }

    Permit approve(Review review, Consent consent) throws IOException {
        if (review == null || review.owner != this
                || consent != Consent.RECEIVE_ONCE_FROM_REVIEWED_ENDPOINT_WITHOUT_UPLOAD)
            throw denied("Explicit approval of the exact receive-only review is required.");
        policy.requireCurrent(review.selection.endpoint, review.selection.network);
        synchronized (lock) {
            if (!enabled || review.generation != generation || expired(review.until) || review.approved)
                throw denied("That review expired, was already approved, or was revoked.");
            review.approved = true;
            return new Permit(this, review);
        }
    }

    /** Retrying claim with the same permit returns the same job; never creates a second operation. */
    Job claim(Permit permit) throws IOException {
        if (permit == null || permit.owner != this) throw denied("No receive-only approval.");
        synchronized (lock) {
            if (permit.job != null) return permit.job;
            requireClaimable(permit);
        }
        policy.requireCurrent(permit.review.selection.endpoint, permit.review.selection.network);
        synchronized (lock) {
            if (permit.job != null) return permit.job;
            requireClaimable(permit);
            Job job = new Job(this, permit.review);
            permit.job = job;
            active = job;
            return job;
        }
    }

    private void requireClaimable(Permit permit) throws IOException {
        if (!enabled || permit.review.generation != generation || expired(permit.review.until))
            throw denied("Receive-only approval expired or was revoked.");
        if (active != null || workers != 0 || pendingRevocations != 0)
            throw denied("Another private receive is still owned by the coordinator or closing.");
    }

    /**
     * Execute the claimed job at most once, synchronously on the caller's worker. Successful
     * completion leaves only a revocable sealed private stage; caller must schedule revocation
     * at deadline/route loss and must use separate policy before any public handoff.
     */
    State execute(Job job, Receiver receiver, VerifiedSink sink) throws IOException {
        own(job);
        Objects.requireNonNull(receiver);
        Objects.requireNonNull(sink);
        synchronized (lock) {
            if (job.state != State.CLAIMED) return job.state;
            if (!enabled || active != job || job.generation != generation || expired(job.startUntil)) {
                stopLocked(job, State.CANCELLED); // No resources are attached before execution.
                return job.state;
            }
            job.runUntil = after(now(), RUN_MS);
            job.state = State.RECEIVING;
            workers++;
        }
        JobGate gate = new JobGate(job);
        try {
            gate.check();
            Stage stage = sink.openPrivate(job.selection, gate);
            if (stage == null) throw denied("Private verification stage was unavailable.");
            attach(job, stage);
            gate.check();
            PieceSession session = receiver.open(job.selection, gate);
            if (session == null) throw denied("Receive-only session was unavailable.");
            attach(job, session);
            MessageDigest digest = sha1();
            long covered = 0;
            for (int index = job.selection.required.nextSetBit(0); index >= 0;
                    index = job.selection.required.nextSetBit(index + 1)) {
                gate.check();
                PieceRequest request = job.selection.request(index);
                byte[] response = session.read(request, gate);
                gate.check();
                if (response == null || response.length != request.length)
                    throw denied("Wrong verified-piece length.");
                byte[] stable = response.clone();
                try {
                    if (!MessageDigest.isEqual(digest.digest(stable),
                            job.selection.metadata.pieceHash(index)))
                        throw denied("A v1 piece did not match its reviewed hash.");
                    covered += writeSelected(stage, job.selection, request, stable, gate);
                } finally {
                    Arrays.fill(stable, (byte) 0);
                }
            }
            closeReceiver(job, session);
            if (covered != job.selection.selectedBytes)
                throw denied("Private output coverage did not match reviewed selected files.");
            gate.check();
            synchronized (lock) {
                checkLocal(job);
                job.state = State.VERIFYING;
            }
            stage.sealPrivate(gate);
            gate.check();
            synchronized (lock) {
                checkLocal(job);
                job.state = State.VERIFIED_PRIVATE;
                return job.state;
            }
        } catch (IOException | RuntimeException failure) {
            terminate(job, failure instanceof InterruptedIOException
                    ? State.CANCELLED : State.FAILED);
            throw failure;
        } finally {
            // A fatal adapter/interpreter failure must also revoke partial staged output.
            try {
                if (isUnfinished(job)) terminate(job, State.FAILED);
            } finally {
                synchronized (lock) { workers--; }
            }
        }
    }

    void cancel(Job job) { own(job); terminate(job, State.CANCELLED); }

    /** Runtime calls this on a deadline or listening policy callback; it never restarts a job. */
    void revokeExpiredOrChanged() {
        Job snapshot;
        synchronized (lock) { snapshot = active; }
        if (snapshot == null) return;
        try { new JobGate(snapshot).check(); }
        catch (IOException | RuntimeException lost) { terminate(snapshot, State.CANCELLED); }
    }

    /** Returns no data, handles, or paths, only a summary while the private result remains live. */
    VerifiedReceipt verifiedSummary(Job job) {
        own(job);
        synchronized (lock) {
            if (active != job || job.state != State.VERIFIED_PRIVATE || !enabled) return null;
        }
        try { new JobGate(job).check(); }
        catch (IOException | RuntimeException lost) {
            terminate(job, State.CANCELLED);
            return null;
        }
        synchronized (lock) {
            return active == job && enabled && job.state == State.VERIFIED_PRIVATE
                    && !expired(job.runUntil) ? new VerifiedReceipt(job.selection) : null;
        }
    }

    State state(Job job) {
        own(job);
        synchronized (lock) { return job.state; }
    }

    private static long writeSelected(Stage stage, Selection selection, PieceRequest request,
            byte[] piece, Gate gate) throws IOException {
        long coverage = 0;
        long pieceEnd = request.offset + request.length;
        for (SelectedFile file : selection.files) {
            long from = Math.max(request.offset, file.streamOffset);
            long to = Math.min(pieceEnd, file.streamOffset + file.length);
            if (from >= to) continue;
            gate.check();
            VerifiedSpan span = new VerifiedSpan(file.index, from - file.streamOffset,
                    Arrays.copyOfRange(piece, (int) (from - request.offset), (int) (to - request.offset)));
            try {
                stage.writeVerified(span, gate);
                coverage += to - from;
            } finally {
                span.invalidate();
            }
        }
        return coverage;
    }

    private void attach(Job job, Stage stage) throws IOException {
        boolean attached = false;
        try {
            synchronized (lock) {
                checkLocal(job);
                job.stage = stage;
                attached = true;
            }
        } finally {
            if (!attached) discardQuietly(stage);
        }
    }

    private void attach(Job job, PieceSession session) throws IOException {
        boolean attached = false;
        try {
            synchronized (lock) {
                checkLocal(job);
                job.session = session;
                attached = true;
            }
        } finally {
            if (!attached) closeQuietly(session);
        }
    }

    private void closeReceiver(Job job, PieceSession expected) {
        synchronized (lock) {
            if (job.session != expected) return;
            job.session = null;
        }
        closeQuietly(expected);
    }

    private boolean isUnfinished(Job job) {
        synchronized (lock) { return job.state == State.RECEIVING || job.state == State.VERIFYING; }
    }

    private void terminate(Job job, State terminal) {
        final Resources obsolete;
        synchronized (lock) { obsolete = stopLocked(job, terminal); }
        release(obsolete);
    }

    private Resources stopLocked(Job job, State terminal) {
        if (job.state == State.CANCELLED || job.state == State.FAILED) return null;
        Resources resources = job.session == null && job.stage == null
                ? null : new Resources(job.session, job.stage);
        if (resources != null) pendingRevocations++;
        job.session = null;
        job.stage = null;
        job.state = terminal;
        if (active == job) active = null;
        return resources;
    }

    private void release(Resources resources) {
        if (resources == null) return;
        try {
            try { closeQuietly(resources.session); }
            finally { discardQuietly(resources.stage); }
        } finally {
            synchronized (lock) { pendingRevocations--; }
        }
    }

    private static void closeQuietly(PieceSession session) {
        if (session != null) try { session.close(); } catch (RuntimeException ignored) {}
    }

    private static void discardQuietly(Stage stage) {
        if (stage != null) try { stage.discard(); } catch (RuntimeException ignored) {}
    }

    private void checkLocal(Job job) throws InterruptedIOException {
        long until = job.state == State.CLAIMED ? job.startUntil : job.runUntil;
        if (Thread.currentThread().isInterrupted() || !enabled || active != job
                || job.generation != generation || job.state == State.CANCELLED
                || job.state == State.FAILED || expired(until)) throw stopped();
    }

    private void own(Job job) {
        if (job == null || job.owner != this) throw new IllegalArgumentException("Unowned torrent job.");
    }

    private final class JobGate implements Gate {
        final Job job;
        JobGate(Job job) { this.job = job; }

        @Override public void check() throws IOException {
            synchronized (lock) { checkLocal(job); }
            try { policy.requireCurrent(job.selection.endpoint, job.selection.network); }
            catch (IOException | RuntimeException changed) { throw stopped(); }
            synchronized (lock) { checkLocal(job); }
        }

        @Override public long remainingMillis() throws IOException {
            check();
            synchronized (lock) {
                checkLocal(job);
                return Math.max(1, (job.state == State.CLAIMED ? job.startUntil : job.runUntil) - now());
            }
        }
    }

    static final class Endpoint {
        private final byte[] ip;
        final int port;
        final String numericLabel;

        private Endpoint(InetAddress address, int port) {
            ip = address.getAddress();
            this.port = port;
            String host = address.getHostAddress();
            numericLabel = (ip.length == 16 ? "[" + host + "]" : host) + ":" + port;
        }

        /** Binary only: no DNS, aliases, scopes, IPv4-mapped translation or host-name fallback. */
        static Endpoint publicTcp(byte[] numeric, int port) throws IOException {
            if (numeric == null || (numeric.length != 4 && numeric.length != 16) || port < 1024
                    || port > 65535) throw denied("A numeric public TCP endpoint is required.");
            byte[] stable = numeric.clone();
            InetAddress address = stable.length == 16 ? Inet6Address.getByAddress(null, stable, -1)
                    : InetAddress.getByAddress(stable);
            if (!BrowserDownloadProtocol.publicAddress(address))
                throw denied("The proposed peer is not a public address.");
            int a = stable[0] & 255, b = stable[1] & 255, c = stable[2] & 255;
            if ((stable.length == 4 && a == 192 && ((b == 31 && c == 196) || (b == 52 && c == 193)
                    || (b == 175 && c == 48))) || (stable.length == 16 && a == 0x26 && b == 0x20 && c == 0
                    && (stable[3] & 255) == 0x4f && (stable[4] & 255) == 0x80 && stable[5] == 0))
                throw denied("A special-purpose address cannot be the approved peer.");
            return new Endpoint(address, port);
        }

        byte[] copyAddress() { return ip.clone(); }
    }

    /** Opaque in-process key supplied by the independently vetted network binder, never a secret. */
    static final class NetworkKey {
        final String value;

        NetworkKey(String exactId) {
            if (exactId == null || !exactId.matches("[A-Za-z0-9._-]{1,96}"))
                throw new IllegalArgumentException("Invalid opaque runtime network binding key.");
            value = exactId;
        }

        @Override public boolean equals(Object other) {
            return other instanceof NetworkKey && value.equals(((NetworkKey) other).value);
        }
        @Override public int hashCode() { return value.hashCode(); }
    }

    static final class SelectedFile {
        final int index;
        final long length;
        final List<String> path;
        private final long streamOffset;

        private SelectedFile(int index, BrowserTorrentIntake.FileEntry metadata) {
            this.index = index;
            length = metadata.length;
            path = Collections.unmodifiableList(new ArrayList<>(metadata.path));
            streamOffset = metadata.offset;
        }
    }

    static final class Selection {
        final String infoHash;
        final Endpoint endpoint;
        final NetworkKey network;
        final List<SelectedFile> files;
        final long selectedBytes, fullPieceBytes;
        private final BrowserTorrentIntake.Torrent metadata;
        private final BitSet required;

        private Selection(BrowserTorrentIntake.Torrent metadata, Endpoint endpoint, NetworkKey network,
                List<SelectedFile> files, BitSet required, long selected, long requested) {
            this.metadata = metadata;
            this.endpoint = endpoint;
            this.network = network;
            this.files = Collections.unmodifiableList(files);
            this.required = required;
            infoHash = metadata.infoHashHex;
            selectedBytes = selected;
            fullPieceBytes = requested;
        }

        private static Selection create(BrowserTorrentIntake.Torrent torrent, Endpoint endpoint,
                NetworkKey network, int[] indices) throws IOException {
            if (torrent == null || torrent.privateTorrent || !torrent.infoHashHex.matches("[0-9a-f]{40}")
                    || torrent.totalLength <= 0 || torrent.pieceLength < 1
                    || torrent.pieceLength > MAX_PIECE_BYTES || torrent.pieceCount < 1
                    || torrent.pieceCount > MAX_PIECES || indices == null || indices.length < 1
                    || indices.length > Math.min(MAX_SELECTED_FILES, torrent.files.size()))
                throw denied("The reviewed metadata or exact file selection exceeds receive limits.");
            int[] exact = indices.clone();
            Arrays.sort(exact);
            BitSet pieces = new BitSet(torrent.pieceCount);
            List<SelectedFile> files = new ArrayList<>();
            long retained = 0;
            int previous = -1;
            for (int index : exact) {
                if (index <= previous || index >= torrent.files.size())
                    throw denied("Invalid or duplicate selected file index.");
                previous = index;
                BrowserTorrentIntake.FileEntry entry = torrent.files.get(index);
                if (entry.offset < 0 || entry.offset > torrent.totalLength || entry.length < 0
                        || entry.length > torrent.totalLength - entry.offset
                        || entry.length > MAX_TRANSFER_BYTES - retained)
                    throw denied("Selected bytes exceed the private receive limits.");
                retained += entry.length;
                files.add(new SelectedFile(index, entry));
                if (entry.length == 0) continue;
                long first = entry.offset / torrent.pieceLength;
                long last = (entry.offset + entry.length - 1) / torrent.pieceLength;
                if (first < 0 || last >= torrent.pieceCount) throw denied("Invalid selected-piece range.");
                pieces.set((int) first, (int) last + 1);
            }
            if (retained == 0 || pieces.isEmpty()) throw denied("No selected payload.");
            long requested = 0;
            for (int index = pieces.nextSetBit(0); index >= 0; index = pieces.nextSetBit(index + 1)) {
                long part = size(torrent, index);
                if (part <= 0 || part > MAX_TRANSFER_BYTES - requested)
                    throw denied("Full-piece transport bytes exceed the receive limit.");
                requested += part;
            }
            return new Selection(torrent, endpoint, network, files, pieces, retained, requested);
        }

        private PieceRequest request(int index) {
            return new PieceRequest(index, (long) index * metadata.pieceLength,
                    (int) size(metadata, index));
        }

        private static long size(BrowserTorrentIntake.Torrent torrent, int index) {
            return Math.min(torrent.pieceLength, torrent.totalLength - (long) index * torrent.pieceLength);
        }
    }

    static final class PieceRequest {
        final int index, length;
        final long offset;
        private PieceRequest(int index, long offset, int length) {
            this.index = index; this.offset = offset; this.length = length;
        }
    }

    static final class VerifiedSpan {
        final int fileIndex;
        final long fileOffset;
        private final byte[] data;
        private boolean valid = true;
        private VerifiedSpan(int index, long offset, byte[] bytes) {
            fileIndex = index; fileOffset = offset; data = bytes;
        }

        /** The sink owns its copy and must keep it private, confined and revocable. */
        synchronized byte[] copyBytes() {
            if (!valid) throw new IllegalStateException("Verified span no longer active.");
            return data.clone();
        }

        private synchronized void invalidate() { valid = false; Arrays.fill(data, (byte) 0); }
    }

    static final class Review {
        final Selection selection;
        private final BrowserTorrentTransferCoordinator owner;
        private final long generation, until;
        private boolean approved;
        private Review(BrowserTorrentTransferCoordinator owner, long generation, long until,
                Selection selection) {
            this.owner = owner; this.generation = generation; this.until = until; this.selection = selection;
        }
    }

    static final class Permit {
        private final BrowserTorrentTransferCoordinator owner;
        private final Review review;
        private Job job;
        private Permit(BrowserTorrentTransferCoordinator owner, Review review) {
            this.owner = owner; this.review = review;
        }
    }

    static final class Job {
        private final BrowserTorrentTransferCoordinator owner;
        private final Selection selection;
        private final long generation, startUntil;
        private long runUntil;
        private State state = State.CLAIMED;
        private PieceSession session;
        private Stage stage;
        private Job(BrowserTorrentTransferCoordinator owner, Review review) {
            this.owner = owner; selection = review.selection;
            generation = review.generation; startUntil = review.until;
        }
    }

    static final class VerifiedReceipt {
        final String infoHash;
        final List<SelectedFile> files;
        final long bytes;
        private VerifiedReceipt(Selection selection) {
            infoHash = selection.infoHash; files = selection.files; bytes = selection.selectedBytes;
        }
    }

    private static final class Resources {
        final PieceSession session;
        final Stage stage;
        Resources(PieceSession session, Stage stage) { this.session = session; this.stage = stage; }
    }

    private long now() { return monotonicMillis.getAsLong(); }
    private boolean expired(long until) { return now() >= until; }
    private static long after(long time, long delta) {
        return time > Long.MAX_VALUE - delta ? Long.MAX_VALUE : time + delta;
    }
    private static MessageDigest sha1() throws IOException {
        try { return MessageDigest.getInstance("SHA-1"); }
        catch (NoSuchAlgorithmException unavailable) { throw denied("v1 piece verification unavailable."); }
    }
    private static InterruptedIOException stopped() {
        return new InterruptedIOException("Torrent receive switched off, cancelled, expired or lost its route.");
    }
    private static IOException denied(String message) { return new IOException(message); }
}
