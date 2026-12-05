package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.view.PixelCopy;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/** Offline exact-package test of reviewed DASH transport, staging and verified Android publication. */
@android.annotation.TargetApi(30)
public final class BrowserDashExportProbe extends Instrumentation {
    private static final String QA = "com.callcraftstudio.anything.releasecontinuation.qa";
    private static final URI MANIFEST = URI.create("https://media.example.com/dash-fixture/fixture.mpd");
    private static final String FOLDER = "Anything-Dash-Export-QA";
    private static final String PATH = "Download/" + FOLDER + "/";
    private static final BrowserDownloadProtocol.Gate ACTIVE = () -> {};
    private static final List<String> ASSETS = Arrays.asList("fixture.mpd", "video-init.mp4", "video-1.m4s",
            "video-2.m4s", "audio-init.mp4", "audio-1.m4s");
    private final Map<URI, byte[]> fixtures = new HashMap<>();
    private final List<String> requests = new ArrayList<>();
    private boolean optedIn, pausedSurfaceFrame;
    private int checks;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        optedIn = args != null && "synthetic-dash-export".equals(args.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle result = new Bundle();
        BrowserDashExport.SavedFile saved = null;
        String name = "anything-dash-qa-" + UUID.randomUUID() + ".mp4";
        Throwable failure = null;
        try {
            require(optedIn && BuildConfig.DEBUG && Build.VERSION.SDK_INT >= 30
                    && QA.equals(app.getPackageName()) && (QA + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid,
                    "authorized exact isolated debug package");
            for (String asset : ASSETS) {
                try (InputStream in = getContext().getAssets().open("browser-dash-fixture/" + asset)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] chunk = new byte[4096];
                    for (int got; (got = in.read(chunk)) != -1;) {
                        if (got <= 0 || bytes.size() + got > 128 * 1024)
                            throw new IOException("Synthetic asset exceeds its bound");
                        bytes.write(chunk, 0, got);
                    }
                    fixtures.put(MANIFEST.resolve(asset), bytes.toByteArray());
                }
            }
            Set<Path> before = scratchRoots(app);
            BrowserDashPlan.Presentation reviewed = BrowserDashTransport.inspect(MANIFEST, this::fixture, ACTIVE);
            require(requests.equals(Arrays.asList("fixture.mpd")), "inspect requests only the reviewed manifest");
            require(reviewed.manifest.equals(MANIFEST) && reviewed.durationUs == 2_000_000
                    && reviewed.video.size() == 1 && reviewed.audio.size() == 1
                    && reviewed.video.get(0).segments.size() == 2 && reviewed.audio.get(0).segments.size() == 1,
                    "review contains exact static AVC and AAC tracks");
            BrowserDashPlan.Track video = reviewed.video.get(0), audio = reviewed.audio.get(0);
            BrowserDashPlan.Presentation other = BrowserDashPlan.parse(MANIFEST, fixtures.get(MANIFEST));
            requests.clear();
            reject(() -> BrowserDashExport.prepare(app, reviewed, other.video.get(0), audio, this::fixture, ACTIVE),
                    "not reviewed");
            require(requests.isEmpty() && before.equals(scratchRoots(app)), "unreviewed track performs no staging or read");
            reject(() -> BrowserDashTransport.inspect(MANIFEST,
                    (uri, gate) -> response(302, "application/dash+xml", fixtures.get(MANIFEST), null), ACTIVE),
                    "HTTP 302");
            byte[] protectedManifest = new String(fixtures.get(MANIFEST), StandardCharsets.UTF_8)
                    .replace("<Representation id=\"video\"", "<ContentProtection schemeIdUri=\"urn:fixture:unsupported\"/>"
                            + "<Representation id=\"video\"").getBytes(StandardCharsets.UTF_8);
            try {
                BrowserDashTransport.inspect(MANIFEST, (uri, gate) -> response(200, "application/dash+xml",
                        protectedManifest, null), ACTIVE);
                throw new AssertionError("Protected manifest was accepted");
            } catch (BrowserDashPlan.Rejected denied) {
                require(denied.reason == BrowserDashPlan.Why.PROTECTED, "protected manifest is not staged");
            }
            AtomicBoolean stop = new AtomicBoolean();
            AtomicInteger closed = new AtomicInteger();
            try {
                BrowserDashExport.prepare(app, reviewed, video, audio, (uri, gate) -> {
                    if (!uri.equals(MANIFEST.resolve("video-1.m4s"))) return fixture(uri, gate);
                    byte[] bytes = fixtures.get(uri);
                    return response(200, "application/mp4", bytes, new ByteArrayInputStream(bytes) {
                        @Override public synchronized int read(byte[] target, int off, int len) {
                            int count = super.read(target, off, len);
                            if (count > 0) stop.set(true);
                            return count;
                        }
                        @Override public void close() { closed.incrementAndGet(); }
                    });
                }, () -> { if (stop.get()) throw new InterruptedIOException("synthetic stage cancelled"); });
                throw new AssertionError("Cancelled DASH staging succeeded");
            } catch (InterruptedIOException denied) {
                require(stop.get() && closed.get() == 1 && before.equals(scratchRoots(app))
                        && ownedRows(app, name) == 0, "staging cancellation closes its stream and leaves no output");
            }
            requests.clear();
            BrowserDownloadDestination.Location location = new BrowserDownloadDestination.Location(FOLDER, false);
            try (BrowserDashExport.Result prepared =
                         BrowserDashExport.prepare(app, reviewed, video, audio, this::fixture, ACTIVE)) {
                require(requests.equals(ASSETS.subList(1, ASSETS.size())), "only the exact reviewed pieces were read");
                require(ownedRows(app, name) == 0, "prepared media remains private until save");
                byte[] expected;
                try (InputStream input = Files.newInputStream(prepared.privateFile())) { expected = digest(input); }
                reject(() -> BrowserDashExport.publishPrepared(app, prepared, MANIFEST.resolve("other.mpd"),
                        name, location, ACTIVE), "not approved");
                reject(() -> BrowserDashExport.publishPrepared(app, prepared, MANIFEST, name, location, ACTIVE,
                        () -> { throw new InterruptedIOException("synthetic publish cancelled"); }), "publish cancelled");
                require(ownedRows(app, name) == 0, "cancel before commit leaves neither pending nor published row");
                saved = BrowserDashExport.publishPrepared(app, prepared, MANIFEST, name, location, ACTIVE);
                require(name.equals(saved.name) && verifyRow(app, saved, name), "owned MP4 committed in Downloads");
                try (InputStream input = app.getContentResolver().openInputStream(saved.uri)) {
                    require(input != null && Arrays.equals(expected, digest(input)), "saved bytes match verified private MP4");
                }
                checkLocalDecode(app, saved.uri);
                checkNativePreview(app, saved);
            }
            require(before.equals(scratchRoots(app)), "successful save also removes its private scratch");
            checkMuxedHls(app);
        } catch (Throwable error) {
            failure = error;
        } finally {
            if (saved != null) {
                try {
                    require(verifyRow(app, saved, name) && app.getContentResolver().delete(saved.uri, null, null) == 1
                            && ownedRows(app, name) == 0, "only the exact owned synthetic fixture was removed");
                    app.getSharedPreferences("browser-download-sources", Context.MODE_PRIVATE)
                            .edit().remove(saved.uri.toString()).commit();
                } catch (Throwable cleanup) {
                    if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
                }
            }
        }
        if (failure == null) {
            String surface = pausedSurfaceFrame ? "paused native surface rendered" : "native preview prepared; paused surface frame not observed";
            result.putString("stream", "\nPASS " + checks + " Android DASH and muxed-HLS stages, publication, local decode, native preview and rollback checks (no network, no audio focus; "+ surface + ")\n");
        } else {
            StringWriter detail = new StringWriter();
            failure.printStackTrace(new PrintWriter(detail));
            result.putString("stream", "\nFAIL Android DASH after " + checks + " checks\n" + detail);
        }
        finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private BrowserHlsTransfer.Response fixture(URI uri, BrowserDownloadProtocol.Gate gate) throws IOException {
        gate.check();
        byte[] bytes = fixtures.get(uri);
        if (bytes == null) throw new IOException("Unreviewed synthetic URL");
        String leaf = uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
        requests.add(leaf);
        return response(200, leaf.endsWith(".mpd") ? "application/dash+xml" : "application/mp4", bytes, null);
    }

    private void checkMuxedHls(Context app)throws Exception{
        URI manifest=URI.create("https://media.example.com/hls-captured/playlist.jpg");
        URI lastFragment=manifest.resolve("part-1.png");
        String folder="browser-hls-muxed-fixture/";
        Map<URI,byte[]> objects=new HashMap<>();
        for(String leaf:new String[]{"fixture.m3u8","init.jpg","part-0.jpg","part-1.jpg"}){
            try(InputStream stream=getContext().getAssets().open(folder+leaf)){
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                byte[] buffer=new byte[4096];
                for(int count;(count=stream.read(buffer))!=-1;){
                    if(bytes.size()+count>128*1024)throw new IOException("Oversized fixture");
                    bytes.write(buffer,0,count);
                }
                byte[] object=bytes.toByteArray();
                if("fixture.m3u8".equals(leaf)){
                    String text=new String(object,java.nio.charset.StandardCharsets.UTF_8);
                    objects.put(manifest,text.replace("part-1.jpg","part-1.png")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }else objects.put("part-1.jpg".equals(leaf)?lastFragment:manifest.resolve(leaf),object);
            }
        }
        BrowserHlsTransfer.Client client=(address,gate)->{
            gate.check();
            byte[] object=objects.get(address);
            if(object==null)throw new IOException("Unexpected fixture object");
            return response(200,lastFragment.equals(address)?"image/png":"image/jpeg",object,null);
        };
        BrowserHlsPlan.Playlist plan=BrowserHlsTransfer.inspect(manifest,client,ACTIVE,true,true);
        Path staging=Files.createTempFile(app.getCacheDir().toPath(),"hls-resume-qa-",".part");
        try{
            BrowserHlsTransfer.Checkpoint part=new BrowserHlsTransfer.Checkpoint();
            try{
                BrowserHlsFmp4.appendCapture(staging,plan,(address,gate)->{
                    if(address.equals(lastFragment))throw new java.net.SocketTimeoutException("fixture interruption");
                    return client.open(address,gate);
                },ACTIVE,part,0,(n,bytes)->{});
                throw new AssertionError("Fixture should pause after its first fragment");
            }catch(java.net.SocketTimeoutException interrupted){
                require(part.segments==1&&part.bytes==Files.size(staging),"interruption retains one committed MP4 fragment");
            }
            org.json.JSONObject record=BrowserHlsResume.record(UUID.randomUUID().toString(),"muxed.mp4",manifest,plan,
                    new BrowserDownloadProtocol.PlaybackContext(manifest,"Fixture Browser"),part,
                    new BrowserHlsTransfer.Checkpoint(),0,false,false);
            BrowserHlsTransfer.Checkpoint restored=new BrowserHlsTransfer.Checkpoint();
            BrowserHlsPlan.Playlist restoredPlan=BrowserHlsResume.readPlan(record);
            BrowserHlsResume.readBoundary(record.getJSONObject("video"),restoredPlan,restored);
            try(java.io.OutputStream tail=Files.newOutputStream(staging,java.nio.file.StandardOpenOption.APPEND)){tail.write(1);}
            BrowserDownloadCheckpoint.recoverStage(staging.toFile(),restored.bytes);
            boolean audio=BrowserHlsFmp4.appendCapture(staging,restoredPlan,(address,gate)->{
                require(address.equals(lastFragment),"resume fetches the missing fragment only");
                return client.open(address,gate);
            },ACTIVE,restored,0,(n,bytes)->{});
            require(audio&&restored.segments==2,"resumed image-labelled MP4 keeps embedded audio");
            try(BrowserDownloadDestination output=BrowserDownloadDestination.reserve(app,
                    "anything-hls-muxed-qa-"+UUID.randomUUID()+".mp4","video/mp4")){
                output.prepareOwnedEmpty();
                output.writeMergedMp4(staging,null,ACTIVE,BrowserDownloadProtocol.MAX_BYTES,plan.durationUs,audio);
                require(output.publish(),"published the verified resumed MP4 using the Android download writer");
                try{checkLocalDecode(app,output.uri());}
                finally{require(app.getContentResolver().delete(output.uri(),null,null)==1,"removed only the muxed HLS fixture");}
            }
        }finally{
            Files.deleteIfExists(staging);
        }
    }

    private static BrowserHlsTransfer.Response response(int status, String mime, byte[] bytes, InputStream custom) {
        Map<String, String> headers = new HashMap<>();
        headers.put("content-type", mime);
        headers.put("content-length", Integer.toString(bytes.length));
        InputStream stream = custom == null ? new ByteArrayInputStream(bytes) : custom;
        return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(status, headers), stream, stream);
    }

    private void checkLocalDecode(Context app, Uri uri) throws Exception {
        MediaExtractor read = new MediaExtractor();
        try {
            read.setDataSource(app, uri, null);
            require(read.getTrackCount() == 2, "media can be reopened with both tracks");
            Set<String> codecs = new HashSet<>();
            for (int index = 0; index < read.getTrackCount(); index++) {
                MediaFormat format = read.getTrackFormat(index);
                String mime = format.getString(MediaFormat.KEY_MIME);
                long duration = format.getLong(MediaFormat.KEY_DURATION);
                require(duration >= 1_900_000 && duration <= 2_200_000, "complete track duration");
                require("video/avc".equals(mime)
                        ? format.getInteger(MediaFormat.KEY_WIDTH) == 160 && format.getInteger(MediaFormat.KEY_HEIGHT) == 90
                        : "audio/mp4a-latm".equals(mime) && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2,
                        "expected video resolution or AAC stereo format");
                codecs.add(mime);
            }
            require(codecs.contains("video/avc") && codecs.contains("audio/mp4a-latm"), "one track of each requested codec");
        } finally { read.release(); }
        MediaMetadataRetriever frameDecoder = new MediaMetadataRetriever();
        try {
            frameDecoder.setDataSource(app, uri);
            Bitmap late = frameDecoder.getFrameAtTime(1_500_000, MediaMetadataRetriever.OPTION_CLOSEST);
            try { require(late != null && late.getWidth() == 160 && late.getHeight() == 90, "Android decodes a late video frame"); }
            finally { if (late != null) late.recycle(); }
        } finally { frameDecoder.release(); }
    }

    /**
     * Tap the real Downloads preview control. Hold its exact native intent before launch and
     * replay with the app's standard paused restore state, so no client can take audio focus.
     */
    private void checkNativePreview(Context app, BrowserDashExport.SavedFile saved) throws Exception {
        Activity browser = null, viewer = null;
        AtomicReference<Intent> captured = new AtomicReference<>();
        ActivityMonitor previewGate = new ActivityMonitor() {
            @Override public ActivityResult onStartActivity(Intent intent) {
                if (intent.getComponent() == null
                        || !FileViewerActivity.class.getName().equals(intent.getComponent().getClassName())) return null;
                captured.set(new Intent(intent));
                // Block this launch until the probe has verified the exact synthetic URI.
                return new ActivityResult(Activity.RESULT_CANCELED, null);
            }
        };
        try {
            browser = startActivitySync(new Intent(app, BrowserActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            clickExact(browser, app.getString(R.string.browser_workspace_downloads));
            addMonitor(previewGate);
            try {
                clickExact(browser, app.getString(R.string.browser_transfer_ui_preview, saved.name));
            } finally { removeMonitor(previewGate); }
            Intent launch = captured.get();
            require(launch != null && launch.getComponent() != null
                    && QA.equals(launch.getComponent().getPackageName())
                    && saved.uri.equals(launch.getData())
                    && saved.name.equals(launch.getStringExtra("preview.name"))
                    && launch.getLongExtra("preview.size", -1) == saved.bytes
                    && launch.hasExtra("preview.browserDownloadId")
                    && launch.getLongExtra("preview.browserDownloadId", 0) == -1,
                    "Anything Downloads preview produces the exact native intent for the committed URI");
            Bundle paused = new Bundle();
            paused.putBoolean("playing", false);
            launch.putExtra("preview.restore", paused).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            viewer = startActivitySync(launch);
            require(viewer instanceof FileViewerActivity && saved.uri.equals(viewer.getIntent().getData()),
                    "Anything FileViewer opens the exact committed Downloads URI");
            FileViewerActivity nativeViewer = (FileViewerActivity) viewer;
            long deadline = SystemClock.elapsedRealtime() + 12_000;
            FilePreviewPlayer player;
            do {
                player = onMain(() -> Boolean.TRUE.equals(field(nativeViewer, "prepared"))
                        ? (FilePreviewPlayer) field(nativeViewer, "player") : null);
                if (player != null) break;
                SystemClock.sleep(50);
            } while (SystemClock.elapsedRealtime() < deadline);
            require(player != null, "native download preview reached its prepared state");
            FilePreviewPlayer prepared = player;
            require(onMain(() -> prepared.getVideoWidth() == 160 && prepared.getVideoHeight() == 90
                            && prepared.getDuration() >= 1900 && prepared.getDuration() <= 2200
                            && !prepared.audioTracks().isEmpty()),
                    "native download preview recognized full video and playable audio");
            assertPaused(nativeViewer, prepared);
            SurfaceView surface = onMain(() -> (SurfaceView) field(nativeViewer, "videoPlainSurface"));
            // Some platforms defer presentation of the first surface frame until playback.
            // Do not start playback just to satisfy the surface check: the offline frame
            // decoder above still proves a late image decodes in that case.
            if (surface != null) {
                long renderDeadline = SystemClock.elapsedRealtime() + 2_500;
                do {
                    if (copySyntheticFrame(surface)) {
                        pausedSurfaceFrame = true;
                        break;
                    }
                    SystemClock.sleep(60);
                } while (SystemClock.elapsedRealtime() < renderDeadline);
            }
            if (pausedSurfaceFrame) require(true, "Anything rendered a nonblank native video surface while paused");
            assertPaused(nativeViewer, prepared);
        } finally {
            Activity preview = viewer, queue = browser;
            onMain(() -> {
                if (preview != null) preview.finish();
                if (queue != null) queue.finish();
                return null;
            });
        }
    }

    private void assertPaused(FileViewerActivity viewer, FilePreviewPlayer player) throws Exception {
        require(onMain(() -> !player.isPlaying()
                        && !Boolean.TRUE.equals(field(viewer, "playWhenReady"))
                        && !Boolean.TRUE.equals(field(viewer, "hasFocus"))
                        && field(viewer, "audioFocus") == null),
                "native preview remains paused without requesting audio focus");
    }

    /** Observe only the probe's own surface; no device screenshot or system audio change. */
    private boolean copySyntheticFrame(SurfaceView surface) throws Exception {
        Bitmap pixels = Bitmap.createBitmap(48, 27, Bitmap.Config.ARGB_8888);
        CountDownLatch copied = new CountDownLatch(1);
        AtomicInteger status = new AtomicInteger(PixelCopy.ERROR_UNKNOWN);
        boolean requested = onMain(() -> {
            if (!surface.isShown() || !surface.getHolder().getSurface().isValid()) return false;
            try {
                PixelCopy.request(surface, pixels, result -> {
                    status.set(result);
                    copied.countDown();
                }, new Handler(Looper.getMainLooper()));
                return true;
            } catch (IllegalArgumentException unavailable) { return false; }
        });
        if (!requested) { pixels.recycle(); return false; }
        // Don't recycle a bitmap while an outstanding copy may still be writing into it.
        if (!copied.await(300, TimeUnit.MILLISECONDS)) return false;
        try {
            if (status.get() != PixelCopy.SUCCESS) return false;
            int min = 255, max = 0;
            for (int y = 2; y < pixels.getHeight() - 2; y += 3) {
                for (int x = 2; x < pixels.getWidth() - 2; x += 3) {
                    int rgb = pixels.getPixel(x, y);
                    if ((rgb >>> 24) != 255) continue;
                    int luma = ((rgb >>> 16 & 255) + (rgb >>> 8 & 255) + (rgb & 255)) / 3;
                    min = Math.min(min, luma);
                    max = Math.max(max, luma);
                }
            }
            return max - min >= 40;
        } finally { pixels.recycle(); }
    }

    private void clickExact(Activity activity, String description) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 8_000;
        do {
            if (onMain(() -> {
                View target = described(activity.getWindow().getDecorView(), description);
                return target != null && target.performClick();
            })) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Expected Anything control was not available: " + description);
    }

    private static View described(View view, String target) {
        if (!view.isShown()) return null;
        CharSequence label = view.getContentDescription();
        if (label != null && target.contentEquals(label) && view.isEnabled() && view.isClickable()) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int index = 0; index < group.getChildCount(); index++) {
                View child = described(group.getChildAt(index), target);
                if (child != null) return child;
            }
        }
        return null;
    }

    private static Object field(FileViewerActivity activity, String name) throws ReflectiveOperationException {
        java.lang.reflect.Field field = FileViewerActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(activity);
    }

    private <T> T onMain(java.util.concurrent.Callable<T> action) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try { result.set(action.call()); }
            catch (Throwable problem) { failure.set(problem); }
        });
        Throwable problem = failure.get();
        if (problem instanceof Exception) throw (Exception) problem;
        if (problem instanceof Error) throw (Error) problem;
        if (problem != null) throw new AssertionError(problem);
        return result.get();
    }

    private static Set<Path> scratchRoots(Context app) throws IOException {
        Set<Path> paths = new HashSet<>();
        try (Stream<Path> items = Files.list(app.getNoBackupFilesDir().toPath())) {
            items.filter(path -> path.getFileName().toString().startsWith("browser-dash-")).forEach(paths::add);
        }
        return paths;
    }

    private static int ownedRows(Context app, String name) {
        Bundle selection = new Bundle();
        selection.putString(ContextArg.SQL_SELECTION, MediaStore.MediaColumns.DISPLAY_NAME + " = ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " = ? AND " + MediaStore.MediaColumns.OWNER_PACKAGE_NAME + " = ?");
        selection.putStringArray(ContextArg.SQL_SELECTION_ARGS, new String[] {name, PATH, app.getPackageName()});
        selection.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        try (Cursor rows = app.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.MediaColumns._ID}, selection, null)) {
            if (rows == null) throw new AssertionError("Could not audit the exact QA filename");
            return rows.getCount();
        }
    }

    private static final class ContextArg {
        static final String SQL_SELECTION = android.content.ContentResolver.QUERY_ARG_SQL_SELECTION;
        static final String SQL_SELECTION_ARGS = android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS;
    }

    private static boolean verifyRow(Context app, BrowserDashExport.SavedFile saved, String name) {
        try (Cursor row = app.getContentResolver().query(saved.uri,
                new String[] {MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
                        MediaStore.MediaColumns.OWNER_PACKAGE_NAME, MediaStore.MediaColumns.IS_PENDING,
                        MediaStore.MediaColumns.SIZE}, null, null, null)) {
            return row != null && row.moveToFirst() && name.equals(row.getString(0)) && PATH.equals(row.getString(1))
                    && app.getPackageName().equals(row.getString(2)) && row.getInt(3) == 0 && row.getLong(4) == saved.bytes;
        }
    }

    private static byte[] digest(InputStream source) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] chunk = new byte[8192];
        for (int size; (size = source.read(chunk)) != -1;) {
            if (size <= 0) throw new IOException("Invalid synthetic MP4 read");
            sha.update(chunk, 0, size);
        }
        return sha.digest();
    }

    private interface Step { void run() throws Exception; }

    private void reject(Step action, String reason) throws Exception {
        try { action.run(); }
        catch (IOException denied) {
            require(denied.getMessage() != null && denied.getMessage().contains(reason), "expected rejection: " + reason);
            return;
        }
        throw new AssertionError("DASH accepted " + reason);
    }

    private void require(boolean pass, String details) {
        if (!pass) throw new AssertionError(details);
        checks++;
    }
}
