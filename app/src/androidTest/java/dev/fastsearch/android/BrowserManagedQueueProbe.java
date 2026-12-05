package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Explicitly guarded, two-process Android record and dispatcher acceptance.
 * Uses only QA-private metadata and memory; never launches a transfer or opens a socket.
 */
public final class BrowserManagedQueueProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String TOKEN = "synthetic-managed-queue-recovery";
    private static final String MARKER = "managed-queue-probe-fixture-v1.json";
    private static final String LEGACY = "a82a4444-1111-4222-8333-000000000001";
    private static final String LEGACY_NAME = "queue-probe-legacy.mp4";
    private static final String HLS_NAME = "queue-probe-vod.mp4";
    private static final String DIRECT_NAME = "queue-probe-new.mp4";
    private static final URI SOURCE = URI.create("https://www.example.com/anything-queue-probe/");
    private static final URI LEGACY_LINK = SOURCE.resolve("legacy.mp4");
    private static final URI DIRECT_LINK = SOURCE.resolve("new.mp4");
    private static final URI HLS_LINK = SOURCE.resolve("fixture.m3u8");
    private static final byte[] PREFIX = {17, 36, 49, 72};
    private static final byte[] WITH_UNCOMMITTED_TAIL = {17, 36, 49, 72, 87, 98, 106};
    private static final int LEGACY_USAGE = 11, HLS_USAGE = 17, DIRECT_USAGE = 23;
    private static final String HLS = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:1\n"
            + "#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n"
            + "#EXTINF:1.0,\nclip00.ts\n#EXTINF:1.0,\nclip01.ts\n#EXT-X-ENDLIST\n";
    private boolean authorized;
    private String phase;
    private int checks;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        authorized = arguments != null && TOKEN.equals(arguments.getString("guard"));
        phase = arguments == null ? null : arguments.getString("phase");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context app = getTargetContext().getApplicationContext();
            require(authorized && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "exact isolated QA application, test UID and explicit fixture guard");
            require("seed".equals(phase) || "verify".equals(phase), "explicit seed or verify phase");
            require(BrowserDownloadService.managedPreviewAvailable(app)
                    && BrowserDownloadService.managedJobs().isEmpty()
                    && BrowserDownloadService.current() == null, "no interactive queue or service is active");
            if ("seed".equals(phase)) seed(app); else verify(app);
            result.putString("stream", "\nPASS " + checks + " Android managed queue " + phase
                    + " checks (private records and in-memory fixtures; no network)\n");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            // Never report contents of arbitrary records or filesystem/network exception strings.
            String detail = error instanceof AssertionError ? ": " + error.getMessage() : "";
            result.putString("stream", "\nFAIL after " + checks + " managed queue checks: "
                    + error.getClass().getSimpleName() + detail + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void seed(Context app) throws Exception {
        Path root = app.getNoBackupFilesDir().toPath();
        for (String name : new String[]{MARKER, "browser-transfer-v1", BrowserDownloadRecordStore.DIRECTORY,
                "browser-managed-queue-order-v1.json", "browser-managed-queue-order-v1.json.bak",
                "browser-managed-queue-order-v1.json.new", "browser-download-usage.bin",
                "browser-download-usage.bin.bak", "browser-download-usage.bin.new"}) {
            require(Files.notExists(root.resolve(name), LinkOption.NOFOLLOW_LINKS),
                    "seed accepts only fresh QA download storage");
        }

        BrowserDownloadCheckpoint legacy = new BrowserDownloadCheckpoint(app);
        legacy.save(LEGACY, LEGACY_LINK, SOURCE, LEGACY_NAME, null, false,
                new BrowserDownloadProtocol.Identity(32, "\"qa-probe-stable-v1\""),
                PREFIX.length, 0, false, false, new BrowserDownloadDestination.Location("", false),
                0, new BrowserTransferConditions(app, true, 20, true), 0);
        File path = legacy.createStage(LEGACY);
        writeOwned(path.toPath(), WITH_UNCOMMITTED_TAIL, false);
        require(path.length() == WITH_UNCOMMITTED_TAIL.length, "legacy fixture contains a non-durable tail");
        BrowserDownloadDataBudget meter = BrowserDownloadDataSettings.budget(app);
        meter(meter, LEGACY, LEGACY_USAGE);

        BrowserManagedQueueRuntime queue = BrowserManagedQueueRuntime.open(app);
        require(queue.jobs().size() == 1 && queue.find(LEGACY) == queue.jobs().get(0),
                "legacy checkpoint migrated once into the runtime");
        require(legacy.readLegacyEncoded() == null, "legacy metadata retired after verified migration");
        require(matchesPrefix(path.toPath()), "restore only kept the durable prefix");

        BrowserHlsPlan.Playlist plan = BrowserHlsPlan.parseEntry(HLS_LINK, HLS.getBytes(StandardCharsets.UTF_8));
        require(!plan.isMaster() && plan.segments.size() == 2, "synthetic HLS plan is finite");
        BrowserDownloadService.Job hls = queue.admit(null, new BrowserHlsJob(app, plan, HLS_NAME, null), SOURCE);
        BrowserDownloadService.Job direct = queue.admit(new BrowserDirectDownload(app, DIRECT_LINK, DIRECT_NAME),
                null, SOURCE);
        List<BrowserDownloadService.Job> jobs = queue.jobs();
        require(jobs.size() == 3 && jobs.get(0).id.equals(LEGACY) && jobs.get(1) == hls && jobs.get(2) == direct,
                "mixed managed jobs are recorded in FIFO order");
        require(!LEGACY.equals(hls.id) && !LEGACY.equals(direct.id) && !hls.id.equals(direct.id),
                "legacy, HLS and direct records have distinct stable identities");
        meter(meter, hls.id, HLS_USAGE);
        meter(meter, direct.id, DIRECT_USAGE);
        require(queue.statusLabel(hls) == R.string.browser_managed_queue_state_queued
                && queue.statusLabel(direct) == R.string.browser_managed_queue_state_queued,
                "new HLS and direct jobs are displayed as queued");
        queue.pauseAll();
        requireIdle(jobs);
        require(queue.statusLabel(hls) == R.string.browser_managed_queue_state_paused
                && queue.statusLabel(direct) == R.string.browser_managed_queue_state_paused,
                "bulk pause displays both pending jobs as paused");
        queue.resumeAll();
        require(queue.statusLabel(hls) == R.string.browser_managed_queue_state_queued
                && queue.statusLabel(direct) == R.string.browser_managed_queue_state_queued,
                "bulk resume makes both pending jobs queued without starting a worker");
        queue.pauseAll();

        JSONObject marker = new JSONObject().put("version", 1).put("pid", android.os.Process.myPid())
                .put("legacy", LEGACY).put("hls", hls.id).put("direct", direct.id);
        writeOwned(root.resolve(MARKER), marker.toString().getBytes(StandardCharsets.UTF_8), true);
    }

    private void verify(Context app) throws Exception {
        Path markerPath = app.getNoBackupFilesDir().toPath().resolve(MARKER);
        require(Files.isRegularFile(markerPath, LinkOption.NOFOLLOW_LINKS)
                && Files.size(markerPath) <= 1024, "seed marker exists in the exact QA-private location");
        JSONObject marker = new JSONObject(new String(Files.readAllBytes(markerPath), StandardCharsets.UTF_8));
        String hlsId = marker.getString("hls"), directId = marker.getString("direct");
        require(marker.getInt("version") == 1 && marker.getInt("pid") != android.os.Process.myPid()
                && LEGACY.equals(marker.getString("legacy")) && BrowserDownloadCheckpoint.validId(hlsId)
                && BrowserDownloadCheckpoint.validId(directId)
                && !hlsId.equals(directId) && !LEGACY.equals(hlsId) && !LEGACY.equals(directId),
                "verify runs in a fresh process for exactly the seeded fixture IDs");

        BrowserManagedQueueRuntime queue = BrowserManagedQueueRuntime.open(app);
        List<BrowserDownloadService.Job> jobs = queue.jobs();
        require(jobs.size() == 3 && jobs.get(0).id.equals(LEGACY) && jobs.get(1).id.equals(hlsId)
                && jobs.get(2).id.equals(directId), "cold recovery keeps exact identities and FIFO order");
        require(jobs.get(0).direct != null && LEGACY_NAME.equals(jobs.get(0).name())
                && jobs.get(1).hls != null && HLS_NAME.equals(jobs.get(1).name())
                && jobs.get(2).direct != null && DIRECT_NAME.equals(jobs.get(2).name()),
                "restored rows retain the correct type and fixture name");
        for (BrowserDownloadService.Job job : jobs) require(job.paused(), "restored engine is paused");
        require(jobs.get(0).bytes() == PREFIX.length && jobs.get(0).total() == 32
                && jobs.get(1).progress() == 0 && jobs.get(2).bytes() == 0,
                "only the committed legacy part has progress");
        requireIdle(jobs);

        BrowserManagedDownloadRecords records = new BrowserManagedDownloadRecords(app,
                BrowserDownloadQueuePolicy.MAX_LIVE_JOBS);
        require(records.migrateLegacy() == null, "migration remains complete after process exit");
        BrowserManagedDownloadRecords.Catalog catalog = records.catalog();
        require(catalog.rejectedIds.isEmpty() && catalog.validIds.size() == 3
                && catalog.validIds.containsAll(Arrays.asList(LEGACY, hlsId, directId)),
                "all three v2 records are valid");
        JSONObject directFields = records.readFields(LEGACY), hlsFields = records.readFields(hlsId);
        require(directFields.getBoolean("wifiOnly") && directFields.getBoolean("startOnCharger")
                && directFields.getInt("minimumBattery") == 20,
                "Wi-Fi, charger and battery conditions survive restart");
        require("hls".equals(hlsFields.getString("kind"))
                && hlsFields.getJSONObject("video").getInt("segments") == 0,
                "HLS playlist and zero boundary are preserved");
        BrowserDownloadCheckpoint owner = records.checkpoint(LEGACY);
        require(matchesPrefix(owner.stage(LEGACY).toPath()), "legacy committed stage survives cold recovery unchanged");
        wrongOwner(() -> owner.stage(hlsId, "-video"));
        wrongOwner(() -> owner.createStage(directId));
        wrongOwner(() -> owner.clear(hlsId));
        require(records.readFields(hlsId) != null && records.readFields(directId) != null,
                "mismatched owner operations cannot alter another queued metadata record");

        BrowserDownloadDataBudget meter = BrowserDownloadDataSettings.budget(app);
        require(meter.jobBytes(LEGACY) == LEGACY_USAGE && meter.jobBytes(hlsId) == HLS_USAGE
                && meter.jobBytes(directId) == DIRECT_USAGE,
                "all per-job usage counts survive cold recovery");
        verifyDispatcher(LEGACY, hlsId, directId);
        requireIdle(jobs);
    }

    private void verifyDispatcher(String first, String second, String third) throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1), releaseSecond = new CountDownLatch(1);
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        try (BrowserManagedDownloadDispatch.Slot a = BrowserManagedDownloadDispatch.reserve(first, 2);
             BrowserManagedDownloadDispatch.Slot b = BrowserManagedDownloadDispatch.reserve(second, 2)) {
            require(a != null && b != null, "reserve two distinct job IDs");
            require(!a.launch(second, () -> { throw new AssertionError("wrong owner ran"); }),
                    "a different ID cannot consume a reservation");
            require(a.launch(first, () -> worker(started, releaseFirst, workerError))
                    && b.launch(second, () -> worker(started, releaseSecond, workerError)),
                    "both synthetic workers launch without using transfer engines");
            require(started.await(8, TimeUnit.SECONDS), "both workers actually overlap");
            reservationDenied(first, 3, "duplicate reservation is refused");
            reservationDenied(third, 2, "over-limit reservation is refused");
            a.close();
            require(BrowserManagedDownloadDispatch.isReserved(first), "closing controller does not release running work");
            releaseFirst.countDown();
            await(() -> !BrowserManagedDownloadDispatch.isReserved(first));
            require(BrowserManagedDownloadDispatch.isReserved(second), "lower limit cannot evict the remaining worker");
            reservationDenied(third, 1, "lower limit blocks a third job while the remaining worker finishes");
            try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(third, 2)) {
                require(c != null, "third job gets a free slot after one worker settles");
            }
            require(!BrowserManagedDownloadDispatch.isReserved(third), "unused reservation closes cleanly");
            releaseSecond.countDown();
            await(() -> !BrowserManagedDownloadDispatch.isReserved(second));
            require(workerError.get() == null, "both no-network workers stopped cleanly");
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            await(() -> !BrowserManagedDownloadDispatch.isReserved(first)
                    && !BrowserManagedDownloadDispatch.isReserved(second)
                    && !BrowserManagedDownloadDispatch.isReserved(third));
        }
    }

    private static void worker(CountDownLatch started, CountDownLatch release, AtomicReference<Throwable> failure) {
        started.countDown();
        try {
            if (!release.await(30, TimeUnit.SECONDS)) throw new AssertionError("worker latch timed out");
        } catch (Throwable problem) {
            failure.compareAndSet(null, problem);
            if (problem instanceof InterruptedException) Thread.currentThread().interrupt();
        }
    }

    private void reservationDenied(String id, int limit, String message) {
        try (BrowserManagedDownloadDispatch.Slot unexpected = BrowserManagedDownloadDispatch.reserve(id, limit)) {
            require(unexpected == null, message);
        }
    }

    private static boolean matchesPrefix(Path stage) throws IOException {
        return Files.isRegularFile(stage, LinkOption.NOFOLLOW_LINKS) && Files.size(stage) == PREFIX.length
                && Arrays.equals(Files.readAllBytes(stage), PREFIX);
    }

    private void requireIdle(List<BrowserDownloadService.Job> jobs) {
        for (BrowserDownloadService.Job job : jobs) {
            require(!BrowserManagedDownloadDispatch.isReserved(job.id), "no transfer was started for a fixture");
        }
    }

    private void meter(BrowserDownloadDataBudget meter, String id, int count) throws IOException {
        try (InputStream payload = meter.meter(id, new ByteArrayInputStream(new byte[count]), () -> {})) {
            require(payload.read(new byte[count]) == count, "record only memory fixture usage");
        }
        meter.flush(id, false);
        require(meter.jobBytes(id) == count, "fixture usage was saved exactly");
    }

    private void await(BooleanSupplier settled) {
        long deadline = SystemClock.elapsedRealtime() + 8_000;
        while (!settled.getAsBoolean() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20);
        require(settled.getAsBoolean(), "dispatcher releases reserved workers");
    }

    private static void writeOwned(Path path, byte[] value, boolean create) throws IOException {
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS,
                create ? StandardOpenOption.CREATE_NEW : StandardOpenOption.TRUNCATE_EXISTING)) {
            ByteBuffer bytes = ByteBuffer.wrap(value);
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
    }

    private void wrongOwner(Fixture operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("mismatched checkpoint owner was not rejected");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
    }

    private void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
        checks++;
    }

    @FunctionalInterface
    private interface Fixture { void run() throws Exception; }
}
