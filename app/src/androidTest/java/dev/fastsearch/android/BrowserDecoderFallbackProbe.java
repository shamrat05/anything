package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.net.Uri;
import android.os.Bundle;
import android.view.Surface;

import androidx.annotation.OptIn;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Plays only bundled HLS into an offscreen surface, including on the physical QA phone. */
@OptIn(markerClass = UnstableApi.class)
public final class BrowserDecoderFallbackProbe extends Instrumentation {
    private static final String PACKAGE = "com.callcraftstudio.anything.decodertest.fresh";
    private static final String MISSING = "anything.fixture.avc.unavailable";
    private static final String[] ASSETS = {"media.m3u8", "clip00.ts", "clip01.ts"};
    private boolean allowed;

    @Override public void onCreate(Bundle options) {
        super.onCreate(options);
        allowed = options != null && "synthetic-offscreen-hls".equals(options.getString("guard"));
        start();
    }

    @Override public void onStart() {
        Context app = getTargetContext();
        Bundle report = new Bundle();
        File directory = null;
        int result = Activity.RESULT_CANCELED;
        try {
            require(allowed && BuildConfig.DEBUG && PACKAGE.equals(app.getPackageName())
                    && (PACKAGE + ".test").equals(getContext().getPackageName())
                    && android.os.Process.myUid() == app.getApplicationInfo().uid, "isolated test package");
            directory = Files.createTempDirectory(app.getCacheDir().toPath(), "decoder-fixture-").toFile();
            for (String asset : ASSETS) {
                try (InputStream input = getContext().getAssets().open("browser-hls-fixture/" + asset)) {
                    Files.copy(input, new File(directory, asset).toPath());
                }
            }
            Uri playlist = Uri.fromFile(new File(directory, ASSETS[0]));
            play(app, playlist, false);
            String decoder = play(app, playlist, true);
            report.putString("stream", "PASS decoder initialization negative control and HLS fallback to " + decoder + "\n");
            result = Activity.RESULT_OK;
        } catch (Throwable failure) {
            java.io.StringWriter details = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(details));
            report.putString("stream", "FAIL decoder fallback\n" + details);
        } finally {
            if (directory != null) {
                for (String asset : ASSETS) new File(directory, asset).delete();
                directory.delete();
            }
        }
        finish(result, report);
    }

    private String play(Context app, Uri playlist, boolean fallback) throws Exception {
        DefaultRenderersFactory renderers = BrowserPlaybackActivity.hardwareRenderers(app, false);
        if (!fallback) renderers.setEnableDecoderFallback(false);
        renderers.setMediaCodecSelector((mime, secure, tunneling) -> {
            List<MediaCodecInfo> available = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling);
            if (!MimeTypes.VIDEO_H264.equals(mime) || secure || available.isEmpty()) return available;
            MediaCodecInfo first = available.get(0);
            List<MediaCodecInfo> candidates = new ArrayList<>(available.size() + 1);
            candidates.add(MediaCodecInfo.newInstance(MISSING, mime, first.codecMimeType, first.capabilities,
                    first.hardwareAccelerated, first.softwareOnly, first.vendor, false, false));
            candidates.addAll(available);
            return candidates;
        });
        AtomicReference<PlaybackException> error = new AtomicReference<>();
        AtomicReference<String> videoDecoder = new AtomicReference<>();
        AtomicReference<ExoPlayer> active = new AtomicReference<>();
        CountDownLatch outcome = new CountDownLatch(1);
        SurfaceTexture texture = new SurfaceTexture(false);
        try {
            Surface surface = new Surface(texture);
            try {
                runOnMainSync(() -> {
                    ExoPlayer player = new ExoPlayer.Builder(app, renderers).build();
                    active.set(player);
                    player.setVolume(0);
                    player.setVideoSurface(surface);
                    player.addListener(new Player.Listener() {
                        @Override public void onPlayerError(PlaybackException failure) {
                            error.set(failure);
                            outcome.countDown();
                        }
                    });
                    player.addAnalyticsListener(new AnalyticsListener() {
                        @Override public void onVideoDecoderInitialized(EventTime time, String name,
                                long initialized, long duration) { videoDecoder.set(name); }
                        @Override public void onRenderedFirstFrame(EventTime time, Object output, long renderTimeMs) {
                            outcome.countDown();
                        }
                    });
                    player.setMediaSource(new HlsMediaSource.Factory(new DefaultDataSource.Factory(app))
                            .createMediaSource(MediaItem.fromUri(playlist)));
                    player.prepare();
                    player.play();
                });
                require(outcome.await(20, TimeUnit.SECONDS), "decoder produced a frame or a specific error in time");
                if (fallback) {
                    if (error.get() != null) throw error.get();
                    require(videoDecoder.get() != null && !MISSING.equals(videoDecoder.get()),
                            "the next real decoder produced a video frame");
                } else {
                    PlaybackException problem = error.get();
                    require(problem != null && problem.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
                            && problem.getCause() instanceof DecoderInitializationException,
                            "fallback disabled exposes the expected decoder initialization failure");
                    DecoderInitializationException codec = (DecoderInitializationException) problem.getCause();
                    require(codec.codecInfo != null && MISSING.equals(codec.codecInfo.name),
                            "the unavailable first candidate caused the expected failure");
                }
                return videoDecoder.get();
            } finally {
                try { runOnMainSync(() -> { if (active.get() != null) active.get().release(); }); }
                finally { surface.release(); }
            }
        } finally { texture.release(); }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
