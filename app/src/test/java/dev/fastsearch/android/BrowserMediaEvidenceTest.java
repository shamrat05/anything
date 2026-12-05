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
        List<BrowserMediaEvidence.Row> fullPicker=capture.reviewRows(document);
        capture.preferBlobPlaylist(document,ACTIVE_FRAME,child);
        check(capture.reviewRows(document).get(0).address.equals(child)
                        &&capture.reviewRows(document).containsAll(fullPicker),
                "A same-frame blob match ranks the captured rendition and preserves other choices");
        capture.preferBlobPlaylist(document,ACTIVE_FRAME,unrelated);
        check(capture.reviewRows(document).equals(fullPicker),"Another frame's candidate cannot be promoted");
        capture.preferBlobPlaylist(document,ACTIVE_FRAME,null);
        check(rows.size() == 13, "Exactly 13 rows for this fixture");
        check(rows.stream().filter(row -> row.kind == HLS).count() == 4, "Four HLS entries");
        check(rows.stream().filter(row -> row.kind == SUBTITLE).count() == 9, "Nine subtitle entries");
        check(rows.stream().anyMatch(row -> row.address.equals(child) && "1920x1080".equals(row.resolution)),
                "The final master address resolves the variant and preserves the query");
        BrowserMediaEvidence.Row high=rows.stream().filter(row->row.address.equals(child)).findFirst().get();
        check(capture.estimatedBytes(document,high)==4_350_000,"The exact variant playlist duration takes priority for its size estimate");
        BrowserMediaEvidence.Row mid=rows.stream().filter(row->"1280x720".equals(row.resolution)).findFirst().get();
        capture.setActiveFrame(document,OTHER_FRAME,null,5);
        check(capture.estimatedBytes(document,mid)==33_750_000,"Playback duration from a different frame cannot replace the estimate");
        capture.setActiveFrame(document,ACTIVE_FRAME,null,100);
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
        check(embed.equals(capture.observedReferer(manual,configured))
                &&capture.observedReferer(manual-1,configured)==null,"Referrers belong to the observed request and document");
        check(!capture.addReviewedPlaylist(manual, configured, configured, "<html>error</html>", embed)
                &&capture.reviewRows(manual).isEmpty(), "A refusal or error page does not produce a downloadable row");
        check(capture.addReviewedPlaylist(manual, configured, configured, VOD, embed)
                &&capture.reviewRows(manual).size()==1&&capture.rows(manual).isEmpty(),
                "Validated manual results appear only in the explicit picker before player attribution");
        String origin = "https://player.example.test";
        URI player = URI.create(origin);
        check(capture.observedManifest(manual,configured,origin)==null,"Native probes never seed browser snapshots");
        check(capture.observeFrameResponse(manual,ACTIVE_FRAME,configured,configured,200,HLS_MIME,VOD,player)
                &&VOD.equals(new String(capture.observedManifest(manual,configured,origin),java.nio.charset.StandardCharsets.UTF_8)),
                "An exact WebView playlist retains its observed body for the reviewed retry");
        check(capture.observedManifest(manual,configured,"https://other.example.test")==null,
                "A different frame origin cannot reuse the captured playlist");
        URI moved = configured.resolve("moved.m3u8");
        check(capture.observeFrameResponse(manual,ACTIVE_FRAME,configured,moved,200,HLS_MIME,VOD,player)
                &&capture.observedManifest(manual,moved,origin)==null,"A redirect can be discovered without becoming a saved snapshot");
        URI masterAddress=configured.resolve("retained-master.m3u8");
        capture.rememberAllowedGet(manual,masterAddress);
        check(capture.observeFrameResponse(manual,ACTIVE_FRAME,masterAddress,masterAddress,200,HLS_MIME,
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100\nquality.m3u8\n",player),"capture a reviewable master");
        for(int i=0;i<5;i++){
            URI variant=configured.resolve("quality-"+i+".m3u8");
            capture.rememberAllowedGet(manual,variant);
            check(capture.observeFrameResponse(manual,ACTIVE_FRAME,variant,variant,200,HLS_MIME,VOD,player),
                    "capture each additional rendition");
        }
        check(capture.observedManifest(manual,masterAddress,origin)!=null,"New renditions keep the master available");
        for(int i=0;i<70;i++){
            URI subtitle=masterAddress.resolve("subtitle-"+i+".vtt");
            capture.rememberAllowedGet(manual,subtitle);
            capture.observeResponse(manual,ACTIVE_FRAME,subtitle,subtitle,200,"text/vtt",null,player);
        }
        check(capture.reviewRows(manual).stream().anyMatch(row->masterAddress.equals(row.master)
                &&masterAddress.resolve("quality.m3u8").equals(row.address)),
                "The picker retains the exact master-derived quality as subtitle responses rotate");
        URI extensionlessVideo = configured.resolve("video");
        capture.setActiveFrame(manual,ACTIVE_FRAME,player);
        capture.rememberAllowedGet(manual,extensionlessVideo);
        capture.observeDirectPlayback(manual,ACTIVE_FRAME,extensionlessVideo,720,20);
        check(capture.rows(manual).stream().noneMatch(row->row.address.equals(extensionlessVideo)),
                "An extensionless playback URL needs MP4 MIME evidence");
        capture.observeDirectPlayback(manual,ACTIVE_FRAME,extensionlessVideo,720,20,true);
        check(capture.rows(manual).stream().anyMatch(row->row.address.equals(extensionlessVideo)),
                "Observed MIME and active playback identify an extensionless MP4");
        URI dash = configured.resolve("fixture.mpd");
        capture.rememberAllowedGet(manual,dash);
        check(capture.observeFrameResponse(manual,ACTIVE_FRAME,dash,dash,200,"application/dash+xml",null,player)
                &&capture.reviewRows(manual).stream().anyMatch(row->row.kind==BrowserMediaEvidence.Kind.DASH),
                "A verified DASH response can enter manifest review");
        capture.beginNavigation();
        check(capture.reviewRows(manual).isEmpty(), "Manual results expire with their navigation");
        check(capture.observedManifest(manual,configured,origin)==null,"Captured manifests expire with their navigation");
        long redirected=capture.beginNavigation();
        URI indirect=URI.create("https://media.example.test/play/908");
        check(!capture.beginDirectProbe(redirected,indirect),"An unobserved playback address cannot trigger a probe");
        capture.rememberMediaGet(redirected,indirect);
        check(capture.beginDirectProbe(redirected,indirect)&&!capture.beginDirectProbe(redirected,indirect),
                "The observed extensionless request is checked once");
        capture.setActiveFrame(redirected,ACTIVE_FRAME,player,1439);
        check(capture.recordDirectProbe(redirected,ACTIVE_FRAME,indirect,player,720,1439,"video/mp4",223_528_116L),
                "A verified media response promotes the original playback address");
        BrowserMediaEvidence.Row verified=capture.reviewRows(redirected).get(0);
        check(indirect.equals(verified.address)&&verified.verifiedBytes==223_528_116L&&"720p".equals(verified.resolution),
                "The picker retains the original URL, measured resolution and exact byte count");
        System.out.println("PASS " + checks + " Java capture checks");
    }

    private static void check(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
        checks++;
    }
}
