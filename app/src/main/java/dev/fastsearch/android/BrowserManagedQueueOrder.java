package dev.fastsearch.android;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** FIFO order metadata only. Restored jobs are always held for individual or bulk review. */
final class BrowserManagedQueueOrder {
    private static final int VERSION = 1;
    private static final int MAX_BYTES = 4096;
    private final AtomicFile file;

    BrowserManagedQueueOrder(Context context) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), "browser-managed-queue-order-v1.json"));
    }

    /**
     * Merge verified checkpoint identities with the last recorded FIFO order. An
     * interrupted admission can leave a valid record without an order entry; append
     * those deterministically and require review before any recovered work can run.
     */
    synchronized List<String> restoreOrder(List<String> verifiedIds) throws IOException {
        List<String> valid = validate(verifiedIds);
        Set<String> remaining = new LinkedHashSet<>(valid);
        List<String> result = new ArrayList<>();
        for (String id : read()) if (remaining.remove(id)) result.add(id);
        List<String> unknownOrder = new ArrayList<>(remaining);
        Collections.sort(unknownOrder);
        result.addAll(unknownOrder);
        return Collections.unmodifiableList(result);
    }

    synchronized void writeOrder(List<String> ids) throws IOException {
        List<String> valid = validate(ids);
        byte[] bytes;
        try {
            bytes = new JSONObject().put("version", VERSION).put("ids", new JSONArray(valid))
                    .toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException invalid) {
            throw new IOException("Could not encode the managed download order.", invalid);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("Managed download order is too large.");
        FileOutputStream output = file.startWrite();
        try {
            output.write(bytes);
            output.getFD().sync();
            file.finishWrite(output);
        } catch (IOException | RuntimeException failed) {
            file.failWrite(output);
            throw failed;
        }
        if (!valid.equals(read())) throw new IOException("Could not verify the saved download order.");
    }

    private List<String> read() throws IOException {
        try (InputStream stream = file.openRead()) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[512];
            for (int count; (count = stream.read(buffer)) != -1;) {
                if (count == 0 || count > MAX_BYTES - data.size())
                    throw new IOException("Managed download order is too large.");
                data.write(buffer, 0, count);
            }
            JSONObject value = new JSONObject(new String(data.toByteArray(), StandardCharsets.UTF_8));
            if (value.getInt("version") != VERSION) throw new IOException("Unknown download order format.");
            JSONArray ids = value.getJSONArray("ids");
            if (ids.length() > BrowserDownloadQueuePolicy.MAX_LIVE_JOBS)
                throw new IOException("Managed download order is too large.");
            List<String> result = new ArrayList<>();
            for (int i = 0; i < ids.length(); i++) {
                Object element = ids.get(i);
                if (!(element instanceof String)) throw new IOException("Malformed managed download ID.");
                result.add((String) element);
            }
            return validate(result);
        } catch (FileNotFoundException unavailable) {
            if (java.nio.file.Files.notExists(file.getBaseFile().toPath())) return Collections.emptyList();
            throw unavailable;
        } catch (JSONException invalid) {
            throw new IOException("Could not read the managed download order.", invalid);
        }
    }

    private static List<String> validate(List<String> ids) throws IOException {
        if (ids == null || ids.size() > BrowserDownloadQueuePolicy.MAX_LIVE_JOBS)
            throw new IOException("Invalid managed download order.");
        Set<String> distinct = new HashSet<>();
        List<String> safe = new ArrayList<>();
        for (String id : ids) {
            if (!BrowserDownloadCheckpoint.validId(id) || !distinct.add(id))
                throw new IOException("Invalid or repeated managed download ID.");
            safe.add(id);
        }
        return safe;
    }
}
