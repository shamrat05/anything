package dev.fastsearch.android;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;

import androidx.media3.common.C;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;

import java.io.File;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** How much memory and storage a video may use on this device, and where each video was left. */
final class StreamTuning {
    private static final long MB = 1L << 20;

    /** Televisions and small phones often have 1 to 2 GB, of which an app gets very little. */
    static boolean modest(Context context) {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        return manager.isLowRamDevice() || memory.totalMem < 2200 * MB || manager.getMemoryClass() <= 128;
    }

    static ExoPlayer player(Context context, DefaultRenderersFactory renderers) {
        boolean modest = modest(context);
        int heap = context.getSystemService(ActivityManager.class).getMemoryClass();
        DefaultLoadControl buffer = new DefaultLoadControl.Builder()
                // Starts after one second, then reads ahead; what was just shown stays, so ten seconds back is instant.
                .setBufferDurationsMs(modest ? 12_000 : 25_000, modest ? 30_000 : 60_000, 1_000, modest ? 2_500 : 2_000)
                .setTargetBufferBytes((int) (Math.max(16, Math.min(modest ? 28 : 96, heap / 4)) * MB))
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(modest ? 12_000 : 30_000, true)
                .build();
        DefaultTrackSelector tracks = new DefaultTrackSelector(context);
        DefaultTrackSelector.Parameters.Builder choice = tracks.buildUponParameters().setViewportSizeToPhysicalDisplaySize(true).setExceedRendererCapabilitiesIfNecessary(true);
        if (modest) choice.setMaxVideoSize(1920, 1080);
        tracks.setParameters(choice.build());
        ExoPlayer player = new ExoPlayer.Builder(context, renderers).setLoadControl(buffer).setTrackSelector(tracks).build();
        // An exact frame can need seconds of decoding first. Half a second off is not seen, and a weak chip answers at once.
        player.setSeekParameters(modest ? new SeekParameters(1_500_000, 1_500_000) : new SeekParameters(400_000, 400_000));
        return player;
    }

    // ---- Storage

    private static SimpleCache cache;
    private static StandaloneDatabaseProvider index;
    private static int users;

    private static File folder(Context context) { return new File(context.getCacheDir(), "stream"); }

    /** A small part of the free space and never more than 256 MB; nothing at all when storage is nearly full. */
    static long allowance(Context context) {
        long free = context.getCacheDir().getUsableSpace();
        if (free < 400 * MB) return 0;
        return Math.max(32 * MB, Math.min(free / 20, (modest(context) ? 96 : 256) * MB));
    }
    static synchronized DataSource.Factory open(Context context, DataSource.Factory network) {
        users++;
        long most = allowance(context);
        if (cache == null && most > 0) {
            File folder = folder(context);
            // Left over when Android ended the app during a video.
            AnkiPackage.delete(folder);
            try {
                index = new StandaloneDatabaseProvider(context.getApplicationContext());
                SimpleCache.delete(folder, index);
                cache = new SimpleCache(folder, new LeastRecentlyUsedCacheEvictor(most), index);
            } catch (RuntimeException unavailable) { cache = null; }
        }
        return cache == null ? network : new CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(network)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR | CacheDataSource.FLAG_IGNORE_CACHE_FOR_UNSET_LENGTH_REQUESTS);
    }
    /** The last video that closes takes everything it kept on the storage with it. */
    static synchronized void close(Context context) {
        users = Math.max(0, users - 1);
        if (users > 0) return;
        new Thread(StreamLinks::close, "stream-links").start();
        SimpleCache old = cache;
        StandaloneDatabaseProvider names = index;
        cache = null; index = null;
        Context app = context.getApplicationContext();
        if (old != null) new Thread(() -> {
            synchronized (StreamTuning.class) {
                if (cache != null) return;
                try { old.release(); SimpleCache.delete(folder(app), names); } catch (RuntimeException gone) { /* Android clears the cache folder itself. */ }
                if (names != null) names.close();
            }
        }, "stream-cleanup").start();
    }

    // ---- Where a video was left

    private static final int REMEMBERED = 200;
    private static SharedPreferences places(Context context) { return context.getSharedPreferences("watched", Context.MODE_PRIVATE); }
    private static String key(URI address) {
        // Everything after "?" is usually a ticket that changes on every visit.
        String name = address.getHost() + address.getRawPath();
        return Long.toString(name.hashCode() & 0xffffffffL, 36) + "-" + Long.toString(new StringBuilder(name).reverse().toString().hashCode() & 0xffffffffL, 36);
    }
    static long resume(Context context, URI address) {
        String[] saved = places(context).getString(key(address), "").split(",");
        try { return saved.length == 3 ? Long.parseLong(saved[0]) : 0; } catch (NumberFormatException damaged) { return 0; }
    }
    static void remember(Context context, URI address, long position, long duration) {
        SharedPreferences places = places(context);
        SharedPreferences.Editor edit = places.edit();
        // The beginning and the credits are not worth returning to; a live stream has no place.
        if (duration == C.TIME_UNSET || duration < 60_000 || position < 10_000 || position > duration - Math.max(15_000, duration / 25)) edit.remove(key(address));
        else edit.putString(key(address), position + "," + duration + "," + System.currentTimeMillis());
        Map<String, ?> all = places.getAll();
        if (all.size() > REMEMBERED) {
            List<String> old = new ArrayList<>(all.keySet());
            old.sort((a, b) -> Long.compare(time(all.get(a)), time(all.get(b))));
            for (int i = 0; i < old.size() - REMEMBERED; i++) edit.remove(old.get(i));
        }
        edit.apply();
    }
    static long time(Object saved) {
        String text = String.valueOf(saved);
        try { return Long.parseLong(text.substring(text.lastIndexOf(',') + 1)); } catch (NumberFormatException damaged) { return 0; }
    }
    /** @param span how far back in milliseconds, 0 for everything */
    static void forget(Context context, long span) {
        SharedPreferences.Editor edit = places(context).edit();
        long since = System.currentTimeMillis() - span;
        for (Map.Entry<String, ?> one : places(context).getAll().entrySet()) if (span == 0 || time(one.getValue()) >= since) edit.remove(one.getKey());
        edit.apply();
    }
    private StreamTuning() {}
}
