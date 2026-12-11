package dev.fastsearch.android;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Edition, not the installer package reported by Android, selects the update channel. */
final class UpdateRoute {
    static final String PRODUCTION_ID = "com.callcraftstudio.anything";
    static final String GITHUB_PROJECT = "https://github.com/shamrat05/anything";
    static final String GITHUB_RELEASES = GITHUB_PROJECT + "/releases";
    static final String GITHUB_RELEASE = GITHUB_RELEASES + "/latest";
    static final String GITHUB_API = "https://api.github.com/repos/shamrat05/anything/releases/latest";
    static final String PLAY_LISTING = "https://play.google.com/store/apps/details?id=" + PRODUCTION_ID;
    static final String PLAY_PACKAGE = "com.android.vending";
    private static final Pattern TAG = Pattern.compile("v?(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})\\.(0|[1-9][0-9]{0,9})(?:-build\\.([1-9][0-9]{0,9}))?");

    enum Edition {
        STANDARD("Standard · GitHub", "anything.apk"),
        SMS("SMS edition · GitHub", "anything-with-sms.apk"),
        PLAY("Google Play edition", null),
        PREVIEW("Preview build", null),
        UNKNOWN("Unrecognized edition", null);

        final String label;
        final String asset;

        Edition(String label, String asset) {
            this.label = label;
            this.asset = asset;
        }
    }

    enum Result { CURRENT, NEWER, NO_MATCHING_APK, CHECK_RELEASE_NOTES }

    static final class Release {
        final String tag, version;
        final int build;
        private final int major, minor, patch;

        private Release(String tag, int major, int minor, int patch, int build) {
            this.tag = tag;
            this.major = major;
            this.minor = minor;
            this.patch = patch;
            this.build = build;
            version = major + "." + minor + "." + patch;
        }

        static Release parse(String tag) {
            if (tag == null || tag.length() > 64) return null;
            Matcher parts = TAG.matcher(tag);
            if (!parts.matches()) return null;
            try {
                return new Release(tag, Integer.parseInt(parts.group(1)), Integer.parseInt(parts.group(2)),
                        Integer.parseInt(parts.group(3)), parts.group(4) == null ? 0 : Integer.parseInt(parts.group(4)));
            } catch (NumberFormatException malformed) {
                return null;
            }
        }

        String page() { return GITHUB_RELEASES + "/tag/" + tag; }

        String download(Edition edition) {
            return edition.asset == null ? null : GITHUB_RELEASES + "/download/" + tag + "/" + edition.asset;
        }

        String display() { return build == 0 ? version : version + " · build " + build; }

        Result compare(String installedVersion, int installedBuild, boolean matchingApk) {
            Release installed = parse(installedVersion);
            if (installed == null || installedBuild <= 0) return Result.CHECK_RELEASE_NOTES;
            int order = Integer.compare(major, installed.major);
            if (order == 0) order = Integer.compare(minor, installed.minor);
            if (order == 0) order = Integer.compare(patch, installed.patch);
            if (order < 0 || order == 0 && (build == 0 || build <= installedBuild)) return Result.CURRENT;
            if (build <= installedBuild) return Result.CHECK_RELEASE_NOTES;
            return matchingApk ? Result.NEWER : Result.NO_MATCHING_APK;
        }
    }

    private UpdateRoute() {}

    static Edition installed(String applicationId, String flavor, boolean debug) {
        if (debug || !PRODUCTION_ID.equals(applicationId)) return Edition.PREVIEW;
        if ("github".equals(flavor)) return Edition.STANDARD;
        if ("full".equals(flavor)) return Edition.SMS;
        if ("play".equals(flavor)) return Edition.PLAY;
        return Edition.UNKNOWN;
    }
}
