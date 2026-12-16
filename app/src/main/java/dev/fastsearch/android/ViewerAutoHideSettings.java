package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;

/** This setting applies to every full-size photo and video preview. */
final class ViewerAutoHideSettings {
    static final String TITLE="Auto-hide controls";

    static int delay(Activity activity){
        return ViewerAutoHidePolicy.delayMillis(prefs(activity)
                .getInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.DEFAULT_SECONDS));
    }

    static AlertDialog choose(Activity activity,Runnable changed){
        SharedPreferences prefs=prefs(activity);
        int selected=ViewerAutoHidePolicy.indexOf(prefs.getInt(ViewerAutoHidePolicy.PREFERENCE,
                ViewerAutoHidePolicy.DEFAULT_SECONDS));
        return new AlertDialog.Builder(activity).setTitle(R.string.menu_auto_hide_controls)
                .setSingleChoiceItems(R.array.viewer_control_timeout,selected,(dialog,which)->{
                    prefs.edit().putInt(ViewerAutoHidePolicy.PREFERENCE,ViewerAutoHidePolicy.choice(which)).apply();
                    dialog.dismiss();
                    if(changed!=null)changed.run();
                })
                .setNegativeButton(activity.getString(R.string.viewer_auto_hide_settings_cancel),null).show();
    }

    private static SharedPreferences prefs(Activity activity){return activity.getSharedPreferences("ui",0);}
    private ViewerAutoHideSettings(){}
}
