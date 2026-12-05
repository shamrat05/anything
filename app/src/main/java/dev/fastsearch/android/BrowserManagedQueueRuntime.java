package dev.fastsearch.android;

import android.content.Context;

import org.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Ordered app-owned direct/HLS jobs. The foreground service owns notifications and calls tick. */
final class BrowserManagedQueueRuntime {
    private static final class Row {
        final BrowserDownloadService.Job job;
        boolean manualHold;
        boolean refreshReady;
        boolean awaitingSettle;
        boolean reviewedRetry;

        Row(BrowserDownloadService.Job job, boolean manualHold) {
            this.job = job;
            this.manualHold = manualHold;
        }
    }

    private final Context app;
    private final BrowserManagedDownloadRecords records;
    private final BrowserManagedQueueOrder order;
    private final LinkedHashMap<String, Row> live = new LinkedHashMap<>();
    private int unreadable;

    /** Must run before any old-format worker starts; caller keeps the feature off on failure. */
    static BrowserManagedQueueRuntime open(Context context) throws IOException {
        BrowserManagedQueueRuntime queue = new BrowserManagedQueueRuntime(context.getApplicationContext());
        queue.records.migrateLegacy();
        BrowserManagedDownloadRecords.Catalog catalog = queue.records.catalog();
        Set<String> seen = new HashSet<>(catalog.validIds);
        seen.addAll(catalog.rejectedIds);
        BrowserDownloadDataSettings.retainQueueRecords(queue.app, seen);
        queue.unreadable = catalog.rejectedIds.size();
        for (String id : queue.order.restoreOrder(catalog.validIds)) {
            JSONObject fields = queue.records.readFields(id);
            if (fields == null) continue;
            BrowserDownloadCheckpoint bound = queue.records.checkpoint(id);
            BrowserDownloadService.Job job;
            if ("hls".equals(fields.optString("kind"))) {
                BrowserHlsJob hls = BrowserHlsJob.restoreManaged(queue.app, bound, fields);
                job = hls == null ? null : new BrowserDownloadService.Job(id, null, hls,
                        BrowserRules.browsingHttps(fields.optString("page", null)));
            } else {
                BrowserDownloadCheckpoint.Saved directFields = BrowserDownloadCheckpoint.parseDirect(fields);
                BrowserDirectDownload direct = directFields == null ? null
                        : BrowserDirectDownload.restoreManaged(queue.app, bound, directFields);
                job = direct == null ? null : new BrowserDownloadService.Job(id, direct, null, directFields.page);
            }
            if (job != null) queue.live.put(id, new Row(job, true));
            else queue.unreadable++;
        }
        return queue;
    }

    private BrowserManagedQueueRuntime(Context app) {
        this.app = app;
        this.records = new BrowserManagedDownloadRecords(app, BrowserDownloadQueuePolicy.MAX_LIVE_JOBS);
        this.order = new BrowserManagedQueueOrder(app);
    }

    /** Admission persists an approved job before exposing it to the foreground scheduler. */
    synchronized BrowserDownloadService.Job admit(BrowserDirectDownload direct, BrowserHlsJob hls, URI source)
            throws IOException {
        if ((direct == null) == (hls == null) || !BrowserDownloadQueuePolicy.canAccept(snapshot())
                || live.size() + unreadable >= BrowserDownloadQueuePolicy.MAX_LIVE_JOBS)
            throw new IOException("The managed download queue is full or the job is invalid.");
        String id = UUID.randomUUID().toString();
        BrowserDownloadCheckpoint bound = records.checkpoint(id);
        if (direct != null) direct.attachManagedCheckpoint(id, source, bound);
        else hls.attachManagedCheckpoint(id, source, bound);
        List<String> ids = new ArrayList<>(live.keySet());
        ids.add(id);
        try {
            order.writeOrder(ids);
        } catch (IOException failure) {
            // If the checkpoint did reach storage, leave it held for conservative recovery.
            unreadable++;
            throw failure;
        }
        BrowserDownloadService.Job job = new BrowserDownloadService.Job(id, direct, hls, source);
        live.put(id, new Row(job, false));
        return job;
    }

    synchronized BrowserDownloadService.Job find(String id) {
        Row row = live.get(id);
        return row == null ? null : row.job;
    }

    synchronized List<BrowserDownloadService.Job> jobs() {
        List<BrowserDownloadService.Job> jobs = new ArrayList<>();
        for (Row row : live.values()) jobs.add(row.job);
        return Collections.unmodifiableList(jobs);
    }

    synchronized int statusLabel(BrowserDownloadService.Job job) {
        Row row = live.get(job.id);
        if (row == null || row.job != job) return 0;
        BrowserDownloadQueuePolicy.Entry entry = entry(row);
        switch (entry.stage) {
            case SAVING: return R.string.browser_managed_queue_state_saving;
            case RUNNING:
                return BrowserTransferConditions.waiting(job.message()) ? R.string.browser_managed_queue_state_waiting
                        : R.string.browser_managed_queue_state_running;
            case PAUSING: return R.string.browser_managed_queue_state_stopping;
            case TERMINAL:
                if (job.cancelled()) return R.string.browser_managed_queue_state_cancelled;
                if (job.failed()) return R.string.browser_managed_queue_state_failed;
                return R.string.browser_managed_queue_state_finished;
            case NEEDS_REVIEW: return R.string.browser_managed_queue_state_review;
            case READY:
                return entry.manualHold ? R.string.browser_managed_queue_state_paused
                        : R.string.browser_managed_queue_state_queued;
            default: return 0;
        }
    }

    synchronized void tick(int limit) {
        for (String id : BrowserDownloadQueuePolicy.starts(snapshot(), limit)) {
            Row row = live.get(id);
            try (BrowserManagedDownloadDispatch.Slot slot = BrowserManagedDownloadDispatch.reserve(id, limit)) {
                if (slot == null) continue;
                boolean accepted = row.job.direct != null
                        ? row.job.direct.startManaged(slot) : row.job.hls.startManaged(slot);
                if (accepted) { row.refreshReady = false; row.reviewedRetry = false; row.awaitingSettle = true; }
                else row.manualHold = true;
            }
        }
    }

    synchronized boolean setHeld(String id, boolean hold) {
        Row row = live.get(id);
        if (row == null || row.job.finished() || row.job.saving()) return false;
        if (!hold && row.job.needsLink() && !row.refreshReady) return false;
        if (hold && BrowserManagedDownloadDispatch.isReserved(id) && !row.job.pausable()) return false;
        settle(row);
        row.manualHold = hold;
        if (!hold) row.reviewedRetry = true;
        if (hold && row.job.pausable()) row.job.pause();
        return true;
    }

    synchronized void pauseAll() {
        BrowserDownloadQueuePolicy.PausePlan plan = BrowserDownloadQueuePolicy.pauseAll(snapshot());
        for (String id : plan.hold) live.get(id).manualHold = true;
        for (String id : plan.pause) live.get(id).job.pause();
    }

    synchronized void resumeAll() {
        for (String id : BrowserDownloadQueuePolicy.resumeAll(snapshot())) live.get(id).manualHold = false;
    }

    synchronized boolean prepareRefresh(BrowserDownloadService.Job job, URI replacement,
            BrowserHlsPlan.Playlist playlist, BrowserDownloadProtocol.PlaybackContext playback) {
        Row row = live.get(job.id);
        if (row == null || row.job != job || !job.paused() || BrowserManagedDownloadDispatch.isReserved(job.id))
            return false;
        boolean accepted = job.direct != null
                ? job.direct.prepareManagedRefresh(replacement, playback)
                : job.hls.prepareManagedRefresh(playlist, playback);
        if (accepted) {
            row.refreshReady = true;
            row.manualHold = false;
        }
        return accepted;
    }

    /** Terminal rows may be removed only after delivering their result notification. */
    synchronized void retireNotified(String id) {
        Row row = live.get(id);
        if (row == null || !row.job.finished() || !row.job.resultDelivered
                || BrowserManagedDownloadDispatch.isReserved(id)) return;
        live.remove(id);
    }

    private static void settle(Row row) {
        if (row.awaitingSettle && !BrowserManagedDownloadDispatch.isReserved(row.job.id)) {
            row.awaitingSettle = false;
            // A failed/paused worker must not spin by immediately launching again.
            if (!row.job.finished()) row.manualHold = true;
        }
    }

    private List<BrowserDownloadQueuePolicy.Entry> snapshot() {
        List<BrowserDownloadQueuePolicy.Entry> snapshot = new ArrayList<>();
        for (Row row : live.values()) snapshot.add(entry(row));
        return snapshot;
    }

    private static BrowserDownloadQueuePolicy.Entry entry(Row row) {
        BrowserDownloadService.Job job = row.job;
            boolean active = BrowserManagedDownloadDispatch.isReserved(job.id);
            settle(row);
            BrowserDownloadQueuePolicy.Stage stage;
            if (job.saving()) stage = BrowserDownloadQueuePolicy.Stage.SAVING;
            else if (active) stage = job.pausable() ? BrowserDownloadQueuePolicy.Stage.RUNNING
                    : BrowserDownloadQueuePolicy.Stage.PAUSING;
            else if (job.finished()) stage = BrowserDownloadQueuePolicy.Stage.TERMINAL;
            else if (job.needsLink() && !row.refreshReady) stage = BrowserDownloadQueuePolicy.Stage.NEEDS_REVIEW;
            else if (BrowserDownloadDataBudget.pauseCode(job.message()) != 0 && !row.refreshReady && !row.reviewedRetry)
                stage = BrowserDownloadQueuePolicy.Stage.NEEDS_REVIEW;
            else stage = BrowserDownloadQueuePolicy.Stage.READY;
        return new BrowserDownloadQueuePolicy.Entry(job.id, stage, row.manualHold, job.pausable());
    }
}
