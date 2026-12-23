package dev.fastsearch.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Files that only someone with the passphrase can read or change. PBKDF2 makes the key, every file gets its own from that
 * and its name, and AES-256-GCM seals pieces of 64 KiB, so large files need little memory and a cut or reordered file fails.
 */
public final class SealedFile {
    /** Fewer rounds are refused, whatever a server says about how the key was made. */
    public static final int ROUNDS = 600_000;
    private static final int MOST_ROUNDS = 10_000_000, PIECE = 1 << 16, TAG = 16;
    private static final byte[] MAGIC = "ANYSEAL1".getBytes(StandardCharsets.US_ASCII);
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class WrongKey extends IOException { WrongKey(String message) { super(message); } }

    public static byte[] random(int size) { byte[] bytes = new byte[size]; RANDOM.nextBytes(bytes); return bytes; }

    public static byte[] key(char[] passphrase, byte[] salt, int rounds) throws IOException {
        if (rounds < ROUNDS || rounds > MOST_ROUNDS || salt.length < 16) throw new IOException("This sync folder was not made by Anything.");
        PBEKeySpec spec = new PBEKeySpec(passphrase, salt, rounds, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException missing) { throw new IOException("This device cannot encrypt files.", missing); }
        finally { spec.clearPassword(); }
    }

    private static SecretKeySpec fileKey(byte[] key, byte[] salt, String name) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        mac.update(MAGIC); mac.update(salt);
        return new SecretKeySpec(mac.doFinal(name.getBytes(StandardCharsets.UTF_8)), "AES");
    }
    /** The key is used for one file only, so a counter never repeats. The last piece is marked: nothing can be cut off. */
    private static Cipher cipher(int mode, SecretKeySpec key, int piece, boolean last) throws GeneralSecurityException {
        byte[] nonce = ByteBuffer.allocate(12).putInt(0).putInt(piece).putInt(last ? 1 : 0).array();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(TAG * 8, nonce));
        return cipher;
    }

    /** Everything written is sealed; closing it writes the last piece and closes the target. */
    public static OutputStream seal(OutputStream out, byte[] key, String name) throws IOException {
        byte[] salt = random(16);
        SecretKeySpec own;
        try { own = fileKey(key, salt, name); } catch (GeneralSecurityException missing) { throw new IOException("This device cannot encrypt files.", missing); }
        out.write(MAGIC); out.write(salt);
        return new OutputStream() {
            private final byte[] piece = new byte[PIECE];
            private int filled, count;
            private boolean closed;
            private void flushPiece(boolean last) throws IOException {
                try { out.write(cipher(Cipher.ENCRYPT_MODE, own, count, last).doFinal(piece, 0, filled)); }
                catch (GeneralSecurityException failed) { throw new IOException("This file could not be encrypted.", failed); }
                if (++count < 0) throw new IOException("This file is too large.");
                filled = 0;
            }
            @Override public void write(int value) throws IOException { write(new byte[]{(byte) value}, 0, 1); }
            @Override public void write(byte[] from, int offset, int length) throws IOException {
                if (closed) throw new IOException("Closed.");
                while (length > 0) {
                    // A full piece waits until more follows, because the last one is marked.
                    if (filled == PIECE) flushPiece(false);
                    int part = Math.min(length, PIECE - filled);
                    System.arraycopy(from, offset, piece, filled, part);
                    filled += part; offset += part; length -= part;
                }
            }
            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                try { flushPiece(true); out.flush(); } finally { Arrays.fill(piece, (byte) 0); out.close(); }
            }
        };
    }

    private static int fill(InputStream in, byte[] into, int from, int most) throws IOException {
        int at = from;
        while (at < most) { int n = in.read(into, at, most - at); if (n < 0) break; at += n; }
        return at;
    }
    /** Checked piece by piece while it is read. Nothing of a changed piece is ever returned. */
    public static InputStream open(InputStream in, byte[] key, String name) throws IOException {
        byte[] head = new byte[MAGIC.length + 16];
        if (fill(in, head, 0, head.length) != head.length || !Arrays.equals(Arrays.copyOf(head, MAGIC.length), MAGIC)) throw new IOException("This sync folder was not made by Anything.");
        SecretKeySpec own;
        try { own = fileKey(key, Arrays.copyOfRange(head, MAGIC.length, head.length), name); } catch (GeneralSecurityException missing) { throw new IOException("This device cannot decrypt files.", missing); }
        return new InputStream() {
            private byte[] sealed = new byte[PIECE + TAG + 1], plain = new byte[0];
            private int have = fill(in, sealed, 0, sealed.length), at, count;
            private boolean ended;
            private boolean next() throws IOException {
                if (ended) return false;
                boolean last = have < sealed.length;
                int length = last ? have : PIECE + TAG;
                if (length < TAG) throw new EOFException("This file is incomplete.");
                try { plain = cipher(Cipher.DECRYPT_MODE, own, count, last).doFinal(sealed, 0, length); }
                catch (AEADBadTagException changed) { throw count == 0 ? new WrongKey("The passphrase is not right.") : new IOException("This file is damaged."); }
                catch (GeneralSecurityException failed) { throw new IOException("This file is damaged.", failed); }
                count++; at = 0; ended = last;
                if (!last) { sealed[0] = sealed[PIECE + TAG]; have = fill(in, sealed, 1, sealed.length); }
                return true;
            }
            @Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 255; }
            @Override public int read(byte[] into, int offset, int length) throws IOException {
                if (length == 0) return 0;
                while (at == plain.length) if (!next()) return -1;
                int part = Math.min(length, plain.length - at);
                System.arraycopy(plain, at, into, offset, part);
                at += part;
                return part;
            }
            @Override public void close() throws IOException { in.close(); }
        };
    }

    public static byte[] all(InputStream in, int most) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] part = new byte[1 << 14];
        for (int n; (n = in.read(part)) >= 0; ) { if (out.size() + n > most) throw new IOException("This file is too large."); out.write(part, 0, n); }
        return out.toByteArray();
    }
    private SealedFile() {}
}
