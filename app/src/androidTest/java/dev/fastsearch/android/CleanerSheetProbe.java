package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.DuplicateFinder;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Runs the actual Cleaner view against an isolated synthetic scanner; never touches shared files. */
public final class CleanerSheetProbe extends Instrumentation {
    private int checks;
    private boolean realShared,previewOnly;
    private final AtomicReference<Throwable> callbackFailure=new AtomicReference<>();
    @Override public void onCreate(Bundle args){super.onCreate(args);
        realShared=args!=null&&"true".equals(args.getString("emulatorShared"));
        previewOnly=args!=null&&"preview".equals(args.getString("phase"));
        start();
    }
    @Override public void onStart(){
        Bundle result=new Bundle();
        Activity host=null;boolean passed=false;
        try {
            if(!getTargetContext().getPackageName().endsWith(".fresh"))throw new AssertionError("Isolated build required");
            host=startActivitySync(new Intent(getTargetContext(),MainActivity.class)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("permissionProbe",true));
            if(previewOnly){
                check(realShared,"the shared preview phase requires emulatorShared=true");
                exerciseInPlacePreview(host);
            }else{
                if(realShared){exerciseSharedEngine();exerciseThumbnailCache();exerciseDownloadRecommendations();}
                exerciseReviewCategories();exerciseDesignAccessibility(host);exerciseHelpfulEmpty(host);exerciseIndexRefresh(host);exercise(host);exerciseDuplicateReview(host);
                exerciseOrdinaryResults(host);exerciseLargeResults(host);exerciseSavedDuplicateReview(host);verifySidebar(host);
            }
            passed=true;
            result.putString("stream","PASS "+checks+" Cleaner UI assertions."+System.lineSeparator());
        }catch(Throwable failure){result.putString("stream",android.util.Log.getStackTraceString(failure));}
        finally{if(host!=null){Activity open=host;runOnMainSync(open::finish);}}
        result.putBoolean("passed",passed);result.putInt("assertions",checks);
        finish(passed?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }
    private void exerciseDesignAccessibility(Activity host)throws Exception{
        main(()->{
            for(String language:new String[]{"en","bn"}){
                android.content.res.Configuration configuration=new android.content.res.Configuration(host.getResources().getConfiguration());
                configuration.setLocale(new java.util.Locale(language));
                configuration.fontScale=2f;
                android.content.Context localized=host.createConfigurationContext(configuration);
                DesignSystem.ActionFooter footer=new DesignSystem.ActionFooter(localized,UiTheme.resolve(host));
                footer.summary.setText(localized.getResources().getQuantityString(R.plurals.cleaner_review_selected,2,"2","128 MiB"));
                footer.primary.setText(R.string.cleaner_review_cleanup);
                footer.measure(View.MeasureSpec.makeMeasureSpec(DesignSystem.dp(localized,280),View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                check(footer.primary.getMeasuredHeight()>=DesignSystem.dp(localized,48),"footer minimum touch target");
                check(footer.summary.getMeasuredHeight()>DesignSystem.dp(localized,22),"summary is permitted to wrap");
                int lines=footer.primary.getLayout().getLineCount();
                check(lines>0&&footer.primary.getLayout().getLineEnd(lines-1)==footer.primary.getText().length(),
                        "localized action text is not clipped at large font size");
                check(footer.summary.getAccessibilityLiveRegion()==View.ACCESSIBILITY_LIVE_REGION_POLITE,
                        "selection changes announce without interrupting");
                footer.summary.setText(localized.getResources().getQuantityString(
                        R.plurals.cleaner_review_trash_authorization,1,"1","0"));
                footer.primary.setText(R.string.cleaner_review_move);
                footer.measure(View.MeasureSpec.makeMeasureSpec(DesignSystem.dp(localized,280),View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                android.text.Layout authorization=footer.summary.getLayout();
                check(authorization.getLineEnd(authorization.getLineCount()-1)==footer.summary.getText().length(),
                        "pre-dispatch authorization must wrap all the copy at large font size");
                if(language.equals("en")){
                    String copy=footer.summary.getText().toString();
                    check(copy.contains("1 copy")&&copy.contains("Android may ask")&&copy.contains("Space is not freed"),
                            "authorization is explicit and never promises an Android dialog");
                }
            }
        });
    }

    private void exerciseReviewCategories(){
        long threshold=100L*1024*1024;
        check(CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.LARGE,
                new FileEntry("/Download/large.bin",false,threshold,0)),"large category includes exact 100 MiB threshold");
        check(!CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.LARGE,
                new FileEntry("/Download/below.bin",false,threshold-1,0)),"small files stay out of large category");
        check(!CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.LARGE,
                new FileEntry("/Download/folder",true,threshold*2,0)),"large folder is not a file candidate");
        check(CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.SCREENSHOTS,
                new FileEntry("/Pictures/Screenshots/subfolder/capture.png",false,128,0)),"nested screenshots are reviewable");
        check(!CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.SCREENSHOTS,
                new FileEntry("/Pictures/OldScreenshots/capture.png",false,128,0)),"folder segments must match");
        check(!CleanerReviewScanner.inReviewCategory(CleanerSheet.Mode.SCREENSHOTS,
                new FileEntry("/Pictures/Screenshots/notes.txt",false,128,0)),"non-images are not screenshots");
    }

    private void exerciseSharedEngine()throws Exception {
        String fingerprint=android.os.Build.FINGERPRINT;
        check(fingerprint.contains("generic")||fingerprint.contains("sdk_gphone")||fingerprint.contains("sdk_phone"),
                "real shared fixture writes are allowed only on the disposable emulator");
        java.nio.file.Path root=android.os.Environment.getExternalStorageDirectory().getCanonicalFile().toPath();
        java.nio.file.Path download=root.resolve(android.os.Environment.DIRECTORY_DOWNLOADS);
        java.nio.file.Path scope=java.nio.file.Files.createTempDirectory(download,"Anything-Cleaner-Check-");
        java.nio.file.Path one=scope.resolve("original.a21probe"),two=scope.resolve("copy.a21probe"),different=scope.resolve("different.a21probe");
        try{
            java.nio.file.Files.write(one,new byte[]{5,9,1,7});
            java.nio.file.Files.write(two,new byte[]{5,9,1,7});
            java.nio.file.Files.write(different,new byte[]{5,9,2,7});
            CleanerSheet.Request request=new CleanerSheet.Request(scope.toString(),CleanerSheet.Mode.DUPLICATES,
                    0L,0L,"",Collections.emptyList(),Collections.singleton(root.toString()));
            CleanerSheet.Result result=CleanerReviewScanner.INSTANCE.scan(request,()->false,(message,visited)->{});
            check(!result.limited&&result.rows.size()==2&&result.rows.get(0).group.equals(result.rows.get(1).group),
                    "actual Android shared-folder scan groups only the exact duplicate pair");
            check(result.rows.stream().filter(row->row.suggestedKeep).count()==1,"one independent keeper is suggested");
            check(result.duplicateGroups.size()==1&&result.duplicateGroups.get(0).proof.members.size()==2
                    &&result.duplicateGroups.get(0).possibleBytes()==4L,"real scan carries exact proof and reclaimable bytes");
            CleanerSheet.Request defaultScope=new CleanerSheet.Request(null,CleanerSheet.Mode.DUPLICATES,
                    0L,0L,"a21probe",Collections.emptyList(),Collections.singleton(root.toString()));
            CleanerSheet.Result standard=CleanerReviewScanner.INSTANCE.scan(defaultScope,()->false,(message,visited)->{});
            check(standard.rows.size()==2&&standard.rows.stream().allMatch(row->row.entry.parent.equals(scope.toString())),
                    "default storage scan finds the exact synthetic pair without a chosen folder");
            check(java.nio.file.Files.exists(one)&&java.nio.file.Files.exists(two)&&java.nio.file.Files.exists(different),
                    "actual engine scan leaves every fixture intact");
        }finally{
            java.nio.file.Files.deleteIfExists(one);java.nio.file.Files.deleteIfExists(two);
            java.nio.file.Files.deleteIfExists(different);java.nio.file.Files.deleteIfExists(scope);
        }
    }
    private void exerciseDownloadRecommendations()throws Exception{
        java.nio.file.Path volume=android.os.Environment.getExternalStorageDirectory().getCanonicalFile().toPath();
        java.nio.file.Path downloads=volume.resolve(android.os.Environment.DIRECTORY_DOWNLOADS);
        String suffix=Long.toString(android.os.SystemClock.elapsedRealtimeNanos());
        java.nio.file.Path older=downloads.resolve("Anything-older-"+suffix+".apk");
        java.nio.file.Path recent=downloads.resolve("Anything-recent-"+suffix+".apk");
        java.nio.file.Path backup=downloads.resolve("Anything-backup-"+suffix+".backup.apk");
        try{
            java.nio.file.Files.write(older,new byte[]{1,2,3});
            java.nio.file.Files.write(recent,new byte[]{4});
            java.nio.file.Files.write(backup,new byte[]{5,6});
            CleanerSheet.Request request=new CleanerSheet.Request(downloads.toString(),CleanerSheet.Mode.DOWNLOADS,
                    0L,0L,"apk",Collections.emptyList(),Collections.singleton(volume.toString()));
            CleanerSheet.Result scanned=CleanerReviewScanner.INSTANCE.scan(request,()->false,(message,visited)->{});
            CleanerSheet.Row olderRow=scanned.rows.stream().filter(row->row.entry.pathEquals(older.toString())).findFirst().get();
            check(!olderRow.suggestedReview&&olderRow.reason.contains("newer"),"fresh installer is discoverable but not recommended");
            CleanerSheet.Row backupRow=scanned.rows.stream().filter(row->row.entry.pathEquals(backup.toString())).findFirst().get();
            check(!backupRow.suggestedReview&&backupRow.reason.contains("backup"),"backup installer stays excluded");
            check(scanned.rows.stream().anyMatch(row->row.entry.pathEquals(recent.toString())),
                    "other Downloads results stay reviewable");
            // API 26 shared storage can refuse app-level timestamp writes. Advance
            // only the rule clock against the actual observed row metadata instead.
            dev.fastsearch.core.CleanerRules.Filter filter=new dev.fastsearch.core.CleanerRules.Filter(
                    Collections.singleton(volume.toString()),0L,0L,downloads.toString(),"apk");
            dev.fastsearch.core.CleanerRecommendations.Item aged=dev.fastsearch.core.CleanerRecommendations.classify(
                    olderRow.entry,olderRow.entry.modified+40L*24*60*60*1000,filter,false);
            check(aged!=null&&aged.rule==dev.fastsearch.core.CleanerRecommendations.Rule.DOWNLOAD_INSTALLER,
                    "an observed installer becomes a time-based review suggestion after the threshold");
            check(java.nio.file.Files.exists(older)&&java.nio.file.Files.exists(recent)&&java.nio.file.Files.exists(backup),
                    "recommendation engine does not change files");
        }finally{
            java.nio.file.Files.deleteIfExists(older);
            java.nio.file.Files.deleteIfExists(recent);
            java.nio.file.Files.deleteIfExists(backup);
        }
    }
    private void exerciseThumbnailCache()throws Exception{
        java.nio.file.Path isolated=java.nio.file.Files.createTempDirectory(getTargetContext().getCacheDir().toPath(),
                "anything-owned-cache-probe-");
        android.content.Context sandbox=new android.content.ContextWrapper(getTargetContext()){
            @Override public java.io.File getCacheDir(){return isolated.toFile();}
        };
        java.nio.file.Path directory=isolated.resolve(".thumbnails-v2");
        java.nio.file.Files.createDirectories(directory);
        java.nio.file.Path one=directory.resolve(hex('a')+"-"+hex('a')+".thumb");
        java.nio.file.Path changed=directory.resolve(hex('b')+"-"+hex('b')+".thumb");
        java.nio.file.Path added=directory.resolve(hex('c')+"-"+hex('c')+".thumb");
        java.nio.file.Path unknown=directory.resolve("not-a-thumbnail");
        java.nio.file.Path link=directory.resolve(hex('d')+"-"+hex('d')+".thumb");
        try{
            java.nio.file.Files.write(one,new byte[]{2,3,4});
            java.nio.file.Files.write(changed,new byte[]{4,5,6});
            java.nio.file.Files.write(unknown,new byte[]{7});
            java.nio.file.Files.createSymbolicLink(link,unknown);
            ThumbnailStore.CacheReview review=ThumbnailStore.reviewCache(sandbox);
            check(review.entries.size()==2&&review.bytes==6,"only real generated files are previewed");
            check(java.nio.file.Files.exists(one),"preview changes nothing");
            java.nio.file.Files.write(changed,new byte[]{1,2,3,4});
            java.nio.file.Files.write(added,new byte[]{5});
            ThumbnailStore.CacheReceipt receipt=ThumbnailStore.clearReviewedCache(sandbox,review);
            check(receipt.removed==1&&receipt.bytes==3&&receipt.skipped==2,"receipt reflects one real removal and skips");
            check(!java.nio.file.Files.exists(one)&&java.nio.file.Files.exists(changed)&&java.nio.file.Files.exists(added)
                    &&java.nio.file.Files.isSymbolicLink(link)&&java.nio.file.Files.size(unknown)==1,
                    "changed, added, link and unrelated files stay intact");
        }finally{
            for(java.nio.file.Path file:new java.nio.file.Path[]{one,changed,added,link,unknown})
                java.nio.file.Files.deleteIfExists(file);
            java.nio.file.Files.deleteIfExists(directory);
            java.nio.file.Files.deleteIfExists(isolated);
        }
    }
    private static String hex(char value){char[] chars=new char[64];java.util.Arrays.fill(chars,value);return new String(chars);}

    private void exerciseHelpfulEmpty(Activity host)throws Exception{
        String volume="/storage/emulated/0";
        java.util.List<CleanerSheet.Mode> requests=java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        AtomicReference<AppSheet> shown=new AtomicReference<>();
        CleanerSheet.Scanner fake=(request,cancel,progress)->{
            requests.add(request.mode);
            if(request.mode==CleanerSheet.Mode.TEMP_CACHE)return new CleanerSheet.Result(Collections.emptyList(),
                    Collections.emptyList(),18,0,false,false,2,1,0);
            if(request.mode==CleanerSheet.Mode.LARGE)return new CleanerSheet.Result(Collections.singletonList(
                    new CleanerSheet.Row(new FileEntry(volume+"/Movies/local.mp4",false,160L*1024*1024,100),
                            "Large file",false)),18,0,false);
            throw new AssertionError("Unexpected Cleaner scan "+request.mode);
        };
        main(()->{
            AppSheet sheet=CleanerSheet.create(host,FileIndex.get(host),Collections.singletonMap(volume,"Internal storage"),
                    fake,null,null,CleanerSheet.Mode.TEMP_CACHE);
            shown.set(sheet);
            sheet.show();
            check(requests.isEmpty(),"opening Cleaner doesn't start a scan or change files");
            check(button(sheet.content,"Exact duplicates").isShown()&&button(sheet.content,"Large files").isShown()
                    &&button(sheet.content,"Downloads").isShown()&&button(sheet.content,"Screenshots").isShown()
                    &&button(sheet.content,host.getString(R.string.cleaner_android_storage)).isShown(),
                    "supported review categories and Android storage are visible before scanning");
            button(sheet.actions,"Scan storage").performClick();
        });
        String large=host.getString(R.string.cleaner_review_hint,"Large files",java.text.NumberFormat.getIntegerInstance().format(2));
        await(()->visibleText(shown.get().content,large),"after an empty junk scan, verified scope shows alternatives");
        main(()->{
            AppSheet sheet=shown.get();
            check(find(sheet.content,host.getString(R.string.cleaner_no_likely_junk))!=null,"no junk is stated honestly");
            check(find(sheet.actions,"Delete")==null,"a review alternative is never a deletion action");
            button(sheet.content,large).performClick();
        });
        await(()->requests.size()==2,"one tap starts the named read-only review");
        check(requests.equals(Arrays.asList(CleanerSheet.Mode.TEMP_CACHE,CleanerSheet.Mode.LARGE)),
                "ordinary large files remain in a distinct review category");
        main(()->shown.get().dismiss());
    }

    private boolean visibleText(View root,String expected){
        AtomicBoolean visible=new AtomicBoolean();
        try{main(()->{View hit=find(root,expected);visible.set(hit!=null&&hit.isShown());});}
        catch(Exception failure){throw new AssertionError(failure);}
        return visible.get();
    }

    private void exerciseIndexRefresh(Activity host)throws Exception{
        String volume="/storage/emulated/0",scope=volume+"/Cleaner synthetic index refresh";
        java.util.List<CleanerSheet.Request> requests=java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        CleanerSheet.Scanner fake=(request,cancel,progress)->{
            requests.add(request);
            return new CleanerSheet.Result(Collections.emptyList(),Collections.emptyList(),14,0,false,!request.forceDirect);
        };
        main(()->{
            panel.set(createSynthetic(host,false,volume,fake));
            AppSheet sheet=(AppSheet)get(panel.get(),"sheet");
            sheet.show();choose(panel.get(),scope);
            call(panel.get(),"select",new Class<?>[]{CleanerSheet.Mode.class},CleanerSheet.Mode.TEMP_CACHE);
            button(sheet.actions,"Scan folder").performClick();
        });
        await(()->mainCondition(()->Boolean.TRUE.equals(get(panel.get(),"hasIndexedResults"))),
                "the ordinary Cleaner scan accepts a complete empty index result");
        check(requests.size()==1&&!requests.get(0).forceDirect,"normal scan asks for indexed discovery");
        main(()->chooseReviewItem(panel.get(),host.getString(R.string.cleaner_rescan_storage),null));
        await(()->mainCondition(()->Boolean.TRUE.equals(get(panel.get(),"hasResults"))
                        &&Boolean.FALSE.equals(get(panel.get(),"hasIndexedResults"))),
                "after explicit rescan, the result is no longer marked as indexed");
        CleanerSheet.Request ordinary=requests.get(0),explicit=requests.get(1);
        check(requests.size()==2&&explicit.forceDirect&&ordinary.mode==explicit.mode
                &&ordinary.scope.equals(explicit.scope)&&ordinary.excludedFolders.equals(explicit.excludedFolders),
                "explicit rescan is one-time and preserves scope and filters");
        main(()->((AppSheet)get(panel.get(),"sheet")).dismiss());
    }

    private void exercise(Activity host)throws Exception {
        String volume="/storage/emulated/0",scope=volume+"/CleanerSynthetic";
        AtomicReference<CleanerSheet.Request> requested=new AtomicReference<>();
        AtomicInteger scans=new AtomicInteger();
        CountDownLatch started=new CountDownLatch(1),stopped=new CountDownLatch(1);
        AtomicBoolean dismissed=new AtomicBoolean();
        CleanerSheet.Scanner fake=(request,cancel,progress)->{
            requested.set(request);
            if(scans.incrementAndGet()==1){
                started.countDown();
                try{
                    while(!cancel.getAsBoolean())Thread.sleep(20);
                }finally{stopped.countDown();}
                throw new java.io.InterruptedIOException("synthetic");
            }
            FileEntry first=new FileEntry(scope+"/original.txt",false,100,10);
            FileEntry second=new FileEntry(scope+"/alternative.txt",false,100,20);
            return new CleanerSheet.Result(Arrays.asList(new CleanerSheet.Row(first,"Original name","Exact match 1",true),
                    new CleanerSheet.Row(second,"Identical bytes","Exact match 1",false)),24,1,false);
        };
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> shown=new AtomicReference<>();
        main(()->{
            java.lang.reflect.Constructor<CleanerSheet> create=CleanerSheet.class.getDeclaredConstructor(Activity.class,
                    FileIndex.class,java.util.Map.class,CleanerSheet.Scanner.class,java.util.function.Consumer.class,java.util.function.Consumer.class);
            create.setAccessible(true);
            panel.set(create.newInstance(host,FileIndex.get(host),Collections.singletonMap(volume,"Internal storage"),
                    fake,(java.util.function.Consumer<AppSheet>)ignored->dismissed.set(true),null));
            shown.set((AppSheet)get(panel.get(),"sheet"));
            shown.get().show();
            Button scan=button(shown.get().actions,"Scan storage");
            check(scan.isEnabled()&&scans.get()==0,
                    "storage scan is available without a folder and opening doesn’t scan");
            check(scan.getLayoutParams().width==ViewGroup.LayoutParams.WRAP_CONTENT
                            &&scan.getMinimumHeight()>=DesignSystem.dp(host,48),
                    "scan action is content-width with an accessible touch target");
            View scopeControl=byDescription(shown.get().content,"Choose storage or folder");
            check(scopeControl instanceof Button&&scopeControl.isShown()&&scopeControl.isEnabled()
                    &&scopeControl.isClickable()&&get(panel.get(),"scope")==null
                    &&((TextView)get(panel.get(),"scopeLabel")).getVisibility()==View.GONE
                    &&"Internal storage".contentEquals(scopeControl.getTooltipText()),
                    "enabled Scope picker is optional for the default all-storage scan");
            TextView readiness=(TextView)get(panel.get(),"status");
            check(readiness.getVisibility()==View.GONE&&"Find files without changing them".contentEquals(scan.getTooltipText()),
                    "there’s no idle banner; scan help still says it cannot change files");
            check(!CleanerSheet.allowedScope(Collections.singleton(volume),volume+"9/Download")
                    &&!CleanerSheet.allowedScope(Collections.singleton(volume),volume+"/Android/data"),
                    "lookalike and private folder rejected");
            button(shown.get().actions,"Scan storage").performClick();
        });
        check(started.await(6,TimeUnit.SECONDS),"scan executes in worker");
        check(requested.get().scope==null&&requested.get().sharedRoots.equals(Collections.singletonList(volume)),
                "standard scan passes all allowed shared volumes without requiring a chosen folder");
        main(()->button(shown.get().actions,"Cancel scan").performClick());
        check(stopped.await(6,TimeUnit.SECONDS),"worker observes cancellation");
        main(()->{
            check(find(shown.get().content,"Scan canceled. No files changed.")!=null,"clear canceled status");
            choose(panel.get(),scope);
            check(scans.get()==1&&button(shown.get().actions,"Scan folder").isEnabled(),
                    "choosing a shared folder narrows the next explicit scan");
            check(((TextView)get(panel.get(),"scopeLabel")).getVisibility()==View.VISIBLE,
                    "an explicit folder remains visible");
            button(shown.get().actions,"Scan folder").performClick();
        });
        await(()->readRows(panel.get())==2,"virtual result adapter receives both duplicates");
        CleanerSheet.Request request=requested.get();
        check(scope.equals(request.scope)&&request.mode==CleanerSheet.Mode.DUPLICATES&&request.excludedFolders.isEmpty(),
                "exact scope and parameters handed to engine");
        main(()->{
            ListView files=(ListView)get(panel.get(),"files");
            CleanerSheet.Row a=(CleanerSheet.Row)files.getAdapter().getItem(0);
            CleanerSheet.Row b=(CleanerSheet.Row)files.getAdapter().getItem(1);
            check(a.suggestedKeep&&!b.suggestedKeep&&a.group.equals(b.group),"group retains at least one suggested keep");
            check(find(shown.get().actions,"Delete")==null&&find(shown.get().content,"Remove")==null,
                    "no destructive control");
            shown.get().dismiss();
        });
        await(dismissed::get,"dismiss callback completed");
    }
    private void exerciseDuplicateReview(Activity host)throws Exception{
        String volume="/storage/emulated/0";
        String scope=volume+"/DuplicateReviewSynthetic";
        FileEntry vault=new FileEntry(scope+"/Vault/original.txt",false,4,10);
        FileEntry backup=new FileEntry(scope+"/Download/restore.bak",false,4,10);
        FileEntry copy=new FileEntry(scope+"/Download/copy.txt",false,4,20);
        FileEntry other=new FileEntry(scope+"/Temp/copy.txt",false,4,30);
        dev.fastsearch.core.DuplicateFinder.Access access=new dev.fastsearch.core.DuplicateFinder.Access(){
            @Override public boolean eligible(FileEntry entry){return true;}
            @Override public dev.fastsearch.core.DuplicateFinder.ReadFile open(FileEntry entry){
                dev.fastsearch.core.DuplicateFinder.Stamp stamp=new dev.fastsearch.core.DuplicateFinder.Stamp(entry.path(),"1",4,1);
                java.io.InputStream bytes=new java.io.ByteArrayInputStream(new byte[]{5,9,1,7});
                return new dev.fastsearch.core.DuplicateFinder.ReadFile(){
                    @Override public dev.fastsearch.core.DuplicateFinder.Stamp stamp(){return stamp;}
                    @Override public java.io.InputStream stream(){return bytes;}
                    @Override public boolean stillSame(dev.fastsearch.core.DuplicateFinder.Stamp before){return stamp.same(before);}
                    @Override public void close(){}
                };
            }
        };
        CleanerSheet.Scanner scanner=(request,cancel,progress)->CleanerReviewScanner.duplicates(
                dev.fastsearch.core.DuplicateFinder.scan(Arrays.asList(vault,backup,copy,other),access,
                    dev.fastsearch.core.DuplicateFinder.Limits.DEFAULT,cancel),new CleanerReviewScanner.WalkTotals(),cancel);
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> shown=new AtomicReference<>();
        main(()->{
            java.lang.reflect.Constructor<CleanerSheet> create=CleanerSheet.class.getDeclaredConstructor(Activity.class,
                    FileIndex.class,java.util.Map.class,CleanerSheet.Scanner.class,java.util.function.Consumer.class,java.util.function.Consumer.class);
            create.setAccessible(true);
            panel.set(create.newInstance(host,FileIndex.get(host),Collections.singletonMap(volume,"Internal storage"),scanner,null,null));
            shown.set((AppSheet)get(panel.get(),"sheet"));shown.get().show();
            button(shown.get().actions,"Scan storage").performClick();
        });
        await(()->readRows(panel.get())==5,"virtual list shows one exact-group header above four files");
        main(()->{
            CleanerSheet screen=panel.get();
            ListView files=(ListView)get(screen,"files");
            DuplicateReview.Group group=(DuplicateReview.Group)files.getAdapter().getItem(0);
            View heading=files.getAdapter().getView(0,null,files);
            String rendered=host.getResources().getQuantityString(R.plurals.cleaner_result_group_copies,
                    4,"Exact match 1",java.text.NumberFormat.getIntegerInstance().format(4));
            check(find(heading,rendered)!=null&&group.proof.members.size()==4
                    &&group.possibleBytes()==8L,"header identifies exact group and logical extras");
            check(screen.duplicateReview.snapshot().isEmpty(),"scanning selects nothing automatically");
            button(shown.get().content,"Select extras").performClick();
            check(screen.duplicateReview.snapshot().size()==2&&screen.duplicateReview.snapshot().stream()
                    .allMatch(choice->choice.keeper.entry.pathEquals(vault.path())&&!choice.target.protectedCopy),
                    "one tap selects only eligible files with a protected keeper");
            check(((TextView)get(screen,"selectionStatus")).getText().toString().contains("Nothing is deleted."),
                    "selection discloses that no files are modified");
            button(shown.get().content,"Clear selection").performClick();
            check(screen.duplicateReview.snapshot().isEmpty(),"clear only resets review selection");
            files.performItemClick(null,0,0);
            AppSheet groupDialog=(AppSheet)get(screen,"secondary");
            button(groupDialog.actions,"Select extras in group").performClick();
            check(screen.duplicateReview.snapshot().size()==2,"group action selects only its extras");
        });
        await(()->{
            AtomicBoolean dismissed=new AtomicBoolean();
            try{main(()->dismissed.set(get(panel.get(),"secondary")==null));}
            catch(Exception failure){throw new AssertionError(failure);}
            return dismissed.get();
        },"the group dialog dismisses before opening a file row");
        main(()->{
            CleanerSheet screen=panel.get();
            ListView files=(ListView)get(screen,"files");
            DuplicateReview.Group group=(DuplicateReview.Group)files.getAdapter().getItem(0);
            int position=-1;
            for(int i=1;i<files.getAdapter().getCount();i++){
                CleanerSheet.Row entry=(CleanerSheet.Row)files.getAdapter().getItem(i);
                if(entry.entry.pathEquals(copy.path()))position=i;
            }
            check(position>0,"eligible copy still has a file row");
            files.performItemClick(null,position,position);
            AppSheet details=(AppSheet)get(screen,"secondary");
            button(details.content,"Keep this copy").performClick();
            check(group.keeper().entry.pathEquals(copy.path())&&screen.duplicateReview.snapshot().size()==1
                    &&screen.duplicateReview.snapshot().get(0).keeper.entry.pathEquals(copy.path()),
                    "changing keeper removes that file from the staged selection");
            ((android.widget.EditText)get(screen,"resultSearch")).setText("Download");
        });
        await(()->{
            AtomicBoolean hidden=new AtomicBoolean();
            try{main(()->hidden.set(((TextView)get(panel.get(),"selectionStatus")).getText().toString().contains("1 hidden by filter")));}
            catch(Exception failure){throw new AssertionError(failure);}
            return hidden.get();
        },"filter retains and counts hidden selections");
        main(()->((android.widget.EditText)get(panel.get(),"resultSearch")).setText(""));
        await(()->readRows(panel.get())==5,"clearing the filter restores all group rows");
        main(()->{
            button(shown.get().content,"Show selected").performClick();
            check(((ListView)get(panel.get(),"files")).getCount()==2,"selected-only view shows one exact group and its selected extra");
            DesignSystem.ActionFooter footer=(DesignSystem.ActionFooter)get(panel.get(),"duplicateFooter");
            check(footer.isShown()&&footer.getParent()!=shown.get().content,"review footer is fixed outside result scrolling");
            check(footer.summary.getText().toString().contains("1 copy selected"),"footer summaries count and bytes");
            Button recheck=button(footer,"Review cleanup");
            check(recheck.getMinimumHeight()>=DesignSystem.dp(host,48),"review action is at least 48dp");
            check(recheck.isEnabled(),"a bounded selection has a direct footer recheck, not a repeated scan");
            recheck.performClick();
        });
        await(()->mainCondition(()->{
            AppSheet recheck=(AppSheet)get(panel.get(),"secondary");
            return recheck!=null&&find(recheck.content,"Selected copy: "+other.path())!=null;
        }),"recheck disambiguates the selected copy by its full path");
        main(()->{
            AppSheet recheck=(AppSheet)get(panel.get(),"secondary");
            check(find(recheck.content,"Keep: "+copy.path())!=null,"review shows exact keeper path when names match");
            check(find(recheck.content,"Selected copy: "+copy.path())==null,"keeper is not listed among selected copies");
            check(find(recheck.getWindow().getDecorView(),"Move to Trash")==null,"unavailable fake files do not enable Trash");
            check(find(recheck.content,"Will not be sent to Android Trash")!=null,"unavailable copies explain why there is no move action");
            button(recheck.actions,"Cancel").performClick();
            check(!recheck.isShowing(),"pre-dispatch Cancel closes review without sending a request");
            button(shown.get().content,"Clear selection").performClick();
            check(button(shown.get().actions,"Scan storage").isEnabled(),
                    "clearing the selection restores the scan action");
            shown.get().dismiss();
        });
    }

    private void exerciseOrdinaryResults(Activity host)throws Exception {
        String volume="/storage/emulated/0";
        String fixture=volume+"/AnythingCleanerSynthetic-"+SystemClock.elapsedRealtimeNanos();
        FileEntry first=new FileEntry(fixture+"/Download/small.crdownload",false,120,1);
        FileEntry second=new FileEntry(fixture+"/Download/large.crdownload",false,960,2);
        FileEntry backup=new FileEntry(fixture+"/Backup/sample.bak",false,480,2);
        CleanerSheet.Row a=new CleanerSheet.Row(first,"Synthetic partial",true),b=new CleanerSheet.Row(second,"Synthetic partial",true);
        CleanerSheet.Row protectedRow=new CleanerSheet.Row(backup,"Synthetic backup",true);
        check(CleanerRemoval.eligible(CleanerSheet.Mode.TEMP_CACHE,a,Collections.singleton(volume),null,Collections.emptyList())
                &&!CleanerRemoval.eligible(CleanerSheet.Mode.TEMP_CACHE,protectedRow,Collections.singleton(volume),null,Collections.emptyList())
                &&!CleanerRemoval.eligible(CleanerSheet.Mode.DUPLICATES,b,Collections.singleton(volume),null,Collections.emptyList()),
                "ordinary delete is distinct from duplicate Trash and excludes backups");
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> shown=new AtomicReference<>();
        main(()->{
            panel.set(createSynthetic(host,false,volume,(request,cancel,progress)->
                    new CleanerSheet.Result(Arrays.asList(a,b,protectedRow),3,0,false)));
            shown.set((AppSheet)get(panel.get(),"sheet"));shown.get().show();
            call(panel.get(),"select",new Class<?>[]{CleanerSheet.Mode.class},CleanerSheet.Mode.TEMP_CACHE);
            button(shown.get().actions,"Scan storage").performClick();
        });
        await(()->readRows(panel.get())==3,"Cleaner returns synthetic ordinary rows");
        main(()->{
            CleanerSheet screen=panel.get();
            chooseReviewItem(screen,"Sort: Scan order","Largest first");
            ListView files=(ListView)get(screen,"files");
            check(files.getAdapter().getItem(0)==b,"size sort applies in the existing Cleaner result view");
            chooseReviewItem(screen,"View: List","Grid");
            check(files.getCount()==2&&get(screen,"resultView").equals(2),"Grid pairs cards and retains all three results");
            chooseReviewItem(screen,"View: Grid","Compact list");
            check(files.getCount()==3&&get(screen,"resultView").equals(1),"Compact list keeps all results");
            View row=files.getAdapter().getView(0,null,files);
            View mark=byDescription(row,"Select "+second.name+" for review");
            check(mark!=null&&mark.performClick(),"ordinary result is selectable without leaving Cleaner");
            DesignSystem.ActionFooter footer=(DesignSystem.ActionFooter)get(screen,"duplicateFooter");
            check(footer.isShown()&&button(footer,"Review deletion").isEnabled(),"ordinary Cleaner uses explicit deletion review");
            // No test proceeds through a destructive button. Unavailable synthetic input must be refused.
            if(android.os.Build.VERSION.SDK_INT>=30)button(footer,"Review deletion").performClick();
        });
        if(android.os.Build.VERSION.SDK_INT>=30){
            await(()->mainCondition(()->{
                AppSheet confirm=(AppSheet)get(panel.get(),"secondary");
                return confirm!=null&&find(confirm.content,"A file changed or is unavailable. Scan again.")!=null;
            }),"nonexistent synthetic file fails revalidation");
            main(()->{
                AppSheet confirm=(AppSheet)get(panel.get(),"secondary");
                check(!button(confirm.actions,"Delete permanently").isEnabled(),"unverified file does not enable deletion");
                button(confirm.actions,"Cancel").performClick();
            });
        }
        main(()->shown.get().dismiss());
    }

    private void exerciseLargeResults(Activity host)throws Exception{
        String volume="/storage/emulated/0",scope=volume+"/Cleaner Size Fixture";
        long mib=1024L*1024;
        CleanerSheet.Row small=new CleanerSheet.Row(new FileEntry(scope+"/small.mp4",false,110*mib,1),"Large file",false);
        CleanerSheet.Row tieZ=new CleanerSheet.Row(new FileEntry(scope+"/z.mp4",false,440*mib,2),"Large file",false);
        String remotePath=scope+"/long/synthetic/path/for/layout/coverage";
        CleanerSheet.Row tieA=new CleanerSheet.Row(new FileEntry(remotePath+"/boundary-long-file-name.mp4",false,440*mib,3),
                "Large file",false);
        AtomicReference<CleanerSheet.Request> requested=new AtomicReference<>();
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> dialog=new AtomicReference<>();
        main(()->{
            panel.set(createSynthetic(host,false,volume,(request,cancel,progress)->{
                requested.set(request);return new CleanerSheet.Result(Arrays.asList(small,tieZ,tieA),3,0,false);
            }));
            dialog.set((AppSheet)get(panel.get(),"sheet"));
            dialog.get().show();
            choose(panel.get(),scope);
            call(panel.get(),"select",new Class<?>[]{CleanerSheet.Mode.class},CleanerSheet.Mode.LARGE);
            button(dialog.get().actions,"Scan folder").performClick();
        });
        await(()->readRows(panel.get())==3,"receive deliberately unordered large-file fixtures");
        main(()->{
            check(scope.equals(requested.get().scope)&&requested.get().mode==CleanerSheet.Mode.LARGE,
                    "largest-first does not change the chosen scan scope");
            ListView list=(ListView)get(panel.get(),"files");
            check(list.getItemAtPosition(0)==tieA&&list.getItemAtPosition(1)==tieZ&&list.getItemAtPosition(2)==small,
                    "large files are largest first with stable path ties");
            View rendered=list.getAdapter().getView(0,null,list);
            TextView badge=rendered.findViewWithTag("cleanerFileSize");
            String exact=android.text.format.Formatter.formatShortFileSize(host,tieA.entry.size);
            check(badge!=null&&badge.getVisibility()==View.VISIBLE&&exact.contentEquals(badge.getText()),
                    "size is its own visible prominent first-line label");
            check(find(rendered,remotePath)!=null&&find(rendered,"Review only · Large file")==null,
                    "path is separate without a redundant review-only line");
            chooseReviewItem(panel.get(),"View: List","Compact list");
            View compact=list.getAdapter().getView(0,rendered,list);
            check(((View)compact.findViewWithTag("cleanerFileSize")).getVisibility()==View.VISIBLE,
                    "compact list does not drop the size");
            chooseReviewItem(panel.get(),"View: Compact list","Grid");
            View grid=list.getAdapter().getView(0,null,list);
            check(exact.contentEquals(((TextView)grid.findViewWithTag("cleanerFileSize")).getText()),
                    "grid still has a separate primary size");
            check(CleanerSheet.stackLargeResultCaption(320,1f)&&CleanerSheet.stackLargeResultCaption(430,1.5f)
                    &&!CleanerSheet.stackLargeResultCaption(430,1f),"size stacks above the name on narrow or large-text layouts");
            dialog.get().dismiss();
        });
    }

    private void exerciseSavedDuplicateReview(Activity host)throws Exception{
        String volume="/storage/emulated/0";
        FileEntry original=new FileEntry(volume+"/CleanerSavedSynthetic/Originals/note.txt",false,4,10);
        FileEntry copy=new FileEntry(volume+"/CleanerSavedSynthetic/Download/note-copy.txt",false,4,10);
        AtomicReference<String> revision=new AtomicReference<>("first-revision");
        DuplicateFinder.Access access=new DuplicateFinder.Access(){
            @Override public boolean eligible(FileEntry entry){return true;}
            @Override public DuplicateFinder.ReadFile open(FileEntry entry){
                DuplicateFinder.Stamp stamp=new DuplicateFinder.Stamp(entry.path(),revision.get(),4,1);
                return new DuplicateFinder.ReadFile(){
                    @Override public DuplicateFinder.Stamp stamp(){return stamp;}
                    @Override public java.io.InputStream stream(){return new java.io.ByteArrayInputStream(new byte[]{1,2,3,4});}
                    @Override public boolean stillSame(DuplicateFinder.Stamp expected){return stamp.same(expected);}
                    @Override public void close(){}
                };
            }
        };
        CleanerSheet.Scanner fake=(request,cancel,progress)->CleanerReviewScanner.duplicates(
                DuplicateFinder.scan(Arrays.asList(original,copy),access,DuplicateFinder.Limits.DEFAULT,cancel),
                new CleanerReviewScanner.WalkTotals(),cancel);
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> shown=new AtomicReference<>();
        java.io.File saved=new java.io.File(host.getNoBackupFilesDir(),"duplicate-review-v1.json");
        // This probe is guarded to an isolated app ID; never touch a normal user's saved review.
        android.util.AtomicFile savedFile=new android.util.AtomicFile(saved);
        savedFile.delete();
        try{
            main(()->{
                panel.set(createSynthetic(host,true,volume,fake));
                shown.set((AppSheet)get(panel.get(),"sheet"));shown.get().show();
                button(shown.get().actions,"Scan storage").performClick();
            });
            await(()->readRows(panel.get())==3,"initial duplicate fixture scan");
            main(()->{
                button(shown.get().content,"Select extras").performClick();
                chooseReviewItem(panel.get(),"Sort: Scan order","Newest first");
                chooseReviewItem(panel.get(),"View: List","Grid");
                chooseReviewItem(panel.get(),"Save review",null);
            });
            await(()->mainCondition(()->Boolean.TRUE.equals(get(panel.get(),"hasSavedReview"))
                    &&Boolean.FALSE.equals(get(panel.get(),"savedBusy"))),"write app-private saved review");
            for(boolean stale:new boolean[]{false,true}){
                if(stale)revision.set("replacement");
                main(()->{
                    shown.get().dismiss();panel.set(createSynthetic(host,true,volume,fake));
                    shown.set((AppSheet)get(panel.get(),"sheet"));shown.get().show();
                    check(panel.get().duplicateReview.selectedCount()==0,"opening the tool never auto-restores or deletes files");
                    chooseReviewItem(panel.get(),"Resume saved review",null);
                });
                await(()->mainCondition(()->Boolean.TRUE.equals(get(panel.get(),"hasResults"))),"resume rescans");
                main(()->{
                    check(get(panel.get(),"resultView").equals(2)&&get(panel.get(),"resultSort").equals(4),
                            "saved Grid and sort are restored in the existing Duplicate Finder");
                    check(panel.get().duplicateReview.selectedCount()==(stale?0:1),
                            stale?"changed duplicate isn’t restored":"identical selected extra is restored");
                    check(!FileOperationService.getState().running,"resume never starts deletion");
                });
            }
        }finally{
            main(()->{if(shown.get()!=null&&shown.get().isShowing())shown.get().dismiss();});
            savedFile.delete();
        }
    }

    private static CleanerSheet createSynthetic(Activity host,boolean duplicates,String volume,CleanerSheet.Scanner fake)throws Exception{
        java.lang.reflect.Constructor<CleanerSheet> ctor=CleanerSheet.class.getDeclaredConstructor(Activity.class,
                FileIndex.class,java.util.Map.class,CleanerSheet.Scanner.class,java.util.function.Consumer.class,
                java.util.function.Consumer.class,boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(host,FileIndex.get(host),Collections.singletonMap(volume,"Internal storage"),fake,null,null,duplicates);
    }

    private void chooseReviewItem(CleanerSheet panel,String menuEntry,String option)throws Exception{
        ((View)get(panel,"reviewOptions")).performClick();
        AppSheet menu=(AppSheet)get(panel,"secondary");
        button(menu.content,menuEntry).performClick();
        if(option!=null){
            AppSheet choices=(AppSheet)get(panel,"secondary");
            button(choices.content,option).performClick();
        }
    }

    private static Object call(Object target,String name,Class<?>[] types,Object... args)throws Exception{
        java.lang.reflect.Method method=target.getClass().getDeclaredMethod(name,types);
        method.setAccessible(true);
        return method.invoke(target,args);
    }

    private void exerciseInPlacePreview(Activity host)throws Exception {
        String hardware=android.os.Build.HARDWARE;
        check("ranchu".equals(hardware)||"goldfish".equals(hardware),
                "shared fixture writes require a disposable Android emulator");
        java.nio.file.Path volume=android.os.Environment.getExternalStorageDirectory().getCanonicalFile().toPath();
        java.nio.file.Path downloads=volume.resolve(android.os.Environment.DIRECTORY_DOWNLOADS);
        java.nio.file.Files.createDirectories(downloads);
        java.nio.file.Path scratch=java.nio.file.Files.createTempDirectory(downloads,"Anything-Cleaner-Preview-");
        java.nio.file.Path vault=scratch.resolve("Vault");
        java.nio.file.Path replacement=scratch.resolve("same-content-replacement.tmp");
        String text="Owned synthetic Cleaner read-only preview content.";
        byte[] bytes=text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final int extras=24;
        java.util.ArrayList<java.nio.file.Path> fixtures=new java.util.ArrayList<>();
        AtomicReference<CleanerSheet> panel=new AtomicReference<>();
        AtomicReference<AppSheet> owner=new AtomicReference<>(),detail=new AtomicReference<>();
        AtomicReference<CleanerSheet.Row> selected=new AtomicReference<>();
        final int[] position=new int[2];
        try{
            java.nio.file.Files.createDirectory(vault);
            fixtures.add(java.nio.file.Files.write(vault.resolve("review-fixture-original.txt"),bytes));
            for(int i=0;i<extras;i++)fixtures.add(java.nio.file.Files.write(scratch.resolve(
                    String.format(java.util.Locale.ROOT,"review-fixture-%02d.txt",i)),bytes));
            main(()->{
                java.lang.reflect.Constructor<CleanerSheet> ctor=CleanerSheet.class.getDeclaredConstructor(Activity.class,
                        FileIndex.class,java.util.Map.class,CleanerSheet.Scanner.class,java.util.function.Consumer.class,java.util.function.Consumer.class);
                ctor.setAccessible(true);
                panel.set(ctor.newInstance(host,FileIndex.get(host),Collections.singletonMap(volume.toString(),"Internal storage"),
                        CleanerReviewScanner.INSTANCE,null,null));
                owner.set((AppSheet)get(panel.get(),"sheet"));
                set(host,"activeSheet",owner.get());
                java.lang.reflect.Method open=MainActivity.class.getDeclaredMethod("openCleanerPreview",
                        AppSheet.class,FileEntry.class,String.class,Runnable.class);
                open.setAccessible(true);
                set(panel.get(),"preview",(CleanerSheet.PreviewLaunch)(sheet,entry,revision,returned)->{
                    try{open.invoke(host,sheet,entry,revision,returned);}
                    catch(ReflectiveOperationException failed){throw new AssertionError(failed);}
                });
                owner.get().show();
                choose(panel.get(),scratch.toString());
                button(owner.get().actions,"Scan folder").performClick();
            });
            await(()->readRows(panel.get())==extras+2,"production scan finds one exact group and its owned files");
            main(()->((android.widget.EditText)get(panel.get(),"resultSearch")).setText("review-fixture"));
            await(()->mainCondition(()->"review-fixture".equals(get(panel.get(),"resultQuery"))),
                    "result text filter applies before opening preview");
            main(()->{
                button(owner.get().content,"Select matching extras").performClick();
                button(owner.get().content,"Show selected").performClick();
                ListView list=(ListView)get(panel.get(),"files");
                check(list.getCount()==extras+1,"selected-only keeps the group and every eligible owned extra");
                list.setSelectionFromTop(6,-8);
            });
            await(()->mainCondition(()->{
                ListView list=(ListView)get(panel.get(),"files");
                return list.getFirstVisiblePosition()>=5&&list.getChildAt(0)!=null;
            }),"list reaches a noninitial scroll position");
            main(()->{
                ListView list=(ListView)get(panel.get(),"files");
                position[0]=list.getFirstVisiblePosition();position[1]=list.getChildAt(0).getTop();
                selected.set((CleanerSheet.Row)list.getAdapter().getItem(position[0]));
                View row=list.getAdapter().getView(position[0],null,list);
                check(byDescription(row,"Preview "+selected.get().entry.name)!=null,"row shows a separate Preview action");
                list.performItemClick(null,position[0],position[0]);
                detail.set((AppSheet)get(panel.get(),"secondary"));
                check(detail.get()!=null&&detail.get().isShowing(),"review detail stays mounted for the preview handoff");
            });

            ActivityMonitor monitor=addMonitor(FileViewerActivity.class.getName(),null,false);
            FileViewerActivity viewer;
            try{
                main(()->button(detail.get().content,"Preview file").performClick());
                viewer=(FileViewerActivity)monitor.waitForActivityWithTimeout(6500);
            }finally{removeMonitor(monitor);}
            check(viewer!=null,"detail button reaches the real built-in viewer");
            await(()->mainCondition(()->{
                Object shown=get(viewer,"shown");
                return Boolean.TRUE.equals(get(viewer,"cleanerReview"))&&shown!=null
                        &&get(shown,"text") instanceof PreviewText.Result
                        &&text.equals(((PreviewText.Result)get(shown,"text")).text);
            }),"viewer decodes real text in read-only review mode");
            main(()->{
                check(viewer.getIntent().getData()==null&&!viewer.getIntent().hasExtra(Intent.EXTRA_STREAM),
                        "internal preview uses no sharing URI");
                PreviewSession session=(PreviewSession)get(viewer,"session");
                check(session!=null&&!session.root&&session.entries.size()==1
                        &&session.entries.get(0).pathEquals(selected.get().entry.path()),"single ordinary reviewed path, no Root");
                check(!viewer.findViewById(R.id.preview_select).isShown()
                        &&!viewer.findViewById(R.id.preview_copy).isShown(),"file selection and transfer controls are not exposed");
            });
            sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
            await(()->mainCondition(()->get(host,"activeSheet")==owner.get()&&get(host,"cleanerPreviewOwner")==null),
                    "hardware Back returns to the original Cleaner instance");
            await(()->mainCondition(()->{
                ListView list=(ListView)get(panel.get(),"files");
                return list.getFirstVisiblePosition()==position[0]&&list.getChildAt(0)!=null
                        &&list.getChildAt(0).getTop()==position[1];
            }),"list anchor and exact pixel offset restore");
            main(()->{
                ListView list=(ListView)get(panel.get(),"files");
                check(get(panel.get(),"secondary")==detail.get()&&detail.get().isShowing(),"same file detail is visible first");
                check("review-fixture".equals(get(panel.get(),"resultQuery"))&&Boolean.TRUE.equals(get(panel.get(),"onlySelected"))
                        &&panel.get().duplicateReview.snapshot().size()==extras&&list.getCount()==extras+1
                        &&list.getAdapter().getItem(0) instanceof DuplicateReview.Group,
                        "text filter, selected-only view, group and selections survive Back");
                detail.get().dismiss();
            });
            await(()->mainCondition(()->get(panel.get(),"secondary")==null),"file detail dismisses before row Preview");
            ActivityMonitor directMonitor=addMonitor(FileViewerActivity.class.getName(),null,false);
            try{
                main(()->{
                    ListView list=(ListView)get(panel.get(),"files");
                    View action=byDescription(list.getChildAt(0),"Preview "+selected.get().entry.name);
                    check(action!=null&&action.isShown()&&action.performClick(),"visible result-row Preview opens directly");
                });
                Activity direct=directMonitor.waitForActivityWithTimeout(6500);
                check(direct instanceof FileViewerActivity,"row Preview reaches the same native viewer path");
                await(()->mainCondition(()->Boolean.TRUE.equals(get(direct,"cleanerReview"))&&get(direct,"shown")!=null),
                        "row preview finishes in read-only mode");
                sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK);
            }finally{removeMonitor(directMonitor);}
            await(()->mainCondition(()->{
                ListView list=(ListView)get(panel.get(),"files");
                return get(host,"cleanerPreviewOwner")==null&&get(panel.get(),"secondary")==null
                        &&list.getFirstVisiblePosition()==position[0]&&list.getChildAt(0)!=null
                        &&list.getChildAt(0).getTop()==position[1]&&panel.get().duplicateReview.selectedCount()==extras;
            }),"Back from a direct row returns to its list, exactly where the player opened it");

            java.nio.file.Path target=java.nio.file.Paths.get(selected.get().entry.path());
            check(Arrays.equals(bytes,java.nio.file.Files.readAllBytes(target)),"file is unchanged by preview");
            java.nio.file.Files.write(replacement,bytes);
            java.nio.file.Files.move(replacement,target,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            ActivityMonitor stale=addMonitor(FileViewerActivity.class.getName(),null,false);
            try{
                main(()->{
                    ListView list=(ListView)get(panel.get(),"files");
                    View row=list.getAdapter().getView(position[0],null,list);
                    View direct=byDescription(row,"Preview "+selected.get().entry.name);
                    check(direct!=null&&direct.performClick(),"same Preview action is tappable directly on its row");
                });
                await(()->mainCondition(()->get(panel.get(),"previewTask")==null),"stale-source check completes");
                check(stale.waitForActivityWithTimeout(500)==null,"same-content replacement is refused: identity no longer matches");
            }finally{removeMonitor(stale);}
            check(Arrays.equals(bytes,java.nio.file.Files.readAllBytes(target)),"stale preview also leaves the owned source intact");
        }finally{
            if(owner.get()!=null)main(()->{owner.get().dismiss();if(get(host,"activeSheet")==owner.get())set(host,"activeSheet",null);});
            for(java.nio.file.Path path:fixtures)java.nio.file.Files.deleteIfExists(path);
            java.nio.file.Files.deleteIfExists(replacement);
            java.nio.file.Files.deleteIfExists(vault);java.nio.file.Files.deleteIfExists(scratch);
        }
    }

    private interface CheckedCondition {boolean matches()throws Exception;}
    private boolean mainCondition(CheckedCondition condition){
        AtomicBoolean result=new AtomicBoolean();
        try{main(()->result.set(condition.matches()));}
        catch(Exception unable){throw new AssertionError(unable);}
        return result.get();
    }
    private static void set(Object owner,String name,Object value)throws Exception{
        java.lang.reflect.Field field=owner.getClass().getDeclaredField(name);
        field.setAccessible(true);field.set(owner,value);
    }

    private void verifySidebar(Activity host)throws Exception {
        for(String[] shortcut:new String[][]{{"Cleaner","Likely junk"},{"Duplicate finder","Exact duplicates"}}){
            main(()->{
                host.findViewById(R.id.browse_locations).performClick();
                StorageDrawer drawer=(StorageDrawer)get(host,"storageDrawer");
                View route=drawer==null?null:drawer.findAction(shortcut[0]);
                check(route!=null&&route.performClick(),"sidebar offers "+shortcut[0]);
            });
            main(()->{
                AppSheet panel=(AppSheet)get(host,"activeSheet");
                View mode=panel==null?null:byDescription(panel.content,"Scan type: "+shortcut[1]);
                check(panel!=null&&panel.isShowing()&&mode instanceof Button&&mode.isSelected(),
                        shortcut[0]+" directly opens its matching scan category");
                check(find(panel.content,"Scope")!=null&&find(panel.content,"Filters")!=null
                        &&find(panel.content,"Backups")==null&&find(panel.content,"Archives")==null,
                        "review categories are separate and default controls remain visible");
                check(find(panel.getWindow().getDecorView(),shortcut[0])!=null
                        &&(byDescription(panel.getWindow().getDecorView(),"Anything’s thumbnail cache")!=null)
                                =="Cleaner".equals(shortcut[0]),"the shortcut has its own title and only Cleaner puts Cache in the header");
                check(button(panel.actions,"Scan storage").getLayoutParams().width==ViewGroup.LayoutParams.WRAP_CONTENT,
                        "both entry points use the compact scan action");
                panel.dismiss();
            });
        }
    }

    private int readRows(CleanerSheet panel){
        AtomicInteger rows=new AtomicInteger();
        try{main(()->rows.set(((ListView)get(panel,"files")).getAdapter().getCount()));}
        catch(Exception failure){throw new AssertionError(failure);}
        return rows.get();
    }
    private static void choose(CleanerSheet panel,String path)throws Exception{
        java.lang.reflect.Method select=CleanerSheet.class.getDeclaredMethod("choose",String.class);
        select.setAccessible(true);select.invoke(panel,path);
    }
    private static Object get(Object owner,String name)throws Exception{
        java.lang.reflect.Field field=owner.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(owner);
    }
    private static View find(View view,String title){
        if(view instanceof TextView&&title.contentEquals(((TextView)view).getText()))return view;
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){
            View child=find(((ViewGroup)view).getChildAt(i),title);if(child!=null)return child;
        }
        return null;
    }
    private static View byDescription(View label,String description){
        if(description.equals(label.getContentDescription()))return label;
        if(label instanceof ViewGroup)for(int i=0;i<((ViewGroup)label).getChildCount();i++){
            View found=byDescription(((ViewGroup)label).getChildAt(i),description);if(found!=null)return found;
        }
        return null;
    }

    private static Button button(View view,String label){
        View result=find(view,label);
        if(!(result instanceof Button)){
            java.util.List<String> visible=new java.util.ArrayList<>();
            buttonLabels(view,visible);
            throw new AssertionError("Missing "+label+"; panel button labels: "+visible);
        }
        return (Button)result;
    }
    private static void buttonLabels(View view,java.util.List<String> out){
        if(out.size()>=16||view.getVisibility()!=View.VISIBLE)return;
        if(view instanceof Button&&((Button)view).getText().length()>0)out.add(((Button)view).getText().toString());
        if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++)
            buttonLabels(((ViewGroup)view).getChildAt(i),out);
    }
    private void await(BooleanSupplier condition,String label) {
        long deadline=SystemClock.elapsedRealtime()+6000;
        while(!condition.getAsBoolean()&&SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(25);
        check(condition.getAsBoolean(),label);
    }
    private void check(boolean pass,String label){if(!pass)throw new AssertionError(label);checks++;}
    private interface Checked {void run()throws Exception;}
    private void main(Checked callback)throws Exception{
        callbackFailure.set(null);
        runOnMainSync(()->{try{callback.run();}catch(Throwable failure){callbackFailure.set(failure);}});
        Throwable failure=callbackFailure.get();
        if(failure!=null)throw new RuntimeException(failure);
    }
}
