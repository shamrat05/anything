package dev.fastsearch.android;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.InetAddresses;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Isolated .torrentqa.fresh screen for the direct receive-only runtime. Starts with a picked
 * local file or separately reviewed tracker/magnet handoff. No open or share action.
 * A verified private receipt may separately authorize one QA Downloads copy or, for a complete
 * bounded synthetic fixture, open the optional QA seed review. Neither starts automatically.
 */
final class BrowserTorrentReceiveRuntimeSheet {
    private static final String APP_ID = "com.callcraftstudio.anything.torrentqa.fresh";
    private static final int LOCAL_BYTES = 512 * 1024, PAGE_ROWS = 16, MAX_SELECTED = 128;
    private static final int MIN_QA_PORT = 49152;
    private static final int MIN_API = 29;
    private static final long POLL_MS = 250L, LOCAL_MS = 8_000L, EXPORT_WAIT_MS = 17_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor READER = new ThreadPoolExecutor(
            0, 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), job -> {
                Thread thread = new Thread(job, "AnythingReceiveRuntimeQaLocal");
                thread.setDaemon(true);
                return thread;
            });

    private BrowserTorrentReceiveRuntimeSheet() {}

    static boolean available(Activity activity) {
        return BuildConfig.DEBUG && BuildConfig.TORRENT_FIXTURE_LAB
                && Build.VERSION.SDK_INT >= MIN_API && APP_ID.equals(BuildConfig.APPLICATION_ID)
                && activity != null && APP_ID.equals(activity.getPackageName())
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    /** Use only from a distinct local document picker result and live regular-window opt-in. */
    static boolean show(Activity activity, Uri selectedLocalTorrent, BooleanSupplier allowedNow) {
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity) || !allowed(allowedNow))
            return false;
        Sheet screen = new Sheet(activity, allowedNow, null);
        screen.open(selectedLocalTorrent);
        return true;
    }

    /** One reviewed candidate handoff, never automatic selection or connection. */
    static boolean showCandidate(Activity activity, Uri originalDocument, BooleanSupplier allowedNow,
            BrowserTorrentTransferCoordinator.Endpoint exactCandidate, String reviewedHash,
            Network reviewedNetwork, long expiresAt, BooleanSupplier exactListenerClosed) {
        long now = SystemClock.elapsedRealtime();
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity)
                || !BuildConfig.TORRENT_INGRESS_LAB || !allowed(allowedNow)
                || exactCandidate == null || exactCandidate.port < MIN_QA_PORT
                || reviewedHash == null || !reviewedHash.matches("[0-9a-f]{40}")
                || reviewedNetwork == null || expiresAt <= now || expiresAt - now > 60_000L
                || !allowed(exactListenerClosed)) return false;
        Handoff handoff = new Handoff(exactCandidate, reviewedHash, reviewedNetwork,
                expiresAt, exactListenerClosed);
        if (!handoff.current(activity, true) || !localUri(activity, originalDocument)) return false;
        Sheet screen = new Sheet(activity, allowedNow, handoff);
        screen.open(originalDocument);
        return true;
    }

    /** Isolated magnet handoff: immutable verified info, original numeric peer, and no transfer permit. */
    static boolean showVerifiedMagnet(Activity activity, BooleanSupplier allowedNow,
            BrowserTorrentIntake.Torrent verified, String reviewedHash,
            BrowserTorrentTransferCoordinator.Endpoint exactPeer, Network reviewedNetwork,
            long expiresAt, BooleanSupplier closedAndRouteCurrent) {
        long now = SystemClock.elapsedRealtime();
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity) || !allowed(allowedNow)
                || verified == null || verified.privateTorrent || verified.totalLength <= 0
                || verified.files.isEmpty() || verified.pieceCount < 1
                || reviewedHash == null || !reviewedHash.matches("[0-9a-f]{40}")
                || !reviewedHash.equals(verified.infoHashHex) || exactPeer == null || exactPeer.port < MIN_QA_PORT
                || reviewedNetwork == null || expiresAt <= now || expiresAt - now > 45_000L
                || !allowed(closedAndRouteCurrent)) return false;
        Handoff handoff = new Handoff(exactPeer, reviewedHash, reviewedNetwork,
                expiresAt, closedAndRouteCurrent);
        if (!handoff.current(activity, true)) return false;
        Sheet screen = new Sheet(activity, allowedNow, handoff);
        return screen.openVerified(verified);
    }

    private static final class Handoff {
        final BrowserTorrentTransferCoordinator.Endpoint candidate;
        final String hash;
        final Network network;
        final long expiresAt;
        final BooleanSupplier closed;

        Handoff(BrowserTorrentTransferCoordinator.Endpoint candidate, String hash, Network network,
                long expiresAt, BooleanSupplier closed) {
            this.candidate = candidate;
            this.hash = hash;
            this.network = network;
            this.expiresAt = expiresAt;
            this.closed = closed;
        }

        boolean current(Context context, boolean checkAge) {
            if ((checkAge && SystemClock.elapsedRealtime() >= expiresAt) || !allowed(closed)) return false;
            try {
                ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
                if (manager == null || !network.equals(manager.getActiveNetwork())) return false;
                NetworkCapabilities caps = manager.getNetworkCapabilities(network);
                LinkProperties link = manager.getLinkProperties(network);
                return caps != null && link != null && link.getHttpProxy() == null
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        && network.equals(manager.getActiveNetwork());
            } catch (RuntimeException unavailable) { return false; }
        }
    }

    private static boolean allowed(BooleanSupplier policy) {
        try { return policy != null && policy.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static final class Sheet implements Application.ActivityLifecycleCallbacks {
        final Activity activity;
        final Context app;
        final BooleanSupplier host;
        final Handoff handoff;
        final AppSheet sheet;
        final BitSet selected = new BitSet();
        final Runnable pulse = this::tick;
        final Runnable readDeadline = this::readTimedOut;
        boolean closed, registered;
        int page;
        long selectedBytes;
        TextView exactSelection;
        FutureTask<Void> reader, exportWorker;
        Runnable exportDeadline;
        BrowserTorrentRuntimeOneFileExport.Permit exporting;
        LocalLease local;
        BrowserTorrentIntake.Torrent torrent;
        BrowserTorrentReceiveRuntime runtime;
        BrowserTorrentReceiveRuntime.Job receiving;
        boolean receiptShown, exportOutcomeShown;
        BrowserTorrentTransferCoordinator.State previousState;

        Sheet(Activity activity, BooleanSupplier host, Handoff handoff) {
            this.activity = activity;
            this.host = host;
            this.handoff = handoff;
            app = activity.getApplicationContext();
            sheet = new AppSheet(activity, activity.getString(R.string.browser_torrent_direct_runtime_title));
            sheet.setUserCloseAction(this::close);
            sheet.setOnDismissListener(dialog -> finish());
        }

        private void begin() {
            activity.getApplication().registerActivityLifecycleCallbacks(this);
            registered = true;
            sheet.show();
            MAIN.postDelayed(pulse, POLL_MS);
        }

        boolean openVerified(BrowserTorrentIntake.Torrent verified) {
            begin();
            if (!showing() || handoff == null || !handoff.hash.equals(verified.infoHashHex)) {
                close();
                return false;
            }
            torrent = verified;
            showFiles();
            return true;
        }

        void open(Uri selectedUri) {
            begin();
            if (!localUri(app, selectedUri)) {
                notice(str(R.string.browser_torrent_direct_runtime_local_only));
                return;
            }
            render(str(R.string.browser_torrent_direct_runtime_local_read), str(R.string.browser_torrent_direct_runtime_no_action));
            button(str(R.string.browser_torrent_direct_runtime_cancel), this::close);
            LocalLease lease = new LocalLease();
            local = lease;
            reader = new FutureTask<>(() -> {
                BrowserTorrentIntake.Torrent result = null;
                try { result = readLocal(app, selectedUri, lease); }
                catch (IOException | BrowserTorrentIntake.Rejected | RuntimeException unavailable) {
                    // No raw paths, provider messages, or URI details in the UI.
                }
                BrowserTorrentIntake.Torrent parsed = result;
                MAIN.post(() -> finishRead(lease, parsed));
                return null;
            });
            try {
                READER.execute(reader);
                MAIN.postDelayed(readDeadline, LOCAL_MS);
            } catch (RejectedExecutionException busy) {
                cancelRead();
                notice(str(R.string.browser_torrent_direct_runtime_local_busy));
            }
        }

        private boolean showing() {
            return !closed && available(activity) && sheet.isShowing() && allowed(host)
                    && (handoff == null || handoff.current(activity, receiving == null));
        }

        private void finishRead(LocalLease expected, BrowserTorrentIntake.Torrent parsed) {
            if (local != expected || closed) return;
            local = null;
            reader = null;
            MAIN.removeCallbacks(readDeadline);
            if (!showing()) { close(); return; }
            if (parsed == null || (handoff != null && !handoff.hash.equals(parsed.infoHashHex))) {
                notice(str(R.string.browser_torrent_direct_runtime_local_invalid));
            } else {
                torrent = parsed;
                showFiles();
            }
        }

        private void readTimedOut() {
            if (local == null) return;
            cancelRead();
            if (showing()) notice(str(R.string.browser_torrent_direct_runtime_local_timeout));
            else close();
        }

        private void cancelRead() {
            MAIN.removeCallbacks(readDeadline);
            if (local != null) local.cancel();
            local = null;
            if (reader != null) reader.cancel(true);
            reader = null;
        }

        private void showFiles() {
            render(str(R.string.browser_torrent_direct_runtime_select_title),
                    str(R.string.browser_torrent_direct_runtime_select_detail));
            line(torrent.name);
            code(str(R.string.browser_torrent_direct_runtime_hash, torrent.infoHashHex));
            if (handoff != null) code(handoff.candidate.numericLabel);
            exactSelection = line("");
            updateSelection();
            int pages = (torrent.files.size() + PAGE_ROWS - 1) / PAGE_ROWS;
            line(str(R.string.browser_torrent_direct_runtime_page, page + 1, pages));
            if (page > 0) button(str(R.string.browser_torrent_direct_runtime_previous), () -> { page--; showFiles(); });
            if (page + 1 < pages) button(str(R.string.browser_torrent_direct_runtime_next), () -> { page++; showFiles(); });
            for (int i = page * PAGE_ROWS; i < Math.min(torrent.files.size(), (page + 1) * PAGE_ROWS); i++) {
                final int index = i;
                BrowserTorrentIntake.FileEntry file = torrent.files.get(i);
                CheckBox row = confirm(str(R.string.browser_torrent_direct_runtime_file, String.join("/", file.path), size(file.length)));
                row.setChecked(selected.get(index));
                row.setOnCheckedChangeListener((view, checked) -> {
                    if (selected.get(index) == checked) return;
                    if (checked && selected.cardinality() >= MAX_SELECTED) {
                        row.setChecked(false);
                        updateSelection();
                        return;
                    }
                    selected.set(index, checked);
                    selectedBytes += checked ? file.length : -file.length;
                    updateSelection();
                });
            }
            button(str(R.string.browser_torrent_direct_runtime_review_peer), () -> {
                if (selected.isEmpty() || selectedBytes <= 0) {
                    line(str(R.string.browser_torrent_direct_runtime_nonempty));
                } else {
                    showPeerEntry();
                }
            });
            button(str(R.string.browser_torrent_direct_runtime_close_without), this::close);
        }

        private void updateSelection() {
            exactSelection.setText(str(R.string.browser_torrent_direct_runtime_selected, selected.cardinality(), MAX_SELECTED, size(selectedBytes)));
        }

        private void showPeerEntry() {
            if (handoff != null) {
                try {
                    reviewSelectedPeer(handoff.candidate.copyAddress(), handoff.candidate.port);
                } catch (IOException | RuntimeException rejected) {
                    if (runtime != null) runtime.cancelReview();
                    notice(str(R.string.browser_torrent_direct_runtime_review_denied));
                }
                return;
            }
            render(str(R.string.browser_torrent_direct_runtime_peer_title),
                    str(R.string.browser_torrent_direct_runtime_peer_detail));
            EditText hostIp = input(str(R.string.browser_torrent_direct_runtime_ip_hint),
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 46);
            EditText hostPort = input(str(R.string.browser_torrent_direct_runtime_port_hint), InputType.TYPE_CLASS_NUMBER, 6);
            button(str(R.string.browser_torrent_direct_runtime_review_route), () -> {
                try {
                    String rawPort = hostPort.getText().toString();
                    if (!rawPort.matches("[0-9]{1,5}")) throw new IOException("Invalid port.");
                    int port = Integer.parseInt(rawPort);
                    if (port < MIN_QA_PORT || port > 65535) throw new IOException("QA high port required.");
                    byte[] ip = parseNumeric(hostIp.getText().toString());
                    reviewSelectedPeer(ip, port);
                } catch (IOException | RuntimeException unavailable) {
                    if (runtime != null) runtime.cancelReview();
                    notice(str(R.string.browser_torrent_direct_runtime_review_denied));
                    button(str(R.string.browser_torrent_direct_runtime_review_again), this::showPeerEntry);
                }
            });
            button(str(R.string.browser_torrent_direct_runtime_change_files), this::showFiles);
            button(str(R.string.browser_torrent_direct_runtime_close_without), this::close);
        }

        private void reviewSelectedPeer(byte[] exactIp, int port) throws IOException {
            if (handoff != null && (!handoff.hash.equals(torrent.infoHashHex)
                    || !handoff.current(activity, true)))
                throw new IOException("The exact candidate is no longer usable.");
            int[] ids = new int[selected.cardinality()];
            int write = 0;
            for (int bit = selected.nextSetBit(0); bit >= 0; bit = selected.nextSetBit(bit + 1))
                ids[write++] = bit;
            if (runtime == null) {
                runtime = BrowserTorrentReceiveRuntime.forActivity(activity, this::showing);
                runtime.enterForeground();
            }
            runtime.setEnabled(true); // Host-gated explicit feature opt-in, not peer approval.
            BrowserTorrentReceiveRuntime.Review review = runtime.review(torrent, exactIp, port, ids,
                    handoff == null ? null : handoff.network);
            if (handoff != null && !handoff.current(activity, true)) {
                runtime.cancelReview();
                throw new IOException("The exact candidate route is no longer current.");
            }
            showConsent(review);
        }

        private void showConsent(BrowserTorrentReceiveRuntime.Review review) {
            render(str(R.string.browser_torrent_direct_runtime_confirm_title), str(R.string.browser_torrent_direct_runtime_confirm_detail));
            code(review.numericEndpoint);
            line(str(R.string.browser_torrent_direct_runtime_network));
            code(str(R.string.browser_torrent_direct_runtime_hash, review.infoHash));
            line(str(R.string.browser_torrent_direct_runtime_size_review, size(review.selectedBytes), size(review.fullPieceBytes)));
            for (BrowserTorrentTransferCoordinator.SelectedFile file : review.files)
                line(str(R.string.browser_torrent_direct_runtime_file, String.join("/", file.path), size(file.length)));
            CheckBox permission = confirm(str(R.string.browser_torrent_direct_runtime_permission));
            Button start = button(str(R.string.browser_torrent_direct_runtime_start), () -> {
                if (!permission.isChecked()) return;
                if (handoff != null && !handoff.current(activity, true)) { close(); return; }
                try {
                    BrowserTorrentReceiveRuntime.Approval approval = runtime.approve(review,
                            BrowserTorrentReceiveRuntime.Consent.RECEIVE_ONCE_FROM_EXACT_PEER_AND_NETWORK_INTO_PRIVATE_CACHE);
                    receiving = runtime.start(approval);
                    previousState = null;
                    receiptShown = false;
                    render(str(R.string.browser_torrent_direct_runtime_running_title),
                            str(R.string.browser_torrent_direct_runtime_running_detail));
                    button(str(R.string.browser_torrent_direct_runtime_cancel_close), this::close);
                } catch (IOException | RuntimeException unavailable) {
                    runtime.cancelReview();
                    notice(str(R.string.browser_torrent_direct_runtime_start_denied));
                    button(str(R.string.browser_torrent_direct_runtime_fresh_peer), this::showPeerEntry);
                }
            });
            start.setEnabled(false);
            permission.setOnCheckedChangeListener((view, checked) -> start.setEnabled(checked));
            button(str(R.string.browser_torrent_direct_runtime_back_without), () -> {
                runtime.cancelReview();
                if (handoff == null) showPeerEntry(); else showFiles();
            });
        }

        private void tick() {
            if (!showing()) { close(); return; }
            if (runtime != null) {
                runtime.windowPolicyChanged();
                if (receiving != null) {
                    BrowserTorrentTransferCoordinator.State state = runtime.state(receiving);
                    if (state == BrowserTorrentTransferCoordinator.State.VERIFIED_PRIVATE && !receiptShown) {
                        BrowserTorrentPrivateStagingSink.Receipt receipt = runtime.privateReceipt(receiving);
                        if (receipt != null) {
                            receiptShown = true;
                            showReceipt(receipt);
                        }
                    } else if (state != previousState
                            && (state == BrowserTorrentTransferCoordinator.State.CANCELLED
                            || state == BrowserTorrentTransferCoordinator.State.FAILED)) {
                        if (exporting != null) {
                            boolean maybePublished = cancelExport();
                            exportOutcomeShown = true;
                            notice(maybePublished ? Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_qa_downloads_confirmation_is_uncertain_check_the) : Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_private_receipt_was_revoked_no_final_downloads));
                        } else if (!exportOutcomeShown) {
                            notice(str(R.string.browser_torrent_direct_runtime_run_failed));
                        }
                    }
                    previousState = state;
                }
            }
            MAIN.postDelayed(pulse, POLL_MS);
        }

        private void showReceipt(BrowserTorrentPrivateStagingSink.Receipt receipt) {
            render(str(R.string.browser_torrent_direct_runtime_receipt_title), str(R.string.browser_torrent_direct_runtime_receipt_summary, receipt.files.size(), size(receipt.selectedBytes)));
            code(receipt.transactionId);
            code(str(R.string.browser_torrent_direct_runtime_hash, receipt.infoHash));
            line("Verified files are private until a separate QA save is approved. Closing revokes this"
                    + " private stage; it cannot open or share files.");
            for (BrowserTorrentPrivateStagingSink.ReceiptFile file : receipt.files) {
                code(file.indexedName);
                line(str(R.string.browser_torrent_direct_runtime_file, String.join("/", file.originalPath), size(file.bytes)));
                if (file.bytes <= BrowserTorrentRuntimeOneFileExport.MAX_BYTES
                        && runtime != null && runtime.canReviewDownloads(receiving)) {
                    button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_review_qa_downloads_copy_of_file, file.index),
                            () -> reviewDownloads(receipt, file.index));
                }
            }
            BrowserTorrentReceiveRuntime.SeedSource seed = runtime == null || receiving == null
                    ? null : runtime.completeSeedSource(receiving);
            if (seed != null) button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_review_one_separate_complete_fixture_qa_seed_upload),
                    () -> openCompleteSeed(seed));
            button(str(R.string.browser_torrent_direct_runtime_discard_close), this::close);
        }

        private void openCompleteSeed(BrowserTorrentReceiveRuntime.SeedSource seed) {
            if (!showing() || !seed.available()) {
                notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_complete_private_receipt_is_no_longer_available));
                return;
            }
            try {
                Class<?> optional = Class.forName("dev.fastsearch.android.BrowserTorrentPublicQaSheet",
                        false, activity.getClassLoader());
                Object opened = optional.getDeclaredMethod("showRuntimeSeed", Activity.class,
                        BrowserTorrentReceiveRuntime.SeedSource.class, BooleanSupplier.class)
                        .invoke(null, activity, seed, (BooleanSupplier) this::showing);
                if (Boolean.TRUE.equals(opened)) return;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                // Never link or expose the seed engine in the normal app.
            }
            notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_optional_qa_seed_review_is_unavailable_no));
        }

        private void reviewDownloads(BrowserTorrentPrivateStagingSink.Receipt receipt, int index) {
            try {
                if (runtime == null || receiving == null) throw new IOException("No private receipt.");
                BrowserTorrentRuntimeOneFileExport.Review review = runtime.reviewDownloads(receiving, index);
                render("Approve one QA Downloads copy",
                        "This makes a public .bin copy of one verified file. Other apps with access to"
                        + " Downloads may see it. Nothing is opened, shared, uploaded or overwritten.");
                line("Verified original: " + String.join("/", review.originalPath) + " (" + size(review.bytes) + ")");
                code("v1 hash: " + review.infoHash);
                line("Destination: " + BrowserTorrentRuntimeOneFileExport.FOLDER);
                code(review.name);
                line("Closing the sheet or losing the live receipt cancels before final publication."
                        + " It does not undo any publication already started. No automatic retry.");
                CheckBox confirmed = confirm(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_i_approve_this_one_verified_file_being_copied));
                Button save = button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_save_this_one_verified_file), () -> {
                    if (!confirmed.isChecked()) return;
                    try {
                        BrowserTorrentRuntimeOneFileExport.Permit permit =
                                BrowserTorrentRuntimeOneFileExport.approve(app, review,
                                        BrowserTorrentRuntimeOneFileExport.Consent
                                                .SAVE_EXACT_ONE_VERIFIED_QA_FILE_TO_DOWNLOADS);
                        runExport(permit);
                    } catch (IOException | RuntimeException revoked) {
                        notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_one_file_approval_expired_or_the_receipt));
                    }
                });
                save.setEnabled(false);
                confirmed.setOnCheckedChangeListener((view, checked) -> save.setEnabled(checked));
                button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_back_without_saving), () -> {
                    BrowserTorrentPrivateStagingSink.Receipt current = runtime == null || receiving == null
                            ? null : runtime.privateReceipt(receiving);
                    if (current != null && receipt.transactionId.equals(current.transactionId)) showReceipt(current);
                    else notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_verified_private_receipt_is_no_longer_live));
                });
            } catch (IOException | RuntimeException revoked) {
                notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_selected_sealed_file_is_no_longer_eligible));
            }
        }

        private void runExport(BrowserTorrentRuntimeOneFileExport.Permit permit) {
            if (!showing() || exporting != null) { permit.cancel(); return; }
            exporting = permit;
            render("Verifying one QA Downloads copy", "No network is used. No other file will be copied.");
            button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_cancel_and_close), this::close);
            exportWorker = new FutureTask<>(() -> {
                BrowserTorrentRuntimeOneFileExport.Result result = null;
                try { result = BrowserTorrentRuntimeOneFileExport.exportOnce(app, permit); }
                catch (IOException | RuntimeException unavailable) { /* No provider details in UI. */ }
                BrowserTorrentRuntimeOneFileExport.Result completed = result;
                MAIN.post(() -> finishExport(permit, completed));
                return null;
            });
            exportDeadline = () -> {
                if (exporting != permit) return;
                boolean maybePublished = cancelExport();
                exportOutcomeShown = true;
                if (showing()) notice(maybePublished ? Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_final_downloads_confirmation_timed_out_check_the) : Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_qa_copy_was_cancelled_before_final_publication));
            };
            try {
                READER.execute(exportWorker);
                MAIN.postDelayed(exportDeadline, EXPORT_WAIT_MS);
            } catch (RejectedExecutionException busy) {
                cancelExport();
                notice(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_another_qa_file_operation_is_closing_no_downloads));
            }
        }

        private void finishExport(BrowserTorrentRuntimeOneFileExport.Permit permit,
                BrowserTorrentRuntimeOneFileExport.Result result) {
            if (exporting != permit) return;
            if (!showing()) { close(); return; }
            MAIN.removeCallbacks(exportDeadline);
            exportDeadline = null;
            exportWorker = null;
            exporting = null;
            exportOutcomeShown = true;
            if (result == null || !result.confirmed) {
                notice(permit.beganPublication() ? Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_one_qa_downloads_copy_could_not_be_confirmed) : Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_the_qa_copy_could_not_be_verified_and));
                return;
            }
            render("Verified QA Downloads copy saved", size(result.bytes) + " verified.");
            line(BrowserTorrentRuntimeOneFileExport.FOLDER);
            code(result.filename);
            button(Sheet.this.activity.getString(R.string.browser_torrent_receive_runtime_sheet_close_qa_receipt), this::close);
        }

        /** Returns whether final publication may already have started. */
        private boolean cancelExport() {
            BrowserTorrentRuntimeOneFileExport.Permit permit = exporting;
            exporting = null;
            if (permit != null) permit.cancel();
            if (exportDeadline != null) MAIN.removeCallbacks(exportDeadline);
            exportDeadline = null;
            if (exportWorker != null) exportWorker.cancel(true);
            exportWorker = null;
            return permit != null && permit.beganPublication();
        }

        private void notice(String detail) {
            render(str(R.string.browser_torrent_direct_runtime_status), detail);
            button(str(R.string.browser_torrent_direct_runtime_close), this::close);
        }

        private void render(String heading, String detail) {
            sheet.content.removeAllViews();
            TextView title = sheet.text(heading, 16, sheet.theme.ink);
            if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
            sheet.content.addView(title, new LinearLayout.LayoutParams(-1, -2));
            line(detail);
        }

        private TextView line(String message) {
            TextView label = sheet.text(message, 14, sheet.theme.ink);
            sheet.content.addView(label, new LinearLayout.LayoutParams(-1, -2));
            return label;
        }

        private void code(String message) {
            TextView text = line(message);
            text.setTextDirection(View.TEXT_DIRECTION_LTR);
            text.setTextIsSelectable(true);
        }

        private String str(int resource, Object... values) {
            return values.length == 0 ? activity.getString(resource) : activity.getString(resource, values);
        }

        private String size(long count) { return Formatter.formatFileSize(activity, count); }

        private Button button(String label, Runnable action) {
            Button result = new Controls.Key(activity);
            result.setAllCaps(false);
            result.setMinHeight(sheet.dp(48));
            result.setText(label);
            result.setOnClickListener(view -> {
                if (!showing()) { close(); return; }
                action.run();
            });
            sheet.content.addView(result, new LinearLayout.LayoutParams(-1, -2));
            return result;
        }

        private CheckBox confirm(String label) {
            CheckBox row = new Controls.Tick(activity);
            row.setText(label);
            row.setTextColor(sheet.theme.ink);
            row.setMinHeight(sheet.dp(48));
            sheet.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return row;
        }

        private EditText input(String hint, int type, int maximum) {
            EditText field = new Controls.Field(activity);
            field.setInputType(type);
            field.setSingleLine(true);
            field.setTextColor(sheet.theme.ink);
            field.setHint(hint);
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            field.setSaveEnabled(false);
            field.setFilters(new InputFilter[] {new InputFilter.LengthFilter(maximum)});
            sheet.content.addView(field, new LinearLayout.LayoutParams(-1, -2));
            return field;
        }

        private void close() {
            finish();
            if (sheet.isShowing()) sheet.dismiss();
        }

        private void finish() {
            if (closed) return;
            closed = true;
            MAIN.removeCallbacks(pulse);
            cancelRead();
            cancelExport();
            if (runtime != null) {
                runtime.close();
                runtime = null;
            }
            receiving = null;
            torrent = null;
            if (registered) activity.getApplication().unregisterActivityLifecycleCallbacks(this);
            registered = false;
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) {}
        @Override public void onActivityStarted(Activity activity) {}
        @Override public void onActivityResumed(Activity activity) {}
        @Override public void onActivityPaused(Activity activity) { if (this.activity == activity) close(); }
        @Override public void onActivityStopped(Activity activity) { if (this.activity == activity) close(); }
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
        @Override public void onActivityDestroyed(Activity activity) { if (this.activity == activity) close(); }
    }

    private static byte[] parseNumeric(String host) throws IOException {
        if(Build.VERSION.SDK_INT < MIN_API)throw new IOException("Numeric peer review requires Android 10.");
        if (host == null || host.length() > 45 || !host.matches("[0-9A-Fa-f:.]+"))
            throw new IOException("A plain numeric address is required.");
        boolean v6 = host.indexOf(':') >= 0;
        if ((v6 && host.indexOf('.') >= 0)
                || (!v6 && !host.matches("(0|[1-9][0-9]{0,2})([.](0|[1-9][0-9]{0,2})){3}"))) {
            throw new IOException("A plain numeric public IPv4 or IPv6 address is required.");
        }
        final InetAddress value;
        try { value = InetAddresses.parseNumericAddress(host); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid numeric address."); }
        if (v6 != (value instanceof Inet6Address)) throw new IOException("Mapped addresses are not allowed.");
        return value.getAddress(); // Coordinator separately enforces public-unicast route rules.
    }

    private static boolean localUri(Context context, Uri uri) {
        if (context == null || uri == null || !"content".equals(uri.getScheme())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null) return false;
        String authority = uri.getEncodedAuthority();
        if (!"com.android.externalstorage.documents".equals(authority)
                && !"com.android.providers.downloads.documents".equals(authority)) return false;
        try {
            List<String> segments = uri.getPathSegments();
            return segments.size() == 2 && "document".equals(segments.get(0))
                    && DocumentsContract.isDocumentUri(context, uri);
        } catch (RuntimeException unavailable) { return false; }
    }

    private static BrowserTorrentIntake.Torrent readLocal(Context context, Uri uri, LocalLease lease)
            throws IOException, BrowserTorrentIntake.Rejected {
        if (!localUri(context, uri)) throw new IOException("Local document required.");
        ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r", lease.signal);
        if (fd == null) throw new IOException("Local document unavailable.");
        lease.fd.set(fd);
        byte[] bytes = null;
        try (ParcelFileDescriptor.AutoCloseInputStream source = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            lease.check();
            StructStat info;
            try { info = Os.fstat(fd.getFileDescriptor()); }
            catch (ErrnoException unavailable) { throw new IOException("Local document stat failed."); }
            if (!OsConstants.S_ISREG(info.st_mode) || info.st_size < 1 || info.st_size > LOCAL_BYTES)
                throw new IOException("Expected one bounded regular .torrent.");
            bytes = new byte[(int) info.st_size];
            int pos = 0;
            while (pos < bytes.length) {
                lease.check();
                int count = source.read(bytes, pos, bytes.length - pos);
                if (count <= 0) throw new IOException("Local document changed while reading.");
                pos += count;
            }
            lease.check();
            if (source.read() != -1) throw new IOException("Local document exceeded reviewed size.");
            BrowserTorrentIntake.Torrent parsed = BrowserTorrentIntake.readTorrent(bytes);
            if (parsed.privateTorrent || parsed.totalLength <= 0 || parsed.files.isEmpty())
                throw new IOException("Only a non-private public v1 fixture is supported.");
            lease.check();
            return parsed;
        } finally {
            if (bytes != null) java.util.Arrays.fill(bytes, (byte) 0);
            lease.fd.compareAndSet(fd, null);
        }
    }

    private static final class LocalLease {
        final CancellationSignal signal = new CancellationSignal();
        final AtomicReference<ParcelFileDescriptor> fd = new AtomicReference<>();

        void check() throws InterruptedIOException {
            if (signal.isCanceled() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Local QA review cancelled.");
        }

        void cancel() {
            signal.cancel();
            ParcelFileDescriptor value = fd.getAndSet(null);
            if (value != null) try { value.close(); } catch (IOException ignored) {}
        }
    }
}
