package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class BrowserTorrentLoopbackTest {
    private static final int PIECE = 20 * 1024, BLOCK = 16 * 1024, TAIL = 7;
    private static final byte FILL = (byte) 0xa1;
    private static int checks;

    public static void main(String[] args) throws Exception {
        Fixture fixture = new Fixture();
        exactSeed(fixture);
        repeatCannotExceedBudget(fixture);
        receive(fixture, true, false);
        receive(fixture, false, false);
        receive(fixture, true, true);
        System.out.println("PASS " + checks + " torrent loopback checks (no discovery, public peer, or file access)");
    }

    private static void exactSeed(Fixture f) throws Exception {
        try (ServerSocket server = loopbackListener()) {
            FutureTask<Long> result = background(() ->
                    BrowserTorrentLoopbackSeeder.send(server.getLocalPort(), f.hash, f.torrent, f.bytes));
            try (Socket peer = accept(server)) {
                DataInputStream in = new DataInputStream(peer.getInputStream());
                DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                seedHandshake(in, out, f);
                check(readSeedBlock(in, out, f, 0, 0, BLOCK), "exact first emitted block");
                check(readSeedBlock(in, out, f, 0, BLOCK, PIECE - BLOCK), "exact second emitted block");
                check(readSeedBlock(in, out, f, 1, 0, TAIL), "exact final short piece");
                check(in.read() == -1, "seeder closes at exact upload budget");
            }
            check(get(result) == f.bytes.length, "seeder returns exact uploaded byte count");
        }
        try {
            BrowserTorrentLoopbackSeeder.send(49152, f.hash, f.torrent, new byte[3]);
            throw new AssertionError("incomplete seed fixture accepted");
        } catch (ProtocolException expected) {
            check("Incomplete fixture.".equals(expected.getMessage()), "incomplete input rejected before connection");
        }
    }

    private static void repeatCannotExceedBudget(Fixture f) throws Exception {
        try (ServerSocket server = loopbackListener()) {
            FutureTask<Long> result = background(() ->
                    BrowserTorrentLoopbackSeeder.send(server.getLocalPort(), f.hash, f.torrent, f.bytes));
            try (Socket peer = accept(server)) {
                DataInputStream in = new DataInputStream(peer.getInputStream());
                DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                seedHandshake(in, out, f);
                check(readSeedBlock(in, out, f, 0, 0, BLOCK), "valid bytes can precede budget refusal");
                sendRequest(out, 0, 0, PIECE - BLOCK + TAIL + 1);
                check(in.read() == -1, "over-budget request emits no frame or payload");
            }
            try {
                get(result);
                throw new AssertionError("over-budget duplicate request was accepted");
            } catch (ProtocolException expected) {
                check(expected.getMessage().contains("upload budget"), "duplicate bytes cannot bypass total upload cap");
            }
        }
    }

    private static void seedHandshake(DataInputStream in, DataOutputStream out, Fixture f) throws Exception {
        handshake(in, out, f);
        check(in.readInt() == 2 && in.readUnsignedByte() == 5 && in.readUnsignedByte() == 0xc0,
                "seed announces exactly the two complete pieces");
        control(out, 2);
        check(in.readInt() == 1 && in.readUnsignedByte() == 1, "interest precedes permission to request");
    }

    private static boolean readSeedBlock(DataInputStream in, DataOutputStream out, Fixture f,
            int index, int offset, int count) throws IOException {
        sendRequest(out, index, offset, count);
        check(in.readInt() == count + 9 && in.readUnsignedByte() == 7
                && in.readInt() == index && in.readInt() == offset, "seed response matches requested piece and offset");
        byte[] actual = new byte[count];
        in.readFully(actual);
        int from = index * PIECE + offset;
        return Arrays.equals(actual, Arrays.copyOfRange(f.bytes, from, from + count));
    }

    private static void receive(Fixture f, boolean sequential, boolean corrupt) throws Exception {
        byte[] output = new byte[f.bytes.length];
        Arrays.fill(output, FILL);
        Map<Integer, byte[]> destination = Collections.singletonMap(0, output);
        try (ServerSocket server = loopbackListener()) {
            FutureTask<Map<Integer, byte[]>> result = background(() ->
                    BrowserTorrentLoopbackReceiver.receive(server.getLocalPort(), f.hash, f.torrent.pieceCount,
                            f.plan, destination, sequential));
            List<Integer> order = new ArrayList<>();
            try (Socket peer = accept(server)) {
                DataInputStream in = new DataInputStream(peer.getInputStream());
                DataOutputStream out = new DataOutputStream(peer.getOutputStream());
                handshake(in, out, f);
                check(in.readInt() == 1 && in.readUnsignedByte() == 2, "receiver does not upload; it requests interest");
                out.writeInt(2);
                out.writeByte(5);
                out.writeByte(0x40); // Only the later piece is available initially.
                control(out, 1);
                if (sequential) {
                    peer.setSoTimeout(220);
                    try {
                        in.readByte();
                        throw new AssertionError("sequential receiver requested a later piece before lowest missing");
                    } catch (SocketTimeoutException expected) {
                        check(true, "sequential receiver waits while only the later piece is available");
                    } finally {
                        peer.setSoTimeout(2_000);
                    }
                } else {
                    serveRequest(in, out, f, order, 1, 0, TAIL, false);
                }
                out.writeInt(5);
                out.writeByte(4);
                out.writeInt(0);
                out.flush();
                serveRequest(in, out, f, order, 0, 0, BLOCK, false);
                serveRequest(in, out, f, order, 0, BLOCK, PIECE - BLOCK, corrupt);
                if (sequential && !corrupt) serveRequest(in, out, f, order, 1, 0, TAIL, false);
                check(in.read() == -1, "receiver closes without any extra or upload request");
            }
            if (corrupt) {
                try {
                    get(result);
                    throw new AssertionError("corrupt data was accepted");
                } catch (ProtocolException expected) {
                    check(expected.getMessage().contains("piece verification failed"), "full-piece hash corruption rejected");
                }
                byte[] pristine = new byte[output.length];
                Arrays.fill(pristine, FILL);
                check(Arrays.equals(pristine, output), "failed multi-block piece exposed no bytes");
                check(order.equals(Arrays.asList(0, 0)), "corruption stops before requesting later payload");
            } else {
                check(get(result) == destination && Arrays.equals(f.bytes, output), "receiver reconstructed exact bytes");
                check(order.equals(sequential ? Arrays.asList(0, 0, 1) : Arrays.asList(1, 0, 0)),
                        "wire request order matches chosen mode");
            }
        }
    }

    private static void serveRequest(DataInputStream in, DataOutputStream out, Fixture f,
            List<Integer> order, int i, int from, int count, boolean corrupt) throws IOException {
        check(in.readInt() == 13 && in.readUnsignedByte() == 6 && in.readInt() == i
                && in.readInt() == from && in.readInt() == count, "received exact bounded request");
        order.add(i);
        out.writeInt(count + 9);
        out.writeByte(7);
        out.writeInt(i);
        out.writeInt(from);
        int start = i * PIECE + from;
        byte[] body = Arrays.copyOfRange(f.bytes, start, start + count);
        if (corrupt) body[body.length - 1] ^= 1;
        out.write(body);
        out.flush();
    }

    private static void sendRequest(DataOutputStream out, int index, int offset, int bytes) throws IOException {
        out.writeInt(13);
        out.writeByte(6);
        out.writeInt(index);
        out.writeInt(offset);
        out.writeInt(bytes);
        out.flush();
    }

    private static void control(DataOutputStream out, int type) throws IOException {
        out.writeInt(1);
        out.writeByte(type);
        out.flush();
    }

    private static void handshake(DataInputStream in, DataOutputStream out, Fixture f) throws IOException {
        BrowserTorrentLoopbackReceiver.handshake(in, out, BrowserTorrentLoopbackReceiver.decodeHash(f.hash));
    }

    private static ServerSocket loopbackListener() throws IOException {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        for (int attempt = 0; attempt < 64; attempt++) {
            int port = java.util.concurrent.ThreadLocalRandom.current().nextInt(49152, 65536);
            try {
                ServerSocket server = new ServerSocket(port, 1, loopback);
                try {
                    server.setSoTimeout(2_000);
                    return server;
                } catch (IOException timeoutSetup) {
                    server.close();
                    throw timeoutSetup;
                }
            } catch (java.net.BindException occupied) {
                // Use a different loopback-only high port when an unrelated local process owns this one.
            }
        }
        throw new IOException("No eligible test-only loopback port.");
    }

    private static Socket accept(ServerSocket server) throws IOException {
        Socket socket = server.accept();
        if (!socket.getInetAddress().equals(server.getInetAddress())) {
            socket.close();
            throw new AssertionError("non-loopback peer refused");
        }
        socket.setSoTimeout(2_000);
        return socket;
    }

    private static <T> FutureTask<T> background(Callable<T> work) {
        FutureTask<T> task = new FutureTask<>(work);
        Thread worker = new Thread(task, "isolated synthetic torrent fixture");
        worker.setDaemon(true);
        worker.start();
        return task;
    }

    private static <T> T get(FutureTask<T> task) throws Exception {
        try { return task.get(4, TimeUnit.SECONDS); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception) throw (Exception)e.getCause();
            if (e.getCause() instanceof Error) throw (Error)e.getCause();
            throw new AssertionError(e);
        }
    }

    private static final class Fixture {
        final byte[] bytes = new byte[PIECE + TAIL];
        final BrowserTorrentIntake.Torrent torrent;
        final BrowserTorrentPiecePlan plan;
        final String hash;

        Fixture() throws Exception {
            new java.util.Random(672052).nextBytes(bytes);
            ByteArrayOutputStream info = new ByteArrayOutputStream();
            info.write(("d4:infod6:lengthi" + bytes.length + "e4:name11:fixture.bin12:piece lengthi"
                    + PIECE + "e6:pieces40:").getBytes(StandardCharsets.US_ASCII));
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            info.write(digest.digest(Arrays.copyOfRange(bytes, 0, PIECE)));
            info.write(digest.digest(Arrays.copyOfRange(bytes, PIECE, bytes.length)));
            info.write("ee".getBytes(StandardCharsets.US_ASCII));
            torrent = BrowserTorrentIntake.readTorrent(info.toByteArray());
            hash = torrent.infoHashHex;
            plan = new BrowserTorrentPiecePlan(torrent, new int[]{0});
            check(Arrays.equals(bytes, union(plan.verify(0, Arrays.copyOfRange(bytes, 0, PIECE)).get(0).copyBytes(),
                    plan.verify(1, Arrays.copyOfRange(bytes, PIECE, bytes.length)).get(0).copyBytes())),
                    "all fixture bytes verified against parsed metadata before any seed");
        }

        private byte[] union(byte[] a, byte[] b) {
            byte[] result = Arrays.copyOf(a, a.length + b.length);
            System.arraycopy(b, 0, result, a.length, b.length);
            return result;
        }
    }

    private static void check(boolean pass, String label) {
        if (!pass) throw new AssertionError(label);
        checks++;
    }
}
