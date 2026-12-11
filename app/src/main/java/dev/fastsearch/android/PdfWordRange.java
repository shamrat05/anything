package dev.fastsearch.android;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One inclusive range of physical PDF pages, numbered from 1. Never silently clamps or truncates. */
final class PdfWordRange {
    private static final Pattern INPUT = Pattern.compile("(\\p{Nd}{1,5})(?:\\s*[-–]\\s*(\\p{Nd}{1,5}))?");
    static final int MAX_SOURCE_PAGES = 10_000;
    final int first, last, total;

    private PdfWordRange(int first, int last, int total) {
        this.first = first;
        this.last = last;
        this.total = total;
    }
    static int validateCount(int total) throws IOException {
        if (total < 1 || total > MAX_SOURCE_PAGES)
            throw new IOException("Choose a PDF with 1 to 10,000 pages.");
        return total;
    }
    static PdfWordRange parse(String raw, int total) throws IOException {
        if (raw == null || raw.length() > 24) throw syntax();
        Matcher match = INPUT.matcher(raw.trim());
        if (!match.matches()) throw syntax();
        int first = digits(match.group(1));
        return of(first, match.group(2) == null ? first : digits(match.group(2)), total);
    }
    private static int digits(String text) throws IOException {
        int result = 0;
        for (int at = 0; at < text.length();) {
            int cp = text.codePointAt(at);
            int digit = Character.digit(cp, 10);
            if (digit < 0) throw syntax();
            result = result * 10 + digit;
            at += Character.charCount(cp);
        }
        return result;
    }
    static PdfWordRange of(int first, int last, int total) throws IOException {
        validateCount(total);
        if (first < 1 || last < first || last > total)
            throw new IOException("Enter pages from 1 to " + total + ", with the smaller page first.");
        if (last - first >= PdfSelectableText.MAX_PAGES)
            throw new IOException("Select 30 pages or fewer per Word copy.");
        return new PdfWordRange(first, last, total);
    }
    int count() { return last - first + 1; }
    int firstIndex() { return first - 1; }
    int endExclusive() { return last; }
    String inputLabel() { return first == last ? Integer.toString(first) : first + "-" + last; }
    String copyTitle(){return copyTitle(null);}
    String copyTitle(String displayName){
        String base=displayName==null?"":displayName.trim();
        if(base.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf"))base=base.substring(0,base.length()-4);
        StringBuilder safe=new StringBuilder();
        for(int at=0;at<base.length()&&safe.length()<64;){
            int ch=base.codePointAt(at);at+=Character.charCount(ch);
            if(Character.isISOControl(ch)||Character.getType(ch)==Character.FORMAT
                    ||"/\\:*?\"<>|".indexOf(ch)>=0)ch=' ';
            if(Character.isWhitespace(ch))ch=' ';
            if(ch==' '&&(safe.length()==0||safe.charAt(safe.length()-1)==' '))continue;
            if(safe.length()+Character.charCount(ch)>64)break;
            safe.appendCodePoint(ch);
        }
        String stem=safe.toString().replaceAll("^[ .]+|[ .]+$","");
        if(stem.isEmpty())stem="Converted PDF";
        return stem+" - "+(first==last?"page ":"pages ")+inputLabel()+".docx";
    }
    private static IOException syntax() { return new IOException("Enter one page or one range, like 2 or 2-5."); }
}
