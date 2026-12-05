package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Visible local picker and script review only. No Intent input path and no script or shell IPC. */
public final class LocalScriptActivity extends Activity {
    static final String LABEL = "Local scripts";
    private static final int PICK_SCRIPT = 310;
    private static final String STORAGE_PROVIDER = "com.android.externalstorage.documents";
    private static final String PROVIDER_APP = "com.android.externalstorage";
    private static final String PROBE_FOLDER = "primary:Download/Anything-Script-Probe";
    private static boolean probeInitialFolder;

    /** Not an intent shortcut or grant: instrumentation may hint one synthetic picker folder. */
    static void setInitialFolderForProbe(android.content.Context context, boolean enabled) {
        if (!BuildConfig.DEBUG || !context.getPackageName().endsWith(".fresh")
                || Looper.myLooper() != Looper.getMainLooper())
            throw new IllegalStateException("Isolated debug instrumentation only.");
        probeInitialFolder = enabled;
    }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private UiTheme theme;
    private ToolWorkbenchUi ui;
    private TextView status, file, source, output, outputHeading;
    private Button choose, run, cancel, sourceJump, outputJump, copy;
    private LinearLayout resultPanel, outputAnchor;
    private LocalScript.Program program;
    private Job job;
    private AlertDialog approval;
    private boolean visible, dead, picking;

    private static final class Job {
        final AtomicBoolean cancelled = new AtomicBoolean();
        final CancellationSignal permission = new CancellationSignal();
        final boolean running;
        Job(boolean running) { this.running = running; }
        void cancel() {
            cancelled.set(true);
            permission.cancel();
        }
    }

    @Override protected void onCreate(Bundle state) {
        theme = UiTheme.apply(this);
        super.onCreate(state);
        if (!BuildConfig.DEBUG) { finish(); return; }
        theme.bars(this);
        ui = new ToolWorkbenchUi(this,theme);
        LinearLayout root = ui.page(LABEL, "On-device built-ins");
        LinearLayout body = ui.scrollingBody(root);
        LinearLayout actions = ui.section(body);
        actions.addView(ui.heading("Open and review", 16));
        ui.add(actions, ui.text("Built-ins only. Not Android shell. No root, network, or file writes.", 13, theme.muted), 4, 8);
        LinearLayout controls = ui.row();
        choose = ui.action("Choose .sh", false, this::choose);
        run = ui.action("Run once", true, this::reviewRun);
        cancel = ui.action("Cancel", false, () -> cancelJob(false));
        ui.split(controls,choose); ui.split(controls,run);
        actions.addView(controls);
        ui.add(actions,cancel,8,0);
        status = ui.text("Pick a .sh file from Internal storage or an SD card. For downloads, open Internal storage › Download. Nothing runs when you open it.", 14, theme.muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        if (!verifiedDescriptorAvailable())
            status.setText(R.string.ui_reading_local_scripts_safely_requires_android_11_or_newer);
        ui.add(actions,status,8,0);
        LinearLayout links=ui.row();
        sourceJump=ui.action("Go to source",false,()->ui.reveal(file));
        outputJump=ui.action("Go to output",false,()->ui.reveal(outputAnchor));
        ui.split(links,sourceJump);ui.split(links,outputJump);ui.add(actions,links,8,0);

        LinearLayout preview = ui.section(body);
        file = ui.heading("Script preview", 16);
        source = ui.text("", 14, theme.ink);
        source.setTypeface(Typeface.MONOSPACE);
        source.setTextIsSelectable(true);
        outputHeading = ui.heading("Output", 16);
        output = ui.text("", 14, theme.ink);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        preview.addView(file);
        ui.add(preview, source, 6, 0);
        resultPanel=ui.section(body);
        outputAnchor=ui.column();outputAnchor.addView(outputHeading);
        resultPanel.addView(outputAnchor);
        copy=ui.action("Copy output",false,()->ui.copyOutput(output,visible&&!dead&&job==null&&approval==null));
        ui.add(outputAnchor, copy, 6, 0);
        ui.add(resultPanel, output, 8, 0);
        setContentView(root);
        setOutput(null);
        updateControls();
    }

    @Override protected void onResume() { super.onResume(); visible = true; updateControls(); }

    @Override protected void onPause() {
        visible = false;
        if (approval != null) { approval.dismiss(); approval = null; }
        if (job != null && job.running) cancelJob(true);
        updateControls();
        super.onPause();
    }

    @Override protected void onStop() {
        cancelJob(true);
        super.onStop();
    }

    @Override protected void onDestroy() {
        dead = true;
        cancelJob(true);
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private static boolean verifiedDescriptorAvailable() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
    }

    private void choose() {
        if (!verifiedDescriptorAvailable()) return;
        if (!visible || dead || job != null || picking) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (probeInitialFolder && getPackageName().endsWith(".fresh"))
            picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(STORAGE_PROVIDER, PROBE_FOLDER));
        picking = true;
        try { startActivityForResult(picker, PICK_SCRIPT); }
        catch (RuntimeException unavailable) { picking = false; status.setText(R.string.ui_android_s_local_file_picker_is_unavailable); }
        updateControls();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_SCRIPT || dead || isFinishing()) return;
        picking = false;
        Uri uri = data == null ? null : data.getData();
        if (result == RESULT_OK && uri != null) read(uri);
        else updateControls();
    }

    private void read(Uri uri) {
        if (job != null || dead) return;
        program = null;
        file.setText(R.string.ui_script_preview);
        source.setText("");
        setOutput(null);
        status.setText(R.string.ui_reading_the_selected_script);
        Job reading = new Job(false);
        job = reading;
        updateControls();
        final android.content.Context context = getApplicationContext();
        worker.execute(() -> {
            String pickedName = null, body = null, message;
            LocalScript.Program parsed = null;
            try {
                // A provider supplied this descriptor. Without F_GETFL we cannot
                // verify read-only mode; do not inspect or execute it.
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R)
                    throw new IOException("Reading local scripts safely requires Android 11 or newer.");
                String id = trustedDocument(context, uri);
                pickedName = id.substring(Math.max(id.lastIndexOf('/'), id.indexOf(':')) + 1);
                try (ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "r", reading.permission)) {
                    if (descriptor == null) throw new IOException("No local file returned.");
                    java.io.FileDescriptor fd = descriptor.getFileDescriptor();
                    StructStat stat = Os.fstat(fd);
                    int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
                    if (!OsConstants.S_ISREG(stat.st_mode) || (flags & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY
                            || stat.st_size < 0 || stat.st_size > LocalScript.SOURCE_LIMIT)
                        throw new IOException("The selected script must be a regular, read-only file up to 64 KiB.");
                    String identity = RootFileProvider.identity(stat);
                    Os.lseek(fd, 0, OsConstants.SEEK_SET);
                    try (ParcelFileDescriptor.AutoCloseInputStream input = new ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd))) {
                        body = LocalScript.read(input, reading.cancelled::get);
                    }
                    if (!identity.equals(RootFileProvider.identity(Os.fstat(fd)))) {
                        body = null;
                        throw new IOException("The script changed while reading. Choose it again.");
                    }
                }
                parsed = LocalScript.compile(body);
                message = parsed.commands() == 0 ? "No supported commands in this script."
                        : "Ready to review. Supports echo, printf, variables, true, false, set, sleep and exit.";
            } catch (LocalScript.Unsupported unsupported) {
                message = "Preview only. " + unsupported.getMessage();
            } catch (IOException | SecurityException denied) {
                message = denied instanceof SecurityException ? "Android did not allow reading this local script." : denied.getMessage();
            } catch (Exception failure) {
                message = "The selected file could not be read safely.";
            }
            String name = pickedName, raw = body, info = message;
            LocalScript.Program checked = parsed;
            main.post(() -> {
                if (dead || job != reading) return;
                job = null;
                if (reading.cancelled.get()) { status.setText(R.string.ui_reading_cancelled); updateControls(); return; }
                if (name != null) file.setText(safePreview(name));
                if (raw != null) source.setText(safePreview(raw));
                program = checked;
                status.setText(info == null ? "The selected file could not be opened." : info);
                updateControls();
            });
        });
    }

    private void reviewRun() {
        if (!visible || dead || job != null || program == null || program.commands() == 0 || approval != null) return;
        LocalScript.Program selected = program;
        approval = new AlertDialog.Builder(this)
                .setTitle("Run the reviewed script once?")
                .setMessage("Runs the exact preview in Anything’s local built-in runner. It cannot open other files, start processes, use root or go online. It stops after 5 seconds or 16,384 output characters.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Run once", (dialog, which) -> {
                    if (visible && !dead && job == null && program == selected) launch(selected);
                }).create();
        approval.setOnDismissListener(d -> approval = null);
        ui.showConfirmation(approval);
    }

    private void launch(LocalScript.Program selected) {
        Job running = new Job(true);
        job = running;
        status.setText(R.string.ui_running_locally);
        setOutput(null);
        updateControls();
        worker.execute(() -> {
            LocalScript.Result result = selected.run(running.cancelled::get);
            main.post(() -> {
                if (dead || job != running) return;
                job = null;
                if (running.cancelled.get() || result.status == LocalScript.Status.CANCELLED) status.setText(R.string.ui_run_cancelled);
                else if (result.status == LocalScript.Status.EXITED) status.setText("Finished · Exit " + result.exitCode);
                else status.setText(result.message);
                boolean cancelled=running.cancelled.get()||result.status==LocalScript.Status.CANCELLED;
                setOutput(cancelled?null:result.output);
                updateControls();
            });
        });
    }

    private void cancelJob(boolean leaving) {
        Job active = job;
        if (active != null) {
            active.cancel();
            if (!leaving && status != null) status.setText(active.running ? "Cancelling run…" : "Cancelling read…");
            updateControls();
        }
    }

    private void updateControls() {
        if (choose == null) return;
        choose.setEnabled(verifiedDescriptorAvailable() && visible && !picking && job == null);
        run.setEnabled(visible && !picking && job == null && program != null && program.commands() > 0);
        cancel.setEnabled(visible && job != null && !job.cancelled.get());
        cancel.setVisibility(job == null ? View.GONE : View.VISIBLE);
        sourceJump.setVisibility(source.length()==0?View.GONE:View.VISIBLE);
        outputJump.setEnabled(visible&&job==null);
        copy.setEnabled(visible&&job==null);
    }

    private void setOutput(String value) {
        resultPanel.setVisibility(value==null?View.GONE:View.VISIBLE);
        outputJump.setVisibility(value==null?View.GONE:View.VISIBLE);
        copy.setVisibility(WorkbenchOutputPolicy.copyable(value)?View.VISIBLE:View.GONE);
        output.setText(value==null?"":value.isEmpty()?"No output.":value);
    }

    private static String trustedDocument(android.content.Context context, Uri uri) throws IOException {
        if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || !STORAGE_PROVIDER.equals(uri.getAuthority())
                || !DocumentsContract.isDocumentUri(context, uri))
            throw new IOException("Choose the script from Internal storage or your SD card, not a cloud provider.");
        ProviderInfo provider = context.getPackageManager().resolveContentProvider(STORAGE_PROVIDER, 0);
        if (provider == null || !PROVIDER_APP.equals(provider.packageName) || provider.applicationInfo == null
                || (provider.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0)
            throw new IOException("The standard local storage provider could not be verified on this device.");
        final String id;
        try { id = DocumentsContract.getDocumentId(uri); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid local document."); }
        if (!LocalScript.localScriptId(id)) throw new IOException("Select a local file ending in .sh.");
        return id;
    }

    private static String safePreview(String preview) {
        StringBuilder visible = new StringBuilder(preview.length());
        for (int i = 0; i < preview.length(); ) {
            int cp = preview.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) == Character.FORMAT || Character.isISOControl(cp) && cp != '\n' && cp != '\t')
                visible.append('�');
            else visible.appendCodePoint(cp);
        }
        return visible.toString();
    }

}
