package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;

/** Raster PDF staging; never writes to a page source. */
final class ScanPdf {
    static final int PAPER_WIDTH=612,PAPER_HEIGHT=792;
    private static final int MARGIN=24;
    private ScanPdf(){}
    static final class Page {
        final File source;
        final long sourceLength;
        final int orientation;
        private final EncodedPhoto encoded;
        final Bitmap thumbnail;
        int quarterTurns;
        ScanPageTuning.Recipe tuning=ScanPageTuning.ORIGINAL;
        private Bitmap tunedThumbnail;
        void adjust(ScanPageTuning.Recipe recipe){
            installAdjustment(recipe,applyTuning(thumbnail,recipe));
        }
        void installAdjustment(ScanPageTuning.Recipe recipe,Bitmap next){
            tuning=recipe;tunedThumbnail=next==thumbnail?null:next;
        }
        Bitmap displayThumbnail(){return tunedThumbnail==null?thumbnail:tunedThumbnail;}
        ScanMark mark,previousMark;
        boolean hasMarkUndo;
        void setMark(ScanMark next){
            previousMark=mark;hasMarkUndo=true;mark=next;
        }
        void undoMark(){if(hasMarkUndo){mark=previousMark;previousMark=null;hasMarkUndo=false;}}
        private Page(File file,int orientation,Bitmap preview,EncodedPhoto encoded){
            source=file;sourceLength=file.length();this.orientation=orientation;
            thumbnail=preview;this.encoded=encoded;
        }
    }
    static boolean supportsStillWebP(){return Build.VERSION.SDK_INT>=28;}
    static boolean supportsHeif(){return Build.VERSION.SDK_INT>=29&&ModernPhoto.hasHeif();}

    static Page openPage(File image)throws IOException{
        EncodedPhoto format=EncodedPhoto.extended(image);
        if(format==EncodedPhoto.LEGACY)return openLegacyPage(image);
        if(Build.VERSION.SDK_INT<28||(format==EncodedPhoto.HEIF&&!supportsHeif()))
            throw new IOException("This device does not support this photo format. Choose a JPEG or PNG instead.");
        Bitmap thumb=ModernPhoto.decode(image,format,320,100_000);
        // ImageDecoder applies encoded orientation itself. Never apply it a second time.
        return new Page(image,ExifInterface.ORIENTATION_NORMAL,thumb,format);
    }
    static Page openLegacyPage(File image)throws IOException{
        int orientation=ExifInterface.ORIENTATION_NORMAL;
        BitmapFactory.Options bounds=bounds(image);
        try{orientation=new ExifInterface(image.getPath()).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL);}
        catch(IOException missing){/* PNG/JPEG without usable EXIF; use normal orientation. */}
        Bitmap thumb=decode(image,bounds,orientation,0,320,100_000);
        return new Page(image,orientation,thumb,EncodedPhoto.LEGACY);
    }
    private enum EncodedPhoto {
        LEGACY,WEBP,HEIF;

        /** New codecs are opt-in by byte signature, never a caller's extension or MIME. */
        static EncodedPhoto extended(File source)throws IOException{
            byte[] prefix=new byte[21];int count=0;
            try(FileInputStream stream=new FileInputStream(source)){
                while(count<prefix.length){
                    int read=stream.read(prefix,count,prefix.length-count);
                    if(read<=0)break;
                    count+=read;
                }
            }
            if(count>=12&&is(prefix,0,"RIFF")&&is(prefix,8,"WEBP")){
                if(count>=21&&is(prefix,12,"VP8X")&&(prefix[20]&2)!=0)
                    throw new IOException("Animated WebP files cannot be used as scan pages.");
                return WEBP;
            }
            if(count>=12&&is(prefix,4,"ftyp")
                    &&(is(prefix,8,"heic")||is(prefix,8,"heix")||is(prefix,8,"mif1")))return HEIF;
            return LEGACY;
        }
        private static boolean is(byte[] bytes,int offset,String value){
            for(int i=0;i<value.length();i++)if((bytes[i+offset]&255)!=value.charAt(i))return false;
            return true;
        }
    }

    // Keep all framework ImageDecoder references behind runtime guards (minSdk 26).
    @android.annotation.TargetApi(28)
    private static final class ModernPhoto {
        @android.annotation.TargetApi(29)
        static boolean hasHeif(){return ImageDecoder.isMimeTypeSupported("image/heif");}

        static Bitmap decode(File file,EncodedPhoto format,int edge,int maxPixels)throws IOException{
            if(file.length()<=0||file.length()>(20L<<20))
                throw new IOException("Choose a photo no larger than 20 MiB.");
            Bitmap result;
            try{
                result=ImageDecoder.decodeBitmap(ImageDecoder.createSource(file),(decoder,info,source)->{
                    String mime=info.getMimeType();
                    if(format==EncodedPhoto.WEBP?!"image/webp".equals(mime)
                            :!"image/heif".equals(mime)&&!"image/heic".equals(mime))
                        throw new IllegalArgumentException("Photo header does not match its encoded format");
                    if(info.isAnimated())throw new IllegalArgumentException("Choose a still photo");
                    int w=info.getSize().getWidth(),h=info.getSize().getHeight();
                    // Keep this additional decoder's input limited as well as the output raster.
                    if(w<=0||h<=0||w>16000||h>16000||(long)w*h>48_000_000L)
                        throw new IllegalArgumentException("Choose a photo within the scanner's image size limit");
                    double scale=Math.min(1,Math.min(edge/(double)Math.max(w,h),
                            Math.sqrt(maxPixels/((double)w*h))));
                    decoder.setTargetSize(Math.max(1,(int)(w*scale)),Math.max(1,(int)(h*scale)));
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
                    decoder.setOnPartialImageListener(problem->false);
                });
            }catch(IllegalArgumentException|IllegalStateException invalid){
                throw new IOException("Choose a readable still photo within the image size limit.",invalid);
            }catch(OutOfMemoryError unavailable){
                throw new IOException("Not enough memory to read that photo.",unavailable);
            }
            if(result.getWidth()>edge||result.getHeight()>edge||(long)result.getWidth()*result.getHeight()>maxPixels){
                result.recycle();
                throw new IOException("The decoded photo exceeded the image size limit.");
            }
            return result;
        }
    }

    private static BitmapFactory.Options bounds(File source)throws IOException{
        BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;
        BitmapFactory.decodeFile(source.getPath(),options);
        if(options.outWidth<=0||options.outHeight<=0||options.outWidth>16000||options.outHeight>16000
                ||(long)options.outWidth*options.outHeight>80_000_000
                ||(!"image/jpeg".equals(options.outMimeType)&&!"image/png".equals(options.outMimeType)))
            throw new IOException("Choose a readable JPEG or PNG within the image size limit.");
        return options;
    }
    private static Bitmap decode(File file,BitmapFactory.Options size,int orient,int turns,int edge,int maxPixels)throws IOException{
        BitmapFactory.Options read=new BitmapFactory.Options();
        read.inPreferredConfig=Bitmap.Config.ARGB_8888;read.inScaled=false;read.inSampleSize=1;
        while(true){
            int w=(size.outWidth+read.inSampleSize-1)/read.inSampleSize,h=(size.outHeight+read.inSampleSize-1)/read.inSampleSize;
            if(w<=edge&&h<=edge&&(long)w*h<=maxPixels)break;
            read.inSampleSize*=2;
        }
        Bitmap pixels=BitmapFactory.decodeFile(file.getPath(),read);
        if(pixels==null)throw new IOException("The image could not be decoded.");
        Matrix matrix=new Matrix();
        switch(orient){
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL:matrix.setScale(-1,1);break;
            case ExifInterface.ORIENTATION_ROTATE_180:matrix.setRotate(180);break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL:matrix.setScale(1,-1);break;
            case ExifInterface.ORIENTATION_TRANSPOSE:matrix.setRotate(90);matrix.postScale(-1,1);break;
            case ExifInterface.ORIENTATION_ROTATE_90:matrix.setRotate(90);break;
            case ExifInterface.ORIENTATION_TRANSVERSE:matrix.setRotate(-90);matrix.postScale(-1,1);break;
            case ExifInterface.ORIENTATION_ROTATE_270:matrix.setRotate(-90);break;
        }
        matrix.postRotate(turns*90);
        if(matrix.isIdentity())return pixels;
        Bitmap oriented=null;
        try{
            oriented=Bitmap.createBitmap(pixels,0,0,pixels.getWidth(),pixels.getHeight(),matrix,true);
            return oriented;
        }finally{
            if(oriented!=pixels)pixels.recycle();
        }
    }
    static Bitmap applyTuning(Bitmap source,ScanPageTuning.Recipe recipe){
        if(recipe.unchanged())return source;
        Bitmap corrected=recipe.straightened()?straighten(source,recipe.corners):source;
        try{
            ScanPageTuning.Pixels frame=recipe.straightened()
                    ?new ScanPageTuning.Pixels(0,0,corrected.getWidth(),corrected.getHeight())
                    :recipe.pixels(corrected.getWidth(),corrected.getHeight());
            if(recipe.mode==ScanPageTuning.Mode.ORIGINAL)
                return corrected==source?Bitmap.createBitmap(source,frame.l,frame.t,frame.width(),frame.height()):corrected;
            Bitmap adjusted=Bitmap.createBitmap(frame.width(),frame.height(),Bitmap.Config.ARGB_8888);
            int[] row=new int[frame.width()];
            for(int y=0;y<frame.height();y++){
                corrected.getPixels(row,0,row.length,frame.l,frame.t+y,row.length,1);
                for(int x=0;x<row.length;x++)row[x]=ScanPageTuning.apply(row[x],recipe);
                adjusted.setPixels(row,0,row.length,0,y,row.length,1);
            }
            return adjusted;
        }finally{
            if(corrected!=source&&recipe.mode!=ScanPageTuning.Mode.ORIGINAL)corrected.recycle();
        }
    }

    private static Bitmap straighten(Bitmap source,ScanPerspective.Quad corners){
        ScanPerspective.Plan plan=corners.plan(source.getWidth(),source.getHeight());
        if(plan==null)throw new IllegalArgumentException("These corners cannot be straightened at this image size.");
        Matrix inverse=new Matrix(),forward=new Matrix();
        inverse.setValues(plan.destinationToSource());
        if(!inverse.invert(forward))throw new IllegalArgumentException("Choose four separate page corners.");
        Bitmap output=Bitmap.createBitmap(plan.width,plan.height,Bitmap.Config.ARGB_8888);
        boolean success=false;
        try{
            android.graphics.Canvas canvas=new android.graphics.Canvas(output);
            canvas.drawColor(Color.WHITE);
            BitmapShader shader=new BitmapShader(source,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);
            shader.setLocalMatrix(forward);
            Paint sample=new Paint(Paint.FILTER_BITMAP_FLAG);
            sample.setShader(shader);
            // Sample only the rectangular destination; nothing outside the four handles is drawn.
            canvas.drawRect(0,0,plan.width,plan.height,sample);
            success=true;
            return output;
        }finally{if(!success)output.recycle();}
    }

    private static Bitmap tuned(Page page,int edge,int maxPixels)throws IOException{
        Bitmap raw=sourceBitmap(page,edge,maxPixels);
        Bitmap filtered=null;
        try{filtered=applyTuning(raw,page.tuning);return filtered;}
        finally{if(filtered!=raw)raw.recycle();}
    }
    static Bitmap ocrImage(Page page)throws IOException{
        // Same non-destructive crop/effects as export, then user rotation; visual marks are not OCR input.
        Bitmap filtered=tuned(page,2400,3_200_000);
        Bitmap rotated=null;
        try{return rotated=upright(filtered,page.quarterTurns);}
        finally{if(rotated!=filtered)filtered.recycle();}
    }
    /** Bounded copy of the exact upright raster fed to recognition, not the uncropped photo. */
    static Bitmap ocrReviewPreview(Bitmap input){
        final int edge=1200;
        int w=input.getWidth(),h=input.getHeight(),large=Math.max(w,h);
        if(large<=edge)return input.copy(Bitmap.Config.ARGB_8888,false);
        return Bitmap.createScaledBitmap(input,Math.max(1,Math.round(w*(edge/(float)large))),
                Math.max(1,Math.round(h*(edge/(float)large))),true);
    }
    private static Bitmap upright(Bitmap source,int turns){
        if(turns==0)return source;
        Matrix rotation=new Matrix();rotation.setRotate(turns*90);
        return Bitmap.createBitmap(source,0,0,source.getWidth(),source.getHeight(),rotation,false);
    }
    static void configureReplacement(Page original,Page candidate,boolean keepCleanupAndMark){
        if(original==candidate)throw new IllegalArgumentException("Replacement must be a separate image.");
        candidate.quarterTurns=0;
        candidate.adjust(keepCleanupAndMark?ScanPageReplacement.cleanupFrom(original.tuning):ScanPageTuning.ORIGINAL);
        candidate.mark=keepCleanupAndMark?original.mark:null;
    }
    private static Bitmap sourceBitmap(Page page,int edge,int maxPixels)throws IOException{
        if(page.encoded==EncodedPhoto.LEGACY)
            return decode(page.source,bounds(page.source),page.orientation,0,edge,maxPixels);
        if(Build.VERSION.SDK_INT<28||(page.encoded==EncodedPhoto.HEIF&&!supportsHeif()))
            throw new IOException("This device no longer supports the saved photo format.");
        return ModernPhoto.decode(page.source,page.encoded,edge,maxPixels);
    }
    static Bitmap markImage(Page asset)throws IOException{
        return decode(asset.source,bounds(asset.source),asset.orientation,0,600,210_000);
    }
    static void drawPaper(android.graphics.Canvas canvas,Bitmap source,int turns,boolean sharp,ScanMark mark){
        canvas.drawColor(Color.WHITE);
        boolean cross=(turns&1)==1;
        float scale=Math.min((PAPER_WIDTH-2f*MARGIN)/(cross?source.getHeight():source.getWidth()),
                (PAPER_HEIGHT-2f*MARGIN)/(cross?source.getWidth():source.getHeight()));
        float w=source.getWidth()*scale,h=source.getHeight()*scale;
        float cx=PAPER_WIDTH/2f,cy=PAPER_HEIGHT/2f;
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|(sharp?0:Paint.FILTER_BITMAP_FLAG));
        int layer=canvas.save();
        canvas.rotate(turns*90,cx,cy);
        canvas.drawBitmap(source,null,new RectF(cx-w/2,cy-h/2,cx+w/2,cy+h/2),paint);
        canvas.restoreToCount(layer);
        if(mark!=null)mark.draw(canvas);
    }
    private static ScanRasterPdf.Image raster(Bitmap image,boolean interpolate){
        int width=image.getWidth();
        return new ScanRasterPdf.Image(width,image.getHeight(),interpolate,
                (y,row)->image.getPixels(row,0,width,0,y,width,1));
    }

    static File stage(List<Page> pages,File workspace)throws IOException{
        if(pages.isEmpty()||pages.size()>ScanDocuments.MAX_PAGES)
            throw new IOException("Choose 1–"+ScanDocuments.MAX_PAGES+" scanned pages.");
        return stage(pages,workspace,ScanExportPlan.standard(pages.size()));
    }
    static File stage(List<Page> pages,File workspace,ScanExportPlan plan)throws IOException{
        return stage(pages,workspace,plan,null,null).file;
    }
    static final class Staged {
        final File file;
        final int pagesWithText;
        Staged(File file,int pagesWithText){this.file=file;this.pagesWithText=pagesWithText;}
    }
    static Staged stage(List<Page> pages,File workspace,ScanExportPlan plan,OfflineOcr.Session ocr,
                        OfflineOcr.Language language)throws IOException{
        if((ocr==null)!=(language==null))throw new IllegalArgumentException("Choose both an OCR engine and language.");
        int count=plan.count();
        if(plan.end>pages.size()||count<1||count>Math.min(ScanDocuments.MAX_PAGES,ScanRasterPdf.MAX_PAGES))
            throw new IOException("The selected pages no longer match the scan.");
        File output=File.createTempFile("scan-pdf-", ".pdf",workspace);
        boolean keep=false;
        int pagesWithText=0;
        try{
            try(FileOutputStream file=new FileOutputStream(output);
                BufferedOutputStream sink=new BufferedOutputStream(file,32*1024)){
                ScanRasterPdf pdf=new ScanRasterPdf(sink,64L<<20,count,plan.width,plan.height,
                        ScanDocuments::checkInterrupted);
                for(int index=plan.start;index<plan.end;index++){
                    ScanDocuments.checkInterrupted();
                    Page item=pages.get(index);
                    Bitmap pixels=tuned(item,plan.quality.edge,plan.quality.maxPixels);
                    Bitmap upright=null;
                    try{
                        ScanMark mark=item.mark;
                        ScanMarkPlacement placement=mark==null?null:mark.placement();
                        ScanRasterPdf.Placement picture=ScanRasterPdf.fit(plan.width,plan.height,plan.margin,
                                pixels.getWidth(),pixels.getHeight(),item.quarterTurns);
                        List<ScanRasterPdf.Word> words=Collections.emptyList();
                        ScanRasterPdf.Placement textAt=null;
                        int ow=0,oh=0;
                        if(ocr!=null){
                            upright=upright(pixels,item.quarterTurns);
                            ow=upright.getWidth();oh=upright.getHeight();
                            textAt=ScanRasterPdf.fit(plan.width,plan.height,plan.margin,ow,oh,0);
                            try{
                                words=ocr.readWords(upright,language);
                            }catch(IOException failure){
                                ScanDocuments.checkInterrupted();
                                throw new IOException("Could not add searchable text to page "+(index+1)+": "
                                        +failure.getMessage(),failure);
                            }
                            if(!words.isEmpty())pagesWithText++;
                            if(upright!=pixels)upright.recycle();
                            upright=null;
                        }
                        pdf.page(raster(pixels,item.tuning.mode!=ScanPageTuning.Mode.BW),picture,
                                mark==null?null:raster(mark.image,true),
                                mark==null?null:fitMark(plan,placement),
                                mark==null?255:Math.round(255*(.15f+.85f*ScanMarkPlacement.unit(mark.opacity))),
                                words,textAt,ow,oh);
                    }finally{
                        if(upright!=null&&upright!=pixels)upright.recycle();
                        pixels.recycle();
                    }
                }
                if(ocr!=null&&pagesWithText==0)
                    throw new IOException("No readable text was found. Try clearer pages, a different language, or choose Image PDF.");
                pdf.finish();
                sink.flush();
                file.getFD().sync();
            }
            ParcelFileDescriptor descriptor=ParcelFileDescriptor.open(output,ParcelFileDescriptor.MODE_READ_ONLY);
            PdfRenderer verify=null;
            try{
                verify=new PdfRenderer(descriptor);
                if(verify.getPageCount()!=count)throw new IOException("The PDF page count did not match the draft.");
                for(int i=0;i<verify.getPageCount();i++){
                    ScanDocuments.checkInterrupted();
                    try(PdfRenderer.Page page=verify.openPage(i)){
                        if(page.getWidth()!=plan.width||page.getHeight()!=plan.height)
                            throw new IOException("A PDF page failed verification.");
                    }
                }
            }finally{if(verify!=null)verify.close();else descriptor.close();}
            keep=true;return new Staged(output,pagesWithText);
        }catch(OutOfMemoryError unavailable){
            throw new IOException("Not enough memory to export this scan. Try fewer pages or lower image detail.",unavailable);
        }finally{
            if(!keep)output.delete();
        }
    }
    private static ScanRasterPdf.Placement fitMark(ScanExportPlan plan,ScanMarkPlacement placement){
        // Keep existing mark settings and shape; fit the Letter mark canvas into the chosen page.
        double scale=Math.min(plan.width/(double)PAPER_WIDTH,plan.height/(double)PAPER_HEIGHT);
        double left=(plan.width-PAPER_WIDTH*scale)/2d+placement.left*scale;
        double top=(plan.height-PAPER_HEIGHT*scale)/2d+placement.top*scale;
        return ScanRasterPdf.overlay(plan.height,left,top,placement.width*scale,placement.height*scale);
    }

}
