package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DnsResolver;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional QA transport for one explicitly reviewed, operator-controlled tracker fixture.
 * No UI or production call site. An announce is not guaranteed read-only at the server.
 * No listening port, autodiscovery, peer connections, browser state, credentials, or retries.
 */
final class BrowserTorrentTrackerRequestQa {
    private static final int MIN_API = 29;
    private static final long REVIEW_MILLIS = 30_000L, REQUEST_MILLIS = 12_000L;
    private static final long DNS_MILLIS = 3_500L;
    private static final int HTTP_HEAD_BYTES = 32 * 1024;
    private static final int HTTP_BODY_BYTES = BrowserTorrentCompactTrackerResponse.MAX_BODY_BYTES;
    private static final String JOB = "torrent-tracker-qa";
    private static final String HEX = "0123456789ABCDEF";
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();

    private BrowserTorrentTrackerRequestQa() {}

    /** Offline. Display these exact values before obtaining an affirmative click. */
    static Review review(Context context, boolean privateMode, boolean labEnabled,
            String manuallyEnteredTracker, byte[] fixtureMetainfo) throws IOException {
        requireLab(context, privateMode, labEnabled);
        URI target = trackerUrl(manuallyEnteredTracker);
        if (fixtureMetainfo == null || fixtureMetainfo.length > 32 * 1024)
            throw denied("A bounded synthetic v1 fixture is required.");
        BrowserTorrentIntake.Torrent torrent;
        try {
            torrent = BrowserTorrentIntake.readTorrent(fixtureMetainfo.clone());
        } catch (BrowserTorrentIntake.Rejected rejected) {
            throw denied("The synthetic v1 fixture is invalid.");
        }
        if (torrent.privateTorrent || torrent.totalLength <= 0
                || torrent.totalLength > BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES
                || torrent.files.size() > 32 || torrent.pieceCount > 256) {
            throw denied("Private or oversized torrents are not supported by tracker QA.");
        }
        return new Review(target, torrent.infoHashHex, torrent.totalLength);
    }

    /** Issue once per reviewed fixture, only as a direct result of a separate affirmative action. */
    static Permit approve(Context context, boolean privateMode, boolean labEnabled, Review review,
            boolean explicitlyApproved, boolean confirmedOwnCompatibleFixture) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (review == null || !explicitlyApproved || !confirmedOwnCompatibleFixture || expired(review.until)
                || !review.approved.compareAndSet(false, true)) {
            throw denied("One-time approval for an operator-controlled QA tracker is required.");
        }
        return new Permit(review);
    }

    /** Invoke off the main thread. UI must cancel the permit on dismissal, stop, or private mode. */
    static BrowserTorrentCompactTrackerResponse.Result fetchOnce(Context context, boolean privateMode,
            boolean labEnabled, Permit permit) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (Looper.myLooper() == Looper.getMainLooper()) throw denied("Use a QA worker thread.");
        if (permit == null || permit.cancelled.get() || expired(permit.review.until)
                || !permit.used.compareAndSet(false, true)) {
            throw denied("QA tracker approval expired, was cancelled, or was used.");
        }
        if (!ACTIVE.compareAndSet(false, true)) throw denied("A QA tracker request is already running.");

        ScheduledExecutorService timeoutWorker = null;
        TrackerLease watch = new TrackerLease(
                Math.min(permit.review.until, SystemClock.elapsedRealtime() + REQUEST_MILLIS));
        permit.watch.set(watch);
        try {
            Review reviewed = permit.review;
            URI target = trackerUrl(reviewed.trackerUrl);
            BrowserDownloadProtocol.Gate gate = () -> permit.check(watch);
            gate.check();
            ConnectivityManager connectivity = context.getSystemService(ConnectivityManager.class);
            Network network = connectivity == null ? null : connectivity.getActiveNetwork();
            requireNetwork(connectivity, network);

            timeoutWorker = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "AnythingTrackerQaDeadline");
                thread.setDaemon(true);
                return thread;
            });
            timeoutWorker.schedule(watch::close, watch.remaining(), TimeUnit.MILLISECONDS);

            BrowserPublicTls.Route pinnedRoute = new BrowserPublicTls.Route() {
                @Override public InetAddress[] resolve(String host) throws IOException {
                    gate.check();
                    if (!target.getHost().equalsIgnoreCase(host))
                        throw denied("Tracker resolution did not match the review.");
                    requireNetwork(connectivity, network);
                    return Dns29.oneAnswer(network, host, watch, gate);
                }

                @Override public void bind(Socket socket) throws IOException {
                    gate.check();
                    requireNetwork(connectivity, network);
                    network.bindSocket(socket);
                    gate.check();
                }
            };
            BrowserDownloadDataBudget budget = memoryBudget();
            // Create the request bytes, including the ephemeral ID, before opening the connection.
            byte[] request = requestBytes(reviewed, target);
            gate.check();
            try (BrowserPublicTls.Link link =
                    BrowserPublicTls.open(target, gate, watch::attach, pinnedRoute, budget, JOB)) {
                requireNetwork(connectivity, network);
                gate.check();
                OutputStream output = link.output();
                output.write(request);
                output.flush();
                gate.check();
                BrowserDownloadProtocol.Head head = BrowserDownloadProtocol.readHead(link.input);
                byte[] body = readBody(head, link.input, gate);
                gate.check();
                BrowserTorrentCompactTrackerResponse.Result answer =
                        BrowserTorrentCompactTrackerResponse.decodeReviewedFixture(body);
                gate.check();
                requireNetwork(connectivity, network);
                return answer;
            }
        } catch (SecurityException disallowed) {
            throw denied("Android did not grant the QA tracker route.");
        } finally {
            if (timeoutWorker != null) timeoutWorker.shutdownNow();
            watch.close();
            permit.watch.compareAndSet(watch, null);
            ACTIVE.set(false);
        }
    }

    static final class Review {
        final String trackerUrl, infoHash, disclosure;
        private final long bytesLeft, until;
        private final AtomicBoolean approved = new AtomicBoolean();

        private Review(URI target, String hash, long bytes) {
            trackerUrl = target.toASCIIString();
            infoHash = hash;
            bytesLeft = bytes;
            until = SystemClock.elapsedRealtime() + REVIEW_MILLIS;
            disclosure = "Send one QA announce to " + trackerUrl + " for v1 hash " + infoHash
                    + ". The tracker can log the hash, your public IP and a one-use peer ID. "
                    + "No listening, uploads or peer connections. Only use a tracker fixture you "
                    + "operate that accepts a stopped announce with port zero.";
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean(), cancelled = new AtomicBoolean();
        private final AtomicReference<TrackerLease> watch = new AtomicReference<>();

        private Permit(Review review) { this.review = review; }

        void cancel() {
            cancelled.set(true);
            TrackerLease lease = watch.get();
            if (lease != null) lease.close();
        }

        private void check(TrackerLease lease) throws IOException {
            if (cancelled.get() || lease.closed.get() || expired(lease.until)
                    || Thread.currentThread().isInterrupted()) {
                throw denied("QA tracker request cancelled or timed out.");
            }
        }
    }

    private static URI trackerUrl(String text) throws IOException {
        URI target = BrowserDownloadProtocol.direct(text == null || text.length() > 280 ? null : text);
        if (target == null || !"https".equals(target.getScheme()) || target.getPort() != -1
                || !"/announce".equals(target.getRawPath())
                || !text.equals(target.toASCIIString())) {
            throw denied("Use an exact HTTPS QA tracker URL ending in /announce, with no token or query.");
        }
        return target;
    }

    private static byte[] requestBytes(Review reviewed, URI target) throws IOException {
        if (!reviewed.infoHash.matches("[0-9a-fA-F]{40}")) throw denied("Invalid reviewed v1 hash.");
        byte[] hash = new byte[20], peerId = new byte[20];
        for (int i = 0; i < hash.length; i++)
            hash[i] = (byte) Integer.parseInt(reviewed.infoHash.substring(2 * i, 2 * i + 2), 16);
        new SecureRandom().nextBytes(peerId);
        // BEP 3's port is a listening port. No listener exists. This deliberately limited lab
        // request is not suitable for normal trackers which reject zero or return no peers on stop.
        String query = "?info_hash=" + percent(hash) + "&peer_id=" + percent(peerId)
                + "&port=0&uploaded=0&downloaded=0&left=" + reviewed.bytesLeft
                + "&compact=1&numwant=32&event=stopped";
        return ("GET /announce" + query + " HTTP/1.1\r\nHost: " + target.getHost()
                + "\r\nUser-Agent: Anything-Tracker-QA/1.0\r\nAccept: application/x-bittorrent,"
                + " application/octet-stream, text/plain\r\nAccept-Encoding: identity"
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static String percent(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 3);
        for (byte value : bytes) {
            encoded.append('%').append(HEX.charAt((value >>> 4) & 15)).append(HEX.charAt(value & 15));
        }
        return encoded.toString();
    }

    private static byte[] readBody(BrowserDownloadProtocol.Head head, InputStream input,
            BrowserDownloadProtocol.Gate gate) throws IOException {
        if (head.status != 200 || head.get("location") != null
                || head.get("set-cookie") != null || head.get("set-cookie2") != null
                || head.get("www-authenticate") != null || head.get("proxy-authenticate") != null
                || head.get("transfer-encoding") != null || head.get("content-range") != null) {
            throw denied("Tracker QA requires a direct anonymous fixed-length 200 response.");
        }
        String encoding = head.get("content-encoding");
        if (encoding != null && !"identity".equalsIgnoreCase(encoding))
            throw denied("Tracker QA does not decompress responses.");
        String contentType = head.get("content-type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT)
                .matches("(application/(x-bittorrent|octet-stream)|text/plain)(;.*)?"))
            throw denied("Unexpected QA tracker response type.");
        String length = head.get("content-length");
        if (length == null || !length.matches("[1-9][0-9]{0,4}"))
            throw denied("Tracker QA requires a bounded response length.");
        int size = Integer.parseInt(length);
        if (size < 2 || size > HTTP_BODY_BYTES) throw denied("QA tracker response is oversized.");
        byte[] body = new byte[size];
        int position = 0;
        while (position < size) {
            gate.check();
            int read = input.read(body, position, size - position);
            if (read <= 0) throw denied("QA tracker response is truncated.");
            position += read;
        }
        return body;
    }

    private static BrowserDownloadDataBudget memoryBudget() throws IOException {
        return new BrowserDownloadDataBudget(new BrowserDownloadDataBudget.Store() {
            @Override public BrowserDownloadDataBudget.Snapshot read() { return null; }
            @Override public void write(BrowserDownloadDataBudget.Snapshot ignored) {}
        }, () -> new BrowserDownloadDataBudget.Limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD,
                HTTP_HEAD_BYTES + HTTP_BODY_BYTES), () -> 0L);
    }

    private static void requireLab(Context context, boolean privateMode, boolean labEnabled)
            throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (!BuildConfig.DEBUG || !qa.equals(BuildConfig.APPLICATION_ID) || context == null
                || !qa.equals(context.getPackageName()) || privateMode || !labEnabled) {
            throw denied("Tracker access is disabled outside the regular, opt-in QA app.");
        }
        if (Build.VERSION.SDK_INT < MIN_API) throw denied("Tracker QA requires Android 10 or newer.");
    }

    private static void requireNetwork(ConnectivityManager manager, Network network) throws IOException {
        NetworkCapabilities capabilities = manager == null || network == null
                ? null : manager.getNetworkCapabilities(network);
        LinkProperties links = manager == null || network == null ? null : manager.getLinkProperties(network);
        if (capabilities == null || !network.equals(manager.getActiveNetwork())
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || links == null || links.getHttpProxy() != null) {
            throw denied("QA tracker requires the same validated direct Android network.");
        }
    }

    private static final class TrackerLease {
        final long until;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicReference<Socket> raw = new AtomicReference<>();
        final CancellationSignal dns = new CancellationSignal();

        TrackerLease(long until) { this.until = until; }
        long remaining() { return Math.max(0L, until - SystemClock.elapsedRealtime()); }

        void attach(Socket socket) throws IOException {
            if (!raw.compareAndSet(null, socket)) throw denied("Only one QA tracker connection is allowed.");
            if (closed.get() || expired(until)) {
                BrowserPublicTls.shut(raw.getAndSet(null));
                throw denied("QA tracker socket lease expired.");
            }
        }

        void close() {
            closed.set(true);
            BrowserPublicTls.shut(raw.getAndSet(null));
            dns.cancel();
        }
    }

    @TargetApi(MIN_API)
    private static final class Dns29 {
        static InetAddress[] oneAnswer(Network network, String host, TrackerLease watch,
                BrowserDownloadProtocol.Gate gate) throws IOException {
            CountDownLatch complete = new CountDownLatch(1);
            AtomicReference<InetAddress[]> result = new AtomicReference<>();
            gate.check();
            // Android may apply its DNS cache TTL; this one request uses only one vetted result.
            DnsResolver.getInstance().query(network, host + ".",
                    DnsResolver.FLAG_NO_RETRY,
                    Runnable::run, watch.dns, new DnsResolver.Callback<List<InetAddress>>() {
                        @Override public void onAnswer(List<InetAddress> addresses, int rcode) {
                            if (rcode == 0 && addresses != null && !addresses.isEmpty()
                                    && addresses.size() <= 32) {
                                result.set(addresses.toArray(new InetAddress[0]));
                            }
                            complete.countDown();
                        }

                        @Override public void onError(DnsResolver.DnsException failure) {
                            complete.countDown();
                        }
                    });
            try {
                if (!complete.await(Math.min(DNS_MILLIS, watch.remaining()), TimeUnit.MILLISECONDS))
                    throw denied("QA tracker DNS did not complete within its lease.");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw denied("QA tracker DNS was interrupted.");
            } finally {
                watch.dns.cancel();
            }
            gate.check();
            InetAddress[] checked = result.get();
            if (checked == null || checked.length == 0) throw denied("QA tracker DNS failed.");
            for (InetAddress address : checked) {
                if (!BrowserDownloadProtocol.publicAddress(address))
                    throw denied("QA tracker DNS returned a non-public route.");
            }
            return new InetAddress[] {checked[0]}; // No multiple sockets or address fallback.
        }
    }

    private static boolean expired(long deadline) { return SystemClock.elapsedRealtime() >= deadline; }
    private static IOException denied(String message) { return new IOException(message); }
}
