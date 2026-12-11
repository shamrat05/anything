package dev.fastsearch.android;

import android.content.Context;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * App-private implementation of the coordinator's verified receive sink. No network, public
 * directory, MediaStore, URI, resume, backup, or automatic deletion of old jobs. An exact live
 * receipt can authorize an internal, bounded, digest-verified snapshot of one selected file.
 * Storage safety assumes the Android app UID and its app-owned cache root are trusted.
 */
final class BrowserTorrentPrivateStagingSink implements BrowserTorrentTransferCoordinator.VerifiedSink {
    static final long MAX_QA_SNAPSHOT_BYTES = 8L * 1024 * 1024;
    private static final String NAMESPACE = "torrent-private-stage-v1";
    private static final String LOCK_FILE = "quota.lock";
    private static final String MAP_FILE = "paths.json", SEALED_FILE = "sealed";
    private static final byte[] SEAL_BYTES = "anything-torrent-private-v1\n".getBytes(StandardCharsets.US_ASCII);
    private static final int FILE_LIMIT = 128, JOB_LIMIT = 8, MAP_LIMIT = 192 * 1024;
    private static final long JOB_BYTE_LIMIT = 1024L * 1024 * 1024, CACHE_BYTE_LIMIT = 2 * JOB_BYTE_LIMIT;
    private static final Set<PosixFilePermission> DIR_PERMS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_PERMS = PosixFilePermissions.fromString("rw-------");
    private static final FileAttribute<Set<PosixFilePermission>> DIR_ATTR =
            PosixFilePermissions.asFileAttribute(DIR_PERMS);
    private static final FileAttribute<Set<PosixFilePermission>> FILE_ATTR =
            PosixFilePermissions.asFileAttribute(FILE_PERMS);

    private final Path cache;
    private final AtomicReference<PrivateStage> current = new AtomicReference<>();

    private BrowserTorrentPrivateStagingSink(Path cache) {
        this.cache = cache;
    }

    /** Bind only to framework-managed internal cache, never a user-selected or external folder. */
    static BrowserTorrentPrivateStagingSink forApp(Context context) throws IOException {
        File root = context == null ? null : context.getCacheDir();
        if (root == null) throw denied("The Android app-private cache is unavailable.");
        return new BrowserTorrentPrivateStagingSink(root.toPath().toAbsolutePath().normalize());
    }

    @Override public BrowserTorrentTransferCoordinator.Stage openPrivate(
            BrowserTorrentTransferCoordinator.Selection selection,
            BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
        if (selection == null || gate == null || selection.files.isEmpty() || selection.files.size() > FILE_LIMIT
                || selection.selectedBytes <= 0 || selection.selectedBytes > JOB_BYTE_LIMIT) {
            throw denied("Selected private receive exceeds storage limits.");
        }
        gate.check();
        List<LocalFile> files = plan(selection);
        byte[] map = encodeMap(selection.infoHash, files);
        Directory parent = null, job = null;
        Lease lease = null;
        boolean handedOff = false;
        try {
            PosixFileAttributes root = attrs(cache);
            if (!root.isDirectory() || root.fileKey() == null
                    || root.permissions().contains(PosixFilePermission.OTHERS_WRITE)
                    || root.permissions().contains(PosixFilePermission.OTHERS_READ))
                throw denied("The app cache root was not verified as private.");
            Path namespace = child(cache, NAMESPACE);
            try { Files.createDirectory(namespace, DIR_ATTR); }
            catch (FileAlreadyExistsException existing) { /* Prove ownership below. */ }
            parent = Directory.open(namespace, root.owner());
            lease = Lease.acquire(parent);
            gate.check();
            checkQuota(parent, selection.selectedBytes + map.length + SEAL_BYTES.length, gate);
            Path jobPath = child(parent.path, "job-" + token());
            Files.createDirectory(jobPath, DIR_ATTR);
            job = Directory.open(jobPath, parent.owner);
            parent.check();
            gate.check();
            PrivateStage stage = new PrivateStage(this, parent, job, lease, selection, files, map, gate);
            if (!current.compareAndSet(null, stage))
                throw denied("A private verification stage is already attached.");
            handedOff = true;
            return stage;
        } catch (UnsupportedOperationException | SecurityException unavailable) {
            throw denied("The device does not expose the required private file operations.");
        } finally {
            if (!handedOff) {
                if (job != null) deleteExactDirectory(job);
                if (lease != null) lease.close();
            }
        }
    }

    /** Paths and data are not returned by a summary receipt. */
    Receipt sealedReceipt() {
        PrivateStage stage = current.get();
        if (stage == null || !stage.sealed || !stage.live()) return null;
        return new Receipt(stage);
    }

    /** Package-internal only; never returns a raw staged path or a handle. Caller owns/wipes bytes. */
    byte[] copySealedFile(Receipt expected, int index, long size, BrowserDownloadProtocol.Gate gate)
            throws IOException {
        if (expected == null || expected.stage.owner != this || current.get() != expected.stage
                || size < 0 || size > MAX_QA_SNAPSHOT_BYTES || gate == null)
            throw denied("No owned sealed QA file is available.");
        return expected.stage.copySealedFile(index, size, gate);
    }

    static final class Receipt {
        final String transactionId;
        final String infoHash;
        final long selectedBytes;
        final List<ReceiptFile> files;
        private final PrivateStage stage;

        private Receipt(PrivateStage stage) {
            this.stage = stage;
            transactionId = stage.job.path.getFileName().toString();
            infoHash = stage.selection.infoHash;
            selectedBytes = stage.selection.selectedBytes;
            List<ReceiptFile> summary = new ArrayList<>();
            for (LocalFile file : stage.files.values()) summary.add(new ReceiptFile(file));
            files = Collections.unmodifiableList(summary);
        }

        /** The v1 hash and path display metadata above do not confer access. */
        boolean isLive() { return stage.sealed && stage.live(); }
    }

    static final class ReceiptFile {
        final int index;
        final long bytes;
        final List<String> originalPath;
        final String indexedName;

        private ReceiptFile(LocalFile file) {
            index = file.index;
            bytes = file.length;
            originalPath = file.originalPath;
            indexedName = file.name;
        }
    }

    private static final class PrivateStage implements BrowserTorrentTransferCoordinator.Stage {
        final BrowserTorrentPrivateStagingSink owner;
        final Directory namespace, job;
        final Lease lease;
        final BrowserTorrentTransferCoordinator.Selection selection;
        final BrowserTorrentTransferCoordinator.Gate initialGate;
        final Map<Integer, LocalFile> files = new LinkedHashMap<>();
        final List<OwnedFile> created = new ArrayList<>();
        final byte[] map;
        final ReentrantLock serial = new ReentrantLock();
        final AtomicBoolean revoked = new AtomicBoolean(), cleaned = new AtomicBoolean();
        final AtomicReference<FileChannel> activeIo = new AtomicReference<>();
        volatile boolean sealed;
        long written;

        PrivateStage(BrowserTorrentPrivateStagingSink owner, Directory namespace, Directory job,
                Lease lease, BrowserTorrentTransferCoordinator.Selection selection,
                List<LocalFile> files, byte[] map, BrowserTorrentTransferCoordinator.Gate gate) {
            this.owner = owner;
            this.namespace = namespace;
            this.job = job;
            this.lease = lease;
            this.selection = selection;
            this.map = map;
            initialGate = gate;
            for (LocalFile file : files) this.files.put(file.index, file);
        }

        @Override public void writeVerified(BrowserTorrentTransferCoordinator.VerifiedSpan span,
                BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            if (span == null) throw denied("Missing verified span.");
            enter();
            byte[] bytes = null;
            try {
                check(gate);
                LocalFile file = files.get(span.fileIndex);
                if (file == null || span.fileOffset != file.covered || file.covered >= file.length)
                    throw denied("An unselected, duplicated or unordered span was rejected.");
                bytes = span.copyBytes();
                if (bytes.length < 1 || bytes.length > file.length - file.covered
                        || bytes.length > selection.selectedBytes - written)
                    throw denied("Verified bytes would exceed the selected file bounds.");
                if (file.owned == null) file.owned = createFile(file.name, gate);
                write(file.owned, file.covered, bytes, gate);
                file.digest.update(bytes);
                file.covered += bytes.length;
                written += bytes.length;
            } finally {
                if (bytes != null) Arrays.fill(bytes, (byte) 0);
                leave();
            }
        }

        @Override public void sealPrivate(BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            enter();
            try {
                check(gate);
                if (written != selection.selectedBytes)
                    throw denied("Private stage coverage is incomplete.");
                for (LocalFile file : files.values()) {
                    check(gate);
                    if (file.covered != file.length)
                        throw denied("A selected private file was not fully verified.");
                    if (file.owned == null) file.owned = createFile(file.name, gate);
                    byte[] expected = file.digest.digest();
                    force(file.owned, file.length, expected, gate);
                    file.sealedSha256 = expected;
                }
                OwnedFile manifest = createFile(MAP_FILE, gate);
                write(manifest, 0, map, gate);
                force(manifest, map.length, digest().digest(map), gate);
                OwnedFile seal = createFile(SEALED_FILE, gate);
                write(seal, 0, SEAL_BYTES, gate);
                force(seal, SEAL_BYTES.length, digest().digest(SEAL_BYTES), gate);
                // Do not claim a private seal if this filesystem cannot force its directory data.
                forceDirectory(job, gate);
                forceDirectory(namespace, gate);
                check(gate);
                sealed = true;
                if (revoked.get()) throw stopped();
            } finally {
                leave();
            }
        }

        private void enter() throws IOException {
            if (!serial.tryLock()) throw denied("A private receive write is already in progress.");
            if (revoked.get() || sealed) {
                leave();
                throw stopped();
            }
        }

        private byte[] copySealedFile(int index, long size, BrowserDownloadProtocol.Gate gate)
                throws IOException {
            if (!serial.tryLock()) throw denied("The sealed private stage is busy.");
            byte[] snapshot = null;
            boolean verified = false;
            try {
                checkSealedRead(gate);
                LocalFile one = files.get(index);
                if (one == null || one.length != size || one.covered != size
                        || one.owned == null || one.sealedSha256 == null)
                    throw denied("The exact selected sealed file is unavailable.");
                one.owned.check(job);
                snapshot = new byte[Math.toIntExact(size)];
                try (FileChannel handle = FileChannel.open(one.owned.path,
                        StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    attach(handle);
                    try {
                        one.owned.check(job);
                        if (handle.size() != size) throw denied("The sealed file size changed.");
                        MessageDigest readback = digest();
                        for (int offset = 0; offset < snapshot.length;) {
                            checkSealedRead(gate);
                            ByteBuffer chunk = ByteBuffer.wrap(snapshot, offset,
                                    Math.min(64 * 1024, snapshot.length - offset));
                            int n = handle.read(chunk, offset);
                            if (n <= 0) throw denied("The sealed file ended during verification.");
                            readback.update(snapshot, offset, n);
                            offset += n;
                        }
                        if (handle.size() != size
                                || !MessageDigest.isEqual(one.sealedSha256, readback.digest()))
                            throw denied("The sealed file bytes changed.");
                        one.owned.check(job);
                        checkSealedRead(gate);
                    } finally { activeIo.compareAndSet(handle, null); }
                }
                checkSealedRead(gate);
                verified = true;
                return snapshot;
            } finally {
                if (!verified && snapshot != null) Arrays.fill(snapshot, (byte) 0);
                leave();
            }
        }

        private void checkSealedRead(BrowserDownloadProtocol.Gate gate) throws IOException {
            gate.check();
            if (!sealed || owner.current.get() != this) throw stopped();
            check(initialGate);
            if (!sealed || revoked.get()) throw stopped();
        }

        private void leave() {
            try {
                if (revoked.get()) cleanupLocked();
            } finally {
                serial.unlock();
            }
            // Cover cancellation that collided with the final unlock.
            if (revoked.get()) tryCleanup();
        }

        @Override public void discard() {
            revoked.set(true);
            sealed = false;
            closeQuietly(activeIo.getAndSet(null));
            tryCleanup();
        }

        private void tryCleanup() {
            if (serial.tryLock()) {
                try { cleanupLocked(); }
                finally { serial.unlock(); }
            }
        }

        private void cleanupLocked() {
            if (!cleaned.compareAndSet(false, true)) return;
            sealed = false;
            try {
                for (OwnedFile original : created) deleteExactFile(job, original);
                deleteExactDirectory(job);
            } finally {
                Arrays.fill(map, (byte) 0);
                try { lease.close(); }
                finally { owner.current.compareAndSet(this, null); }
            }
        }

        boolean live() {
            if (revoked.get() || owner.current.get() != this) return false;
            try {
                initialGate.check();
                job.check();
                return !revoked.get() && owner.current.get() == this;
            } catch (IOException | RuntimeException invalidated) {
                discard();
                return false;
            }
        }

        private void check(BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            if (revoked.get() || Thread.currentThread().isInterrupted()) throw stopped();
            gate.check();
            namespace.check();
            job.check();
            if (revoked.get()) throw stopped();
        }

        private OwnedFile createFile(String name, BrowserTorrentTransferCoordinator.Gate gate)
                throws IOException {
            check(gate);
            Path path = child(job.path, name);
            // No input is used as a filesystem path. Existing names are never reused/replaced.
            Files.createFile(path, FILE_ATTR);
            OwnedFile file = OwnedFile.inspect(job, name);
            created.add(file);
            check(gate);
            return file;
        }

        private void write(OwnedFile file, long offset, byte[] bytes,
                BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            check(gate);
            file.check(job);
            try (FileChannel handle = FileChannel.open(file.path,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                attach(handle);
                try {
                    file.check(job);
                    if (handle.size() != offset) throw denied("Private stage is not contiguous.");
                    ByteBuffer payload = ByteBuffer.wrap(bytes);
                    while (payload.hasRemaining()) {
                        check(gate);
                        int n = handle.write(payload, offset);
                        if (n <= 0) throw denied("Incomplete write to the private verification stage.");
                        offset += n;
                    }
                    file.check(job);
                    if (handle.size() != offset) throw denied("Private stage size changed.");
                    check(gate);
                } finally { activeIo.compareAndSet(handle, null); }
            }
        }

        private void force(OwnedFile file, long size, byte[] expected,
                BrowserTorrentTransferCoordinator.Gate gate) throws IOException {
            check(gate);
            file.check(job);
            byte[] bytes = new byte[64 * 1024];
            try (FileChannel handle = FileChannel.open(file.path, StandardOpenOption.READ,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                attach(handle);
                try {
                    file.check(job);
                    if (handle.size() != size) throw denied("Private verified file size did not match.");
                    handle.force(true);
                    MessageDigest readback = digest();
                    for (long offset = 0; offset < size;) {
                        check(gate);
                        ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, (int) Math.min(bytes.length, size - offset));
                        int n = handle.read(buffer, offset);
                        if (n <= 0) throw denied("Private verification readback stopped.");
                        readback.update(bytes, 0, n);
                        offset += n;
                    }
                    if (handle.size() != size || !MessageDigest.isEqual(expected, readback.digest()))
                        throw denied("Private verification readback did not match.");
                    file.check(job);
                    check(gate);
                } finally { activeIo.compareAndSet(handle, null); }
            } finally { Arrays.fill(bytes, (byte) 0); }
        }

        private void forceDirectory(Directory dir, BrowserTorrentTransferCoordinator.Gate gate)
                throws IOException {
            check(gate);
            dir.check();
            FileDescriptor descriptor = null;
            try {
                String path = dir.path.toString();
                StructStat before = Os.lstat(path);
                int flags = OsConstants.O_RDONLY | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW;
                if (Build.VERSION.SDK_INT >= 27) flags |= OsConstants.O_CLOEXEC;
                descriptor = Os.open(path, flags, 0);
                StructStat actual = Os.fstat(descriptor);
                if (!OsConstants.S_ISDIR(before.st_mode) || !OsConstants.S_ISDIR(actual.st_mode)
                        || before.st_dev != actual.st_dev || before.st_ino != actual.st_ino)
                    throw denied("Private directory changed before sync.");
                dir.check();
                check(gate);
                Os.fsync(descriptor);
                dir.check();
                check(gate);
            } catch (ErrnoException unavailable) {
                throw denied("The app-private directory could not be durably synced.");
            } finally {
                if (descriptor != null) try { Os.close(descriptor); } catch (ErrnoException ignored) {}
            }
        }

        private void attach(FileChannel channel) throws IOException {
            if (!activeIo.compareAndSet(null, channel)) throw denied("Unexpected concurrent private file.");
            if (revoked.get()) {
                closeQuietly(activeIo.getAndSet(null));
                throw stopped();
            }
        }
    }

    private static final class LocalFile {
        final int index;
        final long length;
        final List<String> originalPath;
        final String name;
        final MessageDigest digest;
        OwnedFile owned;
        byte[] sealedSha256;
        long covered;

        LocalFile(BrowserTorrentTransferCoordinator.SelectedFile selected) throws IOException {
            digest = digest();
            index = selected.index;
            length = selected.length;
            originalPath = Collections.unmodifiableList(new ArrayList<>(selected.path));
            name = String.format(Locale.ROOT, "file-%05d.bin", index);
        }
    }

    private static List<LocalFile> plan(BrowserTorrentTransferCoordinator.Selection selection)
            throws IOException {
        long sum = 0;
        int previous = -1;
        List<LocalFile> plan = new ArrayList<>();
        for (BrowserTorrentTransferCoordinator.SelectedFile selected : selection.files) {
            if (selected.index <= previous || selected.index >= BrowserTorrentIntake.MAX_FILES
                    || selected.length < 0 || selected.length > selection.selectedBytes - sum
                    || selected.path.isEmpty())
                throw denied("Invalid selected file map.");
            previous = selected.index;
            sum += selected.length;
            plan.add(new LocalFile(selected));
        }
        if (sum != selection.selectedBytes) throw denied("Selected file coverage is inconsistent.");
        return plan;
    }

    private static byte[] encodeMap(String hash, List<LocalFile> files) throws IOException {
        StringBuilder json = new StringBuilder("{\"version\":1,\"v1InfoHash\":");
        quote(json, hash);
        json.append(",\"files\":[");
        for (int i = 0; i < files.size(); i++) {
            LocalFile file = files.get(i);
            if (i != 0) json.append(',');
            json.append("{\"index\":").append(file.index).append(",\"bytes\":").append(file.length)
                    .append(",\"indexedName\":");
            quote(json, file.name);
            json.append(",\"originalPath\":[");
            for (int j = 0; j < file.originalPath.size(); j++) {
                if (j != 0) json.append(',');
                quote(json, file.originalPath.get(j));
            }
            json.append("]}");
            if (json.length() > MAP_LIMIT) throw denied("Original path map exceeds its bounds.");
        }
        byte[] result = json.append("]}\n").toString().getBytes(StandardCharsets.UTF_8);
        if (result.length > MAP_LIMIT) throw denied("Original path map exceeds its byte bounds.");
        return result;
    }

    private static void quote(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '"' || ch == '\\') out.append('\\').append(ch);
            else if (ch < 32) {
                out.append("\\u00").append(Character.forDigit(ch >>> 4, 16))
                        .append(Character.forDigit(ch & 15, 16));
            } else out.append(ch);
        }
        out.append('"');
    }

    /** Logical byte quota across all live or leftover stages, including their mapping/seal. */
    private static void checkQuota(Directory root, long requested, BrowserTorrentTransferCoordinator.Gate gate)
            throws IOException {
        if (requested < 1 || requested > CACHE_BYTE_LIMIT) throw denied("Invalid private staging reservation.");
        long bytes = requested;
        int jobs = 0;
        root.check();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root.path)) {
            for (Path child : children) {
                gate.check();
                String name = child.getFileName().toString();
                if (LOCK_FILE.equals(name)) continue;
                if (!name.matches("job-[a-f0-9]{24}") || ++jobs >= JOB_LIMIT)
                    throw denied("Private staging reached its directory quota.");
                Directory job = Directory.open(child, root.owner);
                int entries = 0;
                try (DirectoryStream<Path> descendants = Files.newDirectoryStream(job.path)) {
                    for (Path path : descendants) {
                        gate.check();
                        String leaf = path.getFileName().toString();
                        if ((!leaf.matches("file-[0-9]{5}\\.bin") && !MAP_FILE.equals(leaf)
                                && !SEALED_FILE.equals(leaf)) || ++entries > FILE_LIMIT + 2)
                            throw denied("Unexpected private staging content.");
                        PosixFileAttributes stat = attrs(path);
                        if (!safeFile(stat, root.owner) || stat.size() < 0
                                || stat.size() > CACHE_BYTE_LIMIT - bytes)
                            throw denied("Private staging reached its byte quota.");
                        bytes += stat.size();
                    }
                }
                job.check();
            }
        }
        root.check();
    }

    private static final class Lease {
        final FileChannel handle;
        final FileLock lock;

        private Lease(FileChannel handle, FileLock lock) { this.handle = handle; this.lock = lock; }

        static Lease acquire(Directory root) throws IOException {
            root.check();
            Path path = child(root.path, LOCK_FILE);
            try { Files.createFile(path, FILE_ATTR); }
            catch (FileAlreadyExistsException existing) { /* Verify owned lock below. */ }
            OwnedFile owned = OwnedFile.inspect(root, LOCK_FILE);
            FileChannel handle = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            boolean complete = false;
            try {
                owned.check(root);
                if (handle.size() != 0) throw denied("Invalid private quota lock.");
                FileLock held;
                try { held = handle.tryLock(); }
                catch (OverlappingFileLockException busy) { throw denied("Another private stage is active."); }
                if (held == null) throw denied("Another private stage holds the cache quota.");
                owned.check(root);
                complete = true;
                return new Lease(handle, held);
            } finally { if (!complete) closeQuietly(handle); }
        }

        void close() {
            try { lock.release(); } catch (IOException ignored) {}
            finally { closeQuietly(handle); }
        }
    }

    private static final class Directory {
        final Path path;
        final UserPrincipal owner;
        final Object key;

        private Directory(Path path, UserPrincipal owner, Object key) {
            this.path = path; this.owner = owner; this.key = key;
        }

        static Directory open(Path path, UserPrincipal owner) throws IOException {
            PosixFileAttributes a = attrs(path);
            if (!a.isDirectory() || a.fileKey() == null || !owner.equals(a.owner())
                    || !DIR_PERMS.equals(a.permissions()))
                throw denied("The private staging directory could not be verified.");
            return new Directory(path, owner, a.fileKey());
        }

        void check() throws IOException {
            Directory actual = open(path, owner);
            if (!key.equals(actual.key)) throw denied("The private staging directory changed.");
        }
    }

    private static final class OwnedFile {
        final Path path;
        final Object key;

        private OwnedFile(Path path, Object key) { this.path = path; this.key = key; }

        static OwnedFile inspect(Directory root, String name) throws IOException {
            root.check();
            Path path = child(root.path, name);
            PosixFileAttributes a = attrs(path);
            if (!safeFile(a, root.owner)) throw denied("The private file was not proven app-owned.");
            return new OwnedFile(path, a.fileKey());
        }

        void check(Directory parent) throws IOException {
            OwnedFile observed = inspect(parent, path.getFileName().toString());
            if (!key.equals(observed.key)) throw denied("The private file identity changed.");
        }
    }

    private static boolean safeFile(PosixFileAttributes file, UserPrincipal owner) {
        return file.isRegularFile() && file.fileKey() != null && owner.equals(file.owner())
                && FILE_PERMS.equals(file.permissions());
    }
    private static PosixFileAttributes attrs(Path path) throws IOException {
        return Files.readAttributes(path, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path child(Path parent, String name) throws IOException {
        if (name == null || !name.matches("[A-Za-z0-9-][A-Za-z0-9.-]{0,63}"))
            throw denied("Unsafe private staging leaf.");
        Path result = parent.resolve(name).normalize();
        if (!parent.equals(result.getParent())) throw denied("Private staging path escaped its root.");
        return result;
    }

    private static void deleteExactFile(Directory parent, OwnedFile file) {
        try {
            file.check(parent);
            Files.delete(file.path);
        } catch (IOException | RuntimeException ignored) { /* Never delete unknown files. */ }
    }

    private static void deleteExactDirectory(Directory folder) {
        try {
            folder.check();
            Files.delete(folder.path); // Never recurse or clear unrelated content.
        } catch (IOException | RuntimeException ignored) {}
    }

    private static String token() {
        byte[] bytes = new byte[12];
        new SecureRandom().nextBytes(bytes);
        StringBuilder token = new StringBuilder(24);
        for (byte b : bytes) token.append(Character.forDigit((b >>> 4) & 15, 16))
                .append(Character.forDigit(b & 15, 16));
        return token.toString();
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel != null) try { channel.close(); } catch (IOException ignored) {}
    }

    private static MessageDigest digest() throws IOException {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw denied("Private readback verification unavailable."); }
    }

    private static IOException denied(String message) { return new IOException(message); }
    private static InterruptedIOException stopped() {
        return new InterruptedIOException("Private staging was cancelled or closed.");
    }
}
