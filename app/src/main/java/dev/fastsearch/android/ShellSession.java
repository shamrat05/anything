package dev.fastsearch.android;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.regex.Pattern;

/** One running Android shell. Commands share its folder and variables, as they do in a terminal window. */
final class ShellSession {
    interface Listener {
        void text(String part);
        void done(int code, String folder);
        /** The shell itself ended, for example after "exit" or a refused root request. */
        void ended();
    }

    private static final Pattern ESCAPES = Pattern.compile("\u001b(?:\\[[0-9;?]*[ -/]*[@-~]|\\][^\u0007]*\u0007|[()][A-Z0-9])");
    private final Process process;
    private final OutputStream input;
    private final Listener listener;
    private final String mark = "__" + UUID.randomUUID().toString().replace("-", "") + ":";
    private volatile boolean closed;

    ShellSession(boolean root, File folder, File home, Listener listener) throws IOException {
        this.listener = listener;
        ProcessBuilder start = (root ? IndexRootScanner.rootCommand(IndexRootScanner.suBinary(), "exec /system/bin/sh")
                : new ProcessBuilder("/system/bin/sh")).redirectErrorStream(true);
        start.environment().put("HOME", home.getAbsolutePath());
        start.environment().put("TERM", "dumb");
        if (!root && folder.isDirectory() && folder.canRead()) start.directory(folder);
        process = start.start();
        input = process.getOutputStream();
        Thread reader = new Thread(this::read, "shell-output");
        reader.setDaemon(true);
        reader.start();
        send((root ? "cd " + quote(folder.getAbsolutePath()) + " 2>/dev/null\n" : "") + finish());
    }

    /** Runs in the same shell, with nothing to read, so a command cannot swallow the ones after it. */
    void run(String line) throws IOException { send("eval " + quote(line) + " </dev/null\n" + finish()); }
    void close() {
        closed = true;
        process.destroy();
    }

    private String finish() { return "printf '\\n" + mark + "%s:%s\\n' \"$?\" \"$PWD\"\n"; }
    private void send(String text) throws IOException {
        input.write(text.getBytes(StandardCharsets.UTF_8));
        input.flush();
    }
    static String quote(String value) { return "'" + value.replace("'", "'\\''") + "'"; }

    private void read() {
        StringBuilder held = new StringBuilder();
        char[] buffer = new char[8192];
        try (Reader output = new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)) {
            for (int count; (count = output.read(buffer)) >= 0; ) {
                held.append(buffer, 0, count);
                for (int at; (at = held.indexOf("\n" + mark)) >= 0; ) {
                    int end = held.indexOf("\n", at + 1);
                    if (end < 0) break;
                    emit(held.substring(0, at));
                    String[] result = held.substring(at + 1 + mark.length(), end).split(":", 2);
                    held.delete(0, end + 1);
                    if (!closed) listener.done(Integer.parseInt(result[0]), result[1]);
                }
                // Keep back only what could still turn into the end mark.
                int keep = held.indexOf("\n" + mark);
                if (keep < 0) {
                    keep = held.lastIndexOf("\n");
                    if (keep < 0 || !mark.startsWith(held.substring(keep + 1))) keep = held.length();
                }
                emit(held.substring(0, keep));
                held.delete(0, keep);
            }
        } catch (IOException | RuntimeException gone) { /* The shell was closed. */ }
        if (!closed) listener.ended();
    }
    private void emit(String part) {
        if (closed || part.isEmpty()) return;
        listener.text(ESCAPES.matcher(part).replaceAll("").replace("\r\n", "\n"));
    }
}
