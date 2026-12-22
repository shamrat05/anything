package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.os.Environment;
import android.view.View;
import android.widget.LinearLayout;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

/** Tools save into one folder that Anything shows like any other, and never over an existing file. */
final class ToolOutput {
    static final String FOLDER = "Documents/Anything";
    interface Writer { void write(OutputStream output) throws Exception; }

    static boolean available(Context context) { return FileIndex.hasAccess(context); }

    static File folder() { return new File(Environment.getExternalStorageDirectory(), FOLDER); }

    static File save(Context context, String title, String extension, Writer content) throws Exception {
        Files.createDirectories(folder().toPath());
        for (int copy = 1; copy < 1000; copy++) {
            File file = new File(folder(), clean(title) + (copy == 1 ? "" : " (" + copy + ")") + extension);
            OutputStream output;
            try { output = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); }
            catch (FileAlreadyExistsException taken) { continue; }
            boolean complete = false;
            try (OutputStream open = output) { content.write(open); complete = true; }
            finally { if (!complete) Files.deleteIfExists(file.toPath()); }
            MediaScannerConnection.scanFile(context.getApplicationContext(), new String[]{file.getPath()}, null, null);
            return file;
        }
        throw new IOException("Too many copies with this name.");
    }
    /** A new folder for results that are many files. */
    static File newFolder(String title) throws IOException {
        for (int copy = 1; copy < 1000; copy++) {
            File made = new File(folder(), clean(title) + (copy == 1 ? "" : " (" + copy + ")"));
            if (made.exists()) continue;
            Files.createDirectories(made.toPath());
            return made;
        }
        throw new IOException("Too many copies with this name.");
    }
    static String base(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
    private static String clean(String name) {
        String safe = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ").trim();
        while (safe.startsWith(".")) safe = safe.substring(1);
        if (safe.length() > 80) safe = safe.substring(0, 80).trim();
        return safe.isEmpty() ? "Anything" : safe;
    }

    /** The finished file as a card: tap to open it, or go straight to where it is. */
    static View card(Activity activity, UiTheme theme, File file) {
        ToolScreenStyle style = new ToolScreenStyle(activity, theme);
        boolean many = file.isDirectory();
        LinearLayout row = style.row(IconShape.of(activity, theme, many ? R.drawable.ic_folder : R.drawable.ic_check, 44), file.getName(), FOLDER, null, () -> {
            if (many) show(activity, file);
            else activity.startActivity(FileViewerActivity.intent(activity, null, file.getName(), file.getPath(), file.length()));
        });
        row.setBackground(AppSheet.shape(IconShape.card(theme, IconShape.GREEN), style.dp(24)));
        if (!many) row.addView(style.icon(R.drawable.ic_folder, activity.getString(R.string.tool_show_folder), () -> show(activity, file.getParentFile())),
                new LinearLayout.LayoutParams(style.dp(48), style.dp(48)));
        return row;
    }
    private static void show(Activity activity, File folder) {
        activity.startActivity(MainActivity.folderIntent(activity, folder.getPath()));
    }
    private ToolOutput() {}
}
