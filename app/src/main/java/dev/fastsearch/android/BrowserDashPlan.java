package dev.fastsearch.android;

import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Offline planner for public, same-origin, static DASH. It never fetches data or grants consent.
 * A consumer must separately approve the selected tracks and verify transport and media bytes.
 * In particular, an MPD without ContentProtection is not proof that samples are unencrypted.
 */
final class BrowserDashPlan {
    static final int MAX_MANIFEST_BYTES = 256 * 1024;
    static final int MAX_SEGMENTS_PER_TRACK = 1024, MAX_TRACKS = 16;
    private static final int MAX_ELEMENTS = 4096, MAX_DEPTH = 8, MAX_URL = 2048;
    private static final int MAX_COMMENTS = 8, MAX_COMMENT_CHARS = 2048, MAX_COMMENT_TOTAL = 4096;
    private static final int MAX_PROGRAM_TEXT = 256, MAX_PROGRAM_URL = 256;
    private static final long SECOND = 1_000_000L, MAX_DURATION_US = 7200 * SECOND;
    private static final long MAX_UNITS = 7200 * SECOND, MAX_NUMBER = 999_999_999L;
    private static final String MPD_NS = "urn:mpeg:dash:schema:mpd:2011";
    private static final String XSI_NS = "http://www.w3.org/2001/XMLSchema-instance";
    private static final Pattern CLOCK = Pattern.compile("PT(?:(\\d{1,4})H)?(?:(\\d{1,4})M)?(?:(\\d{1,4})(?:\\.(\\d{1,6}))?S)?");
    private static final Pattern TOKEN = Pattern.compile("(RepresentationID|Bandwidth|Number|Time)(?:%0([1-9]|1[0-2])d)?");
    private static final Pattern PATH = Pattern.compile("[-A-Za-z0-9._~/]+");

    enum Why { ADDRESS, FORMAT, UNSUPPORTED, PROTECTED, LIVE, LIMIT }

    static final class Rejected extends Exception {
        private static final long serialVersionUID = 1L;
        final Why reason;
        Rejected(Why reason) { super(reason.name()); this.reason = reason; }
    }

    enum Kind { VIDEO, AUDIO }

    static final class Track {
        final Kind kind;
        final String id, codecs, language;
        final long bandwidth;
        final int width, height;
        final URI initialization;
        final List<URI> segments;

        private Track(Kind kind, String id, String codecs, String language, long bandwidth,
                int width, int height, URI initialization, List<URI> segments) {
            this.kind = kind;
            this.id = id;
            this.codecs = codecs;
            this.language = language;
            this.bandwidth = bandwidth;
            this.width = width;
            this.height = height;
            this.initialization = initialization;
            this.segments = Collections.unmodifiableList(new ArrayList<>(segments));
        }
    }

    static final class Presentation {
        final URI manifest;
        final long durationUs;
        final List<Track> video, audio;

        private Presentation(URI manifest, long durationUs, List<Track> video, List<Track> audio) {
            this.manifest = manifest;
            this.durationUs = durationUs;
            this.video = Collections.unmodifiableList(new ArrayList<>(video));
            this.audio = Collections.unmodifiableList(new ArrayList<>(audio));
        }
    }

    private static final class Element {
        final String name;
        final Map<String, String> attributes = new HashMap<>();
        final List<Element> children = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        int ignoredTextChars;

        Element(String name) { this.name = name; }

        String read(String key, String fallback) { return attributes.getOrDefault(key, fallback); }

        void contract(String attrs, String childNames) throws Rejected {
            for (String attr : attributes.keySet()) {
                if (!(" " + attrs + " ").contains(" " + attr + " ")) throw reject(Why.UNSUPPORTED);
            }
            for (Element child : children) {
                if (!(" " + childNames + " ").contains(" " + child.name + " "))
                    throw reject(Why.UNSUPPORTED);
            }
        }

        Element one(String childName) throws Rejected {
            Element selected = null;
            for (Element child : children) {
                if (!child.name.equals(childName)) continue;
                if (selected != null) throw reject(Why.UNSUPPORTED);
                selected = child;
            }
            return selected;
        }
    }

    private static final class Template {
        final Map<String, String> attributes = new HashMap<>();
        final Element timeline;

        Template(Template inherited, Element own) throws Rejected {
            if (inherited != null) attributes.putAll(inherited.attributes);
            own.contract("initialization media timescale duration startNumber presentationTimeOffset",
                    "SegmentTimeline");
            attributes.putAll(own.attributes);
            Element provided = own.one("SegmentTimeline");
            timeline = provided != null ? provided : inherited == null ? null : inherited.timeline;
        }

        static Template at(Template inherited, Element level) throws Rejected {
            Element node = level.one("SegmentTemplate");
            return node == null ? inherited : new Template(inherited, node);
        }
    }

    private BrowserDashPlan() {}

    static URI candidate(String text) {
        URI address = address(text);
        return address != null && address.getRawPath().toLowerCase(Locale.ROOT).endsWith(".mpd")
                ? address : null;
    }

    static Presentation parse(URI supplied, byte[] content) throws Rejected {
        URI manifest = supplied == null ? null : candidate(supplied.toASCIIString());
        if (manifest == null) throw reject(Why.ADDRESS);
        Element mpd = parseXml(content);
        if (!"MPD".equals(mpd.name)) throw reject(Why.FORMAT);
        String type = mpd.read("type", "static");
        if ("dynamic".equals(type)) throw reject(Why.LIVE);
        if (!"static".equals(type)) throw reject(Why.FORMAT);
        mpd.contract("id profiles type mediaPresentationDuration minBufferTime maxSegmentDuration",
                "BaseURL ProgramInformation Period");
        String maxSegment = mpd.attributes.get("maxSegmentDuration");
        if (maxSegment != null && seconds(maxSegment) <= 0) throw reject(Why.FORMAT);
        Element info = mpd.one("ProgramInformation");
        if (info != null) {
            // Informational only. Neither the title nor its optional URL reaches the plan.
            info.contract("", "Title");
            Element title = info.one("Title");
            if (title == null || title.ignoredTextChars == 0) throw reject(Why.FORMAT);
            title.contract("", "");
        }
        Element period = mpd.one("Period");
        if (period == null) throw reject(Why.FORMAT);
        period.contract("id start duration", "BaseURL AdaptationSet SegmentTemplate");
        if (seconds(period.read("start", "PT0S")) != 0) throw reject(Why.UNSUPPORTED);
        String mpdDuration = mpd.attributes.get("mediaPresentationDuration");
        String periodDuration = period.attributes.get("duration");
        if (mpdDuration == null && periodDuration == null) throw reject(Why.UNSUPPORTED);
        long durationUs = seconds(mpdDuration != null ? mpdDuration : periodDuration);
        if (durationUs <= 0) throw reject(Why.FORMAT);
        if (periodDuration != null && seconds(periodDuration) != durationUs) throw reject(Why.UNSUPPORTED);
        URI periodBase = base(manifest, base(manifest, manifest, mpd), period);
        Template shared = Template.at(null, period);
        List<Track> video = new ArrayList<>(), audio = new ArrayList<>();
        boolean videoGroup = false, audioGroup = false;
        Set<String> ids = new HashSet<>();
        for (Element adaptation : period.children) {
            if (!"AdaptationSet".equals(adaptation.name)) continue;
            adaptation.contract("id contentType mimeType codecs lang width height segmentAlignment startWithSAP frameRate "
                            + "audioSamplingRate par maxWidth maxHeight maxFrameRate bitstreamSwitching",
                    "BaseURL SegmentTemplate Representation");
            URI adaptationBase = base(manifest, periodBase, adaptation);
            Template defaults = Template.at(shared, adaptation);
            Kind adaptationKind = null;
            for (Element representation : adaptation.children) {
                if (!"Representation".equals(representation.name)) continue;
                if (video.size() + audio.size() == MAX_TRACKS) throw reject(Why.LIMIT);
                Track track = readTrack(manifest, adaptationBase, adaptation, representation, defaults, durationUs);
                if (!ids.add(track.id)) throw reject(Why.UNSUPPORTED);
                if (adaptationKind != null && adaptationKind != track.kind) throw reject(Why.UNSUPPORTED);
                adaptationKind = track.kind;
                (track.kind == Kind.VIDEO ? video : audio).add(track);
            }
            if (adaptationKind == null) throw reject(Why.FORMAT);
            if (adaptationKind == Kind.VIDEO) {
                if (videoGroup) throw reject(Why.UNSUPPORTED);
                videoGroup = true;
            } else {
                if (audioGroup) throw reject(Why.UNSUPPORTED);
                audioGroup = true;
            }
        }
        if (video.isEmpty()) throw reject(Why.UNSUPPORTED);
        return new Presentation(manifest, durationUs, video, audio);
    }

    private static Track readTrack(URI origin, URI adaptationBase, Element adaptation,
            Element representation, Template defaults, long durationUs) throws Rejected {
        representation.contract("id bandwidth mimeType codecs width height frameRate audioSamplingRate sar startWithSAP",
                "BaseURL SegmentTemplate AudioChannelConfiguration");
        Element channel = representation.one("AudioChannelConfiguration");
        if (channel != null) channel.contract("schemeIdUri value", "");
        String id = representation.read("id", "");
        if (!id.matches("[-A-Za-z0-9_]{1,64}")) throw reject(Why.UNSUPPORTED);
        String mime = representation.read("mimeType", adaptation.read("mimeType", ""));
        String codecs = representation.read("codecs", adaptation.read("codecs", ""));
        Kind kind;
        if ("video/mp4".equals(mime) && codecs.matches("avc1\\.[a-fA-F0-9]{6}") && channel == null) kind = Kind.VIDEO;
        else if ("audio/mp4".equals(mime) && "mp4a.40.2".equals(codecs)) kind = Kind.AUDIO;
        else throw reject(Why.UNSUPPORTED);
        String contentType = adaptation.attributes.get("contentType");
        if (contentType != null && !kind.name().equalsIgnoreCase(contentType)) throw reject(Why.UNSUPPORTED);
        String language = adaptation.read("lang", "");
        if (!language.isEmpty() && !language.matches("[A-Za-z0-9-]{1,35}")) throw reject(Why.UNSUPPORTED);
        long bandwidth = value(representation.attributes.get("bandwidth"), 1, 1_000_000_000L);
        int width = 0, height = 0;
        if (kind == Kind.VIDEO) {
            width = (int) value(representation.read("width", adaptation.attributes.get("width")), 1, 8192);
            height = (int) value(representation.read("height", adaptation.attributes.get("height")), 1, 8192);
        }
        Template template = Template.at(defaults, representation);
        if (template == null) throw reject(Why.UNSUPPORTED);
        URI base = base(origin, adaptationBase, representation);
        String initPattern = template.attributes.get("initialization");
        String mediaPattern = template.attributes.get("media");
        long scale = value(template.attributes.getOrDefault("timescale", "1"), 1, SECOND);
        long number = value(template.attributes.getOrDefault("startNumber", "1"), 0, MAX_NUMBER);
        long offset = value(template.attributes.getOrDefault("presentationTimeOffset", "0"), 0, MAX_UNITS);
        if (offset != 0) throw reject(Why.UNSUPPORTED);

        long target = durationUs * scale;
        List<Long> starts = starts(template, target);
        URI init = resolve(origin, base, expand(initPattern, id, bandwidth, 0, 0, false), false);
        Set<URI> used = new HashSet<>();
        used.add(init);
        List<URI> segments = new ArrayList<>();
        for (long time : starts) {
            if (number > MAX_NUMBER) throw reject(Why.LIMIT);
            URI uri = resolve(origin, base, expand(mediaPattern, id, bandwidth, number++, time, true), false);
            if (!used.add(uri)) throw reject(Why.UNSUPPORTED);
            segments.add(uri);
        }
        return new Track(kind, id, codecs, language, bandwidth, width, height, init, segments);
    }

    /** target is expressed in timescale units multiplied by one million. */
    private static List<Long> starts(Template template, long target) throws Rejected {
        List<Long> starts = new ArrayList<>();
        long end = 0;
        if (template.timeline == null) {
            long duration = value(template.attributes.get("duration"), 1, MAX_UNITS);
            while (end * SECOND < target) end = add(starts, end, duration, target);
        } else {
            if (template.attributes.containsKey("duration")) throw reject(Why.UNSUPPORTED);
            template.timeline.contract("", "S");
            for (Element s : template.timeline.children) {
                s.contract("t d r", "");
                if (s.attributes.containsKey("t") && value(s.attributes.get("t"), 0, MAX_UNITS) != end)
                    throw reject(Why.UNSUPPORTED); // initial offset, discontinuity, or overlapping media
                long duration = value(s.attributes.get("d"), 1, MAX_UNITS);
                String repeat = s.read("r", "0");
                if (repeat.startsWith("-")) throw reject(Why.UNSUPPORTED);
                long repeats = value(repeat, 0, MAX_SEGMENTS_PER_TRACK);
                for (long i = 0; i <= repeats; i++) end = add(starts, end, duration, target);
            }
        }
        if (starts.isEmpty() || end * SECOND < target) throw reject(Why.UNSUPPORTED);
        return starts;
    }

    private static long add(List<Long> starts, long at, long duration, long target) throws Rejected {
        if (starts.size() == MAX_SEGMENTS_PER_TRACK || at > MAX_UNITS - duration) throw reject(Why.LIMIT);
        if (at * SECOND >= target) throw reject(Why.UNSUPPORTED); // no extra segment beyond the period
        starts.add(at);
        return at + duration;
    }

    private static String expand(String pattern, String id, long bandwidth, long number, long time,
            boolean media) throws Rejected {
        if (pattern == null || pattern.isEmpty() || pattern.length() > MAX_URL) throw reject(Why.UNSUPPORTED);
        StringBuilder expanded = new StringBuilder();
        boolean indexed = false;
        for (int i = 0; i < pattern.length();) {
            char ch = pattern.charAt(i++);
            if (ch != '$') { expanded.append(ch); continue; }
            int end = pattern.indexOf('$', i);
            if (end <= i) throw reject(Why.UNSUPPORTED); // literal dollars are outside the public path subset
            Matcher match = TOKEN.matcher(pattern.substring(i, end));
            if (!match.matches()) throw reject(Why.UNSUPPORTED);
            String token = match.group(1), padding = match.group(2), next;
            if ("RepresentationID".equals(token)) {
                if (padding != null) throw reject(Why.UNSUPPORTED);
                next = id;
            } else {
                long numeric = bandwidth;
                if (!"Bandwidth".equals(token)) {
                    if (!media) throw reject(Why.UNSUPPORTED);
                    indexed = true;
                    numeric = "Number".equals(token) ? number : time;
                }
                next = Long.toString(numeric);
                if (padding != null) {
                    for (int zeros = Integer.parseInt(padding) - next.length(); zeros > 0; zeros--)
                        expanded.append('0');
                }
            }
            expanded.append(next);
            if (expanded.length() > MAX_URL) throw reject(Why.LIMIT);
            i = end + 1;
        }
        if (media && !indexed) throw reject(Why.UNSUPPORTED);
        return expanded.toString();
    }

    private static URI base(URI origin, URI parent, Element level) throws Rejected {
        Element base = level.one("BaseURL");
        if (base == null) return parent;
        base.contract("", "");
        return resolve(origin, parent, base.text.toString().trim(), true);
    }

    private static URI resolve(URI origin, URI base, String reference, boolean directory) throws Rejected {
        try {
            if (reference == null || reference.isEmpty() || reference.length() > MAX_URL)
                throw reject(Why.ADDRESS);
            URI ref = URI.create(reference);
            String path = ref.getRawPath();
            if (!path(path) || (!ref.isAbsolute() && ref.getRawAuthority() != null)
                    || ref.getRawQuery() != null || ref.getRawFragment() != null
                    || directory != path.endsWith("/")) throw reject(Why.ADDRESS);
            URI result = address(base.resolve(ref).toASCIIString());
            if (result == null || !origin.getHost().equalsIgnoreCase(result.getHost()))
                throw reject(Why.ADDRESS);
            if (!directory && !result.getRawPath().toLowerCase(Locale.ROOT).matches(".*\\.(m4s|mp4|m4a|m4v|cmfv|cmfa)$"))
                throw reject(Why.UNSUPPORTED);
            return result;
        } catch (IllegalArgumentException e) { throw reject(Why.ADDRESS); }
    }

    /** Canonical public DASH object URL, without credentials, fragments, or queries. */
    static boolean isTransportAddress(URI supplied) {
        if (supplied == null) return false;
        URI checked = address(supplied.toASCIIString());
        return supplied.equals(checked) && checked.getRawPath().toLowerCase(Locale.ROOT)
                .matches(".*\\.(mpd|m4s|mp4|m4a|m4v|cmfv|cmfa)$");
    }

    private static URI address(String text) {
        URI url = BrowserRules.publicFileLink(text);
        if (url == null || !path(url.getRawPath()) || !url.getRawPath().startsWith("/")) return null;
        return URI.create("https://" + url.getHost().toLowerCase(Locale.ROOT) + url.getRawPath());
    }

    private static boolean path(String path) {
        if (path == null || path.isEmpty() || path.length() > MAX_URL
                || !PATH.matcher(path).matches() || path.contains("//")) return false;
        for (String piece : path.split("/")) {
            if (piece.equals(".") || piece.equals("..")) return false;
        }
        return true;
    }

    private static long seconds(String text) throws Rejected {
        Matcher m = CLOCK.matcher(text);
        if (!m.matches() || m.group(1) == null && m.group(2) == null && m.group(3) == null)
            throw reject(Why.FORMAT);
        long seconds = digits(m.group(1)) * 3600 + digits(m.group(2)) * 60 + digits(m.group(3));
        long us = seconds * SECOND;
        if (m.group(4) != null) us += Long.parseLong((m.group(4) + "000000").substring(0, 6));
        if (us > MAX_DURATION_US) throw reject(Why.LIMIT);
        return us;
    }

    private static long digits(String text) { return text == null ? 0 : Long.parseLong(text); }

    private static long value(String text, long min, long max) throws Rejected {
        if (text == null || !text.matches("[0-9]{1,13}")) throw reject(Why.FORMAT);
        long n = Long.parseLong(text);
        if (n < min) throw reject(Why.FORMAT);
        if (n > max) throw reject(Why.LIMIT);
        return n;
    }

    private static Rejected reject(Why why) { return new Rejected(why); }

    private static Element parseXml(byte[] bytes) throws Rejected {
        if (bytes == null || bytes.length == 0) throw reject(Why.FORMAT);
        if (bytes.length > MAX_MANIFEST_BYTES) throw reject(Why.LIMIT);
        String xml;
        try {
            xml = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) { throw reject(Why.FORMAT); }
        if (xml.startsWith("\uFEFF")) xml = xml.substring(1);
        // Keep the source unchanged for SAX. Only a checked prolog comment may contain '<!'.
        // DTDs, external/internal entity declarations and CDATA remain outside this subset.
        if (xml.codePoints().anyMatch(cp -> Character.getType(cp) == Character.FORMAT))
            throw reject(Why.FORMAT);
        checkXmlProlog(xml);
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setValidating(false);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            XmlHandler handler = new XmlHandler();
            reader.setContentHandler(handler);
            reader.setErrorHandler(handler);
            reader.setEntityResolver((publicId, systemId) -> { throw halt(Why.FORMAT); });
            reader.parse(new InputSource(new StringReader(xml)));
            if (handler.root == null) throw reject(Why.FORMAT);
            return handler.root;
        } catch (SAXException e) {
            if (e.getException() instanceof Rejected) throw (Rejected) e.getException();
            throw reject(Why.FORMAT);
        } catch (ParserConfigurationException | java.io.IOException e) { throw reject(Why.FORMAT); }
    }

    private static void checkXmlProlog(String xml) throws Rejected {
        int at = xmlSpaces(xml, 0);
        if (xml.startsWith("<?xml", at) && xmlSpaces(xml, at + 5) > at + 5) {
            int end = xml.indexOf("?>", at + 5);
            int declaration = xml.indexOf("<!", at + 5);
            if (end < 0 || declaration >= 0 && declaration < end) throw reject(Why.FORMAT);
            at = xmlSpaces(xml, end + 2);
        }
        int count = 0, chars = 0;
        while (xml.startsWith("<!--", at)) {
            int start = at + 4;
            int end = xml.indexOf("--", start);
            if (end < 0 || !xml.startsWith("-->", end)) throw reject(Why.FORMAT);
            int length = end - start;
            chars += length;
            if (++count > MAX_COMMENTS || length > MAX_COMMENT_CHARS || chars > MAX_COMMENT_TOTAL)
                throw reject(Why.LIMIT);
            at = xmlSpaces(xml, end + 3);
        }
        // In-document comments are intentionally rejected, so they cannot split/compose a BaseURL.
        if (xml.indexOf("<!", at) >= 0) throw reject(Why.FORMAT);
    }

    private static int xmlSpaces(String xml, int at) {
        while (at < xml.length()) {
            char c = xml.charAt(at);
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break;
            at++;
        }
        return at;
    }

    private static SAXException halt(Why why) { return new SAXException(reject(why)); }

    private static final class XmlHandler extends DefaultHandler {
        final ArrayDeque<Element> ancestors = new ArrayDeque<>();
        Element root;
        int count;

        @Override public void startElement(String uri, String name, String qName, Attributes attrs)
                throws SAXException {
            if ("ContentProtection".equalsIgnoreCase(name) || "pssh".equalsIgnoreCase(name))
                throw halt(Why.PROTECTED);
            if (ancestors.size() == MAX_DEPTH || ++count > MAX_ELEMENTS || attrs.getLength() > 32)
                throw halt(Why.LIMIT);
            if (!MPD_NS.equals(uri)) throw halt(Why.UNSUPPORTED);
            if (!ancestors.isEmpty() && ("BaseURL".equals(ancestors.peek().name)
                    || "Title".equals(ancestors.peek().name)))
                throw halt(Why.FORMAT);
            Element node = new Element(name);
            for (int i = 0; i < attrs.getLength(); i++) {
                String attr = attrs.getLocalName(i), namespace = attrs.getURI(i), val = attrs.getValue(i);
                // A schema hint is never used to read or validate anything.
                if ("MPD".equals(name) && XSI_NS.equals(namespace) && "schemaLocation".equals(attr)) continue;
                if (!namespace.isEmpty()) throw halt(Why.UNSUPPORTED);
                if (val.length() > MAX_URL) throw halt(Why.LIMIT);
                if ("ProgramInformation".equals(name) && "moreInformationURL".equals(attr)) {
                    if (val.length() > MAX_PROGRAM_URL) throw halt(Why.LIMIT);
                    URI information = BrowserRules.publicFileLink(val);
                    if (information == null) throw halt(Why.UNSUPPORTED);
                    // Syntactic validation only: never resolve, store, render or follow the link.
                    continue;
                }
                node.attributes.put(attr, val);
            }
            if (ancestors.isEmpty()) {
                if (root != null) throw halt(Why.FORMAT);
                root = node;
            } else ancestors.peek().children.add(node);
            ancestors.push(node);
        }

        @Override public void characters(char[] chars, int start, int length) throws SAXException {
            if (!ancestors.isEmpty() && "Title".equals(ancestors.peek().name)) {
                Element title = ancestors.peek();
                if (title.ignoredTextChars + length > MAX_PROGRAM_TEXT) throw halt(Why.LIMIT);
                title.ignoredTextChars += length;
            } else if (ancestors.isEmpty() || !"BaseURL".equals(ancestors.peek().name)) {
                for (int i = start; i < start + length; i++) {
                    if (!Character.isWhitespace(chars[i])) throw halt(Why.FORMAT);
                }
            } else {
                Element node = ancestors.peek();
                if (node.text.length() + length > MAX_URL) throw halt(Why.LIMIT);
                node.text.append(chars, start, length);
            }
        }

        @Override public void endElement(String uri, String name, String qName) { ancestors.pop(); }
        @Override public void processingInstruction(String target, String data) throws SAXException {
            throw halt(Why.UNSUPPORTED);
        }
    }
}
