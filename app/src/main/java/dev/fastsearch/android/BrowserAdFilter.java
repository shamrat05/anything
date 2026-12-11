package dev.fastsearch.android;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;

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
    private static final int MAX_DESTINATION_DOMAINS = 32;
    private static final int MAX_RAW_REGEX_RULES = 32;
    private static final int MAX_RAW_REGEX_LENGTH = 160;
    private static final int MAX_RAW_REGEX_URL = 8192;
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
    private final Set<String> noGenericHiding = new TreeSet<>();
    private final Set<String> noSpecificHiding = new TreeSet<>();
    private final List<NetworkRule> network = new ArrayList<>();
    private final List<CosmeticRule> cosmetics = new ArrayList<>();
    private int rawRegexRules;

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
                if (addCosmeticException(expression)) continue;
            }
            if (network.size() < MAX_COMPLEX_RULES) {
                NetworkRule request = NetworkRule.parse(expression, exception, rawRegexRules < MAX_RAW_REGEX_RULES);
                if (request != null) {
                    network.add(request);
                    if (request.rawRegex) rawRegexRules++;
                }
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

    private boolean addCosmeticException(String expression) {
        String lower = expression.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("||")) return false;
        String modifier;
        Set<String> targets;
        if (lower.endsWith("^$generichide")) {
            modifier = "^$generichide";
            targets = noGenericHiding;
        } else if (lower.endsWith("^$specifichide")) {
            modifier = "^$specifichide";
            targets = noSpecificHiding;
        } else {
            return false;
        }
        String host = validatedHost(lower.substring(2, lower.length() - modifier.length()));
        if (host == null) return false;
        if (targets.size() < MAX_COMPLEX_RULES) targets.add(host);
        return true;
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
                + "const generic=!" + jsArray(noGenericHiding) + ".some(applies);"
                + "const specific=!" + jsArray(noSpecificHiding) + ".some(applies);"
                + "const selectors=new Set(generic?" + jsArray(Arrays.asList(DEFAULT_SELECTORS)) + ":[]);"
                + "const exceptions=new Set();for(const [include,exclude,selector,allow] of " + custom + "){"
                + "if((include.length===0||include.some(applies))&&!exclude.some(applies))"
                + "if(allow||(include.length===0?generic:specific))(allow?exceptions:selectors).add(selector);}"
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
            return parse(raw, delimiter, 0);
        }

        static Scope parse(String raw, String delimiter, int limit) {
            Scope scope = new Scope();
            if (raw.isEmpty()) return scope;
            String[] entries = raw.split(delimiter, limit == 0 ? -1 : limit + 1);
            if (limit != 0 && entries.length > limit) return null;
            for (String entry : entries) {
                String domain = entry.trim();
                boolean excluded = domain.startsWith("~");
                String host = validatedHost(excluded ? domain.substring(1) : domain);
                if (host == null) return null;
                (excluded ? scope.excluded : scope.included).add(host);
            }
            return scope;
        }

        boolean matchesHost(String host) {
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
        private static final int AMBIGUOUS_RAW_END = -2;
        final Scope source, destination;
        final String host;
        final Pattern pattern;
        final boolean exception;
        final boolean rawRegex;

        NetworkRule(Scope source, Scope destination, String host, Pattern pattern,
                boolean exception, boolean rawRegex) {
            this.source = source;
            this.destination = destination;
            this.host = host;
            this.pattern = pattern;
            this.exception = exception;
            this.rawRegex = rawRegex;
        }

        static NetworkRule parse(String expression, boolean exception, boolean allowRawRegex) {
            int regexEnd = rawRegexEnd(expression);
            if (regexEnd == AMBIGUOUS_RAW_END || (regexEnd >= 0 && !allowRawRegex)) return null;
            int optionStart = regexEnd < 0 ? expression.indexOf('$') : regexEnd + 1;
            if (optionStart == expression.length()) optionStart = -1;
            String raw = optionStart < 0 ? expression : expression.substring(0, optionStart);
            // This accepts passive URL patterns. Unsupported modifiers must not broaden the rule.
            if (raw.length() < 3 || raw.length() > MAX_EXPRESSION || raw.chars().anyMatch(c -> c < 33 || c > 126)
                    || raw.indexOf('#') >= 0) return null;
            Scope source = new Scope(), destination = null;
            boolean hasSource = false, matchCase = false, hasDenyAllow = false;
            if (optionStart >= 0) for (String part : expression.substring(optionStart + 1).split(",", -1)) {
                String option = part.toLowerCase(Locale.ROOT);
                if (option.equals("match-case") && !matchCase) matchCase = true;
                else if ((option.startsWith("domain=") || option.startsWith("from=")) && !hasSource) {
                    String domains = option.substring(option.indexOf('=') + 1);
                    source = Scope.parse(domains, "\\|");
                    if (domains.isEmpty() || source == null) return null;
                    hasSource = true;
                } else if (option.startsWith("to=") && destination == null) {
                    // Passive destination scope: plain hostnames (including optional exclusions) only.
                    String domains = option.substring(3);
                    destination = Scope.parse(domains, "\\|", MAX_DESTINATION_DOMAINS);
                    if (domains.isEmpty() || destination == null) return null;
                } else if (option.startsWith("denyallow=") && destination == null && !exception) {
                    // Exempt these destinations from this blocking rule only. Never make a network allow rule.
                    Scope exempt = Scope.parse(option.substring("denyallow=".length()), "\\|", MAX_DESTINATION_DOMAINS);
                    if (exempt == null || exempt.included.isEmpty() || !exempt.excluded.isEmpty()) return null;
                    destination = new Scope();
                    destination.excluded.addAll(exempt.included);
                    hasDenyAllow = true;
                } else return null;
            }
            if (hasDenyAllow && source.included.isEmpty()) return null;
            int flags = matchCase ? 0 : Pattern.CASE_INSENSITIVE;
            if (regexEnd >= 0) {
                // Raw expressions must be explicitly scoped to at least one included site.
                String body = raw.substring(1, regexEnd);
                if (source.included.isEmpty() || !boundedRegex(body)) return null;
                try {
                    Pattern pattern = Pattern.compile(body, flags);
                    return pattern.matcher("").find() ? null : new NetworkRule(source, destination, null, pattern, exception, true);
                } catch (PatternSyntaxException unsupported) {
                    return null;
                }
            }
            // A slash-delimited candidate with an unsupported suffix is not a URL glob.
            if (raw.startsWith("/") && raw.endsWith("/")) return null;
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
            return new NetworkRule(source, destination, domain, Pattern.compile(regex.toString(), flags), exception, false);
        }

        private static int rawRegexEnd(String expression) {
            if (!expression.startsWith("/")) return -1;
            // A unique unescaped slash at the end or just before options is required.
            // Never re-interpret an unsupported option as more of the raw expression.
            int end = -1;
            boolean escaped = false;
            for (int i = 1; i < expression.length(); i++) {
                char character = expression.charAt(i);
                if (escaped) escaped = false;
                else if (character == '\\') escaped = true;
                else if (character == '/' && (i + 1 == expression.length() || expression.charAt(i + 1) == '$')) {
                    if (end >= 0) return AMBIGUOUS_RAW_END;
                    end = i;
                }
            }
            return end;
        }

        private static boolean boundedRegex(String body) {
            if (body.isEmpty() || body.length() > MAX_RAW_REGEX_LENGTH) return false;
            // RE2/J runs in linear time. Disallow counted repeats to bound compiled size as well.
            // Only common escapes and non-capturing groups are part of the supported subset.
            for (int i = 0; i < body.length(); i++) {
                char character = body.charAt(i);
                if (character == '\\') {
                    if (++i == body.length() || "dDwWsSbB\\/.*+?^$|()[]{}-".indexOf(body.charAt(i)) < 0) return false;
                } else if (character == '{' || character == '}' || (character == '(' && i + 1 < body.length()
                        && body.charAt(i + 1) == '?' && !body.startsWith("(?:", i))) return false;
            }
            return !body.contains("[[:");
        }

        boolean matches(String requestHost, String pageHost, String url, String tail) {
            if ((rawRegex && url.length() > MAX_RAW_REGEX_URL) || !source.matchesHost(pageHost)
                    || (destination != null && !destination.matchesHost(requestHost))) return false;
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
