package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

public final class DocumentScanProbe extends Instrumentation {
    private int checks;
    private boolean headless,sharedImport;
    private Activity scanner;
    @Override public void onCreate(Bundle args){
        super.onCreate(args);
        headless=args!=null&&"true".equals(args.getString("headless"));
        sharedImport=args!=null&&"synthetic-smart-import".equals(args.getString("guard"));
        start();
    }
    @Override public void onStart(){
        Context app=getTargetContext();Bundle result=new Bundle();boolean passed=false;
        File directory=null;Uri camera=null;
        try{
            directory=Files.createTempDirectory(app.getCacheDir().toPath(),"scanner-probe-").toFile();
            File first=fixture(directory,"red.png",Bitmap.CompressFormat.PNG,Color.RED);
            File second=fixture(directory,"blue.jpg",Bitmap.CompressFormat.JPEG,Color.BLUE);
            byte[] originalPng=Files.readAllBytes(first.toPath()),originalJpg=Files.readAllBytes(second.toPath());
            ScanPdf.Page red,blue;
            try(FileInputStream input=new FileInputStream(first)){red=ScanDocuments.snapshot(input,directory);}
            try(FileInputStream input=new FileInputStream(second)){blue=ScanDocuments.snapshot(input,directory);}
            require(red.thumbnail.getWidth()==120&&red.thumbnail.getHeight()==160,"PNG snapshot has a bounded thumbnail");
            require(blue.thumbnail.getWidth()==120&&blue.thumbnail.getHeight()==160,"JPEG snapshot has a bounded thumbnail");
            blue.adjust(new ScanPageTuning.Recipe(ScanPageTuning.Mode.GRAY,0,165,0,0,0,0));red.quarterTurns=1;
            Bitmap logo=Bitmap.createBitmap(40,20,Bitmap.Config.ARGB_8888);logo.eraseColor(Color.GREEN);
            int[] photo=new int[40*20];Arrays.fill(photo,Color.WHITE);
            for(int y=6;y<14;y++)for(int x=9;x<31;x++)photo[y*40+x]=Color.GREEN;
            int[] beforeLift=photo.clone();
            ScanLiftPixels.Crop crop=ScanLiftPixels.crop(40,20,5,5,5,5);
            int[] lift=ScanLiftPixels.extract(photo,40,20,crop,true,20);
            require(lift[0]==0&&lift[(crop.height()/2)*crop.width()+crop.width()/2]==Color.GREEN,
                    "synthetic lifted mark has transparent background and retains its color");
            require(Arrays.equals(photo,beforeLift),"lifting leaves source image pixels untouched");
            logo.recycle();
            Bitmap lifted=Bitmap.createBitmap(lift,crop.width(),crop.height(),Bitmap.Config.ARGB_8888);
            byte[] encoded=ScanLiftPng.encode(lifted);
            File png=new File(directory,"Reused mark.png");
            require(png.createNewFile(),"new mark copy slot");
            try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(png,ParcelFileDescriptor.MODE_READ_WRITE)){
                ScanLiftPng.writeNew(fd,encoded);
                try{ScanLiftPng.writeNew(fd,encoded);throw new AssertionError("overwrote existing PNG");}
                catch(IOException rejected){checks++;}
            }
            require(Arrays.equals(encoded,Files.readAllBytes(png.toPath())),"PNG copy readback matches the encoded crop");
            Bitmap reusable=android.graphics.BitmapFactory.decodeFile(png.getPath());
            require(reusable!=null&&Color.alpha(reusable.getPixel(0,0))==0
                    &&reusable.getPixel(crop.width()/2,crop.height()/2)==Color.GREEN,
                    "reimport-ready PNG keeps transparent paper and mark");
            reusable.recycle();
            File interrupted=new File(directory,"Canceled.png");
            require(interrupted.createNewFile(),"interrupted local copy slot");
            try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(interrupted,ParcelFileDescriptor.MODE_READ_WRITE)){
                Thread.currentThread().interrupt();
                try{ScanLiftPng.writeNew(fd,encoded);throw new AssertionError("interrupted copy accepted");}
                catch(IOException expected){checks++;}
                finally{Thread.interrupted();}
            }
            require(interrupted.length()==0,"interrupted write leaves the chosen slot empty");
            ScanMark mark=new ScanMark(lifted,1,1,0,1);
            red.setMark(mark);red.setMark(null);
            require(red.mark==null&&red.hasMarkUndo,"remove mark is reversible");
            red.undoMark();
            require(red.mark==mark&&!red.hasMarkUndo,"undo restores the previous page mark");
            Bitmap watermark=ScanMark.text("Preview copy");
            boolean ink=false;
            for(int y=0;y<watermark.getHeight()&&!ink;y++)for(int x=0;x<watermark.getWidth()&&!ink;x++)
                ink=Color.alpha(watermark.getPixel(x,y))>128;
            require(ink,"text mark has visible ink and no certificate semantics");
            watermark.recycle();
            File pdf=ScanPdf.stage(Arrays.asList(blue,red),directory);
            require(pdf.isFile()&&pdf.length()>100,"PDF draft produced and validated");
            try(PdfRenderer renderer=new PdfRenderer(ParcelFileDescriptor.open(pdf,ParcelFileDescriptor.MODE_READ_ONLY))){
                require(renderer.getPageCount()==2,"two ordered pages");
                int gray=center(renderer,0),redColor=center(renderer,1);
                require(Math.abs(Color.red(gray)-Color.green(gray))<=2&&Math.abs(Color.green(gray)-Color.blue(gray))<=2,
                        "first page grayscale really renders");
                require(Color.red(redColor)>200&&Color.blue(redColor)<30,"second page preserved color and order");
                ScanMarkPlacement position=mark.placement();
                int selected=paperPixel(renderer,1,position.left+position.width/2,position.top+position.height/2);
                int unselected=paperPixel(renderer,0,position.left+position.width/2,position.top+position.height/2);
                require(Color.green(selected)>200&&Color.red(selected)<30&&Color.blue(selected)<30,
                        "mark renders at the requested physical PDF position");
                require(!(Color.green(unselected)>200&&Color.red(unselected)<30&&Color.blue(unselected)<30),
                        "unselected page stays unmarked");
            }
            if(app.getPackageName().endsWith(".fresh"))verifySavedDraft(app,directory,blue,red,pdf);
            if(app.getPackageName().endsWith(".fresh"))
                verifyPageReplacement(app,directory,blue,red);
            checkLongStage(directory,blue,red);
            File photoWithBorder=cleanupFixture(directory);
            byte[] untouched=Files.readAllBytes(photoWithBorder.toPath());
            ScanPdf.Page cleanup=ScanPdf.openPage(photoWithBorder);
            int[] edges=new int[160*120];cleanup.thumbnail.getPixels(edges,0,160,0,0,160,120);
            require(ScanPageTuning.suggest(edges,160,120)!=null,"suggest crop for bright paper with dark border");
            ScanPageTuning.Recipe recipe=new ScanPageTuning.Recipe(ScanPageTuning.Mode.BW,0,188,125,100,125,100);
            cleanup.adjust(recipe);cleanup.quarterTurns=1;
            require(cleanup.displayThumbnail().getWidth()==120&&cleanup.displayThumbnail().getHeight()==96,
                    "preview removes all four sides without stretching");
            Bitmap ocrInput=ScanPdf.ocrImage(cleanup);
            try{
                require(ocrInput.getWidth()==96&&ocrInput.getHeight()==120,"OCR uses the same crop and rotates afterward");
                for(int x=0;x<ocrInput.getWidth();x++)for(int y=0;y<ocrInput.getHeight();y++){
                    int pixel=ocrInput.getPixel(x,y);
                    if(pixel!=Color.BLACK&&pixel!=Color.WHITE)throw new AssertionError("OCR image is not true black/white");
                }
                checks++;
                require(ocrInput.getPixel(4,4)==Color.WHITE&&ocrInput.getPixel(90,10)==Color.BLACK,
                        "OCR retains oriented high contrast content, not the colored border");
            }finally{ocrInput.recycle();}
            File adjusted=ScanPdf.stage(Collections.singletonList(cleanup),directory);
            try(PdfRenderer renderer=new PdfRenderer(ParcelFileDescriptor.open(adjusted,ParcelFileDescriptor.MODE_READ_ONLY))){
                int rightTop=paperPixel(renderer,0,535,86),leftTop=paperPixel(renderer,0,82,86);
                require(Color.red(rightTop)<30&&Color.green(rightTop)<30&&Color.blue(rightTop)<30,
                        "PDF black corner matches rotated OCR content");
                require(Color.red(leftTop)>220&&Color.green(leftTop)>220&&Color.blue(leftTop)>220,
                        "PDF light corner has no colored border");
            }
            require(Arrays.equals(untouched,Files.readAllBytes(photoWithBorder.toPath())),"all adjustment operations leave original photo untouched");
            cleanup.adjust(ScanPageTuning.ORIGINAL);
            require(cleanup.displayThumbnail()==cleanup.thumbnail&&cleanup.quarterTurns==1,
                    "Reset restores original full preview, retaining page rotation");

            File destination=new File(directory,"Verified copy.pdf");require(destination.createNewFile(),"new destination slot");
            try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(destination,ParcelFileDescriptor.MODE_READ_WRITE)){
                ScanDocuments.publishCopy(pdf,fd);
                try{ScanDocuments.publishCopy(pdf,fd);throw new AssertionError("overwrote nonempty PDF");}
                catch(IOException rejected){checks++;}
            }
            require(Arrays.equals(Files.readAllBytes(pdf.toPath()),Files.readAllBytes(destination.toPath())),"copy matches exact staged PDF");
            verifyOpenCopyDigest(pdf,destination);
            require(ScanDocuments.sourceRoom(ScanDocuments.MAX_DRAFT_SOURCE,300L<<20)==0
                    &&ScanDocuments.sourceRoom(0,ScanDocuments.RESERVED_CACHE-1)==0,"maximum draft bytes and cache reserve");
            try(FileInputStream input=new FileInputStream(first)){
                try{ScanDocuments.snapshot(input,directory,1);throw new AssertionError("exceeded bounded import room");}
                catch(ScanDocuments.DraftFull constrained){checks++;}
            }

            require(Arrays.equals(originalPng,Files.readAllBytes(first.toPath()))
                    &&Arrays.equals(originalJpg,Files.readAllBytes(second.toPath())),"original images untouched");
            try{ScanPdf.stage(Collections.emptyList(),directory);throw new AssertionError("empty PDF accepted");}
            catch(IOException rejected){checks++;}
            camera=ScanCaptureProvider.create(app);
            try(ParcelFileDescriptor fd=app.getContentResolver().openFileDescriptor(camera,"w");
                    ParcelFileDescriptor.AutoCloseOutputStream sink=new ParcelFileDescriptor.AutoCloseOutputStream(fd)){
                sink.write(originalJpg);
            }
            require(Arrays.equals(originalJpg,Files.readAllBytes(ScanCaptureProvider.slot(app,camera).toPath())),
                    "capture grant points to only the owned temporary slot");
            try{ScanCaptureProvider.slot(app,camera.buildUpon().appendPath("foreign").build());throw new AssertionError("foreign path accepted");}
            catch(IOException rejected){checks++;}
            if(!headless){
                scanner=startActivitySync(new Intent(app,DocumentScanActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                require(scanner instanceof DocumentScanActivity,"scanner opens as native workspace");
                AtomicReference<Boolean> controls=new AtomicReference<>(false);
                runOnMainSync(()->{
                    View root=scanner.getWindow().getDecorView(),save=named(root,"Save PDF copy");
                    controls.set(named(root,"Take photo")!=null&&named(root,"Import images")!=null
                            &&(save==null||save.getVisibility()==View.GONE)&&named(root,"Saved drafts")!=null);
                });
                require(controls.get(),"camera and import controls visible; cannot save zero pages");
                verifyAutomaticCropAndExportSelection(scanner,directory,blue);
                checkAdjustmentControls(cleanup,recipe);
                checkTextReview(cleanup,directory);

            }
            if(sharedImport)verifyNormalBatchImport(app);
            result.putString("stream","PASS "+checks+" document scanner checks."+System.lineSeparator());passed=true;
        }catch(Throwable failure){
            java.io.StringWriter details=new java.io.StringWriter();failure.printStackTrace(new java.io.PrintWriter(details));
            result.putString("stream","FAIL after "+checks+" checks.\n"+details);
        }finally{
            if(scanner!=null)runOnMainSync(scanner::finish);
            if(camera!=null)try{ScanCaptureProvider.slot(app,camera).delete();}catch(IOException invalid){}
            File[] files=directory==null?null:directory.listFiles();if(files!=null)for(File f:files)f.delete();
            if(directory!=null)directory.delete();
        }
        result.putBoolean("passed",passed);finish(passed?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }
    private void checkTextReview(ScanPdf.Page page,File directory)throws Exception{
        byte[] before=Files.readAllBytes(page.source.toPath());
        Bitmap input=ScanPdf.ocrImage(page);
        Bitmap source=ScanPdf.ocrReviewPreview(input);
        require(source!=input&&source.getWidth()==input.getWidth()&&source.getHeight()==input.getHeight()
                &&source.getPixel(0,0)==input.getPixel(0,0),"Review uses an independent copy of the actual page input");
        input.recycle();
        Bitmap oversized=Bitmap.createBitmap(1600,800,Bitmap.Config.ARGB_8888);
        Bitmap bounded=ScanPdf.ocrReviewPreview(oversized);
        require(bounded.getWidth()==1200&&bounded.getHeight()==600,"Review image memory and aspect ratio are bounded");
        oversized.recycle();bounded.recycle();
        AtomicReference<String> kept=new AtomicReference<>();
        runOnMainSync(()->{
            DocumentScanActivity.OcrReview review=((DocumentScanActivity)scanner).new OcrReview(page,1,"Original result",source);
            review.panel.show();
            try{
                String correction="Corrected: ক্ষুদ্র";
                review.editor.setText(correction);review.editor.setSelection(3,7);
                review.toggle.performClick();
                require(review.sourceView.isShown()&&!review.editor.isShown(),"Show page displays only the captured source raster");
                review.toggle.performClick();
                require(review.editor.isShown()&&!review.sourceView.isShown()&&correction.contentEquals(review.editor.getText())
                        &&review.editor.getSelectionStart()==3&&review.editor.getSelectionEnd()==7,
                        "Returning to text preserves edited Bengali and the selection");
                kept.set(review.editor.getText().toString());
                review.restoreRecognized();
                require("Original result".contentEquals(review.editor.getText())&&review.editor.getSelectionStart()==0,
                        "Reset restores recognized text and starts review from the beginning");
            }finally{review.panel.dismiss();}
        });
        File copy=new File(directory,"Edited transcript.txt");
        require(copy.createNewFile(),"new empty slot for edited text");
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(copy,ParcelFileDescriptor.MODE_READ_WRITE)){
            ScanDocuments.publishTextCopy(fd,kept.get().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        require("Corrected: ক্ষুদ্র".equals(new String(Files.readAllBytes(copy.toPath()),java.nio.charset.StandardCharsets.UTF_8)),
                "the verified TXT contains the edited English and Bengali text");
        require(Arrays.equals(before,Files.readAllBytes(page.source.toPath())),"Review changes never alter original image bytes");
    }
    private void checkLongStage(File directory,ScanPdf.Page first,ScanPdf.Page second)throws IOException{
        int count=Math.min(32,ScanDocuments.MAX_PAGES);
        java.util.ArrayList<ScanPdf.Page> order=new java.util.ArrayList<>(count);
        for(int i=0;i<count;i++)order.add(i%2==0?first:second);
        File pdf=ScanPdf.stage(order,directory);
        try(PdfRenderer renderer=new PdfRenderer(ParcelFileDescriptor.open(pdf,ParcelFileDescriptor.MODE_READ_ONLY))){
            require(renderer.getPageCount()==count,"batch scan stage preserves every page");
            for(int i:new int[]{0,1,count-2,count-1}){
                int pixel=center(renderer,i);
                require(i%2==0?Math.abs(Color.red(pixel)-Color.blue(pixel))<=2
                        :Color.red(pixel)>200&&Color.blue(pixel)<30,"batch page color and order "+i);
            }
        }finally{pdf.delete();}
        File[] before=directory.listFiles((dir,name)->name.startsWith("scan-pdf-"));
        Thread.currentThread().interrupt();
        try{ScanPdf.stage(order,directory);throw new AssertionError("interrupted PDF stage accepted");}
        catch(java.io.InterruptedIOException expected){checks++;}
        finally{Thread.interrupted();}
        File[] after=directory.listFiles((dir,name)->name.startsWith("scan-pdf-"));
        require(before!=null&&after!=null&&before.length==after.length,"canceled stage leaves no partial PDF");
    }

    private void checkAdjustmentControls(ScanPdf.Page page,ScanPageTuning.Recipe tuned)throws Exception{
        long until=android.os.SystemClock.uptimeMillis()+10_000;
        AtomicReference<Boolean> ready=new AtomicReference<>(false);
        do{
            runOnMainSync(()->{
                View choose=named(scanner.getWindow().getDecorView(),"Import images");
                ready.set(choose!=null&&choose.isEnabled());
            });
            if(!ready.get())android.os.SystemClock.sleep(50);
        }while(!ready.get()&&android.os.SystemClock.uptimeMillis()<until);
        require(ready.get(),"scanner workspace ready for crop controls");
        java.lang.reflect.Field pages=DocumentScanActivity.class.getDeclaredField("pages");
        pages.setAccessible(true);
        java.lang.reflect.Field adjusting=DocumentScanActivity.class.getDeclaredField("adjustment");
        adjusting.setAccessible(true);
        java.lang.reflect.Method render=DocumentScanActivity.class.getDeclaredMethod("render");
        render.setAccessible(true);
        java.lang.reflect.Field dialogField=ScanAdjustDialog.class.getDeclaredField("dialog");
        dialogField.setAccessible(true);
        AtomicReference<Throwable> errors=new AtomicReference<>();
        runOnMainSync(()->{
            try{
                // Seed only the synthetic page being tested, not any user or provider data.
                page.adjust(tuned);
                @SuppressWarnings("unchecked")
                java.util.List<ScanPdf.Page> appPages=(java.util.List<ScanPdf.Page>)pages.get(scanner);
                appPages.add(page);
                render.invoke(scanner);
            }catch(Throwable failure){errors.set(failure);}
        });
        if(errors.get()!=null)throw new AssertionError("Could not seed synthetic page",errors.get());
        waitForIdleSync();runOnMainSync(()->{
            try{
                View root=scanner.getWindow().getDecorView();
                require(named(root,"Page 1 · Black & white · cropped")!=null,"page lists saved styling");
                View crop=named(root,"Crop & cleanup");
                require(crop!=null&&crop.isEnabled()&&crop.performClick(),"crop button available directly from page");
                ScanAdjustDialog adjustment=(ScanAdjustDialog)adjusting.get(scanner);
                require(adjustment!=null,"crop editor opens");
                android.app.AlertDialog dialog=(android.app.AlertDialog)dialogField.get(adjustment);
                View sheet=dialog.getWindow().getDecorView();
                require(named(sheet,"Photo crop")!=null&&named(sheet,"Output preview")!=null
                        &&named(sheet,"Suggest crop")!=null,"compare input and result, with optional suggestion");
                require(named(sheet,"Left trim: 12%")!=null&&named(sheet,"Black & white cutoff: 188")!=null,
                        "the controls display the previously applied crop and cutoff");
                View reset=named(sheet,"Reset");
                require(reset!=null&&reset.performClick(),"reset control works from the adjustment screen");
                require(named(sheet,"Full photo and Original cleanup restored.")!=null
                        &&named(sheet,"Left trim: 0%")!=null,"reset has a visible descriptive result");
                View apply=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
                require(apply!=null&&apply.performClick(),"apply the reset");
            }catch(Throwable failure){errors.set(failure);}
        });
        if(errors.get()!=null)throw new AssertionError("Adjustment controls failed",errors.get());
        waitForIdleSync();runOnMainSync(()->{
            try{
                require(page.tuning.unchanged()&&page.quarterTurns==1,"applied reset retains rotation and restores source styling");
                require(named(scanner.getWindow().getDecorView(),"Page 1 · Original")!=null,"scanner reports Original after reset");
            }catch(Throwable failure){errors.set(failure);}
        });
        if(errors.get()!=null)throw new AssertionError("Adjustment state failed",errors.get());
    }
    private void verifyPageReplacement(Context app,File work,ScanPdf.Page first,ScanPdf.Page old)throws Exception{
        ScanDraftPacket.Summary saved=ScanDrafts.keep(app,work,"Synthetic replacement test",Arrays.asList(first,old));
        ScanDrafts.Opened reopened=null;
        ScanPdf.Page candidate=null;
        File replacement=fixture(work,"retake.jpg",Bitmap.CompressFormat.JPEG,Color.MAGENTA);
        byte[] before=Files.readAllBytes(old.source.toPath()),input=Files.readAllBytes(replacement.toPath());
        try{
            try(FileInputStream source=new FileInputStream(replacement)){candidate=ScanDocuments.snapshot(source,work);}
            java.util.List<ScanPdf.Page> pages=new java.util.ArrayList<>(Arrays.asList(first,old));
            ScanPageReplacement<ScanPdf.Page> canceled=ScanPageReplacement.track(pages,old);
            canceled.cancel();
            require(!canceled.commit(pages,candidate)&&pages.get(1)==old,"cancel leaves the original page");
            ScanPdf.configureReplacement(old,candidate,true);
            require(candidate.mark==old.mark&&candidate.quarterTurns==0&&!candidate.tuning.cropped(),"optional mark transfers without old framing");
            ScanPdf.configureReplacement(old,candidate,false);
            require(candidate.mark==null&&candidate.tuning.unchanged(),"a fresh page has no saved edits");
            require(ScanPageReplacement.track(pages,old).commit(pages,candidate)&&pages.size()==2&&pages.get(0)==first
                    &&pages.get(1)==candidate,"verified replacement preserves page count and order");
            File output=ScanPdf.stage(pages,work);
            try(PdfRenderer renderer=new PdfRenderer(ParcelFileDescriptor.open(output,ParcelFileDescriptor.MODE_READ_ONLY))){
                int updated=center(renderer,1);
                require(Color.red(updated)>200&&Color.blue(updated)>200,"new image appears in the original page slot");
            }
            reopened=ScanDrafts.open(app,saved.id);
            require(Arrays.equals(before,Files.readAllBytes(reopened.pages.get(1).source.toPath())),
                    "replacement does not overwrite a saved draft snapshot");
            require(Arrays.equals(before,Files.readAllBytes(old.source.toPath()))
                    &&Arrays.equals(input,Files.readAllBytes(replacement.toPath())),"retake plan leaves source files unchanged");
        }finally{
            if(reopened!=null){
                for(ScanPdf.Page page:reopened.pages){
                    Bitmap shown=page.displayThumbnail();if(shown!=page.thumbnail)shown.recycle();
                    page.thumbnail.recycle();if(page.mark!=null)page.mark.image.recycle();
                }
                ScanDraftPacket.dropWorkspace(reopened.working);
            }
            if(candidate!=null){candidate.thumbnail.recycle();candidate.source.delete();}
            ScanDrafts.delete(app,saved.id);
        }
    }

    private void verifySavedDraft(Context app,File working,ScanPdf.Page first,ScanPdf.Page second,File before)throws Exception{
        byte[] one=Files.readAllBytes(first.source.toPath()),two=Files.readAllBytes(second.source.toPath());
        ScanDraftPacket.Summary saved=ScanDrafts.keep(app,working,"Synthetic scan draft",Arrays.asList(first,second));
        ScanDrafts.Opened reopened=null;
        try{
            require(ScanDrafts.list(app).stream().anyMatch(row->row.id.equals(saved.id)&&row.pages==2),"draft shown in private library");
            reopened=ScanDrafts.open(app,saved.id);
            require(reopened.pages.size()==2&&reopened.pages.get(0).tuning.mode==first.tuning.mode
                    &&reopened.pages.get(1).quarterTurns==second.quarterTurns,"reopened draft carries orientation and tuning");
            require(Arrays.equals(one,Files.readAllBytes(reopened.pages.get(0).source.toPath()))
                    &&Arrays.equals(two,Files.readAllBytes(reopened.pages.get(1).source.toPath())),"original page bytes survive a draft round-trip");
            File after=ScanPdf.stage(reopened.pages,reopened.working);
            try(PdfRenderer left=new PdfRenderer(ParcelFileDescriptor.open(before,ParcelFileDescriptor.MODE_READ_ONLY));
                PdfRenderer right=new PdfRenderer(ParcelFileDescriptor.open(after,ParcelFileDescriptor.MODE_READ_ONLY))){
                for(int i=0;i<2;i++)try(PdfRenderer.Page a=left.openPage(i);PdfRenderer.Page b=right.openPage(i)){
                    Bitmap x=Bitmap.createBitmap(a.getWidth(),a.getHeight(),Bitmap.Config.ARGB_8888);
                    Bitmap y=Bitmap.createBitmap(b.getWidth(),b.getHeight(),Bitmap.Config.ARGB_8888);
                    try{
                        a.render(x,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        b.render(y,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        require(x.sameAs(y),"retained page "+(i+1)+" renders exactly like the original draft, with marks");
                    }finally{x.recycle();y.recycle();}
                }
            }
            require(Arrays.equals(one,Files.readAllBytes(first.source.toPath()))
                    &&Arrays.equals(two,Files.readAllBytes(second.source.toPath())),"saving and reopening leaves working originals unchanged");
        }finally{
            if(reopened!=null){
                for(ScanPdf.Page page:reopened.pages){
                    Bitmap shown=page.displayThumbnail();if(shown!=page.thumbnail)shown.recycle();
                    page.thumbnail.recycle();if(page.mark!=null)page.mark.image.recycle();
                }
                ScanDraftPacket.dropWorkspace(reopened.working);
            }
            ScanDrafts.delete(app,saved.id);
        }
    }

    private void verifyOpenCopyDigest(File staged,File copy)throws Exception{
        byte[] good=java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(staged.toPath()));
        byte[] corrupt=good.clone();corrupt[0]^=1;
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(copy,ParcelFileDescriptor.MODE_READ_ONLY)){
            ScanDocuments.verifyPublishedCopy(fd,copy.length(),good);
            require(true,"same opened descriptor contains the byte-verified saved PDF");
            try{ScanDocuments.verifyPublishedCopy(fd,copy.length(),corrupt);throw new AssertionError("could open changed saved copy");}
            catch(IOException refused){checks++;}
        }
    }
    private static File cleanupFixture(File directory)throws IOException{
        File photo=new File(directory,"document-with-border.png");
        Bitmap pixels=Bitmap.createBitmap(160,120,Bitmap.Config.ARGB_8888);
        try(FileOutputStream output=new FileOutputStream(photo)){
            pixels.eraseColor(0xff382641);
            for(int y=12;y<108;y++)for(int x=20;x<140;x++){
                int value=(x>=23&&x<46&&y>=15&&y<28)?0xff999999:0xfff4ece6;
                pixels.setPixel(x,y,value);
            }
            if(!pixels.compress(Bitmap.CompressFormat.PNG,100,output))throw new IOException("Could not create scan fixture.");
        }finally{pixels.recycle();}
        return photo;
    }
    private static File fixture(File directory,String name,Bitmap.CompressFormat format,int color)throws IOException{
        File output=new File(directory,name);Bitmap image=Bitmap.createBitmap(120,160,Bitmap.Config.ARGB_8888);
        try(FileOutputStream stream=new FileOutputStream(output)){
            image.eraseColor(color);if(!image.compress(format,96,stream))throw new IOException("Fixture encoding failed.");
        }finally{image.recycle();}
        return output;
    }
    private static int center(PdfRenderer renderer,int position){return paperPixel(renderer,position,306,396);}
    private static int paperPixel(PdfRenderer renderer,int position,float x,float y){
        try(PdfRenderer.Page page=renderer.openPage(position)){
            Bitmap thumbnail=Bitmap.createBitmap(306,396,Bitmap.Config.ARGB_8888);
            try{
                page.render(thumbnail,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return thumbnail.getPixel(Math.min(305,(int)(x/2)),Math.min(395,(int)(y/2)));
            }finally{thumbnail.recycle();}
        }
    }
    @SuppressWarnings("unchecked")
    private void verifyAutomaticCropAndExportSelection(Activity scanner,File directory,ScanPdf.Page another)throws Exception{
        File image=new File(directory,"well-framed-crop.png");
        Bitmap fixture=Bitmap.createBitmap(220,172,Bitmap.Config.ARGB_8888);
        fixture.eraseColor(0xff213047);
        android.graphics.Canvas canvas=new android.graphics.Canvas(fixture);
        android.graphics.Paint ink=new android.graphics.Paint();
        ink.setColor(0xfff6f6e9);
        canvas.drawRect(24,20,194,150,ink);
        ink.setColor(0xff324054);
        for(int y=45;y<133;y+=13)canvas.drawRect(54,y,154,y+2,ink);
        try(FileOutputStream out=new FileOutputStream(image)){
            require(fixture.compress(Bitmap.CompressFormat.PNG,100,out),"write owned crop fixture");
        }finally{fixture.recycle();}
        java.util.List<ScanPdf.Page> batch=new java.util.ArrayList<>();
        for(int i=0;i<9;i++)try(FileInputStream in=new FileInputStream(image)){
            batch.add(ScanDocuments.snapshot(in,directory));
        }
        ScanPdf.Page first=batch.get(0);
        java.lang.reflect.Field pages=DocumentScanActivity.class.getDeclaredField("pages");
        java.lang.reflect.Field busy=DocumentScanActivity.class.getDeclaredField("busy");
        java.lang.reflect.Field workspace=DocumentScanActivity.class.getDeclaredField("workspace");
        java.lang.reflect.Method detect=DocumentScanActivity.class.getDeclaredMethod("findSmartCrops",boolean.class);
        java.lang.reflect.Method picker=DocumentScanActivity.class.getDeclaredMethod("selectExportPages",java.util.List.class,boolean[].class,Runnable.class);
        for(java.lang.reflect.AccessibleObject member:new java.lang.reflect.AccessibleObject[]{pages,busy,workspace,detect,picker})member.setAccessible(true);
        long deadline=android.os.SystemClock.uptimeMillis()+5000;
        java.util.concurrent.atomic.AtomicBoolean ready=new java.util.concurrent.atomic.AtomicBoolean();
        while(!ready.get()&&android.os.SystemClock.uptimeMillis()<deadline){
            runOnMainSync(()->{
                try{ready.set(workspace.get(scanner)!=null&&!busy.getBoolean(scanner));}
                catch(ReflectiveOperationException e){throw new AssertionError(e);}
            });
            if(!ready.get())android.os.SystemClock.sleep(30);
        }
        require(ready.get(),"private scanner workspace ready for synthetic input");
        runOnMainSync(()->{
            try{
                java.util.List<ScanPdf.Page> draft=(java.util.List<ScanPdf.Page>)pages.get(scanner);
                draft.addAll(batch);
                detect.invoke(scanner,false);
            }catch(ReflectiveOperationException e){throw new AssertionError(e);}
        });
        deadline=android.os.SystemClock.uptimeMillis()+5000;
        java.util.concurrent.atomic.AtomicBoolean corrected=new java.util.concurrent.atomic.AtomicBoolean();
        while(!corrected.get()&&android.os.SystemClock.uptimeMillis()<deadline){
            runOnMainSync(()->corrected.set(batch.stream().allMatch(page->page.tuning.cropped()
                    &&page.tuning.mode==ScanPageTuning.Mode.COLOR)&&named(scanner.getWindow().getDecorView(),"Undo crops")!=null));
            if(!corrected.get())android.os.SystemClock.sleep(35);
        }
        require(corrected.get(),"all nine pages crop and clean up across multiple automatic batches while retaining Undo");
        boolean[] choice={true,true};
        java.util.concurrent.atomic.AtomicBoolean confirmed=new java.util.concurrent.atomic.AtomicBoolean();
        runOnMainSync(()->{
            try{
                AppSheet sheet=(AppSheet)picker.invoke(scanner,Arrays.asList(first,another),choice,(Runnable)()->confirmed.set(true));
                try{
                    View root=sheet.getWindow().getDecorView();
                    View second=named(root,"Page 2");
                    View use=named(root,"Use selection");
                    require(second instanceof android.widget.CheckBox,"thumbnail row is a native checkbox");
                    second.performClick();
                    require(!((android.widget.CheckBox)second).isChecked(),"tap thumbnail row to exclude one page");
                    require(use!=null&&use.performClick(),"confirm visual selection");
                }finally{sheet.dismiss();}
            }catch(ReflectiveOperationException e){throw new AssertionError(e);}
        });
        require(confirmed.get()&&choice[0]&&!choice[1],"only selected source pages are returned");
        java.lang.reflect.Method forget=DocumentScanActivity.class.getDeclaredMethod("forgetPageEdits",ScanPdf.Page.class);
        java.lang.reflect.Method render=DocumentScanActivity.class.getDeclaredMethod("render");
        forget.setAccessible(true);render.setAccessible(true);
        runOnMainSync(()->{
            try{
                ((java.util.List<ScanPdf.Page>)pages.get(scanner)).removeAll(batch);
                for(ScanPdf.Page page:batch)forget.invoke(scanner,page);
                render.invoke(scanner);
            }catch(ReflectiveOperationException e){throw new AssertionError(e);}
        });
    }

    @SuppressWarnings("unchecked")
    private void verifyNormalBatchImport(android.content.Context context)throws Exception{
        require("com.callcraftstudio.anything.homewebqa.fresh".equals(context.getPackageName()),
                "shared scan probe runs only against isolated QA");
        if(scanner!=null)runOnMainSync(scanner::finish);
        File downloads=android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
        File folder=Files.createTempDirectory(downloads.getCanonicalFile().toPath(),"Anything-smart-qa-").toFile();
        File[] sources={new File(folder,"page-front.png"),new File(folder,"page-oblique.png"),new File(folder,"no-edges.png")};
        byte[][] original=new byte[sources.length][];
        try {
            java.util.List<dev.fastsearch.core.FileEntry> entries=new java.util.ArrayList<>();
            for(int i=0;i<sources.length;i++){
                Bitmap image=Bitmap.createBitmap(220,172,Bitmap.Config.ARGB_8888);
                image.eraseColor(0xff25314b);
                try{
                    if(i<2){
                        android.graphics.Canvas canvas=new android.graphics.Canvas(image);
                        android.graphics.Paint paint=new android.graphics.Paint();
                        paint.setColor(0xfff4f2e5);
                        android.graphics.Path paper=new android.graphics.Path();
                        paper.moveTo(24,27);paper.lineTo(192,i==0?27:16);
                        paper.lineTo(192,130);paper.lineTo(24,i==0?130:148);paper.close();
                        canvas.drawPath(paper,paint);
                        paint.setColor(0xff314552);
                        for(int row=48;row<117;row+=10)canvas.drawRect(50,row,161,row+2,paint);
                    }
                    try(FileOutputStream out=new FileOutputStream(sources[i])){
                        require(image.compress(Bitmap.CompressFormat.PNG,100,out),"write generated file in owned Downloads fixture");
                    }
                }finally{image.recycle();}
                original[i]=Files.readAllBytes(sources[i].toPath());
                entries.add(new dev.fastsearch.core.FileEntry(sources[i].getPath(),false,sources[i].length(),sources[i].lastModified()));
            }
            scanner=startActivitySync(DocumentScanActivity.scanFiles(context,entries).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            java.lang.reflect.Field pages=DocumentScanActivity.class.getDeclaredField("pages");
            java.lang.reflect.Field token=DocumentScanActivity.class.getDeclaredField("smartToken");
            pages.setAccessible(true);token.setAccessible(true);
            java.util.concurrent.atomic.AtomicBoolean passed=new java.util.concurrent.atomic.AtomicBoolean();
            long deadline=android.os.SystemClock.uptimeMillis()+9000;
            while(!passed.get()&&android.os.SystemClock.uptimeMillis()<deadline){
                runOnMainSync(()->{
                    try{
                        java.util.List<ScanPdf.Page> batch=(java.util.List<ScanPdf.Page>)pages.get(scanner);
                        passed.set(batch.size()==3&&token.get(scanner)==null&&batch.get(0).tuning.cropped()
                                &&batch.get(1).tuning.straightened()&&batch.get(1).tuning.mode==ScanPageTuning.Mode.COLOR
                                &&batch.get(2).tuning.unchanged());
                    }catch(ReflectiveOperationException error){throw new AssertionError(error);}
                });
                if(!passed.get())android.os.SystemClock.sleep(40);
            }
            require(passed.get(),"normal file import crops two distinct photos and preserves the uncertain one");
            for(int i=0;i<sources.length;i++)require(Arrays.equals(original[i],Files.readAllBytes(sources[i].toPath())),
                    "shared source bytes stay unchanged");
        } finally {
            if(scanner!=null)runOnMainSync(scanner::finish);
            for(File source:sources)Files.deleteIfExists(source.toPath());
            Files.deleteIfExists(folder.toPath());
        }
    }

    private static View named(View root,String label){
        if(root instanceof TextView&&label.contentEquals(((TextView)root).getText()))return root;
        if(root instanceof ViewGroup){
            ViewGroup group=(ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++){View match=named(group.getChildAt(i),label);if(match!=null)return match;}
        }
        return null;
    }
    private void require(boolean good,String condition){if(!good)throw new AssertionError(condition);checks++;}
}
