package dev.fastsearch.android;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** Host-only preflight for an explicitly approved, small public live-DASH QA fixture. No network. */
public final class BrowserDashLiveFixturePreflight {
    private static final long MAX_DURATION_US = 30_000_000L;
    private static final int MAX_MEDIA_OBJECTS = 30;
    private static final long MAX_MEDIA_BYTES = 8L * 1024 * 1024;

    private BrowserDashLiveFixturePreflight() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2 && args.length != 4) {
            throw new IllegalArgumentException("Expected HTTPS MPD URL, local snapshot root, and optionally video/audio IDs.");
        }
        URI requested = URI.create(args[0]);
        Path root = Paths.get(args[1]).toRealPath();
        Path manifest = snapshot(root, requested, BrowserDashPlan.MAX_MANIFEST_BYTES);
        BrowserDashPlan.Presentation approved = BrowserDashPlan.parse(requested, Files.readAllBytes(manifest));
        if (approved.durationUs <= 0 || approved.durationUs > MAX_DURATION_US || approved.audio.isEmpty()) {
            throw new IOException("QA fixture must include audio and last no more than 30 seconds.");
        }
        if (args.length == 2) {
            for (BrowserDashPlan.Track track : approved.video) System.out.println("video " + track.id);
            for (BrowserDashPlan.Track track : approved.audio) System.out.println("audio " + track.id);
            System.out.println("Manifest-only PASS; no segments or transport verified");
            return;
        }

        BrowserDashPlan.Track video = track(approved.video, args[2]);
        BrowserDashPlan.Track audio = track(approved.audio, args[3]);
        int count = video.segments.size() + audio.segments.size() + 2;
        if (count > MAX_MEDIA_OBJECTS) throw new IOException("QA fixture has too many selected objects.");
        long bytes = 0;
        Path working = Files.createTempDirectory("anything-dash-fixture-preflight-");
        try {
            for (BrowserDashPlan.Track selected : new BrowserDashPlan.Track[] {video, audio}) {
                Path init = snapshot(root, selected.initialization, MAX_MEDIA_BYTES - bytes);
                bytes += Files.size(init);
                List<java.io.File> pieces = new ArrayList<>();
                for (URI segment : selected.segments) {
                    Path file = snapshot(root, segment, MAX_MEDIA_BYTES - bytes);
                    bytes += Files.size(file);
                    pieces.add(file.toFile());
                }
                BrowserDashFragment.Kind kind = selected == video
                        ? BrowserDashFragment.Kind.VIDEO : BrowserDashFragment.Kind.AUDIO;
                try (BrowserDashTrackStage.Track staged = BrowserDashTrackStage.assemble(
                        working.toFile(), init.toFile(), pieces, kind, approved.durationUs, pieces.size(), () -> {})) {
                    if (staged.bytes <= 0) throw new IOException("No validated bytes in staged track.");
                    System.out.println(kind + " " + selected.id + ": " + pieces.size() + " validated fragments");
                }
            }
        } finally {
            // Only our fresh directory; the stage owns and cleans up its generated child files.
            Files.delete(working);
        }
        System.out.println("Snapshot PASS: " + count + " objects, " + bytes + " bytes, " + approved.durationUs
                + " us (not a live transport, preview, or device pass)");
    }

    private static BrowserDashPlan.Track track(List<BrowserDashPlan.Track> tracks, String selected) throws IOException {
        for (BrowserDashPlan.Track track : tracks) if (track.id.equals(selected)) return track;
        throw new IOException("Requested selector was not present in the approved manifest.");
    }

    private static Path snapshot(Path root, URI uri, long cap) throws IOException {
        if (!BrowserDashPlan.isTransportAddress(uri) || cap <= 0) throw new IOException("Unapproved fixture path or byte budget.");
        Path file = root;
        for (String segment : uri.getPath().substring(1).split("/")) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) throw new IOException("Invalid fixture segment.");
            file = file.resolve(segment);
            if (Files.isSymbolicLink(file)) throw new IOException("Fixture inputs must not contain links.");
        }
        if (!file.startsWith(root) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !file.toRealPath().startsWith(root) || Files.size(file) <= 0 || Files.size(file) > cap)
            throw new IOException("Missing, empty, or oversized exact fixture path: " + uri.getPath());
        return file;
    }
}
