package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Color;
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

    void configure(WebView page,UiTheme chrome){
        // Until the first page has drawn, a new tab looks like the app and does not flash white at night.
        page.setBackgroundColor(this==LIGHT?Color.WHITE:this==DARK?UiTheme.AMOLED_BLACK:chrome.surface);
        if(WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING))
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(page.getSettings(),this==DARK);
    }

    /**
     * The paper under a page that has drawn. Many sites set black text and leave the paper to the browser, so it is
     * white, as in other browsers. The engine itself makes it dark for a site with a dark design of its own;
     * apart from that only text that is being lightened may stand on black.
     */
    void paper(WebView page){
        page.setBackgroundColor(this==DARK&&WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)
                ?UiTheme.AMOLED_BLACK:Color.WHITE);
    }

    void update(WebView page,UiTheme chrome){
        // WebView reads isLightTheme from the view's context when refreshing its web preferences.
        page.getContext().getTheme().applyStyle(style(chrome.dark),true);
        configure(page,chrome);
        if(page.getUrl()!=null)paper(page);
        page.dispatchConfigurationChanged(page.getResources().getConfiguration());
    }

    private int style(boolean appIsDark){
        return this==DARK||this==FOLLOW_APP&&appIsDark?R.style.BrowserPageDark:R.style.BrowserPageLight;
    }
}
