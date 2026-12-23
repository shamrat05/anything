package dev.fastsearch.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.provider.Settings;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.RippleDrawable;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;

import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.DuplicateFinder;
import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Read-only shared scan, with a separate confirmed action for generated thumbnails. */
final class CleanerSheet {
    enum Mode {
        DUPLICATES(R.string.cleaner_mode_duplicates,R.drawable.ic_duplicate_finder,
                R.string.cleaner_mode_duplicates_hint),
        THUMBNAILS(R.string.cleaner_mode_thumbnails,R.drawable.ic_storage_drawer_grid,
                R.string.cleaner_mode_thumbnails_hint),
        TEMP_CACHE(R.string.cleaner_mode_temp_cache,R.drawable.ic_cleaner,
                R.string.cleaner_mode_temp_cache_hint),
        DOWNLOADS(R.string.cleaner_mode_downloads,R.drawable.ic_download,
                R.string.cleaner_mode_downloads_hint),
        LARGE(R.string.cleaner_mode_large,R.drawable.ic_widget_storage,
                R.string.cleaner_mode_large_hint),
        SCREENSHOTS(R.string.cleaner_mode_screenshots,R.drawable.ic_photo,
                R.string.cleaner_mode_screenshots_hint),
        BACKUPS(R.string.cleaner_mode_backups,R.drawable.ic_history,
                R.string.cleaner_mode_backups_hint),
        ARCHIVES(R.string.cleaner_mode_archives,R.drawable.ic_archive,
                R.string.cleaner_mode_archives_hint),
        SOCIAL(R.string.cleaner_mode_social,R.drawable.ic_message,
                R.string.cleaner_mode_social_hint),
        CUSTOM(R.string.cleaner_mode_custom,R.drawable.ic_subtype,
                R.string.cleaner_mode_custom_hint);

        final int label, hint;
        final int icon;
        Mode(int label,int icon,int hint){this.label=label;this.icon=icon;this.hint=hint;}
    }

    interface Scanner {
        Result scan(Request request,BooleanSupplier cancelled,Progress progress)throws Exception;
    }
    interface Progress { void changed(String phase,long visited); }
    interface PreviewLaunch { void open(AppSheet owner,FileEntry entry,String identity,Runnable returned); }

    static final class Request {
        final String scope, extensions;
        final Mode mode;
        final long minimumAgeMillis, minimumBytes;
        final List<String> excludedFolders, sharedRoots;
        final boolean forceDirect;
        Request(String scope,Mode mode,long minimumAgeMillis,long minimumBytes,String extensions,
                Collection<String> excludedFolders,Collection<String> sharedRoots) {
            this(scope,mode,minimumAgeMillis,minimumBytes,extensions,excludedFolders,sharedRoots,false);
        }
        Request(String scope,Mode mode,long minimumAgeMillis,long minimumBytes,String extensions,
                Collection<String> excludedFolders,Collection<String> sharedRoots,boolean forceDirect) {
            this.scope=scope;this.mode=mode;this.minimumAgeMillis=minimumAgeMillis;this.minimumBytes=minimumBytes;
            this.forceDirect=forceDirect;
            this.extensions=extensions;
            this.excludedFolders=Collections.unmodifiableList(new ArrayList<>(excludedFolders));
            this.sharedRoots=Collections.unmodifiableList(new ArrayList<>(sharedRoots));
        }
    }
    static final class Result {
        final List<Row> rows;
        final List<DuplicateReview.Group> duplicateGroups;
        final long visited, skipped;
        final boolean limited,indexed;
        final int largeHints,downloadHints,screenshotHints;
        Result(List<Row> rows,long visited,long skipped,boolean limited){
            this(rows,Collections.emptyList(),visited,skipped,limited,false);
        }
        Result(List<Row> rows,List<DuplicateReview.Group> duplicateGroups,long visited,long skipped,boolean limited){
            this(rows,duplicateGroups,visited,skipped,limited,false);
        }
        Result(List<Row> rows,List<DuplicateReview.Group> duplicateGroups,long visited,long skipped,boolean limited,boolean indexed){
            this(rows,duplicateGroups,visited,skipped,limited,indexed,0,0,0);
        }
        Result(List<Row> rows,List<DuplicateReview.Group> duplicateGroups,long visited,long skipped,boolean limited,
               boolean indexed,int largeHints,int downloadHints,int screenshotHints){
            this.largeHints=largeHints;this.downloadHints=downloadHints;this.screenshotHints=screenshotHints;
            this.rows=Collections.unmodifiableList(new ArrayList<>(rows));
            this.duplicateGroups=Collections.unmodifiableList(new ArrayList<>(duplicateGroups));
            this.visited=visited;this.skipped=skipped;this.limited=limited;this.indexed=indexed;
        }
    }
    static final class Row {
        final FileEntry entry;
        final String reason, group;
        final boolean suggestedKeep,suggestedReview;
        final DuplicateReview.Group review;
        final DuplicateFinder.Member member;
        Row(FileEntry entry,String reason,String group,boolean suggestedKeep) {
            this(entry,reason,group,suggestedKeep,null,null,false);
        }
        Row(FileEntry entry,String reason,boolean suggestedReview){
            this(entry,reason,null,false,null,null,suggestedReview);
        }
        Row(FileEntry entry,String reason,String group,boolean suggestedKeep,DuplicateReview.Group review,DuplicateFinder.Member member) {
            this(entry,reason,group,suggestedKeep,review,member,false);
        }
        private Row(FileEntry entry,String reason,String group,boolean suggestedKeep,DuplicateReview.Group review,
                    DuplicateFinder.Member member,boolean suggestedReview) {
            this.entry=entry;this.reason=reason;this.group=group;this.suggestedKeep=suggestedKeep;
            this.review=review;this.member=member;this.suggestedReview=suggestedReview;
        }
    }

    static AppSheet create(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                           Scanner scanner,Consumer<AppSheet> dismissed) {
        return create(activity,index,sharedVolumes,scanner,dismissed,null);
    }

    static AppSheet create(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                           Scanner scanner,Consumer<AppSheet> dismissed,Consumer<String> reveal) {
        return new CleanerSheet(activity,index,sharedVolumes,scanner,dismissed,reveal).sheet;
    }

    static AppSheet create(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                           Scanner scanner,Consumer<AppSheet> dismissed,Consumer<String> reveal,Mode firstMode) {
        return create(activity,index,sharedVolumes,scanner,dismissed,reveal,firstMode,null);
    }

    static AppSheet create(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                           Scanner scanner,Consumer<AppSheet> dismissed,Consumer<String> reveal,Mode firstMode,
                           PreviewLaunch preview) {
        CleanerSheet panel=new CleanerSheet(activity,index,sharedVolumes,scanner,dismissed,reveal,
                firstMode==Mode.DUPLICATES);
        panel.preview=preview;panel.begin(firstMode);
        return panel.sheet;
    }

    private void begin(Mode first){
        if(scanner==null||roots.isEmpty()){select(first);return;}
        if(!duplicateEntryPoint&&first==Mode.TEMP_CACHE){mode=first;showOverview();return;}
        select(first);
        if(!hasSavedReview&&first!=Mode.CUSTOM)sheet.content.post(()->{if(!closed&&!scanning&&!hasResults)startScan();});
    }

    private CleanerOverview overview;
    private boolean overviewing;
    private volatile int overviewRun;
    private Future<?> overviewTask;
    /** Unfiltered lists from the overview, so opening a category shows them at once. */
    private final Map<Mode,Result> ready=new java.util.EnumMap<>(Mode.class);

    private void showOverview(){
        if(overview==null){
            overview=new CleanerOverview(activity,sheet,this::openMode,this::refreshAll,this::openStorageSettings);
            sheet.content.addView(overview,sheet.content.indexOfChild(files),new LinearLayout.LayoutParams(-1,0,1));
        }
        revision++;scanning=false;
        if(task!=null){task.cancel(true);task=null;}
        live.hide();
        scope=null;excluded=Collections.emptyList();extensions="";age=0;size=0;
        invalidate("");
        overviewing=true;
        overview.setVisibility(View.VISIBLE);files.setVisibility(View.GONE);controls.setVisibility(View.GONE);
        overview.showSpace();
        for(Map.Entry<Mode,Result> item:ready.entrySet())present(item.getKey(),item.getValue());
        updateChoices();
        sheet.actions.setVisibility(View.GONE);
        checkAll();
    }

    private void leaveOverview(){
        if(!overviewing)return;
        overviewing=false;
        overview.setVisibility(View.GONE);files.setVisibility(View.VISIBLE);controls.setVisibility(View.VISIBLE);
    }

    private void openMode(Mode next){
        if(closed||deleting)return;
        // A list being prepared by the overview is superseded by the one that was asked for.
        overviewRun++;if(overviewTask!=null)overviewTask.cancel(true);overview.busy(false);
        leaveOverview();
        mode=next;resultSort=next==Mode.LARGE?SORT_LARGEST:SORT_SCAN_ORDER;
        invalidate("");updateChoices();
        Result known=ready.get(next);
        if(known!=null){scanning=true;finish(++revision,known,null,Collections.emptyMap());}
        else startScan();
        files.setAlpha(0);files.setTranslationY(dp(18));
        files.animate().alpha(1).translationY(0).setDuration(180).start();
    }

    private void present(Mode which,Result result){
        int count=0;long bytes=0;
        for(Row row:result.rows)if(which==Mode.DUPLICATES?!row.suggestedKeep&&row.member!=null&&!row.member.protectedCopy
                &&row.member.evidence.linkCount==1:which!=Mode.TEMP_CACHE||row.suggestedReview){count++;bytes=DuplicateReview.add(bytes,row.entry.size);}
        overview.found(which,count,bytes,result.limited);
    }

    /** Brings the index up to date with the storage first. The sizes on screen stay until the new ones are in. */
    private void refreshAll(){
        if(closed||index==null)return;
        if(FileIndex.hasAccess(activity))index.refresh();
        overview.busy(true);
        listAgainWhenIndexSettles(()->true);
    }

    private void listAgainWhenIndexSettles(BooleanSupplier needed){
        final int run=++overviewRun;
        overviewTask=worker.submit(()->{
            long limit=android.os.SystemClock.elapsedRealtime()+60_000;
            while(!closed&&overviewRun==run&&(index.hasPendingWork()||index.getState().scanning)
                    &&android.os.SystemClock.elapsedRealtime()<limit)
                android.os.SystemClock.sleep(40);
            ui.post(()->{
                if(closed||overviewRun!=run)return;
                if(needed.getAsBoolean())ready.clear();
                checkAll();
            });
        });
    }

    /** Fills in every category that is not listed yet, straight from the index. */
    private void checkAll(){
        if(closed||scanner==null||roots.isEmpty())return;
        final int run=++overviewRun;
        java.util.Set<Mode> known=java.util.EnumSet.noneOf(Mode.class);known.addAll(ready.keySet());
        if(known.size()==CleanerOverview.ORDER.length){overview.busy(false);return;}
        overview.busy(true);
        overviewTask=worker.submit(()->{
            BooleanSupplier cancelled=()->closed||overviewRun!=run||Thread.currentThread().isInterrupted();
            for(Mode next:CleanerOverview.ORDER){
                if(known.contains(next))continue;
                if(cancelled.getAsBoolean())return;
                ui.post(()->{if(!closed&&overviewRun==run)overview.checking(next);});
                Result result;
                try{result=scanner.scan(new Request(null,next,0,0,"",Collections.emptyList(),roots.keySet()),cancelled,(phase,count)->{});}
                catch(Exception|OutOfMemoryError unavailable){break;}
                ui.post(()->{if(closed||overviewRun!=run)return;ready.put(next,result);present(next,result);});
            }
            ui.post(()->{
                if(closed||overviewRun!=run)return;
                overview.busy(false);
                // Opened while the index was still catching up: list once more, only if that changed anything.
                if(caughtUp||index==null)return;
                caughtUp=true;
                if(index.hasPendingWork()||index.getState().scanning){
                    final List<FileEntry> before=index.getState().entries;
                    listAgainWhenIndexSettles(()->index.getState().entries!=before);
                }
            });
        });
    }
    private boolean caughtUp;

    private static final long DAY=24L*60*60*1000;
    private static final long MIB=1024L*1024;
    private static final long[] AGES={0,7*DAY,30*DAY,90*DAY,365*DAY};
    private static final long[] SIZES={0,MIB,10*MIB,100*MIB,1024*MIB};
    private final AppSheet sheet;
    private final Activity activity;
    private final ThumbnailLoader thumbnails;
    private final FileIndex index;
    private final Scanner scanner;
    private final Consumer<String> reveal;
    private PreviewLaunch preview;
    private Future<?> previewTask;
    private final Map<String,String> roots;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor worker=new ScheduledThreadPoolExecutor(1,r->new Thread(r,"cleaner-review"));
    private final TextView scopeLabel, status;
    private final Button scanType, run, selectExtras, removeSelected;
    private final ImageButton clearExtras;
    private final ImageButton pick, configure, reviewOptions, resultSearchToggle;
    private final boolean duplicateEntryPoint;
    private final java.util.LinkedHashSet<String> selectedFiles=new java.util.LinkedHashSet<>();
    private final Map<FileEntry,Boolean> deletionEligibility=new java.util.HashMap<>();
    private final String[] RESULT_VIEWS;
    private final String[] RESULT_SORTS;
    private static final int SORT_SCAN_ORDER=0,SORT_LARGEST=2;
    private int resultView,resultSort;
    private boolean hasResults,hasIndexedResults,hasSavedReview,savedBusy,deleting;
    private FileOperationService.Listener deletionListener;
    private final LinearLayout resultControls,controls;
    private final LivePreview live;
    private final java.util.concurrent.ExecutorService previews=java.util.concurrent.Executors.newSingleThreadExecutor(r->new Thread(r,"cleaner-preview"));
    private EditText resultSearch;
    private boolean resultSearchExpanded;
    private final ImageButton shownSelection;
    private boolean onlySelected;
    private String resultQuery="";
    private final Runnable resultFilter=()->{
        if(!this.closed&&resultSearch!=null)applyResultFilter();
    };
    private final TextView selectionStatus;
    private final LinearLayout foot;
    private final ImageButton viewToggle;
    private final FileTypeTabs types;
    private int typeFilter=FileTypeTabs.ALL,columns=3;
    final DuplicateReview duplicateReview=new DuplicateReview();
    private final ProgressBar spinner;
    private final EdgeFastScroll.List files;
    private LinearLayout reviewAlternatives;
    private final Rows adapter=new Rows();
    private List<Row> rows=Collections.emptyList();
    private List<Object> display=Collections.emptyList();
    private List<String> excluded=Collections.emptyList();
    private Mode mode=Mode.DUPLICATES;
    private String scope, extensions="";
    private int age, size;
    private volatile boolean closed;
    private boolean scanning;
    private volatile int revision;
    private Future<?> task;
    private FolderPathDialog picker;
    private AppSheet secondary;

    private CleanerSheet(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                         Scanner scanner,Consumer<AppSheet> dismissed,Consumer<String> reveal) {
        this(activity,index,sharedVolumes,scanner,dismissed,reveal,false);
    }

    private CleanerSheet(Activity activity,FileIndex index,Map<String,String> sharedVolumes,
                         Scanner scanner,Consumer<AppSheet> dismissed,Consumer<String> reveal,
                         boolean duplicateFinder) {
        this.reveal=reveal;duplicateEntryPoint=duplicateFinder;
        RESULT_VIEWS=activity.getResources().getStringArray(R.array.cleaner_result_views);
        RESULT_SORTS=activity.getResources().getStringArray(R.array.cleaner_result_sorts);
        this.activity=activity;this.index=index;this.scanner=scanner;
        thumbnails=new ThumbnailLoader(activity);
        hasSavedReview=CleanerReviewState.exists(activity,duplicateEntryPoint);
        roots=validatedVolumes(sharedVolumes);
        sheet=new AppSheet(activity,duplicateFinder?activity.getString(R.string.cleaner_sheet_duplicate_finder):activity.getString(R.string.cleaner_sheet_smart_cleaner),true);
        sheet.content.setPadding(0,dp(4),0,dp(4));
        resultSearchToggle=toolIcon(R.drawable.ic_search,activity.getString(R.string.cleaner_search_results),
                this::toggleResultSearch);
        resultSearchToggle.setVisibility(View.GONE);
        sheet.headerAction(resultSearchToggle);
        reviewOptions=toolIcon(R.drawable.ic_options,activity.getString(R.string.cleaner_review_options),this::chooseReviewOptions);
        sheet.headerAction(reviewOptions);
        sheet.setBackNavigation(()->{
            if(resultSearchExpanded){closeResultSearch();return true;}
            if(closeLive())return true;
            if(overview!=null&&!overviewing&&!deleting){showOverview();return true;}
            return false;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        sheet.setOnDismissListener(dialog->{
            close();
            if(dismissed!=null)dismissed.accept(sheet);
        });

        controls=new LinearLayout(activity);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        scanType=button(activity.getString(mode.label),mode.icon,this::chooseScanType);
        scanType.setMaxLines(2);scanType.setEllipsize(TextUtils.TruncateAt.END);
        scanType.setContentDescription(activity.getString(R.string.cleaner_sheet_scan_type, activity.getString(mode.label)));
        controls.addView(scanType,new LinearLayout.LayoutParams(0,dp(54),1));
        pick=toolIcon(R.drawable.ic_folder,activity.getString(R.string.cleaner_choose_storage_or_folder),this::chooseScope);
        controls.addView(pick);
        configure=toolIcon(R.drawable.ic_subtype,activity.getString(R.string.cleaner_filter_options),this::chooseFilters);
        controls.addView(configure);
        controls.addView(toolIcon(R.drawable.ic_sort,activity.getString(R.string.cleaner_sheet_sort_results),()->chooseResultOrder(false)));
        viewToggle=toolIcon(R.drawable.ic_storage_drawer_grid,activity.getString(R.string.cleaner_view_grid),
                ()->zoomTo(resultView==2?1:2+4-columns,null));
        controls.addView(viewToggle);
        sheet.content.addView(controls,new LinearLayout.LayoutParams(-1,-2));

        scopeLabel=sheet.text("",12,sheet.theme.muted);
        scopeLabel.setSingleLine(true);scopeLabel.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        scopeLabel.setPadding(dp(5),dp(6),dp(5),0);
        sheet.content.addView(scopeLabel,new LinearLayout.LayoutParams(-1,-2));

        status=sheet.text("",13,sheet.theme.muted);
        status.setPaddingRelative(dp(5),dp(4),dp(5),dp(4));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        sheet.content.addView(status,new LinearLayout.LayoutParams(-1,-2));

        reviewAlternatives=new LinearLayout(activity);
        reviewAlternatives.setOrientation(LinearLayout.VERTICAL);
        reviewAlternatives.setVisibility(View.GONE);
        sheet.content.addView(reviewAlternatives,new LinearLayout.LayoutParams(-1,-2));

        resultControls=new LinearLayout(activity);
        resultControls.setGravity(Gravity.CENTER_VERTICAL);
        resultControls.setVisibility(View.GONE);
        resultSearch=new Controls.Field(activity);
        resultSearch.setSingleLine();resultSearch.setTextSize(14);
        resultSearch.setHint(R.string.cleaner_search_results);
        resultSearch.setContentDescription(activity.getString(R.string.cleaner_search_results));
        resultSearch.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        resultSearch.setOnEditorActionListener((view,action,event)->{
            if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_DONE)return false;
            hideResultKeyboard();
            return true;
        });
        resultSearch.setTextColor(sheet.theme.ink);resultSearch.setHintTextColor(sheet.theme.muted);
        resultSearch.setPaddingRelative(dp(12),0,dp(12),0);
        resultSearch.setBackground(sheet.theme.searchFieldBackground(dp(12),dp(1)));
        resultSearch.setFilters(new InputFilter[]{new InputFilter.LengthFilter(120)});
        resultSearch.setVisibility(View.GONE);
        resultSearch.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                ui.removeCallbacks(resultFilter);ui.postDelayed(resultFilter,125);
            }
            public void afterTextChanged(android.text.Editable editable){}
        });
        resultControls.addView(resultSearch,new LinearLayout.LayoutParams(-1,dp(48)));
        sheet.content.addView(resultControls,new LinearLayout.LayoutParams(-1,-2));
        types=new FileTypeTabs(activity,sheet.theme,type->{
            typeFilter=type;types().show(type);rebuildDisplay();updateDuplicateChoices();files().setSelection(0);
        });
        sheet.content.addView(types,new LinearLayout.LayoutParams(-1,-2));
        // Everything that acts on a selection sits together at the bottom, under the thumb.
        foot=new LinearLayout(activity);foot.setOrientation(LinearLayout.VERTICAL);
        foot.setPadding(dp(4),dp(4),dp(4),dp(6));
        selectionStatus=sheet.text("",13,sheet.theme.muted);
        selectionStatus.setPaddingRelative(dp(8),dp(2),dp(8),dp(6));
        selectionStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        foot.addView(selectionStatus,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout buttons=new LinearLayout(activity);buttons.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        clearExtras=toolIcon(R.drawable.ic_close,activity.getString(R.string.cleaner_sheet_clear_selection),()->{
            duplicateReview.clear();selectedFiles.clear();duplicateChoicesChanged();
        });
        buttons.addView(clearExtras);
        shownSelection=toolIcon(R.drawable.ic_select,activity.getString(R.string.cleaner_sheet_show_selected),this::toggleSelectedOnly);
        buttons.addView(shownSelection);
        selectExtras=DesignSystem.action(activity,sheet.theme,false);
        selectExtras.setText(R.string.cleaner_smart_select);selectExtras.setSingleLine();
        selectExtras.setOnClickListener(v->showSmartSelect());
        buttons.addView(selectExtras,new LinearLayout.LayoutParams(-2,dp(52)));
        removeSelected=DesignSystem.action(activity,sheet.theme,true);
        removeSelected.setSingleLine();
        removeSelected.setOnClickListener(v->{
            if(mode==Mode.DUPLICATES)reviewDuplicateSelection();
            else reviewOrdinarySelection(selectedOrdinary());
        });
        ((Controls.Key)removeSelected).worded();
        LinearLayout.LayoutParams removing=new LinearLayout.LayoutParams(-2,dp(50));removing.setMarginStart(dp(8));
        buttons.addView(removeSelected,removing);
        foot.addView(buttons,new LinearLayout.LayoutParams(-1,-2));
        foot.setVisibility(View.GONE);
        sheet.fixedFooter(foot);

        spinner=WaveBar.create(activity);
        spinner.setIndeterminate(true);spinner.setVisibility(View.GONE);
        sheet.content.addView(spinner,new LinearLayout.LayoutParams(-1,dp(8)));

        live=new LivePreview(activity,sheet.theme,previews,thumbnails,new LivePreview.Host(){
            @Override public FileEntry beside(FileEntry entry,int direction){
                List<Row> order=shownRows();
                for(int i=0;i<order.size();i++)if(order.get(i).entry==entry){
                    int next=i+direction;return next<0||next>=order.size()?null:order.get(next).entry;
                }
                return null;
            }
            @Override public boolean selectable(FileEntry entry){
                Row row=rowOf(entry);
                return !deleting&&row!=null&&(row.review!=null?row.review.eligible(row.member):canRemove(row));
            }
            @Override public boolean selected(FileEntry entry){Row row=rowOf(entry);return row!=null&&isMarked(row);}
            @Override public void select(FileEntry entry){Row row=rowOf(entry);if(row!=null)toggleReviewSelection(row);}
            @Override public void shown(FileEntry entry){
                for(int i=0;i<display.size();i++){
                    Object item=display.get(i);
                    if(CleanerSheet.holds(item,entry)){
                        if(i<=files.getFirstVisiblePosition()||i>=files.getLastVisiblePosition())files.setSelectionFromTop(i,dp(40));
                        break;
                    }
                }
                adapter.notifyDataSetChanged();
            }
            @Override public void open(FileEntry entry){Row row=rowOf(entry);if(row!=null)openPreview(row,null);}
            @Override public boolean root(){return false;}
            @Override public android.widget.AbsListView list(){return files;}
            @Override public boolean holds(int at,FileEntry entry){return at<display.size()&&CleanerSheet.holds(display.get(at),entry);}
            @Override public View cell(View row,FileEntry entry){
                int at=live.position();Object item=at<0||at>=display.size()?null:display.get(at);
                if(item instanceof GridRow&&row instanceof ViewGroup){
                    List<Row> line=((GridRow)item).rows;
                    for(int i=0;i<line.size();i++)if(line.get(i).entry==entry&&((ViewGroup)row).getChildAt(i)!=null)return ((ViewGroup)row).getChildAt(i);
                }
                return row;
            }
        });
        LinearLayout.LayoutParams dock=new LinearLayout.LayoutParams(-1,-2);dock.bottomMargin=dp(6);
        sheet.content.addView(live,dock);

        files=new EdgeFastScroll.List(activity);
        GroupedSurface.list(files,sheet.theme);files.setAdapter(adapter);
        files.setOnScrollListener(new android.widget.AbsListView.OnScrollListener(){
            public void onScrollStateChanged(android.widget.AbsListView view,int state){
                thumbnails.setFlinging(state==SCROLL_STATE_FLING);
            }
            public void onScroll(android.widget.AbsListView view,int first,int visible,int total){
                thumbnails.viewportChanged();
            }
        });
        files.labels=position->{
            if(position<0||position>=display.size())return "";
            Object item=display.get(position);
            return item instanceof Row?((Row)item).entry.name:item instanceof GridRow?((GridRow)item).rows.get(0).entry.name
                    :scanText(((DuplicateReview.Group)item).label);
        };
        files.setOnItemClickListener((parent,view,position,rowId)->{
            Object item=display.get(position);
            if(item instanceof Row)look((Row)item);else if(item instanceof DuplicateReview.Group)toggleExtras((DuplicateReview.Group)item);
        });
        enablePinch();
        int step=Math.max(0,Math.min(4,activity.getSharedPreferences("ui",0).getInt(VIEW_PREFERENCE,1)));
        resultView=step==0?1:step==1?0:2;if(step>1)columns=6-step;
        updateViewToggle();
        files.setOnItemLongClickListener((parent,view,position,rowId)->{
            Object item=display.get(position);
            if(item instanceof DuplicateReview.Group){reviewGroup((DuplicateReview.Group)item);return true;}
            if(!(item instanceof Row))return false;
            review((Row)item);return true;
        });
        sheet.content.addView(files,new LinearLayout.LayoutParams(-1,0,1));

        run=sheet.action(activity.getString(R.string.cleaner_sheet_scan_storage),true,false,null);
        run.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
        run.setMinHeight(dp(48));run.setMinimumHeight(dp(48));
        run.setPaddingRelative(dp(16),dp(4),dp(16),dp(4));
        run.setOnClickListener(v->{
            if(scanning)cancelScan(activity.getString(R.string.cleaner_scan_canceled_no_files_changed));
            else startScan(null,hasIndexedResults);
        });
        updateChoices();
        setStatus(readyMessage());
    }

    private void chooseReviewOptions(){
        if(scanning||closed||secondary!=null||savedBusy||deleting)return;
        AppSheet options=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_options));
        secondary=options;
        options.setOnDismissListener(ignored->{if(secondary==options)secondary=null;});
        if(hasResults){
            if(hasIndexedResults)menuOption(options,activity.getString(R.string.cleaner_rescan_storage),
                    ()->startScan(null,true));
            menuOption(options,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_save_review),this::saveReview);
        }
        if(hasSavedReview)menuOption(options,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_resume_saved_review),this::resumeReview);
        if(!duplicateEntryPoint)menuOption(options,activity.getString(R.string.cleaner_anything_s_thumbnail_cache),this::reviewCache);
        options.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),false,false,null);
        options.show();
    }

    private void menuOption(AppSheet panel,String label,Runnable action){
        Button option=button(label,R.drawable.ic_options,()->{
            panel.dismiss();if(secondary==panel)secondary=null;action.run();
        });
        panel.content.addView(option,new LinearLayout.LayoutParams(-1,-2));
    }

    private void chooseResultOrder(boolean layout){
        if(closed||scanning||secondary!=null)return;
        AppSheet options=new AppSheet(activity,layout?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_result_view):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_sort_results));
        secondary=options;
        options.setOnDismissListener(ignored->{if(secondary==options)secondary=null;});
        String[] labels=layout?RESULT_VIEWS:RESULT_SORTS;
        for(int i=!layout&&mode==Mode.LARGE?1:0;i<labels.length;i++){
            int next=i;
            boolean current=i==(layout?resultView:selectedResultSort());
            Button option=button(labels[i],R.drawable.ic_check,()->{
                if(layout)resultView=next;
                else resultSort=next;
                rebuildDisplay();files.setSelection(0);options.dismiss();if(secondary==options)secondary=null;
            });
            option.setSelected(current);
            // Only the order in use carries the tick; the others keep its space so the names line up.
            for(android.graphics.drawable.Drawable icon:option.getCompoundDrawablesRelative())if(icon!=null)icon.mutate().setAlpha(current?255:0);
            option.setContentDescription(labels[i]+(current?", current":""));
            options.content.addView(option,new LinearLayout.LayoutParams(-1,-2));
        }
        options.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),false,false,null);
        options.show();
    }

    private void saveReview(){
        if(!hasResults||scanning||closed||deleting||savedBusy)return;
        List<CleanerReviewState.Mark> marks=new ArrayList<>();
        if(mode==Mode.DUPLICATES){
            for(Row row:rows)if(row.review!=null){
                DuplicateFinder.Member keeper=row.review.keeper();
                if(row.review.isSelected(row.member)||row.member==keeper&&keeper!=row.review.proof.keep)
                    marks.add(new CleanerReviewState.Mark(row.entry.path(),row.member.evidence.revision,
                            keeper.entry.path(),keeper.evidence.revision,row.review.isSelected(row.member)));
            }
        }
        List<Row> ordinary=selectedOrdinary();
        if(marks.size()+ordinary.size()>CleanerReviewState.MAX_MARKS){
            setStatus(CleanerSheet.this.activity.getResources().getQuantityString(R.plurals.cleaner_sheet_save_up_to_choices, CleanerReviewState.MAX_MARKS, CleanerReviewState.MAX_MARKS));return;
        }
        int sourceRevision=revision;
        CleanerReviewState settings=new CleanerReviewState(mode,scope,age,size,extensions,excluded,
                resultSearch.getText().toString(),resultView,resultSort,onlySelected,marks);
        savedBusy=true;updateChoices();
        worker.submit(()->{
            String problem=null;
            try{
                for(Row row:ordinary){
                    CleanerScopedWalk.checkpoint(()->closed||revision!=sourceRevision);
                    String identity=CleanerRemoval.identity(row.entry,roots.keySet(),settings.scope,settings.excluded);
                    marks.add(new CleanerReviewState.Mark(row.entry.path(),identity,null,null,true));
                }
                CleanerScopedWalk.checkpoint(()->closed||revision!=sourceRevision);
                CleanerReviewState.save(activity,duplicateEntryPoint,new CleanerReviewState(settings.mode,settings.scope,
                        settings.age,settings.size,settings.extensions,settings.excluded,settings.query,settings.view,
                        settings.sort,settings.onlySelected,marks));
            }catch(Exception failed){problem=activity.getString(R.string.cleaner_couldn_t_save_the_review_scan_again_if_files);}
            String error=problem;
            ui.post(()->{
                if(closed)return;
                savedBusy=false;hasSavedReview=CleanerReviewState.exists(activity,duplicateEntryPoint);
                updateChoices();
                if(revision==sourceRevision)setStatus(error==null?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_saved_resume_will_scan_again):error);
            });
        });
    }

    private void resumeReview(){
        if(!hasSavedReview||scanning||closed||deleting||savedBusy)return;
        if(scanner==null||roots.isEmpty()){setStatus(readyMessage());return;}
        savedBusy=true;updateChoices();
        worker.submit(()->{
            CleanerReviewState state=null;
            try{state=CleanerReviewState.read(activity,duplicateEntryPoint);}catch(Exception unavailable){}
            CleanerReviewState saved=state;
            ui.post(()->{
                if(closed)return;
                savedBusy=false;
                if(!validSavedReview(saved)){updateChoices();setStatus(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_saved_storage_or_folder_is_unavailable));return;}
                mode=saved.mode;scope=saved.scope;age=saved.age;size=saved.size;
                extensions=saved.extensions;excluded=saved.excluded;
                resultView=saved.view;resultSort=saved.sort;
                startScan(saved);
            });
        });
    }

    private boolean validSavedReview(CleanerReviewState saved){
        if(saved==null||saved.age<0||saved.age>=AGES.length||saved.size<0||saved.size>=SIZES.length
                ||saved.view<0||saved.view>=RESULT_VIEWS.length||saved.sort<0||saved.sort>=RESULT_SORTS.length
                ||!validExtensions(saved.extensions)
                ||saved.scope!=null&&(!saved.scope.equals(normalize(saved.scope))||!allowedScope(roots.keySet(),saved.scope)))
            return false;
        for(String path:saved.excluded)if(!path.equals(normalize(path))||!allowedScope(roots.keySet(),path)
                ||roots.containsKey(path)||saved.scope!=null&&(!isInside(path,saved.scope)||saved.scope.equals(path)))return false;
        return true;
    }

    private static Map<String,CleanerReviewState.Mark> validatedSavedMarks(Request request,Result result,
            CleanerReviewState saved,BooleanSupplier canceled)throws IOException{
        Map<String,CleanerReviewState.Mark> wanted=new java.util.HashMap<>(),accepted=new java.util.HashMap<>();
        for(CleanerReviewState.Mark mark:saved.marks)wanted.put(mark.path,mark);
        for(Row row:result.rows){
            CleanerReviewState.Mark mark=wanted.get(row.entry.path());
            if(mark==null)continue;
            CleanerScopedWalk.checkpoint(canceled);
            if(row.member!=null){
                if(mark.keeper!=null&&mark.identity.equals(row.member.evidence.revision))accepted.put(mark.path,mark);
            }else if(mark.keeper==null&&mark.selected&&CleanerRemoval.eligible(request.mode,row,request.sharedRoots,
                    request.scope,request.excludedFolders)){
                try{if(mark.identity.equals(CleanerRemoval.identity(row.entry,request.sharedRoots,request.scope,request.excludedFolders)))
                    accepted.put(mark.path,mark);}catch(Exception changed){/* Keep changed files unselected. */}
            }
        }
        return accepted;
    }

    private void applySavedReview(CleanerReviewState saved,Map<String,CleanerReviewState.Mark> matching){
        Map<DuplicateReview.Group,List<Row>> marked=new LinkedHashMap<>();
        for(Row row:rows){
            CleanerReviewState.Mark mark=matching.get(row.entry.path());
            if(mark==null)continue;
            if(row.review==null){selectedFiles.add(mark.path);continue;}
            marked.computeIfAbsent(row.review,ignored->new ArrayList<>()).add(row);
        }
        for(Map.Entry<DuplicateReview.Group,List<Row>> section:marked.entrySet()){
            DuplicateReview.Group group=section.getKey();
            if(!group.complete)continue;
            List<Row> requested=section.getValue();
            CleanerReviewState.Mark mark=matching.get(requested.get(0).entry.path());
            DuplicateFinder.Member keeper=null;
            for(DuplicateFinder.Member member:group.visible){
                if(member.entry.pathEquals(mark.keeper)&&member.evidence.revision.equals(mark.keeperIdentity)){keeper=member;break;}
            }
            if(keeper==null)continue;
            if(keeper!=group.keeper()&&!group.chooseKeep(keeper))continue;
            for(Row row:requested){
                CleanerReviewState.Mark wanted=matching.get(row.entry.path());
                if(wanted.selected&&keeper.entry.pathEquals(wanted.keeper)
                        &&keeper.evidence.revision.equals(wanted.keeperIdentity)&&group.eligible(row.member))
                    group.toggle(row.member);
            }
        }
        resultSearch.setText(saved.query);
        resultSearchExpanded=!saved.query.isEmpty();
        ui.removeCallbacks(resultFilter);
        resultQuery=saved.query.trim().toLowerCase(java.util.Locale.ROOT);
        onlySelected=saved.onlySelected&&(!selectedFiles.isEmpty()||duplicateReview.selectedCount()>0);
    }

    private boolean canRemove(Row row){
        return deletionEligibility.computeIfAbsent(row.entry,
                ignored->CleanerRemoval.eligible(mode,row,roots.keySet(),scope,excluded));
    }

    private boolean isMarked(Row row){
        return row.review==null?selectedFiles.contains(row.entry.path()):row.review.isSelected(row.member);
    }

    private List<Row> selectedOrdinary(){
        List<Row> selected=new ArrayList<>();
        if(!selectedFiles.isEmpty())for(Row row:rows)if(row.review==null&&isMarked(row)&&canRemove(row))selected.add(row);
        return selected;
    }

    private void toggleReviewSelection(Row row){
        if(scanning||deleting||row.review==null&&!canRemove(row))return;
        if(row.review!=null){
            if(duplicateReview.matches(row.review)&&row.review.toggle(row.member))duplicateChoicesChanged();
        }else{
            String path=row.entry.path();
            if(!selectedFiles.remove(path)){
                if(selectedFiles.size()==FileClipboard.MAX_ITEMS){setStatus(CleanerSheet.this.activity.getResources().getQuantityString(R.plurals.cleaner_sheet_select_up_to_files_at_a_time, FileClipboard.MAX_ITEMS, FileClipboard.MAX_ITEMS));return;}
                selectedFiles.add(path);
            }
            duplicateChoicesChanged();
        }
    }

    private String deletionReceipt="";
    private void reviewOrdinarySelection(List<Row> selection){
        if(closed||scanning||deleting||selection.isEmpty()||selection.size()>FileClipboard.MAX_ITEMS)return;
        java.util.Set<Row> current=new java.util.HashSet<>(rows);
        List<FileEntry> entries=new ArrayList<>(selection.size());
        for(Row row:selection){if(!current.contains(row)||!canRemove(row))return;entries.add(row.entry);}
        confirmDeletion(entries,null);
    }

    /** With keepers given, a copy is only removed while the copy it is matched with is still unchanged. */
    private void confirmDeletion(List<FileEntry> entries,List<DuplicateFinder.Member> keepers){
        if(closed||scanning||deleting||secondary!=null||entries.isEmpty()||FileOperationService.getState().running)return;
        if(android.os.Build.VERSION.SDK_INT<=29&&activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED){
            setStatus(activity.getString(R.string.cleaner_sheet_allow_storage_changes_then_review_deletion_again));
            activity.requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},33);return;
        }
        AppSheet confirm=new AppSheet(activity,activity.getString(R.string.cleaner_sheet_delete, fileCount(entries.size())));
        secondary=confirm;
        java.util.concurrent.atomic.AtomicReference<Future<?>> pending=new java.util.concurrent.atomic.AtomicReference<>();
        confirm.setOnDismissListener(ignored->{
            if(secondary==confirm)secondary=null;
            Future<?> check=pending.getAndSet(null);if(check!=null)check.cancel(true);
        });
        long bytes=0;boolean sensitive=false;
        for(FileEntry entry:entries){bytes=DuplicateReview.add(bytes,entry.size);sensitive|=CleanerRemoval.sensitive(mode,entry);}
        confirm.content.addView(confirm.text(estimate(bytes),22,confirm.theme.ink));
        for(int i=0;i<Math.min(entries.size(),5);i++){
            TextView name=confirm.text(ZipDirectory.safeLabel(entries.get(i).name),15,confirm.theme.ink);
            name.setPadding(0,dp(8),0,0);name.setSingleLine(true);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            confirm.content.addView(name);
            confirm.content.addView(confirm.text(ZipDirectory.safeLabel(placeOf(entries.get(i).parent)),13,confirm.theme.muted));
        }
        if(entries.size()>5)confirm.content.addView(confirm.text(activity.getString(R.string.cleaner_sheet_more, number(entries.size()-5)),13,confirm.theme.muted));
        if(sensitive)confirm.content.addView(confirm.text(activity.getString(R.string.cleaner_sensitive_note),14,confirm.theme.ink));
        TextView notice=confirm.text(activity.getString(R.string.cleaner_sheet_checking_files),13,confirm.theme.muted);
        notice.setPadding(0,dp(12),0,dp(4));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        if(keepers!=null)confirm.content.addView(confirm.text(activity.getString(R.string.cleaner_copy_originals),13,confirm.theme.muted));
        confirm.content.addView(notice);
        confirm.action(activity.getString(R.string.cleaner_sheet_cancel),false,false,null);
        Button remove=confirm.action(activity.getString(R.string.cleaner_sheet_delete_permanently),true,true,null);
        remove.setEnabled(false);
        int generation=revision;String folder=scope;List<String> exclusions=excluded;
        confirm.show();
        pending.set(worker.submit(()->{
            CleanerRemoval.Prepared prepared=null;
            try{
                List<FileEntry> wanted=entries;
                if(keepers!=null){
                    wanted=new ArrayList<>();Map<DuplicateFinder.Member,Boolean> kept=new java.util.HashMap<>();
                    for(int i=0;i<entries.size();i++){
                        DuplicateFinder.Member keeper=keepers.get(i);Boolean safe=kept.get(keeper);
                        if(safe==null){
                            try{CleanerPreviewAccess.check(keeper.entry,keeper,roots.keySet(),null,Collections.emptyList());safe=true;}
                            catch(Exception changed){safe=false;}
                            kept.put(keeper,safe);
                        }
                        if(safe)wanted.add(entries.get(i));
                    }
                }
                CleanerRemoval.Prepared checked=CleanerRemoval.prepare(activity,wanted,roots.keySet(),folder,exclusions);
                prepared=new CleanerRemoval.Prepared(checked.snapshot,checked.skipped+entries.size()-wanted.size());
            }catch(Exception stale){/* Shown below. */}
            CleanerRemoval.Prepared verified=prepared;
            ui.post(()->{
                if(closed||revision!=generation||secondary!=confirm)return;
                if(verified==null||verified.snapshot==null){
                    notice.setText(R.string.cleaner_sheet_a_file_changed_or_is_unavailable_scan_again);return;
                }
                String warning=activity.getString(R.string.cleaner_sheet_these_files_will_be_permanently_deleted_not_moved);
                notice.setText(verified.skipped==0?warning
                        :activity.getString(R.string.cleaner_skipped_changed,fileCount(verified.skipped))+" "+warning);
                remove.setEnabled(true);
                remove.setOnClickListener(view->{
                    if(closed||revision!=generation||secondary!=confirm||deleting)return;
                    try{
                        java.util.Set<String> going=new java.util.HashSet<>();
                        for(int i=0;i<verified.snapshot.entries.length();i++)
                            going.add(verified.snapshot.entries.optJSONObject(i).optString("path"));
                        List<Row> before=rows;
                        FileOperationService.delete(activity,verified.snapshot,(removed,state)->{
                            if(!closed&&revision==generation)restoreKept(before,going,removed);
                        });
                        deleting=true;
                        trackDelete();
                        // The list answers at once. Anything Android refuses to delete comes back below.
                        removeRows(going);
                        confirm.dismiss();setStatus(activity.getString(R.string.cleaner_sheet_deleting_files));updateChoices();
                    }catch(IOException unavailable){notice.setText(FailureText.display(activity, unavailable.getMessage()));}
                });
            });
        }));
    }

    private void trackDelete(){
        deletionListener=state->{
            if(!deleting)return;
            if(state.running){setStatus(state.status);return;}
            if(deletionListener!=null){FileOperationService.removeListener(deletionListener);deletionListener=null;}
            deleting=false;
            boolean clean=state.error==null||state.error.isEmpty();
            setStatus(clean?activity.getResources().getQuantityString(R.plurals.cleaner_deleted_count,state.completed,number(state.completed)):state.error);
            TouchFeedback.play(files,clean?TouchFeedback.Cue.DONE:TouchFeedback.Cue.ERROR);
            updateChoices();
        };
        FileOperationService.addListener(deletionListener);
    }

    /** Takes removed files out of every list in memory. Nothing is scanned or compared again. */
    private void removeRows(java.util.Set<String> removed){
        if(removed.isEmpty())return;
        FileEntry shown=live.current(),next=null;
        if(shown!=null&&removed.contains(shown.path())){
            boolean after=false;
            for(Row row:shownRows()){
                if(row.entry==shown)after=true;
                else if(!removed.contains(row.entry.path())){next=row.entry;if(after)break;}
            }
        }
        duplicateReview.removed(removed);
        List<Row> left=new ArrayList<>(rows.size());
        for(Row row:rows)if(!removed.contains(row.entry.path())&&(row.review==null||duplicateReview.matches(row.review)))left.add(row);
        rows=left;
        int groups=duplicateReview.groupCount();
        caption=rows.isEmpty()?"":mode==Mode.DUPLICATES&&groups>0?activity.getResources().getQuantityString(
                R.plurals.cleaner_group_count,groups,number(groups),fileCount(rows.size())):fileCount(rows.size());
        selectedFiles.removeAll(removed);
        // Its groups name the removed copies. The rest is remembered, so listing it again is quick.
        ready.remove(Mode.DUPLICATES);
        for(Map.Entry<Mode,Result> item:ready.entrySet()){
            Result old=item.getValue();List<Row> kept=new ArrayList<>(old.rows.size());
            for(Row row:old.rows)if(!removed.contains(row.entry.path()))kept.add(row);
            if(kept.size()!=old.rows.size())item.setValue(new Result(kept,old.duplicateGroups,old.visited,old.skipped,old.limited,old.indexed));
        }
        if(selectedFiles.isEmpty()&&duplicateReview.selectedCount()==0)onlySelected=false;
        countTypes();rebuildDisplay();
        live.removed(removed,next);
    }

    private boolean closeLive(){if(!live.isOpen())return false;live.hide();return true;}
    private void restoreKept(List<Row> before,java.util.Set<String> requested,java.util.Set<String> removed){
        if(removed.containsAll(requested))return;
        if(mode==Mode.DUPLICATES){startScan();return;}
        ready.clear();
        List<Row> left=new ArrayList<>(before.size());
        for(Row row:before)if(!removed.contains(row.entry.path()))left.add(row);
        rows=left;countTypes();rebuildDisplay();updateChoices();
    }

    private List<Row> shownRows(){
        List<Row> order=new ArrayList<>(display.size());
        for(Object item:display){
            if(item instanceof Row)order.add((Row)item);
            else if(item instanceof GridRow)order.addAll(((GridRow)item).rows);
        }
        return order;
    }
    private Row rowOf(FileEntry entry){for(Row row:rows)if(row.entry==entry)return row;return null;}

    /** Shows a file in place; anything that cannot be read here opens its details instead. */
    private void look(Row row){
        if(closed||scanning)return;
        if(canPreview(row)){
            hideResultKeyboard();live.show(row.entry);adapter.notifyDataSetChanged();
            // The preview takes room from the list; the file it shows stays in sight below it.
            files.post(()->{
                if(closed||live.current()!=row.entry)return;
                for(int i=0;i<display.size();i++)if(holds(display.get(i),row.entry)){
                    if(i<=files.getFirstVisiblePosition()||i>=files.getLastVisiblePosition())files.setSelectionFromTop(i,dp(48));
                    break;
                }
            });
        }
        else review(row);
    }

    private void showSmartSelect(){
        if(closed||scanning||deleting||secondary!=null||rows.isEmpty())return;
        if(duplicateReview.active()){
            java.util.Set<String> shown=new java.util.HashSet<>();
            for(Row row:rows)if(matchesResult(row.entry))shown.add(row.entry.path());
            SmartSelect.Copies plan=keep->SmartSelect.copies(duplicateReview,keep,shown);
            offer(plan.plan(SmartSelect.BEST),plan,0);
            return;
        }
        List<Row> safe=new ArrayList<>();int left=0;
        for(Row row:rows)if(row.review==null&&matchesResult(row.entry)&&canRemove(row)){
            if(CleanerRemoval.sensitive(mode,row.entry))left++;else safe.add(row);
        }
        int leftOut=left,ticket=revision;
        selectExtras.setEnabled(false);
        worker.execute(()->{
            List<SmartSelect.Reason> found=SmartSelect.files(activity,mode,safe);
            ui.post(()->{
                if(closed)return;
                selectExtras.setEnabled(!deleting);
                if(revision==ticket&&secondary==null)offer(found,null,leftOut);
            });
        });
    }

    private void offer(List<SmartSelect.Reason> found,SmartSelect.Copies copies,int leftOut){
        if(found.isEmpty()){setStatus(activity.getString(R.string.cleaner_smart_none));TouchFeedback.play(files,TouchFeedback.Cue.CANCEL);return;}
        AppSheet choices=SmartSelect.show(activity,found,copies,leftOut,
                copies==null?FileClipboard.MAX_ITEMS:DuplicateCleanupPreflight.MAX_PAIRS,(paths,keep)->{
            secondary=null;
            if(copies==null){selectedFiles.clear();selectedFiles.addAll(paths);}
            else duplicateReview.keepFirst(keep,member->paths.contains(member.entry.path()));
            duplicateChoicesChanged();setStatus("");
            TouchFeedback.play(files,TouchFeedback.Cue.READY);
        });
        secondary=choices;choices.setOnDismissListener(ignored->{if(secondary==choices)secondary=null;});
        choices.show();
    }

    private void chooseScanType(){
        if(scanning||deleting||savedBusy||closed||secondary!=null)return;
        AppSheet types=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_scan_type_2));
        secondary=types;types.setOnDismissListener(ignored->{if(secondary==types)secondary=null;});
        addMode(types,Mode.TEMP_CACHE);
        addMode(types,Mode.THUMBNAILS);
        addMode(types,Mode.DUPLICATES);
        for(Mode option:new Mode[]{Mode.LARGE,Mode.DOWNLOADS,Mode.SCREENSHOTS,Mode.SOCIAL,Mode.BACKUPS,Mode.ARCHIVES,Mode.CUSTOM})
            addMode(types,option);
        section(types,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_cache));
        optionCard(types,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_anything_thumbnail_cache),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_clear_previews_anything_can_rebuild_your_files_stay),
                R.drawable.ic_cleaner,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();reviewCache();});
        optionCard(types,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_android_storage_settings),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_manage_other_apps_cache_through_android_don_t),
                R.drawable.ic_options,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();openStorageSettings();});
        optionCard(types,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_popular_app_cleanup_guide),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_storage_controls_for_social_messaging_streaming_and_cloud),
                R.drawable.ic_photo,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();socialGuide();});
        types.show();
    }

    private void socialGuide(){
        if(closed||secondary!=null)return;
        AppSheet guide=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_popular_app_cleanup));
        secondary=guide;guide.setOnDismissListener(ignored->{if(secondary==guide)secondary=null;});
        guide.content.addView(guide.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_app_media_can_include_chat_attachments_drafts_and),14,guide.theme.ink));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_whats_app),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_settings_storage_and_data_manage_storage_review_by));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_telegram),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_settings_data_and_storage_storage_usage_clear_telegram));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_snapchat),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_settings_app_privacy_my_privacy_data_manage_my));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_tik_tok),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_keep_drafts_out_of_cleanup_drafts_can_disappear));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_facebook),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_android_app_settings_storage_clear_cache_this_is),"com.facebook.katana");
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_messenger),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_use_android_s_clear_cache_avoid_deleting_chats),"com.facebook.orca");
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_instagram),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_use_android_s_clear_cache_keep_post_and),"com.instagram.android");
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_signal),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_profile_data_and_storage_manage_storage_review_storage));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_discord),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_use_android_s_clear_cache_if_available_don),"com.discord");
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_you_tube),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_you_downloads_video_menu_delete_from_downloads_this),"com.google.android.youtube");
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_spotify),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_settings_and_privacy_data_saving_and_offline_storage));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_netflix),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_downloads_select_a_download_delete_download_this_removes));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_google_photos),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_profile_free_up_space_on_this_device_removes));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_google_drive),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_in_drive_review_offline_after_changes_finish_syncing));
        guideEntry(guide,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_chrome),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_more_delete_browsing_data_more_options_select_cached));
        guide.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),true,false,null);
        guide.show();
    }

    private void guideEntry(AppSheet guide,String title,String instructions){
        guideEntry(guide,title,instructions,null);
    }

    private void guideEntry(AppSheet guide,String title,String instructions,String packageName){
        section(guide,title);
        TextView body=guide.text(instructions,13,guide.theme.ink);
        body.setPaddingRelative(dp(4),0,dp(4),dp(5));
        guide.content.addView(body);
        if(packageName!=null){
            boolean installed;
            try{activity.getPackageManager().getApplicationInfo(packageName,0);installed=true;}
            catch(android.content.pm.PackageManager.NameNotFoundException|SecurityException hidden){installed=false;}
            if(installed){
                Button settings=button(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_open_app_settings, title),R.drawable.ic_options,()->{
                    try{activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package",packageName,null)));}
                    catch(ActivityNotFoundException|SecurityException unavailable){
                        body.setText(activity.getString(R.string.release_cleaner_open_settings_failed,instructions,title));
                    }
                });
                guide.content.addView(settings,new LinearLayout.LayoutParams(-1,dp(48)));
            }
        }
    }

    private void openStorageSettings(){
        try{activity.startActivity(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS));}
        catch(ActivityNotFoundException|SecurityException unavailable){
            setStatus(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_open_settings_storage_to_manage_cache));
        }
    }

    private void section(AppSheet owner,String title){
        TextView heading=owner.text(title,12,owner.theme.muted);
        heading.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        if(android.os.Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
        heading.setPaddingRelative(dp(4),dp(10),dp(4),dp(4));
        owner.content.addView(heading,new LinearLayout.LayoutParams(-1,-2));
    }

    private void addMode(AppSheet types,Mode option){
        optionCard(types,activity.getString(option.label),activity.getString(option.hint),option.icon,option==mode,()->{
            if(secondary!=types)return;
            secondary=null;types.dismiss();select(option);
        });
    }

    private void optionCard(AppSheet owner,String title,String note,int icon,boolean current,Runnable action){
        LinearLayout card=new LinearLayout(activity);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPaddingRelative(dp(10),dp(8),dp(10),dp(8));
        card.setMinimumHeight(dp(64));
        card.setSelected(current);
        card.setFocusable(true);
        card.setContentDescription(activity.getString(current?R.string.cleaner_card_current:R.string.cleaner_card,title,note));
        android.graphics.drawable.GradientDrawable fill=AppSheet.shape(
                current?owner.theme.selected:owner.theme.surface,dp(14));
        fill.setStroke(dp(1),current?owner.theme.selectionLine():owner.theme.line);
        card.setBackground(new RippleDrawable(ColorStateList.valueOf(owner.theme.line),fill,null));
        ImageView mark=new ImageView(activity);
        mark.setImageResource(icon);
        mark.setImageTintList(ColorStateList.valueOf(owner.theme.accent));
        mark.setPadding(dp(9),dp(9),dp(9),dp(9));
        mark.setBackground(AppSheet.shape(owner.theme.selected,dp(11)));
        card.addView(mark,new LinearLayout.LayoutParams(dp(40),dp(40)));
        LinearLayout labels=new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPaddingRelative(dp(10),0,0,0);
        TextView name=owner.text(title,14,owner.theme.ink);
        name.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        labels.addView(name);
        TextView hint=owner.text(note,12,owner.theme.muted);
        hint.setPadding(0,dp(2),0,0);
        labels.addView(hint);
        card.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        card.setOnClickListener(v->action.run());
        LinearLayout.LayoutParams placement=new LinearLayout.LayoutParams(-1,-2);
        placement.bottomMargin=dp(5);
        owner.content.addView(card,placement);
    }

    private void chooseScope() {
        if(scanning||deleting||savedBusy||closed||picker!=null||roots.isEmpty())return;
        String start=scope==null?roots.keySet().iterator().next():scope;
        picker=new FolderPathDialog(activity,index,activity.getString(R.string.folder_scope_title),start,CleanerSheet::normalize,
                this::choose,()->picker=null,roots,path->allowedScope(roots.keySet(),path),
                false,true,false).withIndexedSizes();
        picker.show();
    }

    private void choose(String value) {
        String normalized=normalize(value);
        if(!allowedScope(roots.keySet(),normalized)||closed||scanning)return;
        if(!normalized.equals(scope)){
            scope=normalized;
            excluded=Collections.emptyList();
            invalidate(readyMessage());
        }
        updateChoices();
    }

    private void select(Mode next) {
        if(scanning||next==null||next==mode)return;
        mode=next;
        resultSort=next==Mode.LARGE?SORT_LARGEST:SORT_SCAN_ORDER;
        invalidate(readyMessage());
        updateChoices();
    }

    private void chooseFilters() {
        if(scanning||deleting||savedBusy||closed||secondary!=null)return;
        AppSheet filters=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_cleaner_filters));
        secondary=filters;filters.setOnDismissListener(ignored->{if(secondary==filters)secondary=null;});
        Spinner ages=choice(filters,activity.getString(R.string.cleaner_minimum_age),new String[]{activity.getString(R.string.cleaner_any_age),activity.getString(R.string.cleaner_7_days),activity.getString(R.string.cleaner_30_days),activity.getString(R.string.cleaner_90_days),activity.getString(R.string.cleaner_1_year)},age);
        Spinner sizes=choice(filters,activity.getString(R.string.cleaner_minimum_size),new String[]{activity.getString(R.string.cleaner_any_size),activity.getString(R.string.cleaner_1_mib),activity.getString(R.string.cleaner_10_mib),activity.getString(R.string.cleaner_100_mib),activity.getString(R.string.cleaner_1_gib)},size);
        EditText ext=field(filters,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_file_extensions),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_e_g_jpg_png_pdf),extensions,400,false);
        EditText excludedPaths=field(filters,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_exclude_folders),CleanerSheet.this.activity.getString(R.string.cleaner_sheet_one_absolute_folder_path_per_line),
                android.text.TextUtils.join("\n",excluded),4096,true);
        excludedPaths.setEnabled(!roots.isEmpty());
        Button apply=filters.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_apply_filters),true,false,null);
        apply.setOnClickListener(view->{
            String types=ext.getText().toString().trim();
            if(!validExtensions(types)){ext.setError(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_enter_extensions_separated_by_commas_or_semicolons));return;}
            List<String> blocked=new ArrayList<>();
            for(String line:excludedPaths.getText().toString().split("[\r\n]")){
                if(line.trim().isEmpty())continue;
                String value=normalize(line.trim());
                if(!allowedScope(roots.keySet(),value)||roots.containsKey(value)
                        ||scope!=null&&(!isInside(value,scope)||scope.equals(value))){
                    excludedPaths.setError(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_exclude_a_folder_inside_the_current_scan_scope));return;
                }
                if(!blocked.contains(value)){
                    if(blocked.size()==24){excludedPaths.setError(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_use_up_to_24_excluded_folders));return;}
                    blocked.add(value);
                }
            }
            age=ages.getSelectedItemPosition();size=sizes.getSelectedItemPosition();extensions=types;excluded=blocked;
            filters.dismiss();invalidate(readyMessage());
            updateChoices();
        });
        if(scope!=null)filters.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_use_all_storage),false,false,()->{
            scope=null;excluded=Collections.emptyList();invalidate(readyMessage());updateChoices();filters.dismiss();
        });
        filters.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_cancel),false,false,null);
        filters.show();
    }

    private void startScan(){startScan(null);}
    private void startScan(CleanerReviewState saved){startScan(saved,false);}
    private void startScan(CleanerReviewState saved,boolean forceDirect) {
        if(scanning||deleting||closed||scanner==null||roots.isEmpty()||scope!=null&&!allowedScope(roots.keySet(),scope))return;
        if(mode==Mode.CUSTOM&&extensions.isEmpty()){setStatus(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_add_file_extensions_in_filters));chooseFilters();return;}
        leaveOverview();
        final int ticket=++revision;
        final Request request=new Request(scope,mode,AGES[age],SIZES[size],extensions,excluded,roots.keySet(),forceDirect);
        scanning=true;
        invalidate("Scanning…");
        updateChoices();
        AtomicLong lastNotice=new AtomicLong();
        task=worker.submit(()->{
            try {
                Result result=scanner.scan(request,()->closed||revision!=ticket||Thread.currentThread().isInterrupted(),
                        (phase,count)->{
                    long now=SystemClock.elapsedRealtime(), previous=lastNotice.get();
                    if(now-previous<220||!lastNotice.compareAndSet(previous,now))return;
                    ui.post(()->{if(!closed&&scanning&&revision==ticket)setStatus(
                            count>0?activity.getResources().getQuantityString(R.plurals.cleaner_checked,
                                    (int)Math.min(Integer.MAX_VALUE,count),scanText(phase),number(count)):scanText(phase));});
                });
                Map<String,CleanerReviewState.Mark> marks=saved==null?Collections.emptyMap()
                        :validatedSavedMarks(request,result,saved,()->closed||revision!=ticket);
                ui.post(()->finish(ticket,result,saved,marks));
            }catch(Exception|OutOfMemoryError failure){
                ui.post(()->{if(!closed&&scanning&&revision==ticket){
                    scanning=false;task=null;
                    setStatus(withDeletionReceipt(scope==null?activity.getString(R.string.cleaner_can_t_read_storage_check_file_access_or_choose)
                            :activity.getString(R.string.cleaner_can_t_read_this_folder_check_file_access_or)));
                    updateChoices();
                }});
            }
        });
    }

    /** The folder as people know it, without the path of the storage it is on. */
    private String placeOf(String folder){
        for(Map.Entry<String,String> root:roots.entrySet()){
            if(!isInside(folder,root.getKey()))continue;
            String inside=folder.substring(root.getKey().length());
            while(inside.startsWith("/"))inside=inside.substring(1);
            inside=inside.replace("/"," / ");
            if(inside.isEmpty())return root.getValue();
            return roots.size()>1?root.getValue()+" / "+inside:inside;
        }
        return folder;
    }

    /** What the current list holds, shown under its name. */
    private String caption="";
    private CharSequence listTitle(){
        String name=activity.getString(mode.label);
        if(!hasResults||scanning||caption.isEmpty())return name;
        android.text.SpannableString both=new android.text.SpannableString(name+"\n"+caption);
        both.setSpan(new android.text.style.RelativeSizeSpan(.86f),name.length()+1,both.length(),0);
        both.setSpan(new android.text.style.ForegroundColorSpan(sheet.theme.muted),name.length()+1,both.length(),0);
        return both;
    }

    private void finish(int ticket,Result result,CleanerReviewState saved,Map<String,CleanerReviewState.Mark> marks) {
        if(closed||!scanning||revision!=ticket)return;
        scanning=false;task=null;hasResults=true;hasIndexedResults=result.indexed;
        rows=result.rows;
        duplicateReview.replace(result.duplicateGroups);
        if(saved!=null)applySavedReview(saved,marks);
        updateResultSearch();
        countTypes();rebuildDisplay();
        if(!rows.isEmpty())files.setSelection(0);
        String summary;
        boolean partial=result.skipped>0||result.limited;
        if(mode==Mode.TEMP_CACHE){
            long bytes=0;int count=0;
            for(Row row:rows)if(row.suggestedReview){bytes=DuplicateReview.add(bytes,row.entry.size);count++;}
            summary=count==0?activity.getString(result.visited==0?R.string.cleaner_no_readable_items
                    :partial?R.string.cleaner_partial_no_likely_junk:R.string.cleaner_no_likely_junk)
                    :fileCount(count)+" · "+estimate(bytes);
        }else if(mode==Mode.DUPLICATES){
            final int groups=duplicateReview.groupCount();
            summary=rows.isEmpty()?activity.getString(partial?R.string.cleaner_partial_no_duplicates
                    :R.string.cleaner_complete_no_duplicates):groups==0?fileCount(rows.size())
                    :activity.getResources().getQuantityString(R.plurals.cleaner_group_count,groups,number(groups),fileCount(rows.size()));
        }else{
            summary=rows.isEmpty()?activity.getString(partial?R.string.cleaner_partial_no_matches
                    :R.string.cleaner_complete_no_matches):fileCount(rows.size());
        }
        if(mode==Mode.TEMP_CACHE&&rows.isEmpty())showReviewAlternatives(result);
        if(result.skipped>0)summary=activity.getResources().getQuantityString(R.plurals.cleaner_skipped,(int)Math.min(Integer.MAX_VALUE,result.skipped),summary,number(result.skipped));
        if(result.limited)summary=activity.getString(R.string.cleaner_early_stop,summary);
        int wanted=0;
        if(saved!=null){
            for(CleanerReviewState.Mark mark:saved.marks)if(mark.selected)wanted++;
            int restored=mode==Mode.DUPLICATES?duplicateReview.selectedCount():selectedFiles.size();
            if(wanted!=restored)summary=activity.getResources().getQuantityString(R.plurals.cleaner_changed_choice,wanted-restored,summary,number(wanted-restored));
        }
        caption=summary;
        setStatus(withDeletionReceipt(""));
        updateChoices();
    }

    private void showReviewAlternatives(Result result){
        reviewAlternatives.removeAllViews();
        if(result!=null){
            TextView heading=sheet.text(activity.getString(R.string.cleaner_review_other_files),13,sheet.theme.muted);
            heading.setPaddingRelative(dp(6),dp(6),dp(6),dp(2));
            reviewAlternatives.addView(heading,new LinearLayout.LayoutParams(-1,-2));
        }
        List<Button> actions=new ArrayList<>();
        if(scanner!=null&&!roots.isEmpty()){
            actions.add(reviewAlternative(Mode.DUPLICATES,0));
            actions.add(reviewAlternative(Mode.LARGE,result==null?0:result.largeHints));
            actions.add(reviewAlternative(Mode.DOWNLOADS,result==null?0:result.downloadHints));
            actions.add(reviewAlternative(Mode.SCREENSHOTS,result==null?0:result.screenshotHints));
        }
        actions.add(button(activity.getString(R.string.cleaner_android_storage),R.drawable.ic_options,
                this::openStorageSettings));
        android.content.res.Configuration config=activity.getResources().getConfiguration();
        boolean single=config.screenWidthDp<310||config.fontScale>=1.55f;
        int columns=single?1:2;
        boolean rtl=reviewAlternatives.getLayoutDirection()==View.LAYOUT_DIRECTION_RTL;
        for(int start=0;start<actions.size();start+=columns){
            int count=Math.min(columns,actions.size()-start);
            LinearLayout line=new LinearLayout(activity);
            line.setBaselineAligned(false);
            for(int col=0;col<count;col++){
                Button action=actions.get(start+col);
                action.setMaxLines(2);
                action.setPaddingRelative(dp(7),dp(3),dp(5),dp(3));
                action.setEnabled(!savedBusy);
                if(single)GroupedSurface.bind(action,sheet.theme,GroupedSurface.position(start,actions.size()),false);
                else GroupedSurface.actionCell(action,sheet.theme,col,count,rtl);
                LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(0,-2,1);
                if(col!=0)size.setMarginStart(dp(2));
                line.addView(action,size);
            }
            LinearLayout.LayoutParams size=new LinearLayout.LayoutParams(-1,-2);
            size.bottomMargin=dp(2);
            reviewAlternatives.addView(line,size);
        }
        reviewAlternatives.setVisibility(View.VISIBLE);
    }

    private Button reviewAlternative(Mode next,int possible){
        String label=possible==0?activity.getString(next.label):activity.getString(R.string.cleaner_review_hint,activity.getString(next.label),number(possible));
        return button(label,next.icon,()->{select(next);startScan();});
    }

    private void toggleSelectedOnly(){
        onlySelected=!onlySelected;rebuildDisplay();updateDuplicateChoices();files.setSelection(0);
    }

    private static final class GridRow {
        final List<Row> rows;
        GridRow(List<Row> rows){this.rows=rows;}
    }

    static boolean stackLargeResultCaption(int widthDp,float fontScale){
        return widthDp<360||fontScale>=1.35f;
    }

    private int selectedResultSort(){
        return resultSort==SORT_SCAN_ORDER&&mode==Mode.LARGE?SORT_LARGEST:resultSort;
    }

    private java.util.Comparator<Row> resultOrder(){
        java.util.Comparator<Row> order;
        switch(selectedResultSort()){
            case 1:order=java.util.Comparator.comparing(row->row.entry.name,String.CASE_INSENSITIVE_ORDER);break;
            case SORT_LARGEST:order=java.util.Comparator.comparingLong((Row row)->row.entry.size).reversed();break;
            case 3:order=java.util.Comparator.comparingLong(row->row.entry.size);break;
            case 4:order=java.util.Comparator.comparingLong((Row row)->row.entry.modified).reversed();break;
            case 5:order=java.util.Comparator.comparingLong(row->row.entry.modified);break;
            case 6:order=java.util.Comparator.comparing(row->row.entry.parent,String.CASE_INSENSITIVE_ORDER);break;
            default:return null;
        }
        return order.thenComparing((a,b)->a.entry.comparePath(b.entry));
    }

    /** Space per kind of file. For copies only what could go counts, not the one that stays. */
    private void countTypes(){
        types.clear();
        for(Row row:rows)if((mode!=Mode.TEMP_CACHE||row.suggestedReview)&&(row.review==null||row.review.keeper()!=row.member))types.add(row.entry);
        if(!types.has(typeFilter))typeFilter=FileTypeTabs.ALL;
        types.show(typeFilter);
    }

    private void rebuildDisplay(){
        List<Object> grouped=new ArrayList<>();
        List<Row> ordinary=new ArrayList<>();
        Map<DuplicateReview.Group,List<Row>> duplicates=new LinkedHashMap<>();
        for(Row row:rows){
            if(mode==Mode.TEMP_CACHE&&!row.suggestedReview||!matchesResult(row.entry)||onlySelected&&!isMarked(row))continue;
            if(row.review==null)ordinary.add(row);
            else duplicates.computeIfAbsent(row.review,ignored->new ArrayList<>()).add(row);
        }
        java.util.Comparator<Row> order=resultOrder();
        if(order!=null)ordinary.sort(order);
        appendRows(grouped,ordinary);
        List<Map.Entry<DuplicateReview.Group,List<Row>>> sections=new ArrayList<>(duplicates.entrySet());
        if(order!=null){
            for(Map.Entry<DuplicateReview.Group,List<Row>> section:sections)section.getValue().sort(
                    java.util.Comparator.comparing((Row row)->row.member!=section.getKey().keeper()).thenComparing(order));
            sections.sort((a,b)->order.compare(a.getValue().get(0),b.getValue().get(0)));
        }
        for(Map.Entry<DuplicateReview.Group,List<Row>> section:sections){
            grouped.add(section.getKey());
            appendRows(grouped,section.getValue());
        }
        display=grouped;
        adapter.notifyDataSetChanged();
    }

    private void appendRows(List<Object> target,List<Row> items){
        if(resultView!=2){target.addAll(items);return;}
        for(int i=0;i<items.size();i+=columns)target.add(new GridRow(items.subList(i,Math.min(items.size(),i+columns))));
    }
    private static boolean holds(Object item,FileEntry entry){
        if(item instanceof Row)return ((Row)item).entry==entry;
        if(item instanceof GridRow)for(Row row:((GridRow)item).rows)if(row.entry==entry)return true;
        return false;
    }
    private FileTypeTabs types(){return types;}
    private EdgeFastScroll.List files(){return files;}

    /** Steps from small to large: compact list, list, then four, three and two pictures across. */
    private int zoom(){return resultView==1?0:resultView==0?1:6-columns;}
    private void zoomTo(int step,FileEntry anchor){
        if(step<0||step>4||step==zoom()||display.isEmpty())return;
        int top=0;
        if(anchor==null)for(int i=files.getFirstVisiblePosition();i<display.size()&&anchor==null;i++){
            Object item=display.get(i);
            anchor=item instanceof Row?((Row)item).entry:item instanceof GridRow?((GridRow)item).rows.get(0).entry:null;
        }
        for(int i=0;i<files.getChildCount();i++){
            int position=files.getFirstVisiblePosition()+i;
            if(anchor!=null&&position<display.size()&&holds(display.get(position),anchor))top=files.getChildAt(i).getTop();
        }
        boolean larger=step>zoom();
        resultView=step==0?1:step==1?0:2;
        if(step>1)columns=6-step;
        activity.getSharedPreferences("ui",0).edit().putInt(VIEW_PREFERENCE,step).apply();
        rebuildDisplay();
        for(int i=0;i<display.size();i++)if(anchor!=null&&holds(display.get(i),anchor)){files.setSelectionFromTop(i,Math.max(0,top));break;}
        updateViewToggle();
        TouchFeedback.play(files,TouchFeedback.Cue.TAP);
        files.animate().cancel();
        files.setScaleX(larger?.94f:1.05f);files.setScaleY(larger?.94f:1.05f);files.setAlpha(.5f);
        files.animate().scaleX(1).scaleY(1).alpha(1).setDuration(160).start();
    }
    private void updateViewToggle(){
        boolean grid=resultView==2;
        viewToggle.setImageResource(grid?R.drawable.ic_list:R.drawable.ic_storage_drawer_grid);
        String label=activity.getString(grid?R.string.cleaner_view_list:R.string.cleaner_view_grid);
        viewToggle.setContentDescription(label);viewToggle.setTooltipText(label);
    }
    private static final String VIEW_PREFERENCE="cleanerView";

    private android.view.ScaleGestureDetector pinch;
    private float pinched=1;
    private FileEntry pinchedOn;
    /** Two fingers belong to the zoom from the moment the second one lands. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private void enablePinch(){
        pinch=new android.view.ScaleGestureDetector(activity,new android.view.ScaleGestureDetector.SimpleOnScaleGestureListener(){
            @Override public boolean onScaleBegin(android.view.ScaleGestureDetector detector){
                pinched=1;
                int position=files.pointToPosition((int)detector.getFocusX(),(int)detector.getFocusY());
                Object item=position<0||position>=display.size()?null:display.get(position);
                pinchedOn=item instanceof Row?((Row)item).entry:item instanceof GridRow?((GridRow)item).rows.get(0).entry:null;
                return true;
            }
            @Override public boolean onScale(android.view.ScaleGestureDetector detector){
                pinched*=detector.getScaleFactor();
                if(pinched>1.25f){pinched=1;zoomTo(zoom()+1,pinchedOn);}
                else if(pinched<.8f){pinched=1;zoomTo(zoom()-1,pinchedOn);}
                return true;
            }
        });
        pinch.setQuickScaleEnabled(false);
        files.pinch=pinch;
    }

    private boolean matchesResult(FileEntry entry){
        if(typeFilter!=FileTypeTabs.ALL&&FileTypes.category(entry)!=typeFilter)return false;
        if(resultQuery.isEmpty())return true;
        return entry.name.toLowerCase(java.util.Locale.ROOT).contains(resultQuery)
                ||entry.parent.toLowerCase(java.util.Locale.ROOT).contains(resultQuery);
    }

    private void toggleResultSearch(){
        if(resultSearchExpanded){closeResultSearch();return;}
        if(scanning||deleting||rows.isEmpty())return;
        resultSearchExpanded=true;
        updateResultSearch();
        resultSearch.requestFocus();
        resultSearch.post(()->{
            if(!resultSearchExpanded||closed)return;
            android.view.inputmethod.InputMethodManager keyboard=
                    activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(keyboard!=null)keyboard.showSoftInput(resultSearch,android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void closeResultSearch(){
        hideResultKeyboard();
        resultSearchExpanded=false;
        resultSearch.clearFocus();
        resultSearch.setText("");
        ui.removeCallbacks(resultFilter);
        applyResultFilter();
    }

    private void hideResultKeyboard(){
        android.view.inputmethod.InputMethodManager keyboard=
                activity.getSystemService(android.view.inputmethod.InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(resultSearch.getWindowToken(),0);
    }

    private void updateResultSearch(){
        boolean available=!rows.isEmpty()&&!scanning;
        String name=activity.getString(resultSearchExpanded?R.string.cleaner_close_search:R.string.cleaner_search_results);
        resultSearchToggle.setContentDescription(name);
        resultSearchToggle.setTooltipText(name);
        resultSearchToggle.setImageResource(resultSearchExpanded?R.drawable.ic_close:R.drawable.ic_search);
        resultSearchToggle.setVisibility(available?View.VISIBLE:View.GONE);
        resultSearchToggle.setEnabled(!deleting);
        boolean expanded=available&&resultSearchExpanded;
        resultSearch.setVisibility(expanded?View.VISIBLE:View.GONE);
        resultControls.setVisibility(expanded?View.VISIBLE:View.GONE);
    }

    private void applyResultFilter(){
        resultQuery=resultSearch.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
        rebuildDisplay();updateDuplicateChoices();files.setSelection(0);
    }

    private void cancelScan(String message) {
        revision++;scanning=false;
        if(task!=null){task.cancel(true);task=null;}
        worker.purge();
        invalidate(withDeletionReceipt(message));updateChoices();
    }

    private String withDeletionReceipt(String next){
        if(deletionReceipt.isEmpty())return next;
        String result=next.isEmpty()?deletionReceipt:deletionReceipt+" "+next;
        deletionReceipt="";
        return result;
    }

    private void invalidate(String message) {
        rows=Collections.emptyList();display=Collections.emptyList();
        if(reviewAlternatives!=null){
            reviewAlternatives.removeAllViews();reviewAlternatives.setVisibility(View.GONE);
        }
        selectedFiles.clear();deletionEligibility.clear();hasResults=false;hasIndexedResults=false;
        onlySelected=false;resultQuery="";
        if(resultSearch!=null){
            if(resultSearchExpanded)hideResultKeyboard();
            resultSearchExpanded=false;
            resultSearch.setText("");resultSearch.clearFocus();
            ui.removeCallbacks(resultFilter);
            updateResultSearch();
        }
        typeFilter=FileTypeTabs.ALL;types.clear();types.show(typeFilter);
        duplicateReview.replace(Collections.emptyList());adapter.notifyDataSetChanged();setStatus(message);
    }

    private void updateChoices() {
        pick.setEnabled(!scanning&&!deleting&&!savedBusy&&!roots.isEmpty());
        scanType.setText(listTitle());scanType.setSelected(true);
        android.graphics.drawable.Drawable glyph=activity.getDrawable(mode.icon);
        if(glyph!=null){glyph=glyph.mutate();glyph.setTint(sheet.theme.accent);glyph.setBounds(0,0,dp(17),dp(17));
            scanType.setCompoundDrawablesRelative(glyph,null,null,null);}
        scanType.setContentDescription(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_scan_type, activity.getString(mode.label)));scanType.setEnabled(!scanning&&!deleting&&!savedBusy);
        scopeLabel.setText(scope!=null?scope:TextUtils.join(", ",roots.values()));
        scopeLabel.setVisibility(scope!=null||roots.size()>1?View.VISIBLE:View.GONE);
        scopeLabel.setTooltipText(scopeLabel.getText());
        pick.setTooltipText(scope!=null?scope:roots.isEmpty()?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_choose_storage_or_folder):
                TextUtils.join(", ",roots.values()));
        updateDuplicateChoices();
        configure.setEnabled(!scanning&&!deleting&&!savedBusy);
        reviewOptions.setVisibility(hasResults||hasSavedReview?View.VISIBLE:View.GONE);
        reviewOptions.setEnabled(!scanning&&!savedBusy&&!deleting);
        int count=(age>0?1:0)+(size>0?1:0)+(extensions.isEmpty()?0:1)+excluded.size();
        String filterLabel=count==0?activity.getString(R.string.cleaner_filter_options):
                activity.getResources().getQuantityString(R.plurals.cleaner_active_filters,count,number(count));
        configure.setContentDescription(filterLabel);configure.setTooltipText(filterLabel);
        configure.setActivated(count>0);
        spinner.setVisibility(scanning?View.VISIBLE:View.GONE);
        if(overviewing)sheet.actions.setVisibility(View.GONE);
    }

    private void updatePrimaryAction(int selected){
        boolean hasSelection=selected>0,listed=hasResults&&!scanning&&!rows.isEmpty();
        run.setText(scanning?activity.getString(R.string.cleaner_sheet_cancel_scan):hasIndexedResults?activity.getString(R.string.cleaner_refresh)
                :activity.getString(scope==null?R.string.cleaner_sheet_scan_storage:R.string.cleaner_sheet_scan_folder));
        run.setTooltipText(activity.getString(scanning?R.string.cleaner_sheet_stop_scanning:R.string.cleaner_sheet_find_files_without_changing_them));
        sheet.actions.setVisibility(listed?View.GONE:View.VISIBLE);
        run.setEnabled(!deleting&&!savedBusy&&(scanning||!roots.isEmpty()&&scanner!=null));
        foot.setVisibility(listed&&!overviewing?View.VISIBLE:View.GONE);
        for(View view:new View[]{clearExtras,shownSelection,removeSelected,selectionStatus})view.setVisibility(hasSelection?View.VISIBLE:View.GONE);
        clearExtras.setEnabled(!deleting);selectExtras.setEnabled(!deleting);
        shownSelection.setActivated(onlySelected);
        shownSelection.setImageTintList(ColorStateList.valueOf(onlySelected?sheet.theme.accent:sheet.theme.glyphInk()));
        String shown=activity.getString(onlySelected?R.string.cleaner_sheet_show_all_matches:R.string.cleaner_sheet_show_selected);
        shownSelection.setContentDescription(shown);shownSelection.setTooltipText(shown);
        removeSelected.setText(activity.getString(R.string.cleaner_delete_selected,number(selected)));
        removeSelected.setEnabled(!deleting&&hasSelection
                &&selected<=(mode==Mode.DUPLICATES?DuplicateCleanupPreflight.MAX_PAIRS:FileClipboard.MAX_ITEMS));
    }

    private String readyMessage(){
        if(roots.isEmpty())return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_no_storage_access_check_android_file_permissions);
        return scanner==null?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_scanning_isn_t_available_in_this_build):"";
    }

    private void setStatus(String message){
        status.setText(message);
        status.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
    }

    private String fileCount(int count){return activity.getResources().getQuantityString(R.plurals.cleaner_file_count,count,number(count));}

    private void reviewCache(){
        if(closed||scanning||secondary!=null)return;
        AppSheet confirm=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_safe_cleanup));
        secondary=confirm;
        confirm.setOnDismissListener(ignored->{if(secondary==confirm)secondary=null;});
        confirm.content.addView(confirm.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_only_thumbnail_copies_created_by_anything_can_be),14,confirm.theme.ink));
        TextView result=confirm.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_measuring_thumbnail_cache),13,confirm.theme.muted);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        confirm.content.addView(result);
        confirm.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_close),false,false,null);
        Button clear=confirm.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_clear_thumbnail_cache),true,false,null);
        clear.setEnabled(false);
        worker.submit(()->{
            ThumbnailStore.CacheReview review=ThumbnailStore.reviewCache(activity);
            ui.post(()->{
                if(closed||secondary!=confirm)return;
                result.setText(review.entries.isEmpty()?(review.skipped==0?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_no_generated_thumbnails_to_clear):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_thumbnail_cache_could_not_be_fully_inspected)):
                        CleanerSheet.this.activity.getString(R.string.cleaner_sheet_generated_thumbnails, number(review.entries.size()), MainActivity.size(review.bytes)));
                clear.setEnabled(!review.entries.isEmpty());
                clear.setOnClickListener(v->{
                    clear.setEnabled(false);
                    result.setText(R.string.ui_clearing_reviewed_thumbnails);
                    worker.submit(()->{
                        ThumbnailStore.CacheReceipt receipt=ThumbnailStore.clearReviewedCache(activity,review);
                        ui.post(()->{
                            if(closed||secondary!=confirm)return;
                            String cleared=activity.getResources().getQuantityString(R.plurals.release_thumbnails_cleared,
                                    receipt.removed,number(receipt.removed));
                            String summary=activity.getString(R.string.ui_pair_inline,cleared,
                                    activity.getString(R.string.release_cleaner_removed_size,
                                            MainActivity.size(receipt.bytes)));
                            result.setText(receipt.skipped==0?summary:activity.getString(R.string.ui_pair_inline,
                                    summary,activity.getString(R.string.release_cleaner_skipped,number(receipt.skipped))));
                        });
                    });
                });
            });
        });
        confirm.show();
    }

    private void duplicateChoicesChanged(){
        if(duplicateReview.selectedCount()==0&&selectedFiles.isEmpty())onlySelected=false;
        rebuildDisplay();
        updateDuplicateChoices();
    }

    private void updateDuplicateChoices(){
        boolean visible=mode==Mode.DUPLICATES&&!scanning&&duplicateReview.active();
        int selected=visible?duplicateReview.selectedCount():selectedFiles.size();
        live.refresh();
        updatePrimaryAction(selected);
        updateResultSearch();
        if(!visible){
            long bytes=0;int hidden=0;
            for(Row row:rows)if(isMarked(row)){
                bytes=DuplicateReview.add(bytes,row.entry.size);
                if(!matchesResult(row.entry))hidden++;
            }
            selectionStatus.setText(selected==0?"":CleanerSheet.this.activity.getString(R.string.cleaner_sheet_selected, number(selected), estimate(bytes), (hidden==0?"":activity.getResources().getQuantityString(R.plurals.cleaner_hidden_choice,hidden,number(hidden)))));
            return;
        }
        int hidden=0;
        for(Row row:rows)if(row.review!=null){
            boolean matches=matchesResult(row.entry);
            if(row.review.isSelected(row.member)&&!matches)hidden++;
        }
        if(selected==0){
            selectionStatus.setText("");
            return;
        }
        String summary=activity.getString(R.string.cleaner_sheet_selected,number(selected),estimate(duplicateReview.selectedBytes()),"");
        if(hidden>0)summary+=" "+activity.getString(R.string.cleaner_review_hidden,number(hidden));
        if(selected>DuplicateCleanupPreflight.MAX_PAIRS)
            summary+=" "+activity.getString(R.string.cleaner_review_limit,number(DuplicateCleanupPreflight.MAX_PAIRS));
        selectionStatus.setText(summary);
    }

    private void reviewDuplicateSelection(){
        if(closed||scanning||secondary!=null)return;
        List<DuplicateReview.Choice> selection=duplicateReview.snapshot();
        if(selection.isEmpty()||selection.size()>DuplicateCleanupPreflight.MAX_PAIRS)return;
        AppSheet review=new AppSheet(activity,activity.getString(R.string.cleaner_review_cleanup));
        review.allowWrappingTitle(R.string.cleaner_review_close);
        secondary=review;
        java.util.concurrent.atomic.AtomicBoolean canceled=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<Future<?>> verifying=new java.util.concurrent.atomic.AtomicReference<>();
        review.setOnDismissListener(ignored->{
            if(secondary==review)secondary=null;
            canceled.set(true);Future<?> task=verifying.getAndSet(null);if(task!=null)task.cancel(true);
        });
        TextView message=cleanerReviewText(review,activity.getString(R.string.cleaner_review_checking),false);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        Button close=DesignSystem.action(activity,review.theme,false);
        close.setText(R.string.cleaner_review_cancel);
        close.setOnClickListener(view->review.dismiss());
        review.actions.addView(close,new LinearLayout.LayoutParams(-1,-2));
        review.show();
        verifying.set(worker.submit(()->{
            try{
                BooleanSupplier cancel=()->closed||canceled.get()||Thread.currentThread().isInterrupted();
                DuplicateCleanupPreflight.Report report=CleanerDuplicates.preflight(selection,cancel);
                CleanerMediaTrash.Plan trash=CleanerMediaTrash.inspect(activity.getApplicationContext(),report,cancel);
                ui.post(()->{
                    if(closed||secondary!=review)return;
                    int skipped=0,listed=0;long bytes=0;
                    List<DuplicateReview.Choice> permanent=new ArrayList<>(),matched=new ArrayList<>();
                    for(DuplicateCleanupPreflight.Check check:report.checks){
                        if(check.status!=DuplicateCleanupPreflight.Status.MATCHED_AT_CHECK){skipped++;continue;}
                        matched.add(check.choice);
                        bytes=DuplicateReview.add(bytes,check.choice.target.entry.size);
                        if(!CleanerMediaTrash.available()||trash.eligiblePath(check.choice)==null)permanent.add(check.choice);
                    }
                    Runnable delete=()->{
                        review.dismiss();if(secondary==review)secondary=null;
                        List<FileEntry> targets=new ArrayList<>();List<DuplicateFinder.Member> keepers=new ArrayList<>();
                        for(DuplicateReview.Choice choice:permanent){targets.add(choice.target.entry);keepers.add(choice.keeper);}
                        confirmDeletion(targets,keepers);
                    };
                    // With nothing for Trash and nothing to report, one confirmation is enough.
                    if(trash.supported==0&&skipped==0&&!permanent.isEmpty()){delete.run();return;}
                    message.setText(estimate(bytes));message.setTextSize(22);
                    for(DuplicateReview.Choice choice:matched){
                        if(++listed>5)break;
                        TextView name=cleanerReviewText(review,ZipDirectory.safeLabel(choice.target.entry.name),false);
                        name.setPadding(0,dp(10),0,0);name.setSingleLine(true);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                        cleanerReviewText(review,activity.getString(R.string.cleaner_copy_keeps,
                                ZipDirectory.safeLabel(choice.keeper.entry.name),ZipDirectory.safeLabel(placeOf(choice.keeper.entry.parent))),true);
                    }
                    if(matched.size()>5)cleanerReviewText(review,activity.getString(R.string.cleaner_review_and_more,number(matched.size()-5)),true)
                            .setPadding(0,dp(10),0,0);
                    if(skipped>0)cleanerReviewText(review,activity.getString(R.string.cleaner_copy_left_out,fileCount(skipped)),false)
                            .setPadding(0,dp(12),0,0);
                    if(report.limitReached)cleanerReviewText(review,activity.getString(R.string.cleaner_review_read_limit),true);
                    if(matched.isEmpty()){close.setText(R.string.cleaner_review_close);return;}
                    boolean move=trash.supported>0&&activity instanceof MainActivity;
                    TextView note=cleanerReviewText(review,activity.getString(R.string.cleaner_copy_originals)
                            +(move?" "+activity.getString(R.string.cleaner_copy_trash_note):""),true);
                    note.setPadding(0,dp(12),0,dp(8));
                    note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
                    LinearLayout choices=new LinearLayout(activity);choices.setOrientation(LinearLayout.VERTICAL);
                    if(move){
                        Button trashAction=DesignSystem.action(activity,review.theme,true);
                        trashAction.setText(activity.getString(R.string.cleaner_copy_trash,fileCount(trash.supported)));
                        trashAction.setOnClickListener(view->beginDuplicateTrash(review,note,trashAction,close,trash,canceled,verifying));
                        choices.addView(trashAction,new LinearLayout.LayoutParams(-1,-2));
                    }
                    if(!permanent.isEmpty()){
                        Button remove=DesignSystem.action(activity,review.theme,!move);
                        remove.setText(activity.getString(R.string.cleaner_copy_delete,fileCount(permanent.size())));
                        remove.setOnClickListener(view->delete.run());
                        LinearLayout.LayoutParams below=new LinearLayout.LayoutParams(-1,-2);below.topMargin=move?dp(8):0;
                        choices.addView(remove,below);
                    }
                    choices.setPadding(0,0,0,dp(8));
                    review.fixedFooter(choices);
                });
            }catch(Exception|OutOfMemoryError unavailable){ui.post(()->{
                if(!closed&&secondary==review)message.setText(R.string.cleaner_review_failed);
            });}
        }));
    }

    private TextView cleanerReviewText(AppSheet review, String value, boolean secondary){
        TextView text=DesignSystem.body(activity,review.theme,secondary);
        text.setText(value);
        review.content.addView(text,new LinearLayout.LayoutParams(-1,-2));
        return text;
    }

    private void beginDuplicateTrash(AppSheet review,TextView message,Button action,Button close,CleanerMediaTrash.Plan plan,
                                     java.util.concurrent.atomic.AtomicBoolean canceled,
                                     java.util.concurrent.atomic.AtomicReference<Future<?>> running){
        if(closed||secondary!=review||!action.isEnabled())return;
        action.setEnabled(false);
        message.setText(R.string.cleaner_review_checking_before_android);
        try{
            running.set(worker.submit(()->{
                try{
                    CleanerMediaTrash.Request request=CleanerMediaTrash.prepare(activity.getApplicationContext(),plan,
                            ()->closed||canceled.get()||Thread.currentThread().isInterrupted());
                    ui.post(()->{
                        // The pending intent belongs to MediaProvider. If we abandon the handoff, never send it.
                        if(closed||secondary!=review||canceled.get())return;
                        try{
                            ((MainActivity)activity).launchCleanerTrash(request,
                                    receipt->finishDuplicateTrash(review,message,action,close,plan.paths(),receipt));
                            close.setText(R.string.cleaner_review_close);
                            message.setText(R.string.cleaner_review_trash_requested);
                        }catch(Exception unavailable){
                            message.setText(unavailable instanceof IOException&&unavailable.getMessage()!=null
                                    ?FailureText.display(CleanerSheet.this.activity, unavailable.getMessage())+" "+activity.getString(R.string.cleaner_review_unchanged):activity.getString(R.string.cleaner_review_system_error));
                            allowCleanRecheck(review,action,canceled);
                        }
                    });
                }catch(Exception unavailable){ui.post(()->{
                    if(closed||secondary!=review)return;
                    message.setText(unavailable instanceof IOException&&unavailable.getMessage()!=null
                            ?FailureText.display(CleanerSheet.this.activity, unavailable.getMessage())+" "+activity.getString(R.string.cleaner_review_unchanged)
                            :activity.getString(R.string.cleaner_review_failed));
                    allowCleanRecheck(review,action,canceled);
                });}
            }));
        }catch(java.util.concurrent.RejectedExecutionException busy){
            message.setText(R.string.cleaner_review_busy);
            action.setEnabled(true);
        }
    }

    private void allowCleanRecheck(AppSheet review,Button action,java.util.concurrent.atomic.AtomicBoolean canceled){
        action.setText(R.string.cleaner_review_recheck);
        action.setEnabled(true);
        action.setOnClickListener(view->{
            if(closed||secondary!=review)return;
            canceled.set(true);
            secondary=null;
            review.dismiss();
            reviewDuplicateSelection();
        });
    }

    private void finishDuplicateTrash(AppSheet review,TextView message,Button action,Button close,
                                      java.util.Set<String> trashed,CleanerMediaTrash.Receipt receipt){
        if(closed)return;
        boolean reviewVisible=secondary==review;
        if(receipt.canceled){
            if(reviewVisible){
                message.setText(R.string.cleaner_review_android_canceled);
                close.setText(R.string.cleaner_review_cancel);
                action.setEnabled(true);
            }else if(!scanning&&!deleting){
                setStatus(activity.getString(R.string.cleaner_review_android_canceled));
            }
            return;
        }
        int unknown=Math.max(0,receipt.requested-receipt.verified);
        String result=receipt.verified==0?activity.getString(R.string.cleaner_review_none_verified)
                :activity.getString(R.string.cleaner_review_verified,number(receipt.verified));
        if(receipt.verified>0)result+=" "+activity.getString(R.string.cleaner_review_trashed_bytes,estimate(receipt.verifiedBytes));
        if(unknown>0)result+=" "+activity.getString(R.string.cleaner_review_unknown,number(unknown));
        if(receipt.keeperChanged>0)result+=" "+activity.getString(R.string.cleaner_review_keeper_changed);
        if(reviewVisible){
            message.setText(result);
            action.setVisibility(View.GONE);
        }
        // Android owns the dispatched request. Closing our review cannot cancel it or discard its receipt.
        // Replace an in-flight pre-receipt scan rather than rendering stale selections.
        if(!scanning&&unknown==0&&receipt.keeperChanged==0&&receipt.verified>0){
            removeRows(trashed);setStatus(result);updateChoices();return;
        }
        if(scanning)cancelScan(result);
        deletionReceipt=result;
        startScan();
        if(!scanning)setStatus(withDeletionReceipt(""));
    }

    private String estimate(long bytes){return MainActivity.size(bytes);}

    private String groupEstimate(DuplicateReview.Group group){
        if(!group.complete)return number(group.visible.size())+" of "+number(group.proof.members.size())
                +" copies shown · selection unavailable";
        int count=group.eligibleCount(),selected=group.selectedCount();
        return count==0?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_no_eligible_extras_keep_at_least_one)
                :estimate(group.possibleBytes())+" possible · keep one"
                +(selected==0?"":" · "+number(selected)+" selected");
    }

    /** A tap on the heading picks every extra copy in the set, or lets them go again. */
    private void toggleExtras(DuplicateReview.Group group){
        if(closed||deleting||scanning||!duplicateReview.matches(group))return;
        if(group.eligibleCount()==0){reviewGroup(group);return;}
        if(group.selectedCount()>0)group.clear();
        else for(DuplicateFinder.Member member:group.visible)
            if(matchesResult(member.entry)&&group.eligible(member)&&!group.isSelected(member))group.toggle(member);
        TouchFeedback.play(files,TouchFeedback.Cue.TAP);
        duplicateChoicesChanged();
    }

    private void reviewGroup(DuplicateReview.Group group){
        if(closed||secondary!=null||!duplicateReview.matches(group))return;
        AppSheet details=new AppSheet(activity,scanText(group.label));
        secondary=details;details.setOnDismissListener(ignored->{if(secondary==details)secondary=null;});
        details.content.addView(details.text(CleanerSheet.this.activity.getResources().getQuantityString(R.plurals.cleaner_sheet_byte_for_byte_copies, group.proof.members.size(), number(group.proof.members.size())),16,details.theme.ink));
        details.content.addView(details.text(groupEstimate(group),14,details.theme.ink));
        details.content.addView(details.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_keep, group.keeper().entry.path()),13,details.theme.muted));
        details.content.addView(details.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_selection_marks_files_to_review_it_never_changes),13,details.theme.muted));
        details.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),!group.complete||group.eligibleCount()==0,false,null);
        if(group.complete&&group.eligibleCount()>0)details.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_select_extras_in_group),true,false,()->{
            if(duplicateReview.matches(group)){
                if(resultQuery.isEmpty())group.selectExtras();
                else for(DuplicateFinder.Member member:group.visible)
                    if(matchesResult(member.entry)&&group.eligible(member)&&!group.isSelected(member))group.toggle(member);
                duplicateChoicesChanged();
            }
        });
        details.show();
    }

    // The core scanner also runs without Android and stores its original reason for validation.
    // Resolve only scanner messages here, never file names or paths.
    private String scanText(String message){
        if(message==null)return "";
        switch(message){
            case "Temporary-file extension.": return activity.getString(R.string.cleaner_reason_temp_extension);
            case "Filename has a partial-download marker.": return activity.getString(R.string.cleaner_reason_download_marker);
            case "Thumbnail data in a public thumbnail folder.": return activity.getString(R.string.cleaner_reason_thumbnail_cache);
            case "Cache extension in a shared cache folder.": return activity.getString(R.string.cleaner_reason_cache_extension);
            case "Filename has a rejected-patch marker; it may contain changes.": return activity.getString(R.string.cleaner_reason_patch_reject);
            case "Crash report in a shared diagnostics folder.": return activity.getString(R.string.cleaner_reason_crash_report);
            case "Backup or recovery filename marker; it may hold an original copy.": return activity.getString(R.string.cleaner_reason_backup_extension);
            case "Archive in a Backups folder; it may hold an original copy.": return activity.getString(R.string.cleaner_reason_backup_archive);
            case "WhatsApp database backup filename in a shared backup folder.": return activity.getString(R.string.cleaner_reason_messaging_backup);
            case "Archive filename extension; it may contain important files.": return activity.getString(R.string.cleaner_reason_archive_extension);
            case "Media filename in a shared WhatsApp folder.": return activity.getString(R.string.cleaner_reason_whatsapp_media);
            case "Media filename in a shared Telegram folder.": return activity.getString(R.string.cleaner_reason_telegram_media);
            case "Matches your folder or extension filter.": return activity.getString(R.string.cleaner_reason_custom_filter);
            case "An APK directly in Downloads, last modified at least 30 days ago. Check whether you still need this installer.": return activity.getString(R.string.cleaner_rule_download_installer);
            case "An incomplete-download filename directly in Downloads, last modified at least 7 days ago. Check that the download is not active.": return activity.getString(R.string.cleaner_rule_download_partial);
            case "A .tmp or .temp file in a designated shared temporary folder, last modified at least 14 days ago. Check it before moving anything.": return activity.getString(R.string.cleaner_rule_shared_temp);
            case "This file was marked as in use. Review only.": return activity.getString(R.string.cleaner_rule_active_file);
            case "A backup or recovery clue is present. Keep it out of the savings estimate.": return activity.getString(R.string.cleaner_rule_backup_file);
            case "This file appears to be or contain an archive. Its contents may be important.": return activity.getString(R.string.cleaner_rule_archive_file);
            case "This file is in a shared messaging location. Its app may still use it.": return activity.getString(R.string.cleaner_rule_messaging_file);
            case "This file is in an Originals, Vault, Archives, Keep, or similar folder. Review only.": return activity.getString(R.string.cleaner_rule_protected_location);
            case "The file type matches, but it is not in the specific Downloads or temporary location for a suggestion.": return activity.getString(R.string.cleaner_rule_outside_expected_folder);
            case "This file is newer than the recommendation threshold. It might still be needed.": return activity.getString(R.string.cleaner_rule_recent_file);
            case "The modification date is unknown or in the future. No age-based recommendation is possible.": return activity.getString(R.string.cleaner_rule_unknown_age);
            case "This may be a bundled Android installer. Review its contents or purpose before changing it.": return activity.getString(R.string.cleaner_rule_package_bundle);
            case "Location or filename offers a clue. It does not establish that the file is unused.": return activity.getString(R.string.cleaner_rule_metadata_clue);
            case "Comparing files": return activity.getString(R.string.cleaner_reason_comparing_files);
            case "Thumbnail cache folder": return activity.getString(R.string.cleaner_reason_thumbnail_cache_folder);
            case "Large file": return activity.getString(R.string.cleaner_reason_large_file);
            case "Image in a Screenshots folder": return activity.getString(R.string.cleaner_reason_image_in_a_screenshots_folder);
            case "Checking files": return activity.getString(R.string.cleaner_reason_checking_files);
            case "Checking index": return activity.getString(R.string.cleaner_reason_checking_index);
            case "Scanning folders": return activity.getString(R.string.cleaner_reason_scanning_folders);
            case "Backup folder · excluded from selection.": return activity.getString(R.string.cleaner_reason_backup_folder_excluded_from_selection);
            case "Backup filename · excluded from selection.": return activity.getString(R.string.cleaner_reason_backup_filename_excluded_from_selection);
            case "Protected folder · excluded from selection.": return activity.getString(R.string.cleaner_reason_protected_folder_excluded_from_selection);
            case "Multiple hard links · excluded from selection.": return activity.getString(R.string.cleaner_reason_multiple_hard_links_excluded_from_selection);
            case "Exact bytes and a copy-style filename.": return activity.getString(R.string.cleaner_reason_exact_bytes_and_a_copy_style_filename);
            case "Exact bytes in a temporary folder.": return activity.getString(R.string.cleaner_reason_exact_bytes_in_a_temporary_folder);
            case "The scanner verified that this file’s bytes match the other copy.": return activity.getString(R.string.cleaner_reason_the_scanner_verified_that_this_file_s_bytes_match);
            case "Suggested because this copy is in a protected folder.": return activity.getString(R.string.cleaner_reason_suggested_because_this_copy_is_in_a_protected_folder);
            case "Suggested because this copy is in a primary folder.": return activity.getString(R.string.cleaner_reason_suggested_because_this_copy_is_in_a_primary_folder);
            case "Suggested because this copy is in a backup folder.": return activity.getString(R.string.cleaner_reason_suggested_because_this_copy_is_in_a_backup_folder);
            case "Suggested because this copy has a backup filename.": return activity.getString(R.string.cleaner_reason_suggested_because_this_copy_has_a_backup_filename);
            case "Suggested because the filename looks like the original.": return activity.getString(R.string.cleaner_reason_suggested_because_the_filename_looks_like_the_original);
            case "Suggested because this is the older copy.": return activity.getString(R.string.cleaner_reason_suggested_because_this_is_the_older_copy);
            case "Suggested because this copy is outside temporary folders.": return activity.getString(R.string.cleaner_reason_suggested_because_this_copy_is_outside_temporary_folders);
            case "Suggested as the first copy by path. Check the folder before relying on this choice.": return activity.getString(R.string.cleaner_reason_suggested_as_the_first_copy_by_path_check_the);
            default:
                if(message.startsWith("Exact match ")){
                    try{
                        return activity.getString(R.string.cleaner_exact_match,
                                Integer.parseInt(message.substring("Exact match ".length())));
                    }catch(NumberFormatException unknown){return message;}
                }
                return message;
        }
    }

    private String duplicateReason(Row row){
        if(row.review==null)return scanText(row.reason);
        if(row.review.keeper()==row.member)
            return row.member==row.review.proof.keep?(row.suggestedKeep?scanText(row.reason):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_suggested_copy_to_keep))
                    :CleanerSheet.this.activity.getString(R.string.cleaner_sheet_you_chose_this_copy_to_keep_for_this);
        if(row.member.role==DuplicateFinder.Role.BACKUP_FOLDER)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_backup_folder_excluded_from_selection);
        if(row.member.role==DuplicateFinder.Role.BACKUP_FILE)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_backup_filename_excluded_from_selection);
        if(row.member.protectedCopy)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_protected_folder_excluded_from_selection);
        if(row.member.evidence.linkCount!=1)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_multiple_hard_links_excluded_from_selection);
        return row.suggestedKeep?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_this_was_the_scanner_s_suggested_keeper_you):scanText(row.reason);
    }

    private void review(Row row) {
        if(closed||secondary!=null)return;
        AppSheet details=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_file));
        secondary=details;details.setOnDismissListener(ignored->{if(secondary==details)secondary=null;});
        TextView title=details.text(row.entry.name,17,details.theme.ink);title.setTextIsSelectable(true);
        details.content.addView(title);
        TextView path=details.text(row.entry.path(),13,details.theme.muted);path.setTextIsSelectable(true);
        path.setPadding(0,dp(5),0,dp(12));details.content.addView(path);
        details.content.addView(details.text(fileSize(row.entry)+"  ·  "+duplicateReason(row),14,details.theme.ink));
        if(row.group!=null)details.content.addView(details.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_keep_at_least_one_verified_copy_nothing_is, scanText(row.group)),13,details.theme.muted));
        else details.content.addView(details.text(mode==Mode.BACKUPS
                ?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_only_this_may_be_the_only_recoverable)
                :row.suggestedReview?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_likely_junk_check_this_file_before_removing_it)
                :canRemove(row)?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_not_counted_as_junk_check_this_file_before)
                :CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_only_not_counted_as_possible_savings),13,details.theme.muted));
        DuplicateReview.Group group=row.review;
        if(group!=null&&group.complete&&group.keeper()!=row.member){
            Button keep=button(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_keep_this_copy),R.drawable.ic_check,()->{
                if(duplicateReview.matches(group)&&group.chooseKeep(row.member)){
                    details.dismiss();duplicateChoicesChanged();
                }
            });
            details.content.addView(keep,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(group!=null&&group.eligible(row.member)){
            Button select=button(isMarked(row)?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_deselect_copy):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_select_for_cleanup),R.drawable.ic_select,()->{
                details.dismiss();toggleReviewSelection(row);
            });
            details.content.addView(select,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(canPreview(row)){
            Button show=button(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_preview_file),R.drawable.ic_preview_focus,()->openPreview(row,details));
            details.content.addView(show,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(canRemove(row)){
            Button remove=button(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_delete_file),R.drawable.ic_delete,()->{
                details.dismiss();if(secondary==details)secondary=null;
                reviewOrdinarySelection(Collections.singletonList(row));
            });
            details.content.addView(remove,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(reveal!=null){
            details.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),false,false,null);
            details.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_show_in_files),true,false,()->{
                if(mode==Mode.BACKUPS){
                    if(secondary==details)secondary=null;
                    reviewBackupLocation(row);
                }else{
                    sheet.dismiss();reveal.accept(row.entry.path());
                }
            });
        }else details.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_done),true,false,null);
        details.show();
    }

    private void reviewBackupLocation(Row row){
        AppSheet confirm=new AppSheet(activity,CleanerSheet.this.activity.getString(R.string.cleaner_sheet_review_backup_in_files));
        secondary=confirm;confirm.setOnDismissListener(ignored->{if(secondary==confirm)secondary=null;});
        confirm.content.addView(confirm.text(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_this_file_may_be_your_only_recoverable_copy),14,confirm.theme.ink));
        confirm.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_stay_in_cleaner),false,false,null);
        confirm.action(CleanerSheet.this.activity.getString(R.string.cleaner_sheet_open_folder),true,false,()->{sheet.dismiss();reveal.accept(row.entry.path());});
        confirm.show();
    }

    private boolean canPreview(Row row){
        return preview!=null&&CleanerPreviewAccess.eligible(row.entry,roots.keySet(),scope,excluded);
    }

    private void openPreview(Row row,AppSheet detail){
        if(closed||scanning||deleting||previewTask!=null||!canPreview(row)||detail!=secondary||!rows.contains(row))return;
        int generation=revision;
        String folder=scope;
        List<String> exclusions=excluded;
        List<Object> originalDisplay=display;
        int position=files.getFirstVisiblePosition();
        View first=files.getChildAt(0);
        int top=first==null?0:first.getTop()-files.getPaddingTop();
        final TextView message=detail==null?null:previewStatus(detail);
        if(message!=null)message.setText(R.string.ui_checking_current_file_access);
        try{
            previewTask=worker.submit(()->{
                String checked=null;
                try{
                    CleanerScopedWalk.checkpoint(()->closed||revision!=generation);
                    checked=CleanerPreviewAccess.check(row.entry,row.member,roots.keySet(),folder,exclusions);
                }catch(Exception unavailable){/* Permission and stale-path failures must not start the viewer. */}
                String identity=checked;
                ui.post(()->{
                    previewTask=null;
                    if(closed||revision!=generation||secondary!=detail||!sheet.isShowing())return;
                    if(identity==null){
                        String note=activity.getString(R.string.cleaner_file_changed_or_can_t_be_read_rescan_this);
                        if(message!=null)message.setText(note);
                        else android.widget.Toast.makeText(activity,note,android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    if(message!=null)detail.content.removeView(message);
                    if(display!=originalDisplay)return;
                    preview.open(sheet,row.entry,identity,()->{
                        if(!closed&&revision==generation&&display==originalDisplay&&sheet.isShowing()&&position<display.size())
                            files.setSelectionFromTop(position,top);
                    });
                });
            });
        }catch(java.util.concurrent.RejectedExecutionException busy){
            if(message!=null)message.setText(R.string.audio_join_busy);
        }
    }

    private TextView previewStatus(AppSheet details){
        TextView message=details.content.findViewWithTag("cleanerPreviewStatus");
        if(message==null){
            message=details.text("",12,details.theme.muted);
            message.setTag("cleanerPreviewStatus");
            message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            details.content.addView(message);
        }
        return message;
    }

    private void close() {
        if(closed)return;
        closed=true;revision++;
        live.hide();previews.shutdownNow();overviewRun++;
        if(overviewTask!=null)overviewTask.cancel(true);
        thumbnails.close();
        if(task!=null){task.cancel(true);task=null;}
        if(previewTask!=null){previewTask.cancel(true);previewTask=null;}
        if(deletionListener!=null){FileOperationService.removeListener(deletionListener);deletionListener=null;}
        worker.shutdownNow();
        if(picker!=null){picker.dismiss();picker=null;}
        if(secondary!=null){secondary.dismiss();secondary=null;}
        ui.removeCallbacksAndMessages(null);
    }

    private final class Rows extends BaseAdapter {
        private void bindThumbnail(ImageView image,Row item,int edge){
            boolean previewable=item!=null&&canPreview(item);
            image.setOnClickListener(previewable?v->look(item):null);
            image.setClickable(previewable);
            image.setFocusable(false);
            if(previewable){
                thumbnails.bind(image,item.entry,edge,false);
            }else{
                thumbnails.clearBinding(image);
                image.setTag(R.id.thumbnail_placeholder,null);
                image.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
                image.setImageDrawable(item==null?null:UiTheme.fileGlyph(activity,item.entry));
            }
        }
        @Override public int getCount(){return display.size();}
        @Override public Object getItem(int position){return display.get(position);}
        @Override public long getItemId(int position){return position;}
        @Override public int getViewTypeCount(){return 3;}
        @Override public int getItemViewType(int position){
            Object item=getItem(position);
            return item instanceof Row?0:item instanceof GridRow?2:1;
        }
        @Override public View getView(int position,View recycled,ViewGroup parent){
            Object item=getItem(position);
            if(item instanceof DuplicateReview.Group)return groupHeader((DuplicateReview.Group)item,recycled);
            if(item instanceof GridRow)return gridRow((GridRow)item,recycled);
            LinearLayout row;
            if(recycled instanceof LinearLayout)row=(LinearLayout)recycled;
            else {
                row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);
                ImageView icon=new ImageView(activity);icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                icon.setBackground(AppSheet.shape(sheet.theme.card,dp(14)));
                icon.setClipToOutline(true);
                row.addView(icon,new LinearLayout.LayoutParams(dp(44),dp(44)));
                LinearLayout labels=new LinearLayout(activity);labels.setOrientation(LinearLayout.VERTICAL);
                labels.setPaddingRelative(dp(12),0,dp(8),0);
                TextView name=sheet.text("",15,sheet.theme.ink);
                name.setSingleLine(true);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                labels.addView(name,new LinearLayout.LayoutParams(-1,-2));
                TextView place=sheet.text("",12,sheet.theme.muted);
                place.setSingleLine(true);place.setEllipsize(TextUtils.TruncateAt.START);place.setTag("cleanerFilePath");
                place.setPadding(0,dp(2),0,0);
                labels.addView(place,new LinearLayout.LayoutParams(-1,-2));
                row.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
                TextView size=sheet.text("",14,sheet.theme.ink);
                size.setTag("cleanerFileSize");size.setSingleLine();
                size.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                row.addView(size,new LinearLayout.LayoutParams(-2,-2));
                CheckBox check=new Controls.Tick(activity);check.setFocusable(false);check.setFocusableInTouchMode(false);
                check.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                        new int[]{sheet.theme.accent,sheet.theme.muted}));
                row.addView(check,new LinearLayout.LayoutParams(dp(48),dp(48)));
            }
            Row entry=(Row)item;
            boolean compact=resultView==1;
            row.setMinimumHeight(dp(compact?48:62));
            row.setPaddingRelative(dp(8),dp(compact?1:5),0,dp(compact?1:5));
            ImageView glyph=(ImageView)row.getChildAt(0);
            int edge=dp(compact?34:46);
            if(glyph.getLayoutParams().width!=edge){glyph.getLayoutParams().width=glyph.getLayoutParams().height=edge;glyph.requestLayout();}
            int kind=FileTypes.category(entry.entry),inset=kind==6||kind==7?0:dp(compact?7:11);
            glyph.setPadding(inset,inset,inset,inset);
            bindThumbnail(glyph,entry,dp(46));
            LinearLayout labels=(LinearLayout)row.getChildAt(1);
            TextView name=(TextView)labels.getChildAt(0),place=(TextView)labels.getChildAt(1);
            DuplicateReview.Group group=entry.review;
            boolean eligible=group!=null?group.eligible(entry.member):canRemove(entry);
            boolean selected=eligible&&isMarked(entry);
            name.setText(entry.entry.name);
            boolean kept=group!=null&&group.keeper()==entry.member;
            // A copy that cannot be picked says why. The others only need their folder.
            place.setText(group!=null&&!kept&&!eligible?duplicateCaption(entry,false):folderOf(entry));
            TextView size=(TextView)row.getChildAt(2);
            // Every copy in a set has the size its heading already gives.
            size.setVisibility(group==null||kept?View.VISIBLE:View.GONE);
            size.setText(kept?activity.getString(R.string.cleaner_keep_badge):group==null?fileSize(entry.entry):"");
            size.setTextColor(kept?sheet.theme.accent:sheet.theme.ink);
            row.setContentDescription(group==null?null:entry.entry.name+", "+duplicateCaption(entry,selected)+", "+entry.entry.parent);
            CheckBox check=(CheckBox)row.getChildAt(3);
            check.setChecked(selected);check.setVisibility(eligible?View.VISIBLE:kept?View.GONE:View.INVISIBLE);
            size.setPaddingRelative(0,0,kept?dp(14):0,0);
            check.setContentDescription(activity.getString(selected?R.string.cleaner_review_deselect_item:R.string.cleaner_review_select_item,entry.entry.name));
            check.setEnabled(!deleting);
            check.setOnClickListener(v->toggleReviewSelection(entry));
            boolean first=position==0||!(display.get(position-1) instanceof Row);
            boolean last=position==display.size()-1||!(display.get(position+1) instanceof Row);
            GroupedSurface.fileRow(row,sheet.theme,(first?GroupedSurface.START:0)|(last?GroupedSurface.END:0),selected);
            return row;
        }

        private String folderOf(Row row){return placeOf(row.entry.parent);}

        private String duplicateCaption(Row row,boolean selected){
            DuplicateReview.Group group=row.review;
            if(group.keeper()==row.member)return row.member==group.proof.keep?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_suggested_keep):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_keep_for_this_review);
            if(row.member.role==DuplicateFinder.Role.BACKUP_FOLDER)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_backup_not_selected);
            if(row.member.role==DuplicateFinder.Role.BACKUP_FILE)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_backup_filename_not_selected);
            if(row.member.protectedCopy)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_protected_not_selected);
            if(row.member.evidence.linkCount!=1)return CleanerSheet.this.activity.getString(R.string.cleaner_sheet_multiple_hard_links_not_selected);
            return selected?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_selected_for_review):CleanerSheet.this.activity.getString(R.string.cleaner_sheet_other_exact_copy);
        }

        private View gridRow(GridRow line,View recycled){
            LinearLayout band=(LinearLayout)recycled;
            if(band==null){band=new LinearLayout(activity);band.setPadding(0,dp(1),0,dp(1));}
            while(band.getChildCount()>columns)band.removeViewAt(band.getChildCount()-1);
            while(band.getChildCount()<columns){
                LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(0,-2,1);
                cell.setMargins(dp(1),0,dp(1),0);
                band.addView(new GridTile(),cell);
            }
            for(int i=0;i<columns;i++)((GridTile)band.getChildAt(i)).bind(i<line.rows.size()?line.rows.get(i):null);
            return band;
        }

        /** A square picture with its size and tick on top. Files without a picture show their name. */
        private final class GridTile extends FrameLayout {
            private final ImageView picture;
            private final TextView name,size,keep;
            private final CheckBox select;
            private final View chosen;
            private final LinearLayout base;
            private final android.graphics.drawable.Drawable fade;
            GridTile(){
                super(activity);
                setBackground(AppSheet.shape(sheet.theme.expressive?sheet.theme.card:sheet.theme.skeleton,dp(6)));setClipToOutline(true);
                picture=new ImageView(activity);picture.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                addView(picture,new FrameLayout.LayoutParams(-1,-1));
                chosen=new View(activity);
                android.graphics.drawable.GradientDrawable ring=AppSheet.shape(sheet.theme.accent&0x00FFFFFF|0x40000000,dp(6));
                ring.setStroke(dp(3),sheet.theme.accent);chosen.setBackground(ring);
                addView(chosen,new FrameLayout.LayoutParams(-1,-1));
                base=new LinearLayout(activity);base.setOrientation(LinearLayout.VERTICAL);
                base.setPadding(dp(7),dp(14),dp(7),dp(5));
                fade=new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,new int[]{0xB3000000,0});
                name=sheet.text("",11,Color.WHITE);name.setSingleLine();name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                base.addView(name,new LinearLayout.LayoutParams(-1,-2));
                size=sheet.text("",12,Color.WHITE);size.setSingleLine();
                size.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                base.addView(size,new LinearLayout.LayoutParams(-1,-2));
                addView(base,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
                keep=sheet.text(activity.getString(R.string.cleaner_keep_badge),11,sheet.theme.keyActionInk());
                keep.setPadding(dp(6),dp(2),dp(6),dp(2));keep.setBackground(AppSheet.shape(sheet.theme.keyActionFill(),dp(6)));
                FrameLayout.LayoutParams badge=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.START);
                badge.setMargins(dp(6),dp(6),dp(6),0);addView(keep,badge);
                select=new Controls.Tick(activity);
                select.setShadowLayer(0,0,0,0);
                addView(select,new FrameLayout.LayoutParams(dp(44),dp(44),Gravity.TOP|Gravity.END));
                setFocusable(true);
            }
            @Override protected void onMeasure(int width,int height){
                super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(View.MeasureSpec.getSize(width),View.MeasureSpec.EXACTLY));
            }
            void bind(Row row){
                setVisibility(row==null?View.INVISIBLE:View.VISIBLE);
                if(row==null){bindThumbnail(picture,null,dp(90));setOnClickListener(null);setOnLongClickListener(null);setContentDescription(null);return;}
                int kind=FileTypes.category(row.entry);
                boolean pictured=kind==6||kind==7;
                // White on a fade reads over any photo. A plain tile uses the colours of the page.
                base.setBackground(pictured?fade:null);
                name.setTextColor(pictured?Color.WHITE:sheet.theme.ink);size.setTextColor(pictured?Color.WHITE:sheet.theme.muted);
                select.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                        new int[]{sheet.theme.accent,pictured?Color.WHITE:sheet.theme.muted}));
                picture.setPadding(pictured?0:dp(24),pictured?0:dp(18),pictured?0:dp(24),pictured?0:dp(36));
                bindThumbnail(picture,row,dp(columns==2?180:columns==3?120:90));
                name.setText(row.entry.name);name.setVisibility(pictured&&columns>2?View.GONE:View.VISIBLE);
                size.setText(fileSize(row.entry));
                DuplicateReview.Group group=row.review;
                boolean eligible=group!=null?group.eligible(row.member):canRemove(row);
                boolean marked=eligible&&isMarked(row);
                chosen.setVisibility(marked?View.VISIBLE:View.GONE);
                keep.setVisibility(group!=null&&group.keeper()==row.member?View.VISIBLE:View.GONE);
                select.setChecked(marked);select.setVisibility(eligible?View.VISIBLE:View.GONE);select.setEnabled(!deleting);
                select.setContentDescription(activity.getString(marked?R.string.cleaner_review_deselect_item:R.string.cleaner_review_select_item,row.entry.name));
                select.setOnClickListener(v->toggleReviewSelection(row));
                setContentDescription(row.entry.name+", "+fileSize(row.entry)+(group==null?"":", "+duplicateCaption(row,marked)));
                setOnClickListener(v->look(row));
                setOnLongClickListener(v->{review(row);return true;});
                picture.setClickable(false);
            }
        }

        /** One line per set of copies: how many, how big, and what clearing the extras gives back. */
        private View groupHeader(DuplicateReview.Group group,View recycled){
            LinearLayout header=(LinearLayout)recycled;
            if(header==null){
                header=new LinearLayout(activity);header.setGravity(Gravity.CENTER_VERTICAL);
                header.setPaddingRelative(dp(6),dp(14),dp(8),dp(6));
                TextView title=sheet.text("",14,sheet.theme.ink);
                title.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
                header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
                header.addView(sheet.text("",13,sheet.theme.muted),new LinearLayout.LayoutParams(-2,-2));
            }
            ((TextView)header.getChildAt(0)).setText(activity.getString(R.string.cleaner_group_line,
                    fileCount(group.liveCount()),estimate(group.proof.sizePerFile)));
            ((TextView)header.getChildAt(1)).setText(group.eligibleCount()==0?""
                    :activity.getString(R.string.cleaner_group_save,estimate(group.possibleBytes())));
            return header;
        }
    }

    private EditText field(AppSheet panel,String title,String hint,String value,int cap,boolean multiline) {
        panel.content.addView(panel.text(title,13,panel.theme.muted));
        EditText input=new Controls.Field(activity);input.setText(value);input.setTextSize(14);input.setHint(hint);
        input.setContentDescription(title);input.setSingleLine(!multiline);
        if(multiline){input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);input.setMaxLines(4);}
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(cap)});
        panel.content.addView(input,new LinearLayout.LayoutParams(-1,-2));
        return input;
    }
    private Spinner choice(AppSheet panel,String title,String[] values,int value) {
        panel.content.addView(panel.text(title,13,panel.theme.muted));
        Spinner control=new Controls.Picker(activity);
        control.setAdapter(Controls.options(activity,values));control.setSelection(value);
        control.setContentDescription(title);
        panel.content.addView(control,new LinearLayout.LayoutParams(-1,dp(48)));return control;
    }
    private ImageButton toolIcon(int icon,String label,Runnable action){
        ImageButton button=new ImageButton(activity);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(48),dp(48)));
        button.setMinimumWidth(dp(48));button.setMinimumHeight(dp(48));
        button.setImageResource(icon);
        button.setImageTintList(ColorStateList.valueOf(sheet.theme.glyphInk()));
        button.setPadding(dp(13),dp(13),dp(13),dp(13));
        button.setBackground(DesignSystem.iconSurface(activity,sheet.theme,false));
        button.setContentDescription(label);button.setTooltipText(label);
        button.setOnClickListener(v->action.run());
        return button;
    }

    private Button button(String title,int icon,Runnable action) {
        Button button=new Controls.Key(activity);
        button.setAllCaps(false);button.setText(title);button.setTextColor(sheet.theme.ink);button.setTextSize(13);
        button.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        button.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        button.setMinHeight(dp(48));button.setPadding(dp(8),dp(4),dp(8),dp(4));
        android.graphics.drawable.Drawable artwork=activity.getDrawable(icon);
        if(artwork!=null){
            artwork=artwork.mutate();artwork.setTint(sheet.theme.accent);artwork.setBounds(0,0,dp(17),dp(17));
            button.setCompoundDrawablesRelative(artwork,null,null,null);button.setCompoundDrawablePadding(dp(7));
        }
        button.setBackground(background(Color.TRANSPARENT));button.setOnClickListener(v->action.run());return button;
    }
    private RippleDrawable background(int fill) {
        return new RippleDrawable(ColorStateList.valueOf(sheet.theme.line),AppSheet.shape(fill,dp(24)),null);
    }
    private int dp(int value){return sheet.dp(value);}
    private String fileSize(FileEntry entry){return entry.size<0?CleanerSheet.this.activity.getString(R.string.cleaner_sheet_size_unknown):MainActivity.size(entry.size);}
    private static String number(long value){return NumberFormat.getIntegerInstance().format(value);}

    static Map<String,String> validatedVolumes(Map<String,String> proposed) {
        Map<String,String> allowed=new LinkedHashMap<>();
        for(Map.Entry<String,String> entry:proposed.entrySet()){
            String path=normalize(entry.getKey());
            if(path!=null&&dev.fastsearch.core.CleanerRules.isSharedVolumeRoot(path))
                allowed.put(path,entry.getValue());
        }
        return Collections.unmodifiableMap(allowed);
    }

    // Resolve the legacy shared-storage alias to the actual platform storage root.
    @SuppressWarnings("SdCardPath")
    static String normalize(String path) {
        if(path==null||!path.startsWith("/")||path.length()>4096||path.indexOf(0)>=0)return null;
        try {
            String normalized=new File(path).toPath().normalize().toString();
            if(isInside(normalized,"/sdcard"))return Environment.getExternalStorageDirectory().getAbsolutePath()
                    +normalized.substring("/sdcard".length());
            return normalized;
        }catch(RuntimeException invalid){return null;}
    }

    static boolean allowedScope(Collection<String> roots,String path) {
        if(path==null)return false;
        for(String root:roots)if(isInside(path,root)){
            String child=path.substring(root.length()).toLowerCase(java.util.Locale.ROOT);
            return !isInside(child,"/android/data")&&!isInside(child,"/android/obb")
                    &&!isInside(child,"/android/sandbox");
        }
        return false;
    }
    private static boolean isInside(String path,String dir){return path!=null&&(path.equals(dir)||path.startsWith(dir+"/"));}
    static boolean validExtensions(String value) {
        if(value==null||value.length()>400)return false;
        if(value.isEmpty())return true;
        String[] tokens=value.split("[,;]",-1);
        if(tokens.length>32)return false;
        for(String extension:tokens)if(!extension.trim().matches("[.]?[A-Za-z0-9]{1,32}"))return false;
        return true;
    }
}
