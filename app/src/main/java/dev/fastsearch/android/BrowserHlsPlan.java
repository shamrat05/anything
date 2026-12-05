package dev.fastsearch.android;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline planner for a deliberately small subset of public HLS. Never resolves DNS, makes a
 * request, or creates a file. A validated plan is not transport verification or download consent.
 */
final class BrowserHlsPlan {
    static final int MAX_PLAYLIST_BYTES=384*1024, MAX_SEGMENTS=1024, MAX_VARIANTS=16;
    private static final int MAX_CAPTURED_SEGMENTS=8192, MAX_LINE=2048;
    private static final long SECOND=1_000_000L, MAX_DURATION_US=2*60*60*SECOND;
    private static final long MAX_CAPTURED_FMP4_DURATION_US=8*60*60*SECOND;
    private static final String ALLOWED_PATH="[-A-Za-z0-9._~/]+";
    private static final String CAPTURED_PATH="[-A-Za-z0-9._~!$&'()*+,=:@/]+";

    static final String CAPTURED_FMP4_PUBLIC_ONLY =
            "This fragmented HLS playlist cannot be saved from the captured stream. Use a directly accessible public playlist you are allowed to save.";

    enum Why { ADDRESS, FORMAT, UNSUPPORTED, PROTECTED, LIVE, LIMIT }
    static final class Rejected extends Exception {
        private static final long serialVersionUID=1L;
        final Why reason;
        final String detail;
        private Rejected(Why why){this(why,"");}
        Rejected(Why why,String detail){super(why.name());reason=why;this.detail=detail;}
    }

    static final class Variant {
        final URI uri;
        final long bandwidth;
        final int width,height;
        final String audioGroup,codecs;
        private Variant(URI uri,long bandwidth,int width,int height,String audioGroup,String codecs) {
            this.uri=uri;this.bandwidth=bandwidth;this.width=width;this.height=height;
            this.audioGroup=audioGroup;this.codecs=codecs;
        }
    }

    private static final class AudioRendition {
        final URI address;
        final boolean preferred;
        AudioRendition(URI address,boolean preferred){this.address=address;this.preferred=preferred;}
    }

    static final class Segment {
        final URI uri;
        final long durationUs;
        private Segment(URI uri,long durationUs){this.uri=uri;this.durationUs=durationUs;}
    }

    static final class Playlist {
        final URI uri;
        final List<Variant> variants;
        final List<Segment> segments;
        final long durationUs;
        final boolean captured;
        private final Map<String,AudioRendition> audioGroups;
        final byte[] manifest;
        final Playlist audio;
        final URI initialization;
        private Playlist(URI uri,List<Variant> variants,List<Segment> segments,long durationUs,boolean captured,
                Map<String,AudioRendition> audioGroups,Playlist audio,byte[] manifest,URI initialization) {
            this.uri=uri;
            this.variants=Collections.unmodifiableList(new ArrayList<>(variants));
            this.segments=Collections.unmodifiableList(new ArrayList<>(segments));
            this.durationUs=durationUs;
            this.captured=captured;
            this.audioGroups=Collections.unmodifiableMap(new HashMap<>(audioGroups));
            this.audio=audio;
            this.initialization=initialization;
            this.manifest=manifest.clone();
        }
        boolean isMaster(){return !variants.isEmpty();}
        boolean fragmented(){return initialization!=null;}
        Variant variantAt(URI address){
            for(Variant variant:variants)if(variant.uri.equals(address))return variant;
            return null;
        }
        URI audioAddress(Variant chosen){
            AudioRendition selected=audioGroups.get(chosen.audioGroup);
            return selected==null?null:selected.address;
        }
        Playlist withAudio(Playlist audio)throws Rejected{
            if(audio==null||audio.isMaster()||Math.abs(durationUs-audio.durationUs)>5*SECOND)
                throw new Rejected(Why.UNSUPPORTED,"The separate audio duration did not match the video.");
            if(fragmented()!=audio.fragmented()||fragmented()&&(captured!=audio.captured||audio.audio!=null
                    ||!uri.getHost().equals(audio.uri.getHost())||uri.equals(audio.uri)
                    ||Math.abs(durationUs-audio.durationUs)>250_000L))
                throw new Rejected(Why.UNSUPPORTED,"The separate audio format or origin did not match the video.");
            return new Playlist(uri,variants,segments,durationUs,captured,audioGroups,audio,manifest,initialization);
        }
    }

    private BrowserHlsPlan(){}

    /** Known-looking public playlist address, not proof of an eligible playlist or server. */
    static URI candidate(String text){return publicPath(text,".m3u8");}

    static final class PublicRetry {
        final URI entry, quality;
        private PublicRetry(URI entry, URI quality) {this.entry=entry;this.quality=quality;}
    }

    /** An explicit public retry must use the original canonical, credential-free URL(s). */
    static PublicRetry publicRetry(URI selected,Playlist capturedMaster,Variant chosen){
        if(selected==null||!selected.equals(candidate(selected.toASCIIString())))return null;
        if(capturedMaster==null)return chosen==null?new PublicRetry(selected,null):null;
        if(!capturedMaster.captured||!capturedMaster.isMaster()||chosen==null
                ||!capturedMaster.variants.contains(chosen)||!selected.equals(chosen.uri)
                ||!capturedMaster.uri.equals(candidate(capturedMaster.uri.toASCIIString()))
                ||!capturedMaster.uri.getHost().equals(selected.getHost()))return null;
        return new PublicRetry(capturedMaster.uri,selected);
    }

    static boolean isTransportAddress(URI uri){
        return uri!=null&&(uri.equals(candidate(uri.toASCIIString()))||uri.equals(publicPath(uri.toASCIIString(),".ts"))
                ||uri.equals(publicPath(uri.toASCIIString(),".m4s"))||uri.equals(publicPath(uri.toASCIIString(),".mp4")));
    }

    static Playlist parseEntry(URI providedAddress,byte[] content)throws Rejected {
        return parseEntry(providedAddress,content,false);
    }

    static Playlist parseEntry(URI providedAddress,byte[] content,boolean captured)throws Rejected {
        return parseEntry(providedAddress,content,captured,false);
    }

    static Playlist parseEntry(URI providedAddress,byte[] content,boolean captured,boolean reviewedCapture)throws Rejected {
        URI approved=entryAddress(providedAddress,captured);
        if(approved==null)throw new Rejected(Why.ADDRESS);
        return parse(approved,content,true,captured,reviewedCapture);
    }

    static Playlist observedMaster(URI address,byte[] response,URI selected){
        if(response==null)return null;
        try{
            Playlist master=parseEntry(address,response,true);
            return master.variantAt(selected)==null?null:master;
        }catch(Rejected invalid){return null;}
    }

    /** One explicitly chosen URI from this master; never recurse through arbitrary masters. */
    static Playlist parseVariant(Playlist master,Variant chosen,byte[] content)throws Rejected {
        return parseVariant(master,chosen,chosen==null?null:chosen.uri,content);
    }

    static Playlist parseVariant(Playlist master,Variant chosen,URI resolved,byte[] content)throws Rejected {
        return parseVariant(master,chosen,resolved,content,false);
    }

    static Playlist parseVariant(Playlist master,Variant chosen,URI resolved,byte[] content,
            boolean reviewedCapture)throws Rejected {
        if(master==null||chosen==null||!master.variants.contains(chosen))throw new Rejected(Why.ADDRESS);
        URI approved=master.captured?capturedAddress(resolved):chosen.uri.equals(resolved)?chosen.uri:null;
        if(approved==null)throw new Rejected(Why.ADDRESS);
        Playlist selected=parse(approved,content,false,master.captured,reviewedCapture);
        if(selected.fragmented()&&master.captured&&(!chosen.uri.equals(resolved)
                ||!sameCanonicalPlaylistOrigin(master.uri,resolved)
                ||chosen.audioGroup!=null&&!sameCanonicalPlaylistOrigin(resolved,master.audioAddress(chosen))))
            throw new Rejected(Why.ADDRESS,"Captured tracks must use the reviewed origin without redirects.");
        if(selected.fragmented()&&chosen.codecs!=null){
            boolean video=false,audio=false;
            for(String codec:chosen.codecs.toLowerCase(Locale.ROOT).split(",",-1)){
                if(codec.matches("avc1(?:\\.[a-f0-9]{6})?")&&!video)video=true;
                else if("mp4a.40.2".equals(codec)&&!audio)audio=true;
                else throw new Rejected(Why.UNSUPPORTED,"This fragmented HLS quality advertises an unsupported codec.");
            }
            if(!video||audio&&chosen.audioGroup==null&&!master.captured)
                throw new Rejected(Why.UNSUPPORTED,"This fragmented HLS quality does not declare separately reviewable AVC video and AAC audio.");
        }
        return selected;
    }

    private static Playlist parse(URI playlist,byte[] content,boolean masterAllowed,boolean captured,boolean reviewedCapture)throws Rejected {
        if(content==null||content.length==0)throw new Rejected(Why.FORMAT);
        if(content.length>MAX_PLAYLIST_BYTES)throw new Rejected(Why.LIMIT);
        final String text;
        try {
            text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        } catch(CharacterCodingException invalid){throw new Rejected(Why.FORMAT);}
        // UTF-8, no BOM; reject bare CR and controls (including Unicode directional controls).
        if(text.startsWith("\uFEFF")||text.codePoints().anyMatch(cp->cp!='\r'&&cp!='\n'
                &&(Character.isISOControl(cp)||Character.getType(cp)==Character.FORMAT)))
            throw new Rejected(Why.FORMAT);
        String clean=text.replace("\r\n","\n");
        if(clean.indexOf('\r')>=0)throw new Rejected(Why.FORMAT);
        String[] lines=clean.split("\n",-1);
        int maxSegments=captured?MAX_CAPTURED_SEGMENTS:MAX_SEGMENTS;
        if(lines.length>2*maxSegments+16)throw new Rejected(Why.LIMIT);
        if(!"#EXTM3U".equals(lines[0]))throw new Rejected(Why.FORMAT);

        List<Variant> variants=new ArrayList<>();
        List<Segment> segments=new ArrayList<>();
        Map<String,AudioRendition> audioGroups=new HashMap<>();
        Set<URI> locations=new HashSet<>();
        Map<String,String> nextVariant=null;
        URI initialization=null;
        long duration=0,total=0;
        int target=0;
        boolean end=false,sequence=false,version=false,playlistType=false,independent=false,mediaKeyTag=false;
        boolean cacheTag=false;
        for(int i=1;i<lines.length;i++){
            String line=lines[i];
            if(line.length()>MAX_LINE)throw new Rejected(Why.LIMIT);
            if(line.isEmpty()||(line.startsWith("#")&&!line.startsWith("#EXT")))continue;
            if(line.startsWith("#EXT-X-ALLOW-CACHE:")){
                if(cacheTag)throw new Rejected(Why.FORMAT);
                cacheTag=true;
                if(line.equals("#EXT-X-ALLOW-CACHE:NO"))throw new Rejected(Why.UNSUPPORTED,
                        "This playlist says not to save media for offline replay (EXT-X-ALLOW-CACHE:NO).");
                if(!line.equals("#EXT-X-ALLOW-CACHE:YES"))throw new Rejected(Why.FORMAT);
                continue;
            }
            if(end)throw new Rejected(Why.FORMAT);
            // This timestamp describes the next segment; it does not change its media bytes.
            if(line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")&&captured&&nextVariant==null&&variants.isEmpty()){
                String time=line.substring("#EXT-X-PROGRAM-DATE-TIME:".length());
                try{java.time.OffsetDateTime.parse(time);}
                catch(java.time.format.DateTimeParseException invalid){throw new Rejected(Why.FORMAT);}
                continue;
            }
            if(nextVariant!=null){
                if(line.startsWith("#"))throw new Rejected(Why.FORMAT);
                if(variants.size()>=MAX_VARIANTS)throw new Rejected(Why.LIMIT);
                URI uri=resolve(playlist,line,".m3u8",captured);
                if(uri.equals(playlist)||!locations.add(uri))throw new Rejected(Why.FORMAT);
                variants.add(variant(nextVariant,uri,captured));
                nextVariant=null;
                continue;
            }
            if(duration!=0){
                if(line.startsWith("#"))throw unsupportedTag(line);
                if(target==0)throw new Rejected(Why.FORMAT);
                long durationLimit=!captured?MAX_DURATION_US:
                        initialization==null?Long.MAX_VALUE:MAX_CAPTURED_FMP4_DURATION_US;
                if(segments.size()>=maxSegments||total+duration>durationLimit)
                    throw new Rejected(Why.LIMIT);
                if((duration+SECOND/2)/SECOND>target)throw new Rejected(Why.FORMAT);
                URI uri=initialization==null?resolve(playlist,line,".ts",captured):fragment(playlist,line,false,captured);
                if(initialization!=null&&initialization.equals(uri))throw new Rejected(Why.FORMAT);
                if(!locations.add(uri))throw new Rejected(Why.UNSUPPORTED,"The playlist reuses a segment URL. Repeated or byte-range segments are not supported.");
                segments.add(new Segment(uri,duration));total+=duration;duration=0;
                continue;
            }
            if(!line.startsWith("#"))throw new Rejected(Why.FORMAT);
            if(masterAllowed&&target==0&&line.startsWith("#EXT-X-MEDIA:")){
                Map<String,String> rendition=attributes(line.substring("#EXT-X-MEDIA:".length()));
                String type=rendition.get("TYPE");
                if("AUDIO".equals(type)){
                    String group=quoted(rendition.get("GROUP-ID"));
                    if(group==null||group.length()>120||audioGroups.size()>=32&&!audioGroups.containsKey(group))
                        throw new Rejected(Why.FORMAT);
                    String location=quoted(rendition.get("URI"));
                    if(!captured)validatePublicAudio(rendition,location,audioGroups.containsKey(group));
                    URI uri=location==null?null:resolve(playlist,location,".m3u8",captured);
                    boolean preferred="YES".equals(rendition.get("DEFAULT"));
                    AudioRendition existing=audioGroups.get(group);
                    if(existing==null||preferred&&!existing.preferred)
                        audioGroups.put(group,new AudioRendition(uri,preferred));
                }else if(!captured||!"SUBTITLES".equals(type)&&!"CLOSED-CAPTIONS".equals(type))throw unsupportedTag(line);
                continue;
            }
            if(line.startsWith("#EXT-X-KEY:")||line.startsWith("#EXT-X-SESSION-KEY:")){
                if(line.equals("#EXT-X-KEY:METHOD=NONE")&&variants.isEmpty()){
                    mediaKeyTag=true;
                    continue;
                }
                throw new Rejected(Why.PROTECTED);
            }
            if(line.startsWith("#EXT-X-MAP:")&&(!captured||reviewedCapture)){
                if(captured&&!canonicalPlaylistAddress(playlist))
                    throw new Rejected(Why.ADDRESS,"Captured fragmented HLS requires a canonical playlist without a query.");
                if(initialization!=null||!variants.isEmpty()||!segments.isEmpty()||!audioGroups.isEmpty())
                    throw new Rejected(Why.UNSUPPORTED,"This fragmented HLS playlist changes its initialization.");
                Map<String,String> map=attributes(line.substring("#EXT-X-MAP:".length()));
                String location=quoted(map.get("URI"));
                if(map.size()!=1||location==null)
                    throw new Rejected(Why.UNSUPPORTED,"HLS initialization byte ranges are not supported.");
                initialization=fragment(playlist,location,true,captured);
            }else if(line.startsWith("#EXT-X-STREAM-INF:")){
                if(!masterAllowed)throw new Rejected(Why.UNSUPPORTED,"The selected quality points to another quality list, not a media playlist.");
                if(!segments.isEmpty()||target!=0||sequence||playlistType||mediaKeyTag||initialization!=null)
                    throw new Rejected(Why.FORMAT);
                nextVariant=attributes(line.substring("#EXT-X-STREAM-INF:".length()));
            }else if(line.startsWith("#EXTINF:")){
                if(!variants.isEmpty())throw new Rejected(Why.FORMAT);
                int comma=line.indexOf(',');
                if(comma<8)throw new Rejected(Why.FORMAT);
                duration=micros(line.substring(8,comma));
            }else if(line.startsWith("#EXT-X-TARGETDURATION:")){
                if(target!=0||!variants.isEmpty()||!segments.isEmpty())throw new Rejected(Why.FORMAT);
                target=(int)positive(line.substring("#EXT-X-TARGETDURATION:".length()),120);
            }else if(line.startsWith("#EXT-X-MEDIA-SEQUENCE:")){
                if(sequence||!variants.isEmpty()||!segments.isEmpty())throw new Rejected(Why.FORMAT);
                number(line.substring("#EXT-X-MEDIA-SEQUENCE:".length()),Long.MAX_VALUE);
                sequence=true;
            }else if(line.startsWith("#EXT-X-PLAYLIST-TYPE:")){
                if(playlistType||!variants.isEmpty()||!segments.isEmpty())throw new Rejected(Why.FORMAT);
                if(line.equals("#EXT-X-PLAYLIST-TYPE:EVENT"))throw new Rejected(Why.LIVE);
                if(!line.equals("#EXT-X-PLAYLIST-TYPE:VOD"))throw new Rejected(Why.FORMAT);
                playlistType=true;
            }else if(line.startsWith("#EXT-X-VERSION:")){
                if(version)throw new Rejected(Why.FORMAT);
                positive(line.substring("#EXT-X-VERSION:".length()),7);
                version=true;
            }else if(line.equals("#EXT-X-INDEPENDENT-SEGMENTS")){
                if(independent)throw new Rejected(Why.FORMAT);
                independent=true;
            }else if(line.equals("#EXT-X-ENDLIST")){
                if(!variants.isEmpty())throw new Rejected(Why.FORMAT);
                end=true;
            }else if(line.startsWith("#EXT")){
                throw unsupportedTag(line);
            }
        }
        if(nextVariant!=null||duration!=0)throw new Rejected(Why.FORMAT);
        if(!variants.isEmpty()){
            for(Variant selected:variants)
                if(selected.audioGroup!=null&&!audioGroups.containsKey(selected.audioGroup))
                    throw new Rejected(captured?Why.FORMAT:Why.UNSUPPORTED,"The quality refers to an undeclared audio track.");
            return new Playlist(playlist,variants,segments,0,captured,audioGroups,null,content,null);
        }
        if(!captured&&!audioGroups.isEmpty())throw new Rejected(Why.UNSUPPORTED,"Audio declarations require a public quality list.");
        if(segments.isEmpty()||target==0)throw new Rejected(Why.FORMAT);
        if(!end)throw new Rejected(Why.LIVE);
        return new Playlist(playlist,variants,segments,total,captured,Collections.emptyMap(),null,content,initialization);
    }

    private static Rejected unsupportedTag(String line){
        if(line.startsWith("#EXT-X-MAP:"))return new Rejected(Why.UNSUPPORTED,CAPTURED_FMP4_PUBLIC_ONLY);
        if(line.startsWith("#EXT-X-BYTERANGE:"))return new Rejected(Why.UNSUPPORTED,
                "This playlist references byte ranges inside shared files. This download mode is not supported yet.");
        if(line.startsWith("#EXT-X-DISCONTINUITY"))return new Rejected(Why.UNSUPPORTED,
                "This playlist has a stream discontinuity. It cannot be joined safely by the current downloader.");
        if(line.startsWith("#EXT-X-MEDIA:"))return new Rejected(Why.UNSUPPORTED,
                "This playlist declares separate tracks. The current downloader requires a self-contained video quality.");
        if(line.startsWith("#EXT-X-KEY:")||line.startsWith("#EXT-X-SESSION-KEY:"))
            return new Rejected(Why.PROTECTED);
        if(line.startsWith("#EXT-X-PART")||line.startsWith("#EXT-X-SKIP:")||line.startsWith("#EXT-X-PRELOAD-HINT:"))
            return new Rejected(Why.UNSUPPORTED,"This playlist uses low-latency partial segments, which are not supported for saving.");
        // Expose only the bounded tag name, never the colon-separated attributes or a URI.
        int colon=line.indexOf(':');
        String tag=colon<0?line:line.substring(0,colon);
        if(tag.matches("#EXT[A-Z0-9-]{1,40}"))
            return new Rejected(Why.UNSUPPORTED,"Unsupported HLS tag: "+tag+".");
        return new Rejected(Why.UNSUPPORTED,"The playlist has an unrecognizable instruction.");
    }

    private static void validatePublicAudio(Map<String,String> rendition,String location,boolean duplicate)throws Rejected{
        if(location==null||duplicate)throw new Rejected(Why.UNSUPPORTED,
                "Choose a public fragmented HLS quality with one separate audio rendition.");
        for(String key:rendition.keySet())switch(key){
            case "TYPE":case "GROUP-ID":case "URI":break;
            case "NAME":
                String name=quoted(rendition.get(key));
                if(name==null||name.length()>120)throw new Rejected(Why.FORMAT);
                break;
            case "LANGUAGE":
                String language=quoted(rendition.get(key));
                if(language==null||!language.matches("[A-Za-z0-9-]{1,35}"))throw new Rejected(Why.FORMAT);
                break;
            case "DEFAULT":case "AUTOSELECT":
                String value=rendition.get(key);
                if(!"YES".equals(value)&&!"NO".equals(value))throw new Rejected(Why.FORMAT);
                break;
            case "CHANNELS":
                String channels=quoted(rendition.get(key));
                if(!"1".equals(channels)&&!"2".equals(channels))throw new Rejected(Why.UNSUPPORTED);
                break;
            default:throw new Rejected(Why.UNSUPPORTED,"The public audio rendition uses unsupported metadata.");
        }
        if(!rendition.containsKey("NAME"))throw new Rejected(Why.FORMAT);
    }

    private static Variant variant(Map<String,String> attrs,URI uri,boolean captured)throws Rejected {
        for(String key:attrs.keySet())switch(key){
            case "BANDWIDTH":case "AVERAGE-BANDWIDTH":case "RESOLUTION":
            case "CODECS":case "FRAME-RATE":case "CLOSED-CAPTIONS":break;
            case "PROGRAM-ID":
                // Legacy HLS quality lists may still carry this numeric identifier.
                number(attrs.get(key),Long.MAX_VALUE);
                break;
            case "NAME":if(captured)break;
                throw new Rejected(Why.UNSUPPORTED,"The quality list uses unsupported variant metadata.");
            case "AUDIO":break;
            case "SUBTITLES":if(captured)break;
                throw new Rejected(Why.UNSUPPORTED,"This video quality references separate tracks.");
            case "VIDEO":
                throw new Rejected(Why.UNSUPPORTED,"This video quality references separate tracks. The current downloader requires a self-contained quality.");
            default:throw new Rejected(Why.UNSUPPORTED,"The quality list uses unsupported variant metadata.");
        }
        String captions=attrs.get("CLOSED-CAPTIONS");
        if(captions!=null&&!"NONE".equals(captions)&&!captured)throw new Rejected(Why.UNSUPPORTED);
        long band=positive(attrs.get("BANDWIDTH"),1_000_000_000L);
        if(attrs.containsKey("AVERAGE-BANDWIDTH"))positive(attrs.get("AVERAGE-BANDWIDTH"),1_000_000_000L);
        if(attrs.containsKey("CODECS")&&!attrs.get("CODECS").matches("\"[A-Za-z0-9.,_-]{1,200}\""))
            throw new Rejected(Why.FORMAT);
        if(attrs.containsKey("FRAME-RATE")&&!attrs.get("FRAME-RATE").matches("[1-9][0-9]{0,2}(\\.[0-9]{1,3})?"))
            throw new Rejected(Why.FORMAT);
        String size=attrs.get("RESOLUTION");
        String audioGroup=quoted(attrs.get("AUDIO"));
        if(attrs.containsKey("AUDIO")&&audioGroup==null)throw new Rejected(Why.FORMAT);
        String codecs=quoted(attrs.get("CODECS"));
        if(size==null)return new Variant(uri,band,0,0,audioGroup,codecs);
        if(!size.matches("[0-9]{1,4}x[0-9]{1,4}"))throw new Rejected(Why.FORMAT);
        int x=size.indexOf('x');
        return new Variant(uri,band,(int)positive(size.substring(0,x),8192),(int)positive(size.substring(x+1),8192),audioGroup,codecs);
    }

    private static String quoted(String value){
        return value!=null&&value.length()>2&&value.charAt(0)=='"'&&value.charAt(value.length()-1)=='"'
                ?value.substring(1,value.length()-1):null;
    }

    private static Map<String,String> attributes(String list)throws Rejected {
        Map<String,String> result=new HashMap<>();
        int p=0;
        while(p<list.length()){
            int equal=list.indexOf('=',p);
            if(equal<0||result.size()>=12)throw new Rejected(Why.FORMAT);
            String key=list.substring(p,equal);
            if(!key.matches("[A-Z0-9-]{1,30}"))throw new Rejected(Why.FORMAT);
            p=equal+1;
            if(p==list.length())throw new Rejected(Why.FORMAT);
            int end;
            if(list.charAt(p)=='"'){
                end=list.indexOf('"',p+1);
                if(end<0)throw new Rejected(Why.FORMAT);
                end++;
            }else{
                end=list.indexOf(',',p);
                if(end<0)end=list.length();
            }
            if(end==p||result.put(key,list.substring(p,end))!=null)throw new Rejected(Why.FORMAT);
            if(end==list.length())return result;
            if(list.charAt(end)!=','||end+1>=list.length())throw new Rejected(Why.FORMAT);
            p=end+1;
        }
        throw new Rejected(Why.FORMAT);
    }

    private static long micros(String value)throws Rejected {
        if(!value.matches("[0-9]{1,3}(\\.[0-9]{1,6})?"))throw new Rejected(Why.FORMAT);
        int dot=value.indexOf('.');
        long amount=Long.parseLong(dot<0?value:value.substring(0,dot))*SECOND;
        if(dot>=0)amount+=Long.parseLong((value.substring(dot+1)+"000000").substring(0,6));
        if(amount<=0||amount>120*SECOND)throw new Rejected(Why.LIMIT);
        return amount;
    }

    private static long positive(String value,long ceiling)throws Rejected {
        long parsed=number(value,ceiling);
        if(parsed==0)throw new Rejected(Why.FORMAT);
        return parsed;
    }
    private static long number(String value,long ceiling)throws Rejected {
        if(value==null||!value.matches("[0-9]{1,19}"))throw new Rejected(Why.FORMAT);
        try {
            long parsed=Long.parseLong(value);
            if(parsed>ceiling)throw new Rejected(Why.LIMIT);
            return parsed;
        } catch(NumberFormatException overflow){throw new Rejected(Why.LIMIT);}
    }

    static boolean sameCanonicalPlaylistOrigin(URI first,URI second){
        return canonicalPlaylistAddress(first)&&canonicalPlaylistAddress(second)
                &&first.getRawAuthority().equals(second.getRawAuthority());
    }

    static boolean canonicalPlaylistAddress(URI playlist){
        return playlist!=null&&playlist.equals(BrowserDownloadProtocol.direct(playlist.toASCIIString()))
                &&canonicalPath(playlist.getRawPath(),false);
    }

    static boolean browserOriginAllowsFragment(URI page,URI playlist,String playbackOrigin){
        if(page==null||playlist==null||playbackOrigin==null
                ||!playlist.equals(candidate(playlist.toASCIIString())))return false;
        URI approved=BrowserRules.browsingHttps(page.toASCIIString());
        return approved!=null && "https".equals(approved.getScheme())
                &&playlist.getRawAuthority().equals(approved.getRawAuthority())
                &&playbackOrigin.equals("https://"+playlist.getRawAuthority());
    }

    static boolean reviewedFragmentAddress(URI playlist,String playbackOrigin){
        URI source=BrowserRules.browsingHttps(playbackOrigin);
        return canonicalPlaylistAddress(playlist)&&source!=null
                &&playbackOrigin.equals("https://"+source.getRawAuthority());
    }

    private static URI fragment(URI from,String raw,boolean init,boolean captured)throws Rejected {
        String path;
        try{path=new URI(raw).getRawPath();}
        catch(URISyntaxException invalid){throw new Rejected(Why.ADDRESS);}
        if(path==null)throw new Rejected(Why.ADDRESS);
        String lower=path.toLowerCase(Locale.ROOT);
        if(lower.endsWith(".mp4"))return resolve(from,raw,".mp4",false);
        if(lower.endsWith(".m4s"))return resolve(from,raw,".m4s",false);
        if(captured&&lower.endsWith(".jpg"))return resolve(from,raw,".jpg",false);
        if(captured&&lower.endsWith(".jpeg"))return resolve(from,raw,".jpeg",false);
        if(captured&&lower.endsWith(".png"))return resolve(from,raw,".png",false);
        throw new Rejected(Why.UNSUPPORTED,init?"This HLS initialization is not an MP4 object."
                :"This HLS playlist mixes fragmented MP4 and other media types.");
    }

    static boolean imageNamedFragment(URI address){
        if(address==null||address.getRawPath()==null)return false;
        String path=address.getRawPath().toLowerCase(Locale.ROOT);
        return path.endsWith(".jpg")&&address.equals(publicPath(address.toASCIIString(),".jpg"))
                ||path.endsWith(".jpeg")&&address.equals(publicPath(address.toASCIIString(),".jpeg"))
                ||path.endsWith(".png")&&address.equals(publicPath(address.toASCIIString(),".png"));
    }

    private static URI resolve(URI from,String raw,String suffix,boolean captured)throws Rejected {
        try{
            URI part=new URI(raw);
            String path=part.getRawPath();
            if(part.isOpaque()||(!captured&&part.getRawQuery()!=null)||part.getRawFragment()!=null
                    ||(!part.isAbsolute()&&part.getRawAuthority()!=null)||!canonicalPath(path,captured))
                throw new Rejected(Why.ADDRESS);
            URI location=from.resolve(part);
            URI resolved=captured?capturedAddress(location):publicPath(location.toASCIIString(),suffix);
            if(resolved==null||(!captured&&!resolved.getHost().equals(from.getHost())))throw new Rejected(Why.ADDRESS);
            return resolved;
        }catch(URISyntaxException|IllegalArgumentException invalid){throw new Rejected(Why.ADDRESS);}
    }

    static URI entryAddress(URI supplied,boolean captured){
        if(supplied==null)return null;
        return captured?capturedAddress(supplied):candidate(supplied.toASCIIString());
    }

    static URI capturedAddress(URI supplied){
        if(supplied==null)return null;
        URI url=BrowserRules.https(supplied.toASCIIString());
        if(url==null||url.getRawFragment()!=null||!canonicalPath(url.getRawPath(),true))return null;
        String query=url.getRawQuery();
        if(query!=null&&(query.length()>MAX_LINE||!query.matches("[-A-Za-z0-9._~%&=+!$'()*,:;@/?]*")))return null;
        return url;
    }

    private static URI publicPath(String raw,String suffix){
        URI url=BrowserDownloadProtocol.direct(raw);
        if(url==null||!canonicalPath(url.getRawPath(),false)
                ||!url.getRawPath().toLowerCase(Locale.ROOT).endsWith(suffix))return null;
        return URI.create("https://"+url.getHost().toLowerCase(Locale.ROOT)+url.getRawPath());
    }

    private static boolean canonicalPath(String path,boolean captured){
        if(path==null||path.isEmpty()||path.length()>MAX_LINE
                ||!path.matches(captured?CAPTURED_PATH:ALLOWED_PATH)||path.contains("//"))return false;
        for(String part:path.split("/"))if(".".equals(part)||"..".equals(part))return false;
        return true;
    }
}
