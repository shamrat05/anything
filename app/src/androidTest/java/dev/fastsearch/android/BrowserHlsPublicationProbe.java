package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Synthetic media only. Exercises the real Android job, video validation, and exact pending publisher. */
public final class BrowserHlsPublicationProbe extends Instrumentation {
    private static final URI PLAYLIST=URI.create("https://media.example.com/anything-fixture/media.m3u8");
    private static final String ASSETS="browser-hls-fixture/";
    private static final String[] FIELDS={MediaStore.MediaColumns._ID,MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.DISPLAY_NAME,MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING,MediaStore.MediaColumns.MIME_TYPE};
    private final List<Owned> exactFixtures=new ArrayList<>();
    private int checks;
    private boolean guard, recoverOldFixture;
    private Context app;
    private BrowserDownloadDestination.Location location;

    @Override public void onCreate(Bundle arguments){
        super.onCreate(arguments);
        guard=arguments!=null&&"synthetic-hls-publish-and-cancel".equals(arguments.getString("guard"));
        recoverOldFixture=arguments!=null&&"true".equals(arguments.getString("recoverOldFixture"));
        start();
    }

    @Override public void onStart(){
        Bundle result=new Bundle();
        Throwable failure=null;
        try{
            app=getTargetContext().getApplicationContext();
            String id=app.getPackageName();
            require(guard&&BuildConfig.DEBUG&&Build.VERSION.SDK_INT>=29
                    &&("com.callcraftstudio.anything.hlsspike.fresh".equals(id)
                    ||"com.callcraftstudio.anything.cleanerfollowup.fresh".equals(id)
                    ||"com.callcraftstudio.anything.followupvalidation.fresh".equals(id))
                    &&(id+".test").equals(getContext().getPackageName())
                    &&android.os.Process.myUid()==app.getApplicationInfo().uid,"isolated debug synthetic fixture guard");
            location=BrowserDownloadDestination.Location.current(app);
            byte[] playlist=asset("media.m3u8"), first=asset("clip00.ts"),second=asset("clip01.ts");
            byte[] expected=digest(new ByteArrayInputStream(concat(first,second)));
            if(recoverOldFixture)recoverPriorOwnedFixture(expected,first.length+second.length);
            BrowserHlsPlan.Playlist plan=BrowserHlsTransfer.inspect(PLAYLIST,
                    fixture(playlist,first,second),()->{});
            require(plan.segments.size()==2&&plan.durationUs==2_000_000,"fixture is a two-segment finite video");
            verifyPublication(plan,first,second,expected);
            verifyCancellation(plan,first,second);
            verifyScrambleRollback(plan,first,second);
            verifyCapturedPublication(playlist,first,second,expected,"signed.m3u8?sig=a%2Bb&v=3");
            verifyCapturedPublication(playlist,first,second,expected,"extensionless");
        }catch(Throwable error){failure=error;}
        finally{
            for(Owned item:exactFixtures){
                try{removeIfOurs(item);}
                catch(Exception cleanup){if(failure==null)failure=cleanup;else failure.addSuppressed(cleanup);}
            }
        }
        if(failure==null)result.putString("stream","PASS "+checks+" Android HLS synthetic publication, exact readback, and rollback checks (no HTTPS traffic)\n");
        else{
            java.io.StringWriter out=new java.io.StringWriter();failure.printStackTrace(new java.io.PrintWriter(out));
            result.putString("stream","FAIL after "+checks+" Android HLS synthetic publication checks\n"+out);
        }
        finish(failure==null?Activity.RESULT_OK:Activity.RESULT_CANCELED,result);
    }

    private void verifyCapturedPublication(byte[] playlist,byte[] first,byte[] second,byte[] expected,
            String entry)throws Exception{
        URI address=PLAYLIST.resolve(entry);
        URI firstSegment=PLAYLIST.resolve("segment-zero?sig=fixture%2B0");
        URI secondSegment=PLAYLIST.resolve("segment-one?sig=fixture%2B1");
        byte[] manifest=new String(playlist,StandardCharsets.UTF_8)
                .replace("clip00.ts","segment-zero?sig=fixture%2B0")
                .replace("clip01.ts","segment-one?sig=fixture%2B1").getBytes(StandardCharsets.UTF_8);
        BrowserHlsPlan.Playlist plan=BrowserHlsTransfer.inspect(address,
                fixture(address,manifest,firstSegment,first,secondSegment,second),()->{},true);
        require(address.equals(plan.uri)&&plan.captured&&plan.segments.size()==2,
                "MIME-identified playlist retains its original signed or extensionless address");
        require(firstSegment.equals(plan.segments.get(0).uri)&&secondSegment.equals(plan.segments.get(1).uri),
                "both exact segment queries survive manifest resolution");
        verifyPublication(plan,first,second,expected);
    }

    private void verifyPublication(BrowserHlsPlan.Playlist plan,byte[] first,byte[] second,byte[] expected)throws Exception{
        Owned fixture=new Owned();exactFixtures.add(fixture);
        BrowserHlsJob job=start(plan,fixture,first,second,fixture::remember);
        try{
            await(job);
            require(job.state()==BrowserHlsJob.State.COMPLETE&&job.completedSegments()==2
                    &&job.bytes()==first.length+second.length,"production job validated and published all fixture segments: "+job.message());
            Uri uri=fixture.item.get();
            require(uri!=null,"fixture captured exactly the owned pending Downloads URI");
            require(row(fixture)==0,"exact owned row is now a confirmed nonpending .ts video");
            try(InputStream content=app.getContentResolver().openInputStream(uri)){
                require(content!=null&&MessageDigest.isEqual(expected,digest(content)),"exact published SHA-256 equals source segment bytes");
            }
            require(isTransportVideo(fixture.reportedMime),
                    "MediaStore recognizes the verified transport-stream video; reported MIME="+fixture.reportedMime);
        }finally{job.cancel();}
    }

    private void verifyCancellation(BrowserHlsPlan.Playlist plan,byte[] first,byte[] second)throws Exception{
        Owned fixture=new Owned();exactFixtures.add(fixture);
        CountDownLatch pending=new CountDownLatch(1), release=new CountDownLatch(1);
        BrowserHlsJob job=start(plan,fixture,first,second,uri->{
            fixture.remember(uri);pending.countDown();
            try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException stop){Thread.currentThread().interrupt();}
        });
        try{
            require(pending.await(12,TimeUnit.SECONDS),"second job reached pinned pending row");
            require(row(fixture)==1,"fixture is pending and not published before copy");
            job.cancel();
        }finally{job.cancel();release.countDown();}
        await(job);
        require(job.state()==BrowserHlsJob.State.CANCELLED,"production job observed cancellation before final publication");
        require(row(fixture)==-1,"canceled worker removed only its exact pending row");
    }

    private void verifyScrambleRollback(BrowserHlsPlan.Playlist plan,byte[] first,byte[] second)throws Exception{
        Owned fixture=new Owned();exactFixtures.add(fixture);
        byte[] corrupted=second.clone();corrupted[3]=(byte)(corrupted[3]|0x80);
        BrowserHlsJob job=start(plan,fixture,first,corrupted,fixture::remember);
        try{
            await(job);
            require(job.state()==BrowserHlsJob.State.FAILED&&job.completedSegments()==1,"scrambled second segment refused after real first segment");
            require(fixture.item.get()==null,"incomplete stream never reserved or touched a public destination");
        }finally{job.cancel();}
    }

    private BrowserHlsJob start(BrowserHlsPlan.Playlist plan,Owned fixture,byte[] first,byte[] second,
            Consumer<Uri> observer) {
        BrowserHlsTransfer.Client transport=fixture(plan.uri,null,plan.segments.get(0).uri,first,
                plan.segments.get(1).uri,second);
        BrowserHlsJob job=BrowserHlsJob.syntheticFixture(app,plan,fixture.name,transport,observer);
        job.start();
        return job;
    }

    private void await(BrowserHlsJob job){
        long deadline=SystemClock.uptimeMillis()+15_000;
        while(!job.finished()&&SystemClock.uptimeMillis()<deadline)SystemClock.sleep(15);
        require(job.finished(),"job completed before fixture deadline: "+job.state());
    }

    private byte[] asset(String name)throws IOException{
        try(InputStream raw=getContext().getAssets().open(ASSETS+name)){
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            byte[] block=new byte[4096];
            for(int count;(count=raw.read(block))!=-1;){
                if(bytes.size()+count>128*1024)throw new IOException("Fixture asset size exceeds bound");
                bytes.write(block,0,count);
            }
            return bytes.toByteArray();
        }
    }

    private static BrowserHlsTransfer.Client fixture(byte[] playlist,byte[] first,byte[] second){
        return fixture(PLAYLIST,playlist,PLAYLIST.resolve("clip00.ts"),first,PLAYLIST.resolve("clip01.ts"),second);
    }

    private static BrowserHlsTransfer.Client fixture(URI index,byte[] playlist,URI segmentOne,byte[] first,
            URI segmentTwo,byte[] second){
        Map<URI,byte[]> allowed=new HashMap<>();
        if(playlist!=null)allowed.put(index,playlist);
        allowed.put(segmentOne,first);
        allowed.put(segmentTwo,second);
        return (uri,gate)->{
            gate.check();
            byte[] bytes=allowed.get(uri);
            if(bytes==null)throw new IOException("Fixture refuses all other addresses");
            Map<String,String> headers=new HashMap<>();
            headers.put("content-length",Integer.toString(bytes.length));
            headers.put("content-type",uri.equals(index)?"application/vnd.apple.mpegurl":"video/mp2t");
            ByteArrayInputStream stream=new ByteArrayInputStream(bytes);
            return new BrowserHlsTransfer.Response(new BrowserDownloadProtocol.Head(200,headers),stream,stream);
        };
    }

    private static byte[] digest(InputStream source)throws Exception{
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        byte[] buffer=new byte[4096];
        int total=0;
        for(int got;(got=source.read(buffer))!=-1;){
            total+=got;
            if(total>128*1024)throw new IOException("Unexpected fixture readback size");
            sha.update(buffer,0,got);
        }
        return sha.digest();
    }

    private static byte[] concat(byte[] one,byte[] two)throws IOException{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        bytes.write(one);bytes.write(two);return bytes.toByteArray();
    }

    @SuppressWarnings("deprecation")
    private int row(Owned fixture)throws IOException{
        Uri item=fixture.item.get();
        if(item==null)return -1;
        Uri collection=MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        long id;
        try{id=ContentUris.parseId(item);}catch(IllegalArgumentException unexpected){throw new IOException(unexpected);}
        if(id<=0||!ContentUris.withAppendedId(collection,id).equals(item))throw new IOException("Unexpected fixture route");
        ContentResolver provider=app.getContentResolver();
        Cursor response;
        if(Build.VERSION.SDK_INT>=30){
            Bundle args=new Bundle();args.putInt(MediaStore.QUERY_ARG_MATCH_PENDING,MediaStore.MATCH_INCLUDE);
            response=provider.query(item,FIELDS,args,null);
        }else response=provider.query(MediaStore.setIncludePending(item),FIELDS,null,null,null);
        try(Cursor row=response){
            if(row==null)throw new IOException("Fixture provider query unavailable");
            if(!row.moveToFirst())return -1;
            int pending=row.getInt(4);
            boolean idMatches=row.getLong(0)==id, ownerMatches=app.getPackageName().equals(row.getString(1));
            String actualName=row.getString(2),mime=row.getString(5);
            boolean nameMatches=fixture.name.equals(actualName);
            boolean pathMatches=location.path(fixture.name).equals(row.getString(3));
            boolean pendingValid=!row.isNull(4)&&pending>=0&&pending<=1, singular=!row.moveToNext();
            if(!idMatches||!ownerMatches||!nameMatches||!pathMatches||!pendingValid||!singular)
                throw new IOException("Synthetic fixture identity mismatch: id="+idMatches+", owner="+ownerMatches
                        +", exactName="+nameMatches+", downloadDirectory="+pathMatches+", pending="+pendingValid
                        +", singleRow="+singular+", reportedMime="+(ownerMatches?mime:"withheld"));
            fixture.reportedMime=mime==null?"not reported":mime;
            return pending;
        }
    }

    /** Explicit recovery for at most one earlier failed test row, not a device-file scan. */
    private void recoverPriorOwnedFixture(byte[] expected,long expectedBytes)throws Exception{
        String id=app.getPackageName();
        require("com.callcraftstudio.anything.followupvalidation.fresh".equals(id),"exact recovery package");
        Uri collection=MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentResolver resolver=app.getContentResolver();
        String[] fields={MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.OWNER_PACKAGE_NAME,MediaStore.MediaColumns.RELATIVE_PATH,MediaStore.MediaColumns.SIZE};
        String where=fields[2]+"=? AND "+fields[3]+"=? AND "+fields[1]+" LIKE ? AND "+fields[4]+"=?";
        Uri match=null;String exactName=null;
        try(Cursor rows=resolver.query(collection,fields,where,
                new String[]{id,"Download/","Anything-HLS-fixture-%",Long.toString(expectedBytes)},null)){
            if(rows==null)throw new IOException("Synthetic recovery query unavailable");
            while(rows.moveToNext()){
                String name=rows.getString(1);
                if(name==null||!name.matches("Anything-HLS-fixture-[a-f0-9]{32}[.](ts([.]m2ts)?|m2ts|mts)"))continue;
                if(rows.getLong(0)<=0||!id.equals(rows.getString(2))||!"Download/".equals(rows.getString(3))
                        ||rows.getLong(4)!=expectedBytes||match!=null)throw new IOException("Synthetic recovery identity ambiguous");
                match=ContentUris.withAppendedId(collection,rows.getLong(0));exactName=name;
            }
        }
        if(match==null)return;
        try(InputStream stream=resolver.openInputStream(match)){
            require(stream!=null&&MessageDigest.isEqual(expected,digest(stream)),"old isolated fixture has the known exact generated bytes");
        }
        try(Cursor confirmed=resolver.query(match,fields,null,null,null)){
            require(confirmed!=null&&confirmed.moveToFirst()&&confirmed.getLong(0)==ContentUris.parseId(match)
                    &&exactName.equals(confirmed.getString(1))&&id.equals(confirmed.getString(2))
                    &&"Download/".equals(confirmed.getString(3))&&confirmed.getLong(4)==expectedBytes&&!confirmed.moveToNext(),
                    "old fixture exact owned URI unchanged immediately before removal");
        }
        require(resolver.delete(match,null,null)==1,"old test fixture cleaned by exact URI");
    }

    /** OEM providers may normalize the MIME of the published .ts; payload identity is checked independently. */
    private static boolean isTransportVideo(String mime){
        String spelling=mime==null?"":mime.toLowerCase(Locale.ROOT);
        return "video/mp2t".equals(spelling)||"video/mpeg".equals(spelling)||"video/mpeg2".equals(spelling)
                ||"video/mp2ts".equals(spelling);
    }

    private void removeIfOurs(Owned item)throws IOException{
        if(row(item)==-1)return;
        if(app.getContentResolver().delete(item.item.get(),null,null)!=1||row(item)!=-1)
            throw new IOException("The exact synthetic fixture could not be removed");
    }

    private static final class Owned {
        final AtomicReference<Uri> item=new AtomicReference<>();
        String reportedMime;
        final String name="Anything-HLS-fixture-"+UUID.randomUUID().toString().replace("-","")+".ts";
        void remember(Uri uri){item.compareAndSet(null,uri);}
    }

    private void require(boolean ok,String label){if(!ok)throw new AssertionError(label);checks++;}
}
