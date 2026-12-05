package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises the same meter that would sit directly below the TLS transport's read-ahead buffer. */
public final class BrowserDownloadDataBudgetTest {
    private static final BrowserDownloadProtocol.Gate READY = () -> {};
    private static int checks;

    public static void main(String[] args) throws Exception {
        requestRetriesAndScopes();
        partialReadAndBeforeConnect();
        dailyReset();
        parallelReceipts();
        durableBoundary();
        lifecycleRetirement();
        multiCheckpointRestart();
        System.out.println("PASS " + checks + " persistent download data budget checks");
    }

    private static void requestRetriesAndScopes() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong day = new AtomicLong(100);
        AtomicReference<BrowserDownloadDataBudget.Limit> configuration = new AtomicReference<>(
                limit(BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD, 20));
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store, configuration::get, day::get);
        // Initial response, duplicate overlap after retry, then a separate job. Nothing is read from stage files.
        readAndFinish(budget, "first", 9);
        readAndFinish(budget, "first", 7);
        readAndFinish(budget, "second", 3);
        check(budget.dailyBytes() == 19 && budget.jobBytes("first") == 16
                && budget.jobBytes("second") == 3, "counts bytes from each recorded transport response independently");
        InputStream retry = budget.meter("first", new ByteArrayInputStream(new byte[12]), READY);
        check(retry.read(new byte[12]) == 4, "per-download scope clips a retried socket to its remaining budget");
        expectLimit(retry::read, BrowserDownloadDataBudget.Scope.EACH_DOWNLOAD);
        check(budget.dailyBytes() == 23 && budget.jobBytes("first") == 20, "aggregate retains repeated data");
        budget.flush("first", false);
        BrowserDownloadDataBudget restored = new BrowserDownloadDataBudget(store, configuration::get, day::get);
        check(restored.dailyBytes() == 23 && restored.jobBytes("first") == 20, "a clean restart sees exact previous observations");
        configuration.set(limit(BrowserDownloadDataBudget.Scope.DAILY, 26));
        InputStream another = restored.meter("second", new ByteArrayInputStream(new byte[12]), READY);
        check(another.read(new byte[12]) == 3, "changing scope immediately uses the shared counter across jobs");
        expectLimit(another::read, BrowserDownloadDataBudget.Scope.DAILY);
        restored.flush("first", true);
        check(restored.jobBytes("first") == 0 && restored.dailyBytes() == 26 && !store.saved.jobs.containsKey("first"),
                "retiring an unresumable job preserves aggregate usage and removes the per-job row");
    }

    private static void partialReadAndBeforeConnect() throws Exception {
        MemoryStore store = new MemoryStore();
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 10), () -> 40);
        InputStream interrupted = budget.meter("job", new InputStream() {
            @Override public int read() throws IOException { throw new AssertionError(); }
            @Override public int read(byte[] buf, int off, int count) throws IOException {
                InterruptedIOException error = new InterruptedIOException("Socket timed out during a response");
                error.bytesTransferred = 3;
                throw error;
            }
        }, READY);
        expectFailure(() -> interrupted.read(new byte[10]), "Socket timed out");
        check(budget.dailyBytes() == 3 && budget.jobBytes("job") == 3, "partial failed read counts bytes reported by the socket");
        InputStream failed = budget.meter("job", new InputStream() {
            @Override public int read() throws IOException { throw new IOException("No data was returned"); }
        }, READY);
        expectFailure(failed::read, "No data");
        check(budget.dailyBytes() == 3, "failure before returned data does not claim the whole requested read");
        readAndFinish(budget, "job", 7);
        expectLimit(() -> budget.checkBeforeConnect("other"), BrowserDownloadDataBudget.Scope.DAILY);
        check(budget.dailyBytes() == 10, "preflight blocks exhausted scope without charging another socket");
    }

    private static void dailyReset() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong day = new AtomicLong(51);
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 8), day::get);
        readAndFinish(budget, "job", 8);
        day.set(50);
        expectLimit(() -> budget.checkBeforeConnect("other"), BrowserDownloadDataBudget.Scope.DAILY);
        day.set(52);
        budget.checkBeforeConnect("job");
        check(budget.dailyBytes() == 0 && budget.jobBytes("job") == 8 && store.saved.day == 52,
                "new day resets only aggregate usage and cannot be triggered by moving the clock backward");
        readAndFinish(budget, "job", 6);
        check(budget.dailyBytes() == 6 && budget.jobBytes("job") == 14, "same download's data remains counted across days");
    }

    private static void parallelReceipts() throws Exception {
        MemoryStore store = new MemoryStore();
        AtomicLong day = new AtomicLong(101);
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 13), day::get);
        CountDownLatch firstRead = new CountDownLatch(1), releaseFirst = new CountDownLatch(1);
        CountDownLatch secondWait = new CountDownLatch(1);
        AtomicInteger firstPermit = new AtomicInteger(), secondPermit = new AtomicInteger();
        ExecutorService sockets = Executors.newFixedThreadPool(2);
        try {
            Future<Integer> first = sockets.submit(() -> budget.meter("first", new InputStream() {
                @Override public int read() { throw new AssertionError(); }
                @Override public int read(byte[] buf, int start, int count) throws IOException {
                    firstPermit.set(count);
                    firstRead.countDown();
                    try {
                        if (!releaseFirst.await(5, TimeUnit.SECONDS)) throw new IOException("timed out in test");
                    } catch (InterruptedException stop) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException();
                    }
                    return 5;
                }
            }, READY).read(new byte[20]));
            check(firstRead.await(5, TimeUnit.SECONDS) && firstPermit.get() == 13,
                    "writes the reservation before a read accepts bytes from the first socket");
            Future<Integer> second = sockets.submit(() -> budget.meter("second", new InputStream() {
                @Override public int read() { throw new AssertionError(); }
                @Override public int read(byte[] buf, int start, int count) {
                    secondPermit.set(count);
                    return count;
                }
            }, secondWait::countDown).read(new byte[20]));
            check(secondWait.await(5, TimeUnit.SECONDS), "the second socket reached the quota check");
            check(secondPermit.get() == 0 && budget.dailyBytes() == 0 && store.saved.daily == 13,
                    "parallel input cannot spend reserved bytes and a process death cannot erase the reservation");
            releaseFirst.countDown();
            check(first.get(5, TimeUnit.SECONDS) == 5 && second.get(5, TimeUnit.SECONDS) == 8
                    && secondPermit.get() == 8 && budget.dailyBytes() == 13, "unused bytes become available without a cap overshoot");
        } finally {
            releaseFirst.countDown();
            sockets.shutdownNow();
            if (!sockets.awaitTermination(5, TimeUnit.SECONDS)) throw new IOException("fixture workers did not stop");
        }
    }

    private static void durableBoundary() throws Exception {
        MemoryStore store = new MemoryStore();
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 22), () -> 90);
        store.fail = true;
        AtomicInteger socket = new AtomicInteger();
        InputStream response = budget.meter("job", new InputStream() {
            @Override public int read() { return socket.incrementAndGet(); }
        }, READY);
        expectFailure(response::read, BrowserDownloadDataBudget.UNAVAILABLE);
        check(budget.dailyBytes() == 0 && socket.get() == 0, "journal failure prevents any network payload read");
        store.fail = false;
        check(response.read() == 1 && socket.get() == 1, "retry can progress after journal storage recovers");
        BrowserDownloadDataBudget reopened = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 22), () -> 90);
        check(reopened.dailyBytes() == 22, "unclean restart retains its conservative outstanding block");
        budget.flush("job", false);
        BrowserDownloadDataBudget clean = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.DAILY, 22), () -> 90);
        check(clean.dailyBytes() == 1 && clean.jobBytes("job") == 1, "normal settlement restores exact delivered bytes");
    }

    private static void lifecycleRetirement() throws Exception {
        MemoryStore store = new MemoryStore();
        BrowserDownloadDataBudget budget = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.OFF, 0), () -> 90);
        readAndFinish(budget, "other", 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> active = workers.submit(() -> {
                InputStream stream = budget.meter("retiring", new InputStream() {
                    @Override public int read() throws IOException {
                        entered.countDown();
                        try {
                            if (!release.await(2, TimeUnit.SECONDS)) throw new IOException("Fixture did not release read");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new InterruptedIOException("Fixture interrupted");
                        }
                        return 1;
                    }
                }, READY);
                return stream.read();
            });
            check(entered.await(2, TimeUnit.SECONDS), "retirement fixture began a live read");
            budget.flush("retiring", true);
            expectFailure(() -> budget.checkBeforeConnect("retiring"), "transfer ended");
            check(store.saved.jobs.containsKey("retiring"), "terminal read keeps its durable reservation while active");
            release.countDown();
            check(active.get(2, TimeUnit.SECONDS) == 1 && !store.saved.jobs.containsKey("retiring") && store.saved.daily == 2,
                    "last terminal read settles all observed bytes and retires the job record");
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
        readAndFinish(budget, "only-checkpoint", 3);
        budget.flush("only-checkpoint", false);
        BrowserDownloadDataBudget restarted = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.OFF, 0), () -> 90);
        restarted.retainCheckpoint("only-checkpoint");
        check(store.saved.jobs.size() == 1 && restarted.jobBytes("other") == 0
                && restarted.jobBytes("only-checkpoint") == 3 && restarted.dailyBytes() == 5,
                "restart prunes orphaned job records while keeping the checkpoint and aggregate usage");
        check(BrowserDownloadDataBudget.pauseMessage(BrowserDownloadDataBudget.pauseCode(BrowserDownloadDataBudget.PAUSED_RESTART),"fallback")
                .equals(BrowserDownloadDataBudget.PAUSED_RESTART), "quota restart pause survives checkpoint encoding");
    }

    private static void multiCheckpointRestart() throws Exception {
        MemoryStore store = new MemoryStore();
        BrowserDownloadDataBudget before = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.OFF, 0), () -> 91);
        readAndFinish(before, "older", 4);
        readAndFinish(before, "newer", 6);
        readAndFinish(before, "orphan", 9);
        before.flush("newer", false);
        BrowserDownloadDataBudget reopened = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.OFF, 0), () -> 91);
        reopened.retainCheckpoints(new java.util.HashSet<>(java.util.Arrays.asList("older", "newer")));
        check(reopened.jobBytes("older") == 4 && reopened.jobBytes("newer") == 6,
                "two recovered transfers retain separate byte counts");
        check(reopened.jobBytes("orphan") == 0 && reopened.dailyBytes() == 19 && store.saved.jobs.size() == 2,
                "orphan cleanup leaves aggregate daily accounting intact");
        BrowserDownloadDataBudget again = new BrowserDownloadDataBudget(store,
                () -> limit(BrowserDownloadDataBudget.Scope.OFF, 0), () -> 91);
        check(again.jobBytes("older") == 4 && again.jobBytes("newer") == 6 && again.dailyBytes() == 19,
                "separate counters survive a second restart");
    }

    private static BrowserDownloadDataBudget.Limit limit(BrowserDownloadDataBudget.Scope scope, long bytes) {
        return new BrowserDownloadDataBudget.Limit(scope, bytes);
    }

    private static void readAndFinish(BrowserDownloadDataBudget budget, String job, int count) throws IOException {
        try(InputStream input = budget.meter(job, new ByteArrayInputStream(new byte[count]), READY)) {
            if (input.read(new byte[count]) != count) throw new AssertionError("Unexpected fixture limit");
        }
    }

    private interface Step { void run() throws IOException; }

    private static void expectLimit(Step next, BrowserDownloadDataBudget.Scope scope) throws IOException {
        try { next.run(); }
        catch (BrowserDownloadDataBudget.LimitExceeded expected) {
            check(expected.scope == scope, "exact budget scope reported");
            return;
        }
        throw new AssertionError("Expected budget exhaustion");
    }

    private static void expectFailure(Step next, String message) throws IOException {
        try { next.run(); }
        catch (IOException expected) {
            check(expected.getMessage().contains(message), "observed the intended transport/journal failure");
            return;
        }
        throw new AssertionError("Expected a transfer exception");
    }

    private static void check(boolean result, String description) {
        if (!result) throw new AssertionError(description);
        checks++;
    }

    private static final class MemoryStore implements BrowserDownloadDataBudget.Store {
        volatile BrowserDownloadDataBudget.Snapshot saved;
        boolean fail;
        @Override public BrowserDownloadDataBudget.Snapshot read() { return saved; }
        @Override public void write(BrowserDownloadDataBudget.Snapshot snapshot) throws IOException {
            if (fail) throw new IOException("Cannot persist the fixture journal");
            saved = snapshot;
        }
    }
}
