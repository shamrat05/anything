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


    private WidgetPinSheet(){}

    static AppSheet create(Activity activity,Consumer<AppSheet> closed){
        AppSheet sheet=new AppSheet(activity,activity.getString(R.string.menu_home_screen_widgets));
        AppWidgetManager manager=AppWidgetManager.getInstance(activity);
        TextView intro=sheet.text(activity.getString(R.string.widget_tools_pin_intro),14,sheet.theme.ink);
        intro.setPadding(0,0,0,sheet.dp(10));
        sheet.content.addView(intro);
        boolean supported=supported(manager);
        TextView status=sheet.text(supported?activity.getString(R.string.widget_pin_instructions):activity.getString(R.string.widget_pin_sheet_this_launcher_does_not_offer_in_app_widget, activity.getString(R.string.widget_pin_instructions)),13,sheet.theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.content.addView(status);
        if(supported){
            Button search=sheet.action(activity.getString(R.string.widget_pin_sheet_add_search),true,false,null);
            Button files=sheet.action(activity.getString(R.string.widget_pin_sheet_add_files),true,false,null);
            Button tools=sheet.action(activity.getString(R.string.widget_pin_sheet_add_tools),true,false,null);
            search.setOnClickListener(v->request(manager,activity,AnythingWidgetProvider.Search.class,status));
            files.setOnClickListener(v->request(manager,activity,AnythingWidgetProvider.Files.class,status));
            tools.setOnClickListener(v->request(manager,activity,WidgetToolsProvider.class,status));
        }else sheet.action(activity.getString(R.string.widget_pin_sheet_done),true,false,null);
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
                status.setText(activity.getString(R.string.release_widget_finish,activity.getString(R.string.widget_pin_instructions)));
                return;
            }
        }catch(RuntimeException unavailable){ /* The launcher may reject requests while locked or restricted. */ }
        status.setText(activity.getString(R.string.release_widget_rejected,activity.getString(R.string.widget_pin_instructions)));
    }
}
