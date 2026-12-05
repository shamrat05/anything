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
    public static final int MAX_BODY_BYTES = 384 * 1024;
    private static final int MAX_REQUESTS = 256;
    private static final int MAX_RESPONSES = 64;
    private static final int MAX_ROWS = 256;
    private static final int MAX_MANIFEST_SNAPSHOTS = 4;

    public enum Kind { HLS, DASH, DIRECT, SUBTITLE }

    public static final class Row {
        public final Kind kind;
        public final URI address;
        public final String resolution;
        public final String label;
        public final boolean adaptive;
        final long bitsPerSecond;
        final URI master;
        final long verifiedBytes;
        final String mediaMime;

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
            this(kind,address,resolution,label,adaptive,bitsPerSecond,master,-1,"");
        }

        private Row(Kind kind,URI address,String resolution,String label,boolean adaptive,long bitsPerSecond,URI master,
                long verifiedBytes,String mediaMime) {
            this.kind = kind;
            this.address = address;
            this.resolution = resolution;
            this.label = label;
            this.adaptive = adaptive;
            this.bitsPerSecond=bitsPerSecond;
            this.master=master;
            this.verifiedBytes=verifiedBytes;
            this.mediaMime=mediaMime;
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
    private final Set<URI> directProbes = new LinkedHashSet<>();
    private final Set<URI> mediaRequests = new LinkedHashSet<>();
    private final Map<URI,URI> requestOrigins = new LinkedHashMap<>();
    private static final Object REVIEW_FRAME=new Object();
    private final List<ResponseEvidence> responses = new ArrayList<>();
    private final Map<URI,ManifestSnapshot> manifests = new LinkedHashMap<>();
    private static final class ManifestSnapshot {
        final URI origin;
        final byte[] body;
        final boolean master;

        ManifestSnapshot(URI origin,byte[] body,boolean master){this.origin=origin;this.body=body;this.master=master;}
    }
    private long generation;
    private Object activeFrame;
    private URI blobPlaylist;
    private URI activeOrigin;
    private final Map<Object,Integer> frameDurations=new LinkedHashMap<>();
    private final Map<URI,Double> playlistDurations=new LinkedHashMap<>();

    public BrowserMediaEvidence(Predicate<URI> transportPolicy) {
        this.transportPolicy = Objects.requireNonNull(transportPolicy);
    }

    public synchronized long beginNavigation() {
        requests.clear();
        requestOrigins.clear();
        probes.clear();
        directProbes.clear();
        mediaRequests.clear();
        responses.clear();
        manifests.clear();
        activeFrame = null;
        blobPlaylist = null;
        activeOrigin = null;
        frameDurations.clear();
        playlistDurations.clear();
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

    synchronized void rememberMediaGet(long document,URI address){
        if(document!=generation||!allowed(address))return;
        mediaRequests.remove(address);
        mediaRequests.add(address);
        if(mediaRequests.size()>64)mediaRequests.remove(mediaRequests.iterator().next());
    }

    synchronized URI observedReferer(long document,URI address){
        return document==generation?requestOrigins.get(address):null;
    }

    synchronized boolean beginDirectProbe(long document,URI address){
        if(document!=generation||!allowed(address)||!observedDirect(address)||directProbes.size()>=16)return false;
        return directProbes.add(address);
    }

    private boolean observedDirect(URI address){return requests.contains(address)||mediaRequests.contains(address);}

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

    synchronized boolean observeFrameResponse(long document,Object frame,URI request,URI address,
            int status,String mime,String text,URI origin){
        if(!observeResponse(document,frame,request,address,status,mime,text,origin))return false;
        // A snapshot is an exact, independently observed GET from this document. Redirect targets
        // and manifests fetched by native probes cannot seed a reviewed fragment download.
        if(origin!=null&&address.equals(request)&&text!=null&&"#EXTM3U".equals(lines(text)[0].trim())){
            manifests.remove(address);
            boolean master=!responses.get(responses.size()-1).mediaPlaylist;
            manifests.put(address,new ManifestSnapshot(origin,text.getBytes(StandardCharsets.UTF_8),master));
            if(manifests.size()>MAX_MANIFEST_SNAPSHOTS){
                URI discard=manifests.keySet().iterator().next();
                for(Map.Entry<URI,ManifestSnapshot> entry:manifests.entrySet()){
                    if(!entry.getValue().master){discard=entry.getKey();break;}
                }
                manifests.remove(discard);
            }
        }
        return true;
    }

    synchronized byte[] observedManifest(long document,URI address,String origin){
        ManifestSnapshot snapshot=manifests.get(address);
        if(document!=generation||snapshot==null||!("https://"+snapshot.origin.getRawAuthority()).equals(origin))return null;
        return snapshot.body.clone();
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
        if(!Objects.equals(activeFrame,verifiedFrameKey))blobPlaylist=null;
        activeFrame = verifiedFrameKey;
        activeOrigin = verifiedOrigin;
        if(verifiedFrameKey!=null&&seconds>0&&seconds<=86400){
            frameDurations.put(verifiedFrameKey,seconds);
            if(frameDurations.size()>MAX_RESPONSES)frameDurations.remove(frameDurations.keySet().iterator().next());
        }
    }

    synchronized long estimatedBytes(long document,Row row){
        if(document!=generation||row.bitsPerSecond<=0)return -1;
        Double duration=playlistDurations.get(row.address);
        if(duration!=null)return Math.round(row.bitsPerSecond*duration/8);
        for(ResponseEvidence response:responses){
            if(!response.rows.contains(row))continue;
            Integer seconds=frameDurations.get(response.frame);
            if(seconds!=null)return row.bitsPerSecond*seconds/8;
            if(row.master==null)continue;
            for(Row variant:response.rows){
                Double siblingDuration=playlistDurations.get(variant.address);
                if(row.master.equals(variant.master)&&siblingDuration!=null)
                    return Math.round(row.bitsPerSecond*siblingDuration/8);
            }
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
        observeDirectPlayback(document,verifiedFrameKey,address,height,seconds,false);
    }

    synchronized void observeDirectPlayback(long document,Object verifiedFrameKey,URI address,int height,int seconds,
            boolean mp4Response){
        if (document != generation || verifiedFrameKey == null || !verifiedFrameKey.equals(activeFrame)
                || !observedDirect(address) || !allowed(address)
                || !mp4Response&&!address.getRawPath().toLowerCase(Locale.ROOT).endsWith(".mp4")
                || height < 1 || height > 8192) return;
        for(ResponseEvidence response:responses){
            if(verifiedFrameKey.equals(response.frame)&&address.equals(response.address)&&response.rows.size()==1
                    &&response.rows.get(0).kind==Kind.DIRECT&&response.rows.get(0).verifiedBytes>0)return;
        }
        storeDirect(verifiedFrameKey,address,height,seconds,activeOrigin,-1,"video/mp4");
    }

    synchronized boolean recordDirectProbe(long document,Object frame,URI address,URI origin,int height,int seconds,
            String mime,long exactBytes){
        if(document!=generation||frame==null||!directProbes.contains(address)||exactBytes<=0||mime.isEmpty()
                ||!mime.startsWith("audio/")&&(height<1||height>8192))return false;
        storeDirect(frame,address,height,seconds,origin,exactBytes,mime);
        return true;
    }

    private void storeDirect(Object frame,URI address,int height,int seconds,URI origin,long bytes,String mime){
        responses.removeIf(response -> frame.equals(response.frame) && address.equals(response.address)
                &&response.rows.size()==1&&response.rows.get(0).kind==Kind.DIRECT);
        makeResponseRoom();
        Row row = new Row(Kind.DIRECT,address,height>0?height+"p":"",
                seconds>0&&seconds<=86400?Integer.toString(seconds):"",false,0,null,bytes,mime);
        responses.add(new ResponseEvidence(frame,address,origin,Collections.singletonList(row),false));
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
        } else if ("application/dash+xml".equals(type)) {
            accepted = Collections.singletonList(new Row(Kind.DASH, finalAddress, "", ""));
        } else {
            if (text == null || hasProtectedPlaylistTags(text)) return false;
            accepted = parseMaster(finalAddress, text);
            if (!accepted.isEmpty()) {
                accepted.add(0, new Row(Kind.HLS, finalAddress, "", "", true));
            } else if (isMediaPlaylist(text)) {
                accepted = Collections.singletonList(new Row(Kind.HLS, finalAddress, "", ""));
                mediaPlaylist = true;
                double seconds=finiteDuration(text);
                if(seconds>0){
                    playlistDurations.put(finalAddress,seconds);
                    if(playlistDurations.size()>MAX_RESPONSES)playlistDurations.remove(playlistDurations.keySet().iterator().next());
                }
            }
            if (accepted.isEmpty()) return false;
        }
        responses.removeIf(evidence -> verifiedFrameKey.equals(evidence.frame)
                && finalAddress.equals(evidence.address));
        makeResponseRoom();
        responses.add(new ResponseEvidence(verifiedFrameKey, finalAddress, sourceOrigin, accepted, mediaPlaylist));
        return true;
    }

    private void makeResponseRoom(){
        if(responses.size()<MAX_RESPONSES)return;
        // Keep the most recent quality menus when subtitle or rendition requests churn.
        for(int i=0;i<responses.size();i++){
            if(!responses.get(i).rows.get(0).adaptive){
                responses.remove(i);
                return;
            }
        }
        responses.remove(0);
    }

    private static double finiteDuration(String text){
        double seconds=0;
        boolean ended=false;
        for(String raw:lines(text)){
            String line=raw.trim();
            if("#EXT-X-ENDLIST".equals(line))ended=true;
            if(!line.startsWith("#EXTINF:"))continue;
            int comma=line.indexOf(',');
            if(comma<0)return -1;
            try{seconds+=Double.parseDouble(line.substring(8,comma));}
            catch(NumberFormatException invalid){return -1;}
        }
        return ended&&seconds>0&&seconds<=86400?seconds:-1;
    }

    public synchronized List<Row> rows(long document) {
        return rows(document,false);
    }

    synchronized List<Row> reviewRows(long document){
        List<Row> all=rows(document,true);
        if(document!=generation||blobPlaylist==null)return all;
        for(Row row:all){
            if(row.kind!=Kind.HLS||!blobPlaylist.equals(row.address))continue;
            for(ResponseEvidence response:responses){
                if(!Objects.equals(activeFrame,response.frame)||!response.rows.contains(row))continue;
                List<Row> ordered=new ArrayList<>(all);
                ordered.remove(row);
                ordered.add(0,row);
                return Collections.unmodifiableList(ordered);
            }
        }
        return all;
    }

    synchronized void preferBlobPlaylist(long document,Object frame,URI candidate){
        if(document==generation&&frame!=null&&frame.equals(activeFrame))
            blobPlaylist=allowed(candidate)?candidate:null;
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
                + (row.adaptive ? 2 : 0)+(row.verifiedBytes>0?4:0);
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
