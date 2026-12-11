package dev.fastsearch.android;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Direct file choices declared by the top document, never observed network requests. */
final class BrowserMediaChoices {
    private static final int MAX_CHOICES=16, MAX_URL=2048, MAX_MIME=128, MAX_QUALITY=40;
    private static final int MAX_REPLY=48_000;
    private static final Pattern VERTICAL=Pattern.compile("^(144|240|360|480|540|576|720|900|1080|1440|2160|2880|4320)p?$");
    private static final Pattern DIMENSIONS=Pattern.compile("^([0-9]{2,4})\\s*[x×]\\s*([0-9]{2,4})$");

    // Evaluate once after a deliberate tap. Only direct attributes in the current, rendered
    // top document: no network, frames or global player state. The visible active source only
    // changes ordering when it exactly matches a vetted declared file, never candidate eligibility.
    static final String INSPECT_SCRIPT=
            "(function(){'use strict';if(window!==window.top||location.protocol!=='https:')return [];"
            +"var rows=[],playing=[],walker=document.createTreeWalker(document.documentElement,1),el=walker.currentNode;"
            +"function shown(n){var r=n.getBoundingClientRect();if(r.width<=0||r.height<=0)return false;"
            +" var depth=0;for(;n&&depth<32;n=n.parentElement,depth++){var s=getComputedStyle(n);"
            +" if(n.hasAttribute('hidden')||n.getAttribute('aria-hidden')==='true'||s.display==='none'"
            +" ||s.visibility==='hidden'||s.visibility==='collapse'||Number(s.opacity)===0||s.contentVisibility==='hidden')return false;}return !n;}"
            +"function eligibleVideo(n){if(n.mediaKeys||n.srcObject||(n.getAttribute('crossorigin')||'').trim().toLowerCase()==='use-credentials'"
            +" ||/(^|\\s)nodownload(\\s|$)/i.test(n.getAttribute('controlslist')||''))return false;"
            +" return shown(n);}"
            +"function add(n,attr,video){var raw=n.getAttribute(attr);if(!raw||raw.length>"+MAX_URL+"||/[?#]/.test(raw))return;"
            +" var u;try{u=new URL(raw,document.baseURI);}catch(ignore){return;}"
            +" if(u.protocol!=='https:'||u.port||u.username||u.password||u.search||u.hash||u.href.length>"+MAX_URL
            +" ||!/[.](mp4|webm|ogv|m4v|mov)$/i.test(u.pathname))return;"
            +" var t=n.getAttribute('type')||'',q=n.getAttribute('data-quality')||n.getAttribute('data-resolution')||n.getAttribute('label')||'';"
            +" if(t.length>"+MAX_MIME+")return;if(q.length>"+MAX_QUALITY+")q='';"
            +" var target=video&&!video.paused&&!video.ended&&video.readyState>=2&&video.currentSrc===u.href?playing:rows;"
            +" if(target.length<"+MAX_CHOICES+")target.push([u.href,t,q]);}"
            +"for(var i=0;el&&i<2048;i++,el=walker.nextNode()){"
            +" if(el.tagName==='VIDEO'&&el.hasAttribute('src')&&eligibleVideo(el))add(el,'src',el);"
            +" else if(el.tagName==='SOURCE'&&el.parentElement&&el.parentElement.tagName==='VIDEO'"
            +" &&!el.hasAttribute('hidden')&&el.getAttribute('aria-hidden')!=='true'"
            +"&&!el.parentElement.hasAttribute('src')&&eligibleVideo(el.parentElement))add(el,'src',el.parentElement);"
            +" else if(el.tagName==='A'&&el.hasAttribute('download')&&el.hasAttribute('href')&&shown(el))add(el,'href');"
            +"}return playing.concat(rows).slice(0,"+MAX_CHOICES+");})()";

    static final class Choice {
        final URI url;
        final String label,quality,mime;
        private Choice(URI url,String label,String quality,String mime){
            this.url=url;this.label=label;this.quality=quality;this.mime=mime;
        }
    }

    private BrowserMediaChoices(){}

    static List<Choice> parse(String evaluation,URI activePage){
        if(activePage==null||BrowserRules.browsingHttps(activePage.toString())==null
                ||evaluation==null||evaluation.length()>MAX_REPLY)return Collections.emptyList();
        try{
            Reply reply=new Reply(evaluation);
            Map<String,Choice> unique=new LinkedHashMap<>();
            Map<String,String> explicitQualities=new LinkedHashMap<>();
            reply.expect('[');
            if(!reply.take(']')){
                int rows=0;
                do{
                    if(++rows>MAX_CHOICES)throw new IllegalArgumentException("too many sources");
                    reply.expect('[');
                    String url=reply.string(MAX_URL);reply.expect(',');
                    String mime=reply.string(MAX_MIME);reply.expect(',');
                    String quality=reply.string(MAX_QUALITY);
                    reply.expect(']');
                    Choice choice=choice(url,mime,quality);
                    if(choice==null)continue;
                    String key=choice.url.getHost().toLowerCase(Locale.ROOT)+choice.url.getRawPath();
                    Choice previous=unique.get(key);
                    if(previous==null)unique.put(key,choice);
                    if(!choice.quality.isEmpty()){
                        String prior=explicitQualities.putIfAbsent(key,choice.quality);
                        if(prior!=null&&!prior.equals(choice.quality))explicitQualities.put(key,"");
                    }
                }while(reply.take(','));
                reply.expect(']');
            }
            reply.end();
            List<Choice> choices=new ArrayList<>(unique.size());
            for(Map.Entry<String,Choice> entry:unique.entrySet()){
                Choice value=entry.getValue();
                String quality=explicitQualities.getOrDefault(entry.getKey(),"");
                choices.add(quality.equals(value.quality)?value:new Choice(value.url,value.label,quality,value.mime));
            }
            return Collections.unmodifiableList(choices);
        }catch(IllegalArgumentException malformed){return Collections.emptyList();}
    }

    private static Choice choice(String raw,String declaration,String description){
        URI url=BrowserRules.https(raw);
        if(url==null||url.getRawQuery()!=null||url.getRawFragment()!=null||url.getPath()==null)return null;
        String rawPath=url.getRawPath().toLowerCase(Locale.ROOT);
        // Require a plain, direct filename suffix; no encoded separators or hidden/multi-decoded route.
        if(rawPath.startsWith("//")||rawPath.contains("%2f")||rawPath.contains("%5c")||rawPath.contains("%25")||rawPath.contains("%3f")
                ||rawPath.contains("%23")||rawPath.contains(";")||rawPath.contains("%3b"))return null;
        String path=url.getPath();
        if(path.codePoints().anyMatch(cp->Character.isISOControl(cp)||Character.getType(cp)==Character.FORMAT
                ||Character.getType(cp)==Character.SURROGATE||Character.getType(cp)==Character.LINE_SEPARATOR
                ||Character.getType(cp)==Character.PARAGRAPH_SEPARATOR||cp==0xfffd))return null;
        for(String part:path.split("/"))if(part.equals(".")||part.equals(".."))return null;
        int dot=rawPath.lastIndexOf('.');
        if(dot<0)return null;
        String ext=rawPath.substring(dot+1),mime;
        switch(ext){
            case "mp4":mime="video/mp4";break;
            case "webm":mime="video/webm";break;
            case "ogv":mime="video/ogg";break;
            case "m4v":mime="video/x-m4v";break;
            case "mov":mime="video/quicktime";break;
            default:return null;
        }
        int semi=declaration.indexOf(';');
        String base=(semi<0?declaration:declaration.substring(0,semi)).trim().toLowerCase(Locale.ROOT);
        if(!base.isEmpty()&&!mime.equals(base)&&!("m4v".equals(ext)&&"video/mp4".equals(base)))return null;
        String file=path.substring(path.lastIndexOf('/')+1).replaceAll("[^\\p{L}\\p{M}\\p{N}._ -]","_")
                .replaceAll("^[ ._-]+|[ .]+$","");
        if(file.length()<=ext.length()+1)file="Video."+ext;
        if(file.codePointCount(0,file.length())>64)file=file.substring(0,file.offsetByCodePoints(0,58))+"…."+ext;
        return new Choice(url,file,quality(description),mime);
    }

    private static String quality(String declared){
        String label=declared.trim().toLowerCase(Locale.ROOT);
        Matcher vertical=VERTICAL.matcher(label);
        if(vertical.matches())return vertical.group(1)+"p";
        Matcher dimensions=DIMENSIONS.matcher(label);
        if(dimensions.matches()){
            int w=Integer.parseInt(dimensions.group(1)),h=Integer.parseInt(dimensions.group(2));
            if(w>=100&&h>=100&&w<=8192&&h<=8192)return w+" × "+h;
        }
        switch(label){
            case "sd":return "SD";
            case "hd":return "HD";
            case "full hd":case "fhd":return "Full HD";
            case "uhd":return "UHD";
            case "4k":case "8k":return label.toUpperCase(Locale.ROOT);
            default:return "";
        }
    }

    /** Strict bounded JSON subset for WebView's flat string tuples. Rejects trailing content. */
    private static final class Reply {
        private final String content;
        private int pos;
        Reply(String content){this.content=content;}
        String string(int maximum){
            expect('"');
            StringBuilder value=new StringBuilder();
            while(pos<content.length()){
                char c=content.charAt(pos++);
                if(c=='"')return value.toString();
                if(c<32)break;
                if(c=='\\'){
                    if(pos>=content.length())break;
                    switch(content.charAt(pos++)){
                        case '"':c='"';break;
                        case '\\':c='\\';break;
                        case '/':c='/';break;
                        case 'b':c='\b';break;
                        case 'f':c='\f';break;
                        case 'n':c='\n';break;
                        case 'r':c='\r';break;
                        case 't':c='\t';break;
                        case 'u':c=hexChar();break;
                        default:throw invalid();
                    }
                }
                value.append(c);
                if(value.length()>maximum)throw invalid();
            }
            throw invalid();
        }
        private char hexChar(){
            if(pos+4>content.length())throw invalid();
            int n=0;
            for(int i=0;i<4;i++){
                char c=content.charAt(pos++);
                int digit=c>='0'&&c<='9'?c-'0':c>='a'&&c<='f'?c-'a'+10:c>='A'&&c<='F'?c-'A'+10:-1;
                if(digit<0)throw invalid();
                n=n*16+digit;
            }
            return (char)n;
        }
        void expect(char c){if(!take(c))throw invalid();}
        boolean take(char c){
            whitespace();
            if(pos<content.length()&&content.charAt(pos)==c){pos++;return true;}
            return false;
        }
        void end(){whitespace();if(pos!=content.length())throw invalid();}
        private void whitespace(){
            while(pos<content.length()){
                char c=content.charAt(pos);
                if(c!=' '&&c!='\n'&&c!='\r'&&c!='\t')return;
                pos++;
            }
        }
        private static IllegalArgumentException invalid(){return new IllegalArgumentException("invalid media choices");}
    }
}
