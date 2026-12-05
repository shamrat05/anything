package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Durable records for a future managed queue. The caller supplies semantic payload
 * validation and owns worker state, FIFO ordering, and all staging files.
 * Requires an app-private local filesystem and a single owning app process.
 */
final class BrowserDownloadRecordStore {
    // Two 384 KiB playlists in Base64, with space for their URLs and checkpoint metadata.
    static final int MAX_RECORD_BYTES = 1088 * 1024;
    private static final int MAX_RECORDS = 128;
    static final String DIRECTORY = "browser-transfer-records-v2";
    private static final String SUFFIX = ".json";
    private static final Pattern ID = Pattern.compile("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    private static final Object LOCK = new Object();

    interface Validator {
        /** Decode/validate the checkpoint record and return its owned ID. */
        String idOf(byte[] encoded) throws IOException;
    }

    interface DirectorySync {
        void sync(Path directory) throws IOException;
    }

    enum LegacyCopy {
        COPIED, ALREADY_COPIED, CONFLICT
    }

    private final Path privateRoot;
    private final Path directory;
    private final int capacity;
    private final Validator validator;
    private final DirectorySync directorySync;

    BrowserDownloadRecordStore(Path privateRoot, int capacity, Validator validator) {
        this(privateRoot, capacity, validator, BrowserDownloadRecordStore::forceDirectory);
    }

    BrowserDownloadRecordStore(Path privateRoot, int capacity, Validator validator, DirectorySync directorySync) {
        if (capacity < 1 || capacity > MAX_RECORDS) throw new IllegalArgumentException("Invalid record capacity.");
        this.privateRoot = Objects.requireNonNull(privateRoot).toAbsolutePath().normalize();
        this.directory = this.privateRoot.resolve(DIRECTORY);
        this.capacity = capacity;
        this.validator = Objects.requireNonNull(validator);
        this.directorySync = Objects.requireNonNull(directorySync);
    }

    /** Missing returns null. Unreadable, malformed and mismatched records fail explicitly. */
    byte[] read(String id) throws IOException {
        requireId(id);
        synchronized (LOCK) {
            return hasDirectory() ? readExisting(record(id), id) : null;
        }
    }

    /**
     * Names only, sorted for reproducible enumeration, not scheduling order.
     * Read each candidate before restoring it, isolating individual corrupt records.
     */
    List<String> candidateIds() throws IOException {
        synchronized (LOCK) {
            return Collections.unmodifiableList(listCandidates());
        }
    }

    void write(String id, byte[] payload) throws IOException {
        requireId(id);
        byte[] next = snapshot(payload);
        checkedIdentity(next, id);
        synchronized (LOCK) {
            ensureDirectory();
            Path target = record(id);
            if (readExisting(target, id) == null) requireRoom();
            install(target, id, next);
        }
    }

    /**
     * Copy bytes read by the caller through the legacy AtomicFile adapter. If another
     * record already exists for the ID, preserve it; a conflicting copy does not
     * authorize deleting the legacy record. The original checkpoint and partials
     * are never opened or removed by this store.
     */
    LegacyCopy copyLegacyRecord(byte[] legacyPayload) throws IOException {
        byte[] next = snapshot(legacyPayload);
        String id = checkedIdentity(next, null);
        synchronized (LOCK) {
            ensureDirectory();
            Path target = record(id);
            byte[] existing = readExisting(target, id);
            if (existing != null) {
                if (!Arrays.equals(existing, next)) return LegacyCopy.CONFLICT;
                // Retry must durably acknowledge an already-renamed record, even
                // when a previous attempt failed at the directory sync step.
                persistDirectory();
                return LegacyCopy.ALREADY_COPIED;
            }
            requireRoom();
            install(target, id, next);
            return LegacyCopy.COPIED;
        }
    }

    /** Remove the named metadata record only. Never remove partials or other rows. */
    boolean delete(String id) throws IOException {
        requireId(id);
        synchronized (LOCK) {
            if (!hasDirectory()) return false;
            Path target = record(id);
            if (readExisting(target, id) == null) return false;
            Files.delete(target);
            persistDirectory();
            return true;
        }
    }

    private boolean hasDirectory() throws IOException {
        if (Files.notExists(privateRoot, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isDirectory(privateRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Download record root is not a private directory.");
        }
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Download record store is not a directory.");
        }
        return true;
    }

    private void ensureDirectory() throws IOException {
        if (hasDirectory()) return;
        // The app owns the pre-existing no-backup root. Do not create arbitrary ancestors.
        if (!Files.isDirectory(privateRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Download record root is unavailable.");
        }
        try {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException race) {
            if (!hasDirectory()) throw race;
        }
    }

    private List<String> listCandidates() throws IOException {
        List<String> ids = new ArrayList<>();
        if (!hasDirectory()) return ids;
        try (DirectoryStream<Path> rows = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
            for (Path row : rows) {
                String filename = row.getFileName().toString();
                String id = filename.substring(0, filename.length() - SUFFIX.length());
                if (!validId(id)) continue;
                if (ids.size() >= MAX_RECORDS) throw new IOException("Too many download records.");
                ids.add(id);
            }
        }
        Collections.sort(ids);
        return ids;
    }

    private void requireRoom() throws IOException {
        if (listCandidates().size() >= capacity) throw new IOException("The download record store is full.");
    }

    private Path record(String id) {
        return directory.resolve(id + SUFFIX);
    }

    private byte[] readExisting(Path target, String id) throws IOException {
        if (Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Download record is not a regular file.");
        }
        try (InputStream source = Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream sink = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            for (int count; (count = source.read(buffer)) != -1;) {
                if (count > MAX_RECORD_BYTES - sink.size()) throw new IOException("The download record is too large.");
                sink.write(buffer, 0, count);
            }
            byte[] payload = sink.toByteArray();
            checkedIdentity(payload, id);
            return payload;
        }
    }

    private void install(Path target, String id, byte[] payload) throws IOException {
        Path partial = Files.createTempFile(directory, ".checkpoint-", ".pending");
        try {
            try (FileChannel channel = FileChannel.open(partial, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(payload);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            // Do not fall back to an operation that can expose a partial or remove the old row.
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            persistDirectory();
            if (!Arrays.equals(payload, readExisting(target, id))) {
                throw new IOException("Could not verify the persisted download record.");
            }
        } finally {
            Files.deleteIfExists(partial);
        }
    }

    private void persistDirectory() throws IOException {
        directorySync.sync(directory);
        directorySync.sync(privateRoot);
    }

    private static void forceDirectory(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private static byte[] snapshot(byte[] payload) throws IOException {
        if (payload == null || payload.length == 0 || payload.length > MAX_RECORD_BYTES) {
            throw new IOException("Invalid download record length.");
        }
        return payload.clone();
    }

    private String checkedIdentity(byte[] payload, String expected) throws IOException {
        if (payload.length == 0) throw new IOException("The download record is empty.");
        String actual;
        // Don't hand the caller's parser a mutable reference to bytes being copied.
        try {
            actual = validator.idOf(payload.clone());
        } catch (RuntimeException invalid) {
            throw new IOException("Invalid download record.", invalid);
        }
        if (!validId(actual) || (expected != null && !expected.equals(actual))) {
            throw new IOException("Download record ID does not match its owner.");
        }
        return actual;
    }

    private static void requireId(String id) {
        if (!validId(id)) throw new IllegalArgumentException("Invalid download record ID.");
    }

    private static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }
}
