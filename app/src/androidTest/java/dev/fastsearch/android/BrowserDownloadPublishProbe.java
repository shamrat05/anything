package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Stock MediaStore publication proof; only exact lab rows, no network or real downloads. */
public final class BrowserDownloadPublishProbe extends Instrumentation {
    private int checks;
    private boolean disposable;
    private final List<Uri> owned=new ArrayList<>();
    @Override public void onCreate(Bundle args){
        super.onCreate(args);disposable="true".equals(args.getString("emulatorShared"));start();
    }
    @Override public void onStart(){
        Context context=getTargetContext();Bundle result=new Bundle();File input=null;Throwable failure=null;
        try{
            require(disposable&&Build.VERSION.SDK_INT==35&&"ranchu".equals(Build.HARDWARE)
                    &&"Android/sdk_phone64_x86_64/emu64x:15/AE3A.240806.019/12368160:userdebug/test-keys".equals(Build.FINGERPRINT)
                    &&"com.callcraftstudio.anything.downloads.fresh".equals(context.getPackageName()),"disposable lab guard");
            String label="Anything-resume-fixture-"+UUID.randomUUID()+".bin";
            byte[] bytes=new byte[150*1024];new Random(119).nextBytes(bytes);
            byte[] alternate=bytes.clone();alternate[0]^=5;
            input=File.createTempFile("owned-download-fixture", ".bin",context.getCacheDir());Files.write(input.toPath(),bytes);
            Uri original,other;
            String first;
            try(BrowserDownloadDestination one=reserve(context,label)){
                original=one.uri();first=one.displayName();one.verifyCopy(input,bytes.length,()->{});
                require(one.publish(),"exact pending row returns a successful published receipt");
            }
            require(Arrays.equals(bytes,read(context,original,bytes.length)),"public receipt bytes match stage");
            Files.write(input.toPath(),alternate);
            try(BrowserDownloadDestination two=reserve(context,label)){
                other=two.uri();
                require(!other.equals(original),"stock Android gives a distinct collision row");
                two.verifyCopy(input,alternate.length,()->{});
                require(two.publish(),"second verified copy also publishes");
                require(!first.equals(two.displayName()),"stock Android gives the published collision a distinct name");
            }
            require(Arrays.equals(bytes,read(context,original,bytes.length))&&Arrays.equals(alternate,read(context,other,alternate.length)),
                    "publication collision did not overwrite original bytes");

            BrowserDownloadDestination.Location catalog=new BrowserDownloadDestination.Location("Anything folder fixture",true);
            String path=catalog.path("movie.mp4");
            require(path.equals("Download/Anything folder fixture/Videos/"),"catalog uses the final file type");
            require(catalog.path("test.tar.xz").equals("Download/Anything folder fixture/Archives/"),
                    "archive and video publication get separate folders");
            require(new BrowserDownloadDestination.Location("../outside",false).path("movie.mp4").equals("Download/"),
                    "saved folder cannot escape Downloads");
            try(BrowserDownloadDestination nested=BrowserDownloadDestination.reserve(context,label,"application/octet-stream",path)){
                Uri target=nested.uri();owned.add(target);
                nested.verifyCopy(input,alternate.length,()->{});
                require(nested.publish(),"nested file has a verified publication receipt");
                URI source=URI.create("https://example.org/anything-download-fixture.bin");
                nested.storeSource(context,source);
                String newName=label.replace(".bin","-renamed.bin");
                require(newName.equals(BrowserDownloadDestination.renamePublishedDownload(context,target,newName)),
                        "Android confirms the new finished download name");
                require(source.equals(BrowserDownloadDestination.sourceFor(context,target)),
                        "renaming preserves the original source link");
                require(BrowserDownloadDestination.canPreview(context,target),"nested file is available for preview");
                require(Arrays.equals(alternate,read(context,target,alternate.length)),"renamed file opens with the same bytes");
                require(BrowserDownloadDestination.hideFromQueue(context,target.toString())
                                &&BrowserDownloadDestination.hiddenFromQueue(context,target.toString()),"nested row is hidden");
                require(Arrays.equals(alternate,read(context,target,alternate.length)),"hiding the row preserves the nested file");
            }

            Uri canceled;
            try(BrowserDownloadDestination stopped=reserve(context,label+"-cancel")){
                canceled=stopped.uri();
                final int[] ticks={0};
                try{
                    stopped.verifyCopy(input,alternate.length,()->{
                        if(++ticks[0]>=3)throw new java.io.InterruptedIOException();
                    });
                    throw new AssertionError("Cancellation ignored");
                }catch(java.io.InterruptedIOException expected){checks++;}
            }
            try(ParcelFileDescriptor check=context.getContentResolver().openFileDescriptor(canceled,"r")){
                require(check==null,"canceled partial row cannot be read");
            }catch(java.io.FileNotFoundException gone){checks++;}

            Uri occupied;
            byte[] marker={42,17,33};
            try(BrowserDownloadDestination nonempty=reserve(context,label+"-occupied")){
                occupied=nonempty.uri();
                try(OutputStream out=context.getContentResolver().openOutputStream(occupied,"w")){out.write(marker);}
                try{nonempty.verifyCopy(input,alternate.length,()->{});throw new AssertionError("Occupied pending inode accepted");}
                catch(java.io.IOException expected){checks++;}
            }
            require(Arrays.equals(marker,read(context,occupied,marker.length)),"nonempty pending file never truncated or deleted by helper");
            require(Arrays.equals(alternate,Files.readAllBytes(input.toPath())),"stage was read only");
            testSpaceReservation(context);
            testShareFile(context,original,first,bytes);
            testWorkspaceBackup(context);
        }catch(Throwable error){failure=error;}
        finally{
            if(input!=null)input.delete();
            for(Uri item:owned)try{context.getContentResolver().delete(item,null,null);}catch(RuntimeException ignored){}
        }
        result.putInt("checks",checks);
        if(failure==null)result.putString("stream","PASS "+checks+" stock Android Downloads checks (no network)\n");
        else{
            java.io.StringWriter trace=new java.io.StringWriter();failure.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("stream","FAIL after "+checks+" Android Downloads checks\n"+trace);
        }
        finish(failure==null?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }
    private BrowserDownloadDestination reserve(Context context,String name)throws Exception{
        BrowserDownloadDestination result=BrowserDownloadDestination.reserve(context,name);owned.add(result.uri());return result;
    }

    private void testSpaceReservation(Context context)throws Exception{
        File staged=File.createTempFile("reserved-download-fixture", ".bin",context.getCacheDir());
        byte[] prefix={17,42,94};
        long expected=2*1024*1024;
        try{
            Files.write(staged.toPath(),prefix);
            try(ParcelFileDescriptor descriptor=ParcelFileDescriptor.open(staged,ParcelFileDescriptor.MODE_READ_WRITE)){
                require(NativeDiscovery.reserveFileSpace(descriptor.getFd(),expected)==0,"private staging storage is reserved");
                android.system.StructStat stat=android.system.Os.fstat(descriptor.getFileDescriptor());
                require(stat.st_blocks*512L>=expected&&stat.st_size==prefix.length,
                        "disk allocation does not count as downloaded data");
            }
            require(Arrays.equals(prefix,Files.readAllBytes(staged.toPath())),"preallocation preserves the saved prefix");
            try(ParcelFileDescriptor descriptor=ParcelFileDescriptor.open(staged,ParcelFileDescriptor.MODE_READ_ONLY)){
                require(NativeDiscovery.reserveFileSpace(descriptor.getFd(),expected)!=0,
                        "a failed allocation reports an error without changing bytes");
            }
            require(Arrays.equals(prefix,Files.readAllBytes(staged.toPath())),"allocation failure preserves staged bytes");
        }finally{Files.deleteIfExists(staged.toPath());}
    }

    private void testShareFile(Context context,Uri item,String name,byte[] bytes)throws Exception{
        Activity browser=startActivitySync(new Intent(context,BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        AtomicReference<Intent> chooser=new AtomicReference<>();
        ActivityMonitor monitor=new ActivityMonitor(){
            @Override public ActivityResult onStartActivity(Intent intent){
                if(!Intent.ACTION_CHOOSER.equals(intent.getAction()))return null;
                chooser.set(intent);
                return new ActivityResult(Activity.RESULT_CANCELED,null);
            }
        };
        addMonitor(monitor);
        try{
            clickWhenVisible("Downloads");
            clickWhenVisible("Download actions for "+name);
            clickWhenVisible("Share file");
            Intent outer=chooser.get();
            Intent payload=outer==null?null:outer.getParcelableExtra(Intent.EXTRA_INTENT);
            require(payload!=null&&Intent.ACTION_SEND.equals(payload.getAction())
                            &&item.equals(payload.getParcelableExtra(Intent.EXTRA_STREAM))
                            &&(payload.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0,
                    "Android sharing receives a read grant for the exact selected completed file");
            require(payload.getClipData()!=null&&item.equals(payload.getClipData().getItemAt(0).getUri())
                            &&Arrays.equals(bytes,read(context,item,bytes.length)),
                    "the shared URI still contains the original fixture bytes after a same-name collision");
        }finally{
            removeMonitor(monitor);
            runOnMainSync(browser::finish);
        }
    }

    private void clickWhenVisible(String label){
        long cutoff=SystemClock.uptimeMillis()+10000;
        do{
            AccessibilityNodeInfo root=getUiAutomation().getRootInActiveWindow();
            if(click(root,label)){
                waitForIdleSync();
                return;
            }
            SystemClock.sleep(150);
        }while(SystemClock.uptimeMillis()<cutoff);
        throw new AssertionError("Could not click "+label);
    }

    private static boolean click(AccessibilityNodeInfo node,String label){
        if(node==null)return false;
        if(node.isClickable()&&(label.contentEquals(String.valueOf(node.getText()))
                ||label.contentEquals(String.valueOf(node.getContentDescription()))))
            return node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        for(int i=0;i<node.getChildCount();i++)if(click(node.getChild(i),label))return true;
        return false;
    }

    private void testWorkspaceBackup(Context context)throws Exception{
        android.content.SharedPreferences source=context.getSharedPreferences("backup-fixture-source",Context.MODE_PRIVATE);
        android.content.SharedPreferences restored=context.getSharedPreferences("backup-fixture-destination",Context.MODE_PRIVATE);
        java.net.URI page=java.net.URI.create("https://example.com/files");
        java.net.URI pin=java.net.URI.create("https://example.org/");
        try{
            String wifiMode=BrowserDownloadService.WifiShortcut.COMPLETE_OR_FAILURE.name();
            source.edit().putString("folder","Test exports").putBoolean("catalog",true)
                    .putBoolean(BrowserDownloadDestination.RESERVE_SPACE,true)
                    .putBoolean(BrowserTransferConditions.CHARGER_OPTION,true)
                    .putBoolean(BrowserDownloadDestination.ANDROID_COMPATIBILITY,true)
                    .putString(BrowserDownloadService.WIFI_SHORTCUT,wifiMode).apply();
            String document=BrowserWorkspaceBackup.export(Arrays.asList(page),Arrays.asList(pin),source);
            BrowserWorkspaceBackup backup=BrowserWorkspaceBackup.parse(document);
            require(backup.bookmarks.equals(Arrays.asList(page))&&backup.pinned.equals(Arrays.asList(pin)),
                    "workspace backup restores exact bookmarks and pinned sites");
            require(BrowserWorkspaceBackup.merge(Arrays.asList(page),backup.bookmarks).equals(Arrays.asList(page)),
                    "backup merge preserves existing entries and deduplicates");
            backup.restoreOptions(restored);
            require(restored.getBoolean("catalog",false)&&"Test exports".equals(restored.getString("folder","")),
                    "validated options survive export and restore");
            require(restored.getBoolean(BrowserDownloadDestination.RESERVE_SPACE,false),
                    "the reservation preference survives export and restore");
            require(restored.getBoolean(BrowserTransferConditions.CHARGER_OPTION,false),
                    "the charger schedule survives export and restore");
            require(restored.getBoolean(BrowserDownloadDestination.ANDROID_COMPATIBILITY,false),
                    "the Android compatibility preference survives export and restore");
            require(wifiMode.equals(restored.getString(BrowserDownloadService.WIFI_SHORTCUT,null)),
                    "the Wi-Fi shortcut mode survives export and restore");
            org.json.JSONObject legacy=new org.json.JSONObject(document);
            legacy.getJSONObject("transferOptions").remove(BrowserDownloadService.WIFI_SHORTCUT);
            legacy.getJSONObject("transferOptions").remove(BrowserTransferConditions.CHARGER_OPTION);
            legacy.getJSONObject("transferOptions").remove(BrowserDownloadDestination.ANDROID_COMPATIBILITY);
            BrowserWorkspaceBackup.parse(legacy.toString()).restoreOptions(restored);
            require(wifiMode.equals(restored.getString(BrowserDownloadService.WIFI_SHORTCUT,null)),
                    "an older backup preserves the current Wi-Fi shortcut mode");
            require(restored.getBoolean(BrowserTransferConditions.CHARGER_OPTION,false),
                    "an older backup preserves the current charger schedule");
            require(restored.getBoolean(BrowserDownloadDestination.ANDROID_COMPATIBILITY,false),
                    "an older backup preserves the current download method");
            try{
                BrowserWorkspaceBackup.parse(document.replace(wifiMode,"INVALID"));
                throw new AssertionError("Unknown Wi-Fi shortcut mode accepted from backup");
            }catch(org.json.JSONException expected){checks++;}
            try{
                BrowserWorkspaceBackup.parse(document.replace("Test exports","../outside"));
                throw new AssertionError("Unsafe destination accepted from backup");
            }catch(org.json.JSONException expected){checks++;}
        }finally{source.edit().clear().apply();restored.edit().clear().apply();}
    }
    private static byte[] read(Context context,Uri item,int size)throws Exception{
        byte[] data=new byte[size];
        try(java.io.DataInputStream in=new java.io.DataInputStream(context.getContentResolver().openInputStream(item))){
            in.readFully(data);
            if(in.read()!=-1)throw new AssertionError("The published row contains extra bytes");
        }
        return data;
    }
    private void require(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
}
