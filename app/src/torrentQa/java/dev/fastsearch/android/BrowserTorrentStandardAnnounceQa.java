package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.DnsResolver;
import android.net.Network;
import android.os.CancellationSignal;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Unwired QA standard BEP 3 HTTPS announce pair on one already-armed real listener.
 * No listening, router changes, peer connections, subsequent announce schedule, or fallback here.
 * The tracker may register/advertise this peer; a stopped reply cannot prove it erased records.
 */
@TargetApi(29)
final class BrowserTorrentStandardAnnounceQa {
    private static final String APP = "com.callcraftstudio.anything.torrentqa.fresh";
    private static final long MIN_PAIR_MS = 5_000L, STOP_RESERVE_MS = 2_500L, MIN_STOP_MS = 300L;
    private static final long DNS_MS = 900L;
    private static final int MAX_BODY = BrowserTorrentStandardTrackerReview.MAX_BODY_BYTES;
    private static final int RESPONSE_BUDGET = (64 * 1024) + MAX_BODY;
    private static final String JOB = "torrent-announce-pair-qa", HEX = "0123456789ABCDEF";
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();

    private BrowserTorrentStandardAnnounceQa() {}

    /** Offline review. No DNS/HTTPS yet. The real advertised port comes from a native readback. */
    static Review review(Context context, BrowserTorrentReviewedListenerQa.Lease armedListener,
            String exactTracker, BrowserTorrentIntake.Torrent publicV1) throws IOException {
        Context app = scope(context);
        if (armedListener == null) throw denied("A real armed finite listener is required.");
        BrowserTorrentStandardTrackerReview.Review standard =
                BrowserTorrentStandardTrackerReview.reviewManuallyEnteredHttps(exactTracker, publicV1);
        URI exact = BrowserDownloadProtocol.direct(standard.exactHttpsUrl);
        if (exact == null || !"/announce".equals(exact.getRawPath()))
            throw denied("Only the exact HTTPS /announce tracker path is supported here.");
        BrowserTorrentReviewedListenerQa.TrackerAuthority listener = armedListener.trackerAuthority();
        if (listener.remainingMillis() < MIN_PAIR_MS)
            throw denied("Not enough time remains to review a started/stopped pair safely.");
        return new Review(app, exact, standard, listener);
    }

    enum Consent { ANNOUNCE_STARTED_AND_ATTEMPT_STOPPED_ONCE_SAME_TRACKER }

    static Permit approve(Review review, Consent consent) throws IOException {
        if (review == null || consent != Consent.ANNOUNCE_STARTED_AND_ATTEMPT_STOPPED_ONCE_SAME_TRACKER)
            throw denied("One explicit approval for tracker registration and cleanup is required.");
        scope(review.app);
        if (review.listener.remainingMillis() < MIN_PAIR_MS || !review.approved.compareAndSet(false, true))
            throw denied("Tracker approval was already used or the listener is nearly expired.");
        return new Permit(review);
    }

    /** Worker only. Does not try another hostname, address, tracker, peer, or listener. */
    static Result requestPair(Permit permit) throws IOException {
        if (permit == null || permit.revoked.get() || !permit.used.compareAndSet(false, true))
            throw denied("This tracker pair was cancelled or already used.");
        Review review = permit.review;
        scope(review.app);
        if (!ACTIVE.compareAndSet(false, true)) throw denied("A tracker pair is already active.");
        ScheduledExecutorService timer = null;
        byte[] peerId = new byte[20], hash = null;
        try {
            review.listener.claimPair();
            long remaining = review.listener.remainingMillis();
            if (remaining < MIN_PAIR_MS) throw denied("Too little listener lease remains.");
            long deadline = SystemClock.elapsedRealtime() + remaining;
            long startedDeadline = deadline - STOP_RESERVE_MS;
            hash = hashBytes(review.infoHash);
            new SecureRandom().nextBytes(peerId);
            Network network = review.listener.pinnedNetwork();
            InetAddress local = review.listener.pinnedLocalAddress();
            timer = Executors.newSingleThreadScheduledExecutor(job -> {
                Thread thread = new Thread(job, "AnythingStandardAnnounceQaDeadline");
                thread.setDaemon(true);
                return thread;
            });
            InetAddress tracker = resolveOnce(review, permit, network, local, startedDeadline, timer);
            PinnedTracker pinned = new PinnedTracker(review, network, tracker, local);

            List<BrowserTorrentTransferCoordinator.Endpoint> candidates = Collections.emptyList();
            boolean attempted = false, accepted = false, stopped = false;
            Phase start = new Phase(permit, startedDeadline, timer);
            try {
                BrowserTorrentStandardTrackerReview.Result response =
                        exchange(pinned, start, hash, peerId, "started");
                candidates = response.unapprovedPeers;
                accepted = true;
            } catch (IOException | RuntimeException unavailable) {
                // The tracker may already have received all/part of the started request.
            } finally {
                attempted = start.writeStarted;
                start.close();
            }

            if (attempted && deadline - SystemClock.elapsedRealtime() >= MIN_STOP_MS) {
                Phase stop = new Phase(permit, deadline, timer);
                try {
                    stop.check();
                    exchange(pinned, stop, hash, peerId, "stopped");
                    stopped = true;
                } catch (IOException | RuntimeException unavailable) {
                    // No deferred cleanup, retry, alternate DNS/network/endpoint, or lease extension.
                } finally {
                    stop.close();
                }
            }
            if (permit.revoked.get()) candidates = Collections.emptyList();
            return new Result(candidates, accepted, !attempted ? RemoteState.NO_ANNOUNCE_ATTEMPTED
                    : stopped ? RemoteState.STOPPED_ACKNOWLEDGED : RemoteState.TRACKER_STATE_MAY_REMAIN);
        } finally {
            if (timer != null) timer.shutdownNow();
            Arrays.fill(peerId, (byte) 0);
            if (hash != null) Arrays.fill(hash, (byte) 0);
            ACTIVE.set(false);
        }
    }

    private static BrowserTorrentStandardTrackerReview.Result exchange(PinnedTracker pinned, Phase phase,
            byte[] hash, byte[] peerId, String event) throws IOException {
        phase.check();
        byte[] request = request(pinned.review, hash, peerId, event);
        try (BrowserPublicTls.Link link = BrowserPublicTls.open(pinned.review.target, phase::check,
                phase::attach, pinned, budget(), JOB)) {
            phase.check();
            OutputStream output = link.output();
            phase.check();
            phase.writeStarted = true;
            output.write(request);
            output.flush();
            phase.check();
            BrowserDownloadProtocol.Head header = BrowserDownloadProtocol.readHead(link.input);
            byte[] body = response(header, link.input, phase);
            phase.check();
            return BrowserTorrentStandardTrackerReview.decodeFixture(body);
        } finally {
            Arrays.fill(request, (byte) 0);
        }
    }

    private static byte[] request(Review review, byte[] hash, byte[] peerId, String event) throws IOException {
        // The real exact port was independently checked during review and again before this write.
        if (review.listener.port < 1024 || review.listener.port > 65535 || review.bytesLeft <= 0
                || (!"started".equals(event) && !"stopped".equals(event)))
            throw denied("Invalid reviewed tracker announce parameters.");
        String query = "?info_hash=" + escape(hash) + "&peer_id=" + escape(peerId)
                + "&port=" + review.listener.port + "&uploaded=0&downloaded=0&left=" + review.bytesLeft
                + "&compact=1&numwant=" + ("started".equals(event) ? "32" : "0") + "&event=" + event;
        return ("GET /announce" + query + " HTTP/1.1\r\nHost: " + review.target.getHost()
                + "\r\nUser-Agent: Anything-Torrent-QA/1.0\r\nAccept: application/x-bittorrent,"
                + " application/octet-stream, text/plain\r\nAccept-Encoding: identity"
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] response(BrowserDownloadProtocol.Head header, InputStream raw, Phase phase)
            throws IOException {
        if (header.status != 200 || header.get("location") != null || header.get("content-range") != null
                || header.get("www-authenticate") != null || header.get("proxy-authenticate") != null
                || header.get("set-cookie") != null || header.get("set-cookie2") != null)
            throw denied("Tracker response was not direct, anonymous HTTP 200.");
        String encoding = header.get("content-encoding"), type = header.get("content-type");
        if (encoding != null && !"identity".equalsIgnoreCase(encoding))
            throw denied("Tracker response compression is not accepted.");
        if (type != null && !type.toLowerCase(Locale.ROOT)
                .matches("(application/(x-bittorrent|octet-stream)|text/plain)(;.*)?"))
            throw denied("Unexpected tracker response media type.");
        String fixed = header.get("content-length");
        if (header.get("transfer-encoding") != null) {
            InputStream decoded = BrowserDownloadProtocol.chunkedMediaBody(header, raw, phase::check);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            while (true) {
                phase.check();
                int n = decoded.read(chunk, 0, Math.min(chunk.length, MAX_BODY - body.size() + 1));
                if (n < 0) break;
                if (n == 0 || n > MAX_BODY - body.size()) throw denied("Tracker body exceeds its limit.");
                body.write(chunk, 0, n);
            }
            return body.toByteArray();
        }
        if (fixed == null || !fixed.matches("[1-9][0-9]{0,4}"))
            throw denied("Tracker must return bounded fixed or chunked framing.");
        int length = Integer.parseInt(fixed);
        if (length > MAX_BODY) throw denied("Tracker body exceeds its limit.");
        byte[] body = new byte[length];
        for (int offset = 0; offset < body.length;) {
            phase.check();
            int n = raw.read(body, offset, body.length - offset);
            if (n <= 0) throw denied("Truncated tracker response.");
            offset += n;
        }
        return body;
    }

    private static InetAddress resolveOnce(Review review, Permit permit, Network network,
            InetAddress local, long deadline, ScheduledExecutorService timer) throws IOException {
        permit.check(deadline);
        CountDownLatch done = new CountDownLatch(1);
        CancellationSignal cancel = new CancellationSignal();
        if (!permit.dns.compareAndSet(null, cancel)) throw denied("DNS was already started.");
        AtomicReference<InetAddress[]> answers = new AtomicReference<>();
        long until = Math.min(deadline, SystemClock.elapsedRealtime() + DNS_MS);
        ScheduledFuture<?> cutoff = null;
        try {
            permit.check(until);
            cutoff = timer.schedule(() -> { cancel.cancel(); done.countDown(); },
                    Math.max(0L, until - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
            // Android may apply its DNS cache TTL. This approval pins one checked result only;
            // neither phase resolves again or retries another address.
            DnsResolver.getInstance().query(network, review.target.getHost() + ".",
                    DnsResolver.FLAG_NO_RETRY, Runnable::run,
                    cancel, new DnsResolver.Callback<List<InetAddress>>() {
                        @Override public void onAnswer(List<InetAddress> result, int response) {
                            if (response == 0 && result != null && !result.isEmpty() && result.size() <= 32)
                                answers.set(result.toArray(new InetAddress[0]));
                            done.countDown();
                        }
                        @Override public void onError(DnsResolver.DnsException failure) { done.countDown(); }
                    });
            while (until > SystemClock.elapsedRealtime()) {
                permit.check(until);
                if (done.await(Math.min(120, Math.max(1L, until - SystemClock.elapsedRealtime())),
                        TimeUnit.MILLISECONDS)) break;
            }
            permit.check(until);
            InetAddress[] result = answers.get();
            if (result == null) throw denied("Tracker DNS did not return a timely public address.");
            InetAddress selected = null;
            for (InetAddress address : result) {
                if (!BrowserDownloadProtocol.publicAddress(address))
                    throw denied("The tracker resolved to a non-public address.");
                if (selected == null && address.getAddress().length == local.getAddress().length)
                    selected = address; // One same-family numeric answer only; never try the others.
            }
            if (selected == null) throw denied("The resolved tracker does not match the listener address family.");
            return selected;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw denied("Tracker DNS cancelled.");
        } finally {
            if (cutoff != null) cutoff.cancel(false);
            cancel.cancel();
            permit.dns.compareAndSet(cancel, null);
        }
    }

    private static final class PinnedTracker implements BrowserPublicTls.Route {
        final Review review;
        final Network network;
        final InetAddress remote, local;

        PinnedTracker(Review review, Network network, InetAddress remote, InetAddress local) {
            this.review = review;
            this.network = network;
            this.remote = remote;
            this.local = local;
        }

        @Override public InetAddress[] resolve(String name) throws IOException {
            if (!review.target.getHost().equalsIgnoreCase(name)) throw denied("Tracker hostname changed.");
            review.listener.requireCurrent();
            return new InetAddress[] {remote}; // Same vetted DNS address for started and stopped.
        }

        @Override public void bind(Socket raw) throws IOException {
            if (!network.equals(review.listener.pinnedNetwork())
                    || !local.equals(review.listener.pinnedLocalAddress()))
                throw denied("Tracker route or exact local source changed.");
            network.bindSocket(raw);
            raw.bind(new InetSocketAddress(local, 0));
            review.listener.requireCurrent();
        }
    }

    private static final class Phase implements AutoCloseable {
        final Permit permit;
        final long deadline;
        final ScheduledExecutorService timer;
        final AtomicReference<Socket> exact = new AtomicReference<>();
        final AtomicReference<ScheduledFuture<?>> expiry = new AtomicReference<>();
        final AtomicBoolean closed = new AtomicBoolean();
        boolean writeStarted;

        Phase(Permit permit, long deadline, ScheduledExecutorService timer) {
            this.permit = permit; this.deadline = deadline; this.timer = timer;
        }

        void check() throws IOException {
            if (closed.get()) throw denied("The exact tracker phase ended.");
            permit.check(deadline);
        }

        void attach(Socket raw) throws IOException {
            check();
            permit.review.listener.attachTrackerSocket(raw);
            try {
                if (!exact.compareAndSet(null, raw) || !permit.phase.compareAndSet(null, this))
                    throw denied("Tracker socket ownership changed.");
                check();
                ScheduledFuture<?> limit = timer.schedule(this::close,
                        Math.max(0L, deadline - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
                if (!expiry.compareAndSet(null, limit)) limit.cancel(false);
                if (closed.get()) {
                    ScheduledFuture<?> stale = expiry.getAndSet(null);
                    if (stale != null) stale.cancel(false);
                }
                check();
            } catch (IOException | RuntimeException revoked) {
                close();
                permit.review.listener.removeTrackerSocket(raw);
                BrowserPublicTls.shut(raw);
                throw revoked;
            }
        }

        @Override public void close() {
            closed.set(true);
            ScheduledFuture<?> limit = expiry.getAndSet(null);
            if (limit != null) limit.cancel(false);
            Socket raw = exact.getAndSet(null);
            if (raw != null) {
                BrowserPublicTls.shut(raw);
                permit.review.listener.removeTrackerSocket(raw);
            }
            permit.phase.compareAndSet(this, null);
        }
    }

    static final class Review {
        final String exactHttpsTracker, infoHash, disclosure;
        final int realPort;
        private final Context app;
        private final URI target;
        private final long bytesLeft;
        private final BrowserTorrentReviewedListenerQa.TrackerAuthority listener;
        private final AtomicBoolean approved = new AtomicBoolean();

        private Review(Context app, URI exact, BrowserTorrentStandardTrackerReview.Review standard,
                BrowserTorrentReviewedListenerQa.TrackerAuthority listener) {
            this.app = app;
            target = exact;
            this.listener = listener;
            exactHttpsTracker = standard.exactHttpsUrl;
            infoHash = standard.v1InfoHash;
            bytesLeft = standard.bytesLeft;
            realPort = listener.port;
            disclosure = "This HTTPS tracker sees your network address, reviewed v1 hash, "
                    + "temporary random peer ID and real listened port " + realPort + ". "
                    + "Started can register and advertise this peer. While the same lease is still "
                    + "valid I will try stopped once on the same tracker, network, ID and port. "
                    + "If stopped cannot be confirmed, remote state may remain. No peer is contacted.";
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean revoked = new AtomicBoolean(), used = new AtomicBoolean();
        private final AtomicReference<CancellationSignal> dns = new AtomicReference<>();
        private final AtomicReference<Phase> phase = new AtomicReference<>();

        private Permit(Review review) { this.review = review; }

        void cancel() {
            revoked.set(true);
            CancellationSignal lookup = dns.getAndSet(null);
            if (lookup != null) lookup.cancel();
            Phase exact = phase.getAndSet(null);
            if (exact != null) exact.close();
        }

        private void check(long deadline) throws IOException {
            if (revoked.get() || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= deadline) throw denied("Tracker phase was revoked or expired.");
            review.listener.requireCurrent();
            if (revoked.get() || SystemClock.elapsedRealtime() >= deadline)
                throw denied("Tracker phase was revoked or expired.");
        }
    }

    enum RemoteState { NO_ANNOUNCE_ATTEMPTED, STOPPED_ACKNOWLEDGED, TRACKER_STATE_MAY_REMAIN }

    static final class Result {
        final List<BrowserTorrentTransferCoordinator.Endpoint> unapprovedPeers;
        final boolean startedResponseAccepted;
        final RemoteState remoteState;

        private Result(List<BrowserTorrentTransferCoordinator.Endpoint> peers, boolean accepted,
                RemoteState remoteState) {
            unapprovedPeers = peers;
            startedResponseAccepted = accepted;
            this.remoteState = remoteState;
        }
    }

    private static BrowserDownloadDataBudget budget() throws IOException {
        return new BrowserDownloadDataBudget(new BrowserDownloadDataBudget.Store() {
            @Override public BrowserDownloadDataBudget.Snapshot read() { return null; }
            @Override public void write(BrowserDownloadDataBudget.Snapshot ignored) {}
        }, () -> new BrowserDownloadDataBudget.Limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD,
                RESPONSE_BUDGET), () -> 0L);
    }

    private static String escape(byte[] bytes) {
        StringBuilder out = new StringBuilder(3 * bytes.length);
        for (byte b : bytes) out.append('%').append(HEX.charAt((b >>> 4) & 15)).append(HEX.charAt(b & 15));
        return out.toString();
    }

    private static byte[] hashBytes(String hex) throws IOException {
        if (hex == null || !hex.matches("[0-9a-f]{40}")) throw denied("Invalid exact v1 info hash.");
        byte[] out = new byte[20];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static Context scope(Context context) throws IOException {
        if (!BuildConfig.DEBUG || !BuildConfig.TORRENT_FIXTURE_LAB || !BuildConfig.TORRENT_INGRESS_LAB
                || !APP.equals(BuildConfig.APPLICATION_ID) || context == null
                || !APP.equals(context.getPackageName()) || android.os.Build.VERSION.SDK_INT < 29)
            throw denied("Standard tracker pair requires the isolated ingress QA app.");
        Context app = context.getApplicationContext();
        if (app == null || !APP.equals(app.getPackageName())) throw denied("QA app context unavailable.");
        return app;
    }

    private static IOException denied(String detail) { return new IOException(detail); }
}
