package dev.fastsearch.core;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Card text between HTML, which Anki stores, and plain words, which lists, search, the quiz and voices use. */
public final class StudyHtml {
    private static final Pattern HIDDEN = Pattern.compile("(?is)<(style|script)\\b.*?</\\1\\s*>|<!--.*?-->");
    private static final Pattern BREAK = Pattern.compile("(?i)<br\\s*/?>|</(?:div|p|li|tr|h[1-6]|blockquote|summary)\\s*>|<hr[^>]*>");
    private static final Pattern TAG = Pattern.compile("<[^>]*>"), ENTITY = Pattern.compile("&(#x?[0-9a-fA-F]{1,7}|[a-zA-Z]{2,8});");
    private static final Pattern IMAGE = Pattern.compile("(?i)<img\\b[^>]*?\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))[^>]*>");
    public static final Pattern SOUND = Pattern.compile("\\[sound:([^\\]]+)\\]");
    private static final Pattern FILE = Pattern.compile("(?i)\\b(?:src|data)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))|url\\(\\s*[\"']?([^\"')]+)[\"']?\\s*\\)|\\[sound:([^\\]]+)\\]");

    public static String text(String html) {
        if (html == null) return "";
        if (html.indexOf('<') < 0 && html.indexOf('&') < 0 && html.indexOf('[') < 0) return html;
        String text = HIDDEN.matcher(html).replaceAll("");
        text = SOUND.matcher(text).replaceAll("");
        text = text.replaceAll("[\\r\\n]+", " ");
        text = TAG.matcher(BREAK.matcher(text).replaceAll("\n")).replaceAll("");
        text = plain(text);
        return text.replace('\u00a0', ' ').replaceAll("[ \\t]+", " ").replaceAll(" ?\\n[ \\n]*", "\n").trim();
    }
    /** Like {@link #text}, but a card of only a picture or a sound still says which one. */
    public static String words(String html) {
        String text = text(html);
        if (!text.isEmpty()) return text;
        StringBuilder names = new StringBuilder();
        for (String file : files(html)) { if (names.length() > 0) names.append(", "); names.append(file); }
        return names.toString();
    }
    private static String plain(String text) {
        if (text.indexOf('&') < 0) return text;
        Matcher marks = ENTITY.matcher(text);
        StringBuffer out = new StringBuffer();
        while (marks.find()) {
            String name = marks.group(1), value = null;
            if (name.charAt(0) == '#') {
                try {
                    int code = name.charAt(1) == 'x' || name.charAt(1) == 'X' ? Integer.parseInt(name.substring(2), 16) : Integer.parseInt(name.substring(1));
                    if (Character.isValidCodePoint(code) && code >= 32 && !(code >= 0xD800 && code <= 0xDFFF)) value = new String(Character.toChars(code));
                } catch (NumberFormatException odd) { /* Shown as it is. */ }
            } else switch (name) {
                case "amp": value = "&"; break; case "lt": value = "<"; break; case "gt": value = ">"; break;
                case "quot": value = "\""; break; case "apos": value = "'"; break; case "nbsp": value = " "; break;
                case "ndash": value = "\u2013"; break; case "mdash": value = "\u2014"; break; case "hellip": value = "\u2026"; break;
                case "rarr": value = "\u2192"; break; case "larr": value = "\u2190"; break; case "deg": value = "\u00b0"; break;
                case "times": value = "\u00d7"; break; case "middot": value = "\u00b7"; break; case "bull": value = "\u2022"; break;
                default: break;
            }
            marks.appendReplacement(out, Matcher.quoteReplacement(value == null ? marks.group() : value));
        }
        return marks.appendTail(out).toString();
    }
    public static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r\n", "\n").replace("\n", "<br>");
    }
    /** Names of the pictures, sounds and fonts that some HTML or CSS uses; web addresses are left out. */
    public static Set<String> files(String html) {
        Set<String> names = new LinkedHashSet<>();
        if (html == null) return names;
        Matcher found = FILE.matcher(html);
        while (found.find()) {
            String name = null;
            for (int i = 1; i <= 5 && name == null; i++) name = found.group(i);
            boolean sound = found.group(5) != null;
            name = plain(name).trim();
            if (!sound) name = decoded(name);
            if (!name.isEmpty() && !name.matches("(?i)[a-z][a-z0-9+.-]*:.*") && !name.startsWith("//") && !name.contains("/") && !name.contains("\\")) names.add(name);
        }
        return names;
    }
    private static String decoded(String name) {
        if (name.indexOf('%') < 0) return name;
        try { return java.net.URLDecoder.decode(name.replace("+", "%2B"), "UTF-8"); }
        catch (java.io.UnsupportedEncodingException | IllegalArgumentException odd) { return name; }
    }
    public static boolean pictures(String html) { return IMAGE.matcher(html).find(); }
    private StudyHtml() {}
}
