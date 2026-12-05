package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** App-private ledger and preference adapter for the managed transfer byte budget. */
final class BrowserDownloadDataSettings {
    private static final String OPTIONS = "browser-download-options";
    private static final String SCOPE = "downloadDataLimitScope";
    private static final String SIZE_MIB = "downloadDataLimitMiB";
    static final int MAX_MIB = 102_400;
    static final long MIB = 1024L * 1024;
    private static BrowserDownloadDataBudget budget;

    private BrowserDownloadDataSettings() {}

    static synchronized BrowserDownloadDataBudget budget(Context context) throws IOException {
        if (budget == null) {
            Context app = context.getApplicationContext();
            File record = new File(app.getNoBackupFilesDir(), "browser-download-usage.bin");
            BrowserDownloadDataBudget opened = new BrowserDownloadDataBudget(new Ledger(record), () -> get(app),
                    () -> LocalDate.now().toEpochDay());
            // If a v2 directory exists or its absence cannot be verified, retain all
            // per-job counters until queue recovery has enumerated the actual records.
            if (Files.notExists(app.getNoBackupFilesDir().toPath().resolve(
                    BrowserDownloadRecordStore.DIRECTORY), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                org.json.JSONObject checkpoint = new BrowserDownloadCheckpoint(app).readFields();
                opened.retainCheckpoint(checkpoint == null ? null : checkpoint.optString("id", null));
            }
            budget = opened;
        }
        return budget;
    }

    /** Queue startup only, after migration and before any worker can claim a slot. */
    static synchronized void retainQueueRecords(Context context, java.util.Set<String> validAndUnreadableIds)
            throws IOException {
        if (validAndUnreadableIds == null) throw new IOException("No verified queue recovery catalog.");
        // An unreadable row might still own a resumable job. Its reservation stays conservative.
        budget(context).retainCheckpoints(validAndUnreadableIds);
    }

    static BrowserDownloadDataBudget forTransfer(Context context) throws BrowserDownloadDataBudget.Unavailable {
        try {
            return budget(context);
        } catch (IOException failure) {
            throw new BrowserDownloadDataBudget.Unavailable(failure);
        }
    }

    static void flush(BrowserDownloadDataBudget current, String id, boolean finished) {
        if (current == null || id == null) return;
        try {
            current.flush(id, finished);
        } catch (IOException failure) {
            // The reservation is already on disk. Leave its conservative count on I/O failure.
            android.util.Log.w("BrowserDownload", "Could not settle download usage.", failure);
        }
    }

    static BrowserDownloadDataBudget.Limit get(Context context) {
        SharedPreferences options = context.getSharedPreferences(OPTIONS, Context.MODE_PRIVATE);
        BrowserDownloadDataBudget.Scope scope = BrowserDownloadDataBudget.Scope.valueOf(
                options.getString(SCOPE, BrowserDownloadDataBudget.Scope.OFF.name()));
        int size = options.getInt(SIZE_MIB, 0);
        if (size < 0 || size > MAX_MIB) throw new IllegalArgumentException("Invalid download limit size");
        return new BrowserDownloadDataBudget.Limit(scope, size * MIB);
    }

    static boolean save(Context context, BrowserDownloadDataBudget.Scope scope, int sizeMiB) {
        if (scope == null || sizeMiB > MAX_MIB || sizeMiB < (scope == BrowserDownloadDataBudget.Scope.OFF ? 0 : 1))
            throw new IllegalArgumentException("Invalid download limit size");
        return context.getSharedPreferences(OPTIONS, Context.MODE_PRIVATE).edit().putString(SCOPE, scope.name())
                .putInt(SIZE_MIB, sizeMiB).commit();
    }

    private static final class Ledger implements BrowserDownloadDataBudget.Store {
        private static final int MAGIC = 0x41444231;
        private static final long MAX_RECORD_BYTES = 64 * 1024;
        private final AtomicFile record;

        Ledger(File location) { record = new AtomicFile(location); }

        @Override public BrowserDownloadDataBudget.Snapshot read() throws IOException {
            FileInputStream file;
            try { file = record.openRead(); }
            catch (FileNotFoundException missing) {
                if (Files.notExists(record.getBaseFile().toPath())) return null;
                throw missing;
            }
            try (DataInputStream data = new DataInputStream(file)) {
                if (file.getChannel().size() > MAX_RECORD_BYTES || data.readInt() != MAGIC)
                    throw new IOException("Invalid download usage record.");
                long day = data.readLong(), daily = data.readLong();
                int count = data.readInt();
                if (count < 0 || count > BrowserDownloadDataBudget.MAX_LIVE_JOBS)
                    throw new IOException("Invalid download usage record.");
                Map<String, Long> jobs = new HashMap<>();
                for (int i = 0; i < count; i++) {
                    String id = data.readUTF();
                    if (!BrowserDownloadCheckpoint.validId(id) || jobs.put(id, data.readLong()) != null)
                        throw new IOException("Invalid download usage record.");
                }
                if (data.read() != -1) throw new IOException("Invalid download usage record.");
                try { return new BrowserDownloadDataBudget.Snapshot(day, daily, jobs); }
                catch (IllegalArgumentException invalid) { throw new IOException("Invalid download usage record.", invalid); }
            }
        }

        @Override public void write(BrowserDownloadDataBudget.Snapshot snapshot) throws IOException {
            FileOutputStream file = record.startWrite();
            try {
                DataOutputStream data = new DataOutputStream(file);
                data.writeInt(MAGIC);
                data.writeLong(snapshot.day);
                data.writeLong(snapshot.daily);
                data.writeInt(snapshot.jobs.size());
                for (Map.Entry<String, Long> row : snapshot.jobs.entrySet()) {
                    if (!BrowserDownloadCheckpoint.validId(row.getKey())) throw new IOException("Invalid download usage ID.");
                    data.writeUTF(row.getKey());
                    data.writeLong(row.getValue());
                }
                data.flush();
                file.getFD().sync();
                record.finishWrite(file);
            } catch (IOException | RuntimeException failed) {
                record.failWrite(file);
                throw failed;
            }
            // A platform implementation can log a failed final rename without throwing.
            BrowserDownloadDataBudget.Snapshot committed = read();
            if (committed == null || committed.day != snapshot.day || committed.daily != snapshot.daily
                    || !committed.jobs.equals(snapshot.jobs)) throw new IOException("Could not persist download usage.");
        }
    }
}
