package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.SystemClock;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Android pacing regression, with generated in-memory payloads and no sockets. */
public final class BrowserSharedRateProbe extends Instrumentation {
    private static final String TARGET = "com.callcraftstudio.anything.managedqueueqa.fresh";
    private static final int KIB = 512, BYTES = 1024 * 1024;
    private boolean authorized;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        authorized = args != null && "offline-shared-download-rate".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        Context app = getTargetContext();
        if (!authorized || !BuildConfig.DEBUG || !TARGET.equals(app.getPackageName())) {
            result.putString("stream", "REFUSED: requires exact isolated QA package and guard\n");
            finish(Activity.RESULT_CANCELED, result);
            return;
        }
        int prior = BrowserTransferRate.configured(app);
        boolean wasShared = BrowserTransferRate.shared(app);
        int status = Activity.RESULT_CANCELED;
        try {
            BrowserTransferRate.configure(app, KIB, false);
            BrowserTransferRate first = new BrowserTransferRate(app, KIB);
            BrowserTransferRate second = new BrowserTransferRate(app, KIB);
            try (InputStream a = first.wrap(new ByteArrayInputStream(new byte[2 * BYTES]), () -> {});
                 InputStream b = second.wrap(new ByteArrayInputStream(new byte[2 * BYTES]), () -> {})) {
                double separate = phase(a, b);
                BrowserTransferRate.configure(app, KIB, true);
                double shared = phase(a, b);
                require(separate >= 750 && separate <= 1100, "independent baseline " + separate);
                require(shared >= 390 && shared <= 540, "shared aggregate " + shared);
                require(shared < separate * 0.70, "switch must noticeably reduce throughput");
                require(a.read() == -1 && b.read() == -1, "exactly two payloads delivered per stream");
                result.putString("stream", String.format(java.util.Locale.ROOT,
                        "PASS Android shared-rate: separate %.1f KiB/s; shared %.1f KiB/s (512 KiB/s configured); 4 MiB accepted, no network\n",
                        separate, shared));
                status = Activity.RESULT_OK;
            }
        } catch (Exception e) {
            result.putString("stream", "FAIL Android shared-rate: " + e + "\n");
        } finally {
            BrowserTransferRate.configure(app, prior, wasShared);
        }
        finish(status, result);
    }

    private static double phase(InputStream a, InputStream b) throws Exception {
        CountDownLatch ready = new CountDownLatch(2), go = new CountDownLatch(1);
        FutureTask<Integer> left = task(a, ready, go), right = task(b, ready, go);
        Thread ta = new Thread(left, "rate-probe-a"), tb = new Thread(right, "rate-probe-b");
        ta.setDaemon(true); tb.setDaemon(true);
        ta.start(); tb.start();
        try {
            require(ready.await(2, TimeUnit.SECONDS), "workers did not start");
            long before = SystemClock.elapsedRealtimeNanos();
            go.countDown();
            require(left.get(7, TimeUnit.SECONDS) == BYTES && right.get(7, TimeUnit.SECONDS) == BYTES,
                    "both streams must complete their payload");
            return (2.0 * BYTES / 1024) / ((SystemClock.elapsedRealtimeNanos() - before) / 1e9);
        } finally {
            go.countDown();
            left.cancel(true); right.cancel(true);
            ta.join(500); tb.join(500);
        }
    }

    private static FutureTask<Integer> task(InputStream stream, CountDownLatch ready, CountDownLatch go) {
        return new FutureTask<>(() -> {
            ready.countDown();
            require(go.await(3, TimeUnit.SECONDS), "missing start signal");
            byte[] buffer = new byte[64 * 1024];
            int count = 0;
            while (count < BYTES) {
                int n = stream.read(buffer, 0, Math.min(buffer.length, BYTES - count));
                require(n > 0 && n <= 32 * 1024, "paced reads must have bounded read-ahead");
                count += n;
            }
            return count;
        });
    }

    private static void require(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what);
    }
}