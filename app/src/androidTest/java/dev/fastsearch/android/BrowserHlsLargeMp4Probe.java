package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.UUID;

/** Runs only with the separately provisioned, packet-aligned large transport fixture. */
public final class BrowserHlsLargeMp4Probe extends Instrumentation {
    private static final String PACKAGE = "com.callcraftstudio.anything.browserprivate.fresh";
    private static final String CONTINUATION_QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final String PATH = "Download/Anything-HlsBoundary-QA/";
    private static final long LAST_ALIGNED_BELOW = 4_999_999_872L;
    private static final long FOUR_GIB = 1L << 32;
    private static final long FIXTURE_DURATION_US = 4_274_100_000L;
    private boolean allowed;
    private String expectedHash;
    private int checks;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        allowed = options != null && "synthetic-near-5gb-mp4".equals(options.getString("guard"));
        expectedHash = options == null ? null : options.getString("fixture_sha256");
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle report = new Bundle();
        Uri published = null;
        int status = Activity.RESULT_CANCELED;
        try {
            String appId = app.getPackageName();
            require(allowed && BuildConfig.DEBUG && (PACKAGE.equals(appId) || CONTINUATION_QA.equals(appId))
                    && (appId + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "isolated large fixture package");
            File directory = app.getExternalFilesDir(null);
            require(directory != null && directory.getUsableSpace() > BrowserHlsMuxer.MP4_AUTO_LIMIT,
                    "isolated device has space for the MP4");
            File source = new File(directory, "anything-near-5gb-hls.ts");
            require(source.isFile() && source.getCanonicalFile().equals(source)
                    && source.length() == LAST_ALIGNED_BELOW, "the exact packet-aligned source is available");
            if (CONTINUATION_QA.equals(appId) || expectedHash != null) {
                require(expectedHash != null && expectedHash.matches("[a-f0-9]{64}"), "approved fixture SHA-256 was supplied");
                require(expectedHash.equals(sha256(source)), "approved packet-aligned fixture SHA-256 matches");
            }
            require(BrowserHlsMuxer.canAutoRemux(source.length())
                    && !BrowserHlsMuxer.canAutoRemux(BrowserHlsMuxer.MP4_AUTO_LIMIT)
                    && !BrowserHlsMuxer.canAutoRemux(source.length() + BrowserHlsEnvelope.PACKET_BYTES),
                    "automatic MP4 accepts the last valid size below the limit and rejects the boundary and above");

            verifyShorterMediaRejected(app);
            String name = "anything-hls-boundary-" + UUID.randomUUID() + ".mp4";
            try (BrowserDownloadDestination pending = BrowserDownloadDestination.reserve(app, name, "video/mp4", PATH)) {
                pending.prepareOwnedEmpty();
                pending.writeMergedMp4(source.toPath(), null, () -> {}, BrowserDownloadProtocol.MAX_BYTES,
                        FIXTURE_DURATION_US);
                require(pending.publish(), "Android committed the MP4 in Downloads");
                published = pending.uri();
                long bytes = verifyDownloadRow(app, published, name);
                long videoDuration;
                long audioDuration;
                try (ParcelFileDescriptor read = app.getContentResolver().openFileDescriptor(published, "r")) {
                    require(read != null && read.getStatSize() == bytes, "the complete file reopened from Downloads");
                    videoDuration = verifyLateSample(read, true);
                    audioDuration = verifyLateSample(read, false);
                }
                report.putString("stream", "PASS " + checks + " Android near-5 GB MP4 checks, "
                        + source.length() + " MPEG-TS bytes to " + bytes + " MP4 bytes, "
                        + videoDuration + " µs video and " + audioDuration + " µs stereo audio\n");
                status = Activity.RESULT_OK;
            }
        } catch (Throwable failure) {
            java.io.StringWriter details = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(details));
            report.putString("stream", "FAIL near-5 GB MP4 after " + checks + " checks\n" + details);
        } finally {
            if (published != null && app.getContentResolver().delete(published, null, null) != 1) {
                report.putString("cleanup", "Could not remove the isolated published fixture");
                status = Activity.RESULT_CANCELED;
            }
        }
        finish(status, report);
    }

    private String sha256(File source) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        byte[] bytes = new byte[256 * 1024];
        try (InputStream input = Files.newInputStream(source.toPath())) {
            for (int read; (read = input.read(bytes)) != -1;) {
                if (read == 0) throw new IOException("Fixture read made no progress");
                digest.update(bytes, 0, read);
            }
        }
        StringBuilder encoded = new StringBuilder(64);
        for (byte value : digest.digest()) {
            encoded.append(Character.forDigit((value >>> 4) & 15, 16));
            encoded.append(Character.forDigit(value & 15, 16));
        }
        return encoded.toString();
    }

    private void verifyShorterMediaRejected(Context app) throws Exception {
        File input = File.createTempFile("anything-short-mp4-source", ".ts", app.getCacheDir());
        try {
            try (InputStream sample = getContext().getAssets().open("browser-hls-fixture/clip00.ts");
                 java.io.OutputStream output = Files.newOutputStream(input.toPath())) {
                byte[] buffer = new byte[8192];
                for (int size; (size = sample.read(buffer)) != -1;) output.write(buffer, 0, size);
            }
            String name = "anything-hls-short-" + UUID.randomUUID() + ".mp4";
            try (BrowserDownloadDestination pending = BrowserDownloadDestination.reserve(app, name, "video/mp4", PATH)) {
                pending.prepareOwnedEmpty();
                try {
                    pending.writeMergedMp4(input.toPath(), null, () -> {}, BrowserDownloadProtocol.MAX_BYTES,
                            FIXTURE_DURATION_US);
                    throw new AssertionError("A shortened MP4 passed staged verification");
                } catch (IOException expected) {
                    require("The merged file ended before the approved playlist.".equals(expected.getMessage()),
                            "a readable file that ends early is rejected before publication");
                }
            }
        } finally {
            Files.deleteIfExists(input.toPath());
        }
    }

    private long verifyDownloadRow(Context app, Uri uri, String name) {
        String[] columns = {MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE};
        try (Cursor result = app.getContentResolver().query(uri, columns, null, null, null)) {
            require(result != null && result.moveToFirst() && app.getPackageName().equals(result.getString(0))
                    && name.equals(result.getString(1)) && PATH.equals(result.getString(2)) && result.getInt(3) == 0,
                    "MediaStore reports this owned MP4 as published at the requested location");
            long bytes = result.getLong(4);
            require(bytes > FOUR_GIB && bytes < BrowserDownloadProtocol.MAX_BYTES,
                    "the published file exceeds 32-bit offsets and fits the 5 GB policy");
            return bytes;
        }
    }

    private long verifyLateSample(ParcelFileDescriptor file, boolean video) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getFileDescriptor());
            String mime = video ? "video/avc" : "audio/mp4a-latm";
            for (int track = 0; track < extractor.getTrackCount(); track++) {
                MediaFormat format = extractor.getTrackFormat(track);
                if (!mime.equals(format.getString(MediaFormat.KEY_MIME))) continue;
                require(video ? format.getInteger(MediaFormat.KEY_WIDTH) == 1920
                                : format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2,
                        "published " + mime + " track retains its format");
                long duration = format.getLong(MediaFormat.KEY_DURATION);
                require(Math.abs(FIXTURE_DURATION_US - duration) < 30_000_000L,
                        "the " + mime + " track duration matches the complete long fixture");
                extractor.selectTrack(track);
                extractor.seekTo(duration - 5_000_000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                long sample = extractor.getSampleTime();
                long size = extractor.getSampleSize();
                require(sample > duration - 15_000_000L && size > 0 && size <= 16 * 1024 * 1024
                                && extractor.readSampleData(ByteBuffer.allocateDirect((int) size), 0) == size,
                        "a sample from the final seconds of " + mime + " is readable");
                return duration;
            }
            throw new AssertionError("Published file is missing " + mime);
        } finally {
            extractor.release();
        }
    }

    private void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
