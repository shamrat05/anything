package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** The pictures a feed names for its stories, kept for a few days so a page that was read once opens complete. */
final class NewsPictures {
    private static final int LIMIT = 4 * 1024 * 1024, KEPT = 80;
    private static final LruCache<String, Bitmap> READY = new LruCache<String, Bitmap>(12 * 1024) {
        @Override protected int sizeOf(String key, Bitmap picture) { return picture.getAllocationByteCount() / 1024; }
    };
    private final File folder;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(3);

    NewsPictures(Context context) { folder = new File(context.getCacheDir(), "news-pictures"); }
    void close() { worker.shutdownNow(); main.removeCallbacksAndMessages(null); }

    /** Fades the picture in; {@code missing} runs when there is none to show. */
    void show(ImageView view, String address, int width, Runnable missing) {
        String key = address + "@" + width;
        view.setTag(key);
        Bitmap ready = READY.get(key);
        if (ready != null) { view.setImageBitmap(ready); return; }
        try {
            worker.execute(() -> {
                Bitmap picture = null;
                try { picture = read(address, width); } catch (IOException | RuntimeException | OutOfMemoryError unavailable) { /* The row does without. */ }
                Bitmap found = picture;
                if (found != null) READY.put(key, found);
                main.post(() -> {
                    if (!key.equals(view.getTag())) return;
                    if (found == null) { missing.run(); return; }
                    view.setImageBitmap(found);
                    view.setAlpha(0f);
                    view.animate().alpha(1).setDuration(220).start();
                });
            });
        } catch (RejectedExecutionException closed) { /* The page is gone. */ }
    }

    private Bitmap read(String address, int width) throws IOException {
        File file = new File(folder, Integer.toHexString(address.hashCode()) + "-" + address.length());
        if (!file.exists()) {
            byte[] data = NewsReader.download(address, "image/*", LIMIT);
            Files.createDirectories(folder.toPath());
            File part = File.createTempFile("part", null, folder);
            try {
                Files.write(part.toPath(), data);
                Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            } finally { part.delete(); }
            trim();
        }
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), size);
        if (size.outWidth < 32 || size.outHeight < 32) return null;
        size.inSampleSize = 1;
        while (size.outWidth / (size.inSampleSize * 2) >= width) size.inSampleSize *= 2;
        size.inJustDecodeBounds = false;
        return BitmapFactory.decodeFile(file.getPath(), size);
    }
    private synchronized void trim() {
        File[] files = folder.listFiles((parent, name) -> !name.startsWith("part"));
        if (files == null || files.length <= KEPT) return;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (int i = 0; i < files.length - KEPT; i++) files[i].delete();
    }
}
