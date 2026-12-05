package dev.fastsearch.android;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class EpubTextBookTest {
    private static final String XHTML="http://www.w3.org/1999/xhtml";
    private static final String MIME="application/epub+zip";
    private static final String C1="EPUB/chapters/chapter 1.xhtml",C2="EPUB/chapters/two.xhtml";
    private static int checks;
    private static byte[] utf8(String value){return value.getBytes(StandardCharsets.UTF_8);}
    private static void yes(boolean answer,String note){checks++;if(!answer)throw new AssertionError(note);}
    private static String body(String start,String body){return start+"<html xmlns=\""+XHTML+"\" dir=\"rtl\"><head><title>Invisible title</title></head><body>"+body+"</body></html>";}
    private static Map<String,byte[]> book(boolean modern,String c1Href){
        Map<String,byte[]> all=new LinkedHashMap<>();
        all.put("mimetype",utf8(MIME));
        all.put("META-INF/container.xml",utf8("<container xmlns=\"urn:oasis:names:tc:opendocument:xmlns:container\">"
                +"<rootfiles><rootfile full-path=\"EPUB/Book.opf\" media-type=\"application/oebps-package+xml\"/></rootfiles></container>"));
        String toc=modern?"<item id=\"toc\" href=\"nav/toc.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>"
                :"<item id=\"toc\" href=\"nav/toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>";
        all.put("EPUB/Book.opf",utf8("<package xmlns=\"http://www.idpf.org/2007/opf\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" version=\""
                +(modern?"3.0":"2.0")+"\"><metadata><dc:title>Arabic বাংলা Book</dc:title><dc:language>ar</dc:language></metadata><manifest>"
                +toc+"<item id=\"c1\" href=\""+c1Href+"\" media-type=\"application/xhtml+xml\"/>"
                +"<item id=\"c2\" href=\"chapters/two.xhtml\" media-type=\"application/xhtml+xml\"/></manifest>"
                +"<spine toc=\"toc\" page-progression-direction=\"rtl\"><itemref idref=\"c1\"/><itemref idref=\"c2\"/></spine></package>"));
        if(modern)all.put("EPUB/nav/toc.xhtml",utf8("<html xmlns=\""+XHTML+"\" xmlns:epub=\"http://www.idpf.org/2007/ops\"><body>"
                +"<nav epub:type=\"landmarks\"><a href=\"../chapters/chapter%201.xhtml\">Not a chapter label</a></nav>"
                +"<nav epub:type=\"toc\"><ol><li><a href=\"../chapters/chapter%201.xhtml#anchor\"><span>المقدمة</span></a></li>"
                +"<li><a href=\"https://example.invalid/content\">Remote</a></li>"
                +"<li><a href=\"../chapters/two.xhtml\">Second chapter</a></li></ol></nav></body></html>"));
        else all.put("EPUB/nav/toc.ncx",utf8("<!DOCTYPE ncx PUBLIC \"-//NISO//DTD ncx 2005-1//EN\" \"http://www.daisy.org/z3986/2005/ncx-2005-1.dtd\">"
                +"<ncx xmlns=\"http://www.daisy.org/z3986/2005/ncx/\"><navMap><navPoint><navLabel><text>EPUB 2 introduction</text></navLabel>"
                +"<content src=\"../chapters/chapter%201.xhtml\"/><navPoint><navLabel><text>Nested second</text></navLabel>"
                +"<content src=\"../chapters/two.xhtml#mark\"/></navPoint></navPoint></navMap></ncx>"));
        String dtd=modern?"":"<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.1//EN\" \"http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd\">";
        all.put(C1,utf8(body(dtd,"<h1>مرحبًا বাংলা</h1><p>Safe"+(modern?" ":"&nbsp;")+"text"
                +" <a href=\"https://example.invalid/exfil\">link label</a></p>"
                +"<script>never show script</script><style>never show style</style><template>never show template</template>"
                +"<iframe src=\"https://example.invalid/\">never show frame</iframe><p hidden=\"hidden\">hidden marker</p>"
                +"<p aria-hidden=\"true\">aria hidden marker</p><ul><li>Item one</li><li>Item two</li></ul>"
                +"<p><img src=\"https://example.invalid/tracker.png\" alt=\"A picture description\" /></p>")));
        all.put(C2,body("<?xml version=\"1.0\" encoding=\"UTF-16\"?>","<p>Second only 𐐀</p>").getBytes(StandardCharsets.UTF_16));
        return all;
    }
    private static Path zip(Map<String,byte[]> data)throws IOException{
        Path p=Files.createTempFile("epub-synthetic-",".epub");
        try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(p))){
            for(Map.Entry<String,byte[]> entry:data.entrySet()){
                ZipEntry z=new ZipEntry(entry.getKey());byte[] b=entry.getValue();
                if(entry.getKey().equals("mimetype")){CRC32 c=new CRC32();c.update(b);z.setMethod(ZipEntry.STORED);z.setSize(b.length);z.setCrc(c.getValue());}
                zip.putNextEntry(z);zip.write(b);zip.closeEntry();
            }
        }
        return p;
    }
    private static EpubTextBook.Page read(Path p,int i)throws IOException{
        try(FileChannel file=FileChannel.open(p,StandardOpenOption.READ)){return EpubTextBook.read(file,i);}
    }
    private static EpubTextBook.Page read(Map<String,byte[]> data,int i)throws IOException{
        Path p=zip(data);try{return read(p,i);}finally{Files.delete(p);}
    }
    private static void rejects(Map<String,byte[]> data,String label)throws Exception{
        try{read(data,0);throw new AssertionError("Accepted "+label);}catch(IOException expected){checks++;}
    }
    private static void pictureChecks()throws Exception{
        Map<String,byte[]> illustrated=book(true,"chapters/chapter%201.xhtml");
        String opf=new String(illustrated.get("EPUB/Book.opf"),StandardCharsets.UTF_8);
        opf=opf.replace("</manifest>",
                "<item id=\"a\" href=\"img/picture.png\" media-type=\"image/png\"/>"
                +"<item id=\"outside\" href=\"../outside.png\" media-type=\"image/png\"/>"
                +"<item id=\"wrong\" href=\"img/not-png.png\" media-type=\"image/png\"/>"
                +"<item id=\"too-wide\" href=\"img/huge.png\" media-type=\"image/png\"/></manifest>");
        illustrated.put("EPUB/Book.opf",utf8(opf));
        byte[] png=java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jYh8AAAAASUVORK5CYII=");
        illustrated.put("EPUB/img/picture.png",png);
        illustrated.put("EPUB/img/not-png.png",utf8("<svg>Not a raster</svg>"));
        illustrated.put("EPUB/img/unlisted.png",png);
        illustrated.put("outside.png",png);
        byte[] enormous=png.clone();enormous[16]=127;
        illustrated.put("EPUB/img/huge.png",enormous);
        illustrated.put(C1,utf8(body("","<p>Before</p><img src=\"../img/picture.png\" alt=\"Helpful alt\"/>"
                +"<p>Middle</p><img src=\"../img/picture.png\" alt=\"\"/>"
                +"<img src=\"../../outside.png\" alt=\"Outside fallback\"/>"
                +"<img src=\"../img/unlisted.png\" alt=\"Unlisted fallback\"/>"
                +"<img src=\"../img/not-png.png\" alt=\"Wrong format fallback\"/>"
                +"<img src=\"../img/huge.png\" alt=\"Huge fallback\"/>"
                +"<img src=\"https://example.invalid/p.png\" alt=\"Remote fallback\"/>"
                +"<img src=\"data:image/png;base64,AAAA\" alt=\"Embedded fallback\"/>"
                +"<img src=\"../img/picture.png#part\" alt=\"Fragment fallback\"/>"
                +"<div xml:base=\"elsewhere/\"><img src=\"../img/picture.png\" alt=\"Base fallback\"/></div>"
                +"<div hidden=\"hidden\"><img src=\"../img/picture.png\" alt=\"Hidden fallback\"/></div>"
                +"<p>After</p>")));
        EpubTextBook.Page result=read(illustrated,0);
        yes(result.images.size()==2,"only same-package manifest PNG refs selected");
        EpubTextBook.Image first=result.images.get(0),second=result.images.get(1);
        yes(first.alt.equals("Helpful alt")&&result.text.substring(first.start,first.end).trim().equals(first.alt),"ordered alt replacement boundaries");
        yes(first.start<second.start&&second.start==second.end&&first.encoded()==second.encoded(),"decorative image placement and verified byte reuse");
        yes(result.text.contains("Unlisted fallback")&&result.text.contains("Remote fallback")&&result.text.contains("Wrong format fallback")
                &&result.text.contains("Huge fallback")&&result.text.contains("Outside fallback")&&result.text.contains("Embedded fallback")
                &&result.text.contains("Fragment fallback")&&result.text.contains("Base fallback"),"passive fallback text kept across refusals");
        yes(!result.text.contains("Hidden fallback"),"hidden image and its text not emitted");
        yes(read(illustrated,1).images.isEmpty(),"does not load another chapter's images");
        StringBuilder repeated=new StringBuilder();
        for(int i=0;i<16;i++)repeated.append("<img src=\"../img/picture.png\" alt=\"Fallback\"/>");
        illustrated.put(C1,utf8(body("",repeated.toString())));
        yes(read(illustrated,0).images.size()==EpubTextBook.MAX_INLINE,"capped placement count");
        byte[] tooMany=java.util.Arrays.copyOf(png,EpubTextBook.MAX_INLINE_SOURCE+1);
        illustrated.put("EPUB/img/picture.png",tooMany);
        yes(read(illustrated,0).images.isEmpty(),"oversized compressed asset not exposed");
        yes(EpubRasterAsset.matches("image/png",png)&&!EpubRasterAsset.matches("image/jpeg",png),"raster signature must match media type");
        yes(!EpubRasterAsset.matches("image/png",enormous)&&EpubRasterAsset.sample(8192,8192)==0,"reject oversized dimensions before decode");
        yes(EpubRasterAsset.sample(4000,3000)==4&&EpubRasterAsset.sample(100,50)==1,"bounded decode sample");
    }
    public static void main(String[] args)throws Exception{
        Map<String,byte[]> modern=book(true,"chapters/chapter%201.xhtml");
        EpubTextBook.Page first=read(modern,0),last=read(modern,Integer.MAX_VALUE);
        yes(first.index==0&&last.index==1,"chapter bounds");
        yes(first.title.equals("Arabic বাংলা Book")&&first.language.equals("ar")&&first.rtl,"metadata and RTL");
        yes(first.chapters.size()==2&&first.chapters.get(0).title.equals("المقدمة"),"EPUB 3 TOC");
        yes(first.chapters.get(1).title.equals("Second chapter"),"relative nav path");
        yes(first.text.contains("مرحبًا বাংলা")&&first.text.contains("Safe text link label"),"Unicode and passive link label");
        yes(first.text.contains("• Item one")&&first.text.contains("A picture description"),"lists and image alternative");
        yes(!first.text.contains("never show")&&!first.text.contains("hidden marker")&&!first.text.contains("Invisible title"),"ignore active/hidden/head");
        yes(!first.text.contains("example.invalid")&&!first.text.contains("Second only"),"no external URI or sibling chapter rendering");
        yes(last.text.equals("Second only 𐐀")&&!last.limited,"UTF-16 and lazy second chapter");
        EpubTextBook.Page old=read(book(false,"chapters/chapter%201.xhtml"),-5);
        yes(old.index==0&&old.chapters.get(0).title.equals("EPUB 2 introduction"),"EPUB 2 NCX fixed declaration is inert");
        yes(old.chapters.get(1).title.equals("Nested second")&&old.text.contains("Safe text"),"nested NCX and simple legacy entities");
        Map<String,byte[]> missing=book(true,"chapters/chapter%201.xhtml");missing.remove("mimetype");rejects(missing,"missing EPUB mimetype");
        Map<String,byte[]> wrong=book(true,"chapters/chapter%201.xhtml");wrong.put("mimetype",utf8("application/zip"));rejects(wrong,"wrong mimetype");
        Map<String,byte[]> encrypted=book(true,"chapters/chapter%201.xhtml");encrypted.put("META-INF/encryption.xml",utf8("<encrypted/>"));rejects(encrypted,"EPUB encryption manifest");
        Map<String,byte[]> slip=book(true,"chapters/chapter%201.xhtml");slip.put("../external.txt",utf8("reject"));rejects(slip,"traversal ZIP");
        Map<String,byte[]> absolute=book(true,"chapters/chapter%201.xhtml");absolute.put("/external.txt",utf8("reject"));rejects(absolute,"absolute ZIP path");
        Map<String,byte[]> bad=book(true,"chapters/chapter%201.xhtml");bad.put("META-INF/container.xml",utf8("<container>"));rejects(bad,"damaged container");
        Map<String,byte[]> entity=book(true,"chapters/chapter%201.xhtml");entity.put("EPUB/Book.opf",utf8("<!DOCTYPE x [<!ENTITY y SYSTEM \"file:///synthetic-no-file\">]><x>&y;</x>"));rejects(entity,"untrusted entity declaration");
        EpubTextBook.Page part=read(book(true,"../../../outside.xhtml"),0);
        yes(part.limited&&part.chapters.size()==1&&part.text.startsWith("Second only"),"traversal href not rendered");
        part=read(book(true,"https://example.invalid/one.xhtml"),0);
        yes(part.limited&&part.chapters.size()==1,"URL outside ZIP unreadable");
        yes(EpubTextBook.resolve("EPUB/nav/toc.xhtml","../chapters/chapter%201.xhtml#hello").equals(C1),"safe percent spaces, virtual parent and anchor");
        yes(EpubTextBook.resolve("EPUB/nav/toc.xhtml","../%2e%2e/%2froot")==null,"encoded traversal rejected");
        yes(EpubTextBook.resolve("EPUB/nav/toc.xhtml","//example.invalid/a")==null,"authority rejected");
        yes(EpubTextBook.resolve("EPUB/nav/toc.xhtml","../a.xhtml?x")==null,"queries not supported");
        yes(EpubTextBook.resolve("EPUB/nav/toc.xhtml","../../../root")==null,"cross-root rejected");
        Map<String,byte[]> malformed=book(true,"chapters/chapter%201.xhtml");
        malformed.put(C1,utf8(body("","Hello <broken>never publish partial text")));
        part=read(malformed,0);
        yes(part.text.isEmpty()&&part.chapterIssue!=null&&part.chapters.size()==2,"damaged chapter publishes no partial content; others reachable");
        yes(read(malformed,1).text.startsWith("Second only"),"same package other chapter still works");
        Map<String,byte[]> bomb=book(true,"chapters/chapter%201.xhtml");
        String oversized=String.join("",java.util.Collections.nCopies(2_100_000,"a"));
        bomb.put(C1,utf8(body("","<p>"+oversized+"</p>")));
        part=read(bomb,0);
        yes(part.chapterIssue!=null&&part.text.isEmpty(),"oversized highly compressed chapter fails closed");
        yes(read(bomb,1).text.startsWith("Second only"),"bomb chapter not decompressed when another opened");
        Map<String,byte[]> clipped=book(true,"chapters/chapter%201.xhtml");
        clipped.put(C1,utf8(body("","<p>"+oversized.substring(0,245_000)+"</p>")));
        part=read(clipped,0);
        yes(part.limited&&part.text.length()==240_000&&part.chapterIssue==null,"bounded text with partial disclosure");
        Path p=zip(modern);
        try{
            byte[] corrupt=Files.readAllBytes(p);corrupt[30+8]^=1;Files.write(p,corrupt);
            try{read(p,0);throw new AssertionError("accepted CRC mismatch");}catch(IOException expected){checks++;}
            Thread.currentThread().interrupt();
            try{read(p,0);throw new AssertionError("ignored cancellation");}catch(IOException expected){checks++;}
            finally{Thread.interrupted();}
        }finally{Files.delete(p);}
        pictureChecks();
        System.out.println("PASS "+checks+" synthetic EPUB chapter / ZIP / navigation / safety checks");
    }
}
