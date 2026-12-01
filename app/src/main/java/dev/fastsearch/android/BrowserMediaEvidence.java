package dev.fastsearch.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/** One short-lived evidence store per WebView. It does not perform network requests. */
public final class BrowserMediaEvidence {
    public static final int MAX_BODY_BYTES = 256 * 1024;
    private static final int MAX_REQUESTS = 256;
    private static final int MAX_RESPONSES = 64;
    private static final int MAX_ROWS = 256;

    public enum Kind { HLS, DIRECT, SUBTITLE }

    public static final class Row {
        public final Kind kind;
        public final URI address;
        public final String resolution;
        public final String label;
        public final boolean adaptive;
        final long bitsPerSecond;
        final URI master;

        private Row(Kind kind, URI address, String resolution, String label) {
            this(kind, address, resolution, label, false);
        }

        private Row(Kind kind, URI address, String resolution, String label, boolean adaptive) {
            this(kind,address,resolution,label,adaptive,0);
        }

        private Row(Kind kind,URI address,String resolution,String label,boolean adaptive,long bitsPerSecond) {
            this(kind,address,resolution,label,adaptive,bitsPerSecond,null);
        }

        private Row(Kind kind,URI address,String resolution,String label,boolean adaptive,long bitsPerSecond,URI master) {
            this.kind = kind;
            this.address = address;
            this.resolution = resolution;
            this.label = label;
            this.adaptive = adaptive;
            this.bitsPerSecond=bitsPerSecond;
            this.master=master;
        }
    }

    private static final class ResponseEvidence {
        final Object frame;
        final URI address;
        final URI origin;
        final List<Row> rows;
        final boolean mediaPlaylist;

        ResponseEvidence(Object frame, URI address, URI origin, List<Row> rows, boolean mediaPlaylist) {
            this.frame = frame;
            this.address = address;
            this.origin = origin;
            this.rows = rows;
            this.mediaPlaylist = mediaPlaylist;
        }
    }

    private final Predicate<URI> transportPolicy;
    private final Set<URI> requests = new LinkedHashSet<>();
    private final Set<URI> probes = new LinkedHashSet<>();
    private final Map<URI,URI> requestOrigins = new LinkedHashMap<>();
    private static final Object REVIEW_FRAME=new Object();
    private final List<ResponseEvidence> responses = new ArrayList<>();
    private long generation;
    private Object activeFrame;
    private URI activeOrigin;
    private int durationSeconds;

    public BrowserMediaEvidence(Predicate<URI> transportPolicy) {
        this.transportPolicy = Objects.requireNonNull(transportPolicy);
    }

    public synchronized long beginNavigation() {
        requests.clear();
        requestOrigins.clear();
        probes.clear();
        responses.clear();
        activeFrame = null;
        activeOrigin = null;
        durationSeconds=0;
        return ++generation;
    }

    /** Call only after the normal browser policy has accepted this subresource GET. */
    public synchronized void rememberAllowedGet(long document, URI address) {
        rememberAllowedGet(document,address,null);
    }

    synchronized void rememberAllowedGet(long document,URI address,URI origin){
        if (document != generation || !allowed(address)) return;
        if(origin!=null)requestOrigins.put(address,origin);
        if (requests.add(address) && requests.size() > MAX_REQUESTS) {
            URI oldest=requests.iterator().next();
            requests.remove(oldest);
            requestOrigins.remove(oldest);
        }
    }

    synchronized Map<URI,URI> pendingPlaylistReview(long document,URI topOrigin){
        Map<URI,URI> result=new LinkedHashMap<>();
        if(document!=generation)return result;
        for(URI address:observedResources(document)){
            if(!address.getRawPath().toLowerCase(Locale.ROOT).endsWith(".m3u8"))continue;
            boolean known=false;
            for(ResponseEvidence response:responses)if(address.equals(response.address)){known=true;break;}
            if(!known)result.put(address,requestOrigins.getOrDefault(address,topOrigin));
            if(result.size()==4)break;
        }
        return result;
    }

    synchronized boolean addReviewedPlaylist(long document,URI request,URI finalAddress,String text,URI origin){
        return observeResponse(document,REVIEW_FRAME,request,finalAddress,200,"application/vnd.apple.mpegurl",text,origin);
    }

    /** The frame key must come from the host's verified frame binding, not message JSON. */
    public synchronized void setActiveFrame(long document, Object verifiedFrameKey) {
        setActiveFrame(document, verifiedFrameKey, null);
    }

    public synchronized void setActiveFrame(long document, Object verifiedFrameKey, URI verifiedOrigin) {
        setActiveFrame(document,verifiedFrameKey,verifiedOrigin,0);
    }

    synchronized void setActiveFrame(long document,Object verifiedFrameKey,URI verifiedOrigin,int seconds){
        if (document != generation) return;
        activeFrame = verifiedFrameKey;
        activeOrigin = verifiedOrigin;
        durationSeconds=seconds>0&&seconds<=86400?seconds:0;
    }

    synchronized long estimatedBytes(long document,Row row){
        if(document!=generation||durationSeconds<=0||row.bitsPerSecond<=0)return -1;
        for(ResponseEvidence response:responses){
            if(response.rows.contains(row)&&activeFrame!=null&&activeFrame.equals(response.frame))
                return row.bitsPerSecond*durationSeconds/8;
        }
        return -1;
    }

    public synchronized URI activeOrigin(long document) {
        return document == generation ? activeOrigin : null;
    }

    synchronized boolean beginPlaylistProbe(long document,Object frame,URI address){
        if(document!=generation||frame==null||!frame.equals(activeFrame)||!allowed(address)
                ||!requests.contains(address)||probes.size()>=6)return false;
        for(ResponseEvidence response:responses){
            if(frame.equals(response.frame)&&address.equals(response.address))return false;
        }
        return probes.add(address);
    }

    synchronized boolean beginObservedPlaylistProbe(long document,URI address){
        if(document!=generation||!allowed(address)||!requests.contains(address)||probes.size()>=6)return false;
        for(ResponseEvidence response:responses)if(address.equals(response.address))return false;
        return probes.add(address);
    }

    synchronized boolean isActiveFrame(long document,Object frame){
        return document==generation&&frame!=null&&frame.equals(activeFrame);
    }

    synchronized List<URI> observedResources(long document){
        if(document!=generation)return Collections.emptyList();
        List<URI> result=new ArrayList<>(requests);
        Collections.reverse(result);
        return result;
    }

    public synchronized void observeDirectPlayback(long document, Object verifiedFrameKey, URI address, int height, int seconds) {
        if (document != generation || verifiedFrameKey == null || !verifiedFrameKey.equals(activeFrame)
                || !requests.contains(address) || !allowed(address)
                || !address.getRawPath().toLowerCase(Locale.ROOT).endsWith(".mp4")
                || height < 1 || height > 8192) return;
        responses.removeIf(response -> verifiedFrameKey.equals(response.frame) && address.equals(response.address));
        if (responses.size() == MAX_RESPONSES) responses.remove(0);
        Row row = new Row(Kind.DIRECT, address, height + "p",
                seconds > 0 && seconds <= 86400 ? Integer.toString(seconds) : "");
        responses.add(new ResponseEvidence(verifiedFrameKey, address, activeOrigin, Collections.singletonList(row), false));
    }

    /**
     * Record an allowed response already observed in WebView. Supply the initial request
     * URI only when independently correlated to this final response by the host.
     */
    public synchronized boolean observeResponse(long document, Object verifiedFrameKey,
            URI requestAddress, URI finalAddress, int status, String mime, String text) {
        return observeResponse(document,verifiedFrameKey,requestAddress,finalAddress,status,mime,text,null);
    }

    synchronized boolean observeResponse(long document,Object verifiedFrameKey,URI requestAddress,
            URI finalAddress,int status,String mime,String text,URI sourceOrigin){
        if (document != generation || verifiedFrameKey == null || status != 200
                || !requests.contains(requestAddress) || !allowed(finalAddress)) return false;
        if (text != null && (text.length() > MAX_BODY_BYTES
                || text.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES)) return false;

        String type = mime == null ? "" : mime.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        String path = finalAddress.getPath().toLowerCase(Locale.ROOT);
        List<Row> accepted;
        boolean mediaPlaylist = false;
        if (path.endsWith(".vtt") || "text/vtt".equals(type)) {
            if (text != null && !text.matches("(?s)\\A\\uFEFF?WEBVTT(?:[ \\t\\r\\n].*)?\\z")) return false;
            accepted = Collections.singletonList(new Row(Kind.SUBTITLE, finalAddress, "", ""));
        } else {
            if (text == null || hasProtectedPlaylistTags(text)) return false;
            accepted = parseMaster(finalAddress, text);
            if (!accepted.isEmpty()) {
                accepted.add(0, new Row(Kind.HLS, finalAddress, "", "", true));
            } else if (isMediaPlaylist(text)) {
                accepted = Collections.singletonList(new Row(Kind.HLS, finalAddress, "", ""));
                mediaPlaylist = true;
            }
            if (accepted.isEmpty()) return false;
        }
        responses.removeIf(evidence -> verifiedFrameKey.equals(evidence.frame)
                && finalAddress.equals(evidence.address));
        if (responses.size() == MAX_RESPONSES) responses.remove(0);
        responses.add(new ResponseEvidence(verifiedFrameKey, finalAddress, sourceOrigin, accepted, mediaPlaylist));
        return true;
    }

    public synchronized List<Row> rows(long document) {
        return rows(document,false);
    }

    synchronized List<Row> reviewRows(long document){
        return rows(document,true);
    }

    synchronized URI originForRow(long document,Row row){
        if(document!=generation)return null;
        for(ResponseEvidence response:responses){
            if(response.rows.contains(row))return response.origin==null?activeOrigin:response.origin;
        }
        return activeOrigin;
    }

    private List<Row> rows(long document,boolean includePreloaded){
        if(document!=generation||activeFrame==null&&!includePreloaded)return Collections.emptyList();
        LinkedHashMap<String, Row> result = new LinkedHashMap<>();
        // Master-derived metadata takes precedence over a bare variant observation.
        for (boolean mediaPlaylist : new boolean[]{false, true}) {
            for (ResponseEvidence evidence : responses) {
                if((!includePreloaded&&!activeFrame.equals(evidence.frame))||evidence.mediaPlaylist!=mediaPlaylist)continue;
                for (Row row : evidence.rows) {
                    if(activeFrame==null&&row.kind==Kind.DIRECT)continue;
                    String key = row.kind.name() + "|" + row.address.toASCIIString();
                    Row existing = result.get(key);
                    if ((existing == null && result.size() < MAX_ROWS)
                            || (existing != null && quality(row) > quality(existing))) {
                        result.put(key, row);
                    }
                }
            }
        }
        List<Row> ordered = new ArrayList<>(result.values());
        ordered.sort((first, second) -> first.kind.compareTo(second.kind));
        return Collections.unmodifiableList(ordered);
    }

    private boolean allowed(URI address) {
        return address != null && "https".equalsIgnoreCase(address.getScheme())
                && address.getHost() != null && address.getRawUserInfo() == null
                && address.getRawFragment() == null && transportPolicy.test(address);
    }

    private static int quality(Row row) {
        return (row.resolution.isEmpty() ? 0 : 1) + (row.label.isEmpty() ? 0 : 1)
                + (row.adaptive ? 2 : 0);
    }

    private List<Row> parseMaster(URI base, String text) {
        String[] lines = lines(text);
        if (!"#EXTM3U".equals(lines[0].trim())) return Collections.emptyList();
        List<Row> rows = new ArrayList<>();
        Map<String, String> variant = null;
        boolean hasVariant = false;
        for (int i = 1; i < lines.length && rows.size() < MAX_ROWS; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            if (variant != null) {
                if (line.startsWith("#")) return Collections.emptyList();
                URI address = resolve(base, line);
                if (address != null) {
                    String resolution = variant.get("RESOLUTION");
                    if (resolution == null || !resolution.matches("[0-9]+x[0-9]+")) resolution = "";
                    String bitrate=variant.get("AVERAGE-BANDWIDTH");
                    if(bitrate==null)bitrate=variant.get("BANDWIDTH");
                    long bits=bitrate.matches("[1-9][0-9]{0,9}")?Long.parseLong(bitrate):0;
                    rows.add(new Row(Kind.HLS,address,resolution,"",false,bits,base));
                    hasVariant = true;
                }
                variant = null;
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                variant = attributes(line.substring("#EXT-X-STREAM-INF:".length()));
                String bandwidth = variant.get("BANDWIDTH");
                if (bandwidth == null || !bandwidth.matches("[1-9][0-9]*"))
                    return Collections.emptyList();
            } else if (line.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> attrs = attributes(line.substring("#EXT-X-MEDIA:".length()));
                if ("SUBTITLES".equals(attrs.get("TYPE"))) {
                    URI address = resolve(base, attrs.get("URI"));
                    String label = attrs.containsKey("NAME") ? attrs.get("NAME") : attrs.get("LANGUAGE");
                    if (address != null) rows.add(new Row(Kind.SUBTITLE, address, "", label == null ? "" : label));
                }
            } else if (line.startsWith("#EXTINF:") || !line.startsWith("#")) {
                return Collections.emptyList();
            }
        }
        return hasVariant && variant == null ? rows : Collections.emptyList();
    }

    private static boolean isMediaPlaylist(String text) {
        String[] lines = lines(text);
        if (!"#EXTM3U".equals(lines[0].trim())) return false;
        boolean duration = false;
        boolean segment = false;
        boolean targetDuration = false;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.startsWith("#EXT-X-STREAM-INF:")) return false;
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = line.substring("#EXT-X-TARGETDURATION:".length()).matches("[1-9][0-9]*");
            } else if (line.startsWith("#EXTINF:")) {
                duration = line.substring("#EXTINF:".length()).matches("[0-9]+(?:\\.[0-9]+)?,.*");
            } else if (!line.isEmpty() && !line.startsWith("#")) {
                if (!duration) return false;
                segment = true;
                duration = false;
            }
        }
        return targetDuration && segment && !duration;
    }

    private URI resolve(URI base, String value) {
        if (value == null) return null;
        try {
            URI resolved = base.resolve(URI.create(value));
            return allowed(resolved) ? resolved : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String[] lines(String text) {
        return (text.startsWith("\uFEFF") ? text.substring(1) : text).split("\\r?\\n", -1);
    }

    private static boolean hasProtectedPlaylistTags(String text) {
        for (String raw : lines(text)) {
            String line = raw.trim();
            if (line.startsWith("#EXT-X-SESSION-KEY:")) return true;
            if (line.startsWith("#EXT-X-KEY:")
                    && !"NONE".equals(attributes(line.substring("#EXT-X-KEY:".length())).get("METHOD"))) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> attributes(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        int begin = 0;
        boolean quoted = false;
        for (int i = 0; i <= text.length(); i++) {
            if (i < text.length() && text.charAt(i) == '"') quoted = !quoted;
            if (i < text.length() && (quoted || text.charAt(i) != ',')) continue;
            if (quoted) return Collections.emptyMap();
            String field = text.substring(begin, i).trim();
            int split = field.indexOf('=');
            if (split < 1) return Collections.emptyMap();
            String value = field.substring(split + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                value = value.substring(1, value.length() - 1);
            if (result.put(field.substring(0, split).trim(), value) != null)
                return Collections.emptyMap();
            begin = i + 1;
        }
        return result;
    }
}
