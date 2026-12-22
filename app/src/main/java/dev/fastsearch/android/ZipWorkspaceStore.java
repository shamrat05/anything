package dev.fastsearch.android;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only package-owned ZIP workspace files. No public path, URI, writable grants or root adapter. */
final class ZipWorkspaceStore {
    private static final Object OWNER_LOCK = new Object(); // APK has no second app writer process.
    private static final String ACTIVE = "current.zip", LABEL = "label.txt";
    private static final int MAX_PROJECTS = 24, MAX_BACKUPS = 20, BUFFER = 65536;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern BACKUP = Pattern.compile("backup-([0-9]{1,18})-[0-9a-f]{32}-([0-9a-f]{64})[.]zip");
    private static final Pattern TEXT = Pattern.compile("(?i).+[.](txt|md|markdown|html?|css|js|ts|json|xml|ya?ml|ini|cfg|conf|java|kt|py|sh|sql|log|toml|properties|svg)");

    interface DirectoryBarrier { void sync(Path folder) throws IOException; }
    private final Path root;
    private final DirectoryBarrier barrier;

    ZipWorkspaceStore(Path packagePrivateFolder, DirectoryBarrier barrier) {
        root = packagePrivateFolder.resolve("managed-zip-v1");
        this.barrier = barrier;
    }

    static final class Project {
        final String id, label;
        Project(String id, String label) { this.id = id; this.label = label; }
    }
    static final class Backup {
        final String name, digest;
        final long time;
        Backup(String name, String digest, long time) { this.name = name; this.digest = digest; this.time = time; }
    }
    static final class View {
        final Project project;
        final String revision;
        final List<String> members;
        final List<Backup> backups;
        View(Project project, String revision, List<String> members, List<Backup> backups) {
            this.project = project; this.revision = revision; this.members = members; this.backups = backups;
        }
    }
    static final class Draft {
        final String id, member, revision, text;
        final boolean bom, crlf;
        Draft(String id, String member, String revision, byte[] input) {
            this.id = id; this.member = member; this.revision = revision;
            bom = input.length >= 3 && input[0] == (byte) 0xef && input[1] == (byte) 0xbb && input[2] == (byte) 0xbf;
            String value = new String(input, bom ? 3 : 0, input.length - (bom ? 3 : 0), StandardCharsets.UTF_8);
            String bare = value.replace("\r\n", "");
            crlf = value.contains("\r\n") && bare.indexOf('\n') < 0 && bare.indexOf('\r') < 0;
            text = crlf ? value.replace("\r\n", "\n") : value;
        }
        byte[] encode(String input) throws IOException {
            if (input.equals(text)) throw new IOException("No changes to save.");
            if (input.length() > ZipTextEditStage.MAX_TEXT_BYTES) throw largeText();
            if (crlf) input = input.replace("\r\n", "\n").replace("\n", "\r\n");
            ByteBuffer core;
            try { core = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(input)); }
            catch (CharacterCodingException error) { throw new IOException("The edited text is not valid Unicode.", error); }
            byte[] result = new byte[(bom ? 3 : 0) + core.remaining()];
            if (result.length > ZipTextEditStage.MAX_TEXT_BYTES) throw largeText();
            if (bom) { result[0] = (byte) 0xef; result[1] = (byte) 0xbb; result[2] = (byte) 0xbf; }
            core.get(result, bom ? 3 : 0, core.remaining());
            return result;
        }
    }
    static final class Save {
        final Backup backup;
        final String revision;
        Save(Backup backup, String revision) { this.backup = backup; this.revision = revision; }
    }
    static final class CommitUncertain extends IOException {
        private static final long serialVersionUID = 1L;
        final Backup backup;
        CommitUncertain(Backup backup, IOException cause) {
            super("The ZIP might have changed. Open it again before retrying; the verified backup was kept.", cause);
            this.backup = backup;
        }
    }

    List<Project> projects() throws IOException { synchronized (OWNER_LOCK) { return projectsLocked(); } }

    Project importCopy(InputStream source, String displayName) throws IOException {
        synchronized (OWNER_LOCK) {
            ready();
            if (projectsLocked().size() >= MAX_PROJECTS) throw new IOException("This workspace has reached its archive limit.");
            Path pending = Files.createTempDirectory(root, ".import-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            String id = token(), label = cleanLabel(displayName);
            Path staged = pending.resolve(ACTIVE), metadata = pending.resolve(LABEL);
            try {
                try (FileChannel out = create(staged)) { copy(source, out); out.force(true); }
                try (FileChannel in = read(staged)) { ZipTextEditStage.validate(in); }
                try (FileChannel out = create(metadata)) { put(out, ByteBuffer.wrap(label.getBytes(StandardCharsets.UTF_8))); out.force(true); }
                barrier.sync(pending);
                Path target = root.resolve(id);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw unsafe();
                Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
                try { barrier.sync(root); }
                catch (IOException uncertainty) { throw new IOException("Import may have finished. Check the workspace before importing again.", uncertainty); }
                return new Project(id, label);
            } finally { clean(staged); clean(metadata); clean(pending); }
        }
    }

    View open(String id) throws IOException {
        synchronized (OWNER_LOCK) {
            Path folder = project(id);
            try (FileChannel file = read(folder.resolve(ACTIVE))) {
                List<String> names = new ArrayList<>();
                for (ZipDirectory.Entry entry : ZipDirectory.readForIntegrity(file).entries) {
                    if (!entry.directory && !entry.special && !entry.encrypted
                            && entry.rawName != null && editableName(entry.rawName)
                            && entry.size >= 0 && entry.size <= ZipTextEditStage.MAX_TEXT_BYTES
                            && (entry.method == 0 || entry.method == 8)) names.add(entry.rawName);
                }
                return new View(new Project(id, label(folder)), hash(file), names, backups(folder));
            }
        }
    }

    Draft edit(String id, String member, String displayedRevision) throws IOException {
        synchronized (OWNER_LOCK) {
            if (!editableName(member)) throw new IOException("Only supported text entries can be edited.");
            try (FileChannel file = read(project(id).resolve(ACTIVE))) {
                String before = hash(file); equal(before, displayedRevision);
                return new Draft(id, member, before, ZipTextEditStage.readText(file, member));
            }
        }
    }

    Save save(Draft draft, String input) throws IOException {
        synchronized (OWNER_LOCK) {
            byte[] updated = draft.encode(input);
            Path folder = project(draft.id);
            return change(folder, draft.revision, (source, backup, stage) -> {
                ZipTextEditStage.Receipt receipt = ZipTextEditStage.prepare(source, backup, stage, draft.member, updated);
                equal(receipt.originalSha256, draft.revision);
                return receipt.editedSha256;
            });
        }
    }

    Save restore(String id, String displayedRevision, String backupName) throws IOException {
        synchronized (OWNER_LOCK) {
            Path folder = project(id);
            Backup selected = backup(backupName);
            if (selected == null) throw unsafe();
            if (selected.digest.equals(displayedRevision)) throw new IOException("That backup already matches the current ZIP.");
            return change(folder, displayedRevision, (source, backup, stage) -> {
                try (FileChannel from = read(folder.resolve(selected.name))) {
                    equal(hash(from), selected.digest);
                    ZipTextEditStage.validate(from);
                    copy(from, stage);
                }
                copy(source, backup);
                backup.force(true); stage.force(true);
                return selected.digest;
            });
        }
    }

    /** Stable read of a previously shown revision; caller decides and owns any export destination. */
    void export(String id, String displayedRevision, OutputStream sink) throws IOException {
        synchronized (OWNER_LOCK) {
            writeExport(project(id).resolve(ACTIVE), displayedRevision, sink);
        }
    }

    /** Directly export a verified historical copy without consuming a restore slot. */
    void exportBackup(String id, String backupName, OutputStream sink) throws IOException {
        synchronized (OWNER_LOCK) {
            Backup backup = backup(backupName);
            if (backup == null) throw unsafe();
            writeExport(project(id).resolve(backup.name), backup.digest, sink);
        }
    }

    private static void writeExport(Path path, String expected, OutputStream sink) throws IOException {
        try (FileChannel file = read(path)) {
            equal(hash(file), expected);
            ByteBuffer packet = ByteBuffer.allocate(BUFFER);
            long len = file.size();
            for (long at = 0; at < len;) {
                PreviewText.cancelled();
                packet.clear().limit((int)Math.min(BUFFER, len - at));
                int n = file.read(packet, at);
                if (n <= 0) throw unsafe();
                sink.write(packet.array(), 0, n);
                at += n;
            }
            sink.flush();
        }
    }

    private interface Prepare { String write(FileChannel source, FileChannel backup, FileChannel stage) throws IOException; }
    private Save change(Path folder, String expected, Prepare prepare) throws IOException {
        barrier.sync(folder); // Refuse beforehand on a filesystem without directory sync.
        Path current = folder.resolve(ACTIVE), backupStage = folder.resolve(".backup-" + token());
        Path candidate = folder.resolve(".stage-" + token());
        Backup durable = null;
        try {
            String next;
            try (FileChannel source = read(current)) {
                equal(hash(source), expected);
                if (folder.toFile().getUsableSpace() < source.size() * 2 + 2 * 1024 * 1024)
                    throw new IOException("There is not enough free space for a verified backup and the revised ZIP.");
                try (FileChannel old = create(backupStage); FileChannel stage = create(candidate)) {
                    next = prepare.write(source, old, stage);
                }
            }
            if (next.equals(expected)) throw new IOException("The edited ZIP matches the current one.");
            equal(digest(backupStage), expected);
            equal(digest(candidate), next);
            String leaf = "backup-" + Math.max(0L,System.currentTimeMillis()) + "-" + token() + "-" + expected + ".zip";
            Path finalBackup = folder.resolve(leaf);
            // Immutable sibling publication, no overwrite even if the unique name collides.
            // Android does not let apps make hard links, so the private file is renamed instead.
            if (Files.exists(finalBackup, LinkOption.NOFOLLOW_LINKS)) throw unsafe();
            Files.move(backupStage, finalBackup, StandardCopyOption.ATOMIC_MOVE);
            durable = backup(leaf);
            barrier.sync(folder);
            equal(digest(finalBackup), expected);
            equal(digest(current), expected);
            PreviewText.cancelled();
            // Every writer for this private namespace runs through OWNER_LOCK. This is not used
            // for public/shared/SAF files, where rename would not give compare-and-swap.
            Files.move(candidate, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try {
                barrier.sync(folder);
                equal(digest(current), next);
                equal(digest(finalBackup), expected);
            } catch (IOException uncertain) { throw new CommitUncertain(durable, uncertain); }
            // The oldest version makes room, so saving never stops at a limit.
            List<Backup> kept = backups(folder);
            for (int i = MAX_BACKUPS; i < kept.size(); i++) Files.deleteIfExists(folder.resolve(kept.get(i).name));
            return new Save(durable, next);
        } finally { clean(backupStage); clean(candidate); }
    }

    /** Removes one private copy with its backups; the ZIP it came from is somewhere else. */
    void delete(String id) throws IOException {
        synchronized (OWNER_LOCK) {
            Path folder = project(id);
            try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) { for (Path file : files) Files.delete(file); }
            Files.delete(folder);
            barrier.sync(root);
        }
    }

    private List<Project> projectsLocked() throws IOException {
        ready();
        List<Project> sorted = new ArrayList<>();
        try (DirectoryStream<Path> list = Files.newDirectoryStream(root)) {
            for (Path p : list) {
                String id = p.getFileName().toString();
                if (ID.matcher(id).matches() && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    sorted.add(new Project(id, label(p)));
            }
        }
        sorted.sort((a,b) -> a.label.compareToIgnoreCase(b.label));
        return sorted;
    }

    private static List<Backup> backups(Path folder) throws IOException {
        List<Backup> result = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder)) {
            for (Path f : files) {
                Backup backup = backup(f.getFileName().toString());
                if (backup != null && Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) result.add(backup);
            }
        }
        result.sort((a,b) -> Long.compare(b.time, a.time));
        return Collections.unmodifiableList(result);
    }

    private static Backup backup(String name) {
        if (name == null) return null;
        Matcher m = BACKUP.matcher(name);
        if (!m.matches()) return null;
        try { return new Backup(name, m.group(2), Long.parseLong(m.group(1))); }
        catch (NumberFormatException invalid) { return null; }
    }

    private Path project(String id) throws IOException {
        if (id == null || !ID.matcher(id).matches()) throw unsafe();
        ready(); Path p = root.resolve(id);
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) || !Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------"))) throw unsafe();
        return p;
    }

    private void ready() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(root, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            barrier.sync(root.getParent());
        }
        if (Files.isSymbolicLink(root) || !Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS)
                .equals(PosixFilePermissions.fromString("rwx------"))) throw unsafe();
    }

    private static String label(Path folder) throws IOException {
        try (FileChannel file = read(folder.resolve(LABEL))) {
            if (file.size() < 1 || file.size() > 400) throw unsafe();
            ByteBuffer label = ByteBuffer.allocate((int)file.size());
            while (label.hasRemaining()) if (file.read(label) <= 0) throw unsafe();
            return cleanLabel(new String(label.array(), StandardCharsets.UTF_8));
        }
    }

    static String cleanLabel(String raw) {
        if (raw == null) return "Untitled.zip";
        StringBuilder label = new StringBuilder();
        for (int i = 0; i < raw.length() && label.length() < 90; i++) {
            char c = raw.charAt(i);
            if ("<>:\"/\\|?*".indexOf(c) >= 0 || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                    || Character.isSurrogate(c)) label.append('_');
            else label.append(c);
        }
        while (label.toString().getBytes(StandardCharsets.UTF_8).length > 112) label.setLength(label.length()-1);
        String name = label.toString().trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) return "Untitled.zip";
        return name.toLowerCase(Locale.ROOT).endsWith(".zip") ? name : name + ".zip";
    }

    private static boolean editableName(String member) {
        return member != null && TEXT.matcher(member.substring(member.lastIndexOf('/')+1)).matches();
    }
    private static String token() { return UUID.randomUUID().toString().replace("-", ""); }
    private static IOException unsafe() { return new IOException("Couldn’t verify this private ZIP workspace file."); }
    private static IOException largeText() { return new IOException("Edited text exceeds 128 KiB."); }
    private static void equal(String a, String b) throws IOException {
        if (!a.equals(b)) throw new IOException("The ZIP has changed or does not match its verified copy. Reopen it and try again.");
    }
    private static String digest(Path p) throws IOException { try (FileChannel f = read(p)) { return hash(f); } }
    private static String hash(FileChannel f) throws IOException { return ZipTextEditStage.sha256(f, f.size()); }
    private static FileChannel read(Path p) throws IOException {
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------")))
            throw unsafe();
        return FileChannel.open(p, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
    }
    private static FileChannel create(Path p) throws IOException {
        return FileChannel.open(p, new java.util.HashSet<>(Arrays.asList(StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS)),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }
    private static void clean(Path p) { try { Files.deleteIfExists(p); } catch (IOException ignored) {} }
    private static void put(FileChannel f, ByteBuffer b) throws IOException {
        while (b.hasRemaining()) if (f.write(b) <= 0) throw unsafe();
    }
    private static void copy(InputStream in, FileChannel out) throws IOException {
        byte[] buffer = new byte[BUFFER]; long total = 0;
        for (int n; (n = in.read(buffer)) != -1;) {
            PreviewText.cancelled();
            if (n <= 0 || n > ZipTextEditStage.MAX_ARCHIVE_BYTES - total)
                throw new IOException("The archive is over the 128 MiB workspace limit or ended unexpectedly.");
            put(out, ByteBuffer.wrap(buffer, 0, n)); total += n;
        }
    }
    private static void copy(FileChannel in, FileChannel out) throws IOException {
        long total = in.size();
        if (total <= 0 || total > ZipTextEditStage.MAX_ARCHIVE_BYTES) throw unsafe();
        ByteBuffer b = ByteBuffer.allocate(BUFFER);
        for (long at = 0; at < total;) {
            PreviewText.cancelled(); b.clear().limit((int)Math.min(BUFFER,total-at));
            int n = in.read(b, at); if (n <= 0) throw unsafe();
            b.flip(); put(out,b); at += n;
        }
    }
}
