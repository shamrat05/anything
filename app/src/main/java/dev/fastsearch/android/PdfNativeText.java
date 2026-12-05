package dev.fastsearch.android;

import android.annotation.SuppressLint;
import android.graphics.RectF;
import android.graphics.pdf.PdfRenderer;
import android.graphics.pdf.PdfRendererPreV;
import android.graphics.pdf.content.PdfPageTextContent;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.ext.SdkExtensions;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class PdfNativeText {
    static boolean available(){
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 13);
    }
    static int inspect(ParcelFileDescriptor source)throws Exception{
        return read(source,null).total;
    }
    static List<PdfSelectableText.Page> extract(ParcelFileDescriptor source,PdfWordRange range)throws Exception{
        if(range==null)throw new IOException("Select pages before extracting text.");
        return read(source,range).pages;
    }
    private static Collector read(ParcelFileDescriptor source,PdfWordRange range)throws Exception{
        // Never fall back to the host process, even on an unsupported Android version.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !available())
            throw new IOException("This Android version does not provide PDF text extraction.");
        if (!android.os.Process.isIsolated())
            throw new IOException("The private PDF parser is not available.");
        java.io.FileDescriptor fd=source.getFileDescriptor();
        if((Os.fcntlInt(fd,OsConstants.F_GETFL,0)&OsConstants.O_ACCMODE)!=OsConstants.O_RDONLY)
            throw new IOException("PDF extraction requires a read-only input.");
        StructStat before=Os.fstat(fd);
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size<5||before.st_size>PdfSelectableText.MAX_INPUT)
            throw new IOException("Choose a regular PDF of up to 16 MiB from local Files.");
        byte[] header=new byte[5];
        if(Os.pread(source.getFileDescriptor(),header,0,header.length,0)!=5
                ||header[0]!='%'||header[1]!='P'||header[2]!='D'||header[3]!='F'||header[4]!='-')
            throw new IOException("The selected file does not have a recognized PDF header.");
        Collector collector=new Collector(range);
        if(Build.VERSION.SDK_INT>=35)Platform35.read(source,collector);
        else Extension13.read(source,collector);
        StructStat after=Os.fstat(source.getFileDescriptor());
        if(!RootFileProvider.identity(before).equals(RootFileProvider.identity(after)))
            throw new IOException("The PDF changed while being read. Choose it again.");
        return collector;
    }
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private static final class Platform35{
        @SuppressLint("NewApi") static void read(ParcelFileDescriptor source,Collector out)throws Exception{
            try(ParcelFileDescriptor duplicate=ParcelFileDescriptor.dup(source.getFileDescriptor());
                PdfRenderer reader=new PdfRenderer(duplicate)){
                out.count(reader.getPageCount());
                if(out.range==null)return;
                for(int i=out.range.firstIndex();i<out.range.endExclusive();i++)try(PdfRenderer.Page page=reader.openPage(i)){
                    out.add(page.getTextContents());
                }
            }
        }
    }
    @SuppressLint({"NewApi","ClassVerificationFailure"})
    private static final class Extension13{
        static void read(ParcelFileDescriptor source,Collector out)throws Exception{
            try(ParcelFileDescriptor duplicate=ParcelFileDescriptor.dup(source.getFileDescriptor());
                PdfRendererPreV reader=new PdfRendererPreV(duplicate)){
                out.count(reader.getPageCount());
                if(out.range==null)return;
                for(int i=out.range.firstIndex();i<out.range.endExclusive();i++)try(PdfRendererPreV.Page page=reader.openPage(i)){
                    out.add(page.getTextContents());
                }
            }
        }
    }

    @SuppressLint("NewApi")
    private static final class Collector{
        final List<PdfSelectableText.Page> pages=new ArrayList<>();
        final PdfWordRange range;
        int total,chunks,boxes,chars;
        Collector(PdfWordRange range){ this.range=range; }
        void count(int count)throws IOException{
            total=PdfWordRange.validateCount(count);
            if(range!=null&&total!=range.total)
                throw new IOException("The PDF page count changed. Choose it again before converting.");
        }
        void add(List<PdfPageTextContent> values)throws IOException{
            List<PdfSelectableText.Chunk> result=new ArrayList<>();
            if(values.size()>PdfSelectableText.MAX_CHUNKS-chunks)
                throw new IOException("This page range has too many text blocks. Try a shorter range.");
            chunks+=values.size();
            PdfSelectableText.limits(range.count(),chunks,boxes,chars);
            for(PdfPageTextContent content:values){
                String raw=content.getText();List<RectF> rects=content.getBounds();
                if(raw.length()>PdfSelectableText.MAX_CHARS-chars||rects.size()>PdfSelectableText.MAX_BOXES-boxes)
                    throw new IOException("The selected range is too dense. Choose fewer or less dense pages.");
                String text=PdfSelectableText.normalize(raw);
                // Bound text before and after Unicode normalization.
                chars+=Math.max(raw.length(),text.length());boxes+=rects.size();
                PdfSelectableText.limits(range.count(),chunks,boxes,chars);
                List<PdfSelectableText.Box> bounds=new ArrayList<>();
                for(RectF r:rects)bounds.add(new PdfSelectableText.Box(r.left,r.top,r.right,r.bottom));
                result.add(new PdfSelectableText.Chunk(text,bounds));
            }
            pages.add(new PdfSelectableText.Page(result));
        }
    }
    private PdfNativeText(){}
}
