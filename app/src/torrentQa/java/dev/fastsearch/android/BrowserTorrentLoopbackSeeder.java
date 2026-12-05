package dev.fastsearch.android;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ProtocolException;
import java.net.Socket;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** One explicitly approved seed session for verified synthetic bytes, confined to IPv4 loopback. */
final class BrowserTorrentLoopbackSeeder {
    private static final int BLOCK = 16 * 1024;
    private static final int MAX_FRAMES = 4096;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, work -> {
        Thread thread = new Thread(work, "anything-torrent-fixture-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static { DEADLINES.setRemoveOnCancelPolicy(true); }

    static long send(int port, String hash, BrowserTorrentIntake.Torrent torrent, byte[] verified) throws IOException {
        // The approval owns this array and does not expose it to callers.
        if (verified.length != torrent.totalLength) throw invalid("Incomplete fixture.");
        long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try (Socket socket = BrowserTorrentLoopbackReceiver.connectLoopback(port)) {
            ScheduledFuture<?> cutoff = DEADLINES.schedule(() -> {
                try { socket.close(); }
                catch (IOException ignored) { /* already closed */ }
            }, Math.max(0, stop - System.nanoTime()), TimeUnit.NANOSECONDS);
            try { return serve(socket, stop, hash, torrent, verified); }
            finally { cutoff.cancel(false); }
        }
    }

    private static long serve(Socket socket, long stop, String hash,
            BrowserTorrentIntake.Torrent torrent, byte[] verified) throws IOException {
        DataInputStream in = new DataInputStream(new BrowserTorrentLoopbackReceiver.DeadlineInput(socket, stop));
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        BrowserTorrentLoopbackReceiver.handshake(in, out, BrowserTorrentLoopbackReceiver.decodeHash(hash));
        byte[] bitfield = new byte[(torrent.pieceCount + 7) / 8];
        for (int piece = 0; piece < torrent.pieceCount; piece++)
            bitfield[piece / 8] |= (byte) (0x80 >>> (piece % 8));
        out.writeInt(bitfield.length + 1);
        out.writeByte(5);
        out.write(bitfield);
        out.flush();

        boolean granted = false;
        long uploaded = 0;
        for (int frame = 0; frame < MAX_FRAMES; frame++) {
            int size;
            try { size = in.readInt(); }
            catch (java.io.EOFException closed) { return uploaded; }
            if (size == 0) continue;
            if (size < 1 || size > 33) throw invalid("Invalid fixture control frame.");
            int type = in.readUnsignedByte();
            if (type == 2 || type == 3) {
                if (size != 1) throw invalid("Invalid fixture interest frame.");
                if (type == 3) return uploaded;
                if (!granted) {
                    out.writeInt(1);
                    out.writeByte(1);
                    out.flush();
                    granted = true;
                }
                continue;
            }
            if (type != 6 || size != 13 || !granted) throw invalid("Unsupported fixture request.");
            int index = in.readInt(), offset = in.readInt(), bytes = in.readInt();
            if (index < 0 || index >= torrent.pieceCount || offset < 0 || bytes <= 0 || bytes > BLOCK)
                throw invalid("Fixture request outside bounds.");
            long start = (long) index * torrent.pieceLength;
            long end = Math.min(start + torrent.pieceLength, verified.length);
            if ((long) offset + bytes > end - start || bytes > verified.length - uploaded)
                throw invalid("Fixture request exceeds piece or upload budget.");
            if (Thread.currentThread().isInterrupted() || stop - System.nanoTime() <= 0)
                throw new java.io.InterruptedIOException("Fixture seed ended.");
            out.writeInt(9 + bytes);
            out.writeByte(7);
            out.writeInt(index);
            out.writeInt(offset);
            out.write(verified, (int) start + offset, bytes);
            out.flush();
            uploaded += bytes;
            if (uploaded == verified.length) return uploaded;
        }
        throw invalid("Fixture frame limit reached.");
    }

    private static ProtocolException invalid(String message) { return new ProtocolException(message); }
    private BrowserTorrentLoopbackSeeder() {}
}
