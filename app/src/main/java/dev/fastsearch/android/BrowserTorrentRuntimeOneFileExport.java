package dev.fastsearch.android;

import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Explicit one-file Downloads copy for the isolated direct receive QA sheet only. */
final class BrowserTorrentRuntimeOneFileExport {
    static final String FOLDER = "Downloads / Anything Torrent QA";
    private static final String APP_ID = "com.callcraftstudio.anything.torrentqa.fresh";
    private static final String RELATIVE = android.os.Environment.DIRECTORY_DOWNLOADS + "/Anything Torrent QA/";
    static final long MAX_BYTES = BrowserTorrentPrivateStagingSink.MAX_QA_SNAPSHOT_BYTES;
    private static final int CHUNK = 32 * 1024;
    private static final long REVIEW_MS = 30_000L, WORK_MS = 15_000L;
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final int ROOT_FLAGS = OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
            | OsConstants.O_NONBLOCK;
    private static final int WRITE_FLAGS = OsConstants.O_RDWR | OsConstants.O_CREAT
            | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW;

    private BrowserTorrentRuntimeOneFileExport() {}

    interface ReadExact { byte[] read(BrowserDownloadProtocol.Gate gate) throws IOException; }

    static final class Review {
        final long bytes;
        final List<String> originalPath;
        final String infoHash, name;
        private final ReadExact read;
        private final BooleanSupplier live;
        private final AtomicBoolean jobClaimed;
        private final long expires = SystemClock.elapsedRealtime() + REVIEW_MS;

        private Review(BrowserTorrentPrivateStagingSink.Receipt receipt,
                BrowserTorrentPrivateStagingSink.ReceiptFile file,
                ReadExact read, BooleanSupplier live, AtomicBoolean jobClaimed) {
            bytes = file.bytes;
            originalPath = file.originalPath;
            infoHash = receipt.infoHash;
            name = String.format(Locale.ROOT, "torrent-%s-%05d.bin", infoHash.substring(0, 12), file.index);
            this.read = read; this.live = live; this.jobClaimed = jobClaimed;
        }
    }

    static boolean available(Context context) {
        return context != null && Build.VERSION.SDK_INT >= 29 && BuildConfig.DEBUG
                && BuildConfig.TORRENT_FIXTURE_LAB && APP_ID.equals(BuildConfig.APPLICATION_ID)
                && APP_ID.equals(context.getPackageName());
    }

    static Review review(Context context, BrowserTorrentPrivateStagingSink.Receipt receipt,
            BrowserTorrentPrivateStagingSink.ReceiptFile file, ReadExact read,
            BooleanSupplier live, AtomicBoolean jobClaimed) throws IOException {
        if (!available(context) || receipt == null || file == null || read == null || live == null
                || jobClaimed == null || jobClaimed.get() || !receipt.files.contains(file)
                || !receipt.isLive() || !receipt.infoHash.matches("[0-9a-f]{40}")
                || file.index < 0 || file.bytes < 0 || file.bytes > MAX_BYTES) throw stopped();
        return new Review(receipt, file, read, live, jobClaimed);
    }

    enum Consent { SAVE_EXACT_ONE_VERIFIED_QA_FILE_TO_DOWNLOADS }

    static Permit approve(Context context, Review review, Consent consent) throws IOException {
        if (!available(context) || review == null || consent != Consent.SAVE_EXACT_ONE_VERIFIED_QA_FILE_TO_DOWNLOADS
                || SystemClock.elapsedRealtime() >= review.expires || !live(review)
                || !review.jobClaimed.compareAndSet(false, true)) throw stopped();
        return new Permit(review);
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean(), cancelled = new AtomicBoolean();
        private boolean publishing;

        private Permit(Review review) { this.review = review; }
        synchronized void cancel() { cancelled.set(true); }
        synchronized boolean beganPublication() { return publishing; }

        private void check(long until) throws IOException {
            if (cancelled.get() || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= until || !live(review) || cancelled.get()) throw stopped();
        }

        private synchronized void beginPublication(long until) throws IOException {
            // The gate includes Android calls; check outside this lock as well to keep opt-out quick.
            if (cancelled.get() || Thread.currentThread().isInterrupted()
                    || SystemClock.elapsedRealtime() >= until) throw stopped();
            publishing = true;
        }
    }

    static final class Result {
        final boolean confirmed;
        final String filename;
        final long bytes;
        private Result(boolean confirmed, String filename, long bytes) {
            this.confirmed = confirmed; this.filename = filename; this.bytes = bytes;
        }
    }

    static Result exportOnce(Context app, Permit permit) throws IOException {
        if (!available(app) || Looper.myLooper() == Looper.getMainLooper()
                || permit == null || !permit.used.compareAndSet(false, true)
                || !ACTIVE.compareAndSet(false, true)) throw stopped();
        Review review = permit.review;
        long until = Math.min(review.expires, SystemClock.elapsedRealtime() + WORK_MS);
        BrowserDownloadProtocol.Gate gate = () -> permit.check(until);
        byte[] snapshot = null;
        try {
            gate.check();
            snapshot = review.read.read(gate);
            if (snapshot == null || snapshot.length != review.bytes) throw stopped();
            try (Temporary temp = verifiedSnapshot(app, snapshot, gate)) {
                Arrays.fill(snapshot, (byte) 0);
                snapshot = null;
                gate.check();
                try (BrowserDownloadDestination target =
                        BrowserDownloadDestination.reserve(app, review.name, "application/octet-stream", RELATIVE)) {
                    target.prepareOwnedEmpty();
                    if (!review.name.equals(target.displayName()))
                        throw new IOException("The exact reviewed new Downloads name was unavailable.");
                    target.verifyCopy(temp.pinnedSource(), review.bytes, gate, MAX_BYTES);
                    gate.check();
                    permit.beginPublication(until);
                    boolean confirmed = target.publish();
                    return new Result(confirmed, confirmed ? target.displayName() : review.name, review.bytes);
                }
            }
        } catch (Exception failure) {
            if (permit.beganPublication()) return new Result(false, review.name, review.bytes);
            throw new IOException("Could not verify the one QA Downloads copy.");
        } finally {
            if (snapshot != null) Arrays.fill(snapshot, (byte) 0);
            ACTIVE.set(false);
        }
    }

    /**
     * The existing publisher requires a single-link regular source. Keep one app-private 0600
     * link only during the verified copy; the publisher opens the pinned inode, not the leaf.
     */
    private static Temporary verifiedSnapshot(Context app, byte[] bytes,
            BrowserDownloadProtocol.Gate gate) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw stopped();
        File cache = app.getCacheDir();
        if (cache == null) throw stopped();
        gate.check();
        String cachePath = cache.getAbsolutePath();
        StructStat expectedRoot = Os.lstat(cachePath);
        FileDescriptor root = Os.open(cachePath, ROOT_FLAGS | OsConstants.O_CLOEXEC, 0);
        ParcelFileDescriptor parent = null;
        boolean returned = false;
        try {
            parent = ParcelFileDescriptor.dup(root);
            StructStat actualRoot = Os.fstat(root);
            if (!OsConstants.S_ISDIR(expectedRoot.st_mode) || !OsConstants.S_ISDIR(actualRoot.st_mode)
                    || !same(expectedRoot, actualRoot)
                    || actualRoot.st_uid != Process.myUid() || (actualRoot.st_mode & 0006) != 0) throw stopped();
            String leaf = anchor(parent) + "/torrent-direct-export-" + UUID.randomUUID();
            FileDescriptor raw = Os.open(leaf, WRITE_FLAGS | OsConstants.O_CLOEXEC, 0600);
            StructStat identity = null;
            ParcelFileDescriptor pin = null;
            try {
                identity = Os.fstat(raw);
                if (!safe(identity, 1) || identity.st_size != 0 || !same(identity, Os.lstat(leaf)))
                    throw stopped();
                MessageDigest expected = MessageDigest.getInstance("SHA-256");
                byte[] hash = expected.digest(bytes);
                for (int offset = 0; offset < bytes.length;) {
                    gate.check();
                    int written = Os.write(raw, bytes, offset, Math.min(CHUNK, bytes.length - offset));
                    if (written <= 0) throw stopped();
                    offset += written;
                }
                gate.check();
                Os.fsync(raw);
                byte[] buffer = new byte[CHUNK];
                try {
                    MessageDigest observed = MessageDigest.getInstance("SHA-256");
                    for (int offset = 0; offset < bytes.length;) {
                        gate.check();
                        int count = Os.pread(raw, buffer, 0, Math.min(CHUNK, bytes.length - offset), offset);
                        if (count <= 0) throw stopped();
                        observed.update(buffer, 0, count);
                        offset += count;
                    }
                    StructStat actual = Os.fstat(raw);
                    if (!safe(actual, 1) || !same(identity, actual) || actual.st_size != bytes.length
                            || !MessageDigest.isEqual(hash, observed.digest())) throw stopped();
                    pin = ParcelFileDescriptor.dup(raw);
                    if (!same(actual, Os.stat(anchor(pin))) || !same(actual, Os.lstat(leaf))) throw stopped();
                    gate.check();
                    Temporary temp = new Temporary(parent, pin, leaf, identity);
                    returned = true;
                    return temp;
                } finally {
                    Arrays.fill(buffer, (byte) 0);
                    Arrays.fill(hash, (byte) 0);
                }
            } finally {
                if (!returned) {
                    if (identity != null) removeExact(leaf, identity);
                    BrowserPublicTls.shut(pin);
                }
                closeOs(raw);
            }
        } finally {
            if (!returned) BrowserPublicTls.shut(parent);
            closeOs(root);
        }
    }

    private static final class Temporary implements AutoCloseable {
        final ParcelFileDescriptor parent, pin;
        final String leaf;
        final StructStat identity;

        private Temporary(ParcelFileDescriptor parent, ParcelFileDescriptor pin, String leaf,
                StructStat identity) {
            this.parent = parent; this.pin = pin; this.leaf = leaf; this.identity = identity;
        }

        File pinnedSource() { return new File(anchor(pin)); }

        @Override public void close() {
            try { removeExact(leaf, identity); }
            finally {
                BrowserPublicTls.shut(pin);
                BrowserPublicTls.shut(parent);
            }
        }
    }

    private static boolean live(Review review) {
        try { return review.live.getAsBoolean(); }
        catch (RuntimeException changed) { return false; }
    }

    private static void removeExact(String leaf, StructStat identity) {
        try {
            StructStat current = Os.lstat(leaf);
            if (safe(current, 1) && same(identity, current)) Os.remove(leaf);
        } catch (ErrnoException | RuntimeException ignored) { /* No broad cleanup. */ }
    }

    private static boolean safe(StructStat file, int links) {
        return OsConstants.S_ISREG(file.st_mode) && file.st_nlink == links
                && file.st_uid == Process.myUid() && (file.st_mode & 0077) == 0;
    }

    private static boolean same(StructStat one, StructStat other) {
        return one.st_dev == other.st_dev && one.st_ino == other.st_ino;
    }

    private static String anchor(ParcelFileDescriptor fd) { return "/proc/self/fd/" + fd.getFd(); }
    private static void closeOs(FileDescriptor fd) {
        try { Os.close(fd); } catch (ErrnoException ignored) {}
    }
    private static InterruptedIOException stopped() {
        return new InterruptedIOException("The exact one-file QA approval was unavailable or revoked.");
    }
}
