package dev.fastsearch.android;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/** Bounded PDF 1.4 image writer. The caller keeps at most one tuned page bitmap and its current mark. */
final class ScanRasterPdf {
    static final int MAX_PAGES=256;
    static final int MAX_EDGE=2400;
    static final long MAX_PIXELS=3_200_000;
    static final int MAX_WORDS=2040;
    private static final int WORDS_PER_FONT=255;
    private static final int OBJECTS_PER_PAGE=8+3*(MAX_WORDS/WORDS_PER_FONT);

    /** Unicode OCR token and its box in the final upright raster (top-left origin). */
    static final class Word {
        final String text;
        final int left,top,right,bottom;
        final boolean continuesLine;
        Word(String text,int left,int top,int right,int bottom,boolean continuesLine) {
            this.text=text;this.left=left;this.top=top;this.right=right;this.bottom=bottom;
            this.continuesLine=continuesLine;
        }
    }

    interface Cancellation { void check() throws IOException; }
    interface Row { void read(int y,int[] argb); }

    static final class Image {
        final int width,height;
        final Row rows;
        final boolean interpolate;
        Image(int width,int height,boolean interpolate,Row rows) {
            if(width<1||height<1||width>MAX_EDGE||height>MAX_EDGE||(long)width*height>MAX_PIXELS||rows==null)
                throw new IllegalArgumentException("A scan image is outside the export bounds.");
            this.width=width;this.height=height;this.interpolate=interpolate;this.rows=rows;
        }
    }

    static final class Placement {
        final double a,b,c,d,e,f;
        Placement(double a,double b,double c,double d,double e,double f) {
            this.a=a;this.b=b;this.c=c;this.d=d;this.e=e;this.f=f;
        }
        private String commands(String image) {
            return "q "+number(a)+" "+number(b)+" "+number(c)+" "+number(d)+" "+number(e)+" "+number(f)
                    +" cm /"+image+" Do Q\n";
        }
    }

    static Placement fit(int paperWidth,int paperHeight,int margin,int width,int height,int quarterTurns) {
        int turns=((quarterTurns%4)+4)%4;
        boolean crossed=(turns&1)!=0;
        double scale=Math.min((paperWidth-2d*margin)/(crossed?height:width),
                (paperHeight-2d*margin)/(crossed?width:height));
        double w=width*scale,h=height*scale,cx=paperWidth/2d,cy=paperHeight/2d;
        return new Placement(
                turns==0?w:turns==2?-w:0,
                turns==1?-w:turns==3?w:0,
                turns==1?h:turns==3?-h:0,
                turns==0?h:turns==2?-h:0,
                cx+(turns==0?-w:turns==2?w:turns==1?-h:h)/2d,
                cy+(turns==0?-h:turns==2?h:turns==1?w:-w)/2d);
    }

    static Placement overlay(int paperHeight,double x,double y,double width,double height) {
        return new Placement(width,0,0,height,x,paperHeight-y-height);
    }

    private final OutputStream sink;
    private final OutputStream guarded=new OutputStream() {
        @Override public void write(int value) throws IOException {
            room(1);sink.write(value);position++;
        }
        @Override public void write(byte[] values,int start,int count) throws IOException {
            room(count);sink.write(values,start,count);position+=count;
        }
    };
    private final long byteLimit;
    private final int count,width,height;
    private final Cancellation cancel;
    private final long[] xref;
    private long position;
    private int pages,nextObject,ocrDescriptor,ocrGlyphMap;
    private boolean finished;

    ScanRasterPdf(OutputStream sink,long byteLimit,int count,int width,int height,Cancellation cancel) throws IOException {
        if(count<1||count>MAX_PAGES||width<1||width>4096||height<1||height>4096
                ||byteLimit<1||byteLimit>2_000_000_000L||sink==null||cancel==null)
            throw new IllegalArgumentException("Invalid scan document bounds.");
        this.sink=sink;this.byteLimit=byteLimit;this.count=count;this.width=width;this.height=height;this.cancel=cancel;
        xref=new long[6+count*OBJECTS_PER_PAGE];
        Arrays.fill(xref,-1);
        nextObject=3+count;
        cancel.check();
        line("%PDF-1.4\n");
        guarded.write(new byte[]{'%',(byte)0xa2,(byte)0xe3,(byte)0xcf,(byte)0xd3,'\n'});
        object(1,"<< /Type /Catalog /Pages 2 0 R >>");
        begin(2);line("<< /Type /Pages /Count "+count+" /Kids [");
        for(int index=0;index<count;index++)line((3+index)+" 0 R ");
        line("] >>\nendobj\n");
    }

    void page(Image scan,Placement scanAt,Image mark,Placement markAt,int markOpacity) throws IOException {
        page(scan,scanAt,mark,markAt,markOpacity,Collections.emptyList(),null,0,0);
    }
    void page(Image scan,Placement scanAt,Image mark,Placement markAt,int markOpacity,
              List<Word> words,Placement textAt,int uprightWidth,int uprightHeight) throws IOException {
        if(finished||pages>=count||scan==null||scanAt==null||(mark==null)!=(markAt==null)||markOpacity<0||markOpacity>255
                ||words==null||words.size()>MAX_WORDS||(!words.isEmpty()&&(textAt==null||textAt.a<=0||textAt.d<=0
                ||textAt.b!=0||textAt.c!=0||uprightWidth<=0||uprightHeight<=0)))
            throw new IllegalStateException("Invalid scan page sequence.");
        cancel.check();
        int id=3+pages, contents=nextObject++, scanId=nextObject;
        nextObject+=2;
        int markId=mark==null?0:nextObject, alpha=mark==null?0:nextObject+2;
        if(mark!=null)nextObject+=4;
        StringBuilder fonts=new StringBuilder();
        StringBuilder text=new StringBuilder();
        if(!words.isEmpty()){
            if(ocrDescriptor==0)writeOcrResources();
            // A common vertical extent keeps short Bengali words on the same extracted line.
            // Horizontal bounds still describe each detected word independently.
            int[] lineTop=new int[words.size()],lineBottom=new int[words.size()];
            for(int first=0;first<words.size();){
                int end=first,top=uprightHeight,bottom=0;
                do{
                    Word word=words.get(end);
                    if(word.left<0||word.top<0||word.right>uprightWidth||word.bottom>uprightHeight
                            ||word.right<=word.left||word.bottom<=word.top)
                        throw new IOException("An OCR word could not be placed on its scan.");
                    top=Math.min(top,word.top);bottom=Math.max(bottom,word.bottom);
                    end++;
                    if(!word.continuesLine)break;
                }while(end<words.size());
                Arrays.fill(lineTop,first,end,top);
                Arrays.fill(lineBottom,first,end,bottom);
                first=end;
            }
            fonts.append("/Font << ");
            text.append("BT 3 Tr\n");
            for(int from=0;from<words.size();from+=WORDS_PER_FONT){
                int to=Math.min(from+WORDS_PER_FONT,words.size());
                int fontNumber=1+from/WORDS_PER_FONT;
                int font=nextObject++,unicode=nextObject++,cid=nextObject++;
                fonts.append("/OCR").append(fontNumber).append(' ').append(font).append(" 0 R ");
                writeOcrFont(font,unicode,cid,words.subList(from,to));
                text.append("/OCR").append(fontNumber).append(" 1 Tf\n");
                for(int index=from;index<to;index++){
                    cancel.check();
                    Word word=words.get(index);
                    double x=textAt.e+textAt.a*word.left/uprightWidth;
                    double y=textAt.f+textAt.d*(uprightHeight-lineBottom[index])/uprightHeight;
                    int right=word.right;
                    if(word.continuesLine&&index+1<words.size()){
                        // Tesseract sometimes reports a Bengali word box spanning neighbors.
                        // Prevent overlapping same-line boxes from being read as separate columns.
                        int following=words.get(index+1).left;
                        if(following>word.left&&following<right)right=Math.max(word.left+1,following-Math.max(1,(lineBottom[index]-lineTop[index])/5));
                    }
                    double w=textAt.a*(right-word.left)/uprightWidth;
                    double h=textAt.d*(lineBottom[index]-lineTop[index])/uprightHeight;
                    text.append(number(w)).append(" 0 0 ").append(number(h)).append(' ').append(number(x))
                            .append(' ').append(number(y)).append(" Tm <00").append(hexByte(index-from+1)).append("> Tj\n");
                }
            }
            fonts.append(">> ");
            text.append("ET\n");
        }
        object(id,"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 "+width+" "+height+"] "
                +"/Resources << /XObject << /Scan "+scanId+" 0 R "
                +(mark==null?"":"/Mark "+markId+" 0 R ") +">> "+fonts+">> /Contents "+contents+" 0 R >>");
        String paint="1 g 0 0 "+width+" "+height+" re f\n"+scanAt.commands("Scan")
                +(mark==null?"":markAt.commands("Mark"))+text;
        stream(contents,"",paint);
        image(scanId,scan,0,0,255);
        if(mark!=null){
            image(markId,mark,1,alpha,255);
            image(alpha,mark,2,0,markOpacity);
        }
        pages++;
    }

    // Reproducible tiny metrics-only font, scripts/host/generate-scan-ocr-font.py.
    private static final String OCR_FONT="AAEAAAAKAIAAAwAgT1MvMkUiR1QAAAEoAAAAYGNtYXAADACUAAABkAAAADRnbHlmESI83AAAAcwAAAAYaGVhZBdhZ8gAAACsAAAANmhoZWEH0gPpAAAA5AAAACRobXR4A+gAAAAAAYgAAAAGbG9jYQAMAAAAAAHEAAAABm1heHAABAAGAAABCAAAACBuYW1lMaLsNwAAAeQAAAE+cG9zdGR4A28AAAMkAAAAKgABAAAAAQAAhmra318PPPUAAwPoAAAAANoxkYAAAAAA2jGRgAAAAAAD6APoAAAAAwACAAAAAAAAAAEAAAPo//8AAAPoAAAAAAPoAAEAAAAAAAAAAAAAAAAAAAABAAEAAAACAAQAAQAAAAAAAgAAAAAAAAAAAAAAAAAAAAAAAwPoAZAABQAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAPz8/PwAAAEEAQQPo//8AAAPoAAEAAAAAAAAAAAAAAAAAAAAgAAAD6AAAAAAAAAAAAAIAAAADAAAAFAADAAEAAAAUAAQAIAAAAAQABAABAAAAQf//AAAAQf///8AAAQAAAAAAAAAAAAwAAAABAAAAAAPoA+gAAwAAMSERIQPo/BgD6AAAAAoAfgABAAAAAAABABQAAAABAAAAAAACAAcAFAABAAAAAAADABMAGwABAAAAAAAEABQAAAABAAAAAAAGABIALgADAAEECQABACgAQAADAAEECQACAA4AaAADAAEECQADACYAdgADAAEECQAEACgAQAADAAEECQAGACQAnEFueXRoaW5nIE9DUiBNZXRyaWNzUmVndWxhckFueXRoaW5nT0NSTWV0cmljczFBbnl0aGluZ09DUk1ldHJpY3MAQQBuAHkAdABoAGkAbgBnACAATwBDAFIAIABNAGUAdAByAGkAYwBzAFIAZQBnAHUAbABhAHIAQQBuAHkAdABoAGkAbgBnAE8AQwBSAE0AZQB0AHIAaQBjAHMAMQBBAG4AeQB0AGgAaQBuAGcATwBDAFIATQBlAHQAcgBpAGMAcwAAAAIAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgAAAQIDb2NyAAA=";
    private void writeOcrResources()throws IOException{
        int fontFile=nextObject++;
        ocrDescriptor=nextObject++;
        ocrGlyphMap=nextObject++;
        byte[] data=Base64.getDecoder().decode(OCR_FONT);
        StringBuilder hex=new StringBuilder(data.length*2+2);
        for(byte value:data)hex.append(hexByte(value&255));
        hex.append(">\n");
        stream(fontFile,"/Filter /ASCIIHexDecode /Length1 "+data.length,hex.toString());
        object(ocrDescriptor,"<< /Type /FontDescriptor /FontName /AnythingOCRMetrics /Flags 4 "
                +"/FontBBox [0 0 1000 1000] /ItalicAngle 0 /Ascent 1000 /Descent -1 /CapHeight 1000 /StemV 1 "
                +"/FontFile2 "+fontFile+" 0 R >>");
        StringBuilder glyphs=new StringBuilder("0000");
        for(int i=1;i<=WORDS_PER_FONT;i++)glyphs.append("0001");
        stream(ocrGlyphMap,"/Filter /ASCIIHexDecode",glyphs.append(">\n").toString());
    }

    /** One positioned glyph per recognized word. Unicode mapping preserves original conjuncts. */
    private void writeOcrFont(int font,int unicode,int cid,List<Word> words)throws IOException{
        object(font,"<< /Type /Font /Subtype /Type0 /BaseFont /AnythingOCRMetrics /Encoding /Identity-H "
                +"/DescendantFonts ["+cid+" 0 R] /ToUnicode "+unicode+" 0 R >>");
        object(cid,"<< /Type /Font /Subtype /CIDFontType2 /BaseFont /AnythingOCRMetrics "
                +"/CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> "
                +"/FontDescriptor "+ocrDescriptor+" 0 R /DW 1000 /CIDToGIDMap "+ocrGlyphMap+" 0 R >>");
        StringBuilder cmap=new StringBuilder("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
                .append("/CIDSystemInfo << /Registry (Anything) /Ordering (OCR) /Supplement 0 >> def\n")
                .append("/CMapName /AnythingScanOCR def\n/CMapType 2 def\n1 begincodespacerange\n<0001> <00FF>\nendcodespacerange\n");
        for(int i=0;i<words.size();i+=100){
            cancel.check();
            int end=Math.min(i+100,words.size());
            cmap.append(end-i).append(" beginbfchar\n");
            for(int j=i;j<end;j++){
                Word word=words.get(j);
                String value=word.text;
                if(value==null||value.isEmpty()||value.length()>128)
                    throw new IOException("A word could not be added to the searchable layer.");
                for(int k=0;k<value.length();k++){
                    char ch=value.charAt(k);
                    if(Character.isISOControl(ch)|| (Character.isHighSurrogate(ch)
                            &&(k+1==value.length()||!Character.isLowSurrogate(value.charAt(k+1))))
                            || (Character.isLowSurrogate(ch)&&(k==0||!Character.isHighSurrogate(value.charAt(k-1)))))
                        throw new IOException("An OCR word could not be written as Unicode.");
                }
                cmap.append("<00").append(hexByte(j+1)).append("> <");
                for(byte ch:value.getBytes(StandardCharsets.UTF_16BE))cmap.append(hexByte(ch&255));
                if(word.continuesLine)cmap.append("0020");
                cmap.append(">\n");
            }
            cmap.append("endbfchar\n");
        }
        cmap.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n");
        stream(unicode,"",cmap.toString());
    }
    private static String hexByte(int value){
        String digits="0123456789ABCDEF";
        return ""+digits.charAt((value>>4)&15)+digits.charAt(value&15);
    }
    private void stream(int object,String dictionary,String ascii)throws IOException{
        begin(object);
        line("<< "+dictionary+" /Length "+ascii.length()+" >>\nstream\n"+ascii+"endstream\nendobj\n");
    }

    /** One RGB or Alpha scanline plus optional PNG Sub/Up predictor; never keeps encoded pages in memory. */
    private void image(int id,Image image,int mode,int maskId,int opacity) throws IOException {
        int colors=mode==2?1:3;
        begin(id);
        line("<< /Type /XObject /Subtype /Image /Width "+image.width+" /Height "+image.height
                +" /ColorSpace "+(colors==1?"/DeviceGray":"/DeviceRGB")+" /BitsPerComponent 8 /Filter /FlateDecode"
                +" /Interpolate "+image.interpolate+" /Length "+(id+1)+" 0 R "
                +(maskId==0?"":"/SMask "+maskId+" 0 R ")
                +"/DecodeParms << /Predictor 15 /Colors "+colors+" /BitsPerComponent 8 /Columns "+image.width
                +" >> >>\nstream\n");
        long start=position;
        Deflater compression=new Deflater(Deflater.BEST_SPEED);
        try {
            DeflaterOutputStream encoded=new DeflaterOutputStream(guarded,compression,16384);
            int[] argb=new int[image.width];
            byte[] previous=new byte[image.width*colors];
            byte[] plain=new byte[previous.length+1], up=new byte[plain.length], sub=new byte[plain.length];
            up[0]=2;sub[0]=1;
            for(int y=0;y<image.height;y++){
                cancel.check();
                image.rows.read(y,argb);
                int out=1;
                for(int pixel:argb){
                    int a=pixel>>>24;
                    if(mode==2){plain[out++]=(byte)((a*opacity+127)/255);continue;}
                    int r=(pixel>>>16)&255,g=(pixel>>>8)&255,b=pixel&255;
                    if(mode==0&&a<255){
                        r=overWhite(r,a);g=overWhite(g,a);b=overWhite(b,a);
                    }
                    plain[out++]=(byte)r;plain[out++]=(byte)g;plain[out++]=(byte)b;
                }
                int plainScore=0,upScore=0,subScore=0;
                for(int p=1;p<plain.length;p++){
                    byte value=plain[p],delta=(byte)(value-previous[p-1]);
                    up[p]=delta;previous[p-1]=value;
                    sub[p]=(byte)(value-(p>colors?plain[p-colors]:0));subScore+=Math.abs((int)sub[p]);
                    plainScore+=Math.abs((int)value);upScore+=Math.abs((int)delta);
                }
                encoded.write(upScore<plainScore&&upScore<=subScore?up:subScore<plainScore?sub:plain);
            }
            encoded.finish();
        }finally{compression.end();}
        long compressed=position-start;
        line("\nendstream\nendobj\n");
        object(id+1,Long.toString(compressed));
    }

    private static int overWhite(int color,int alpha){return (color*alpha+255*(255-alpha)+127)/255;}

    void finish() throws IOException {
        if(finished||pages!=count)throw new IOException("The PDF did not receive every scanned page.");
        cancel.check();
        long start=position;
        line("xref\n0 "+nextObject+"\n0000000000 65535 f \n");
        for(int i=1;i<nextObject;i++){
            if(xref[i]<0)throw new IOException("The PDF object catalog is incomplete.");
            String value=Long.toString(xref[i]);
            line("0000000000".substring(value.length())+value+" 00000 n \n");
        }
        line("trailer\n<< /Size "+nextObject+" /Root 1 0 R >>\nstartxref\n"+start+"\n%%EOF\n");
        cancel.check();
        finished=true;
    }

    private void object(int id,String content) throws IOException {
        begin(id);line(content+"\nendobj\n");
    }
    private void begin(int id) throws IOException {
        xref[id]=position;line(id+" 0 obj\n");
    }
    private void line(String value) throws IOException {
        guarded.write(value.getBytes(StandardCharsets.US_ASCII));
    }
    private void room(int more) throws IOException {
        if(more>byteLimit-position)throw new IOException("The PDF exceeds the 64 MiB export limit. Try fewer pages in each PDF.");
    }
    private static String number(double value) {
        if(Double.isNaN(value)||Double.isInfinite(value)||Math.abs(value)>8192)
            throw new IllegalArgumentException("Invalid scan page placement.");
        return BigDecimal.valueOf(value).setScale(6,RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
