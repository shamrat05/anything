package dev.fastsearch.android;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/** Manual, foreground-only public DASH workflow in the isolated Android QA build. */
final class BrowserDashExportSheet implements AutoCloseable, Application.ActivityLifecycleCallbacks {
    private static final long REVIEW_TIMEOUT_MS = 180_000;
    private static java.lang.ref.WeakReference<BrowserDashExportSheet> active =
            new java.lang.ref.WeakReference<>(null);

    private enum Phase { ENTRY, ADDRESS, INSPECTING, VARIANTS, REVIEW, EXPORTING, DONE }
    private final Activity activity;
    private final Context app;
    private final AppSheet sheet;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final String jobId = UUID.randomUUID().toString();
    private final BrowserHlsJob.Request request = new BrowserHlsJob.Request();
    private final Object handoff = new Object();
    private final Consumer<BrowserDashExport.SavedFile> onSaved;
    private volatile boolean closed;
    private Selection approvedSelection; // guarded by handoff
    private boolean commitStarted; // guarded by handoff
    private long reviewExpiresAt; // guarded by handoff
    private Phase phase = Phase.ENTRY; // main thread only
    private TextView status;
    private int lastStatus; // worker only
    private String entered = "", filename = "";
    private URI manifest;
    private BrowserDashPlan.Presentation inspected;
    private BrowserDashPlan.Track video, audio;
    private boolean registered;

    static boolean available(Context context) {
        return Build.VERSION.SDK_INT >= 29 && BrowserDownloadService.managedPreviewAvailable(context);
    }

    static void show(Activity activity) { show(activity, null); }

    static void show(Activity activity, Consumer<BrowserDashExport.SavedFile> onSaved) {
        show(activity,null,onSaved);
    }

    static void show(Activity activity,URI observed,Consumer<BrowserDashExport.SavedFile> onSaved) {
        if (activity == null || Looper.myLooper() != Looper.getMainLooper()
                || !available(activity) || activity.isFinishing() || activity.isDestroyed()) return;
        BrowserDashExportSheet previous = active.get();
        if (previous != null && !previous.closed) {
            if (previous.activity == activity) return;
            previous.close();
        }
        BrowserDashExportSheet controller = new BrowserDashExportSheet(activity, onSaved);
        if(observed!=null&&observed.equals(BrowserDashPlan.candidate(observed.toASCIIString()))){
            controller.entered=observed.toASCIIString();
            controller.manifest=observed;
        }
        active = new java.lang.ref.WeakReference<>(controller);
        controller.open();
    }

    private BrowserDashExportSheet(Activity activity, Consumer<BrowserDashExport.SavedFile> onSaved) {
        this.activity = activity;
        app = activity.getApplicationContext();
        this.onSaved = onSaved;
        sheet = new AppSheet(activity, activity.getString(R.string.browser_dash_title));
        sheet.setCanceledOnTouchOutside(false);
        sheet.setUserCloseAction(this::close);
        sheet.setBackNavigation(() -> { close(); return true; });
        sheet.setOnDismissListener(dialog -> close());
    }

    private void open() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { close(); return; }
        try {
            activity.registerActivityLifecycleCallbacks(this);
            registered = true;
            int blocked = blockedReason();
            if (blocked == 0 && manifest != null) showAddress();
            else if (blocked == 0) showEntry(0);
            else showOutcome(blocked, null);
            sheet.show();
        } catch (RuntimeException unavailable) {
            close();
        }
    }

    private int blockedReason() {
        if (!available(app) || !BrowserDownloadService.managedPreviewReady(app))
            return R.string.browser_dash_requires_queue;
        BrowserDownloadService.Job current = BrowserDownloadService.current();
        if (current != null && !current.finished() && !BrowserDownloadService.managedJobs().contains(current))
            return R.string.browser_dash_busy;
        if (BrowserDownloadDestination.preferAndroidDownloads(app)) return R.string.browser_dash_android_mode;
        return 0;
    }

    private void showEntry(int error) {
        reset(Phase.ENTRY);
        note(R.string.browser_dash_intro);
        if (error != 0) note(error);
        EditText link = input(R.string.browser_dash_address, entered, 2048,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        button(R.string.browser_dash_cancel, false, this::close);
        button(R.string.browser_dash_review_address, true, () -> {
            entered = link.getText().toString();
            manifest = BrowserDashPlan.candidate(entered);
            if (manifest == null) {
                link.setError(activity.getString(R.string.browser_dash_bad_address));
                return;
            }
            showAddress();
        });
    }

    private void showAddress() {
        reset(Phase.ADDRESS);
        note(R.string.browser_dash_address_notice);
        value(manifest.toASCIIString(), true);
        button(R.string.browser_dash_back, false, () -> showEntry(0));
        button(R.string.browser_dash_inspect, true, this::inspect);
    }

    private void inspect() {
        if (closed || phase != Phase.ADDRESS) return;
        int blocked = blockedReason();
        if (blocked != 0) { showOutcome(blocked, null); return; }
        BrowserManagedDownloadDispatch.Slot slot = BrowserManagedDownloadDispatch.reserve(jobId,
                BrowserDownloadService.managedLimit(app));
        if (slot == null) { showOutcome(R.string.browser_dash_busy, null); return; }
        URI reviewedAddress = manifest;
        try (BrowserManagedDownloadDispatch.Slot reservation = slot) {
            progress(Phase.INSPECTING, R.string.browser_dash_inspecting);
            if (!reservation.launch(jobId, () -> run(reviewedAddress)))
                showOutcome(R.string.browser_dash_busy, null);
        }
    }

    private void run(URI reviewedAddress) {
        BrowserDownloadDataBudget budget = null;
        BrowserDashExport.SavedFile saved = null;
        int failure = 0;
        try {
            check();
            budget = BrowserDownloadDataSettings.forTransfer(app);
            BrowserDownloadDataBudget metered = budget;
            BrowserTransferConditions conditions = BrowserTransferConditions.current(app);
            conditions.beginRun();
            BrowserTransferRate pace = new BrowserTransferRate(app, BrowserTransferRate.configured(app));
            BrowserHlsTransfer.Client client = (address, gate) -> {
                BrowserDownloadProtocol.Gate guarded = () -> {
                    gate.check();
                    check();
                    if (BrowserDownloadDestination.preferAndroidDownloads(app))
                        throw new ModeChanged();
                };
                BrowserPublicTls.Route route = conditions.awaitRoute(guarded, this::waiting);
                guarded.check();
                postStatus(R.string.browser_dash_connecting);
                BrowserHlsTransfer.Client upstream =
                        BrowserDashTransport.publicClient(request::attach, route, metered, jobId);
                BrowserHlsTransfer.Response response = upstream.open(address, guarded);
                return response.withBody(pace.wrap(response.body, () -> {
                    guarded.check();
                    if (conditions.awaitBattery(guarded, this::waiting)) postStatus(R.string.browser_dash_working);
                }));
            };
            BrowserDashPlan.Presentation presentation =
                    BrowserDashTransport.inspect(reviewedAddress, client, this::check);
            request.finish(); // no live socket while the person reviews.
            check();
            synchronized (handoff) {
                check();
                reviewExpiresAt = SystemClock.elapsedRealtime() + REVIEW_TIMEOUT_MS;
            }
            main.post(() -> { if (visible() && phase == Phase.INSPECTING) showVariants(presentation); });
            Selection selection = awaitSelection();
            check();
            if (BrowserDownloadDestination.preferAndroidDownloads(app)) throw new ModeChanged();
            if (!selection.reviewedPath.equals(selection.location.path(app, selection.name)))
                throw new DestinationChanged();
            postStatus(R.string.browser_dash_working);
            try (BrowserDashExport.Result result = BrowserDashExport.prepare(app, presentation,
                    selection.video, selection.audio, client, this::check)) {
                check();
                if (BrowserDownloadDestination.preferAndroidDownloads(app)) throw new ModeChanged();
                if (!selection.reviewedPath.equals(selection.location.path(app, selection.name)))
                    throw new DestinationChanged();
                saved = publish(result, reviewedAddress, selection);
            }
        } catch (BrowserDashPlan.Rejected rejected) {
            failure = planError(rejected.reason);
        } catch (BrowserDashFragment.Rejected rejected) {
            failure = rejected.reason == BrowserDashFragment.Why.PROTECTED
                    ? R.string.browser_dash_protected : R.string.browser_dash_fragment;
        } catch (BrowserDownloadDataBudget.LimitExceeded exhausted) {
            failure = R.string.browser_dash_limit;
        } catch (ModeChanged changed) {
            failure = R.string.browser_dash_android_mode;
        } catch (DestinationChanged changed) {
            failure = R.string.browser_dash_folder_changed;
        } catch (ReviewExpired expired) {
            failure = R.string.browser_dash_review_timeout;
        } catch (Exception unavailable) {
            failure = R.string.browser_dash_failed;
        } finally {
            request.finish();
            BrowserDownloadDataSettings.flush(budget, jobId, true);
        }
        BrowserDashExport.SavedFile settled = saved;
        int message = failure == 0 ? R.string.browser_dash_failed : failure;
        main.post(() -> {
            if (!visible()) return;
            if (settled != null) {
                showOutcome(0, settled);
                if (onSaved != null) onSaved.accept(settled);
            } else showOutcome(message, null);
        });
    }

    private BrowserDashExport.SavedFile publish(BrowserDashExport.Result result, URI address, Selection selection)
            throws Exception {
        return BrowserDashExport.publishPrepared(app, result, address, selection.name, selection.location,
                this::check, this::beginCommit);
    }

    /** Linearizes the final Android transaction against cancellation; no new work starts after close. */
    private void beginCommit() throws IOException {
        synchronized (handoff) {
            check();
            if (commitStarted) throw new IOException("DASH publication already started.");
            commitStarted = true;
        }
        postStatus(R.string.browser_dash_committing);
    }

    private Selection awaitSelection() throws IOException {
        synchronized (handoff) {
            while (approvedSelection == null) {
                check();
                long left = reviewExpiresAt - SystemClock.elapsedRealtime();
                if (left <= 0) throw new ReviewExpired();
                try { handoff.wait(left); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("DASH review was interrupted.");
                }
            }
            check();
            return approvedSelection;
        }
    }

    private void showVariants(BrowserDashPlan.Presentation presentation) {
        reset(Phase.VARIANTS);
        inspected = presentation;
        if (filename.isEmpty()) filename = defaultName(presentation.manifest);
        note(R.string.browser_dash_choose);
        value(presentation.manifest.toASCIIString(), true);
        TextView duration = sheet.text(activity.getString(R.string.browser_dash_duration,
                DateUtils.formatElapsedTime((presentation.durationUs + 999_999) / 1_000_000)), 14, sheet.theme.muted);
        sheet.content.addView(duration);
        note(R.string.browser_dash_video);
        RadioGroup videos = new RadioGroup(activity);
        videos.setOrientation(LinearLayout.VERTICAL);
        sheet.content.addView(videos);
        note(R.string.browser_dash_audio);
        RadioGroup audios = new RadioGroup(activity);
        audios.setOrientation(LinearLayout.VERTICAL);
        if (presentation.audio.isEmpty()) value(activity.getString(R.string.browser_dash_no_audio), false);
        else sheet.content.addView(audios);
        EditText name = input(R.string.browser_dash_filename, filename, 200,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        button(R.string.browser_dash_cancel, false, this::close);
        Button review = button(R.string.browser_dash_review_export, true, () -> {
            filename = name.getText().toString();
            if (!BrowserRules.validDownloadName(filename)
                    || !filename.toLowerCase(Locale.ROOT).endsWith(".mp4")) {
                name.setError(activity.getString(R.string.browser_dash_bad_filename));
                return;
            }
            if (video == null || !presentation.audio.isEmpty() && audio == null) return;
            BrowserDownloadDestination.Location location = BrowserDownloadDestination.Location.current(app);
            String path = folderForReview(location, filename);
            if (path == null) {
                name.setError(activity.getString(R.string.browser_dash_folder_changed));
                return;
            }
            showReview(new Selection(video, audio, filename, location, path));
        });
        addTracks(videos, presentation.video, true, review);
        addTracks(audios, presentation.audio, false, review);
        updateVariants(review);
    }

    private void addTracks(RadioGroup group, List<BrowserDashPlan.Track> tracks, boolean isVideo, Button review) {
        for (BrowserDashPlan.Track track : tracks) {
            RadioButton button = new Controls.Choice(activity);
            button.setId(View.generateViewId());
            button.setText(trackLabel(track));
            button.setTextColor(sheet.theme.ink);
            button.setButtonTintList(ColorStateList.valueOf(sheet.theme.accent));
            button.setMinHeight(sheet.dp(48));
            group.addView(button, new RadioGroup.LayoutParams(-1, -2));
            if (track == (isVideo ? video : audio)) group.check(button.getId());
            button.setOnClickListener(view -> {
                if (isVideo) video = track;
                else audio = track;
                updateVariants(review);
            });
        }
    }

    private void updateVariants(Button review) {
        review.setEnabled(video != null && (inspected.audio.isEmpty() || audio != null));
    }

    private CharSequence trackLabel(BrowserDashPlan.Track track) {
        long rate = Math.max(1L, track.bandwidth / 1000);
        if (track.kind == BrowserDashPlan.Kind.VIDEO)
            return activity.getString(R.string.browser_dash_video_option, track.width, track.height, rate, track.id);
        Locale display = activity.getResources().getConfiguration().getLocales().get(0);
        String language = track.language.isEmpty() ? activity.getString(R.string.browser_dash_unknown_language)
                : Locale.forLanguageTag(track.language).getDisplayName(display);
        return activity.getString(R.string.browser_dash_audio_option, language, rate, track.id);
    }

    private void showReview(Selection selection) {
        reset(Phase.REVIEW);
        note(R.string.browser_dash_export_notice);
        value(manifest.toASCIIString(), true);
        note(R.string.browser_dash_video);
        value(trackLabel(selection.video), false);
        note(R.string.browser_dash_audio);
        value(selection.audio == null ? activity.getString(R.string.browser_dash_no_audio)
                : trackLabel(selection.audio), false);
        note(R.string.browser_dash_filename);
        value(selection.name, false);
        note(R.string.browser_dash_folder);
        value(selection.reviewedPath, true);
        button(R.string.browser_dash_back, false, () -> showVariants(inspected));
        button(R.string.browser_dash_export, true, () -> {
            if (!visible() || phase != Phase.REVIEW) return;
            synchronized (handoff) {
                if (closed || approvedSelection != null || SystemClock.elapsedRealtime() >= reviewExpiresAt)
                    return;
                progress(Phase.EXPORTING, R.string.browser_dash_working);
                approvedSelection = selection;
                handoff.notifyAll();
            }
        });
    }

    private void progress(Phase next, int message) {
        reset(next);
        status = sheet.text(activity.getString(message), 15, sheet.theme.ink);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        ProgressBar bar = new Controls.Busy(activity);
        bar.setIndeterminate(true);
        bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(sheet.dp(32), sheet.dp(32));
        lp.topMargin = sheet.dp(12);
        sheet.content.addView(bar, lp);
        button(R.string.browser_dash_cancel, false, this::close);
    }

    private void waiting(String label) {
        if (BrowserTransferConditions.WAIT_WIFI.equals(label)) postStatus(R.string.browser_dash_waiting_wifi);
        else if (BrowserTransferConditions.WAIT_BATTERY.equals(label)) postStatus(R.string.browser_dash_waiting_battery);
        else if (BrowserTransferConditions.WAIT_CHARGER.equals(label)) postStatus(R.string.browser_dash_waiting_charger);
    }

    private void postStatus(int text) {
        if (lastStatus == text) return;
        lastStatus = text;
        main.post(() -> {
            if (!visible() || status == null) return;
            if (phase == Phase.INSPECTING || phase == Phase.EXPORTING) status.setText(text);
        });
    }

    private void showOutcome(int message, BrowserDashExport.SavedFile saved) {
        reset(Phase.DONE);
        if (saved == null) note(message);
        else value(activity.getString(R.string.browser_dash_saved, saved.name,
                Formatter.formatFileSize(activity, saved.bytes)), false);
        button(R.string.browser_dash_close, true, this::close);
    }

    private void reset(Phase next) {
        phase = next;
        status = null;
        sheet.content.removeAllViews();
        sheet.actions.removeAllViews();
    }

    private EditText input(int label, String text, int maxLength, int inputType) {
        EditText edit = new Controls.Field(activity);
        edit.setId(View.generateViewId());
        edit.setSingleLine(true);
        edit.setInputType(inputType);
        edit.setTextColor(sheet.theme.ink);
        edit.setHintTextColor(sheet.theme.muted);
        edit.setBackground(sheet.theme.searchFieldBackground(sheet.dp(8), sheet.dp(1)));
        edit.setPadding(sheet.dp(12), 0, sheet.dp(12), 0);
        edit.setMinHeight(sheet.dp(48));
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        edit.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        edit.setSaveEnabled(false);
        edit.setFilters(new InputFilter[] {new InputFilter.LengthFilter(maxLength)});
        edit.setText(text);
        TextView caption = sheet.text(activity.getString(label), 15, sheet.theme.ink);
        caption.setLabelFor(edit.getId());
        sheet.content.addView(caption);
        sheet.content.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        return edit;
    }

    private Button button(int title, boolean primary, Runnable action) {
        Button result = sheet.action(activity.getString(title), primary, false, null);
        result.setOnClickListener(view -> { if (!closed) action.run(); });
        return result;
    }

    private void note(int text) { value(activity.getString(text), false); }

    private void value(CharSequence value, boolean leftToRight) {
        TextView label = sheet.text(value.toString(), 15, sheet.theme.ink);
        if (leftToRight) label.setTextDirection(View.TEXT_DIRECTION_LTR);
        label.setPadding(0, 0, 0, sheet.dp(8));
        sheet.content.addView(label, new LinearLayout.LayoutParams(-1, -2));
    }

    private static String defaultName(URI manifest) {
        String path = manifest.getPath(), last = path.substring(path.lastIndexOf('/') + 1);
        String candidate = last.substring(0, last.length() - 4) + ".mp4";
        return BrowserRules.validDownloadName(candidate) ? candidate : "dash-export.mp4";
    }

    private static String folderForReview(BrowserDownloadDestination.Location location, String filename) {
        if (!location.usesPickedFolder()) return location.path(filename);
        String label = location.pickedFolderLabel(), prefix = "Downloads/";
        if (label == null || !label.startsWith(prefix) || label.length() <= prefix.length()) return null;
        String base = BrowserDownloadFolder.DOWNLOADS_PATH + label.substring(prefix.length()) + "/";
        return location.catalog ? base + BrowserRules.DOWNLOAD_TYPES[BrowserRules.downloadFileType(filename)] + "/" : base;
    }

    private static int planError(BrowserDashPlan.Why reason) {
        switch (reason) {
            case PROTECTED: return R.string.browser_dash_protected;
            case LIVE: return R.string.browser_dash_live;
            case ADDRESS: return R.string.browser_dash_bad_address;
            case LIMIT: return R.string.browser_dash_limit;
            case UNSUPPORTED: return R.string.browser_dash_unsupported;
            default: return R.string.browser_dash_failed;
        }
    }

    private boolean visible() { return !closed && sheet.isShowing() && !activity.isFinishing() && !activity.isDestroyed(); }

    private void check() throws IOException {
        if (closed) throw new InterruptedIOException("DASH QA sheet is closed.");
        request.check();
    }

    @Override public void close() {
        synchronized (handoff) {
            if (closed) return;
            closed = true;
            handoff.notifyAll();
        }
        request.cancel();
        main.removeCallbacksAndMessages(null);
        if (registered && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activity.unregisterActivityLifecycleCallbacks(this);
            registered = false;
        }
        if (sheet.isShowing()) sheet.dismiss();
        if (active.get() == this) active.clear();
    }

    @Override public void onActivityCreated(Activity a, Bundle state) {}
    @Override public void onActivityStarted(Activity a) {}
    @Override public void onActivityResumed(Activity a) {}
    @Override public void onActivityPrePaused(Activity a) { if (a == activity) close(); }
    @Override public void onActivityPaused(Activity a) { if (a == activity) close(); }
    @Override public void onActivityStopped(Activity a) { if (a == activity) close(); }
    @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
    @Override public void onActivityDestroyed(Activity a) { if (a == activity) close(); }

    private static final class Selection {
        final BrowserDashPlan.Track video, audio;
        final String name, reviewedPath;
        final BrowserDownloadDestination.Location location;

        Selection(BrowserDashPlan.Track video, BrowserDashPlan.Track audio, String name,
                BrowserDownloadDestination.Location location, String reviewedPath) {
            this.video = video;
            this.audio = audio;
            this.name = name;
            this.location = location;
            this.reviewedPath = reviewedPath;
        }
    }

    private static final class ModeChanged extends IOException { private static final long serialVersionUID = 1L; }
    private static final class DestinationChanged extends IOException { private static final long serialVersionUID = 1L; }
    private static final class ReviewExpired extends IOException { private static final long serialVersionUID = 1L; }
}
