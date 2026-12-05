package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;

/** App-private test fixtures for the scanner-only still-photo import path. */
public final class ScannerPhotoFormatsProbe extends Instrumentation {
    // Original synthetic pixel patches: 32 x 48, four colors, EXIF orientation 6.
    private static final String STILL="UklGRnoAAABXRUJQVlA4WAoAAAAIAAAAHwAALwAAVlA4TDkAAAAvH8ALAB8gECAWfFj3Z0VIQKxx0WTVBYEAMWFBrT898x9MWWUFwmyjSU5ykmdw74j+B4Dq76pt+w0ARVhJRhoAAABJSSoACAAAAAEAEgEDAAEAAAAGAAAAAAAAAA==";
    // Valid two-frame lossless WebP.
    private static final String ANIMATED="UklGRtgAAABXRUJQVlA4WAoAAAACAAAAHwAALwAAQU5JTQYAAAAAAAAAAABBTk1GUgAAAAAAAAAAAB8AAC8AAGQAAAJWUDhMOQAAAC8fwAsAHyAQIBZ8WPdnRUhArHHRZNUFgQAxYUGtPz3zH0xZZQXCbKNJTnKSZ3DviP4HgOrvqm37DQBBTk1GUgAAAAAAAAAAAB8AAC8AAGQAAAJWUDhMOQAAAC8fwAsAHyAQIBZ8WPdnRUhArHHRZNUFgQAxYUGtPz3zH0xZZQXCbKNJTnKSZ3DviP4HgOrvqm37DQA=";
    // Valid 16001 x 8 still image, compressed to a 48-byte bounded test fixture.
    private static final String TOO_WIDE="UklGRigAAABXRUJQVlA4TBsAAAAvgP4BAAfQ//73v/8BAEX6/58i+p/63//+TxQA";
    // HEIF type box with no image, used to verify that a recognizable suffix/header does not suffice.
    private static final byte[] BROKEN_HEIF={0,0,0,24,'f','t','y','p','h','e','i','c',0,0,0,0,'h','e','i','c','m','i','f','1'};
    private int assertions;
    private File workspace;

    @Override public void onCreate(Bundle options){super.onCreate(options);start();}
    @Override public void onStart(){
        Bundle result=new Bundle();
        boolean ok=false;
        try{
            require(getTargetContext().getPackageName().endsWith(".fresh"),"isolated scanner package");
            workspace=Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),"scanner-formats-").toFile();
            byte[] still=decode(STILL);
            require(ToolInputPicker.Profile.JPEG_PNG.matches("image.png")
                    &&!ToolInputPicker.Profile.JPEG_PNG.matches("image.webp"),"legacy picker remains strict");
            require(ScanDocuments.supportsPageImage("sample.WEBP",still.length)==ScanPdf.supportsStillWebP()
                    &&ScanDocuments.supportsPageImage("sample.heic",54)==ScanPdf.supportsHeif(),
                    "photo picker advertises only format capabilities");
            require(!ScanDocuments.supportsPageImage("sample.WEBP",21L<<20)
                    &&!ScanDocuments.supportsPageImage("sample.gif",34),"type and byte limits precede local access");
            failIfImported(decode(ANIMATED),"animated WebP");
            failIfImported(Arrays.copyOf(still,27),"truncated WebP");
            failIfImported(decode(TOO_WIDE),"oversized dimensions");
            failIfImported(BROKEN_HEIF,"unreadable HEIF on every OS version");
            try{
                ScanPdf.Page legacy=ScanDocuments.snapshot(new ByteArrayInputStream(still),workspace);
                legacy.thumbnail.recycle();
                throw new AssertionError("Shared legacy import accepted a scanner-only type");
            }catch(IOException expected){assertions++;}
            if(!ScanPdf.supportsStillWebP())failIfImported(still,"WebP cleanly unavailable on the older OS");
            else checkStill(still);
            result.putString("stream","PASS "+assertions+" scanner photo format assertions. HEIF still output is not verified by this probe.\n");
            ok=true;
        }catch(Throwable failure){
            result.putString("stream",android.util.Log.getStackTraceString(failure));
        }finally{cleanup();}
        result.putBoolean("passed",ok);
        result.putInt("assertions",assertions);
        finish(ok?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }

    private void checkStill(byte[] source)throws Exception{
        ScanPdf.Page page=ScanDocuments.snapshotPage(new ByteArrayInputStream(source),workspace,ScanDocuments.MAX_DRAFT_SOURCE);
        Bitmap ocr=null;ScanPdf.Page copy=null;
        try{
            require(Arrays.equals(source,Files.readAllBytes(page.source.toPath())),"snapshot has the same source bytes");
            require(page.source.getName().endsWith(".img"),"decoding does not depend on a filename extension");
            checkOrientation(page.thumbnail,"thumbnail");
            ocr=ScanPdf.ocrImage(page);
            checkOrientation(ocr,"OCR");
            ocr.recycle();ocr=null;
            page.quarterTurns=1;
            ocr=ScanPdf.ocrImage(page);
            require(ocr.getWidth()==32&&ocr.getHeight()==48,"manual rotation is applied after encoded orientation");
            File library=new File(workspace,"library"),restoring=new File(workspace,"restoring");
            require(restoring.mkdir(),"create isolated restore area");
            ScanDraftPacket.Summary saved=ScanDraftPacket.save(library,"Synthetic photo",
                    Collections.singletonList(new ScanDraftPacket.Entry(page.source,1,ScanPageTuning.ORIGINAL,null,null)),()->{});
            ScanDraftPacket.Restored restored=ScanDraftPacket.restore(library,saved.id,restoring,()->{});
            ScanDraftPacket.Entry entry=restored.entries.get(0);
            require(entry.turns==1&&Arrays.equals(source,Files.readAllBytes(entry.photo.toPath())),
                    "an old-style packet stores opaque source bytes and manual rotation directly");
            copy=ScanPdf.openPage(entry.photo);
            checkOrientation(copy.thumbnail,"restored thumbnail");
            File pdf=ScanPdf.stage(Collections.singletonList(copy),workspace);
            try(android.os.ParcelFileDescriptor fd=android.os.ParcelFileDescriptor.open(pdf,android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                android.graphics.pdf.PdfRenderer renderer=new android.graphics.pdf.PdfRenderer(fd)){
                require(renderer.getPageCount()==1,"PDF uses the same still photo path");
            }
        }finally{
            if(ocr!=null)ocr.recycle();
            if(copy!=null)copy.thumbnail.recycle();
            page.thumbnail.recycle();
        }
    }

    private void checkOrientation(Bitmap bitmap,String description){
        require(bitmap.getWidth()==48&&bitmap.getHeight()==32,description+" applies EXIF orientation exactly once");
        int topRight=bitmap.getPixel(37,7),bottomRight=bitmap.getPixel(37,24);
        require(Color.red(topRight)>180&&Color.blue(topRight)<80&&Color.blue(bottomRight)>180,
                description+" places the colored test corners correctly");
    }

    private void failIfImported(byte[] data,String expected)throws Exception{
        File[] before=workspace.listFiles();
        try{
            ScanPdf.Page page=ScanDocuments.snapshotPage(new ByteArrayInputStream(data),workspace,ScanDocuments.MAX_DRAFT_SOURCE);
            page.thumbnail.recycle();
            throw new AssertionError("Unexpectedly accepted "+expected);
        }catch(IOException rejected){
            File[] after=workspace.listFiles();
            require(before!=null&&after!=null&&before.length==after.length,expected+" refuses and removes its unaccepted snapshot");
        }
    }

    private static byte[] decode(String value){return Base64.decode(value,Base64.DEFAULT);}
    private void require(boolean accepted,String detail){if(!accepted)throw new AssertionError(detail);assertions++;}
    private void cleanup(){
        if(workspace==null)return;
        try(java.util.stream.Stream<Path> paths=Files.walk(workspace.toPath())){
            for(Path path:(Iterable<Path>)paths.sorted(Comparator.reverseOrder())::iterator)Files.deleteIfExists(path);
        }catch(IOException ignored){/* All files were created under the isolated test cache. */}
    }
}