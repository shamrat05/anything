package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Build;
import android.os.SystemClock;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Complete-receipt-only bridge for both separately consented seed QA screens. */
final class BrowserTorrentReceivedSeedQa {
    private static final long RECEIPT_MS = 90_000L;
    private final long expires = SystemClock.elapsedRealtime() + RECEIPT_MS;
    private final BrowserTorrentIntake.Torrent torrent;
    private final ReadOriginal readOriginal;
    private final BooleanSupplier liveSource, claimable, claimSource;
    private final AtomicBoolean consumed = new AtomicBoolean();

    private interface ReadOriginal {
        byte[] read(int index, BrowserDownloadProtocol.Gate gate) throws IOException;
    }

    private BrowserTorrentReceivedSeedQa(BrowserTorrentIntake.Torrent torrent, ReadOriginal readOriginal,
            BooleanSupplier liveSource, BooleanSupplier claimable, BooleanSupplier claimSource) {
        this.torrent = torrent;
        this.readOriginal = readOriginal;
        this.liveSource = liveSource; this.claimable = claimable; this.claimSource = claimSource;
    }

    static BrowserTorrentReceivedSeedQa captureSealed(BrowserTorrentReceiveRuntime.SeedSource source) {
        if (source == null || !source.available()
                || !BrowserTorrentDirectPeerSeederQa.supportsCompleteFixture(source.torrent)) return null;
        return new BrowserTorrentReceivedSeedQa(source.torrent, source::copyOriginal,
                source::live, source::available, source::claim);
    }

    static BrowserTorrentReceivedSeedQa capture(BrowserTorrentIntake.Torrent torrent,
            BrowserTorrentPublicPeerReceiveQa.PeerReview review,
            BrowserTorrentPublicPeerReceiveQa.Received received) {
        if (!BrowserTorrentDirectPeerSeederQa.supportsCompleteFixture(torrent)
                || review == null || received == null || !torrent.infoHashHex.equals(review.infoHash)
                || review.selectedBytes != torrent.totalLength) return null;
        int count = torrent.files.size();
        if (count == 0 || review.selectedIndices.size() != count
                || received.fileIndices.size() != count || review.selectedFiles.size() != count) return null;
        long offset = 0;
        for (int index = 0; index < count; index++) {
            BrowserTorrentIntake.FileEntry file = torrent.files.get(index);
            if (review.selectedIndices.get(index) != index || received.fileIndices.get(index) != index
                    || review.selectedFiles.get(index) != file || file.offset != offset
                    || file.length < 0 || file.length > torrent.totalLength - offset) return null;
            offset += file.length;
        }
        return offset == torrent.totalLength
                ? new BrowserTorrentReceivedSeedQa(torrent, (index, gate) -> {
                    gate.check();
                    return received.copySelectedFile(index);
                }, () -> true, () -> true, () -> true) : null;
    }

    boolean fresh() { return !consumed.get() && timeValid() && claimable.getAsBoolean(); }

    String fixtureLabel() {
        return torrent.files.size() + " original files, " + torrent.totalLength + " bytes";
    }

    private boolean timeValid() {
        return SystemClock.elapsedRealtime() < expires && liveSource.getAsBoolean();
    }

    Attempt reviewDestination(Context app, BooleanSupplier live, String ip, String port)
            throws IOException {
        if (!fresh() || live == null || !live.getAsBoolean()
                || ip == null || !ip.matches("[0-9A-Fa-f:.]{2,45}")
                || port == null || !port.matches("[0-9]{1,5}")) {
            throw new IOException("Fresh exact QA fixture and numeric endpoint are required.");
        }
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Seed QA requires Android 10 or newer.");
        byte[] address = InetAddresses.parseNumericAddress(ip).getAddress();
        BrowserTorrentTransferCoordinator.Endpoint endpoint =
                BrowserTorrentTransferCoordinator.Endpoint.publicTcp(address, Integer.parseInt(port));
        if (endpoint.port < 49152) throw new IOException("A controlled high TCP port is required.");
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        Network pinned = cm == null ? null : cm.getActiveNetwork();
        LinkProperties route = pinned == null ? null : cm.getLinkProperties(pinned);
        if (route == null || route.getHttpProxy() != null || !pinned.equals(cm.getActiveNetwork()))
            throw new IOException("No exact direct Android network is available.");
        return new Attempt(app, live, cm, pinned, route, endpoint);
    }

    final class Attempt implements AutoCloseable {
        private final Context app;
        private final BooleanSupplier live;
        private final ConnectivityManager cm;
        private final Network pinned;
        private final LinkProperties route;
        private final BrowserTorrentTransferCoordinator.Endpoint endpoint;
        private final AtomicBoolean closed = new AtomicBoolean(), preparing = new AtomicBoolean();
        private final AtomicReference<BrowserTorrentDirectPeerSeederQa.CompletedFixture> proof =
                new AtomicReference<>();
        private volatile BrowserTorrentDirectPeerSeederQa.Review exactReview;
        private volatile long reviewDeadline = Long.MAX_VALUE;

        private Attempt(Context app, BooleanSupplier live, ConnectivityManager cm, Network pinned,
                LinkProperties route, BrowserTorrentTransferCoordinator.Endpoint endpoint) {
            this.app = app; this.live = live; this.cm = cm; this.pinned = pinned;
            this.route = route; this.endpoint = endpoint;
        }

        String networkLabel() { return "Android network handle " + pinned.getNetworkHandle(); }

        private boolean current() {
            try {
                return !closed.get() && timeValid()
                        && SystemClock.elapsedRealtime() < reviewDeadline
                        && live.getAsBoolean() && pinned.equals(cm.getActiveNetwork())
                        && route.equals(cm.getLinkProperties(pinned))
                        && pinned.equals(cm.getActiveNetwork());
            } catch (RuntimeException unavailable) {
                return false;
            }
        }

        void revokeIfStale() {
            if (!current()) close();
        }

        BrowserTorrentDirectPeerSeederQa.Review verifyOffline() throws IOException {
            if (!fresh() || !current() || !preparing.compareAndSet(false, true)) {
                throw new IOException("The complete QA receive result is unavailable.");
            }
            byte[] ordered = new byte[Math.toIntExact(torrent.totalLength)];
            boolean prepared = false;
            try {
                int offset = 0;
                for (int index = 0; index < torrent.files.size(); index++) {
                    if (!current() || Thread.currentThread().isInterrupted()) {
                        throw new IOException("Complete fixture review cancelled.");
                    }
                    byte[] file = readOriginal.read(index, () -> {
                        if (!current() || !fresh() || Thread.currentThread().isInterrupted())
                            throw new IOException("Complete fixture review cancelled.");
                    });
                    try {
                        if (torrent.files.get(index).offset != offset
                                || file.length != torrent.files.get(index).length
                                || file.length > ordered.length - offset) {
                            throw new IOException("A complete exact-length receive result is required.");
                        }
                        System.arraycopy(file, 0, ordered, offset, file.length);
                        offset += file.length;
                    } finally {
                        Arrays.fill(file, (byte) 0);
                    }
                }
                if (offset != ordered.length || !fresh() || !current())
                    throw new IOException("Incomplete or expired QA fixture.");
                BrowserTorrentDirectPeerSeederQa.CompletedFixture completed =
                        BrowserTorrentDirectPeerSeederQa.verifyComplete(app, false, this::current,
                                torrent, ordered);
                proof.set(completed);
                if (!current()) throw new IOException("Fixture review has expired.");
                BrowserTorrentDirectPeerSeederQa.Review result =
                        BrowserTorrentDirectPeerSeederQa.review(app, false, this::current, completed,
                                endpoint.copyAddress(), endpoint.port, pinned);
                if (!current()) throw new IOException("Exact QA seed route changed.");
                reviewDeadline = result.expiresAt();
                exactReview = result;
                prepared = true;
                return result;
            } finally {
                Arrays.fill(ordered, (byte) 0);
                if (!prepared) close();
            }
        }

        BrowserTorrentDirectPeerSeederQa.Permit approve(BrowserTorrentDirectPeerSeederQa.Review review,
                boolean operatorConfirmedSyntheticFixtureAndPeer) throws IOException {
            if (!current() || proof.get() == null || review == null || review != exactReview
                    || !operatorConfirmedSyntheticFixtureAndPeer) {
                throw new IOException("Fresh explicit approval for this fixture and peer is required.");
            }
            BrowserTorrentDirectPeerSeederQa.Permit permit = BrowserTorrentDirectPeerSeederQa.approve(review,
                    BrowserTorrentDirectPeerSeederQa.Consent.UPLOAD_VERIFIED_SYNTHETIC_FIXTURE_TO_THIS_ONE_PEER,
                    true);
            if (!consumed.compareAndSet(false, true) || !claimSource.getAsBoolean() || !current()) {
                permit.cancel();
                close();
                throw new IOException("This complete QA receive result has already been used or expired.");
            }
            return permit;
        }

        @Override public void close() {
            closed.set(true);
            exactReview = null;
            BrowserTorrentDirectPeerSeederQa.CompletedFixture completed = proof.getAndSet(null);
            if (completed != null) completed.close();
        }
    }
}
