package dev.fastsearch.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Synthetic fixtures: no requests, media files, permissions or Android dependencies. */
public final class BrowserDashPlanTest {
    private static final URI ENTRY = URI.create("https://video.example.com/content/manifest.mpd");

    private static final String VIDEO =
            "<AdaptationSet contentType='video' mimeType='video/mp4' codecs='avc1.64001f' width='640' height='360'>"
                    + "<SegmentTemplate timescale='2' duration='4' startNumber='7'"
                    + " initialization='init-$RepresentationID$.mp4' media='video-$Bandwidth$-$Number%03d$.m4s'/>"
                    + "<Representation id='small' bandwidth='240000'/>"
                    + "<Representation id='large' bandwidth='560000' width='1280' height='720'/>"
                    + "</AdaptationSet>";
    private static final String AUDIO =
            "<AdaptationSet contentType='audio' mimeType='audio/mp4' lang='en'>"
                    + "<BaseURL>audio/</BaseURL>"
                    + "<SegmentTemplate timescale='1000' initialization='audio-$RepresentationID$.mp4'"
                    + " media='part-$Time$.m4s'>"
                    + "<SegmentTimeline><S t='0' d='2000' r='1'/><S t='4000' d='500'/></SegmentTimeline>"
                    + "</SegmentTemplate>"
                    + "<Representation id='main' bandwidth='96000' codecs='mp4a.40.2'>"
                    + "<AudioChannelConfiguration schemeIdUri='urn:mpeg:dash:23003:3:audio_channel_configuration:2011' value='2'/>"
                    + "</Representation></AdaptationSet>";

    private static int checks;

    public static void main(String[] ignored) throws Exception {
        String valid = manifest(VIDEO + AUDIO);
        BrowserDashPlan.Presentation p = parse(valid);
        expect(p.manifest.equals(ENTRY));
        expect(p.durationUs == 4_500_000);
        expect(p.video.size() == 2 && p.audio.size() == 1);
        BrowserDashPlan.Track first = p.video.get(0), hd = p.video.get(1), audio = p.audio.get(0);
        expect(first.kind == BrowserDashPlan.Kind.VIDEO && first.id.equals("small"));
        expect(first.initialization.getPath().equals("/content/assets/init-small.mp4"));
        expect(first.width == 640 && first.height == 360 && first.bandwidth == 240_000);
        expect(hd.width == 1280 && hd.height == 720 && hd.bandwidth == 560_000);
        expectPaths(first.segments, "/content/assets/video-240000-007.m4s",
                "/content/assets/video-240000-008.m4s", "/content/assets/video-240000-009.m4s");
        expectPaths(audio.segments, "/content/assets/audio/part-0.m4s",
                "/content/assets/audio/part-2000.m4s", "/content/assets/audio/part-4000.m4s");
        expect(audio.kind == BrowserDashPlan.Kind.AUDIO && audio.language.equals("en"));
        expect(audio.initialization.getPath().equals("/content/assets/audio/audio-main.mp4"));
        immutable(p.video);
        immutable(audio.segments);

        String inherited = manifest("<SegmentTemplate duration='2' initialization='base-$RepresentationID$.mp4'"
                + " media='piece-$Number$.m4s'/>"
                + "<AdaptationSet mimeType='video/mp4' codecs='avc1.64001f'><Representation id='only' "
                + "bandwidth='1234' width='320' height='240'><SegmentTemplate startNumber='10'/></Representation>"
                + "</AdaptationSet>");
        BrowserDashPlan.Presentation silent = parse(inherited);
        expect(silent.audio.isEmpty() && silent.video.size() == 1);
        expectPaths(silent.video.get(0).segments, "/content/assets/piece-10.m4s",
                "/content/assets/piece-11.m4s", "/content/assets/piece-12.m4s");
        expect(parse("\uFEFF<?xml version='1.0' encoding='UTF-8'?>" + valid).durationUs == p.durationUs);
        expect(parse(valid.replace("PT4.5S", "PT0H0M4.500000S")).durationUs == p.durationUs);
        String metadata = valid.replace("<MPD ", "<MPD maxSegmentDuration='PT2.006S' ")
                .replaceFirst("<BaseURL>", "<ProgramInformation moreInformationURL='https://gpac.io'><Title>Fixture"
                        + " &amp; documentation</Title></ProgramInformation><BaseURL>");
        BrowserDashPlan.Presentation withMetadata = parse("<?xml version='1.0'?>\n"
                + "<!-- generated with a harmless <!DOCTYPE example> mention -->\n<!-- continued -->\n" + metadata);
        expect(withMetadata.durationUs == p.durationUs && withMetadata.video.size() == p.video.size()
                && withMetadata.audio.size() == p.audio.size());
        expect(withMetadata.video.get(0).initialization.equals(first.initialization)
                && withMetadata.video.get(0).segments.equals(first.segments));
        expect(withMetadata.audio.get(0).initialization.equals(audio.initialization)
                && withMetadata.audio.get(0).segments.equals(audio.segments));
        bad("<!-- leading --><!DOCTYPE MPD SYSTEM 'file:///no-read'>" + metadata, BrowserDashPlan.Why.FORMAT);
        bad("<!-- leading --><![CDATA[don't accept]]>" + metadata, BrowserDashPlan.Why.FORMAT);
        bad("<!-- embedded -- string -->" + metadata, BrowserDashPlan.Why.FORMAT);
        bad("<!-- unterminated " + metadata, BrowserDashPlan.Why.FORMAT);
        bad(metadata.replace("assets/", "ass<!-- split -->ets/"), BrowserDashPlan.Why.FORMAT);
        bad(metadata + "<!-- trailing -->", BrowserDashPlan.Why.FORMAT);
        bad(repeat("<!-- x -->", 9) + metadata, BrowserDashPlan.Why.LIMIT);
        bad("<!--" + repeat("a", 2049) + "-->" + metadata, BrowserDashPlan.Why.LIMIT);
        bad(repeat("<!--" + repeat("a", 2048) + "-->", 3) + metadata, BrowserDashPlan.Why.LIMIT);
        bad(metadata.replace("https://gpac.io", "file:///must-not-read"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("https://gpac.io", "https://gpac.io?credential=fixture"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("https://gpac.io", "https://127.0.0.1/"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("moreInformationURL=", "href="), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("<Title>", "<Title xmlns='urn:wrong'>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("<Title>", "<Title xmlns:fake='urn:wrong' fake:read='yes'>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("<Title>", "<Source/> <Title>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("</Title>", "</Title><Title>duplicate</Title>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("</ProgramInformation>", "</ProgramInformation><ProgramInformation><Title>Second"
                + "</Title></ProgramInformation>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(metadata.replace("<Title>", "<Title>" + repeat("X", 257)), BrowserDashPlan.Why.LIMIT);
        bad(metadata.replace("<Title>", "<Title><Nested/>"), BrowserDashPlan.Why.FORMAT);
        bad(metadata.replace("<Title>", "<Title>&unknown;"), BrowserDashPlan.Why.FORMAT);
        bad(metadata.replace("PT2.006S", "PT0S"), BrowserDashPlan.Why.FORMAT);
        bad(metadata.replace("PT2.006S", "PT3H"), BrowserDashPlan.Why.LIMIT);
        bad(metadata.replace("<Period>", "<Period><SegmentList/>"), BrowserDashPlan.Why.UNSUPPORTED);
        expect(parse(valid.replace("<MPD ", "<MPD xmlns:xsi='http://www.w3.org/2001/XMLSchema-instance'"
                + " xsi:schemaLocation='file:///must-not-read' ")).durationUs == p.durationUs);

        expect(BrowserDashPlan.candidate("https://HTTPS.EXAMPLE.COM:443/movie.MPD")
                .toString().equals("https://https.example.com/movie.MPD"));
        expect(BrowserDashPlan.candidate("http://video.example.com/manifest.mpd") == null);
        expect(BrowserDashPlan.candidate("https://127.0.0.1/movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://x.internal/movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://a:secret@video.example.com/movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com:8443/movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com/movie.mpd?token=secret") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com/movie.mpd#one") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com/a%2Fb/movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com/a/../movie.mpd") == null);
        expect(BrowserDashPlan.candidate("https://video.example.com/a//movie.mpd") == null);

        bad(valid.replace("type='static'", "type='dynamic'"), BrowserDashPlan.Why.LIVE);
        bad(valid.replace("<Period>", "<Period><ContentProtection schemeIdUri='urn:uuid:abcdef'/>"),
                BrowserDashPlan.Why.PROTECTED);
        bad(valid.replace("<Period>", "<Period><cenc:pssh xmlns:cenc='urn:mpeg:cenc:2013'>data</cenc:pssh>"),
                BrowserDashPlan.Why.PROTECTED);
        bad("<!DOCTYPE MPD SYSTEM 'file:///not-readable'>" + valid, BrowserDashPlan.Why.FORMAT);
        bad("<!DOCTYPE MPD [<!ENTITY e SYSTEM 'https://video.example.com/no-request'>]>"
                + valid.replace("assets/", "&e;"), BrowserDashPlan.Why.FORMAT);
        bad("<?xml-stylesheet href='https://video.example.com/no-request'?>" + valid,
                BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("attrs='none'", "unused").substring(0, valid.length() - 3), BrowserDashPlan.Why.FORMAT);
        bad(valid.replace("urn:mpeg:dash:schema:mpd:2011", "urn:wrong"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("<Period>", "<Period xmlns:xlink='http://www.w3.org/1999/xlink'"
                + " xlink:href='https://video.example.com/lazy.xml'>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("<Period>", "<Period xml:base='https://video.example.com/other/'>"),
                BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("<Period>", "<Period start='PT1S'>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("<Period>", "<Period duration='PT5S'>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("</Period>", "</Period><Period/>"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("assets/", "../assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "//video.example.com/assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "https://evil.example.com/assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "https://127.0.0.1/assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "https://video.example.com/assets/?key=test"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "https://video.example.com:8443/assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("assets/", "%2e%2e/assets/"), BrowserDashPlan.Why.ADDRESS);
        bad(valid.replace("<Period>", "<Period><BaseURL>one/</BaseURL><BaseURL>two/</BaseURL>"),
                BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("part-$Time$.m4s", "part.m4s"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("$Time$", "$Time%d$"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("$Number%03d$", "$Number%099d$"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("$Number%03d$", "$Bogus$"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("init-$RepresentationID$.mp4", "init-$Number$.mp4"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("part-$Time$.m4s", "part-$Time$.exe"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("r='1'", "r='-1'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("r='1'", "r='1024'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("r='1'", "r='1025'"), BrowserDashPlan.Why.LIMIT);
        bad(valid.replace("t='4000'", "t='3999'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("t='4000'", "t='4001'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("d='500'", "d='499'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("duration='4'", "duration='1'").replace("timescale='2'", "timescale='1000'"),
                BrowserDashPlan.Why.LIMIT);
        bad(valid.replace("timescale='2'", "timescale='0'"), BrowserDashPlan.Why.FORMAT);
        bad(valid.replace("startNumber='7'", "startNumber='999999999'"), BrowserDashPlan.Why.LIMIT);
        bad(valid.replace("timescale='2'", "timescale='2' presentationTimeOffset='2'"),
                BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("codecs='mp4a.40.2'", "codecs='ec-3'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("codec", "unknown"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("id='small'", "id='large'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("id='small'", "id='../../bad'"), BrowserDashPlan.Why.UNSUPPORTED);
        bad(valid.replace("PT4.5S", "PT3H"), BrowserDashPlan.Why.LIMIT);
        bad(valid.replace("PT4.5S", "PT0S"), BrowserDashPlan.Why.FORMAT);
        bad(valid.replace("PT4.5S", "PT0.0000001S"), BrowserDashPlan.Why.FORMAT);
        bad(manifest(AUDIO), BrowserDashPlan.Why.UNSUPPORTED);
        bad(manifest(VIDEO + VIDEO.replace("id='small'", "id='second-small'")
                .replace("id='large'", "id='second-large'")), BrowserDashPlan.Why.UNSUPPORTED);
        bad(manifest(VIDEO + "<SegmentList/>"), BrowserDashPlan.Why.UNSUPPORTED);
        bytesBad(new byte[BrowserDashPlan.MAX_MANIFEST_BYTES + 1], BrowserDashPlan.Why.LIMIT);
        bytesBad(new byte[] {(byte) 0xc0, (byte) 0x80}, BrowserDashPlan.Why.FORMAT);
        bytesBad(new byte[0], BrowserDashPlan.Why.FORMAT);
        bad(valid.replace("<Period>", "<Period><x><x><x><x><x><x><x><x/></x></x></x></x></x></x></x>"),
                BrowserDashPlan.Why.LIMIT);

        System.out.println("PASS " + checks + " offline DASH manifest and rejection checks");
    }

    private static BrowserDashPlan.Presentation parse(String xml) throws BrowserDashPlan.Rejected {
        return BrowserDashPlan.parse(ENTRY, xml.getBytes(StandardCharsets.UTF_8));
    }

    private static String repeat(String s, int count) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < count; i++) out.append(s);
        return out.toString();
    }

    private static String manifest(String tracks) {
        return "<MPD xmlns='urn:mpeg:dash:schema:mpd:2011' type='static' mediaPresentationDuration='PT4.5S'>"
                + "<BaseURL>assets/</BaseURL><Period>" + tracks + "</Period></MPD>";
    }

    private static void bad(String text, BrowserDashPlan.Why why) throws Exception {
        bytesBad(text.getBytes(StandardCharsets.UTF_8), why);
    }

    private static void bytesBad(byte[] bytes, BrowserDashPlan.Why why) throws Exception {
        try {
            BrowserDashPlan.parse(ENTRY, bytes);
            throw new AssertionError("Expected DASH rejection: " + why);
        } catch (BrowserDashPlan.Rejected e) {
            if (e.reason != why) throw new AssertionError("Expected " + why + ", got " + e.reason, e);
            expect(true);
        }
    }

    private static void expectPaths(List<URI> parts, String... paths) {
        expect(parts.size() == paths.length);
        for (int i = 0; i < paths.length; i++) {
            expect(parts.get(i).equals(URI.create("https://video.example.com" + paths[i])));
        }
    }

    private static void immutable(List<?> list) {
        try { list.clear(); }
        catch (UnsupportedOperationException expected) { expect(true); return; }
        throw new AssertionError("Plan is mutable");
    }

    private static void expect(boolean ok) {
        if (!ok) throw new AssertionError("DASH plan assertion " + (checks + 1));
        checks++;
    }
}
