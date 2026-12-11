package dev.fastsearch.android;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Small, deliberately incomplete shell syntax. No shell process, OS command, file or network API. */
final class LocalScript {
    static final int SOURCE_LIMIT = 64 * 1024;
    static final int OUTPUT_LIMIT = 16 * 1024;
    static final int COMMAND_LIMIT = 256;
    static final long TIME_LIMIT_MS = 5_000;
    private static final int MAX_LINE = 4096;
    private static final int MAX_VALUE = 4096;
    private static final Pattern ASSIGN = Pattern.compile("^([A-Za-z_][A-Za-z0-9_]*)=");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern SLEEP = Pattern.compile("[0-9]{1,2}(?:\\.[0-9]{1,3})?");

    enum Status { EXITED, CANCELLED, TIMED_OUT, OUTPUT_LIMIT, SCRIPT_ERROR }

    static final class Result {
        final Status status;
        final int exitCode;
        final String output, message;
        Result(Status status, int exitCode, String output, String message) {
            this.status = status; this.exitCode = exitCode; this.output = output; this.message = message;
        }
    }

    static final class Unsupported extends Exception {
        private static final long serialVersionUID = 1L;
        final int line;
        Unsupported(int line, String reason) { super("Line " + line + ": " + reason); this.line = line; }
    }

    static final class Program {
        private final List<Step> steps;
        Program(List<Step> steps) { this.steps = steps; }
        int commands() { return steps.size(); }

        Result run(BooleanSupplier cancelled) {
            long start = System.nanoTime();
            StringBuilder output = new StringBuilder();
            Map<String, String> vars = new HashMap<>();
            int previous = 0, line = 0;
            boolean stopOnError = false;
            try {
                for (Step step : steps) {
                    stopIfNeeded(cancelled, start);
                    line = step.line;
                    if (step.variable != null) {
                        String value = step.arguments.isEmpty() ? "" : step.arguments.get(0).expand(vars, previous);
                        if (vars.size() >= 64 && !vars.containsKey(step.variable))
                            throw new Stop(Status.SCRIPT_ERROR, "Too many variables.");
                        vars.put(step.variable, value);
                        previous = 0;
                        continue;
                    }
                    List<String> argv = new ArrayList<>(step.arguments.size());
                    for (Word word : step.arguments) {
                        stopIfNeeded(cancelled, start);
                        argv.add(word.expand(vars, previous));
                    }
                    int status = 0;
                    switch (step.command) {
                        case "echo":
                            boolean newline = argv.isEmpty() || !"-n".equals(argv.get(0));
                            for (int i = newline ? 0 : 1; i < argv.size(); i++) {
                                if (i > (newline ? 0 : 1)) append(output, " ");
                                append(output, argv.get(i));
                            }
                            if (newline) append(output, "\n");
                            break;
                        case "printf": print(output, argv); break;
                        case "true": break;
                        case "false": status = 1; break;
                        case "set": stopOnError = "-e".equals(argv.get(0)); break;
                        case "exit":
                            return new Result(Status.EXITED, argv.isEmpty() ? previous : number(argv.get(0), 0, 255),
                                    output.toString(), "");
                        case "sleep":
                            String duration = argv.get(0);
                            if (!SLEEP.matcher(duration).matches() || Double.parseDouble(duration) > 2)
                                throw new Stop(Status.SCRIPT_ERROR, "Sleep accepts 0 to 2 seconds.");
                            long end = System.nanoTime() + (long) (Double.parseDouble(duration) * 1_000_000_000L);
                            while (System.nanoTime() < end) {
                                stopIfNeeded(cancelled, start);
                                long remaining = end - System.nanoTime();
                                if (remaining > 0) try {
                                    Thread.sleep(Math.min(25L, Math.max(1L, remaining / 1_000_000L)));
                                } catch (InterruptedException stopped) {
                                    Thread.currentThread().interrupt();
                                    throw new Stop(Status.CANCELLED, "");
                                }
                            }
                            break;
                        default: throw new AssertionError("Unvalidated built-in");
                    }
                    previous = status;
                    if (stopOnError && previous != 0) return new Result(Status.EXITED, previous, output.toString(), "");
                }
                stopIfNeeded(cancelled, start);
                return new Result(Status.EXITED, previous, output.toString(), "");
            } catch (Stop stopped) {
                String message = stopped.getMessage();
                return new Result(stopped.status, -1, output.toString(),
                        stopped.status == Status.SCRIPT_ERROR ? "Line " + line + ": " + message : message);
            }
        }
    }

    private LocalScript() {}

    /** Standard external-storage DocumentsProvider IDs only; no cloud, virtual/root URI or path fallback. */
    static boolean localScriptId(String id) {
        if (id == null || id.length() > 4096 || id.indexOf('\\') >= 0) return false;
        int colon = id.indexOf(':');
        if (colon <= 0 || colon == id.length() - 1 || id.indexOf(':', colon + 1) >= 0) return false;
        String volume = id.substring(0, colon), path = id.substring(colon + 1);
        if (!"primary".equals(volume) && !volume.matches("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) return false;
        if (!path.toLowerCase(java.util.Locale.ROOT).endsWith(".sh")) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
            for (int i = 0; i < part.length(); i++)
                if (Character.isISOControl(part.charAt(i)) || Character.getType(part.charAt(i)) == Character.FORMAT) return false;
        }
        return true;
    }

    /** Input is read at most one byte over the cap. No replacement decoding or incomplete preview. */
    static String read(InputStream input, BooleanSupplier cancelled) throws IOException, Unsupported {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (;;) {
            if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new IOException("Reading cancelled.");
            int count = input.read(buffer, 0, Math.min(buffer.length, SOURCE_LIMIT + 1 - bytes.size()));
            if (count < 0) break;
            if (count == 0) throw new IOException("The local script returned no data.");
            bytes.write(buffer, 0, count);
            if (bytes.size() > SOURCE_LIMIT) throw new IOException("Scripts larger than 64 KiB cannot be opened here.");
        }
        try {
            String source = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            if (source.startsWith("\uFEFF")) source = source.substring(1);
            return source.replace("\r\n", "\n");
        } catch (CharacterCodingException invalid) {
            throw new IOException("Open a plain UTF-8 shell script.", invalid);
        }
    }

    static Program compile(String source) throws Unsupported {
        if (source.length() > SOURCE_LIMIT) throw new Unsupported(1, "Script exceeds the size limit.");
        List<Step> steps = new ArrayList<>();
        int line = 0;
        for (String raw : source.split("\n", -1)) {
            line++;
            if (raw.length() > MAX_LINE) throw new Unsupported(line, "Line exceeds 4,096 characters.");
            for (int i = 0; i < raw.length(); ) {
                int cp = raw.codePointAt(i);
                i += Character.charCount(cp);
                if ((Character.isISOControl(cp) && cp != '\t') || Character.getType(cp) == Character.FORMAT)
                    throw new Unsupported(line, "Hidden or control characters are not allowed.");
            }
            String input = raw.trim();
            if (input.isEmpty() || input.startsWith("#")) continue;
            if (steps.size() == COMMAND_LIMIT) throw new Unsupported(line, "Only 256 commands can run at once.");
            Matcher assign = ASSIGN.matcher(input);
            if (assign.find()) {
                List<Word> value = words(input.substring(assign.end()), line);
                if (value.size() > 1) throw new Unsupported(line, "A variable must have one quoted or unspaced value.");
                steps.add(new Step(null, assign.group(1), value, line));
                continue;
            }
            List<Word> tokens = words(input, line);
            if (tokens.isEmpty()) continue;
            String name = tokens.remove(0).literal();
            if (name == null) throw new Unsupported(line, "Command names cannot use variable expansion.");
            int count = tokens.size();
            switch (name) {
                case "echo": break;
                case "printf":
                    if (count == 0) throw new Unsupported(line, "printf needs a format.");
                    break;
                case "true": case "false":
                    if (count != 0) throw new Unsupported(line, "This command does not take arguments.");
                    break;
                case "exit":
                    if (count > 1) throw new Unsupported(line, "exit takes one optional status.");
                    break;
                case "sleep":
                    if (count != 1) throw new Unsupported(line, "sleep needs one duration.");
                    break;
                case "set":
                    if (count != 1 || !Arrays.asList("-e", "+e").contains(tokens.get(0).literal()))
                        throw new Unsupported(line, "Only set -e and set +e are supported.");
                    break;
                default: throw new Unsupported(line, "Only local built-in commands can run here.");
            }
            steps.add(new Step(name, null, tokens, line));
        }
        return new Program(steps);
    }

    private static final class Step {
        final String command, variable;
        final List<Word> arguments;
        final int line;
        Step(String command, String variable, List<Word> arguments, int line) {
            this.command = command; this.variable = variable; this.arguments = arguments; this.line = line;
        }
    }

    private static final class Segment {
        final String text;
        final boolean variable;
        Segment(String text, boolean variable) { this.text = text; this.variable = variable; }
    }

    private static final class Word {
        final List<Segment> parts = new ArrayList<>();
        String literal() {
            StringBuilder value = new StringBuilder();
            for (Segment part : parts) {
                if (part.variable) return null;
                value.append(part.text);
            }
            return value.toString();
        }
        String expand(Map<String, String> values, int status) throws Stop {
            StringBuilder value = new StringBuilder();
            for (Segment part : parts) {
                String next = part.variable ? ("?".equals(part.text) ? Integer.toString(status)
                        : values.getOrDefault(part.text, "")) : part.text;
                if (next.length() > MAX_VALUE - value.length()) throw new Stop(Status.SCRIPT_ERROR, "Expanded value is too long.");
                value.append(next);
            }
            return value.toString();
        }
    }

    private static List<Word> words(String input, int line) throws Unsupported {
        List<Word> result = new ArrayList<>();
        StringBuilder literal = new StringBuilder();
        Word current = new Word();
        boolean hasWord = false;
        char quote = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (quote == 0 && (c == ' ' || c == '\t')) {
                if (hasWord) {
                    addLiteral(current, literal);
                    result.add(current); current = new Word(); hasWord = false;
                    if (result.size() >= 64) throw new Unsupported(line, "Too many words on one line.");
                }
                continue;
            }
            if (quote == 0 && c == '#' && !hasWord) break;
            hasWord = true;
            if (c == quote) { quote = 0; continue; }
            if (quote == 0 && (c == '\'' || c == '"')) { quote = c; continue; }
            if (quote != '\'' && c == '\\') {
                if (++i == input.length()) throw new Unsupported(line, "Line continuation is not supported.");
                char next = input.charAt(i);
                if (quote == '"' && "$`\\\"".indexOf(next) < 0) literal.append('\\');
                literal.append(next);
                continue;
            }
            if (quote != '\'' && c == '$') {
                addLiteral(current, literal);
                int end = i + 1;
                if (end == input.length()) throw new Unsupported(line, "Use a named variable or quote the dollar sign.");
                char next = input.charAt(end);
                String variable;
                if (next == '?') { variable = "?"; i = end; }
                else if (next == '{') {
                    int close = input.indexOf('}', end + 1);
                    if (close < 0) throw new Unsupported(line, "Unclosed variable.");
                    variable = input.substring(end + 1, close); i = close;
                } else {
                    while (end < input.length() && variableChar(input.charAt(end))) end++;
                    variable = input.substring(i + 1, end); i = end - 1;
                }
                if (!"?".equals(variable) && !NAME.matcher(variable).matches())
                    throw new Unsupported(line, "Only simple named-variable expansion is supported.");
                current.parts.add(new Segment(variable, true));
                continue;
            }
            if ((quote == 0 && "|;&<>(){}[]*?~".indexOf(c) >= 0) || (quote != '\'' && c == '`'))
                throw new Unsupported(line, "Shell operators, substitutions, globs and redirects are not supported.");
            literal.append(c);
        }
        if (quote != 0) throw new Unsupported(line, "Unclosed quote.");
        if (hasWord) { addLiteral(current, literal); result.add(current); }
        return result;
    }

    private static boolean variableChar(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }

    private static void addLiteral(Word word, StringBuilder buffer) {
        if (buffer.length() > 0) { word.parts.add(new Segment(buffer.toString(), false)); buffer.setLength(0); }
    }

    private static int number(String value, int min, int max) throws Stop {
        try {
            if (!value.matches("-?[0-9]{1,10}")) throw new NumberFormatException();
            int number = Integer.parseInt(value);
            if (number < min || number > max) throw new NumberFormatException();
            return number;
        } catch (NumberFormatException fail) { throw new Stop(Status.SCRIPT_ERROR, "Invalid integer."); }
    }

    private static void print(StringBuilder out, List<String> argv) throws Stop {
        String format = argv.get(0);
        int argument = 1;
        int before;
        do {
            before = argument;
            for (int i = 0; i < format.length(); i++) {
                char c = format.charAt(i);
                if (c == '%' || c == '\\') {
                    if (++i >= format.length()) throw new Stop(Status.SCRIPT_ERROR, "Incomplete printf format.");
                    char next = format.charAt(i);
                    if (c == '%') {
                        if (next == '%') append(out, "%");
                        else if (next == 's') append(out, argument < argv.size() ? argv.get(argument++) : "");
                        else if (next == 'd') append(out, argument < argv.size()
                                ? Integer.toString(number(argv.get(argument++), Integer.MIN_VALUE, Integer.MAX_VALUE)) : "0");
                        else throw new Stop(Status.SCRIPT_ERROR, "printf supports %s, %d and %%.");
                    } else if (next == 'n') append(out, "\n");
                    else if (next == 't') append(out, "\t");
                    else if (next == '\\') append(out, "\\");
                    else throw new Stop(Status.SCRIPT_ERROR, "Unsupported printf escape.");
                } else if (Character.isHighSurrogate(c) && i + 1 < format.length()
                        && Character.isLowSurrogate(format.charAt(i + 1))) {
                    append(out, format.substring(i, i + 2)); i++;
                } else append(out, Character.toString(c));
            }
        } while (argument < argv.size() && argument > before);
        if (argument < argv.size()) throw new Stop(Status.SCRIPT_ERROR, "printf has no format for the extra arguments.");
    }

    private static void append(StringBuilder out, String value) throws Stop {
        if (value.length() > OUTPUT_LIMIT - out.length()) {
            int end = OUTPUT_LIMIT - out.length();
            if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
            out.append(value, 0, end);
            throw new Stop(Status.OUTPUT_LIMIT, "Output stopped at 16,384 characters.");
        }
        out.append(value);
    }

    private static void stopIfNeeded(BooleanSupplier cancel, long start) throws Stop {
        if (cancel.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new Stop(Status.CANCELLED, "");
        if (System.nanoTime() - start >= TIME_LIMIT_MS * 1_000_000L)
            throw new Stop(Status.TIMED_OUT, "Running stopped after 5 seconds.");
    }

    private static final class Stop extends Exception {
        private static final long serialVersionUID = 1L;
        final Status status;
        Stop(Status status, String message) { super(message); this.status = status; }
    }
}
