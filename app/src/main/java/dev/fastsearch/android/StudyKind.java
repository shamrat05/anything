package dev.fastsearch.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import dev.fastsearch.core.AnkiTemplate;
import dev.fastsearch.core.StudyHtml;
import dev.fastsearch.core.StudyText;
import dev.fastsearch.core.TexMath;

/** A note type: the names of its fields, how each of its cards looks, and the style sheet they share. */
final class StudyKind {
    static final long BASIC = 1_700_000_000_001L;
    static final class Face {
        final String name, question, answer;
        Face(String name, String question, String answer) { this.name = name; this.question = question; this.answer = answer; }
    }
    final long id;
    final String name, css;
    final boolean cloze;
    final List<String> fields;
    final List<Face> faces;

    StudyKind(long id, String name, String css, boolean cloze, List<String> fields, List<Face> faces) {
        this.id = id; this.name = name; this.css = css; this.cloze = cloze; this.fields = fields; this.faces = faces;
    }
    static StudyKind basic() {
        return new StudyKind(BASIC, "Anything Basic", ".card {\n  font-family: arial;\n  font-size: 20px;\n  text-align: center;\n  color: black;\n  background-color: white;\n}\n", false,
                java.util.Arrays.asList("Front", "Back"), java.util.Collections.singletonList(new Face("Card 1", "{{Front}}", "{{FrontSide}}\n\n<hr id=answer>\n\n{{Back}}")));
    }
    static StudyKind cloze() {
        return new StudyKind(BASIC + 1, "Anything Cloze", basic().css + ".cloze {\n  font-weight: bold;\n  color: blue;\n}\n.nightMode .cloze {\n  color: lightblue;\n}\n", true,
                java.util.Arrays.asList("Text", "Back Extra"), java.util.Collections.singletonList(new Face("Cloze", "{{cloze:Text}}", "{{cloze:Text}}<br>\n{{Back Extra}}")));
    }
    String spec() {
        try {
            JSONArray looks = new JSONArray();
            for (Face face : faces) looks.put(new JSONObject().put("name", face.name).put("q", face.question).put("a", face.answer));
            return new JSONObject().put("cloze", cloze).put("fields", new JSONArray(fields)).put("faces", looks).toString();
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    static StudyKind read(long id, String name, String css, String spec) throws IOException {
        try {
            JSONObject all = new JSONObject(spec);
            List<String> fields = new ArrayList<>();
            List<Face> faces = new ArrayList<>();
            JSONArray names = all.getJSONArray("fields"), looks = all.getJSONArray("faces");
            for (int i = 0; i < names.length(); i++) fields.add(names.getString(i));
            for (int i = 0; i < looks.length(); i++) { JSONObject face = looks.getJSONObject(i); faces.add(new Face(face.getString("name"), face.getString("q"), face.getString("a"))); }
            return new StudyKind(id, name, css, all.getBoolean("cloze"), fields, faces);
        } catch (JSONException broken) { throw new IOException("This card type could not be read.", broken); }
    }
    private Face face(int ord) { return faces.get(cloze ? 0 : Math.max(0, Math.min(faces.size() - 1, ord))); }
    private Map<String, String> values(List<String> texts, String tags, String deck, int ord) {
        Map<String, String> values = new HashMap<>();
        values.put("Tags", tags.trim()); values.put("Type", name); values.put("Deck", deck);
        values.put("Subdeck", deck.substring(deck.lastIndexOf("::") < 0 ? 0 : deck.lastIndexOf("::") + 2)); values.put("Card", face(ord).name);
        for (int i = 0; i < fields.size(); i++) values.put(fields.get(i), i < texts.size() ? texts.get(i) : "");
        return values;
    }
    /** The cards that these fields make: one for every template with a question, or one for every cloze number. */
    List<Integer> cards(List<String> texts) {
        List<Integer> made = new ArrayList<>();
        if (cloze) { for (String text : texts) for (int number : AnkiTemplate.numbers(text)) if (!made.contains(number - 1)) made.add(number - 1); return made; }
        Map<String, String> empty = values(java.util.Collections.emptyList(), "", "", 0);
        for (int ord = 0; ord < faces.size(); ord++) {
            String question = AnkiTemplate.fill(faces.get(ord).question, values(texts, "", "", ord), null, 0, false);
            if (!StudyHtml.words(question).isEmpty() && !question.equals(AnkiTemplate.fill(faces.get(ord).question, empty, null, 0, false))) made.add(ord);
        }
        return made;
    }
    String question(List<String> texts, String tags, String deck, int ord) {
        return AnkiTemplate.fill(face(ord).question, values(texts, tags, deck, ord), null, cloze ? ord + 1 : 0, false);
    }
    /** @param front what {{FrontSide}} stands for */
    String answer(List<String> texts, String tags, String deck, int ord, String front) {
        return AnkiTemplate.fill(face(ord).answer, values(texts, tags, deck, ord), front, cloze ? ord + 1 : 0, true);
    }
    /** Both sides without formatting, for lists, search, the quiz and voices. */
    String[] words(List<String> texts, String tags, String deck, int ord) {
        String front = StudyHtml.words(TexMath.words(question(texts, tags, deck, ord))), back = StudyHtml.words(TexMath.words(answer(texts, tags, deck, ord, "")));
        List<String> none = java.util.Collections.emptyList();
        front = own(front, StudyHtml.words(question(none, tags, deck, ord)));
        back = own(back, StudyHtml.words(answer(none, tags, deck, ord, "")));
        return new String[]{side(front), side(back)};
    }
    /** Without the lines that every card of the type repeats, such as the name of the deck above the question. */
    private static String own(String words, String printed) {
        java.util.Set<String> same = new java.util.HashSet<>();
        for (String line : printed.split("\n")) same.add(line.trim());
        StringBuilder left = new StringBuilder();
        for (String line : words.split("\n")) if (!same.contains(line.trim())) { if (left.length() > 0) left.append('\n'); left.append(line); }
        return left.toString().trim().isEmpty() ? words : left.toString();
    }
    /** The back without the question it starts with. */
    static String fresh(String front, String back) {
        return back.length() > front.length() && back.startsWith(front) ? back.substring(front.length()).trim() : back;
    }
    private static String side(String words) {
        StringBuilder clean = new StringBuilder();
        for (int i = 0; i < words.length() && clean.length() < StudyText.MAX_FIELD - 40; ) {
            int code = words.codePointAt(i); i += Character.charCount(code);
            if (code >= 32 && !(code >= 0xD800 && code <= 0xDFFF) || code == '\n') clean.appendCodePoint(code);
        }
        String result = clean.toString().trim();
        return result.isEmpty() ? "\u2026" : result;
    }
}
