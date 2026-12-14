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
import android.widget.ArrayAdapter;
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
        DUPLICATES("Exact duplicates",R.drawable.ic_copy,
                "Find identical files. Keep at least one copy."),
        THUMBNAILS("Generated thumbnails",R.drawable.ic_photo,
                "Review cached previews. Apps may recreate them."),
        TEMP_CACHE("Temporary files",R.drawable.ic_cleaner,
                "Find old temporary files. Check them before removing."),
        DOWNLOADS("Downloads",R.drawable.ic_folder,
                "Find installers and unfinished downloads."),
        LARGE("Large files",R.drawable.ic_folder,
                "Find files at least 100 MiB."),
        SCREENSHOTS("Screenshots",R.drawable.ic_photo,
                "Find images in Screenshots folders."),
        BACKUPS("Backups",R.drawable.ic_document,
                "Check backups before removing them."),
        ARCHIVES("Archives",R.drawable.ic_archive,
                "Check what’s inside before removing."),
        SOCIAL("Social media",R.drawable.ic_photo,
                "Find shared media, not app cache."),
        CUSTOM("File types",R.drawable.ic_subtype,
                "Find files by extension.");

        final String label, hint;
        final int icon;
        Mode(String label,int icon,String hint){this.label=label;this.icon=icon;this.hint=hint;}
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
        panel.preview=preview;panel.select(firstMode);
        return panel.sheet;
    }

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
    private final Button scanType, run, selectExtras, clearExtras;
    private final ImageButton pick, configure, reviewOptions, resultSearchToggle;
    private final boolean duplicateEntryPoint;
    private final java.util.LinkedHashSet<String> selectedFiles=new java.util.LinkedHashSet<>();
    private final Map<FileEntry,Boolean> deletionEligibility=new java.util.HashMap<>();
    private static final String[] RESULT_VIEWS={"List","Compact list","Grid"};
    private static final String[] RESULT_SORTS={"Scan order","Name (A–Z)","Largest first","Smallest first","Newest first","Oldest first","Folder"};
    private static final int SORT_SCAN_ORDER=0,SORT_LARGEST=2;
    private int resultView,resultSort;
    private boolean hasResults,hasIndexedResults,hasSavedReview,savedBusy,deleting;
    private FileOperationService.Listener deletionListener;
    private final LinearLayout resultControls;
    private EditText resultSearch;
    private boolean resultSearchExpanded;
    private final Button shownSelection;
    private boolean onlySelected;
    private String resultQuery="";
    private final Runnable resultFilter=()->{
        if(!this.closed&&resultSearch!=null)applyResultFilter();
    };
    private final TextView selectionStatus;
    private final DesignSystem.ActionFooter duplicateFooter;
    private final LinearLayout duplicateActions;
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
        this.activity=activity;this.index=index;this.scanner=scanner;
        thumbnails=new ThumbnailLoader(activity);
        hasSavedReview=CleanerReviewState.exists(activity,duplicateEntryPoint);
        roots=validatedVolumes(sharedVolumes);
        sheet=new AppSheet(activity,duplicateFinder?"Duplicate finder":"Smart Cleaner",true);
        sheet.content.setPadding(0,dp(4),0,dp(4));
        resultSearchToggle=toolIcon(R.drawable.ic_search,activity.getString(R.string.cleaner_search_results),
                this::toggleResultSearch);
        resultSearchToggle.setVisibility(View.GONE);
        sheet.headerAction(resultSearchToggle);
        reviewOptions=toolIcon(R.drawable.ic_options,"Review options",this::chooseReviewOptions);
        sheet.headerAction(reviewOptions);
        sheet.setBackNavigation(()->{
            if(!resultSearchExpanded)return false;
            closeResultSearch();
            return true;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        sheet.setOnDismissListener(dialog->{
            close();
            if(dismissed!=null)dismissed.accept(sheet);
        });

        LinearLayout controls=new LinearLayout(activity);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(4),0,dp(4),0);
        controls.setBackground(AppSheet.shape(sheet.theme.chrome,dp(13)));
        scanType=button(mode.label,mode.icon,this::chooseScanType);
        scanType.setSingleLine();scanType.setEllipsize(TextUtils.TruncateAt.END);
        scanType.setContentDescription("Scan type: "+mode.label);
        controls.addView(scanType,new LinearLayout.LayoutParams(0,dp(48),1));
        pick=toolIcon(R.drawable.ic_folder,"Choose storage or folder",this::chooseScope);
        controls.addView(pick);
        configure=toolIcon(R.drawable.ic_sort,activity.getString(R.string.cleaner_filter_options),this::chooseFilters);
        controls.addView(configure);
        if(!duplicateFinder)
            controls.addView(toolIcon(R.drawable.ic_cleaner,"Anything's thumbnail cache",this::reviewCache));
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
        resultSearch=new EditText(activity);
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
        shownSelection=button("Show selected",R.drawable.ic_select,this::toggleSelectedOnly);
        shownSelection.setVisibility(View.GONE);
        sheet.content.addView(resultControls,new LinearLayout.LayoutParams(-1,-2));
        duplicateActions=new LinearLayout(activity);duplicateActions.setOrientation(LinearLayout.VERTICAL);
        duplicateActions.setPadding(dp(4),0,dp(4),dp(3));
        duplicateFooter=new DesignSystem.ActionFooter(activity,sheet.theme);
        selectionStatus=duplicateFooter.summary;
        duplicateFooter.primary.setText(R.string.cleaner_review_cleanup);
        duplicateFooter.primary.setOnClickListener(v->{
            if(mode==Mode.DUPLICATES)reviewDuplicateSelection();
            else reviewOrdinarySelection(selectedOrdinary());
        });
        duplicateFooter.setVisibility(View.GONE);
        sheet.fixedFooter(duplicateFooter);
        LinearLayout buttons=new LinearLayout(activity);
        selectExtras=button("Select extras",R.drawable.ic_select,()->{
            if(resultQuery.isEmpty())duplicateReview.selectExtras();
            else duplicateReview.selectExtras(member->matchesResult(member.entry));
            duplicateChoicesChanged();
        });
        clearExtras=button("Clear selection",R.drawable.ic_close,()->{
            duplicateReview.clear();selectedFiles.clear();duplicateChoicesChanged();
        });
        for(Button compact:new Button[]{selectExtras,shownSelection,clearExtras}){
            compact.setGravity(Gravity.CENTER);
            compact.setCompoundDrawablesRelative(null,null,null,null);
            compact.setMaxLines(2);
            compact.setPaddingRelative(dp(3),0,dp(3),0);
            buttons.addView(compact,new LinearLayout.LayoutParams(0,-2,1));
        }
        duplicateActions.addView(buttons,new LinearLayout.LayoutParams(-1,-2));
        duplicateActions.setVisibility(View.GONE);
        sheet.content.addView(duplicateActions,new LinearLayout.LayoutParams(-1,-2));

        spinner=new ProgressBar(activity,null,android.R.attr.progressBarStyleHorizontal);
        spinner.setIndeterminate(true);spinner.setVisibility(View.GONE);
        sheet.content.addView(spinner,new LinearLayout.LayoutParams(-1,dp(3)));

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
            return item instanceof Row?((Row)item).entry.name:item instanceof GridRow?((GridRow)item).first.entry.name
                    :((DuplicateReview.Group)item).label;
        };
        files.setOnItemClickListener((parent,view,position,rowId)->{
            Object item=display.get(position);
            if(item instanceof Row)review((Row)item);else if(item instanceof DuplicateReview.Group)reviewGroup((DuplicateReview.Group)item);
        });
        sheet.content.addView(files,new LinearLayout.LayoutParams(-1,0,1));

        run=sheet.action("Scan storage",true,false,null);
        run.setLayoutParams(new LinearLayout.LayoutParams(-2,-2));
        run.setMinHeight(dp(48));run.setMinimumHeight(dp(48));
        run.setPaddingRelative(dp(16),dp(4),dp(16),dp(4));
        run.setOnClickListener(v->{
            if(scanning)cancelScan("Scan canceled. No files changed.");
            else startScan();
        });
        updateChoices();
        setStatus(readyMessage());
    }

    private void chooseReviewOptions(){
        if(scanning||closed||secondary!=null||savedBusy||deleting)return;
        AppSheet options=new AppSheet(activity,"Review options");
        secondary=options;
        options.setOnDismissListener(ignored->{if(secondary==options)secondary=null;});
        if(hasResults){
            menuOption(options,"View: "+RESULT_VIEWS[resultView],()->chooseResultOrder(true));
            menuOption(options,"Sort: "+RESULT_SORTS[selectedResultSort()],()->chooseResultOrder(false));
            if(hasIndexedResults)menuOption(options,activity.getString(R.string.cleaner_rescan_storage),
                    ()->startScan(null,true));
            menuOption(options,"Save review",this::saveReview);
        }
        if(hasSavedReview)menuOption(options,"Resume saved review",this::resumeReview);
        options.action("Done",false,false,null);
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
        AppSheet options=new AppSheet(activity,layout?"Result view":"Sort results");
        secondary=options;
        options.setOnDismissListener(ignored->{if(secondary==options)secondary=null;});
        String[] labels=layout?RESULT_VIEWS:RESULT_SORTS;
        for(int i=!layout&&mode==Mode.LARGE?1:0;i<labels.length;i++){
            int next=i;
            Button option=button(labels[i],R.drawable.ic_options,()->{
                if(layout)resultView=next;
                else resultSort=next;
                rebuildDisplay();files.setSelection(0);options.dismiss();if(secondary==options)secondary=null;
            });
            option.setSelected(i==(layout?resultView:selectedResultSort()));
            option.setContentDescription(labels[i]+(option.isSelected()?", current":""));
            options.content.addView(option,new LinearLayout.LayoutParams(-1,-2));
        }
        options.action("Done",false,false,null);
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
            setStatus("Save up to "+CleanerReviewState.MAX_MARKS+" choices.");return;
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
            }catch(Exception failed){problem="Couldn’t save the review. Scan again if files changed.";}
            String error=problem;
            ui.post(()->{
                if(closed)return;
                savedBusy=false;hasSavedReview=CleanerReviewState.exists(activity,duplicateEntryPoint);
                updateChoices();
                if(revision==sourceRevision)setStatus(error==null?"Review saved. Resume will scan again.":error);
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
                if(!validSavedReview(saved)){updateChoices();setStatus("Saved storage or folder is unavailable.");return;}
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
                if(selectedFiles.size()==CleanerReviewState.MAX_MARKS){setStatus("Select up to "+CleanerReviewState.MAX_MARKS+" files at a time.");return;}
                selectedFiles.add(path);
            }
            duplicateChoicesChanged();
        }
    }

    private String deletionReceipt="";
    private void reviewOrdinarySelection(List<Row> selection){
        if(closed||scanning||deleting||secondary!=null||selection.isEmpty()
                ||selection.size()>CleanerReviewState.MAX_MARKS||FileOperationService.getState().running)return;
        if(android.os.Build.VERSION.SDK_INT<=29&&activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED){
            setStatus("Allow storage changes, then review deletion again.");
            activity.requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE},33);return;
        }
        List<FileEntry> entries=new ArrayList<>(selection.size());
        for(Row row:selection){if(!rows.contains(row)||!canRemove(row))return;entries.add(row.entry);}
        AppSheet confirm=new AppSheet(activity,"Delete "+fileCount(entries.size())+"?");
        secondary=confirm;
        java.util.concurrent.atomic.AtomicReference<Future<?>> pending=new java.util.concurrent.atomic.AtomicReference<>();
        confirm.setOnDismissListener(ignored->{
            if(secondary==confirm)secondary=null;
            Future<?> check=pending.getAndSet(null);if(check!=null)check.cancel(true);
        });
        for(int i=0;i<Math.min(entries.size(),5);i++){
            TextView path=confirm.text(ZipDirectory.safeLabel(entries.get(i).path()),13,confirm.theme.ink);
            path.setTextIsSelectable(true);confirm.content.addView(path);
        }
        if(entries.size()>5)confirm.content.addView(confirm.text("+"+number(entries.size()-5)+" more",13,confirm.theme.muted));
        TextView notice=confirm.text("Checking files…",13,confirm.theme.muted);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        confirm.content.addView(notice);
        confirm.action("Cancel",false,false,null);
        Button remove=confirm.action("Delete permanently",true,true,null);
        remove.setEnabled(false);
        int generation=revision;String folder=scope;List<String> exclusions=excluded;
        confirm.show();
        pending.set(worker.submit(()->{
            FileClipboard.Snapshot prepared=null;
            try{prepared=CleanerRemoval.prepare(activity,entries,roots.keySet(),folder,exclusions);}catch(Exception stale){}
            FileClipboard.Snapshot verified=prepared;
            ui.post(()->{
                if(closed||revision!=generation||secondary!=confirm)return;
                notice.setText(verified==null?"A file changed or is unavailable. Scan again."
                        :"These files will be permanently deleted, not moved to Trash.");
                if(verified==null)return;
                remove.setEnabled(true);
                remove.setOnClickListener(view->{
                    if(closed||revision!=generation||secondary!=confirm||deleting)return;
                    try{
                        FileOperationService.delete(activity,verified);
                        deleting=true;
                        trackDelete();
                        confirm.dismiss();setStatus("Deleting files…");updateChoices();
                    }catch(IOException unavailable){notice.setText(unavailable.getMessage());}
                });
            });
        }));
    }

    private void trackDelete(){
        deletionListener=state->{
            if(!deleting||state.running)return;
            if(deletionListener!=null){FileOperationService.removeListener(deletionListener);deletionListener=null;}
            deleting=false;
            deletionReceipt=state.error==null||state.error.isEmpty()
                    ?"Deleted "+fileCount(state.completed)+".":state.error;
            startScan();
            if(!scanning){setStatus(withDeletionReceipt(""));updateChoices();}
        };
        FileOperationService.addListener(deletionListener);
    }

    private void chooseScanType(){
        if(scanning||deleting||savedBusy||closed||secondary!=null)return;
        AppSheet types=new AppSheet(activity,"Scan type");
        secondary=types;types.setOnDismissListener(ignored->{if(secondary==types)secondary=null;});
        addMode(types,Mode.TEMP_CACHE);
        addMode(types,Mode.THUMBNAILS);
        addMode(types,Mode.DUPLICATES);
        for(Mode option:new Mode[]{Mode.LARGE,Mode.DOWNLOADS,Mode.SCREENSHOTS,Mode.SOCIAL,Mode.BACKUPS,Mode.ARCHIVES,Mode.CUSTOM})
            addMode(types,option);
        section(types,"Cache");
        optionCard(types,"Anything thumbnail cache","Clear previews Anything can rebuild. Your files stay put.",
                R.drawable.ic_cleaner,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();reviewCache();});
        optionCard(types,"Android storage settings","Manage other apps’ cache through Android. Don’t choose Clear storage to clear cache.",
                R.drawable.ic_options,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();openStorageSettings();});
        optionCard(types,"Popular app cleanup guide","Storage controls for social, messaging, streaming and cloud apps.",
                R.drawable.ic_photo,false,()->{if(secondary!=types)return;secondary=null;types.dismiss();socialGuide();});
        types.show();
    }

    private void socialGuide(){
        if(closed||secondary!=null)return;
        AppSheet guide=new AppSheet(activity,"Popular app cleanup");
        secondary=guide;guide.setOnDismissListener(ignored->{if(secondary==guide)secondary=null;});
        guide.content.addView(guide.text("App media can include chat attachments, drafts, and the only copy of a photo. Review it before moving anything.",14,guide.theme.ink));
        guideEntry(guide,"WhatsApp","Settings › Storage and data › Manage storage. Review by chat. Keep a separate copy of anything important first.");
        guideEntry(guide,"Telegram","Settings › Data and Storage › Storage Usage. Clear Telegram’s cache here, not exported files or drafts.");
        guideEntry(guide,"Snapchat","Settings › App & Privacy › My Privacy & Data › Manage My Data › Clear Data › Clear Cache. Use Clear Cache, not Android’s Clear storage.");
        guideEntry(guide,"TikTok","Keep drafts out of cleanup. Drafts can disappear after reinstalling the app or switching devices. Use Android’s Clear cache control if available.");
        guideEntry(guide,"Facebook","Android app settings › Storage › Clear cache. This is different from clearing account data, drafts or saved media.","com.facebook.katana");
        guideEntry(guide,"Messenger","Use Android’s Clear cache. Avoid deleting chats or attachments unless you intend to remove conversation content.","com.facebook.orca");
        guideEntry(guide,"Instagram","Use Android’s Clear cache. Keep post and Reel drafts; don’t uninstall or clear app storage as a cleanup step.","com.instagram.android");
        guideEntry(guide,"Signal","Profile › Data and Storage › Manage storage › Review storage. Save important attachments before removing them. This is message content, not cache.");
        guideEntry(guide,"Discord","Use Android’s Clear cache if available. Don’t clear app storage to reclaim temporary space.","com.discord");
        guideEntry(guide,"YouTube","You › Downloads › video menu › Delete from downloads. This removes an offline copy, not a video you uploaded.","com.google.android.youtube");
        guideEntry(guide,"Spotify","Settings and privacy › Data-saving and offline › Storage › Clear cache. Remove offline downloads separately only if you don’t need them offline.");
        guideEntry(guide,"Netflix","Downloads › select a download › Delete Download. This removes the offline copy.");
        guideEntry(guide,"Google Photos","Profile › Free up space on this device removes device copies Google Photos has backed up. It isn’t the same as Delete.");
        guideEntry(guide,"Google Drive","In Drive, review Offline. After changes finish syncing, turn off offline availability for files you no longer need offline. Don’t use Move to Trash to free device space.");
        guideEntry(guide,"Chrome","More › Delete browsing data › More options. Select Cached images and files only if you want to keep cookies, history and saved data.");
        guide.action("Done",true,false,null);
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
                Button settings=button("Open "+title+" app settings",R.drawable.ic_options,()->{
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
            setStatus("Open Settings › Storage to manage cache.");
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
        optionCard(types,option.label,option.hint,option.icon,option==mode,()->{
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
        card.setContentDescription(title+". "+note+(current?" Current scan type.":""));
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
        AppSheet filters=new AppSheet(activity,"Cleaner filters");
        secondary=filters;filters.setOnDismissListener(ignored->{if(secondary==filters)secondary=null;});
        Spinner ages=choice(filters,"Minimum age",new String[]{"Any age","7 days","30 days","90 days","1 year"},age);
        Spinner sizes=choice(filters,"Minimum size",new String[]{"Any size","1 MiB","10 MiB","100 MiB","1 GiB"},size);
        EditText ext=field(filters,"File extensions","e.g. jpg, png, pdf",extensions,400,false);
        EditText excludedPaths=field(filters,"Exclude folders","One absolute folder path per line",
                android.text.TextUtils.join("\n",excluded),4096,true);
        excludedPaths.setEnabled(!roots.isEmpty());
        Button apply=filters.action("Apply filters",true,false,null);
        apply.setOnClickListener(view->{
            String types=ext.getText().toString().trim();
            if(!validExtensions(types)){ext.setError("Enter extensions separated by commas or semicolons.");return;}
            List<String> blocked=new ArrayList<>();
            for(String line:excludedPaths.getText().toString().split("[\r\n]")){
                if(line.trim().isEmpty())continue;
                String value=normalize(line.trim());
                if(!allowedScope(roots.keySet(),value)||roots.containsKey(value)
                        ||scope!=null&&(!isInside(value,scope)||scope.equals(value))){
                    excludedPaths.setError("Exclude a folder inside the current scan scope, not an entire storage volume.");return;
                }
                if(!blocked.contains(value)){
                    if(blocked.size()==24){excludedPaths.setError("Use up to 24 excluded folders.");return;}
                    blocked.add(value);
                }
            }
            age=ages.getSelectedItemPosition();size=sizes.getSelectedItemPosition();extensions=types;excluded=blocked;
            filters.dismiss();invalidate(readyMessage());
            updateChoices();
        });
        if(scope!=null)filters.action("Use all storage",false,false,()->{
            scope=null;excluded=Collections.emptyList();invalidate(readyMessage());updateChoices();filters.dismiss();
        });
        filters.action("Cancel",false,false,null);
        filters.show();
    }

    private void startScan(){startScan(null);}
    private void startScan(CleanerReviewState saved){startScan(saved,false);}
    private void startScan(CleanerReviewState saved,boolean forceDirect) {
        if(scanning||deleting||closed||scanner==null||roots.isEmpty()||scope!=null&&!allowedScope(roots.keySet(),scope))return;
        if(mode==Mode.CUSTOM&&extensions.isEmpty()){setStatus("Add file extensions in Filters.");chooseFilters();return;}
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
                            phase+(count>0?" · "+number(count)+" checked":""));});
                });
                Map<String,CleanerReviewState.Mark> marks=saved==null?Collections.emptyMap()
                        :validatedSavedMarks(request,result,saved,()->closed||revision!=ticket);
                ui.post(()->finish(ticket,result,saved,marks));
            }catch(Exception|OutOfMemoryError failure){
                ui.post(()->{if(!closed&&scanning&&revision==ticket){
                    scanning=false;task=null;
                    setStatus(withDeletionReceipt(scope==null?"Can’t read storage. Check file access or choose a folder."
                            :"Can’t read this folder. Check file access or choose another folder."));
                    updateChoices();
                }});
            }
        });
    }

    private void finish(int ticket,Result result,CleanerReviewState saved,Map<String,CleanerReviewState.Mark> marks) {
        if(closed||!scanning||revision!=ticket)return;
        scanning=false;task=null;hasResults=true;hasIndexedResults=result.indexed;
        rows=result.rows;
        duplicateReview.replace(result.duplicateGroups);
        if(saved!=null)applySavedReview(saved,marks);
        updateResultSearch();
        rebuildDisplay();
        if(!rows.isEmpty())files.setSelection(0);
        String summary;
        boolean partial=result.skipped>0||result.limited;
        if(mode==Mode.TEMP_CACHE){
            long bytes=0;int count=0;
            for(Row row:rows)if(row.suggestedReview){bytes=DuplicateReview.add(bytes,row.entry.size);count++;}
            summary=count==0?activity.getString(result.visited==0?R.string.cleaner_no_readable_items
                    :partial?R.string.cleaner_partial_no_likely_junk:R.string.cleaner_no_likely_junk)
                    :number(count)+(count==1?" file":" files")
                    +" · "+estimate(bytes);
        }else if(mode==Mode.DUPLICATES){
            final int groups=duplicateReview.groupCount();
            summary=rows.isEmpty()?activity.getString(partial?R.string.cleaner_partial_no_duplicates
                    :R.string.cleaner_complete_no_duplicates):groups==0?fileCount(rows.size())
                    :number(groups)+(groups==1?" group":" groups")+" · "+fileCount(rows.size());
        }else{
            summary=rows.isEmpty()?activity.getString(partial?R.string.cleaner_partial_no_matches
                    :R.string.cleaner_complete_no_matches):fileCount(rows.size());
        }
        if(mode==Mode.TEMP_CACHE&&rows.isEmpty())showReviewAlternatives(result);
        if(result.skipped>0)summary+=" · "+number(result.skipped)+" skipped";
        if(result.limited)summary+=". Scan stopped early.";
        if(result.indexed)summary+=" · "+activity.getString(R.string.cleaner_indexed_results);
        int wanted=0;
        if(saved!=null){
            for(CleanerReviewState.Mark mark:saved.marks)if(mark.selected)wanted++;
            int restored=mode==Mode.DUPLICATES?duplicateReview.selectedCount():selectedFiles.size();
            if(wanted!=restored)summary+=". "+number(wanted-restored)+" saved choices no longer match.";
        }
        setStatus(withDeletionReceipt(summary));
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
        String label=possible==0?next.label:activity.getString(R.string.cleaner_review_hint,next.label,number(possible));
        return button(label,next.icon,()->{select(next);startScan();});
    }

    private void toggleSelectedOnly(){
        onlySelected=!onlySelected;rebuildDisplay();updateDuplicateChoices();files.setSelection(0);
    }

    private static final class GridRow {
        final Row first,second;
        GridRow(Row first,Row second){this.first=first;this.second=second;}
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
        for(int i=0;i<items.size();i+=2)target.add(new GridRow(items.get(i),i+1<items.size()?items.get(i+1):null));
    }

    private boolean matchesResult(FileEntry entry){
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
        duplicateReview.replace(Collections.emptyList());adapter.notifyDataSetChanged();setStatus(message);
    }

    private void updateChoices() {
        pick.setEnabled(!scanning&&!deleting&&!savedBusy&&!roots.isEmpty());
        scanType.setText(mode.label);scanType.setSelected(true);
        android.graphics.drawable.Drawable glyph=activity.getDrawable(mode.icon);
        if(glyph!=null){glyph=glyph.mutate();glyph.setTint(sheet.theme.accent);glyph.setBounds(0,0,dp(17),dp(17));
            scanType.setCompoundDrawablesRelative(glyph,null,null,null);}
        scanType.setContentDescription("Scan type: "+mode.label);scanType.setEnabled(!scanning&&!deleting&&!savedBusy);
        scopeLabel.setText(scope!=null?scope:TextUtils.join(", ",roots.values()));
        scopeLabel.setVisibility(scope!=null||roots.size()>1?View.VISIBLE:View.GONE);
        scopeLabel.setTooltipText(scopeLabel.getText());
        pick.setTooltipText(scope!=null?scope:roots.isEmpty()?"Choose storage or folder":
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
        if(!scanning&&!deleting&&!hasResults&&mode==Mode.TEMP_CACHE)showReviewAlternatives(null);
    }

    private void updatePrimaryAction(int selected){
        boolean hasSelection=selected>0;
        run.setText(scanning?"Cancel scan":scope==null?"Scan storage":"Scan folder");
        run.setTooltipText(scanning?"Stop scanning":"Find files without changing them");
        sheet.actions.setVisibility(hasSelection?View.GONE:View.VISIBLE);
        run.setEnabled(!deleting&&!savedBusy&&(scanning||!roots.isEmpty()&&scanner!=null));
        duplicateFooter.setVisibility(hasSelection?View.VISIBLE:View.GONE);
        duplicateFooter.primary.setText(mode==Mode.DUPLICATES
                ?activity.getString(R.string.cleaner_review_cleanup):"Review deletion");
        duplicateFooter.primary.setEnabled(!deleting&&hasSelection
                &&selected<=(mode==Mode.DUPLICATES?DuplicateCleanupPreflight.MAX_PAIRS:CleanerReviewState.MAX_MARKS));
    }

    private String readyMessage(){
        if(roots.isEmpty())return "No storage access. Check Android file permissions.";
        return scanner==null?"Scanning isn’t available in this build.":"";
    }

    private void setStatus(String message){
        status.setText(message);
        status.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
    }

    private static String fileCount(int count){return number(count)+(count==1?" file":" files");}

    private void reviewCache(){
        if(closed||scanning||secondary!=null)return;
        AppSheet confirm=new AppSheet(activity,"Safe cleanup");
        secondary=confirm;
        confirm.setOnDismissListener(ignored->{if(secondary==confirm)secondary=null;});
        confirm.content.addView(confirm.text("Only thumbnail copies created by Anything can be cleared here. Original files, downloads, backups and other apps are untouched. Thumbnails regenerate when needed.",14,confirm.theme.ink));
        TextView result=confirm.text("Measuring thumbnail cache…",13,confirm.theme.muted);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        confirm.content.addView(result);
        confirm.action("Close",false,false,null);
        Button clear=confirm.action("Clear thumbnail cache",true,false,null);
        clear.setEnabled(false);
        worker.submit(()->{
            ThumbnailStore.CacheReview review=ThumbnailStore.reviewCache(activity);
            ui.post(()->{
                if(closed||secondary!=confirm)return;
                result.setText(review.entries.isEmpty()?(review.skipped==0?"No generated thumbnails to clear.":"Thumbnail cache could not be fully inspected."):
                        number(review.entries.size())+" generated thumbnails  ·  "+Formatter.formatShortFileSize(activity,review.bytes));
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
                                            Formatter.formatShortFileSize(activity,receipt.bytes)));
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
        duplicateActions.setVisibility(visible||selected>0?View.VISIBLE:View.GONE);
        selectExtras.setVisibility(visible?View.VISIBLE:View.GONE);
        clearExtras.setEnabled(selected>0&&!deleting);
        updatePrimaryAction(selected);
        shownSelection.setVisibility(selected>0?View.VISIBLE:View.GONE);
        updateResultSearch();
        if(!visible){
            shownSelection.setText(onlySelected?"Show all matches":"Show selected");
            long bytes=0;int hidden=0;
            for(Row row:rows)if(isMarked(row)){
                bytes=DuplicateReview.add(bytes,row.entry.size);
                if(!matchesResult(row.entry))hidden++;
            }
            selectionStatus.setText(selected==0?"":number(selected)+" selected · "+estimate(bytes)
                    +(hidden==0?"":" · "+number(hidden)+" hidden by filter"));
            return;
        }
        int extras=0,hidden=0;
        for(Row row:rows)if(row.review!=null){
            boolean matches=matchesResult(row.entry);
            if(row.review.isSelected(row.member)&&!matches)hidden++;
            if(!onlySelected&&matches&&row.review.eligible(row.member)&&!row.review.isSelected(row.member))extras++;
        }
        selectExtras.setText(resultQuery.isEmpty()?"Select extras":"Select matching extras");
        selectExtras.setEnabled(extras>0);
        clearExtras.setEnabled(selected>0);
        shownSelection.setText(onlySelected?"Show all matches":"Show selected");
        if(selected==0){
            selectionStatus.setText("");
            return;
        }
        String summary=activity.getResources().getQuantityString(R.plurals.cleaner_review_selected,
                selected,number(selected),estimate(duplicateReview.selectedBytes()));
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
                    int matched=0,skipped=0;
                    for(DuplicateCleanupPreflight.Check check:report.checks){
                        if(check.status==DuplicateCleanupPreflight.Status.MATCHED_AT_CHECK)matched++;
                        else skipped++;
                        int summary=check.status==DuplicateCleanupPreflight.Status.MATCHED_AT_CHECK?R.string.cleaner_review_match
                                :check.status==DuplicateCleanupPreflight.Status.STALE_OR_UNAVAILABLE?R.string.cleaner_review_changed
                                :check.status==DuplicateCleanupPreflight.Status.CONFLICTING_SELECTION?R.string.cleaner_review_conflict:R.string.cleaner_review_read_skip;
                        String eligiblePath=trash.eligiblePath(check.choice);
                        TextView name=cleanerReviewText(review,ZipDirectory.safeLabel(check.choice.target.entry.name),false);
                        name.setPadding(0,dp(DesignSystem.SPACE_LARGE_DP),0,0);
                        if(android.os.Build.VERSION.SDK_INT>=28)name.setAccessibilityHeading(true);
                        cleanerReviewText(review,activity.getString(summary),true);
                        cleanerReviewText(review,activity.getString(eligiblePath==null?R.string.cleaner_review_ineligible
                                :R.string.cleaner_review_eligible),true);
                        cleanerReviewText(review,activity.getString(R.string.cleaner_review_selected_path,ZipDirectory.safeLabel(
                                eligiblePath==null?check.choice.target.entry.path():eligiblePath)),true);
                        cleanerReviewText(review,activity.getString(R.string.cleaner_review_keeper_path,ZipDirectory.safeLabel(
                                check.choice.keeper.entry.path())),true);
                    }
                    String summary=activity.getString(R.string.cleaner_review_summary,number(matched),number(skipped));
                    message.setText(report.limitReached?activity.getString(R.string.ui_pair_lines,summary,
                            activity.getString(R.string.cleaner_review_read_limit)):summary);
                    if(!CleanerMediaTrash.available()){
                        cleanerReviewText(review,activity.getString(R.string.cleaner_review_old_android),true);
                    }else if(trash.supported==0){
                        cleanerReviewText(review,activity.getString(R.string.cleaner_review_no_eligible),true);
                    }else{
                        String notice=activity.getResources().getQuantityString(R.plurals.cleaner_review_trash_authorization,
                                trash.supported,number(trash.supported),number(trash.unavailable+skipped));
                        DesignSystem.ActionFooter footer=new DesignSystem.ActionFooter(activity,review.theme);
                        footer.summary.setText(notice);
                        if(activity instanceof MainActivity){
                            footer.primary.setText(R.string.cleaner_review_move);
                            footer.primary.setOnClickListener(view->beginDuplicateTrash(review,footer.summary,footer.primary,close,trash,canceled,verifying));
                        }else{
                            footer.primary.setVisibility(View.GONE);
                        }
                        review.fixedFooter(footer);
                    }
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
                                    receipt->finishDuplicateTrash(review,message,action,close,receipt));
                            close.setText(R.string.cleaner_review_close);
                            message.setText(R.string.cleaner_review_trash_requested);
                        }catch(Exception unavailable){
                            message.setText(unavailable instanceof IOException&&unavailable.getMessage()!=null
                                    ?unavailable.getMessage()+" "+activity.getString(R.string.cleaner_review_unchanged):activity.getString(R.string.cleaner_review_system_error));
                            allowCleanRecheck(review,action,canceled);
                        }
                    });
                }catch(Exception unavailable){ui.post(()->{
                    if(closed||secondary!=review)return;
                    message.setText(unavailable instanceof IOException&&unavailable.getMessage()!=null
                            ?unavailable.getMessage()+" "+activity.getString(R.string.cleaner_review_unchanged)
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
                                      CleanerMediaTrash.Receipt receipt){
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
        if(scanning)cancelScan(result);
        deletionReceipt=result;
        startScan();
        if(!scanning)setStatus(withDeletionReceipt(""));
    }

    private String estimate(long bytes){return Formatter.formatShortFileSize(activity,bytes);}

    private String groupEstimate(DuplicateReview.Group group){
        if(!group.complete)return number(group.visible.size())+" of "+number(group.proof.members.size())
                +" copies shown · selection unavailable";
        int count=group.eligibleCount(),selected=group.selectedCount();
        return count==0?"No eligible extras · keep at least one"
                :estimate(group.possibleBytes())+" possible · keep one"
                +(selected==0?"":" · "+number(selected)+" selected");
    }

    private void reviewGroup(DuplicateReview.Group group){
        if(closed||secondary!=null||!duplicateReview.matches(group))return;
        AppSheet details=new AppSheet(activity,group.label);
        secondary=details;details.setOnDismissListener(ignored->{if(secondary==details)secondary=null;});
        details.content.addView(details.text(number(group.proof.members.size())+" byte-for-byte copies",16,details.theme.ink));
        details.content.addView(details.text(groupEstimate(group),14,details.theme.ink));
        details.content.addView(details.text("Keep: "+group.keeper().entry.path(),13,details.theme.muted));
        details.content.addView(details.text("Selection marks files to review. It never changes them. Protected folders, backups and files with multiple hard links are not selected. Possible space is a logical estimate, not guaranteed disk savings.",13,details.theme.muted));
        details.action("Done",!group.complete||group.eligibleCount()==0,false,null);
        if(group.complete&&group.eligibleCount()>0)details.action("Select extras in group",true,false,()->{
            if(duplicateReview.matches(group)){
                if(resultQuery.isEmpty())group.selectExtras();
                else for(DuplicateFinder.Member member:group.visible)
                    if(matchesResult(member.entry)&&group.eligible(member)&&!group.isSelected(member))group.toggle(member);
                duplicateChoicesChanged();
            }
        });
        details.show();
    }

    private String duplicateReason(Row row){
        if(row.review==null)return row.reason;
        if(row.review.keeper()==row.member)
            return row.member==row.review.proof.keep?(row.suggestedKeep?row.reason:"Suggested copy to keep.")
                    :"You chose this copy to keep for this review.";
        if(row.member.role==DuplicateFinder.Role.BACKUP_FOLDER)return "Backup folder · excluded from selection.";
        if(row.member.role==DuplicateFinder.Role.BACKUP_FILE)return "Backup filename · excluded from selection.";
        if(row.member.protectedCopy)return "Protected folder · excluded from selection.";
        if(row.member.evidence.linkCount!=1)return "Multiple hard links · excluded from selection.";
        return row.suggestedKeep?"This was the scanner’s suggested keeper. You chose a different copy to keep.":row.reason;
    }

    private void review(Row row) {
        if(closed||secondary!=null)return;
        AppSheet details=new AppSheet(activity,"Review file");
        secondary=details;details.setOnDismissListener(ignored->{if(secondary==details)secondary=null;});
        TextView title=details.text(row.entry.name,17,details.theme.ink);title.setTextIsSelectable(true);
        details.content.addView(title);
        TextView path=details.text(row.entry.path(),13,details.theme.muted);path.setTextIsSelectable(true);
        path.setPadding(0,dp(5),0,dp(12));details.content.addView(path);
        details.content.addView(details.text(fileSize(row.entry)+"  ·  "+duplicateReason(row),14,details.theme.ink));
        if(row.group!=null)details.content.addView(details.text(row.group+" · Keep at least one verified copy. Nothing is changed here.",13,details.theme.muted));
        else details.content.addView(details.text(mode==Mode.BACKUPS
                ?"Review only · This may be the only recoverable copy. Confirm that another backup opens before deciding what to keep."
                :row.suggestedReview?"Likely junk · Check this file before removing it."
                :canRemove(row)?"Not counted as junk. Check this file before removing it."
                :"Review only · Not counted as possible savings.",13,details.theme.muted));
        DuplicateReview.Group group=row.review;
        if(group!=null&&group.complete&&group.keeper()!=row.member){
            Button keep=button("Keep this copy",R.drawable.ic_check,()->{
                if(duplicateReview.matches(group)&&group.chooseKeep(row.member)){
                    details.dismiss();duplicateChoicesChanged();
                }
            });
            details.content.addView(keep,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(group!=null&&group.eligible(row.member)){
            Button select=button(isMarked(row)?"Deselect copy":"Select for cleanup",R.drawable.ic_select,()->{
                details.dismiss();toggleReviewSelection(row);
            });
            details.content.addView(select,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(canPreview(row)){
            Button show=button("Preview file",R.drawable.ic_preview_focus,()->openPreview(row,details));
            details.content.addView(show,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(canRemove(row)){
            Button remove=button("Delete file",R.drawable.ic_delete,()->{
                details.dismiss();if(secondary==details)secondary=null;
                reviewOrdinarySelection(Collections.singletonList(row));
            });
            details.content.addView(remove,new LinearLayout.LayoutParams(-1,dp(48)));
        }
        if(reveal!=null){
            details.action("Done",false,false,null);
            details.action("Show in Files",true,false,()->{
                if(mode==Mode.BACKUPS){
                    if(secondary==details)secondary=null;
                    reviewBackupLocation(row);
                }else{
                    sheet.dismiss();reveal.accept(row.entry.path());
                }
            });
        }else details.action("Done",true,false,null);
        details.show();
    }

    private void reviewBackupLocation(Row row){
        AppSheet confirm=new AppSheet(activity,"Review backup in Files");
        secondary=confirm;confirm.setOnDismissListener(ignored->{if(secondary==confirm)secondary=null;});
        confirm.content.addView(confirm.text("This file may be your only recoverable copy. Opening its folder will not change it.",14,confirm.theme.ink));
        confirm.action("Stay in Cleaner",false,false,null);
        confirm.action("Open folder",true,false,()->{sheet.dismiss();reveal.accept(row.entry.path());});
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
                        String note="File changed or can’t be read. Rescan this folder to preview it.";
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
            image.setOnClickListener(previewable?v->openPreview(item,null):null);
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
                row.setMinimumHeight(dp(60));row.setPadding(dp(6),dp(5),dp(6),dp(5));
                ImageView icon=new ImageView(activity);icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                icon.setPadding(dp(4),dp(4),dp(4),dp(4));
                icon.setBackground(AppSheet.shape(sheet.theme.selected,dp(12)));
                icon.setClipToOutline(true);
                row.addView(icon,new LinearLayout.LayoutParams(dp(48),dp(48)));
                LinearLayout labels=new LinearLayout(activity);labels.setOrientation(LinearLayout.VERTICAL);
                labels.setPaddingRelative(dp(8),0,0,0);
                LinearLayout heading=new LinearLayout(activity);
                heading.setGravity(Gravity.CENTER_VERTICAL);
                heading.setBaselineAligned(false);
                TextView size=sheet.text("",13,sheet.theme.glyphInk());
                size.setTag("cleanerFileSize");
                size.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                heading.addView(size,new LinearLayout.LayoutParams(-2,-2));
                TextView name=sheet.text("",14,sheet.theme.ink);
                name.setSingleLine(true);name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                heading.addView(name,new LinearLayout.LayoutParams(0,-2,1));
                labels.addView(heading,new LinearLayout.LayoutParams(-1,-2));
                for(int i=0;i<2;i++){
                    TextView label=sheet.text("",12,sheet.theme.muted);
                    label.setSingleLine(true);label.setEllipsize(TextUtils.TruncateAt.START);
                    if(i==1)label.setTag("cleanerFilePath");
                    labels.addView(label,new LinearLayout.LayoutParams(-1,-2));
                }
                row.addView(labels,new LinearLayout.LayoutParams(0,-2,1));
                CheckBox check=new CheckBox(activity);check.setFocusable(false);check.setFocusableInTouchMode(false);
                check.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                        new int[]{sheet.theme.accent,sheet.theme.muted}));
                row.addView(check,new LinearLayout.LayoutParams(dp(48),dp(48)));
                ImageButton preview=new ImageButton(activity);
                preview.setImageResource(R.drawable.ic_preview_focus);
                preview.setFocusable(false);preview.setFocusableInTouchMode(false);
                preview.setImageTintList(ColorStateList.valueOf(sheet.theme.accent));
                preview.setPadding(dp(13),dp(13),dp(13),dp(13));
                preview.setBackground(background(Color.TRANSPARENT));
                row.addView(preview,new LinearLayout.LayoutParams(dp(48),dp(48)));
            }
            Row entry=(Row)item;
            row.setMinimumHeight(dp(resultView==1?48:60));
            row.setPadding(dp(6),dp(resultView==1?2:5),dp(6),dp(resultView==1?2:5));
            ImageView glyph=(ImageView)row.getChildAt(0);
            bindThumbnail(glyph,entry,dp(40));
            LinearLayout labels=(LinearLayout)row.getChildAt(1);
            LinearLayout heading=(LinearLayout)labels.getChildAt(0);
            TextView size=(TextView)heading.getChildAt(0);
            TextView name=(TextView)heading.getChildAt(1);
            android.content.res.Configuration config=activity.getResources().getConfiguration();
            boolean stack=stackLargeResultCaption(config.screenWidthDp,config.fontScale);
            heading.setOrientation(stack?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
            heading.setGravity(stack?Gravity.START:Gravity.CENTER_VERTICAL);
            size.setText(fileSize(entry.entry));
            LinearLayout.LayoutParams nameLayout=new LinearLayout.LayoutParams(stack?-1:0,-2,stack?0:1);
            nameLayout.setMarginStart(stack?0:dp(8));
            name.setLayoutParams(nameLayout);
            name.setText(entry.entry.name);
            DuplicateReview.Group group=entry.review;
            boolean eligible=group!=null?group.eligible(entry.member):canRemove(entry);
            boolean selected=eligible&&isMarked(entry);
            String detail=entry.group==null?(entry.suggestedReview?"Likely junk  ·  ":"Review only  ·  ")+entry.reason
                    :entry.group+"  ·  "+(entry.suggestedKeep?"Suggested keep":"Other exact copy");
            if(group!=null)detail=duplicateCaption(entry,selected);
            TextView purpose=(TextView)labels.getChildAt(1);
            // The selected scan type already identifies ordinary rows. Keep the safety roles
            // on exact-copy rows, but do not repeat generic "Review only" on every file.
            boolean showPurpose=entry.group!=null;
            purpose.setText(showPurpose?detail:"");
            purpose.setVisibility(showPurpose?View.VISIBLE:View.GONE);
            TextView location=(TextView)labels.getChildAt(2);
            location.setText(entry.entry.parent);
            CheckBox check=(CheckBox)row.getChildAt(2);
            check.setChecked(selected);check.setVisibility(eligible?View.VISIBLE:View.GONE);
            check.setContentDescription((selected?"Deselect ":"Select ")+entry.entry.name+" for review");
            check.setEnabled(!deleting);
            check.setOnClickListener(v->toggleReviewSelection(entry));
            ImageButton show=(ImageButton)row.getChildAt(3);
            show.setVisibility(canPreview(entry)?View.VISIBLE:View.GONE);
            show.setContentDescription("Preview "+entry.entry.name);
            show.setTooltipText("Preview file");
            show.setOnClickListener(v->openPreview(entry,null));
            boolean first=position==0||!(display.get(position-1) instanceof Row);
            boolean last=position==display.size()-1||!(display.get(position+1) instanceof Row);
            GroupedSurface.bind(row,sheet.theme,(first?GroupedSurface.START:0)|(last?GroupedSurface.END:0),selected);
            return row;
        }

        private String duplicateCaption(Row row,boolean selected){
            DuplicateReview.Group group=row.review;
            if(group.keeper()==row.member)return row.member==group.proof.keep?"Suggested keep":"Keep for this review";
            if(row.member.role==DuplicateFinder.Role.BACKUP_FOLDER)return "Backup · not selected";
            if(row.member.role==DuplicateFinder.Role.BACKUP_FILE)return "Backup filename · not selected";
            if(row.member.protectedCopy)return "Protected · not selected";
            if(row.member.evidence.linkCount!=1)return "Multiple hard links · not selected";
            return selected?"Selected for review":"Other exact copy";
        }

        private View gridRow(GridRow pair,View recycled){
            LinearLayout band=(LinearLayout)recycled;
            if(band==null){
                band=new LinearLayout(activity);
                band.setPadding(dp(3),dp(2),dp(3),dp(2));band.setMinimumHeight(dp(128));
                for(int i=0;i<2;i++){
                    LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(0,-1,1);
                    if(i>0)cell.setMarginStart(dp(5));
                    band.addView(new GridCard(),cell);
                }
            }
            ((GridCard)band.getChildAt(0)).bind(pair.first);
            ((GridCard)band.getChildAt(1)).bind(pair.second);
            return band;
        }

        private final class GridCard extends LinearLayout {
            private final ImageView icon;
            private final TextView name,details,size,role;
            private final CheckBox select;
            private final ImageButton show;
            GridCard(){
                super(activity);
                setOrientation(VERTICAL);setPadding(dp(6),dp(4),dp(6),0);
                setGravity(Gravity.CENTER_HORIZONTAL);
                icon=new ImageView(activity);icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                icon.setBackground(AppSheet.shape(sheet.theme.selected,dp(12)));
                icon.setClipToOutline(true);
                addView(icon,new LinearLayout.LayoutParams(-1,dp(112)));
                size=sheet.text("",13,sheet.theme.glyphInk());
                size.setTag("cleanerFileSize");size.setGravity(Gravity.CENTER);
                size.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                addView(size,new LinearLayout.LayoutParams(-1,-2));
                name=sheet.text("",14,sheet.theme.ink);name.setMaxLines(2);name.setEllipsize(TextUtils.TruncateAt.END);
                name.setGravity(Gravity.CENTER);
                addView(name,new LinearLayout.LayoutParams(-1,-2));
                details=sheet.text("",12,sheet.theme.muted);details.setSingleLine(true);
                details.setTag("cleanerFilePath");
                details.setEllipsize(TextUtils.TruncateAt.START);
                details.setGravity(Gravity.CENTER);
                addView(details,new LinearLayout.LayoutParams(-1,-2));
                role=sheet.text("",12,sheet.theme.muted);role.setMaxLines(2);role.setGravity(Gravity.CENTER);
                addView(role,new LinearLayout.LayoutParams(-1,-2));
                LinearLayout actions=new LinearLayout(activity);actions.setGravity(Gravity.CENTER);
                select=new CheckBox(activity);
                select.setButtonTintList(new ColorStateList(new int[][]{new int[]{android.R.attr.state_checked},new int[]{}},
                        new int[]{sheet.theme.accent,sheet.theme.muted}));
                actions.addView(select,new LinearLayout.LayoutParams(dp(48),dp(48)));
                show=new ImageButton(activity);show.setImageResource(R.drawable.ic_preview_focus);
                show.setImageTintList(ColorStateList.valueOf(sheet.theme.accent));
                show.setPadding(dp(13),dp(13),dp(13),dp(13));show.setBackground(background(Color.TRANSPARENT));
                actions.addView(show,new LinearLayout.LayoutParams(dp(48),dp(48)));
                addView(actions,new LinearLayout.LayoutParams(-1,-2));
            }
            void bind(Row row){
                setVisibility(row==null?View.INVISIBLE:View.VISIBLE);
                bindThumbnail(icon,row,dp(112));
                if(row==null){setOnClickListener(null);setContentDescription(null);return;}
                name.setText(row.entry.name);
                size.setText(fileSize(row.entry));
                DuplicateReview.Group group=row.review;
                boolean eligible=group!=null?group.eligible(row.member):canRemove(row);
                boolean selected=eligible&&isMarked(row);
                details.setText(row.entry.parent);
                role.setText(group==null?"":duplicateCaption(row,selected));
                role.setVisibility(group==null?View.GONE:View.VISIBLE);
                select.setChecked(selected);select.setVisibility(eligible?View.VISIBLE:View.GONE);
                select.setEnabled(!deleting);
                select.setContentDescription((selected?"Deselect ":"Select ")+row.entry.name+" for review");
                select.setOnClickListener(v->toggleReviewSelection(row));
                show.setVisibility(canPreview(row)?View.VISIBLE:View.GONE);
                show.setTooltipText("Preview file");
                show.setContentDescription("Preview "+row.entry.name);
                show.setOnClickListener(v->openPreview(row,null));
                setFocusable(true);setOnClickListener(v->review(row));
                GroupedSurface.bind(this,sheet.theme,GroupedSurface.START|GroupedSurface.END,selected);
            }
        }

        private View groupHeader(DuplicateReview.Group group,View recycled){
            LinearLayout header=(LinearLayout)recycled;
            if(header==null){
                header=new LinearLayout(activity);header.setOrientation(LinearLayout.VERTICAL);
                header.setPadding(dp(9),dp(9),dp(9),dp(8));
                header.setBackground(AppSheet.shape(sheet.theme.chrome,dp(10)));
                TextView title=sheet.text("",14,sheet.theme.ink);
                title.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
                if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
                header.addView(title,new LinearLayout.LayoutParams(-1,-2));
                TextView bytes=sheet.text("",12,sheet.theme.muted);
                bytes.setPadding(0,dp(3),0,0);header.addView(bytes,new LinearLayout.LayoutParams(-1,-2));
            }
            int copies=group.proof.members.size();
            ((TextView)header.getChildAt(0)).setText(activity.getResources().getQuantityString(
                    R.plurals.cleaner_result_group_copies,copies,group.label,number(copies)));
            ((TextView)header.getChildAt(1)).setText(groupEstimate(group));
            return header;
        }
    }

    private EditText field(AppSheet panel,String title,String hint,String value,int cap,boolean multiline) {
        panel.content.addView(panel.text(title,13,panel.theme.muted));
        EditText input=new EditText(activity);input.setText(value);input.setTextSize(14);input.setHint(hint);
        input.setContentDescription(title);input.setSingleLine(!multiline);
        if(multiline){input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);input.setMaxLines(4);}
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(cap)});
        panel.content.addView(input,new LinearLayout.LayoutParams(-1,-2));
        return input;
    }
    private Spinner choice(AppSheet panel,String title,String[] values,int value) {
        panel.content.addView(panel.text(title,13,panel.theme.muted));
        Spinner control=new Spinner(activity);
        ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_dropdown_item,values);
        control.setAdapter(adapter);control.setSelection(value);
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
        Button button=new Button(activity);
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
        return new RippleDrawable(ColorStateList.valueOf(sheet.theme.line),AppSheet.shape(fill,dp(10)),null);
    }
    private int dp(int value){return sheet.dp(value);}
    private String fileSize(FileEntry entry){return entry.size<0?"Size unknown":Formatter.formatShortFileSize(activity,entry.size);}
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
