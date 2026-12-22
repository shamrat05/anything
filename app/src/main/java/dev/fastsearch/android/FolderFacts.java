package dev.fastsearch.android;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;

import java.io.File;
import java.text.NumberFormat;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Fills in how many items each visible folder holds, without delaying the list. */
final class FolderFacts {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Integer> counts = new LruCache<>(600);
    // Newest first: rows on screen matter more than those already scrolled past.
    private final LinkedBlockingDeque<Runnable> waiting = new LinkedBlockingDeque<Runnable>(64) {
        @Override public boolean offer(Runnable task) {
            while (!offerFirst(task)) pollLast();
            return true;
        }
    };
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, waiting,
            task -> new Thread(task, "folder-facts"));

    FolderFacts(Context context) { this.context = context; worker.allowCoreThreadTimeOut(true); }

    void bind(TextView view, FileEntry folder) {
        String path = folder.path(), key = path + ":" + folder.modified;
        view.setTag(R.id.thumbnail_watch, key);
        Integer known = counts.get(key);
        view.setText(known == null ? context.getString(R.string.storage_folder) : label(known));
        if (known != null || worker.isShutdown()) return;
        worker.execute(() -> {
            if (!key.equals(view.getTag(R.id.thumbnail_watch))) return;
            // Root folders are listed under their public path; private ones simply keep the plain label.
            String readable = path.startsWith("/data/media/") ? "/storage/emulated/" + path.substring(12) : path;
            String[] names = new File(readable).list();
            int count = names == null ? -1 : names.length;
            counts.put(key, count);
            main.post(() -> { if (key.equals(view.getTag(R.id.thumbnail_watch))) view.setText(label(count)); });
        });
    }

    static void clear(TextView view) { view.setTag(R.id.thumbnail_watch, null); }

    private String label(int count) {
        return count < 0 ? context.getString(R.string.storage_folder) : count == 0 ? context.getString(R.string.folder_facts_empty)
                : context.getResources().getQuantityString(R.plurals.home_count_map_items, count, NumberFormat.getIntegerInstance().format(count));
    }

    void close() { worker.shutdownNow(); }
}
