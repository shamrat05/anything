package dev.fastsearch.android;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Removes private working files abandoned when Android killed an earlier app process.
 * Normal completion deletes them in finally blocks, which never run after a kill. Index
 * snapshots alone can be tens of megabytes each and otherwise accumulate in the cache.
 */
final class StaleWorkFiles {
    private static final Pattern FILES = Pattern.compile("index-snapshot-\\d+\\.bin|root-index-\\d+\\.active(?:\\.pid)?");
    private static final Pattern OPERATIONS = Pattern.compile("file-operation-[0-9a-f-]{36}");
    /** Copies that are made again when needed. Drafts, scans, unfinished edits and downloads look after themselves. */
    private static final Pattern COPIES = Pattern.compile("(?:archive-(?:icon|entry|stage)|anki|mix-source|pcm|video-mix|wav-edit|preview-audio|pdf-ocr|picture-copy)-.+|sync\\d+\\.part|stream");
    /** The system installer may still read a package after the app itself was restarted. */
    private static final long KEPT = 6 * 60 * 60 * 1000L;

    private StaleWorkFiles() { }

    static void cleanupAfterRestart(Context context) {
        long started = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime());
        Thread thread = new Thread(() -> {
            try {
                clean(context.getCacheDir().toPath(), started);
                copies(context.getCacheDir(), Math.min(started, System.currentTimeMillis() - KEPT));
            }
            catch (IOException | RuntimeException unavailable) { /* The next process start retries. */ }
        }, "stale-work-cleanup");
        thread.setDaemon(true);
        thread.start();
    }

    /** Files modified at or after {@code started} may belong to this process and are always kept. */
    static void clean(Path cache, long started) throws IOException {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(cache)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                boolean operation = OPERATIONS.matcher(name).matches();
                if (!operation && !FILES.matcher(name).matches()) continue;
                try {
                    if (Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis() >= started) continue;
                    if (operation && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
                        // Operation folders are flat. Removing the marker also stops an orphaned helper.
                        try (DirectoryStream<Path> children = Files.newDirectoryStream(entry)) {
                            for (Path child : children) Files.deleteIfExists(child);
                        }
                    }
                    Files.deleteIfExists(entry);
                } catch (IOException retained) { /* Keep going; the next process start retries. */ }
            }
        }
    }

    /** Working copies whose newest part is older than {@code before}. */
    static void copies(File cache, long before) {
        File[] all = cache.listFiles(), packages = new File(cache, ApkInstallAction.CACHE_FOLDER).listFiles();
        if (all != null) for (File file : all) if (COPIES.matcher(file.getName()).matches() && newest(file) < before) AnkiPackage.delete(file);
        if (packages != null) for (File file : packages) if (newest(file) < before) AnkiPackage.delete(file);
    }

    private static long newest(File file) {
        long time = file.lastModified();
        File[] inside = file.listFiles();
        if (inside != null) for (File child : inside) time = Math.max(time, newest(child));
        return time;
    }
}
