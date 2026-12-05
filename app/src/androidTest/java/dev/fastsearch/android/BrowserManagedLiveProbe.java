package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** One live mixed-queue fixture run through real public TLS, dispatch, pacing and publication. */
public final class BrowserManagedLiveProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.managedliveqa.fresh";
    private static final String QA_RETRY = "com.callcraftstudio.anything.managedliveqa.retry";
    private static final String QA_SETTLEMENT = "com.callcraftstudio.anything.managedliveqa.settlement";
    private static final String GUARD = "realme-managed-live-pinned-v1";
    private static final URI A = URI.create("https://samplelib.com/mp4/sample-15s.mp4");
    private static final URI B = URI.create("https://test-streams.mux.dev/x36xhzz/url_2/193039199_mp4_h264_aac_ld_7.m3u8");
    private static final URI C = URI.create("https://samplelib.com/mp4/sample-5s.mp4");
    private static final long A_BYTES = 11_916_526L, C_BYTES = 2_848_208L, TS_BYTES = 22_418_060L;
    private static final long DURATION_US = 634_634_000L;
    private static final String A_SHA = "b0e9bdf0f8b8f589114fc9fcfd574e5233a219e826c97d6f00684079e140bdfc";
    private static final String B_SHA = "65877c925f22abb0353e92d91a1026168a41871a75b2dac7c11594d821533417";
    private static final String C_SHA = "05bd857af7f70bf51b6aac1144046973bf3325c9101a554bc27dc9607dbbd8f5";
    private static final int RATE = 512, BUDGET_MIB = 42;
    private static final long BUDGET_BYTES = ((long) BUDGET_MIB) << 20;
    private static final long OUTPUT_MAX_MS = 180_000L, TRANSFER_IDLE_MS = 30_000L, FINALIZE_IDLE_MS = 60_000L;
    private static final String FOLDER = "Anything-Managed-Live-QA";
    private static final String[] OPTION_KEYS = {"managedQueuePreview", "managedQueueLimit", "speedLimitKiB",
            "sharedSpeedLimit", "downloadDataLimitScope", "downloadDataLimitMiB", "fastMode", "folder", "catalog",
            "downloadResultWindow", "retryTransferConnections", "restartNonResumable", BrowserTransferConditions.WIFI_OPTION};
    private static final Uri DOWNLOADS = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<BrowserDownloadService.Job> ownedJobs = new ArrayList<>();
    private final Map<URI, Pin> pins = new LinkedHashMap<>();
    private final Map<String, Object> old = new LinkedHashMap<>();
    private final java.util.Set<URI> confirmedSegments = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicInteger connectAttempts = new java.util.concurrent.atomic.AtomicInteger();
    private Context app;
    private Activity browser;
    private SharedPreferences options;
    private ConnectivityManager networks;
    private NotificationManager notifications;
    private BrowserDownloadDataBudget ledger;
    private AutoCloseable validation;
    private boolean authorized, changed;
    private String target, stem, stage = "QA guard";
    private BrowserDownloadService.Job a, b, c;
    private double individualRate, sharedRate;
    private boolean capComparisonConclusive;
    private long measuredBytes;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        authorized = arguments != null && GUARD.equals(arguments.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Throwable failure = null;
        Bundle result = new Bundle();
        try {
            runFixture();
        } catch (Throwable problem) {
            failure = problem;
        } finally {
            try { clean(); }
            catch (Throwable problem) {
                if (failure == null) failure = problem; else failure.addSuppressed(problem);
            }
        }
        result.putString("stream", failure == null ? String.format(java.util.Locale.ROOT,
                "\nPASS Realme live mixed queue, exact notification routes, three outputs; individual %.1f KiB/s, shared %.1f KiB/s; live cap comparison %s; ledger %d bytes.\n",
                individualRate, sharedRate, capComparisonConclusive ? "PASS" : "INCONCLUSIVE (network-limited observation)", measuredBytes)
                : "\nFAIL Realme managed live at " + stage + ": " + failure.getClass().getSimpleName()
                + (failure instanceof AssertionError ? ": " + failure.getMessage() : "")
                + (failure.getSuppressed().length > 0 ? "; cleanup also needs review" : "")
                + (individualRate > 0 ? String.format(java.util.Locale.ROOT,
                "; per-job baseline %.1f KiB/s, shared observed %.1f KiB/s", individualRate, sharedRate) : "") + "\n");
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void runFixture() throws Exception {
        app = getTargetContext().getApplicationContext();
        target = app.getPackageName();
        require(authorized && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 29
                && (QA.equals(target) || QA_RETRY.equals(target) || QA_SETTLEMENT.equals(target))
                && target.equals(BuildConfig.APPLICATION_ID) && (target + ".test").equals(getContext().getPackageName())
                && android.os.Process.myUid() == app.getApplicationInfo().uid && "RMX3741".equalsIgnoreCase(Build.MODEL),
                "explicit guard, isolated live QA package and authorized Realme model");
        require(!BrowserDownloadService.managedPreviewAvailable(app) && !BrowserDownloadService.managedPreviewRequested(app)
                && BrowserDownloadService.current() == null && BrowserDownloadService.managedJobs().isEmpty(),
                "fresh live managed feature unavailable until test pins are installed");
        java.nio.file.Path storage = app.getNoBackupFilesDir().toPath();
        require(new BrowserDownloadCheckpoint(app).readLegacyEncoded() == null
                && Files.notExists(storage.resolve(BrowserDownloadRecordStore.DIRECTORY), LinkOption.NOFOLLOW_LINKS)
                && Files.notExists(storage.resolve("browser-download-usage.bin"), LinkOption.NOFOLLOW_LINKS),
                "fresh one-run-only live QA storage; never clear or reuse a seeded app");
        networks = app.getSystemService(ConnectivityManager.class);
        notifications = app.getSystemService(NotificationManager.class);
        require(networks != null && notifications != null && notifications.areNotificationsEnabled(),
                "allow notifications for this exact QA package before attempting live fixtures");
        wifi();
        options = app.getSharedPreferences("browser-download-options", Context.MODE_PRIVATE);
        require(!BrowserDownloadDestination.Location.current(app).usesPickedFolder()
                && !BrowserDownloadDestination.removeOnCompletion(app), "use isolated Downloads publication defaults");
        configure();
        loadPins();
        validation = BrowserDownloadService.installLiveQaFixturePins(app, new BrowserPublicTls.FixturePins() {
            @Override public void beforeConnect(URI address) throws IOException {
                wifi(); pin(address); connectAttempts.incrementAndGet();
            }
            @Override public void response(URI address, BrowserDownloadProtocol.Head head) throws IOException {
                wifi(); pin(address).verify(head);
                if (address.equals(A) || address.equals(C)) {
                    String disposition = head.get("content-disposition");
                    if (disposition != null && disposition.toLowerCase(java.util.Locale.ROOT).contains("filename"))
                        throw new IOException("Fixture attempted to replace the isolated output name.");
                }
                if (!address.equals(A) && !address.equals(B) && !address.equals(C)) confirmedSegments.add(address);
            }
        });
        require(BrowserDownloadService.managedPreviewAvailable(app), "exact debug fixture gate opened after pin installation");
        require(onMain(() -> BrowserDownloadService.setManagedPreviewLimit(app, 2)), "enable exact live QA with two slots");
        ledger = BrowserDownloadDataSettings.budget(app);
        stage("opening guarded browser with no user data");
        browser = startActivitySync(new Intent(app, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        stage("reading the one exact pinned 240p manifest over protected Wi-Fi");
        long deadline = SystemClock.elapsedRealtime() + 20_000L;
        String manifestId = UUID.randomUUID().toString();
        BrowserDownloadProtocol.Gate gate = () -> {
            wifi();
            if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("manifest deadline");
        };
        BrowserPublicTls.Route route = BrowserTransferConditions.current(app).awaitRoute(gate, ignored -> {});
        require(route != null, "manifest must use the Wi-Fi-bound route");
        BrowserHlsPlan.Playlist plan = BrowserHlsTransfer.inspect(B,
                BrowserHlsTransfer.publicClient(socket -> {}, null, route, ledger, manifestId), gate);
        ledger.flush(manifestId, true);
        require(!plan.isMaster() && plan.audio == null && plan.segments.size() == 64
                && plan.durationUs == DURATION_US && B_SHA.equals(digest(plan.manifest)), "exact pinned finite clear HLS plan");
        long planned = 0;
        java.util.Set<URI> segmentUrls = new java.util.HashSet<>();
        for (BrowserHlsPlan.Segment segment : plan.segments) {
            require(!segment.uri.equals(A) && !segment.uri.equals(B) && !segment.uri.equals(C)
                    && segmentUrls.add(segment.uri), "every manifest segment has a distinct pinned path");
            planned += pin(segment.uri).length;
        }
        require(planned == TS_BYTES && pins.size() == 67, "64 exact TS sizes and three nonsegment endpoints");

        stage("admitting real direct A, HLS B, then direct C");
        a = admit(new BrowserDirectDownload(app, A, stem + "-A.mp4"), null);
        b = admit(null, new BrowserHlsJob(app, plan, stem + "-B.ts", null));
        c = admit(new BrowserDirectDownload(app, C, stem + "-C.mp4"), null);
        await(15_000, () -> reserved(a) && reserved(b) && a.bytes() >= 128 * 1024 && b.bytes() > 0);
        require(c.bytes() == 0 && !reserved(c), "third job is not allowed to start with two reservations");
        individualRate = measure(5_000);
        boolean usableBaseline = individualRate >= 745d && individualRate <= 1110d;
        stage(String.format(java.util.Locale.ROOT, "simultaneous per-job baseline %.1f KiB/s (%s), measuring shared mode",
                individualRate, usableBaseline ? "sufficient" : "insufficient for a cap comparison"));
        BrowserTransferRate.configure(app, RATE, true);
        SystemClock.sleep(1200);
        sharedRate = measure(8_000);
        require(sharedRate <= 600d, "shared live pacing exceeded the hard acceptance ceiling: " + sharedRate + " KiB/s");
        capComparisonConclusive = usableBaseline && sharedRate >= 360d && sharedRate < individualRate * .76d;
        stage(String.format(java.util.Locale.ROOT, "shared observed %.1f KiB/s; live cap comparison %s",
                sharedRate, capComparisonConclusive ? "passed" : "inconclusive, continuing queue acceptance"));

        stage("checking the two actual notification Open targets");
        verifyOpen(a);
        verifyOpen(b);
        require(reserved(a) && reserved(b) && !reserved(c), "both exact jobs still running before limit reduction");
        require(onMain(() -> BrowserDownloadService.setManagedPreviewLimit(app, 1)), "lower managed limit while both jobs run");
        long pa = a.bytes(), pb = b.bytes();
        await(6500, () -> reserved(a) && reserved(b) && a.bytes() > pa && b.bytes() > pb);
        require(!reserved(c) && c.bytes() == 0, "lowering limit does not kill either worker or start queued C");
        stage("checking C remains queued when only one legal slot is already occupied");
        await(65_000, () -> !reserved(a) && a.complete());
        require(reserved(b) && !reserved(c) && c.bytes() == 0, "actually settled A; occupied B still blocks C at one");
        require(onMain(() -> BrowserDownloadService.setManagedPreviewLimit(app, 2)), "raise managed cap back to two");
        await(15_000, () -> reserved(c) && c.bytes() > 0);
        require(reserved(b), "C progressed in the newly legal slot beside B");
        stage("waiting for individually verified Downloads outputs");
        verifySettledOutputs();
        wifi();
        measuredBytes = ledger.currentDayBytes();
        require(measuredBytes >= A_BYTES + TS_BYTES + C_BYTES && measuredBytes <= BUDGET_BYTES,
                "pinned fixture bodies retained and combined ledger stayed within 42 MiB");
    }

    private void verifySettledOutputs() throws Exception {
        BrowserDownloadService.Job[] all = {a, b, c};
        String[] labels = {"A", "B", "C"};
        JobProgress[] last = new JobProgress[3];
        long[] lastProgress = new long[3];
        boolean[] verified = new boolean[3];
        long started = SystemClock.elapsedRealtime(), next = started;
        java.util.Arrays.fill(lastProgress, started);
        do {
            wifi();
            long now = SystemClock.elapsedRealtime();
            if (now >= next) {
                progress("output wait " + ((now - started) / 1000) + "s: " + outputSnapshot());
                next = now + 10_000L;
            }
            for (int i = 0; i < all.length; ++i) {
                if (verified[i]) continue;
                BrowserDownloadService.Job job = all[i];
                JobProgress current = new JobProgress(job);
                require(!job.paused() && (!job.finished() || job.complete()), labels[i]
                        + " cannot complete automatically in " + current + "; " + outputSnapshot());
                if (current.bytes > 0 || current.progress > 0 || !current.state.equals("CONNECTING")) {
                    if (last[i] == null || current.advancedFrom(last[i])) lastProgress[i] = now;
                    last[i] = current;
                }
                if (job.complete() && !current.reserved) {
                    if (i == 0) verifyDirect(stem + "-A.mp4", A_BYTES, A_SHA);
                    else if (i == 2) verifyDirect(stem + "-C.mp4", C_BYTES, C_SHA);
                    else verifyHls();
                    verified[i] = true;
                    progress("independently verified settled fixture " + labels[i] + ": " + current);
                } else {
                    long idleLimit = job.saving() || job.complete() ? FINALIZE_IDLE_MS : TRANSFER_IDLE_MS;
                    require(now - lastProgress[i] < idleLimit, labels[i] + " showed no progress for "
                            + (idleLimit / 1000) + "s; " + outputSnapshot());
                }
            }
            if (verified[0] && verified[1] && verified[2]) return;
            SystemClock.sleep(200);
        } while (SystemClock.elapsedRealtime() - started < OUTPUT_MAX_MS);
        throw new AssertionError("output settlement deadline reached without three verified files; " + outputSnapshot());
    }

    private void verifyHls() throws Exception {
        Uri media = requireOutput(stem + "-B.mp4", stem + "-B.ts");
        BrowserDownloadDestination.MediaDetails details = BrowserDownloadDestination.mediaDetails(app, media);
        require(details.width == 320 && (details.height == 180 || details.height == 184) && details.audio != null
                && Math.abs(details.durationUs - DURATION_US) < 3_000_000L && b.bytes() == TS_BYTES
                && b.progress() == 64 && confirmedSegments.size() == 64,
                "full HLS exact bytes/segment pins and expected tracks: " + outputSnapshot() + "; output "
                + details.width + "x" + details.height + ", durationUs=" + details.durationUs + ", audio=" + details.audio);
    }

    private String outputSnapshot() {
        return "A=" + new JobProgress(a) + ", B=" + new JobProgress(b) + ", C=" + new JobProgress(c)
                + ", pinned TS responses=" + confirmedSegments.size() + "/64, connect attempts=" + connectAttempts.get();
    }

    private static final class JobProgress {
        final long bytes, progress, total;
        final boolean reserved;
        final String state, status;

        JobProgress(BrowserDownloadService.Job job) {
            bytes = job.bytes(); progress = job.progress(); total = job.total(); reserved = reserved(job);
            state = job.direct != null ? job.direct.state().name() : job.hls.state().name();
            status = job.message();
        }

        boolean advancedFrom(JobProgress previous) {
            return bytes > previous.bytes || progress > previous.progress || !state.equals(previous.state) || reserved != previous.reserved;
        }

        @Override public String toString() {
            return state + "[bytes=" + bytes + ", progress=" + progress + "/" + total + ", slot=" + reserved
                    + ", " + status + "]";
        }
    }

    private void configure() {
        Map<String, ?> stored = options.getAll();
        for (String key : OPTION_KEYS) old.put(key, stored.get(key));
        stem = "Managed-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        changed = true;
        require(options.edit().putBoolean("fastMode", false).putString("folder", FOLDER).putBoolean("catalog", false)
                .putBoolean("downloadResultWindow", false).putBoolean("retryTransferConnections", false)
                .putBoolean("restartNonResumable", false).putBoolean(BrowserTransferConditions.WIFI_OPTION, true)
                .putInt("speedLimitKiB", RATE).putBoolean("sharedSpeedLimit", false).commit(),
                "only isolated QA transfer options were set");
        require(BrowserDownloadDataSettings.save(app, BrowserDownloadDataBudget.Scope.DAILY, BUDGET_MIB),
                "durable combined payload ceiling set before any request");
    }

    private BrowserDownloadService.Job admit(BrowserDirectDownload direct, BrowserHlsJob hls) throws Exception {
        return onMain(() -> {
            require(BrowserDownloadService.start(browser, direct, hls, null), "foreground service accepted fixture");
            BrowserDownloadService.Job job = BrowserDownloadService.current();
            require(job != null && job.direct == direct && job.hls == hls && !ownedJobs.contains(job),
                    "unique live job identity matches admitted engine");
            ownedJobs.add(job);
            return job;
        });
    }

    private double measure(long durationMillis) throws Exception {
        require(reserved(a) && reserved(b) && !reserved(c) && c.bytes() == 0, "only A and B occupy the measurement slots");
        long aa = a.bytes(), bb = b.bytes(), started = SystemClock.elapsedRealtimeNanos();
        long until = SystemClock.elapsedRealtime() + durationMillis;
        do {
            wifi();
            require(reserved(a) && reserved(b) && !reserved(c) && !a.finished() && !b.finished() && c.bytes() == 0,
                    "the same two live engines remain in the measurement window, with C still queued");
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < until);
        long deltaA = a.bytes() - aa, deltaB = b.bytes() - bb;
        require(deltaA > 64 * 1024 && deltaB > 64 * 1024, "both engines delivered meaningful accepted payload");
        return (deltaA + deltaB) * 1_000_000_000d / (1024d * (SystemClock.elapsedRealtimeNanos() - started));
    }

    private void verifyOpen(BrowserDownloadService.Job job) throws Exception {
        final Notification[] found = {null};
        await(5500, () -> {
            for (StatusBarNotification row : notifications.getActiveNotifications()) {
                if (target.equals(row.getPackageName()) && ("browser-managed:" + job.id).equals(row.getTag())) {
                    found[0] = row.getNotification();
                    return found[0].contentIntent != null;
                }
            }
            return false;
        });
        PendingIntent published = found[0].contentIntent;
        require(published.equals(BrowserDownloadService.browserPending(app, job, BrowserDownloadService.OPEN)),
                "actual published notification uses exact job's Open intent");
        BrowserDownloadService.Job other = job == a ? b : a;
        require(!published.equals(BrowserDownloadService.browserPending(app, other, BrowserDownloadService.OPEN)),
                "other live job does not alias the actual notification action");
        published.send();
        await(5500, () -> onMain(() -> BrowserDownloadService.current() == job));
        require(reserved(job) && !job.cancelled(), "tapping actual notification selected the exact still-live job");
    }

    private static boolean reserved(BrowserDownloadService.Job job) {
        return job != null && BrowserManagedDownloadDispatch.isReserved(job.id);
    }

    private void await(long timeout, Callable<Boolean> ready) throws Exception {
        long until = SystemClock.elapsedRealtime() + timeout;
        do {
            wifi();
            for (BrowserDownloadService.Job job : ownedJobs) require(!job.failed() && !job.cancelled(), "fixture failed: " + job.message());
            if (ready.call()) return;
            SystemClock.sleep(120);
        } while (SystemClock.elapsedRealtime() < until);
        throw new AssertionError("bounded wait expired");
    }

    private void wifi() throws IOException {
        Network active = networks.getActiveNetwork();
        NetworkCapabilities caps = active == null ? null : networks.getNetworkCapabilities(active);
        if (Settings.Global.getInt(app.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0) != 1
                || caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            throw new IOException("Validated direct Wi-Fi with airplane mode on is required.");
        for (Network network : networks.getAllNetworks()) {
            NetworkCapabilities route = networks.getNetworkCapabilities(network);
            if (route != null && (route.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                    || route.hasTransport(NetworkCapabilities.TRANSPORT_VPN)))
                throw new IOException("Unexpected cellular or VPN route.");
        }
    }

    private Uri row(String name, boolean allowPending) throws IOException {
        String[] fields = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING};
        try (Cursor items = app.getContentResolver().query(DOWNLOADS, fields,
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{name, "Download/" + FOLDER + "/"}, null)) {
            if (items == null) throw new IOException("Could not query the exact QA output.");
            if (!items.moveToFirst()) return null;
            long id = items.getLong(0);
            require(id > 0 && target.equals(items.getString(1)) && ("Download/" + FOLDER + "/").equals(items.getString(2))
                    && (allowPending || items.getInt(3) == 0) && !items.moveToNext(), "exact owned QA output in isolated folder");
            return ContentUris.withAppendedId(DOWNLOADS, id);
        }
    }

    private Uri requireOutput(String... alternatives) throws IOException {
        Uri matched = null;
        for (String name : alternatives) {
            Uri candidate = row(name, false);
            if (candidate != null) {
                require(matched == null, "exactly one published output for the fixture");
                matched = candidate;
            }
        }
        require(matched != null, "fixture output present");
        return matched;
    }

    private void verifyDirect(String name, long length, String hash) throws Exception {
        Uri uri = requireOutput(name);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        long count = 0;
        try (InputStream input = app.getContentResolver().openInputStream(uri)) {
            require(input != null, "read exact direct output");
            byte[] bytes = new byte[32768];
            for (int read; (read = input.read(bytes)) != -1;) {
                require(read > 0 && (count += read) <= length, "bounded exact direct output length");
                sha.update(bytes, 0, read);
            }
        }
        require(count == length && hash.equals(hex(sha.digest())), "completed direct fixture size and SHA-256 match");
    }

    private void clean() throws Exception {
        if (!changed) return;
        // Cancel by exact owned IDs. If they do not stop, leave the cap and fail closed until host stops exact QA.
        if (!ownedJobs.isEmpty()) {
            onMain(() -> {
                for (BrowserDownloadService.Job job : ownedJobs)
                    if (!job.finished()) BrowserDownloadService.cancel(app, job);
                return null;
            });
            long until = SystemClock.elapsedRealtime() + 12_000L;
            while (ownedJobs.stream().anyMatch(job -> !job.finished() || reserved(job))
                    && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100);
            require(ownedJobs.stream().allMatch(job -> job.finished() && !reserved(job)),
                    "owned workers ceased before restoring the QA cap or touching exact output rows");
        }
        if (validation != null) validation.close();
        try {
            for (String suffix : new String[]{"-A.mp4", "-B.ts", "-B.mp4", "-C.mp4"}) {
                Uri uri = row(stem + suffix, true);
                if (uri == null) continue;
                require(app.getContentResolver().delete(uri, null, null) == 1, "remove only exact QA publication");
                require(app.getSharedPreferences("browser-download-sources", Context.MODE_PRIVATE).edit()
                        .remove(uri.toString()).commit(), "remove exact owned fixture source key");
            }
        } finally {
            onMain(() -> { if (browser != null) browser.finish(); return null; });
            SharedPreferences.Editor restore = options.edit();
            for (Map.Entry<String, Object> entry : old.entrySet()) {
                Object value = entry.getValue();
                if (value == null) restore.remove(entry.getKey());
                else if (value instanceof String) restore.putString(entry.getKey(), (String) value);
                else if (value instanceof Integer) restore.putInt(entry.getKey(), (Integer) value);
                else if (value instanceof Boolean) restore.putBoolean(entry.getKey(), (Boolean) value);
                else throw new IOException("Unexpected prior isolated option type.");
            }
            require(restore.commit(), "only fixture options restored");
        }
    }

    private <T> T onMain(Callable<T> call) throws Exception {
        FutureTask<T> task = new FutureTask<>(call);
        if (!main.post(task)) throw new IOException("Could not post foreground action.");
        try { return task.get(5, TimeUnit.SECONDS); }
        catch (Exception failure) { task.cancel(false); throw failure; }
    }

    private void stage(String description) {
        stage = description;
        progress(description);
    }

    private void progress(String description) {
        Bundle progress = new Bundle();
        progress.putString("managed_live_stage", description);
        progress.putString("stream", "\n" + description + "\n");
        sendStatus(1, progress);
    }

    private static String digest(byte[] bytes) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static String hex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) hex.append(Character.forDigit((value >> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
        return hex.toString();
    }

    private static void require(boolean pass, String message) { if (!pass) throw new AssertionError(message); }

    private Pin pin(URI address) throws IOException {
        Pin selected = pins.get(address);
        if (selected == null) throw new IOException("Unexpected fixture address.");
        return selected;
    }

    private void loadPins() {
        pins.put(A, new Pin(A_BYTES, "c319f8f2ee26f1471fedcde0d2ff7575-2", true));
        pins.put(B, new Pin(3609, "e49f6695bbf21e6e8feb603b3381ae75", false));
        pins.put(C, new Pin(C_BYTES, "8cd0e9af15f4baaafe9dfe98ace8b886", true));
        for (String row : SEGMENT_PINS) {
            String[] parts = row.split(" ");
            URI url = B.resolve("url_" + parts[0] + "/193039199_mp4_h264_aac_ld_7.ts");
            require(pins.put(url, new Pin(Long.parseLong(parts[1]), parts[2], false)) == null, "unique segment URL pin");
        }
    }

    private static final class Pin {
        final long length;
        final String tag;
        final boolean range;

        Pin(long length, String tag, boolean range) {
            this.length = length;
            this.tag = "\"" + tag + "\"";
            this.range = range;
        }

        void verify(BrowserDownloadProtocol.Head head) throws IOException {
            String coding = head.get("content-encoding");
            if (!tag.equals(head.get("etag")) || head.get("location") != null || head.get("transfer-encoding") != null
                    || coding != null && !"identity".equalsIgnoreCase(coding)) throw new IOException("Pinned response validator changed.");
            long body;
            try { body = Long.parseLong(head.get("content-length")); }
            catch (NumberFormatException invalid) { throw new IOException("Pinned response has no exact length.", invalid); }
            if (head.status == 200 && head.get("content-range") == null && body == length) return;
            if (head.status == 206 && range) {
                String value = head.get("content-range");
                java.util.regex.Matcher match = java.util.regex.Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
                        .matcher(value == null ? "" : value);
                if (match.matches()) try {
                    long start = Long.parseLong(match.group(1)), end = Long.parseLong(match.group(2));
                    if (end >= start && end < length && body == end - start + 1 && Long.parseLong(match.group(3)) == length) return;
                } catch (NumberFormatException invalid) { throw new IOException("Pinned range response malformed.", invalid); }
            }
            throw new IOException("Pinned status or body length changed.");
        }
    }

    private static final String[] SEGMENT_PINS = {
        "526 272412 678593bb5b44298d8bcd2ef9cbc98058",
        "527 416608 74ace15a8fce25a5491a658ea22392de",
        "528 284820 766546350f7431a28d544a562e9a3a8e",
        "529 397996 eac5b4bc0100803bad3cf78be12a00ec",
        "530 314524 8dd553a0f861b725ba86ce62441544f2",
        "531 354192 9b10b0d33ada5c86a5b1bda31c47e221",
        "532 252296 5540150b139d30d43e30b137c799f8f9",
        "533 338776 788a4a185d91eb0fff7c87c786225c68",
        "534 391416 b5f64b94e63bc090b2cd18b9dff9fa01",
        "535 220524 13da1a234231492598001ac021e7915e",
        "536 253048 7d96c55937ecf024d0c000bd9234f9e9",
        "537 297416 4896ffec7101711e7d193b43c3d26a52",
        "538 367164 340921d78755f8d659b43d4c01208103",
        "539 284632 df8fe60d26ac04c0fb3b7d21a7c6fbc8",
        "540 313584 f06e30aa01ea84ff3c4d4422ea1bd6ad",
        "541 316028 46ba322ee2206f49b38bd866087939f2",
        "542 294220 a725ee30b20317e33247e51e491baf9e",
        "543 267336 a64b50ac3a8c6702b8bd0d05e755b19c",
        "544 395552 739fe4d1d45ff868fdaa04ae3be4a4fe",
        "545 362276 6b42eb970378e96cf8e2a2155f31b816",
        "546 291588 956fbdcb4eeaa5481dd0fb379f25e2f2",
        "547 457592 0444a4b0eb2173ca14f3b4365e484837",
        "548 275044 0258e1cc2c3b6f9d355c6640edbae3ed",
        "549 303432 284c3da6b475b255ce8a1c4fa6953c85",
        "550 323360 896c5f9d2bb6bc6c55fa9f33dbf2a8a9",
        "551 403448 ebe0aa80ad9ace7391e390eb1c8b23a1",
        "552 318848 83723fd78ca02642d258a93908154842",
        "553 377316 4412bcdcf24b593e0d0cc5a1776b1e4d",
        "554 350244 c3b2c5999b9a5d359275f49527ba2742",
        "555 271096 50fa309afecb47bd9585266f5e992e73",
        "556 480152 d1b5ab8e5110740c463ecd91077618b9",
        "557 398560 122958896f390afaf5d5b3e4214de710",
        "558 430520 2b166fb044638236fe270f8e1e517d29",
        "559 405516 48eaa3092ea34190e07d2baf82accf16",
        "560 333888 f8f595c2384d0320f9c6f58e0bf14b0c",
        "561 464172 4d413ec691cfa7a9af9ac069d667a3b4",
        "562 433716 ae9cf25dd9b8d39a9730b7ae70d2d34d",
        "563 334076 56639aabdfc07121109150dc8becee21",
        "564 241392 4f4ac2dec81b5e0470aa21a5e4dcb1e2",
        "565 246280 b43b21cb4e6449bd7baeaa94538de4ed",
        "566 307944 3eb27ce7a3adeed9155b646dec9df873",
        "567 317532 be3a5db1b65a33f0794a7a258732af24",
        "568 542756 a4e9cbad8f1d4c57d26a05c592efb77b",
        "569 564188 78082c405e169651c4a7fdff309d3b37",
        "570 579792 4cc04b541bd0c225ed4f15e59469e400",
        "571 313396 07f94f6476d6a416bca7dbd3befd803b",
        "572 423752 8739e9fd2bc8fd54ed4efcbe506bb110",
        "573 350620 3a3952d72a85ef781a022525a7a1adc6",
        "574 236692 5d0e65e568aeaaafa3377c282b2104ba",
        "575 267524 d7fd52256cb68a487d7003cfad01f25a",
        "576 233872 71d056de42537cd50f209b8f7ed77a0b",
        "577 286324 914e9b03d34bd9adcbcaef07ecff4bdd",
        "578 291776 5aacfdfdf918836b1536b8d81ab1f7ba",
        "579 328436 cab3e14342aab7e92ac336a432723cd1",
        "580 583928 436e657872aec5f03e71e9a60c3b6e2b",
        "581 612880 c8ab36fbabd543fed2452de7b2a4ea02",
        "582 447628 30c86512889f8f5a8b91468616fc8716",
        "583 313960 ef60b116acbe86ed51249b6f2de45fa9",
        "584 487484 dfdfda1e38a06236bb047d11acae37cb",
        "585 564940 413d66cf33246b64b910164a737d3eb9",
        "586 374684 6addfce86ba0ce2840984d3a9deef739",
        "587 155100 e5df61c72f3a138c0f45c1371d068dbe",
        "588 197212 b0a9358ee2ed350cb822ff9b48896289",
        "589 100580 d8ce7bae6e03d301f523db8494c11eac",
    };
}
