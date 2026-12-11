package dev.fastsearch.android;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Explicit system chooser whose only app-supplied input to the destination is the reviewed HTTPS URL. */
final class BrowserExternalLink {
    static final String CUSTOM_TAB_SESSION="android.support.customtabs.extra.SESSION";
    private static final String CUSTOM_TAB_SERVICE="android.support.customtabs.action.CustomTabsService";

    private BrowserExternalLink(){}
    static Intent chooser(String reviewedUrl){
        // Android's HTTPS intent filters are case-sensitive; never silently rewrite a reviewed URI.
        if(reviewedUrl==null||!reviewedUrl.startsWith("https://")
                ||BrowserRules.browsingHttps(reviewedUrl)==null)return null;
        Intent target=new Intent(Intent.ACTION_VIEW,Uri.parse(reviewedUrl)).addCategory(Intent.CATEGORY_BROWSABLE);
        return Intent.createChooser(target,"Open HTTPS link");
    }

    static String signInAddress(String reviewedUrl){
        if(reviewedUrl==null||!reviewedUrl.startsWith("https://")
                ||BrowserRules.browsingHttps(reviewedUrl)==null)return null;
        // Start sign-in anew in the chosen browser. Never pass a query or fragment from an embedded browser session.
        int boundary=reviewedUrl.length();
        int query=reviewedUrl.indexOf('?');
        int fragment=reviewedUrl.indexOf('#');
        if(query>=0)boundary=query;
        if(fragment>=0)boundary=Math.min(boundary,fragment);
        return reviewedUrl.substring(0,boundary);
    }

    static List<ResolveInfo> signInBrowsers(Context context,String reviewedUrl){
        List<ResolveInfo> browsers=new ArrayList<>();
        String address=signInAddress(reviewedUrl);
        if(address==null)return browsers;
        PackageManager manager=context.getPackageManager();
        Set<String> seen=new LinkedHashSet<>();
        Intent page=new Intent(Intent.ACTION_VIEW,Uri.parse("https://browser-handoff.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE);
        // The user can choose an installed browser even when Android has another default browser.
        int flags=PackageManager.MATCH_DEFAULT_ONLY|PackageManager.MATCH_ALL|PackageManager.GET_RESOLVED_FILTER;
        for(ResolveInfo candidate:manager.queryIntentActivities(page,flags)){
            if(candidate.activityInfo==null||!candidate.activityInfo.exported||candidate.filter==null||candidate.filter.countDataAuthorities()!=0)continue;
            String provider=candidate.activityInfo.packageName;
            if(provider.equals(context.getPackageName())||!seen.add(provider))continue;
            Intent service=new Intent(CUSTOM_TAB_SERVICE).setPackage(provider);
            ResolveInfo tab=manager.resolveService(service,0);
            if(tab!=null&&tab.serviceInfo!=null&&tab.serviceInfo.exported)browsers.add(candidate);
        }
        return browsers;
    }

    static Intent signInTab(String reviewedUrl,String provider){
        String address=signInAddress(reviewedUrl);
        if(address==null||provider==null||provider.isEmpty())return null;
        Bundle extras=new Bundle();
        // AndroidX CustomTabsIntent defines this public protocol, with a null binder for an unbound session.
        extras.putBinder(CUSTOM_TAB_SESSION,null);
        return new Intent(Intent.ACTION_VIEW,Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(provider).putExtras(extras);
    }
}
