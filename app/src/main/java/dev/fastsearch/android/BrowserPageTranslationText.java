package dev.fastsearch.android;

import java.util.ArrayList;
import java.util.List;

/** Bounded input snapshot split into small pieces without losing the original. */
final class BrowserPageTranslationText {
    static final int MAX_SOURCE = 12_000;
    static final int MAX_PIECE = 1_000;
    static final int MAX_OUTPUT = 4 * MAX_SOURCE;
    final String original;
    final boolean limited;
    final List<String> pieces = new ArrayList<>();
    private final List<String> gaps = new ArrayList<>();

    BrowserPageTranslationText(String source) {
        int max = Math.min(source.length(), MAX_SOURCE);
        int end = codePointBoundary(source, max);
        original = source.substring(0, end);
        limited = source.length() > end;
        int start = separatorEnd(0);
        gaps.add(original.substring(0, start));
        while (start < end) {
            int next = codePointBoundary(original, Math.min(start + MAX_PIECE, end));
            if (next < end) {
                // Prefer a paragraph or word boundary without creating dozens of tiny requests.
                int minimum = start + MAX_PIECE / 2;
                for (int position = next; position >= minimum; position--) {
                    if (Character.isWhitespace(original.charAt(position))) {
                        next = position;
                        break;
                    }
                }
            }
            while (next > start && Character.isWhitespace(original.charAt(next - 1))) next--;
            pieces.add(original.substring(start, next));
            start = separatorEnd(next);
            gaps.add(original.substring(next, start));
        }
    }

    String assemble(List<String> translated) {
        if (translated.size() != pieces.size() || pieces.isEmpty()) return null;
        StringBuilder result = new StringBuilder(gaps.get(0));
        for (int index = 0; index < translated.size(); index++) {
            String piece = translated.get(index);
            String gap = gaps.get(index + 1);
            if (piece == null || piece.length() > MAX_OUTPUT - result.length() - gap.length()
                    || piece.trim().isEmpty()) return null;
            result.append(piece).append(gap);
        }
        return result.toString();
    }

    private int separatorEnd(int index) {
        while (index < original.length() && Character.isWhitespace(original.charAt(index))) index++;
        return index;
    }

    private static int codePointBoundary(String text, int offset) {
        return offset > 0 && Character.isHighSurrogate(text.charAt(offset - 1)) ? offset - 1 : offset;
    }
}
