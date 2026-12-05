package dev.fastsearch.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.BitSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Optional, unwired Android receiver for the production lifecycle coordinator.
 * A fresh pin binds one reviewed numeric public TCP endpoint to one direct validated Network.
 * No DNS, tracker, DHT, PEX, alternate peer, listener, extension handshake, upload or resume.
 * Standard BEP 3 only: https://www.bittorrent.org/beps/bep_0003.html
 */
final class BrowserTorrentAndroidPieceReceiver implements BrowserTorrentTransferCoordinator.Receiver,
        BrowserTorrentTransferCoordinator.RoutePolicy, AutoCloseable {
    private static final int BLOCK = 16 * 1024, MAX_PIECE = 4 * 1024 * 1024;
    private static final int MAX_PIECES = 65_536, MAX_BITFIELD = MAX_PIECES / 8;
    private static final int MAX_FRAME = BLOCK + 9, MAX_FRAMES = 262_144, WAIT_FRAMES = 256;
    private static final int WATCH_PERIOD_MS = 200, CONNECT_MS = 5_000, READ_MS = 5_000;
    private static final long PAYLOAD_CAP = 1024L * 1024 * 1024, FRAME_OVERHEAD = 8L * 1024 * 1024;
    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
    private final ConnectivityManager connectivity;
    private final Network network;
    private final InetAddress numericIp;
    private final byte[] ipBytes;
    private final int port;
    private final BrowserTorrentTransferCoordinator.NetworkKey key;
    private final AtomicBoolean opened = new AtomicBoolean(), disposed = new AtomicBoolean();
    private final AtomicReference<Lease> active = new AtomicReference<>();

    private BrowserTorrentAndroidPieceReceiver(ConnectivityManager connectivity, Network network,
            InetAddress numericIp, int port) {
        this.connectivity = connectivity;
        this.network = network;
        this.numericIp = numericIp;
        ipBytes = numericIp.getAddress();
        this.port = port;
        key = new BrowserTorrentTransferCoordinator.NetworkKey("direct-" + UUID.randomUUID());
    }

    /** Offline route snapshot. Caller displays this exact network disclosure before approval. */
    static BrowserTorrentAndroidPieceReceiver pin(Context context,
            BrowserTorrentTransferCoordinator.Endpoint exact) throws IOException {
        if (context == null || exact == null) throw denied("One reviewed public endpoint is required.");
        try {
            ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
            Network network = manager == null ? null : manager.getActiveNetwork();
            directNetwork(manager, network);
            return new BrowserTorrentAndroidPieceReceiver(manager, network, address(exact), exact.port);
        } catch (SecurityException unavailable) {
            throw denied("Android did not grant network status access.");
        }
    }

    BrowserTorrentTransferCoordinator.NetworkKey networkKey() { return key; }

    boolean matchesExactNetwork(Network expected) {
        return expected != null && network.equals(expected) && !disposed.get();
    }

    /** This checks identity only and must never resolve DNS or start a connection. */
    @Override public void requireCurrent(BrowserTorrentTransferCoordinator.Endpoint endpoint,
            BrowserTorrentTransferCoordinator.NetworkKey binding) throws IOException {
        if (disposed.get() || endpoint == null || !key.equals(binding) || port != endpoint.port
                || !Arrays.equals(ipBytes, endpoint.copyAddress())
                || !BrowserDownloadProtocol.publicAddress(numericIp)) {
            throw stopped("The exact approved endpoint or network key is no longer valid.");
        }
        try {
            directNetwork(connectivity, network);
        } catch (SecurityException unavailable) {
            throw stopped("The approved Android network is no longer available.");
        }
    }

    /**
     * Worker-only. Call solely via the coordinator after approval; one socket attempt, even when
     * connect/handshake fails. Gate and short socket deadlines apply before any peer bytes are sent.
     */
    @Override public BrowserTorrentTransferCoordinator.PieceSession open(
            BrowserTorrentTransferCoordinator.Selection selection, BrowserTorrentTransferCoordinator.Gate gate)
            throws IOException {
        if (selection == null || gate == null || Looper.myLooper() == Looper.getMainLooper())
            throw denied("A receive-only worker and exact approved selection are required.");
        if (selection.fullPieceBytes <= 0 || selection.fullPieceBytes > PAYLOAD_CAP)
            throw denied("Approved piece bytes exceed the receiver cap.");
        byte[] hash = decodeHash(selection.infoHash);
        gate.check();
        requireCurrent(selection.endpoint, selection.network);
        if (!opened.compareAndSet(false, true)) throw stopped("This network pin was already used.");
        Lease lease = null;
        boolean ready = false;
        try {
            lease = new Lease(this, selection, gate);
            if (!active.compareAndSet(null, lease)) throw stopped("An exact peer socket is already active.");
            lease.check();
            lease.watch();
            network.bindSocket(lease.socket);
            lease.check();
            lease.socket.connect(new InetSocketAddress(numericIp, port),
                    lease.timeoutMs(CONNECT_MS));
            if (!numericIp.equals(lease.socket.getInetAddress()) || lease.socket.getPort() != port)
                throw denied("The connected address differs from the reviewed numeric peer.");
            lease.socket.setTcpNoDelay(true);
            lease.check();
            Session session = new Session(lease, selection.fullPieceBytes);
            session.handshake(hash);
            lease.check();
            ready = true;
            return session;
        } catch (SecurityException unavailable) {
            throw denied("Android did not grant the exact direct peer route.");
        } finally {
            Arrays.fill(hash, (byte) 0);
            if (!ready && lease != null) lease.close();
        }
    }

    /** Runtime may revoke the exact pin before, during, or after any network operation. */
    @Override public void close() {
        disposed.set(true);
        Lease socket = active.getAndSet(null);
        if (socket != null) socket.close();
    }

    private static void directNetwork(ConnectivityManager manager, Network pinned) throws IOException {
        NetworkCapabilities caps = manager == null || pinned == null
                ? null : manager.getNetworkCapabilities(pinned);
        LinkProperties config = caps == null ? null : manager.getLinkProperties(pinned);
        if (caps == null || !pinned.equals(manager.getActiveNetwork())
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || config == null || config.getHttpProxy() != null) {
            throw stopped("The reviewed validated direct Android network is unavailable.");
        }
    }

    private static InetAddress address(BrowserTorrentTransferCoordinator.Endpoint endpoint) throws IOException {
        byte[] binary = endpoint.copyAddress();
        InetAddress result = binary.length == 16 ? Inet6Address.getByAddress(null, binary, -1)
                : InetAddress.getByAddress(binary);
        if (endpoint.port < 1024 || endpoint.port > 65535
                || !BrowserDownloadProtocol.publicAddress(result)) {
            throw denied("The exact approved numeric address is not public.");
        }
        return result;
    }

    private static final class Lease {
        final BrowserTorrentAndroidPieceReceiver owner;
        final BrowserTorrentTransferCoordinator.Selection selection;
        final BrowserTorrentTransferCoordinator.Gate gate;
        final Socket socket = new Socket(Proxy.NO_PROXY);
        final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<ScheduledExecutorService> watchdog = new AtomicReference<>();

        Lease(BrowserTorrentAndroidPieceReceiver owner, BrowserTorrentTransferCoordinator.Selection selection,
                BrowserTorrentTransferCoordinator.Gate gate) {
            this.owner = owner; this.selection = selection; this.gate = gate;
        }

        void check() throws IOException {
            if (closed.get() || Thread.currentThread().isInterrupted())
                throw stopped("The exact peer socket was cancelled.");
            gate.check();
            // Do not rely on the caller having injected this instance as the RoutePolicy.
            owner.requireCurrent(selection.endpoint, selection.network);
            if (closed.get()) throw stopped("The exact peer socket was cancelled.");
        }

        int timeoutMs(int max) throws IOException {
            check();
            return (int) Math.min(max, Math.max(1L, gate.remainingMillis()));
        }

        void watch() throws IOException {
            check();
            ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "AnythingTorrentReceiveDeadline");
                thread.setDaemon(true);
                return thread;
            });
            if (!watchdog.compareAndSet(null, timer)) {
                timer.shutdownNow();
                throw stopped("An exact peer watchdog is already active.");
            }
            try {
                timer.scheduleWithFixedDelay(() -> {
                    try { check(); }
                    catch (IOException | RuntimeException ended) { close(); }
                }, WATCH_PERIOD_MS, WATCH_PERIOD_MS, TimeUnit.MILLISECONDS);
            } catch (RuntimeException unavailable) {
                close();
                throw stopped("Could not monitor the approved direct peer.");
            }
            check();
        }

        void close() {
            if (closed.compareAndSet(false, true)) {
                try { socket.close(); } catch (IOException ignored) {}
            }
            // A cancellation may race timer attachment; repeat callers still drain either timer.
            ScheduledExecutorService timer = watchdog.getAndSet(null);
            if (timer != null) timer.shutdownNow();
            owner.active.compareAndSet(this, null);
        }
    }

    /** Raw input without read-ahead. Rejecting an unsolicited payload never consumes its body. */
    private static final class ExactInput extends InputStream {
        final Lease lease;
        final InputStream source;
        long remaining;

        ExactInput(Lease lease, long wireBudget) throws IOException {
            this.lease = lease;
            source = lease.socket.getInputStream();
            remaining = wireBudget;
        }

        @Override public int read() throws IOException {
            before(1);
            int value = source.read();
            if (value >= 0) remaining--;
            lease.check();
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            before(length);
            int n = source.read(bytes, offset, length);
            if (n > 0) remaining -= n;
            lease.check();
            return n;
        }

        private void before(int length) throws IOException {
            if (length < 0 || length > remaining) throw denied("Receive-only wire-byte cap reached.");
            lease.socket.setSoTimeout(lease.timeoutMs(READ_MS));
        }
    }

    /**
     * One ordered PieceRequest at a time. This socket has no API to advertise bits or send pieces.
     * The coordinator independently hashes returned full pieces before storage.
     */
    private static final class Session implements BrowserTorrentTransferCoordinator.PieceSession {
        final Lease lease;
        final DataInputStream in;
        final DataOutputStream out;
        final BitSet available = new BitSet();
        final byte[] intBuffer = new byte[4], replyHeader = new byte[8];
        final AtomicBoolean reading = new AtomicBoolean();
        boolean choked = true, sawMessage;
        int frames, lastPiece = -1;
        long payloadLeft;

        Session(Lease lease, long payloadBudget) throws IOException {
            this.lease = lease;
            payloadLeft = payloadBudget;
            in = new DataInputStream(new ExactInput(lease, payloadBudget + FRAME_OVERHEAD));
            out = new DataOutputStream(lease.socket.getOutputStream());
        }

        void handshake(byte[] hash) throws IOException {
            byte[] identity = new byte[20];
            byte[] hello = new byte[68];
            new SecureRandom().nextBytes(identity);
            hello[0] = (byte) PROTOCOL.length;
            System.arraycopy(PROTOCOL, 0, hello, 1, PROTOCOL.length);
            // Remaining eight reserved bytes default to zero. No extensions or incoming capabilities.
            System.arraycopy(hash, 0, hello, 28, 20);
            System.arraycopy(identity, 0, hello, 48, 20);
            lease.check();
            out.write(hello);
            out.flush();
            byte[] reply = new byte[68];
            if (in.readUnsignedByte() != PROTOCOL.length) throw denied("Unexpected BitTorrent protocol.");
            in.readFully(reply, 1, reply.length - 1);
            if (!MessageDigest.isEqual(PROTOCOL, Arrays.copyOfRange(reply, 1, 20))
                    || !MessageDigest.isEqual(hash, Arrays.copyOfRange(reply, 28, 48))
                    || MessageDigest.isEqual(identity, Arrays.copyOfRange(reply, 48, 68)))
                throw denied("The direct peer did not confirm the reviewed v1 identity.");
            send(new byte[] {0, 0, 0, 1, 2}); // Interested, not an upload or an extension request.
        }

        @Override public byte[] read(BrowserTorrentTransferCoordinator.PieceRequest requested,
                BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            if (gate != lease.gate || !reading.compareAndSet(false, true))
                throw stopped("The exact piece request is not owned by this receive session.");
            byte[] result = null;
            boolean successful = false;
            try {
                lease.check();
                if (requested == null || requested.index <= lastPiece || requested.index >= MAX_PIECES
                        || requested.offset < 0 || requested.length < 1 || requested.length > MAX_PIECE
                        || requested.length > payloadLeft) throw denied("Invalid ordered full-piece request.");
                int idle = 0;
                while (choked || !available.get(requested.index)) {
                    if (++idle > WAIT_FRAMES) throw denied("No exact requested piece was offered by the peer.");
                    frame(null, -1, 0, 0);
                }
                result = new byte[requested.length];
                for (int offset = 0; offset < result.length;) {
                    int count = Math.min(BLOCK, result.length - offset);
                    requestBlock(requested.index, offset, count);
                    idle = 0;
                    while (!frame(result, requested.index, offset, count)) {
                        if (++idle > WAIT_FRAMES) throw denied("No exact requested block was received.");
                    }
                    offset += count;
                }
                lease.check();
                lastPiece = requested.index;
                payloadLeft -= requested.length;
                successful = true;
                return result;
            } finally {
                if (!successful) {
                    if (result != null) Arrays.fill(result, (byte) 0);
                    close();
                }
                reading.set(false);
            }
        }

        private boolean frame(byte[] target, int index, int offset, int count) throws IOException {
            if (++frames > MAX_FRAMES) throw denied("Receive-only frame cap reached.");
            in.readFully(intBuffer);
            int length = bigEndian(intBuffer, 0);
            if (length == 0) return false;
            if (length < 1 || length > MAX_FRAME) throw denied("Invalid peer frame size.");
            int id = in.readUnsignedByte();
            boolean first = !sawMessage;
            sawMessage = true;
            switch (id) {
                case 0: // Choke
                case 1: // Unchoke
                    if (length != 1 || (id == 0 && target != null))
                        throw denied("The peer choked while an exact block was outstanding.");
                    choked = id == 0;
                    return false;
                case 2: // Interested: no reply or upload.
                case 3: // Not interested.
                    if (length != 1) throw denied("Invalid peer interest frame.");
                    return false;
                case 4: // Have
                    if (length != 5) throw denied("Invalid peer Have frame.");
                    in.readFully(intBuffer);
                    int have = bigEndian(intBuffer, 0);
                    if (have < 0 || have >= MAX_PIECES) throw denied("Invalid advertised piece index.");
                    available.set(have);
                    return false;
                case 5: // Bitfield: only scheduling hint, never authenticates a piece.
                    if (!first || length < 2 || length > MAX_BITFIELD + 1)
                        throw denied("Invalid peer bitfield.");
                    byte[] field = new byte[length - 1];
                    in.readFully(field);
                    for (int i = 0; i < field.length; i++) {
                        for (int bit = 0; bit < 8; bit++)
                            if ((field[i] & (128 >>> bit)) != 0) available.set(i * 8 + bit);
                    }
                    return false;
                case 7: // Piece: accept only response to the sole outstanding exact request.
                    if (target == null || choked || length != count + 9)
                        throw denied("Unsolicited or oversized peer block.");
                    in.readFully(replyHeader);
                    if (bigEndian(replyHeader, 0) != index || bigEndian(replyHeader, 4) != offset)
                        throw denied("Peer returned the wrong piece or offset.");
                    in.readFully(target, offset, count);
                    return true;
                default:
                    // Never read the body of upload requests, extensions, discovery, or unknown frames.
                    throw denied("Unsupported traffic on the receive-only peer connection.");
            }
        }

        private void requestBlock(int index, int offset, int count) throws IOException {
            if (choked || count <= 0 || count > BLOCK)
                throw denied("Cannot request an out-of-scope peer block.");
            byte[] request = new byte[17];
            putInt(request, 0, 13);
            request[4] = 6;
            putInt(request, 5, index);
            putInt(request, 9, offset);
            putInt(request, 13, count);
            send(request);
        }

        private void send(byte[] bytes) throws IOException {
            lease.check();
            out.write(bytes);
            out.flush();
            lease.check();
        }

        @Override public void close() { lease.close(); }
    }

    private static byte[] decodeHash(String hash) throws IOException {
        if (hash == null || !hash.matches("[0-9a-f]{40}")) throw denied("Invalid reviewed v1 identity.");
        byte[] bytes = new byte[20];
        for (int i = 0; i < bytes.length; i++)
            bytes[i] = (byte) ((Character.digit(hash.charAt(2 * i), 16) << 4)
                    | Character.digit(hash.charAt(2 * i + 1), 16));
        return bytes;
    }

    private static int bigEndian(byte[] b, int i) {
        return ((b[i] & 255) << 24) | ((b[i+1] & 255) << 16) | ((b[i+2] & 255) << 8) | (b[i+3] & 255);
    }

    private static void putInt(byte[] b, int i, int value) {
        b[i] = (byte) (value >>> 24); b[i+1] = (byte) (value >>> 16);
        b[i+2] = (byte) (value >>> 8); b[i+3] = (byte) value;
    }

    private static ProtocolException denied(String reason) { return new ProtocolException(reason); }
    private static InterruptedIOException stopped(String reason) { return new InterruptedIOException(reason); }
}
