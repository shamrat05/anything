package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/** Bounded, static-image, read-only input with a separate Downloads copy. */
final class ImageEditCopy {
    static final int QUALITY=92;
    private static final long MAX_SOURCE_BYTES=64L*1024*1024;
    private static final int MAX_SOURCE_EDGE=16384, MAX_SOURCE_PIXELS=100_000_000;

    enum Format {
        PNG("png","image/png"), JPEG("jpg","image/jpeg"), WEBP("webp","image/webp");
        final String extension,mime;
        Format(String extension,String mime){this.extension=extension;this.mime=mime;}
        @SuppressWarnings("deprecation") Bitmap.CompressFormat encoder(){
            if(this==PNG)return Bitmap.CompressFormat.PNG;
            if(this==JPEG)return Bitmap.CompressFormat.JPEG;
            return Build.VERSION.SDK_INT>=30?Bitmap.CompressFormat.WEBP_LOSSY:Bitmap.CompressFormat.WEBP;
        }
    }

    static final class Source {
        final String path,identity,name;
        final boolean root;
        Source(String path,String identity,String name,boolean root){
            this.path=path;this.identity=identity;this.name=name;this.root=root;
        }
        ParcelFileDescriptor open(Context context) throws Exception {
            return SafeFileAccess.open(context,path,root);
        }
        void verify(ParcelFileDescriptor file) throws Exception {
            if(!identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor()))))
                throw new IOException("The picture changed. Close the editor and reopen it.");
        }
    }

    static final class Info {
        final int width,height,orientation,maxEdge;
        Info(int width,int height,int orientation){
            this.width=width;this.height=height;this.orientation=orientation;
            maxEdge=ImageEditPlan.maxEdge(width,height);
        }
        int[] dimensions(int edge,int turn){
            return ImageEditPlan.dimensions(width,height,edge,(orientation>=5&&orientation<=8?1:0)^turn);
        }
        int[] oriented(int turn){return ImageEditPlan.oriented(width,height,orientation,turn);}
        int[] dimensions(ImageEditPlan.Edit edit,boolean preview){
            int[] full=oriented(edit.turn);
            return ImageEditPlan.output(full[0],full[1],edit,preview);
        }
        int maxEdge(ImageEditPlan.Edit edit){
            int[] full=oriented(edit.turn),crop=ImageEditPlan.cropped(full[0],full[1],edit.crop);
            return ImageEditPlan.maxEdge(crop[0],crop[1]);
        }
    }

    private ImageEditCopy(){}

    static boolean eligible(String name,long size){
        return size>0&&size<=MAX_SOURCE_BYTES&&name.toLowerCase(Locale.ROOT).matches(".+[.](jpe?g|png|webp)");
    }

    static Info inspect(Context app,Source source) throws Exception {
        try(ParcelFileDescriptor file=source.open(app)){return inspect(file,source);}
    }

    private static Info inspect(ParcelFileDescriptor file,Source source) throws Exception {
        source.verify(file);
        long size=file.getStatSize();
        if(!eligible(source.name,size))throw new IOException("Choose a JPEG, PNG or WebP picture up to 64 MiB.");
        FileDescriptor fd=file.getFileDescriptor();
        staticRaster(fd,size);
        Os.lseek(fd,0,OsConstants.SEEK_SET);
        BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
        BitmapFactory.decodeFileDescriptor(fd,null,bounds);
        int width=bounds.outWidth,height=bounds.outHeight;
        if(width<=0||height<=0||width>MAX_SOURCE_EDGE||height>MAX_SOURCE_EDGE||(long)width*height>MAX_SOURCE_PIXELS)
            throw new IOException("This picture is unreadable or too large for safe editing.");
        int orientation=ImageOrientation.read(file);
        source.verify(file);
        return new Info(width,height,orientation);
    }

    private static void staticRaster(FileDescriptor fd,long size) throws Exception {
        byte[] header=new byte[16];read(fd,header,0);
        if((header[0]&255)==255&&(header[1]&255)==216)return;
        if((header[0]&255)==137&&tag(header,1,"PNG")&&(header[4]&255)==13
                &&(header[5]&255)==10&&(header[6]&255)==26&&(header[7]&255)==10){
            // acTL must appear before the first IDAT. Avoid scanning image payload.
            byte[] chunk=new byte[8];long pos=8;
            for(int index=0;index<512&&pos<=size-12;index++){
                read(fd,chunk,pos);
                long length=((chunk[0]&255L)<<24)|((chunk[1]&255L)<<16)|((chunk[2]&255L)<<8)|(chunk[3]&255L);
                if(length>size-pos-12)break;
                if(tag(chunk,4,"acTL"))throw animated();
                if(tag(chunk,4,"IDAT"))return;
                pos+=length+12;
            }
        }else if(tag(header,0,"RIFF")&&tag(header,8,"WEBP")){
            if(tag(header,12,"VP8X")){
                byte[] flags=new byte[1];read(fd,flags,20);
                if((flags[0]&2)!=0)throw animated();
                return;
            }
            if(tag(header,12,"VP8 ")||tag(header,12,"VP8L"))return;
        }
        throw new IOException("This is not a supported static JPEG, PNG or WebP picture.");
    }

    private static IOException animated(){return new IOException("Animated pictures are not supported by this editor.");}
    private static boolean tag(byte[] bytes,int offset,String tag){
        for(int i=0;i<tag.length();i++)if((bytes[offset+i]&255)!=tag.charAt(i))return false;
        return true;
    }
    private static void read(FileDescriptor fd,byte[] bytes,long position) throws Exception {
        for(int done=0;done<bytes.length;){
            int count=Os.pread(fd,bytes,done,bytes.length-done,position+done);
            if(count<=0)throw new IOException("This picture is incomplete.");
            done+=count;
        }
    }

    static Bitmap render(Context app,Source source,int edge,int turn,Format format,boolean preview) throws Exception {
        return render(app,source,legacyEdit(app,source,edge,turn),format,preview);
    }

    private static ImageEditPlan.Edit legacyEdit(Context app,Source source,int edge,int turn) throws Exception {
        Info info=inspect(app,source);
        if(edge<1||edge>info.maxEdge)throw new IOException("Choose a longest edge from 1 to "+info.maxEdge+" pixels.");
        ImageEditPlan.Edit edit=ImageEditPlan.Edit.ORIGINAL.export(edge,QUALITY);
        for(int n=0;n<(turn&3);n++)edit=edit.rotate();
        return edit;
    }

    static Bitmap render(Context app,Source source,ImageEditPlan.Edit edit,Format format,boolean preview) throws Exception {
        try(ParcelFileDescriptor file=source.open(app)){
            Info info=inspect(file,source);
            int[] whole=info.oriented(edit.turn);
            int[] out=info.dimensions(edit,preview);
            int sample=ImageEditPlan.sample(info.width,info.height,ImageEditPlan.decodeEdge(whole,out,edit.crop));
            BitmapFactory.Options options=new BitmapFactory.Options();
            options.inSampleSize=sample;options.inScaled=false;options.inPreferredConfig=Bitmap.Config.ARGB_8888;
            options.inPreferredColorSpace=ColorSpace.get(ColorSpace.Named.SRGB);
            Os.lseek(file.getFileDescriptor(),0,OsConstants.SEEK_SET);
            Bitmap decoded=BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(),null,options);
            if(decoded==null)throw new IOException("Android couldn't decode this picture.");
            try {
                if(decoded.getWidth()>ImageEditPlan.MAX_EDGE||decoded.getHeight()>ImageEditPlan.MAX_EDGE
                        ||decoded.getAllocationByteCount()>ImageEditPlan.MAX_PIXELS*4L)
                    throw new IOException("This picture exceeds the editing memory limit.");
                source.verify(file);PreviewText.cancelled();
                Matrix matrix=ZoomPreviewView.orientationMatrix(info.orientation);
                matrix.postRotate(90f*edit.turn);
                if(edit.flipX||edit.flipY)matrix.postScale(edit.flipX?-1:1,edit.flipY?-1:1);
                RectF bounds=new RectF(0,0,decoded.getWidth(),decoded.getHeight());
                matrix.mapRect(bounds);
                matrix.postTranslate(-bounds.left,-bounds.top);
                // Reconstruct the aspect of the full image even when decoder sampling rounds an edge.
                matrix.postScale(whole[0]/bounds.width(),whole[1]/bounds.height());
                if(edit.straighten!=0){
                    float cx=whole[0]/2f,cy=whole[1]/2f;
                    float scale=(float)ImageEditPlan.straightenScale(whole[0],whole[1],edit.straighten);
                    matrix.postScale(scale,scale,cx,cy);
                    matrix.postRotate(edit.straighten,cx,cy);
                }
                float sx=whole[0]/(float)ImageEditPlan.UNIT,sy=whole[1]/(float)ImageEditPlan.UNIT;
                matrix.postTranslate(-edit.crop.left*sx,-edit.crop.top*sy);
                matrix.postScale(out[0]/(edit.crop.width()*sx),out[1]/(edit.crop.height()*sy));
                Bitmap result=Bitmap.createBitmap(out[0],out[1],Bitmap.Config.ARGB_8888);
                boolean drawn=false;
                try {
                    Canvas canvas=new Canvas(result);
                    if(format==Format.JPEG)canvas.drawColor(Color.WHITE);
                    Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
                    if(edit.brightness!=0||edit.contrast!=0||edit.saturation!=0||edit.warmth!=0)
                        paint.setColorFilter(new ColorMatrixColorFilter(ImageEditPlan.tone(edit)));
                    canvas.drawBitmap(decoded,matrix,paint);
                    drawn=true;return result;
                }finally{if(!drawn)result.recycle();}
            }finally{decoded.recycle();}
        }
    }

    static String save(Context app,Source source,int edge,int turn,Format format) throws Exception {
        return save(app,source,legacyEdit(app,source,edge,turn),format);
    }

    static String save(Context app,Source source,ImageEditPlan.Edit edit,Format format) throws Exception {
        File stage=File.createTempFile("picture-copy-", "."+format.extension,app.getCacheDir());
        try{
            Bitmap rendered=render(app,source,edit,format,false);
            int width=rendered.getWidth(),height=rendered.getHeight();
            try(FileOutputStream encoded=new FileOutputStream(stage)){
                if(!rendered.compress(format.encoder(),edit.quality,encoded))
                    throw new IOException("Android couldn't encode this picture.");
            }finally{rendered.recycle();}
            BitmapFactory.Options written=new BitmapFactory.Options();written.inJustDecodeBounds=true;
            BitmapFactory.decodeFile(stage.getPath(),written);
            if(written.outWidth!=width||written.outHeight!=height||!format.mime.equals(written.outMimeType))
                throw new IOException("The prepared image did not verify. No copy was published.");
            PreviewText.cancelled();
            try(ParcelFileDescriptor input=source.open(app)){source.verify(input);}
            String stem=source.name.substring(0,source.name.lastIndexOf('.'));
            stem=stem.replaceAll("[\\p{Cntrl}/\\\\:*?\"<>|]","_").trim();
            if(stem.isEmpty()||stem.startsWith(".")||stem.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>150)stem="Picture";
            String title=stem+" - edited";
            if(Build.VERSION.SDK_INT>=29)return publishDownloads(app,stage,title,format);
            return publishLegacy(app,stage,title,format);
        }finally{stage.delete();}
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private static String publishDownloads(Context app,File stage,String title,Format format) throws Exception {
        ContentResolver resolver=app.getContentResolver();
        String suggested=title+"."+format.extension;
        ContentValues values=new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME,suggested);
        values.put(MediaStore.MediaColumns.MIME_TYPE,format.mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/");
        values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri item=resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
        if(item==null)throw new IOException("Android couldn't create the Downloads copy.");
        boolean published=false;
        try {
            ParcelFileDescriptor descriptor=resolver.openFileDescriptor(item,"w");
            if(descriptor==null)throw new IOException("Android couldn't open the Downloads copy.");
            try(ParcelFileDescriptor.AutoCloseOutputStream output=new ParcelFileDescriptor.AutoCloseOutputStream(descriptor)){
                copy(stage,output);
                output.getFD().sync();
            }
            PreviewText.cancelled();
            values.clear();values.put(MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(item,values,null,null)!=1)throw new IOException("Android couldn't publish the Downloads copy.");
            published=true;
            try(android.database.Cursor cursor=resolver.query(item,new String[]{MediaStore.MediaColumns.DISPLAY_NAME},null,null,null)){
                if(cursor!=null&&cursor.moveToFirst()&&cursor.getString(0)!=null)return cursor.getString(0);
            }catch(RuntimeException ignored){}
            return "";
        }finally{if(!published)try{resolver.delete(item,null,null);}catch(RuntimeException ignored){}}
    }

    private static String publishLegacy(Context app,File stage,String title,Format format) throws Exception {
        File directory=Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).getCanonicalFile();
        if(!directory.isDirectory()&&!directory.mkdirs()&&!directory.isDirectory())
            throw new IOException("Downloads is unavailable. Check storage access.");
        for(int i=1;i<=100;i++){
            String name=title+(i==1?"":" ("+i+")")+"."+format.extension;
            File target=new File(directory,name);
            FileDescriptor opened;
            try{
                opened=Os.open(target.getPath(),OsConstants.O_WRONLY|OsConstants.O_CREAT|OsConstants.O_EXCL
                        |OsConstants.O_NOFOLLOW,0600);
            }catch(ErrnoException failure){
                if(failure.errno==OsConstants.EEXIST)continue;
                throw new IOException("Couldn't create a copy in Downloads. Check storage access and free space.",failure);
            }
            try {
                try(ParcelFileDescriptor.AutoCloseOutputStream output=new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(opened))){
                    copy(stage,output);
                    output.getFD().sync();
                }
            }catch(Exception failure){
                try{
                    StructStat wrote=Os.fstat(opened),atPath=Os.lstat(target.getPath());
                    if(wrote.st_dev==atPath.st_dev&&wrote.st_ino==atPath.st_ino)target.delete();
                }catch(ErrnoException ignored){}
                throw failure;
            }finally{Os.close(opened);}
            android.media.MediaScannerConnection.scanFile(app,new String[]{target.getPath()},new String[]{format.mime},null);
            return name;
        }
        throw new IOException("Too many copies with this name in Downloads.");
    }

    private static void copy(File stage,OutputStream target) throws IOException {
        try(BufferedInputStream input=new BufferedInputStream(new FileInputStream(stage))){
            byte[] buffer=new byte[64*1024];
            for(int count;(count=input.read(buffer))!=-1;){PreviewText.cancelled();target.write(buffer,0,count);}
        }
    }
}
