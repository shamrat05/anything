package dev.fastsearch.android;

import android.content.Context;
import android.os.Build;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Private cache receipt for an explicitly approved, already-verified QA receive. */
final class BrowserTorrentQaPrivateStage {
    static final String NAMESPACE = "torrentqa-receipts";
    private static final long TOTAL_CACHE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_RECEIPTS = 6, MAX_FILES = 32, MAX_MAP_BYTES = 32 * 1024;
    private static final int BLOCK_BYTES = 32 * 1024;
    private static final String MAP_FILE = "paths.json";
    private static final AtomicBoolean STAGING = new AtomicBoolean();
    private static final int DIR_OPEN =
            OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW;
    private static final int FILE_CREATE = OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL
            | OsConstants.O_NOFOLLOW;

    private BrowserTorrentQaPrivateStage() {}

    static final class Cancel {
        private boolean cancelled, committed;
        synchronized void request() { if (!committed) cancelled = true; }

        synchronized void check() throws IOException {
            if (cancelled || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Private QA staging cancelled.");
        }

        synchronized void commit() throws IOException {
            check();
            committed = true;
        }
    }

    static final class Entry {
        final int fileIndex;
        final List<String> originalPath;
        final String storedName;
        final long size;

        Entry(int index, List<String> path, long size) {
            fileIndex = index;
            originalPath = Collections.unmodifiableList(new ArrayList<>(path));
            storedName = String.format(Locale.ROOT, "file-%03d.bin", index);
            this.size = size;
        }
    }

    static final class Receipt {
        final String cacheFolder;
        final List<Entry> entries;
        final long bytes;

        Receipt(String directory, List<Entry> entries, long bytes) {
            cacheFolder = NAMESPACE + "/" + directory;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.bytes = bytes;
        }
    }

    /** The UI calls this only from the separate explicit stage button after receiving succeeds. */
    static Receipt stage(Context context, boolean privateMode, boolean optIn,
            BrowserTorrentPublicPeerReceiveQa.PeerReview review,
            BrowserTorrentPublicPeerReceiveQa.Received verified,
            boolean explicitlyApproved, Cancel cancel) throws IOException {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        if (!BuildConfig.DEBUG || !qa.equals(BuildConfig.APPLICATION_ID)
                || context == null || !qa.equals(context.getPackageName())
                || Build.VERSION.SDK_INT < 29 || privateMode || !optIn || !explicitlyApproved
                || cancel == null || Looper.myLooper() == Looper.getMainLooper()) {
            throw denied("Private output staging is disabled.");
        }
        if (review == null || verified == null || !review.selectedIndices.equals(verified.fileIndices)
                || review.selectedIndices.isEmpty() || review.selectedIndices.size() > MAX_FILES
                || review.selectedFiles.size() != review.selectedIndices.size()
                || review.selectedBytes < 1 || review.selectedBytes > BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES)
            throw denied("Reviewed file selection does not match verified output.");

        List<Entry> entries = new ArrayList<>();
        long bytes = 0;
        int prior = -1;
        for (int i = 0; i < review.selectedIndices.size(); i++) {
            int index = review.selectedIndices.get(i);
            BrowserTorrentIntake.FileEntry file = review.selectedFiles.get(i);
            if (index <= prior || index >= MAX_FILES || file.length < 0
                    || file.length > review.selectedBytes - bytes || file.path.isEmpty())
                throw denied("Invalid verified file map.");
            prior = index;
            bytes += file.length;
            entries.add(new Entry(index, file.path, file.length));
        }
        if (bytes != review.selectedBytes) throw denied("Verified byte total does not match review.");

        byte[] mapping = mapping(review.infoHash, entries);
        if (!STAGING.compareAndSet(false, true)) throw denied("A QA stage is already in progress.");
        try {
            cancel.check();
            File cache = context.getCacheDir();
            if (cache == null) throw denied("Android private cache is unavailable.");
            // A trusted, app-selected root, not a path from the torrent or a provider.
            try (Directory root = Directory.openRoot(cache.getAbsolutePath())) {
                String namespace = root.child(NAMESPACE);
                createNamespace(namespace);
                try (Directory container = Directory.open(namespace)) {
                    validateQuota(container, bytes + mapping.length, cancel);
                    return writeReceipt(container, verified, entries, mapping, bytes, cancel);
                }
            }
        } catch (ErrnoException | SecurityException unavailable) {
            // Fail closed if descriptor-relative /proc/self/fd paths are unavailable on the device.
            throw denied("The Android private QA cache could not be used safely.");
        } finally {
            STAGING.set(false);
        }
    }

    private static Receipt writeReceipt(Directory root,
            BrowserTorrentPublicPeerReceiveQa.Received verified, List<Entry> entries,
            byte[] mapping, long bytes, Cancel cancel) throws IOException, ErrnoException {
        cancel.check();
        String name = freshName();
        String path = root.child(name);
        Os.mkdir(path, 0700); // Refuse collision; no reuse or replacement.
        StructStat made = Os.lstat(path);
        Map<String, StructStat> created = new LinkedHashMap<>();
        boolean committed = false;
        try (Directory output = Directory.open(path)) {
            if (!sameDirectory(made, output.info)) throw denied("Fresh QA directory identity changed.");
            try {
                for (Entry entry : entries) {
                    cancel.check();
                    byte[] copy = verified.copySelectedFile(entry.fileIndex);
                    try {
                        if (copy.length != entry.size) throw denied("Verified file size changed.");
                        writeNew(output, entry.storedName, copy, created, cancel);
                    } finally {
                        Arrays.fill(copy, (byte) 0);
                    }
                }
                writeNew(output, MAP_FILE, mapping, created, cancel);
                if (!sameDirectory(made, Os.lstat(path))) throw denied("QA directory was not stable.");
                Os.fsync(output.fd.getFileDescriptor());
                Os.fsync(root.fd.getFileDescriptor());
                Receipt receipt = new Receipt(name, entries, bytes);
                cancel.commit();
                committed = true;
                return receipt;
            } finally {
                if (!committed) removeOnlyCreated(output, created);
            }
        } finally {
            if (!committed) removeExactEmptyDirectory(path, made);
        }
    }

    private static void writeNew(Directory parent, String name, byte[] bytes,
            Map<String, StructStat> created, Cancel cancel) throws IOException, ErrnoException {
        cancel.check();
        if (Build.VERSION.SDK_INT < 29) throw denied("Private QA staging requires Android 10 or newer.");
        FileDescriptor fd = Os.open(parent.child(name), FILE_CREATE | OsConstants.O_CLOEXEC, 0600);
        try {
            StructStat stat = Os.fstat(fd);
            created.put(name, stat);
            if (!safeFile(stat) || stat.st_size != 0) throw denied("QA output is not a fresh regular file.");
            int offset = 0;
            while (offset < bytes.length) {
                cancel.check();
                int n = Os.write(fd, bytes, offset, Math.min(BLOCK_BYTES, bytes.length - offset));
                if (n <= 0) throw denied("Short QA file write.");
                offset += n;
            }
            cancel.check();
            Os.fsync(fd);
            if (Os.fstat(fd).st_size != bytes.length) throw denied("QA file size did not verify.");
        } finally {
            Os.close(fd);
        }
    }

    private static void validateQuota(Directory root, long requested, Cancel cancel)
            throws IOException, ErrnoException {
        String[] folders = new File(root.anchor).list();
        if (folders == null || folders.length >= MAX_RECEIPTS)
            throw denied("The private QA cache has reached its receipt limit.");
        long total = requested;
        for (String folder : folders) {
            cancel.check();
            if (!folder.matches("qa-[0-9a-f]{24}"))
                throw denied("Unexpected entry in the private QA cache.");
            try (Directory receipt = Directory.open(root.child(folder))) {
                String[] names = new File(receipt.anchor).list();
                if (names == null || names.length > MAX_FILES + 1)
                    throw denied("Unexpected entries in the private QA receipt.");
                for (String name : names) {
                    cancel.check();
                    boolean manifest = MAP_FILE.equals(name);
                    if (!manifest && !name.matches("file-[0-9]{3}\\.bin"))
                        throw denied("Unexpected QA file name.");
                    StructStat stat = Os.lstat(receipt.child(name));
                    long itemMax = manifest ? MAX_MAP_BYTES : BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES;
                    if (!safeFile(stat) || stat.st_size < 0 || stat.st_size > itemMax
                            || stat.st_size > TOTAL_CACHE_BYTES - total)
                        throw denied("The private QA cache has reached its byte limit.");
                    total += stat.st_size;
                }
            }
        }
    }

    private static boolean safeFile(StructStat stat) {
        return OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid()
                && stat.st_nlink == 1 && (stat.st_mode & 0077) == 0;
    }

    private static boolean sameDirectory(StructStat a, StructStat b) {
        return OsConstants.S_ISDIR(a.st_mode) && OsConstants.S_ISDIR(b.st_mode)
                && a.st_dev == b.st_dev && a.st_ino == b.st_ino;
    }

    private static void createNamespace(String path) throws ErrnoException {
        try { Os.mkdir(path, 0700); }
        catch (ErrnoException exists) { if (exists.errno != OsConstants.EEXIST) throw exists; }
    }

    private static void removeOnlyCreated(Directory folder, Map<String, StructStat> files) {
        for (Map.Entry<String, StructStat> entry : files.entrySet()) {
            try {
                String path = folder.child(entry.getKey());
                StructStat now = Os.lstat(path), created = entry.getValue();
                if (safeFile(now) && now.st_dev == created.st_dev && now.st_ino == created.st_ino)
                    Os.remove(path);
            } catch (ErrnoException | RuntimeException ignored) { /* Do not broaden cleanup. */ }
        }
    }

    private static void removeExactEmptyDirectory(String path, StructStat made) {
        try {
            if (sameDirectory(made, Os.lstat(path))) Os.remove(path);
        } catch (ErrnoException | RuntimeException ignored) {
            // Never recurse, enumerate for cleanup, or touch older receipts.
        }
    }

    private static String freshName() {
        byte[] token = new byte[12];
        new SecureRandom().nextBytes(token);
        StringBuilder name = new StringBuilder("qa-");
        for (byte b : token) {
            name.append(Character.forDigit((b >>> 4) & 15, 16));
            name.append(Character.forDigit(b & 15, 16));
        }
        return name.toString();
    }

    private static byte[] mapping(String hash, List<Entry> entries) throws IOException {
        try {
            JSONObject body = new JSONObject();
            body.put("version", 1);
            body.put("v1InfoHash", hash);
            JSONArray files = new JSONArray();
            for (Entry entry : entries) {
                JSONObject row = new JSONObject();
                row.put("selectedIndex", entry.fileIndex);
                row.put("cachedName", entry.storedName);
                row.put("bytes", entry.size);
                JSONArray path = new JSONArray();
                for (String part : entry.originalPath) path.put(part);
                row.put("originalPath", path);
                files.put(row);
            }
            body.put("files", files);
            byte[] out = body.toString().getBytes(StandardCharsets.UTF_8);
            if (out.length > MAX_MAP_BYTES) throw denied("QA path map exceeds its size limit.");
            return out;
        } catch (JSONException invalid) {
            throw denied("QA path map could not be encoded.");
        }
    }

    /** A fixed kernel self-fd anchor; all untrusted path components are prohibited. */
    private static final class Directory implements AutoCloseable {
        final ParcelFileDescriptor fd;
        final StructStat info;
        final String anchor;

        private Directory(ParcelFileDescriptor fd, StructStat info) {
            this.fd = fd;
            this.info = info;
            anchor = "/proc/self/fd/" + fd.getFd();
        }

        static Directory openRoot(String path) throws IOException, ErrnoException {
            return open(path, true);
        }

        static Directory open(String path) throws IOException, ErrnoException {
            return open(path, false);
        }

        private static Directory open(String path, boolean androidCacheRoot)
                throws IOException, ErrnoException {
            StructStat before = Os.lstat(path);
            if (!OsConstants.S_ISDIR(before.st_mode))
                throw denied("QA staging root is not a directory.");
            if (Build.VERSION.SDK_INT < 29) throw denied("Private QA staging requires Android 10 or newer.");
            FileDescriptor raw = Os.open(path, DIR_OPEN | OsConstants.O_CLOEXEC, 0);
            try {
                StructStat stat = Os.fstat(raw);
                if (!sameDirectory(before, stat) || stat.st_uid != Process.myUid()
                        || (stat.st_mode & (androidCacheRoot ? 0006 : 0077)) != 0)
                    throw denied("QA staging requires the same private directory.");
                return new Directory(ParcelFileDescriptor.dup(raw), stat);
            } finally {
                Os.close(raw);
            }
        }

        String child(String leaf) {
            if (leaf == null || leaf.length() > 64 || !leaf.matches("[A-Za-z0-9-][A-Za-z0-9.-]*"))
                throw new IllegalArgumentException("Invalid private cache leaf.");
            return anchor + "/" + leaf;
        }

        @Override public void close() {
            try { fd.close(); } catch (IOException ignored) {}
        }
    }

    private static IOException denied(String message) { return new IOException(message); }
}
