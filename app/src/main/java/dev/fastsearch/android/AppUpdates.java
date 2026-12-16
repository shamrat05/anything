package dev.fastsearch.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/** Reads release metadata only when the update sheet opens; opening another app needs a tap. */
final class AppUpdates {
    static final String RELEASE_PAGE = "GitHub releases";
    static final String GET_APK = "Get this APK";
    private static final Executor WORKER = Executors.newFixedThreadPool(2, task -> {
        Thread thread = new Thread(task, "Anything release check");
        thread.setDaemon(true);
        return thread;
    });

    private AppUpdates() {}

    static UpdateRoute.Edition installed(Activity activity) {
        return UpdateRoute.installed(activity.getPackageName(), BuildConfig.FLAVOR, BuildConfig.DEBUG);
    }

    static AppSheet dialog(Activity activity) {
        return dialog(activity, installed(activity), activity::startActivity);
    }

    static AppSheet dialog(Activity activity, UpdateRoute.Edition edition, Launcher launch) {
        return dialog(activity, edition, launch, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                GitHubReleaseLookup::fetch, WORKER);
    }

    static AppSheet dialog(Activity activity, UpdateRoute.Edition edition, Launcher launch, String versionName,
            int versionCode, ReleaseLookup lookup, Executor worker) {
        AppSheet sheet = new AppSheet(activity, activity.getString(R.string.app_updates_app_updates));
        TextView version = sheet.text(activity.getString(R.string.app_updates_installed_version_build, versionName, versionCode), 16, sheet.theme.ink);
        version.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        sheet.content.addView(version, new LinearLayout.LayoutParams(-1,-2));
        int editionLabel;
        switch(edition){
            case STANDARD: editionLabel=R.string.update_edition_standard;break;
            case SMS: editionLabel=R.string.update_edition_sms;break;
            case PLAY: editionLabel=R.string.update_edition_play;break;
            case PREVIEW: editionLabel=R.string.update_edition_preview;break;
            default: editionLabel=R.string.update_edition_unknown;break;
        }
        append(sheet, activity.getString(editionLabel));
        TextView releaseStatus = append(sheet, "");
        releaseStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView launchStatus = append(sheet, "");
        launchStatus.setVisibility(View.GONE);
        launchStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        if (edition == UpdateRoute.Edition.PLAY) {
            releaseStatus.setText(R.string.app_updates_check_play);
            action(sheet, activity.getString(R.string.update_release_page), false, () -> releasePage(launch, launchStatus, UpdateRoute.GITHUB_RELEASES));
            action(sheet, activity.getString(R.string.app_updates_open_google_play), true, () -> renderStatus(launchStatus, openPlay(launch),
                    activity.getString(R.string.app_updates_ui_couldn_t_open_google_play_open_the_store)));
        } else if (edition.asset == null) {
            releaseStatus.setText(edition == UpdateRoute.Edition.PREVIEW
                    ? R.string.app_updates_preview_only : R.string.app_updates_same_source);
            action(sheet, activity.getString(R.string.update_release_page), true, () -> releasePage(launch, launchStatus, UpdateRoute.GITHUB_RELEASES));
        } else {
            releaseStatus.setText(R.string.app_updates_checking_github);
            String[] currentPage = {UpdateRoute.GITHUB_RELEASES};
            String[] matchingDownload = {null};
            action(sheet, activity.getString(R.string.update_release_page), false, () -> releasePage(launch, launchStatus, currentPage[0]));
            Button download = action(sheet, activity.getString(R.string.update_get_apk), true, () -> {
                if (matchingDownload[0] != null) renderStatus(launchStatus, openWeb(launch, matchingDownload[0]),
                        activity.getString(R.string.app_updates_ui_couldn_t_open_the_same_edition_download_try));
            });
            download.setVisibility(View.GONE);
            sheet.content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                private FutureTask<Void> pending;
                @Override public void onViewAttachedToWindow(View attached) {
                    pending = new FutureTask<>(() -> {
                        GitHubReleaseLookup.Latest latest;
                        try {
                            latest = lookup.latest(edition);
                        } catch (Exception unavailable) {
                            latest = null;
                        }
                        GitHubReleaseLookup.Latest result = latest;
                        if (!Thread.currentThread().isInterrupted()) activity.runOnUiThread(() -> {
                            if (!attached.isAttachedToWindow() || activity.isDestroyed()) return;
                            if (result == null) {
                                releaseStatus.setText(R.string.app_updates_github_failed);
                                return;
                            }
                            UpdateRoute.Release release = result.release;
                            if (release == null) {
                                currentPage[0] = UpdateRoute.GITHUB_RELEASES;
                                releaseStatus.setText(R.string.app_updates_unpublished);
                                return;
                            }
                            currentPage[0] = release.page();
                            String latestVersion = release.display();
                            switch (release.compare(versionName, versionCode, result.matchingApk)) {
                                case NEWER:
                                    releaseStatus.setText(activity.getString(R.string.app_updates_ready, latestVersion));
                                    matchingDownload[0] = release.download(edition);
                                    download.setVisibility(View.VISIBLE);
                                    break;
                                case NO_MATCHING_APK:
                                    releaseStatus.setText(activity.getString(R.string.app_updates_no_edition_apk, latestVersion));
                                    break;
                                case CHECK_RELEASE_NOTES:
                                    releaseStatus.setText(activity.getString(R.string.app_updates_verify_manually, latestVersion));
                                    break;
                                case CURRENT:
                                    releaseStatus.setText(activity.getString(R.string.app_updates_current, latestVersion));
                                    break;
                            }
                        });
                        return null;
                    });
                    worker.execute(pending);
                }
                @Override public void onViewDetachedFromWindow(View attached) {
                    if (pending != null) pending.cancel(true);
                }
            });
        }
        return sheet;
    }

    private static void releasePage(Launcher launch, TextView status, String url) {
        status.setTextIsSelectable(true);
        renderStatus(status, openWeb(launch, url), status.getContext().getString(R.string.update_link_failed,url));
    }

    static boolean openPlay(Launcher launch) {
        Intent store = view(UpdateRoute.PLAY_LISTING).setPackage(UpdateRoute.PLAY_PACKAGE);
        return tryStart(launch,store) || openWeb(launch,UpdateRoute.PLAY_LISTING);
    }

    private static boolean openWeb(Launcher launch, String url) {
        return tryStart(launch,view(url));
    }

    private static Intent view(String url) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE);
    }

    private static boolean tryStart(Launcher launch, Intent intent) {
        try {
            launch.start(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    private static TextView append(AppSheet sheet,String value) {
        TextView line = sheet.text(value,14,sheet.theme.muted);
        line.setPadding(0,sheet.dp(8),0,0);
        sheet.content.addView(line,new LinearLayout.LayoutParams(-1,-2));
        return line;
    }

    private static Button action(AppSheet sheet, String label, boolean primary, Runnable click) {
        Button button = sheet.action(label,primary,false,null);
        // Keep the sheet visible under the browser/store, or so a launch error can be read.
        button.setOnClickListener(v -> click.run());
        return button;
    }

    private static void renderStatus(TextView status, boolean launched, String message) {
        status.setText(launched ? "" : message);
        status.setVisibility(launched ? View.GONE : View.VISIBLE);
    }

    interface Launcher {
        void start(Intent intent);
    }

    interface ReleaseLookup {
        GitHubReleaseLookup.Latest latest(UpdateRoute.Edition edition) throws Exception;
    }
}
