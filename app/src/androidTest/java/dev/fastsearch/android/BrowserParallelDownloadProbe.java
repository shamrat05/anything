package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.util.Set;
import java.util.UUID;

/** Measures overlapping live range sockets using a fixed public sample and an isolated package. */
public final class BrowserParallelDownloadProbe extends Instrumentation {
    private static final String PKG = "com.callcraftstudio.anything.decodertest.fresh";
    private static final URI SOURCE = URI.create("https://samplelib.com/mp4/sample-30s.mp4");
    private static final long LENGTH = 21_657_943;
    private static final String SHA256 = "500afe4eeb535c5ecd1c205e18be8c3db97dce216088e57fdad8e08a3a4028c3";
    private boolean allowed;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        allowed = options != null && "public-fixture-parallel-download".equals(options.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        BrowserDirectDownload transfer = null;
        SharedPreferences options = null;
        boolean hadFast = false, wasFast = true;
        Integer originalRate = null;
        Uri saved = null;
        int code = Activity.RESULT_CANCELED;
        try {
            require(allowed && BuildConfig.DEBUG && PKG.equals(app.getPackageName())
                    && (PKG + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated test package");
            require(new BrowserDownloadCheckpoint(app).read() == null, "no other transfer in the QA slot");
            options = app.getSharedPreferences("browser-download-options", Context.MODE_PRIVATE);
            hadFast = options.contains("fastMode");
            wasFast = options.getBoolean("fastMode", true);
            if (options.contains("speedLimitKiB")) originalRate = options.getInt("speedLimitKiB", 0);
            require(options.edit().putBoolean("fastMode", true).putInt("speedLimitKiB", 1024).commit(),
                    "QA speed and range settings saved");

            String id = UUID.randomUUID().toString();
            String name = "Anything-range-fixture-" + id + ".mp4";
            transfer = new BrowserDirectDownload(app, SOURCE, name);
            transfer.attachCheckpoint(id, null);
            Field sockets = BrowserDirectDownload.class.getDeclaredField("partSockets");
            sockets.setAccessible(true);
            transfer.start();
            int peak = 0;
            long deadline = SystemClock.elapsedRealtime() + 110_000;
            while (!transfer.finished() && SystemClock.elapsedRealtime() < deadline) {
                synchronized (transfer) {
                    int connected = 0;
                    for (Object item : (Set<?>) sockets.get(transfer)) {
                        Socket socket = (Socket) item;
                        if (socket.isConnected() && !socket.isClosed()) connected++;
                    }
                    peak = Math.max(peak, connected);
                }
                SystemClock.sleep(25);
            }
            require(transfer.state() == BrowserDirectDownload.State.COMPLETE, "public transfer finished: " + transfer.message());
            saved = findOwnedDownload(app, name);
            require(peak >= 2, "at least two range connections overlapped");
            Field singleConnection = BrowserDirectDownload.class.getDeclaredField("useSingleConnection");
            singleConnection.setAccessible(true);
            require(!singleConnection.getBoolean(transfer), "the completed file did not fall back to a single connection");
            require(transfer.received() == LENGTH, "every expected source byte arrived");
            require(SHA256.equals(digest(app, saved, LENGTH)), "the published file equals the public fixture SHA-256");
            result.putString("stream", "PASS " + peak + " simultaneous HTTPS range sockets, " + LENGTH + " exact bytes\n");
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("stream", "FAIL parallel direct download\n" + trace);
        } finally {
            if (transfer != null && !transfer.finished()) transfer.cancel();
            if (saved != null) {
                app.getContentResolver().delete(saved, null, null);
                app.getSharedPreferences("browser-download-sources", Context.MODE_PRIVATE).edit()
                        .remove(saved.toString()).apply();
            }
            if (options != null) {
                SharedPreferences.Editor restore = options.edit();
                if (hadFast) restore.putBoolean("fastMode", wasFast);
                else restore.remove("fastMode");
                if (originalRate == null) restore.remove("speedLimitKiB");
                else restore.putInt("speedLimitKiB", originalRate);
                restore.commit();
            }
        }
        finish(code, result);
    }

    static Uri findOwnedDownload(Context app, String name) {
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] fields = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME};
        try (Cursor row = app.getContentResolver().query(collection, fields,
                MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{name}, null)) {
            require(row != null && row.moveToFirst() && app.getPackageName().equals(row.getString(1)),
                    "download query found the exact owned fixture");
            long id = row.getLong(0);
            require(id > 0 && !row.moveToNext(), "owned fixture has one persistent MediaStore row");
            return ContentUris.withAppendedId(collection, id);
        }
    }

    static String digest(Context app, Uri file, long length) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream input = app.getContentResolver().openInputStream(file)) {
            require(input != null, "published fixture opens for readback");
            byte[] buffer = new byte[64 * 1024];
            long total = 0;
            for (int count; (count = input.read(buffer)) != -1;) {
                total += count;
                require(total <= length, "published fixture has no extra bytes");
                sha.update(buffer, 0, count);
            }
            require(total == length, "readback contains the exact expected length");
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : sha.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return hex.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
