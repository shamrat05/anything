package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Uses only bundled synthetic media, through the real Android downloader and publication path. */
public final class BrowserHlsFmp4Probe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.hlsspike.fresh";
    private static final URI MASTER = URI.create("https://media.example.com/hls-fixture/master.m3u8");
    private static final BrowserDownloadProtocol.Gate ACTIVE = () -> {};
    private boolean approved, captured;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        captured = args != null && "synthetic-clear-fmp4-capture".equals(args.getString("guard"));
        approved = captured || args != null && "synthetic-clear-fmp4-av".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        AtomicReference<Uri> owned = new AtomicReference<>();
        String stem = "Anything-HLS-fixture-" + UUID.randomUUID().toString().replace("-", "");
        BrowserHlsJob job = null;
        Throwable failure = null;
        try {
            check(approved && BuildConfig.DEBUG && android.os.Build.VERSION.SDK_INT >= 30
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "exact QA fixture scope");
            Map<URI, byte[]> fixture = new HashMap<>();
            put(fixture, "master.m3u8", "#EXTM3U\n#EXT-X-VERSION:7\n"
                    + "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Stereo\",DEFAULT=YES,URI=\"audio.m3u8\"\n"
                    + "#EXT-X-STREAM-INF:BANDWIDTH=140000,CODECS=\"avc1.64001f,mp4a.40.2\",AUDIO=\"a\"\nvideo.m3u8\n");
            put(fixture, "video.m3u8", media("video-init.mp4", "#EXTINF:1.0,\nvideo-1.m4s\n#EXTINF:1.0,\nvideo-2.m4s\n"));
            put(fixture, "audio.m3u8", media("audio-init.mp4", "#EXTINF:2.0,\naudio-1.m4s\n"));
            Set<URI> expectedMedia = new HashSet<>();
            for (String name : new String[]{"video-init.mp4", "video-1.m4s", "video-2.m4s", "audio-init.mp4", "audio-1.m4s"}) {
                try (InputStream input = getContext().getAssets().open("browser-dash-fixture/" + name)) {
                    byte[] bytes = input.readNBytes(128 * 1024 + 1);
                    check(bytes.length > 0 && bytes.length <= 128 * 1024, "bounded synthetic asset");
                    URI uri = MASTER.resolve(name);
                    fixture.put(uri, bytes);
                    expectedMedia.add(uri);
                }
            }
            Set<URI> seen = java.util.Collections.synchronizedSet(new HashSet<>());
            BrowserHlsTransfer.Client client = (uri, gate) -> {
                gate.check();
                byte[] bytes = fixture.get(uri);
                if (bytes == null || !seen.add(uri)) throw new IOException("Unexpected or repeated fixture request");
                String type = uri.getPath().endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "application/mp4";
                ByteArrayInputStream body = new ByteArrayInputStream(bytes);
                return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(200,
                        Map.of("content-type", type, "content-length", Integer.toString(bytes.length))), body, body);
            };
            BrowserDownloadProtocol.PlaybackContext context = captured
                    ? new BrowserDownloadProtocol.PlaybackContext(MASTER.resolve("watch"), "AnythingSynthetic/1") : null;
            BrowserHlsPlan.Playlist master = BrowserHlsTransfer.inspect(MASTER, client, ACTIVE, captured, captured);
            check(master.isMaster() && master.variants.size() == 1, "review one master variant");
            BrowserHlsPlan.Playlist plan = BrowserHlsTransfer.inspectVariant(master, master.variants.get(0), client, ACTIVE, captured);
            check(plan.captured == captured, "exact fixture capture mode");
            check(plan.fragmented() && plan.audio != null && plan.durationUs == 2_000_000L,
                    "review includes both fragmented tracks with exact duration");
            check(seen.equals(Set.of(MASTER, MASTER.resolve("video.m3u8"), MASTER.resolve("audio.m3u8"))),
                    "review reads only its three playlists");
            seen.clear();
            BrowserMediaTrace trace = new BrowserMediaTrace();
            job = BrowserHlsJob.syntheticFixture(app, plan, stem + ".ts", client, owned::set, context).withDiagnostics(trace);
            job.start();
            long stop = SystemClock.elapsedRealtime() + 28_000;
            while (!job.finished() && SystemClock.elapsedRealtime() < stop) SystemClock.sleep(75);
            check(job.state() == BrowserHlsJob.State.COMPLETE, "Android job completed: " + job.message());
            check(seen.equals(expectedMedia), "only exact reviewed media was read");
            Uri file = owned.get();
            check(row(app, file, stem + ".mp4", true), "exact MP4 is public and no longer pending");
            inspectPlayback(app, file);
            String report = trace.report();
            check(report.contains("TRANSFER STARTED") && report.contains("VERIFY STARTED")
                    && report.contains("SAVE SAVED"), "trace separates transfer, verification, and publication");
            check(!report.contains("example.com") && !report.contains("m4s") && !report.contains(stem),
                    "trace contains no address, media object or generated filename");
            BrowserFinishedDownloadReceipt completed = job.completedFile();
            check(completed != null, "download produced a verified completion receipt");
            android.content.Intent open = BrowserDownloadService.savedResultIntent(app, stem, completed);
            BrowserFinishedDownloadReceipt routed = BrowserDownloadService.routedSavedFile(open);
            check(file.equals(BrowserDownloadDestination.verifiedSavedUri(app, routed)),
                    "completed notification opens the exact existing MP4 without an active job");
            check(app.getContentResolver().delete(file, null, null) == 1, "removed only this fixture's output");
            owned.set(null);
            check(BrowserDownloadDestination.verifiedSavedUri(app, routed) == null,
                    "a stale completed notification cannot open a missing file");
        } catch (Throwable problem) {
            failure = problem;
        } finally {
            if (job != null && !job.finished()) {
                job.cancel();
                long limit = SystemClock.elapsedRealtime() + 2500;
                while (!job.finished() && SystemClock.elapsedRealtime() < limit) SystemClock.sleep(50);
            }
            try {
                Uri output = owned.get();
                if (row(app, output, stem + ".mp4", false))
                    check(app.getContentResolver().delete(output, null, null) == 1, "removed only this fixture's output");
            } catch (Throwable cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            }
            result.putInt("checks", checks);
            result.putString("stream", failure == null ? "PASS synthetic fMP4 video and audio\n" :
                    android.util.Log.getStackTraceString(failure));
            finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    private static String media(String init, String segments) {
        return "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                + "#EXT-X-MAP:URI=\"" + init + "\"\n" + segments + "#EXT-X-ENDLIST\n";
    }

    private static void put(Map<URI, byte[]> fixture, String file, String data) {
        fixture.put(MASTER.resolve(file), data.getBytes(StandardCharsets.US_ASCII));
    }

    private static boolean row(Context app, Uri uri, String name, boolean published) {
        if (uri == null || !"media".equals(uri.getAuthority())
                || uri.getPath() == null || !uri.getPath().matches("/external(?:_primary)?/downloads/[0-9]+")) return false;
        try (Cursor c = app.getContentResolver().query(uri, new String[]{
                MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
                MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE}, null, null, null)) {
            return c != null && c.moveToFirst() && name.equals(c.getString(0))
                    && app.getPackageName().equals(c.getString(1)) && (!published ||
                    (c.getInt(2) == 0 && "video/mp4".equals(c.getString(3)) && c.getLong(4) > 1024));
        }
    }

    private void inspectPlayback(Context app, Uri file) throws Exception {
        MediaExtractor e = new MediaExtractor();
        try {
            e.setDataSource(app, file, null);
            int video = -1, audio = -1;
            for (int i = 0; i < e.getTrackCount(); i++) {
                String mime = e.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if ("video/avc".equals(mime)) video = i;
                if ("audio/mp4a-latm".equals(mime)) audio = i;
            }
            check(e.getTrackCount() == 2 && video >= 0 && audio >= 0, "saved MP4 has AVC and AAC tracks");
            e.selectTrack(audio);
            e.seekTo(1_200_000, MediaExtractor.SEEK_TO_NEXT_SYNC);
            check(e.getSampleTime() >= 1_000_000 && e.readSampleData(ByteBuffer.allocate(32_768), 0) > 0,
                    "AAC data reaches the second half");
        } finally { e.release(); }
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(app, file);
            android.graphics.Bitmap frame = r.getFrameAtTime(1_500_000, MediaMetadataRetriever.OPTION_CLOSEST);
            try { check(frame != null && frame.getWidth() > 0, "Android decodes a late video frame"); }
            finally { if (frame != null) frame.recycle(); }
        } finally { r.release(); }
    }

    private void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
        checks++;
    }
}
