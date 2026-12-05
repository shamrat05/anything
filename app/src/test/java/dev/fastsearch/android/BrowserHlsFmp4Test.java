package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Generated clear AVC fixtures only; the client cannot open a network connection. */
public final class BrowserHlsFmp4Test {
    private static final URI SOURCE = URI.create("https://sample.example.org/test/media.m3u8");
    private static final String START = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:1\n";
    private static final String MAP = "#EXT-X-MAP:URI=\"video-init.mp4\"\n";
    private static final String TRACKS = "#EXTINF:1.0,\nvideo-1.m4s\n#EXTINF:1.0,\nvideo-2.m4s\n";
    private static final String END = "#EXT-X-ENDLIST\n";
    private static int checks;

    public static void main(String[] args) throws Exception {
        String valid = START + MAP + TRACKS + END;
        BrowserHlsPlan.Playlist plan = parse(valid);
        require(plan.fragmented() && !plan.captured && plan.audio == null && plan.durationUs == 2_000_000,
                "one finite uncredentialed fragmented video");
        require(plan.initialization.equals(SOURCE.resolve("video-init.mp4"))
                        && plan.segments.get(0).uri.equals(SOURCE.resolve("video-1.m4s")),
                "exact init and segment URIs");
        require(parse(START + "#EXT-X-KEY:METHOD=NONE\n" + MAP + TRACKS + END).fragmented(),
                "explicit clear key method");
        require(!parse(START + TRACKS.replace(".m4s", ".ts") + END).fragmented(),
                "MPEG TS path unchanged");
        reject(valid, true, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace("video-init.mp4", "https://else.example.org/video-init.mp4"), false, BrowserHlsPlan.Why.ADDRESS);
        reject(valid.replace("video-init.mp4", "video-init.mp4?key=fixture"), false, BrowserHlsPlan.Why.ADDRESS);
        reject(valid.replace("video-1.m4s", "https://else.example.org/video-1.m4s"), false, BrowserHlsPlan.Why.ADDRESS);
        reject(valid.replace("video-1.m4s", "video-1.ts"), false, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace("video-2.m4s", "video-1.m4s"), false, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace("video-1.m4s", "video-init.mp4"), false, BrowserHlsPlan.Why.FORMAT);
        reject(valid.replace(MAP, MAP + MAP), false, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace(MAP, "#EXT-X-MAP:URI=\"video-init.mp4\",BYTERANGE=\"32@0\"\n"), false,
                BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace(MAP, MAP + "#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"encrypted\"\n"), false,
                BrowserHlsPlan.Why.PROTECTED);
        reject(valid.replace(MAP, "#EXT-X-DISCONTINUITY\n" + MAP), false, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(valid.replace(END, ""), false, BrowserHlsPlan.Why.LIVE);

        String audioText = START.replace("TARGETDURATION:1", "TARGETDURATION:2")
                + MAP.replace("video-init", "audio-init")
                + "#EXTINF:2.0,\naudio-1.m4s\n" + END;
        String rendition = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",NAME=\"Stereo\",DEFAULT=YES,"
                + "AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio.m3u8\"\n";
        String variant = "#EXT-X-STREAM-INF:BANDWIDTH=140000,AUDIO=\"a\",CODECS=\"avc1.42c00a,mp4a.40.2\"\n"
                + "video.m3u8\n";
        String masterText = "#EXTM3U\n" + rendition + variant;
        BrowserHlsPlan.Playlist master = parse(masterText);
        BrowserHlsPlan.Playlist capturedMaster = BrowserHlsPlan.parseEntry(SOURCE,
                masterText.getBytes(StandardCharsets.UTF_8), true);
        BrowserHlsPlan.Variant capturedChoice = capturedMaster.variants.get(0);
        BrowserHlsPlan.PublicRetry retry = BrowserHlsPlan.publicRetry(capturedChoice.uri, capturedMaster, capturedChoice);
        require(retry != null && retry.entry.equals(SOURCE) && retry.quality.equals(capturedChoice.uri),
                "public retry retains exactly the captured master and selected quality");
        require(BrowserHlsPlan.publicRetry(SOURCE, null, null).quality == null,
                "an exact direct public playlist has no implicit quality");
        require(BrowserHlsPlan.publicRetry(capturedChoice.uri, capturedMaster, master.variants.get(0)) == null
                        && BrowserHlsPlan.publicRetry(SOURCE, capturedMaster, capturedChoice) == null,
                "foreign variants and switched quality cannot retry");
        require(BrowserHlsPlan.publicRetry(URI.create(SOURCE + "?token=mock"), null, null) == null
                        && BrowserHlsPlan.publicRetry(URI.create("https://127.0.0.1/media.m3u8"), null, null) == null
                        && BrowserHlsPlan.publicRetry(URI.create("https://name@sample.example.org/media.m3u8"), null, null) == null,
                "retry cannot rewrite signed, private or credentialed addresses");
        BrowserHlsPlan.Playlist externalMaster = BrowserHlsPlan.parseEntry(SOURCE,
                masterText.replace("video.m3u8", "https://other.example.org/video.m3u8")
                        .getBytes(StandardCharsets.UTF_8), true);
        require(BrowserHlsPlan.publicRetry(externalMaster.variants.get(0).uri, externalMaster,
                externalMaster.variants.get(0)) == null, "public retry does not switch origin");
        try {
            BrowserHlsPlan.parseEntry(SOURCE, valid.getBytes(StandardCharsets.UTF_8), true);
            throw new AssertionError("captured map must not be accepted");
        } catch (BrowserHlsPlan.Rejected rejection) {
            require(BrowserHlsPlan.CAPTURED_FMP4_PUBLIC_ONLY.equals(rejection.detail), "one exact captured MAP reason");
        }
        List<URI> inspections = new ArrayList<>();
        BrowserHlsTransfer.Client approvedPlaylists = (uri, gate) -> {
            gate.check(); inspections.add(uri);
            if (uri.equals(SOURCE.resolve("video.m3u8"))) return manifest(valid);
            if (uri.equals(SOURCE.resolve("audio.m3u8"))) return manifest(audioText);
            throw new AssertionError("unreviewed playlist URI");
        };
        BrowserHlsPlan.Playlist paired = BrowserHlsTransfer.inspectVariant(master, master.variants.get(0),
                approvedPlaylists, () -> {});
        require(paired.fragmented() && paired.audio != null && paired.audio.fragmented()
                        && paired.audio.uri.equals(SOURCE.resolve("audio.m3u8")),
                "selected public quality retains its explicit audio member");
        require(inspections.equals(Arrays.asList(SOURCE.resolve("video.m3u8"), SOURCE.resolve("audio.m3u8"))),
                "exact paired playlist inspections, no media objects during review");
        reject(masterText.replace(rendition, rendition + rendition), false, BrowserHlsPlan.Why.UNSUPPORTED);
        reject(masterText.replace("URI=\"audio.m3u8\"", "URI=\"https://alias.example.org/audio.m3u8\""), false,
                BrowserHlsPlan.Why.ADDRESS);
        reject(masterText.replace("URI=\"audio.m3u8\"", "URI=\"audio.m3u8?token=mock\""), false,
                BrowserHlsPlan.Why.ADDRESS);
        BrowserHlsPlan.Playlist omitted = parse("#EXTM3U\n" + variant.replace("AUDIO=\"a\",", ""));
        expectVariantRejection(() -> BrowserHlsTransfer.inspectVariant(omitted, omitted.variants.get(0),
                approvedPlaylists, () -> {}));
        expectVariantRejection(() -> BrowserHlsTransfer.inspectVariant(master, master.variants.get(0),
                (uri, gate) -> manifest(uri.equals(SOURCE.resolve("video.m3u8")) ? valid
                        : audioText.replace(MAP.replace("video-init", "audio-init"), "")
                                .replace("audio-1.m4s", "audio-1.ts")), () -> {}));
        expectVariantRejection(() -> BrowserHlsTransfer.inspectVariant(master, master.variants.get(0),
                (uri, gate) -> manifest(uri.equals(SOURCE.resolve("video.m3u8")) ? valid
                        : audioText.replace("2.0,", "1.5,")), () -> {}));
        expectVariantRejection(() -> BrowserHlsTransfer.inspectVariant(master, master.variants.get(0),
                (uri, gate) -> {
                    if (uri.equals(SOURCE.resolve("video.m3u8")))
                        return manifest(START + TRACKS.replace(".m4s", ".ts") + END);
                    throw new AssertionError("TS variant fetched unsupported separate audio");
                }, () -> {}));

        URI page=SOURCE.resolve("watch");
        BrowserDownloadProtocol.PlaybackContext context=new BrowserDownloadProtocol.PlaybackContext(page,"FixtureBrowser/1");
        require(BrowserHlsPlan.browserOriginAllowsFragment(page,SOURCE,context.origin), "same-site clear capture");
        require(!BrowserHlsPlan.browserOriginAllowsFragment(URI.create("https://else.example.org/watch"),SOURCE,context.origin)
                        && !BrowserHlsPlan.browserOriginAllowsFragment(page,URI.create(SOURCE+"?access=fixture"),context.origin)
                        && !BrowserHlsPlan.browserOriginAllowsFragment(page,SOURCE,"https://else.example.org"),
                "cannot extend to a different tab origin, tokenized address or foreign context");
        try {
            BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->reply(new byte[0],404,null,null),()->{});
            throw new AssertionError("anonymous 404 accepted");
        } catch (BrowserDownloadProtocol.Rejected unavailable) {
            require(unavailable.status==404, "anonymous failure is preserved without retrying in a browser context");
        }
        BrowserHlsPlan.Playlist contextual=BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->{
            String request=new String(BrowserDownloadProtocol.capturedRequest(uri,context,false,0,null),StandardCharsets.US_ASCII);
            require(request.contains("Origin: https://sample.example.org\r\n")
                            && !request.toLowerCase(java.util.Locale.ROOT).contains("cookie:")
                            && !request.toLowerCase(java.util.Locale.ROOT).contains("authorization:"),
                    "reviewed capture uses the existing origin-only request with no credentials");
            return manifest(valid);
        },()->{},true,true);
        require(contextual.captured&&contextual.fragmented(), "explicit selected capture can parse clear fMP4");
        BrowserHlsPlan.Playlist feature=BrowserHlsPlan.parseEntry(SOURCE,longFeature(1306),true,true);
        require(feature.durationUs==7_836_000_000L&&feature.segments.size()==1306,
                "a reviewed 130-minute fragmented movie fits the capture limits");
        expectRejection(()->BrowserHlsPlan.parseEntry(SOURCE,longFeature(4801),true,true),BrowserHlsPlan.Why.LIMIT);
        String playerOrigin="https://player.example.org";
        require(BrowserHlsPlan.reviewedFragmentAddress(SOURCE,playerOrigin)
                        &&!BrowserHlsPlan.reviewedFragmentAddress(URI.create(SOURCE+"?access=sample"),playerOrigin)
                        &&!BrowserHlsPlan.reviewedFragmentAddress(SOURCE,playerOrigin+"/watch"),
                "reviewed CDN fallback uses a canonical playlist and an origin only");
        BrowserHlsPlan.Playlist observed=BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->{
            BrowserHlsTransfer.Response snapshot=BrowserHlsTransfer.observedPlaylist(valid.getBytes(StandardCharsets.UTF_8));
            require(snapshot.observedPlaylist,"a browser snapshot is distinct from a network response");
            return snapshot;
        },()->{},true,true);
        require(observed.fragmented()&&observed.segments.size()==2&&observed.uri.equals(SOURCE),
                "the browser snapshot runs through the ordinary exact playlist parser");
        String imageMaster="#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=140000\nplaylist.jpg\n";
        BrowserHlsPlan.Playlist imageChoices=BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->
                reply(imageMaster.getBytes(StandardCharsets.UTF_8),200,"content-type","image/jpeg"),()->{},true);
        BrowserHlsPlan.Playlist imageVariant=BrowserHlsTransfer.inspectVariant(imageChoices,imageChoices.variants.get(0),
                (uri,gate)->reply(valid.replace("video-2.m4s","video-2.png").getBytes(StandardCharsets.UTF_8),
                        200,"content-type","image/png"),()->{},true);
        require(imageVariant.uri.equals(SOURCE.resolve("playlist.jpg"))&&imageVariant.fragmented()
                        &&BrowserHlsPlan.reviewedFragmentAddress(imageVariant.uri,playerOrigin)
                        &&BrowserHlsPlan.imageNamedFragment(imageVariant.segments.get(1).uri),
                "exact reviewed variant with image labels can be parsed and restored");
        rejectPlaylistResponse(()->BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->
                reply(new byte[]{(byte)0xff,(byte)0xd8,0,0},200,"content-type","image/jpeg"),()->{},true));
        rejectPlaylistResponse(()->BrowserHlsTransfer.inspect(SOURCE,(uri,gate)->
                reply(imageMaster.getBytes(StandardCharsets.UTF_8),200,"content-type","image/jpeg"),()->{}));
        for(String denied:new String[]{valid.replace("video-init.mp4","https://other.example.org/video-init.mp4"),
                valid.replace("video-1.m4s","video-1.m4s?key=sample"),
                valid.replace(MAP,MAP+"#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"key\"\n")}){
            expectRejection(()->BrowserHlsPlan.parseEntry(SOURCE,denied.getBytes(StandardCharsets.UTF_8),true,true),
                    denied.contains("SAMPLE-AES")?BrowserHlsPlan.Why.PROTECTED:BrowserHlsPlan.Why.ADDRESS);
        }
        inspections.clear();
        BrowserHlsPlan.Playlist capturedPaired=BrowserHlsTransfer.inspectVariant(capturedMaster,capturedChoice,
                approvedPlaylists,()->{},true);
        require(capturedPaired.captured&&capturedPaired.audio!=null&&capturedPaired.audio.captured,
                "eligible captured selection preserves reviewed separate audio");
        BrowserHlsPlan.Playlist foreignAudio=BrowserHlsPlan.parseEntry(SOURCE,
                masterText.replace("audio.m3u8","https://else.example.org/audio.m3u8")
                        .getBytes(StandardCharsets.UTF_8),true);
        expectRejection(()->BrowserHlsTransfer.inspectVariant(foreignAudio,foreignAudio.variants.get(0),
                approvedPlaylists,()->{},true),BrowserHlsPlan.Why.ADDRESS);
        Path synthetic = Paths.get(args[0]);
        byte[] init = Files.readAllBytes(synthetic.resolve("video-init.mp4"));
        byte[] one = Files.readAllBytes(synthetic.resolve("video-1.m4s"));
        byte[] two = Files.readAllBytes(synthetic.resolve("video-2.m4s"));
        Path scratch = Files.createTempDirectory("hls-fmp4-host-qa-");
        try {
            String imageNamed=valid.replace(".mp4",".jpg").replace(".m4s",".jpg");
            byte[] capturedManifest=imageNamed.getBytes(StandardCharsets.UTF_8);
            BrowserHlsPlan.Playlist reviewedImages=BrowserHlsPlan.parseEntry(SOURCE,capturedManifest,true,true);
            require(BrowserHlsPlan.imageNamedFragment(reviewedImages.initialization),"reviewed HLS can use a JPEG-labelled init");
            expectRejection(()->BrowserHlsPlan.parseEntry(SOURCE,capturedManifest,false,false),BrowserHlsPlan.Why.UNSUPPORTED);
            try(BrowserHlsFmp4.Capture capture=BrowserHlsFmp4.stageCapture(scratch.toFile(),reviewedImages,(uri,gate)->{
                byte[] bytes=uri.equals(reviewedImages.initialization)?init:
                        uri.equals(reviewedImages.segments.get(0).uri)?one:two;
                return reply(bytes,200,"content-type","image/jpeg");
            },()->{},(done,bytes)->{})){
                require(capture.bytes==init.length+one.length+two.length&&!capture.audio,
                        "only bounded MP4 boxes from JPEG-labelled responses enter the capture");
            }
            try{
                BrowserHlsFmp4.stageCapture(scratch.toFile(),reviewedImages,
                        (uri,gate)->reply(new byte[]{(byte)0xff,(byte)0xd8,0,0,0,0,0,0},200,"content-type","image/jpeg"),
                        ()->{},(done,bytes)->{});
                throw new AssertionError("A real image cannot be staged as MP4");
            }catch(IOException expected){empty(scratch);}
            Path resumable=Files.createFile(scratch.resolve("resume.part"));
            BrowserHlsTransfer.Checkpoint saved=new BrowserHlsTransfer.Checkpoint();
            URI nextPart=reviewedImages.segments.get(1).uri;
            try{
                BrowserHlsFmp4.appendCapture(resumable,reviewedImages,(uri,gate)->{
                    if(uri.equals(nextPart))throw new java.net.SocketTimeoutException("controlled interruption");
                    return reply(uri.equals(reviewedImages.initialization)?init:one,200,"content-type","image/jpeg");
                },()->{},saved,0,(done,bytes)->{});
                throw new AssertionError("The interrupted transfer must pause");
            }catch(java.net.SocketTimeoutException expected){
                require(saved.segments==1&&saved.bytes==init.length+one.length&&Files.size(resumable)==saved.bytes,
                        "A dropped connection preserves the exact completed fragment boundary");
            }
            BrowserHlsTransfer.Checkpoint recovered=new BrowserHlsTransfer.Checkpoint();
            recovered.segments=saved.segments;recovered.bytes=saved.bytes;recovered.lastStart=saved.lastStart;
            recovered.initializationBytes=saved.initializationBytes;recovered.initializationHash=saved.initializationHash;
            recovered.lastHash=saved.lastHash;
            require(BrowserHlsFmp4.validBoundary(reviewedImages,recovered.segments,recovered.bytes,recovered.lastStart,
                    recovered.initializationBytes,recovered.initializationHash,recovered.lastHash),"checkpoint survives reconstruction");
            BrowserHlsFmp4.appendCapture(resumable,reviewedImages,(uri,gate)->{
                require(uri.equals(nextPart),"Resume fetches only the first unfinished fragment");
                return reply(two,200,"content-type","image/jpeg");
            },()->{},recovered,0,(done,bytes)->{});
            ByteArrayOutputStream expectedBytes=new ByteArrayOutputStream();
            expectedBytes.write(init);expectedBytes.write(one);expectedBytes.write(two);
            require(Arrays.equals(expectedBytes.toByteArray(),Files.readAllBytes(resumable)),
                    "Interrupted and uninterrupted MP4 assembly produce identical bytes");
            Files.delete(resumable);
            StringBuilder many=new StringBuilder(START+MAP.replace(".mp4",".jpg"));
            for(int i=0;i<1703;i++)many.append("#EXTINF:1.0,\n").append(i).append(".jpg\n");
            require(BrowserHlsPlan.parseEntry(SOURCE,many.append(END).toString().getBytes(StandardCharsets.UTF_8),true,true)
                            .segments.size()==1703,
                    "large captured fragmented playlist keeps every exact media object");
            List<URI> asked = new ArrayList<>();
            List<Integer> counts = new ArrayList<>();
            BrowserHlsTransfer.Client good = (address, gate) -> {
                gate.check(); asked.add(address);
                if (address.equals(plan.initialization)) return reply(init, 200, null, null);
                if (address.equals(plan.segments.get(0).uri)) return reply(one, 200, null, null);
                if (address.equals(plan.segments.get(1).uri)) return reply(two, 200, null, null);
                throw new AssertionError("unexpected or unreviewed request");
            };
            try (BrowserDashTrackStage.Track result = BrowserHlsFmp4.stage(scratch.toFile(), plan, good,
                    () -> {}, (count, bytes) -> counts.add(count))) {
                require(result.fragments == 2 && result.bytes > 0
                                && result.init.kind == BrowserDashFragment.Kind.VIDEO,
                        "validated and assembled two generated AVC fragments");
                require(counts.equals(Arrays.asList(0, 1, 2)), "per-object progress");
                require(asked.equals(Arrays.asList(plan.initialization, plan.segments.get(0).uri,
                        plan.segments.get(1).uri)), "exact selected objects, init first");
            }
            empty(scratch);
            try (BrowserDashTrackStage.Track result = BrowserHlsFmp4.stage(scratch.toFile(), contextual,
                    (uri,gate)-> {
                        gate.check();
                        byte[] data=uri.equals(plan.initialization)?init:
                                uri.equals(plan.segments.get(0).uri)?one:
                                uri.equals(plan.segments.get(1).uri)?two:null;
                        if(data==null)throw new AssertionError("unreviewed captured object");
                        return reply(data,200,"vary","Origin");
                    },()->{},(a,b)->{})){
                require(result.fragments==2,"captured clear objects assemble without a public retry");
            }
            empty(scratch);
            failed(scratch, contextual, (uri, gate)->reply(init,200,"vary","Authorization"), ()->{});
            failed(scratch, contextual, (uri, gate)->reply(init,200,"set-cookie","forbidden=fixture"), ()->{});
            failed(scratch, contextual, (uri, gate)->reply(init,403,null,null), ()->{});
            IOException mismatch = failed(scratch, plan, (uri, gate) -> {
                if (!uri.equals(plan.initialization)) throw new AssertionError("read media before validating the init");
                return reply(Files.readAllBytes(synthetic.resolve("audio-init.mp4")), 200, null, null);
            }, () -> {});
            require(mismatch instanceof BrowserDashFragment.Rejected, "wrong track init fails before segment requests");
            byte[] encrypted = init.clone();
            String original = new String(encrypted, StandardCharsets.ISO_8859_1);
            int code = original.indexOf("avc1", original.indexOf("stsd"));
            require(code >= 0, "synthetic image has a known AVC sample entry");
            System.arraycopy("encv".getBytes(StandardCharsets.US_ASCII), 0, encrypted, code, 4);
            IOException protectedItem = failed(scratch, plan, (uri, gate) -> {
                if (!uri.equals(plan.initialization)) throw new AssertionError("read media after encrypted init");
                return reply(encrypted, 200, null, null);
            }, () -> {});
            require(protectedItem instanceof BrowserDashFragment.Rejected, "encrypted sample entry rejected before body transfer");
            failed(scratch, plan, (uri, gate) -> reply(init, 302, "location", "https://else.example.org/feed"), () -> {});
            failed(scratch, plan, (uri, gate) -> reply(init, 200, "set-cookie", "probe=never"), () -> {});
            failed(scratch, plan, (uri, gate) -> reply(init, 200, "vary", "Cookie"), () -> {});
            failed(scratch, plan, (uri, gate) -> reply(init, 206, "content-range", "bytes 0-3/10"), () -> {});
            failed(scratch, plan, (uri, gate) -> reply(init, 200, "content-length", String.valueOf(init.length + 1)), () -> {});
            failed(scratch, plan, (uri, gate) -> uri.equals(plan.initialization)
                    ? reply(init, 200, null, null) : reply(new byte[16], 200, null, null), () -> {});
            final boolean[] started = {false};
            IOException cancel = failed(scratch, plan, (uri, gate) -> {
                started[0] = true;
                return reply(init, 200, null, null);
            }, () -> {if (started[0]) throw new InterruptedIOException("cancelled");});
            require(cancel instanceof InterruptedIOException, "user cancellation aborts and removes private snapshots");
            List<URI> audioAsked = new ArrayList<>();
            byte[] aacInit = Files.readAllBytes(synthetic.resolve("audio-init.mp4"));
            byte[] aacPart = Files.readAllBytes(synthetic.resolve("audio-1.m4s"));
            BrowserHlsTransfer.Client exactAudio = (uri, gate) -> {
                gate.check(); audioAsked.add(uri);
                if (uri.equals(paired.audio.initialization)) return reply(aacInit, 200, "content-type", "audio/mp4");
                if (uri.equals(paired.audio.segments.get(0).uri)) return reply(aacPart, 200, "content-type", "audio/iso.segment");
                throw new AssertionError("unreviewed audio object requested");
            };
            try (BrowserDashTrackStage.Track video = BrowserHlsFmp4.stage(scratch.toFile(), paired, good,
                    () -> {}, (a, b) -> {});
                    BrowserDashTrackStage.Track audio = BrowserHlsFmp4.stageAudio(scratch.toFile(), paired,
                            init.length + one.length + two.length, exactAudio, () -> {}, (a, b) -> {})) {
                require(video.init.kind == BrowserDashFragment.Kind.VIDEO
                                && audio.init.kind == BrowserDashFragment.Kind.AUDIO && audio.fragments == 1,
                        "both separately approved generated AVC and AAC tracks stage");
                require(audioAsked.equals(Arrays.asList(paired.audio.initialization, paired.audio.segments.get(0).uri)),
                        "only exact audio initialization and one reviewed media object received");
            }
            empty(scratch);
            try {
                BrowserHlsFmp4.stageAudio(scratch.toFile(), paired,
                        BrowserDownloadProtocol.MAX_BYTES - 2, exactAudio, () -> {}, (a, b) -> {});
                throw new AssertionError("paired input exceeded combined byte cap");
            } catch (IOException expected) {
                empty(scratch);
            }
            try {
                BrowserHlsFmp4.stageAudio(scratch.toFile(), paired, init.length,
                        (uri, gate) -> reply(init, 200, null, null), () -> {}, (a, b) -> {});
                throw new AssertionError("declared audio accepted a video track");
            } catch (BrowserDashFragment.Rejected expected) {
                empty(scratch);
            }
        } finally { Files.delete(scratch); }
        System.out.println("PASS " + checks + " offline clear HLS fMP4 boundary and staging checks");
    }

    private static IOException failed(Path scratch, BrowserHlsPlan.Playlist plan,
            BrowserHlsTransfer.Client client, BrowserDownloadProtocol.Gate gate) throws Exception {
        try (BrowserDashTrackStage.Track unexpected = BrowserHlsFmp4.stage(
                scratch.toFile(), plan, client, gate, (a, b) -> {})) {
            throw new AssertionError("invalid fMP4 HLS fixture accepted");
        } catch (IOException expected) {
            empty(scratch);
            checks++;
            return expected;
        }
    }

    private static void empty(Path scratch) throws IOException {
        try (java.util.stream.Stream<Path> files = Files.list(scratch)) {
            require(!files.findAny().isPresent(), "private scratch empty after close/failure");
        }
    }

    private static BrowserHlsPlan.Playlist parse(String text) throws Exception {
        return BrowserHlsPlan.parseEntry(SOURCE, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] longFeature(int segments) {
        StringBuilder playlist=new StringBuilder(START.replace("TARGETDURATION:1","TARGETDURATION:6")).append(MAP);
        for(int index=0;index<segments;index++)playlist.append("#EXTINF:6,\npart-").append(index).append(".m4s\n");
        return playlist.append(END).toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void reject(String text, boolean captured, BrowserHlsPlan.Why why) throws Exception {
        try {
            BrowserHlsPlan.parseEntry(SOURCE, text.getBytes(StandardCharsets.UTF_8), captured);
            throw new AssertionError("invalid fragmented playlist accepted");
        } catch (BrowserHlsPlan.Rejected error) {
            require(error.reason == why, "expected " + why + " got " + error.reason);
        }
    }

    private interface Checked { void call() throws Exception; }

    private static void rejectPlaylistResponse(Checked task) throws Exception {
        try { task.call(); }
        catch (BrowserDownloadProtocol.Rejected rejection) {
            require("Unsupported playlist response.".equals(rejection.getMessage()), "playlist envelope rejected");
            return;
        }
        throw new AssertionError("unapproved image response accepted as a playlist");
    }

    private static void expectRejection(Checked task, BrowserHlsPlan.Why expected) throws Exception {
        try { task.call(); }
        catch (BrowserHlsPlan.Rejected rejection) {
            require(rejection.reason == expected, "expected captured rejection " + expected);
            return;
        }
        throw new AssertionError("unsafe capture accepted");
    }

    private static void expectVariantRejection(Checked task) throws Exception {
        try { task.call(); }
        catch (BrowserHlsPlan.Rejected rejection) {
            require(rejection.reason == BrowserHlsPlan.Why.UNSUPPORTED, "paired variant rejected safely");
            return;
        }
        throw new AssertionError("incompatible paired variant accepted");
    }

    private static BrowserHlsTransfer.Response manifest(String content) {
        return reply(content.getBytes(StandardCharsets.UTF_8), 200, "content-type", "application/vnd.apple.mpegurl");
    }

    private static BrowserHlsTransfer.Response reply(byte[] data, int status, String key, String value) {
        Map<String,String> headers = new HashMap<>();
        headers.put("content-type", "video/mp4");
        headers.put("content-length", String.valueOf(data.length));
        if (key != null) headers.put(key, value);
        return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(status, headers),
                new ByteArrayInputStream(data), () -> {});
    }

    private static void require(boolean yes, String what) {
        if (!yes) throw new AssertionError(what);
        checks++;
    }
}
