package dev.fastsearch.android;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.StatFs;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import dev.fastsearch.core.FileEntry;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/** Shared folder chooser for Files, a pane, and Paste; lists only directories from FileIndex. */
final class FolderPathDialog {
    private static final Comparator<FileEntry> ORDER = Comparator
            .comparing((FileEntry entry) -> entry.name, String.CASE_INSENSITIVE_ORDER).thenComparing(FileEntry::path);
    private final Context context;
    private final FileIndex index;
    private final UiTheme theme;
    private final UnaryOperator<String> normalize;
    private final Consumer<String> opened;
    private final Predicate<String> allowed;
    private final boolean showHidden;
    private final String current;
    private final Dialog dialog;
    private final boolean compact;
    private Button openFolder;
    private LinearLayout typedRow;
    private ScrollView locationScroll;
    private Button locationsButton;
    private boolean choosingLocation;
    private OnBackInvokedCallback compactBack;
    private final Map<TextView,String> capacityRows = new LinkedHashMap<>();
    private final EditText path;
    private final TextView status;
    private final LinearLayout content;
    private final Button mode;
    private final LinearLayout toolbar;
    private final FileIndex.Listener sizeListener=ignored->refreshSizeIndex();
    private final Map<String,String> roots;
    private final Map<String,StorageMapData.Scale> sizeScales=new HashMap<>();
    private Button sizeSort;
    private ScheduledThreadPoolExecutor sizeWorker;
    private Future<?> sizeJob;
    private FolderScopeSizes sizes=FolderScopeSizes.EMPTY;
    private List<FileEntry> sizeSnapshot;
    private int sizeTicket,sizeGeneration=-1,sort;
    private boolean sizesPending,sizeDisabled;
    private String[] sortLabels;
    private final View up;
    private Button overview;
    private final ListView list;
    private final FolderTree tree;
    private final boolean allowRootListing;
    private final List<FolderTree.Node> initialBranch;
    private final Rows adapter = new Rows();
    private final Map<FolderTree.Node, CancellationSignal> treeReads = new IdentityHashMap<>();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1,
            task -> new Thread(task, "folder-path"));
    private final Handler ui = new Handler(Looper.getMainLooper());
    private List<FileEntry> listedDirectories = Collections.emptyList(), suggestions = Collections.emptyList();
    private List<FolderTree.Row> treeRows = Collections.emptyList();
    private CancellationSignal cancellation;
    private ScheduledFuture<?> pending;
    private String listedFolder, parent, openError = "";
    private int revision;
    private boolean typed, closed, committing;

    FolderPathDialog(Context context, FileIndex index, String initial, UnaryOperator<String> normalize,
                     Consumer<String> opened, Runnable dismissed) {
        this(context, index, context.getString(R.string.folder_path_dialog_detail_go_to_folder), initial, normalize, opened, dismissed,
                defaultRoots(index, normalize), value -> true, true, true);
    }

    FolderPathDialog(Context context, FileIndex index, String title, String initial, UnaryOperator<String> normalize,
                     Consumer<String> opened, Runnable dismissed, Map<String, String> locations,
                     Predicate<String> allowed, boolean showHidden, boolean allowTyped) {
        this(context,index,title,initial,normalize,opened,dismissed,locations,allowed,showHidden,allowTyped,true);
    }

    FolderPathDialog(Context context, FileIndex index, String title, String initial, UnaryOperator<String> normalize,
                     Consumer<String> opened, Runnable dismissed, Map<String, String> locations,
                     Predicate<String> allowed, boolean showHidden, boolean allowTyped, boolean allowRootListing) {
        this(context,index,title,initial,normalize,opened,dismissed,locations,allowed,showHidden,allowTyped,allowRootListing,null);
    }

    // Every caller gets the same chooser; capacity paths add the space of each volume.
    FolderPathDialog(Context context, FileIndex index, String title, String initial, UnaryOperator<String> normalize,
                     Consumer<String> opened, Runnable dismissed, Map<String, String> locations,
                     Predicate<String> allowed, boolean showHidden, boolean allowTyped, boolean allowRootListing,
                     Map<String,String> capacityPaths) {
        compact = true;
        this.allowRootListing=allowRootListing;
        this.context = context;
        this.index = index;
        this.theme = UiTheme.resolve(context);
        this.normalize = normalize;
        this.opened = opened;
        this.allowed = allowed;
        this.showHidden = showHidden;
        roots = new LinkedHashMap<>();
        for (Map.Entry<String, String> location : locations.entrySet()) {
            String folder = normalize(location.getKey());
            if (folder != null && allowed.test(folder)) roots.putIfAbsent(folder, location.getValue());
        }
        String start = normalize(initial);
        if (start == null || !allowed.test(start)) {
            start = roots.isEmpty() ? normalize(Environment.getExternalStorageDirectory().getAbsolutePath())
                    : roots.keySet().iterator().next();
        }
        current = start;
        tree = new FolderTree(roots,context.getResources().getStringArray(R.array.folder_tree_labels));
        initialBranch = current == null || !allowed.test(current) ? Collections.emptyList() : tree.discloseCurrent(current);
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);

        content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(compact ? 16 : 14), compact ? dp(4) : 0,
                dp(compact ? 16 : 14), compact ? dp(12) : 0);
        if (compact) {
            content.setBackground(AppSheet.shape(theme.card, dp(22)));
            LinearLayout heading = new LinearLayout(context);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = text(title, 18);
            name.setTypeface(context.getResources().getFont(R.font.inter_semibold));
            heading.addView(name, new LinearLayout.LayoutParams(0, dp(48), 1));
            heading.addView(iconButton(R.drawable.ic_close, context.getString(R.string.folder_path_dialog_ui_close), this::dismiss),
                    new LinearLayout.LayoutParams(dp(48), dp(48)));
            content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        }
        content.setFocusableInTouchMode(true);
        toolbar = new LinearLayout(context);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        TextView location = text(current == null ? context.getString(R.string.folder_path_dialog_choose_a_folder) : current, 13);
        location.setSingleLine(); location.setEllipsize(TextUtils.TruncateAt.START);
        location.setPadding(dp(5), 0, dp(5), 0);
        if (compact) location.setTextColor(theme.muted);
        location.setContentDescription(context.getString(R.string.folder_path_dialog_current_folder, (current == null ? "unset" : current)));
        if (!compact) toolbar.addView(location, new LinearLayout.LayoutParams(0, dp(48), 1));
        if (allowTyped) {
            mode = compact ? compactButton(context.getString(R.string.folder_path_dialog_detail_enter_path), false) : new Controls.Key(context);
            if (!compact) { mode.setText(R.string.ui_type_path); mode.setAllCaps(false); }
            mode.setOnClickListener(v -> displayMode(!typed));
        } else mode = null;
        if (compact) {
            locationsButton = compactButton(context.getString(R.string.folder_path_dialog_detail_locations), false);
            locationsButton.setOnClickListener(v -> displayLocations(!choosingLocation));
            toolbar.addView(locationsButton, new LinearLayout.LayoutParams(0, dp(48), 1));
            if (mode != null) {
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(48), 1);
                params.setMarginStart(dp(8));
                toolbar.addView(mode, params);
            }
            content.addView(location, new LinearLayout.LayoutParams(-1, -2));
            location.setMinHeight(dp(28));
        } else if (mode != null) {
            toolbar.addView(mode, new LinearLayout.LayoutParams(-2, dp(48)));
        }
        content.addView(toolbar, new LinearLayout.LayoutParams(-1, -2));

        path = new Controls.Field(context);
        path.setHint(context.getString(R.string.folder_path_dialog_absolute_directory_path));
        path.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        path.setSingleLine(true);
        path.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        Runnable browseParent = () -> { if (parent != null) browseTyped(parent); };
        if (compact) {
            ImageButton parentButton = iconButton(R.drawable.ic_chevron_right, context.getString(R.string.folder_path_dialog_ui_parent_folder), browseParent);
            parentButton.setRotation(-90f);
            up = parentButton;
        } else {
            Button parentButton = new Controls.Key(context);
            parentButton.setText(R.string.browser_torrent_review_parent);
            parentButton.setAllCaps(false);
            parentButton.setOnClickListener(v -> browseParent.run());
            up = parentButton;
        }
        up.setVisibility(View.GONE);
        if (compact) {
            path.setTextSize(14);
            path.setTypeface(context.getResources().getFont(R.font.inter));
            path.setTextColor(theme.ink);
            path.setHintTextColor(theme.muted);
            path.setContentDescription(context.getString(R.string.folder_path_dialog_folder_path));
            path.setSelectAllOnFocus(false);
            path.setPadding(dp(12), 0, dp(12), 0);
            path.setBackground(outline(theme.surface, theme.line));
            path.setOnFocusChangeListener((v, focused) ->
                    path.setBackground(outline(theme.surface, focused ? theme.accent : theme.line)));
            path.setHint(context.getString(R.string.folder_path_dialog_storage));
            typedRow = new LinearLayout(context);
            typedRow.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams input = new LinearLayout.LayoutParams(0, dp(48), 1);
            input.setMarginEnd(dp(6));
            typedRow.addView(path, input);
            typedRow.addView(up, new LinearLayout.LayoutParams(dp(48), dp(48)));
            typedRow.setPadding(0, dp(6), 0, 0);
            typedRow.setVisibility(View.GONE);
            content.addView(typedRow, new LinearLayout.LayoutParams(-1, -2));
        } else {
            path.setVisibility(View.GONE);
            content.addView(path, new LinearLayout.LayoutParams(-1, dp(48)));
            content.addView(up, new LinearLayout.LayoutParams(-2, dp(48)));
        }
        status = text("", 12); status.setTextColor(theme.muted);
        status.setPadding(dp(5), dp(4), dp(5), dp(4)); status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status, new LinearLayout.LayoutParams(-1, -2));

        list = new ListView(context);
        list.setItemsCanFocus(true);
        if(compact)GroupedSurface.list(list,theme);else list.setDividerHeight(1);
        int available = context.getResources().getDisplayMetrics().heightPixels;
        content.addView(list, compact ? new LinearLayout.LayoutParams(-1, 0, 1)
                : new LinearLayout.LayoutParams(-1, Math.max(dp(96), Math.min(dp(360), available * 4 / 9))));
        list.setAdapter(adapter);

        if (compact) {
            addLocationRows(roots, capacityPaths);
            openFolder = compactButton(context.getString(capacityPaths == null ? R.string.folder_path_dialog_use_current_folder : R.string.folder_path_dialog_detail_open_folder), true);
            openFolder.setPadding(dp(22), 0, dp(22), 0);
            LinearLayout.LayoutParams lower = new LinearLayout.LayoutParams(-2, dp(48));
            lower.gravity = Gravity.END;
            lower.topMargin = dp(8);
            content.addView(openFolder, lower);
            dialog = new Dialog(context);
            // Older releases can still deliver a Back key, including on 33–35 when
            // predictive Back callbacks are not enabled by the system. Leave the tree
            // to default Dialog behavior; only a sub-mode consumes the key.
            if (Build.VERSION.SDK_INT < 36) dialog.setOnKeyListener((ignored, key, event) -> {
                if (key != KeyEvent.KEYCODE_BACK || !hasCompactBack()) return false;
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) displayMode(false);
                return true;
            });
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setContentView(content);
            dialog.setCanceledOnTouchOutside(true);
            Window window = dialog.getWindow();
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.setGravity(Gravity.CENTER);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.35f);
        } else {
            dialog = new AnythingDialog(context).setTitle(title).setView(content)
                    .setPositiveButton(context.getString(R.string.folder_path_dialog_use_current_folder), null).setNegativeButton(context.getString(R.string.folder_path_dialog_cancel), null).create();
        }
        FocusRing.install(dialog.getWindow(), theme);
        dialog.setOnDismissListener(ignored -> {
            clearCompactBack();
            closed = true;
            cancelRequest();
            cancelTreeReads();
            worker.shutdownNow();
            if(sizeWorker!=null){
                index.removeListener(sizeListener);
                cancelSizes();
                sizeWorker.shutdownNow();
            }
            ui.removeCallbacksAndMessages(null);
            dismissed.run();
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.setOnShowListener(ignored -> {
            positive().setOnClickListener(v -> {
                if (typed) go();
                else if (current != null) request(current, "", true);
            });
            positive().setEnabled(current != null && allowed.test(current));
            updateCompactBack();
        });
        path.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_GO) return false;
            go();
            return true;
        });
        path.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { if (typed && !committing) suggest(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
        content.requestFocus();
    }

    static Map<String, String> defaultRoots(FileIndex index, UnaryOperator<String> normalize) {
        LinkedHashMap<String, String> locations = new LinkedHashMap<>();
        String shared = normalize.apply(Environment.getExternalStorageDirectory().getAbsolutePath());
        locations.put(shared, "Internal storage");
        for (String directory : index.roots()) {
            String folder = normalize.apply(directory);
            locations.putIfAbsent(folder, "/".equals(folder) ? "Device root" : new File(folder).getName());
        }
        return locations;
    }

    void offerStorageOverview(Runnable action) {
        overview = new Controls.Key(context).worded();
        overview.setText(R.string.ui_storage_overview);
        overview.setAllCaps(false);
        overview.setOnClickListener(view -> { dismiss();action.run(); });
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-2,dp(48));place.gravity=Gravity.END;
        content.addView(overview,1,place);
    }

    /** Opt-in for Cleaner and Duplicate Finder only. This reads the filename index, not the disk. */
    FolderPathDialog withIndexedSizes() {
        if(sizeSort!=null)return this;
        sortLabels=context.getResources().getStringArray(R.array.folder_scope_sort_options);
        sizeSort=new Controls.Key(context).worded();
        sizeSort.setText(R.string.folder_scope_sort);
        sizeSort.setAllCaps(false);
        sizeSort.setMinWidth(dp(48));sizeSort.setMinimumWidth(dp(48));
        sizeSort.setPadding(dp(8),0,dp(8),0);
        describeSort();
        sizeSort.setOnClickListener(this::chooseSort);
        toolbar.addView(sizeSort,new LinearLayout.LayoutParams(-2,dp(48)));
        sizeWorker=new ScheduledThreadPoolExecutor(1,action->new Thread(action,"folder-scope-sizes"));
        sizeWorker.setRemoveOnCancelPolicy(true);
        sizeWorker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        sizesPending=true;
        return this;
    }

    private void describeSort() {
        sizeSort.setContentDescription(context.getString(R.string.folder_scope_sort_description,sortLabels[sort]));
        sizeSort.setTooltipText(sortLabels[sort]);
    }

    private void chooseSort(View view) {
        if(committing||closed)return;
        new AnythingDialog(context).setTitle(R.string.folder_scope_sort_title)
                .setSingleChoiceItems(sortLabels,sort,(choice,position)->{
                    sort=position;describeSort();refreshSizeRows();choice.dismiss();
                }).setNegativeButton(android.R.string.cancel,null).show();
    }

    private void cancelSizes() {
        sizeTicket++;
        if(sizeJob!=null)sizeJob.cancel(true);
        sizeJob=null;
    }

    private void refreshSizeIndex() {
        if(closed||sizeWorker==null)return;
        FileIndex.State snapshot=index.getState();
        int generation=index.folderSizeGeneration();
        boolean root=index.isRootEnabled();
        boolean sharedReadable=index.canUseFolderScopeSizeIndex();
        boolean usable=sharedReadable&&index.safeFolderSizeSnapshot(snapshot,root)&&snapshot.lastScanMillis>0;
        if(!usable){
            boolean pending=sharedReadable&&(!snapshot.loaded&&snapshot.error.isEmpty()||snapshot.scanning);
            if(!sizeDisabled||sizesPending!=pending){
                cancelSizes();sizeSnapshot=null;sizeDisabled=true;sizes=FolderScopeSizes.EMPTY;
                sizesPending=pending;refreshSizeRows();
            }
            return;
        }
        if(!sizeDisabled&&sizeSnapshot==snapshot.entries&&sizeGeneration==generation)return;
        cancelSizes();sizeDisabled=false;sizeSnapshot=snapshot.entries;sizeGeneration=generation;
        // Drop stale totals as soon as the index changes. The ordinary folder chooser stays usable.
        sizes=FolderScopeSizes.EMPTY;sizesPending=true;refreshSizeRows();
        Map<String,String> mappings=new LinkedHashMap<>();
        for(String folder:roots.keySet())mappings.put(folder,index.folderSizeIndexPath(folder));
        int ticket=sizeTicket;
        sizeJob=sizeWorker.submit(()->{
            try{
                FolderScopeSizes loaded=FolderScopeSizes.calculate(snapshot.entries,mappings,allowed,()->{
                    if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
                });
                ui.post(()->{
                    if(closed||ticket!=sizeTicket)return;
                    if(generation!=index.folderSizeGeneration()||snapshot.entries!=index.getState().entries
                            ||!index.canUseFolderScopeSizeIndex()){refreshSizeIndex();return;}
                    sizes=loaded;sizesPending=false;sizeJob=null;refreshSizeRows();
                });
            }catch(java.util.concurrent.CancellationException ignored){ /* A newer snapshot owns the view. */ }
        });
    }

    void show() {
        dialog.show();
        if(sizeWorker!=null){
            index.addListener(sizeListener);
            refreshSizeIndex();
        }
        if (compact) {
            android.util.DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            dialog.getWindow().setLayout(Math.min(metrics.widthPixels - dp(16), dp(560)),
                    Math.min(dp(530), Math.round(metrics.heightPixels * .78f)));
        }
        renderTree();
        // The deepest folder and its siblings become usable first, while ancestors fill in behind.
        for (int i = initialBranch.size() - 1; i >= 0; i--) if (initialBranch.get(i).expanded) readBranch(initialBranch.get(i));
    }

    void dismiss() { dialog.dismiss(); }

    private int dp(float value) { return Math.round(value * context.getResources().getDisplayMetrics().density); }

    private TextView text(String label, int size) {
        TextView view = new TextView(context);
        view.setText(label); view.setTextSize(size); view.setTextColor(theme.ink);
        view.setTypeface(context.getResources().getFont(R.font.inter));
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private RippleDrawable ripple(int fill) {
        return new RippleDrawable(ColorStateList.valueOf(theme.line),
                AppSheet.shape(fill, dp(18)), AppSheet.shape(Color.WHITE, dp(18)));
    }

    private String normalize(String input) {
        if (input == null || !input.startsWith("/") || input.indexOf(0) >= 0 || input.length() > 4096) return null;
        try {
            String result = normalize.apply(input);
            return result != null && result.startsWith("/") && result.indexOf(0) < 0 ? result : null;
        } catch (RuntimeException badPath) { return null; }
    }

    private void displayMode(boolean useTyped) {
        if (committing) return;
        typed = useTyped; choosingLocation = false; openError = "";
        cancelRequest();
        if (mode != null) mode.setText(typed ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_folder_tree) : compact ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_enter_path) : FolderPathDialog.this.context.getString(R.string.folder_path_dialog_type_path));
        if (compact) {
            locationsButton.setText(R.string.ui_locations);
            typedRow.setVisibility(typed ? View.VISIBLE : View.GONE);
            list.setVisibility(View.VISIBLE);
            locationScroll.setVisibility(View.GONE);
            positive().setEnabled(typed || current != null && allowed.test(current));
        } else {
            path.setVisibility(typed ? View.VISIBLE : View.GONE);
            positive().setText(typed ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_go) : FolderPathDialog.this.context.getString(R.string.folder_path_dialog_use_current_folder));
        }
        up.setVisibility(typed ? View.VISIBLE : View.GONE);
        if (typed) {
            if (compact) cancelTreeReads();
            String value = path.getText().toString();
            if (value.isEmpty() && current != null) browseTyped(current);
            else suggest(value);
            path.requestFocus();
            InputMethodManager ime = path.getContext().getSystemService(InputMethodManager.class);
            if (ime != null) ime.showSoftInput(path, InputMethodManager.SHOW_IMPLICIT);
        } else {
            hideKeyboard();
            renderTree();
            restartTreeReads();
        }
        if (overview != null) overview.setVisibility(useTyped ? View.GONE : View.VISIBLE);
        updateCompactBack();
    }

    private void displayLocations(boolean show) {
        if (committing) return;
        if (!show) { displayMode(false); return; }
        typed = false; choosingLocation = true; openError = "";
        cancelRequest();
        cancelTreeReads();
        hideKeyboard();
        typedRow.setVisibility(View.GONE);
        up.setVisibility(View.GONE);
        setStatus("");
        if (mode != null) mode.setText(R.string.ui_enter_path);
        locationsButton.setText(R.string.ui_folder_tree);
        list.setVisibility(View.GONE);
        locationScroll.setVisibility(View.VISIBLE);
        positive().setEnabled(current != null && allowed.test(current));
        measureLocations();
        updateCompactBack();
    }

    private boolean hasCompactBack() {
        return compact && (typed || choosingLocation);
    }

    private void updateCompactBack() {
        if (Build.VERSION.SDK_INT < 33 || !compact) return;
        if (!hasCompactBack() || closed || !dialog.isShowing()) {
            clearCompactBack();
        } else if (compactBack == null) {
            compactBack = () -> { if (!closed && hasCompactBack()) displayMode(false); };
            dialog.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, compactBack);
        }
    }

    private void clearCompactBack() {
        if (Build.VERSION.SDK_INT >= 33 && compactBack != null) {
            dialog.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(compactBack);
            compactBack = null;
        }
    }

    private void hideKeyboard() {
        InputMethodManager ime = path.getContext().getSystemService(InputMethodManager.class);
        if (ime != null) ime.hideSoftInputFromWindow(path.getWindowToken(), 0);
        path.clearFocus();
    }

    private Button positive() {
        return compact ? openFolder : ((AlertDialog) dialog).getButton(AlertDialog.BUTTON_POSITIVE);
    }

    private ImageButton iconButton(int icon, String label, Runnable action) {
        ImageButton button = new ImageButton(context);
        button.setImageResource(icon);
        button.setImageTintList(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{theme.line, theme.glyphInk()}));
        button.setContentDescription(label);
        button.setPadding(dp(14), dp(14), dp(14), dp(14));
        button.setBackground(ripple(Color.TRANSPARENT));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private Button compactButton(String label, boolean primary) {
        Controls.Key button = new Controls.Key(context);
        if (primary) button.strong();
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(context.getResources().getFont(R.font.inter_medium));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setTextColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{theme.muted, primary ? theme.primaryInk() : theme.ink}));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                primary ? theme.primaryAction(dp(24)) : AppSheet.shape(theme.expressive ? theme.container : theme.skeleton, dp(24)), null));
        return button;
    }

    private GradientDrawable outline(int fill, int stroke) {
        GradientDrawable drawable = AppSheet.shape(theme.expressive ? theme.container : fill, dp(24));
        if (stroke != theme.line) drawable.setStroke(dp(2), stroke);
        return drawable;
    }

    private void addLocationRows(Map<String,String> roots, Map<String,String> capacityPaths) {
        locationScroll = new ScrollView(context);
        locationScroll.setVisibility(View.GONE);
        LinearLayout locationRows = new LinearLayout(context);
        locationRows.setOrientation(LinearLayout.VERTICAL);
        locationScroll.addView(locationRows);
        content.addView(locationScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        for (Map.Entry<String,String> root : roots.entrySet()) {
            String folder = root.getKey();
            if (capacityPaths != null && !capacityPaths.containsKey(folder) && !"/".equals(folder)) continue;
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(56));
            row.setPadding(dp(12), dp(6), dp(12), dp(6));
            row.setBackground(ripple(theme.surface));
            row.setFocusable(true);
            row.setOnClickListener(v -> request(folder, "", true));
            TextView label = text(root.getValue(), 14);
            label.setTypeface(context.getResources().getFont(R.font.inter_medium));
            android.graphics.drawable.Drawable arrow = context.getDrawable(R.drawable.ic_chevron_right).mutate();
            arrow.setTint(theme.glyphInk());
            arrow.setBounds(0, 0, dp(16), dp(16));
            label.setCompoundDrawablesRelative(null, null, arrow, null);
            row.addView(label, new LinearLayout.LayoutParams(-1, -2));
            String capacity = capacityPaths == null ? null : capacityPaths.get(folder);
            if (capacity != null) {
                TextView details = text(FolderPathDialog.this.context.getString(R.string.folder_path_dialog_checking_space), 12);
                details.setTextColor(theme.muted);
                row.addView(details, new LinearLayout.LayoutParams(-1, -2));
                capacityRows.put(details, capacity);
            }
            LinearLayout.LayoutParams margin = new LinearLayout.LayoutParams(-1, -2);
            margin.topMargin = dp(6);
            locationRows.addView(row, margin);
        }
        if (locationRows.getChildCount() == 0)
            locationRows.addView(text(FolderPathDialog.this.context.getString(R.string.folder_path_dialog_no_readable_storage_locations), 13));
    }

    private void measureLocations() {
        worker.execute(() -> {
            for (Map.Entry<TextView,String> row : capacityRows.entrySet()) {
                if (Thread.currentThread().isInterrupted()) return;
                String value = FolderPathDialog.this.context.getString(R.string.folder_path_dialog_detail_space_unavailable);
                try {
                    StatFs stat = new StatFs(row.getValue());
                    long total = stat.getTotalBytes();
                    if (total > 0) {
                        long free = Math.max(0, Math.min(total, stat.getFreeBytes()));
                        long available = Math.max(0, Math.min(free, stat.getAvailableBytes()));
                        value = android.text.format.Formatter.formatShortFileSize(context, total - free) + " used · "
                               + android.text.format.Formatter.formatShortFileSize(context, available) + " available";
                    }
                } catch (RuntimeException unavailable) { /* A removable volume can disappear. */ }
                String measured = value;
                TextView details = row.getKey();
                ui.post(() -> { if (!closed) details.setText(measured); });
            }
        });
    }

    private void browseTyped(String folder) {
        path.setText(folder.endsWith("/") ? folder : folder + "/");
        path.setSelection(path.length());
        hideKeyboard();
    }

    private void toggle(FolderTree.Node node) {
        if (committing || !node.canExpand()) return;
        node.expanded = !node.expanded;
        openError = "";
        if (node.expanded) readOpen(node);
        else cancelBranch(node);
        renderTree();
    }

    private void readOpen(FolderTree.Node node) {
        if (!node.expanded) return;
        readBranch(node);
        for (FolderTree.Node child : node.children.values()) if (child.expanded) readOpen(child);
    }

    private void restartTreeReads() {
        for (FolderTree.Node root : tree.roots) readOpen(root);
    }

    private void cancelTreeReads() {
        for (Map.Entry<FolderTree.Node, CancellationSignal> item : treeReads.entrySet()) {
            item.getValue().cancel();
            item.getKey().loading = false;
        }
        treeReads.clear();
    }

    private void cancelBranch(FolderTree.Node node) {
        CancellationSignal read = treeReads.remove(node);
        if (read != null) { read.cancel(); node.loading = false; }
        for (FolderTree.Node child : node.children.values()) if (child.expanded) cancelBranch(child);
    }

    private void readBranch(FolderTree.Node node) {
        if (!node.canExpand() || node.loaded || node.loading || !allowed.test(node.path)) return;
        CancellationSignal reading = new CancellationSignal();
        treeReads.put(node, reading); node.loading = true; node.failed = false;
        worker.schedule(() -> {
            try {
                if (reading.isCanceled()) return;
                List<FileEntry> entries = directories(node.path, reading);
                ArrayList<String> folders = new ArrayList<>(entries.size());
                for (FileEntry entry : entries) folders.add(entry.path());
                ui.post(() -> {
                    if (closed || !treeReads.remove(node, reading)) return;
                    node.read(folders);
                    if (!typed && !choosingLocation) renderTree();
                });
            } catch (OperationCanceledException ignored) {
            } catch (IOException | SecurityException error) {
                ui.post(() -> {
                    if (closed || !treeReads.remove(node, reading)) return;
                    node.loading = false; node.failed = true;
                    if (!typed && !choosingLocation) renderTree();
                });
            }
        }, 0, TimeUnit.MILLISECONDS);
    }

    private List<FileEntry> directories(String folder, CancellationSignal reading) throws IOException {
        List<FileEntry> children = index.listFolder(folder, reading,allowRootListing);
        ArrayList<FileEntry> found = new ArrayList<>();
        for (FileEntry entry : children) {
            reading.throwIfCanceled();
            if (entry.directory && allowed.test(entry.path()) && (showHidden || !entry.name.startsWith("."))) found.add(entry);
        }
        found.sort(ORDER);
        return found;
    }

    private int compareFolders(String a,String nameA,String b,String nameB) {
        if(sort>=2){
            int order=FolderScopeSizes.compareSize(sizes.bytes(a),sizes.bytes(b),sort==2);
            if(order!=0)return order;
        }
        int order=String.CASE_INSENSITIVE_ORDER.compare(nameA,nameB);
        if(order==0)order=a.compareTo(b);
        return sort==1?-Integer.signum(order):order;
    }

    private void refreshSizeRows() {
        if(choosingLocation||committing)return;
        if(typed){
            String input=path.getText().toString();
            int slash=input.lastIndexOf('/');
            if(slash>=0&&listedFolder!=null&&listedFolder.equals(normalize(input.substring(0,slash+1))))
                showSuggestions(input.substring(slash+1).toLowerCase(Locale.ROOT));
        }else renderTree();
    }

    private String siblingGroup(String folder,boolean root) {
        if(root)return "";
        int slash=folder.lastIndexOf('/');
        return slash<=0?"/":folder.substring(0,slash);
    }

    private void rebuildSizeScales(){
        if(sizeSort==null)return;
        sizeScales.clear();
        if(typed){
            for(FileEntry entry:suggestions)addSizeScale(entry.path(),false);
        }else{
            for(FolderTree.Row entry:treeRows)if(entry.node!=null)addSizeScale(entry.node.path,entry.depth==0);
        }
    }

    private void addSizeScale(String folder,boolean root){
        long bytes=sizes.bytes(folder);
        if(bytes<0)return;
        String group=siblingGroup(folder,root);
        StorageMapData.Scale previous=sizeScales.get(group);
        sizeScales.put(group,previous==null?new StorageMapData.Scale(bytes,bytes)
                :new StorageMapData.Scale(Math.min(previous.min,bytes),Math.max(previous.max,bytes)));
    }

    private void renderTree() {
        if (typed || choosingLocation) return;
        String anchor=null;
        int first=list.getFirstVisiblePosition();
        int top=list.getChildCount()==0?0:list.getChildAt(0).getTop()-list.getPaddingTop();
        if(sizeSort!=null&&first>=0&&first<treeRows.size()&&treeRows.get(first).node!=null)
            anchor=treeRows.get(first).node.path;
        treeRows = sizeSort==null||sort==0?tree.rows():
                tree.rows((a,b)->compareFolders(a.path,a.name,b.path,b.name));
        rebuildSizeScales();
        if (!committing) setStatus(!openError.isEmpty() ? openError : treeRows.size() >= FolderTree.MAX_ROWS
                ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_collapse_a_branch_to_show_more_folders)
                : treeRows.isEmpty() ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_no_readable_locations) : "");
        adapter.notifyDataSetChanged();
        if(anchor!=null)for(int i=0;i<treeRows.size();i++){
            FolderTree.Node item=treeRows.get(i).node;
            if(item!=null&&anchor.equals(item.path)){list.setSelectionFromTop(i,top);break;}
        }
    }

    private void suggest(String input) {
        path.setError(null);
        String entered = normalize(input);
        if (entered == null || !allowed.test(entered)) {
            cancelRequest();
            listedFolder = parent = null; up.setEnabled(false);
            showDirectories(Collections.emptyList(), FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_enter_an_absolute_directory_path));
            return;
        }
        int slash = input.lastIndexOf('/');
        String folder = normalize(input.substring(0, slash + 1));
        if (folder == null || !allowed.test(folder)) {
            cancelRequest(); listedFolder = parent = null; up.setEnabled(false);
            showDirectories(Collections.emptyList(), FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_choose_an_accessible_folder));
            return;
        }
        String prefix = input.substring(slash + 1).toLowerCase(Locale.ROOT);
        parent = new File(input.endsWith("/") ? folder : entered).getParent();
        up.setEnabled(parent != null && allowed.test(parent));
        if (folder.equals(listedFolder)) {
            cancelRequest();
            showSuggestions(prefix);
        } else {
            showDirectories(Collections.emptyList(), FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_reading_folders));
            request(folder, prefix, false);
        }
    }

    private void go() {
        String folder = normalize(path.getText().toString());
        if (folder == null || !allowed.test(folder)) {
            path.setError(FolderPathDialog.this.context.getString(R.string.folder_path_dialog_enter_an_accessible_absolute_directory_path));
            return;
        }
        request(folder, "", true);
    }

    private void request(String folder, String prefix, boolean open) {
        if (closed || committing || !allowed.test(folder)) return;
        cancelRequest();
        if (open) {
            // Validation uses the same reader as before; expansion alone never confirms a destination.
            committing = true; openError = "";
            cancelTreeReads();
            path.setEnabled(false);
            setStatus(FolderPathDialog.this.context.getString(R.string.folder_path_dialog_opening_folder));
            positive().setEnabled(false);
        }
        int ticket = revision;
        CancellationSignal reading = new CancellationSignal();
        cancellation = reading;
        pending = worker.schedule(() -> {
            try {
                List<FileEntry> found = open ? validate(folder, reading) : directories(folder, reading);
                ui.post(() -> {
                    if (ticket != revision || closed) return;
                    if (open) {
                        dialog.dismiss();
                        opened.accept(folder);
                    } else {
                        listedFolder = folder; listedDirectories = found;
                        showSuggestions(prefix);
                    }
                });
            } catch (OperationCanceledException ignored) {
            } catch (IOException | SecurityException error) {
                ui.post(() -> {
                    if (closed || ticket != revision) return;
                    listedFolder = null;
                    if (open) {
                        committing = false; openError = FolderPathDialog.this.context.getString(R.string.folder_path_dialog_detail_could_not_open_this_folder_choose_another_location);
                        positive().setEnabled(true);
                        path.setEnabled(true);
                        if (typed) path.setError(FolderPathDialog.this.context.getString(R.string.folder_path_dialog_could_not_open_this_folder));
                        setStatus(openError);
                        if (!typed && !choosingLocation) restartTreeReads();
                    } else showDirectories(Collections.emptyList(), FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_could_not_read_this_folder));
                });
            }
        }, open ? 0 : 140, TimeUnit.MILLISECONDS);
    }

    private List<FileEntry> validate(String folder, CancellationSignal reading) throws IOException {
        index.listFolder(folder, reading,allowRootListing);
        return Collections.emptyList();
    }

    private void showSuggestions(String prefix) {
        if (prefix.isEmpty()) {
            showDirectories(listedDirectories, listedDirectories.isEmpty() ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_no_subfolders) : "");
            return;
        }
        ArrayList<FileEntry> matching = new ArrayList<>();
        for (FileEntry entry : listedDirectories) if (entry.name.toLowerCase(Locale.ROOT).startsWith(prefix)) matching.add(entry);
        showDirectories(matching, matching.isEmpty() ? FolderPathDialog.this.context.getString(R.string.folder_path_dialog_ui_no_matching_folders) : "");
    }

    private void showDirectories(List<FileEntry> found, String message) {
        if(sizeSort!=null&&sort!=0&&found.size()>1){
            ArrayList<FileEntry> ordered=new ArrayList<>(found);
            ordered.sort((a,b)->compareFolders(a.path(),a.name,b.path(),b.name));
            suggestions=ordered;
        }else suggestions = found;
        rebuildSizeScales();
        adapter.notifyDataSetChanged();
        setStatus(message);
    }

    private void setStatus(String message) {
        status.setText(message);
        status.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void cancelRequest() {
        revision++;
        if (cancellation != null) cancellation.cancel();
        if (pending != null) pending.cancel(true);
    }

    private final class SizeShade extends View {
        private final Paint fill=new Paint(Paint.ANTI_ALIAS_FLAG);
        private long bytes=FolderScopeSizes.UNKNOWN;
        private StorageMapData.Scale scale;
        SizeShade(){super(context);setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);}
        void show(long value,StorageMapData.Scale range){bytes=value;scale=range;invalidate();}
        @Override protected void onDraw(Canvas canvas){
            float radius=getHeight()/2f;
            fill.setColor(StorageMapView.fillColor(theme,StorageMapData.UNKNOWN));
            canvas.drawRoundRect(0,0,getWidth(),getHeight(),radius,radius,fill);
            if(scale==null||bytes<=0)return;
            fill.setColor(StorageMapView.fillColor(theme,scale.band(bytes)));
            float width=getWidth()*FolderScopeSizes.barFraction(bytes,scale.max);
            float left=getLayoutDirection()==LAYOUT_DIRECTION_RTL?getWidth()-width:0;
            canvas.drawRoundRect(left,0,left+width,getHeight(),radius,radius,fill);
        }
    }

    private String sizeLabel(String folder,long bytes){
        if(bytes<0)return context.getString(sizesPending?R.string.folder_scope_size_pending:R.string.folder_scope_size_unknown);
        return context.getString(sizes.partial(folder)?R.string.folder_scope_size_partial:R.string.folder_scope_size_indexed,
                android.text.format.Formatter.formatShortFileSize(context,bytes));
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return typed ? suggestions.size() : treeRows.size(); }
        @Override public Object getItem(int position) { return typed ? suggestions.get(position) : treeRows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convert, ViewGroup parent) {
            LinearLayout row;
            ImageButton caret;
            TextView label,detail=null;
            SizeShade bar=null;
            View target;
            if (convert == null) {
                row = new LinearLayout(context);
                row.setGravity(Gravity.CENTER_VERTICAL);
                caret = new ImageButton(context);
                caret.setImageResource(R.drawable.ic_chevron_right);
                caret.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
                caret.setBackground(ripple(Color.TRANSPARENT));
                caret.setPadding(dp(14), dp(14), dp(14), dp(14));
                row.addView(caret, new LinearLayout.LayoutParams(dp(48), dp(48)));
                label = text("", 14);
                label.setMinHeight(dp(sizeSort==null?48:28)); label.setSingleLine(true);
                label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                label.setPadding(dp(3),0,dp(5),0);
                if(sizeSort==null){
                    target=label;
                    row.addView(label,new LinearLayout.LayoutParams(0,-2,1));
                }else{
                    LinearLayout summary=new LinearLayout(context);
                    summary.setOrientation(LinearLayout.VERTICAL);summary.setGravity(Gravity.CENTER_VERTICAL);
                    summary.setMinimumHeight(dp(52));summary.setPaddingRelative(0,dp(4),dp(8),dp(5));
                    label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    detail=text("",11);detail.setTextColor(theme.muted);
                    detail.setSingleLine(true);detail.setEllipsize(TextUtils.TruncateAt.END);
                    detail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    LinearLayout labels=new LinearLayout(context);labels.setGravity(Gravity.CENTER_VERTICAL);
                    labels.addView(label,new LinearLayout.LayoutParams(0,-2,1));
                    labels.addView(detail,new LinearLayout.LayoutParams(-2,-2));
                    summary.addView(labels,new LinearLayout.LayoutParams(-1,-2));
                    bar=new SizeShade();LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(-1,dp(4));
                    line.setMarginStart(dp(27));line.topMargin=dp(3);summary.addView(bar,line);
                    summary.setTag(new View[]{label,detail,bar});
                    row.addView(summary,new LinearLayout.LayoutParams(0,-2,1));
                    target=summary;
                }
            } else {
                row = (LinearLayout) convert;
                caret = (ImageButton) row.getChildAt(0);
                target = row.getChildAt(1);
                if(sizeSort==null)label=(TextView)target;
                else{View[] fields=(View[])target.getTag();label=(TextView)fields[0];detail=(TextView)fields[1];bar=(SizeShade)fields[2];}
            }
            FolderTree.Row item = typed ? null : treeRows.get(position);
            FolderTree.Node node = item == null ? null : item.node;
            if(compact)GroupedSurface.bind(row,theme,GroupedSurface.position(position,getCount()),
                    node!=null&&node.path.equals(current));
            row.setPaddingRelative(dp(item == null ? 0 : Math.min(5, item.depth) * 12), 0, 0, 0);
            caret.setVisibility(node != null && node.canExpand() ? View.VISIBLE : View.INVISIBLE);
            target.setFocusable(true);
            if(typed||node!=null){
                android.graphics.drawable.Drawable folder=UiTheme.fileGlyph(context,2);
                folder.setBounds(0,0,dp(16),dp(16));
                label.setCompoundDrawablesRelative(folder,null,null,null);label.setCompoundDrawablePadding(dp(8));
            }else label.setCompoundDrawablesRelative(null,null,null,null);
            if(detail!=null){
                String folder=typed?suggestions.get(position).path():node==null?null:node.path;
                long bytes=folder==null?FolderScopeSizes.UNKNOWN:sizes.bytes(folder);
                detail.setText(folder==null?"":sizeLabel(folder,bytes));
                detail.setVisibility(folder==null?View.GONE:View.VISIBLE);
                bar.setVisibility(folder==null?View.GONE:View.VISIBLE);
                bar.show(bytes,folder==null?null:sizeScales.get(siblingGroup(folder,item!=null&&item.depth==0)));
            }
            String size=detail==null?"":", "+detail.getText();
            if (typed) {
                FileEntry entry = suggestions.get(position);
                style(target,label, false, entry.name);
                target.setContentDescription(target.getContext().getString(R.string.folder_path_dialog_browse, entry.name, size));
                target.setOnClickListener(v -> { if (!committing) browseTyped(entry.path()); });
            } else if (node == null) {
                style(target,label, false, item.status);
                label.setTextColor(theme.muted); target.setContentDescription(null);
                target.setOnClickListener(null); target.setClickable(false); target.setFocusable(false);
                if(detail!=null)label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            } else {
                boolean currentFolder = node.path.equals(current);
                style(target,label, currentFolder, node.name);
                target.setContentDescription(context.getString(currentFolder ? R.string.folder_path_dialog_detail_current_folder : R.string.folder_path_dialog_detail_choose_folder,node.name,size));
                target.setOnClickListener(v -> request(node.path, "", true));
                caret.setRotation(node.expanded ? 90f : 0f);
                caret.setOnClickListener(v -> toggle(node));
                caret.setContentDescription(context.getString(node.expanded ? R.string.folder_collapse : R.string.folder_expand,node.name));
            }
            if(detail!=null&&(typed||node!=null))label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            return row;
        }

        private void style(View target,TextView label, boolean selected, String value) {
            label.setText(value); label.setTextColor(theme.ink);
            label.setTypeface(context.getResources().getFont(selected ? R.font.inter_medium : R.font.inter), Typeface.NORMAL);
            target.setBackground(ripple(selected ? theme.selected : Color.TRANSPARENT));
            target.setSelected(selected);
        }
    }
}
