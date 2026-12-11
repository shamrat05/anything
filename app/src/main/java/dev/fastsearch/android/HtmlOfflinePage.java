package dev.fastsearch.android;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Rewrites only selected in-folder static assets; the WebView also independently denies I/O. */
final class HtmlOfflinePage {
    static final int MAX_ASSET = 2 * 1024 * 1024, MAX_CSS = 256 * 1024;
    private static final int MAX_TOTAL = 4 * 1024 * 1024, MAX_OUT = 7 * 1024 * 1024;
    private static final int MAX_REFERENCES = 96, MAX_DEPTH = 4;
    private static final String CSP = "default-src 'none'; img-src data:; style-src 'unsafe-inline' data:; "
            + "font-src data:; media-src data:; script-src 'none'; connect-src 'none'; frame-src 'none'; "
            + "object-src 'none'; base-uri 'none'; form-action 'none'";
    private static final String HEAD = "<!doctype html><html><head><meta charset=\"utf-8\">"
            + "<meta http-equiv=\"Content-Security-Policy\" content=\"" + CSP + "\">"
            + "<meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">";

    // Chromium loads a placeholder before committing the HTML payload supplied to
    // loadDataWithBaseURL with a non-data base; the actual bytes travel separately.
    private static final String EMPTY_CHROMIUM_HTML_LOAD="data:text/html;charset=utf-8;base64,";
    private static final String EMPTY_CHROMIUM_HTML_LEGACY="data:text/html;base64,";

    static boolean isInitialDocumentPlaceholder(String url,String method,boolean mainFrame,boolean redirect){
        return mainFrame&&!redirect&&"GET".equals(method)
                &&(EMPTY_CHROMIUM_HTML_LOAD.equals(url)||EMPTY_CHROMIUM_HTML_LEGACY.equals(url));
    }

    interface Reader { byte[] read(String relative, int limit) throws Exception; }
    static final class Page {
        final String html;
        final int embedded;
        final boolean limited;
        private final Set<String> embeddedUrls;

        Page(String html,int embedded,boolean limited,Set<String> embeddedUrls){
            this.html=html;this.embedded=embedded;this.limited=limited;
            this.embeddedUrls=Collections.unmodifiableSet(embeddedUrls);
        }

        /** Chromium may ask to intercept a data: subresource. Only this render's exact bytes qualify. */
        boolean permitsDataRequest(String url,String method,boolean mainFrame){
            return !mainFrame&&"GET".equals(method)&&url!=null&&url.length()<=MAX_OUT
                    &&url.startsWith("data:")&&embeddedUrls.contains(url);
        }
    }

    private final Reader reader;
    private final BooleanSupplier cancelled;
    private final Map<String,String> cache=new HashMap<>();
    private final ArrayDeque<String> inProgress=new ArrayDeque<>();
    private int remaining=MAX_TOTAL, requests, embedded;
    private boolean limited;

    static Page render(String input,Reader reader,BooleanSupplier cancelled) {
        HtmlOfflinePage page=new HtmlOfflinePage(reader,cancelled);
        String body=reader==null?input:page.html(input);
        Set<String> urls=new HashSet<>(page.cache.values());
        urls.remove(null);
        return new Page(HEAD+body,page.embedded,page.limited,urls);
    }
    private HtmlOfflinePage(Reader reader,BooleanSupplier cancelled){this.reader=reader;this.cancelled=cancelled;}

    private String html(String source) {
        StringBuilder out=new StringBuilder(source.length());
        for(int at=0;at<source.length();) {
            check();
            int start=source.indexOf('<',at);
            if(start<0){out.append(source,at,source.length());break;}
            out.append(source,at,start);
            if(source.startsWith("<!--",start)) {
                int end=source.indexOf("-->",start+4);
                end=end<0?source.length():end+3;
                out.append(source,start,end);at=end;continue;
            }
            int p=start+1;
            while(p<source.length()&&Character.isLetterOrDigit(source.charAt(p)))p++;
            if(p==start+1){out.append('<');at=start+1;continue;}
            String tag=source.substring(start+1,p).toLowerCase(Locale.ROOT);
            int end=endTag(source,p);
            if(end<0){out.append(source,start,source.length());break;}
            String markup=source.substring(start,end+1);
            String changed=rewriteTag(source,start,p,end,tag);
            append(out,changed,markup,source.length()-end-1);
            at=end+1;
            if(tag.equals("style")||tag.equals("script")||tag.equals("textarea")||tag.equals("title")||tag.equals("xmp")) {
                int close=findClosing(source,at,tag);
                if(close<0)close=source.length();
                String raw=source.substring(at,close);
                String css=tag.equals("style")?css(raw,"",0):raw;
                append(out,css,raw,source.length()-close);
                at=close;
            }
        }
        return out.toString();
    }

    private String rewriteTag(String source,int start,int first,int end,String tag) {
        StringBuilder out=null;
        int copied=start;
        for (int at=first;at<end;) {
            while(at<end&&(Character.isWhitespace(source.charAt(at))||source.charAt(at)=='/'))at++;
            int a=at;
            while(at<end && !Character.isWhitespace(source.charAt(at)) && "=/>".indexOf(source.charAt(at))<0)at++;
            if(at==a){at++;continue;}
            String key=source.substring(a,at).toLowerCase(Locale.ROOT);
            while(at<end&&Character.isWhitespace(source.charAt(at)))at++;
            if(at==end||source.charAt(at)!='=')continue;
            at++;
            while(at<end&&Character.isWhitespace(source.charAt(at)))at++;
            if(at==end)break;
            int tokenStart=at, valueStart=at, valueEnd;
            char quote=source.charAt(at);
            if(quote=='\''||quote=='"'){
                valueStart=++at;
                while(at<end&&source.charAt(at)!=quote)at++;
                valueEnd=at;
                if(at<end)at++;
            } else {
                while(at<end&&!Character.isWhitespace(source.charAt(at)))at++;
                valueEnd=at;
            }
            String value=source.substring(valueStart,valueEnd), replacement=null;
            if(key.equals("style")) {
                String styled=css(value,"",0);
                if(!styled.equals(value))replacement=styled;
            } else if(key.equals("href")&&tag.equals("link")) {
                replacement=asset("",value,0,"css");
            } else if((key.equals("poster")&&tag.equals("video"))
                    ||(key.equals("src")&&(tag.equals("img")||tag.equals("source")||tag.equals("audio")||tag.equals("video")))) {
                replacement=asset("",value,0,"binary");
            } else if(key.equals("srcset")&&(tag.equals("img")||tag.equals("source"))) {
                replacement=srcset(value);
            }
            if(replacement==null)continue;
            if(out==null)out=new StringBuilder(end-start+1);
            if(out.length()+replacement.length()+(at-copied)>MAX_OUT){limited=true;break;}
            out.append(source,copied,tokenStart).append('"').append(escapeAttr(replacement)).append('"');
            copied=at;
        }
        return out==null?source.substring(start,end+1):out.append(source,copied,end+1).toString();
    }

    private String srcset(String value) {
        if(value.length()>4096||value.toLowerCase(Locale.ROOT).contains("data:"))return null;
        StringBuilder out=new StringBuilder();
        boolean changed=false;
        for(String member:value.split(",",20)){
            String part=member.trim();
            if(part.isEmpty())continue;
            int sep=0;
            while(sep<part.length()&&!Character.isWhitespace(part.charAt(sep)))sep++;
            String link=asset("",part.substring(0,sep),0,"binary");
            if(out.length()>0)out.append(", ");
            if(link==null)out.append(part);
            else {out.append(link).append(part.substring(sep));changed=true;}
            if(out.length()>MAX_OUT){limited=true;return null;}
        }
        return changed?out.toString():null;
    }

    private String css(String text,String from,int depth) {
        StringBuilder out=new StringBuilder(text.length());
        for(int at=0;at<text.length();) {
            if((at&4095)==0)check();
            if(text.startsWith("/*",at)){
                int end=text.indexOf("*/",at+2);end=end<0?text.length():end+2;
                out.append(text,at,end);at=end;continue;
            }
            char c=text.charAt(at);
            if(c=='\''||c=='"'){
                int end=cssQuote(text,at);
                out.append(text,at,end);at=end;continue;
            }
            if(matches(text,at,"@import")&&at+7<text.length()&&Character.isWhitespace(text.charAt(at+7))){
                int value=space(text,at+7);
                if(value<text.length()&&(text.charAt(value)=='\''||text.charAt(value)=='"')){
                    int end=cssQuote(text,value);
                    if(end>value+1&&text.charAt(end-1)==text.charAt(value)){
                        String data=asset(from,text.substring(value+1,end-1),depth,"css");
                        if(data!=null){
                            out.append(text,at,value);
                            append(out,"\""+data+"\"",text.substring(value,end),text.length()-end);
                            at=end;continue;
                        }
                    }
                }
            }
            if((at==0||!cssName(text.charAt(at-1)))&&matches(text,at,"url(")){
                int start=space(text,at+4), close=-1;
                String raw=null;
                if(start<text.length()&&(text.charAt(start)=='\''||text.charAt(start)=='"')){
                    int end=cssQuote(text,start), p=space(text,end);
                    if(end>start+1&&p<text.length()&&text.charAt(end-1)==text.charAt(start)&&text.charAt(p)==')'){
                        raw=text.substring(start+1,end-1);close=p;
                    }
                } else {
                    int p=text.indexOf(')',start);
                    if(p>=0&&p-start<2048){raw=text.substring(start,p).trim();close=p;}
                }
                if(raw!=null){
                    String data=asset(from,raw,depth,"any");
                    if(data!=null){
                        append(out,"url(\""+data+"\")",text.substring(at,close+1),text.length()-close-1);
                        at=close+1;continue;
                    }
                }
            }
            out.append(c);at++;
        }
        return out.toString();
    }

    private String asset(String from,String href,int depth,String expected) {
        String relative=resolve(from,href);
        if(relative==null)return null;
        String mime=assetMime(relative);
        if(mime==null||("css".equals(expected)&&!"text/css".equals(mime))
                ||("binary".equals(expected)&&"text/css".equals(mime)))return null;
        if(cache.containsKey(relative))return cache.get(relative);
        if(requests>=MAX_REFERENCES||depth>=MAX_DEPTH||remaining<1){limited=true;return null;}
        if(inProgress.contains(relative))return null;
        check();
        requests++;
        inProgress.push(relative);
        try {
            boolean css="text/css".equals(mime);
            byte[] bytes=reader.read(relative,Math.min(remaining,css?MAX_CSS:MAX_ASSET));
            if(bytes==null){cache.put(relative,null);return null;}
            if(bytes.length>remaining||bytes.length>(css?MAX_CSS:MAX_ASSET)){limited=true;return null;}
            remaining-=bytes.length;
            if(css){
                String rewritten=css(new String(bytes,StandardCharsets.UTF_8),relative,depth+1);
                if(rewritten.length()>MAX_OUT/2){limited=true;return null;}
                bytes=rewritten.getBytes(StandardCharsets.UTF_8);
            }
            if(bytes.length>MAX_OUT/2){limited=true;return null;}
            String inline="data:"+mime+(css?";charset=utf-8":"")+";base64,"+Base64.getEncoder().encodeToString(bytes);
            if(css && inline.length()>remaining+MAX_CSS){limited=true;return null;}
            if(css)remaining=Math.max(0,remaining-inline.length());
            cache.put(relative,inline); embedded++;
            return inline;
        } catch(java.util.concurrent.CancellationException cancelled) { throw cancelled; }
        catch(Exception unreadable) { cache.put(relative,null);return null; }
        finally {inProgress.pop();}
    }

    static String resolve(String from,String raw) {
        if(raw==null||raw.length()>1024)return null;
        String value=raw.trim().replace("&amp;","&");
        String lower=value.toLowerCase(Locale.ROOT);
        if(value.isEmpty()||value.startsWith("#")||value.startsWith("//")
                ||lower.contains("%2f")||lower.contains("%5c")||value.indexOf('\\')>=0)return null;
        try {
            URI uri=new URI(value.replace(" ","%20"));
            if(uri.isAbsolute()||uri.getRawAuthority()!=null)return null;
            String path=uri.getPath();
            if(path==null||path.isEmpty()||path.length()>1024||path.contains("%")||path.contains("\\")||path.contains(":"))return null;
            ArrayDeque<String> parts=new ArrayDeque<>();
            if(!path.startsWith("/")&&from.lastIndexOf('/')>=0)
                for(String part:from.substring(0,from.lastIndexOf('/')).split("/"))parts.addLast(part);
            for(String part:path.split("/",-1)){
                if(part.isEmpty()||part.equals("."))continue;
                if(part.equals("..")){
                    if(parts.isEmpty())return null;
                    parts.removeLast();continue;
                }
                if(part.startsWith(".")||part.length()>255||parts.size()>=16)return null;
                for(int i=0;i<part.length();i++)if(Character.isISOControl(part.charAt(i))
                        ||part.charAt(i)=='<'||part.charAt(i)=='>'||part.charAt(i)=='"')return null;
                parts.addLast(part);
            }
            return parts.isEmpty()?null:String.join("/",parts);
        } catch(Exception invalid){return null;}
    }

    static String assetMime(String path) {
        String lower=path.substring(path.lastIndexOf('/')+1).toLowerCase(Locale.ROOT);
        int dot=lower.lastIndexOf('.');
        if(dot<=0)return null;
        switch(lower.substring(dot+1)){
            case "css":return "text/css";
            case "png":return "image/png";
            case "jpg":case "jpeg":return "image/jpeg";
            case "gif":return "image/gif";
            case "webp":return "image/webp";
            case "svg":return "image/svg+xml";
            case "avif":return "image/avif";
            case "bmp":return "image/bmp";
            case "ico":return "image/x-icon";
            case "woff":return "font/woff";
            case "woff2":return "font/woff2";
            case "ttf":return "font/ttf";
            case "otf":return "font/otf";
            case "mp3":return "audio/mpeg";
            case "ogg":return "audio/ogg";
            case "wav":return "audio/wav";
            case "mp4":return "video/mp4";
            case "webm":return "video/webm";
            default:return null;
        }
    }
    private void append(StringBuilder out,String replacement,String original,int tail){
        if(out.length()+(long)replacement.length()+tail>MAX_OUT){limited=true;out.append(original);}
        else out.append(replacement);
    }
    private void check(){if(cancelled.getAsBoolean()||Thread.currentThread().isInterrupted())
        throw new java.util.concurrent.CancellationException();}
    private static String escapeAttr(String text){return text.replace("&","&amp;").replace("\"","&quot;").replace("<","&lt;");}
    private static boolean cssName(char c){return Character.isLetterOrDigit(c)||c=='-'||c=='_';}
    private static boolean matches(String text,int at,String value){return text.regionMatches(true,at,value,0,value.length());}
    private static int space(String text,int at){while(at<text.length()&&Character.isWhitespace(text.charAt(at)))at++;return at;}
    private static int cssQuote(String text,int at){
        char quote=text.charAt(at++);
        while(at<text.length()){
            char c=text.charAt(at++);
            if(c==quote)return at;
            if(c=='\\'&&at<text.length())at++;
        }
        return at;
    }
    private static int endTag(String text,int at) {
        char quote=0;
        for(;at<text.length();at++){
            char c=text.charAt(at);
            if(quote!=0){if(c==quote)quote=0;}
            else if(c=='\''||c=='"')quote=c;
            else if(c=='>')return at;
        }
        return -1;
    }
    private static int findClosing(String source,int from,String tag){
        for(int i=source.indexOf('<',from);i>=0;i=source.indexOf('<',i+1)){
            int after=i+2+tag.length();
            if(after<source.length()&&source.charAt(i+1)=='/'&&matches(source,i+2,tag)
                    &&(Character.isWhitespace(source.charAt(after))||source.charAt(after)=='>'))return i;
        }
        return -1;
    }
}
