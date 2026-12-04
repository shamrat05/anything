package dev.fastsearch.android;

import com.google.re2j.Pattern;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/** Passive user-supplied rules for subresources and top-frame cosmetic hiding. */
final class BrowserAdFilter {
    static final int MAX_RULE_TEXT = 64 * 1024;
    private static final int MAX_COMPLEX_RULES = 512;
    private static final int MAX_EXPRESSION = 512;
    private static final String SEPARATOR = "(?:[^a-zA-Z0-9_%.-]|$)";
    private static final String[] DEFAULT_SELECTORS = {"[data-ad-slot]", "[data-ad-client]", "[aria-label=\"Advertisement\"]",
            "ins.adsbygoogle", "[id^=google_ads_iframe]", ".ad-banner", ".ad-slot", ".ad-popup", ".popunder-overlay"};
    private static final String DEFAULT_RULES = "doubleclick.net\ngooglesyndication.com\n"
            + "googleadservices.com\nadservice.google.com\namazon-adsystem.com\nadnxs.com\n"
            + "criteo.com\ncriteo.net\ntaboola.com\noutbrain.com\npopads.net\npopcash.net\n"
            + "exoclick.com\nexosrv.com\npropellerads.com\nadsterra.com\nadform.net";
    private final Set<String> blocked = new HashSet<>();
    private final Set<String> allowedHosts = new HashSet<>();
    private final Set<String> allowedPages = new TreeSet<>();
    private final List<NetworkRule> network = new ArrayList<>();
    private final List<CosmeticRule> cosmetics = new ArrayList<>();

    BrowserAdFilter(String customRules) {
        parse(DEFAULT_RULES);
        parse(customRules);
    }

    private void parse(String rules) {
        if (rules == null || rules.length() > MAX_RULE_TEXT) return;
        for (String raw : rules.split("[\r\n]+")) {
            String rule = clean(raw);
            if (rule.isEmpty() || rule.startsWith("!") || rule.startsWith("[")) continue;
            int allowHide = rule.indexOf("#@#");
            int hide = rule.indexOf("##");
            if (allowHide >= 0 || hide >= 0) {
                if (cosmetics.size() >= MAX_COMPLEX_RULES) continue;
                boolean exception = allowHide >= 0 && (hide < 0 || allowHide < hide);
                int marker = exception ? allowHide : hide;
                CosmeticRule cosmetic = CosmeticRule.parse(rule, marker, exception);
                if (cosmetic != null) cosmetics.add(cosmetic);
                continue;
            }
            if (rule.startsWith("#") || rule.contains("#?#") || rule.contains("#$#")
                    || rule.contains("#%#") || rule.contains("#@?#") || rule.contains("#@$#")
                    || rule.contains("#@%#")) continue;
            boolean exception = rule.startsWith("@@");
            String expression = exception ? rule.substring(2) : rule;
            String host = ruleHost(expression);
            if (host != null) {
                if (exception) {
                    allowedHosts.add(host);
                    allowedPages.add(host);
                } else blocked.add(host);
                continue;
            }
            if (exception) {
                host = documentException(expression);
                if (host != null) {
                    allowedPages.add(host);
                    continue;
                }
            }
            if (network.size() < MAX_COMPLEX_RULES) {
                NetworkRule request = NetworkRule.parse(expression, exception);
                if (request != null) network.add(request);
            }
        }
    }

    private static String clean(String raw) {
        return (raw.startsWith("\ufeff") ? raw.substring(1) : raw).trim();
    }

    private static String ruleHost(String rule){
        if(rule.isEmpty()||rule.startsWith("#")||rule.startsWith("!"))return null;
        if(rule.startsWith("||")&&rule.endsWith("^"))rule=rule.substring(2,rule.length()-1);
        else{
            int comment=rule.indexOf('#');
            if(comment>=0)rule=rule.substring(0,comment).trim();
            String[] fields=rule.split("\\s+");
            if(fields.length==2&&("0.0.0.0".equals(fields[0])||"127.0.0.1".equals(fields[0])
                    ||"::".equals(fields[0])||"::1".equals(fields[0])))rule=fields[1];
        }
        return validatedHost(rule);
    }

    private static String validatedHost(String value) {
        String rule = value.toLowerCase(Locale.ROOT);
        if(rule.length()>253||!rule.matches("[a-z0-9.-]+"))return null;
        URI address=BrowserRules.browsingHttps("https://"+rule);
        return address==null?null:address.getHost();
    }

    private static String documentException(String expression) {
        String rule = expression.toLowerCase(Locale.ROOT);
        return rule.startsWith("||") && rule.endsWith("^$document")
                ? validatedHost(rule.substring(2, rule.length() - "^$document".length())) : null;
    }

    Set<String> exceptions(){return new TreeSet<>(allowedPages);}

    static String removeException(String rules,String host){
        List<String> kept=new ArrayList<>();
        for(String raw:rules.split("\\R",-1)){
            String rule=clean(raw);
            if (!rule.startsWith("@@")) {
                kept.add(raw);
                continue;
            }
            String expression=rule.substring(2);
            if(!host.equals(ruleHost(expression))&&!host.equals(documentException(expression)))kept.add(raw);
        }
        return String.join("\n",kept);
    }

    boolean blocks(URI request, URI page) {
        if (request == null || request.getHost() == null || page == null || page.getHost() == null) return false;
        String host = request.getHost().toLowerCase(Locale.ROOT);
        String pageHost = page.getHost().toLowerCase(Locale.ROOT);
        if (matches(allowedPages, pageHost) || matches(allowedHosts, host)) return false;
        boolean denied = !host.equals(pageHost) && (matches(blocked, host)
                || (!BrowserRules.relatedSite(request,page) && adHostLabel(host)));
        if (network.isEmpty()) return denied;
        String url = request.toASCIIString();
        String path = request.getRawPath();
        String tail = (request.getPort() < 0 ? "" : ":" + request.getPort()) + (path == null ? "" : path)
                + (request.getRawQuery() == null ? "" : "?" + request.getRawQuery());
        for (NetworkRule rule : network) {
            if (!rule.matches(host, pageHost, url, tail)) continue;
            if (rule.exception) return false;
            denied = true;
        }
        return denied;
    }

    private static boolean adHostLabel(String host) {
        int dot = host.indexOf('.');
        if (dot < 1) return false;
        String firstLabel = host.substring(0, dot);
        return firstLabel.matches("ads[0-9]*|adserver[0-9]*|adserve[0-9]*|popunder[0-9]*|popupads[0-9]*");
    }

    String concealAdSlots(){return concealAdSlots("");}

    String concealAdSlots(String overlayFilter) {
        StringBuilder custom = new StringBuilder("[");
        for (CosmeticRule item : cosmetics) {
            if (custom.length() > 1) custom.append(',');
            custom.append('[').append(jsArray(item.scope.included)).append(',').append(jsArray(item.scope.excluded))
                    .append(',').append(jsString(item.selector)).append(',').append(item.exception).append(']');
        }
        custom.append(']');
        return "(()=>{if(window!==window.top)return;const host=location.hostname.toLowerCase();"
                + "const applies=site=>host===site||host.endsWith('.'+site);"
                + "if(" + jsArray(allowedPages) + ".some(applies))return;"
                + "const selectors=new Set(" + jsArray(Arrays.asList(DEFAULT_SELECTORS)) + ");const exceptions=new Set();"
                + "for(const [include,exclude,selector,allow] of " + custom + "){"
                + "if((include.length===0||include.some(applies))&&!exclude.some(applies))"
                + "(allow?exceptions:selectors).add(selector);}"
                + "const hide=()=>{const style=document.createElement('style');document.documentElement.append(style);"
                + "for(const selector of selectors){if(exceptions.has(selector))continue;"
                + "try{style.sheet.insertRule(selector+'{display:none!important}');}catch(_){}}};"
                + "if(document.documentElement)hide();else document.addEventListener('DOMContentLoaded',hide,{once:true});\n"
                + overlayFilter+"\n})();";
    }

    private static String jsString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String jsArray(Iterable<String> values) {
        List<String> quoted = new ArrayList<>();
        for (String value : values) quoted.add(jsString(value));
        return "[" + String.join(",", quoted) + "]";
    }

    private static final class Scope {
        final Set<String> included = new TreeSet<>();
        final Set<String> excluded = new TreeSet<>();

        static Scope parse(String raw, String delimiter) {
            Scope scope = new Scope();
            if (raw.isEmpty()) return scope;
            for (String entry : raw.split(delimiter, -1)) {
                String domain = entry.trim();
                boolean excluded = domain.startsWith("~");
                String host = validatedHost(excluded ? domain.substring(1) : domain);
                if (host == null) return null;
                (excluded ? scope.excluded : scope.included).add(host);
            }
            return scope;
        }

        boolean matchesPage(String host) {
            return (included.isEmpty() || matches(included, host)) && !matches(excluded, host);
        }
    }

    private static final class CosmeticRule {
        final Scope scope;
        final String selector;
        final boolean exception;

        CosmeticRule(Scope scope, String selector, boolean exception) {
            this.scope = scope;
            this.selector = selector;
            this.exception = exception;
        }

        static CosmeticRule parse(String line, int marker, boolean exception) {
            String selector = line.substring(marker + (exception ? 3 : 2)).trim();
            if (selector.isEmpty() || selector.length() > MAX_EXPRESSION || selector.startsWith("+js(")
                    || selector.startsWith("^") || selector.chars().anyMatch(c -> Character.isISOControl(c)
                    || c == 0x2028 || c == 0x2029 || "{};@\\".indexOf(c) >= 0)) return null;
            Scope scope = Scope.parse(line.substring(0, marker).trim(), ",");
            return scope == null ? null : new CosmeticRule(scope, selector, exception);
        }
    }

    private static final class NetworkRule {
        final Scope scope;
        final String host;
        final Pattern pattern;
        final boolean exception;

        NetworkRule(Scope scope, String host, Pattern pattern, boolean exception) {
            this.scope = scope;
            this.host = host;
            this.pattern = pattern;
            this.exception = exception;
        }

        static NetworkRule parse(String expression, boolean exception) {
            int optionStart = expression.indexOf('$');
            String raw = optionStart < 0 ? expression : expression.substring(0, optionStart);
            // This accepts passive URL patterns. Unsupported modifiers must not broaden the rule.
            if (raw.length() < 3 || raw.length() > MAX_EXPRESSION || raw.chars().anyMatch(c -> c < 33 || c > 126)
                    || (raw.startsWith("/") && raw.endsWith("/")) || raw.indexOf('#') >= 0) return null;
            Scope scope = new Scope();
            boolean hasScope = false, matchCase = false;
            if (optionStart >= 0) for (String part : expression.substring(optionStart + 1).split(",", -1)) {
                String option = part.toLowerCase(Locale.ROOT);
                if (option.equals("match-case") && !matchCase) matchCase = true;
                else if ((option.startsWith("domain=") || option.startsWith("from=")) && !hasScope) {
                    String domains = option.substring(option.indexOf('=') + 1);
                    scope = Scope.parse(domains, "\\|");
                    if (domains.isEmpty() || scope == null) return null;
                    hasScope = true;
                } else return null;
            }
            String domain = null;
            boolean start = raw.startsWith("|");
            if (raw.startsWith("||")) {
                int end = 2;
                while (end < raw.length() && "/^?:|".indexOf(raw.charAt(end)) < 0) end++;
                domain = validatedHost(raw.substring(2, end));
                if (domain == null) return null;
                raw = raw.substring(end);
            } else if (start) raw = raw.substring(1);
            boolean finish = raw.endsWith("|");
            if (finish) raw = raw.substring(0, raw.length() - 1);
            if (raw.indexOf('|') >= 0 || (domain == null && raw.chars().filter(c -> c != '*' && c != '^').count() < 3))
                return null;
            StringBuilder regex = new StringBuilder(start ? "^" : "");
            int literal = 0;
            for (int i = 0; i < raw.length(); i++) {
                char token = raw.charAt(i);
                if (token != '*' && token != '^') continue;
                regex.append(Pattern.quote(raw.substring(literal, i)));
                regex.append(token == '*' ? ".*" : SEPARATOR);
                literal = i + 1;
            }
            regex.append(Pattern.quote(raw.substring(literal)));
            if (finish) regex.append('$');
            return new NetworkRule(scope, domain, Pattern.compile(regex.toString(), matchCase ? 0 : Pattern.CASE_INSENSITIVE), exception);
        }

        boolean matches(String requestHost, String pageHost, String url, String tail) {
            if (!scope.matchesPage(pageHost)) return false;
            if (host == null) return pattern.matcher(url).find();
            return (requestHost.equals(host) || requestHost.endsWith("." + host)) && pattern.matcher(tail).find();
        }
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
