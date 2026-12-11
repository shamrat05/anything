package dev.fastsearch.android;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Strict raster, text, and batch budgets for explicitly requested offline PDF OCR. */
final class PdfOcrPlan {
    static final int MAX_PAGES=5, MAX_SIDE=2400, MAX_PIXELS=3_150_000, MAX_PAGE_CHARS=30_000, MAX_CHARS=60_000;
    static final long TIME_MILLIS=90_000L;
    private PdfOcrPlan(){}
    static void checkRange(PdfWordRange range)throws IOException{
        if(range==null||range.count()>MAX_PAGES)throw new IOException("Choose at most 5 pages for offline text recognition.");
    }
    static int[] raster(int pointsWide,int pointsHigh)throws IOException{
        if(pointsWide<1||pointsHigh<1)throw new IOException("The PDF page size could not be verified.");
        double scale=Math.min(3.2,Math.min((double)MAX_SIDE/Math.max(pointsWide,pointsHigh),
                Math.sqrt((double)MAX_PIXELS/((long)pointsWide*pointsHigh))));
        int width=(int)Math.floor(pointsWide*scale),height=(int)Math.floor(pointsHigh*scale);
        checkRaster(width,height);return new int[]{width,height};
    }
    static void checkRaster(int width,int height)throws IOException{
        if(width<1||height<1||width>MAX_SIDE||height>MAX_SIDE||(long)width*height>MAX_PIXELS)
            throw new IOException("The PDF page exceeds the safe offline raster limit.");
    }
    static PdfTextDocx.Draft draft(PdfWordRange range,List<String> texts)throws IOException{
        checkRange(range);
        if(texts==null||texts.size()!=range.count())throw new IOException("Not every requested page returned a result.");
        int size=0;List<PdfSelectableText.Page> pages=new ArrayList<>();
        for(String raw:texts){
            if(raw==null||raw.length()>MAX_PAGE_CHARS)
                throw new IOException("This page has too much recognized text. Select fewer or less dense pages.");
            String text=PdfSelectableText.normalize(raw).trim();
            size+=Math.max(raw.length(),text.length());
            if(text.length()>MAX_PAGE_CHARS||size>MAX_CHARS)
                throw new IOException("The recognized text limit was reached. Choose a smaller range.");
            pages.add(new PdfSelectableText.Page(text.isEmpty()?Collections.emptyList():
                    Collections.singletonList(new PdfSelectableText.Chunk(text,Collections.emptyList()))));
        }
        if(pages.stream().allMatch(page->page.chunks.isEmpty()))
            throw new IOException("No readable text was found. Try the other language or a clearer scan.");
        return PdfTextDocx.reflow(pages);
    }
}
