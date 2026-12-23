package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Strict fixed-length subset of HTTP/1.1 for one anonymous download, not a general browser. */
final class BrowserDownloadProtocol {
    static final long MAX_BYTES=5_000_000_000L;
    static final long MAX_CAPTURED_BYTES=MAX_BYTES;
    private static final String DEFAULT_USER_AGENT="Anything-Downloads/1.0";
    static final int NETWORK_RETRIES=3;
    static final int RESUME_OVERLAP=64*1024;
    private static final Pattern RANGE=Pattern.compile("bytes ([0-9]{1,12})-([0-9]{1,12})/([0-9]{1,12})");
    private static final Pattern STATUS=Pattern.compile("HTTP/1\\.[01] ([1-5][0-9]{2})(?: [ -~]*)?");
    private BrowserDownloadProtocol(){}

    static URI direct(String raw){
        URI uri=BrowserRules.https(raw);
        return uri!=null&&uri.getRawQuery()==null&&uri.getRawFragment()==null?uri:null;
    }
    static URI capturedAddress(URI supplied){
        URI url=supplied==null?null:BrowserRules.https(supplied.toASCIIString());
        if(url==null||url.getRawFragment()!=null)return null;
        String path=url.getRawPath(),query=url.getRawQuery();
        if(path==null||!path.startsWith("/")||path.startsWith("//")||path.length()>4096)return null;
        if(query!=null&&(query.length()>2048||!query.matches("[-A-Za-z0-9._~%&=+!$'()*,:;@/?]*")))return null;
        return url;
    }

    static final class PlaybackContext {
        final String origin,userAgent,referer;

        PlaybackContext(URI source,String agent){
            this(source,agent,null);
        }

        PlaybackContext(URI source,String agent,URI observedReferer){
            URI approved=source==null?null:BrowserRules.browsingHttps(source.toASCIIString());
            origin=approved==null?null:"https://"+approved.getRawAuthority();
            userAgent=userAgentOrDefault(agent);
            URI refererAddress=observedReferer==null?null:BrowserRules.browsingHttps(observedReferer.toASCIIString());
            String path=refererAddress==null?null:refererAddress.getRawPath();
            referer=origin!=null&&path!=null&&!path.isEmpty()&&path.length()<=2048
                    &&origin.equals("https://"+refererAddress.getRawAuthority())?origin+path:null;
        }
    }

    static URI capturedTlsAddress(URI uri){
        return URI.create("https://"+uri.getRawAuthority()+uri.getRawPath());
    }

    static boolean isRedirect(int status){
        return status==301||status==302||status==303||status==307||status==308;
    }

    static URI redirectTarget(URI current,String location,boolean captured)throws IOException{
        if(location==null||location.isEmpty()||location.length()>8192)
            throw reject("The server returned an invalid download redirect.");
        try{
            URI resolved=current.resolve(URI.create(location));
            URI next=captured?capturedAddress(resolved):direct(resolved.toASCIIString());
            if(next!=null)return next;
        }catch(IllegalArgumentException invalid){/* Address validation below also covers invalid URI syntax. */}
        throw reject("The server returned an unsafe download redirect.");
    }

    static String mediaMime(String value){
        if(value==null)return "";
        String mime=value.split(";",2)[0].trim().toLowerCase(Locale.ROOT);
        switch(mime){
            case "application/mp4":
            case "video/x-m4v":return "video/mp4";
            case "audio/x-wav":return "audio/wav";
            case "audio/x-flac":return "audio/flac";
            case "video/mp4":case "video/webm":case "video/ogg":case "video/quicktime":
            case "video/x-matroska":case "video/3gpp":case "audio/mpeg":case "audio/mp4":
            case "audio/aac":case "audio/ogg":case "audio/wav":case "audio/flac":case "audio/webm":return mime;
            default:return "";
        }
    }

    static String mediaExtension(String mime){
        switch(mime){
            case "video/webm":return "webm";
            case "audio/webm":return "weba";
            case "video/ogg":return "ogv";
            case "video/quicktime":return "mov";
            case "video/x-matroska":return "mkv";
            case "video/3gpp":return "3gp";
            case "audio/mpeg":return "mp3";
            case "audio/mp4":return "m4a";
            case "audio/aac":return "aac";
            case "audio/ogg":return "ogg";
            case "audio/wav":return "wav";
            case "audio/flac":return "flac";
            default:return "mp4";
        }
    }

    static String mediaMimeForName(String name){
        String lower=name.toLowerCase(Locale.ROOT);
        if(lower.endsWith(".m4v"))return "video/mp4";
        for(String mime:new String[]{"video/mp4","video/webm","video/ogg","video/quicktime","video/x-matroska","video/3gpp",
                "audio/mpeg","audio/mp4","audio/aac","audio/ogg","audio/wav","audio/flac","audio/webm"}){
            if(lower.endsWith("."+mediaExtension(mime)))return mime;
        }
        return "";
    }

    static byte[] capturedRequest(URI supplied,PlaybackContext playback,boolean range,long offset,String tag)throws IOException{
        return capturedRequest(supplied,playback,range,offset,-1,tag,false);
    }

    /** Part of a video for playing. Unlike a download it is never joined with older bytes, so it needs no tag. */
    static byte[] streamRequest(URI supplied,PlaybackContext playback,long from,long last)throws IOException{
        URI uri=capturedAddress(supplied);
        if(uri==null||last>=0&&last<from)throw reject("Unsafe captured media request.");
        String whole=new String(capturedRequest(uri,playback,false,0,-1,null,false),StandardCharsets.US_ASCII);
        return whole.replace("Connection: close\r\n",(from<0?"":"Range: bytes="+from+"-"+(last<0?"":last)+"\r\n")+"Connection: keep-alive\r\n").getBytes(StandardCharsets.US_ASCII);
    }
    /** Bytes that follow, or -1 when the server sends the whole file instead. */
    static long streamPart(Head head,long from)throws IOException{
        if(head.status!=206)return -1;
        Matcher match=RANGE.matcher(head.get("content-range")==null?"":head.get("content-range"));
        if(!match.matches()||number(match.group(1))!=from)throw reject("The server returned the wrong bytes. Nothing was appended.");
        validateResponseHeaders(head,false,true);
        return number(match.group(2))-from+1;
    }

    static byte[] capturedMetadataRequest(URI supplied,PlaybackContext playback)throws IOException{
        return capturedRequest(supplied,playback,false,0,-1,null,true);
    }

    static byte[] capturedSizeRangeRequest(URI supplied,PlaybackContext playback)throws IOException{
        return capturedRequest(supplied,playback,true,0,0,null,false);
    }

    private static byte[] capturedRequest(URI supplied,PlaybackContext playback,boolean range,long offset,long last,String tag,
            boolean metadata)throws IOException{
        URI uri=capturedAddress(supplied);
        if(uri==null||offset<0||offset>=MAX_CAPTURED_BYTES||(tag!=null&&!strong(tag))
                ||(offset!=0&&tag==null)||(!range&&(offset!=0||tag!=null)))
            throw reject("Unsafe captured media request.");
        String target=uri.getRawPath();
        if(uri.getRawQuery()!=null)target+="?"+uri.getRawQuery();
        String referer=playback.referer!=null&&("https://"+uri.getRawAuthority()).equals(playback.origin)
                ?playback.referer:playback.origin+"/";
        String context=playback.origin==null?"":"Origin: "+playback.origin+"\r\nReferer: "+referer+"\r\n";
        String ranges=range?"Range: bytes="+offset+"-"+(last<0?"":last)+"\r\n"
                +(tag==null?"":"If-Range: "+tag+"\r\n"):"";
        return ((metadata?"HEAD ":"GET ")+target+" HTTP/1.1\r\nHost: "+uri.getRawAuthority()+"\r\nUser-Agent: "+playback.userAgent
                +"\r\nAccept: */*\r\nAccept-Encoding: identity\r\n"+context+ranges+"Connection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    static long mediaLength(Head head,boolean subtitle)throws IOException{
        if(head.status!=200||head.get("content-range")!=null)return -1;
        String type=head.get("content-type");
        if(type==null||!(subtitle?type.matches("(?i)text/vtt\\s*(?:;.*)?"):!mediaMime(type).isEmpty()))return -1;
        return length(head,true,Long.MAX_VALUE);
    }

    static long mediaRangeLength(Head head,boolean subtitle)throws IOException{
        if(head.status!=206||length(head,true,MAX_BYTES)!=1)return -1;
        String type=head.get("content-type"),range=head.get("content-range");
        if(type==null||range==null||!(subtitle?type.matches("(?i)text/vtt\\s*(?:;.*)?"):!mediaMime(type).isEmpty()))return -1;
        Matcher match=RANGE.matcher(range);
        if(!match.matches()||!"0".equals(match.group(1))||!"0".equals(match.group(2)))return -1;
        long bytes=number(match.group(3));
        return bytes<=MAX_BYTES?bytes:-1;
    }
    static boolean publicAddress(InetAddress address){
        if(address==null||address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()
                ||address.isSiteLocalAddress()||address.isMulticastAddress())return false;
        byte[] ip=address.getAddress();
        int a=ip[0]&255,b=ip[1]&255,c=ip[2]&255;
        if(ip.length==4)return a!=0&&a!=10&&a!=127&&a<224
                &&!(a==100&&b>=64&&b<=127)&&!(a==169&&b==254)&&!(a==172&&b>=16&&b<=31)
                &&!(a==192&&(b==168||b==0&&(c==0||c==2)||b==88&&c==99))
                &&!(a==198&&(b==18||b==19||b==51&&c==100))&&!(a==203&&b==0&&c==113);
        if(ip.length!=16||(a&0xe0)!=0x20)return false;
        int d=ip[3]&255;
        return !(a==0x20&&(b==0x02||b==0x01&&(c<2||c==0x0d&&d==0xb8)))
                &&!(a==0x3f&&b==0xff&&c<16);
    }

    static byte[] request(URI original,long offset,String validator)throws IOException{
        return request(original,offset,validator,null);
    }

    static byte[] request(URI original,long offset,String validator,String agent)throws IOException{
        return request(original,offset,-1,validator,agent);
    }

    static String validUserAgent(String agent){return agent!=null&&agent.matches("[ -~]{1,512}")?agent:null;}

    private static String userAgentOrDefault(String agent){
        String valid=validUserAgent(agent);
        return valid==null?DEFAULT_USER_AGENT:valid;
    }

    private static byte[] request(URI original,long offset,long last,String validator,String agent)throws IOException{
        URI uri=direct(original==null?null:original.toASCIIString());
        if(uri==null||offset<0||offset>=MAX_BYTES
                ||(validator==null?offset!=0:!strong(validator)))throw reject("Unsafe download request.");
        String path=uri.getRawPath();
        if(path==null||path.isEmpty())path="/";
        if(!path.startsWith("/")||path.startsWith("//")||path.length()>4096)throw reject("Unsupported download path.");
        String range=validator==null?"":"Range: bytes="+offset+"-"+(last<0?"":last)+"\r\nIf-Range: "+validator+"\r\n";
        return ("GET "+path+" HTTP/1.1\r\nHost: "+uri.getHost()
                +"\r\nUser-Agent: "+userAgentOrDefault(agent)+"\r\nAccept: */*\r\nAccept-Encoding: identity"
                +"\r\nConnection: close\r\n"+range+"\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    static byte[] rangeRequest(URI target,PlaybackContext playback,Identity file,long start,long end)throws IOException{
        return rangeRequest(target,playback,file,start,end,null);
    }

    static byte[] rangeRequest(URI target,PlaybackContext playback,Identity file,long start,long end,String agent)throws IOException{
        if(file==null||!strong(file.tag)||start<0||end<start||end>=file.length)
            throw reject("Invalid parallel download range.");
        return playback==null?request(target,start,end,file.tag,agent)
                :capturedRequest(target,playback,true,start,end,file.tag,false);
    }

    static void validateRangePart(Head head,Identity file,long start,long end,boolean captured)throws IOException{
        if(head.status!=206||!file.tag.equals(head.get("etag"))
                ||length(head,captured,captured?MAX_CAPTURED_BYTES:MAX_BYTES)!=end-start+1)
            throw reject("The server did not confirm the requested download part.");
        verifyRange(head,start,end,file.length);
    }

    static final class Head{
        final int status;
        final Map<String,String> headers;
        Head(int status,Map<String,String> headers){this.status=status;this.headers=headers;}
        String get(String name){return headers.get(name);}
    }
    static Head readHead(InputStream input)throws IOException{
        int[] remaining={32*1024};
        Matcher status=STATUS.matcher(line(input,remaining));
        if(!status.matches())throw reject("Unsupported HTTP response.");
        Map<String,String> headers=new HashMap<>();
        for(int i=0;i<72;i++){
            String row=line(input,remaining);
            if(row.isEmpty())return new Head(Integer.parseInt(status.group(1)),headers);
            int colon=row.indexOf(':');
            if(colon<1||!row.substring(0,colon).matches("[A-Za-z0-9!#$%&'*+.^_|~-]+"))
                throw reject("Malformed HTTP header.");
            String key=row.substring(0,colon).toLowerCase(Locale.ROOT),value=row.substring(colon+1).trim();
            if(headers.put(key,value)!=null){
                if("content-length".equals(key)||"content-range".equals(key)||"etag".equals(key)
                        ||"content-encoding".equals(key)||"content-type".equals(key)||"accept-ranges".equals(key)
                        ||"location".equals(key)||"transfer-encoding".equals(key))
                    throw reject("Ambiguous HTTP download headers.");
                if("vary".equals(key))headers.put(key,"*");
            }
        }
        throw reject("Too many HTTP headers.");
    }
    private static String line(InputStream input,int[] remaining)throws IOException{
        ByteArrayOutputStream row=new ByteArrayOutputStream(80);
        while(row.size()<=4096&&remaining[0]>0){
            int b=input.read();remaining[0]--;
            if(b==-1)throw new EOFException();
            if(b=='\r'){
                if(--remaining[0]<0||input.read()!='\n')throw reject("Malformed HTTP header line.");
                return new String(row.toByteArray(),StandardCharsets.ISO_8859_1);
            }
            if(b!='\t'&&(b<32||b==127))throw reject("Malformed HTTP header line.");
            row.write(b);
        }
        throw reject("HTTP headers exceed the download limit.");
    }

    static final class Identity{
        final long length;
        final String tag;
        Identity(long length,String tag){this.length=length;this.tag=tag;}
        boolean canPause(){return tag!=null;}
    }
    static Identity initial(Head head)throws IOException{
        return initial(head,false);
    }

    static Identity initial(Head head,boolean variesByOrigin)throws IOException{
        return initial(head,variesByOrigin,MAX_BYTES);
    }

    static Identity initial(Head head,boolean variesByOrigin,long maxSize)throws IOException{
        if(head.status!=200)throw status(head.status);
        long size=length(head,variesByOrigin,maxSize);
        if(head.get("content-range")!=null)throw reject("Unexpected range in the initial download.");
        String tag=head.get("etag");
        return new Identity(size,strong(tag)&&"bytes".equalsIgnoreCase(head.get("accept-ranges"))?tag:null);
    }
    static Identity initialVideo(Head head)throws IOException{
        if(head.status!=200&&head.status!=206)throw status(head.status);
        String type=head.get("content-type");
        if(type==null||mediaMime(type).isEmpty()&&!type.matches("(?i)application/octet-stream\\s*(?:;.*)?"))
            throw reject("The server did not return an MP4 file.");
        long size=length(head,true,MAX_CAPTURED_BYTES);
        if(head.status==206){
            verifyRange(head,0,size);
        }else if(head.get("content-range")!=null)throw reject("Unexpected range in the initial download.");
        if(size==0)throw reject("The server returned an empty video.");
        String tag=head.get("etag");
        return new Identity(size,strong(tag)&&(head.status==206||"bytes".equalsIgnoreCase(head.get("accept-ranges")))?tag:null);
    }

    static final long MAX_SUBTITLE_BYTES=8L*1024*1024;

    static long retryAfterMillis(String retryAfter){
        if(retryAfter==null)return 0;
        try{
            long early=retryAfter.matches("[0-9]{1,9}")?Long.parseLong(retryAfter)
                    :java.time.ZonedDateTime.parse(retryAfter,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toEpochSecond()-System.currentTimeMillis()/1000;
            return early>0?java.util.concurrent.TimeUnit.SECONDS.toMillis(early):0;
        }catch(RuntimeException malformed){return 0;}
    }

    static long rateLimitDelayMillis(long requestedDelay,int repeats){
        return Math.max(requestedDelay,Math.min(120_000L,20_000L<<Math.min(repeats,3)));
    }

    static Identity initialSubtitle(Head head)throws IOException{
        if(head.status!=200&&head.status!=206)throw status(head.status);
        String mime=head.get("content-type");
        if(mime==null||!mime.matches("(?i)(?:text/(?:vtt|plain)|application/octet-stream)\\s*(?:;.*)?"))
            throw reject("The server did not return a subtitle file.");
        long size=length(head,true,MAX_SUBTITLE_BYTES);
        if(size==0)throw reject("The server returned an empty subtitle file.");
        if(head.status==206)verifyRange(head,0,size);
        else if(head.get("content-range")!=null)throw reject("Unexpected range in the initial download.");
        String tag=head.get("etag");
        return new Identity(size,strong(tag)&&(head.status==206||"bytes".equalsIgnoreCase(head.get("accept-ranges")))?tag:null);
    }

    static boolean isWebVtt(byte[] prefix){
        String text=new String(prefix,StandardCharsets.UTF_8);
        if(text.startsWith("\uFEFF"))text=text.substring(1);
        return text.equals("WEBVTT")||text.startsWith("WEBVTT\n")||text.startsWith("WEBVTT\r")
                ||text.startsWith("WEBVTT ")||text.startsWith("WEBVTT\t");
    }

    static void resumed(Head head,Identity original,long offset)throws IOException{
        resumed(head,original,offset,false);
    }

    static void resumed(Head head,Identity original,long offset,boolean captured)throws IOException{
        if(head.status!=206||original==null||!original.canPause()||offset<0||offset>=original.length)
            throw reject("The server did not confirm a safe resume. Nothing was appended.");
        if(length(head,captured,captured?MAX_CAPTURED_BYTES:MAX_BYTES)!=original.length-offset
                ||!original.tag.equals(head.get("etag")))
            throw reject("The download changed. Nothing was appended.");
        verifyRange(head,offset,original.length);
    }

    private static void verifyRange(Head head,long offset,long total)throws IOException{
        verifyRange(head,offset,total-1,total);
    }

    private static void verifyRange(Head head,long offset,long last,long total)throws IOException{
        String range=head.get("content-range");
        Matcher exact=RANGE.matcher(range==null?"":range);
        if(!exact.matches()||number(exact.group(1))!=offset||number(exact.group(2))!=last
                ||number(exact.group(3))!=total)
            throw reject("The server returned the wrong bytes. Nothing was appended.");
    }
    private static long length(Head head,boolean variesByOrigin,long maxSize)throws IOException{
        validateResponseHeaders(head,false,variesByOrigin);
        long length=number(head.get("content-length"));
        if(length<0||length>maxSize){
            if(maxSize==MAX_BYTES)throw reject("Direct downloads need a known size of 5 GB or less.");
            throw reject("The server did not report a valid download size.");
        }
        return length;
    }
    static long playbackLength(Head head)throws IOException{
        if(head.get("content-range")!=null)throw reject("Unexpected range in stream response.");
        return length(head,true,MAX_BYTES);
    }
    private static void validateResponseHeaders(Head head,boolean allowChunked,boolean variesByOrigin)throws IOException{
        String encoding=head.get("content-encoding"),vary=head.get("vary"),type=head.get("content-type");
        if(head.get("www-authenticate")!=null||head.get("proxy-authenticate")!=null)
            throw reject("The server requested authentication. Anything did not send credentials.");
        if(!variesByOrigin&&head.get("set-cookie")!=null)
            throw reject("The server sent a cookie. Anything does not use site cookies for downloads.");
        if(!allowChunked&&head.get("transfer-encoding")!=null)
            throw reject("The server used streamed transfer framing. This download requires a fixed-length response.");
        if(encoding!=null&&!"identity".equalsIgnoreCase(encoding))
            throw reject("The server compressed this response. This download requires an uncompressed file.");
        if(type!=null&&type.toLowerCase(Locale.ROOT).startsWith("multipart/"))
            throw reject("The server returned a multipart response instead of one file.");
        if(vary!=null){
            for(String field:vary.split(",")){
                String name=field.trim().toLowerCase(Locale.ROOT);
                if(!plainVariation(name)&&!(variesByOrigin&&"origin".equals(name)))
                    throw reject("This server does not provide an unambiguous public file.");
            }
        }
    }
    /** Request details that Anything sends the same way every time, or never sends. Cookies and sign-in are not among them. */
    static boolean plainVariation(String name){
        return "accept".equals(name)||"accept-encoding".equals(name)||"user-agent".equals(name)
                ||"access-control-request-headers".equals(name)||"access-control-request-method".equals(name)
                ||"access-control-request-private-network".equals(name);
    }

    /** Decode a small public playlist only; never use this path for partial or resumable files. */
    static byte[] readChunkedPlaylist(Head head,InputStream in,int limit,Gate gate)throws IOException{
        InputStream decoded=chunkedMediaBody(head,in,gate);
        ByteArrayOutputStream result=new ByteArrayOutputStream();
        byte[] buffer=new byte[8192];
        for(int count;(count=decoded.read(buffer))!=-1;){
            if(count>limit-result.size())throw reject("The playlist exceeds the download limit.");
            result.write(buffer,0,count);
        }
        if(result.size()==0)throw reject("The server returned an empty playlist.");
        return result.toByteArray();
    }

    /** Decode HTTP framing. The caller owns size, payload validation, and stream lifetime. */
    static InputStream chunkedMediaBody(Head head,InputStream in,Gate gate)throws IOException{
        if(head.status!=200)throw status(head.status);
        validateResponseHeaders(head,true,true);
        if(!"chunked".equalsIgnoreCase(head.get("transfer-encoding"))||head.get("content-length")!=null
                ||head.get("content-range")!=null||head.get("trailer")!=null)
            throw reject("Ambiguous or unsupported media framing.");
        InputStream checked=new java.io.FilterInputStream(in){
            @Override public int read()throws IOException{gate.check();return super.read();}
        };
        return new InputStream(){
            private final int[] framingBudget={32*1024};
            private final byte[] one=new byte[1];
            private long remaining;
            private boolean ended;
            @Override public int read()throws IOException{return read(one,0,1)==-1?-1:one[0]&255;}
            @Override public int read(byte[] buffer,int offset,int length)throws IOException{
                if(length==0)return 0;
                if(ended)return -1;
                gate.check();
                if(remaining==0){
                    String hex=line(checked,framingBudget);
                    if(!hex.matches("[0-9a-fA-F]{1,8}"))throw reject("Invalid media chunk size.");
                    remaining=Long.parseLong(hex,16);
                    if(remaining==0){
                        if(!line(checked,framingBudget).isEmpty())throw reject("Media trailers are not supported.");
                        ended=true;
                        return -1;
                    }
                }
                int count=in.read(buffer,offset,(int)Math.min(length,remaining));
                if(count<=0)throw new EOFException("Truncated media chunk.");
                remaining-=count;
                if(remaining==0&&(checked.read()!='\r'||checked.read()!='\n'))
                    throw reject("Invalid media chunk delimiter.");
                return count;
            }
        };
    }

    private static long number(String value){
        return value!=null&&value.matches("[0-9]{1,12}")?Long.parseLong(value):-1;
    }
    static boolean strong(String tag){
        if(tag==null||tag.length()<2||tag.length()>256||tag.charAt(0)!='"'||tag.charAt(tag.length()-1)!='"')return false;
        for(int i=1;i<tag.length()-1;i++){
            char c=tag.charAt(i);
            if(c<0x21||c>0x7e||c=='"')return false;
        }
        return true;
    }
    static Rejected status(int code){
        return status(code,null);
    }

    static Rejected status(int code,String retryAfter){
        if(code==403)
            return new Rejected("The server refused this download (HTTP 403). No credentials were sent.",code);
        if(code==401||code==407)
            return new Rejected("The server requires sign-in or proxy authentication (HTTP "+code+"). No credentials were sent.",code);
        if(code>=300&&code<400)return reject("The server redirects this link. Use a direct HTTPS file link.");
        return new Rejected("The server could not provide the file (HTTP "+code+").",code,retryAfterMillis(retryAfter));
    }

    static boolean missingFile(String error){return status(404).getMessage().equals(error);}
    static Rejected reject(String message){return new Rejected(message);}
    static final class Rejected extends IOException{
        private static final long serialVersionUID=1L;
        final int status;
        final long retryMillis;
        Rejected(String message){this(message,0);}
        Rejected(String message,int status){this(message,status,0);}
        Rejected(String message,int status,long retryMillis){
            super(message);this.status=status;this.retryMillis=retryMillis;
        }
        boolean canRefresh(){return status==401||status==403||status==404||status==410;}
        String refreshMessage(){
            return status==401||status==403
                    ?getMessage()+" Use Refresh link only if the site offers a new download link."
                    :"The file link is unavailable (HTTP "+status+"). Use Refresh link if a new link is available.";
        }
    }

    interface Gate{void check()throws IOException;}
    interface Progress{void update(long done)throws IOException;}
    /** Re-request a bounded portion of saved bytes before appending a single remote byte. */
    static long resumeStart(long cached){
        return resumeStart(cached,MAX_BYTES);
    }
    static long resumeStart(long cached,long maxSize){
        if(cached<=0||cached>=maxSize)throw new IllegalArgumentException("Invalid saved length");
        return Math.max(0,cached-RESUME_OVERLAP);
    }
    static void verifySavedOverlap(InputStream network,RandomAccessFile stage,long cached,long requested,Gate gate)throws IOException{
        verifySavedOverlap(network,stage,cached,requested,gate,MAX_BYTES);
    }
    static void verifySavedOverlap(InputStream network,RandomAccessFile stage,long cached,long requested,Gate gate,long maxSize)throws IOException{
        if(cached<=0||cached>=maxSize||requested!=resumeStart(cached,maxSize)||stage.length()!=cached)
            throw reject("The temporary file changed. Nothing was appended.");
        stage.seek(requested);
        byte[] remote=new byte[8192],local=new byte[8192];
        long remaining=cached-requested;
        while(remaining>0){
            gate.check();
            int n=network.read(remote,0,(int)Math.min(remaining,remote.length));
            if(n<=0)throw new EOFException("The connection stopped during resume verification.");
            gate.check();
            stage.readFully(local,0,n);
            for(int i=0;i<n;i++)if(local[i]!=remote[i])
                throw reject("The server sent different bytes for the saved part. Nothing was appended.");
            remaining-=n;
        }
        gate.check();
    }

    static void append(InputStream network,RandomAccessFile stage,Identity original,long offset,Gate gate,Progress progress)throws IOException{
        if(stage.length()!=offset)throw reject("The temporary file changed. Nothing was appended.");
        stage.seek(offset);
        byte[] bytes=new byte[64*1024];
        for(long at=offset;at<original.length;){
            gate.check();
            int n=network.read(bytes,0,(int)Math.min(bytes.length,original.length-at));
            if(n<=0)throw new EOFException("Download stopped before the verified length.");
            gate.check();
            stage.write(bytes,0,n);at+=n;
            progress.update(at);
        }
        if(stage.length()!=original.length)throw reject("The temporary file did not match the verified length.");
        stage.getFD().sync();
        gate.check();
    }
}
