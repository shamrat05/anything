package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import java.lang.reflect.Field;
import java.net.Socket;
import java.net.URI;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** Forces live socket interruptions on byte-verified downloads with and without a strong ETag. */
public final class BrowserDownloadRecoveryProbe extends Instrumentation {
    private static final String PKG = "com.callcraftstudio.anything.decodertest.fresh";
    private static final URI WEAK_SOURCE = URI.create("https://fastly.jsdelivr.net/gh/shamrat05/anything@"
            + "0bca6bc4a5579bbd26feae70f789231e7a33e0bf/app/src/ocr/assets/ocr/tessdata/eng.traineddata");
    private static final String WEAK_HASH = "7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2";
    private static final long WEAK_LENGTH = 4_113_088;
    private static final URI RANGE_SOURCE = URI.create("https://samplelib.com/mp4/sample-15s.mp4");
    private static final String RANGE_HASH = "b0e9bdf0f8b8f589114fc9fcfd574e5233a219e826c97d6f00684079e140bdfc";
    private static final long RANGE_LENGTH = 11_916_526;
    private static final String[] SETTINGS = {"fastMode", "speedLimitKiB", "retryTransferConnections", "restartNonResumable"};
    private boolean allowed;
    private String phase;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        allowed = options != null && "public-fixture-download-recovery".equals(options.getString("guard"));
        phase = options == null ? "all" : options.getString("phase", "all");
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle report = new Bundle();
        SharedPreferences options = null;
        Map<String,?> original = null;
        int code = Activity.RESULT_CANCELED;
        try {
            require(allowed && BuildConfig.DEBUG && PKG.equals(app.getPackageName())
                    && (PKG + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated test package");
            require("all".equals(phase) || "weak".equals(phase) || "range".equals(phase), "known recovery fixture phase");
            options = app.getSharedPreferences("browser-download-options", Context.MODE_PRIVATE);
            original = options.getAll();
            if (!"range".equals(phase)) {
                exercise(app, options, false, false, false);
                exercise(app, options, false, true, false);
                exercise(app, options, false, false, true);
                report.putString("weakETag", "PASS live weak-ETag restart disabled, enabled, and explicitly paused");
            }
            if (!"weak".equals(phase)) {
                exercise(app, options, true, false, false);
                exercise(app, options, true, true, false);
                report.putString("range", "PASS live socket interruption with both retry settings and exact file readback");
            }
            report.putString("stream", "PASS download recovery phase " + phase + "\n");
            code = Activity.RESULT_OK;
        } catch (Throwable failure) {
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            report.putString("stream", "FAIL live download recovery\n" + trace);
        } finally {
            if (options != null && original != null) restoreOptions(options, original);
        }
        finish(code, report);
    }

    private static void exercise(Context app, SharedPreferences options, boolean resumable, boolean automatic,
            boolean manual) throws Exception {
        BrowserDownloadCheckpoint store = new BrowserDownloadCheckpoint(app);
        require(store.readFields() == null, "no other transfer in the QA slot");
        require(options.edit().putBoolean("fastMode", false).putInt("speedLimitKiB", resumable ? 1024 : 512)
                .putBoolean("retryTransferConnections", !resumable || automatic)
                .putBoolean("restartNonResumable", !resumable && automatic).commit(),
                "saved fixture settings");
        String id = UUID.randomUUID().toString();
        String name = "Anything-restart-fixture-" + id + ".bin";
        long length = resumable ? RANGE_LENGTH : WEAK_LENGTH;
        String hash = resumable ? RANGE_HASH : WEAK_HASH;
        BrowserDirectDownload job = new BrowserDirectDownload(app, resumable ? RANGE_SOURCE : WEAK_SOURCE, name);
        job.attachCheckpoint(id, null);
        Uri result = null;
        try {
            job.start();
            await(() -> job.received() >= 128 * 1024L || job.finished(), "the live server returned some bytes");
            long before;
            synchronized (job) {
                require(job.state() == BrowserDirectDownload.State.DOWNLOADING && job.total() == length,
                        "expected the pinned file to be active: " + job.message());
                BrowserDownloadProtocol.Identity identity = (BrowserDownloadProtocol.Identity) field(job, "identity");
                require(identity != null && identity.canPause() == resumable, "the validator has the expected strength");
                before = job.received();
                if (manual) job.pause();
                else ((Socket) field(job, "active")).close();
            }
            if (manual) {
                await(() -> job.state() == BrowserDirectDownload.State.PAUSED || job.finished(), "manual pause finished unwinding");
                require(job.state() == BrowserDirectDownload.State.PAUSED && job.received() == 0
                                && BrowserDirectDownload.PAUSED_RESTART.equals(job.message()),
                        "manual pause makes clear that this file restarts from zero");
                job.start();
            } else if (resumable && !automatic) {
                await(() -> job.state() == BrowserDirectDownload.State.PAUSED || job.finished(),
                        "the interrupted resumable transfer stopped when automatic retry was off");
                long held = job.received();
                SystemClock.sleep(1500);
                require(job.state() == BrowserDirectDownload.State.PAUSED && held >= before && job.received() == held,
                        "retry disabled keeps the saved prefix until the user resumes");
                job.start();
            } else if (resumable) {
                await(() -> job.message().equals("Waiting for server") || job.finished(), "automatic retry was scheduled");
                require(job.received() >= before && !job.finished(), "automatic retry retained the saved prefix");
            } else if (automatic) {
                await(() -> job.received() == 0 || job.finished(), "the restarted connection discarded the partial prefix");
                require(job.received() == 0, "the automatic retry restarts from zero");
            }
            try { await(job::finished, "the fixture reached a terminal state", 55_000); }
            catch (AssertionError waiting) {
                throw new AssertionError("Timeout after live interruption: " + job.state() + ", " + job.message()
                        + ", " + job.received() + " bytes of " + length, waiting);
            }
            if (!resumable && !automatic && !manual) {
                require(job.state() == BrowserDirectDownload.State.FAILED && !store.stage(id).exists(),
                        "with restart off, the interrupted file failed and its partial was cleaned: " + job.message());
                return;
            }
            require(job.state() == BrowserDirectDownload.State.COMPLETE && job.received() == length,
                    "the replacement connection completed: " + job.message());
            result = BrowserParallelDownloadProbe.findOwnedDownload(app, name);
            require(hash.equals(BrowserParallelDownloadProbe.digest(app, result, length)),
                    "the restarted file exactly matches the pinned source");
        } finally {
            if (!job.finished()) job.cancel();
            if (result != null) {
                app.getContentResolver().delete(result, null, null);
                app.getSharedPreferences("browser-download-sources", Context.MODE_PRIVATE).edit()
                        .remove(result.toString()).apply();
            }
        }
    }

    private static void restoreOptions(SharedPreferences options, Map<String,?> original) {
        SharedPreferences.Editor editor = options.edit();
        for (String key : SETTINGS) {
            Object value = original.get(key);
            if (value instanceof Integer) editor.putInt(key, (Integer) value);
            else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
            else editor.remove(key);
        }
        editor.commit();
    }

    private static Object field(BrowserDirectDownload job, String name) throws Exception {
        Field field = BrowserDirectDownload.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(job);
    }

    private static void await(BooleanSupplier condition, String reason) {
        await(condition, reason, 30_000);
    }

    private static void await(BooleanSupplier condition, String reason, long milliseconds) {
        long until = SystemClock.elapsedRealtime() + milliseconds;
        while (SystemClock.elapsedRealtime() < until) {
            if (condition.getAsBoolean()) return;
            SystemClock.sleep(25);
        }
        throw new AssertionError(reason);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
