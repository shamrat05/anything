package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;

/** This setting applies to every full-size photo and video preview. */
final class ViewerAutoHideSettings {
    static final String TITLE="Auto-hide controls";
    private static final String[] OPTIONS={
            "After 3 seconds","After 5 seconds","After 10 seconds","After 30 seconds","Never"};

    static int delay(Activity activity){
        return ViewerAutoHidePolicy.delayMillis(prefs(activity)
                .getInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.DEFAULT_SECONDS));
    }

    static AlertDialog choose(Activity activity,Runnable changed){
        SharedPreferences prefs=prefs(activity);
        int selected=ViewerAutoHidePolicy.indexOf(prefs.getInt(ViewerAutoHidePolicy.PREFERENCE,
                ViewerAutoHidePolicy.DEFAULT_SECONDS));
        return new AlertDialog.Builder(activity).setTitle(TITLE)
                .setSingleChoiceItems(OPTIONS,selected,(dialog,which)->{
                    prefs.edit().putInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.choice(which)).apply();
                    dialog.dismiss();
                    if(changed!=null)changed.run();
                })
                .setNegativeButton("Cancel",null).show();
    }

    private static SharedPreferences prefs(Activity activity){return activity.getSharedPreferences("ui",0);}
    private ViewerAutoHideSettings(){}
}
