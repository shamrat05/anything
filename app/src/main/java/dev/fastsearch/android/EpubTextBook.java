package dev.fastsearch.android;

import java.io.*;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

/** Passive, edition-scoped access to one chapter at a time. Never extracts or opens links. */
final class EpubTextBook {
    private static final String CONTAINER="urn:oasis:names:tc:opendocument:xmlns:container",OPF="http://www.idpf.org/2007/opf";
    private static final String HTML="http://www.w3.org/1999/xhtml",EPUB="http://www.idpf.org/2007/ops",NCX="http://www.daisy.org/z3986/2005/ncx/";
    private static final String DC="http://purl.org/dc/elements/1.1/";
    private static final int MAX_PART=2*1024*1024,MAX_TEXT=240_000,MAX_CHAPTERS=600,MAX_NODES=70_000,MAX_DEPTH=80;
    private static final long MAX_BOOK=128L*1024*1024;
    static final int MAX_INLINE=8,MAX_INLINE_SOURCE=768*1024,MAX_INLINE_TOTAL=2*1024*1024;
    private static final Pattern KNOWN_DTD=Pattern.compile(
            "<!DOCTYPE\\s+(?:html\\s+PUBLIC\\s+[\"']-//W3C//DTD XHTML (?:1\\.1|1\\.0 (?:Strict|Transitional))//EN[\"']\\s+[\"']http://www\\.w3\\.org/TR/xhtml(?:11|1)/DTD/xhtml(?:11|1-(?:strict|transitional))\\.dtd[\"']|ncx\\s+PUBLIC\\s+[\"']-//NISO//DTD ncx 2005-1//EN[\"']\\s+[\"']http://www\\.daisy\\.org/z3986/2005/ncx-2005-1\\.dtd[\"']|html)\\s*>");
    static final class Chapter {
        final String title,path;
        Chapter(String title,String path){this.title=title;this.path=path;}
    }
    static final class Image {
        final int start,end;
        final String alt;
        private final byte[] bytes;
        Image(int start,int end,String alt,byte[] bytes){this.start=start;this.end=end;this.alt=alt;this.bytes=bytes;}
        byte[] encoded(){return bytes;}
    }
    private static final class Reference {
        final int start,end;
        final String alt,src;
        Reference(int start,int end,String alt,String src){this.start=start;this.end=end;this.alt=alt;this.src=src;}
    }
    static final class Page {
        final String title,language,text,chapterIssue;
        final List<Chapter> chapters;
        final List<Image> images;
        final int index;
        final boolean rtl,limited;
        Page(String title,String language,List<Chapter> chapters,int index,boolean rtl,boolean limited,String text,String chapterIssue,List<Image> images){
            this.images=Collections.unmodifiableList(new ArrayList<>(images));
            this.title=title;this.language=language;this.chapters=Collections.unmodifiableList(new ArrayList<>(chapters));
            this.index=index;this.rtl=rtl;this.limited=limited;this.text=text;this.chapterIssue=chapterIssue;
        }
    }
    private final FileChannel file;
    private final Map<String,ZipDirectory.Entry> entries=new HashMap<>();
    private EpubTextBook(FileChannel file)throws IOException{
        this.file=file;
        if(file.size()>MAX_BOOK)throw new IOException("EPUB files over 128 MiB need a dedicated ebook app.");
        ZipDirectory.Listing list=ZipDirectory.readForIntegrity(file);
        if(list.truncated)throw limit();
        for(ZipDirectory.Entry entry:list.entries){
            PreviewText.cancelled();
            String raw=entry.rawName;
            if(raw==null||!ZipDirectory.safeLabel(raw).equals(raw)||entry.special||entry.encrypted)throw unsupported();
            String name=entry.directory?raw.substring(0,raw.length()-1):raw;
            if(!validPath(name)||entries.put(name,entry)!=null)throw unsupported();
        }
        if(entries.containsKey("META-INF/encryption.xml"))throw new IOException("Encrypted or obfuscated EPUB content is not supported.");
        ZipDirectory.Entry mime=entries.get("mimetype");
        // Many tools pack this marker a little differently; what it says matters, not how it is stored.
        if(mime!=null&&(mime.directory||!new String(bytes("mimetype",256),StandardCharsets.US_ASCII).trim().equals("application/epub+zip")))
            throw unsupported();
        if(!entries.containsKey("META-INF/container.xml"))throw unsupported();
    }
    static Page read(FileChannel file,int requested)throws IOException{
        EpubTextBook book=new EpubTextBook(file);
        Container root=new Container();
        book.parse("META-INF/container.xml",root);
        if(root.path==null||!validPath(root.path))throw unsupported();
        PackagePack pkg=new PackagePack(root.path);
        book.parse(root.path,pkg);
        if(pkg.spine.isEmpty())throw unsupported();
        Map<String,String> labels=new HashMap<>();
        Ref nav=pkg.nav;
        if(nav!=null&&!book.exists(nav.path))nav=null;
        if(nav==null&&pkg.ncx!=null){Ref old=pkg.manifest.get(pkg.ncx);if(old!=null&&old.type.equals("application/x-dtbncx+xml")&&book.exists(old.path))nav=old;}
        if(nav!=null){
            Nav handler=new Nav(nav.path,nav.type.equals("application/x-dtbncx+xml"));
            // EPUB outline is optional for this text reader; the safe spine remains available.
            try{book.parse(nav.path,handler);labels=handler.labels;}catch(IOException invalidNav){PreviewText.cancelled();}
        }
        ArrayList<Chapter> chapters=new ArrayList<>();
        boolean limited=false;
        for(String id:pkg.spine){
            Ref ref=pkg.manifest.get(id);
            if(ref==null){limited=true;continue;}
            if(!ref.type.equals("application/xhtml+xml")||!book.exists(ref.path)){limited=true;continue;}
            chapters.add(new Chapter(labels.getOrDefault(ref.path,"Chapter "+(chapters.size()+1)),ref.path));
        }
        if(chapters.isEmpty())throw new IOException("This EPUB has no supported XHTML text chapters.");
        int index=Math.max(0,Math.min(requested,chapters.size()-1));
        Body body=new Body();
        String chapterIssue=null;
        try{book.parse(chapters.get(index).path,body);}
        catch(IOException invalidChapter){
            PreviewText.cancelled();
            chapterIssue="This chapter could not be read safely. Choose another chapter in Contents.";
        }
        String title=clean(pkg.title.toString(),160),lang=clean(pkg.language.toString(),32);
        boolean rtl=body.direction!=0?body.direction==1:pkg.rtl;
        List<Image> images=chapterIssue==null?book.inlineImages(root.path,pkg,chapters.get(index).path,body.images):Collections.emptyList();
        return new Page(title.isEmpty()?"EPUB":title,lang,chapters,index,rtl,limited||body.clipped||chapterIssue!=null,
                chapterIssue==null?body.out.toString().trim():"",chapterIssue,images);
    }
    private List<Image> inlineImages(String opf,PackagePack pkg,String chapter,List<Reference> refs)throws IOException{
        if(refs.isEmpty())return Collections.emptyList();
        // Strict package scope: the chapter and asset must both be under the selected OPF's directory.
        int slash=opf.lastIndexOf('/');
        String prefix=slash<0?"":opf.substring(0,slash+1);
        if(!chapter.startsWith(prefix))return Collections.emptyList();
        Map<String,String> allowed=new HashMap<>();
        Set<String> ambiguous=new HashSet<>();
        for(Ref ref:pkg.manifest.values()){
            if(ref.path==null||!ref.path.startsWith(prefix)||!exists(ref.path))continue;
            String old=allowed.putIfAbsent(ref.path,ref.type);
            if(old!=null&&!old.equals(ref.type))ambiguous.add(ref.path);
        }
        Map<String,byte[]> decoded=new HashMap<>();
        int remaining=MAX_INLINE_TOTAL;
        List<Image> images=new ArrayList<>();
        for(Reference ref:refs){
            PreviewText.cancelled();
            String path=resolve(chapter,ref.src);
            // Fragments, embedded data, remote references, and CSS image resolution are not supported.
            if(path==null||ref.src.indexOf('#')>=0||ambiguous.contains(path))continue;
            String type=allowed.get(path);
            if(!"image/png".equals(type)&&!"image/jpeg".equals(type))continue;
            byte[] encoded=decoded.get(path);
            if(!decoded.containsKey(path)){
                ZipDirectory.Entry entry=entries.get(path);
                if(entry==null||entry.size<8||entry.size>Math.min(remaining,MAX_INLINE_SOURCE))continue;
                // Charge ZIP work even on a malformed asset. A repeated image reuses its verified bytes.
                remaining-=(int)entry.size;
                try{
                    encoded=bytes(path,MAX_INLINE_SOURCE);
                    if(!EpubRasterAsset.matches(type,encoded))encoded=null;
                }catch(IOException invalid){PreviewText.cancelled();encoded=null;}
                decoded.put(path,encoded);
            }
            if(encoded!=null)images.add(new Image(ref.start,ref.end,ref.alt,encoded));
        }
        return images;
    }
    private boolean exists(String path){ZipDirectory.Entry e=entries.get(path);return e!=null&&!e.directory;}
    private byte[] bytes(String path,int maximum)throws IOException{
        ZipDirectory.Entry e=entries.get(path);
        if(e==null||e.directory||e.crc<0)throw unsupported();
        if(e.size>maximum||e.compressedSize>maximum+65536L)throw limit();
        checkLocalName(e);
        CRC32 crc=new CRC32();
        ByteArrayOutputStream out=new ByteArrayOutputStream((int)e.size);
        try(InputStream in=ZipDirectory.open(file,e)){
            byte[] work=new byte[8192];
            while(true){PreviewText.cancelled();int n=in.read(work,0,Math.min(work.length,(int)e.size-out.size()+1));
                if(n<0)break;if(n==0||n>e.size-out.size())throw unsupported();out.write(work,0,n);crc.update(work,0,n);}
        }
        if(out.size()!=e.size||e.crc!=crc.getValue())throw unsupported();
        return out.toByteArray();
    }
    private void checkLocalName(ZipDirectory.Entry e)throws IOException{
        ByteBuffer header=ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
        if(e.offset<0||e.offset>e.boundary-30)throw unsupported();
        fill(header,e.offset);
        if(header.getInt(0)!=0x04034b50)throw unsupported();
        int count=header.getShort(26)&65535;
        if(count<1||count>ZipDirectory.MAX_NAME_BYTES||e.offset+30+count>e.boundary)throw unsupported();
        ByteBuffer name=ByteBuffer.allocate(count);fill(name,e.offset+30);
        Charset cs=(e.flags&2048)!=0?StandardCharsets.UTF_8:legacy();
        if(!e.rawName.equals(decode(name.array(),cs)))throw unsupported();
    }
    private static final Pattern NAMED=Pattern.compile("&([A-Za-z][A-Za-z0-9]{1,30});");
    /** The named characters of web pages, such as a copyright sign, as numbers an XML reader knows. */
    private static String named(String xml){
        java.util.regex.Matcher found=NAMED.matcher(xml);if(!found.find())return xml;
        Map<String,String> known=new HashMap<>();StringBuilder out=new StringBuilder(xml.length()+64);int last=0;
        do{
            String name=found.group(1);
            if(name.equals("lt")||name.equals("gt")||name.equals("amp")||name.equals("quot")||name.equals("apos"))continue;
            String value=known.get(name);
            if(value==null){
                String text=android.text.Html.fromHtml("&"+name+";",android.text.Html.FROM_HTML_MODE_LEGACY).toString();
                value=text.isEmpty()||text.startsWith("&"+name)?"\ufffd":"&#"+text.codePointAt(0)+";";known.put(name,value);
            }
            out.append(xml,last,found.start()).append(value);last=found.end();
        }while(found.find());
        return out.append(xml,last,xml.length()).toString();
    }
    private void fill(ByteBuffer buffer,long offset)throws IOException{
        while(buffer.hasRemaining()){PreviewText.cancelled();int n=file.read(buffer,offset+buffer.position());if(n<=0)throw unsupported();}
    }
    private static Charset legacy(){try{return Charset.forName("Cp437");}catch(Exception ignored){return StandardCharsets.ISO_8859_1;}}
    private void parse(String path,Scan handler)throws IOException{
        byte[] raw=bytes(path,MAX_PART);
        Charset charset=StandardCharsets.UTF_8;
        if(raw.length>=2){int a=raw[0]&255,b=raw[1]&255;
            if(a==0xfe&&b==0xff||a==0xff&&b==0xfe)charset=StandardCharsets.UTF_16;
            else if(a==0&&b==60)charset=StandardCharsets.UTF_16BE;
            else if(a==60&&b==0)charset=StandardCharsets.UTF_16LE;}
        String xml=decode(raw,charset);
        if(xml.startsWith("\ufeff"))xml=xml.substring(1);
        int start=xml.indexOf("<!DOCTYPE");
        if(start>=0){
            int next=xml.indexOf('>',start);
            // Any plain declaration is dropped unread; one that brings its own definitions is refused.
            if(next<0||next-start>600||xml.substring(start,next+1).indexOf('[')>=0)throw unsupported();
            xml=xml.substring(0,start)+xml.substring(next+1);
            if(xml.contains("<!DOCTYPE"))throw unsupported();
        }
        if(handler instanceof Body||handler instanceof Nav)xml=named(xml);
        if(xml.contains("<!ENTITY"))throw unsupported();
        try{
            SAXParserFactory factory=SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);factory.setValidating(false);
            XMLReader reader=factory.newSAXParser().getXMLReader();
            reader.setEntityResolver((a,b)->{throw new SAXException("EPUB external entities are disabled");});
            reader.setContentHandler(handler);reader.setErrorHandler(handler);
            reader.parse(new InputSource(new StringReader(xml)));
            if(!handler.valid)throw unsupported();
        }catch(IOException error){throw error;}
        catch(Exception invalid){PreviewText.cancelled();throw unsupported();}
    }
    private static String decode(byte[] bytes,Charset charset)throws IOException{
        try{return charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();}
        catch(CharacterCodingException invalid){throw unsupported();}
    }
    private static boolean validPath(String path){
        if(path==null||path.length()==0||path.length()>1024||path.startsWith("/")||path.indexOf('\\')>=0||path.indexOf(':')>=0)return false;
        for(String segment:path.split("/",-1))if(segment.isEmpty()||segment.equals(".")||segment.equals(".."))return false;
        return ZipDirectory.safeLabel(path).equals(path);
    }
    static String resolve(String base,String href){
        if(href==null||href.length()==0||href.length()>1536||href.indexOf('\\')>=0)return null;
        try{
            URI uri=new URI(href);
            if(uri.isAbsolute()||uri.getRawAuthority()!=null||uri.getRawQuery()!=null)return null;
            String raw=uri.getRawPath(),decoded=uri.getPath();
            if(raw==null||raw.startsWith("/")||decoded==null||raw.toLowerCase(Locale.ROOT).matches(".*%(?:2f|5c|2e|00|25).*"))return null;
            if(raw.isEmpty())return uri.getRawFragment()!=null?base:null;
            ArrayDeque<String> stack=new ArrayDeque<>();
            for(String piece:base.split("/"))stack.add(piece);
            stack.removeLast();
            for(String piece:decoded.split("/",-1)){
                if(piece.equals("..")){if(stack.isEmpty())return null;stack.removeLast();}
                else if(!piece.equals("."))stack.add(piece);
            }
            String result=String.join("/",stack);
            return validPath(result)?result:null;
        }catch(URISyntaxException invalid){return null;}
    }
    private abstract static class Scan extends DefaultHandler{
        int depth,nodes;boolean valid;
        final String[] path=new String[MAX_DEPTH+1];
        @Override public final void startElement(String ns,String local,String raw,Attributes a)throws SAXException{
            if(++depth>MAX_DEPTH||++nodes>MAX_NODES||a.getLength()>120)throw new SAXException("EPUB limit");
            pulse();path[depth]=local;open(ns,local,a);
        }
        @Override public final void endElement(String ns,String local,String raw)throws SAXException{close(ns,local);path[depth--]=null;}
        void pulse()throws SAXException{if((nodes&63)==0&&Thread.currentThread().isInterrupted())throw new SAXException("Canceled");}
        void open(String ns,String local,Attributes a)throws SAXException{}
        void close(String ns,String local)throws SAXException{}
        boolean at(int d,String name){return name.equals(path[d]);}
        @Override public void error(SAXParseException issue)throws SAXException{throw issue;}
        @Override public void fatalError(SAXParseException issue)throws SAXException{throw issue;}
    }
    private static final class Container extends Scan{
        String path;
        @Override void open(String ns,String l,Attributes a){
            if(depth==1)valid=CONTAINER.equals(ns)&&l.equals("container");
            if(valid&&CONTAINER.equals(ns)&&depth==3&&at(2,"rootfiles")&&l.equals("rootfile")&&path==null
                    &&"application/oebps-package+xml".equals(a.getValue("media-type")))path=a.getValue("full-path");
        }
    }
    private static final class Ref{
        final String path,type;
        Ref(String path,String type){this.path=path;this.type=type;}
    }
    private static final class PackagePack extends Scan{
        final String base;
        final Map<String,Ref> manifest=new LinkedHashMap<>();
        final List<String> spine=new ArrayList<>();
        final StringBuilder title=new StringBuilder(),language=new StringBuilder();
        Ref nav;String ncx;boolean rtl;
        int titleAt,langAt;
        PackagePack(String base){this.base=base;}
        @Override void open(String ns,String l,Attributes a)throws SAXException{
            if(depth==1){String v=a.getValue("version");valid=OPF.equals(ns)&&l.equals("package")&&v!=null&&(v.startsWith("2.")||v.startsWith("3."));}
            if(!valid)return;
            if(depth==2&&OPF.equals(ns)&&l.equals("spine")){ncx=a.getValue("toc");rtl="rtl".equals(a.getValue("page-progression-direction"));}
            if(depth==3&&at(2,"manifest")&&l.equals("item")&&OPF.equals(ns)){
                String id=a.getValue("id"),type=a.getValue("media-type"),href=resolve(base,a.getValue("href"));
                if(id==null||id.length()>160||type==null||type.length()>120||manifest.size()>=1600||manifest.containsKey(id))
                    throw new SAXException("EPUB manifest");
                Ref ref=new Ref(href,type);manifest.put(id,ref);
                if(type.equals("application/xhtml+xml")&&token(a.getValue("properties"),"nav"))nav=ref;
            }
            if(depth==3&&at(2,"spine")&&l.equals("itemref")&&OPF.equals(ns)){
                String id=a.getValue("idref");
                if(id==null||id.length()>160||spine.size()>=MAX_CHAPTERS)throw new SAXException("EPUB spine");
                if(!"no".equals(a.getValue("linear")))spine.add(id);
            }
            if(depth==3&&DC.equals(ns)&&at(2,"metadata")){
                if(l.equals("title")&&title.length()==0)titleAt=depth;
                if(l.equals("language")&&language.length()==0)langAt=depth;
            }
        }
        @Override void close(String ns,String l){if(depth==titleAt)titleAt=0;if(depth==langAt)langAt=0;}
        @Override public void characters(char[] c,int s,int n){if(titleAt>0)append(title,c,s,n,160);if(langAt>0)append(language,c,s,n,32);}
    }
    private static final class Nav extends Scan{
        final String base;
        final boolean ncx;
        final Map<String,String> labels=new LinkedHashMap<>();
        int toc,link,suppressed;
        String target;
        final StringBuilder label=new StringBuilder();
        final Point[] points=new Point[MAX_DEPTH+1];
        private static final class Point{String target;final StringBuilder label=new StringBuilder();}
        Nav(String base,boolean ncx){this.base=base;this.ncx=ncx;}
        @Override void open(String ns,String l,Attributes a){
            if(depth==1)valid=ncx?NCX.equals(ns)&&l.equals("ncx"):HTML.equals(ns)&&l.equals("html");
            if(!valid)return;
            if(ncx){
                if(!NCX.equals(ns))return;
                if(l.equals("navMap"))toc=depth;
                if(toc>0&&l.equals("navPoint"))points[depth]=new Point();
                if(toc>0&&l.equals("content")&&depth>1&&points[depth-1]!=null)points[depth-1].target=resolve(base,a.getValue("src"));
                if(toc>0&&l.equals("text")&&depth>2&&at(depth-1,"navLabel")&&points[depth-2]!=null)link=depth;
            }else{
                if(suppressed>0)return;
                if(!HTML.equals(ns)||l.equals("script")||l.equals("style")||l.equals("template")||a.getValue("hidden")!=null){suppressed=depth;return;}
                if(toc==0&&l.equals("nav")&&token(a.getValue(EPUB,"type"),"toc"))toc=depth;
                if(toc>0&&link==0&&l.equals("a")){link=depth;target=resolve(base,a.getValue("href"));label.setLength(0);}
            }
        }
        @Override void close(String ns,String l){
            if(ncx&&points[depth]!=null){Point p=points[depth];add(p.target,p.label);points[depth]=null;}
            if(link==depth){if(!ncx)add(target,label);link=0;}
            if(toc==depth)toc=0;
            if(suppressed==depth)suppressed=0;
        }
        void add(String key,StringBuilder value){String shown=clean(value.toString(),160);if(key!=null&&!shown.isEmpty()&&labels.size()<MAX_CHAPTERS)labels.putIfAbsent(key,shown);}
        @Override public void characters(char[] c,int s,int n){
            if(link>0&&suppressed==0){if(ncx)append(points[link-2].label,c,s,n,160);else append(label,c,s,n,160);}
        }
    }
    private static final class Body extends Scan{
        final StringBuilder out=new StringBuilder();
        final List<Reference> images=new ArrayList<>();
        int body,suppressed,direction,xmlBase;
        boolean foundBody,clipped,space;
        @Override void open(String ns,String l,Attributes a){
            if(xmlBase==0&&a.getValue("http://www.w3.org/XML/1998/namespace","base")!=null)xmlBase=depth;
            if(depth==1){valid=HTML.equals(ns)&&l.equals("html");direction=direction(a.getValue("dir"));}
            if(valid&&depth==2&&HTML.equals(ns)&&l.equals("body")){
                body=depth;foundBody=true;int d=direction(a.getValue("dir"));if(d!=0)direction=d;
            }
            if(body==0||suppressed>0)return;
            if(!HTML.equals(ns)||" script style template iframe object embed audio video noscript ".contains(" "+l+" ")
                    ||a.getValue("hidden")!=null||"true".equals(a.getValue("aria-hidden"))){suppressed=depth;return;}
            if(l.equals("br"))br(1);
            else if(l.equals("li")){br(1);text("• ");}
            else if(block(l))br(2);
            else if(l.equals("img")&&!clipped){
                String alt=a.getValue("alt"),src=a.getValue("src");
                alt=alt==null?"":clean(alt,300);
                int start=out.length();
                if(!alt.isEmpty())text(alt);
                if(xmlBase==0&&src!=null&&!src.isEmpty()&&src.length()<=1536&&images.size()<MAX_INLINE)
                    images.add(new Reference(start,out.length(),alt,src));
            }
        }
        @Override void close(String ns,String l){
            if(xmlBase==depth)xmlBase=0;
            if(suppressed==depth){suppressed=0;return;}
            if(suppressed==0&&body>0&&HTML.equals(ns)){if(block(l))br(2);else if(l.equals("li")||l.equals("tr"))br(1);else if(l.equals("td")||l.equals("th"))space=true;}
            if(body==depth)body=0;
            if(depth==1&&!foundBody)valid=false;
        }
        static int direction(String s){return "rtl".equals(s)?1:"ltr".equals(s)?-1:0;}
        static boolean block(String s){return " p div section article aside blockquote h1 h2 h3 h4 h5 h6 pre figure figcaption ".contains(" "+s+" ");}
        void br(int count){space=false;if(out.length()==0||clipped)return;int have=0;for(int i=out.length()-1;i>=0&&out.charAt(i)=='\n';i--)have++;while(have++<count)add('\n');}
        void add(char c){if(out.length()<MAX_TEXT)out.append(c);else clipped=true;}
        void text(String s){char[] c=s.toCharArray();characters(c,0,c.length);}
        @Override public void characters(char[] c,int s,int n){
            if(body==0||suppressed>0||clipped)return;
            for(int i=s;i<s+n;i++){char ch=c[i];
                if(Character.isWhitespace(ch)||ch==160){space=true;continue;}
                if(Character.isISOControl(ch))continue;
                if(space&&out.length()>0&&out.charAt(out.length()-1)!='\n')add(' ');
                space=false;add(ch);
            }
        }
    }
    private static boolean token(String list,String key){return list!=null&&list.length()<800&&Arrays.asList(list.trim().split("\\s+")).contains(key);}
    private static void append(StringBuilder out,char[] c,int s,int n,int max){int room=max-out.length();if(room>0)out.append(c,s,Math.min(n,room));}
    private static String clean(String value,int cap){String s=ZipDirectory.safeLabel(value).replaceAll("\\s+"," ").trim();return s.substring(0,Math.min(cap,s.length()));}
    private static IOException unsupported(){return new IOException("This EPUB is damaged, unsafe, or uses an unsupported structure.");}
    private static IOException limit(){return new IOException("This EPUB exceeds the safe reading limits.");}
}
