package dev.fastsearch.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Bound provider output to inert card text. No provider invocation, database, clipboard, or export. */
public final class StudyCardDrafts {
    public static final int MAX_REPLY_BYTES = 64 * 1024;
    public static final int MAX_DRAFTS = 12, MAX_FRONT = 512, MAX_BACK = 1024;
    public static final int MAX_EXISTING = 2_000, MAX_EXISTING_FIELD = 4096;

    /** Portable subset: limits unsupported by some providers are enforced locally. */
    public static final String OUTPUT_SCHEMA = "{\"type\":\"object\",\"additionalProperties\":false,"
            + "\"required\":[\"cards\"],\"properties\":{\"cards\":{\"type\":\"array\",\"items\":{"
            + "\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"front\",\"back\"],"
            + "\"properties\":{\"front\":{\"type\":\"string\"},\"back\":{\"type\":\"string\"}}}}}}";

    private StudyCardDrafts() {}

    public static final class Draft {
        public final String front, back;
        private Draft(String front, String back) { this.front = front; this.back = back; }
    }

    /** A text-only snapshot for the selected local deck; never send this snapshot to a provider. */
    public static final class Existing {
        public final String front, back;
        public Existing(String front, String back) throws IOException {
            if (front == null || back == null || front.length() > MAX_EXISTING_FIELD
                    || back.length() > MAX_EXISTING_FIELD) throw invalid();
            this.front = front; this.back = back;
        }
    }

    public enum Finding { NEW, MATCHES_EXISTING, REPEATED_DRAFT, SAME_FRONT_REVIEW }

    public static final class Review {
        public final Draft draft;
        public final Finding finding;
        private Review(Draft draft, Finding finding) { this.draft = draft; this.finding = finding; }
    }

    /** Parse only a completed provider text body, never its metadata, tool calls, or refusal. */
    public static List<Draft> parse(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0 || raw.length > MAX_REPLY_BYTES) throw invalid();
        String source;
        try {
            source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
        } catch (CharacterCodingException badUtf8) { throw invalid(); }
        Reader reader = new Reader(source);
        reader.require('{');
        if (!"cards".equals(reader.string(16))) throw invalid();
        reader.require(':');
        reader.require('[');
        ArrayList<Draft> cards = new ArrayList<>();
        if (!reader.next(']')) {
            do {
                if (cards.size() == MAX_DRAFTS) throw invalid();
                cards.add(reader.card());
            } while (reader.next(','));
            reader.require(']');
        }
        reader.require('}');
        if (!reader.done()) throw invalid();
        return Collections.unmodifiableList(cards);
    }

    /** Read-only warnings, not fuzzy matching, silent dropping, or authorization to add anything. */
    public static List<Review> review(List<Draft> drafts, Iterable<Existing> existing) throws IOException {
        if (drafts == null || existing == null || drafts.size() > MAX_DRAFTS) throw invalid();
        // Index the small proposed batch, not every saved card in memory.
        Set<Pair> wanted = new HashSet<>(), saved = new HashSet<>(), shown = new HashSet<>();
        Set<String> wantedFronts = new HashSet<>(), savedFronts = new HashSet<>(), shownFronts = new HashSet<>();
        ArrayList<Pair> proposed = new ArrayList<>(drafts.size());
        for (Draft draft : drafts) {
            if (draft == null) throw invalid();
            Pair pair = new Pair(key(draft.front), key(draft.back));
            proposed.add(pair);
            wanted.add(pair); wantedFronts.add(pair.front);
        }
        int count = 0;
        for (Existing card : existing) {
            if (++count > MAX_EXISTING || card == null) throw invalid();
            String front = key(card.front);
            if (!wantedFronts.contains(front)) continue;
            savedFronts.add(front);
            Pair pair = new Pair(front, key(card.back));
            if (wanted.contains(pair)) saved.add(pair);
        }
        ArrayList<Review> result = new ArrayList<>(drafts.size());
        for (int i = 0; i < proposed.size(); i++) {
            Draft draft = drafts.get(i);
            Pair pair = proposed.get(i);
            Finding finding = saved.contains(pair) ? Finding.MATCHES_EXISTING
                    : shown.contains(pair) ? Finding.REPEATED_DRAFT
                    : savedFronts.contains(pair.front) || shownFronts.contains(pair.front)
                        ? Finding.SAME_FRONT_REVIEW : Finding.NEW;
            result.add(new Review(draft, finding));
            shown.add(pair); shownFronts.add(pair.front);
        }
        return Collections.unmodifiableList(result);
    }

    // Only composition, edge whitespace and platform line endings are normalized for comparison.
    // Casing, inner whitespace and the live draft text are preserved (e.g. code or Bengali joiners).
    private static String key(String s) {
        return Normalizer.normalize(s.replace("\r\n", "\n").replace('\r', '\n').trim(), Normalizer.Form.NFC);
    }

    private static final class Pair {
        final String front, back;
        Pair(String front, String back) { this.front = front; this.back = back; }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Pair)) return false;
            Pair other = (Pair) o;
            return front.equals(other.front) && back.equals(other.back);
        }
        @Override public int hashCode() { return Objects.hash(front, back); }
    }

    // Deliberately accepts only the fixed JSON shape above, not a permissive object coercion.
    private static final class Reader {
        final String body;
        int index;
        Reader(String body) { this.body = body; }

        boolean next(char expected) {
            space();
            if (index == body.length() || body.charAt(index) != expected) return false;
            index++;
            return true;
        }

        void require(char expected) throws IOException {
            if (!next(expected)) throw invalid();
        }

        boolean done() { space(); return index == body.length(); }

        void space() {
            while (index < body.length()) {
                char ch = body.charAt(index);
                if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') return;
                index++;
            }
        }

        Draft card() throws IOException {
            require('{');
            String front = null, back = null;
            for (int i = 0; i < 2; i++) {
                if (i > 0) require(',');
                String side = string(16);
                require(':');
                if ("front".equals(side) && front == null) front = string(MAX_FRONT);
                else if ("back".equals(side) && back == null) back = string(MAX_BACK);
                else throw invalid();
            }
            require('}');
            if (!usable(front) || !usable(back)) throw invalid();
            return new Draft(front, back);
        }

        String string(int limit) throws IOException {
            require('"');
            StringBuilder value = new StringBuilder();
            while (index < body.length()) {
                char ch = body.charAt(index++);
                if (ch == '"') return value.toString();
                if (ch < 0x20) throw invalid();
                if (ch == '\\') {
                    if (index == body.length()) throw invalid();
                    switch (body.charAt(index++)) {
                        case '"': ch = '"'; break;
                        case '\\': ch = '\\'; break;
                        case '/': ch = '/'; break;
                        case 'n': ch = '\n'; break;
                        case 'r': ch = '\r'; break;
                        case 't': ch = '\t'; break;
                        case 'u': ch = hex(); break;
                        default: throw invalid(); // Also disallow escaped backspace and form feed.
                    }
                }
                if (value.length() == limit) throw invalid();
                value.append(ch);
            }
            throw invalid();
        }

        char hex() throws IOException {
            if (body.length() - index < 4) throw invalid();
            int result = 0;
            for (int i = 0; i < 4; i++) {
                char ch = body.charAt(index++);
                int n = ch >= '0' && ch <= '9' ? ch - '0'
                        : ch >= 'a' && ch <= 'f' ? ch - 'a' + 10
                        : ch >= 'A' && ch <= 'F' ? ch - 'A' + 10 : -1;
                if (n < 0) throw invalid();
                result = (result << 4) | n;
            }
            return (char) result;
        }
    }

    private static boolean usable(String text) {
        if (text == null) return false;
        boolean visible = false;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0xd800 && cp <= 0xdfff) || (Character.isISOControl(cp) && cp != '\t' && cp != '\n' && cp != '\r')
                    || (cp >= 0x202a && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069)) return false;
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp) && Character.getType(cp) != Character.FORMAT)
                visible = true;
        }
        return visible;
    }

    private static IOException invalid() { return new IOException("Could not validate the card draft response."); }
}
