package dev.fastsearch.android;

import android.app.Activity;
import android.app.LocaleManager;
import android.os.Build;
import android.os.LocaleList;
import android.view.View;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import java.util.Locale;

/** Uses the system's per-app locale so both language pickers share the same setting. */
final class AppLanguage {
    private AppLanguage(){}

    private enum Choice{
        SYSTEM("",R.string.app_language_follow_system),
        ENGLISH("en-US",R.string.app_language_english),
        BANGLA("bn",R.string.app_language_bangla);

        final Locale locale;
        final int label;

        Choice(String tag,int label){this.locale=Locale.forLanguageTag(tag);this.label=label;}
    }

    static void show(Activity owner){
        if(Build.VERSION.SDK_INT<33)return;
        LocaleManager manager=owner.getSystemService(LocaleManager.class);
        if(manager==null)return;
        LocaleList current=manager.getApplicationLocales();
        String language=current.isEmpty()?"":current.get(0).getLanguage();
        AppSheet sheet=new AppSheet(owner,owner.getString(R.string.app_language_title));
        RadioGroup choices=new RadioGroup(owner);
        for(Choice value:Choice.values()){
            RadioButton choice=new RadioButton(owner);
            choice.setId(View.generateViewId());
            choice.setTag(value);
            choice.setText(value.label);
            choice.setTextColor(sheet.theme.ink);
            choice.setMinHeight(sheet.dp(48));
            choices.addView(choice,new RadioGroup.LayoutParams(-1,-2));
            if(value==Choice.SYSTEM||value.locale.getLanguage().equals(language))
                choices.check(choice.getId());
        }
        sheet.content.addView(choices);
        sheet.action(owner.getString(R.string.app_language_apply),true,false,()->{
            View selected=choices.findViewById(choices.getCheckedRadioButtonId());
            if(selected==null)return;
            Choice value=(Choice)selected.getTag();
            LocaleList next=value==Choice.SYSTEM?LocaleList.getEmptyLocaleList():new LocaleList(value.locale);
            if(!next.equals(current))manager.setApplicationLocales(next);
        });
        sheet.show();
    }
}
