package dev.fastsearch.android;

import android.content.Context;
import android.view.ContextThemeWrapper;
import android.webkit.WebView;
import androidx.webkit.WebSettingsCompat;
import androidx.webkit.WebViewFeature;

/** Applies a color preference to each WebView without changing the browser's native theme. */
enum BrowserPageAppearance {
    FOLLOW_APP(R.string.browser_page_theme_follow_app),
    LIGHT(R.string.browser_workspace_theme_light),
    DARK(R.string.browser_workspace_theme_dark);

    static final String PREFERENCE="browserPageAppearance";
    final int label;

    BrowserPageAppearance(int label){this.label=label;}

    static BrowserPageAppearance fromPreference(String value){
        for(BrowserPageAppearance appearance:values()){
            if(appearance.name().equals(value))return appearance;
        }
        return FOLLOW_APP;
    }

    Context webContext(Context base,boolean appIsDark){
        return new ContextThemeWrapper(base,style(appIsDark));
    }

    void configure(WebView page){
        if(WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(page.getSettings(),this==DARK);
    }

    void update(WebView page,boolean appIsDark){
        // WebView reads isLightTheme from the view's context when refreshing its web preferences.
        page.getContext().getTheme().applyStyle(style(appIsDark),true);
        configure(page);
        page.dispatchConfigurationChanged(page.getResources().getConfiguration());
    }

    private int style(boolean appIsDark){
        return this==DARK||this==FOLLOW_APP&&appIsDark?R.style.BrowserPageDark:R.style.BrowserPageLight;
    }
}
