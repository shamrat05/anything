package dev.fastsearch.android;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class BrowserManagedDownloadDispatchTest {
    private static final String A = "00000000-0000-0000-0000-000000000001";
    private static final String B = "00000000-0000-0000-0000-000000000002";
    private static final String C = "00000000-0000-0000-0000-000000000003";

    public static void main(String[] ignored) throws Exception {
        CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
        Runnable transfer = () -> {
            entered.countDown();
            try {
                if (!release.await(3, TimeUnit.SECONDS)) throw new AssertionError("Worker did not settle");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        };
        try (BrowserManagedDownloadDispatch.Slot a = BrowserManagedDownloadDispatch.reserve(A, 2);
                BrowserManagedDownloadDispatch.Slot b = BrowserManagedDownloadDispatch.reserve(B, 2)) {
            check(a != null && b != null, "two independent worker reservations");
            check(BrowserManagedDownloadDispatch.reserve(A, 3) == null, "duplicate ID is refused");
            check(BrowserManagedDownloadDispatch.reserve(C, 2) == null, "global cap counts reserved work");
            check(!a.launch(B, transfer), "a slot cannot launch another job");
            check(a.launch(A, transfer) && b.launch(B, transfer), "each slot launches once");
            check(!a.launch(A, transfer), "a slot cannot be consumed twice");
            check(entered.await(3, TimeUnit.SECONDS), "both workers ran");
            a.close();
            check(BrowserManagedDownloadDispatch.isReserved(A), "caller close cannot release a running slot");
            check(BrowserManagedDownloadDispatch.reserve(C, 1) == null, "reduced cap waits without killing workers");
        } finally {
            release.countDown();
        }
        long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (BrowserManagedDownloadDispatch.isReserved(A) || BrowserManagedDownloadDispatch.isReserved(B)) {
            if (System.nanoTime() >= timeout) throw new AssertionError("Worker cleanup did not release reservations");
            Thread.sleep(2);
        }
        try (BrowserManagedDownloadDispatch.Slot c = BrowserManagedDownloadDispatch.reserve(C, 1)) {
            check(c != null, "settled workers release the slot");
        }
        check(!BrowserManagedDownloadDispatch.isReserved(C), "unused close returns a reservation");
        try {
            BrowserManagedDownloadDispatch.reserve("../bad", 1);
            throw new AssertionError("Invalid ID was accepted");
        } catch (IllegalArgumentException expected) { /* No worker was launched. */ }
        System.out.println("PASS managed mixed-worker reservation lifecycle");
    }

    private static void check(boolean success, String label) { if (!success) throw new AssertionError(label); }
}
