package dev.fastsearch.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

/** Normal launcher handoff only. Never forwards source, authority, a command or a result channel. */
final class TerminalHandoff {
    static final String TERMINAL_PACKAGE="com.termux";
    static final String LABEL="Open Termux";
    private TerminalHandoff(){}
    static ComponentName target(Context context){
        Intent launcher=new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(TERMINAL_PACKAGE);
        try{
            ResolveInfo found=context.getPackageManager().resolveActivity(launcher,0);
            ActivityInfo activity=found==null?null:found.activityInfo;
            if(activity==null||!activity.exported||!activity.enabled||activity.applicationInfo==null
                    ||!activity.applicationInfo.enabled||!TERMINAL_PACKAGE.equals(activity.packageName)
                    ||activity.name==null||activity.name.isEmpty())return null;
            return new ComponentName(activity.packageName,activity.name);
        }catch(RuntimeException blocked){return null;}
    }
    static Intent launchIntent(ComponentName exact){
        if(exact==null||!TERMINAL_PACKAGE.equals(exact.getPackageName())||exact.getClassName().isEmpty())return null;
        return Intent.makeMainActivity(exact).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }
}
