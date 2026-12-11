package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;

/** The isolated process receives an input PDF and only a separate, unlinked raw raster output handle. */
final class PdfOcrRaster {
    private PdfOcrRaster(){}
    static final String UNSUPPORTED="Recognizing scanned PDF text requires Android 11 or newer.";
    static boolean supported(){return Build.VERSION.SDK_INT>=Build.VERSION_CODES.R;}
    static int inspect(ParcelFileDescriptor input)throws Exception{return read(input,null,0,0)[0];}
    static int[] render(ParcelFileDescriptor input,ParcelFileDescriptor output,int page,int pageCount)throws Exception{
        if(output==null||page<1||page>pageCount)throw new IOException("Select a valid PDF page first.");
        PdfWordRange.validateCount(pageCount);
        return read(input,output,page,pageCount);
    }
    private static int[] read(ParcelFileDescriptor input,ParcelFileDescriptor output,int selected,int count)throws Exception{
        // No fallback to a process or platform that cannot verify isolation and both FD access modes.
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R)throw new IOException(UNSUPPORTED);
        if(!android.os.Process.isIsolated())throw new IOException("The private PDF renderer is unavailable.");
        FileDescriptor source=input.getFileDescriptor();
        StructStat before=Os.fstat(source);
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size<5||before.st_size>PdfSelectableText.MAX_INPUT
                ||access(source)!=OsConstants.O_RDONLY)throw new IOException("Choose a read-only, regular PDF up to 16 MiB.");
        byte[] magic={'%','P','D','F','-'}, header=new byte[5];
        if(Os.pread(source,header,0,header.length,0)!=header.length||!java.util.Arrays.equals(header,magic))
            throw new IOException("The selected file does not have a recognized PDF header.");
        FileDescriptor target=output==null?null:output.getFileDescriptor();
        if(target!=null){
            StructStat state=Os.fstat(target);
            if(!OsConstants.S_ISREG(state.st_mode)||state.st_nlink!=0||state.st_size!=0
                    ||(state.st_dev==before.st_dev&&state.st_ino==before.st_ino)||access(target)!=OsConstants.O_RDWR)
                throw new IOException("The private raster destination could not be verified.");
        }
        ParcelFileDescriptor duplicate=ParcelFileDescriptor.dup(source);
        PdfRenderer renderer;
        try{renderer=new PdfRenderer(duplicate);}
        catch(Exception|LinkageError failure){PdfWordFiles.close(duplicate);throw failure;}
        int[] result;
        try(PdfRenderer doc=renderer){
            int actual=PdfWordRange.validateCount(doc.getPageCount());
            if(target==null)result=new int[]{actual};
            else{
                if(actual!=count)throw new IOException("The PDF changed. Choose it again.");
                try(PdfRenderer.Page page=doc.openPage(selected-1)){
                    result=PdfOcrPlan.raster(page.getWidth(),page.getHeight());
                    int width=result[0],height=result[1];
                    Bitmap image=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
                    try{
                        image.eraseColor(Color.WHITE);
                        Matrix scale=new Matrix();
                        float zoom=Math.min((float)width/page.getWidth(),(float)height/page.getHeight());
                        scale.setScale(zoom,zoom);
                        page.render(image,null,scale,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        writeGray(image,target);
                    }finally{image.recycle();}
                }
            }
        }
        if(!RootFileProvider.identity(before).equals(RootFileProvider.identity(Os.fstat(source))))
            throw new IOException("The PDF changed while being read. Choose it again.");
        return result;
    }
    private static int access(FileDescriptor fd)throws Exception{
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.R)throw new IOException(UNSUPPORTED);
        return Os.fcntlInt(fd,OsConstants.F_GETFL,0)&OsConstants.O_ACCMODE;
    }
    static ParcelFileDescriptor anonymous(File cache)throws IOException{
        if(!supported())throw new IOException(UNSUPPORTED);
        File temp=File.createTempFile("pdf-ocr-", ".gray",cache);
        ParcelFileDescriptor fd=null;
        try{
            fd=ParcelFileDescriptor.open(temp,ParcelFileDescriptor.MODE_READ_WRITE);
            if(!temp.delete())throw new IOException("The private OCR workspace could not be prepared.");
            ParcelFileDescriptor ready=fd;fd=null;return ready;
        }finally{PdfWordFiles.close(fd);if(temp.exists())temp.delete();}
    }
    private static void writeGray(Bitmap image,FileDescriptor target)throws Exception{
        int width=image.getWidth(),height=image.getHeight(),strip=Math.min(24,height);
        int[] colors=new int[width*strip];byte[] gray=new byte[colors.length];
        for(int row=0;row<height;row+=strip){
            int rows=Math.min(strip,height-row),length=rows*width;
            image.getPixels(colors,0,width,0,row,width,rows);
            for(int i=0;i<length;i++){
                int pixel=colors[i];
                gray[i]=(byte)((77*Color.red(pixel)+150*Color.green(pixel)+29*Color.blue(pixel)+128)>>8);
            }
            for(int at=0;at<length;){
                int saved=Os.pwrite(target,gray,at,length-at,(long)row*width+at);
                if(saved<=0)throw new IOException("The private page raster could not be written.");at+=saved;
            }
        }
    }
    static Bitmap load(ParcelFileDescriptor descriptor,int width,int height)throws Exception{
        PdfOcrPlan.checkRaster(width,height);
        FileDescriptor fd=descriptor.getFileDescriptor();
        StructStat bounds=Os.fstat(fd);
        if(!OsConstants.S_ISREG(bounds.st_mode)||bounds.st_nlink!=0||bounds.st_size!=(long)width*height)
            throw new IOException("The private page raster was incomplete.");
        Bitmap raster=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        boolean ready=false;
        try{
            int strip=Math.min(24,height);
            int[] colors=new int[width*strip];byte[] gray=new byte[colors.length];
            for(int row=0;row<height;row+=strip){
                ScanDocuments.checkInterrupted();
                int rows=Math.min(strip,height-row),length=rows*width;
                for(int at=0;at<length;){
                    int n=Os.pread(fd,gray,at,length-at,(long)row*width+at);
                    if(n<=0)throw new IOException("The private page raster was incomplete.");at+=n;
                }
                for(int i=0;i<length;i++){int level=gray[i]&255;colors[i]=0xff000000|level*0x010101;}
                raster.setPixels(colors,0,width,0,row,width,rows);
            }
            ready=true;return raster;
        }finally{if(!ready)raster.recycle();}
    }
}
