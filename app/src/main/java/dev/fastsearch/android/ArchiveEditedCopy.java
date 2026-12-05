package dev.fastsearch.android;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Publish a separately verified ZIP copy without altering or replacing a selected archive. */
final class ArchiveEditedCopy {
    private static final int COPY_BUFFER = 64 * 1024;

    static final class Draft {
        final String path, identity, member, originalSha256, text;
        final boolean bom, crlf;
        Draft(String path, String identity, String member, String originalSha256, byte[] initial) {
            this.path = path;
            this.identity = identity;
            this.member = member;
            this.originalSha256 = originalSha256;
            bom = initial.length >= 3 && initial[0] == (byte) 0xef && initial[1] == (byte) 0xbb && initial[2] == (byte) 0xbf;
            String data = new String(initial, bom ? 3 : 0, initial.length - (bom ? 3 : 0), StandardCharsets.UTF_8);
            String unaffiliated = data.replace("\r\n", "");
            crlf = data.contains("\r\n") && unaffiliated.indexOf('\n') < 0 && unaffiliated.indexOf('\r') < 0;
            text = crlf ? data.replace("\r\n", "\n") : data;
        }

        byte[] edited(String value) throws IOException {
            if (value.length() > ZipTextEditStage.MAX_TEXT_BYTES) throw new IOException("Edited text exceeds the 128 KiB limit.");
            String content = crlf ? value.replace("\r\n", "\n").replace("\n", "\r\n") : value;
            ByteBuffer encoded;
            try { encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(content)); }
            catch (java.nio.charset.CharacterCodingException invalid) { throw new IOException("Text is not valid Unicode.", invalid); }
            int n = encoded.remaining() + (bom ? 3 : 0);
            if (n > ZipTextEditStage.MAX_TEXT_BYTES) throw new IOException("Edited text exceeds the 128 KiB limit.");
            byte[] result = new byte[n];
            if (bom) {
                result[0] = (byte) 0xef; result[1] = (byte) 0xbb; result[2] = (byte) 0xbf;
            }
            encoded.get(result, bom ? 3 : 0, encoded.remaining());
            return result;
        }
    }

    private ArchiveEditedCopy() {}

    static boolean eligible(String archive, ZipDirectory.Entry entry) {
        if (archive == null || !archive.startsWith("/") || !archive.toLowerCase(Locale.ROOT).endsWith(".zip")
                || entry.directory || entry.rawName == null || entry.special || entry.encrypted
                || entry.size < 0 || entry.size > ZipTextEditStage.MAX_TEXT_BYTES
                || (entry.method != 0 && entry.method != 8)) return false;
        return textMember(entry.rawName);
    }

    private static boolean textMember(String member) {
        String ext = member.substring(member.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return ext.matches(".+[.](txt|md|markdown|html?|css|js|ts|json|xml|ya?ml|ini|cfg|conf|java|kt|py|sh|sql|log|toml|properties|svg)");
    }

    static Draft open(String path, String identity, String member) throws Exception {
        if (path == null || !path.toLowerCase(Locale.ROOT).endsWith(".zip") || !textMember(member))
            throw new IOException("Only supported text entries in ordinary ZIP files can be edited.");
        try (ParcelFileDescriptor source = SafeFileAccess.openLocal(path);
                ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                        ParcelFileDescriptor.dup(source.getFileDescriptor()))) {
            verifySource(path, identity, source);
            FileChannel channel = input.getChannel();
            String hash = ZipTextEditStage.sha256(channel, channel.size());
            byte[] data = ZipTextEditStage.readText(channel, member);
            if (!hash.equals(ZipTextEditStage.sha256(channel, channel.size()))) throw changed();
            verifySource(path, identity, source);
            return new Draft(path, identity, member, hash, data);
        }
    }

    static String save(Context app, Draft draft, String edited) throws Exception {
        byte[] bytes = draft.edited(edited);
        if (edited.equals(draft.text)) throw new IOException("There are no changes to save.");
        File path = new File(draft.path), parent = path.getParentFile();
        if (parent == null || !parent.getPath().equals(parent.getCanonicalPath())) throw changed();
        File stage = File.createTempFile("archive-edit-", ".zip", app.getCacheDir());
        try (ParcelFileDescriptor source = SafeFileAccess.openLocal(draft.path);
                ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                        ParcelFileDescriptor.dup(source.getFileDescriptor()));
                RandomAccessFile prepared = new RandomAccessFile(stage, "rw");
                ParcelFileDescriptor pinnedParent = directory(parent)) {
            verifySource(draft.path, draft.identity, source);
            FileChannel original = input.getChannel(), candidate = prepared.getChannel();
            if (!draft.originalSha256.equals(ZipTextEditStage.sha256(original, original.size()))) throw changed();
            ZipTextEditStage.write(original, candidate, draft.member, bytes);
            if (!draft.originalSha256.equals(ZipTextEditStage.sha256(original, original.size()))) throw changed();
            String expected = ZipTextEditStage.sha256(candidate, candidate.size());
            verifySource(draft.path, draft.identity, source);
            verifyDirectory(parent, pinnedParent);
            return publish(parent, path.getName(), pinnedParent, candidate, expected, draft, source);
        } finally {
            stage.delete();
        }
    }

    static final class DirectUnavailable extends IOException {
        DirectUnavailable(String message, Throwable cause) { super(message, cause); }
    }

    static final class Saved {
        final String path, backup;
        Saved(String path, String backup) { this.path = path; this.backup = backup; }
    }

    /**
     * Two durable no-clobber moves, not an atomic exchange. The original moves to a
     * unique sibling backup first. If a concurrent writer occupies either name,
     * never overwrite it. After a crash the backup can survive with the old name vacant.
     */
    static synchronized Saved saveWithBackup(Context app, Draft draft, String edited) throws Exception {
        byte[] bytes = draft.edited(edited);
        if (edited.equals(draft.text)) throw new IOException("There are no changes to save.");
        File path = new File(FileOperationWorker.requirePath(draft.path)), parent = path.getParentFile();
        if (parent == null || !parent.getPath().equals(parent.getCanonicalPath())) throw changed();
        try {
            NativeMoves.load(new File(app.getApplicationInfo().nativeLibraryDir, "libfileops.so").getPath());
        } catch (IOException unavailable) {
            throw new DirectUnavailable("This device cannot safely save in place. Save a separate copy instead.", unavailable);
        }

        File privateStage = File.createTempFile("archive-direct-edit-", ".zip", app.getCacheDir());
        try (ParcelFileDescriptor source = SafeFileAccess.openLocal(draft.path);
             ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(
                     ParcelFileDescriptor.dup(source.getFileDescriptor()));
             RandomAccessFile prepared = new RandomAccessFile(privateStage, "rw");
             ParcelFileDescriptor pinnedParent = directory(parent)) {
            verifyDirectory(parent, pinnedParent);
            verifySource(draft.path, draft.identity, source);
            try {
                syncDirectory(pinnedParent);
            } catch (ErrnoException unsupported) {
                throw new DirectUnavailable("This folder doesn't support a durable backup. Save a separate copy instead.", unsupported);
            }
            FileChannel original = input.getChannel(), candidate = prepared.getChannel();
            if (!draft.originalSha256.equals(ZipTextEditStage.sha256(original, original.size()))) throw changed();
            ZipTextEditStage.write(original, candidate, draft.member, bytes);
            String nextHash = ZipTextEditStage.sha256(candidate, candidate.size());
            if (!draft.originalSha256.equals(ZipTextEditStage.sha256(original, original.size()))) throw changed();
            verifySource(draft.path, draft.identity, source);
            return publishWithBackup(parent, path.getName(), pinnedParent, candidate, nextHash, draft, source, original);
        } finally {
            privateStage.delete();
        }
    }

    private static Saved publishWithBackup(File parent, String name, ParcelFileDescriptor folder,
            FileChannel candidate, String expected, Draft draft, ParcelFileDescriptor source,
            FileChannel original) throws Exception {
        String prefix = fdPath(folder) + "/";
        String stem = safeStem(name);
        String extension = name.substring(name.length() - 4);
        String stagingName = "." + stem + " - pending edit " + java.util.UUID.randomUUID() + extension;
        String staging = prefix + stagingName;
        int flags = OsConstants.O_RDWR | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW;
        if (android.os.Build.VERSION.SDK_INT >= 27) flags |= OsConstants.O_CLOEXEC;
        verifyDirectory(parent, folder);
        FileDescriptor fresh;
        try {
            fresh = Os.open(staging, flags, 0600);
        } catch (ErrnoException denied) {
            throw new DirectUnavailable("Could not create a safe draft in this folder. The original wasn't changed.", denied);
        }
        String backupName = null;
        boolean moved = false, published = false;
        try (ParcelFileDescriptor.AutoCloseOutputStream sink = new ParcelFileDescriptor.AutoCloseOutputStream(
                     ParcelFileDescriptor.dup(fresh));
             ParcelFileDescriptor.AutoCloseInputStream check = new ParcelFileDescriptor.AutoCloseInputStream(
                     ParcelFileDescriptor.dup(fresh))) {
            transfer(candidate, sink.getChannel());
            requireSameName(staging, fresh);
            checkHash(check.getChannel(), expected);
            // Persist the named candidate before risking any change to the original pathname.
            syncDirectory(folder);
            verifyDirectory(parent, folder);
            verifySource(draft.path, draft.identity, source);
            PreviewText.cancelled();
            for (int copy = 1; copy <= 32; copy++) {
                backupName = stem + " - backup" + (copy == 1 ? "" : " (" + copy + ")") + extension;
                verifySource(draft.path, draft.identity, source);
                int error = move(prefix + name, prefix + backupName);
                if (error == OsConstants.EEXIST || error == OsConstants.ENOTEMPTY) continue;
                if (error != 0) {
                    throw new DirectUnavailable("This folder didn't allow a safe rename. The original wasn't changed. "
                            + "A draft named " + stagingName + " was retained.", new ErrnoException("rename", error));
                }
                moved = true;
                break;
            }
            if (!moved) throw new DirectUnavailable("No free backup name. The original wasn't changed. A draft named "
                    + stagingName + " was retained.", null);

            String backup = prefix + backupName;
            requireSameName(backup, source.getFileDescriptor());
            checkHash(original, draft.originalSha256);
            syncDirectory(folder);
            verifyDirectory(parent, folder);
            requireSameName(staging, fresh);
            checkHash(check.getChannel(), expected);
            int error = move(staging, prefix + name);
            if (error != 0) throw new IOException("The edited ZIP couldn't be published safely.", new ErrnoException("rename", error));
            published = true;
            requireSameName(prefix + name, fresh);
            requireSameName(backup, source.getFileDescriptor());
            checkHash(check.getChannel(), expected);
            checkHash(original, draft.originalSha256);
            syncDirectory(folder);
            verifyDirectory(parent, folder);
            return new Saved(draft.path, new File(parent, backupName).getPath());
        } catch (Exception failed) {
            if (!moved) {
                if (failed instanceof DirectUnavailable) throw failed;
                throw new IOException("The original wasn't changed. A draft named " + stagingName + " may remain.", failed);
            }
            if (!published) {
                // Restoration also requires an empty original name; never replace a
                // file that appeared there meanwhile. Never delete a retained draft.
                try {
                    requireSameName(prefix + backupName, source.getFileDescriptor());
                    if (move(prefix + backupName, prefix + name) == 0) {
                        syncDirectory(folder);
                        throw new Restored("The original name was restored. The unsaved draft is " + stagingName + ".", failed);
                    }
                } catch (Restored verified) { throw verified; }
                catch (Exception restoreFailed) { failed.addSuppressed(restoreFailed); }
                throw new IOException("The edit wasn't published. Check " + backupName + " and " + stagingName
                        + " before retrying. Nothing was overwritten.", failed);
            }
            throw new IOException("The edit may have been saved. Check the ZIP and " + backupName + " before retrying.", failed);
        } finally { Os.close(fresh); }
    }

    private static final class Restored extends IOException {
        Restored(String message, Throwable cause) { super(message, cause); }
    }

    private static int move(String source, String destination) {
        return NativeMoves.renameNoReplace(source.getBytes(StandardCharsets.UTF_8), destination.getBytes(StandardCharsets.UTF_8));
    }

    private static void syncDirectory(ParcelFileDescriptor folder) throws ErrnoException {
        Os.fsync(folder.getFileDescriptor());
    }

    private static void checkHash(FileChannel channel, String hash) throws IOException {
        if (!hash.equals(ZipTextEditStage.sha256(channel, channel.size()))) throw changed();
    }

    // Renames can advance ctime; use device/inode for object identity after moving and
    // independently check the entire byte stream before trusting either archive.
    private static void requireSameName(String path, FileDescriptor expected) throws Exception {
        StructStat descriptor = Os.fstat(expected), visible = Os.lstat(path);
        if (!OsConstants.S_ISREG(visible.st_mode) || visible.st_ino != descriptor.st_ino
                || visible.st_dev != descriptor.st_dev) throw changed();
    }

    private static String safeStem(String archive) {
        String stem = archive.substring(0, archive.length() - 4);
        while (stem.getBytes(StandardCharsets.UTF_8).length > 150)
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
        return stem.isEmpty() ? "Archive" : stem;
    }

    private static String publish(File parent, String sourceName, ParcelFileDescriptor pinnedParent, FileChannel candidate,
                                  String expectedHash, Draft draft, ParcelFileDescriptor original) throws Exception {
        String stem = sourceName.substring(0, sourceName.length() - 4);
        if (stem.getBytes(StandardCharsets.UTF_8).length > 190) stem = "Archive";
        String prefix = fdPath(pinnedParent) + "/";
        for (int copy = 1; copy <= 32; copy++) {
            PreviewText.cancelled();
            verifyDirectory(parent, pinnedParent);
            String name = stem + " - edited" + (copy == 1 ? "" : " (" + copy + ")") + ".zip";
            File output = new File(parent, name);
            int flags = OsConstants.O_RDWR | OsConstants.O_CREAT | OsConstants.O_EXCL | OsConstants.O_NOFOLLOW;
            if (android.os.Build.VERSION.SDK_INT >= 27) flags |= OsConstants.O_CLOEXEC;
            FileDescriptor fresh;
            try { fresh = Os.open(prefix + name, flags, 0600); }
            catch (ErrnoException unavailable) {
                if (unavailable.errno == OsConstants.EEXIST) continue;
                IOException error = new IOException("Couldn't create a new copy in this folder. The original wasn't changed.");
                error.initCause(unavailable);
                throw error;
            }
            try (ParcelFileDescriptor file = ParcelFileDescriptor.dup(fresh)) {
                if (!OsConstants.S_ISREG(Os.fstat(fresh).st_mode)
                        || !output.getPath().equals(Os.readlink(fdPath(file)))) throw changed();
                try (ParcelFileDescriptor.AutoCloseOutputStream sink = new ParcelFileDescriptor.AutoCloseOutputStream(
                            ParcelFileDescriptor.dup(fresh))) {
                    transfer(candidate, sink.getChannel());
                }
                try (ParcelFileDescriptor.AutoCloseInputStream verify = new ParcelFileDescriptor.AutoCloseInputStream(
                            ParcelFileDescriptor.dup(fresh))) {
                    if (!expectedHash.equals(ZipTextEditStage.sha256(verify.getChannel(), candidate.size())))
                        throw new IOException("The new ZIP copy did not match its verified draft.");
                }
                verifyDirectory(parent, pinnedParent);
                if (!RootFileProvider.identity(Os.fstat(fresh)).equals(RootFileProvider.identity(Os.lstat(output.getPath()))))
                    throw changed();
                verifySource(draft.path, draft.identity, original);
                return output.getPath();
            } catch (Exception failure) {
                // Never unlink or truncate a path after publication has started. An external
                // writer could already be using it. Report any incomplete copy explicitly.
                throw new IOException("The copy couldn't be verified. The original wasn't changed. An incomplete copy named "
                        + name + " may remain.", failure);
            } finally { Os.close(fresh); }
        }
        throw new IOException("There are already too many edited copies in this folder. The original wasn't changed.");
    }

    private static void transfer(FileChannel input, FileChannel output) throws IOException {
        ByteBuffer data = ByteBuffer.allocate(COPY_BUFFER);
        long size = input.size();
        for (long offset = 0; offset < size;) {
            PreviewText.cancelled();
            data.clear().limit((int) Math.min(data.capacity(), size - offset));
            int read = input.read(data, offset);
            if (read <= 0) throw new IOException("The edited ZIP ended before its expected size.");
            data.flip();
            while (data.hasRemaining()) if (output.write(data) <= 0) throw new IOException("The edited ZIP could not be written.");
            offset += read;
        }
        output.force(true);
    }

    private static ParcelFileDescriptor directory(File parent) throws Exception {
        FileDescriptor fd = Os.open(parent.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
        try {
            ParcelFileDescriptor result = ParcelFileDescriptor.dup(fd);
            try { verifyDirectory(parent, result); return result; }
            catch (Exception changed) { result.close(); throw changed; }
        } finally { Os.close(fd); }
    }

    private static void verifyDirectory(File parent, ParcelFileDescriptor fd) throws Exception {
        StructStat opened = Os.fstat(fd.getFileDescriptor()), current = Os.lstat(parent.getPath());
        if (!OsConstants.S_ISDIR(opened.st_mode) || !OsConstants.S_ISDIR(current.st_mode)
                || opened.st_dev != current.st_dev || opened.st_ino != current.st_ino
                || !parent.getPath().equals(Os.readlink(fdPath(fd)))) throw changed();
    }

    private static void verifySource(String path, String identity, ParcelFileDescriptor source) throws Exception {
        if (identity == null || !identity.equals(RootFileProvider.identity(Os.fstat(source.getFileDescriptor())))
                || !identity.equals(RootFileProvider.identity(Os.lstat(path)))
                || !path.equals(Os.readlink(fdPath(source)))) throw changed();
    }

    private static String fdPath(ParcelFileDescriptor fd) { return "/proc/self/fd/" + fd.getFd(); }

    private static IOException changed() {
        return new IOException("The original ZIP or its folder changed. Reopen the archive before editing.");
    }
}
