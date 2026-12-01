package dev.fastsearch.android;

import java.net.URI;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Immutable host rules for subresource requests. Main-frame navigation stays under browser policy. */
final class BrowserAdFilter {
    static final int MAX_RULE_TEXT = 64 * 1024;
    private static final String DEFAULT_RULES = "doubleclick.net\ngooglesyndication.com\n"
            + "googleadservices.com\nadservice.google.com\namazon-adsystem.com\nadnxs.com\n"
            + "criteo.com\ncriteo.net\ntaboola.com\noutbrain.com\npopads.net\npopcash.net\n"
            + "exoclick.com\nexosrv.com\npropellerads.com\nadsterra.com\nadform.net";
    private final Set<String> blocked = new HashSet<>();
    private final Set<String> allowed = new HashSet<>();

    BrowserAdFilter(String customRules) {
        parse(DEFAULT_RULES);
        parse(customRules);
    }

    private void parse(String rules) {
        if (rules == null || rules.length() > MAX_RULE_TEXT) return;
        for (String raw : rules.split("[\r\n]+")) {
            String rule = raw.trim().toLowerCase(Locale.ROOT);
            boolean exception = rule.startsWith("@@");
            String host=ruleHost(exception?rule.substring(2):rule);
            if(host!=null)(exception?allowed:blocked).add(host);
        }
    }

    private static String ruleHost(String rule){
        if(rule.isEmpty()||rule.startsWith("#")||rule.startsWith("!"))return null;
        if(rule.startsWith("||")&&rule.endsWith("^"))rule=rule.substring(2,rule.length()-1);
        else{
            int comment=rule.indexOf('#');
            if(comment>=0)rule=rule.substring(0,comment).trim();
            String[] fields=rule.split("\\s+");
            if(fields.length==2&&("0.0.0.0".equals(fields[0])||"127.0.0.1".equals(fields[0])))rule=fields[1];
        }
        if(rule.length()>253||!rule.matches("[a-z0-9.-]+"))return null;
        URI address=BrowserRules.browsingHttps("https://"+rule);
        return address==null?null:address.getHost();
    }

    java.util.Set<String> exceptions(){return new java.util.TreeSet<>(allowed);}

    static String removeException(String rules,String host){
        java.util.List<String> kept=new java.util.ArrayList<>();
        for(String raw:rules.split("\\R",-1)){
            String rule=raw.trim().toLowerCase(Locale.ROOT);
            if(!rule.startsWith("@@")||!host.equals(ruleHost(rule.substring(2))))kept.add(raw);
        }
        return String.join("\n",kept);
    }

    boolean blocks(URI request, URI page) {
        if (request == null || page == null) return false;
        String host = request.getHost().toLowerCase(Locale.ROOT);
        String pageHost = page.getHost().toLowerCase(Locale.ROOT);
        return !host.equals(pageHost) && !matches(allowed, pageHost)
                && !matches(allowed, host) && (matches(blocked, host)
                || (!BrowserRules.relatedSite(request,page) && adHostLabel(host)));
    }

    private static boolean adHostLabel(String host) {
        String firstLabel = host.substring(0, host.indexOf('.'));
        return firstLabel.matches("ads[0-9]*|adserver[0-9]*|adserve[0-9]*|popunder[0-9]*|popupads[0-9]*");
    }

    String concealAdSlots(){return concealAdSlots("");}

    String concealAdSlots(String overlayFilter) {
        String exempt = allowed.isEmpty() ? "[]" : "[\"" + String.join("\",\"", allowed) + "\"]";
        return "(()=>{if(window!==window.top)return;const host=location.hostname.toLowerCase();"
                + "if(" + exempt + ".some(site=>host===site||host.endsWith('.'+site)))return;"
                + "const hide=()=>{const style=document.createElement('style');style.textContent="
                + "'[data-ad-slot],[data-ad-client],[aria-label=\"Advertisement\"],ins.adsbygoogle,"
                + "[id^=google_ads_iframe],.ad-banner,.ad-slot,.ad-popup,.popunder-overlay{display:none!important}';"
                + "document.documentElement.append(style);};"
                + "if(document.documentElement)hide();else document.addEventListener('DOMContentLoaded',hide,{once:true});\n"
                + overlayFilter+"\n})();";
    }

    private static boolean matches(Set<String> rules, String host) {
        for (int label = 0; label < host.length();) {
            if (rules.contains(host.substring(label))) return true;
            int next = host.indexOf('.', label);
            if (next < 0) break;
            label = next + 1;
        }
        return false;
    }
}
