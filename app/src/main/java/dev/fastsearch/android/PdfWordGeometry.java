package dev.fastsearch.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Bounded selectable-text geometry, independent of Android PDFium, host parsers and export formats. */
final class PdfWordGeometry {
    static final int MAX_WORDS=2048, MAX_RULES=512;
    private PdfWordGeometry(){}

    interface Source extends AutoCloseable {
        int pageCount();
        Page read(int pageIndex)throws IOException;
        @Override void close()throws IOException;
    }

    static final class Word {
        final String text;
        final double left,top,right,bottom;
        Word(String text,double left,double top,double right,double bottom){
            this.text=text;this.left=left;this.top=top;this.right=right;this.bottom=bottom;
        }
        double height(){return bottom-top;}
        double center(){return (top+bottom)/2;}
    }

    /** Only provider-verified, continuous vector strokes, not guessed pixel edges. */
    static final class Rule {
        final double x1,y1,x2,y2;
        Rule(double x1,double y1,double x2,double y2){this.x1=x1;this.y1=y1;this.x2=x2;this.y2=y2;}
    }

    static final class Page {
        final double width,height;
        final List<Word> words;
        final List<Rule> rulings;
        Page(double width,double height,List<Word> words,List<Rule> rulings)throws IOException{
            if(!Double.isFinite(width)||!Double.isFinite(height)||width<=0||height<=0||width>2000
                    ||height>2000||words==null||rulings==null||words.size()>MAX_WORDS||rulings.size()>MAX_RULES)
                throw new IOException("This PDF page exceeds the geometry limit.");
            this.width=width;this.height=height;
            long characters=0;
            for(Word w:words){
                if(w==null||w.text==null||w.text.isEmpty()||w.text.length()>1024||!bounded(w.left,w.top)
                        ||!bounded(w.right,w.bottom)||w.left>=w.right||w.top>=w.bottom)
                    throw new IOException("The PDF does not expose reliable selectable word positions.");
                for(int i=0;i<w.text.length();i++){
                    char ch=w.text.charAt(i);
                    if(Character.isWhitespace(ch)||Character.isSpaceChar(ch)||Character.isISOControl(ch))
                        throw new IOException("The PDF does not expose discrete selectable words.");
                }
                if((characters+=w.text.length())>64_000)throw new IOException("The selected page contains too much text.");
            }
            for(Rule r:rulings)if(r==null||!bounded(r.x1,r.y1)||!bounded(r.x2,r.y2))
                throw new IOException("A table ruler was outside the page.");
            this.words=Collections.unmodifiableList(new ArrayList<>(words));
            this.rulings=Collections.unmodifiableList(new ArrayList<>(rulings));
        }
        private boolean bounded(double x,double y){return x>=0&&x<=width&&y>=0&&y<=height;}
    }
}
