package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class PdfTextDocx {
    static final String MIME="application/vnd.openxmlformats-officedocument.wordprocessingml.document";
    private static final String W="http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String R="http://schemas.openxmlformats.org/officeDocument/2006/relationships/";
    private static final String PKG="http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String XML="<?xml version=\"1.0\" encoding=\"UTF-8\"?>";
    private static final int MAX_PART=2*1024*1024;
    static final class Paragraph {
        final String text;
        final boolean heading;
        Paragraph(String text,boolean heading){this.text=text;this.heading=heading;}
    }
    static final class Draft {
        final List<List<Paragraph>> pages;
        final int blank;
        Draft(List<List<Paragraph>> pages,int blank){this.pages=Collections.unmodifiableList(new ArrayList<>(pages));this.blank=blank;}
    }

    static Draft reflow(List<PdfSelectableText.Page> pages)throws IOException{
        int chars=0,chunks=0,boxes=0,blank=0;
        List<List<Paragraph>> reordered=new ArrayList<>();
        for(PdfSelectableText.Page page:pages){
            chunks+=page.chunks.size();
            for(PdfSelectableText.Chunk c:page.chunks){chars+=c.text.length();boxes+=c.boxes.size();}
            PdfSelectableText.limits(pages.size(),chunks,boxes,chars);
            List<Paragraph> line=paragraphs(page);
            if(line.isEmpty())blank++;
            reordered.add(Collections.unmodifiableList(line));
        }
        if(blank==pages.size())throw new IOException("No selectable text was found. Scanned pages need OCR before Word conversion.");
        return new Draft(reordered,blank);
    }
    private static List<Paragraph> paragraphs(PdfSelectableText.Page page){
        List<Float> heights=new ArrayList<>();
        for(PdfSelectableText.Chunk chunk:page.chunks)for(PdfSelectableText.Box b:chunk.boxes)
            if(b.valid())heights.add(b.height());
        Collections.sort(heights);
        float median=heights.size()>=3?heights.get(heights.size()/2):0;
        List<Paragraph> paragraphs=new ArrayList<>();
        StringBuilder group=new StringBuilder();
        PdfSelectableText.Box previous=null;
        for(PdfSelectableText.Chunk chunk:splitAlignedLines(page.chunks)){
            String trimmed=PdfSelectableText.normalize(chunk.text).trim();
            if(trimmed.isEmpty())continue;
            PdfSelectableText.Box first=null,last=null;
            for(PdfSelectableText.Box box:chunk.boxes)if(box.valid()){if(first==null)first=box;last=box;}
            boolean heading=median>0&&first!=null&&chunk.boxes.size()==1
                    &&first.height()>=1.42f*median&&trimmed.length()<=100&&!trimmed.contains("\n");
            for(String block:trimmed.split("\n[ \t]*\n+")){
                String body=block.trim();
                if(body.isEmpty())continue;
                if(group.length()>0&&(!canFollow(previous,first)||heading)){
                    paragraphs.add(new Paragraph(group.toString(),false));group.setLength(0);
                }
                if(heading)paragraphs.add(new Paragraph(body,true));
                else{
                    if(group.length()>0)group.append(' ');
                    group.append(body);
                }
                previous=last;
                // An explicit blank-line split must remain a real Word paragraph.
                first=null;
            }
            if(heading)previous=null;
        }
        if(group.length()>0)paragraphs.add(new Paragraph(group.toString(),false));
        return paragraphs;
    }
    private static List<PdfSelectableText.Chunk> splitAlignedLines(List<PdfSelectableText.Chunk> chunks){
        List<PdfSelectableText.Chunk> result=new ArrayList<>();
        for(PdfSelectableText.Chunk chunk:chunks){
            String[] lines=chunk.text.split("\n",-1);
            boolean aligned=lines.length>1&&lines.length==chunk.boxes.size();
            if(aligned)for(int i=0;i<lines.length;i++){
                if(lines[i].trim().isEmpty()||!chunk.boxes.get(i).valid()){aligned=false;break;}
            }
            if(!aligned)result.add(chunk); // Stock Android may return a whole page without any boxes.
            else for(int i=0;i<lines.length;i++)result.add(new PdfSelectableText.Chunk(lines[i],
                    Collections.singletonList(chunk.boxes.get(i))));
        }
        return result;
    }
    private static boolean canFollow(PdfSelectableText.Box old,PdfSelectableText.Box next){
        if(old==null||next==null)return false;
        float reference=Math.max(old.height(),next.height());
        float delta=next.top-old.top;
        if(Math.abs(delta)<=reference*.42f)return next.left>=old.right-reference*.15f&&next.left-old.right<reference*2;
        return delta>0&&next.top-old.bottom<reference*1.1f&&Math.abs(next.left-old.left)<reference*1.2f;
    }
    static String pageText(Draft draft,int at){
        StringBuilder text=new StringBuilder();
        for(Paragraph paragraph:draft.pages.get(at)){
            if(text.length()>0)text.append("\n\n");
            text.append(paragraph.text);
        }
        return text.toString();
    }
    /** The user can correct flattened reading order without guessing layout or changing the PDF. */
    static Draft replacePageText(Draft original,int at,String input)throws IOException{
        if(at<0||at>=original.pages.size()||input==null||input.length()>PdfSelectableText.MAX_CHARS)
            throw editLimit();
        if(input.equals(pageText(original,at)))return original;
        String text=PdfSelectableText.normalize(input);
        List<Paragraph> page=new ArrayList<>();
        for(String block:text.split("\\n[ \\t]*\\n+")){
            // Keep line breaks and spacing inside each explicit paragraph.
            if(!block.trim().isEmpty())page.add(new Paragraph(block,false));
        }
        return withPage(original,at,Collections.unmodifiableList(page));
    }
    static Draft restorePage(Draft draft,Draft source,int at)throws IOException{
        if(at<0||at>=draft.pages.size()||draft.pages.size()!=source.pages.size())throw editLimit();
        return withPage(draft,at,source.pages.get(at));
    }
    private static Draft withPage(Draft draft,int at,List<Paragraph> page)throws IOException{
        List<List<Paragraph>> pages=new ArrayList<>(draft.pages);
        pages.set(at,page);
        int chars=0,paragraphs=0,blank=0;
        for(List<Paragraph> lines:pages){
            if(lines.isEmpty())blank++;
            paragraphs+=lines.size();
            for(Paragraph paragraph:lines)chars+=paragraph.text.length();
        }
        if(chars>PdfSelectableText.MAX_CHARS||paragraphs>PdfSelectableText.MAX_CHUNKS)throw editLimit();
        if(blank==pages.size())throw new IOException("Keep some text in the selected page range.");
        return new Draft(pages,blank);
    }
    private static IOException editLimit(){
        return new IOException("The corrected text exceeds the Word draft limit.");
    }
    static Draft withFirstLinesAsHeadings(Draft original,boolean[] choices){
        List<List<Paragraph>> pages=new ArrayList<>(original.pages);
        for(int i=0;i<pages.size()&&i<choices.length;i++){
            List<Paragraph> page=pages.get(i);
            if(!choices[i]||page.isEmpty()||page.get(0).heading)continue;
            Paragraph first=page.get(0);
            int end=first.text.indexOf('\n');
            String line=end<0?first.text:first.text.substring(0,end);
            List<Paragraph> revised=new ArrayList<>();
            revised.add(new Paragraph(line,true));
            if(end>=0)revised.add(new Paragraph(first.text.substring(end+1),false));
            revised.addAll(page.subList(1,page.size()));
            pages.set(i,Collections.unmodifiableList(revised));
        }
        return new Draft(pages,original.blank);
    }
    static byte[] encode(Draft draft)throws IOException{
        StringBuilder d=new StringBuilder(XML+"<w:document xmlns:w=\""+W+"\"><w:body>");
        int at=0;
        for(List<Paragraph> page:draft.pages){
            if(Thread.currentThread().isInterrupted())throw new IOException("Canceled.");
            if(at++>0)d.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>");
            if(page.isEmpty())d.append("<w:p/>");
            for(Paragraph paragraph:page){
                d.append("<w:p>");
                if(paragraph.heading)d.append("<w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr>");
                d.append("<w:r><w:t xml:space=\"preserve\">");
                for(int i=0;i<paragraph.text.length();i++){
                    char c=paragraph.text.charAt(i);
                    if(c=='&')d.append("&amp;");
                    else if(c=='<')d.append("&lt;");
                    else if(c=='>')d.append("&gt;");
                    else if(c=='\n')d.append("</w:t><w:br/><w:t xml:space=\"preserve\">");
                    else if(c=='\t')d.append("</w:t><w:tab/><w:t xml:space=\"preserve\">");
                    else d.append(c);
                }
                d.append("</w:t></w:r></w:p>");
                if(d.length()>MAX_PART)throw new IOException("Converted document exceeds the output limit.");
            }
        }
        d.append("<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr></w:body></w:document>");
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(out)){
            part(zip,"[Content_Types].xml",XML+"<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    +"<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                    +"<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    +"<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                    +"<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/></Types>");
            part(zip,"_rels/.rels",rel("officeDocument","word/document.xml"));
            part(zip,"word/_rels/document.xml.rels",rel("styles","styles.xml"));
            part(zip,"word/document.xml",d.toString());
            part(zip,"word/styles.xml",XML+"<w:styles xmlns:w=\""+W+"\">"
                    +"<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/>"
                    +"<w:pPr><w:spacing w:after=\"140\"/></w:pPr></w:style>"
                    +"<w:style w:type=\"paragraph\" w:styleId=\"Heading1\"><w:name w:val=\"heading 1\"/>"
                    +"<w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/><w:qFormat/>"
                    +"<w:pPr><w:keepNext/><w:keepLines/><w:spacing w:before=\"180\" w:after=\"120\"/>"
                    +"<w:outlineLvl w:val=\"0\"/></w:pPr><w:rPr><w:b/><w:sz w:val=\"32\"/></w:rPr></w:style></w:styles>");
        }
        return out.toByteArray();
    }
    private static String rel(String type,String target){
        return XML+"<Relationships xmlns=\""+PKG+"\"><Relationship Id=\"rId1\" Type=\""+R+type+"\" Target=\""+target+"\"/></Relationships>";
    }
    private static void part(ZipOutputStream zip,String name,String xml)throws IOException{
        zip.putNextEntry(new ZipEntry(name));zip.write(xml.getBytes(StandardCharsets.UTF_8));zip.closeEntry();
    }
    private PdfTextDocx(){}
}
