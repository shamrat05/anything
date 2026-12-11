package dev.fastsearch.android;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Opt-in Android bridge for the managed queue. The service must finish migration
 * before restoring or starting any queue workers; never run v1 and v2 together.
 */
final class BrowserManagedDownloadRecords {
    private static final Object HANDOFF = new Object();
    private static final String TAG = "BrowserDownload";

    private final Context app;
    private final BrowserDownloadRecordStore records;
    private String migratedId;
    private volatile boolean ready;

    BrowserManagedDownloadRecords(Context context, int capacity) {
        app = context.getApplicationContext();
        records = new BrowserDownloadRecordStore(app.getNoBackupFilesDir().toPath(), capacity,
                payload -> idOf(decode(payload)));
    }

    /**
     * Startup-only handoff; returns the migrated ID, or null when v1 is absent.
     * Any mismatch or I/O failure blocks opt-in. The v1 metadata is retired only
     * after confirming an identical durable v2 record, and no part is moved.
     */
    String migrateLegacy() throws IOException {
        synchronized (HANDOFF) {
            if (ready) return migratedId;
            BrowserDownloadCheckpoint legacy = new BrowserDownloadCheckpoint(app);
            byte[] source = legacy.readLegacyEncoded();
            if (source == null) {
                legacy.confirmLegacyRetired();
                ready = true;
                return null;
            }
            JSONObject fields = decode(source);
            String id = idOf(fields);
            validateResume(fields);
            if (records.copyLegacyRecord(source) == BrowserDownloadRecordStore.LegacyCopy.CONFLICT) {
                throw new IOException("Legacy and queue download records disagree.");
            }
            if (!java.util.Arrays.equals(source, records.read(id))) {
                throw new IOException("Could not confirm the copied download checkpoint.");
            }
            legacy.retireLegacyEncoded(source);
            migratedId = id;
            ready = true;
            return id;
        }
    }

    /** Supply a job's bound checkpoint to the Direct or HLS engine. */
    BrowserDownloadCheckpoint checkpoint(String id) {
        requireReady();
        if (!BrowserDownloadCheckpoint.validId(id)) throw new IllegalArgumentException("Invalid download ID.");
        return new BoundCheckpoint(id);
    }

    /** Missing is null; invalid or unreadable is an explicit failure. */
    JSONObject readFields(String id) throws IOException {
        requireReady();
        byte[] encoded = records.read(id);
        if (encoded == null) return null;
        JSONObject fields = decode(encoded);
        validateResume(fields);
        return fields;
    }

    /** Enumerate without deleting anything; invalid rows remain separate from verified rows. */
    Catalog catalog() throws IOException {
        requireReady();
        List<String> valid = new ArrayList<>(), rejected = new ArrayList<>();
        for (String id : records.candidateIds()) {
            try {
                if (readFields(id) != null) valid.add(id);
            } catch (IOException unreadable) {
                rejected.add(id);
            }
        }
        return new Catalog(valid, rejected);
    }

    private void requireReady() {
        if (!ready) throw new IllegalStateException("Run queue checkpoint migration first.");
    }

    static final class Catalog {
        final List<String> validIds;
        final List<String> rejectedIds;

        private Catalog(List<String> valid, List<String> rejected) {
            validIds = Collections.unmodifiableList(valid);
            rejectedIds = Collections.unmodifiableList(rejected);
        }
    }

    private final class BoundCheckpoint extends BrowserDownloadCheckpoint {
        private final String owner;

        BoundCheckpoint(String owner) {
            super(BrowserManagedDownloadRecords.this.app);
            this.owner = owner;
        }

        @Override void write(JSONObject fields) throws IOException {
            if (!owner.equals(idOf(fields))) throw new IOException("Download checkpoint owner changed.");
            // Current engines supply their own validated plans on every worker write.
            // Reparse/validate full media plans only during migration and restoration.
            records.write(owner, fields.toString().getBytes(StandardCharsets.UTF_8));
        }

        @Override JSONObject readFields() {
            try {
                return BrowserManagedDownloadRecords.this.readFields(owner);
            } catch (IOException invalid) {
                // Engine-facing v1 shape is nullable; service uses the strict API.
                return null;
            }
        }

        @Override File stage(String id, String part) {
            checkOwner(id);
            File path = super.stage(id, part);
            if (Files.isSymbolicLink(path.getParentFile().toPath()) || Files.isSymbolicLink(path.toPath())) {
                throw new IllegalStateException("Download stage is not private storage.");
            }
            return path;
        }

        @Override File createStage(String id, String part) throws IOException {
            File path = stage(id, part);
            Path directory = path.getParentFile().toPath();
            try {
                Files.createDirectory(directory);
            } catch (FileAlreadyExistsException existing) {
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw existing;
            }
            // Atomic create refuses to replace a live stage, including another job's.
            Files.createFile(path.toPath());
            return path;
        }

        @Override void clear(String id) {
            checkOwner(id);
            try {
                // Keep staged data if the checked metadata deletion fails.
                records.delete(owner);
            } catch (IOException failure) {
                Log.w(TAG, "Could not retire a managed download record.");
                return;
            }
            for (String part : new String[]{"", "-video", "-audio"}) {
                try {
                    Files.deleteIfExists(stage(owner, part).toPath());
                } catch (IOException | IllegalStateException | SecurityException failure) {
                    Log.w(TAG, "Could not remove a managed download stage.");
                }
            }
        }

        private void checkOwner(String id) {
            if (!owner.equals(id)) throw new IllegalArgumentException("Download checkpoint owner changed.");
        }
    }

    private static JSONObject decode(byte[] encoded) throws IOException {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(encoded)).toString();
            JSONTokener input = new JSONTokener(text);
            Object value = input.nextValue();
            if (!(value instanceof JSONObject) || input.nextClean() != 0) {
                throw new IOException("Invalid download checkpoint JSON.");
            }
            return (JSONObject) value;
        } catch (JSONException invalid) {
            // Parsing exceptions may include the private record contents.
            throw new IOException("Invalid download checkpoint JSON.");
        }
    }

    private static String idOf(JSONObject fields) throws IOException {
        String id = Objects.requireNonNull(fields).optString("id", null);
        if (!BrowserDownloadCheckpoint.validId(id)) throw new IOException("Invalid download checkpoint ID.");
        return id;
    }

    private static void validateResume(JSONObject fields) throws IOException {
        idOf(fields);
        String kind = fields.optString("kind", "direct");
        String name = fields.optString("name", "");
        if (!BrowserRules.preferredDownloadName(name, "recovered").equals(name)) {
            throw new IOException("Invalid saved download name.");
        }
        if ("hls".equals(kind)) {
            validateHls(fields);
        } else if ("direct".equals(kind)) {
            BrowserDownloadCheckpoint.Saved saved = BrowserDownloadCheckpoint.parseDirect(fields);
            if (saved == null) throw new IOException("Invalid direct download checkpoint.");
            long limit = saved.subtitle ? BrowserDownloadProtocol.MAX_SUBTITLE_BYTES
                    : saved.playback == null ? BrowserDownloadProtocol.MAX_BYTES : BrowserDownloadProtocol.MAX_CAPTURED_BYTES;
            if (saved.offset < 0 || saved.retry < 0 || (saved.offset > 0
                    && (saved.offset >= saved.length || saved.length > limit
                    || !BrowserDownloadProtocol.strong(saved.tag)))) {
                throw new IOException("Invalid saved direct download boundary.");
            }
        } else {
            throw new IOException("Unknown saved download type.");
        }
    }

    private static void validateHls(JSONObject fields) throws IOException {
        try {
            BrowserHlsPlan.Playlist plan = BrowserHlsResume.readPlan(fields);
            BrowserHlsTransfer.Checkpoint video = new BrowserHlsTransfer.Checkpoint();
            BrowserHlsResume.readBoundary(fields.getJSONObject("video"), plan, video);
            if (plan.audio != null) {
                BrowserHlsTransfer.Checkpoint audio = new BrowserHlsTransfer.Checkpoint();
                BrowserHlsResume.readBoundary(fields.getJSONObject("audio"), plan.audio, audio);
                if (audio.bytes > Long.MAX_VALUE - video.bytes
                        || (plan.fragmented() && audio.bytes + video.bytes > BrowserDownloadProtocol.MAX_BYTES)
                        || (audio.bytes > 0 && video.segments != plan.segments.size())) {
                    throw new IOException("Invalid saved split-stream boundary.");
                }
            }
        } catch (JSONException | BrowserHlsPlan.Rejected | RuntimeException invalid) {
            throw new IOException("Invalid saved HLS download checkpoint.");
        }
    }
}
