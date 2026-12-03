package dev.fastsearch.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.Arrays;

/** Switches only launcher aliases, keeping MainActivity and the website shortcut target enabled. */
enum LauncherAppearance {
    ORIGINAL("DefaultLauncher",R.string.launcher_icon_original,R.mipmap.ic_launcher),
    GRAPHITE("GraphiteLauncher",R.string.launcher_icon_graphite,R.mipmap.ic_launcher_graphite);

    final int label;
    final int icon;
    private final String alias;

    LauncherAppearance(String alias,int label,int icon){
        this.alias=alias;
        this.label=label;
        this.icon=icon;
    }

    static LauncherAppearance current(Context context){
        PackageManager manager=context.getPackageManager();
        return manager.getComponentEnabledSetting(GRAPHITE.component(context))
                ==PackageManager.COMPONENT_ENABLED_STATE_ENABLED?GRAPHITE:ORIGINAL;
    }

    void activate(Context context){
        PackageManager manager=context.getPackageManager();
        ComponentName selected=component(context);
        ComponentName other=(this==ORIGINAL?GRAPHITE:ORIGINAL).component(context);
        int flags=PackageManager.DONT_KILL_APP;
        int enabled=PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        int disabled=PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        if(Build.VERSION.SDK_INT>=33){
            manager.setComponentEnabledSettings(Arrays.asList(
                    new PackageManager.ComponentEnabledSetting(selected,enabled,flags),
                    new PackageManager.ComponentEnabledSetting(other,disabled,flags)));
            return;
        }
        int previous=manager.getComponentEnabledSetting(selected);
        manager.setComponentEnabledSetting(selected,enabled,flags);
        try{
            manager.setComponentEnabledSetting(other,disabled,flags);
        }catch(RuntimeException failure){
            try{manager.setComponentEnabledSetting(selected,previous,flags);}
            catch(RuntimeException restoreFailure){failure.addSuppressed(restoreFailure);}
            throw failure;
        }
    }

    private ComponentName component(Context context){
        return new ComponentName(context,MainActivity.class.getPackage().getName()+"."+alias);
    }
}
