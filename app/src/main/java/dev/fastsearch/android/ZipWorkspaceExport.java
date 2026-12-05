package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

/** No caller-supplied writable URI. Only publishes a new owned Downloads row. */
@androidx.annotation.RequiresApi(29)
final class ZipWorkspaceExport {
    private static final String RELATIVE = Environment.DIRECTORY_DOWNLOADS + "/Anything/";
    private ZipWorkspaceExport() {}

    static String export(Context context, ZipWorkspaceStore store, ZipWorkspaceStore.View shown) throws IOException {
        return publish(context,shown.project.label,shown.revision,sink -> store.export(shown.project.id,shown.revision,sink));
    }

    private interface Export { void copy(OutputStream sink) throws IOException; }

    static String exportBackup(Context context, ZipWorkspaceStore store, ZipWorkspaceStore.Project project,
                               ZipWorkspaceStore.Backup backup) throws IOException {
        String label = project.label.substring(0,project.label.length()-4) + " - backup.zip";
        return publish(context,label,backup.digest,sink -> store.exportBackup(project.id,backup.name,sink));
    }

    private static String publish(Context context,String base,String digest,Export write) throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Export to Downloads requires Android 10 or newer.");
        ContentResolver resolver = context.getContentResolver();
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String filename = base.substring(0,base.length()-4) + " - export-" + UUID.randomUUID().toString().substring(0,8) + ".zip";
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE);
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri target = resolver.insert(collection, values);
        if (target == null || !validRow(collection, target)) throw unavailable();
        boolean held = false, publishing = false;
        try {
            String actual = owned(resolver, target, context.getPackageName(), true, filename);
            held = true;
            try (OutputStream out = resolver.openOutputStream(target, "w")) {
                if (out == null) throw unavailable();
                write.copy(out);
            }
            try (InputStream in = resolver.openInputStream(target)) {
                if (in == null || !digest.equals(hash(in))) throw unavailable();
            }
            owned(resolver, target, context.getPackageName(), true, actual);
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            publishing = true;
            if (resolver.update(target, values, null, null) != 1)
                throw new IOException("The export could not be confirmed. Check Downloads before trying again.");
            return owned(resolver, target, context.getPackageName(), false, actual);
        } finally {
            if (held && !publishing) {
                try {
                    owned(resolver, target, context.getPackageName(), true, filename);
                    resolver.delete(target, null, null);
                } catch (IOException | RuntimeException ignored) { /* Never remove an unverified row. */ }
            }
        }
    }

    private static String owned(ContentResolver resolver, Uri target, String pkg, boolean pending, String expected)
            throws IOException {
        String[] fields = {OpenableColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns._ID};
        try (Cursor c = resolver.query(target, fields, null, null, null)) {
            if (c == null || !c.moveToFirst() || !RELATIVE.equals(c.getString(1))
                    || !pkg.equals(c.getString(2)) || c.isNull(3) || c.getInt(3) != (pending ? 1 : 0)
                    || ContentUris.parseId(target) != c.getLong(4)) throw unavailable();
            String name = c.getString(0);
            if (!expected.equals(name) || c.moveToNext()) throw unavailable();
            return name;
        }
    }

    private static boolean validRow(Uri collection, Uri row) {
        try {
            long id = ContentUris.parseId(row);
            return id > 0 && row.equals(ContentUris.withAppendedId(collection, id));
        } catch (RuntimeException invalid) { return false; }
    }
    private static IOException unavailable() { return new IOException("Android could not verify this new Downloads copy."); }
    private static String hash(InputStream in) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new IOException("Export verification unavailable.", unavailable); }
        byte[] block = new byte[64 * 1024]; long length = 0;
        for (int n; (n = in.read(block)) != -1;) {
            PreviewText.cancelled();
            if (n <= 0 || n > ZipTextEditStage.MAX_ARCHIVE_BYTES - length) throw unavailable();
            digest.update(block, 0, n); length += n;
        }
        if (length <= 0) throw unavailable();
        StringBuilder hash = new StringBuilder(64);
        for (byte b : digest.digest()) hash.append(Character.forDigit((b >>> 4) & 15,16)).append(Character.forDigit(b & 15,16));
        return hash.toString();
    }
}
