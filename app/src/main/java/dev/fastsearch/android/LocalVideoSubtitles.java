package dev.fastsearch.android;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** UI for user-picked local subtitle tracks; this class has no network or file-write path. */
final class LocalVideoSubtitles implements AutoCloseable {
    static final int PICK_SUBTITLE=8514;
    private static final int MAX_TRACKS=4,OFFSET_STEP=250;
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(1,1,20,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2),task->{Thread t=new Thread(task,"video-subtitle");t.setDaemon(true);return t;},
            new ThreadPoolExecutor.AbortPolicy());
    static{WORK.allowCoreThreadTimeOut(true);}
    interface Clock {
        /** Current media time, or -1 while not ready/seeking. */
        long positionMillis();
        boolean playing();
        float speed();
    }

    private final Activity owner;
    private final Consumer<String> notice;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Runnable tick=this::present;
    private final List<Track> tracks=new ArrayList<>();
    private Track selected;
    private FrameLayout parent;
    private TextView caption;
    private Clock clock;
    private AppSheet controls;
    private CancellationSignal cancellation;
    private Future<?> pending;
    private Runnable timeout;
    private Future<?> searching;
    private Runnable discoveryTimeout;
    private String videoPath,videoIdentity,discoveryStatus;
    private LocalSubtitleDiscovery.Result discovery;
    private boolean autoSearched,loadingMatch,closed;
    private int scanEpoch;
    private int loadEpoch,pickerEpoch=-1,lastFrame=Integer.MIN_VALUE,bottomMargin=28;
    LocalVideoSubtitles(Activity owner,Consumer<String> notice){this.owner=owner;this.notice=notice;}

    /** Add after video texture/surface so captions aren't affected by video rotation or scaling. */
    void bind(FrameLayout videoFrame,Clock clock){
        unbind();
        if(closed)return;
        this.parent=videoFrame;this.clock=clock;
        caption=new TextView(owner);caption.setTextColor(Color.WHITE);caption.setTextSize(17);
        caption.setGravity(Gravity.CENTER);caption.setMaxLines(6);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        caption.setPadding(dp(9),dp(4),dp(9),dp(4));
        caption.setBackground(AppSheet.shape(0xCC111215,dp(6)));
        caption.setClickable(false);caption.setFocusable(false);caption.setAutoLinkMask(0);
        caption.setVisibility(View.GONE);
        FrameLayout.LayoutParams bounds=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        bounds.leftMargin=dp(18);bounds.rightMargin=dp(18);bounds.bottomMargin=dp(bottomMargin);
        videoFrame.addView(caption,bounds);
        refresh();
    }

    /** Let a control drawer reserve room without ever transforming the subtitle surface. */
    void bottomInsetDp(int margin){
        int next=Math.max(12,Math.min(180,margin));
        if(next==bottomMargin)return;
        bottomMargin=next;
        if(caption!=null){
            FrameLayout.LayoutParams bounds=(FrameLayout.LayoutParams)caption.getLayoutParams();
            bounds.bottomMargin=dp(bottomMargin);caption.setLayoutParams(bounds);
        }
    }

    /** Call from play/pause/prepare/seek-complete/speed callbacks; idle playback needs no ticker. */
    void refresh(){
        main.removeCallbacks(tick);
        if(caption==null||clock==null||closed)return;
        present();
    }
    private void present(){
        if(caption==null||clock==null||closed)return;
        if(selected==null){caption.setText("");caption.setVisibility(View.GONE);lastFrame=Integer.MIN_VALUE;return;}
        long position;
        boolean playing;
        float speed;
        try{position=clock.positionMillis();playing=clock.playing();speed=clock.speed();}
        catch(RuntimeException idle){position=-1;playing=false;speed=1;}
        LocalSubtitleTrack.Frame frame=selected.track.frameAt(position,selected.offset);
        if(frame.id!=lastFrame){
            lastFrame=frame.id;
            String text=frame.text();
            caption.setText(text);
            caption.setVisibility(text.isEmpty()?View.GONE:View.VISIBLE);
        }
        if(playing&&position>=0)main.postDelayed(tick,LocalSubtitleTrack.wallDelay(position,frame.nextAt,speed));
    }

    void openControls(){
        if(closed||owner.isFinishing()||parent==null)return;
        closeControls();
        AppSheet sheet=new AppSheet(owner,LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_subtitles));
        controls=sheet;
        sheet.setOnDismissListener(ignored->{if(controls==sheet)controls=null;});
        TextView local=sheet.text(tracks.isEmpty()?LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_add_a_local_srt_or_vtt_file_nothing)
                :LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_subtitles_apply_to_this_video_session_only),13,sheet.theme.muted);
        local.setPadding(0,0,0,dp(8));sheet.content.addView(local);
        row(sheet,selected==null?LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_off):LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_off_2),true,()->select(null));
        for(Track track:tracks)row(sheet,track.label+(track==selected?"  ✓":""),true,()->select(track));
        if(selected!=null){
            TextView delay=sheet.text(offsetLabel(selected.offset),14,sheet.theme.ink);
            delay.setPadding(0,dp(12),0,dp(4));sheet.content.addView(delay);
            LinearLayout timing=new LinearLayout(owner);
            Button earlier=action(sheet,LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_earlier_0_25_s),()->{shift(-OFFSET_STEP);delay.setText(offsetLabel(selected.offset));});
            Button later=action(sheet,LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_later_0_25_s),()->{shift(OFFSET_STEP);delay.setText(offsetLabel(selected.offset));});
            timing.addView(earlier,new LinearLayout.LayoutParams(0,dp(48),1));
            timing.addView(later,new LinearLayout.LayoutParams(0,dp(48),1));
            sheet.content.addView(timing);
            row(sheet,LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_reset_timing),false,()->{selected.offset=0;refresh();delay.setText(offsetLabel(0));});
        }
        if(!tracks.isEmpty())row(sheet,LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_remove_attached_subtitles),true,()->{tracks.clear();select(null);});
        if(videoPath!=null&&tracks.size()<MAX_TRACKS){
            row(sheet,searching!=null?LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_finding_matching_subtitles):LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_find_matching_subtitles),false,()->findMatches(true));
            if(discoveryStatus!=null)sheet.content.addView(sheet.text(discoveryStatus,13,sheet.theme.muted));
            if(discovery!=null)
                for(LocalSubtitleDiscovery.Candidate match:discovery.matches){
                    String label=match.name+" · "+match.location;
                    if(!match.language.isEmpty())label+=" · "+match.language.toUpperCase(Locale.ROOT);
                    if(match.score!=SubtitleNameMatch.EXACT)label=owner.getString(R.string.subtitle_episode,label);
                    if(attachedMatch(match)!=null)label=owner.getString(R.string.subtitle_attached,label);
                    row(sheet,label,true,()->loadMatch(match));
                }
        }
        sheet.action(LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_close),false,false,null);
        Button file=sheet.action(LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_add_local_file),true,false,this::pick);
        file.setEnabled(pending==null&&tracks.size()<MAX_TRACKS);
        if(tracks.size()>=MAX_TRACKS)sheet.content.addView(sheet.text(LocalVideoSubtitles.this.owner.getString(R.string.local_video_subtitles_four_tracks_are_attached_remove_them_to_add),12,sheet.theme.muted));
        sheet.show();
    }
    private void row(AppSheet sheet,String label,boolean dismiss,Runnable run){
        Button button=action(sheet,label,()->{if(dismiss)sheet.dismiss();run.run();});
        button.setGravity(android.view.Gravity.CENTER_VERTICAL|android.view.Gravity.START);
        button.setPaddingRelative(dp(16),0,dp(16),0);button.setMinHeight(dp(52));
        GroupedSurface.bind(button,sheet.theme,GroupedSurface.SINGLE,false);
        LinearLayout.LayoutParams place=new LinearLayout.LayoutParams(-1,dp(52));place.bottomMargin=dp(2);
        sheet.content.addView(button,place);
    }
    private Button action(AppSheet sheet,String label,Runnable run){
        Button button=new Controls.Key(owner);button.setAllCaps(false);button.setTextColor(sheet.theme.ink);
        button.setText(label);button.setTextSize(14);button.setSingleLine(true);
        button.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);button.setOnClickListener(view->run.run());
        return button;
    }
    private void select(Track next){selected=next;lastFrame=Integer.MIN_VALUE;refresh();}
    private void shift(int movement){if(selected!=null){selected.offset=LocalSubtitleTrack.offset(selected.offset+movement);refresh();}}
    private String offsetLabel(int amount){
        if(amount==0)return owner.getString(R.string.subtitle_timing_original);
        return owner.getString(amount<0?R.string.subtitle_earlier:R.string.subtitle_later,Math.abs(amount)/1000.0);
    }
    /** FileViewer must call only from its ordinary, non-root shared-video branch, after bind. */
    void discoverFor(String path,String identity){
        if(closed||parent==null||identity==null||path==null)return;
        if(!path.equals(videoPath)||!identity.equals(videoIdentity)){
            stopDiscovery();videoPath=path;videoIdentity=identity;autoSearched=false;discovery=null;discoveryStatus=null;
        }
        if(!autoSearched&&selected==null&&tracks.isEmpty()){
            autoSearched=true;findMatches(false);
        }
    }
    private void findMatches(boolean explicit){
        if(closed||parent==null||videoPath==null||searching!=null||pending!=null||pickerEpoch>=0)return;
        int expected=++scanEpoch;
        String path=videoPath,identity=videoIdentity;
        WeakReference<LocalVideoSubtitles> weak=new WeakReference<>(this);
        Handler loop=main;
        long deadline=android.os.SystemClock.elapsedRealtime()+2200;
        discovery=null;discoveryStatus=null;
        try{
            searching=WORK.submit(()->{
                LocalSubtitleDiscovery.Result result=null;
                try{result=LocalSubtitleDiscovery.scan(path,identity,()->checkDeadline(deadline));}
                catch(Exception unavailable){/* No source details in user-facing errors. */}
                LocalSubtitleDiscovery.Result reply=result;
                loop.post(()->{LocalVideoSubtitles self=weak.get();if(self!=null)self.completeDiscovery(expected,explicit,reply);});
            });
            discoveryTimeout=()->{
                if(expected!=scanEpoch||closed||searching==null)return;
                stopDiscovery();discoveryStatus=owner.getString(R.string.subtitle_matching_took_too_long_try_again_or_choose_a);
                if(controls!=null)openControls();
            };
            main.postDelayed(discoveryTimeout,2500);
            if(explicit&&controls!=null)openControls();
        }catch(RejectedExecutionException busy){discoveryStatus=owner.getString(R.string.subtitle_another_subtitle_is_opening_try_again);if(explicit&&controls!=null)openControls();}
    }
    private void completeDiscovery(int expected,boolean explicit,LocalSubtitleDiscovery.Result reply){
        if(closed||parent==null||expected!=scanEpoch||owner.isFinishing()||owner.isDestroyed())return;
        searching=null;
        if(discoveryTimeout!=null){main.removeCallbacks(discoveryTimeout);discoveryTimeout=null;}
        discovery=reply;
        if(reply==null||!reply.available)discoveryStatus=owner.getString(R.string.subtitle_nearby_folders_could_not_be_checked_you_can_still);
        else if(reply.matches.isEmpty())discoveryStatus=reply.partial?owner.getString(R.string.subtitle_no_match_found_in_the_folders_checked):owner.getString(R.string.subtitle_no_matching_srt_or_vtt_files_nearby);
        else if(reply.partial)discoveryStatus=owner.getString(R.string.subtitle_matches_from_the_folders_checked_some_entries_could_not);
        else discoveryStatus=reply.singleExact()?owner.getString(R.string.subtitle_one_exact_filename_match_tap_to_add_it):owner.getString(R.string.subtitle_choose_a_matching_subtitle);
        if(controls!=null)openControls();
        else if(!explicit&&reply!=null&&reply.singleExact()&&selected==null&&tracks.isEmpty()&&pending==null&&pickerEpoch<0)
            notice.accept(owner.getString(R.string.subtitle_matching_subtitle_found_playback_options_subtitles));
    }
    private void stopDiscovery(){
        scanEpoch++;
        if(discoveryTimeout!=null){main.removeCallbacks(discoveryTimeout);discoveryTimeout=null;}
        if(searching!=null){searching.cancel(true);searching=null;WORK.purge();}
    }
    private static void checkDeadline(long deadline)throws IOException{
        if(Thread.currentThread().isInterrupted()||android.os.SystemClock.elapsedRealtime()>=deadline)
            throw new InterruptedIOException();
    }
    private Track attachedMatch(LocalSubtitleDiscovery.Candidate candidate){
        for(Track track:tracks)if(candidate.sameSource(track.match))return track;
        return null;
    }
    private void loadMatch(LocalSubtitleDiscovery.Candidate candidate){
        if(closed||parent==null||pending!=null||pickerEpoch>=0
                ||discovery==null||!discovery.matches.contains(candidate))return;
        Track old=attachedMatch(candidate);
        if(old!=null){select(old);return;}
        if(tracks.size()>=MAX_TRACKS)return;
        int expected=++loadEpoch;
        long deadline=android.os.SystemClock.elapsedRealtime()+4500;
        WeakReference<LocalVideoSubtitles> weak=new WeakReference<>(this);
        Handler loop=main;
        try{
            pending=WORK.submit(()->{
                Track parsed=null;String error=null;
                try{parsed=new Track(candidate.name,LocalSubtitleDiscovery.read(candidate,()->checkDeadline(deadline)),candidate);}
                catch(IOException invalid){error=FailureText.display(LocalVideoSubtitles.this.owner, invalid.getMessage());}
                catch(Exception unavailable){error=owner.getString(R.string.subtitle_couldn_t_open_this_matching_subtitle);}
                Track item=parsed;String failure=error;
                loop.post(()->{LocalVideoSubtitles self=weak.get();if(self!=null)self.accept(expected,item,failure);});
            });
            loadingMatch=true;
            timeout=()->{
                if(expected!=loadEpoch||closed||pending==null)return;
                cancelLoad();notice.accept(owner.getString(R.string.subtitle_the_matching_subtitle_took_too_long_to_open));
            };
            main.postDelayed(timeout,5000);
        }catch(RejectedExecutionException busy){notice.accept(owner.getString(R.string.subtitle_a_subtitle_is_still_being_opened_try_again));}
    }
    private void pick(){
        if(closed||pending!=null||pickerEpoch>=0||tracks.size()>=MAX_TRACKS)return;
        stopDiscovery();
        Intent intent=PcmWavDocuments.inputPicker(owner); // Same system-only, EXTRA_LOCAL_ONLY Files chooser.
        if(intent==null){notice.accept(owner.getString(R.string.subtitle_android_s_local_files_picker_is_unavailable));return;}
        pickerEpoch=loadEpoch;
        try{owner.startActivityForResult(intent,PICK_SUBTITLE);}
        catch(RuntimeException unavailable){pickerEpoch=-1;notice.accept(owner.getString(R.string.subtitle_couldn_t_open_the_local_files_picker));}
    }
    boolean onActivityResult(int request,int result,Intent data){
        if(request!=PICK_SUBTITLE)return false;
        int expected=pickerEpoch;pickerEpoch=-1;
        if(closed||expected<0||expected!=loadEpoch||result!=Activity.RESULT_OK||data==null)return true;
        Uri uri=data.getData();
        if(uri==null||(data.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)==0){
            notice.accept(owner.getString(R.string.subtitle_android_did_not_grant_read_access_to_a_local));return true;
        }
        load(uri);return true;
    }
    private void load(Uri uri){
        CancellationSignal load=new CancellationSignal();
        int expected=++loadEpoch;cancellation=load;
        WeakReference<LocalVideoSubtitles> reference=new WeakReference<>(this);
        Context app=owner.getApplicationContext();
        Handler loop=main;
        try{
            pending=WORK.submit(()->{
                Track track=null;String error=null;
                try{track=read(app,uri,load);}
                catch(IOException invalid){error=FailureText.display(LocalVideoSubtitles.this.owner, invalid.getMessage());}
                catch(Exception unavailable){error=owner.getString(R.string.subtitle_couldn_t_read_this_local_subtitle);}
                Track reply=track;String failure=error;
                loop.post(()->{LocalVideoSubtitles self=reference.get();if(self!=null)self.accept(expected,reply,failure);});
            });
            timeout=()->{
                if(expected!=loadEpoch||closed||pending==null)return;
                cancelLoad();notice.accept(owner.getString(R.string.subtitle_android_s_files_picker_didn_t_provide_the_subtitle));
            };
            main.postDelayed(timeout,8000);
        }catch(RejectedExecutionException busy){cancellation=null;notice.accept(owner.getString(R.string.subtitle_a_subtitle_is_still_being_opened_try_again));}
    }
    private void accept(int expected,Track track,String failure){
        if(closed||expected!=loadEpoch||owner.isDestroyed()||owner.isFinishing())return;
        if(timeout!=null){main.removeCallbacks(timeout);timeout=null;}
        pending=null;cancellation=null;loadingMatch=false;
        if(track==null){notice.accept(failure==null?owner.getString(R.string.subtitle_couldn_t_read_this_local_subtitle):failure);return;}
        // A picked or suggested copy may use a different provider URI or filename.
        // Keep the existing track's timing and avoid spending another attachment slot.
        for(Track existing:tracks)if(existing.track.samePlaybackAs(track.track)){
            if(existing.match==null)existing.match=track.match;
            select(existing);
            notice.accept(owner.getString(R.string.subtitle_subtitle_already_attached_timing_kept));
            return;
        }
        tracks.add(track);select(track);
        notice.accept(owner.getResources().getQuantityString(R.plurals.subtitle_cues,track.track.cues.size(),track.track.cues.size()));
    }
    private static Track read(Context app,Uri uri,CancellationSignal canceled)throws Exception{
        if(!"content".equals(uri.getScheme())||uri.getQuery()!=null||uri.getFragment()!=null
                ||!SmaliExportPlan.localAuthority(uri.getAuthority())||!DocumentsContract.isDocumentUri(app,uri))
            throw new IOException(app.getString(R.string.subtitle_choose_a_subtitle_from_local_files_or_downloads));
        ProviderInfo provider=app.getPackageManager().resolveContentProvider(uri.getAuthority(),0);
        if(provider==null||provider.applicationInfo==null
                ||(provider.applicationInfo.flags&(ApplicationInfo.FLAG_SYSTEM|ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))==0
                ||app.checkUriPermission(uri,Process.myPid(),Process.myUid(),Intent.FLAG_GRANT_READ_URI_PERMISSION)
                !=PackageManager.PERMISSION_GRANTED)
            throw new IOException(app.getString(R.string.subtitle_android_did_not_grant_read_access_to_the_selected));
        ContentResolver resolver=app.getContentResolver();
        String name=null;
        try(Cursor meta=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null,canceled)){
            if(meta!=null&&meta.moveToFirst()){
                int at=meta.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if(at>=0)name=IncomingFile.safeName(meta.getString(at));
            }
        }
        if(name==null||!(name.toLowerCase(Locale.ROOT).endsWith(".srt")||name.toLowerCase(Locale.ROOT).endsWith(".vtt")))
            throw new IOException(app.getString(R.string.subtitle_choose_a_local_srt_or_vtt_subtitle));
        ParcelFileDescriptor descriptor=resolver.openFileDescriptor(uri,"r",canceled);
        if(descriptor==null)throw new IOException(app.getString(R.string.subtitle_couldn_t_open_the_selected_subtitle));
        try(ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(descriptor)){
            StructStat stamp=Os.fstat(input.getFD());
            if(!OsConstants.S_ISREG(stamp.st_mode)||stamp.st_size<1||stamp.st_size>LocalSubtitleTrack.MAX_BYTES)
                throw new IOException(app.getString(R.string.subtitle_choose_a_local_subtitle_file_of_2_mib_or));
            LocalSubtitleTrack track=LocalSubtitleTrack.read(input,()->{
                canceled.throwIfCanceled();
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            });
            if(!RootFileProvider.identity(stamp).equals(RootFileProvider.identity(Os.fstat(input.getFD()))))
                throw new IOException(app.getString(R.string.subtitle_the_selected_subtitle_changed_while_reading_open_it_again));
            return new Track(name,track,null);
        }
    }
    private static final class Track {
        final String label;
        final LocalSubtitleTrack track;
        LocalSubtitleDiscovery.Candidate match;
        int offset;
        Track(String label,LocalSubtitleTrack track,LocalSubtitleDiscovery.Candidate match){
            this.label=label;this.track=track;this.match=match;
        }
    }
    private void closeControls(){if(controls!=null){AppSheet sheet=controls;controls=null;sheet.dismiss();}}
    private void cancelLoad(){
        loadEpoch++;pickerEpoch=-1;loadingMatch=false;
        if(timeout!=null){main.removeCallbacks(timeout);timeout=null;}
        if(cancellation!=null){cancellation.cancel();cancellation=null;}
        if(pending!=null){pending.cancel(true);pending=null;WORK.purge();}
    }
    void unbind(){
        main.removeCallbacks(tick);closeControls();stopDiscovery();
        if(loadingMatch)cancelLoad();
        if(caption!=null&&caption.getParent() instanceof ViewGroup)((ViewGroup)caption.getParent()).removeView(caption);
        parent=null;caption=null;clock=null;lastFrame=Integer.MIN_VALUE;
    }
    void reset(){cancelLoad();closeControls();stopDiscovery();videoPath=videoIdentity=discoveryStatus=null;discovery=null;
        autoSearched=false;tracks.clear();select(null);}
    @Override public void close(){if(closed)return;closed=true;unbind();reset();}
    private int dp(int px){return Math.round(px*owner.getResources().getDisplayMetrics().density);}
}
