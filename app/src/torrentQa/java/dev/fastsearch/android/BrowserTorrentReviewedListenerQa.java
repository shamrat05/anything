package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Isolated unregistered listener-candidate review bridge. Construction and offline review do not
 * load a library or create a socket. Native preparation binds an inert candidate; a
 * separately approved arm uses the exact revocable native owner. No tracker or accept loop.
 */
final class BrowserTorrentReviewedListenerQa {
    private static final String APP = "com.callcraftstudio.anything.torrentqa.fresh";
    private static final int MIN_API = 29;
    private static final long REVIEW_MS = 30_000L, CANDIDATE_MS = 12_000L, WATCH_MS = 150L;
    private static final ScheduledThreadPoolExecutor CLEANUP = new ScheduledThreadPoolExecutor(1, work -> {
        Thread thread = new Thread(work, "AnythingTorrentQaCandidateLease");
        thread.setDaemon(true);
        return thread;
    });
    private static boolean nativeLoaded;

    private BrowserTorrentReviewedListenerQa() {}

    enum PrepareConsent { PREPARE_ONE_INERT_INTERFACE_BOUND_CANDIDATE }
    enum ArmConsent { ARM_ONE_EXACT_CANDIDATE_WITHOUT_PAYLOAD }

    /**
     * Alternate Android SDK ingress claims are not accepted. Policy must be thread-safe and read
     * false as soon as opt-out, background or a private window revokes the current scope.
     */
    static Review review(Context context, boolean privateWindow, BooleanSupplier liveOptIn,
            byte[] exactNumericLocal) throws IOException {
        Context app = workerScope(context, privateWindow, liveOptIn);
        if (exactNumericLocal == null || (exactNumericLocal.length != 4 && exactNumericLocal.length != 16))
            throw denied("Review one explicit local numeric address.");
        byte[] address = exactNumericLocal.clone();
        InetAddress numeric = address.length == 16 ? Inet6Address.getByAddress(null, address, -1)
                : InetAddress.getByAddress(address);
        if (numeric.isAnyLocalAddress() || numeric.isLoopbackAddress() || numeric.isMulticastAddress()
                || numeric.isLinkLocalAddress())
            throw denied("Wildcard, loopback, multicast and link-local addresses are not supported.");
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        Network network = cm == null ? null : cm.getActiveNetwork();
        LinkProperties props = direct(cm, network);
        String iface = props.getInterfaceName();
        int index = interfaceIndex(iface);
        int prefix = prefix(props, address);
        if (prefix < 0 || index < 1) throw denied("The exact address is not on the current primary link.");
        return new Review(app, liveOptIn, cm, network, address, numeric.getHostAddress(), iface,
                index, prefix);
    }

    static Permit approve(Review review, PrepareConsent consent) throws IOException {
        if (review == null || consent != PrepareConsent.PREPARE_ONE_INERT_INTERFACE_BOUND_CANDIDATE)
            throw denied("A separate explicit preparation approval is required.");
        review.recheckWorker();
        if (!review.approved.compareAndSet(false, true)) throw denied("This review was already approved.");
        return new Permit(review);
    }

    /** The JNI library is intentionally not built or registered by this change. */
    static Lease prepareOnce(Permit permit) throws IOException {
        if (permit == null || permit.revoked.get() || !permit.used.compareAndSet(false, true))
            throw denied("Preparation approval is missing, expired or already used.");
        Review review = permit.review;
        review.recheckWorker();
        ensureReviewedLibrary();
        review.recheckWorker();
        int remaining = (int) Math.min(CANDIDATE_MS,
                Math.max(0L, review.expires - SystemClock.elapsedRealtime()));
        if (remaining < 1 || permit.revoked.get()) throw denied("The preparation approval expired.");
        long candidateDeadline = SystemClock.elapsedRealtime() + remaining;
        long token = nativePrepareCandidate(review.app, review.iface, review.index, review.address, remaining);
        if (token <= 0) throw denied("The interface-bound candidate could not be prepared safely.");
        Lease lease = new Lease(permit, token, candidateDeadline);
        boolean accepted = false;
        try {
            if (!permit.lease.compareAndSet(null, lease)) throw denied("Preparation was already registered.");
            lease.recheckWorker();
            lease.watch();
            accepted = true;
            return lease;
        } finally {
            if (!accepted) lease.close();
        }
    }

    static final class Review {
        final String localNumeric, interfaceName, disclosure;
        final int interfaceIndex, prefixLength;
        private final Context app;
        private final BooleanSupplier liveOptIn;
        private final ConnectivityManager cm;
        private final Network exactNetwork;
        private final byte[] address;
        private final String iface;
        private final int index, prefix;
        private final long expires = SystemClock.elapsedRealtime() + REVIEW_MS;
        private final AtomicBoolean approved = new AtomicBoolean(), revoked = new AtomicBoolean();

        private Review(Context app, BooleanSupplier liveOptIn, ConnectivityManager cm, Network network,
                byte[] address, String local, String iface, int index, int prefix) {
            this.app = app; this.liveOptIn = liveOptIn; this.cm = cm; exactNetwork = network;
            this.address = address; this.iface = iface; this.index = index; this.prefix = prefix;
            localNumeric = local; interfaceName = iface; interfaceIndex = index; prefixLength = prefix;
            disclosure = "Prepare one inert socket on this exact interface and local address."
                    + " No listener, peer data, tracker announcement, upload, or public port disclosure."
                    + " Any later arm requires separate approval and still sends nothing to a tracker.";
        }

        void revoke() { revoked.set(true); }

        private void recheckWorker() throws IOException {
            workerScope(app, false, liveOptIn);
            if (revoked.get() || SystemClock.elapsedRealtime() >= expires)
                throw denied("The exact local address review was revoked or expired.");
            LinkProperties now = direct(cm, exactNetwork);
            if (!iface.equals(now.getInterfaceName()) || interfaceIndex(iface) != index
                    || prefix(now, address) != prefix)
                throw denied("The reviewed primary interface/address is no longer current.");
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean(), revoked = new AtomicBoolean();
        private final AtomicReference<Lease> lease = new AtomicReference<>();
        private Permit(Review review) { this.review = review; }

        void cancel() {
            revoked.set(true);
            review.revoke();
            Lease bound = lease.getAndSet(null);
            if (bound != null) bound.close();
        }
    }

    /** Opaque candidate token. No descriptor or port can leave the native owner. */
    static final class Lease implements AutoCloseable {
        private final Permit permit;
        private final AtomicLong owned;
        private final long expires;
        private final AtomicBoolean armTried = new AtomicBoolean(), trackerUsed = new AtomicBoolean();
        private final AtomicReference<Socket> trackerSocket = new AtomicReference<>();
        private final AtomicBoolean exactCloseConfirmed = new AtomicBoolean();
        private final AtomicReference<ScheduledFuture<?>> watcher = new AtomicReference<>();

        private Lease(Permit permit, long token, long expires) {
            this.permit = permit;
            owned = new AtomicLong(token);
            this.expires = expires;
        }

        /** Separate one-time arm approval. Returns a temporary verified port, never a descriptor. */
        int armOnlyAfterSeparateConsent(ArmConsent consent) throws IOException {
            if (consent != ArmConsent.ARM_ONE_EXACT_CANDIDATE_WITHOUT_PAYLOAD
                    || !armTried.compareAndSet(false, true))
                throw denied("A separate one-time arm approval is required.");
            boolean armed = false;
            try {
                recheckWorker();
                int port = nativeArmCandidate(permit.review.app, owned.get());
                if (port < 1024 || port > 65535)
                    throw denied("The exact finite listener could not be armed.");
                recheckWorker();
                armed = true;
                return port;
            } finally {
                if (!armed) close();
            }
        }

        TrackerAuthority trackerAuthority() throws IOException {
            return new TrackerAuthority(this, checkedArmedPort());
        }

        private int checkedArmedPort() throws IOException {
            recheckWorker();
            long token = owned.get();
            if (token <= 0) throw denied("The exact listener is not active.");
            // Reserved negative token is a native readback only; it cannot call listen().
            int port = nativeArmCandidate(permit.review.app, -token);
            if (port < 1024 || port > 65535) throw denied("The exact listener is no longer armed.");
            recheckWorker();
            return port;
        }

        private void recheckWorker() throws IOException {
            if (owned.get() <= 0 || permit.revoked.get() || SystemClock.elapsedRealtime() >= expires)
                throw denied("The exact inert candidate lease ended.");
            permit.review.recheckWorker();
            if (owned.get() <= 0 || permit.revoked.get()) throw denied("The candidate lease was cancelled.");
        }

        private void watch() throws IOException {
            try {
                ScheduledFuture<?> scheduled = CLEANUP.scheduleWithFixedDelay(() -> {
                    try { recheckWorker(); }
                    catch (IOException | RuntimeException expired) { close(); }
                }, WATCH_MS, WATCH_MS, TimeUnit.MILLISECONDS);
                if (!watcher.compareAndSet(null, scheduled)) scheduled.cancel(false);
                if (owned.get() <= 0) {
                    ScheduledFuture<?> expired = watcher.getAndSet(null);
                    if (expired != null) expired.cancel(false);
                }
            } catch (RuntimeException unavailable) {
                close();
                throw denied("Cannot monitor this inert candidate.");
            }
        }

        boolean closureConfirmed() { return owned.get() == 0 && exactCloseConfirmed.get(); }

        @Override public void close() {
            long token = owned.getAndSet(0);
            ScheduledFuture<?> scheduled = watcher.getAndSet(null);
            if (scheduled != null) scheduled.cancel(false);
            permit.lease.compareAndSet(this, null);
            BrowserPublicTls.shut(trackerSocket.getAndSet(null));
            if (token != 0) {
                // Native watches its own deadline, and this exact-token close cannot wait behind Android
                // or link inventory work. It is a revocation, not a new background operation.
                try { if (nativeCloseCandidate(token)) exactCloseConfirmed.set(true); }
                catch (LinkageError unavailable) { /* Native monotonic watchdog remains authoritative. */ }
            }
        }
    }


    /** One proof-backed opportunity to announce against this exact, still-armed listener. */
    static final class TrackerAuthority {
        private final Lease lease;
        final int port;

        private TrackerAuthority(Lease lease, int port) { this.lease = lease; this.port = port; }

        void requireCurrent() throws IOException {
            if (lease.checkedArmedPort() != port) throw denied("The exact announced port changed.");
        }

        long remainingMillis() throws IOException {
            requireCurrent();
            long remaining = lease.expires - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw denied("The armed listener expired.");
            return remaining;
        }

        Network pinnedNetwork() throws IOException {
            requireCurrent();
            return lease.permit.review.exactNetwork;
        }

        InetAddress pinnedLocalAddress() throws IOException {
            requireCurrent();
            byte[] address = lease.permit.review.address;
            return address.length == 16 ? Inet6Address.getByAddress(null, address, -1)
                    : InetAddress.getByAddress(address);
        }

        void claimPair() throws IOException {
            requireCurrent();
            if (!lease.trackerUsed.compareAndSet(false, true))
                throw denied("This listener already used its tracker approval.");
            requireCurrent();
        }

        void attachTrackerSocket(Socket raw) throws IOException {
            requireCurrent();
            if (raw == null || !lease.trackerSocket.compareAndSet(null, raw))
                throw denied("Only one tracker-phase socket is allowed at a time.");
            try {
                requireCurrent();
            } catch (IOException | RuntimeException revoked) {
                removeTrackerSocket(raw);
                BrowserPublicTls.shut(raw);
                throw revoked;
            }
        }

        void removeTrackerSocket(Socket raw) { lease.trackerSocket.compareAndSet(raw, null); }
    }

    private static synchronized void ensureReviewedLibrary() throws IOException {
        if (nativeLoaded) return;
        try {
            System.loadLibrary("anything_torrent_listener_qa");
            nativeLoaded = true;
        } catch (LinkageError | SecurityException unavailable) {
            throw denied("The isolated NDK candidate bridge is not installed.");
        }
    }

    private static Context workerScope(Context context, boolean privateWindow, BooleanSupplier liveOptIn)
            throws IOException {
        if (Looper.myLooper() == Looper.getMainLooper() || Thread.currentThread().isInterrupted()
                || !BuildConfig.DEBUG || !BuildConfig.TORRENT_FIXTURE_LAB || !BuildConfig.TORRENT_INGRESS_LAB
                || !APP.equals(BuildConfig.APPLICATION_ID) || context == null
                || !APP.equals(context.getPackageName()) || Build.VERSION.SDK_INT < MIN_API
                || privateWindow || liveOptIn == null || !liveOptIn.getAsBoolean())
            throw denied("The foreground regular .torrentqa.fresh worker opt-in is required.");
        Context app = context.getApplicationContext();
        if (app == null || !APP.equals(app.getPackageName())) throw denied("QA app context unavailable.");
        return app;
    }

    private static LinkProperties direct(ConnectivityManager cm, Network exact) throws IOException {
        if (cm == null || exact == null || !exact.equals(cm.getActiveNetwork()))
            throw denied("Reviewed network no longer active.");
        NetworkCapabilities caps = cm.getNetworkCapabilities(exact);
        LinkProperties link = cm.getLinkProperties(exact);
        if (caps == null || link == null || link.getHttpProxy() != null
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || !exact.equals(cm.getActiveNetwork()))
            throw denied("A direct validated Android network is required.");
        return link;
    }

    private static int interfaceIndex(String iface) throws IOException {
        if (iface == null || !iface.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,14}")) return 0;
        NetworkInterface exact = NetworkInterface.getByName(iface);
        return exact == null || !exact.isUp() || exact.isLoopback() ? 0 : exact.getIndex();
    }

    private static int prefix(LinkProperties link, byte[] exactIp) {
        int result = -1;
        for (LinkAddress address : link.getLinkAddresses()) {
            if (!Arrays.equals(address.getAddress().getAddress(), exactIp)) continue;
            if (result != -1 || address.getPrefixLength() < 1
                    || address.getPrefixLength() > exactIp.length * 8) return -1;
            result = address.getPrefixLength();
        }
        return result;
    }

    private static IOException denied(String detail) { return new IOException(detail); }
    private static native long nativePrepareCandidate(Context app, String iface, int ifindex,
            byte[] exactNumericAddress, int maxMillis);
    private static native int nativeArmCandidate(Context app, long token);
    private static native boolean nativeCloseCandidate(long token);
}
