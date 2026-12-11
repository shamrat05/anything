package dev.fastsearch.android;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Locale;

/** An explicit local copy only. The reviewed pixels and encoded PNG never enter a private file/history. */
final class ScanLiftPng {
    private static final int MAX_BYTES=2*1024*1024;
    private ScanLiftPng(){}

    static byte[] encode(Bitmap image)throws IOException{
        int w=image.getWidth(),h=image.getHeight();
        if((long)w*h>ScanLiftPixels.MAX_PIXELS)throw new IOException("The crop is too large.");
        ScanDocuments.checkInterrupted();
        ByteArrayOutputStream packed=new ByteArrayOutputStream();
        if(!image.compress(Bitmap.CompressFormat.PNG,100,packed)||packed.size()<8||packed.size()>MAX_BYTES)
            throw new IOException("The crop could not be encoded as PNG.");
        byte[] png=packed.toByteArray();
        Bitmap decoded=BitmapFactory.decodeByteArray(png,0,png.length);
        if(decoded==null)throw new IOException("The PNG draft is unreadable.");
        try{
            if(decoded.getWidth()!=w||decoded.getHeight()!=h)throw new IOException("The PNG crop size changed.");
            int[] row=new int[w],reference=new int[w];
            boolean hasAlpha=false,hasMark=false;
            for(int y=0;y<h;y++){
                ScanDocuments.checkInterrupted();
                image.getPixels(reference,0,w,0,y,w,1);decoded.getPixels(row,0,w,0,y,w,1);
                for(int x=0;x<w;x++){
                    int alpha=row[x]>>>24;
                    hasAlpha|=alpha<255;hasMark|=alpha>0;
                    // RGB at alpha 0 is visually immaterial; compare visible pixels, including edge alpha.
                    if((alpha>0&&row[x]!=reference[x])||alpha!=(reference[x]>>>24))
                        throw new IOException("The PNG did not match the reviewed crop.");
                }
            }
            if(!hasAlpha||!hasMark)throw new IOException("Review a visible mark with a transparent background first.");
            return png;
        }finally{decoded.recycle();}
    }

    static String publish(Context app,Uri uri,byte[] png)throws Exception{
        ContentResolver resolver=SmaliDocumentExport.requireLocalDestination(app,uri);
        String name;
        try(Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row==null||!row.moveToFirst()||row.isNull(0))throw new IOException("The new filename is unavailable.");
            name=row.getString(0);
            if(!name.toLowerCase(Locale.ROOT).endsWith(".png"))throw new IOException("Choose a new file ending in .png.");
        }
        try(ParcelFileDescriptor descriptor=resolver.openFileDescriptor(uri,"rw")){
            if(descriptor==null)throw new IOException("Files could not open the new PNG copy.");
            writeNew(descriptor,png);
        }
        return name;
    }

    static void writeNew(ParcelFileDescriptor descriptor,byte[] png)throws Exception{
        if(png.length<8||png.length>MAX_BYTES)throw new IOException("The PNG exceeds the local export limit.");
        java.io.FileDescriptor fd=descriptor.getFileDescriptor();
        StructStat before=Os.fstat(fd);
        if(!OsConstants.S_ISREG(before.st_mode)||before.st_size!=0)
            throw new IOException("Choose a new empty file. No existing file was overwritten.");
        byte[] read=new byte[Math.min(png.length,65536)];
        try{
            for(int at=0;at<png.length;){
                ScanDocuments.checkInterrupted();
                int n=Os.pwrite(fd,png,at,Math.min(65536,png.length-at),at);
                if(n<=0)throw new IOException("Could not write the new PNG.");
                at+=n;
            }
            Os.fsync(fd);
            if(Os.fstat(fd).st_size!=png.length)throw new IOException("The PNG copy size did not match.");
            for(int at=0;at<png.length;){
                ScanDocuments.checkInterrupted();
                int n=Os.pread(fd,read,0,Math.min(read.length,png.length-at),at);
                if(n<=0)throw new IOException("Could not read the saved PNG.");
                for(int i=0;i<n;i++)if(read[i]!=png[at+i])throw new IOException("The PNG copy did not match.");
                at+=n;
            }
            ScanDocuments.checkInterrupted();
        }catch(Exception failed){
            // Only this exact descriptor, and only after checking that the newly selected file was empty.
            // Do not delete provider entries or retry on a different destination.
            try{Os.ftruncate(fd,0);Os.fsync(fd);}
            catch(Exception rollback){
                failed.addSuppressed(rollback);
                throw new IOException("Save failed. The chosen file may contain an incomplete copy; check it in Files.",failed);
            }
            throw new IOException("The PNG could not be saved. The chosen copy was left empty.",failed);
        }
    }
}
