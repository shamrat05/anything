package dev.fastsearch.android;

import java.util.HashMap;
import java.util.Map;

/** Process-wide mixed direct/HLS worker reservations. Waiting and unwinding workers keep their slot. */
final class BrowserManagedDownloadDispatch {
    private static final Object LOCK = new Object();
    private static final Map<String, Slot> ACTIVE = new HashMap<>();

    private static final java.util.concurrent.ThreadPoolExecutor WORKERS = new java.util.concurrent.ThreadPoolExecutor(
            BrowserDownloadQueuePolicy.MAX_ACTIVE_LIMIT, BrowserDownloadQueuePolicy.MAX_ACTIVE_LIMIT,
            30, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(BrowserDownloadQueuePolicy.MAX_ACTIVE_LIMIT),
            work -> {
                Thread worker = new Thread(work, "Anything managed download");
                worker.setDaemon(true);
                return worker;
            },
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static { WORKERS.allowCoreThreadTimeOut(true); }

    private BrowserManagedDownloadDispatch() {}

    /** Returns null for an already admitted ID or when the configured cap is occupied. */
    static Slot reserve(String id, int configuredLimit) {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new IllegalArgumentException("Invalid download ID.");
        synchronized (LOCK) {
            if (ACTIVE.containsKey(id) || ACTIVE.size() >= BrowserDownloadQueuePolicy.activeLimit(configuredLimit))
                return null;
            Slot slot = new Slot(id);
            ACTIVE.put(id, slot);
            return slot;
        }
    }

    static boolean hasReservations() {
        synchronized (LOCK) { return !ACTIVE.isEmpty(); }
    }

    static boolean isReserved(String id) {
        synchronized (LOCK) { return ACTIVE.containsKey(id); }
    }

    static final class Slot implements AutoCloseable {
        private final String id;
        private boolean started;

        private Slot(String id) { this.id = id; }

        /** Submit bounded work and keep the reservation until the worker settles its state. */
        boolean launch(String jobId, Runnable work) {
            java.util.Objects.requireNonNull(work, "Download work");
            if (!begin(jobId)) return false;
            try {
                WORKERS.execute(() -> {
                    try { work.run(); }
                    finally { finish(); }
                });
                return true;
            } catch (java.util.concurrent.RejectedExecutionException unavailable) {
                finish();
                return false;
            }
        }

        /** Consume once, before launching the worker. */
        private boolean begin(String jobId) {
            synchronized (LOCK) {
                if (!id.equals(jobId) || started || ACTIVE.get(id) != this) return false;
                started = true;
                return true;
            }
        }

        /** Call after worker cleanup and quota settlement, or if launch fails after consumption. */
        private void finish() {
            synchronized (LOCK) {
                if (started && ACTIVE.get(id) == this) ACTIVE.remove(id);
            }
        }

        /** Closing from the dispatcher releases only a slot the worker did not consume. */
        @Override public void close() {
            synchronized (LOCK) {
                if (!started && ACTIVE.get(id) == this) ACTIVE.remove(id);
            }
        }
    }
}
