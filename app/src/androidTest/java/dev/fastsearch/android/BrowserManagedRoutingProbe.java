package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Real Android PendingIntent identity and real dispatcher, using memory-only workers. */
public final class BrowserManagedRoutingProbe extends Instrumentation {
    private static final String TARGET = "com.callcraftstudio.anything.managedroutingqa.fresh";
    private static final String A = "47bbadfc-1b27-4c50-aacd-741154010001";
    private static final String B = "7c56baa8-1b27-4c50-aacd-741154010001";
    private static final String C = "5a000000-1b27-4c50-aacd-741154010003";
    private static final String PAUSE = "pause-browser-download";
    private boolean authorized;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        authorized = args != null && "offline-managed-routing".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        if (!authorized || !BuildConfig.DEBUG || android.os.Build.VERSION.SDK_INT < 31 || !TARGET.equals(app.getPackageName())) {
            result.putString("stream", "REFUSED: requires exact isolated routing QA target\n");
            finish(status, result);
            return;
        }
        List<PendingIntent> allocated = new ArrayList<>();
        try {
            BrowserDownloadService.Job a = new BrowserDownloadService.Job(A, null, null, null);
            BrowserDownloadService.Job b = new BrowserDownloadService.Job(B, null, null, null);
            check(A.hashCode() == B.hashCode(), "fixture must exercise an actual Android request-code collision");
            routing(app, a, b, allocated);
            dispatch();
            result.putString("stream", "PASS Android managed notification identity and slot transitions: "
                    + checks + " checks; no notifications sent, no network\n");
            status = Activity.RESULT_OK;
        } catch (Exception e) {
            result.putString("stream", "FAIL after " + checks + ": " + e + "\n");
        } finally {
            for (PendingIntent pending : allocated) pending.cancel();
        }
        finish(status, result);
    }

    private void routing(Context app, BrowserDownloadService.Job a, BrowserDownloadService.Job b,
            List<PendingIntent> allocated) {
        for (String action : List.of(BrowserDownloadService.OPEN, BrowserDownloadService.REFRESH,
                BrowserDownloadService.REVIEW_CANCEL)) {
            Intent routeA = BrowserDownloadService.browserIntent(app, a, action);
            Intent routeB = BrowserDownloadService.browserIntent(app, b, action);
            check(A.equals(BrowserDownloadService.routedJobId(routeA)), "first route identity for " + action);
            check(B.equals(BrowserDownloadService.routedJobId(routeB)), "second route identity for " + action);
            check(!routeA.filterEquals(routeB), "job identity encoded in filter keys for " + action);
            PendingIntent first = BrowserDownloadService.browserPending(app, a, action);
            PendingIntent second = BrowserDownloadService.browserPending(app, b, action);
            allocated.add(first); allocated.add(second);
            check(first.isActivity() && second.isActivity() && !first.equals(second), "distinct Android activities");
            allocated.add(BrowserDownloadService.browserPending(app, a, action));
            check(first.equals(allocated.get(allocated.size() - 1)), "same job and action updates its own token");
        }
        check(!allocated.get(0).equals(allocated.get(3)), "open and refresh cannot share a token");
        check(!allocated.get(0).equals(allocated.get(6)), "cancel review cannot take over the open token");
        PendingIntent pa = BrowserDownloadService.commandPending(app, a, PAUSE);
        PendingIntent pb = BrowserDownloadService.commandPending(app, b, PAUSE);
        allocated.add(pa); allocated.add(pb);
        check(pa.isForegroundService() && pb.isForegroundService() && !pa.equals(pb),
                "distinct Android foreground-service pause tokens");
        Intent valid = BrowserDownloadService.browserIntent(app, a, BrowserDownloadService.OPEN);
        check(BrowserDownloadService.routedJobId(new Intent(valid).putExtra(BrowserDownloadService.JOB_ID, B)) == null,
                "mismatched job data and extra refused");
        check(BrowserDownloadService.routedJobId(new Intent(valid).setData(null)) == null, "missing job data refused");
        check(BrowserDownloadService.routedJobId(new Intent(valid).setData(Uri.parse("https://example.invalid/" + A))) == null,
                "foreign route scheme refused");
    }

    private void dispatch() throws Exception {
        CountDownLatch entered = new CountDownLatch(2), endA = new CountDownLatch(1), endB = new CountDownLatch(1);
        check(!BrowserManagedDownloadDispatch.hasReservations(), "fresh target has no running jobs");
        try (BrowserManagedDownloadDispatch.Slot a = BrowserManagedDownloadDispatch.reserve(A, 2);
             BrowserManagedDownloadDispatch.Slot b = BrowserManagedDownloadDispatch.reserve(B, 2)) {
            check(a != null && b != null, "two jobs can reserve workers");
            check(!a.launch(B, () -> {}), "another job cannot consume a reservation");
            check(a.launch(A, () -> hold(entered, endA)) && b.launch(B, () -> hold(entered, endB)),
                    "both exact jobs launch on real dispatcher workers");
            check(entered.await(3, TimeUnit.SECONDS), "workers overlap at the same time");
            try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(C, 2)) {
                check(c == null, "third job waits at limit two");
            }
            try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(C, 1)) {
                check(c == null && BrowserManagedDownloadDispatch.isReserved(A)
                        && BrowserManagedDownloadDispatch.isReserved(B), "lowering cap does not cancel either worker");
            }
            endA.countDown();
            awaitSettled(A);
            try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(C, 1)) {
                check(c == null && BrowserManagedDownloadDispatch.isReserved(B), "other job still fills cap one");
            }
            try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(C, 2)) {
                check(c != null && BrowserManagedDownloadDispatch.isReserved(B), "third allowed after raising the cap");
            }
        } finally {
            endA.countDown();
            endB.countDown();
            awaitSettled(A);
            awaitSettled(B);
        }
        check(!BrowserManagedDownloadDispatch.hasReservations(), "all synthetic workers released their slots");
    }

    private static void hold(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try { release.await(12, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }

    private static void awaitSettled(String id) {
        long deadline = SystemClock.elapsedRealtime() + 3000;
        while (BrowserManagedDownloadDispatch.isReserved(id) && SystemClock.elapsedRealtime() < deadline)
            SystemClock.sleep(10);
        if (BrowserManagedDownloadDispatch.isReserved(id)) throw new IllegalStateException("worker did not settle");
    }

    private void check(boolean condition, String what) {
        if (!condition) throw new IllegalStateException(what);
        checks++;
    }
}