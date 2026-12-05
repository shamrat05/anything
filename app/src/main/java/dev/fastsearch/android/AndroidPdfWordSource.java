package dev.fastsearch.android;

import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.graphics.pdf.content.PdfPageTextContent;
import android.graphics.pdf.models.PageMatchBounds;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** API 35 text search supplies geometry. The flattened page string alone is never a table. */
@androidx.annotation.RequiresApi(35)
final class AndroidPdfWordSource implements PdfWordGeometry.Source {
    private static final int MAX_WORDS=400,MAX_DISTINCT=240,MAX_MATCHES=800,MAX_CHARS=24_000;
    private static final long MAX_SOURCE=20L<<20;
    private final PdfRenderer renderer;
    private final ParcelFileDescriptor original;
    final StructStat stat;
    final String identity;

    private AndroidPdfWordSource(ParcelFileDescriptor original,PdfRenderer renderer,StructStat stat){
        this.original=original;this.renderer=renderer;this.stat=stat;identity=RootFileProvider.identity(stat);
    }
    // The isolated service owns the Binder-delivered descriptor. Never opens a path.
    static AndroidPdfWordSource open(ParcelFileDescriptor input)throws Exception{
        if(android.os.Build.VERSION.SDK_INT<35||!android.os.Process.isIsolated())
            throw new IOException("The private PDF parser is not available.");
        StructStat stat=Os.fstat(input.getFileDescriptor());
        int flags=Os.fcntlInt(input.getFileDescriptor(),OsConstants.F_GETFL,0);
        if((flags&OsConstants.O_ACCMODE)!=OsConstants.O_RDONLY||!OsConstants.S_ISREG(stat.st_mode)
                ||stat.st_size<=0||stat.st_size>MAX_SOURCE)throw new IOException("Choose a local PDF up to 20 MB.");
        ParcelFileDescriptor duplicate=ParcelFileDescriptor.dup(input.getFileDescriptor());
        try{return new AndroidPdfWordSource(input,new PdfRenderer(duplicate),stat);}
        catch(RuntimeException|IOException|LinkageError failure){duplicate.close();throw failure;}
    }

    @Override public int pageCount(){return renderer.getPageCount();}

    @Override public PdfWordGeometry.Page read(int pageIndex)throws IOException{
        if(pageIndex<0||pageIndex>=pageCount())throw unavailable();
        long deadline=android.os.SystemClock.elapsedRealtime()+8000;
        try(PdfRenderer.Page page=renderer.openPage(pageIndex)){
            List<PdfPageTextContent> raw=page.getTextContents();
            if(raw.isEmpty())throw new IOException("No selectable text was found. Scans and images need OCR first.");
            // Android API 35 returns one flattened string. Multiple independently bounded
            // text runs are not interpreted as that same index stream.
            if(raw.size()!=1)throw unavailable();
            String stream=raw.get(0).getText();
            if(stream.trim().isEmpty())throw new IOException("No selectable text was found. Scans and images need OCR first.");
            if(stream.length()>MAX_CHARS)throw unavailable();
            Map<String,Map<Integer,RectF>> requested=new LinkedHashMap<>();
            int count=0;
            for(int at=0;at<stream.length();){
                if(space(stream.charAt(at))){at++;continue;}
                int start=at;
                while(at<stream.length()&&!space(stream.charAt(at)))at++;
                String word=stream.substring(start,at);
                if(++count>MAX_WORDS||word.length()>200||word.indexOf('\ufffd')>=0)throw unavailable();
                requested.computeIfAbsent(word,k->new LinkedHashMap<>()).put(start,null);
                if(requested.size()>MAX_DISTINCT)throw unavailable();
            }
            for(Map.Entry<String,Map<Integer,RectF>> e:requested.entrySet()){
                if(Thread.currentThread().isInterrupted()||android.os.SystemClock.elapsedRealtime()>deadline)throw unavailable();
                List<PageMatchBounds> matches=page.searchText(e.getKey());
                if(matches.size()>MAX_MATCHES)throw unavailable();
                for(PageMatchBounds match:matches){
                    int at=match.getTextStartIndex();
                    if(!e.getValue().containsKey(at))continue;
                    List<RectF> bounds=match.getBounds();
                    if(e.getValue().get(at)!=null||bounds.size()!=1)throw unavailable();
                    e.getValue().put(at,bounds.get(0));
                }
            }
            List<PdfWordGeometry.Word> words=new ArrayList<>();
            for(Map.Entry<String,Map<Integer,RectF>> e:requested.entrySet())for(RectF b:e.getValue().values()){
                if(b==null)throw unavailable();
                words.add(new PdfWordGeometry.Word(e.getKey(),b.left,b.top,b.right,b.bottom));
            }
            if(!identity.equals(RootFileProvider.identity(Os.fstat(original.getFileDescriptor()))))
                throw new IOException("The PDF changed while reading. Reopen the file before exporting.");
            return new PdfWordGeometry.Page(page.getWidth(),page.getHeight(),words,Collections.emptyList());
        }catch(android.system.ErrnoException|RuntimeException|LinkageError failure){throw unavailable();}
    }
    private static boolean space(char ch){return Character.isWhitespace(ch)||Character.isSpaceChar(ch);}
    private static IOException unavailable(){
        return new IOException("This Android PDF engine couldn't verify every selectable word's position.");
    }
    @Override public void close()throws IOException{
        renderer.close(); // Binder handler closes the original after this view.
    }
}
