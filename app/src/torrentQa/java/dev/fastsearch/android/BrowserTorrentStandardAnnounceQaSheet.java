package dev.fastsearch.android;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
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
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Unregistered QA standard-announce sheet. Offline review of a user-picked local v1 fixture,
 * exact entered HTTPS tracker, and one explicitly chosen current link address. Three independent
 * approvals are collected before a final click runs their finite sequence on one worker.
 * Returned peers are display-only; no auto-selection, download, upload or publication.
 */
final class BrowserTorrentStandardAnnounceQaSheet {
    private static final String APP = "com.callcraftstudio.anything.torrentqa.fresh";
    private static final int LOCAL_MAX = 256 * 1024, MAX_LOCAL_CHOICES = 16, PAGE_SIZE = 12;
    private static final long POLICY_MS = 150L, OFFLINE_MS = 8_000L, OPERATION_MS = 15_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(
            0, 1, 10, TimeUnit.SECONDS, new SynchronousQueue<>(), work -> {
                Thread thread = new Thread(work, "AnythingStandardAnnounceQaUi");
                thread.setDaemon(true);
                return thread;
            });

    private BrowserTorrentStandardAnnounceQaSheet() {}

    static boolean show(Activity activity, Uri selectedLocalTorrent, BooleanSupplier allowedNow) {
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity) || !allowed(allowedNow))
            return false;
        Sheet sheet = new Sheet(activity, allowedNow);
        sheet.open(selectedLocalTorrent);
        return true;
    }

    private static boolean available(Activity activity) {
        return BuildConfig.DEBUG && BuildConfig.TORRENT_FIXTURE_LAB && BuildConfig.TORRENT_INGRESS_LAB
                && APP.equals(BuildConfig.APPLICATION_ID) && Build.VERSION.SDK_INT >= 29
                && activity != null && APP.equals(activity.getPackageName())
                && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static boolean allowed(BooleanSupplier gate) {
        try { return gate != null && gate.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    private static final class Sheet implements Application.ActivityLifecycleCallbacks {
        final Activity activity;
        final Context app;
        final AppSheet view;
        final BooleanSupplier policy;
        final AtomicBoolean liveScope = new AtomicBoolean();
        final Runnable recheck = this::policyTick;
        boolean closed, registered;
        int generation, page;
        String manualTracker = "";
        BrowserTorrentIntake.Torrent metainfo;
        Uri reviewedDocument;
        Operation operation;
        FutureTask<Void> task;
        Runnable timeout;

        Sheet(Activity activity, BooleanSupplier policy) {
            this.activity = activity;
            this.policy = policy;
            app = activity.getApplicationContext();
            view = new AppSheet(activity, "Standard tracker announce QA");
            view.setUserCloseAction(this::close);
            view.setOnDismissListener(dialog -> finish());
        }

        void open(Uri selected) {
            activity.getApplication().registerActivityLifecycleCallbacks(this);
            registered = true;
            view.show();
            liveScope.set(showing());
            reviewedDocument = selected;
            MAIN.postDelayed(recheck, POLICY_MS);
            if (!localDocument(app, selected)) {
                notice("Choose one local .torrent document. Cloud or shared-provider links are not accepted.");
                return;
            }
            work("Reading local v1 fixture", "No listener or network request.", OFFLINE_MS,
                    op -> loadLocal(app, selected, op), parsed -> {
                        metainfo = parsed;
                        showTrackerEntry();
                    }, "The local file did not pass bounded non-private v1 fixture review.");
        }

        private boolean showing() {
            return !closed && view.isShowing() && available(activity) && allowed(policy);
        }

        private void policyTick() {
            if (!showing()) { close(); return; }
            liveScope.set(true);
            MAIN.postDelayed(recheck, POLICY_MS);
        }

        private void showTrackerEntry() {
            render("Step 1: Review the local fixture and tracker",
                    "Debug lab only. Use only a synthetic public v1 fixture and a tracker you are"
                    + " authorized to test. Embedded tracker/peer hints are not used.");
            line(metainfo.name);
            code("v1 hash: " + metainfo.infoHashHex);
            EditText tracker = new EditText(activity);
            tracker.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            tracker.setSingleLine(true);
            tracker.setTextColor(view.theme.ink);
            tracker.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            tracker.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            tracker.setSaveEnabled(false);
            tracker.setFilters(new InputFilter[] {new InputFilter.LengthFilter(276)});
            tracker.setHint("https://your-reviewed-tracker.example/announce");
            tracker.setText(manualTracker);
            view.content.addView(tracker, new LinearLayout.LayoutParams(-1, -2));
            button("Review exact tracker and current local addresses (offline)", () -> {
                manualTracker = tracker.getText().toString();
                final BrowserTorrentStandardTrackerReview.Review reviewed;
                try {
                    reviewed = BrowserTorrentStandardTrackerReview.reviewManuallyEnteredHttps(
                            manualTracker, metainfo);
                    URI exact = BrowserDownloadProtocol.direct(reviewed.exactHttpsUrl);
                    if (exact == null || !"/announce".equals(exact.getRawPath()))
                        throw new IOException("Exact /announce required.");
                } catch (IOException | RuntimeException invalid) {
                    notice("Use a manually entered HTTPS /announce URL with no user info, existing"
                            + " query, fragment, port, or credential-bearing path.");
                    button("Edit tracker", this::showTrackerEntry);
                    return;
                }
                work("Checking the current direct Android link",
                        "Reading local network state only; no DNS and no socket.", OFFLINE_MS,
                        op -> choices(app, op), addresses -> showAddresses(reviewed, addresses),
                        "No eligible current direct Android link was available. Nothing was contacted.");
            });
        }

        private void showAddresses(BrowserTorrentStandardTrackerReview.Review standard, List<AddressChoice> list) {
            render("Step 2: Choose one exact local address",
                    "Choose the current primary interface and address you authorize to bind."
                    + " No wildcard, proxy, VPN, router mapping, or alternate interface.");
            code(standard.exactHttpsUrl);
            if (list.isEmpty()) line("No eligible assigned IPv4 or IPv6 address is available.");
            for (AddressChoice choice : list) {
                code(choice.label + " on " + choice.iface);
                button("Review this exact interface and address", () -> work("Checking exact address",
                        "Verifying the selected local address and network without opening a socket.",
                        OFFLINE_MS, op -> {
                            choice.requireCurrent();
                            op.check();
                            BrowserTorrentReviewedListenerQa.Review listener =
                                    BrowserTorrentReviewedListenerQa.review(app, false, liveScope::get,
                                            choice.address);
                            choice.requireCurrent();
                            if (!choice.iface.equals(listener.interfaceName) || choice.prefix != listener.prefixLength
                                    || !choice.numeric.equals(listener.localNumeric))
                                throw new IOException("Local review changed.");
                            return listener;
                        }, listener -> finalApproval(standard, listener),
                        "The exact address or Android network changed. No socket was opened."));
            }
            button("Back without preparing", this::showTrackerEntry);
        }

        private void finalApproval(BrowserTorrentStandardTrackerReview.Review standard,
                BrowserTorrentReviewedListenerQa.Review listener) {
            render("Step 3: Approve each action, then run once",
                    "Nothing starts while you review. The live phase is short; the three approved"
                    + " steps run together only after the final button.");
            code("Tracker: " + standard.exactHttpsUrl);
            code("v1 hash: " + standard.v1InfoHash);
            code("Local: " + listener.localNumeric + "/" + listener.prefixLength + " on "
                    + listener.interfaceName + " (index " + listener.interfaceIndex + ")");
            line("Prepare binds only this reviewed local address. On arm, the device uses a real"
                    + " ephemeral port for at most 12 seconds, including preparation. TCP ingress"
                    + " is temporarily possible. There is no accept loop or application data.");
            line("Started shares the network address, v1 hash, random temporary peer ID, and actual"
                    + " listening port. The tracker may publish this peer. Stopped is only attempted"
                    + " once on the same live lease. Remote tracker state may remain if revoked,"
                    + " expired, or not acknowledged. Closing cannot undo bytes already sent.");
            CheckBox prepare = confirm("I approve preparing one bound, non-listening candidate.");
            CheckBox arm = confirm("I approve briefly arming this exact listener, without peer payload.");
            CheckBox announce = confirm("I approve started and best-effort stopped on this exact tracker.");
            Button start = button("Run the three approved QA steps once", () -> {
                if (!prepare.isChecked() || !arm.isChecked() || !announce.isChecked()) return;
                final BrowserTorrentIntake.Torrent fixture = metainfo;
                work("Finite tracker request in progress", "Preparing, arming, and announcing once."
                        + " Cancelling closes the listener and exact tracker connection. No peers are contacted.",
                        OPERATION_MS, op -> runApproved(op, fixture, standard.exactHttpsUrl, listener), outcome -> {
                            page = 0;
                            showOutcome(outcome);
                        }, "Could not produce a verified outcome. No peer was contacted. If started"
                                + " was already sent, tracker state may remain. There is no retry.");
            });
            start.setEnabled(false);
            android.widget.CompoundButton.OnCheckedChangeListener check = (box, selected) ->
                    start.setEnabled(prepare.isChecked() && arm.isChecked() && announce.isChecked());
            prepare.setOnCheckedChangeListener(check);
            arm.setOnCheckedChangeListener(check);
            announce.setOnCheckedChangeListener(check);
            button("Back without opening a socket", () -> {
                listener.revoke();
                showTrackerEntry();
            });
        }

        private Outcome runApproved(Operation op, BrowserTorrentIntake.Torrent fixture, String tracker,
                BrowserTorrentReviewedListenerQa.Review reviewed) throws IOException {
            op.check();
            BrowserTorrentReviewedListenerQa.Permit prep = BrowserTorrentReviewedListenerQa.approve(reviewed,
                    BrowserTorrentReviewedListenerQa.PrepareConsent.PREPARE_ONE_INERT_INTERFACE_BOUND_CANDIDATE);
            op.preparation.set(prep);
            try {
                op.check();
                BrowserTorrentReviewedListenerQa.Lease lease = BrowserTorrentReviewedListenerQa.prepareOnce(prep);
                int port;
                Network exactNetwork;
                BrowserTorrentStandardAnnounceQa.Result result;
                try (BrowserTorrentReviewedListenerQa.Lease owned = lease) {
                    op.listener.set(owned);
                    op.check();
                    port = owned.armOnlyAfterSeparateConsent(
                            BrowserTorrentReviewedListenerQa.ArmConsent.ARM_ONE_EXACT_CANDIDATE_WITHOUT_PAYLOAD);
                    op.check();
                    BrowserTorrentStandardAnnounceQa.Review pair =
                            BrowserTorrentStandardAnnounceQa.review(app, owned, tracker, fixture);
                    if (pair.realPort != port) throw new IOException("The verified port changed.");
                    BrowserTorrentStandardAnnounceQa.Permit request =
                            BrowserTorrentStandardAnnounceQa.approve(pair, BrowserTorrentStandardAnnounceQa.Consent
                                    .ANNOUNCE_STARTED_AND_ATTEMPT_STOPPED_ONCE_SAME_TRACKER);
                    op.announce.set(request);
                    exactNetwork = owned.trackerAuthority().pinnedNetwork();
                    try {
                        op.check();
                        result = BrowserTorrentStandardAnnounceQa.requestPair(request);
                    } finally {
                        request.cancel();
                        op.announce.compareAndSet(request, null);
                    }
                } finally { op.listener.set(null); }
                // The try-with-resource close has completed; inspect only its native acknowledgment.
                return new Outcome(port, result, fixture.infoHashHex, exactNetwork,
                        lease.closureConfirmed());
            } finally {
                prep.cancel();
                op.preparation.compareAndSet(prep, null);
            }
        }

        private void showOutcome(Outcome outcome) {
            render("Standard tracker QA receipt", "No peer was contacted or selected, and nothing"
                    + " was downloaded, saved, shared, or uploaded.");
            line(outcome.listenerClosed
                    ? "Exact native listener closure was confirmed."
                    : "Exact native listener closure could not be confirmed. Transfer handoff is disabled.");
            line("Temporary listened port: " + outcome.port);
            if (outcome.result.remoteState == BrowserTorrentStandardAnnounceQa.RemoteState.STOPPED_ACKNOWLEDGED)
                line("The tracker acknowledged stopped. Its retained records are not independently verified.");
            else if (outcome.result.remoteState == BrowserTorrentStandardAnnounceQa.RemoteState.TRACKER_STATE_MAY_REMAIN)
                line("Stopped was not confirmed. Remote tracker state may remain; there will be no retry.");
            else line("No started announce was attempted.");
            if (!outcome.result.startedResponseAccepted) line("No successful started response was accepted.");
            List<BrowserTorrentTransferCoordinator.Endpoint> peers = outcome.result.unapprovedPeers;
            line("Unapproved numeric candidates: " + peers.size() + ". Display only; availability is not verified.");
            int pages = (peers.size() + PAGE_SIZE - 1) / PAGE_SIZE;
            if (outcome.freshHandoff()) {
                line("For 60 seconds, a high-port candidate may be opened for a separate direct review."
                        + " This does not connect or download and does not prove tracker records were deleted.");
            }
            for (int i = page * PAGE_SIZE; i < Math.min(peers.size(), (page + 1) * PAGE_SIZE); i++) {
                BrowserTorrentTransferCoordinator.Endpoint candidate = peers.get(i);
                code(candidate.numericLabel);
                if (outcome.freshHandoff() && candidate.port >= 49152)
                    button("Review direct transfer for this candidate (no connection)",
                            () -> handoff(outcome, candidate));
            }
            if (page > 0) button("Previous candidates", () -> { page--; showOutcome(outcome); });
            if (page + 1 < pages) button("Next candidates", () -> { page++; showOutcome(outcome); });
            button("Close QA receipt", this::close);
        }

        private void handoff(Outcome outcome, BrowserTorrentTransferCoordinator.Endpoint candidate) {
            if (!outcome.freshHandoff()) {
                notice("Candidate handoff expired or is unavailable. Nothing was contacted.");
                return;
            }
            boolean opened = BrowserTorrentReceiveRuntimeSheet.showCandidate(activity, reviewedDocument,
                    policy, candidate, outcome.v1InfoHash, outcome.exactNetwork, outcome.expiresAt,
                    () -> outcome.listenerClosed && outcome.result.remoteState
                            == BrowserTorrentStandardAnnounceQa.RemoteState.STOPPED_ACKNOWLEDGED);
            if (!opened) {
                notice("The reviewed Android network, file, or candidate is no longer usable."
                        + " No peer was contacted.");
                return;
            }
            outcome.handoffUsed = true;
            close();
        }

        private <T> void work(String title, String details, long milliseconds,
                WorkerJob<T> job, Consumer<T> success, String failed) {
            if (!showing()) { close(); return; }
            cancelOperation();
            Operation op = new Operation(liveScope);
            operation = op;
            int version = generation;
            render(title, details);
            button("Cancel and close", this::close);
            task = new FutureTask<Void>((Callable<Void>) () -> {
                T value = null;
                try { op.check(); value = job.run(op); }
                catch (Exception unavailable) { /* No raw URI, addresses or network errors. */ }
                T result = value;
                MAIN.post(() -> {
                    if (generation != version || operation != op || closed) return;
                    clearTimeout();
                    operation = null;
                    task = null;
                    if (!showing()) { close(); return; }
                    if (result == null) notice(failed); else success.accept(result);
                });
                return null;
            });
            timeout = () -> {
                if (generation != version || operation != op || closed) return;
                cancelOperation();
                if (showing()) notice(failed);
                else close();
            };
            try {
                WORKER.execute(task);
                MAIN.postDelayed(timeout, milliseconds);
            } catch (RejectedExecutionException busy) {
                cancelOperation();
                notice("Another isolated QA worker is still closing. No new operation was started.");
            }
        }

        private void clearTimeout() {
            if (timeout != null) MAIN.removeCallbacks(timeout);
            timeout = null;
        }

        private void cancelOperation() {
            generation++;
            clearTimeout();
            if (operation != null) operation.cancel();
            operation = null;
            if (task != null) task.cancel(true);
            task = null;
        }

        private void notice(String message) {
            render("Standard announce QA status", message);
            button("Close", this::close);
        }

        private void render(String title, String details) {
            view.content.removeAllViews();
            TextView heading = view.text(title, 16, view.theme.ink);
            if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
            view.content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
            line(details);
        }

        private TextView line(String text) {
            TextView label = view.text(text, 14, view.theme.ink);
            view.content.addView(label, new LinearLayout.LayoutParams(-1, -2));
            return label;
        }

        private void code(String text) {
            TextView label = line(text);
            label.setTextDirection(View.TEXT_DIRECTION_LTR);
            label.setTextIsSelectable(true);
        }

        private Button button(String text, Runnable action) {
            Button row = new Button(activity);
            row.setAllCaps(false);
            row.setMinHeight(view.dp(48));
            row.setText(text);
            row.setOnClickListener(control -> {
                if (!showing()) { close(); return; }
                action.run();
            });
            view.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return row;
        }

        private CheckBox confirm(String text) {
            CheckBox row = new CheckBox(activity);
            row.setText(text);
            row.setTextColor(view.theme.ink);
            row.setMinHeight(view.dp(48));
            view.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return row;
        }

        private void close() {
            finish();
            if (view.isShowing()) view.dismiss();
        }

        private void finish() {
            if (closed) return;
            closed = true;
            liveScope.set(false);
            MAIN.removeCallbacks(recheck);
            cancelOperation();
            metainfo = null;
            reviewedDocument = null;
            manualTracker = "";
            if (registered) activity.getApplication().unregisterActivityLifecycleCallbacks(this);
            registered = false;
        }

        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityResumed(Activity a) {}
        @Override public void onActivityPaused(Activity a) { if (a == activity) close(); }
        @Override public void onActivityStopped(Activity a) { if (a == activity) close(); }
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        @Override public void onActivityDestroyed(Activity a) { if (a == activity) close(); }
    }

    private interface WorkerJob<T> { T run(Operation operation) throws Exception; }

    private static final class Outcome {
        final int port;
        final BrowserTorrentStandardAnnounceQa.Result result;
        final String v1InfoHash;
        final Network exactNetwork;
        final long expiresAt = SystemClock.elapsedRealtime() + 60_000L;
        final boolean listenerClosed;
        boolean handoffUsed;

        Outcome(int port, BrowserTorrentStandardAnnounceQa.Result result, String hash,
                Network network, boolean exactCloseConfirmed) {
            this.port = port;
            this.result = result;
            v1InfoHash = hash;
            exactNetwork = network;
            listenerClosed = exactCloseConfirmed;
        }

        boolean freshHandoff() {
            return !handoffUsed && listenerClosed && result.startedResponseAccepted
                    && result.remoteState == BrowserTorrentStandardAnnounceQa.RemoteState.STOPPED_ACKNOWLEDGED
                    && SystemClock.elapsedRealtime() < expiresAt;
        }
    }

    private static final class Operation {
        final AtomicBoolean screenLive, cancelled = new AtomicBoolean();
        final CancellationSignal localSignal = new CancellationSignal();
        final AtomicReference<ParcelFileDescriptor> local = new AtomicReference<>();
        final AtomicReference<BrowserTorrentReviewedListenerQa.Permit> preparation = new AtomicReference<>();
        final AtomicReference<BrowserTorrentReviewedListenerQa.Lease> listener = new AtomicReference<>();
        final AtomicReference<BrowserTorrentStandardAnnounceQa.Permit> announce = new AtomicReference<>();

        Operation(AtomicBoolean screenLive) { this.screenLive = screenLive; }

        void check() throws InterruptedIOException {
            if (!screenLive.get() || cancelled.get() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("The exact QA operation was cancelled.");
        }

        void cancel() {
            cancelled.set(true);
            BrowserTorrentStandardAnnounceQa.Permit request = announce.getAndSet(null);
            if (request != null) request.cancel();
            BrowserTorrentReviewedListenerQa.Lease armed = listener.getAndSet(null);
            if (armed != null) armed.close();
            BrowserTorrentReviewedListenerQa.Permit prep = preparation.getAndSet(null);
            if (prep != null) prep.cancel();
            localSignal.cancel();
            BrowserPublicTls.shut(local.getAndSet(null));
        }
    }

    private static final class AddressChoice {
        final ConnectivityManager manager;
        final Network network;
        final byte[] address;
        final String iface, numeric, label;
        final int prefix;

        AddressChoice(ConnectivityManager manager, Network network, LinkAddress chosen, String iface) {
            this.manager = manager; this.network = network; this.iface = iface;
            address = chosen.getAddress().getAddress();
            numeric = chosen.getAddress().getHostAddress();
            prefix = chosen.getPrefixLength();
            label = numeric + "/" + prefix;
        }

        void requireCurrent() throws IOException {
            LinkProperties props = direct(manager, network);
            if (!iface.equals(props.getInterfaceName())) throw new IOException("Primary link changed.");
            int exact = 0;
            for (LinkAddress observed : props.getLinkAddresses()) {
                if (observed.getPrefixLength() == prefix
                        && Arrays.equals(address, observed.getAddress().getAddress())) exact++;
            }
            if (exact != 1) throw new IOException("Exact primary local address is no longer current.");
        }
    }

    private static List<AddressChoice> choices(Context app, Operation op) throws IOException {
        op.check();
        ConnectivityManager manager = app.getSystemService(ConnectivityManager.class);
        Network network = manager == null ? null : manager.getActiveNetwork();
        LinkProperties props = direct(manager, network);
        String iface = props.getInterfaceName();
        if (iface == null || !iface.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,14}"))
            throw new IOException("No eligible primary interface.");
        List<AddressChoice> offered = new ArrayList<>();
        for (LinkAddress link : props.getLinkAddresses()) {
            op.check();
            InetAddress value = link.getAddress();
            byte[] ip = value.getAddress();
            int first = ip[0] & 255;
            if (value.isAnyLocalAddress() || value.isLoopbackAddress() || value.isLinkLocalAddress()
                    || value.isMulticastAddress() || link.getPrefixLength() < 1
                    || link.getPrefixLength() > ip.length * 8
                    || (ip.length == 4 ? first == 0 || first >= 224 : (first & 224) != 32)) continue;
            AddressChoice row = new AddressChoice(manager, network, link, iface);
            if (row.numeric == null || row.numeric.indexOf('%') >= 0) continue;
            if (offered.size() == MAX_LOCAL_CHOICES) throw new IOException("Too many local QA choices.");
            offered.add(row);
        }
        direct(manager, network);
        return Collections.unmodifiableList(offered);
    }

    private static LinkProperties direct(ConnectivityManager manager, Network pinned) throws IOException {
        if (manager == null || pinned == null || !pinned.equals(manager.getActiveNetwork()))
            throw new IOException("Validated direct network unavailable.");
        NetworkCapabilities caps = manager.getNetworkCapabilities(pinned);
        LinkProperties link = manager.getLinkProperties(pinned);
        if (caps == null || link == null || link.getHttpProxy() != null
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || !pinned.equals(manager.getActiveNetwork())) throw new IOException("Direct link changed.");
        return link;
    }

    private static boolean localDocument(Context app, Uri uri) {
        if (app == null || uri == null || !"content".equals(uri.getScheme())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null) return false;
        String authority = uri.getEncodedAuthority();
        if (!"com.android.externalstorage.documents".equals(authority)
                && !"com.android.providers.downloads.documents".equals(authority)) return false;
        try {
            List<String> path = uri.getPathSegments();
            return path.size() == 2 && "document".equals(path.get(0))
                    && DocumentsContract.isDocumentUri(app, uri);
        } catch (RuntimeException bad) { return false; }
    }

    private static BrowserTorrentIntake.Torrent loadLocal(Context app, Uri uri, Operation op)
            throws IOException, BrowserTorrentIntake.Rejected {
        op.check();
        if (!localDocument(app, uri)) throw new IOException("Local fixture required.");
        ParcelFileDescriptor fd = app.getContentResolver().openFileDescriptor(uri, "r", op.localSignal);
        if (fd == null) throw new IOException("Local fixture unavailable.");
        op.local.set(fd);
        byte[] data = null;
        try (ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            op.check();
            StructStat info;
            try { info = Os.fstat(fd.getFileDescriptor()); }
            catch (ErrnoException invalid) { throw new IOException("Local fixture stat failed."); }
            if (!OsConstants.S_ISREG(info.st_mode) || info.st_size < 1 || info.st_size > LOCAL_MAX)
                throw new IOException("Expected bounded local fixture.");
            data = new byte[(int) info.st_size];
            for (int offset = 0; offset < data.length;) {
                op.check();
                int read = in.read(data, offset, data.length - offset);
                if (read <= 0) throw new IOException("Local document changed while reading.");
                offset += read;
            }
            op.check();
            if (in.read() != -1) throw new IOException("Local document grew.");
            BrowserTorrentIntake.Torrent parsed = BrowserTorrentIntake.readTorrent(data);
            if (parsed.privateTorrent || parsed.totalLength <= 0)
                throw new IOException("Only public non-private v1 fixtures are supported.");
            op.check();
            return parsed;
        } finally {
            if (data != null) Arrays.fill(data, (byte) 0);
            op.local.compareAndSet(fd, null);
        }
    }
}
