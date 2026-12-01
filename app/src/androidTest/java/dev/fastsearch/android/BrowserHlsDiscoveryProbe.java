package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

public final class BrowserHlsDiscoveryProbe extends Instrumentation {
    private static final String PKG="com.callcraftstudio.anything.hlsspike.fresh";
    private static final String COMBINED="com.callcraftstudio.anything.followupvalidation.fresh";
    private static final String TARGET="https://example.com/hls-offline-test";
    private boolean allowed;
    private Activity browser;
    private int checks;

    @Override public void onCreate(Bundle arguments){
        super.onCreate(arguments);
        allowed=arguments!=null&&"synthetic-hls-dom-and-cancel".equals(arguments.getString("guard"));
        start();
    }

    @Override public void onStart(){
        Bundle result=new Bundle();
        try{
            Context context=getTargetContext();
            String tested=context.getPackageName();
            require(allowed&&BuildConfig.DEBUG&&Build.VERSION.SDK_INT>=29&&(PKG.equals(tested)||COMBINED.equals(tested))
                    &&(tested+".test").equals(getContext().getPackageName()),"isolated debug fixture");
            browser=startActivitySync(new Intent(context,BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            runOnMainSync(()->{
                WebView web=(WebView)value("web");
                web.getSettings().setBlockNetworkLoads(true);
                web.loadDataWithBaseURL(TARGET,"<!doctype html><meta name='viewport' content='width=device-width'>"
                        +"<a href='/fixture-public.m3u8' download>Public video</a>"
                        +"<a href='/fixture-secret.m3u8?token=hidden' download>Private link</a>"
                        +"<video controls controlslist='nodownload' preload='none' src='/fixture-optout.m3u8'></video>"
                        +"<span hidden><a href='/fixture-hidden.m3u8' download>Hidden</a></span>",
                        "text/html","UTF-8",TARGET);
            });
            await(()->{
                WebView web=(WebView)value("web");
                return TARGET.equals(web.getUrl())&&web.getProgress()==100&&value("hlsJob")==null;
            },"synthetic committed HLS fixture");
            runOnMainSync(()->{
                View menu=button(browser.getWindow().getDecorView(),"Page actions");
                require(menu!=null&&menu.performClick(),"open browser menu");
                AppSheet actions=(AppSheet)value("pagePicker");
                require(button(actions.getWindow().getDecorView(),"Video downloads").performClick(),"open Video downloads");
            });
            await(()->value("mediaPicker")!=null,"direct video inspection completes locally");
            runOnMainSync(()->{
                AppSheet choices=(AppSheet)value("mediaPicker");
                require(button(choices.getWindow().getDecorView(),"Check HLS playlists").performClick(),
                        "HLS discovery is nested under existing Video downloads");
            });
            await(()->value("hlsSheet")!=null,"local document produced reviewed candidate list");
            runOnMainSync(()->{
                AppSheet list=(AppSheet)value("hlsSheet");
                View content=list.getWindow().getDecorView();
                require(button(content,"1. example.com · fixture-public.m3u8")!=null,"explicit public HLS link appears");
                require(!textContains(content,"fixture-secret")&&!textContains(content,"fixture-optout")
                        &&!textContains(content,"fixture-hidden"),"no protected, hidden, or opted-out candidate");
                require(value("hlsInspection")==null&&value("hlsJob")==null,"DOM discovery does not contact a playlist or start transfer");
                require(button(content,"Done").performClick(),"dismiss local-only list");
                try{
                    Method current=BrowserActivity.class.getDeclaredMethod("currentPage");
                    current.setAccessible(true);
                    Object page=current.invoke(browser);
                    BrowserHlsPlan.Playlist plan=BrowserHlsPlan.parseEntry(URI.create("https://example.com/fixture-public.m3u8"),
                            ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\nfixture-segment.ts\n#EXT-X-ENDLIST\n")
                                    .getBytes(StandardCharsets.UTF_8));
                    Method review=BrowserActivity.class.getDeclaredMethod("confirmHls",page.getClass(),
                            BrowserHlsPlan.Playlist.class,BrowserHlsPlan.Variant.class,
                            BrowserDownloadProtocol.PlaybackContext.class);
                    review.setAccessible(true);review.invoke(browser,page,plan,null,null);
                }catch(Exception error){throw new AssertionError(error);}
                AppSheet confirm=(AppSheet)value("hlsSheet");
                require(confirm!=null&&button(confirm.getWindow().getDecorView(),"Save video")!=null,
                        "saving video requires explicit confirmation");
                require(button(confirm.getWindow().getDecorView(),"Cancel").performClick()&&value("hlsJob")==null,
                        "cancel from final review never starts a transfer");
            });
            result.putString("stream","PASS "+checks+" guarded Android synthetic HLS discovery and cancellation checks.\n");
            finish(Activity.RESULT_OK,result);
        }catch(Throwable failure){
            java.io.StringWriter trace=new java.io.StringWriter();failure.printStackTrace(new java.io.PrintWriter(trace));
            result.putString("stream","FAIL after "+checks+" checks.\n"+trace);
            finish(Activity.RESULT_CANCELED,result);
        }finally{if(browser!=null)runOnMainSync(()->browser.finish());}
    }

    private void await(BooleanSupplier ready,String details){
        long end=SystemClock.uptimeMillis()+8000;
        java.util.concurrent.atomic.AtomicBoolean ok=new java.util.concurrent.atomic.AtomicBoolean();
        do{
            runOnMainSync(()->ok.set(ready.getAsBoolean()));
            if(ok.get()){require(true,details);return;}
            SystemClock.sleep(40);
        }while(SystemClock.uptimeMillis()<end);
        require(false,details);
    }
    private Object value(String field){
        try{Field ref=BrowserActivity.class.getDeclaredField(field);ref.setAccessible(true);return ref.get(browser);}
        catch(ReflectiveOperationException failure){throw new AssertionError(failure);}
    }
    private static View button(View root,String name){
        if(root==null)return null;
        if(root.isClickable()&&(name.contentEquals(root.getContentDescription()==null?"":root.getContentDescription())
                ||root instanceof TextView&&name.contentEquals(((TextView)root).getText())))return root;
        if(root instanceof ViewGroup){
            ViewGroup group=(ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++){View hit=button(group.getChildAt(i),name);if(hit!=null)return hit;}
        }
        return null;
    }
    private static boolean textContains(View root,String token){
        if(root instanceof TextView&&((TextView)root).getText().toString().contains(token))return true;
        if(root instanceof ViewGroup){
            ViewGroup group=(ViewGroup)root;
            for(int i=0;i<group.getChildCount();i++)if(textContains(group.getChildAt(i),token))return true;
        }
        return false;
    }
    private void require(boolean condition,String label){if(!condition)throw new AssertionError(label);checks++;}
}
