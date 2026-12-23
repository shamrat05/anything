package dev.fastsearch.core;

import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fills in Anki's card templates: fields, conditions, cloze deletions and the usual filters. */
public final class AnkiTemplate {
    private static final Pattern RUBY = Pattern.compile(" ?([^ >]+?)\\[(.+?)\\]"), COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern CLOZE = Pattern.compile("\\{\\{c(\\d{1,3})::");

    /** @param cloze the number of the deletion this card asks for, or 0 when the note type is not a cloze type */
    public static String fill(String template, Map<String, String> fields, String front, int cloze, boolean answer) {
        StringBuilder out = new StringBuilder();
        part(COMMENT.matcher(template).replaceAll(""), 0, null, true, fields, front, cloze, answer, out, 0);
        return out.toString();
    }
    private static int part(String text, int at, String until, boolean shown, Map<String, String> fields, String front, int cloze, boolean answer, StringBuilder out, int depth) {
        while (at < text.length()) {
            int open = text.indexOf("{{", at);
            if (open < 0) { if (shown) out.append(text, at, text.length()); return text.length(); }
            if (shown) out.append(text, at, open);
            int close = text.indexOf("}}", open + 2);
            if (close < 0) { if (shown) out.append(text, open, text.length()); return text.length(); }
            String tag = text.substring(open + 2, close).trim();
            if (tag.startsWith("{")) { tag = tag.substring(1).trim(); if (close + 2 < text.length() && text.charAt(close + 2) == '}') close++; }
            at = close + 2;
            if (tag.isEmpty() || tag.charAt(0) == '!') continue;
            char mark = tag.charAt(0);
            String name = mark == '#' || mark == '^' || mark == '/' ? tag.substring(1).trim() : tag;
            if (mark == '/') { if (name.equals(until)) return at; continue; }
            if (mark == '#' || mark == '^') {
                boolean there = name.matches("c\\d+") ? name.equals("c" + cloze) : !blank(fields.get(name));
                if (depth > 40) return text.length();
                at = part(text, at, name, shown && there == (mark == '#'), fields, front, cloze, answer, out, depth + 1);
                continue;
            }
            if (shown) out.append(value(name, fields, front, cloze, answer));
        }
        return at;
    }
    private static String value(String tag, Map<String, String> fields, String front, int cloze, boolean answer) {
        if (tag.equals("FrontSide")) return front == null ? "" : front;
        String[] parts = tag.split(":");
        String name = parts[parts.length - 1].trim(), value = fields.get(name);
        if (value == null) { value = fields.get(tag); if (value == null) return ""; else return value; }
        for (int i = parts.length - 2; i >= 0; i--) {
            String filter = parts[i].trim();
            if (filter.equals("cloze")) value = cloze(value, Math.max(1, cloze), answer);
            else if (filter.equals("cloze-only")) value = only(value, Math.max(1, cloze));
            else if (filter.equals("text")) value = StudyHtml.text(value);
            else if (filter.equals("furigana")) value = RUBY.matcher(value.replace("&nbsp;", " ")).replaceAll("<ruby><rb>$1</rb><rt>$2</rt></ruby>");
            else if (filter.equals("kana")) value = RUBY.matcher(value.replace("&nbsp;", " ")).replaceAll("$2");
            else if (filter.equals("kanji")) value = RUBY.matcher(value.replace("&nbsp;", " ")).replaceAll("$1");
            else if (filter.equals("hint")) value = blank(value) ? "" : "<details class=\"hint\"><summary>" + name + "</summary>" + value + "</details>";
            // Answers are not typed here, so the question shows no box and the answer shows the right words.
            else if (filter.equals("type")) value = answer ? "<div id=\"typeans\">" + value + "</div>" : "";
            else if (filter.startsWith("tts")) value = "";
        }
        return value;
    }
    static boolean blank(String value) {
        return value == null || StudyHtml.text(value).trim().isEmpty() && !value.contains("<img") && !value.contains("[sound:");
    }

    /** The numbers of all deletions in a field. */
    public static TreeSet<Integer> numbers(String field) {
        TreeSet<Integer> found = new TreeSet<>();
        Matcher marks = CLOZE.matcher(field);
        while (marks.find()) { int number = Integer.parseInt(marks.group(1)); if (number > 0) found.add(number); }
        return found;
    }
    public static String cloze(String text, int asked, boolean answer) {
        StringBuilder out = new StringBuilder();
        cloze(text, 0, asked, answer, out, 0, false);
        return out.toString();
    }
    /** Deletions can sit inside each other. Returns the place after the closing braces. */
    private static int cloze(String text, int at, int asked, boolean answer, StringBuilder out, int depth, boolean inside) {
        Matcher mark = CLOZE.matcher(text);
        while (at < text.length()) {
            int open = mark.find(at) ? mark.start() : -1, close = inside ? text.indexOf("}}", at) : -1;
            if (inside && close >= 0 && (open < 0 || close < open)) { out.append(text, at, close); return close + 2; }
            if (open < 0 || depth > 20) { out.append(text, at, text.length()); return text.length(); }
            out.append(text, at, open);
            StringBuilder inner = new StringBuilder();
            int number = Integer.parseInt(mark.group(1));
            at = cloze(text, mark.end(), asked, answer, inner, depth + 1, true);
            String body = inner.toString(), hint = null;
            int cut = body.lastIndexOf("::");
            if (cut >= 0) { hint = body.substring(cut + 2); body = body.substring(0, cut); }
            if (number != asked) out.append("<span class=\"cloze-inactive\" data-ordinal=\"").append(number).append("\">").append(body).append("</span>");
            else if (answer) out.append("<span class=\"cloze\" data-ordinal=\"").append(number).append("\">").append(body).append("</span>");
            else out.append("<span class=\"cloze\" data-ordinal=\"").append(number).append("\">[").append(blank(hint) ? "..." : hint).append("]</span>");
        }
        return at;
    }
    private static String only(String text, int asked) {
        StringBuilder all = new StringBuilder();
        Matcher found = Pattern.compile("<span class=\"cloze\"[^>]*>(.*?)</span>", Pattern.DOTALL).matcher(cloze(text, asked, true));
        while (found.find()) { if (all.length() > 0) all.append(", "); all.append(found.group(1)); }
        return all.toString();
    }
    private AnkiTemplate() {}
}
