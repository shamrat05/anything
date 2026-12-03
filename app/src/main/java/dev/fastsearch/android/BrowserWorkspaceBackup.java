package dev.fastsearch.android;

import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;

final class BrowserWorkspaceBackup {
    static final int MAX_BYTES=2*1024*1024;
    private static final String[] OPTIONS={"fastMode","catalog","removeCompleted","showDownloadResults","downloadResultWindow",
            "keepDownloadsAwake","downloadWifiLock","wifiOnlyTransfers","retryTransferConnections","restartNonResumable",
            "sharedSpeedLimit",BrowserDownloadDestination.RESERVE_SPACE,BrowserTransferConditions.CHARGER_OPTION,
            BrowserDownloadDestination.ANDROID_COMPATIBILITY};
    final List<URI> bookmarks,pinned;
    private final JSONObject transferOptions;

    private BrowserWorkspaceBackup(List<URI> bookmarks,List<URI> pinned,JSONObject options){
        this.bookmarks=bookmarks;this.pinned=pinned;transferOptions=options;
    }

    static String export(List<URI> bookmarks,List<URI> pinned,SharedPreferences settings)throws JSONException{
        JSONObject options=new JSONObject()
                .put("speedLimitKiB",settings.getInt("speedLimitKiB",0))
                .put(BrowserTransferConditions.BATTERY_OPTION,settings.getInt(BrowserTransferConditions.BATTERY_OPTION,0))
                .put(BrowserDownloadService.WIFI_SHORTCUT,settings.getString(BrowserDownloadService.WIFI_SHORTCUT,
                        BrowserDownloadService.WifiShortcut.OFF.name()))
                .put("folder",settings.getString("folder",""));
        for(String key:OPTIONS){
            boolean onByDefault=key.equals("fastMode")||key.equals("showDownloadResults");
            options.put(key,settings.getBoolean(key,onByDefault));
        }
        return new JSONObject().put("format","anything-browser-backup").put("version",1)
                .put("bookmarks",BrowserBookmarks.encode(bookmarks)).put("pinned",BrowserBookmarks.encode(pinned))
                .put("transferOptions",options).toString(2);
    }

    static BrowserWorkspaceBackup parse(String text)throws JSONException{
        JSONTokener source=new JSONTokener(text);
        Object value=source.nextValue();
        if(!(value instanceof JSONObject)||source.nextClean()!=0)throw invalid();
        JSONObject root=(JSONObject)value;
        if(!"anything-browser-backup".equals(root.opt("format"))||!Integer.valueOf(1).equals(root.opt("version")))
            throw invalid();
        Object bookmarks=root.opt("bookmarks"),pinned=root.opt("pinned"),choices=root.opt("transferOptions");
        if(!(bookmarks instanceof String)||!(pinned instanceof String)||!(choices instanceof JSONObject))throw invalid();
        JSONObject options=(JSONObject)choices;
        for(String key:OPTIONS)if(options.has(key)&&!(options.get(key) instanceof Boolean))throw invalid();
        if(options.has(BrowserDownloadService.WIFI_SHORTCUT)
                &&BrowserDownloadService.WifiShortcut.parse(options.opt(BrowserDownloadService.WIFI_SHORTCUT))==null)throw invalid();
        Object folder=options.opt("folder");
        if(!(folder instanceof String)||!folder.equals("")&&!BrowserRules.validDownloadName((String)folder))throw invalid();
        int speed=number(options,"speedLimitKiB",0,5120);
        boolean allowedSpeed=false;
        for(int choice:BrowserTransferRate.CHOICES_KIB)allowedSpeed|=choice==speed;
        if(!allowedSpeed)throw invalid();
        int threshold=number(options,BrowserTransferConditions.BATTERY_OPTION,0,30);
        if(threshold!=0&&threshold!=10&&threshold!=15&&threshold!=20&&threshold!=30)throw invalid();
        List<URI> pins=BrowserBookmarks.decode((String)pinned);
        for(URI pin:pins){
            String path=pin.getRawPath();
            if((!path.isEmpty()&&!path.equals("/"))||pin.getRawQuery()!=null||pin.getRawFragment()!=null)throw invalid();
        }
        return new BrowserWorkspaceBackup(BrowserBookmarks.decode((String)bookmarks),pins,options);
    }

    private static int number(JSONObject options,String key,int min,int max)throws JSONException{
        Object value=options.opt(key);
        if(!(value instanceof Integer)||(Integer)value<min||(Integer)value>max)throw invalid();
        return (Integer)value;
    }

    private static JSONException invalid(){
        return new JSONException("Invalid Anything browser backup.");
    }

    static List<URI> merge(List<URI> current,List<URI> restored){
        List<URI> combined=new ArrayList<>(current);
        combined.addAll(restored);
        return BrowserBookmarks.decode(BrowserBookmarks.encode(combined));
    }

    void restoreOptions(SharedPreferences settings)throws JSONException{
        SharedPreferences.Editor edit=settings.edit().putString("folder",transferOptions.getString("folder"))
                .putInt("speedLimitKiB",transferOptions.getInt("speedLimitKiB"))
                .putInt(BrowserTransferConditions.BATTERY_OPTION,transferOptions.getInt(BrowserTransferConditions.BATTERY_OPTION));
        for(String key:OPTIONS)if(transferOptions.has(key))edit.putBoolean(key,transferOptions.getBoolean(key));
        if(transferOptions.has(BrowserDownloadService.WIFI_SHORTCUT))
            edit.putString(BrowserDownloadService.WIFI_SHORTCUT,transferOptions.getString(BrowserDownloadService.WIFI_SHORTCUT));
        edit.apply();
    }
}
