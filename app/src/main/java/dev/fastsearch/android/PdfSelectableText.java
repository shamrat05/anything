package dev.fastsearch.android;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Shared conversion boundary. Chunks keep platform order; boxes measure PDF page points. */
final class PdfSelectableText {
    static final int MAX_PAGES=30, MAX_CHUNKS=3500, MAX_BOXES=7500, MAX_CHARS=90_000;
    static final long MAX_INPUT=16L*1024*1024;
    static final class Box {
        final float left,top,right,bottom;
        Box(float left,float top,float right,float bottom){this.left=left;this.top=top;this.right=right;this.bottom=bottom;}
        boolean valid(){return Float.isFinite(left)&&Float.isFinite(top)&&Float.isFinite(right)&&Float.isFinite(bottom)
                &&right>left&&bottom>top;}
        float height(){return bottom-top;}
    }
    static final class Chunk {
        final String text;
        final List<Box> boxes;
        Chunk(String text,List<Box> boxes){this.text=text;this.boxes=Collections.unmodifiableList(new ArrayList<>(boxes));}
    }
    static final class Page {
        final List<Chunk> chunks;
        Page(List<Chunk> chunks){this.chunks=Collections.unmodifiableList(new ArrayList<>(chunks));}
    }
    static String normalize(String raw){
        String input=raw.replace("\r\n","\n").replace('\r','\n');
        StringBuilder clean=new StringBuilder(input.length());
        for(int i=0;i<input.length();){
            int c=input.codePointAt(i);i+=Character.charCount(c);
            if(c==9||c==10||(c>=0x20&&c<=0xd7ff)||(c>=0xe000&&c<=0xfffd)||(c>=0x10000&&c<=0x10ffff))
                clean.appendCodePoint(c);
        }
        return Normalizer.normalize(clean,Normalizer.Form.NFC);
    }
    static void limits(int pages,int chunks,int boxes,int chars)throws IOException{
        if(pages<1||pages>MAX_PAGES||chunks>MAX_CHUNKS||boxes>MAX_BOXES||chars>MAX_CHARS)
            throw new IOException("This range exceeds the conversion limits. Choose fewer or less dense pages (up to 30 pages and 90,000 text units).");
    }
    private PdfSelectableText(){}
}
