package dev.fastsearch.android;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.net.Uri;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Runs an explicitly reviewed, public, clear DASH selection into private MP4 scratch. */
@androidx.annotation.RequiresApi(29)
final class BrowserDashExport {
    private static final long MAX_INPUT_BYTES = 4_999_999_999L;
    private static final long DURATION_TOLERANCE_US = 500_000;

    private BrowserDashExport() {}

    static Result prepare(Context app, BrowserDashPlan.Presentation approved, BrowserDashPlan.Track video,
            BrowserDashPlan.Track audio, BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate)
            throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("DASH export requires Android 10 or newer.");
        if (approved == null || !approved.video.contains(video) || (audio == null
                ? !approved.audio.isEmpty() : !approved.audio.contains(audio)))
            throw new IOException("The DASH video and audio selection was not reviewed.");
        gate.check();
        Path root = Files.createTempDirectory(app.getNoBackupFilesDir().toPath(), "browser-dash-");
        Result result = new Result(root, approved.manifest);
        try {
            long[] remaining = {MAX_INPUT_BYTES};
            try (BrowserDashTrackStage.Track videoTrack = stage(root, approved, video,
                    BrowserDashFragment.Kind.VIDEO, client, gate, remaining);
                    BrowserDashTrackStage.Track audioTrack = audio == null ? null : stage(root, approved, audio,
                            BrowserDashFragment.Kind.AUDIO, client, gate, remaining)) {
                result.output = Files.createTempFile(root, "verified-", ".mp4");
                try (RandomAccessFile output = new RandomAccessFile(result.output.toFile(), "rw")) {
                    BrowserHlsMuxer.combine(videoTrack.file.toPath(), audioTrack == null ? null : audioTrack.file.toPath(),
                            output.getFD(), approved.durationUs, gate);
                    output.getFD().sync();
                }
                gate.check();
                verify(result.output, audio != null, approved.durationUs);
                return result;
            }
        } catch (IOException | RuntimeException | Error failure) {
            try { result.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Save only after a separate user approval of the filename and destination. */
    static SavedFile publishPrepared(Context app, Result prepared, URI approvedManifest,
            String approvedFilename, BrowserDownloadDestination.Location approvedLocation,
            BrowserDownloadProtocol.Gate gate) throws Exception {
        return publishPrepared(app, prepared, approvedManifest, approvedFilename, approvedLocation, gate, gate);
    }

    /** The caller can linearize cancellation against the start of the final publish. */
    static SavedFile publishPrepared(Context app, Result prepared, URI approvedManifest,
            String approvedFilename, BrowserDownloadDestination.Location approvedLocation,
            BrowserDownloadProtocol.Gate gate, BrowserDownloadProtocol.Gate beginCommit) throws Exception {
        if (Build.VERSION.SDK_INT < 29 || prepared == null || approvedLocation == null
                || !BrowserRules.validDownloadName(approvedFilename)
                || !approvedFilename.toLowerCase(java.util.Locale.ROOT).endsWith(".mp4")
                || !prepared.manifest.equals(approvedManifest))
            throw new IOException("DASH save was not approved for this selection.");
        gate.check();
        Path file = prepared.privateFile();
        long length = Files.size(file);
        if (length <= 0 || length > MAX_INPUT_BYTES) throw new IOException("Invalid DASH export size.");
        String folder = approvedLocation.path(app, approvedFilename);
        try (BrowserDownloadDestination destination = BrowserDownloadDestination.reserve(
                app, approvedFilename, "video/mp4", folder)) {
            destination.prepareOwnedEmpty();
            destination.verifyCopy(file.toFile(), length, gate, MAX_INPUT_BYTES);
            gate.check();
            beginCommit.check();
            if (!destination.publish()) throw new IOException("Android did not confirm the saved DASH file.");
            destination.storeSource(app, approvedManifest);
            return new SavedFile(destination.uri(), destination.displayName(), length);
        }
    }

    static final class SavedFile {
        final Uri uri;
        final String name;
        final long bytes;

        SavedFile(Uri uri, String name, long bytes) {
            this.uri = uri;
            this.name = name;
            this.bytes = bytes;
        }
    }

    private static BrowserDashTrackStage.Track stage(Path root, BrowserDashPlan.Presentation approved,
            BrowserDashPlan.Track track, BrowserDashFragment.Kind kind, BrowserHlsTransfer.Client client,
            BrowserDownloadProtocol.Gate gate, long[] remaining) throws IOException {
        List<Path> snapshots = new ArrayList<>();
        BrowserDashTrackStage.Track assembled = null;
        Throwable primary = null;
        try {
            Path initialization = download(root, approved, track, -1, client, gate, remaining, snapshots);
            List<File> pieces = new ArrayList<>();
            for (int index = 0; index < track.segments.size(); index++)
                pieces.add(download(root, approved, track, index, client, gate, remaining, snapshots).toFile());
            assembled = BrowserDashTrackStage.assemble(root.toFile(), initialization.toFile(), pieces,
                    kind, approved.durationUs, track.segments.size(), gate::check);
            return assembled;
        } catch (IOException | RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            IOException cleanup = null;
            for (Path path : snapshots) {
                try { Files.deleteIfExists(path); }
                catch (IOException failure) {
                    if (cleanup == null) cleanup = failure;
                    else cleanup.addSuppressed(failure);
                }
            }
            if (cleanup != null) {
                if (primary != null) primary.addSuppressed(cleanup);
                else {
                    if (assembled != null) {
                        try { assembled.close(); }
                        catch (IOException failure) { cleanup.addSuppressed(failure); }
                    }
                    throw cleanup;
                }
            }
        }
    }

    private static Path download(Path root, BrowserDashPlan.Presentation approved, BrowserDashPlan.Track track,
            int index, BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate, long[] remaining,
            List<Path> snapshots) throws IOException {
        gate.check();
        Path target = Files.createTempFile(root, "piece-", ".fmp4");
        snapshots.add(target);
        try (OutputStream file = Files.newOutputStream(target)) {
            OutputStream bounded = new OutputStream() {
                @Override public void write(int value) throws IOException {
                    if (remaining[0] == 0) throw new IOException("DASH selection exceeds the download limit.");
                    file.write(value);
                    remaining[0]--;
                }
                @Override public void write(byte[] data, int offset, int count) throws IOException {
                    if (count > remaining[0]) throw new IOException("DASH selection exceeds the download limit.");
                    file.write(data, offset, count);
                    remaining[0] -= count;
                }
            };
            BrowserDashTransport.copyPiece(approved, track, index, client, gate, bounded);
        }
        return target;
    }

    private static void verify(Path mp4, boolean expectAudio, long expectedDurationUs) throws IOException {
        long size = Files.size(mp4);
        if (size <= 0 || size > MAX_INPUT_BYTES) throw new IOException("Invalid DASH export size.");
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(mp4.toString());
            if (extractor.getTrackCount() != (expectAudio ? 2 : 1))
                throw new IOException("DASH export has unexpected tracks.");
            int videos = 0, audios = 0;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if ("video/avc".equals(mime)) videos++;
                else if ("audio/mp4a-latm".equals(mime)) audios++;
                else throw new IOException("DASH export codec changed unexpectedly.");
                if (!format.containsKey(MediaFormat.KEY_DURATION)) throw new IOException("DASH export duration is unknown.");
                long duration = format.getLong(MediaFormat.KEY_DURATION);
                if (duration <= 0 || Math.abs(duration - expectedDurationUs) > DURATION_TOLERANCE_US)
                    throw new IOException("DASH export duration does not match the reviewed presentation.");
            }
            if (videos != 1 || audios != (expectAudio ? 1 : 0))
                throw new IOException("DASH export has unexpected audio or video.");
        } catch (RuntimeException failure) {
            throw new IOException("Could not verify the exported DASH media.", failure);
        } finally {
            extractor.release();
        }
    }

    static final class Result implements Closeable {
        private final Path root;
        private final URI manifest;
        private Path output;

        Result(Path root, URI manifest) { this.root = root; this.manifest = manifest; }

        Path privateFile() {
            if (output == null) throw new IllegalStateException("DASH scratch file is closed.");
            return output;
        }

        @Override public void close() throws IOException {
            if (output != null) {
                Files.deleteIfExists(output);
                output = null;
            }
            Files.deleteIfExists(root);
        }
    }
}
