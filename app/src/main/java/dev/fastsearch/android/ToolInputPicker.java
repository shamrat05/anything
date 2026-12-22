package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.system.Os;
import android.system.StructStat;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.HashSet;
import dev.fastsearch.core.FileEntry;
import dev.fastsearch.core.QueryException;
import dev.fastsearch.core.SearchQuery;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Private, read-only picker for individual local inputs. It cannot grant Android provider permissions. */
public final class ToolInputPicker extends Activity {
    static final int MAX_SELECTION=32;
    // Private parent request outcomes: this signal carries no Intent, URI, or permission.
    static final int REQUEST_ANDROID_FILES=Activity.RESULT_FIRST_USER;
    private static final String ANDROID_FILES="offerAndroidFiles";
    private static final int MAX_ROWS=700, MAX_EXAMINED=30_000, MAX_PATH=4096;
    private static final int MAX_INDEX_EXAMINED=350_000, WALK_ITEMS=6_000, WALK_FOLDERS=192;
    private static final long SEARCH_MILLIS=1_500, INDEX_VERIFY_MILLIS=600;
    private static final String PROFILE="profile",LIMIT="limit",START="start",PATHS="paths",IDENTITIES="identities";
    enum Profile {
        JPEG_PNG(R.string.picker_profile_jpeg_png,"jpg jpeg png"), SCAN_IMAGES(R.string.picker_profile_scan_images,"jpg jpeg png webp heic heif"),
        WAV(R.string.picker_profile_wav,"wav"),
        PHOTOS(R.string.picker_profile_photos,"jpg jpeg png webp gif bmp heic heif avif"),TORRENT(R.string.picker_profile_torrent,"torrent"),
        BACKUP(R.string.picker_profile_backup,"json txt"),PLAIN_TEXT(R.string.picker_profile_text,"txt"),
        AUDIO(R.string.picker_profile_audio,"aac m4a mp3 wav flac ogg opus amr aiff aif"),
        VIDEO(R.string.picker_profile_video,"mp4 m4v webm mkv mov avi 3gp"), PDF(R.string.picker_profile_pdf,"pdf"),
        ARCHIVE(R.string.picker_profile_archive,"zip jar cbz 7z rar tar gz bz2 xz"), TEXT(R.string.picker_profile_text,"txt md markdown json xml html css js ts java kt csv tsv"),
        STUDY(R.string.picker_profile_study,"pdf csv tsv txt md studybak"), STUDY_DELIMITED(R.string.picker_profile_study_delimited,"csv tsv"),
        CSV(R.string.picker_profile_csv,"csv"), TSV(R.string.picker_profile_tsv,"tsv"),
        STUDY_BACKUP(R.string.picker_profile_study_backup,"studybak"), ANY_FILE(R.string.picker_profile_any_file,"");
        final int label;
        final String extensions;
        Profile(int label,String extensions){this.label=label;this.extensions=" "+extensions+" ";}
        boolean matches(String name){
            if(name==null||name.isEmpty())return false;
            if(this==ANY_FILE)return true;
            if(this==SCAN_IMAGES)return name!=null && java.util.Arrays.asList("jpg","jpeg","png","webp","heic","heif").contains(name.substring(name.lastIndexOf('.')+1).toLowerCase(java.util.Locale.ROOT));
            int dot=name.lastIndexOf('.');
            return dot>0&&dot<name.length()-1&&extensions.contains(" "+name.substring(dot+1).toLowerCase(Locale.ROOT)+" ");
        }
    }
    /** A verified local pathname, not a grant. Re-open and verify again after any delayed reads. */
    static final class Selection {
        final String path,name,identity;
        private Selection(String path,String identity){this.path=path;this.name=new File(path).getName();this.identity=identity;}
        ParcelFileDescriptor open()throws Exception{
            ParcelFileDescriptor file=SafeFileAccess.openLocal(path);
            try{verify(file);return file;}catch(Exception changed){file.close();throw changed;}
        }
        void verify(ParcelFileDescriptor file)throws Exception{
            StructStat state=Os.fstat(file.getFileDescriptor());
            if(!identity.equals(RootFileProvider.identity(state)))
                throw new IOException("This file changed. Choose it again.");
        }
    }

    // Scanner selections still have bounded path and identity lengths. Other tools retain their existing cap.
    static int maxSelection(Profile profile){
        return profile==Profile.SCAN_IMAGES?ScanDocuments.MAX_PAGES:MAX_SELECTION;
    }

    static Intent pick(Context context,Profile profile,int limit,String startFolder){
        return pick(context,profile,limit,startFolder,false);
    }
    static Intent pick(Context context,Profile profile,int limit,String startFolder,boolean offerAndroidFiles){
        return new Intent(context,ToolInputPicker.class).putExtra(PROFILE,profile.name())
                .putExtra(LIMIT,Math.max(1,Math.min(limit,maxSelection(profile)))).putExtra(START,startFolder)
                .putExtra(ANDROID_FILES,offerAndroidFiles);
    }
    static boolean requestedAndroidFiles(int outcome,Intent data){
        return outcome==REQUEST_ANDROID_FILES&&data==null;
    }
    static List<Selection> readResult(Intent data,Profile profile,int limit)throws IOException{
        if(data==null)return Collections.emptyList();
        ArrayList<String> paths=data.getStringArrayListExtra(PATHS);
        ArrayList<String> identities=data.getStringArrayListExtra(IDENTITIES);
        return validate(paths,identities,profile,limit);
    }
    static List<Selection> validate(List<String> paths,List<String> identities,Profile profile,int limit)throws IOException{
        if(paths==null||identities==null||paths.size()!=identities.size()||paths.size()>Math.min(limit,maxSelection(profile)))
            throw new IOException("The selected files are unavailable. Choose them again.");
        ArrayList<Selection> selected=new ArrayList<>();
        java.util.HashSet<String> unique=new java.util.HashSet<>();
        for(int i=0;i<paths.size();i++){
            String path=paths.get(i),identity=identities.get(i);
            if(!returnablePath(path)||!profile.matches(new File(path).getName())||!unique.add(path)
                    ||identity==null||identity.length()>256||!identity.matches("[0-9:-]+"))
                throw new IOException("One of the selected files is not a supported local file.");
            selected.add(new Selection(path,identity));
        }
        return Collections.unmodifiableList(selected);
    }
    private static Intent result(Iterable<Selection> selected){
        ArrayList<String> paths=new ArrayList<>(),identities=new ArrayList<>();
        for(Selection item:selected){paths.add(item.path);identities.add(item.identity);}
        return new Intent().putStringArrayListExtra(PATHS,paths).putStringArrayListExtra(IDENTITIES,identities);
    }
    static boolean directSyntax(String path){
        return path!=null&&path.startsWith("/")&&path.length()<=MAX_PATH&&path.indexOf(0)<0
                && !path.contains("//")&&!path.endsWith("/")&&!path.contains("/../")&&!path.endsWith("/..")
                && !path.contains("/./")&&!path.endsWith("/.");
    }
    private static boolean returnablePath(String path){
        if(!directSyntax(path)||!path.startsWith("/storage/")||path.startsWith("/storage/self/"))return false;
        int slash=path.indexOf('/',9);
        if(slash<0)return false;
        if(path.startsWith("/storage/emulated/"))slash=path.indexOf('/',slash+1);
        return slash>0&&contained(path.substring(0,slash),path);
    }
    static boolean contained(String root,String path){
        if(!directSyntax(path)||root==null||!(path.equals(root)||path.startsWith(root+"/")))return false;
        String relative=path.substring(root.length());
        return !relative.equals("/Android/data")&&!relative.startsWith("/Android/data/")
                &&!relative.equals("/Android/obb")&&!relative.startsWith("/Android/obb/");
    }
    private static String canonical(File file){
        if(file==null)return "";
        try{return file.getCanonicalPath();}catch(IOException|SecurityException unreadable){return "";}
    }
    private static String primary(){return canonical(Environment.getExternalStorageDirectory());}
    private static Map<String,String> volumes(Context context){
        LinkedHashMap<String,String> roots=new LinkedHashMap<>();
        if(!primary().isEmpty())roots.put(primary(),context.getString(R.string.home_internal_storage));
        if(Build.VERSION.SDK_INT>=30){
            StorageManager storage=context.getSystemService(StorageManager.class);
            if(storage!=null)for(StorageVolume volume:storage.getStorageVolumes()){
                String path=canonical(volume.getDirectory());
                if(!path.isEmpty()&&!roots.containsKey(path)&&volume.isRemovable())roots.put(path,volume.getDescription(context));
            }
        }
        return roots;
    }
    static boolean offer(Context context,String path,Profile profile){
        if(!returnablePath(path)||!profile.matches(new File(path).getName()))return false;
        // Offer other /storage volumes without storage I/O during a long-press drag; capture re-checks the mounted roots.
        File primary=Environment.getExternalStorageDirectory();
        return contained(primary.getAbsolutePath(),path)||(path.startsWith("/storage/")&&!path.startsWith("/storage/emulated/")
                &&!path.startsWith("/storage/self/"));
    }
    static Selection capture(Context context,String path,Profile profile,String expected)throws Exception{
        if(!returnablePath(path)||!profile.matches(new File(path).getName())||rootFor(volumes(context),path)==null)
            throw new IOException(context.getString(R.string.picker_readable_file,context.getString(profile.label)));
        try(ParcelFileDescriptor descriptor=SafeFileAccess.openLocal(path)){
            String identity=RootFileProvider.identity(Os.fstat(descriptor.getFileDescriptor()));
            if(expected!=null&&!identity.equals(expected))throw new IOException("This file changed. Choose it again.");
            return new Selection(path,identity);
        }
    }
    private static String rootFor(Map<String,String> roots,String path){
        for(String root:roots.keySet())if(contained(root,path))return root;
        return null;
    }
    private static final class Row {
        final String path,label,detail; final boolean folder; final FileEntry entry;
        Row(String path,String label,boolean folder,String detail,FileEntry entry){
            this.path=path;this.label=label;this.folder=folder;this.detail=detail;this.entry=entry;
        }
        Row(String path,String label,boolean folder){this(path,label,folder,null);}
        Row(String path,String label,boolean folder,String detail){
            this(path,label,folder,detail,null);
        }
    }
    private String rowDetail(FileEntry entry,String place){
        if(entry.directory)return place;
        String when=entry.modified<=0?"":MainActivity.ago(this,entry.modified);
        StringBuilder text=new StringBuilder(MainActivity.size(Math.max(0,entry.size)));
        if(!when.isEmpty())text.append(" \u00b7 ").append(when);
        if(place!=null)text.append(" \u00b7 ").append(place.substring(place.lastIndexOf(" / ")<0?0:place.lastIndexOf(" / ")+3));
        return text.toString();
    }
    static String fileExtension(String name){
        int dot=name.lastIndexOf('.');
        return dot>0&&dot<name.length()-1?name.substring(dot+1).toLowerCase(Locale.ROOT):"";
    }
    private static boolean eligible(Map<String,String> roots,Profile profile,String fileType,FileEntry file){
        if(!profile.matches(file.name)||(!fileType.isEmpty()&&!fileType.equals(fileExtension(file.name))))return false;
        String path=file.path();
        return returnablePath(path)&&rootFor(roots,path)!=null;
    }
    private static boolean currentlyReadable(Map<String,String> roots,FileEntry entry){
        String path=entry.path();
        if(rootFor(roots,path)==null)return false;
        File file=new File(path);
        try{return Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS)
                &&Files.isReadable(file.toPath())&&path.equals(canonical(file));}
        catch(SecurityException blocked){return false;}
    }
    private static FileEntry stat(Path path)throws IOException{
        BasicFileAttributes info=Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if(!info.isRegularFile()&&!info.isDirectory())return null;
        return new FileEntry(path.toString(),info.isDirectory(),info.isDirectory()?-1:info.size(),
                info.lastModifiedTime().toMillis());
    }
    private static void checkCanceled()throws IOException{
        if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException();
    }
    private static ToolPickerResults folderResults(Map<String,String> roots,String folder,SearchQuery query,
            Profile profile,String fileType,ToolPickerResults.Sort ordering,long deadline)throws IOException{
        if(rootFor(roots,folder)==null||!folder.equals(canonical(new File(folder))))
            throw new IOException("That folder is not directly accessible.");
        ToolPickerResults.Collector matches=new ToolPickerResults.Collector(query,ordering,MAX_ROWS,true);
        int examined=0;boolean partial=false;
        try(DirectoryStream<Path> stream=Files.newDirectoryStream(new File(folder).toPath())){
            for(Path item:stream){
                checkCanceled();
                if(++examined>MAX_EXAMINED||SystemClock.elapsedRealtime()>=deadline){partial=true;break;}
                if(item.getFileName().toString().startsWith(".")||rootFor(roots,item.toString())==null)continue;
                FileEntry file;
                try{file=stat(item);}catch(IOException|SecurityException inaccessible){continue;}
                if(file!=null&&!file.hidden&&(file.directory||eligible(roots,profile,fileType,file)))matches.offer(file);
            }
        }catch(java.nio.file.DirectoryIteratorException failure){throw failure.getCause();}
        return matches.finish(partial,examined);
    }
    private static ToolPickerResults limitedSharedResults(Map<String,String> roots,String origin,SearchQuery query,
            Profile profile,String fileType,ToolPickerResults.Sort ordering,long deadline)throws IOException{
        ArrayDeque<String> pending=new ArrayDeque<>();
        HashSet<String> queued=new HashSet<>();
        if(rootFor(roots,origin)!=null){queued.add(origin);pending.add(origin);}
        for(String root:roots.keySet()){
            for(String label:new String[]{"Download","Pictures","DCIM","Documents","Movies","Music"}){
                String path=root+"/"+label;
                if(queued.size()<WALK_FOLDERS&&queued.add(path))pending.add(path);
            }
            if(queued.size()<WALK_FOLDERS&&queued.add(root))pending.add(root);
        }
        ToolPickerResults.Collector matches=new ToolPickerResults.Collector(query,ordering,MAX_ROWS,false);
        int examined=0;
        walk:while(!pending.isEmpty()){
            checkCanceled();
            if(SystemClock.elapsedRealtime()>=deadline)break;
            String path=pending.remove();
            if(!path.equals(canonical(new File(path))))continue;
            try(DirectoryStream<Path> stream=Files.newDirectoryStream(new File(path).toPath())){
                for(Path item:stream){
                    checkCanceled();
                    if(++examined>WALK_ITEMS||SystemClock.elapsedRealtime()>=deadline)break walk;
                    if(item.getFileName().toString().startsWith(".")||rootFor(roots,item.toString())==null)continue;
                    FileEntry file;
                    try{file=stat(item);}catch(IOException|SecurityException inaccessible){continue;}
                    if(file==null||file.hidden)continue;
                    if(file.directory){
                        if(queued.size()<WALK_FOLDERS&&queued.add(file.path()))pending.add(file.path());
                    }else if(eligible(roots,profile,fileType,file)&&Files.isReadable(item))matches.offer(file);
                }
            }catch(IOException|SecurityException|java.nio.file.DirectoryIteratorException inaccessible){
                if(inaccessible instanceof java.io.InterruptedIOException)throw (java.io.InterruptedIOException)inaccessible;
            }
        }
        return matches.finish(true,examined); // No cached indexed coverage: always disclose the bounded walk.
    }
    private static String describe(Map<String,String> roots,String path){
        String root=rootFor(roots,path);
        return root==null?"":roots.get(root)+(root.equals(path)?"":" / "+path.substring(root.length()+1));
    }

    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ThreadPoolExecutor thumbnails=new java.util.concurrent.ThreadPoolExecutor(
            1,1,10,java.util.concurrent.TimeUnit.SECONDS,new java.util.concurrent.ArrayBlockingQueue<>(12),
            new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    private final android.util.LruCache<String,Bitmap> thumbs=new android.util.LruCache<String,Bitmap>(3*1024*1024){
        @Override protected int sizeOf(String path,Bitmap image){return image.getAllocationByteCount();}
    };
    private final LinkedHashMap<String,Selection> selected=new LinkedHashMap<>();
    private final ArrayList<Row> visible=new ArrayList<>();
    private Future<?> loading;
    private UiTheme theme;
    private Profile profile;
    private int limit,revision;
    private Map<String,String> roots=Collections.emptyMap();
    private String folder,fileType="",lastQuery="";
    private boolean closed,navigating,picking,resetSearch,offerAndroidFiles,allStorage;
    private boolean matchCase,wholeWord,matchPath,regex,typos;
    private ToolPickerResults.Sort ordering=ToolPickerResults.Sort.NAME;
    private PathTrail breadcrumb;
    private LinearLayout places;
    private ThumbnailLoader pictures;
    private TextView status;
    private Button confirm,androidFiles;
    private android.widget.ImageButton filters,sort;
    private MenuDialog filterSheet;
    private android.app.AlertDialog optionsDialog;
    private EditText search;
    private Rows adapter;
    private final Runnable searchChanged=()->{
        if(folder==null&&search.getText().length()>0)allStorage=true;
        load(folder,false);
    };

    @Override protected void onCreate(Bundle saved){
        theme=UiTheme.apply(this);super.onCreate(saved);theme.bars(this);
        try{profile=Profile.valueOf(getIntent().getStringExtra(PROFILE));}
        catch(RuntimeException unknown){finish();return;}
        limit=Math.max(1,Math.min(getIntent().getIntExtra(LIMIT,1),maxSelection(profile)));
        offerAndroidFiles=getIntent().getBooleanExtra(ANDROID_FILES,false);
        android.content.SharedPreferences home=getSharedPreferences("ui",MODE_PRIVATE);
        matchCase=home.getBoolean("case",false);
        wholeWord=home.getBoolean("word",false);
        matchPath=home.getBoolean("path",false);
        regex=home.getBoolean("regex",false);
        typos=home.getBoolean("tolerateTypos",true);
        if(saved!=null){
            allStorage=saved.getBoolean("allStorage");fileType=saved.getString("fileType","");
            ordering=ToolPickerResults.Sort.values()[Math.max(0,Math.min(2,saved.getInt("ordering")))];
            matchCase=saved.getBoolean("matchCase",matchCase);wholeWord=saved.getBoolean("wholeWord",wholeWord);
            matchPath=saved.getBoolean("matchPath",matchPath);regex=saved.getBoolean("regex",regex);typos=saved.getBoolean("typos",typos);
        }
        setResult(RESULT_CANCELED);
        if(saved!=null)try{
            for(Selection item:readResult(saved.getParcelable("selection"),profile,limit))selected.put(item.path,item);
        }catch(IOException malformed){selected.clear();}
        build();
        if(saved!=null){resetSearch=true;search.setText(saved.getString("query",""));resetSearch=false;}
        String requested=saved==null?getIntent().getStringExtra(START):saved.getString("folder");
        io.submit(()->{
            Map<String,String> current=volumes(this);
            String start=null,fallback=primary();
            if(rootFor(current,requested)!=null)start=requested;
            if(start==null&&!fallback.isEmpty()){
                File downloads=new File(fallback,Environment.DIRECTORY_DOWNLOADS);
                start=downloads.isDirectory()?downloads.getPath():fallback;
            }
            final String destination=start;
            boolean indexed=FileIndex.hasAccess(this);
            runOnUiThread(()->{if(!closed){
                roots=current;
                // The newest files that fit are nearly always the ones wanted; a folder is one tap further.
                if(saved==null&&indexed&&(requested==null||profile!=Profile.ANY_FILE)){allStorage=true;ordering=ToolPickerResults.Sort.MODIFIED;}
                load(destination,saved==null);
            }});
        });
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);state.putString("folder",folder);state.putParcelable("selection",result(selected.values()));
        state.putString("query",search==null?"":search.getText().toString());state.putString("fileType",fileType);
        state.putBoolean("allStorage",allStorage);state.putInt("ordering",ordering.ordinal());
        state.putBoolean("matchCase",matchCase);state.putBoolean("wholeWord",wholeWord);state.putBoolean("matchPath",matchPath);
        state.putBoolean("regex",regex);state.putBoolean("typos",typos);
    }
    private void build(){
        ToolInputPickerLayout root=new ToolInputPickerLayout(this);root.setBackgroundColor(theme.surface);
        getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                |android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        if(Build.VERSION.SDK_INT>=30){
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view,insets)->{
                android.graphics.Insets safe=insets.getInsets(android.view.WindowInsets.Type.systemBars()
                        |android.view.WindowInsets.Type.displayCutout()|android.view.WindowInsets.Type.ime());
                view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
                return android.view.WindowInsets.CONSUMED;
            });
        } // On Android 8–10, the decor fits system bars and ADJUST_RESIZE handles the IME.
        LinearLayout panel=root.controls;
        ToolScreenStyle ui=new ToolScreenStyle(this,theme);
        LinearLayout header=new LinearLayout(this);header.setGravity(Gravity.CENTER_VERTICAL);header.setPadding(dp(6),0,dp(8),0);
        header.addView(ui.back(this::up),new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView title=ui.title(ToolInputPicker.this.getString(R.string.tool_input_picker_choose, getString(profile.label)),20);
        title.setMaxLines(2);title.setPaddingRelative(dp(8),0,dp(8),0);
        header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        sort=ui.icon(R.drawable.ic_sort,getString(R.string.tool_input_picker_sort),this::openSort);header.addView(sort,new LinearLayout.LayoutParams(dp(48),dp(48)));
        filters=ui.icon(R.drawable.ic_subtype,getString(R.string.tool_input_picker_filters),this::openFilters);header.addView(filters,new LinearLayout.LayoutParams(dp(48),dp(48)));
        header.setMinimumHeight(dp(56));panel.addView(header,new LinearLayout.LayoutParams(-1,-2));
        search=new EditText(this);search.setSingleLine();search.setTextColor(theme.ink);search.setHintTextColor(theme.muted);
        search.setHint(ToolInputPicker.this.getString(R.string.tool_input_picker_search_files));search.setTextSize(14);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(8192)});
        search.setOnEditorActionListener((view,action,event)->{
            if(action!=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH)return false;
            android.view.inputmethod.InputMethodManager manager=getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(manager!=null)manager.hideSoftInputFromWindow(search.getWindowToken(),0);
            searchChanged.run();return true;
        });search.setPaddingRelative(dp(18),0,dp(18),0);
        android.graphics.drawable.Drawable glass=getDrawable(R.drawable.ic_search).mutate();glass.setBounds(0,0,dp(20),dp(20));glass.setTint(theme.muted);
        search.setCompoundDrawablesRelative(glass,null,null,null);search.setCompoundDrawablePadding(dp(12));
        search.setBackground(AppSheet.shape(theme.expressive?theme.container:theme.card,dp(25)));
        LinearLayout.LayoutParams searchSize=new LinearLayout.LayoutParams(-1,dp(50));searchSize.setMargins(dp(12),0,dp(12),dp(5));panel.addView(search,searchSize);
        search.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){
                if(resetSearch)return;
                search.removeCallbacks(searchChanged);
                search.postDelayed(searchChanged,160);
            }
            public void afterTextChanged(Editable editable){}
        });
        android.widget.HorizontalScrollView strip=new android.widget.HorizontalScrollView(this);
        strip.setHorizontalScrollBarEnabled(false);strip.setClipToPadding(false);strip.setPadding(dp(12),dp(4),dp(12),dp(6));
        places=new LinearLayout(this);strip.addView(places);panel.addView(strip,new LinearLayout.LayoutParams(-1,-2));
        breadcrumb=new PathTrail(this,theme,path->{allStorage=false;load(path,true);},this::locations);
        LinearLayout.LayoutParams trail=new LinearLayout.LayoutParams(-1,dp(40));trail.setMarginStart(dp(8));panel.addView(breadcrumb,trail);
        ListView list=new ListView(this);GroupedSurface.list(list,theme);
        list.setPaddingRelative(dp(12),0,dp(12),0);list.setClipToPadding(false);
        list.setDivider(null);list.setSelector(new android.graphics.drawable.ColorDrawable(0));list.setClipToOutline(false);
        list.setBackground(null);
        pictures=new ThumbnailLoader(this);
        adapter=new Rows();list.setAdapter(adapter);list.setOnItemClickListener((parent,view,position,id)->choose(visible.get(position)));
        root.body.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        status=text("",13,theme.muted);status.setPaddingRelative(dp(14),dp(5),dp(14),dp(3));
        status.setMaxLines(2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.body.addView(status,new LinearLayout.LayoutParams(-1,-2));
        confirm=button(ToolInputPicker.this.getString(R.string.tool_input_picker_use_selection),this::confirmSelection);
        confirm.setId(R.id.tool_picker_confirm);
        confirm.setBackground(theme.primaryAction(dp(26)));confirm.setTextColor(theme.primaryInk());confirm.setTextSize(15);IconShape.springy(confirm);
        // One file needs no second tap: choosing it is the answer.
        if(limit==1)confirm.setVisibility(View.GONE);
        if(offerAndroidFiles){
            androidFiles=button(ToolInputPicker.this.getString(R.string.tool_input_picker_android_files),this::requestAndroidFiles);
            androidFiles.setId(R.id.tool_picker_android_files);
            androidFiles.setContentDescription(ToolInputPicker.this.getString(R.string.tool_input_picker_choose_from_android_files));
            androidFiles.setBackground(AppSheet.shape(theme.expressive?theme.container:theme.card,dp(26)));IconShape.springy(androidFiles);
        }
        root.addActions(confirm,androidFiles,theme.chrome);
        root.setFocusableInTouchMode(true);setContentView(root);root.requestFocus();root.requestApplyInsets();
        updateSelection();
    }
    private void requestAndroidFiles(){
        if(!offerAndroidFiles||picking||closed||isFinishing())return;
        if(selected.isEmpty()){handOff();return;}
        showOptions(new android.app.AlertDialog.Builder(this).setTitle(ToolInputPicker.this.getString(R.string.tool_input_picker_switch_to_android_files))
                .setMessage(ToolInputPicker.this.getString(R.string.tool_input_picker_your_current_selection_will_be_cleared_files_already))
                .setNegativeButton(ToolInputPicker.this.getString(R.string.tool_input_picker_keep_choosing),null).setPositiveButton(ToolInputPicker.this.getString(R.string.tool_input_picker_switch),(d,w)->handOff()));
    }
    private void handOff(){
        setResult(REQUEST_ANDROID_FILES);finish();
    }
    private void load(String next,boolean reset){
        if(closed||picking)return;
        search.removeCallbacks(searchChanged);
        if(reset){resetSearch=true;search.setText("");resetSearch=false;}
        int request=++revision;
        if(loading!=null)loading.cancel(true);
        thumbnails.getQueue().clear();thumbs.evictAll();
        folder=next;navigating=true;visible.clear();adapter.notifyDataSetChanged();
        syncControls();
        final boolean everywhere=allStorage;
        String root=rootFor(roots,next);
        if(!everywhere&&root==null){showLocations();return;}
        breadcrumb.setVisibility(everywhere?View.GONE:View.VISIBLE);
        if(!everywhere)breadcrumb.show(roots.get(root),root,next);
        final String queryText=search.getText().toString().trim();
        lastQuery=queryText;
        final ToolPickerResults.Sort order=ordering;
        final String extension=fileType;
        final Map<String,String> mounted=roots;
        SearchQuery.Options flags=new SearchQuery.Options();
        flags.matchCase=matchCase;flags.wholeWord=wholeWord;flags.matchPath=matchPath;flags.regex=regex;flags.tolerateTypos=typos;
        status.setText(everywhere?ToolInputPicker.this.getString(R.string.tool_input_picker_searching_shared_storage):ToolInputPicker.this.getString(R.string.tool_input_picker_opening_folder));
        loading=io.submit(()->{
            ToolPickerResults found=null;
            boolean limitedWalk=false;
            String issue=null;
            try{
                SearchQuery expression=SearchQuery.compile(queryText,flags);
                long deadline=SystemClock.elapsedRealtime()+SEARCH_MILLIS;
                if(!everywhere)found=folderResults(mounted,next,expression,profile,extension,order,deadline);
                else{
                    FileIndex index=FileIndex.get(getApplicationContext());
                    FileIndex.State indexState=index.getState();
                    if(FileIndex.hasAccess(this)&&!index.isRootEnabled()&&indexState.loaded&&!indexState.entries.isEmpty()){
                        found=ToolPickerResults.indexed(indexState.entries,row->eligible(mounted,profile,extension,row),
                                expression,order,MAX_ROWS,MAX_INDEX_EXAMINED,
                                ()->Thread.currentThread().isInterrupted()||SystemClock.elapsedRealtime()>=deadline);
                        long inspectDeadline=SystemClock.elapsedRealtime()+INDEX_VERIFY_MILLIS;
                        found=found.verified(entry->currentlyReadable(mounted,entry),
                                ()->Thread.currentThread().isInterrupted()||SystemClock.elapsedRealtime()>=inspectDeadline,indexState.scanning);
                    }else{
                        limitedWalk=true;
                        found=limitedSharedResults(mounted,next,expression,profile,extension,order,deadline);
                    }
                }
                checkCanceled();
            }catch(java.io.InterruptedIOException canceled){return;}
            catch(QueryException malformed){issue=FailureText.display(ToolInputPicker.this, malformed.getMessage());}
            catch(IOException|SecurityException unavailable){
                issue=offerAndroidFiles?ToolInputPicker.this.getString(R.string.picker_can_t_read_this_location_in_anything_try_android)
                        :ToolInputPicker.this.getString(R.string.picker_can_t_read_this_location_try_a_different_shared);
            }
            final ToolPickerResults answer=found;
            final String error=issue;
            final boolean limited=limitedWalk;
            runOnUiThread(()->{
                if(closed||revision!=request)return;
                navigating=false;
                if(answer==null){status.setText(error);return;}
                for(FileEntry entry:answer.rows)
                    visible.add(new Row(entry.path(),entry.name,entry.directory,rowDetail(entry,everywhere?describe(mounted,entry.parent):null),entry));
                adapter.notifyDataSetChanged();
                boolean hasFiles=false;
                for(Row row:visible)if(!row.folder){hasFiles=true;break;}
                String notice=limited&&!hasFiles?ToolInputPicker.this.getString(R.string.picker_limited_scan_of_readable_shared_folders_it_does_not)
                        :answer.partial&&!queryText.isEmpty()&&visible.size()>=100?(everywhere?ToolInputPicker.this.getString(R.string.picker_showing_some_shared_storage_matches_narrow_your_search):ToolInputPicker.this.getString(R.string.picker_showing_part_of_this_folder_narrow_your_search))
                        :"";
                if(answer.typos)notice=appendHint(notice,ToolInputPicker.this.getString(R.string.picker_showing_similar_names));
                if(!hasFiles){
                    if(visible.isEmpty())notice=appendHint(notice,queryText.isEmpty()?ToolInputPicker.this.getString(R.string.picker_no_compatible_files):ToolInputPicker.this.getString(R.string.picker_no_matching_files));
                    if(offerAndroidFiles)notice=appendHint(notice,ToolInputPicker.this.getString(R.string.picker_if_a_file_is_missing_choose_it_from_android));
                }
                status.setText(notice);
            });
        });
    }
    private static String appendHint(String prior,String detail){return prior.isEmpty()?detail:prior+" "+detail;}
    private void syncControls(){
        search.setHint(allStorage?ToolInputPicker.this.getString(R.string.tool_input_picker_search_shared_storage):ToolInputPicker.this.getString(R.string.tool_input_picker_search_this_folder));
        filters.setContentDescription(fileType.isEmpty()?ToolInputPicker.this.getString(R.string.tool_input_picker_search_filters):ToolInputPicker.this.getString(R.string.tool_input_picker_search_filters_2,fileType));
        filters.setSelected(!fileType.isEmpty());
        showPlaces();
        sort.setContentDescription(ToolInputPicker.this.getString(R.string.tool_input_picker_sort_2, getString(sortLabel(ordering))));
    }
    /** Places as chips; the first one is every file of this kind, the newest on top. */
    private void showPlaces(){
        places.removeAllViews();
        String home=primary();
        place(R.drawable.ic_history,getString(R.string.rail_recent),allStorage,()->{allStorage=true;ordering=ToolPickerResults.Sort.MODIFIED;load(folder,false);});
        if(roots.containsKey(home)){
            String[] folders={Environment.DIRECTORY_DOWNLOADS,Environment.DIRECTORY_DCIM,Environment.DIRECTORY_PICTURES,Environment.DIRECTORY_DOCUMENTS};
            int[] names={R.string.picker_downloads,R.string.picker_camera,R.string.picker_pictures,R.string.picker_documents},icons={R.drawable.ic_download,R.drawable.ic_type_photo,R.drawable.ic_photo,R.drawable.ic_document};
            for(int i=0;i<folders.length;i++){
                String path=home+"/"+folders[i];
                place(icons[i],getString(names[i]),!allStorage&&folder!=null&&(folder.equals(path)||folder.startsWith(path+"/")),()->{allStorage=false;load(path,true);});
            }
        }
        for(Map.Entry<String,String> volume:roots.entrySet())place(R.drawable.ic_widget_storage,volume.getValue(),!allStorage&&volume.getKey().equals(folder),
                ()->{allStorage=false;load(volume.getKey(),true);});
    }
    private void place(int icon,String name,boolean on,Runnable open){
        LinearLayout chip=new LinearLayout(this);chip.setGravity(Gravity.CENTER_VERTICAL);chip.setPaddingRelative(dp(6),0,dp(16),0);
        int tone=IconShape.tone(this,icon);
        chip.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(theme.line),
                AppSheet.shape(on?IconShape.container(theme,tone):theme.expressive?theme.container:theme.card,dp(22)),null));
        ImageView mark=new ImageView(this);mark.setImageDrawable(IconShape.of(this,theme,icon,32));mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        chip.addView(mark,new LinearLayout.LayoutParams(dp(32),dp(32)));
        TextView label=text(name,14,theme.ink);label.setTypeface(getResources().getFont(R.font.inter_medium));label.setPaddingRelative(dp(8),0,0,0);chip.addView(label);
        chip.setFocusable(true);chip.setSelected(on);chip.setContentDescription(name);IconShape.springy(chip);
        chip.setOnClickListener(view->{if(picking)return;TouchFeedback.play(view,TouchFeedback.Cue.TAP);open.run();});
        LinearLayout.LayoutParams at=new LinearLayout.LayoutParams(-2,dp(44));at.setMarginEnd(dp(8));places.addView(chip,at);
    }
    private static int sortLabel(ToolPickerResults.Sort option){
        switch(option){
            case MODIFIED: return R.string.picker_sort_modified;
            case LARGEST: return R.string.picker_sort_largest;
            default: return R.string.picker_sort_name;
        }
    }
    private void openSort(){
        if(picking||filterSheet!=null)return;
        android.view.Menu menu=theme.popup(this,sort).getMenu();
        for(ToolPickerResults.Sort option:ToolPickerResults.Sort.values())menu.add(sortLabel(option))
                .setCheckable(true).setChecked(option==ordering);
        showFilters(sort,menu,ToolInputPicker.this.getString(R.string.picker_sort),label->{
            for(ToolPickerResults.Sort option:ToolPickerResults.Sort.values())if(label.equals(getString(sortLabel(option)))){
                ordering=option;load(folder,false);break;
            }
        });
    }
    private void openFilters(){
        if(picking||filterSheet!=null)return;
        android.view.Menu menu=theme.popup(this,filters).getMenu();
        menu.add("Compatible file type");
        menu.add("Match case").setCheckable(true).setChecked(matchCase);
        menu.add("Whole words").setCheckable(true).setChecked(wholeWord);
        menu.add("Search file paths").setCheckable(true).setChecked(matchPath);
        menu.add("Regular expression").setCheckable(true).setChecked(regex);
        menu.add("Tolerate typos").setCheckable(true).setChecked(typos);
        if(!selected.isEmpty())menu.add("Review selected ("+selected.size()+")");
        showFilters(filters,menu,ToolInputPicker.this.getString(R.string.picker_search_filters),label->{
            switch(label){
                case "Compatible file type":openTypes();return;
                case "Match case":matchCase=!matchCase;break;
                case "Whole words":wholeWord=!wholeWord;break;
                case "Search file paths":matchPath=!matchPath;break;
                case "Regular expression":regex=!regex;break;
                case "Tolerate typos":typos=!typos;break;
                default:reviewSelected();return;
            }
            load(folder,false);
        });
    }
    private void showFilters(View anchor,android.view.Menu menu,String label,java.util.function.Consumer<String> choice){
        MenuDialog sheet=new MenuDialog(this,theme,anchor,menu,label,1,answer->{
            filterSheet=null;choice.accept(answer);
        });
        filterSheet=sheet;
        sheet.setOnDismissListener(dialog->{if(filterSheet==sheet)filterSheet=null;});
        sheet.show();
    }
    private void openTypes(){
        String includes=profile==Profile.ANY_FILE?"jpg jpeg png pdf docx xlsx pptx txt csv tsv mp4 m4a zip":
                profile.extensions.trim();
        String[] choices=("all "+includes).split(" ");
        String[] labels=new String[choices.length];int checked=0;
        labels[0]=ToolInputPicker.this.getString(R.string.picker_all_compatible_types);
        for(int i=1;i<choices.length;i++){
            labels[i]=choices[i].toUpperCase(Locale.ROOT);
            if(choices[i].equals(fileType))checked=i;
        }
        showOptions(new android.app.AlertDialog.Builder(this).setTitle(ToolInputPicker.this.getString(R.string.tool_input_picker_compatible_file_type))
                .setSingleChoiceItems(labels,checked,(dialog,which)->{
                    fileType=which==0?"":choices[which];dialog.dismiss();load(folder,false);
                }).setNegativeButton(ToolInputPicker.this.getString(R.string.tool_input_picker_cancel),null));
    }
    private void showOptions(android.app.AlertDialog.Builder builder){
        if(optionsDialog!=null||closed)return;
        android.app.AlertDialog dialog=builder.create();optionsDialog=dialog;
        dialog.setOnDismissListener(ignored->{if(optionsDialog==dialog)optionsDialog=null;});
        dialog.show();
    }
    private void reviewSelected(){
        ArrayList<Selection> shown=new ArrayList<>(selected.values());
        if(shown.isEmpty())return;
        String[] names=new String[shown.size()];boolean[] keep=new boolean[shown.size()];
        for(int i=0;i<shown.size();i++){
            Selection item=shown.get(i);
            names[i]=item.name+"\n"+describe(roots,new File(item.path).getParent());keep[i]=true;
        }
        showOptions(new android.app.AlertDialog.Builder(this).setTitle(ToolInputPicker.this.getString(R.string.tool_input_picker_review_selected_files))
                .setMultiChoiceItems(names,keep,(dialog,which,checked)->keep[which]=checked)
                .setNegativeButton(ToolInputPicker.this.getString(R.string.tool_input_picker_cancel),null).setPositiveButton(ToolInputPicker.this.getString(R.string.tool_input_picker_apply_selection),(dialog,which)->{
                    for(int i=0;i<keep.length;i++)if(!keep[i])selected.remove(shown.get(i).path);
                    updateSelection();
                }));
    }
    private void confirmSelection(){
        if(selected.isEmpty()||picking||closed)return;
        ArrayList<Selection> requested=new ArrayList<>(selected.values());
        picking=true;updateSelection();status.setText(R.string.ui_verifying_your_selection);
        io.submit(()->{
            ArrayList<Selection> accepted=new ArrayList<>();
            ArrayList<String> revoked=new ArrayList<>();
            for(Selection separate:requested){
                if(Thread.currentThread().isInterrupted())return;
                try{accepted.add(capture(this,separate.path,profile,separate.identity));}
                catch(Exception unavailable){revoked.add(separate.path);}
            }
            runOnUiThread(()->{
                if(closed||isFinishing())return;
                picking=false;
                if(revoked.isEmpty()){setResult(RESULT_OK,result(accepted));finish();return;}
                for(String file:revoked)selected.remove(file);
                updateSelection();
                status.setText(revoked.size()==1?ToolInputPicker.this.getString(R.string.tool_input_picker_one_selected_file_changed_or_is_no_longer)
                        :ToolInputPicker.this.getResources().getQuantityString(R.plurals.tool_input_picker_selected_files_changed_or_are_no_longer_readable, revoked.size(), revoked.size()));
            });
        });
    }
    private void showLocations(){
        folder=null;navigating=false;breadcrumb.setVisibility(View.GONE);showPlaces();
        for(Map.Entry<String,String> volume:roots.entrySet())visible.add(new Row(volume.getKey(),volume.getValue(),true));
        String primary=primary();
        if(roots.containsKey(primary)){
            visible.add(new Row(primary+"/"+Environment.DIRECTORY_DOWNLOADS,ToolInputPicker.this.getString(R.string.picker_downloads),true));
            visible.add(new Row(primary+"/"+Environment.DIRECTORY_PICTURES,ToolInputPicker.this.getString(R.string.picker_pictures),true));
            visible.add(new Row(primary+"/"+Environment.DIRECTORY_DCIM,ToolInputPicker.this.getString(R.string.picker_camera),true));
            visible.add(new Row(primary+"/"+Environment.DIRECTORY_DOCUMENTS,ToolInputPicker.this.getString(R.string.picker_documents),true));
        }
        adapter.notifyDataSetChanged();status.setText(visible.isEmpty()?ToolInputPicker.this.getString(R.string.tool_input_picker_no_shared_storage_is_available):ToolInputPicker.this.getString(R.string.tool_input_picker_choose_a_location));
    }
    private void locations(){allStorage=false;load(null,true);}
    private void up(){
        if(picking)return;
        if(allStorage){allStorage=false;load(folder,false);return;}
        if(folder==null){if(!picking)finish();return;}
        String root=rootFor(roots,folder);
        if(folder.equals(root)||root==null)locations();else load(new File(folder).getParent(),true);
    }
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed(){up();}
    private android.window.OnBackInvokedCallback back;
    @Override protected void onStart(){
        super.onStart();
        if(Build.VERSION.SDK_INT>=33){
            back=this::up;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back);
        }
    }
    @Override protected void onStop(){
        if(Build.VERSION.SDK_INT>=33&&back!=null){getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);back=null;}
        super.onStop();
    }
    private void choose(Row row){
        if(navigating||picking||closed)return;
        if(row.folder){allStorage=false;load(row.path,true);return;}
        if(selected.remove(row.path)!=null){updateSelection();status.setText("");return;}
        if(selected.size()>=limit&&limit>1){status.setText(R.string.ui_selection_limit_reached_remove_a_file_before_choosing_another);return;}
        picking=true;updateSelection();status.setText(R.string.ui_checking_this_file);
        io.submit(()->{
            Selection accepted=null;
            try{accepted=capture(this,row.path,profile,null);}catch(Exception rejected){/* Show one stable inline error. */}
            Selection answer=accepted;
            runOnUiThread(()->{
                if(closed)return;
                picking=false;
                if(answer==null)status.setText(offerAndroidFiles?ToolInputPicker.this.getString(R.string.tool_input_picker_can_t_read_this_file_choose_another_file)
                        :ToolInputPicker.this.getString(R.string.tool_input_picker_can_t_read_this_file_choose_another_file_2));
                else if(limit==1){TouchFeedback.play(confirm,TouchFeedback.Cue.DONE);setResult(RESULT_OK,result(Collections.singletonList(answer)));finish();return;}
                else{TouchFeedback.play(confirm,TouchFeedback.Cue.TAP);selected.put(answer.path,answer);status.setText("");}
                updateSelection();
                if(!search.getText().toString().trim().equals(lastQuery))load(folder,false);
            });
        });
    }
    private void updateSelection(){
        if(limit>1)confirm.setVisibility(selected.isEmpty()?View.GONE:View.VISIBLE);
        confirm.setEnabled(!picking&&!selected.isEmpty());confirm.setAlpha(confirm.isEnabled()?1f:.52f);
        if(androidFiles!=null)androidFiles.setEnabled(!picking);
        filters.setEnabled(!picking);sort.setEnabled(!picking);
        confirm.setText(selected.isEmpty()?(limit==1?ToolInputPicker.this.getString(R.string.tool_input_picker_use_file):ToolInputPicker.this.getString(R.string.tool_input_picker_use_selected_files))
                :selected.size()==1?ToolInputPicker.this.getString(R.string.tool_input_picker_use_1_file):ToolInputPicker.this.getResources().getQuantityString(R.plurals.tool_input_picker_use_files, selected.size(), selected.size()));
        adapter.notifyDataSetChanged();
    }
    @Override protected void onDestroy(){
        closed=true;if(search!=null)search.removeCallbacks(searchChanged);
        if(filterSheet!=null)filterSheet.dismiss();
        if(optionsDialog!=null)optionsDialog.dismiss();
        if(loading!=null)loading.cancel(true);
        if(pictures!=null)pictures.close();thumbnails.shutdownNow();thumbs.evictAll();io.shutdownNow();super.onDestroy();
    }
    private TextView text(String label,int size,int color){
        TextView view=new TextView(this);view.setText(label);view.setTextColor(color);view.setTextSize(size);
        view.setGravity(Gravity.CENTER_VERTICAL);return view;
    }
    private Button button(String label,Runnable action){
        Button view=new Button(this,null,android.R.attr.borderlessButtonStyle);view.setText(label);view.setTextColor(theme.ink);
        view.setTextSize(13);view.setAllCaps(false);view.setPaddingRelative(dp(7),0,dp(7),0);view.setOnClickListener(v->action.run());return view;
    }
    private int dp(float value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private void thumbnail(Row row,ImageView icon){
        Bitmap cached=thumbs.get(row.path);
        if(cached!=null){icon.setImageBitmap(cached);return;}
        int request=revision;
        // Hold only a weak reference to the visible row while scrolling.
        java.lang.ref.WeakReference<ImageView> target=new java.lang.ref.WeakReference<>(icon);
        try{thumbnails.execute(()->{
            Bitmap image=null;
            try(ParcelFileDescriptor file=SafeFileAccess.openLocal(row.path)){
                StructStat stat=Os.fstat(file.getFileDescriptor());
                if(stat.st_size>0&&stat.st_size<=20L*1024*1024){
                    BitmapFactory.Options options=new BitmapFactory.Options();
                    options.inJustDecodeBounds=true;
                    BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(),null,options);
                    if(options.outWidth>0&&options.outHeight>0&&(long)options.outWidth*options.outHeight<=120_000_000L){
                        options.inJustDecodeBounds=false;options.inSampleSize=1;
                        while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>128)options.inSampleSize*=2;
                        image=BitmapFactory.decodeFileDescriptor(file.getFileDescriptor(),null,options);
                    }
                }
            }catch(Exception|OutOfMemoryError unavailable){/* The labeled file icon remains when a preview cannot be decoded. */}
            if(image!=null){
                Bitmap ready=image;
                runOnUiThread(()->{
                    ImageView view=target.get();
                    if(closed||revision!=request){ready.recycle();return;}
                    thumbs.put(row.path,ready);
                    if(view!=null&&row.path.equals(view.getTag()))view.setImageBitmap(ready);
                });
            }
        });}catch(java.util.concurrent.RejectedExecutionException congested){/* Prefer scrolling to extra queued work. */}
    }
    private static final android.view.ViewOutlineProvider ROUND=new android.view.ViewOutlineProvider(){
        @Override public void getOutline(View view,android.graphics.Outline outline){
            outline.setRoundRect(0,0,view.getWidth(),view.getHeight(),14*view.getResources().getDisplayMetrics().density);
        }
    };
    private android.graphics.drawable.Drawable ring(){
        android.graphics.drawable.GradientDrawable ring=AppSheet.shape(0,dp(14));ring.setStroke(dp(2),theme.muted);return ring;
    }
    private final class Rows extends BaseAdapter {
        public int getCount(){return visible.size();}
        public Object getItem(int position){return visible.get(position);}
        public long getItemId(int position){return position;}
        public View getView(int position,View convert,ViewGroup parent){
            Row row=visible.get(position);
            boolean checked=selected.containsKey(row.path);
            LinearLayout view;ImageView icon;TextView label,path,indicator;
            if(convert==null){
                view=new LinearLayout(ToolInputPicker.this);view.setGravity(Gravity.CENTER_VERTICAL);
                view.setMinimumHeight(dp(64));view.setPaddingRelative(dp(10),dp(6),dp(14),dp(6));
                icon=new ImageView(ToolInputPicker.this);icon.setScaleType(ImageView.ScaleType.CENTER_CROP);icon.setClipToOutline(true);
                view.addView(icon,new LinearLayout.LayoutParams(dp(46),dp(46)));
                LinearLayout titles=new LinearLayout(ToolInputPicker.this);titles.setOrientation(LinearLayout.VERTICAL);titles.setPaddingRelative(dp(12),0,dp(8),0);
                label=text("",15,theme.ink);label.setTypeface(getResources().getFont(R.font.inter_medium));label.setSingleLine();label.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);titles.addView(label);
                path=text("",12,theme.muted);path.setSingleLine(true);path.setEllipsize(android.text.TextUtils.TruncateAt.END);path.setPadding(0,dp(3),0,0);titles.addView(path);
                view.addView(titles,new LinearLayout.LayoutParams(0,-2,1));
                indicator=text("",18,theme.primaryInk());indicator.setGravity(Gravity.CENTER);
                view.addView(indicator,new LinearLayout.LayoutParams(dp(28),dp(28)));
                view.setTag(new View[]{icon,label,path,indicator});
            }else view=(LinearLayout)convert;
            View[] parts=(View[])view.getTag();icon=(ImageView)parts[0];label=(TextView)parts[1];path=(TextView)parts[2];indicator=(TextView)parts[3];
            int category=row.folder||row.entry==null?2:FileTypes.category(row.entry);
            pictures.clearBinding(icon);icon.setImageTintList(null);icon.setBackground(null);icon.setOutlineProvider(null);
            int glyph=row.folder?R.drawable.ic_folder:FileTypes.icon(category,fileExtension(row.label));
            icon.setImageDrawable(IconShape.of(ToolInputPicker.this,theme,glyph,46));
            if(!row.folder&&row.entry!=null&&(category==6||category==7||fileExtension(row.label).equals("pdf"))){
                icon.setOutlineProvider(ROUND);
                pictures.bind(icon,row.entry,dp(46),false);
            }
            label.setText(row.label);path.setText(row.detail);path.setVisibility(row.detail==null?View.GONE:View.VISIBLE);
            indicator.setText(row.folder?"\u203a":checked?"\u2713":"");indicator.setTextColor(row.folder?theme.muted:theme.primaryInk());
            indicator.setBackground(row.folder||limit==1?null:checked?theme.primaryAction(dp(14)):ring());
            String spoken=row.detail==null?row.label:getString(R.string.picker_row_detail,row.label,row.detail);
            view.setContentDescription(row.folder?getString(R.string.picker_row_folder,spoken):checked?getString(R.string.picker_row_selected,spoken):spoken);
            view.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(theme.line),
                    checked?AppSheet.shape(theme.selected,dp(20)):null,AppSheet.shape(-1,dp(20))));
            view.setSelected(checked);return view;
        }
    }
}
