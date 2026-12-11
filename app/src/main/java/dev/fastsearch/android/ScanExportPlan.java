package dev.fastsearch.android;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Copy settings; never edit the source draft or silently shorten a page range. */
final class ScanExportPlan {
    private static final Pattern RANGE=Pattern.compile("(\\p{Nd}{1,2})(?:\\s*[-–]\\s*(\\p{Nd}{1,2}))?");
    enum Paper {
        LETTER("US Letter",612,792), A4("A4",595,842), A5("A5",420,595);
        final String label;
        final int width,height;
        Paper(String label,int width,int height){this.label=label;this.width=width;this.height=height;}
        @Override public String toString(){return label;}
    }
    enum Quality {
        SMALL("Smaller file",1000,620_000), STANDARD("Standard",1600,1_200_000),
        DETAIL("More detail",2400,3_200_000);
        final String label;
        final int edge,maxPixels;
        Quality(String label,int edge,int maxPixels){this.label=label;this.edge=edge;this.maxPixels=maxPixels;}
        @Override public String toString(){return label;}
    }
    final int start,end,width,height,margin;
    final Quality quality;
    private ScanExportPlan(int start,int end,Paper paper,Quality quality,boolean landscape){
        this.start=start;this.end=end;this.quality=quality;
        width=landscape?paper.height:paper.width;
        height=landscape?paper.width:paper.height;
        margin=Math.round(24*Math.min(width,height)/612f);
    }
    static ScanExportPlan standard(int total){return create("",total,Paper.LETTER,Quality.STANDARD,false);}
    static ScanExportPlan create(String input,int total,Paper paper,Quality quality,boolean landscape){
        if(total<1||total>32||paper==null||quality==null)throw new IllegalArgumentException("Choose a scanned draft with 1 to 32 pages.");
        if(input==null||input.length()>24)throw new IllegalArgumentException("Enter one page or range, like 2 or 2-5.");
        String range=input.trim();
        if(range.isEmpty())return new ScanExportPlan(0,total,paper,quality,landscape);
        Matcher match=RANGE.matcher(range);
        if(!match.matches())throw new IllegalArgumentException("Enter one page or range, like 2 or 2-5.");
        int first=digits(match.group(1)),last=match.group(2)==null?first:digits(match.group(2));
        if(first<1||last<first||last>total)throw new IllegalArgumentException("Enter a page or range from 1 to "+total+".");
        return new ScanExportPlan(first-1,last,paper,quality,landscape);
    }
    private static int digits(String value){
        int result=0;
        for(int offset=0;offset<value.length();){
            int cp=value.codePointAt(offset);
            result=result*10+Character.digit(cp,10);
            offset+=Character.charCount(cp);
        }
        return result;
    }
    boolean all(int total){return start==0&&end==total;}
    int count(){return end-start;}
}
