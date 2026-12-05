package dev.fastsearch.android;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** One process-wide byte ledger. Counts HTTP response bytes returned by the TLS stream. */
final class BrowserDownloadDataBudget {
    private static final int READ_SIZE = 32 * 1024;
    private static final long JOURNAL_STEP = 512 * 1024;
    static final int MAX_LIVE_JOBS = 128;
    static final String UNAVAILABLE = "Couldn’t save download data usage.";
    static final String PAUSED = "Download data limit reached";
    static final String PAUSED_RESTART = "Download data limit reached; the transfer must restart";
    static final String PAUSED_REFRESH = "Download data limit reached; refresh the link";

    static int pauseCode(String message) {
        if (PAUSED.equals(message)) return 1;
        if (PAUSED_RESTART.equals(message)) return 2;
        if (PAUSED_REFRESH.equals(message)) return 3;
        return 0;
    }

    static String pauseMessage(int code, String fallback) {
        switch (code) {
            case 1: return PAUSED;
            case 2: return PAUSED_RESTART;
            case 3: return PAUSED_REFRESH;
            default: return fallback;
        }
    }

    static String pauseMessage(boolean restart, boolean needsLink) {
        return needsLink ? PAUSED_REFRESH : restart ? PAUSED_RESTART : PAUSED;
    }

    enum Scope { OFF, EACH_DOWNLOAD, DAILY }

    static final class Limit {
        final Scope scope;
        final long bytes;

        Limit(Scope scope, long bytes) {
            if (scope == null || bytes < 0 || scope != Scope.OFF && bytes == 0)
                throw new IllegalArgumentException("Invalid download data limit");
            this.scope = scope;
            this.bytes = bytes;
        }
    }

    static final class Snapshot {
        final long day, daily;
        final Map<String, Long> jobs;

        Snapshot(long day, long daily, Map<String, Long> jobs) {
            if (daily < 0 || jobs.size() > MAX_LIVE_JOBS) throw new IllegalArgumentException("Invalid download usage");
            this.day = day;
            this.daily = daily;
            Map<String, Long> copy = new HashMap<>(jobs);
            for (Map.Entry<String, Long> row : copy.entrySet()) {
                if (row.getKey() == null || row.getKey().isEmpty() || row.getKey().length() > 64
                        || row.getValue() == null || row.getValue() < 0)
                    throw new IllegalArgumentException("Invalid job usage");
            }
            this.jobs = Collections.unmodifiableMap(copy);
        }
    }

    interface Store {
        Snapshot read() throws IOException;
        void write(Snapshot snapshot) throws IOException;
    }

    private static final class Account {
        long observed, pending, durable;
        boolean retired;
        Account(long used) { observed = durable = used; }
    }

    private final Store store;
    private final Supplier<Limit> configuration;
    private final LongSupplier calendarDay;
    private final Map<String, Account> jobs = new HashMap<>();
    private Account daily;
    private long day;

    BrowserDownloadDataBudget(Store store, Supplier<Limit> configuration, LongSupplier calendarDay) throws IOException {
        this.store = Objects.requireNonNull(store);
        this.configuration = Objects.requireNonNull(configuration);
        this.calendarDay = Objects.requireNonNull(calendarDay);
        Snapshot saved = store.read();
        day = saved == null ? calendarDay.getAsLong() : saved.day;
        daily = new Account(saved == null ? 0 : saved.daily);
        if (saved != null) {
            for (Map.Entry<String, Long> row : saved.jobs.entrySet())
                jobs.put(row.getKey(), new Account(row.getValue()));
        }
    }

    private static long add(long a, long b) {
        return b > Long.MAX_VALUE - a ? Long.MAX_VALUE : a + b;
    }

    private static BrowserDownloadDataBudget.LimitExceeded exhausted(Limit limit) {
        return new LimitExceeded(limit.scope);
    }

    private Account account(String id) throws IOException {
        if (id == null || id.isEmpty() || id.length() > 64) throw new IOException("Invalid download usage identifier");
        Account job = jobs.get(id);
        if (job == null) {
            if (jobs.size() >= MAX_LIVE_JOBS) throw new IOException("The download usage ledger is full.");
            job = new Account(0);
            jobs.put(id, job);
        }
        if (job.retired) throw new InterruptedIOException("Download transfer ended.");
        return job;
    }

    /** Block a new HTTPS handshake once its current scope is already exhausted. */
    synchronized void checkBeforeConnect(String id) throws IOException {
        rollDay();
        Limit limit = configuration.get();
        Account selected = selected(limit, account(id));
        if (selected != null && selected.observed >= limit.bytes) throw exhausted(limit);
    }

    InputStream meter(String id, InputStream response, BrowserDownloadProtocol.Gate gate) {
        return new InputStream() {
            private final byte[] one = new byte[1];

            @Override public int read() throws IOException {
                return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.requireNonNull(bytes);
                if (offset < 0 || length < 0 || length > bytes.length - offset) throw new IndexOutOfBoundsException();
                if (length == 0) return 0;
                Lease grant = reserve(id, Math.min(length, READ_SIZE), gate);
                int observed = 0;
                try {
                    int count = response.read(bytes, offset, grant.bytes);
                    observed = Math.max(0, count);
                    return count;
                } catch (InterruptedIOException interrupted) {
                    observed = Math.max(0, Math.min(grant.bytes, interrupted.bytesTransferred));
                    throw interrupted;
                } finally {
                    settle(id, grant, observed);
                }
            }

            @Override public void close() throws IOException { response.close(); }
        };
    }

    static final class Unavailable extends IOException {
        private static final long serialVersionUID = 1L;

        Unavailable(IOException cause) {
            super(UNAVAILABLE, cause);
        }
    }

    static final class LimitExceeded extends IOException {
        private static final long serialVersionUID = 1L;
        final Scope scope;

        private LimitExceeded(Scope scope) {
            super("The download data limit was reached.");
            this.scope = scope;
        }
    }

    private static final class Lease {
        final Account all, job;
        final int bytes;

        Lease(Account all, Account job, int bytes) {
            this.all = all;
            this.job = job;
            this.bytes = bytes;
        }
    }

    private Lease reserve(String id, int requested, BrowserDownloadProtocol.Gate gate) throws IOException {
        for (;;) {
            gate.check();
            synchronized (this) {
                rollDay();
                if (calendarDay.getAsLong() > day) {
                    awaitSettlement();
                    continue;
                }
                Limit limit = configuration.get();
                Account job = account(id);
                Account selected = selected(limit, job);
                int bytes = requested;
                if (selected != null) {
                    if (selected.observed >= limit.bytes) throw exhausted(limit);
                    long left = Math.max(0, limit.bytes - add(selected.observed, selected.pending));
                    if (left == 0) {
                        awaitSettlement();
                        continue;
                    }
                    bytes = (int) Math.min(requested, left);
                }
                long targetDay = required(daily, bytes);
                long targetJob = required(job, bytes);
                if (targetDay > daily.durable || targetJob > job.durable) {
                    long journalDay = journal(daily, targetDay, selected == daily ? limit.bytes : Long.MAX_VALUE);
                    long journalJob = journal(job, targetJob, selected == job ? limit.bytes : Long.MAX_VALUE);
                    Map<String, Long> records = durableJobs();
                    records.put(id, journalJob);
                    persist(new Snapshot(day, journalDay, records));
                    daily.durable = journalDay;
                    job.durable = journalJob;
                }
                daily.pending += bytes;
                job.pending += bytes;
                return new Lease(daily, job, bytes);
            }
        }
    }

    private Account selected(Limit limit, Account job) {
        return limit.scope == Scope.OFF ? null : limit.scope == Scope.DAILY ? daily : job;
    }

    private static long required(Account account, int bytes) {
        return add(add(account.observed, account.pending), bytes);
    }

    private static long journal(Account account, long required, long ceiling) {
        if (required <= account.durable) return account.durable;
        return Math.max(required, Math.min(ceiling, add(account.durable, JOURNAL_STEP)));
    }

    private synchronized void settle(String id, Lease lease, int observed) throws IOException {
        lease.all.pending -= lease.bytes;
        lease.job.pending -= lease.bytes;
        lease.all.observed = add(lease.all.observed, observed);
        lease.job.observed = add(lease.job.observed, observed);
        notifyAll();
        if (lease.job.retired && lease.job.pending == 0) flush(id, true);
    }

    private void awaitSettlement() throws InterruptedIOException {
        try { wait(50); }
        catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Download data accounting was interrupted.");
        }
    }

    private void rollDay() throws IOException {
        long current = calendarDay.getAsLong();
        // A request that crosses midnight remains charged to the day on which its read began.
        if (current <= day || daily.pending != 0) return;
        persist(new Snapshot(current, 0, durableJobs()));
        day = current;
        daily = new Account(0);
    }

    private void persist(Snapshot snapshot) throws IOException {
        try {
            store.write(snapshot);
        } catch (IOException failure) {
            throw new Unavailable(failure);
        }
    }

    private Map<String, Long> durableJobs() {
        Map<String, Long> records = new HashMap<>();
        for (Map.Entry<String, Account> row : jobs.entrySet()) records.put(row.getKey(), row.getValue().durable);
        return records;
    }

    synchronized long dailyBytes() { return daily.observed; }

    synchronized long currentDayBytes() throws IOException {
        rollDay();
        return calendarDay.getAsLong() > day ? 0 : daily.observed;
    }

    /** Compatibility path for the current single-active-slot service. */
    synchronized void retainCheckpoint(String id) throws IOException {
        retainCheckpoints(id == null ? Collections.emptySet() : Collections.singleton(id));
    }

    /** Startup-only cleanup after every resumable record has been validated. */
    synchronized void retainCheckpoints(java.util.Set<String> resumableIds) throws IOException {
        Objects.requireNonNull(resumableIds, "Resumable IDs");
        Map<String, Long> records = durableJobs();
        if (!records.keySet().retainAll(resumableIds)) return;
        if (daily.pending != 0) throw new IOException("Cannot prune download usage during a transfer.");
        store.write(new Snapshot(day, daily.durable, records));
        jobs.keySet().retainAll(records.keySet());
    }

    synchronized long jobBytes(String id) {
        Account job = jobs.get(id);
        return job == null ? 0 : job.observed;
    }

    /** Called after a transfer quiesces. Discard only jobs with no remaining resume path. */
    synchronized void flush(String id, boolean finished) throws IOException {
        rollDay();
        Account terminal = jobs.get(id);
        if (finished && terminal != null) terminal.retired = true;
        boolean remove = finished && terminal != null && terminal.pending == 0;
        Map<String, Long> records = new HashMap<>();
        for (Map.Entry<String, Account> row : jobs.entrySet()) {
            if (!remove || !row.getKey().equals(id)) {
                Account account = row.getValue();
                records.put(row.getKey(), add(account.observed, account.pending));
            }
        }
        long current = add(daily.observed, daily.pending);
        store.write(new Snapshot(day, current, records));
        if (remove) jobs.remove(id);
        daily.durable = current;
        for (Map.Entry<String, Long> row : records.entrySet()) jobs.get(row.getKey()).durable = row.getValue();
    }
}
