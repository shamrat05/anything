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

    // Read the same locale list Android uses, including newly imported languages.
    private static java.util.List<Locale> languages(Activity owner){
        java.util.List<Locale> result=new java.util.ArrayList<>();
        result.add(Locale.ROOT);
        try(android.content.res.XmlResourceParser xml=owner.getResources().getXml(R.xml.app_locales)){
            while(xml.next()!=org.xmlpull.v1.XmlPullParser.END_DOCUMENT){
                if(xml.getEventType()!=org.xmlpull.v1.XmlPullParser.START_TAG || !"locale".equals(xml.getName()))continue;
                String tag=xml.getAttributeValue("http://schemas.android.com/apk/res/android","name");
                if(tag!=null)result.add(Locale.forLanguageTag(tag));
            }
        }catch(java.io.IOException | org.xmlpull.v1.XmlPullParserException malformed){
            throw new IllegalStateException(malformed);
        }
        return result;
    }

    private static String label(Activity owner, Locale locale){
        switch(locale.toLanguageTag()){
            case "und": return owner.getString(R.string.app_language_follow_system);
            case "en-US": return owner.getString(R.string.app_language_english);
            case "bn": return owner.getString(R.string.app_language_bangla);
            default: return locale.getDisplayName(locale);
        }
    }

    static void show(Activity owner){
        if(Build.VERSION.SDK_INT<33)return;
        LocaleManager manager=owner.getSystemService(LocaleManager.class);
        if(manager==null)return;
        LocaleList current=manager.getApplicationLocales();
        String language=current.isEmpty()?"":current.get(0).toLanguageTag();
        AppSheet sheet=new AppSheet(owner,owner.getString(R.string.app_language_title));
        RadioGroup choices=new RadioGroup(owner);
        for(Locale value:languages(owner)){
            RadioButton choice=new Controls.Choice(owner);
            choice.setId(View.generateViewId());
            choice.setTag(value);
            choice.setText(label(owner,value));
            choice.setTextColor(sheet.theme.ink);
            choice.setMinHeight(sheet.dp(48));
            choices.addView(choice,new RadioGroup.LayoutParams(-1,-2));
            if(value.equals(Locale.ROOT)||value.toLanguageTag().equals(language))
                choices.check(choice.getId());
        }
        sheet.content.addView(choices);
        sheet.action(owner.getString(R.string.app_language_apply),true,false,()->{
            View selected=choices.findViewById(choices.getCheckedRadioButtonId());
            if(selected==null)return;
            Locale value=(Locale)selected.getTag();
            LocaleList next=value.equals(Locale.ROOT)?LocaleList.getEmptyLocaleList():new LocaleList(value);
            if(!next.equals(current))manager.setApplicationLocales(next);
        });
        sheet.show();
    }
}
