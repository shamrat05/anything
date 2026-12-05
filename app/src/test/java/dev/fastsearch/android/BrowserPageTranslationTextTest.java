package dev.fastsearch.android;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Synthetic chunk assembly and bounds only. No Android service or language model. */
public final class BrowserPageTranslationTextTest {
    public static void main(String[] ignored) {
        String paragraph = "    আমি বাংলা পড়ি।\n\nEnglish words and emoji 🙂.    ";
        String original = repeat(paragraph, 140);
        BrowserPageTranslationText text = new BrowserPageTranslationText(original);
        check(!text.limited && text.original.equals(original));
        check(text.pieces.size() > 1);
        check(original.equals(text.assemble(text.pieces)));
        for (String part : text.pieces) {
            check(part.length() <= BrowserPageTranslationText.MAX_PIECE);
            check(!Character.isLowSurrogate(part.charAt(0)));
            check(!Character.isHighSurrogate(part.charAt(part.length() - 1)));
        }
        List<String> replacements = new ArrayList<>(Collections.nCopies(text.pieces.size(), "অনুবাদ"));
        check(text.assemble(replacements).startsWith("    অনুবাদ"));
        check(text.assemble(replacements).endsWith("অনুবাদ    "));
        check(text.assemble(Collections.emptyList()) == null);
        replacements.set(0, null);
        check(text.assemble(replacements) == null);
        replacements.set(0, " \t ");
        check(text.assemble(replacements) == null);
        replacements.set(0, repeat("x", BrowserPageTranslationText.MAX_OUTPUT));
        check(text.assemble(replacements) == null);

        int cap = BrowserPageTranslationText.MAX_SOURCE;
        BrowserPageTranslationText atLimit = new BrowserPageTranslationText(repeat("x", cap - 1) + "🙂");
        check(atLimit.limited && atLimit.original.length() == cap - 1);
        check(atLimit.original.equals(atLimit.assemble(atLimit.pieces)));
        BrowserPageTranslationText atPiece = new BrowserPageTranslationText(
                repeat("x", BrowserPageTranslationText.MAX_PIECE - 1) + "🙂x");
        check(atPiece.pieces.get(0).length() == BrowserPageTranslationText.MAX_PIECE - 1);
        check(atPiece.pieces.get(1).startsWith("🙂"));
        check(new BrowserPageTranslationText(" \r\n ").assemble(Collections.emptyList()) == null);
        System.out.println("PASS " + checks + " page translation text checks");
    }

    private static String repeat(String text, int count) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < count; i++) result.append(text);
        return result.toString();
    }

    private static int checks;

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Page translation text assertion " + (checks + 1));
        checks++;
    }
}
