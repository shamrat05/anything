package dev.fastsearch.android;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Receive-only runtime. The UI owns independent review and approval before starting one transfer.
 * The result is a revocable private receipt, never a path, URI, share or automatic publication.
 * The isolated debug QA sheet can separately approve one explicitly selected Downloads copy.
 */
final class BrowserTorrentReceiveRuntime implements AutoCloseable, Application.ActivityLifecycleCallbacks {
    private static final long REVIEW_UI_MS = 30_000L, CONTROL_PULSE_MS = 350L;
    private final Activity owner;
    private final Application application;
    private final Context app;
    private final BooleanSupplier regularWindowAllowed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread thread = new Thread(task, "AnythingPrivateTorrentReceive");
                thread.setDaemon(true);
                return thread;
            });
    private final BrowserTorrentPrivateStagingSink sink;
    private final BrowserTorrentTransferCoordinator coordinator;
    private final AtomicReference<BrowserTorrentAndroidPieceReceiver> route = new AtomicReference<>();
    private final Runnable pulse = this::refresh;
    private volatile boolean workerAllowed;
    private boolean optIn, foreground, closed, pulsePosted;
    private Review draft;
    private Job active;

    private BrowserTorrentReceiveRuntime(Activity owner, Context app, BooleanSupplier allowed,
            BrowserTorrentPrivateStagingSink sink) {
        this.owner = owner;
        this.app = app;
        application = owner.getApplication();
        regularWindowAllowed = allowed;
        this.sink = sink;
        coordinator = new BrowserTorrentTransferCoordinator(SystemClock::elapsedRealtime,
                this::requirePinnedRoute);
        application.registerActivityLifecycleCallbacks(this);
    }

    /**
     * Future host hook: construct only for the owning Activity, supply a live policy predicate
     * that is false in a private/forbidden window, and invoke enterForeground for an already
     * resumed owner. Keep the opt-in off until the user explicitly enables receive-only mode.
     */
    static BrowserTorrentReceiveRuntime forActivity(Activity owner, BooleanSupplier regularWindowAllowed)
            throws IOException {
        requireMain();
        if (owner == null || owner.isFinishing() || owner.isDestroyed() || regularWindowAllowed == null)
            throw denied("A live regular browser window policy is required.");
        Context app = owner.getApplicationContext();
        if (app == null || owner.getApplication() == null)
            throw denied("The Android app context is unavailable.");
        BrowserTorrentPrivateStagingSink sink = BrowserTorrentPrivateStagingSink.forApp(app);
        return new BrowserTorrentReceiveRuntime(owner, app, regularWindowAllowed, sink);
    }

    /** The host calls this immediately when a private window or other policy state changes. */
    void windowPolicyChanged() {
        requireMain();
        reconcile();
    }

    /** The host may call only for its already-resumed owner when attaching this controller. */
    void enterForeground() {
        requireMain();
        if (!closed) {
            foreground = true;
            reconcile();
        }
    }

    /** Changes consent to use the feature, not consent to contact any specific endpoint. */
    void setEnabled(boolean explicitlyOn) {
        requireMain();
        if (closed) return;
        optIn = explicitlyOn;
        reconcile();
    }

    boolean enabled() {
        requireMain();
        reconcile();
        return workerAllowed;
    }

    /** No peer I/O. The host must supply locally parsed, validated v1 metadata. */
    Review review(BrowserTorrentIntake.Torrent validatedMetadata, byte[] exactPeerIp, int exactPort,
            int[] selectedFiles) throws IOException {
        return review(validatedMetadata, exactPeerIp, exactPort, selectedFiles, null);
    }

    /** Handoff may require the Android Network on which its candidate was obtained. */
    Review review(BrowserTorrentIntake.Torrent validatedMetadata, byte[] exactPeerIp, int exactPort,
            int[] selectedFiles, Network expectedNetwork) throws IOException {
        requireMain();
        available();
        if (active != null) throw denied("Cancel or discard the current private receipt before reviewing another.");
        invalidateDraft();
        BrowserTorrentTransferCoordinator.Endpoint endpoint =
                BrowserTorrentTransferCoordinator.Endpoint.publicTcp(exactPeerIp, exactPort);
        BrowserTorrentAndroidPieceReceiver pinned = BrowserTorrentAndroidPieceReceiver.pin(app, endpoint);
        boolean accepted = false;
        try {
            if (expectedNetwork != null && !pinned.matchesExactNetwork(expectedNetwork))
                throw denied("The candidate network changed before the direct peer was pinned.");
            if (!route.compareAndSet(null, pinned))
                throw denied("The previous Android route is still closing.");
            BrowserTorrentTransferCoordinator.Review checked = coordinator.review(validatedMetadata,
                    endpoint, pinned.networkKey(), selectedFiles);
            if (!uiPolicy() || !workerAllowed) throw stopped();
            draft = new Review(this, checked, pinned, validatedMetadata);
            accepted = true;
            schedulePulse();
            return draft;
        } finally {
            if (!accepted) closeRoute(pinned);
        }
    }

    enum Consent { RECEIVE_ONCE_FROM_EXACT_PEER_AND_NETWORK_INTO_PRIVATE_CACHE }

    Approval approve(Review review, Consent consent) throws IOException {
        requireMain();
        available();
        if (review == null || review.runtime != this || review != draft || !draftIsFresh(review)
                || consent != Consent.RECEIVE_ONCE_FROM_EXACT_PEER_AND_NETWORK_INTO_PRIVATE_CACHE)
            throw denied("A fresh exact peer, network and file selection must be explicitly approved.");
        BrowserTorrentTransferCoordinator.Permit permit = coordinator.approve(review.approval,
                BrowserTorrentTransferCoordinator.Consent.RECEIVE_ONCE_FROM_REVIEWED_ENDPOINT_WITHOUT_UPLOAD);
        return new Approval(review, permit);
    }

    /**
     * Idempotent for a consumed approval. No queueing: if a prior worker has not relinquished the
     * single lane, this request fails and a fresh independent approval is needed.
     */
    Job start(Approval approval) throws IOException {
        requireMain();
        if (approval == null || approval.review.runtime != this) throw denied("Unowned receive approval.");
        if (approval.job != null) return approval.job;
        available();
        if (approval.review != draft || !draftIsFresh(approval.review) || active != null)
            throw denied("The exact current approval has expired or was revoked.");
        BrowserTorrentTransferCoordinator.Job claimed = coordinator.claim(approval.permit);
        Job job = new Job(this, claimed, approval.review);
        approval.job = job;
        draft = null;
        active = job;
        FutureTask<Void> task = new FutureTask<>(() -> {
            try {
                coordinator.execute(job.claimed, job.review.pinned, sink);
            } catch (IOException | RuntimeException failed) {
                // The coordinator owns terminal state/cleanup. No raw provider or peer errors here.
            } finally {
                main.post(() -> settle(job));
            }
            return null;
        });
        job.task = task;
        try {
            worker.execute(task);
        } catch (RejectedExecutionException busy) {
            stop(job);
            throw denied("The previous receive worker has not closed. Review again when it stops.");
        }
        schedulePulse();
        return job;
    }

    /** Cancel a pending offline review or approved-but-unstarted job. */
    void cancelReview() {
        requireMain();
        invalidateDraft();
    }

    /** Cancels transfer or revokes an already sealed private stage. No automatic cleanup elsewhere. */
    void cancel(Job job) {
        requireMain();
        own(job);
        if (active == job) stop(job);
    }

    BrowserTorrentTransferCoordinator.State state(Job job) {
        requireMain();
        own(job);
        reconcile();
        return coordinator.state(job.claimed);
    }

    BrowserTorrentPrivateStagingSink.Receipt privateReceipt(Job job) {
        requireMain();
        own(job);
        reconcile();
        if (!workerAllowed || active != job) return null;
        BrowserTorrentTransferCoordinator.VerifiedReceipt verified = coordinator.verifiedSummary(job.claimed);
        if (verified == null) return null;
        BrowserTorrentPrivateStagingSink.Receipt receipt = sink.sealedReceipt();
        if (receipt == null || !receipt.infoHash.equals(verified.infoHash)
                || receipt.selectedBytes != verified.bytes || receipt.files.size() != verified.files.size()
                || !receipt.isLive()) return null;
        for (int i = 0; i < verified.files.size(); i++) {
            BrowserTorrentTransferCoordinator.SelectedFile expected = verified.files.get(i);
            BrowserTorrentPrivateStagingSink.ReceiptFile actual = receipt.files.get(i);
            if (actual.index != expected.index || actual.bytes != expected.length
                    || !actual.originalPath.equals(expected.path)) return null;
        }
        if (!uiPolicy()) {
            reconcile();
            return null;
        }
        return receipt;
    }

    boolean canReviewDownloads(Job job) {
        requireMain();
        return BrowserTorrentRuntimeOneFileExport.available(app) && active == job
                && job != null && job.runtime == this && !job.downloadsClaimed.get();
    }

    /** UI-only source minting; the worker receives a fixed index and count, not a user path. */
    BrowserTorrentRuntimeOneFileExport.Review reviewDownloads(Job job, int exactlySelectedIndex)
            throws IOException {
        requireMain();
        if (!canReviewDownloads(job)) throw stopped();
        BrowserTorrentPrivateStagingSink.Receipt receipt = privateReceipt(job);
        if (receipt == null) throw stopped();
        for (BrowserTorrentPrivateStagingSink.ReceiptFile file : receipt.files) {
            if (file.index != exactlySelectedIndex) continue;
            return BrowserTorrentRuntimeOneFileExport.review(app, receipt, file,
                    gate -> sink.copySealedFile(receipt, file.index, file.bytes, gate),
                    () -> workerAllowed && receipt.isLive()
                            && coordinator.state(job.claimed) == BrowserTorrentTransferCoordinator.State.VERIFIED_PRIVATE,
                    job.downloadsClaimed);
        }
        throw stopped();
    }

    /** Exact complete sealed snapshot capability for the isolated optional seed QA bridge only. */
    SeedSource completeSeedSource(Job job) {
        requireMain();
        if (!BrowserTorrentRuntimeOneFileExport.available(app) || job == null
                || job.runtime != this || active != job) return null;
        if (job.seedSource != null) return job.seedSource.available() ? job.seedSource : null;
        BrowserTorrentIntake.Torrent torrent = job.review.metadata;
        if (torrent.privateTorrent || torrent.totalLength <= 0
                || torrent.totalLength > BrowserTorrentPrivateStagingSink.MAX_QA_SNAPSHOT_BYTES
                || torrent.files.isEmpty() || torrent.files.size() > 32
                || torrent.pieceLength < 1 || torrent.pieceLength > 1024 * 1024
                || torrent.pieceCount < 1 || torrent.pieceCount > 256) return null;
        BrowserTorrentPrivateStagingSink.Receipt receipt = privateReceipt(job);
        if (receipt == null || !torrent.infoHashHex.equals(receipt.infoHash)
                || receipt.selectedBytes != torrent.totalLength || receipt.files.size() != torrent.files.size())
            return null;
        long offset = 0;
        for (int index = 0; index < torrent.files.size(); index++) {
            BrowserTorrentIntake.FileEntry original = torrent.files.get(index);
            BrowserTorrentPrivateStagingSink.ReceiptFile sealed = receipt.files.get(index);
            if (sealed.index != index || sealed.bytes != original.length || !sealed.originalPath.equals(original.path)
                    || original.offset != offset || original.length < 0
                    || original.length > torrent.totalLength - offset) return null;
            offset += original.length;
        }
        if (offset != torrent.totalLength) return null;
        SeedSource source = new SeedSource(this, job, receipt, torrent);
        job.seedSource = source;
        return source.available() ? source : null;
    }

    static final class SeedSource {
        private static final long FRESH_MS = 90_000L;
        final BrowserTorrentIntake.Torrent torrent;
        private final BrowserTorrentReceiveRuntime runtime;
        private final Job job;
        private final BrowserTorrentPrivateStagingSink.Receipt receipt;
        private final long expires = SystemClock.elapsedRealtime() + FRESH_MS;
        private final AtomicBoolean claimed = new AtomicBoolean();

        private SeedSource(BrowserTorrentReceiveRuntime runtime, Job job,
                BrowserTorrentPrivateStagingSink.Receipt receipt, BrowserTorrentIntake.Torrent torrent) {
            this.runtime = runtime; this.job = job; this.receipt = receipt; this.torrent = torrent;
        }

        boolean live() {
            return !Thread.currentThread().isInterrupted()
                    && SystemClock.elapsedRealtime() < expires && runtime.workerAllowed
                    && receipt.isLive()
                    && runtime.coordinator.state(job.claimed)
                            == BrowserTorrentTransferCoordinator.State.VERIFIED_PRIVATE;
        }

        boolean available() { return !claimed.get() && live(); }
        boolean claim() { return live() && claimed.compareAndSet(false, true) && live(); }

        byte[] copyOriginal(int index, BrowserDownloadProtocol.Gate caller) throws IOException {
            if (!available() || index < 0 || index >= receipt.files.size() || caller == null) throw stopped();
            BrowserTorrentPrivateStagingSink.ReceiptFile exact = receipt.files.get(index);
            if (exact.index != index) throw stopped();
            return runtime.sink.copySealedFile(receipt, index, exact.bytes, () -> {
                caller.check();
                if (!available()) throw stopped();
            });
        }
    }

    private void requirePinnedRoute(BrowserTorrentTransferCoordinator.Endpoint endpoint,
            BrowserTorrentTransferCoordinator.NetworkKey network) throws IOException {
        BrowserTorrentAndroidPieceReceiver pinned = route.get();
        if (!workerAllowed || pinned == null) throw stopped();
        pinned.requireCurrent(endpoint, network);
        if (!workerAllowed || route.get() != pinned) throw stopped();
    }

    private void available() throws IOException {
        reconcile();
        if (!workerAllowed) throw denied("Explicit receive-only opt-in in the live regular window is required.");
    }

    private boolean uiPolicy() {
        if (closed || !foreground || !optIn || owner.isFinishing() || owner.isDestroyed()) return false;
        try { return regularWindowAllowed.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void reconcile() {
        boolean allowed = uiPolicy();
        workerAllowed = allowed;
        if (allowed) {
            coordinator.setEnabled(true);
        } else {
            // Close a socket still inside Receiver.open before any slower private stage cleanup.
            try {
                if (active != null) stop(active);
            } finally {
                invalidateDraft();
                removePulse();
                coordinator.setEnabled(false);
            }
        }
    }

    private void refresh() {
        pulsePosted = false;
        reconcile();
        if (!workerAllowed) return;
        if (draft != null && !draftIsFresh(draft)) invalidateDraft();
        if (active != null) {
            coordinator.revokeExpiredOrChanged();
            settleInactive(active);
        }
        schedulePulse();
    }

    private void schedulePulse() {
        if (!pulsePosted && workerAllowed && (draft != null || active != null)) {
            pulsePosted = true;
            main.postDelayed(pulse, CONTROL_PULSE_MS);
        }
    }

    private void removePulse() {
        main.removeCallbacks(pulse);
        pulsePosted = false;
    }

    private boolean draftIsFresh(Review review) {
        if (SystemClock.elapsedRealtime() >= review.expires || route.get() != review.pinned) return false;
        try {
            BrowserTorrentTransferCoordinator.Selection selection = review.approval.selection;
            requirePinnedRoute(selection.endpoint, selection.network);
            return true;
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    private void invalidateDraft() {
        Review old = draft;
        draft = null;
        if (old != null) closeRoute(old.pinned);
    }

    private void own(Job job) {
        if (job == null || job.runtime != this) throw new IllegalArgumentException("Unowned receive job.");
    }

    private void settle(Job job) {
        if (active != job) return;
        job.task = null;
        reconcile();
        if (active == job) settleInactive(job);
        schedulePulse();
    }

    private void settleInactive(Job job) {
        BrowserTorrentTransferCoordinator.State state = coordinator.state(job.claimed);
        if (state == BrowserTorrentTransferCoordinator.State.FAILED
                || state == BrowserTorrentTransferCoordinator.State.CANCELLED) stop(job);
    }

    private void stop(Job job) {
        if (active == job) active = null;
        // Close the exact socket even when cancellation happens before PieceSession is assigned.
        closeRoute(job.review.pinned);
        coordinator.cancel(job.claimed);
        if (job.task != null) job.task.cancel(true);
        job.task = null;
    }

    private void closeRoute(BrowserTorrentAndroidPieceReceiver pinned) {
        route.compareAndSet(pinned, null);
        pinned.close();
    }

    @Override public void close() {
        requireMain();
        if (closed) return;
        closed = true;
        foreground = false;
        optIn = false;
        try { reconcile(); }
        finally {
            application.unregisterActivityLifecycleCallbacks(this);
            worker.shutdownNow();
        }
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) {}
    @Override public void onActivityStarted(Activity activity) {}
    @Override public void onActivityResumed(Activity activity) {
        if (activity == owner) enterForeground();
    }
    @Override public void onActivityPaused(Activity activity) {
        if (activity == owner) { foreground = false; reconcile(); }
    }
    @Override public void onActivityStopped(Activity activity) {
        if (activity == owner) { foreground = false; reconcile(); }
    }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
    @Override public void onActivityDestroyed(Activity activity) {
        if (activity == owner) close();
    }

    static final class Review {
        final String infoHash, numericEndpoint, networkLabel, disclosure;
        final List<BrowserTorrentTransferCoordinator.SelectedFile> files;
        final long selectedBytes, fullPieceBytes;
        private final BrowserTorrentReceiveRuntime runtime;
        private final BrowserTorrentTransferCoordinator.Review approval;
        private final BrowserTorrentAndroidPieceReceiver pinned;
        private final BrowserTorrentIntake.Torrent metadata;
        private final long expires = SystemClock.elapsedRealtime() + REVIEW_UI_MS;

        private Review(BrowserTorrentReceiveRuntime runtime, BrowserTorrentTransferCoordinator.Review approval,
                BrowserTorrentAndroidPieceReceiver pinned, BrowserTorrentIntake.Torrent metadata) {
            this.runtime = runtime;
            this.approval = approval;
            this.pinned = pinned;
            this.metadata = metadata;
            BrowserTorrentTransferCoordinator.Selection selection = approval.selection;
            infoHash = selection.infoHash;
            numericEndpoint = selection.endpoint.numericLabel;
            networkLabel = "Current validated direct Android network (no VPN or proxy)";
            files = selection.files;
            selectedBytes = selection.selectedBytes;
            fullPieceBytes = selection.fullPieceBytes;
            disclosure = "Connect to this numeric peer once for the exact v1 hash and selected files."
                    + " The peer can see your network address, hash and a one-use peer ID."
                    + " Full pieces can include neighboring file bytes for hash verification;"
                    + " only verified selected bytes are retained in this app's private cache."
                    + " No peer discovery, upload, fallback or public save.";
        }
    }

    static final class Approval {
        private final Review review;
        private final BrowserTorrentTransferCoordinator.Permit permit;
        private Job job;
        private Approval(Review review, BrowserTorrentTransferCoordinator.Permit permit) {
            this.review = review; this.permit = permit;
        }
    }

    static final class Job {
        private final BrowserTorrentReceiveRuntime runtime;
        private final BrowserTorrentTransferCoordinator.Job claimed;
        private final Review review;
        private final AtomicBoolean downloadsClaimed = new AtomicBoolean();
        private SeedSource seedSource;
        private FutureTask<Void> task;
        private Job(BrowserTorrentReceiveRuntime runtime, BrowserTorrentTransferCoordinator.Job claimed,
                Review review) {
            this.runtime = runtime; this.claimed = claimed; this.review = review;
        }
    }

    private static void requireMain() {
        if (Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Torrent runtime controls belong to the main looper.");
    }

    private static InterruptedIOException stopped() {
        return new InterruptedIOException("The reviewed receive-only route is no longer active.");
    }

    private static IOException denied(String message) { return new IOException(message); }
}
