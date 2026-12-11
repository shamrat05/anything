package dev.fastsearch.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** One full-page table only. Refuses ambiguity rather than dropping outlying text. */
final class PdfTableReconstruction {
    static final int MAX_ROWS=120, MAX_COLS=16;
    static final double AXIS=.6, BASELINE=2.0, ALIGN=3.0;
    enum Evidence { COMPLETE_VECTOR_RULINGS, ALIGNED_SELECTABLE_TEXT }
    private PdfTableReconstruction(){}

    static final class Table {
        final Evidence evidence;
        final List<List<String>> rows;
        final int columns;
        Table(Evidence evidence,List<List<String>> rows){
            this.evidence=evidence;
            List<List<String>> frozen=new ArrayList<>();
            for(List<String> row:rows)frozen.add(Collections.unmodifiableList(new ArrayList<>(row)));
            this.rows=Collections.unmodifiableList(frozen);
            columns=rows.get(0).size();
        }
    }

    static Table reconstruct(PdfWordGeometry.Page page)throws IOException{
        if(page.words.isEmpty())throw new IOException("No selectable text was found. Scans and image-only PDFs are not supported.");
        return page.rulings.isEmpty()?alignment(page):ruled(page);
    }

    private static Table ruled(PdfWordGeometry.Page page)throws IOException{
        List<PdfWordGeometry.Rule> horizontal=new ArrayList<>(),vertical=new ArrayList<>();
        for(PdfWordGeometry.Rule rule:page.rulings){
            if(Math.abs(rule.y1-rule.y2)<=AXIS&&Math.abs(rule.x1-rule.x2)>=8)horizontal.add(rule);
            else if(Math.abs(rule.x1-rule.x2)<=AXIS&&Math.abs(rule.y1-rule.y2)>=8)vertical.add(rule);
            else throw ambiguous();
        }
        horizontal.sort(Comparator.comparingDouble(rule->(rule.y1+rule.y2)/2));
        vertical.sort(Comparator.comparingDouble(rule->(rule.x1+rule.x2)/2));
        if(horizontal.size()<3||horizontal.size()>MAX_ROWS+1||vertical.size()<3||vertical.size()>MAX_COLS+1)
            throw ambiguous();
        double[] xs=axes(vertical,false),ys=axes(horizontal,true);
        for(PdfWordGeometry.Rule r:horizontal)
            if(!near(Math.min(r.x1,r.x2),xs[0])||!near(Math.max(r.x1,r.x2),xs[xs.length-1]))throw ambiguous();
        for(PdfWordGeometry.Rule r:vertical)
            if(!near(Math.min(r.y1,r.y2),ys[0])||!near(Math.max(r.y1,r.y2),ys[ys.length-1]))throw ambiguous();
        List<List<List<PdfWordGeometry.Word>>> all=new ArrayList<>();
        for(int y=1;y<ys.length;y++){
            List<List<PdfWordGeometry.Word>> row=new ArrayList<>();
            for(int x=1;x<xs.length;x++)row.add(new ArrayList<>());
            all.add(row);
        }
        for(PdfWordGeometry.Word w:page.words){
            int x=between(xs,w.left,w.right),y=between(ys,w.top,w.bottom);
            if(x<0||y<0)throw ambiguous();
            all.get(y).get(x).add(w);
        }
        List<List<String>> values=new ArrayList<>();boolean[] populatedColumns=new boolean[xs.length-1];
        for(List<List<PdfWordGeometry.Word>> row:all){
            List<String> valuesRow=new ArrayList<>();boolean populated=false;
            for(int x=0;x<row.size();x++){
                String value=cell(row.get(x));valuesRow.add(value);
                populated|=!value.isEmpty();populatedColumns[x]|=!value.isEmpty();
            }
            if(!populated)throw ambiguous();
            values.add(valuesRow);
        }
        for(boolean filled:populatedColumns)if(!filled)throw ambiguous();
        return new Table(Evidence.COMPLETE_VECTOR_RULINGS,values);
    }

    private static double[] axes(List<PdfWordGeometry.Rule> rules,boolean horizontal)throws IOException{
        double[] axis=new double[rules.size()];
        for(int i=0;i<axis.length;i++){
            PdfWordGeometry.Rule rule=rules.get(i);
            axis[i]=horizontal?(rule.y1+rule.y2)/2:(rule.x1+rule.x2)/2;
            if(i>0&&axis[i]-axis[i-1]<8)throw ambiguous();
        }
        return axis;
    }

    private static int between(double[] axes,double start,double end){
        for(int i=1;i<axes.length;i++)if(start>axes[i-1]+AXIS&&end<axes[i]-AXIS)return i-1;
        return -1;
    }

    /** Text-only fallback: dense rectangular grid, shared gutters, stable column starts and no extra text. */
    private static Table alignment(PdfWordGeometry.Page page)throws IOException{
        List<PdfWordGeometry.Word> byLine=new ArrayList<>(page.words);
        byLine.sort(Comparator.comparingDouble(PdfWordGeometry.Word::center));
        List<List<PdfWordGeometry.Word>> grouped=new ArrayList<>();
        double anchor=Double.NaN,minBottom=0,maxBottom=0,pitch=Double.NaN;
        List<PdfWordGeometry.Word> row=null;
        for(PdfWordGeometry.Word word:byLine){
            if(row==null||word.center()-anchor>BASELINE){
                if(row!=null){
                    double gap=word.center()-anchor;
                    if(word.top<maxBottom+2||gap<8||gap>80)throw ambiguous();
                    if(Double.isNaN(pitch))pitch=gap;
                    else if(Math.abs(pitch-gap)>Math.max(2.0,pitch*.18))throw ambiguous(); // No skipped rows or separate table blocks.
                }
                row=new ArrayList<>();grouped.add(row);
                anchor=word.center();minBottom=word.bottom;maxBottom=word.bottom;
            }
            maxBottom=Math.max(maxBottom,word.bottom);minBottom=Math.min(minBottom,word.bottom);
            if(maxBottom-minBottom>BASELINE*2)throw ambiguous();
            row.add(word);
        }
        if(grouped.size()<3||grouped.size()>MAX_ROWS)throw ambiguous();
        List<List<String>> result=new ArrayList<>();double[] left=null,maxEnd=null,minStart=null;
        for(List<PdfWordGeometry.Word> line:grouped){
            line.sort(Comparator.comparingDouble(word->word.left));
            List<List<PdfWordGeometry.Word>> cols=new ArrayList<>();
            PdfWordGeometry.Word previous=null;
            for(PdfWordGeometry.Word word:line){
                if(previous!=null&&word.left<previous.right-AXIS)throw ambiguous();
                if(previous==null||word.left-previous.right>=Math.max(16.0,1.4*Math.max(word.height(),previous.height())))
                    cols.add(new ArrayList<>());
                cols.get(cols.size()-1).add(word);previous=word;
            }
            int count=cols.size();
            if(count<2||count>MAX_COLS||(left!=null&&left.length!=count))throw ambiguous();
            if(left==null){
                left=new double[count];maxEnd=new double[count];minStart=new double[count];
                for(int i=0;i<count;i++)left[i]=minStart[i]=cols.get(i).get(0).left;
            }
            List<String> cells=new ArrayList<>();
            for(int i=0;i<count;i++){
                List<PdfWordGeometry.Word> col=cols.get(i);
                if(Math.abs(col.get(0).left-left[i])>ALIGN)throw ambiguous();
                minStart[i]=Math.min(minStart[i],col.get(0).left);
                maxEnd[i]=Math.max(maxEnd[i],col.get(col.size()-1).right);
                cells.add(cell(col));
            }
            result.add(cells);
        }
        for(int i=1;i<left.length;i++)if(minStart[i]-maxEnd[i-1]<10)throw ambiguous();
        return new Table(Evidence.ALIGNED_SELECTABLE_TEXT,result);
    }
    private static String cell(List<PdfWordGeometry.Word> words)throws IOException{
        words.sort(Comparator.comparingDouble(word->word.left));
        StringBuilder value=new StringBuilder();
        PdfWordGeometry.Word first=words.isEmpty()?null:words.get(0),previous=null;
        for(PdfWordGeometry.Word word:words){
            if(Math.abs(word.center()-first.center())>BASELINE
                    ||previous!=null&&word.left<previous.right-AXIS)throw ambiguous();
            if(words.size()>1&&directionSensitive(word.text))throw ambiguous();
            if(previous!=null)value.append(' ');
            value.append(word.text);previous=word;
            if(value.length()>4096)throw ambiguous();
        }
        if(value.indexOf("\ufffd")>=0)throw new IOException("The PDF text encoding could not be recovered without losing characters.");
        return value.toString();
    }
    private static boolean directionSensitive(String text){
        for(int i=0;i<text.length();){
            int cp=text.codePointAt(i);byte direction=Character.getDirectionality(cp);
            if(direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT
                    ||direction==Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC||Character.getType(cp)==Character.FORMAT)return true;
            i+=Character.charCount(cp);
        }
        return false;
    }
    private static boolean near(double a,double b){return Math.abs(a-b)<=AXIS;}
    private static IOException ambiguous(){
        return new IOException("Couldn't verify one simple table. Merged cells, extra page text, multiple tables, and ambiguous layouts aren't converted.");
    }
}
