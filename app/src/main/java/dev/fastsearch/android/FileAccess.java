package dev.fastsearch.android;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Who may read, change and run a file: mode, owner, group and, as root, the security label. */
final class FileAccess {
    final int mode;
    final String owner, group, label;
    /** What this app itself can do without root. */
    final boolean reads, writes;

    private FileAccess(int mode, String owner, String group, String label, boolean reads, boolean writes) {
        this.mode = mode; this.owner = owner; this.group = group; this.label = label; this.reads = reads; this.writes = writes;
    }
    boolean may(int who, int what) { return (mode >> (2 - who) * 3 & 4 >> what) != 0; }
    String letters() { return letters(mode); }
    static String letters(int mode) {
        StringBuilder text = new StringBuilder(9);
        for (int bit = 8; bit >= 0; bit--) text.append((mode >> bit & 1) == 0 ? '-' : "xwr".charAt(bit % 3));
        if ((mode & 04000) != 0) text.setCharAt(2, (mode & 0100) == 0 ? 'S' : 's');
        if ((mode & 02000) != 0) text.setCharAt(5, (mode & 010) == 0 ? 'S' : 's');
        if ((mode & 01000) != 0) text.setCharAt(8, (mode & 1) == 0 ? 'T' : 't');
        return text.toString();
    }
    String octal() { return String.format(java.util.Locale.ROOT, "%04o", mode); }

    /** Off the main thread. Null when neither the app nor root can look at it. */
    static FileAccess read(String path, boolean root) {
        boolean reads = false, writes = false;
        try { reads = Os.access(path, OsConstants.R_OK); } catch (Exception denied) { /* Stays no. */ }
        try { writes = Os.access(path, OsConstants.W_OK); } catch (Exception denied) { /* Stays no. */ }
        if (root) {
            String line = run("stat -c '%a|%U|%G|%C' " + IndexRootScanner.quote(path), 1).get("");
            String[] part = line == null ? new String[0] : line.split("\\|", 4);
            if (part.length == 4) try {
                return new FileAccess(Integer.parseInt(part[0], 8), part[1], part[2], part[3].equals("?") ? "" : part[3], reads, writes);
            } catch (NumberFormatException other) { /* The plain look below still works. */ }
        }
        try {
            StructStat stat = Os.stat(path);
            return new FileAccess(stat.st_mode & 07777, name(stat.st_uid), name(stat.st_gid), "", reads, writes);
        } catch (Exception hidden) { return null; }
    }
    /** One look at a whole folder as root: the text shown under each name, by path. */
    static Map<String, String> folder(String folder) {
        String at = IndexRootScanner.quote(folder.equals("/") ? "" : folder);
        Map<String, String> found = new HashMap<>();
        for (Map.Entry<String, String> line : run("stat -c '%n|%a %U' " + at + "/* " + at + "/.[!.]*", 4000).entrySet()) {
            String[] part = line.getValue().split(" ", 2);
            if (part.length == 2) try { found.put(line.getKey(), letters(Integer.parseInt(part[0], 8)) + "  ·  " + part[1]); } catch (NumberFormatException other) { /* Not a stat line. */ }
        }
        return found;
    }
    /** Lines as name|value; a single answer is kept under the empty name. */
    private static Map<String, String> run(String command, int most) {
        Map<String, String> lines = new HashMap<>();
        Process process = null;
        try {
            process = IndexRootScanner.rootCommand(command + " 2>/dev/null").redirectErrorStream(false).start();
            process.getOutputStream().close();
            Process asked = process;
            Thread limit = new Thread(() -> { try { if (!asked.waitFor(6, TimeUnit.SECONDS)) asked.destroyForcibly(); } catch (InterruptedException ended) { asked.destroyForcibly(); } }, "access-limit");
            limit.setDaemon(true); limit.start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                for (String line; lines.size() < most && (line = reader.readLine()) != null; ) {
                    if (most == 1) { lines.put("", line); break; }
                    int cut = line.lastIndexOf('|');
                    if (cut > 0) lines.put(line.substring(0, cut), line.substring(cut + 1));
                }
            }
        } catch (Exception unavailable) { /* No root, no answer. */ }
        finally { if (process != null) process.destroy(); }
        return lines;
    }
    /** Android's fixed names; app users are written the way the shell writes them. */
    static String name(int id) {
        switch (id) {
            case 0: return "root";
            case 1000: return "system";
            case 1001: return "radio";
            case 1013: return "media";
            case 1015: return "sdcard_rw";
            case 1023: return "media_rw";
            case 1077: return "external_storage";
            case 1078: return "ext_data_rw";
            case 1079: return "ext_obb_rw";
            case 2000: return "shell";
            case 9997: return "everybody";
            default:
                int user = id / 100000, app = id % 100000;
                return app >= 10000 && app < 20000 ? "u" + user + "_a" + (app - 10000) : String.valueOf(id);
        }
    }
}
