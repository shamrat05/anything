package dev.fastsearch.android;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** BEP 3 receive-only fixture adapter. One exact IPv4 loopback peer; no discovery, listener or seeding. */
final class BrowserTorrentLoopbackReceiver {
    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
    private static final int BLOCK = 16 * 1024, MAX_FRAMES = 4096;
    private static final int MAX_CONNECT_MS = 1500, MAX_READ_MS = 2000, MAX_SESSION_MS = 20_000;

    static Map<Integer, byte[]> receive(int port, String infoHash, int pieceCount,
            BrowserTorrentPiecePlan plan, Map<Integer, byte[]> privateOutputs, boolean sequential) throws IOException {
        if (pieceCount < 1 || pieceCount > 256) throw invalid("Invalid fixture identity.");
        byte[] hash = decodeHash(infoHash);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(MAX_SESSION_MS);
        try (Socket socket = connectLoopback(port)) {
            return receiveConnected(socket, hash, pieceCount, plan, privateOutputs, sequential, deadline);
        }
    }

    /**
     * Shared receive-only BEP 3 frame path. The caller must already have pinned and validated the
     * connected socket and owns its limits/cancellation/close. Never opens a new connection.
     */
    static Map<Integer, byte[]> receiveConnected(Socket socket, String infoHash, int pieceCount,
            BrowserTorrentPiecePlan plan, Map<Integer, byte[]> privateOutputs, boolean sequential,
            long deadline) throws IOException {
        if (pieceCount < 1 || pieceCount > 256 || socket == null || !socket.isConnected()
                || socket.isClosed()) throw invalid("Invalid connected fixture.");
        return receiveConnected(socket, decodeHash(infoHash), pieceCount, plan, privateOutputs,
                sequential, deadline);
    }

    private static Map<Integer, byte[]> receiveConnected(Socket socket, byte[] hash, int pieceCount,
            BrowserTorrentPiecePlan plan, Map<Integer, byte[]> privateOutputs, boolean sequential,
            long deadline) throws IOException {
        Map<Integer, Integer> covered = new LinkedHashMap<>();
        for (Integer file : privateOutputs.keySet()) covered.put(file, 0);
        DataInputStream in = new DataInputStream(new DeadlineInput(socket, deadline));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        handshake(in, out, hash);
        out.writeInt(1);
        out.writeByte(2); // interested
        out.flush();
        Peer peer = new Peer(in, pieceCount);
        BitSet required = plan.requiredPieces(), verified = new BitSet();
        while (!required.equals(verified)) {
            int index = peer.choked ? -1 : plan.nextPiece(peer.available, verified, sequential);
            if (index < 0) {
                peer.frame(null, -1, 0, 0);
                continue;
            }
            byte[] piece = new byte[plan.pieceSize(index)];
            for (int offset = 0; offset < piece.length;) {
                int bytes = Math.min(BLOCK, piece.length - offset);
                out.writeInt(13);
                out.writeByte(6); // request
                out.writeInt(index);
                out.writeInt(offset);
                out.writeInt(bytes);
                out.flush();
                while (!peer.frame(piece, index, offset, bytes)) { /* bounded by read deadline and frame cap */ }
                offset += bytes;
            }
            try {
                for (BrowserTorrentPiecePlan.VerifiedSpan span : plan.verify(index, piece)) {
                    byte[] data = span.copyBytes(), file = privateOutputs.get(span.fileIndex);
                    int from = Math.toIntExact(span.fileOffset);
                    if (file == null || from < 0 || from > file.length - data.length)
                        throw invalid("Selected fixture output mismatch.");
                    System.arraycopy(data, 0, file, from, data.length);
                    covered.put(span.fileIndex, covered.get(span.fileIndex) + data.length);
                }
            } catch (IllegalArgumentException | ArithmeticException corrupt) {
                throw invalid("Fixture piece verification failed.");
            }
            verified.set(index);
        }
        for (Map.Entry<Integer, byte[]> file : privateOutputs.entrySet())
            if (covered.get(file.getKey()) != file.getValue().length)
                throw invalid("Incomplete selected fixture output.");
        return privateOutputs;
    }

    static Socket connectLoopback(int port) throws IOException {
        if (port < 49152 || port > 65535) throw invalid("Invalid fixture port.");
        InetAddress local = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        Socket socket = new Socket(Proxy.NO_PROXY);
        boolean ready = false;
        try {
            socket.connect(new InetSocketAddress(local, port), MAX_CONNECT_MS);
            if (!local.equals(socket.getInetAddress()) || socket.getPort() != port)
                throw invalid("Unexpected fixture peer.");
            socket.setTcpNoDelay(true);
            ready = true;
            return socket;
        } finally {
            if (!ready) socket.close();
        }
    }

    static byte[] decodeHash(String value) throws IOException {
        if (value == null || !value.matches("[a-f0-9]{40}")) throw invalid("Invalid fixture identity.");
        byte[] hash = new byte[20];
        for (int i = 0; i < hash.length; i++)
            hash[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return hash;
    }

    static void handshake(DataInputStream in, DataOutputStream out, byte[] hash) throws IOException {
        byte[] identity = new byte[20];
        new SecureRandom().nextBytes(identity);
        out.writeByte(PROTOCOL.length);
        out.write(PROTOCOL);
        out.write(new byte[8]); // advertise no extensions
        out.write(hash);
        out.write(identity);
        out.flush();
        byte[] protocol = new byte[PROTOCOL.length], reserved = new byte[8];
        byte[] remoteHash = new byte[20], remoteId = new byte[20];
        if (in.readUnsignedByte() != PROTOCOL.length) throw invalid("Unexpected fixture protocol.");
        in.readFully(protocol);
        in.readFully(reserved);
        in.readFully(remoteHash);
        in.readFully(remoteId);
        if (!MessageDigest.isEqual(PROTOCOL, protocol) || !MessageDigest.isEqual(hash, remoteHash)
                || MessageDigest.isEqual(identity, remoteId)) throw invalid("Fixture handshake mismatch.");
    }

    private static final class Peer {
        final DataInputStream in;
        final int pieces;
        final BitSet available = new BitSet();
        boolean choked = true, seenMessage;
        int frames;

        Peer(DataInputStream in, int pieces) { this.in = in; this.pieces = pieces; }

        boolean frame(byte[] piece, int index, int offset, int count) throws IOException {
            if (++frames > MAX_FRAMES) throw invalid("Fixture frame limit reached.");
            int length = in.readInt();
            if (length == 0) return false;
            if (length < 0 || length > BLOCK + 9) throw invalid("Invalid fixture frame size.");
            int id = in.readUnsignedByte();
            boolean first = !seenMessage;
            seenMessage = true;
            switch (id) {
                case 0: case 1:
                    if (length != 1 || (id == 0 && piece != null)) throw invalid("Unexpected fixture choke.");
                    choked = id == 0;
                    return false;
                case 4:
                    if (length != 5) throw invalid("Invalid fixture have frame.");
                    int have = in.readInt();
                    if (have < 0 || have >= pieces) throw invalid("Invalid fixture piece index.");
                    available.set(have);
                    return false;
                case 5:
                    if (!first || length != 1 + (pieces + 7) / 8) throw invalid("Invalid fixture bitfield.");
                    for (int base = 0; base < pieces; base += 8) {
                        int value = in.readUnsignedByte();
                        for (int bit = 0; bit < 8; bit++) {
                            if ((value & (128 >>> bit)) == 0) continue;
                            if (base + bit >= pieces) throw invalid("Invalid spare bit.");
                            available.set(base + bit);
                        }
                    }
                    return false;
                case 7:
                    if (piece == null || choked || length != count + 9
                            || in.readInt() != index || in.readInt() != offset)
                        throw invalid("Unsolicited or mismatched fixture piece.");
                    in.readFully(piece, offset, count);
                    return true;
                default:
                    // In particular, never respond to peer requests with upload data.
                    throw invalid("Unsupported receive-only fixture message.");
            }
        }
    }

    static final class DeadlineInput extends InputStream {
        private final Socket socket;
        private final InputStream in;
        private final long deadline;

        DeadlineInput(Socket socket, long deadline) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.deadline = deadline;
        }

        private void checkDeadline() throws IOException {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("Fixture cancelled.");
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new SocketTimeoutException("Fixture session expired.");
            socket.setSoTimeout((int) Math.min(MAX_READ_MS, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))));
        }

        @Override public int read() throws IOException { checkDeadline(); return in.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            checkDeadline();
            return in.read(b, off, len);
        }
    }

    private static ProtocolException invalid(String message) { return new ProtocolException(message); }
    private BrowserTorrentLoopbackReceiver() {}
}
