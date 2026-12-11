package dev.fastsearch.android;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Request desktop presentation without inventing a Chromium version or widening requests. */
final class BrowserDesktopSite {
    private static final Pattern MOBILE_WEBVIEW=Pattern.compile(
            "^(Mozilla/5\\.0 )\\([^()]{1,250}\\)( AppleWebKit/[0-9.]+ \\(KHTML, like Gecko\\) )(?:Version/[0-9.]+ )?(Chrome/[0-9.]+)(?: Mobile)?( Safari/[0-9.]+)$");
    private BrowserDesktopSite(){}
    static String userAgent(String mobile){
        if(mobile==null||mobile.length()>512)return null;
        for(int i=0;i<mobile.length();i++)if(Character.isISOControl(mobile.charAt(i)))return null;
        Matcher match=MOBILE_WEBVIEW.matcher(mobile);
        if(!match.matches())return null;
        return match.group(1)+"(X11; Linux x86_64)"+match.group(2)+match.group(3)+match.group(4);
    }
}
