package dev.fastsearch.android;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import java.util.function.Consumer;

/** Requests the launcher's own confirmation only after the user chooses a widget. */
final class WidgetPinSheet {
    static final String TITLE="Home screen widgets";
    private static final String PICKER="On the home screen, touch and hold an empty space, then choose Widgets (or +). Look under Anything for Anything Search, Anything Files, or Anything Tools.";

    private WidgetPinSheet(){}

    static AppSheet create(Activity activity,Consumer<AppSheet> closed){
        AppSheet sheet=new AppSheet(activity,TITLE);
        AppWidgetManager manager=AppWidgetManager.getInstance(activity);
        TextView intro=sheet.text(activity.getString(R.string.widget_tools_pin_intro),14,sheet.theme.ink);
        intro.setPadding(0,0,0,sheet.dp(10));
        sheet.content.addView(intro);
        boolean supported=supported(manager);
        TextView status=sheet.text(supported?PICKER:"This launcher does not offer in-app widget pinning. "+PICKER,13,sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        if(supported){
            Button search=sheet.action("Add Search",true,false,null);
            Button files=sheet.action("Add Files",true,false,null);
            Button tools=sheet.action("Add Tools",true,false,null);
            search.setOnClickListener(v->request(manager,activity,AnythingWidgetProvider.Search.class,status));
            files.setOnClickListener(v->request(manager,activity,AnythingWidgetProvider.Files.class,status));
            tools.setOnClickListener(v->request(manager,activity,WidgetToolsProvider.class,status));
        }else sheet.action("Done",true,false,null);
        sheet.setOnDismissListener(dialog->{if(closed!=null)closed.accept(sheet);});
        return sheet;
    }

    private static boolean supported(AppWidgetManager manager){
        if(manager==null)return false;
        try{return manager.isRequestPinAppWidgetSupported();}
        catch(RuntimeException unavailable){return false;}
    }

    private static void request(AppWidgetManager manager,Activity activity,Class<?> provider,TextView status){
        try{
            if(!activity.isFinishing()&&!activity.isDestroyed()&&supported(manager)
                    &&manager.requestPinAppWidget(new ComponentName(activity,provider),null,null)){
                status.setText(activity.getString(R.string.release_widget_finish,PICKER));
                return;
            }
        }catch(RuntimeException unavailable){ /* The launcher may reject requests while locked or restricted. */ }
        status.setText(activity.getString(R.string.release_widget_rejected,PICKER));
    }
}
