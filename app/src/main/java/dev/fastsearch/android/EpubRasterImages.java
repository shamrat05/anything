package dev.fastsearch.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Android worker decoder for already verified in-publication raster assets. */
final class EpubRasterImages {
    private static final long MAX_TOTAL_PIXELS=2_800_000;
    static final class Picture {
        final EpubTextBook.Image source;
        final Bitmap bitmap;
        Picture(EpubTextBook.Image source,Bitmap bitmap){this.source=source;this.bitmap=bitmap;}
    }
    private EpubRasterImages(){}
    static void recycle(List<Picture> pictures){
        for(Picture picture:pictures)if(!picture.bitmap.isRecycled())picture.bitmap.recycle();
    }
    static List<Picture> decode(EpubTextBook.Page page)throws IOException{
        List<Picture> pictures=new ArrayList<>();
        IdentityHashMap<byte[],Bitmap> unique=new IdentityHashMap<>();
        long pixels=0;
        try{
            for(EpubTextBook.Image source:page.images){
                PreviewText.cancelled();
                byte[] encoded=source.encoded();
                Bitmap bitmap=unique.get(encoded);
                if(!unique.containsKey(encoded)){
                    BitmapFactory.Options metadata=new BitmapFactory.Options();
                    metadata.inJustDecodeBounds=true;
                    BitmapFactory.decodeByteArray(encoded,0,encoded.length,metadata);
                    PreviewText.cancelled();
                    int sample=EpubRasterAsset.sample(metadata.outWidth,metadata.outHeight);
                    if(sample==0||(!"image/png".equals(metadata.outMimeType)&&!"image/jpeg".equals(metadata.outMimeType)))continue;
                    long estimate=(long)((metadata.outWidth+sample-1)/sample)*((metadata.outHeight+sample-1)/sample);
                    if(estimate>MAX_TOTAL_PIXELS-pixels)continue;
                    BitmapFactory.Options opts=new BitmapFactory.Options();
                    opts.inSampleSize=sample;opts.inScaled=false;opts.inPreferredConfig=Bitmap.Config.ARGB_8888;
                    bitmap=BitmapFactory.decodeByteArray(encoded,0,encoded.length,opts);
                    if(bitmap!=null){
                        long size=(long)bitmap.getWidth()*bitmap.getHeight();
                        if(size>MAX_TOTAL_PIXELS-pixels||bitmap.getWidth()>1280||bitmap.getHeight()>1280){
                            bitmap.recycle();bitmap=null;
                        }else pixels+=size;
                    }
                    unique.put(encoded,bitmap);
                }
                if(bitmap!=null)pictures.add(new Picture(source,bitmap));
            }
            PreviewText.cancelled();
            return pictures;
        }catch(IOException|RuntimeException|OutOfMemoryError failure){
            for(Bitmap bitmap:unique.values())if(bitmap!=null&&!bitmap.isRecycled())bitmap.recycle();
            throw failure;
        }
    }
}
