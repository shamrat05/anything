package dev.fastsearch.android;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * BEP 10 + BEP 9 metadata-only QA adapter for one operator-controlled peer and a reviewed v1 magnet.
 * https://www.bittorrent.org/beps/bep_0010.html
 * https://www.bittorrent.org/beps/bep_0009.html
 * No tracker, DNS, PEX, DHT, listener, payload traffic, upload, persistence or fallback.
 */
final class BrowserTorrentMagnetMetadataQa {
    private static final int MIN_API = 29, MIN_PEER_PORT = 49152;
    private static final int PART = 16 * 1024, MAX_METADATA = 2 * PART, MAX_HEADER = 1024;
    private static final int MAX_FRAMES = 24, MAX_WIRE_BYTES = 48 * 1024;
    private static final int EXTENDED = 20, LOCAL_METADATA_ID = 1;
    private static final long APPROVAL_MS = 30_000L, SESSION_MS = 15_000L, CONNECT_MS = 3_000L;
    private static final long PAYLOAD_REVIEW_MS = 45_000L;
    private static final byte[] PROTOCOL = ascii("BitTorrent protocol");
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();

    private BrowserTorrentMagnetMetadataQa() {}

    /** No DNS/sockets. The endpoint is entered separately; all magnet options are ignored. */
    static Review review(Context context, boolean privateMode, boolean labEnabled,
            String magnetLink, String numericHost, int port) throws IOException {
        scope(context, privateMode, labEnabled);
        if (port < MIN_PEER_PORT || port > 65535)
            throw denied("The controlled QA peer must use a high TCP port.");
        InetAddress ip = numericPublic(numericHost);
        BrowserTorrentIntake.Magnet magnet;
        try {
            magnet = BrowserTorrentIntake.readMagnet(magnetLink);
        } catch (BrowserTorrentIntake.Rejected invalid) {
            throw denied("A supported v1 magnet is required.");
        }
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network network = manager == null ? null : manager.getActiveNetwork();
        LinkProperties route = requireNetwork(manager, network);
        return new Review(magnet, ip, port, network, route);
    }

    enum Consent { READ_ONLY_METADATA_FROM_ONE_CONTROLLED_PEER }

    static Permit approve(Context context, boolean privateMode, boolean labEnabled, Review review,
            Consent consent, boolean operatorConfirmedExactPeerAndFixture) throws IOException {
        scope(context, privateMode, labEnabled);
        if (review == null || expired(review.until) || !operatorConfirmedExactPeerAndFixture
                || consent != Consent.READ_ONLY_METADATA_FROM_ONE_CONTROLLED_PEER)
            throw denied("Explicit consent for the exact controlled metadata fixture is required.");
        review.requireExactRoute(context);
        if (!review.approved.compareAndSet(false, true)) throw denied("This review was already approved.");
        return new Permit(review);
    }

    /** One authorized connection on a worker. Caller cancels on dismissal/background/opt-out. */
    static Manifest fetchOnce(Context context, boolean privateMode, boolean labEnabled, Permit permit)
            throws IOException {
        scope(context, privateMode, labEnabled);
        if (Looper.myLooper() == Looper.getMainLooper()) throw denied("Use a QA worker thread.");
        if (permit == null || expired(permit.review.until) || permit.cancelled.get()
                || !permit.used.compareAndSet(false, true))
            throw denied("Metadata QA approval expired, was cancelled, or was already used.");
        if (!ACTIVE.compareAndSet(false, true)) throw denied("A metadata QA connection is already active.");
        Review review = permit.review;
        long deadline = Math.min(review.until, elapsed() + SESSION_MS);
        ScheduledExecutorService timer = null;
        try {
            Socket socket = new Socket(Proxy.NO_PROXY);
            BrowserTorrentIntake.Torrent verified;
            try (Socket ownedSocket = socket) {
                permit.attach(ownedSocket);
                permit.check(deadline);
                review.requireExactRoute(context);
                if (!BrowserDownloadProtocol.publicAddress(review.address))
                    throw denied("The reviewed numeric peer is not public.");
                timer = Executors.newSingleThreadScheduledExecutor(task -> {
                    Thread thread = new Thread(task, "AnythingMagnetMetadataQaDeadline");
                    thread.setDaemon(true);
                    return thread;
                });
                timer.schedule(() -> BrowserPublicTls.shut(ownedSocket), Math.max(0, deadline - elapsed()),
                        TimeUnit.MILLISECONDS);
                review.network.bindSocket(ownedSocket);
                permit.check(deadline);
                ownedSocket.connect(new InetSocketAddress(review.address, review.port),
                        (int) Math.min(CONNECT_MS, Math.max(1, deadline - elapsed())));
                if (!review.address.equals(ownedSocket.getInetAddress()) || review.port != ownedSocket.getPort())
                    throw denied("Connected peer differs from the approved endpoint.");
                ownedSocket.setTcpNoDelay(true);
                permit.check(deadline);
                review.requireExactRoute(context);
                long nanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                        Math.max(0, deadline - elapsed()));
                DataInputStream in = new DataInputStream(
                        new BrowserTorrentLoopbackReceiver.DeadlineInput(ownedSocket, nanos));
                DataOutputStream out = new DataOutputStream(ownedSocket.getOutputStream());
                byte[] hash = BrowserTorrentLoopbackReceiver.decodeHash(review.infoHash);
                handshake(in, out, hash);
                sendExtended(out, 0, ascii("d1:md11:ut_metadatai1eee"));
                byte[] originalInfo = readMetadata(in, out, permit, deadline);
                try {
                    permit.check(deadline);
                    review.requireExactRoute(context);
                    verified = BrowserTorrentIntake.readMagnetMetadata(review.magnet, originalInfo);
                    if (verified.privateTorrent || !review.infoHash.equals(verified.infoHashHex)
                            || verified.totalLength <= 0
                            || verified.totalLength > BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES
                            || verified.files.isEmpty() || verified.files.size() > 32
                            || verified.pieceCount > 256 || verified.pieceLength > 1024 * 1024) {
                        throw denied("Verified metadata falls outside the synthetic QA fixture limits.");
                    }
                    permit.check(deadline);
                } catch (BrowserTorrentIntake.Rejected invalid) {
                    throw denied("The exact v1 hash or validated metadata did not match.");
                } finally {
                    java.util.Arrays.fill(originalInfo, (byte) 0);
                }
            }
            // No transfer-capable result can exist before close returns normally on this exact socket.
            if (!socket.isClosed() || !permit.active.compareAndSet(socket, null))
                throw denied("The exact metadata socket closure could not be confirmed.");
            permit.check(deadline);
            review.requireExactRoute(context);
            return new Manifest(verified, review);
        } catch (SecurityException denied) {
            throw denied("Android did not grant the direct QA route.");
        } finally {
            if (timer != null) timer.shutdownNow();
            BrowserPublicTls.shut(permit.active.getAndSet(null));
            ACTIVE.set(false);
        }
    }

    private static void handshake(DataInputStream in, DataOutputStream out, byte[] hash)
            throws IOException {
        byte[] localPeer = new byte[20], flags = new byte[8];
        new SecureRandom().nextBytes(localPeer);
        flags[5] = 0x10; // Only BEP 10. No DHT, FAST or additional capabilities.
        out.writeByte(PROTOCOL.length);
        out.write(PROTOCOL);
        out.write(flags);
        out.write(hash);
        out.write(localPeer);
        out.flush();
        byte[] protocol = new byte[PROTOCOL.length], remoteHash = new byte[20], peerId = new byte[20];
        if (in.readUnsignedByte() != PROTOCOL.length) throw denied("Wrong metadata peer protocol.");
        in.readFully(protocol);
        in.readFully(flags);
        in.readFully(remoteHash);
        in.readFully(peerId);
        if (!MessageDigest.isEqual(PROTOCOL, protocol) || (flags[5] & 0x10) == 0
                || !MessageDigest.isEqual(hash, remoteHash) || MessageDigest.isEqual(localPeer, peerId)) {
            throw denied("Metadata peer did not match the v1 swarm and extension handshake.");
        }
    }

    private static byte[] readMetadata(DataInputStream in, DataOutputStream out, Permit permit,
            long deadline) throws IOException {
        FrameReader wire = new FrameReader(in);
        Frame initial;
        do {
            permit.check(deadline);
            initial = wire.next();
        } while (initial == null);
        if (initial.extension != 0 || initial.body.length > MAX_HEADER)
            throw denied("Expected one bounded BEP 10 metadata handshake.");
        Parser extensions = new Parser(initial.body, MAX_HEADER);
        int size = -1, peerId = -1;
        extensions.start();
        Slice last = null;
        while (!extensions.end()) {
            Slice key = extensions.key(last);
            last = key;
            if (extensions.is(key, "m")) {
                extensions.start();
                Slice previous = null;
                boolean[] seen = new boolean[256];
                while (!extensions.end()) {
                    Slice name = extensions.key(previous);
                    previous = name;
                    int id = extensions.number();
                    if (id > 255 || (id != 0 && seen[id]))
                        throw denied("Duplicate or invalid extension mapping.");
                    seen[id] = id != 0;
                    if (extensions.is(name, "ut_metadata")) peerId = id;
                }
            } else if (extensions.is(key, "metadata_size")) {
                size = extensions.number();
            } else {
                extensions.skip(1);
            }
        }
        if (extensions.pos != initial.body.length || peerId <= 0 || size < 1 || size > MAX_METADATA)
            throw denied("Peer did not offer bounded metadata.");
        byte[] info = new byte[size];
        for (int offset = 0, part = 0; offset < size; part++) {
            permit.check(deadline);
            sendExtended(out, peerId, ascii("d8:msg_typei0e5:piecei" + part + "ee"));
            int count = Math.min(PART, size - offset);
            boolean filled = false;
            while (!filled) {
                permit.check(deadline);
                Frame response = wire.next();
                // Ignore bounded repeats and unnegotiated extension IDs; never follow them.
                if (response == null || response.extension != LOCAL_METADATA_ID) continue;
                Parser fields = new Parser(response.body, MAX_HEADER);
                int type = -1, index = -1, total = -1;
                fields.start();
                Slice prior = null;
                while (!fields.end()) {
                    Slice key = fields.key(prior);
                    prior = key;
                    if (fields.is(key, "msg_type")) type = fields.number();
                    else if (fields.is(key, "piece")) index = fields.number();
                    else if (fields.is(key, "total_size")) total = fields.number();
                    else fields.skip(1);
                }
                if (type > 2) continue; // Unknown BEP 9 message type; bounded frame budget.
                if (type != 1 || index != part || total != size
                        || response.body.length - fields.pos != count)
                    throw denied("Rejected, unsolicited, or incorrectly framed metadata part.");
                System.arraycopy(response.body, fields.pos, info, offset, count);
                offset += count;
                filled = true;
            }
        }
        return info;
    }

    /** Any ordinary piece/request/cancel/extension control outside the metadata subset ends the link. */
    private static final class FrameReader {
        final DataInputStream in;
        int frames, bytes;
        FrameReader(DataInputStream in) { this.in = in; }

        Frame next() throws IOException {
            if (++frames > MAX_FRAMES) throw denied("Metadata frame cap reached.");
            int length = in.readInt();
            if (length < 0 || length > PART + MAX_HEADER + 2
                    || length + 4 > MAX_WIRE_BYTES - bytes)
                throw denied("Metadata frame exceeds its byte budget.");
            bytes += length + 4;
            if (length == 0) return null; // Keepalive, counted above.
            int id = in.readUnsignedByte();
            if (id == EXTENDED && length >= 2) {
                int extension = in.readUnsignedByte();
                byte[] frame = new byte[length - 2];
                in.readFully(frame);
                return new Frame(extension, frame);
            }
            // Ignore a small amount of normal initial state. No reply, no interest or data request.
            if ((id == 0 || id == 1) && length == 1) return null;
            if (id == 4 && length == 5) { in.readInt(); return null; }
            if (id == 5 && length >= 2 && length <= 33) {
                in.readFully(new byte[length - 1]);
                return null;
            }
            // Do not read the body of a normal payload or upload-request frame.
            throw denied("Peer sent traffic outside the metadata-only protocol.");
        }
    }

    private static final class Frame {
        final int extension;
        final byte[] body;
        Frame(int extension, byte[] body) { this.extension = extension; this.body = body; }
    }

    private static void sendExtended(DataOutputStream out, int extension, byte[] payload) throws IOException {
        out.writeInt(2 + payload.length);
        out.writeByte(EXTENDED);
        out.writeByte(extension);
        out.write(payload);
        out.flush();
    }

    /** Strict bounded parser for headers only; bytes appended to a data header are never decoded here. */
    private static final class Parser {
        final byte[] data;
        final int limit;
        int pos, nodes;
        Parser(byte[] data, int max) { this.data = data; limit = Math.min(max, data.length); }

        void start() throws IOException { count(); expect('d'); }
        boolean end() throws IOException {
            if (peek() != 'e') return false;
            pos++;
            return true;
        }
        void count() throws IOException {
            if (++nodes > 80) throw denied("Metadata header has too many values.");
        }
        int peek() throws IOException {
            if (pos >= limit) throw denied("Metadata header is truncated or too long.");
            return data[pos] & 255;
        }
        void expect(int expected) throws IOException {
            if (peek() != expected) throw denied("Unexpected metadata header token.");
            pos++;
        }
        Slice key(Slice last) throws IOException {
            Slice key = string(64);
            if (last != null && compare(last, key) >= 0)
                throw denied("Unsorted or duplicate metadata header key.");
            return key;
        }
        int number() throws IOException {
            count();
            expect('i');
            int value = unsignedInt(MAX_METADATA);
            expect('e');
            return value;
        }
        private int unsignedInt(int max) throws IOException {
            int digit = peek(), value = 0;
            if (digit < '0' || digit > '9') throw denied("Expected a bounded metadata integer.");
            if (digit == '0') {
                pos++;
                if (peek() >= '0' && peek() <= '9') throw denied("Noncanonical metadata integer.");
                return 0;
            }
            while ((digit = peek()) >= '0' && digit <= '9') {
                value = value * 10 + digit - '0';
                if (value > max) throw denied("Metadata integer exceeds its limit.");
                pos++;
            }
            return value;
        }
        Slice string(int maximum) throws IOException {
            count();
            int size = unsignedInt(maximum);
            expect(':');
            if (size > limit - pos) throw denied("Truncated metadata string.");
            Slice result = new Slice(pos, size);
            pos += size;
            return result;
        }
        private void skip(int level) throws IOException {
            if (level > 4) throw denied("Metadata header nesting exceeds QA limit.");
            switch (peek()) {
                case 'd':
                    start();
                    Slice prior = null;
                    while (!end()) {
                        prior = key(prior);
                        skip(level + 1);
                    }
                    break;
                case 'l':
                    count();
                    expect('l');
                    while (!end()) skip(level + 1);
                    break;
                case 'i':
                    count();
                    expect('i');
                    boolean negative = peek() == '-';
                    if (negative) pos++;
                    boolean zero = peek() == '0';
                    int digits = 0, ch;
                    while ((ch = peek()) >= '0' && ch <= '9') {
                        if (++digits > 19 || (zero && digits > 1))
                            throw denied("Invalid metadata extension integer.");
                        pos++;
                    }
                    if (digits == 0 || (negative && zero)) throw denied("Invalid metadata extension integer.");
                    expect('e');
                    break;
                default:
                    string(MAX_HEADER);
            }
        }
        boolean is(Slice key, String token) {
            if (key.size != token.length()) return false;
            for (int i = 0; i < key.size; i++)
                if ((data[key.start + i] & 255) != token.charAt(i)) return false;
            return true;
        }
        int compare(Slice a, Slice b) {
            for (int i = 0; i < Math.min(a.size, b.size); i++) {
                int delta = (data[a.start + i] & 255) - (data[b.start + i] & 255);
                if (delta != 0) return delta;
            }
            return a.size - b.size;
        }
    }

    private static final class Slice {
        final int start, size;
        Slice(int start, int size) { this.start = start; this.size = size; }
    }

    static final class Review {
        final String infoHash, endpoint, disclosure;
        final boolean ignoredMagnetOptions;
        private final BrowserTorrentIntake.Magnet magnet;
        private final InetAddress address;
        private final int port;
        private final Network network;
        private final LinkProperties route;
        private final long until = elapsed() + APPROVAL_MS;
        private final AtomicBoolean approved = new AtomicBoolean();

        private Review(BrowserTorrentIntake.Magnet magnet, InetAddress address, int port, Network network,
                LinkProperties route) {
            this.magnet = magnet;
            this.address = address;
            this.port = port;
            this.network = network;
            this.route = route;
            infoHash = magnet.infoHashHex;
            ignoredMagnetOptions = magnet.ignoredOptions;
            String host = address.getHostAddress();
            endpoint = (address instanceof Inet6Address ? "[" + host + "]" : host) + ":" + port;
            disclosure = "Ask " + endpoint + " once for v1 metadata for hash " + infoHash
                    + ". The peer can see your public IP, hash and a one-use peer ID."
                    + " No trackers, payload download, upload, file save or next peer.";
        }

        private void requireExactRoute(Context context) throws IOException {
            LinkProperties current = requireNetwork(context.getSystemService(ConnectivityManager.class), network);
            if (!route.equals(current)) throw denied("The exact reviewed Android route changed.");
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean(), cancelled = new AtomicBoolean();
        private final AtomicReference<Socket> active = new AtomicReference<>();

        private Permit(Review review) { this.review = review; }

        void cancel() {
            cancelled.set(true);
            BrowserPublicTls.shut(active.getAndSet(null));
        }
        private void attach(Socket socket) throws IOException {
            if (!active.compareAndSet(null, socket)) throw denied("One socket per approval.");
            if (cancelled.get()) {
                BrowserPublicTls.shut(active.getAndSet(null));
                throw denied("Metadata connection was cancelled.");
            }
        }
        private void check(long deadline) throws InterruptedIOException {
            if (Thread.currentThread().isInterrupted() || cancelled.get() || expired(deadline))
                throw new InterruptedIOException("Metadata connection expired or was cancelled.");
        }
    }

    /** Immutable verified metadata; the private handoff exists only after exact socket closure. */
    static final class Manifest {
        final String infoHash, name;
        final long totalBytes;
        final List<BrowserTorrentIntake.FileEntry> files;
        private final BrowserTorrentIntake.Torrent verified;
        private final Review source;
        private final long payloadReviewUntil = elapsed() + PAYLOAD_REVIEW_MS;
        private final AtomicBoolean opened = new AtomicBoolean();

        private Manifest(BrowserTorrentIntake.Torrent verified, Review source) {
            this.verified = verified;
            this.source = source;
            infoHash = verified.infoHashHex;
            name = verified.name;
            totalBytes = verified.totalLength;
            files = Collections.unmodifiableList(new ArrayList<>(verified.files));
        }

        private boolean closedAndRouteCurrent(Context app) {
            try {
                scope(app, false, true);
                source.requireExactRoute(app);
                return source.infoHash.equals(infoHash);
            } catch (IOException | RuntimeException unavailable) {
                return false;
            }
        }

        boolean payloadReviewAvailable(Context app) {
            return BuildConfig.TORRENT_FIXTURE_LAB && !opened.get()
                    && !expired(payloadReviewUntil) && closedAndRouteCurrent(app);
        }

        /** Opens an offline review only. The metadata permit is never reused as payload consent. */
        boolean openPayloadReview(Activity activity, BooleanSupplier allowNow) {
            if (Looper.myLooper() != Looper.getMainLooper() || activity == null
                    || !payloadReviewAvailable(activity) || !opened.compareAndSet(false, true)) return false;
            final BrowserTorrentTransferCoordinator.Endpoint endpoint;
            try {
                endpoint = BrowserTorrentTransferCoordinator.Endpoint.publicTcp(
                        source.address.getAddress(), source.port);
            } catch (IOException | IllegalArgumentException unavailable) { return false; }
            Context app = activity.getApplicationContext();
            return BrowserTorrentReceiveRuntimeSheet.showVerifiedMagnet(activity, allowNow, verified,
                    source.infoHash, endpoint, source.network, payloadReviewUntil,
                    () -> closedAndRouteCurrent(app));
        }
    }

    @TargetApi(MIN_API)
    private static InetAddress numericPublic(String host) throws IOException {
        if (host == null || host.length() > 45 || !host.matches("[0-9A-Fa-f:.]+"))
            throw denied("Enter one numeric public IP without brackets or scope.");
        boolean ipv6 = host.indexOf(':') >= 0;
        if ((ipv6 && host.indexOf('.') >= 0)
                || (!ipv6 && !host.matches("(0|[1-9][0-9]{0,2})([.](0|[1-9][0-9]{0,2})){3}")))
            throw denied("Enter one plain IPv4 or IPv6 address.");
        final InetAddress address;
        try {
            address = InetAddresses.parseNumericAddress(host);
        } catch (IllegalArgumentException invalid) {
            throw denied("The reviewed endpoint is not numeric.");
        }
        if (ipv6 != (address instanceof Inet6Address) || !BrowserDownloadProtocol.publicAddress(address))
            throw denied("Local, mapped, and special-use peer addresses are not supported.");
        byte[] ip = address.getAddress();
        int a = ip[0] & 255, b = ip[1] & 255, c = ip[2] & 255;
        if ((!ipv6 && a == 192 && ((b == 31 && c == 196) || (b == 52 && c == 193)
                || (b == 175 && c == 48))) || (ipv6 && a == 0x26 && b == 0x20 && c == 0
                && (ip[3] & 255) == 0x4f && (ip[4] & 255) == 0x80 && ip[5] == 0))
            throw denied("Special-use anycast is not a QA peer route.");
        return address;
    }

    private static LinkProperties requireNetwork(ConnectivityManager manager, Network network) throws IOException {
        NetworkCapabilities caps = manager == null || network == null ? null
                : manager.getNetworkCapabilities(network);
        LinkProperties links = caps == null ? null : manager.getLinkProperties(network);
        if (caps == null || !network.equals(manager.getActiveNetwork())
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || links == null || links.getHttpProxy() != null || !network.equals(manager.getActiveNetwork()))
            throw denied("The reviewed validated direct Android network is unavailable.");
        return links;
    }

    private static void scope(Context context, boolean privateMode, boolean labEnabled) throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (!BuildConfig.DEBUG || !qa.equals(BuildConfig.APPLICATION_ID) || context == null
                || !qa.equals(context.getPackageName()) || Build.VERSION.SDK_INT < MIN_API
                || privateMode || !labEnabled)
            throw denied("Metadata access requires the regular opted-in debug QA app on Android 10+.");
    }

    private static byte[] ascii(String value) { return value.getBytes(StandardCharsets.US_ASCII); }
    private static long elapsed() { return SystemClock.elapsedRealtime(); }
    private static boolean expired(long until) { return elapsed() >= until; }
    private static IOException denied(String message) { return new IOException(message); }
}
