package dev.fastsearch.android;

import java.net.URI;
import java.util.List;

import static dev.fastsearch.android.BrowserMediaEvidence.Kind.HLS;
import static dev.fastsearch.android.BrowserMediaEvidence.Kind.SUBTITLE;

public final class BrowserMediaEvidenceTest {
    private static final String ACTIVE_FRAME = "verified-player";
    private static final String OTHER_FRAME = "unrelated-frame-on-the-same-origin";
    private static final String HLS_MIME = "application/vnd.apple.mpegurl; charset=utf-8";
    private static final String VOD = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\npart.m4s\n#EXT-X-ENDLIST\n";
    private static int checks;

    public static void main(String[] args) {
        BrowserMediaEvidence capture = new BrowserMediaEvidence(
                address -> "media.example.test".equals(address.getHost()));
        long document = capture.beginNavigation();
        URI initial = URI.create("https://media.example.test/entry");
        URI master = URI.create("https://media.example.test/show/master?episode=8");
        String stream = "#EXTM3U\n"
                + "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"English, CC\",URI=\"cc0.vtt\"\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=5800000,RESOLUTION=1920x1080,SUBTITLES=\"s\"\n"
                + "high.m3u8?profile=a\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=2700000,RESOLUTION=1280x720\nmid.m3u8\n"
                + "#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360\nlow.m3u8\n";
        check(!capture.observeResponse(document, ACTIVE_FRAME, initial, master, 200, HLS_MIME, stream),
                "An unobserved URL cannot be promoted");
        capture.rememberAllowedGet(document, initial);
        check(capture.observeResponse(document, ACTIVE_FRAME, initial, master, 200, HLS_MIME, stream),
                "A verified response identifies an extensionless, cross-origin master before playback");
        check(capture.rows(document).isEmpty(), "Preloaded media stays hidden before player attribution");
        check(capture.reviewRows(document).size()==5,"A verified master can populate the download badge before playback");
        URI child = master.resolve("high.m3u8?profile=a");
        capture.rememberAllowedGet(document, child);
        check(capture.observeResponse(document, ACTIVE_FRAME, child, child, 200, HLS_MIME, VOD),
                "The player also fetches a media playlist already represented by the master");

        for (int i = 0; i < 9; i++) {
            URI subtitle = master.resolve("cc" + i + ".vtt");
            capture.rememberAllowedGet(document, subtitle);
            check(capture.observeResponse(document, ACTIVE_FRAME, subtitle, subtitle, 200,
                    "application/octet-stream", "WEBVTT\n"), "Subtitle " + i + " with a generic MIME");
        }
        URI unrelated = master.resolve("other.m3u8");
        capture.rememberAllowedGet(document, unrelated);
        check(capture.observeResponse(document, OTHER_FRAME, unrelated, unrelated, 200, HLS_MIME, VOD),
                "The other frame has a real playlist");
        URI bad = master.resolve("fake.m3u8");
        capture.rememberAllowedGet(document, bad);
        check(!capture.observeResponse(document, ACTIVE_FRAME, bad, bad, 200, HLS_MIME, "<html>no</html>"),
                "MIME or suffix alone is insufficient for HLS");
        check(!capture.observeResponse(document, ACTIVE_FRAME, bad, bad, 200, HLS_MIME,
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=10\n"),
                "A variant with no URI fails validation");
        check(!capture.observeResponse(document, ACTIVE_FRAME, bad, bad, 200, HLS_MIME,
                "#EXTM3U\n#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES,URI=\"key\"\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=10\nlow.m3u8\n"), "Protected playlist");
        check(!capture.observeResponse(document, ACTIVE_FRAME, initial,
                URI.create("https://blocked.example.test/redirected"), 200, HLS_MIME, stream),
                "Final response still has to pass transport policy");

        capture.setActiveFrame(document, ACTIVE_FRAME,null,100);
        List<BrowserMediaEvidence.Row> rows = capture.rows(document);
        check(rows.size() == 13, "Exactly 13 rows for this fixture");
        check(rows.stream().filter(row -> row.kind == HLS).count() == 4, "Four HLS entries");
        check(rows.stream().filter(row -> row.kind == SUBTITLE).count() == 9, "Nine subtitle entries");
        check(rows.stream().anyMatch(row -> row.address.equals(child) && "1920x1080".equals(row.resolution)),
                "The final master address resolves the variant and preserves the query");
        BrowserMediaEvidence.Row high=rows.stream().filter(row->row.address.equals(child)).findFirst().get();
        check(capture.estimatedBytes(document,high)==72_500_000,"Bitrate and observed duration produce an estimate");
        check(rows.stream().anyMatch(row -> row.kind == HLS && row.address.equals(master) && row.adaptive && row.resolution.isEmpty()),
                "Keep the observed master as the adaptive choice");
        check(rows.stream().anyMatch(row -> row.kind == SUBTITLE && "English, CC".equals(row.label)),
                "Subtitle from observed VTT and master metadata is deduplicated");
        check(rows.stream().noneMatch(row -> row.address.equals(unrelated)),
                "Same-origin but different frame does not enter the active picker");

        long next = capture.beginNavigation();
        check(!capture.observeResponse(document, ACTIVE_FRAME, initial, master, 200, HLS_MIME, stream),
                "A stale asynchronous response is rejected");
        capture.setActiveFrame(next, ACTIVE_FRAME);
        check(capture.rows(next).isEmpty(), "A new navigation starts without old candidates");
        URI clip = URI.create("https://media.example.test/clip.mp4?signature=fixture");
        capture.observeDirectPlayback(next, ACTIVE_FRAME, clip, 720, 13);
        check(capture.rows(next).isEmpty(), "A declared MP4 must also reach the native request callback");
        capture.rememberAllowedGet(next, clip);
        capture.observeDirectPlayback(next, OTHER_FRAME, clip, 1080, 13);
        check(capture.rows(next).isEmpty(), "An unrelated frame does not qualify the request");
        capture.observeDirectPlayback(next, ACTIVE_FRAME, clip, 720, 13);
        capture.observeDirectPlayback(next, ACTIVE_FRAME, clip, 720, 13);
        List<BrowserMediaEvidence.Row> direct = capture.rows(next);
        check(direct.size() == 1 && direct.get(0).kind == BrowserMediaEvidence.Kind.DIRECT
                && "720p".equals(direct.get(0).resolution) && "13".equals(direct.get(0).label),
                "The observed MP4 is deduplicated and uses measured video metadata");
        long plainDocument = capture.beginNavigation();
        URI publicClip = URI.create("https://media.example.test/clip.mp4");
        capture.setActiveFrame(plainDocument, ACTIVE_FRAME);
        capture.rememberAllowedGet(plainDocument, publicClip);
        capture.observeDirectPlayback(plainDocument, ACTIVE_FRAME, publicClip, 360, 0);
        check(capture.rows(plainDocument).size() == 1
                && capture.rows(plainDocument).get(0).address.equals(publicClip), "Ordinary direct MP4 receives the same capture");
        URI hint=URI.create("https://media.example.test/hint.m3u8");
        check(!capture.beginPlaylistProbe(plainDocument,ACTIVE_FRAME,hint),"an unobserved hint cannot trigger a request");
        capture.rememberAllowedGet(plainDocument,hint);
        check(!capture.beginPlaylistProbe(plainDocument,OTHER_FRAME,hint),"an inactive frame cannot trigger a request");
        check(capture.beginPlaylistProbe(plainDocument,ACTIVE_FRAME,hint)
                && !capture.beginPlaylistProbe(plainDocument,ACTIVE_FRAME,hint),"probe each observed resource at most once");
        long manual = capture.beginNavigation();
        URI configured = URI.create("https://media.example.test/playlist.m3u8?fixture=one");
        URI embed = URI.create("https://media.example.test/embedded");
        capture.rememberAllowedGet(manual, configured, embed);
        check(capture.pendingPlaylistReview(manual, embed).get(configured).equals(embed),
                "Manual review can check an observed HLS request with its own origin before playback");
        check(!capture.addReviewedPlaylist(manual, configured, configured, "<html>error</html>", embed)
                &&capture.reviewRows(manual).isEmpty(), "A refusal or error page does not produce a downloadable row");
        check(capture.addReviewedPlaylist(manual, configured, configured, VOD, embed)
                &&capture.reviewRows(manual).size()==1&&capture.rows(manual).isEmpty(),
                "Validated manual results appear only in the explicit picker before player attribution");
        capture.beginNavigation();
        check(capture.reviewRows(manual).isEmpty(), "Manual results expire with their navigation");
        System.out.println("PASS " + checks + " Java capture checks");
    }

    private static void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++;
    }
}
