package dev.fastsearch.android;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.TextView;
import java.io.File;
import java.util.Collections;

/** Launcher configuration protocol; the only way to change the folder is an explicit user choice. */
public final class WidgetToolsConfigureActivity extends Activity {
    private int id;
    private AppSheet panel;
    private FolderPathDialog chooser;
    private CheckBox capacity,studyCount;

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        Intent launch=getIntent();
        try{id=launch==null?AppWidgetManager.INVALID_APPWIDGET_ID:
                launch.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,AppWidgetManager.INVALID_APPWIDGET_ID);}
        catch(RuntimeException invalid){finish();return;}
        setResult(RESULT_CANCELED,new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id));
        if(launch==null||!AppWidgetManager.ACTION_APPWIDGET_CONFIGURE.equals(launch.getAction())
                ||launch.getData()!=null||launch.getClipData()!=null||!WidgetToolsProvider.owns(this,id)){
            finish();return;
        }
        panel=new AppSheet(this,getString(R.string.widget_tools_name));
        panel.setOnDismissListener(dialog->{if(!isFinishing())finish();});
        String root=WidgetToolsProvider.primary();
        String current=WidgetToolsProvider.folder(this,id);
        String label=WidgetFolderRules.allowed(root,current)&&!root.equals(current)?new File(current).getName():getString(R.string.widget_tools_config_internal);
        panel.content.addView(panel.text(getString(R.string.widget_tools_config_intro),14,panel.theme.ink));
        TextView selected=panel.text(getString(R.string.widget_tools_config_shortcut,label),13,panel.theme.muted);
        selected.setPadding(0,panel.dp(10),0,panel.dp(4));panel.content.addView(selected);
        capacity=new Controls.Tick(this);
        capacity.setMinHeight(panel.dp(48));
        capacity.setText(R.string.widget_tools_config_show_storage);capacity.setTextColor(panel.theme.ink);
        capacity.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                new int[]{panel.theme.accent,panel.theme.muted}));
        capacity.setChecked(saved==null?WidgetToolsProvider.showStorage(this,id):saved.getBoolean("showStorage"));
        panel.content.addView(capacity);
        panel.content.addView(panel.text(getString(R.string.widget_tools_config_storage_help),13,panel.theme.muted));
        studyCount=new Controls.Tick(this);
        studyCount.setMinHeight(panel.dp(48));
        studyCount.setText(R.string.widget_tools_config_show_study_count);studyCount.setTextColor(panel.theme.ink);
        studyCount.setButtonTintList(capacity.getButtonTintList());
        studyCount.setChecked(saved==null?WidgetToolsProvider.showStudyCount(this,id):saved.getBoolean("showStudyCount"));
        panel.content.addView(studyCount);
        panel.content.addView(panel.text(getString(R.string.widget_tools_config_study_help),13,panel.theme.muted));
        TextView error=panel.text("",13,panel.theme.muted);panel.content.addView(error);
        Button browse=panel.action(getString(R.string.widget_tools_config_choose),false,false,null);
        browse.setOnClickListener(v->{
            if(chooser!=null)return;
            chooser=new FolderPathDialog(this,FileIndex.get(this),getString(R.string.widget_tools_config_folder_title),current==null?root:current,
                    value->value,value->complete(value,error),()->chooser=null,Collections.singletonMap(root,getString(R.string.widget_tools_config_internal)),
                    value->WidgetFolderRules.allowed(root,value),false,false,false);
            chooser.show();
        });
        Button save=panel.action(getString(R.string.widget_tools_config_save),true,false,null);
        save.setOnClickListener(v->complete(WidgetFolderRules.allowed(root,current)?current:root,error));
        panel.show();
    }

    private void complete(String path,TextView error){
        if(!WidgetToolsProvider.owns(this,id)){finish();return;}
        if(!WidgetToolsProvider.save(this,id,path,capacity.isChecked(),studyCount.isChecked())){
            error.setText(R.string.widget_tools_config_error);return;
        }
        WidgetToolsProvider.publishConfiguration(this,AppWidgetManager.getInstance(this),id);
        setResult(RESULT_OK,new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id));finish();
    }

    @Override protected void onSaveInstanceState(Bundle out){
        super.onSaveInstanceState(out);
        if(capacity!=null)out.putBoolean("showStorage",capacity.isChecked());
        if(studyCount!=null)out.putBoolean("showStudyCount",studyCount.isChecked());
    }

    @Override protected void onDestroy(){
        if(chooser!=null)chooser.dismiss();
        if(panel!=null){panel.setOnDismissListener(null);panel.dismiss();}
        super.onDestroy();
    }
}
