package dev.fastsearch.android;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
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
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Explicit one-file export from an already verified in-memory QA receive; never opens a URI. */
final class BrowserTorrentQaOneFileExport {
    static final String FOLDER_LABEL = "Downloads / Anything Torrent QA";
    private static final String RELATIVE = Environment.DIRECTORY_DOWNLOADS + "/Anything Torrent QA/";
    private static final String MIME = "application/octet-stream";
    private static final long REVIEW_MS = 30_000L, WORK_MS = 15_000L;
    private static final int CHUNK = 32 * 1024;
    private static final long MAX_BYTES = BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES;
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private static final int ROOT_FLAGS = OsConstants.O_RDONLY | OsConstants.O_NONBLOCK
            | OsConstants.O_NOFOLLOW;
    private static final int CREATE_FLAGS = OsConstants.O_RDWR | OsConstants.O_CREAT
            | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW;

    private BrowserTorrentQaOneFileExport() {}

    static Review review(Context context, boolean privateMode, boolean labEnabled,
            BrowserTorrentPublicPeerReceiveQa.PeerReview source,
            BrowserTorrentPublicPeerReceiveQa.Received received, int selectedIndex) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (source == null || received == null || !source.selectedIndices.equals(received.fileIndices)
                || source.selectedFiles.size() != source.selectedIndices.size()
                || source.infoHash == null || !source.infoHash.matches("[0-9a-f]{40}")) {
            throw denied("Verified QA output is unavailable.");
        }
        int position = source.selectedIndices.indexOf(selectedIndex);
        if (position < 0 || selectedIndex < 0 || selectedIndex >= 32)
            throw denied("Select one verified output file.");
        BrowserTorrentIntake.FileEntry entry = source.selectedFiles.get(position);
        if (entry.length < 0 || entry.length > MAX_BYTES || entry.path.isEmpty())
            throw denied("The reviewed file is outside QA export bounds.");
        return new Review(received, selectedIndex, entry);
    }

    enum Consent { PUBLISH_ONE_NEW_VERIFIED_BIN_IN_QA_DOWNLOADS }

    static Permit approve(Context context, boolean privateMode, boolean labEnabled,
            Review review, Consent consent) throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (review == null || review.until <= elapsed()
                || consent != Consent.PUBLISH_ONE_NEW_VERIFIED_BIN_IN_QA_DOWNLOADS
                || !review.approved.compareAndSet(false, true)) {
            throw denied("Explicit one-file export approval is required.");
        }
        return new Permit(review);
    }

    /** Worker only. Never retries an uncertain MediaStore publish. */
    static Receipt exportOnce(Context context, boolean privateMode, boolean labEnabled, Permit permit)
            throws IOException {
        requireLab(context, privateMode, labEnabled);
        if (Looper.myLooper() == Looper.getMainLooper()) throw denied("Use a QA worker thread.");
        if (permit == null || !permit.used.compareAndSet(false, true))
            throw denied("Export approval was unavailable or already used.");
        if (!ACTIVE.compareAndSet(false, true)) throw denied("A QA export is already active.");
        Review review = permit.review;
        long until = Math.min(review.until, elapsed() + WORK_MS);
        BrowserDownloadProtocol.Gate gate = () -> permit.check(until);
        byte[] copy = null;
        try {
            gate.check();
            copy = review.source.copySelectedFile(review.fileIndex);
            if (copy.length != review.size || copy.length > MAX_BYTES)
                throw denied("Verified source no longer matches its reviewed length.");
            try (Temporary source = Temporary.open(context)) {
                source.writeAndVerify(copy, gate);
                gate.check();
                try (BrowserDownloadDestination output =
                        BrowserDownloadDestination.reserve(context, review.filename, MIME, RELATIVE)) {
                    // The production publisher can remove only a pinned, proven empty owned row.
                    output.prepareOwnedEmpty();
                    if (!review.filename.equals(output.displayName()))
                        throw denied("Downloads did not reserve the reviewed new filename.");
                    output.verifyCopy(source.asPinnedFile(), review.size, gate, MAX_BYTES);
                    permit.beginPublish(until);
                    if (!output.publish()) return new Receipt(false, review.filename, review.size);
                    // MediaStore may add a collision suffix instead of overwriting.
                    return new Receipt(true, output.displayName(), review.size);
                }
            }
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (Exception failure) {
            if (permit.startedPublication())
                return new Receipt(false, review.filename, review.size);
            // Never expose raw provider messages, temporary paths or content URIs.
            throw denied("Android could not verify and publish the one QA file.");
        } finally {
            if (copy != null) Arrays.fill(copy, (byte) 0);
            ACTIVE.set(false);
        }
    }

    static final class Review {
        final List<String> originalPath;
        final long size;
        final String filename;
        private final BrowserTorrentPublicPeerReceiveQa.Received source;
        private final int fileIndex;
        private final long until = elapsed() + REVIEW_MS;
        private final AtomicBoolean approved = new AtomicBoolean();

        private Review(BrowserTorrentPublicPeerReceiveQa.Received received, int index,
                BrowserTorrentIntake.FileEntry file) {
            source = received;
            fileIndex = index;
            originalPath = Collections.unmodifiableList(new ArrayList<>(file.path));
            size = file.length;
            filename = String.format(Locale.ROOT, "anything-torrent-qa-file-%03d-%s.bin", index, token());
        }
    }

    static final class Permit {
        private final Review review;
        private final AtomicBoolean used = new AtomicBoolean();
        private boolean cancelled, publishStarted;

        private Permit(Review review) { this.review = review; }

        synchronized void cancel() { if (!publishStarted) cancelled = true; }
        private synchronized void check(long deadline) throws InterruptedIOException {
            if (cancelled || Thread.currentThread().isInterrupted() || elapsed() >= deadline)
                throw new InterruptedIOException("QA export cancelled.");
        }
        private synchronized void beginPublish(long deadline) throws InterruptedIOException {
            check(deadline);
            publishStarted = true;
        }
        private synchronized boolean startedPublication() { return publishStarted; }
    }

    static final class Receipt {
        final boolean confirmed;
        final String filename;
        final long size;

        private Receipt(boolean confirmed, String filename, long size) {
            this.confirmed = confirmed;
            this.filename = filename;
            this.size = size;
        }
    }

    /**
     * A transient, uniquely named private 0600 inode. Use a self-fd kernel anchor both for directory
     * operations and the readback publisher's File API; if unavailable, stop without fallback.
     */
    private static final class Temporary implements AutoCloseable {
        final ParcelFileDescriptor parent, file;
        final StructStat identity;
        final String path;

        private Temporary(ParcelFileDescriptor parent, ParcelFileDescriptor file,
                StructStat identity, String path) {
            this.parent = parent;
            this.file = file;
            this.identity = identity;
            this.path = path;
        }

        static Temporary open(Context context) throws IOException, ErrnoException {
            if (Build.VERSION.SDK_INT < 29) throw denied("QA Downloads requires Android 10 or newer.");
            File cache = context.getCacheDir();
            if (cache == null) throw denied("No private Android cache.");
            String rootPath = cache.getAbsolutePath();
            StructStat before = Os.lstat(rootPath);
            if (!OsConstants.S_ISDIR(before.st_mode)) throw denied("Invalid private cache root.");
            FileDescriptor root = Os.open(rootPath, ROOT_FLAGS | OsConstants.O_CLOEXEC, 0);
            ParcelFileDescriptor parent = null;
            boolean handedOff = false;
            try {
                StructStat current = Os.fstat(root);
                if (!OsConstants.S_ISDIR(current.st_mode) || !sameInode(before, current)
                        || current.st_uid != Process.myUid() || (current.st_mode & 0006) != 0) {
                    throw denied("The app cache directory was not proven private.");
                }
                parent = ParcelFileDescriptor.dup(root);
                String path = anchor(parent) + "/torrentqa-export-" + token() + ".pending";
                FileDescriptor raw = Os.open(path, CREATE_FLAGS | OsConstants.O_CLOEXEC, 0600);
                StructStat identity = null;
                try {
                    identity = Os.fstat(raw);
                    if (!safeFile(identity) || identity.st_size != 0
                            || !sameInode(identity, Os.lstat(path)))
                        throw denied("Private QA export stage was not a fresh regular file.");
                    Temporary temp = new Temporary(parent, ParcelFileDescriptor.dup(raw), identity, path);
                    handedOff = true;
                    return temp;
                } finally {
                    closeOs(raw);
                    if (!handedOff) removeExact(path, identity);
                }
            } finally {
                closeOs(root);
                if (!handedOff) BrowserPublicTls.shut(parent);
            }
        }

        void writeAndVerify(byte[] bytes, BrowserDownloadProtocol.Gate gate) throws IOException, ErrnoException {
            FileDescriptor target = file.getFileDescriptor();
            MessageDigest expected = sha256();
            expected.update(bytes);
            int offset = 0;
            while (offset < bytes.length) {
                gate.check();
                int count = Os.write(target, bytes, offset, Math.min(CHUNK, bytes.length - offset));
                if (count <= 0) throw denied("Short write to private QA export stage.");
                offset += count;
            }
            Os.fsync(target);
            StructStat stamp = Os.fstat(target);
            if (!safeFile(stamp) || !sameInode(identity, stamp) || stamp.st_size != bytes.length)
                throw denied("Private staged source did not match the reviewed file.");
            byte[] buffer = new byte[CHUNK];
            MessageDigest actual = sha256();
            try {
                for (int checked = 0; checked < bytes.length;) {
                    gate.check();
                    int count = Os.pread(target, buffer, 0, Math.min(CHUNK, bytes.length - checked), checked);
                    if (count <= 0) throw denied("Short readback from private QA export stage.");
                    actual.update(buffer, 0, count);
                    checked += count;
                }
                if (!MessageDigest.isEqual(expected.digest(), actual.digest())
                        || !sameInode(stamp, Os.stat(asPinnedFile().getPath())))
                    throw denied("Private staged readback did not match.");
            } finally {
                Arrays.fill(buffer, (byte) 0);
            }
        }

        File asPinnedFile() { return new File(anchor(file)); }

        @Override public void close() {
            removeExact(path, identity);
            BrowserPublicTls.shut(file);
            BrowserPublicTls.shut(parent);
        }
    }

    private static void removeExact(String path, StructStat identity) {
        if (identity == null) return;
        try {
            StructStat current = Os.lstat(path);
            if (safeFile(current) && sameInode(identity, current)) Os.remove(path);
        } catch (ErrnoException | RuntimeException ignored) { /* No broad cleanup. */ }
    }

    private static void closeOs(FileDescriptor descriptor) {
        try { Os.close(descriptor); } catch (ErrnoException ignored) {}
    }

    private static String anchor(ParcelFileDescriptor fd) { return "/proc/self/fd/" + fd.getFd(); }

    private static boolean sameInode(StructStat a, StructStat b) {
        return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
    }

    private static boolean safeFile(StructStat stat) {
        return OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1
                && stat.st_uid == Process.myUid() && (stat.st_mode & 0077) == 0;
    }

    private static MessageDigest sha256() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw denied("SHA-256 unavailable."); }
    }

    private static String token() {
        byte[] random = new byte[9];
        new SecureRandom().nextBytes(random);
        StringBuilder out = new StringBuilder(18);
        for (byte b : random) {
            out.append(Character.forDigit((b >>> 4) & 15, 16));
            out.append(Character.forDigit(b & 15, 16));
        }
        return out.toString();
    }

    private static void requireLab(Context context, boolean privateMode, boolean labEnabled) throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (!BuildConfig.DEBUG || !qa.equals(BuildConfig.APPLICATION_ID) || context == null
                || !qa.equals(context.getPackageName()) || Build.VERSION.SDK_INT < 29
                || privateMode || !labEnabled) throw denied("The private debug QA app must be enabled.");
    }

    private static long elapsed() { return SystemClock.elapsedRealtime(); }
    private static IOException denied(String message) { return new IOException(message); }
}
