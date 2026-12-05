package dev.fastsearch.android;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.BitSet;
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
 * Standalone presentation for the optional .torrentqa.fresh debug lab. Not a general torrent UI.
 * Host passes one explicitly picked local SAF document and a current opt-in/non-private predicate.
 * Opening this sheet and reviewing inputs never connects. Two separate affirmative actions are
 * required before contacting the QA tracker and one selected public peer, respectively.
 */
final class BrowserTorrentPublicQaSheet {
    private static final int METADATA_BYTES = 32 * 1024;
    private static final int PEERS_PER_PAGE = 8;
    private static final long RECHECK_MS = 200L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(
            0, 1, 15, TimeUnit.SECONDS, new SynchronousQueue<>(), job -> {
                Thread thread = new Thread(job, "AnythingPublicTorrentQaUi");
                thread.setDaemon(true);
                return thread;
            });

    private BrowserTorrentPublicQaSheet() {}

    static boolean available(Activity activity) {
        String qa = BrowserTorrentDirectPeerQa.QA_PACKAGE;
        return BuildConfig.DEBUG && qa.equals(BuildConfig.APPLICATION_ID)
                && activity != null && qa.equals(activity.getPackageName())
                && Build.VERSION.SDK_INT >= 29;
    }

    /**
     * One integration hook: call only for the exact QA package, from the dedicated local picker
     * result. The supplier runs only on the UI thread and must return false in a private window
     * or when the independent public QA opt-in is disabled. Never fall through into prod.
     */
    static boolean show(Activity activity, Uri selectedLocalDocument, BooleanSupplier allowedNow) {
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity)
                || activity.isFinishing() || activity.isDestroyed() || !allowed(allowedNow)) return false;
        Controller controller = new Controller(activity, allowedNow);
        controller.open(selectedLocalDocument);
        return true;
    }

    /** Separate QA entry: never uses a .torrent picker or authorizes a payload transfer. */
    static boolean showMagnet(Activity activity, BooleanSupplier allowedNow) {
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity)
                || activity.isFinishing() || activity.isDestroyed() || !allowed(allowedNow)) return false;
        Controller controller = new Controller(activity, allowedNow, "Controlled magnet metadata QA");
        controller.begin();
        controller.showMagnetForm();
        return true;
    }

    /** Optional debug entry. The direct receipt sheet must remain live while this dialog is open. */
    static boolean showRuntimeSeed(Activity activity, BrowserTorrentReceiveRuntime.SeedSource source,
            BooleanSupplier allowedNow) {
        if (Looper.myLooper() != Looper.getMainLooper() || !available(activity)
                || !BuildConfig.TORRENT_FIXTURE_LAB || activity.isFinishing()
                || activity.isDestroyed() || !allowed(allowedNow)) return false;
        BrowserTorrentReceivedSeedQa complete = BrowserTorrentReceivedSeedQa.captureSealed(source);
        if (complete == null || !complete.fresh()) return false;
        Controller controller = new Controller(activity,
                () -> allowed(allowedNow) && source.live(), "Complete verified torrent seed QA");
        controller.seedSource = complete;
        controller.begin();
        controller.showSeedDestination(source.torrent.infoHashHex, controller::close);
        return true;
    }

    private static boolean allowed(BooleanSupplier policy) {
        try {
            return policy != null && policy.getAsBoolean();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static final class Controller implements Application.ActivityLifecycleCallbacks {
        final Activity activity;
        final Context app;
        final BooleanSupplier policy;
        final AppSheet sheet;
        final Runnable keepChecking = this::recheck;
        final BitSet selection = new BitSet();
        final AtomicBoolean uploadForeground = new AtomicBoolean(true);
        BrowserTorrentReceivedSeedQa seedSource;
        BrowserTorrentReceivedSeedQa.Attempt seedAttempt;
        boolean closed, registered, sequential;
        int generation, page;
        String trackerText = "";
        FutureTask<Void> worker;
        Runnable cancelLease;
        Runnable workerTimeout;
        byte[] metainfo;
        BrowserTorrentIntake.Torrent fixture;
        BrowserTorrentPublicPeerReceiveQa.Candidates candidates;

        Controller(Activity activity, BooleanSupplier policy) {
            this(activity, policy, "Controlled public torrent QA");
        }

        Controller(Activity activity, BooleanSupplier policy, String title) {
            this.activity = activity;
            app = activity.getApplicationContext();
            this.policy = policy;
            sheet = new AppSheet(activity, title);
            sheet.setOnDismissListener(dialog -> finish());
            sheet.setUserCloseAction(this::close);
        }

        private void begin() {
            activity.getApplication().registerActivityLifecycleCallbacks(this);
            registered = true;
            sheet.show();
            MAIN.postDelayed(keepChecking, RECHECK_MS);
        }

        void open(Uri selected) {
            begin();
            if (!localDocument(app, selected)) {
                notice("Choose one local .torrent document. Cloud or shared provider links are not accepted.");
                return;
            }
            LocalRead read = new LocalRead();
            work("Reading the local test fixture. No network request.", 8_000L, read::cancel,
                    () -> readFixture(app, selected, read), loaded -> {
                        metainfo = loaded.bytes;
                        fixture = loaded.torrent;
                        showTrackerEntry();
                    }, "The local file is not a supported bounded, non-private v1 fixture.");
        }

        private boolean showing() {
            return !closed && !activity.isFinishing() && !activity.isDestroyed() && sheet.isShowing()
                    && available(activity) && allowed(policy);
        }

        private void recheck() {
            if (!showing()) close();
            else {
                if (seedAttempt != null) seedAttempt.revokeIfStale();
                MAIN.postDelayed(keepChecking, RECHECK_MS);
            }
        }

        private void close() {
            finish();
            if (sheet.isShowing()) sheet.dismiss();
        }

        private void finish() {
            if (closed) return;
            closed = true;
            uploadForeground.set(false);
            cancelWork();
            discardSeedAttempt();
            seedSource = null;
            MAIN.removeCallbacks(keepChecking);
            if (registered) activity.getApplication().unregisterActivityLifecycleCallbacks(this);
            registered = false;
            if (metainfo != null) Arrays.fill(metainfo, (byte) 0);
            metainfo = null;
            fixture = null;
            candidates = null;
            trackerText = "";
        }

        private void cancelWork() {
            generation++;
            if (workerTimeout != null) MAIN.removeCallbacks(workerTimeout);
            workerTimeout = null;
            if (cancelLease != null) cancelLease.run();
            cancelLease = null;
            if (worker != null) worker.cancel(true);
            worker = null;
        }

        private <T> void work(String message, long timeoutMs, Runnable revoke, Callable<T> task,
                Consumer<T> success, String failure) {
            work(message, timeoutMs, revoke, task, success, failure,
                    "The timed check was cancelled. Nothing was shared.");
        }

        private <T> void work(String message, long timeoutMs, Runnable revoke, Callable<T> task,
                Consumer<T> success, String failure, String timeoutNotice) {
            if (!showing()) { revoke.run(); close(); return; }
            cancelWork();
            int token = generation;
            cancelLease = revoke;
            render("Working", message);
            button("Cancel and close", this::close);
            worker = new FutureTask<>(() -> {
                T value = null;
                try {
                    value = task.call();
                } catch (Exception unavailable) {
                    // Do not display server output, URLs, provider errors or transport details.
                }
                T completed = value;
                MAIN.post(() -> {
                    if (token != generation || closed) return;
                    if (!showing()) { close(); return; }
                    if (workerTimeout != null) MAIN.removeCallbacks(workerTimeout);
                    workerTimeout = null;
                    worker = null;
                    cancelLease = null;
                    if (completed == null) notice(failure);
                    else success.accept(completed);
                });
                return null;
            });
            workerTimeout = () -> {
                if (token != generation || closed) return;
                cancelWork();
                if (showing()) notice(timeoutNotice);
                else close();
            };
            try {
                WORKER.execute(worker);
                MAIN.postDelayed(workerTimeout, timeoutMs);
            } catch (RejectedExecutionException busy) {
                cancelWork();
                notice("A previous QA operation is closing. Reopen this test after it stops.");
            }
        }

        private void showMagnetForm() {
            render("Step 1 of 2: Review a v1 magnet",
                    "Debug lab only. Enter a magnet for a synthetic fixture and a numeric endpoint"
                    + " you operate. Tracker and peer hints inside the magnet are ignored.");
            EditText magnet = qaInput("v1 magnet URI",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
                    BrowserTorrentIntake.MAX_MAGNET_CHARS + 1);
            EditText numeric = qaInput("Public IPv4 or IPv6, without brackets",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 46);
            EditText port = qaInput("TCP port 49152 to 65535", InputType.TYPE_CLASS_NUMBER, 6);
            button("Review exact peer (no connection)", () -> {
                String typedPort = port.getText().toString();
                try {
                    if (!typedPort.matches("[0-9]{1,5}")) throw new IOException("Invalid port.");
                    BrowserTorrentMagnetMetadataQa.Review review =
                            BrowserTorrentMagnetMetadataQa.review(app, false, true,
                                    magnet.getText().toString(), numeric.getText().toString(),
                                    Integer.parseInt(typedPort));
                    showMagnetConsent(review);
                } catch (IOException | RuntimeException rejected) {
                    notice("Use a valid v1 fixture magnet, a public numeric IP, and a high port"
                            + " on the current validated direct Android network. No peer was contacted.");
                    button("Enter details again", this::showMagnetForm);
                }
            });
        }

        private EditText qaInput(String hint, int inputType, int cap) {
            EditText input = new EditText(activity);
            input.setTextColor(sheet.theme.ink);
            input.setSingleLine(true);
            input.setInputType(inputType);
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(cap)});
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            input.setSaveEnabled(false);
            input.setHint(hint);
            sheet.content.addView(input, new LinearLayout.LayoutParams(-1, -2));
            return input;
        }

        private void showMagnetConsent(BrowserTorrentMagnetMetadataQa.Review review) {
            render("Step 2 of 2: Approve metadata only", review.disclosure);
            code(review.endpoint);
            code("v1 hash: " + review.infoHash);
            if (review.ignoredMagnetOptions) line("Discarded tracker, peer or other magnet options.");
            line("Only the verified file list is shown. This approval cannot start a download.");
            CheckBox owned = confirm("I operate this exact peer and authorize this metadata check.");
            Button read = button("Connect once for metadata only", () -> {
                if (!owned.isChecked()) return;
                try {
                    BrowserTorrentMagnetMetadataQa.Permit permit =
                            BrowserTorrentMagnetMetadataQa.approve(app, false, true, review,
                                    BrowserTorrentMagnetMetadataQa.Consent
                                            .READ_ONLY_METADATA_FROM_ONE_CONTROLLED_PEER, true);
                    work("Reading bounded metadata from the approved peer. No file payload is requested.",
                            17_000L, permit::cancel,
                            () -> BrowserTorrentMagnetMetadataQa.fetchOnce(app, false, true, permit),
                            this::showMagnetManifest,
                            "Could not verify metadata for this v1 hash. No files were downloaded"
                                    + " or saved, and no other peer was tried.");
                } catch (IOException | RuntimeException rejected) {
                    notice("Approval expired or the direct network changed. No peer was contacted.");
                    button("Review a fresh endpoint", this::showMagnetForm);
                }
            });
            read.setEnabled(false);
            owned.setOnCheckedChangeListener((view, checked) -> read.setEnabled(checked));
            button("Back without connecting", this::showMagnetForm);
        }

        private void showMagnetManifest(BrowserTorrentMagnetMetadataQa.Manifest manifest) {
            render("Verified magnet file list",
                    "Metadata only. No files were downloaded, saved or uploaded.");
            line(manifest.name);
            code("v1 hash: " + manifest.infoHash);
            line(manifest.files.size() + " file(s), " + size(manifest.totalBytes) + " advertised.");
            for (BrowserTorrentIntake.FileEntry file : manifest.files)
                line(String.join("/", file.path) + " (" + size(file.length) + ")");
            if (manifest.payloadReviewAvailable(app)) {
                line("Optional: review a separate receive from the same exact peer and network."
                        + " Opening the review does not contact the peer or save anything.");
                button("Review payload receive from the same peer", () -> {
                    if (showing() && manifest.openPayloadReview(activity, policy)) close();
                    else notice("The verified magnet review expired or the exact network changed."
                            + " No payload connection was started.");
                });
            }
            button("Close metadata lab", this::close);
        }

        private void showTrackerEntry() {
            render("Step 1 of 3: Local fixture",
                    "Debug lab only. Use only a tracker and peer you operate for a synthetic fixture."
                    + " This is not public swarm support.");
            line("Fixture: " + fixture.name);
            code("v1 hash: " + fixture.infoHashHex);
            line("Enter the exact HTTPS /announce URL. Existing queries and embedded tokens are not accepted.");
            EditText input = new EditText(activity);
            input.setTextColor(sheet.theme.ink);
            input.setSingleLine(true);
            input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            input.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
            // Keep one overflow character so paste cannot silently discard an extra query.
            input.setFilters(new InputFilter[] {new InputFilter.LengthFilter(281)});
            input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            input.setSaveEnabled(false);
            input.setText(trackerText);
            input.setHint("https://your-qa-tracker.example/announce");
            sheet.content.addView(input, new LinearLayout.LayoutParams(-1, -2));
            button("Review tracker (no network)", () -> {
                trackerText = input.getText().toString();
                try {
                    BrowserTorrentPublicPeerReceiveQa.TrackerReview reviewed =
                            BrowserTorrentPublicPeerReceiveQa.reviewTracker(app, false, true,
                                    trackerText, metainfo);
                    showTrackerConsent(reviewed);
                } catch (IOException | RuntimeException invalid) {
                    notice("Use a plain HTTPS /announce URL on your own compatible QA tracker.");
                    button("Edit tracker address", this::showTrackerEntry);
                }
            });
        }

        private void showTrackerConsent(BrowserTorrentPublicPeerReceiveQa.TrackerReview review) {
            render("Step 2 of 3: Approve tracker", review.disclosure);
            code(review.trackerUrl);
            code(review.infoHash);
            CheckBox owned = confirm("I operate this fixture tracker and it accepts the stated test request.");
            Button send = button("Send ONE tracker request", () -> {
                if (!owned.isChecked()) return;
                try {
                    BrowserTorrentPublicPeerReceiveQa.TrackerPermit permit =
                            BrowserTorrentPublicPeerReceiveQa.approveTracker(app, false, true, review,
                                    true, true);
                    work("Checking the exact approved tracker once. No peers are contacted.", 14_000L,
                            permit::cancel, () -> BrowserTorrentPublicPeerReceiveQa.findCandidates(
                                    app, false, true, permit), result -> {
                                        candidates = result;
                                        page = 0;
                                        showFiles();
                                    }, "The approved tracker did not return a usable compact fixture response."
                                            + " No peer was contacted.");
                } catch (IOException | RuntimeException rejected) {
                    notice("Tracker approval expired or was rejected. No request was sent.");
                    button("Review tracker again", this::showTrackerEntry);
                }
            });
            send.setEnabled(false);
            owned.setOnCheckedChangeListener((view, checked) -> send.setEnabled(checked));
            button("Back without sending", this::showTrackerEntry);
        }

        private void showFiles() {
            if (candidates.labels.isEmpty()) {
                notice("No eligible controlled high-port peer was returned. No peer was contacted.");
                return;
            }
            render("Step 3 of 3: Select verified output",
                    "Candidates are not trusted or contacted automatically. First select the fixture files.");
            code("v1 hash: " + candidates.infoHash);
            for (int i = 0; i < fixture.files.size(); i++) {
                final int index = i;
                BrowserTorrentIntake.FileEntry file = fixture.files.get(index);
                CheckBox row = confirm(String.join("/", file.path) + " (" + size(file.length) + ")");
                row.setChecked(selection.get(index));
                row.setOnCheckedChangeListener((view, checked) -> selection.set(index, checked));
                if (file.length == 0) line("Empty file. It does not require a piece request.");
            }
            CheckBox ordered = confirm("Request available selected pieces in order");
            ordered.setChecked(sequential);
            ordered.setOnCheckedChangeListener((view, checked) -> sequential = checked);
            button("Choose one peer (no connection)", () -> {
                boolean hasPayload = false;
                for (int i = selection.nextSetBit(0); i >= 0; i = selection.nextSetBit(i + 1)) {
                    if (fixture.files.get(i).length > 0) { hasPayload = true; break; }
                }
                if (!hasPayload) {
                    line("Select at least one file with data.");
                    return;
                }
                showPeers();
            });
        }

        private void showPeers() {
            render("Choose one controlled peer",
                    "Pick only the numeric endpoint that you operate for this exact fixture.");
            int pages = (candidates.labels.size() + PEERS_PER_PAGE - 1) / PEERS_PER_PAGE;
            line("Page " + (page + 1) + " of " + pages);
            for (int i = page * PEERS_PER_PAGE;
                    i < Math.min(candidates.labels.size(), (page + 1) * PEERS_PER_PAGE); i++) {
                final int position = i;
                button("Review " + candidates.labels.get(i), () -> {
                    int[] selected = new int[selection.cardinality()];
                    int index = 0;
                    for (int j = selection.nextSetBit(0); j >= 0; j = selection.nextSetBit(j + 1))
                        selected[index++] = j;
                    try {
                        BrowserTorrentPublicPeerReceiveQa.PeerReview review =
                                BrowserTorrentPublicPeerReceiveQa.reviewPeer(app, false, true,
                                        candidates, position, selected, sequential);
                        showPeerConsent(review);
                    } catch (IOException | RuntimeException unavailable) {
                        notice("The peer list expired, or the Android network or selection is not safe."
                                + " No peer was contacted.");
                        button("Start a fresh tracker review", this::showTrackerEntry);
                    }
                });
            }
            if (page > 0) button("Previous peers", () -> { page--; showPeers(); });
            if (page + 1 < pages) button("Next peers", () -> { page++; showPeers(); });
            button("Change selected files", this::showFiles);
        }

        private void showPeerConsent(BrowserTorrentPublicPeerReceiveQa.PeerReview review) {
            render("Approve ONE receive-only connection", review.disclosure);
            code(review.endpointLabel);
            code(review.infoHash);
            for (BrowserTorrentIntake.FileEntry file : review.selectedFiles)
                line(String.join("/", file.path) + " (" + size(file.length) + ")");
            line("Verified output only: " + size(review.selectedBytes)
                    + ". No file is saved or published by this QA sheet.");
            CheckBox owned = confirm("I operate this peer and authorize receiving this fixture.");
            Button receive = button("Connect once and verify", () -> {
                if (!owned.isChecked()) return;
                try {
                    BrowserTorrentPublicPeerReceiveQa.PeerPermit permit =
                            BrowserTorrentPublicPeerReceiveQa.approvePeer(app, false, true, review,
                                    BrowserTorrentPublicPeerReceiveQa.Consent
                                            .CONNECT_ONCE_TO_CONTROLLED_PEER_RECEIVE_ONLY,
                                    true);
                    work("Receiving only from the exact approved peer and verifying selected output.",
                            22_000L, permit::cancel,
                            () -> BrowserTorrentPublicPeerReceiveQa.receiveOnce(app, false, true, permit),
                            verified -> {
                                discardSeedAttempt();
                                seedSource = BuildConfig.TORRENT_FIXTURE_LAB
                                        ? BrowserTorrentReceivedSeedQa.capture(fixture, review, verified) : null;
                                showVerified(review, verified);
                            },
                            "Receive stopped or could not be verified. No files were saved."
                                    + " No alternate peer was tried.");
                } catch (IOException | RuntimeException rejected) {
                    notice("Approval expired or the network changed. No peer was contacted.");
                    button("Review a fresh peer", this::showPeers);
                }
            });
            receive.setEnabled(false);
            owned.setOnCheckedChangeListener((view, checked) -> receive.setEnabled(checked));
            button("Back without connecting", this::showPeers);
        }

        private void showVerified(BrowserTorrentPublicPeerReceiveQa.PeerReview review,
                BrowserTorrentPublicPeerReceiveQa.Received verified) {
            render("Fixture verified", verified.fileIndices.size() + " selected file(s), "
                    + size(review.selectedBytes) + " verified. Nothing has been saved or uploaded.");
            line("Optional: stage only these files in this debug app's private cache. The cache is"
                    + " temporary and Android may clear it. A separate review is required to export one file.");
            button("Stage verified files in QA cache", () -> {
                BrowserTorrentQaPrivateStage.Cancel cancel = new BrowserTorrentQaPrivateStage.Cancel();
                work("Staging verified files in private QA cache. No network request.",
                        10_000L, cancel::request,
                        () -> BrowserTorrentQaPrivateStage.stage(app, false, true, review,
                                verified, true, cancel), this::showStageReceipt,
                        "No QA receipt was issued. The private cache may be unavailable or full."
                                + " Nothing was shared.");
            });
            button("Review export of one verified file", () -> chooseOneQaExport(review, verified));
            if (seedSource != null && seedSource.fresh()) {
                button("Review a separate QA seed upload (no connection)",
                        () -> showSeedDestination(review.infoHash, () -> showVerified(review, verified)));
            }
            button("Close without saving", this::close);
        }

        private void discardSeedAttempt() {
            if (seedAttempt != null) seedAttempt.close();
            seedAttempt = null;
        }

        private void showSeedDestination(String infoHash, Runnable backToVerified) {
            discardSeedAttempt();
            BrowserTorrentReceivedSeedQa complete = seedSource;
            if (!BuildConfig.TORRENT_FIXTURE_LAB || complete == null || !complete.fresh()) {
                notice("The complete QA receive result expired or was unavailable. Nothing was uploaded.");
                return;
            }
            render("Review a separate QA seed upload",
                    "Only use a synthetic fixture and a test peer you operate and authorize."
                    + " Every original file must be present. Reviewing will not contact a peer.");
            line(complete.fixtureLabel());
            code("v1 hash: " + infoHash);
            EditText numeric = qaInput("Controlled numeric IPv4 or IPv6 (no brackets)",
                    InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                            | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 46);
            EditText port = qaInput("TCP port 49152 to 65535", InputType.TYPE_CLASS_NUMBER, 6);
            button("Reverify complete fixture offline", () -> {
                try {
                    BrowserTorrentReceivedSeedQa.Attempt attempt = complete.reviewDestination(app,
                            uploadForeground::get, numeric.getText().toString(), port.getText().toString());
                    seedAttempt = attempt;
                    work("Rechecking every original file length and piece hash. No network request.",
                            8_000L, attempt::close, attempt::verifyOffline,
                            upload -> showSeedApproval(backToVerified, attempt, upload),
                            "The complete receive result, exact peer or Android network could not be reviewed."
                                    + " No peer was contacted.");
                } catch (IOException | RuntimeException rejected) {
                    discardSeedAttempt();
                    notice("Enter a valid controlled numeric public high-port peer for a fresh complete result."
                            + " No peer was contacted.");
                    button("Back without uploading", backToVerified);
                }
            });
            button("Back without uploading", backToVerified);
        }

        private void showSeedApproval(Runnable backToVerified,
                BrowserTorrentReceivedSeedQa.Attempt attempt,
                BrowserTorrentDirectPeerSeederQa.Review review) {
            render("Approve ONE QA seed upload", review.disclosure);
            code(review.numericPeer);
            code("v1 hash: " + review.infoHash);
            line(review.verifiedBytes + " verified payload bytes maximum, " + attempt.networkLabel());
            line("Closing, switching apps, disabling QA or changing the exact network stops future sends;"
                    + " already sent bytes cannot be taken back.");
            CheckBox consent = confirm("I operate this exact peer and explicitly authorize sending this"
                    + " complete synthetic fixture to it on the shown network.");
            Button seed = button("Upload to this one peer", () -> {
                if (!consent.isChecked() || attempt != seedAttempt) return;
                try {
                    BrowserTorrentDirectPeerSeederQa.Permit permit = attempt.approve(review, true);
                    work("Uploading only requested verified blocks to the one approved peer.",
                            22_000L, () -> { permit.cancel(); attempt.close(); },
                            () -> BrowserTorrentDirectPeerSeederQa.seedOnce(permit), this::showSeedResult,
                            "The approved upload did not finish. No alternate peer was tried."
                                    + " If anything reached the approved peer, it cannot be recalled.",
                            "The approved upload timed out. No alternate peer was tried."
                                    + " The approved peer might have received some bytes.");
                } catch (IOException | RuntimeException rejected) {
                    discardSeedAttempt();
                    notice("Approval expired or the network changed. No seed upload was started.");
                    button("Back to verified result", backToVerified);
                }
            });
            seed.setEnabled(false);
            consent.setOnCheckedChangeListener((view, checked) -> seed.setEnabled(checked));
            button("Back without uploading", () -> {
                discardSeedAttempt();
                backToVerified.run();
            });
        }

        private void showSeedResult(BrowserTorrentDirectPeerSeederQa.UploadResult upload) {
            discardSeedAttempt();
            render("QA seed upload ended",
                    upload.completedSendBytes + " bytes in completed sends; peer storage is not confirmed.");
            if (upload.fullByteBudgetSent) line("The complete approved fixture byte budget was sent.");
            else if (upload.partialDeliveryPossible)
                line("The approved peer may have received a partial fixture.");
            line("No other peer was tried. No upload will restart automatically.");
            button("Close QA", this::close);
        }

        private void chooseOneQaExport(BrowserTorrentPublicPeerReceiveQa.PeerReview source,
                BrowserTorrentPublicPeerReceiveQa.Received verified) {
            render("Choose one verified file to export",
                    "Nothing is written here. Select exactly one file, then review its separate"
                    + " public Downloads confirmation. The app will not open, share or upload it.");
            for (int position = 0; position < source.selectedIndices.size(); position++) {
                final int index = source.selectedIndices.get(position);
                BrowserTorrentIntake.FileEntry file = source.selectedFiles.get(position);
                line(String.join("/", file.path) + " (" + size(file.length) + ")");
                button("Review export of file #" + index, () -> {
                    try {
                        BrowserTorrentQaOneFileExport.Review review =
                                BrowserTorrentQaOneFileExport.review(app, false, true, source,
                                        verified, index);
                        confirmQaExport(source, verified, review);
                    } catch (IOException | RuntimeException unavailable) {
                        notice("The verified source is unavailable. No export was started.");
                    }
                });
            }
            button("Back without exporting", () -> showVerified(source, verified));
        }

        private void confirmQaExport(BrowserTorrentPublicPeerReceiveQa.PeerReview source,
                BrowserTorrentPublicPeerReceiveQa.Received verified,
                BrowserTorrentQaOneFileExport.Review review) {
            render("Confirm one public Downloads copy",
                    "This is separate from private QA staging. The one verified file will go to"
                    + " the Android Downloads collection. Other apps with Downloads access may see it.");
            line("Verified source: " + String.join("/", review.originalPath) + " (" + size(review.size) + ")");
            line("Folder: " + BrowserTorrentQaOneFileExport.FOLDER_LABEL);
            code(review.filename);
            line("A new .bin copy only. Android will not replace an existing file, and may append"
                    + " a collision suffix. Nothing is opened, shared or uploaded.");
            CheckBox confirmed = confirm("I approve publishing this one verified file to Downloads.");
            Button publish = button("Publish this one verified file", () -> {
                if (!confirmed.isChecked()) return;
                try {
                    BrowserTorrentQaOneFileExport.Permit permit =
                            BrowserTorrentQaOneFileExport.approve(app, false, true, review,
                                    BrowserTorrentQaOneFileExport.Consent
                                            .PUBLISH_ONE_NEW_VERIFIED_BIN_IN_QA_DOWNLOADS);
                    work("Verifying one new Downloads copy. No network request.", 17_000L, permit::cancel,
                            () -> BrowserTorrentQaOneFileExport.exportOnce(app, false, true, permit),
                            this::showExportReceipt,
                            "Could not confirm this QA export. If Downloads is updating, inspect"
                                    + " the reviewed folder before making another export.");
                } catch (IOException | RuntimeException unavailable) {
                    notice("Approval expired or was not accepted. No export was started.");
                    button("Review the file again", () -> chooseOneQaExport(source, verified));
                }
            });
            publish.setEnabled(false);
            confirmed.setOnCheckedChangeListener((view, checked) -> publish.setEnabled(checked));
            button("Back without publishing", () -> chooseOneQaExport(source, verified));
        }

        private void showExportReceipt(BrowserTorrentQaOneFileExport.Receipt receipt) {
            if (receipt.confirmed) {
                render("Verified QA export published", "One new Downloads copy, "
                        + size(receipt.size) + ". Nothing was opened, shared or uploaded.");
                line(BrowserTorrentQaOneFileExport.FOLDER_LABEL);
                code(receipt.filename);
                button("Close lab", this::close);
            } else {
                notice("Android did not confirm publication. Check the Downloads folder for the"
                        + " reviewed name before retrying. There was no automatic retry.");
                line(BrowserTorrentQaOneFileExport.FOLDER_LABEL);
                code(receipt.filename);
            }
        }

        private void showStageReceipt(BrowserTorrentQaPrivateStage.Receipt receipt) {
            render("Private QA receipt", receipt.entries.size() + " selected file(s), "
                    + size(receipt.bytes) + " staged. Nothing was shared. Android may clear this cache.");
            code(receipt.cacheFolder);
            line("paths.json records the original folder structure. Stored payload names use only"
                    + " verified file indices and are not opened here.");
            for (BrowserTorrentQaPrivateStage.Entry entry : receipt.entries) {
                code(entry.storedName);
                line(String.join("/", entry.originalPath) + " (" + size(entry.size) + ")");
            }
            button("Close lab", this::close);
        }

        private String size(long bytes) { return Formatter.formatFileSize(activity, bytes); }

        private void notice(String message) {
            render("QA status", message);
            button("Close lab", this::close);
        }

        private void render(String heading, String description) {
            sheet.content.removeAllViews();
            TextView title = sheet.text(heading, 16, sheet.theme.ink);
            if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
            sheet.content.addView(title, new LinearLayout.LayoutParams(-1, -2));
            line(description);
        }

        private void line(String description) {
            sheet.content.addView(sheet.text(description, 14, sheet.theme.ink),
                    new LinearLayout.LayoutParams(-1, -2));
        }

        private void code(String value) {
            TextView label = sheet.text(value, 13, sheet.theme.ink);
            label.setTextDirection(View.TEXT_DIRECTION_LTR);
            label.setTextIsSelectable(true);
            sheet.content.addView(label, new LinearLayout.LayoutParams(-1, -2));
        }

        private CheckBox confirm(String label) {
            CheckBox row = new CheckBox(activity);
            row.setText(label);
            row.setTextColor(sheet.theme.ink);
            row.setMinHeight(sheet.dp(48));
            sheet.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return row;
        }

        private Button button(String label, Runnable action) {
            Button row = new Button(activity);
            row.setAllCaps(false);
            row.setMinHeight(sheet.dp(48));
            row.setText(label);
            row.setOnClickListener(view -> {
                if (!showing()) { close(); return; }
                action.run();
            });
            sheet.content.addView(row, new LinearLayout.LayoutParams(-1, -2));
            return row;
        }

        @Override public void onActivityCreated(Activity a, Bundle state) {}
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityResumed(Activity a) {}
        @Override public void onActivityPaused(Activity a) { if (a == activity) close(); }
        @Override public void onActivityStopped(Activity a) { if (a == activity) close(); }
        @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
        @Override public void onActivityDestroyed(Activity a) { if (a == activity) close(); }
    }

    private static final class Loaded {
        final byte[] bytes;
        final BrowserTorrentIntake.Torrent torrent;
        Loaded(byte[] bytes, BrowserTorrentIntake.Torrent torrent) {
            this.bytes = bytes;
            this.torrent = torrent;
        }
    }

    private static boolean localDocument(Context context, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null) return false;
        String authority = uri.getEncodedAuthority();
        if (!"com.android.externalstorage.documents".equals(authority)
                && !"com.android.providers.downloads.documents".equals(authority)) return false;
        try {
            List<String> path = uri.getPathSegments();
            return path.size() == 2 && "document".equals(path.get(0))
                    && DocumentsContract.isDocumentUri(context, uri);
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private static Loaded readFixture(Context context, Uri uri, LocalRead lease)
            throws IOException, BrowserTorrentIntake.Rejected {
        if (!localDocument(context, uri)) throw new IOException("Local document required.");
        ParcelFileDescriptor file = context.getContentResolver().openFileDescriptor(uri, "r", lease.cancel);
        if (file == null) throw new IOException("Local document unavailable.");
        lease.descriptor.set(file);
        try (ParcelFileDescriptor.AutoCloseInputStream stream =
                new ParcelFileDescriptor.AutoCloseInputStream(file)) {
            lease.check();
            StructStat stat;
            try { stat = Os.fstat(file.getFileDescriptor()); }
            catch (ErrnoException unavailable) { throw new IOException("Local file stat failed."); }
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size < 1 || stat.st_size > METADATA_BYTES)
                throw new IOException("Not a bounded local file.");
            byte[] bytes = new byte[(int)stat.st_size];
            int read = 0;
            while (read < bytes.length) {
                lease.check();
                int n = stream.read(bytes, read, bytes.length - read);
                if (n <= 0) throw new IOException("Local fixture changed while reading.");
                read += n;
            }
            lease.check();
            if (stream.read() != -1) throw new IOException("Local fixture grew while reading.");
            BrowserTorrentIntake.Torrent fixture = BrowserTorrentIntake.readTorrent(bytes);
            if (fixture.privateTorrent || fixture.totalLength <= 0
                    || fixture.totalLength > BrowserTorrentDirectPeerQa.MAX_FIXTURE_BYTES
                    || fixture.files.size() > 32 || fixture.pieceCount < 1 || fixture.pieceCount > 256
                    || fixture.pieceLength > 1024 * 1024) throw new IOException("Unsupported fixture.");
            return new Loaded(bytes, fixture);
        } finally {
            lease.descriptor.compareAndSet(file, null);
        }
    }

    private static final class LocalRead {
        final CancellationSignal cancel = new CancellationSignal();
        final AtomicReference<ParcelFileDescriptor> descriptor = new AtomicReference<>();

        void check() throws InterruptedIOException {
            if (cancel.isCanceled() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Review cancelled.");
        }

        void cancel() {
            cancel.cancel();
            BrowserPublicTls.shut(descriptor.getAndSet(null));
        }
    }
}
