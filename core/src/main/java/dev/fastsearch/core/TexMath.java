package dev.fastsearch.core;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Turns the formulas in card text into MathML, which Android's web view draws by itself, or into plain words for lists. */
public final class TexMath {
    private static final Pattern FORMULA = Pattern.compile("\\\\\\((.+?)\\\\\\)|\\\\\\[(.+?)\\\\\\]|\\[\\$\\](.+?)\\[/\\$\\]|\\[\\$\\$\\](.+?)\\[/\\$\\$\\]|\\[latex\\](.+?)\\[/latex\\]|<anki-mathjax([^>]*)>(.+?)</anki-mathjax>", Pattern.DOTALL);
    private static final Map<String, String> SIGNS = new HashMap<>(), LETTERS = new HashMap<>(), LARGE = new HashMap<>(), ACCENTS = new HashMap<>();
    private static void put(Map<String, String> map, String pairs) { String[] all = pairs.trim().split("\\s+"); for (int i = 0; i + 1 < all.length; i += 2) map.put(all[i], all[i + 1]); }
    static {
        put(LETTERS, "alpha \u03b1 beta \u03b2 gamma \u03b3 delta \u03b4 epsilon \u03f5 varepsilon \u03b5 zeta \u03b6 eta \u03b7 theta \u03b8 vartheta \u03d1 iota \u03b9 kappa \u03ba lambda \u03bb mu \u03bc nu \u03bd xi \u03be omicron \u03bf pi \u03c0 varpi \u03d6 rho \u03c1 varrho \u03f1 sigma \u03c3 varsigma \u03c2 tau \u03c4 upsilon \u03c5 phi \u03d5 varphi \u03c6 chi \u03c7 psi \u03c8 omega \u03c9 "
                + "Gamma \u0393 Delta \u0394 Theta \u0398 Lambda \u039b Xi \u039e Pi \u03a0 Sigma \u03a3 Upsilon \u03a5 Phi \u03a6 Psi \u03a8 Omega \u03a9 infty \u221e partial \u2202 nabla \u2207 hbar \u210f ell \u2113 Re \u211c Im \u2111 aleph \u2135 emptyset \u2205 varnothing \u2205 imath \u0131 jmath \u0237 degree \u00b0 angle \u2220 triangle \u25b3 square \u25a1 checkmark \u2713 top \u22a4 bot \u22a5 AA \u00c5 dagger \u2020 wp \u2118 "
                + "ldots \u2026 dots \u2026 cdots \u22ef vdots \u22ee ddots \u22f1 dotsc \u2026 dotsb \u22ef");
        put(SIGNS, "times \u00d7 cdot \u22c5 div \u00f7 pm \u00b1 mp \u2213 ast \u2217 star \u22c6 circ \u2218 bullet \u2022 oplus \u2295 ominus \u2296 otimes \u2297 odot \u2299 le \u2264 leq \u2264 leqslant \u2a7d ge \u2265 geq \u2265 geqslant \u2a7e ne \u2260 neq \u2260 equiv \u2261 approx \u2248 cong \u2245 sim \u223c simeq \u2243 propto \u221d ll \u226a gg \u226b doteq \u2250 "
                + "in \u2208 notin \u2209 ni \u220b subset \u2282 supset \u2283 subseteq \u2286 supseteq \u2287 cup \u222a cap \u2229 setminus \u2216 wedge \u2227 land \u2227 vee \u2228 lor \u2228 neg \u00ac lnot \u00ac forall \u2200 exists \u2203 nexists \u2204 therefore \u2234 because \u2235 perp \u22a5 parallel \u2225 mid \u2223 models \u22a8 vdash \u22a2 "
                + "to \u2192 rightarrow \u2192 longrightarrow \u27f6 leftarrow \u2190 gets \u2190 longleftarrow \u27f5 leftrightarrow \u2194 Rightarrow \u21d2 Longrightarrow \u27f9 implies \u27f9 Leftarrow \u21d0 impliedby \u27f8 Leftrightarrow \u21d4 iff \u27fa mapsto \u21a6 uparrow \u2191 downarrow \u2193 rightleftharpoons \u21cc hookrightarrow \u21aa colon : lt < gt > prime \u2032 "
                + "langle \u27e8 rangle \u27e9 lfloor \u230a rfloor \u230b lceil \u2308 rceil \u2309 lvert | rvert | vert | Vert \u2016 lVert \u2016 rVert \u2016 lbrace { rbrace } lbrack [ rbrack ] backslash \\");
        put(LARGE, "sum \u2211 prod \u220f coprod \u2210 int \u222b iint \u222c iiint \u222d oint \u222e bigcup \u22c3 bigcap \u22c2 bigoplus \u2a01 bigotimes \u2a02 bigvee \u22c1 bigwedge \u22c0");
        put(ACCENTS, "hat ^ widehat ^ bar \u00af overline \u00af vec \u2192 overrightarrow \u2192 tilde ~ widetilde ~ dot \u02d9 ddot \u00a8 check \u02c7 breve \u02d8 overbrace \u23de");
    }
    private static final String NAMES = " sin cos tan cot sec csc arcsin arccos arctan sinh cosh tanh log ln lg exp lim max min sup inf det dim ker arg gcd deg hom Pr limsup liminf argmax argmin ";
    private static final String LIMITS = " lim max min sup inf det gcd Pr limsup liminf argmax argmin ";

    public static boolean has(String html) { return html != null && (html.contains("\\(") || html.contains("\\[") || html.contains("[$") || html.contains("[latex]") || html.contains("<anki-mathjax")) && FORMULA.matcher(html).find(); }
    public static String html(String card) { return replace(card, false); }
    public static String words(String card) { return replace(card, true); }
    private static String replace(String card, boolean plain) {
        if (!has(card)) return card;
        Matcher found = FORMULA.matcher(card);
        StringBuffer out = new StringBuffer();
        while (found.find()) {
            String source = null;
            for (int i : new int[]{1, 2, 3, 4, 5, 7}) if (source == null) source = found.group(i);
            boolean block = found.group(2) != null || found.group(4) != null || found.group(6) != null && found.group(6).contains("true");
            source = StudyHtml.text(source).trim();
            if (found.group(5) != null) { block = source.startsWith("$$") || source.startsWith("\\begin"); source = source.replaceAll("^\\$+|\\$+$", ""); }
            String made;
            try { made = plain ? StudyHtml.escape(plain(source)) : math(source, block); }
            catch (RuntimeException odd) { made = StudyHtml.escape(source); }
            found.appendReplacement(out, Matcher.quoteReplacement(made));
        }
        return found.appendTail(out).toString();
    }
    private static String math(String source, boolean block) {
        return "<math" + (block ? " display=\"block\"" : "") + "><mrow>" + new TexMath(source, block).all("") + "</mrow></math>";
    }
    /** For one line in a list: signs instead of commands, and no braces. */
    static String plain(String source) {
        String text = source.replaceAll("\\\\d?t?frac\\s*\\{([^{}]*)\\}\\s*\\{([^{}]*)\\}", "($1)/($2)").replaceAll("\\\\(begin|end)\\s*\\{[^}]*\\}(\\{[^}]*\\})?", " ").replaceAll("\\\\sqrt", "\u221a").replaceAll("\\\\[,;:! ]", " ").replace("\\\\", " ").replaceAll("\\\\([{}%$&_#|])", "$1");
        Matcher commands = Pattern.compile("\\\\([a-zA-Z]+)\\s?").matcher(text);
        StringBuffer out = new StringBuffer();
        while (commands.find()) {
            String name = commands.group(1), sign = LETTERS.get(name);
            if (sign == null) sign = SIGNS.get(name);
            if (sign == null) sign = LARGE.get(name);
            if (sign == null) sign = NAMES.contains(" " + name + " ") ? name + " " : "";
            commands.appendReplacement(out, Matcher.quoteReplacement(sign));
        }
        return commands.appendTail(out).toString().replaceAll("[{}]", "").replaceAll("\\s+", " ").trim();
    }

    private final String s;
    private boolean block;
    private int at, depth;
    private TexMath(String source, boolean block) { s = source; this.block = block; }

    /** Reads until one of the closing marks, without taking it. */
    private String all(String until) {
        if (++depth > 60) throw new IllegalStateException();
        StringBuilder out = new StringBuilder();
        while (at < s.length()) {
            space();
            if (at >= s.length()) break;
            char ch = s.charAt(at);
            if (until.equals("}") && ch == '}' || until.equals("]") && ch == ']' || until.equals("right") && command("right") || until.equals("cell") && (ch == '&' || s.startsWith("\\\\", at) || command("end"))) break;
            if (ch == '}') { at++; continue; }
            out.append(scripted());
        }
        depth--;
        return out.toString();
    }
    private void space() { while (at < s.length() && Character.isWhitespace(s.charAt(at))) at++; }
    private boolean command(String name) { return s.startsWith("\\" + name, at) && (at + name.length() + 1 >= s.length() || !Character.isLetter(s.charAt(at + name.length() + 1))); }

    private boolean limits;
    private String scripted() {
        limits = false;
        char first = s.charAt(at);
        String base = first == '^' || first == '_' ? "<mrow></mrow>" : atom(), under = null, over = null;
        boolean stacked = limits;
        while (true) {
            space();
            if (at >= s.length()) break;
            char ch = s.charAt(at);
            if (command("limits")) { at += 7; stacked = true; continue; }
            if (command("nolimits")) { at += 9; stacked = false; continue; }
            if (ch == '\'') { StringBuilder primes = new StringBuilder(); while (at < s.length() && s.charAt(at) == '\'') { primes.append('\u2032'); at++; } over = "<mo>" + primes + "</mo>" + (over == null ? "" : over); continue; }
            if (ch == '_' && under == null) { at++; under = argument(); }
            else if (ch == '^') { at++; String next = argument(); over = over == null ? next : over + next; }
            else break;
        }
        limits = false;
        if (under == null && over == null) return base;
        String a = "<mrow>" + (under == null ? "" : under) + "</mrow>", b = "<mrow>" + (over == null ? "" : over) + "</mrow>";
        if (under != null && over != null) return (stacked ? "<munderover>" : "<msubsup>") + base + a + b + (stacked ? "</munderover>" : "</msubsup>");
        if (under != null) return (stacked ? "<munder>" : "<msub>") + base + a + (stacked ? "</munder>" : "</msub>");
        return (stacked ? "<mover>" : "<msup>") + base + b + (stacked ? "</mover>" : "</msup>");
    }
    private String argument() {
        space();
        if (at >= s.length()) return "<mrow></mrow>";
        if (s.charAt(at) == '{') { at++; String inside = all("}"); at++; return "<mrow>" + inside + "</mrow>"; }
        if (Character.isDigit(s.charAt(at))) return "<mn>" + s.charAt(at++) + "</mn>";
        return atom();
    }
    /** The raw letters between braces. */
    private String raw() {
        space();
        if (at >= s.length()) return "";
        if (s.charAt(at) != '{') return String.valueOf(s.charAt(at++));
        int from = ++at, open = 1;
        while (at < s.length() && open > 0) { char ch = s.charAt(at++); if (ch == '\\') at++; else if (ch == '{') open++; else if (ch == '}') open--; }
        at = Math.min(at, s.length());
        return s.substring(from, Math.max(from, open == 0 ? at - 1 : at));
    }
    private String atom() {
        char ch = s.charAt(at);
        if (ch == '{') return argument();
        if (ch == '\\') return named();
        at++;
        if (Character.isDigit(ch)) {
            int from = at - 1;
            while (at < s.length() && (Character.isDigit(s.charAt(at)) || s.charAt(at) == '.' && at + 1 < s.length() && Character.isDigit(s.charAt(at + 1)))) at++;
            return "<mn>" + s.substring(from, at) + "</mn>";
        }
        if (Character.isLetter(ch)) return "<mi>" + ch + "</mi>";
        if (ch == '~') return "<mspace width=\"0.33em\"></mspace>";
        if (ch == '&') return "";
        return sign(ch == '-' ? "\u2212" : ch == '*' ? "\u2217" : String.valueOf(ch), "([{)]}|".indexOf(ch) >= 0);
    }
    private static String sign(String sign, boolean fixed) { return "<mo" + (fixed ? " stretchy=\"false\"" : "") + ">" + StudyHtml.escape(sign) + "</mo>"; }
    private String named() {
        at++;
        if (at >= s.length()) return "";
        if (!Character.isLetter(s.charAt(at))) {
            char ch = s.charAt(at++);
            switch (ch) {
                case ',': case ':': case ';': case ' ': return "<mspace width=\"" + (ch == ',' ? "0.17em" : ch == ' ' ? "0.33em" : "0.25em") + "\"></mspace>";
                case '!': case '\\': return "";
                case '|': return sign("\u2016", true);
                case '{': case '}': return sign(String.valueOf(ch), true);
                default: return "<mi>" + StudyHtml.escape(String.valueOf(ch)) + "</mi>";
            }
        }
        int from = at;
        while (at < s.length() && Character.isLetter(s.charAt(at))) at++;
        String name = s.substring(from, at);
        if (s.startsWith("*", at) && name.equals("operatorname")) { at++; limits = true; }
        if (LETTERS.containsKey(name)) return "<mi>" + LETTERS.get(name) + "</mi>";
        if (SIGNS.containsKey(name)) return sign(SIGNS.get(name), "|\u2016\u27e8\u27e9\u230a\u230b\u2308\u2309{}[]".contains(SIGNS.get(name)));
        if (LARGE.containsKey(name)) { limits = !name.contains("int") && block; return "<mo>" + LARGE.get(name) + "</mo>"; }
        if (NAMES.contains(" " + name + " ")) { limits = LIMITS.contains(" " + name + " ") && block; return word(name); }
        if (ACCENTS.containsKey(name)) return "<mover accent=\"true\">" + argument() + "<mo stretchy=\"" + (name.startsWith("wide") || name.startsWith("over")) + "\">" + ACCENTS.get(name) + "</mo></mover>";
        switch (name) {
            case "frac": case "dfrac": case "tfrac": case "cfrac": { String a = argument(), b = argument(); return "<mfrac" + (name.equals("dfrac") ? " displaystyle=\"true\"" : "") + ">" + a + b + "</mfrac>"; }
            case "binom": case "dbinom": case "tbinom": { String a = argument(), b = argument(); return "<mrow><mo>(</mo><mfrac linethickness=\"0\">" + a + b + "</mfrac><mo>)</mo></mrow>"; }
            case "sqrt":
                space();
                if (at < s.length() && s.charAt(at) == '[') { at++; String index = all("]"); at++; return "<mroot>" + argument() + "<mrow>" + index + "</mrow></mroot>"; }
                return "<msqrt>" + argument() + "</msqrt>";
            case "text": case "textrm": case "textbf": case "textit": case "mbox": case "textnormal": case "texttt": case "textsf": {
                String text = "<mtext>" + StudyHtml.escape(raw().replaceAll("^\\s|\\s$", "\u00a0")) + "</mtext>";
                return name.equals("textbf") ? "<mstyle style=\"font-weight:bold\">" + text + "</mstyle>" : text;
            }
            case "operatorname": { boolean stack = limits; String made = word(raw().replaceAll("\\\\[,;: ]", " ").replaceAll("\\\\[a-zA-Z]+", "").replaceAll("[{}]", "")); limits = stack && block; return made; }
            case "mathrm": case "rm": case "mathsf": case "mathtt": case "mathop": { String text = raw(); return text.indexOf('\\') < 0 && text.indexOf('_') < 0 && text.indexOf('^') < 0 ? word(text) : "<mrow>" + new TexMath(text, block).all("") + "</mrow>"; }
            case "mathbf": case "boldsymbol": case "bm": case "bf": case "pmb": return "<mstyle style=\"font-weight:bold\">" + inside(argument(), "mathbf") + "</mstyle>";
            case "mathbb": return "<mi>" + letters(raw(), 0) + "</mi>";
            case "mathcal": case "mathscr": case "cal": return "<mi>" + letters(raw(), 1) + "</mi>";
            case "mathfrak": return "<mi>" + letters(raw(), 2) + "</mi>";
            case "mathit": return argument();
            case "underline": return "<munder>" + argument() + "<mo stretchy=\"true\">_</mo></munder>";
            case "underbrace": { String body = argument(); limits = true; return "<munder>" + body + "<mo stretchy=\"true\">\u23df</mo></munder>"; }
            case "overset": case "stackrel": { String top = argument(), body = argument(); return "<mover>" + body + top + "</mover>"; }
            case "underset": { String low = argument(), body = argument(); return "<munder>" + body + low + "</munder>"; }
            case "xrightarrow": return "<mover><mo stretchy=\"true\">\u2192</mo>" + argument() + "</mover>";
            case "color": { String color = raw(); return "<mstyle style=\"color:" + color.replaceAll("[^#a-zA-Z0-9]", "") + "\">" + all("}") + "</mstyle>"; }
            case "textcolor": case "colorbox": { String color = raw(); return "<mstyle style=\"color:" + color.replaceAll("[^#a-zA-Z0-9]", "") + "\">" + argument() + "</mstyle>"; }
            case "boxed": case "fbox": return "<mrow style=\"border:1px solid;padding:3px\">" + argument() + "</mrow>";
            case "not": return "<mrow style=\"text-decoration:line-through\">" + atomOrNothing() + "</mrow>";
            case "quad": return "<mspace width=\"1em\"></mspace>";
            case "qquad": return "<mspace width=\"2em\"></mspace>";
            case "left": {
                String open = fence(), body = all("right"), close = "";
                if (command("right")) { at += 6; close = fence(); }
                return "<mrow>" + open + body + close + "</mrow>";
            }
            case "middle": case "big": case "Big": case "bigg": case "Bigg": case "bigl": case "bigr": case "Bigl": case "Bigr": case "biggl": case "biggr": case "Biggl": case "Biggr": case "bigm": case "Bigm": return fence();
            case "begin": return table(raw());
            case "displaystyle": case "textstyle": case "scriptstyle": case "limits": case "nolimits": case "nonumber": case "notag": case "hline": case "right": case "end": return "";
            case "hspace": case "vspace": case "label": case "tag": raw(); return "";
            case "bmod": case "mod": return word("mod");
            case "pmod": return "<mrow><mo>(</mo>" + word("mod") + "<mspace width=\"0.33em\"></mspace>" + argument() + "<mo>)</mo></mrow>";
            default: return "<mtext>" + name + "</mtext>";
        }
    }
    private String atomOrNothing() { space(); return at < s.length() ? atom() : ""; }
    private static String inside(String made, String style) { return made.replaceAll("<mi>(.)</mi>", "<mi mathvariant=\"normal\">$1</mi>"); }
    private static String word(String text) { text = StudyHtml.escape(text.trim()); return text.codePointCount(0, text.length()) == 1 ? "<mi mathvariant=\"normal\">" + text + "</mi>" : "<mi>" + text + "</mi>"; }
    private String fence() {
        space();
        if (at >= s.length()) return "";
        char ch = s.charAt(at);
        String sign;
        if (ch == '\\') {
            int from = ++at;
            while (at < s.length() && Character.isLetter(s.charAt(at))) at++;
            if (at == from) at++;
            String name = s.substring(from, Math.min(at, s.length()));
            sign = name.equals("|") ? "\u2016" : SIGNS.getOrDefault(name, name);
        } else { at++; sign = String.valueOf(ch); }
        return sign.equals(".") ? "" : "<mo stretchy=\"true\" symmetric=\"true\">" + StudyHtml.escape(sign) + "</mo>";
    }
    private String table(String name) {
        name = name.replace("*", "");
        if (name.equals("array")) raw();
        StringBuilder rows = new StringBuilder("<mtr>");
        boolean aligned = name.startsWith("align") || name.equals("split") || name.equals("eqnarray") || name.equals("cases");
        int column = 0;
        while (at < s.length()) {
            String cell = all("cell");
            rows.append("<mtd style=\"").append(name.equals("cases") ? "text-align:left;padding-right:1em" : aligned ? column % 2 == 0 ? "text-align:right;padding-right:0" : "text-align:left;padding-left:.2em" : "").append("\">").append(cell).append("</mtd>");
            if (at >= s.length()) break;
            if (s.charAt(at) == '&') { at++; column++; }
            else if (command("end")) { at += 4; raw(); break; }
            else { at += 2; column = 0; if (at < s.length() && s.charAt(at) == '[') { int close = s.indexOf(']', at); if (close > 0) at = close + 1; } space(); if (command("end")) { at += 4; raw(); break; } rows.append("</mtr><mtr>"); }
        }
        String made = "<mtable" + (aligned ? " displaystyle=\"true\"" : "") + ">" + rows + "</mtr></mtable>", open = "", close = "";
        switch (name) {
            case "pmatrix": open = "("; close = ")"; break; case "bmatrix": open = "["; close = "]"; break; case "Bmatrix": open = "{"; close = "}"; break;
            case "vmatrix": open = close = "|"; break; case "Vmatrix": open = close = "\u2016"; break; case "cases": open = "{"; break; default: return made;
        }
        return "<mrow><mo stretchy=\"true\">" + open + "</mo>" + made + (close.isEmpty() ? "" : "<mo stretchy=\"true\">" + close + "</mo>") + "</mrow>";
    }
    /** Double-struck, script and fraktur capitals have places of their own in Unicode; a few of them are older signs. */
    private static String letters(String text, int style) {
        int[] start = {0x1D538, 0x1D49C, 0x1D504};
        String[] odd = {"C\u2102H\u210dN\u2115P\u2119Q\u211aR\u211dZ\u2124", "B\u212cE\u2130F\u2131H\u210bI\u2110L\u2112M\u2133R\u211b", "C\u212dH\u210cI\u2111R\u211cZ\u2128"};
        StringBuilder out = new StringBuilder();
        for (char ch : text.trim().toCharArray()) {
            int place = odd[style].indexOf(ch);
            if (ch >= 'A' && ch <= 'Z') { if (place >= 0) out.append(odd[style].charAt(place + 1)); else out.appendCodePoint(start[style] + ch - 'A'); }
            else if (ch != '{' && ch != '}' && ch != '\\') out.append(StudyHtml.escape(String.valueOf(ch)));
        }
        return out.toString();
    }
}
