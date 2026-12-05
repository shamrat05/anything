package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional debug-only receive path for one controlled public test peer and bounded v1 fixture.
 * Tracker and peer permissions are separate; an external peer is never auto-selected or retried.
 * No listener, DNS for the peer, peer discovery, extensions, uploads, disk writes or publication.
 */
final class BrowserTorrentPublicPeerReceiveQa {
    private static final long CANDIDATES_TTL = 90_000L, REVIEW_TTL = 30_000L;
    private static final long RECEIVE_LIMIT = 20_000L, CONNECT_LIMIT = 3_000L;
    private static final int MIN_PEER_PORT = 49152; // Controlled fixtures only; no arbitrary service probes.
    private static final AtomicBoolean ACTIVE_RECEIVE = new AtomicBoolean();

    private BrowserTorrentPublicPeerReceiveQa() {}

    /** Offline; intentionally no API that accepts an arbitrary decoder Result as tracker evidence. */
    static TrackerReview reviewTracker(Context context, boolean privateMode, boolean labEnabled,
            String exactTracker, byte[] metainfo) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (metainfo == null || metainfo.length < 1 || metainfo.length > 32 * 1024)
            throw denied("A bounded synthetic v1 fixture is required.");
        byte[] stable = metainfo.clone();
        BrowserTorrentIntake.Torrent torrent;
        try {
            torrent = BrowserTorrentIntake.readTorrent(stable);
        } catch (BrowserTorrentIntake.Rejected rejected) {
            throw denied("Invalid v1 fixture.");
        }
        if (torrent.privateTorrent || torrent.totalLength <= 0
                || torrent.totalLength > BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES
                || torrent.files.size() > 32 || torrent.pieceCount < 1 || torrent.pieceCount > 256
                || torrent.pieceLength > 1024 * 1024) {
            throw denied("Unsupported public QA fixture geometry.");
        }
        BrowserTorrentTrackerRequestQa.Review reviewed =
                BrowserTorrentTrackerRequestQa.review(context, privateMode, labEnabled, exactTracker, stable);
        if (!torrent.infoHashHex.equals(reviewed.infoHash))
            throw denied("Fixture identity did not match the tracker review.");
        return new TrackerReview(torrent, reviewed);
    }

    static TrackerPermit approveTracker(Context context, boolean privateMode, boolean labEnabled,
            TrackerReview review, boolean explicitlyApproved, boolean confirmedOwnCompatibleFixture)
            throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (review == null) throw denied("Review the exact tracker first.");
        BrowserTorrentTrackerRequestQa.Permit permit = BrowserTorrentTrackerRequestQa.approve(context,
                privateMode, labEnabled, review.tracker, explicitlyApproved, confirmedOwnCompatibleFixture);
        return new TrackerPermit(review, permit);
    }

    /** Off the UI thread. No public peer traffic; result carries the exact queried fixture identity. */
    static Candidates findCandidates(Context context, boolean privateMode, boolean labEnabled,
            TrackerPermit permit) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (permit == null) throw denied("A reviewed tracker approval is required.");
        BrowserTorrentCompactTrackerResponse.Result result =
                BrowserTorrentTrackerRequestQa.fetchOnce(context, privateMode, labEnabled, permit.internal);
        return new Candidates(permit.review.fixture, result);
    }

    /** Select one tracker-returned endpoint by exact list position and review before approving. */
    static PeerReview reviewPeer(Context context, boolean privateMode, boolean labEnabled,
            Candidates candidates, int chosenPosition, int[] selectedFiles, boolean sequential)
            throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (candidates == null || elapsed() >= candidates.expires
                || chosenPosition < 0 || chosenPosition >= candidates.peers.size()) {
            throw denied("Pick one fresh tracker-returned QA endpoint.");
        }
        BrowserTorrentCompactTrackerResponse.Endpoint endpoint = candidates.peers.get(chosenPosition);
        InetAddress address = numericGlobalAddress(endpoint);
        BrowserTorrentIntake.Torrent torrent = candidates.fixture;
        if (selectedFiles == null || selectedFiles.length < 1 || selectedFiles.length > torrent.files.size())
            throw denied("Select at least one reviewed fixture file.");
        int[] indices = selectedFiles.clone();
        Arrays.sort(indices);
        final BrowserTorrentPiecePlan plan;
        try {
            plan = new BrowserTorrentPiecePlan(torrent, indices);
        } catch (IllegalArgumentException invalid) {
            throw denied("Invalid selected files or fixture piece plan.");
        }
        if (plan.requiredPieces().isEmpty()) throw denied("Selected files have no payload.");
        List<Integer> indexList = new ArrayList<>();
        List<BrowserTorrentIntake.FileEntry> files = new ArrayList<>();
        long bytes = 0;
        for (int index : indices) {
            BrowserTorrentIntake.FileEntry file = torrent.files.get(index);
            indexList.add(index);
            files.add(file);
            bytes += file.length;
        }
        ConnectivityManager connectivity = manager(context);
        Network network = connectivity == null ? null : connectivity.getActiveNetwork();
        requireNetwork(connectivity, network);
        return new PeerReview(candidates, endpoint, address, network, plan, indexList, files,
                bytes, sequential);
    }

    enum Consent { CONNECT_ONCE_TO_CONTROLLED_PEER_RECEIVE_ONLY }

    static PeerPermit approvePeer(Context context, boolean privateMode, boolean labEnabled,
            PeerReview review, Consent consent, boolean operatorConfirmedPeer) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (review == null || consent != Consent.CONNECT_ONCE_TO_CONTROLLED_PEER_RECEIVE_ONLY
                || !operatorConfirmedPeer || elapsed() >= review.expires) {
            throw denied("One explicit approval for the exact operator-controlled peer is required.");
        }
        requireNetwork(manager(context), review.network);
        if (!review.approved.compareAndSet(false, true)) throw denied("Peer review was already approved.");
        return new PeerPermit(review);
    }

    /** Off the UI thread. Caller cancels on close/dismiss/private-mode or switch-off. */
    static Received receiveOnce(Context context, boolean privateMode, boolean labEnabled,
            PeerPermit permit) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (Looper.myLooper() == Looper.getMainLooper()) throw denied("Use a QA worker thread.");
        if (permit == null || permit.cancelled.get() || elapsed() >= permit.review.expires
                || !permit.used.compareAndSet(false, true)) {
            throw denied("The peer approval expired, was cancelled, or was already used.");
        }
        if (!ACTIVE_RECEIVE.compareAndSet(false, true)) throw denied("A QA receive is already in progress.");

        ScheduledExecutorService timer = null;
        PeerReview review = permit.review;
        long until = Math.min(review.expires, elapsed() + RECEIVE_LIMIT);
        Map<Integer, byte[]> outputs = new LinkedHashMap<>();
        try {
            permit.check(until);
            ConnectivityManager connectivity = manager(context);
            requireNetwork(connectivity, review.network);
            InetAddress ip = numericGlobalAddress(review.peer);
            if (!review.address.equals(ip)) throw denied("Approved peer identity changed.");
            for (int i = 0; i < review.selectedIndices.size(); i++) {
                outputs.put(review.selectedIndices.get(i),
                        new byte[Math.toIntExact(review.selectedFiles.get(i).length)]);
            }
            timer = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "AnythingPublicPeerQaDeadline");
                thread.setDaemon(true);
                return thread;
            });
            try (Socket socket = new Socket(Proxy.NO_PROXY)) {
                permit.attach(socket);
                timer.schedule(() -> BrowserPublicTls.shut(socket), Math.max(0L, until - elapsed()),
                        TimeUnit.MILLISECONDS);
                permit.check(until);
                requireNetwork(connectivity, review.network);
                review.network.bindSocket(socket);
                permit.check(until);
                int connectTimeout = (int) Math.min(CONNECT_LIMIT, Math.max(1L, until - elapsed()));
                socket.connect(new InetSocketAddress(ip, review.peer.port), connectTimeout);
                if (!ip.equals(socket.getInetAddress()) || socket.getPort() != review.peer.port)
                    throw denied("Connected endpoint did not match the approved peer.");
                socket.setTcpNoDelay(true);
                requireNetwork(connectivity, review.network);
                permit.check(until);
                long readDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                        Math.max(0L, until - elapsed()));
                BrowserTorrentLoopbackReceiver.receiveConnected(socket, review.infoHash,
                        review.candidates.fixture.pieceCount, review.plan, outputs, review.sequential,
                        readDeadline);
                permit.check(until);
                requireNetwork(connectivity, review.network);
                return new Received(outputs);
            }
        } catch (SecurityException rejected) {
            wipe(outputs);
            throw denied("Android did not grant the QA peer route.");
        } catch (IOException | RuntimeException failure) {
            wipe(outputs);
            throw failure;
        } finally {
            if (timer != null) timer.shutdownNow();
            BrowserPublicTls.shut(permit.active.getAndSet(null));
            ACTIVE_RECEIVE.set(false);
        }
    }

    static final class TrackerReview {
        final String trackerUrl, infoHash, disclosure;
        private final BrowserTorrentIntake.Torrent fixture;
        private final BrowserTorrentTrackerRequestQa.Review tracker;

        private TrackerReview(BrowserTorrentIntake.Torrent fixture,
                BrowserTorrentTrackerRequestQa.Review tracker) {
            this.fixture = fixture;
            this.tracker = tracker;
            trackerUrl = tracker.trackerUrl;
            infoHash = tracker.infoHash;
            disclosure = tracker.disclosure;
        }
    }

    static final class TrackerPermit {
        private final TrackerReview review;
        private final BrowserTorrentTrackerRequestQa.Permit internal;
        private TrackerPermit(TrackerReview review, BrowserTorrentTrackerRequestQa.Permit internal) {
            this.review = review;
            this.internal = internal;
        }
        void cancel() { internal.cancel(); }
    }

    static final class Candidates {
        final String infoHash;
        final List<String> labels;
        private final BrowserTorrentIntake.Torrent fixture;
        private final List<BrowserTorrentCompactTrackerResponse.Endpoint> peers;
        private final long expires = elapsed() + CANDIDATES_TTL;

        private Candidates(BrowserTorrentIntake.Torrent fixture,
                BrowserTorrentCompactTrackerResponse.Result result) {
            this.fixture = fixture;
            infoHash = fixture.infoHashHex;
            List<BrowserTorrentCompactTrackerResponse.Endpoint> allowed = new ArrayList<>();
            List<String> descriptions = new ArrayList<>();
            for (BrowserTorrentCompactTrackerResponse.Endpoint endpoint : result.candidates) {
                if (endpoint.port < MIN_PEER_PORT) continue;
                allowed.add(endpoint);
                descriptions.add(endpoint.displayLabel());
            }
            peers = Collections.unmodifiableList(allowed);
            labels = Collections.unmodifiableList(descriptions);
        }
    }

    static final class PeerReview {
        final String infoHash, endpointLabel, disclosure;
        final List<Integer> selectedIndices;
        final List<BrowserTorrentIntake.FileEntry> selectedFiles;
        final long selectedBytes;
        final boolean sequential;
        private final Candidates candidates;
        private final BrowserTorrentCompactTrackerResponse.Endpoint peer;
        private final InetAddress address;
        private final Network network;
        private final BrowserTorrentPiecePlan plan;
        private final AtomicBoolean approved = new AtomicBoolean();
        private final long expires;

        private PeerReview(Candidates candidates, BrowserTorrentCompactTrackerResponse.Endpoint peer,
                InetAddress address, Network network, BrowserTorrentPiecePlan plan,
                List<Integer> indices, List<BrowserTorrentIntake.FileEntry> files,
                long selectedBytes, boolean sequential) {
            this.candidates = candidates;
            this.peer = peer;
            this.address = address;
            this.network = network;
            this.plan = plan;
            this.selectedBytes = selectedBytes;
            this.sequential = sequential;
            expires = Math.min(candidates.expires, elapsed() + REVIEW_TTL);
            selectedIndices = Collections.unmodifiableList(new ArrayList<>(indices));
            selectedFiles = Collections.unmodifiableList(new ArrayList<>(files));
            infoHash = candidates.infoHash;
            endpointLabel = peer.displayLabel();
            disclosure = "Connect once to " + endpointLabel + " for v1 hash " + infoHash
                    + ". The peer can see your public IP, hash and a one-use peer ID. "
                    + "Retain only verified selected file bytes; no upload, seeding or fallback.";
        }
    }

    static final class PeerPermit {
        private final PeerReview review;
        private final AtomicBoolean used = new AtomicBoolean(), cancelled = new AtomicBoolean();
        private final AtomicReference<Socket> active = new AtomicReference<>();

        private PeerPermit(PeerReview review) { this.review = review; }

        void cancel() {
            cancelled.set(true);
            BrowserPublicTls.shut(active.getAndSet(null));
        }

        private void attach(Socket socket) throws IOException {
            if (!active.compareAndSet(null, socket)) throw denied("Only one peer socket is allowed.");
            if (cancelled.get()) {
                BrowserPublicTls.shut(active.getAndSet(null));
                throw denied("Peer approval was cancelled.");
            }
        }

        private void check(long deadline) throws InterruptedIOException {
            if (cancelled.get() || elapsed() >= deadline || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("QA peer receive cancelled or expired.");
        }
    }

    static final class Received {
        final List<Integer> fileIndices;
        private final Map<Integer, byte[]> privateBytes;

        private Received(Map<Integer, byte[]> owned) {
            privateBytes = Collections.unmodifiableMap(new LinkedHashMap<>(owned));
            fileIndices = Collections.unmodifiableList(new ArrayList<>(owned.keySet()));
        }

        byte[] copySelectedFile(int selectedIndex) {
            byte[] bytes = privateBytes.get(selectedIndex);
            if (bytes == null) throw new IllegalArgumentException("File was not selected.");
            return bytes.clone();
        }
    }

    private static InetAddress numericGlobalAddress(BrowserTorrentCompactTrackerResponse.Endpoint endpoint)
            throws IOException {
        if (endpoint == null || endpoint.port < MIN_PEER_PORT || endpoint.port > 65535)
            throw denied("Only high ports on the controlled fixture peer are supported.");
        byte[] ip = endpoint.numericBytes();
        InetAddress address = ip.length == 16 ? Inet6Address.getByAddress(null, ip, -1)
                : InetAddress.getByAddress(ip);
        if (!BrowserDownloadProtocol.publicAddress(address))
            throw denied("The exact approved numeric address is not public.");
        return address;
    }

    private static void wipe(Map<Integer, byte[]> outputs) {
        for (byte[] bytes : outputs.values()) Arrays.fill(bytes, (byte) 0);
    }

    private static ConnectivityManager manager(Context context) {
        return context.getSystemService(ConnectivityManager.class);
    }

    private static void requireNetwork(ConnectivityManager manager, Network pinned) throws IOException {
        NetworkCapabilities capabilities = manager == null || pinned == null
                ? null : manager.getNetworkCapabilities(pinned);
        LinkProperties links = manager == null || pinned == null ? null : manager.getLinkProperties(pinned);
        if (capabilities == null || !pinned.equals(manager.getActiveNetwork())
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || links == null || links.getHttpProxy() != null) {
            throw denied("QA requires the same validated direct Android network.");
        }
    }

    private static void requireLab(Context context, boolean privateMode, boolean labEnabled)
            throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (!BuildConfig.DEBUG || !qa.equals(BuildConfig.APPLICATION_ID) || context == null
                || !qa.equals(context.getPackageName()) || privateMode || !labEnabled) {
            throw denied("Public peer access is disabled outside the regular opt-in QA app.");
        }
    }

    private static long elapsed() { return SystemClock.elapsedRealtime(); }
    private static IOException denied(String message) { return new IOException(message); }
}
