package dev.fastsearch.android;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Real local ZIP viewer direct editor and backup; owns and removes every fixture. */
public final class ArchiveEditedCopyProbe extends Instrumentation {
    private int assertions;
    private File fixture;
    private FileViewerActivity activity;

    private boolean shared, sharedAllowed;
    private long fixtureDevice, fixtureInode;
    private String writeback = "not tested";

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        shared = arguments != null && "true".equals(arguments.getString("shared"));
        sharedAllowed = arguments != null && "synthetic-zip-downloads".equals(arguments.getString("guard"));
        start();
    }
    @Override public void onStart() {
        boolean passed = false;
        StringBuilder report = new StringBuilder();
        try {
            exercise();
            passed = true;
        } catch (Throwable failure) {
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            report.append(trace);
        } finally {
            if (activity != null) runOnMainSync(activity::finish);
            cleanupFixture();
        }
        Bundle result = new Bundle();
        result.putBoolean("passed", passed);
        result.putInt("assertions", assertions);
        result.putString("writeback", writeback);
        result.putString("stream", report.append(passed ? "PASS " : "FAIL ").append(assertions)
                .append(" ZIP archive edit UI assertions.\n").toString());
        finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
    }

    private void exercise() throws Exception {
        Context context = getTargetContext();
        if (shared) {
            check(sharedAllowed && BuildConfig.DEBUG
                            && "com.callcraftstudio.anything.homewebqa.fresh".equals(context.getPackageName()),
                    "explicit isolated shared fixture guard");
        }
        File parent = (shared ? android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                : context.getCacheDir()).getCanonicalFile();
        File directory = new File(parent, (shared ? "Anything-ZipProbe-" : "ArchiveCopyProbe-") + java.util.UUID.randomUUID());
        check(directory.mkdir(), "create fresh synthetic fixture directory");
        android.system.StructStat stat = android.system.Os.lstat(directory.getPath());
        check(android.system.OsConstants.S_ISDIR(stat.st_mode) && directory.getPath().equals(directory.getCanonicalPath()),
                "fixture is a directory without symlinks");
        fixture = directory;
        fixtureDevice = stat.st_dev;
        fixtureInode = stat.st_ino;
        File source = new File(fixture, "Fixture.zip");
        File collision = new File(fixture, "Fixture - backup.zip");
        File backup = new File(fixture, "Fixture - backup (2).zip");
        byte[] collisionData = {77, 39, 10};
        Files.write(collision.toPath(), collisionData);
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(source))) {
            zip.putNextEntry(new ZipEntry("note.txt"));
            zip.write("\uFEFFOriginal text\r\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("folder/untouched.bin"));
            zip.write(new byte[]{43, 12, 33, 0});
            zip.closeEntry();
        }
        byte[] original = Files.readAllBytes(source.toPath());
        dev.fastsearch.core.FileEntry entry = new dev.fastsearch.core.FileEntry(source.getPath(), false, source.length(), source.lastModified());
        PreviewSession session = PreviewSession.create(java.util.Collections.singletonList(entry), entry.path(), false);
        Intent open = FileViewerActivity.intent(context, null, source.getName(), source.getPath(), source.length())
                .putExtra(PreviewSession.EXTRA, session.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        activity = (FileViewerActivity) startActivitySync(open);
        await(() -> onMain(() -> {
            ListView list = (ListView) field("archiveList");
            return list != null && list.getCount() == 2 && list.getChildCount() > 0;
        }), "local ZIP listing loads");
        onMain(() -> {
            ListView list = (ListView) field("archiveList");
            for (int i = 0; i < list.getCount(); i++) {
                View row = list.getChildAt(i - list.getFirstVisiblePosition());
                if (find(row, "note.txt", false) == null) continue;
                check(list.performItemClick(row, i, list.getAdapter().getItemId(i)), "one tap opens the archive member");
                return true;
            }
            throw new AssertionError("note.txt row was not visible");
        });
        await(() -> onMain(() -> {
            View field = find(sheet(), "ZIP text content", true);
            return field instanceof EditText && field.isShown();
        }), "editor loads UTF-8 text");
        onMain(() -> {
            View layout = sheet();
            EditText editor = (EditText) find(layout, "ZIP text content", true);
            check("Original text\n".contentEquals(editor.getText()), "original text made editable without BOM character");
            editor.setText("Updated text\nAnother line\n");
            View save = find(layout, "Save ZIP", false);
            check(save instanceof Button && save.isEnabled() && save.performClick(), "use visible Save ZIP action");
            return true;
        });
        await(() -> backup.isFile() && onMain(() -> sheet() == null)
                        || shared && onMain(() -> find(sheet(), "Save copy", false) != null),
                "direct save completes or explicitly offers shared-filesystem fallback");
        File revised;
        if (backup.isFile()) {
            writeback = shared ? "shared direct save and backup verified" : "private direct save and backup verified";
            check(Arrays.equals(original, Files.readAllBytes(backup.toPath())), "backup remains byte-identical to the pre-edit ZIP");
            revised = source;
        } else {
            writeback = "shared direct save unsupported; verified copy fallback";
            check(Arrays.equals(original, Files.readAllBytes(source.toPath())), "unsupported folder leaves source unchanged");
            onMain(() -> {
                View fallback = find(sheet(), "Save copy", false);
                check(fallback != null && fallback.performClick(), "explicitly choose copy fallback");
                return true;
            });
            revised = new File(fixture, "Fixture - edited.zip");
            await(() -> revised.isFile() && onMain(() -> sheet() == null), "fallback writes a verified revised ZIP");
            check(Arrays.equals(original, Files.readAllBytes(source.toPath())), "original unchanged after separate copy");
        }
        check(Arrays.equals(collisionData, Files.readAllBytes(collision.toPath())), "existing destination is never overwritten");
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(revised)) {
            ZipEntry member = zip.getEntry("note.txt");
            byte[] expected = "\uFEFFUpdated text\r\nAnother line\r\n".getBytes(StandardCharsets.UTF_8);
            byte[] actual = new byte[expected.length];
            try (java.io.DataInputStream input = new java.io.DataInputStream(zip.getInputStream(member))) {
                input.readFully(actual);
                check(Arrays.equals(actual, expected) && input.read() == -1, "original name has exact edited text with BOM and CRLF");
            }
        }
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(revised);
                java.io.InputStream untouched = zip.getInputStream(zip.getEntry("folder/untouched.bin"))) {
            check(untouched.read() == 43 && untouched.read() == 12 && untouched.read() == 33
                    && untouched.read() == 0 && untouched.read() == -1, "untouched archive member remains intact");
        }
        check(!new File(fixture, "note.txt").exists(), "does not extract the ZIP member to the folder");
        if (backup.isFile()) staleDraftDoesNotOverwrite(context, source);
    }

    private void staleDraftDoesNotOverwrite(Context context, File source) throws Exception {
        String path = source.getPath();
        String identity = RootFileProvider.identity(android.system.Os.lstat(path));
        ArchiveEditedCopy.Draft draft = ArchiveEditedCopy.open(path, identity, "note.txt");
        byte[] external = "Other writer's newer contents".getBytes(StandardCharsets.UTF_8);
        Files.write(source.toPath(), external);
        try {
            ArchiveEditedCopy.saveWithBackup(context, draft, "Not allowed over a changed ZIP");
            throw new AssertionError("stale editor overwrote changed source");
        } catch (java.io.IOException expected) {
            check(Arrays.equals(external, Files.readAllBytes(source.toPath())),
                    "a source changed after the editor opened is never replaced");
        }
    }

    private void cleanupFixture() {
        if (fixture == null) return;
        try {
            android.system.StructStat stat = android.system.Os.lstat(fixture.getPath());
            if (stat.st_dev != fixtureDevice || stat.st_ino != fixtureInode
                    || !android.system.OsConstants.S_ISDIR(stat.st_mode)) return;
            File[] files = fixture.listFiles();
            if (files == null) return;
            for (File item : files) {
                String name = item.getName();
                if (!name.equals("Fixture.zip") && !name.equals("Fixture - backup.zip")
                        && !name.equals("Fixture - backup (2).zip") && !name.equals("Fixture - edited.zip")
                        && !name.matches("[.]Fixture - pending edit [0-9a-f-]{36}[.]zip")) continue;
                android.system.StructStat child = android.system.Os.lstat(item.getPath());
                if (android.system.OsConstants.S_ISREG(child.st_mode)) java.nio.file.Files.deleteIfExists(item.toPath());
            }
            // Never recurse or remove files whose exact fixture names were not expected.
            File[] left = fixture.listFiles();
            if (left != null && left.length == 0) java.nio.file.Files.deleteIfExists(fixture.toPath());
        } catch (Exception ignored) { /* A failed cleanup must not escalate or touch another folder. */ }
    }

    private Object field(String name) throws Exception {
        java.lang.reflect.Field field = FileViewerActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(activity);
    }

    private View sheet() throws Exception {
        AppSheet current = (AppSheet) field("activeSheet");
        return current == null || !current.isShowing() || current.getWindow() == null ? null : current.getWindow().getDecorView();
    }

    private static View find(View root, String expected, boolean description) {
        if (root == null) return null;
        if (description ? expected.contentEquals(root.getContentDescription() == null ? "" : root.getContentDescription())
                : root instanceof TextView && expected.contentEquals(((TextView) root).getText())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = find(group.getChildAt(i), expected, description);
                if (child != null) return child;
            }
        }
        return null;
    }

    private interface Check { boolean call() throws Exception; }

    private boolean onMain(Check predicate) throws Exception {
        AtomicReference<Boolean> result = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        runOnMainSync(() -> {
            try { result.set(predicate.call()); }
            catch (Throwable failure) { error.set(failure); }
        });
        if (error.get() instanceof Exception) throw (Exception) error.get();
        if (error.get() != null) throw new AssertionError(error.get());
        return Boolean.TRUE.equals(result.get());
    }

    private void await(Check predicate, String detail) throws Exception {
        long until = SystemClock.elapsedRealtime() + 45_000;
        do {
            if (predicate.call()) { check(true, detail); return; }
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < until);
        check(false, detail);
    }

    private void check(boolean value, String detail) {
        if (!value) throw new AssertionError(detail);
        assertions++;
    }
}
