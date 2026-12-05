package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.UUID;

/** One licensed public fixture and a human-controlled Wi-Fi interruption on the isolated Realme build. */
public final class BrowserWifiRealmeProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.wifiqa.fresh";
    private static final String GUARD = "realme-wifi-only-sample-30s";
    private static final URI SOURCE = URI.create("https://samplelib.com/mp4/sample-30s.mp4");
    private static final String ETAG = "\"c1ff7c6fc2229882a9e5bda11d0b23cd-3\"";
    private static final long LENGTH = 21_657_943L;
    private static final String SHA256 = "500afe4eeb535c5ecd1c205e18be8c3db97dce216088e57fdad8e08a3a4028c3";
    private static final long MIN_PREFIX = 4L * 1024 * 1024;
    private static final int PREFIX_PROOF_BYTES = 64 * 1024;
    private static final int LIMIT_MIB = 24;
    private static final int RATE_KIB = 512;
    private static final String LIMIT_SCOPE = "downloadDataLimitScope";
    private static final String LIMIT_SIZE = "downloadDataLimitMiB";
    private static final String FOLDER = "Anything-Wifi-QA";

    private boolean authorized;
    private String phase = "setup";
    private Context app;
    private ConnectivityManager connectivity;
    private BrowserDirectDownload job;
    private BrowserDownloadCheckpoint store;
    private SharedPreferences preferences;
    private boolean limitChanged, radioSetupEntered;
    private String originalScope, fixtureId, fixtureName;
    private Integer originalSize;
    private long firstOffset, heldOffset, firstResumed;
    private boolean evidencePassed;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        authorized = arguments != null && GUARD.equals(arguments.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Throwable failure = null;
        try {
            app = getTargetContext().getApplicationContext();
            require(authorized && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                    && "RMX3741".equalsIgnoreCase(Build.MODEL) && QA.equals(app.getPackageName())
                    && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "exact Realme, QA app, test identity and approved fixture guard");
            radioSetupEntered = true;
            connectivity = app.getSystemService(ConnectivityManager.class);
            require(connectivity != null, "connectivity manager available");
            require(wifiReady(), "start with airplane mode on and re-enable validated Wi-Fi only");
            assertRadioGuard();
            require(BrowserDownloadService.current() == null && BrowserDownloadService.managedJobs().isEmpty(),
                    "no app transfer is active");
            store = new BrowserDownloadCheckpoint(app);
            require(store.readLegacyEncoded() == null
                    && Files.notExists(app.getNoBackupFilesDir().toPath().resolve(BrowserDownloadRecordStore.DIRECTORY),
                    LinkOption.NOFOLLOW_LINKS), "isolated standalone download storage is clear");
            configureBoundedFixture();
            runFixture();
            evidencePassed = true;
        } catch (Throwable problem) {
            failure = problem;
        } finally {
            try {
                cleanup();
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            if (radioSetupEntered) emit("RESTORE_RADIOS", "Restore your original radio settings when ready.");
        }
        if (failure == null && evidencePassed) {
            result.putString("stream", "\nPASS live Realme Wi-Fi recovery; durable before="
                    + firstOffset + ", held=" + heldOffset + ", resumed=" + firstResumed
                    + ", published bytes=" + LENGTH + ", SHA-256=" + SHA256
                    + ", cellular disabled throughout, owned fixture removed\n");
        } else {
            String detail = failure instanceof AssertionError ? ": " + failure.getMessage() : "";
            result.putString("stream", "\nFAIL Realme Wi-Fi probe during " + phase + ": "
                    + (failure == null ? "no acceptance result" : failure.getClass().getSimpleName()) + detail
                    + (failure != null && failure.getSuppressed().length > 0 ? "; cleanup also needs review" : "") + "\n");
        }
        finish(failure == null && evidencePassed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void configureBoundedFixture() throws Exception {
        preferences = app.getSharedPreferences("browser-download-options", Context.MODE_PRIVATE);
        require(!BrowserTransferRate.shared(app) && !preferences.getBoolean("restartNonResumable", false)
                && !BrowserDownloadDestination.removeOnCompletion(app),
                "use unchanged QA defaults for speed, nonresumable restarts and completion history");
        originalScope = preferences.getString(LIMIT_SCOPE, null);
        originalSize = preferences.contains(LIMIT_SIZE) ? preferences.getInt(LIMIT_SIZE, 0) : null;
        limitChanged = true;
        require(BrowserDownloadDataSettings.save(app, BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD, LIMIT_MIB),
                "cap this disposable QA job at 24 MiB, including overlap and retries");
        fixtureId = UUID.randomUUID().toString();
        fixtureName = "Anything-wifi-recovery-" + fixtureId + ".mp4";
        require(ownedResult() == null, "no existing owned publication has this unique name");
        // A past retry marker selects the engine's actual single-socket path without
        // touching system settings or the app's fast mode preference. No bytes saved yet.
        store.save(fixtureId, SOURCE, null, fixtureName, null, false, null, 0,
                Math.max(1L, System.currentTimeMillis() - 1_000L), false, false,
                new BrowserDownloadDestination.Location(FOLDER, false), RATE_KIB,
                new BrowserTransferConditions(app, true, 0, false), 0);
        BrowserDownloadCheckpoint.Saved saved = store.read();
        require(saved != null && fixtureId.equals(saved.id) && saved.wifiOnly && saved.offset == 0
                && saved.rate == RATE_KIB, "seed exactly one zero-byte Wi-Fi-only job");
        job = BrowserDirectDownload.restore(app, store, saved);
        require(job != null && job.state() == BrowserDirectDownload.State.PAUSED,
                "restored direct engine is ready without opening a socket");
    }

    private void runFixture() throws Exception {
        require(wifiReady(), "validated direct Wi-Fi ready before starting the sample");
        assertRadioGuard();
        phase = "initial Wi-Fi transfer";
        job.start();
        waitFor(35_000, "durable progress on the verified sample", () -> {
            requireHealthyProgress(-1);
            if (job.total() > 0) require(job.total() == LENGTH, "no unapproved replacement length");
            if (job.received() < MIN_PREFIX) return false;
            JSONObject fields = committedRecord();
            if (fields == null || fields.optLong("offset", 0) < MIN_PREFIX) return false;
            firstOffset = checkRecord(fields);
            return true;
        });
        require(wifiReady() && !job.finished() && firstOffset <= LENGTH / 2,
                "prompt only after a durable prefix and with time left to interrupt");
        byte[] prefixProof = prefixHash(store.stage(fixtureId).toPath());
        phase = "Wi-Fi removal and hold";
        emit("WIFI_OFF_NOW", "Turn Wi-Fi OFF now. Keep airplane mode ON. Wait for the next marker.");
        waitFor(22_000, "observed removal of the Wi-Fi route", () -> {
            requireHealthyProgress(firstOffset);
            return !hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        });
        waitFor(15_000, "download explicitly waiting for Wi-Fi", () -> {
            requireHealthyProgress(firstOffset);
            return BrowserTransferConditions.WAIT_WIFI.equals(job.message());
        });
        long held = job.received();
        JSONObject heldRecord = committedRecord();
        require(heldRecord != null, "held transfer still has the exact checkpoint");
        heldOffset = checkRecord(heldRecord);
        require(held >= heldOffset && heldOffset >= firstOffset && held < LENGTH,
                "the interrupted transfer retains a nonzero durable prefix");
        require(MessageDigest.isEqual(prefixProof, prefixHash(store.stage(fixtureId).toPath())),
                "already committed prefix bytes do not change during route loss");

        long until = SystemClock.elapsedRealtime() + 3_000;
        do {
            assertRadioGuard();
            require(!hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && BrowserTransferConditions.WAIT_WIFI.equals(job.message())
                    && job.received() == held && !job.finished(),
                    "progress remains stable with Wi-Fi unavailable");
            SystemClock.sleep(200);
        } while (SystemClock.elapsedRealtime() < until);

        phase = "Wi-Fi reconnect and resume";
        emit("WIFI_ON_NOW", "Turn Wi-Fi ON now. Leave airplane mode ON while it reconnects.");
        waitFor(30_000, "validated Wi-Fi returns", () -> {
            require(job.received() >= held && (!job.finished() || job.state() == BrowserDirectDownload.State.COMPLETE),
                    "the same job keeps the interrupted prefix as Wi-Fi returns");
            return wifiReady();
        });
        waitFor(50_000, "progress beyond the interrupted offset without a reset", () -> {
            require(job.received() >= held, "resume never reset to zero");
            if (job.finished()) require(job.state() == BrowserDirectDownload.State.COMPLETE,
                    "the resumed fixture did not fail");
            if (job.received() <= held) return false;
            firstResumed = job.received();
            return true;
        });
        waitFor(70_000, "complete exact sample", () -> {
            require(job.received() >= held, "progress remained above the held offset");
            return job.finished();
        });
        require(job.state() == BrowserDirectDownload.State.COMPLETE && job.received() == LENGTH
                && job.total() == LENGTH && firstResumed > held,
                "same download completes after the real Wi-Fi reconnection");
        phase = "owned output readback";
        Uri published = ownedResult();
        require(published != null, "one exact owned result exists in the isolated Downloads folder");
        require(SHA256.equals(BrowserParallelDownloadProbe.digest(app, published, LENGTH)),
                "final byte count and SHA-256 match the authorized fixture");
        assertRadioGuard();
    }

    private void requireHealthyProgress(long minimum) {
        BrowserDirectDownload.State state = job.state();
        require(!job.finished() && state != BrowserDirectDownload.State.PAUSED && job.received() >= minimum,
                "same live fixture is still resumable above the required offset");
    }

    private long checkRecord(JSONObject fields) throws Exception {
        long offset = fields.getLong("offset");
        require(fixtureId.equals(fields.getString("id")) && fields.getBoolean("wifiOnly")
                && fields.getLong("length") == LENGTH && ETAG.equals(fields.getString("etag"))
                && BrowserDownloadProtocol.strong(fields.getString("etag"))
                && offset >= MIN_PREFIX && offset < LENGTH, "checkpoint matches the pinned strong validator and Wi-Fi route");
        return offset;
    }

    private JSONObject committedRecord() throws Exception {
        Path record = app.getNoBackupFilesDir().toPath().resolve("browser-transfer-v1").resolve("current.json");
        // Read only the atomically published base file while the worker is active.
        // AtomicFile.openRead() is deliberately avoided because it may recover sidecars.
        if (Files.notExists(record, LinkOption.NOFOLLOW_LINKS)) return null;
        require(Files.isRegularFile(record, LinkOption.NOFOLLOW_LINKS), "checkpoint is a regular private file");
        try (InputStream input = Files.newInputStream(record, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] bytes = new byte[512];
            for (int count; (count = input.read(bytes)) != -1;) {
                require(count > 0 && out.size() + count <= 8192, "bounded read of the fixture checkpoint");
                out.write(bytes, 0, count);
            }
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static byte[] prefixHash(Path stage) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(stage, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = new byte[4096];
            for (int left = PREFIX_PROOF_BYTES; left > 0;) {
                int read = input.read(bytes, 0, Math.min(bytes.length, left));
                if (read <= 0) throw new IOException("Durable test prefix unavailable.");
                sha.update(bytes, 0, read);
                left -= read;
            }
        }
        return sha.digest();
    }

    private boolean wifiReady() {
        Network active = connectivity.getActiveNetwork();
        NetworkCapabilities route = active == null ? null : connectivity.getNetworkCapabilities(active);
        return route != null && route.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && !route.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                && route.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    private boolean hasTransport(int transport) {
        for (Network network : connectivity.getAllNetworks()) {
            NetworkCapabilities capabilities = connectivity.getNetworkCapabilities(network);
            if (capabilities != null && capabilities.hasTransport(transport)) return true;
        }
        return false;
    }

    private void assertRadioGuard() {
        require(Settings.Global.getInt(app.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) == 1
                && !hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                && !hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                "keep airplane mode ON with no cellular or VPN route for the entire probe");
        if (limitChanged) require("EACH_DOWNLOAD".equals(preferences.getString(LIMIT_SCOPE, null))
                && preferences.getInt(LIMIT_SIZE, 0) == LIMIT_MIB, "QA payload cap remained enabled");
    }

    private void waitFor(long timeout, String description, FixtureCondition condition) throws Exception {
        long until = SystemClock.elapsedRealtime() + timeout;
        do {
            assertRadioGuard();
            if (condition.ready()) return;
            SystemClock.sleep(200);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("timed out waiting for " + description);
    }

    private Uri ownedResult() throws IOException {
        if (fixtureName == null) return null;
        Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] columns = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING};
        try (Cursor row = app.getContentResolver().query(collection, columns,
                MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{fixtureName}, null)) {
            if (row == null) throw new IOException("Could not query the isolated fixture.");
            if (!row.moveToFirst()) return null;
            long id = row.getLong(0);
            if (id <= 0 || !QA.equals(row.getString(1))
                    || !("Download/" + FOLDER + "/").equals(row.getString(2))
                    || row.getInt(3) != 0 || row.moveToNext()) {
                throw new IOException("Could not prove exact ownership of the published fixture.");
            }
            return ContentUris.withAppendedId(collection, id);
        }
    }

    private void cleanup() throws Exception {
        try {
            if (job != null) {
                if (!job.finished()) job.cancel();
                long until = SystemClock.elapsedRealtime() + 15_000;
                while (!job.finished() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100);
                require(job.finished(), "fixture worker stopped before cleanup");
            }
            if (fixtureId != null) {
                Uri publication = ownedResult();
                if (publication != null) {
                    require(app.getContentResolver().delete(publication, null, null) == 1,
                            "removed exactly the app-owned fixture");
                    require(app.getSharedPreferences("browser-download-sources", Context.MODE_PRIVATE)
                            .edit().remove(publication.toString()).commit(),
                            "removed only the synthetic result's source metadata");
                }
                if (store != null) {
                    BrowserDownloadCheckpoint.Saved remaining = store.read();
                    if (remaining != null && fixtureId.equals(remaining.id) && fixtureName.equals(remaining.name))
                        store.clear(fixtureId);
                }
            }
        } finally {
            if (limitChanged) {
                SharedPreferences.Editor restore = preferences.edit();
                if (originalScope == null) restore.remove(LIMIT_SCOPE);
                else restore.putString(LIMIT_SCOPE, originalScope);
                if (originalSize == null) restore.remove(LIMIT_SIZE);
                else restore.putInt(LIMIT_SIZE, originalSize);
                require(restore.commit(), "isolated app budget settings restored");
            }
        }
    }

    private void emit(String gate, String message) {
        Bundle status = new Bundle();
        status.putString("wifi_gate", gate);
        status.putString("stream", "\n" + gate + ": " + message + "\n");
        sendStatus(1, status);
    }

    private void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }

    @FunctionalInterface
    private interface FixtureCondition { boolean ready() throws Exception; }
}
