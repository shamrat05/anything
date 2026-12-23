package dev.fastsearch.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import dev.fastsearch.core.FileEntry;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

/** Opt-in popup content. Selected files are never exported to render or play here. */
// Created with the selected-file model and callbacks; never XML-inflated.
@android.annotation.SuppressLint("ViewConstructor")
final class QuickPreviewCard extends LinearLayout implements AutoCloseable {
    static final String PREFERENCE = "quickPreviewFileMenu";
    static final String SETTING = "Quick preview file menu";
    private final UiTheme theme;
    private final FileEntry entry;
    private final boolean root;
    private final Context app;
    private final ExecutorService worker;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final FrameLayout area;
    private final TextView status,title;
    private final ScrollView previewScroll,overflowScroll;
    private final ImageButton back,more;
    private final LinearLayout fallbacks;
    private final int previewHeight;
    private boolean overflow;
    private final FileViewerActivity.QuickKind format;
    private final Runnable prepareTimeout=this::mediaError;
    private Future<?> task;
    private ZoomPreviewView image;
    private View tableGrid;
    private FileViewerActivity.InlineImage pixels;
    private TextureView texture;
    private Surface surface;
    private FilePreviewPlayer player;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private int focusEpoch,mediaAttempt;
    private ImageButton play;
    private android.widget.ImageView poster;
    private boolean ready, started, preparing;
    private volatile boolean closed;
    private Consumer<ClipData> probeClipboard;
    /** Set when the card is only a preview area inside another view, with no title or commands. */
    private final boolean docked;
    private ThumbnailLoader thumbnails;

    static QuickPreviewCard docked(Context context,UiTheme theme,FileEntry entry,boolean root,ExecutorService worker,
                                   ThumbnailLoader thumbnails,int width,int height,Runnable previous,Runnable next){
        QuickPreviewCard card=new QuickPreviewCard(context,theme,entry,root,worker,null,null,null,null,null,
                width,height,null,previous,next);
        card.thumbnails=thumbnails;
        return card;
    }

    QuickPreviewCard(Context context,UiTheme theme,FileEntry entry,boolean root,ExecutorService worker,
                     Menu model,Consumer<String> action,FileActionCard standard,String pasteDestination,
                     Runnable confirmPaste,int width,int height,Runnable close,Runnable previous,Runnable next) {
        super(context);
        this.theme=theme;this.entry=entry;this.root=root;this.worker=worker;
        docked=standard==null;
        app=context.getApplicationContext();
        format=FileViewerActivity.quickKind(entry.name);
        setOrientation(VERTICAL);
        android.graphics.drawable.GradientDrawable frame=AppSheet.shape(theme.card,dp(24));
        if(!theme.expressive)frame.setStroke(dp(1),theme.line);
        setBackground(frame);
        setClipToOutline(true);
        setPaddingRelative(dp(12),dp(4),dp(12),dp(4));
        if(docked){setBackground(null);setPadding(0,0,0,0);}
        previewHeight=docked?height:Math.max(dp(76),Math.min(dp(format==FileViewerActivity.QuickKind.AUDIO?120:422),height-dp(126)));

        LinearLayout heading=row();
        back=icon(R.drawable.ic_back,context.getString(R.string.quick_preview_card_back_to_quick_preview),this::returnToPreview);
        back.setVisibility(GONE);
        heading.addView(back);
        title=label(entry.name,16,theme.ink);
        title.setMaxLines(2);title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        title.setTypeface(getResources().getFont(R.font.inter_semibold));
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        heading.addView(title,new LayoutParams(0,-2,1));
        heading.addView(icon(R.drawable.ic_close,context.getString(R.string.quick_preview_card_close_quick_preview),close));
        if(!docked){
            addView(heading,new LayoutParams(-1,dp(48)));
            copies(title,context.getString(R.string.quick_preview_file_name),()->entry.name,entry.path());
        }

        FrameLayout pages=new FrameLayout(context);
        LinearLayout document=new LinearLayout(context);
        document.setOrientation(VERTICAL);
        document.setGravity(docked?Gravity.TOP:Gravity.BOTTOM);

        area=new FrameLayout(context);
        area.setBackground(AppSheet.shape(theme.surface,dp(20)));
        area.setClipToOutline(true);
        if(docked)area.setMinimumHeight(previewHeight);
        boolean text=format==FileViewerActivity.QuickKind.TEXT||format==FileViewerActivity.QuickKind.TABLE
                ||format==FileViewerActivity.QuickKind.WORKSHEET;
        LayoutParams stage=new LayoutParams(-1,text||format==FileViewerActivity.QuickKind.UNSUPPORTED?-2:previewHeight);
        // In the sheet the preview takes whatever the facts leave, so no empty strip stays above it.
        if(!docked){stage.weight=1;stage.topMargin=dp(6);}
        document.addView(area,stage);
        status=label("",14,theme.muted);
        status.setTextIsSelectable(text);
        status.setPadding(dp(12),dp(12),dp(12),dp(12));
        status.setGravity(text?Gravity.TOP|Gravity.START:Gravity.CENTER);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        area.addView(status,new FrameLayout.LayoutParams(-1,text||format==FileViewerActivity.QuickKind.UNSUPPORTED?-2:-1));
        if (format==FileViewerActivity.QuickKind.TEXT) {
            android.content.SharedPreferences preferences=context.getSharedPreferences("ui",0);
            int initial=Math.max((int)TextZoomScroll.MIN_SP,Math.min((int)TextZoomScroll.MAX_SP,preferences.getInt("readerSize",16)));
            status.setTextSize(initial);
            final int[] readerSize={initial};
            previewScroll=new TextZoomScroll(context,initial,size->{
                readerSize[0]=size;
                status.setTextSize(size);
            },()->preferences.edit().putInt("readerSize",readerSize[0]).apply(),status);
        } else {
            previewScroll=new ScrollView(context);
        }
        previewScroll.setFillViewport(true);
        previewScroll.addView(document,new ScrollView.LayoutParams(-1,-2));

        fallbacks=row();
        fallbacks.setGravity(Gravity.CENTER);
        addTextAction(fallbacks,model,"Open",action);
        addTextAction(fallbacks,model,"Open with",action);
        fallbacks.setVisibility(GONE);
        document.addView(fallbacks,new LayoutParams(-1,-2));
        TextView meta=label(StorageMapView.typeLabel(context,entry)+"  ·  "+(entry.size<0?context.getString(R.string.quick_unavailable)
                :MainActivity.size(entry.size)),12,theme.muted);
        meta.setPaddingRelative(dp(6),dp(12),dp(6),dp(2));
        if(!docked)document.addView(meta,new LayoutParams(-1,-2));
        if(!docked&&!entry.parent.isEmpty()){
            TextView location=label(entry.path(),12,theme.muted);
            location.setPaddingRelative(dp(6),dp(1),dp(6),dp(8));
            android.graphics.drawable.Drawable mark=context.getDrawable(R.drawable.ic_copy).mutate();mark.setTint(theme.muted);mark.setBounds(0,0,dp(15),dp(15));
            location.setCompoundDrawablesRelative(null,null,mark,null);location.setCompoundDrawablePadding(dp(8));location.setMinHeight(dp(40));location.setGravity(Gravity.CENTER_VERTICAL);
            copies(location,context.getString(R.string.file_properties_ui_file_path),entry::path,entry.parent);
            document.addView(location,new LayoutParams(-1,-2));
        }

        QuickPreviewSwipe swipe=new QuickPreviewSwipe(context,previous,next,()->!closed&&!overflow
                &&(image==null||!image.isMagnified())
                &&(tableGrid==null||!tableGrid.canScrollHorizontally(-1)&&!tableGrid.canScrollHorizontally(1)),
                ()->!closed&&!overflow&&!status.hasSelection());
        swipe.addView(previewScroll,new FrameLayout.LayoutParams(-1,-1));
        pages.addView(swipe,new FrameLayout.LayoutParams(-1,-1));

        overflowScroll=docked?new ScrollView(context):new MenuDragScroll(context,standard::actionAt);
        overflowScroll.setBackgroundColor(theme.expressive?theme.card:theme.chrome);
        overflowScroll.setClickable(true); // Absorb empty-area taps rather than selecting the hidden preview.
        if(!docked)overflowScroll.addView(standard,new ScrollView.LayoutParams(-1,-2));
        overflowScroll.setVisibility(GONE);
        pages.addView(overflowScroll,new FrameLayout.LayoutParams(-1,-1));
        addView(pages,new LayoutParams(-1,0,1));

        if(docked){more=back;return;}
        LinearLayout commands=row();
        commands.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        int reserved = 1 + (confirmPaste!=null ? 1 : 0) + (hasAction(model,"Delete") ? 1 : 0);
        int optional = Math.max(0,(width-dp(24))/dp(48)-reserved);
        if(optional>0&&addAction(commands,model,R.drawable.ic_document,"Open",action))optional--;
        if(optional>0&&addAction(commands,model,R.drawable.ic_copy,"Copy",action))optional--;
        if(optional>0&&addAction(commands,model,R.drawable.ic_copy,"Copy to other pane",action))optional--;
        if(optional>0&&addAction(commands,model,R.drawable.ic_cut,"Move",action))optional--;
        if(optional>0&&addAction(commands,model,R.drawable.ic_cut,"Move to other pane",action))optional--;
        if(optional>0)addAction(commands,model,R.drawable.ic_share,"Share",action);
        if(confirmPaste!=null){
            ImageButton paste=icon(R.drawable.ic_paste,context.getString(R.string.quick_preview_card_paste_to, pasteDestination),confirmPaste);
            if(theme.expressive)IconShape.tonal(paste,theme,R.drawable.ic_paste);
            commands.addView(paste);
        }
        addAction(commands,model,R.drawable.ic_delete,"Delete",action);
        more=icon(R.drawable.ic_more_vertical,context.getString(R.string.quick_preview_card_show_all_file_actions),this::toggleActions);
        if(theme.expressive)IconShape.tonal(more,theme,R.drawable.ic_more_vertical);
        commands.addView(more);
        View separator=new View(context);separator.setBackgroundColor(theme.expressive?0:theme.line);
        separator.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(separator,new LayoutParams(-1,dp(1)));
        if(theme.expressive){
            // The actions share the whole width evenly and wear the shapes used everywhere else.
            commands.setGravity(Gravity.CENTER);
            for(int i=commands.getChildCount()-1;i>0;i--)commands.addView(new View(context),i,new LayoutParams(0,1,1));
            LayoutParams place=new LayoutParams(-1,dp(48));place.topMargin=dp(6);place.bottomMargin=dp(8);
            addView(commands,place);
        }else addView(commands,new LayoutParams(-1,dp(48)));

    }

    /** The list's own pictures stand in until the file is ready. */
    void setThumbnails(ThumbnailLoader loader){if(loader!=null)thumbnails=loader;}

    /** The words themselves copy: a tap takes this text, holding takes the longer one. */
    private void copies(TextView view,String label,java.util.function.Supplier<String> text,String held){
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),null,AppSheet.shape(Color.WHITE,dp(20))));
        view.setTooltipText(null);
        view.setOnClickListener(v->{if(!overflow)copy(label,text.get());});
        view.setOnLongClickListener(v->{if(!overflow)copy(getContext().getString(R.string.file_properties_ui_file_path),held);return true;});
    }
    boolean hasOverflow(){return overflow;}

    boolean returnToPreview(){
        if(!overflow)return false;
        toggleActions();
        return true;
    }

    private void toggleActions(){
        overflow=!overflow;
        // Leave the preview mounted so text scroll, zoom, and TextureView/player state survive.
        ((View)previewScroll.getParent()).setImportantForAccessibility(overflow?IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                :IMPORTANT_FOR_ACCESSIBILITY_YES);
        previewScroll.setDescendantFocusability(overflow?FOCUS_BLOCK_DESCENDANTS:FOCUS_AFTER_DESCENDANTS);
        overflowScroll.setVisibility(overflow?VISIBLE:GONE);
        back.setVisibility(overflow?VISIBLE:GONE);
        title.setText(overflow?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_file_actions):entry.name);
        String label=overflow?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_back_to_quick_preview):QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_show_all_file_actions);
        more.setContentDescription(label);more.setTooltipText(label);
        if(overflow){back.requestFocus();title.announceForAccessibility(getContext().getString(R.string.quick_preview_card_file_actions));}
        else more.requestFocus();
    }

    private void fallback(String message){
        status.setText(message);
        fallbacks.setVisibility(VISIBLE);
    }

    void start() {
        if(started||closed)return;
        started=true;
        switch(format) {
            case UNSUPPORTED:
                if(docked){showPoster();readOther();return;}
                fallback(QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_ui_preview_unavailable));
                return;
            case AUDIO: case VIDEO:
                if(!docked||format==FileViewerActivity.QuickKind.VIDEO)showPoster();
                showPlay();
                return;
            default:
                status.setText(R.string.ui_opening_quick_preview);
        }
        try {
            task=worker.submit(()->{
                Object value=null;
                try { value=docked&&format==FileViewerActivity.QuickKind.IMAGE?InlineFileFacts.moving(app,entry,root):null;
                    if(value==null)value=FileViewerActivity.readInline(app,entry,root,format); }
                catch(Exception|OutOfMemoryError|StackOverflowError unavailable) { /* Show a clean fallback. */ }
                if(value==null&&!closed)try{value=FileViewerActivity.readDetected(app,entry,root,format);}
                catch(Exception|OutOfMemoryError|StackOverflowError unavailable){/* Same fallback. */}
                Object result=value;
                if(closed||Thread.currentThread().isInterrupted()||!main.post(()->showResult(result)))discard(result);
            });
        }catch(RejectedExecutionException busy) {
            fallback(QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_ui_preview_busy_try_again));
        }
    }

    private void showResult(Object result) {
        if(closed){discard(result);return;}
        if(result instanceof android.graphics.drawable.Drawable){
            area.removeView(status);
            android.widget.ImageView moving=new android.widget.ImageView(getContext());
            moving.setImageDrawable((android.graphics.drawable.Drawable)result);
            moving.setContentDescription(entry.name);
            area.addView(moving,new FrameLayout.LayoutParams(-1,-1));
            if(result instanceof android.graphics.drawable.Animatable)((android.graphics.drawable.Animatable)result).start();
            return;
        }
        if(result instanceof FileViewerActivity.InlineImage) {
            pixels=(FileViewerActivity.InlineImage)result;
            area.removeView(status);
            image=new ZoomPreviewView(getContext());
            image.setContentDescription(format==FileViewerActivity.QuickKind.PDF?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_first_page):QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_image_preview));
            area.addView(image,new FrameLayout.LayoutParams(-1,-1));
            image.setImage(pixels.bitmap,pixels.orientation);
        } else if(result instanceof CsvPreview.Result||result instanceof OfficePreview.Worksheet){
            area.removeView(status);
            LinearLayout table=new LinearLayout(getContext());table.setOrientation(VERTICAL);
            String limits;
            if(result instanceof OfficePreview.Worksheet){
                OfficePreview.Worksheet worksheet=(OfficePreview.Worksheet)result;
                TextView sheet=label(worksheet.title(),13,theme.ink);
                sheet.setPadding(dp(8),dp(6),dp(8),dp(6));table.addView(sheet,new LayoutParams(-1,-2));
                tableGrid=CsvPreviewGrid.create(getContext(),theme,worksheet,true);
                boolean multiple=worksheet.names.size()>1;
                limits=getContext().getString(worksheet.limited
                        ?(multiple?R.string.quick_partial_multi:R.string.quick_partial)
                        :(multiple?R.string.quick_sheet_multi:R.string.quick_sheet));
            }else{
                CsvPreview.Result model=(CsvPreview.Result)result;
                tableGrid=CsvPreviewGrid.create(getContext(),theme,model,true);
                limits=model.limited?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_partial_table):"";
            }
            table.addView(tableGrid,new LayoutParams(-1,-2));
            if(!limits.isEmpty()){
                TextView caption=label(limits,12,theme.muted);
                caption.setPadding(dp(8),dp(6),dp(8),dp(6));
                table.addView(caption,new LayoutParams(-1,-2));
            }
            area.addView(table,new FrameLayout.LayoutParams(-1,-2));
        } else if(result instanceof String) {
            String text=(String)result;
            status.setGravity(Gravity.TOP|Gravity.START);
            FileViewerActivity.simpleTextLayout(status);
            status.setText(text.isEmpty()?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_this_file_is_empty):text);
        } else {
            fallback(QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_ui_couldn_t_read_this_file));
        }
    }

    /** The list thumbnail stands in for the first frame, cover or app icon until the file itself is ready. */
    private void showPoster(){
        if(thumbnails==null)return;
        poster=new android.widget.ImageView(getContext());
        poster.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        poster.setPadding(dp(8),dp(8),dp(8),dp(8));
        area.addView(poster,0,new FrameLayout.LayoutParams(-1,format==FileViewerActivity.QuickKind.UNSUPPORTED
                ?dp(96):-1,Gravity.TOP));
        thumbnails.bindPreview(poster,entry,previewHeight,root);
    }

    /** Formats without a viewer still say what is inside: archive contents, plain text or the file signature. */
    private void readOther(){
        status.setText(R.string.ui_opening_quick_preview);
        ((FrameLayout.LayoutParams)status.getLayoutParams()).topMargin=dp(100);
        try{
            task=worker.submit(()->{
                Object found=null;
                try{found=FileViewerActivity.readDetected(app,entry,root,format);}
                catch(Exception|OutOfMemoryError|StackOverflowError unavailable){/* The facts below still help. */}
                if(found!=null){
                    Object result=found;
                    if(closed||!main.post(()->{
                        if(poster!=null)poster.setVisibility(GONE);
                        ((FrameLayout.LayoutParams)status.getLayoutParams()).topMargin=0;
                        if(result instanceof String){status.setGravity(Gravity.TOP|Gravity.START);status.setTextIsSelectable(true);}
                        showResult(result);
                    }))discard(result);
                    return;
                }
                String text=null;
                try{text=InlineFileFacts.describe(app,entry,root);}
                catch(Exception|OutOfMemoryError unavailable){/* Message below. */}
                String shown=text;
                main.post(()->{
                    if(closed)return;
                    status.setText(shown==null?getContext().getString(R.string.quick_preview_card_ui_couldn_t_read_this_file):shown);
                });
            });
        }catch(RejectedExecutionException busy){
            fallback(getContext().getString(R.string.quick_preview_card_ui_preview_busy_try_again));
        }
    }

    private void showPlay() {
        status.setText("");
        play=icon(R.drawable.ic_play, QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_play_quick_preview), this::toggle);
        play.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),
                AppSheet.shape(theme.selected,dp(16)),null));
        area.addView(play,new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.CENTER));
    }

    private void toggle() {
        if(closed||preparing)return;
        if(player!=null&&ready) {
            try {
                if(player.isPlaying()){player.pause();abandonFocus();playState(false);}
                else beginPlayback();
            }catch(RuntimeException unavailable){mediaError();}
            return;
        }
        preparing=true;fallbacks.setVisibility(GONE);status.setVisibility(VISIBLE);
        play.setVisibility(View.INVISIBLE);
        status.setText(R.string.ui_preparing_playback);
        main.postDelayed(prepareTimeout,15000);
        if(format==FileViewerActivity.QuickKind.VIDEO) {
            texture=new TextureView(getContext());
            area.addView(texture,0,new FrameLayout.LayoutParams(-1,-1));
            texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                public void onSurfaceTextureAvailable(SurfaceTexture value,int width,int height) {
                    if(closed||!preparing)return;
                    surface=new Surface(value);
                    prepareMedia();
                }
                public void onSurfaceTextureSizeChanged(SurfaceTexture value,int width,int height){fitVideo(width,height);}
                public void onSurfaceTextureUpdated(SurfaceTexture value){}
                public boolean onSurfaceTextureDestroyed(SurfaceTexture value){
                    // Android is detaching this view. Removing it here re-enters
                    // TextureView.releaseSurfaceTexture and breaks dialog dismissal.
                    TextureView retiring=texture;
                    main.post(()->{
                        if(closed||texture!=retiring||retiring==null)return;
                        if(!isAttachedToWindow())close();
                        else if(!retiring.isAvailable()&&(preparing||ready))mediaError();
                    });
                    return true;
                }
            });
        } else prepareMedia();
    }

    private void prepareMedia() {
        int attempt=++mediaAttempt;
        try{
            task=worker.submit(()->{
                ParcelFileDescriptor source=null;
                try{source=SafeFileAccess.openPreview(app,entry.path(),root);}
                catch(Exception failure){ /* handled on the main thread */ }
                ParcelFileDescriptor opened=source;
                if(closed||Thread.currentThread().isInterrupted()||!main.post(()->attachMedia(opened,attempt)))closeFd(opened);
            });
        }catch(RejectedExecutionException busy){mediaError();}
    }

    private void attachMedia(ParcelFileDescriptor source,int attempt) {
        try(ParcelFileDescriptor media=source) {
            if(closed||!preparing||attempt!=mediaAttempt)return;
            if(media==null||media.getStatSize()<=0)throw new java.io.IOException("File no longer readable");
            boolean local=format==FileViewerActivity.QuickKind.VIDEO&&FilePreviewPlayer.useLocalPlayer(entry.name);
            FilePreviewPlayer value=new FilePreviewPlayer(getContext(),null,attributes(),new FilePreviewPlayer.Events(){
                public void prepared(FilePreviewPlayer owner){
                    if(closed||owner!=player)return;
                    ready=true;preparing=false;main.removeCallbacks(prepareTimeout);
                    status.setVisibility(GONE);
                    if(texture!=null)fitVideo(texture.getWidth(),texture.getHeight());
                    if(poster!=null&&texture!=null)poster.setVisibility(GONE);
                    showControls();
                    beginPlayback();
                }
                public void sizeChanged(FilePreviewPlayer owner,int width,int height){
                    if(owner==player&&texture!=null)fitVideo(texture.getWidth(),texture.getHeight());
                }
                public void failed(FilePreviewPlayer owner){if(owner==player)mediaError();}
                public void completed(FilePreviewPlayer owner){
                    if(owner==player){abandonFocus();playState(false);}
                }
                public void firstFrame(FilePreviewPlayer owner){}
                public void seekComplete(FilePreviewPlayer owner){}
            },local?media:null,media.getStatSize());
            player=value;
            if(surface!=null)value.setSurface(surface);
            value.setDataSource(media.getFileDescriptor());
            value.prepareAsync();
        }catch(Exception failure){if(!closed)mediaError();}
    }

    private AudioAttributes attributes() {
        return new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(format==FileViewerActivity.QuickKind.VIDEO
                        ?AudioAttributes.CONTENT_TYPE_MOVIE:AudioAttributes.CONTENT_TYPE_MUSIC).build();
    }

    private void beginPlayback() {
        if(closed||!ready||player==null)return;
        audio=app.getSystemService(AudioManager.class);
        if(audio==null)return;
        if(focus==null) {
            int wanted=++focusEpoch;
            focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes()).setOnAudioFocusChangeListener(change->{
                        if(change==AudioManager.AUDIOFOCUS_GAIN||closed||player==null||!ready||wanted!=focusEpoch)return;
                        try{player.pause();}catch(RuntimeException ignored){}
                        abandonFocus();playState(false);
                    },main).build();
        }
        if(audio.requestAudioFocus(focus)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            abandonFocus();
            status.setText(R.string.ui_audio_focus_unavailable_tap_play_to_try_again);
            status.setVisibility(VISIBLE);
            playState(false);
            return;
        }
        try{player.start();status.setVisibility(GONE);playState(true);}
        catch(RuntimeException failure){mediaError();}
    }

    private void fitVideo(int width,int height) {
        if(texture==null||player==null||!ready||width<=0||height<=0)return;
        int videoWidth=player.getVideoWidth(),videoHeight=player.getVideoHeight();
        if(videoWidth<=0||videoHeight<=0)return;
        float scale=filled?Math.max((float)width/videoWidth,(float)height/videoHeight):Math.min((float)width/videoWidth,(float)height/videoHeight);
        android.graphics.Matrix matrix=new android.graphics.Matrix();
        matrix.setScale(videoWidth*scale/width,videoHeight*scale/height,width*.5f,height*.5f);
        texture.setTransform(matrix);
    }

    private void playState(boolean playing) {
        if(play==null)return;
        String label=playing?QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_pause_quick_preview):QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_play_quick_preview);
        play.setContentDescription(label);play.setTooltipText(label);
        play.setImageResource(playing?R.drawable.ic_pause:R.drawable.ic_play);
        play.setLayoutParams(new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.CENTER));
        // The bar has its own key, so nothing stands in front of a playing video.
        play.setVisibility(playing||controls!=null?GONE:VISIBLE);
        if(controls!=null)controls.playing(playing);
    }

    private PreviewControls controls;
    private boolean filled;
    private void showControls(){
        if(controls!=null)area.removeView(controls);
        controls=new PreviewControls(getContext(),theme,player,texture!=null,this::toggle,texture==null?null:()->{
            filled=!filled;fitVideo(texture.getWidth(),texture.getHeight());return filled;
        });
        area.addView(controls,new FrameLayout.LayoutParams(-1,-1));
    }
    private void mediaError() {
        if(closed)return;
        if(task!=null)task.cancel(true);
        releaseMedia();
        if(play!=null){
            playState(false);
            play.setLayoutParams(new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.BOTTOM|Gravity.END));
        }
        fallback(QuickPreviewCard.this.getContext().getString(R.string.quick_preview_card_ui_playback_stopped_tap_play_to_retry_or_choose));
        status.setVisibility(VISIBLE);
    }

    private void releaseMedia() {
        mediaAttempt++;
        main.removeCallbacks(prepareTimeout);
        ready=false;preparing=false;
        if(controls!=null){controls.close();area.removeView(controls);controls=null;}
        FilePreviewPlayer value=player;player=null;
        if(value!=null){try{value.release();}catch(RuntimeException ignored){}}
        if(texture!=null){texture.setSurfaceTextureListener(null);area.removeView(texture);texture=null;}
        if(surface!=null){surface.release();surface=null;}
        abandonFocus();
    }

    private void abandonFocus() {
        AudioFocusRequest request=focus;focus=null;focusEpoch++;
        if(audio!=null&&request!=null)audio.abandonAudioFocusRequest(request);
    }

    @Override public void close() {
        if(closed)return;
        closed=true;
        if(poster!=null&&thumbnails!=null)thumbnails.clearBinding(poster);
        if(task!=null){task.cancel(true);task=null;}
        releaseMedia();
        // A detached draw may still use these pixels. Drop the references rather
        // than recycling a published bitmap while the renderer retires the frame.
        if(image!=null){image.setImage(null,1);image=null;}
        pixels=null;
    }

    void clipboardForProbe(Consumer<ClipData> clipboard) {
        if(BuildConfig.DEBUG)probeClipboard=clipboard;
    }

    private void copy(String label,String content) {
        if(closed||content.isEmpty())return;
        ClipData clip=ClipData.newPlainText(label,content);
        if(probeClipboard!=null){probeClipboard.accept(clip);return;}
        copyText(getContext(),label,content);
        TouchFeedback.play(this,TouchFeedback.Cue.DONE);
    }
    static void copyText(Context context,String label,String content){
        ClipboardManager clipboard=context.getSystemService(ClipboardManager.class);
        if(clipboard==null)return;
        clipboard.setPrimaryClip(ClipData.newPlainText(label,content));
        if(Build.VERSION.SDK_INT<33)android.widget.Toast.makeText(context,context.getString(R.string.quick_preview_card_copied, label),
                android.widget.Toast.LENGTH_SHORT).show();
    }

    private void addTextAction(LinearLayout row,Menu menu,String label,Consumer<String> run) {
        if(menu==null)return;
        for(int i=0;i<menu.size();i++){
            MenuItem item=menu.getItem(i);
            if(label.contentEquals(item.getTitle())&&item.isVisible()&&item.isEnabled())
                row.addView(copyButton(MenuLabels.display(getContext(),label).toString(),()->run.accept(label)),new LayoutParams(-2,-2));
        }
    }

    private MenuItem findAction(Menu menu,String label) {
        for(int i=0;i<menu.size();i++) {
            MenuItem item=menu.getItem(i);
            if(label.contentEquals(item.getTitle())&&item.isVisible())return item;
        }
        return null;
    }
    private boolean hasAction(Menu menu,String label) {return findAction(menu,label)!=null;}

    private boolean addAction(LinearLayout row,Menu menu,int resource,String label,Consumer<String> run) {
        MenuItem item=findAction(menu,label);
        if(item==null)return false;
        ImageButton button=icon(resource,MenuLabels.display(getContext(),label).toString(),()->run.accept(label));
        button.setEnabled(item.isEnabled());button.setAlpha(item.isEnabled()?1:.45f);
        if(resource==R.drawable.ic_delete)button.setImageTintList(ColorStateList.valueOf(theme.dark?0xFFFFA5A5:0xFF9C2424));
        if(theme.expressive)IconShape.tonal(button,theme,resource);
        row.addView(button);return true;
    }

    private LinearLayout row() {
        LinearLayout result=new LinearLayout(getContext());result.setGravity(Gravity.CENTER_VERTICAL);return result;
    }
    private TextView label(String value,int size,int color) {
        TextView result=new TextView(getContext());result.setText(value);result.setTextSize(size);result.setTextColor(color);
        result.setTypeface(getResources().getFont(R.font.inter));
        return result;
    }
    private ImageButton icon(int resource,String label,Runnable click) {
        ImageButton button=new ImageButton(getContext());
        button.setImageResource(resource);button.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        button.setContentDescription(label);button.setTooltipText(label);button.setPadding(dp(13),dp(13),dp(13),dp(13));
        button.setLayoutParams(new LayoutParams(dp(48),dp(48)));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),null,
                AppSheet.shape(Color.WHITE,dp(20))));
        button.setOnClickListener(v->{if(!closed)click.run();});return button;
    }
    private Button copyButton(String title,Runnable click) {
        Button button=new Controls.Key(getContext());
        button.setText(title);button.setAllCaps(false);button.setTextSize(12);button.setTextColor(theme.accent);
        button.setMinHeight(dp(48));button.setMinWidth(dp(48));button.setMinimumWidth(dp(48));
        button.setPadding(dp(12),dp(5),dp(12),dp(5));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.line),null,
                AppSheet.shape(Color.WHITE,dp(20))));
        button.setOnClickListener(v->click.run());return button;
    }
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private static void discard(Object result) {
        if(result instanceof FileViewerActivity.InlineImage)((FileViewerActivity.InlineImage)result).close();
    }
    private static void closeFd(ParcelFileDescriptor source) {
        if(source!=null)try{source.close();}catch(java.io.IOException ignored){}
    }
}
