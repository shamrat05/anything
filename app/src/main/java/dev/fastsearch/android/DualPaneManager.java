package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.view.Menu;
import android.widget.ProgressBar;
import android.widget.TextView;
import dev.fastsearch.core.FileEntry;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Two independently navigable folders and identity-checked, no-replace transfers. */
final class DualPaneManager {
    static final int PREVIEW_REQUEST = 22;
    private static final int HISTORY_LIMIT = 24;
    private static final Comparator<FileEntry> ORDER = Comparator.comparing((FileEntry e) -> !e.directory)
            .thenComparing(e -> e.name, String.CASE_INSENSITIVE_ORDER).thenComparing(e -> e.name);

    interface FileIntent { void launch(FileEntry entry, boolean share, boolean external); }

    static AppSheet open(Activity activity, FileIndex index, String scope, String internal,
                         Map<String, String> removable, boolean showHidden, Bundle previous,
                         Consumer<Bundle> remember, Consumer<Intent> preview, Consumer<AppSheet> dismissed,
                         FileIntent fileIntent, Consumer<FileEntry> properties, Consumer<String> copyPath, AppOwnerBadges appOwnerBadges) {
        return new DualPaneManager(activity, index, scope, internal, removable, showHidden,
                previous == null ? new Bundle() : previous, remember, preview, dismissed,fileIntent,properties,copyPath,appOwnerBadges).sheet;
    }

    private final Activity activity;
    private final FileIndex index;
    private final boolean useRoot, showHidden;
    private final AppSheet sheet;
    private final UiTheme theme;
    private final Consumer<Bundle> remember;
    private final Consumer<Intent> preview;
    private final FileIntent fileIntent;
    private final Consumer<FileEntry> properties;
    private final Consumer<String> copyPath;
    private final AppOwnerBadges appOwnerBadges;
    private final boolean clipboardPresentAtOpen;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(2);
    private final Map<String, String> locations = new LinkedHashMap<>();
    private final FileOperationService.Listener listener = this::operationChanged;
    private final Pane left, right;
    private final TextView state;
    private final LinearLayout transferActions;
    private final ProgressBar progress;
    private final Button copy, move, delete, stop, destination;
    private final ImageButton back, forward, create, layout, selectionMore;
    private final ThumbnailLoader thumbnails;
    private PaneSplit split;
    private int sort;
    private Pane active;
    private AppSheet confirmation;
    private FolderPathDialog destinationPicker;
    private MenuDialog paneMenu;
    private final FileHoldActions fileActions;
    private final int[] fileScreen=new int[2];
    private final android.graphics.Rect fileVisible=new android.graphics.Rect();
    private boolean closed, preparing, opening, ownTransfer, ownDeletion, observedRunning;
    private String notice = "", transferTarget;

    private DualPaneManager(Activity activity, FileIndex index, String scope, String internal,
                            Map<String, String> removable, boolean showHidden, Bundle saved,
                            Consumer<Bundle> remember, Consumer<Intent> preview, Consumer<AppSheet> dismissed,
                         FileIntent fileIntent, Consumer<FileEntry> properties, Consumer<String> copyPath, AppOwnerBadges appOwnerBadges) {
        this.activity = activity;
        this.index = index;
        this.useRoot = index.isRootEnabled();
        this.showHidden = showHidden;
        this.remember = remember;
        this.preview = preview;
        this.fileIntent=fileIntent;this.properties=properties;this.copyPath=copyPath;this.appOwnerBadges=appOwnerBadges;
        thumbnails=new ThumbnailLoader(activity);
        clipboardPresentAtOpen=FileClipboard.count(activity)>0;
        locations.put(internal, activity.getString(R.string.dual_internal_storage));
        for (Map.Entry<String, String> volume : removable.entrySet()) locations.put(volume.getValue(), volume.getKey());
        for (String path : index.roots()) {
            if (valid(path) && !"/".equals(path)) {
                String label=new File(path).getName();
                if(BuildConfig.DEBUG&&label.startsWith("IndexProbe-UI-")){
                    try{
                        String cache=activity.getCacheDir().getCanonicalPath();
                        if(path.startsWith(cache+"/"))label="Test files";
                    }catch(IOException ignored){}
                }
                locations.putIfAbsent(path,label);
            }
        }
        if (useRoot && valid(scope) && !permitted(scope)) {
            locations.put(scope, "/".equals(scope) ? "Device root" : "Current location");
        }
        sheet = new AppSheet(activity, activity.getString(R.string.dual_pane_manager_two_pane_files), true);
        fileActions=new FileHoldActions(sheet.theme,this::fileTargetAt,new FileHoldActions.QuickMode(
                ()->activity.getSharedPreferences("ui",0).getBoolean(QuickPreviewCard.PREFERENCE,false),
                index::isRootEnabled,worker));
        fileActions.setFolderSizes(index.folderSizes());
        sheet.fileHoldActions=fileActions;
        theme = sheet.theme;
        sheet.content.setPadding(0, dp(4), 0, dp(5));
        left = new Pane(activity.getString(R.string.dual_left), saved.getBundle("left"), permitted(scope) ? scope : internal);
        right = new Pane(activity.getString(R.string.dual_right), saved.getBundle("right"), internal);
        active = saved.getBoolean("rightActive") ? right : left;

        LinearLayout toolbar = new LinearLayout(activity);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackground(AppSheet.shape(theme.card, dp(16)));
        back = icon(R.drawable.ic_back, activity.getString(R.string.dual_pane_manager_previous_folder), () -> active.back());
        forward = icon(R.drawable.ic_back, activity.getString(R.string.dual_pane_manager_next_folder), () -> active.forward());
        forward.setRotation(180f);
        create = icon(R.drawable.ic_new_folder, activity.getString(R.string.home_new_folder), () -> newFolder(active));
        ImageButton swap = icon(R.drawable.ic_swap, activity.getString(R.string.pane_swap), this::swapPanes);
        layout = icon(R.drawable.ic_panes_side, activity.getString(R.string.pane_side_by_side), this::switchLayout);
        ImageButton options = icon(R.drawable.ic_more, activity.getString(R.string.dual_pane_manager_active_pane_options), () -> { });
        options.setOnClickListener(view -> showPaneMenu(active, view));
        int[] looks = {R.drawable.ic_back, R.drawable.ic_back, R.drawable.ic_new_folder, R.drawable.ic_swap, R.drawable.ic_panes_side, R.drawable.ic_more};
        ImageButton[] bar = {back, forward, create, swap, layout, options};
        for (int i = 0; i < bar.length; i++) IconShape.tonal(bar[i], theme, looks[i]);
        for (ImageButton control : bar)
            toolbar.addView(control, new LinearLayout.LayoutParams(0, dp(48), 1));
        sheet.actions.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(48)));

        split = new PaneSplit(activity, theme, left.panel, right.panel, this::keepLayout);
        sheet.content.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        android.content.SharedPreferences look = activity.getSharedPreferences("ui", 0);
        boolean wide = activity.getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        sort = look.getInt("paneSort", 0);
        arrange(!wide && look.getBoolean("paneStacked", true), look.getFloat("paneShare", .5f));
        progress = WaveBar.create(activity);
        progress.setProgressTintList(ColorStateList.valueOf(theme.accent));
        progress.setIndeterminateTintList(ColorStateList.valueOf(theme.accent));
        progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        sheet.content.addView(progress, new LinearLayout.LayoutParams(-1, dp(8)));
        state = sheet.text("", 13, theme.muted);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        state.setPadding(dp(8), dp(5), dp(8), dp(5));
        sheet.content.addView(state, new LinearLayout.LayoutParams(-1, -2));
        transferActions = new LinearLayout(activity);
        transferActions.setGravity(Gravity.CENTER_VERTICAL);
        sheet.content.addView(transferActions, new LinearLayout.LayoutParams(-1, -2));
        copy = action(activity.getString(R.string.dual_pane_manager_copy), () -> prepare(false));
        move = action(activity.getString(R.string.dual_pane_manager_move), () -> prepare(true));
        destination = action(activity.getString(R.string.dual_pane_manager_choose_destination), () -> {
            Pane source = source();
            if (source == null) return;
            Pane target = source == left ? right : left;
            if (active != target) target.focus();
            else chooseLocation(target);
        });
        delete = action(activity.getString(R.string.dual_pane_manager_delete),this::deleteSelection);
        delete.setTextColor(theme.dark ? 0xFFFF9AAA : 0xFFBD3046);
        selectionMore = icon(R.drawable.ic_more, activity.getString(R.string.menu_more_actions), () -> { });
        selectionMore.setOnClickListener(view -> { Pane from = source(); if (from != null) showPaneSelection(from, view); });
        transferActions.addView(selectionMore, new LinearLayout.LayoutParams(dp(44), dp(48)));
        stop = action(activity.getString(R.string.dual_pane_manager_stop_transfer), () -> { if (ownTransfer && FileOperationService.getState().running) FileOperationService.cancel(activity); });
        sheet.setBackNavigation(() -> active.back());
        sheet.setOnDismissListener(d -> { close(); dismissed.accept(sheet); });
        FileOperationService.addListener(listener);
        left.load(left.path, false);
        right.load(right.path, false);
        render();
    }

    private int dp(float size) { return sheet.dp(size); }

    private static boolean valid(String path) {
        if ("/".equals(path)) return true;
        try { FileOperationWorker.requirePath(path); return true; } catch (IOException bad) { return false; }
    }

    private String boundary(String path) {
        if (!valid(path)) return null;
        String result = null;
        for (String root : locations.keySet()) {
            if ((path.equals(root) || path.startsWith("/".equals(root) ? "/" : root + "/"))
                    && (result == null || root.length() > result.length())) result = root;
        }
        return result;
    }

    private boolean permitted(String path) { return boundary(path) != null; }

    private void close() {
        if (closed) return;
        closed = true;
        FileOperationService.removeListener(listener);
        left.cancel();
        right.cancel();
        if (confirmation != null) confirmation.dismiss();
        if (destinationPicker != null) destinationPicker.dismiss();
        if (paneMenu != null) paneMenu.dismiss();
        fileActions.stop();sheet.fileHoldActions=null;thumbnails.close();
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        rememberState();
    }

    private void rememberState() {
        Bundle saved = new Bundle();
        saved.putBundle("left", left.snapshot());
        saved.putBundle("right", right.snapshot());
        saved.putBoolean("rightActive", active == right);
        remember.accept(saved);
    }

    private Button action(String name, Runnable run) {
        Button button = new Button(activity);
        button.setText(name); button.setAllCaps(false); button.setTextColor(theme.ink);
        button.setMinimumWidth(0); button.setMinWidth(0);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                AppSheet.shape(theme.card, dp(12)), AppSheet.shape(Color.WHITE, dp(12))));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(0, dp(48), 1);
        layout.setMargins(dp(3), 0, dp(3), 0);
        transferActions.addView(button, layout);
        button.setOnClickListener(v -> run.run());
        return button;
    }

    private ImageButton icon(int image, String label, Runnable run) {
        ImageButton button = new ImageButton(activity);
        button.setContentDescription(label); button.setTooltipText(label);
        button.setImageResource(image);
        button.setPadding(dp(13), dp(13), dp(13), dp(13));
        IconShape.quiet(button, theme, image, theme.glyphInk());
        button.setOnClickListener(v -> run.run());
        return button;
    }

    private Pane source() {
        if (!left.selected.isEmpty()) return left;
        if (!right.selected.isEmpty()) return right;
        return null;
    }

    private void render() {
        if (closed || active == null || selectionMore == null || split == null) return;
        Pane from = source(), to = from == left ? right : left;
        FileOperationService.State op = FileOperationService.getState();
        boolean choosing = from != null && (!to.ready || from.path.equals(to.path) || "/".equals(to.path));
        boolean busy = preparing || opening || op.running;
        boolean choices = from != null && !busy;
        copy.setVisibility(choices && !choosing ? View.VISIBLE : View.GONE);
        move.setVisibility(choices && !choosing ? View.VISIBLE : View.GONE);
        copy.setEnabled(choices && from.ready && !choosing);
        move.setEnabled(choices && from.ready && !choosing);
        destination.setVisibility(choices && choosing ? View.VISIBLE : View.GONE);
        delete.setVisibility(choices ? View.VISIBLE : View.GONE);
        delete.setEnabled(choices && from.ready);
        selectionMore.setVisibility(choices ? View.VISIBLE : View.GONE);
        stop.setText(ownDeletion ? DualPaneManager.this.activity.getString(R.string.dual_pane_manager_stop_deletion) : DualPaneManager.this.activity.getString(R.string.dual_pane_manager_stop_transfer));
        stop.setVisibility(ownTransfer && op.running ? View.VISIBLE : View.GONE);
        transferActions.setVisibility(choices || ownTransfer && op.running ? View.VISIBLE : View.GONE);

        progress.setVisibility(op.running || preparing ? View.VISIBLE : View.GONE);
        if (op.running || preparing) {
            boolean indeterminate = preparing || op.total <= 0 || op.completed <= 0 || op.completed >= op.total;
            if (progress.isIndeterminate() != indeterminate) progress.setIndeterminate(indeterminate);
            if (!indeterminate) { progress.setMax(op.total); progress.setProgress(op.completed); }
        }
        String message = "";
        if (op.running) message = ownTransfer && transferTarget != null ? op.status + "  ·  To " + shortFolder(transferTarget) : op.status;
        else if (preparing) message = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_checking_the_selected_items);
        else if (opening) message = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_opening_preview);
        else if (!notice.isEmpty()) message = notice;
        else if (from != null) {
            String count = activity.getResources().getQuantityString(R.plurals.dual_selected_count,from.selected.size(),from.selected.size());
            if (to.loading) message = activity.getString(R.string.dual_loading,count,to.label);
            else if (!to.ready) message = activity.getString(R.string.dual_destination_failed,count);
            else if (choosing) message = activity.getString(R.string.dual_choose_folder,count);
            else message = count + "  →  " + shortFolder(to.path);
        } else if (left.ready && right.ready && !activity.getSharedPreferences("ui", 0).getBoolean("paneCarried", false))
            message = activity.getString(R.string.pane_drag_hint);
        if (!TextUtils.equals(state.getText(), message)) state.setText(message);
        state.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        if (from != null) {
            copy.setContentDescription(DualPaneManager.this.activity.getString(R.string.dual_pane_manager_copy_from_to, from.label, to.label));
            move.setContentDescription(DualPaneManager.this.activity.getString(R.string.dual_pane_manager_move_from_to, from.label, to.label));
            delete.setContentDescription(DualPaneManager.this.activity.getString(R.string.dual_pane_manager_delete_selected_items_in_pane, from.label.toLowerCase(java.util.Locale.ROOT)));
        }
        back.setEnabled(!preparing && !active.history.isEmpty());
        forward.setEnabled(!preparing && !active.future.isEmpty());
        create.setEnabled(!preparing && active.ready && !"/".equals(active.path));
        create.setAlpha(create.isEnabled() ? 1f : .42f);
        back.setAlpha(back.isEnabled() ? 1f : .42f);
        forward.setAlpha(forward.isEnabled() ? 1f : .42f);
        describe(back, activity.getString(R.string.dual_previous, active.label));
        describe(forward, activity.getString(R.string.dual_next, active.label));
        left.chrome(from); right.chrome(from);
    }

    private static void describe(View control, String label) {
        if (TextUtils.equals(control.getContentDescription(), label)) return;
        control.setContentDescription(label);
        control.setTooltipText(label);
    }

    private void synchronizeOther() {
        if (preparing || !active.ready) return;
        Pane other = active == left ? right : left;
        if (other.path.equals(active.path)) return;
        // This is navigation, not a transfer. Never discard the current source selection by syncing over it.
        if (source() == other) {
            notice = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_clear_the_other_pane_s_selection_to_sync);
            render();
            return;
        }
        other.navigate(active.path, false);
        render();
    }

    private void showPaneMenu(Pane current, View anchor) {
        if (preparing) return;
        if (paneMenu != null) paneMenu.dismiss();
        current.focus();
        Pane other = current == left ? right : left;
        Menu model=theme.popup(activity,anchor).getMenu();
        boolean idle=!opening&&!FileOperationService.getState().running, selectable=idle&&current.ready;
        String folder=activity.getString(R.string.home_new_folder), mirror=activity.getString(R.string.pane_open_other),
                order=activity.getString(R.string.pane_sort, activity.getString(SORTS[sort]));
        model.add(folder).setIcon(R.drawable.ic_new_folder).setEnabled(selectable&&!"/".equals(current.path));
        model.add("Storage locations").setIcon(R.drawable.ic_locations);
        model.add(mirror).setIcon(R.drawable.ic_two_pane_files).setEnabled(current.ready&&!current.path.equals(other.path));
        model.add(order).setIcon(R.drawable.ic_sort);
        model.add("Refresh").setIcon(R.drawable.ic_refresh);
        String all=current.entries.size()>FileClipboard.MAX_ITEMS
                ?activity.getString(R.string.dual_limit,FileClipboard.MAX_ITEMS):anchor.getContext().getString(R.string.dual_pane_manager_select_all);
        model.add(all).setIcon(R.drawable.ic_select).setEnabled(selectable&&!current.entries.isEmpty()
                &&current.entries.size()<=FileClipboard.MAX_ITEMS);
        if(source()!=null)model.add("Clear selection").setIcon(R.drawable.ic_close).setEnabled(idle);
        MenuDialog next=new MenuDialog(activity,theme,anchor,model,shortFolder(current.path),choice->{
            if(all.equals(choice)){current.selectAll();return;}
            if(folder.equals(choice)){newFolder(current);return;}
            if(mirror.equals(choice)){synchronizeOther();return;}
            if(order.equals(choice)){sort=(sort+1)%SORTS.length;activity.getSharedPreferences("ui",0).edit().putInt("paneSort",sort).apply();left.resort();right.resort();return;}
            switch(choice){
                case "Storage locations":chooseLocation(current);break;
                case "Refresh":current.refresh();break;
                case "Clear selection":clearSelection();break;
            }
        });
        paneMenu=next;next.setOnDismissListener(closing->{if(paneMenu==next)paneMenu=null;});next.show();
    }

    private void newFolder(Pane pane) {
        if (closed || preparing || !pane.ready || "/".equals(pane.path) || confirmation != null && confirmation.isShowing()) return;
        String parent = pane.path;
        confirmation = NewFolderSheet.show(activity, parent, displayPath(parent), useRoot, worker, () -> {
            if (closed) return;
            for (Pane shown : new Pane[]{left, right}) if (shown.path.equals(parent)) shown.refresh();
        });
    }

    private void swapPanes() {
        if (preparing || FileOperationService.getState().running) return;
        String one = left.path, two = right.path;
        if (one.equals(two)) return;
        left.navigate(two, false);
        right.navigate(one, false);
    }

    private void switchLayout() { arrange(!split.stacked(), .5f); keepLayout(); }
    private void arrange(boolean stacked, float share) {
        left.label = activity.getString(stacked ? R.string.pane_top : R.string.dual_left);
        right.label = activity.getString(stacked ? R.string.pane_bottom : R.string.dual_right);
        layout.setImageResource(stacked ? R.drawable.ic_panes_side : R.drawable.ic_panes_stacked);
        describe(layout, activity.getString(stacked ? R.string.pane_side_by_side : R.string.pane_stacked));
        split.arrange(stacked, share);
        left.adapter.notifyDataSetChanged(); right.adapter.notifyDataSetChanged();
        render();
    }
    private void keepLayout() {
        if (split == null) return;
        activity.getSharedPreferences("ui", 0).edit().putBoolean("paneStacked", split.stacked()).putFloat("paneShare", split.share()).apply();
    }

    private static final int[] SORTS = {R.string.menu_name, R.string.menu_size, R.string.menu_modified};
    private Comparator<FileEntry> order() {
        if (sort == 0) return ORDER;
        Comparator<FileEntry> folders = Comparator.comparing((FileEntry e) -> !e.directory);
        return folders.thenComparing(sort == 1 ? Comparator.comparingLong((FileEntry e) -> -e.size)
                : Comparator.comparingLong((FileEntry e) -> -e.modified)).thenComparing(ORDER);
    }

    /** What is being dragged, and the pane it left. */
    private static final class Carried {
        final Pane from; final List<FileEntry> items;
        Carried(Pane from, List<FileEntry> items) { this.from = from; this.items = items; }
    }

    private boolean carry(Pane pane, View icon, FileEntry entry) {
        if (preparing || opening || !pane.ready || FileOperationService.getState().running) return false;
        pane.focus();
        List<FileEntry> items = pane.selected.containsKey(entry.path())
                ? new ArrayList<>(pane.selected.values()) : Collections.singletonList(entry);
        icon.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        boolean started = icon.startDragAndDrop(null, new View.DragShadowBuilder((View) icon.getParent()), new Carried(pane, items), 0);
        if (started) activity.getSharedPreferences("ui", 0).edit().putBoolean("paneCarried", true).apply();
        return started;
    }

    private void drop(Carried carried, Pane onto, String target, View anchor) {
        if (closed || preparing || opening || !permitted(target) || "/".equals(target)) return;
        for (FileEntry entry : carried.items)
            if (target.equals(entry.parent) || target.equals(entry.path()) || target.startsWith(entry.path() + "/")) return;
        if (paneMenu != null) paneMenu.dismiss();
        Menu model = theme.popup(activity, anchor).getMenu();
        String copyHere = activity.getString(R.string.dual_pane_manager_copy_here), moveHere = activity.getString(R.string.dual_pane_manager_move_here);
        model.add(copyHere).setIcon(R.drawable.ic_copy);
        model.add(moveHere).setIcon(R.drawable.ic_cut);
        String sourcePath = carried.from.path;
        MenuDialog next = new MenuDialog(activity, theme, anchor, model, shortFolder(target),
                choice -> prepare(sourcePath, target, carried.items, moveHere.equals(choice), true));
        paneMenu = next; next.setOnDismissListener(closing -> { if (paneMenu == next) paneMenu = null; }); next.show();
    }

    private void clearSelection() {
        if (preparing || FileOperationService.getState().running) return;
        left.selected.clear(); left.adapter.notifyDataSetChanged();
        right.selected.clear(); right.adapter.notifyDataSetChanged();
        notice = ""; render();
    }

    private String shortFolder(String path) {
        String label = locations.get(path);
        return label != null ? label : new File(path).getName();
    }

    private String displayPath(String path) {
        String base = boundary(path);
        if (base == null) return path;
        if (base.equals(path)) return locations.get(base);
        return locations.get(base) + " / " + path.substring(base.equals("/") ? 1 : base.length() + 1)
                .replace("/", " / ");
    }

    private void operationChanged(FileOperationService.State op) {
        if (closed) return;
        if (ownTransfer && op.running) observedRunning = true;
        if (!op.running && ownTransfer && observedRunning) {
            ownTransfer = false; observedRunning = false;
            boolean deletion=ownDeletion;ownDeletion=false;
            boolean failed = op.error != null && !op.error.isEmpty();
            notice = !failed && transferTarget != null && !op.cancelled ? op.status + " to " + shortFolder(transferTarget)
                    : !failed ? op.status : deletion || op.completed == 0 ? op.error : op.status + "\n" + op.error;
            transferTarget = null;
            if (!failed || !deletion && op.completed > 0) { left.selected.clear(); right.selected.clear(); }
            left.reload(); right.reload();
        }
        render();
    }

    private void deleteSelection() {
        Pane from=source();
        if(closed||preparing||opening||FileOperationService.getState().running
                ||from==null||!from.ready||confirmation!=null&&confirmation.isShowing())return;
        confirmDelete(new ArrayList<>(from.selected.values()));
    }

    private void confirmDelete(List<FileEntry> captured){
        if(closed||preparing||opening||FileOperationService.getState().running
                ||confirmation!=null&&confirmation.isShowing())return;
        confirmation=FileDeletion.confirm(activity,captured,useRoot,worker,()->{
            ownTransfer=true;ownDeletion=true;observedRunning=false;transferTarget=null;notice="";
            render();
        },()->!closed&&(!useRoot||index.isRootEnabled()));
    }

    private void prepare(boolean moveFiles) {
        Pane from = source(), to = from == left ? right : left;
        if (closed || preparing || opening || FileOperationService.getState().running || from == null
                || !from.ready || !to.ready || from.path.equals(to.path) || "/".equals(to.path)) return;
        prepare(from.path,to.path,new ArrayList<>(from.selected.values()),moveFiles,false);
    }

    private void prepare(String sourcePath, String target, List<FileEntry> picked, boolean moveFiles, boolean decided) {
        if (closed || preparing || opening || FileOperationService.getState().running || "/".equals(target)) return;
        preparing = true; notice = ""; render();
        try {
            worker.execute(() -> {
                try {
                    FileClipboard.Snapshot snapshot = FileClipboard.capture(activity.getApplicationContext(), picked, moveFiles, useRoot);
                    main.post(() -> {
                        if (closed) return;
                        preparing = false;
                        if (decided) transfer(snapshot, target);
                        else confirm(snapshot, picked, sourcePath, target, moveFiles);
                        render();
                    });
                } catch (Exception error) {
                    main.post(() -> {
                        if (closed) return;
                        preparing = false; notice = errorText(error, activity.getString(R.string.dual_could_not_prepare_those_items)); render();
                    });
                }
            });
        } catch (RejectedExecutionException ending) {
            preparing = false; notice = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_file_access_is_busy); render();
        }
    }

    private void confirm(FileClipboard.Snapshot snapshot, List<FileEntry> picked, String sourcePath,
                         String target, boolean moveFiles) {
        if (FileOperationService.getState().running) { notice = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_another_file_operation_is_running); return; }
        String count = picked.size() == 1 ? "1 item" : picked.size() + " items";
        confirmation = new AppSheet(activity, (moveFiles ? "Move " : "Copy ") + count + "?");
        AppSheet prompt = confirmation;
        addConfirmationPath(prompt, activity.getString(R.string.dual_from), sourcePath);
        addConfirmationPath(prompt, activity.getString(R.string.dual_to), target);
        String safety = moveFiles ? DualPaneManager.this.activity.getString(R.string.dual_pane_manager_existing_files_are_never_replaced_use_copy_to)
                : DualPaneManager.this.activity.getString(R.string.dual_pane_manager_existing_files_are_never_replaced);
        TextView safetyLabel = prompt.text(safety, 12, theme.muted);
        safetyLabel.setPadding(0, dp(12), 0, 0);
        FileSelectionReview.attach(prompt,picked);
        prompt.fixedFooter(safetyLabel);
        prompt.action(DualPaneManager.this.activity.getString(R.string.dual_pane_manager_cancel), false, false, null);
        prompt.action(moveFiles ? DualPaneManager.this.activity.getString(R.string.dual_pane_manager_move_here) : DualPaneManager.this.activity.getString(R.string.dual_pane_manager_copy_here), true, false, () -> {
            transfer(snapshot, target);
        });
        prompt.setOnDismissListener(d -> { if (confirmation == prompt) confirmation = null; });
        prompt.show();
    }

    private void transfer(FileClipboard.Snapshot snapshot, String target) {
        if (closed) return;
        try {
            if (useRoot && !index.isRootEnabled()) throw new IOException("Root file access changed.");
            ownTransfer = true; observedRunning = false; transferTarget = target;
            FileOperationService.transfer(activity, target, snapshot);
            notice = "";
        } catch (IOException error) {
            ownTransfer = false; transferTarget = null; notice = errorText(error, activity.getString(R.string.dual_could_not_start_the_transfer));
        }
        render();
    }

    private void addConfirmationPath(AppSheet prompt, String label, String path) {
        TextView heading = prompt.text(label, 12, theme.muted);
        heading.setPadding(0, dp(10), 0, 0);
        TextView folder = prompt.text(path, 13, theme.ink);
        folder.setTextIsSelectable(true);
        prompt.content.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        prompt.content.addView(folder, new LinearLayout.LayoutParams(-1, -2));
    }

    private String errorText(Exception error, String fallback) {
        return error instanceof IOException && error.getMessage() != null ? FailureText.display(activity, error.getMessage()) : fallback;
    }

    private void showFileMenu(Pane pane, View anchor, FileEntry entry) {
        if(closed||opening||!pane.ready)return;
        View row=anchor.getParent() instanceof LinearLayout?(View)anchor.getParent():anchor;
        if(pane.selected.containsKey(entry.path())){
            showPaneSelection(pane,row);
        }else fileActions.begin(fileTarget(pane,row,entry));
    }

    private void showPaneSelection(Pane pane,View row){
        if(paneMenu!=null)paneMenu.dismiss();
        Pane peer=pane==left?right:left;
        List<FileEntry> captured=new ArrayList<>(pane.selected.values());
        boolean ready=!captured.isEmpty()&&!preparing&&!opening&&!FileOperationService.getState().running;
        boolean transfer=ready&&peer.ready&&!pane.path.equals(peer.path)&&!"/".equals(peer.path);
        Menu model=theme.popup(activity,row).getMenu();
        model.add("Copy to other pane").setIcon(R.drawable.ic_copy).setEnabled(transfer);
        model.add("Move to other pane").setIcon(R.drawable.ic_cut).setEnabled(transfer);
        model.add("Rename").setIcon(R.drawable.ic_rename).setEnabled(ready);
        model.add("Delete selected").setIcon(R.drawable.ic_delete).setEnabled(ready);
        model.add("Clear selection").setIcon(R.drawable.ic_close).setEnabled(ready);
        MenuDialog next=new MenuDialog(activity,theme,row,model,
                captured.size()==1?"1 item selected":captured.size()+" items selected",2,action->{
            if(closed||preparing||opening||FileOperationService.getState().running)return;
            pane.focus();
            switch(action){
                case "Copy to other pane":case "Move to other pane":
                    prepare(pane.path,peer.path,captured,action.startsWith("Move"),false);break;
                case "Rename":confirmRename(captured);break;
                case "Delete selected":confirmDelete(captured);break;
                case "Clear selection":clearSelection();break;
            }
        });
        paneMenu=next;next.setOnDismissListener(closing->{if(paneMenu==next)paneMenu=null;});next.show();
    }

    private void confirmRename(List<FileEntry> entries){
        if(closed||preparing||opening||FileOperationService.getState().running
                ||confirmation!=null&&confirmation.isShowing())return;
        confirmation=FileRename.show(activity,entries,useRoot,worker,()->{
            ownTransfer=true;ownDeletion=false;observedRunning=FileOperationService.getState().running;
            transferTarget=null;notice="";render();
        });
    }

    private FileHoldActions.Target fileTargetAt(float x,float y){
        for(Pane pane:new Pane[]{left,right}){
            int position=FileHoldActions.position(pane.list,x,y,fileScreen,fileVisible);
            if(!pane.ready||position<0||position>=pane.entries.size())continue;
            View row=pane.list.getChildAt(position-pane.list.getFirstVisiblePosition());
            if(row!=null&&!onIcon(row,x))return fileTarget(pane,row,pane.entries.get(position));
        }
        return null;
    }

    /** The icon is the grip for dragging, so holding it does not open the menu. */
    private boolean onIcon(View row,float x){
        View icon=row.findViewById(R.id.file_icon);
        if(icon==null)return false;
        icon.getLocationOnScreen(fileScreen);
        return x>=fileScreen[0]-dp(6)&&x<=fileScreen[0]+icon.getWidth()+dp(6);
    }

    private FileHoldActions.Target fileTarget(Pane pane,View anchor,FileEntry entry){
        Pane peer=pane==left?right:left;
        boolean transfer=peer.ready&&!pane.path.equals(peer.path)&&!"/".equals(peer.path)
                &&!preparing&&!FileOperationService.getState().running;
        FileHoldActions.Target target=new FileHoldActions.Target(anchor,entry,true,transfer,action->{
            if(closed)return;
            pane.focus();
            switch(action){
                case "Open":if(entry.directory)pane.go(entry.path());else openFile(pane,entry);break;
                case ConnectedToolRoutes.PDF:case ConnectedToolRoutes.STUDY:openToolReview(entry,action);break;
                case "Share":fileIntent.launch(entry,true,false);break;
                case "Open with":fileIntent.launch(entry,false,true);break;
                case "Copy to other pane":case "Move to other pane":
                    prepare(pane.path,peer.path,java.util.Collections.singletonList(entry),action.startsWith("Move"),false);break;
                case "Rename":confirmRename(java.util.Collections.singletonList(entry));break;
                case "Delete":confirmDelete(java.util.Collections.singletonList(entry));break;
                case "Properties":properties.accept(entry);break;
                case "Copy path":copyPath.accept(entry.path());break;
                case "Select items":if(!pane.selected.containsKey(entry.path()))pane.toggle(entry);break;
            }
        });
        List<FileEntry> shown=pane.entries;
        target.withEdgeScroll(pane.list);
        target.withPreviewOrder(shown.size(),shown::get,e->fileTarget(pane,anchor,e));
        String destination=pane.path;
        if(!entry.directory&&clipboardPresentAtOpen&&destination.equals(entry.parent)&&!"/".equals(destination)){
            target.withQuickPaste(destination,()->{
                if(closed||!pane.ready||!destination.equals(pane.path))return;
                if(confirmation!=null&&confirmation.isShowing())return;
                confirmation=QuickPasteConfirmation.show(activity,destination,
                        ()->!closed&&index.isRootEnabled(),()->{
                            ownTransfer=true;ownDeletion=false;observedRunning=FileOperationService.getState().running;
                            transferTarget=destination;notice="";render();
                        },failure->{notice=failure;render();});
            });
        }
        return target;
    }

    private void openToolReview(FileEntry entry,String action){
        if(closed||opening||preparing)return;
        opening=true;notice="";render();
        try{worker.execute(()->{
            Intent review=null;
            String error=null;
            try{review=ConnectedToolRoutes.prepare(activity.getApplicationContext(),entry,action);}
            catch(Exception refused){error=FailureText.display(DualPaneManager.this.activity, refused.getMessage());}
            final Intent ready=review;
            final String problem=error;
            activity.runOnUiThread(()->{
                if(closed)return;
                opening=false;
                if(ready==null)notice=problem==null?activity.getString(R.string.dual_can_t_open_that_file_in_this_tool):problem;
                render();
                if(ready!=null&&!activity.isFinishing()&&!activity.isDestroyed())activity.startActivity(ready);
            });
        });}catch(RejectedExecutionException busy){opening=false;notice=DualPaneManager.this.activity.getString(R.string.dual_pane_manager_file_access_is_busy);render();}
    }

    private void openFile(Pane pane, FileEntry entry) {
        if (opening || preparing || !pane.ready) return;
        opening = true; notice = ""; render();
        List<FileEntry> contents = pane.entries;
        Pane peer=pane==left?right:left;
        String peerTarget=peer.ready?peer.path:null;
        try {
            worker.execute(() -> {
                PreviewSession session = PreviewSession.create(contents, entry.path(), useRoot);
                activity.runOnUiThread(() -> {
                    if (closed || activity.isFinishing() || activity.isDestroyed()) {
                        PreviewSession.release(session.id);
                        return;
                    }
                    opening = false;
                    try {
                        Intent intent = FileViewerActivity.intent(activity, null, entry.name, entry.path(), entry.size)
                                .putExtra(PreviewSession.EXTRA, session.id);
                        if(peerTarget!=null)intent.putExtra(FileViewerActivity.EXTRA_OTHER_PANE,peerTarget);
                        preview.accept(intent);
                        sheet.dismiss();
                    } catch (RuntimeException error) {
                        PreviewSession.release(session.id); notice = activity.getString(R.string.dual_preview_could_not_open); render();
                    }
                });
            });
        } catch (RejectedExecutionException ending) { opening = false; notice = DualPaneManager.this.activity.getString(R.string.dual_pane_manager_file_access_is_busy); render(); }
    }

    private void chooseLocation(Pane pane) {
        if (closed || preparing || destinationPicker != null) return;
        destinationPicker = new FolderPathDialog(activity, index, pane.label + " pane folder",
                pane.path, value -> value, pane::go, () -> destinationPicker = null,
                locations, this::permitted, showHidden, false);
        destinationPicker.show();
    }

    private final class Pane {
        String label;
        final LinearLayout panel, header;
        final TextView empty;
        final PathTrail trail;
        final ImageButton up;
        final Map<String, int[]> places = new java.util.HashMap<>();
        final ListView list;
        final Button retry;
        final BrowserRows adapter = new BrowserRows();
        final Map<String, FileEntry> selected = new LinkedHashMap<>();
        final ArrayList<String> history = new ArrayList<>(), future = new ArrayList<>();
        String path;
        List<FileEntry> entries = Collections.emptyList();
        CancellationSignal cancellation;
        private final Runnable slow = this::stillReading;
        private int hovered = -1;
        Future<?> request;
        boolean ready, loading;

        Pane(String label, Bundle saved, String initial) {
            this.label = label;
            path = saved != null && permitted(saved.getString("path")) ? saved.getString("path") : initial;
            if (saved != null && path.equals(saved.getString("path"))) {
                restoreHistory(history, saved.getStringArrayList("history"));
                restoreHistory(future, saved.getStringArrayList("future"));
            }

            panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setLayoutDirection(activity.getResources().getConfiguration().getLayoutDirection());
            header = new LinearLayout(activity);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(dp(2), 0, dp(2), 0);
            header.setOnClickListener(v -> focus());
            up = icon(R.drawable.ic_back, activity.getString(R.string.dual_pane_manager_parent_folder), () -> {
                String above = upperPath(); if (above != null) go(above); });
            up.setRotation(90f); up.setPadding(dp(11), dp(12), dp(11), dp(12));
            header.addView(up, new LinearLayout.LayoutParams(dp(42), dp(44)));
            trail = new PathTrail(activity, theme, step -> { focus(); go(step); }, () -> { focus(); chooseLocation(this); });
            header.addView(trail, new LinearLayout.LayoutParams(0, dp(44), 1));
            ImageButton options = icon(R.drawable.ic_more, activity.getString(R.string.dual_pane_manager_active_pane_options), () -> { });
            options.setPadding(dp(11), dp(12), dp(11), dp(12));
            options.setOnClickListener(view -> showPaneMenu(this, view));
            header.addView(options, new LinearLayout.LayoutParams(dp(42), dp(44)));
            panel.addView(header, new LinearLayout.LayoutParams(-1, dp(44)));

            LinearLayout emptyBody = new LinearLayout(activity);
            emptyBody.setOrientation(LinearLayout.VERTICAL); emptyBody.setGravity(Gravity.CENTER);
            emptyBody.setPadding(dp(12), dp(8), dp(12), dp(8));
            empty = sheet.text("", 14, theme.muted); empty.setGravity(Gravity.CENTER);
            emptyBody.addView(empty, new LinearLayout.LayoutParams(-1, -2));
            retry = new Button(activity); retry.setText(R.string.ui_retry); retry.setAllCaps(false);
            retry.setMinHeight(dp(48)); retry.setMinWidth(dp(72)); retry.setTextColor(theme.ink); retry.setOnClickListener(v -> refresh());
            emptyBody.addView(retry, new LinearLayout.LayoutParams(-2, -2));
            panel.addView(emptyBody, new LinearLayout.LayoutParams(-1, 0, 1));
            list = new ListView(activity);
            list.setAdapter(adapter); list.setItemsCanFocus(true);
            list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener(){
                @Override public void onScrollStateChanged(android.widget.AbsListView view,int state){thumbnails.setFlinging(state==SCROLL_STATE_FLING);}
                @Override public void onScroll(android.widget.AbsListView view,int first,int visible,int total){appOwnerBadges.viewportChanged();thumbnails.viewportChanged();}
            });
            GroupedSurface.list(list,theme);
            panel.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
            list.setEmptyView(emptyBody);
            panel.setOnDragListener((view, event) -> dragged(event));
        }

        Bundle snapshot() {
            Bundle result = new Bundle();
            result.putString("path", path);
            result.putStringArrayList("history", new ArrayList<>(history));
            result.putStringArrayList("future", new ArrayList<>(future));
            return result;
        }

        void focus() { if (active != this) { active = this; rememberState(); render(); } }
        void resort() { if (ready) { ArrayList<FileEntry> next = new ArrayList<>(entries); next.sort(order()); entries = next; adapter.notifyDataSetChanged(); list.setSelection(0); } }

        private void stillReading() {
            if (!loading || closed) return;
            entries = Collections.emptyList();
            adapter.notifyDataSetChanged();
        }

        private boolean dragged(android.view.DragEvent event) {
            if (!(event.getLocalState() instanceof Carried)) return false;
            Carried carried = (Carried) event.getLocalState();
            switch (event.getAction()) {
                case android.view.DragEvent.ACTION_DRAG_ENTERED: outline(true); return true;
                case android.view.DragEvent.ACTION_DRAG_LOCATION: {
                    float y = event.getY() - list.getTop();
                    int edge = dp(44);
                    if (y < edge) list.scrollListBy(-dp(9)); else if (y > list.getHeight() - edge) list.scrollListBy(dp(9));
                    hover(folderAt(event, carried)); return true;
                }
                case android.view.DragEvent.ACTION_DRAG_EXITED: case android.view.DragEvent.ACTION_DRAG_ENDED:
                    outline(false); hover(-1); return true;
                case android.view.DragEvent.ACTION_DROP: {
                    int folder = folderAt(event, carried);
                    outline(false); hover(-1);
                    if (!ready) return false;
                    drop(carried, this, folder >= 0 ? entries.get(folder).path() : path, header);
                    return true;
                }
                default: return true;
            }
        }
        private int folderAt(android.view.DragEvent event, Carried carried) {
            int at = list.pointToPosition(Math.round(event.getX()) - list.getLeft(), Math.round(event.getY()) - list.getTop());
            if (at < 0 || at >= entries.size() || !entries.get(at).directory) return -1;
            for (FileEntry item : carried.items) if (item.pathEquals(entries.get(at).path())) return -1;
            return at;
        }
        private void hover(int position) {
            if (hovered == position) return;
            for (int at : new int[]{hovered, position}) {
                View row = at < 0 ? null : list.getChildAt(at - list.getFirstVisiblePosition());
                if (row != null) row.setForeground(at == position ? frame(12) : null);
            }
            if (position >= 0) list.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
            hovered = position;
        }
        private void outline(boolean shown) { panel.setForeground(shown ? frame(18) : null); }
        private android.graphics.drawable.Drawable frame(int radius) {
            android.graphics.drawable.GradientDrawable line = new android.graphics.drawable.GradientDrawable();
            line.setCornerRadius(dp(radius)); line.setStroke(dp(2), theme.accent); line.setColor(theme.accent & 0x00FFFFFF | 0x18000000);
            return line;
        }

        private void restoreHistory(ArrayList<String> stack, ArrayList<String> saved) {
            if (saved == null) return;
            for (String location : saved) if (permitted(location)) pushHistory(stack, location);
        }

        private void pushHistory(ArrayList<String> stack, String at) {
            if (stack.size() >= HISTORY_LIMIT) stack.remove(0);
            stack.add(at);
        }

        private String upperPath() {
            String base = boundary(path);
            String upper = new File(path).getParent();
            return base != null && !path.equals(base) && permitted(upper) ? upper : null;
        }

        boolean back() { return traverse(history, future); }
        boolean forward() { return traverse(future, history); }

        private boolean traverse(ArrayList<String> from, ArrayList<String> to) {
            if (from.isEmpty() || preparing) return false;
            focus(); notice = "";
            pushHistory(to, path);
            load(from.remove(from.size() - 1), false);
            return true;
        }

        void go(String next) { navigate(next, true); }

        void navigate(String next, boolean selectPane) {
            if (preparing || !permitted(next) || next.equals(path)) return;
            if (selectPane) focus();
            pushHistory(history, path); future.clear(); notice = ""; load(next, false);
        }

        void refresh() { notice = ""; reload(); }
        void reload() { if (!preparing && !closed) load(path, true); }

        void chrome(Pane from) {
            boolean current = active == this;
            String meaning = from == null ? label : label + " · " + (from == this ? activity.getString(R.string.dual_source) : activity.getString(R.string.dual_destination));
            String base = boundary(path);
            trail.show(base == null ? path : locations.get(base), base == null ? path : base, path);
            up.setEnabled(!preparing && upperPath() != null); up.setAlpha(up.isEnabled() ? 1f : .42f);
            describe(up, activity.getString(R.string.dual_parent, label));
            header.setContentDescription(meaning + ", " + displayPath(path));
            if (header.isSelected() != current || header.getBackground() == null) {
                header.setSelected(current);
                header.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                        AppSheet.shape(current ? theme.selected : theme.chrome, dp(14)),
                        AppSheet.shape(Color.WHITE, dp(14))));
            }
        }

        void cancel() {
            if (cancellation != null) cancellation.cancel();
            if (request != null) request.cancel(true);
        }

        void load(String next, boolean keepSelected) {
            cancel();
            CancellationSignal signal = new CancellationSignal();
            View top = list.getChildAt(0);
            if (ready && top != null) places.put(path, new int[]{list.getFirstVisiblePosition(), top.getTop() - list.getPaddingTop()});
            boolean same = next.equals(path);
            cancellation = signal; path = next; ready = false; loading = true;
            rememberState();
            if (!keepSelected) selected.clear();
            // The rows on screen stay until the next ones are read, so moving around does not blink.
            empty.setText(R.string.ui_opening_folder); retry.setVisibility(View.GONE);
            main.removeCallbacks(slow); main.postDelayed(slow, 350); render();
            try {
                request = worker.submit(() -> {
                    List<FileEntry> delivered = Collections.emptyList();
                    String error = "";
                    try {
                        if (!permitted(next) || useRoot && !index.isRootEnabled()) throw new IOException("This location is no longer available.");
                        List<FileEntry> children = index.listFolder(next, signal);
                        children.removeIf(entry -> !showHidden && entry.hidden);
                        children.sort(order()); signal.throwIfCanceled(); delivered = children;
                    } catch (OperationCanceledException abandoned) { return; }
                    catch (Exception problem) { error = errorText(problem, activity.getString(R.string.dual_this_folder_could_not_be_read)); }
                    List<FileEntry> result = delivered;
                    String problem = error;
                    main.post(() -> {
                        if (closed || signal.isCanceled() || cancellation != signal) return;
                        main.removeCallbacks(slow);
                        entries = result; ready = problem.isEmpty(); loading = false;
                        if (keepSelected && !selected.isEmpty()) {
                            Map<String, FileEntry> remaining = new LinkedHashMap<>();
                            for (FileEntry entry : entries) if (selected.containsKey(entry.path())) remaining.put(entry.path(), entry);
                            selected.clear(); selected.putAll(remaining);
                        }
                        empty.setText(ready ? DualPaneManager.this.activity.getString(R.string.dual_pane_manager_no_items_in_this_folder) : problem);
                        retry.setVisibility(ready ? View.GONE : View.VISIBLE); adapter.notifyDataSetChanged(); render();
                        int[] place = places.get(next);
                        if (!same) list.setSelectionFromTop(place == null ? 0 : place[0], place == null ? 0 : place[1]);
                    });
                });
            } catch (RejectedExecutionException ending) {
                loading = false; main.removeCallbacks(slow); entries = Collections.emptyList(); adapter.notifyDataSetChanged(); empty.setText(R.string.ui_file_access_is_busy); retry.setVisibility(View.VISIBLE); render();
            }
        }

        void selectAll() {
            if (!ready || preparing || opening || FileOperationService.getState().running
                    || entries.isEmpty() || entries.size() > FileClipboard.MAX_ITEMS) return;
            focus(); Pane other = this == left ? right : left;
            other.selected.clear(); other.adapter.notifyDataSetChanged();
            selected.clear();
            for (FileEntry entry : entries) selected.put(entry.path(), entry);
            notice = ""; adapter.notifyDataSetChanged(); render();
        }

        private void toggle(FileEntry entry) {
            if (!ready || preparing || opening || FileOperationService.getState().running) return;
            focus(); Pane other = this == left ? right : left;
            if (selected.remove(entry.path()) == null) {
                if (selected.size() >= FileClipboard.MAX_ITEMS) { notice = activity.getResources().getQuantityString(R.plurals.dual_select_max,FileClipboard.MAX_ITEMS,FileClipboard.MAX_ITEMS); render(); return; }
                other.selected.clear(); other.adapter.notifyDataSetChanged();
                selected.put(entry.path(), entry);
            }
            notice = ""; adapter.notifyDataSetChanged(); render();
        }

        private final class BrowserRows extends BaseAdapter {
            private final ColorStateList choiceTint = new ColorStateList(
                    new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                    new int[]{theme.accent, theme.muted});

            @Override public int getCount() { return entries.size(); }
            @Override public FileEntry getItem(int position) { return entries.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                LinearLayout row, item;
                TextView title, detail;
                ImageButton more;
                ImageView picture, badge, ownerMark;
                CheckBox checked;
                if (recycled == null) {
                    row = new LinearLayout(activity); row.setGravity(Gravity.CENTER_VERTICAL);
                    item = new LinearLayout(activity); item.setGravity(Gravity.CENTER_VERTICAL);
                    item.setPadding(dp(6), 0, dp(2), 0); item.setMinimumHeight(dp(56));
                    item.setClipChildren(false);
                    android.widget.FrameLayout artwork=new android.widget.FrameLayout(activity);
                    artwork.setClipChildren(false);
                    picture = new ImageView(activity);
                    picture.setId(R.id.file_icon);
                    picture.setClipToOutline(true);
                    picture.setOutlineProvider(new android.view.ViewOutlineProvider() {
                        @Override public void getOutline(View view, android.graphics.Outline outline) { outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(9)); }
                    });
                    picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    artwork.addView(picture,new android.widget.FrameLayout.LayoutParams(-1,-1));
                    badge=new ImageView(activity);
                    badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    badge.setImageDrawable(FileSelectionMark.create(activity,theme));
                    android.widget.FrameLayout.LayoutParams badgeLayout=new android.widget.FrameLayout.LayoutParams(dp(16),dp(16),Gravity.END|Gravity.TOP);
                    badgeLayout.setMarginEnd(-dp(3));badgeLayout.topMargin=-dp(3);
                    artwork.addView(badge,badgeLayout);
                    ownerMark=AppOwnerBadges.overlay(activity);
                    android.widget.FrameLayout.LayoutParams ownerLayout=new android.widget.FrameLayout.LayoutParams(dp(14),dp(14),Gravity.END|Gravity.BOTTOM);
                    ownerLayout.setMarginEnd(-dp(2));ownerLayout.bottomMargin=-dp(2);artwork.addView(ownerMark,ownerLayout);
                    item.addView(artwork, new LinearLayout.LayoutParams(dp(38), dp(38)));
                    title = sheet.text("", 14, theme.ink);
                    title.setSingleLine(); title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    detail = sheet.text("", 11, theme.muted);
                    detail.setSingleLine(); detail.setEllipsize(TextUtils.TruncateAt.END);
                    detail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                    LinearLayout words = new LinearLayout(activity); words.setOrientation(LinearLayout.VERTICAL);
                    words.addView(title, new LinearLayout.LayoutParams(-1, -2)); words.addView(detail, new LinearLayout.LayoutParams(-1, -2));
                    LinearLayout.LayoutParams wordsLayout = new LinearLayout.LayoutParams(0, -2, 1); wordsLayout.setMarginStart(dp(10));
                    item.addView(words, wordsLayout);
                    checked = new CheckBox(activity);
                    checked.setId(R.id.file_selection_mark);
                    checked.setButtonTintList(choiceTint);
                    row.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
                    row.addView(checked, new LinearLayout.LayoutParams(dp(44), dp(48)));
                    more = icon(R.drawable.ic_more, activity.getString(R.string.menu_more_actions), () -> { });
                    more.setPadding(dp(11), dp(13), dp(11), dp(13)); more.setAlpha(.8f);
                    row.addView(more, new LinearLayout.LayoutParams(dp(44), dp(48)));
                } else {
                    row = (LinearLayout) recycled; item = (LinearLayout) row.getChildAt(0);
                    checked = (CheckBox) row.getChildAt(1);
                    android.widget.FrameLayout artwork=(android.widget.FrameLayout)item.getChildAt(0);
                    picture = (ImageView) artwork.getChildAt(0);badge=(ImageView)artwork.getChildAt(1);ownerMark=(ImageView)artwork.getChildAt(2);
                    LinearLayout words = (LinearLayout) item.getChildAt(1);
                    title = (TextView) words.getChildAt(0); detail = (TextView) words.getChildAt(1);
                    more = (ImageButton) row.getChildAt(2);
                }
                FileEntry entry = getItem(position);
                boolean picked = selected.containsKey(entry.path());
                GroupedSurface.fileRow(row,theme,GroupedSurface.position(position,getCount()),picked);
                row.setActivated(picked);
                badge.setVisibility(picked?View.VISIBLE:View.INVISIBLE);
                thumbnails.bind(picture, entry, dp(38), useRoot);
                View grip = (View) picture.getParent();
                grip.setOnClickListener(view -> toggle(entry));
                grip.setOnLongClickListener(view -> carry(Pane.this, view, entry));
                grip.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                String when = entry.modified > 0 ? android.text.format.DateUtils.formatDateTime(activity, entry.modified,
                        android.text.format.DateUtils.FORMAT_SHOW_DATE | android.text.format.DateUtils.FORMAT_ABBREV_MONTH) : "";
                String facts = entry.directory ? when : MainActivity.size(entry.size) + (when.isEmpty() || !split.stacked() ? "" : "  ·  " + when);
                detail.setText(facts); detail.setVisibility(facts.isEmpty() ? View.GONE : View.VISIBLE);
                row.setForeground(null);
                boolean choosing = !selected.isEmpty();
                checked.setVisibility(choosing ? View.VISIBLE : View.GONE);
                more.setVisibility(choosing ? View.GONE : View.VISIBLE);
                more.setContentDescription(activity.getString(R.string.menu_more_actions) + ", " + entry.name);
                more.setOnClickListener(view -> { if (ready) { focus(); showFileMenu(Pane.this, view, entry); } });
                title.setText(entry.name);
                String description=activity.getString(entry.directory?R.string.dual_open:R.string.dual_preview,entry.name);
                item.setContentDescription(description);
                appOwnerBadges.bind(item,entry,value->{
                    AppOwnerBadges.present(ownerMark,theme,value);
                    item.setContentDescription(AppOwnerBadges.describe(activity,description,value));
                });
                item.setFocusable(true);
                item.setOnClickListener(view -> { if (!ready) return; focus(); if (!selected.isEmpty()) toggle(entry); else if (entry.directory) go(entry.path()); else openFile(Pane.this, entry); });
                item.setOnLongClickListener(view -> { showFileMenu(Pane.this,view,entry); return true; });
                checked.setChecked(picked);
                checked.setContentDescription(checked.getContext().getString(picked?R.string.pane_deselect_item:R.string.pane_select_item,entry.name));
                checked.setOnClickListener(view -> { toggle(entry); checked.setChecked(selected.containsKey(entry.path())); });
                checked.setOnLongClickListener(view -> { showFileMenu(Pane.this,view,entry); return true; });
                return row;
            }
        }
    }
}
