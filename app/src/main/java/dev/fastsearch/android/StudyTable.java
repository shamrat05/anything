package dev.fastsearch.android;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.fastsearch.core.StudyText;

/** Cards from a text file: a table with any usual separator, Anki's own text export, or a list like "word - meaning". */
final class StudyTable {
    /** Front, back and, when the file has them, tags. */
    final List<String[]> rows = new ArrayList<>();
    String deck;
    boolean html;

    static StudyTable read(byte[] data) throws IOException {
        String text = decode(data);
        StudyTable table = new StudyTable();
        char separator = 0;
        int tags = -1, at = 0;
        List<Integer> special = new ArrayList<>();
        // Anki starts its text files with lines such as "#separator:tab".
        while (at < text.length() && text.charAt(at) == '#') {
            int end = text.indexOf('\n', at);
            if (end < 0) end = text.length();
            String line = text.substring(at + 1, end).trim();
            int cut = line.indexOf(':');
            if (cut < 0) break;
            String name = line.substring(0, cut).trim().toLowerCase(Locale.ROOT), value = line.substring(cut + 1).trim();
            switch (name) {
                case "separator": separator = separator(value); break;
                case "html": table.html = value.equalsIgnoreCase("true"); break;
                case "deck": table.deck = value; break;
                case "tags column": tags = column(value); break;
                case "guid column": case "deck column": case "notetype column": special.add(column(value)); break;
                case "columns": case "tags": case "notetype": case "if matches": break;
                default: throw new IOException("No cards found. Use two columns with a front and a back.");
            }
            at = end + 1;
        }
        text = at >= text.length() ? "" : text.substring(at);
        if (separator == 0) separator = guess(text);
        if (separator == 0) {
            for (StudyText.Card card : StudyExtras.parse(text)) table.rows.add(new String[]{card.front, card.back});
        } else {
            List<List<String>> all = split(text, separator);
            for (int i = 0; i < all.size(); i++) {
                List<String> cells = all.get(i), sides = new ArrayList<>();
                for (int c = 0; c < cells.size(); c++) if (c != tags && !special.contains(c)) sides.add(cells.get(c));
                while (sides.size() > 2 && sides.get(sides.size() - 1).trim().isEmpty()) sides.remove(sides.size() - 1);
                if (sides.size() < 2 || sides.get(0).trim().isEmpty() || sides.get(1).trim().isEmpty() && dev.fastsearch.core.AnkiTemplate.numbers(sides.get(0)).isEmpty()) continue;
                if (i == 0 && header(sides)) continue;
                String mark = table.html ? "<br>" : "\n";
                StringBuilder back = new StringBuilder(sides.get(1));
                for (int c = 2; c < sides.size(); c++) if (!sides.get(c).trim().isEmpty()) back.append(mark).append(sides.get(c));
                table.rows.add(new String[]{sides.get(0).trim(), back.toString().trim(), tags >= 0 && tags < cells.size() ? cells.get(tags).trim() : ""});
            }
        }
        if (table.rows.isEmpty()) throw new IOException("No cards found. Use two columns with a front and a back.");
        if (table.rows.size() > StudyText.MAX_ROWS) throw new IOException("Import at most 50,000 cards at once.");
        return table;
    }
    private static boolean header(List<String> sides) {
        String a = sides.get(0).trim().toLowerCase(Locale.ROOT), b = sides.get(1).trim().toLowerCase(Locale.ROOT);
        return a.equals("front") && b.equals("back") || a.equals("question") && b.equals("answer") || a.equals("term") && b.equals("definition") || a.equals("word") && (b.equals("meaning") || b.equals("translation"));
    }
    private static int column(String value) { try { return Integer.parseInt(value.trim()) - 1; } catch (NumberFormatException odd) { return -1; } }
    private static char separator(String value) {
        switch (value.toLowerCase(Locale.ROOT)) {
            case "tab": return '\t'; case "comma": return ','; case "semicolon": return ';'; case "pipe": return '|'; case "colon": return ':'; case "space": return ' ';
            default: return value.length() == 1 ? value.charAt(0) : 0;
        }
    }
    /** The separator that cuts nearly every one of the first lines into the same number of columns. */
    private static char guess(String text) throws IOException {
        for (char mark : new char[]{'\t', ';', ',', '|'}) {
            List<List<String>> rows = split(text.substring(0, Math.min(text.length(), 20_000)), mark);
            java.util.Map<Integer, Integer> widths = new java.util.HashMap<>();
            for (List<String> row : rows) widths.merge(row.size(), 1, Integer::sum);
            int most = 0, width = 0;
            for (java.util.Map.Entry<Integer, Integer> one : widths.entrySet()) if (one.getValue() > most) { most = one.getValue(); width = one.getKey(); }
            if (width >= 2 && most * 10 >= rows.size() * 8) return mark;
        }
        return 0;
    }
    private static List<List<String>> split(String text, char separator) throws IOException {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false, start = true;
        for (int i = 0; i <= text.length(); i++) {
            if ((i & 8191) == 0) StudyStore.checkCanceled();
            boolean end = i == text.length();
            char ch = end ? '\n' : text.charAt(i);
            if (quoted && !end) {
                if (ch != '"') cell.append(ch);
                else if (i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else quoted = false;
                continue;
            }
            if (ch == '"' && start) { quoted = true; start = false; continue; }
            if (ch == separator) { row.add(cell.toString()); cell.setLength(0); start = true; continue; }
            if (ch == '\n' || ch == '\r') {
                if (!row.isEmpty() || cell.toString().trim().length() > 0) { row.add(cell.toString()); rows.add(row); row = new ArrayList<>(); }
                cell.setLength(0); start = true;
                continue;
            }
            cell.append(ch); start = false;
        }
        return rows;
    }
    private static String decode(byte[] data) throws IOException {
        if (data.length >= 2 && (data[0] & 255) == 255 && (data[1] & 255) == 254) return new String(data, 2, data.length - 2, StandardCharsets.UTF_16LE);
        if (data.length >= 2 && (data[0] & 255) == 254 && (data[1] & 255) == 255) return new String(data, 2, data.length - 2, StandardCharsets.UTF_16BE);
        String text;
        try { text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString(); }
        // Older spreadsheets save text in the Windows character set.
        catch (CharacterCodingException old) { text = new String(data, Charset.forName("windows-1252")); }
        return text.startsWith("\ufeff") ? text.substring(1) : text;
    }
}
