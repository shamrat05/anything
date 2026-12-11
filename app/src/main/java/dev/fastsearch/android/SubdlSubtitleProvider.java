package dev.fastsearch.android;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/** Explicit BYOK SubDL v2 lab. Never uses a shared key or any provider-supplied URLs. */
final class SubdlSubtitleProvider implements AutoCloseable {
    private static final String ORIGIN="https://api.subdl.com";
    private static final String ROOT="/api/v2/subtitles/";
    private static final int MAX_SEARCH=1024*1024,MAX_RESULTS=24;
    private static final long DAY=86_400_000L,MIN_WAIT=30_000L;
    enum Operation { SEARCH, DOWNLOAD }
    interface Transport {Response get(Request request,char[] secret,LocalSubtitleTrack.Guard guard)throws IOException;}
    private static final LongSupplier REAL_CLOCK=System::currentTimeMillis;
    private final Transport transport;
    private final RateGate quotas;
    private final LongSupplier clock;
    private final Object session=new Object();
    private volatile char[] secret;
    private int generation;
    private boolean authFailed;

    SubdlSubtitleProvider(Transport transport,RateGate quotas,char[] userKey){this(transport,quotas,userKey,REAL_CLOCK);}
    SubdlSubtitleProvider(Transport transport,RateGate quotas,char[] userKey,LongSupplier clock){
        if(!validKey(userKey))throw new IllegalArgumentException("Enter your own SubDL API key, not a password.");
        this.transport=transport;this.quotas=quotas;this.clock=clock;this.secret=userKey.clone();
    }
    static boolean validKey(char[] key){
        if(key==null||key.length<8||key.length>160)return false;
        for(char c:key)if(!(c>='A'&&c<='Z'||c>='a'&&c<='z'||c>='0'&&c<='9'||c=='_'||c=='-'||c=='.'))return false;
        return true;
    }
    private static boolean controls(String value){
        for(int i=0;i<value.length();i++){
            char c=value.charAt(i);
            if(Character.isISOControl(c)||c==0xfeff||c==0x061c||c==0x200e||c==0x200f
                    ||c>=0x202a&&c<=0x202e||c>=0x2066&&c<=0x2069)return true;
        }
        return false;
    }
    static final class Criteria {
        final String title,language;
        Criteria(String title,String language){
            String typed=title==null?"":title.trim();
            String lang=language==null?"":language.trim().toLowerCase(Locale.ROOT);
            if(typed.length()<2||typed.length()>120||controls(typed)||typed.indexOf('/')>=0
                    ||typed.indexOf('\\')>=0||typed.contains("://")
                    ||typed.toLowerCase(Locale.ROOT).matches(".*\\.(mkv|mp4|avi|mov|webm|m4v|wmv|srt|vtt)$")
                    ||!lang.matches("[a-z]{2,3}"))throw new IllegalArgumentException("Enter a title and language, not a video filename or path.");
            this.title=typed;this.language=lang;
        }
    }
    static final class Request {
        final URI endpoint;final Operation operation;
        private Request(URI endpoint,Operation operation){this.endpoint=endpoint;this.operation=operation;}
        boolean intendedEndpoint(){
            if(!"https".equals(endpoint.getScheme())||!"api.subdl.com".equals(endpoint.getHost())
                    ||endpoint.getPort()!=-1||endpoint.getRawUserInfo()!=null||endpoint.getRawFragment()!=null)return false;
            String path=endpoint.getRawPath();
            return operation==Operation.SEARCH?(ROOT+"search").equals(path)&&endpoint.getRawQuery()!=null
                    :path.matches("/api/v2/subtitles/[A-Za-z0-9_-]{1,72}/download")
                        &&"format=file".equals(endpoint.getRawQuery());
        }
    }
    static final class Response implements AutoCloseable {
        final int status;
        final String contentType,contentEncoding,retryAfter,rateRemaining,rateReset;
        final long declaredLength;
        final InputStream body;
        private final Runnable done;
        Response(int status,String type,String encoding,long length,String retryAfter,String remaining,
                 String reset,InputStream body,Runnable done){
            this.status=status;contentType=type;contentEncoding=encoding;declaredLength=length;
            this.retryAfter=retryAfter;rateRemaining=remaining;rateReset=reset;this.body=body;this.done=done;
        }
        @Override public void close(){try{if(body!=null)body.close();}catch(IOException ignored){}finally{if(done!=null)done.run();}}
    }
    static final class Candidate {
        final String label,language;
        private final String nId;
        private final long length;
        private final Object session;
        private final int generation;
        private Candidate(String label,String language,String nId,long length,Object session,int generation){
            this.label=label;this.language=language;this.nId=nId;this.length=length;this.session=session;this.generation=generation;
        }
    }
    static final class RateGate {
        private final long[] blocked={0,0};
        synchronized void honor(Operation operation,Response response,long now){
            boolean exhausted=response.status==429||"0".equals(response.rateRemaining);
            if(!exhausted)return;
            long retry=headerTime(response.retryAfter,now,true);
            long reset=headerTime(response.rateReset,now,false);
            long fallback=response.status==429?MIN_WAIT:DAY;
            long wait=retry==0&&reset==0?fallback:Math.max(MIN_WAIT,Math.max(retry,reset));
            int index=operation.ordinal();blocked[index]=Math.max(blocked[index],now+Math.min(7*DAY,wait));
        }
        synchronized void require(Operation operation,long now)throws IOException{
            if(now<blocked[operation.ordinal()])throw new IOException("SubDL’s limit was reached. Wait before making another request.");
        }
        private static long headerTime(String value,long now,boolean dateAllowed){
            if(value==null||value.length()>120)return 0;
            if(value.matches("[0-9]{1,11}")){
                long amount=Long.parseLong(value),milliseconds=amount*1000;
                if(amount<=604800)return milliseconds;
                return milliseconds>=now&&milliseconds-now<=7*DAY?milliseconds-now:0;
            }
            if(dateAllowed)try{
                long until=java.time.ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
                return until>now&&until-now<=7*DAY?until-now:0;
            }catch(RuntimeException ignored){}
            return 0;
        }
    }
    List<Candidate> search(Criteria criteria,LocalSubtitleTrack.Guard guard)throws IOException{
        int token=++generation;
        Request request=new Request(URI.create(ORIGIN+ROOT+"search?film_name="+encode(criteria.title)
                +"&languages="+criteria.language+"&unpack=1"),Operation.SEARCH);
        try(Response response=execute(request,guard)){
            if(!mime(response.contentType).equals("application/json"))throw unsupported();
            byte[] bytes=bounded(response,MAX_SEARCH,guard);
            String decoded;
            try{decoded=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
            catch(java.nio.charset.CharacterCodingException invalid){throw unsupported();}
            Object root=SubdlJson.read(decoded);
            if(!(root instanceof Map)||field(root,"error")!=null||Boolean.FALSE.equals(field(root,"status")))
                throw unsupported();
            Object field=field(root,"subtitles");
            if(!(field instanceof List))throw unsupported();
            Map<String,Candidate> candidates=new LinkedHashMap<>();
            Set<String> seen=new HashSet<>();
            for(Object item:(List<?>)field){
                guard.check();
                String id=string(field(item,"n_id"));
                Object files=field(item,"unpack_files");
                if(id==null||!id.matches("[A-Za-z0-9_-]{1,72}"))continue;
                if(!seen.add(id)){candidates.remove(id);continue;}
                // Documented format=file returns the first file. Never guess within a pack.
                if(!(files instanceof List)||((List<?>)files).size()!=1)continue;
                Object file=((List<?>)files).get(0);
                String format=string(field(file,"format")),language=string(field(file,"language"));
                Object length=field(file,"size");
                if(!"srt".equalsIgnoreCase(format)||language==null||!criteria.language.equalsIgnoreCase(language)
                        ||!(length instanceof Long)||((Long)length)<=0||((Long)length)>LocalSubtitleTrack.MAX_BYTES)continue;
                String label=safeLabel(string(field(file,"release_name")));
                if(label==null)label=safeLabel(string(field(item,"release_name")));
                if(label==null)label=safeLabel(string(field(file,"name")));
                if(label==null||candidates.size()>=MAX_RESULTS)continue;
                candidates.put(id,new Candidate(label,criteria.language,id,(Long)length,session,token));
            }
            return Collections.unmodifiableList(new ArrayList<>(candidates.values()));
        }
    }

    LocalSubtitleTrack fetch(Candidate candidate,LocalSubtitleTrack.Guard guard)throws IOException{
        if(candidate==null||candidate.session!=session||candidate.generation!=generation)
            throw new IOException("Choose a subtitle from the current SubDL results.");
        Request request=new Request(URI.create(ORIGIN+ROOT+candidate.nId+"/download?format=file"),Operation.DOWNLOAD);
        try(Response response=execute(request,guard)){
            String type=mime(response.contentType);
            if(!"text/plain".equals(type)&&!"application/octet-stream".equals(type)
                    &&!"application/x-subrip".equals(type)&&!"application/srt".equals(type)&&!"text/srt".equals(type))
                throw new IOException("SubDL did not return a raw SRT file.");
            if(response.declaredLength>=0&&response.declaredLength!=candidate.length)
                throw new IOException("The selected SubDL file changed size.");
            byte[] bytes=bounded(response,(int)candidate.length,guard);
            if(bytes.length!=candidate.length)throw new IOException("SubDL returned an incomplete subtitle.");
            return LocalSubtitleTrack.readSrt(new ByteArrayInputStream(bytes),guard);
        }
    }
    private Response execute(Request request,LocalSubtitleTrack.Guard guard)throws IOException{
        guard.check();
        quotas.require(request.operation,clock.getAsLong());
        if(!request.intendedEndpoint())throw unsupported();
        char[] key;
        synchronized(this){
            if(secret==null||authFailed)throw new IOException("Enter your own SubDL API key again.");
            key=secret.clone();
        }
        Response response;
        try{response=transport.get(request,key,guard);}
        finally{Arrays.fill(key,'\0');}
        if(response==null)throw unsupported();
        boolean allowed=false;
        try{
            quotas.honor(request.operation,response,clock.getAsLong());
            if(response.status==401||response.status==403){
                synchronized(this){authFailed=true;}
                throw new IOException("SubDL refused the key or this request. Check your account and key.");
            }
            if(response.status==429)throw new IOException("SubDL’s limit was reached. No retry was sent.");
            if(response.status>=300&&response.status<400)throw new IOException("SubDL redirected the request; the redirect was not followed.");
            if(response.status!=200)throw new IOException("SubDL could not complete the request (HTTP "+response.status+").");
            guard.check();allowed=true;return response;
        }finally{if(!allowed)response.close();}
    }
    private static byte[] bounded(Response response,int limit,LocalSubtitleTrack.Guard guard)throws IOException{
        if(response.body==null||response.declaredLength>limit||response.contentEncoding!=null
                &&!"identity".equalsIgnoreCase(response.contentEncoding.trim()))
            throw new IOException("SubDL did not provide bounded uncompressed data.");
        ByteArrayOutputStream out=new ByteArrayOutputStream(Math.min(limit,16*1024));
        byte[] buffer=new byte[8192];
        while(true){
            guard.check();
            int n=response.body.read(buffer,0,Math.min(buffer.length,limit-out.size()+1));
            if(n<0)break;
            if(n==0||n>limit-out.size())throw new IOException("SubDL returned more data than permitted.");
            out.write(buffer,0,n);
        }
        if(response.declaredLength>=0&&out.size()!=response.declaredLength)
            throw new IOException("SubDL returned incomplete data.");
        return out.toByteArray();
    }
    private static String mime(String type){
        if(type==null||type.length()>200)return "";
        int semi=type.indexOf(';');return (semi<0?type:type.substring(0,semi)).trim().toLowerCase(Locale.ROOT);
    }
    private static Object field(Object source,String key){return source instanceof Map?((Map<?,?>)source).get(key):null;}
    private static String string(Object source){return source instanceof String?(String)source:null;}
    private static String safeLabel(String value){
        if(value==null||value.trim().isEmpty()||value.length()>160||controls(value)
                ||value.indexOf('/')>=0||value.indexOf('\\')>=0)return null;
        return value.trim();
    }
    private static String encode(String text){
        try{return URLEncoder.encode(text,"UTF-8");}catch(UnsupportedEncodingException impossible){throw new IllegalStateException(impossible);}
    }
    private static IOException unsupported(){return new IOException("SubDL returned unsupported data. Try a different title.");}
    @Override public synchronized void close(){if(secret!=null){Arrays.fill(secret,'\0');secret=null;}}
}
