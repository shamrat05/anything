package dev.fastsearch.android;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.widget.Toast;

import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.util.UUID;

/** Explicit one-file audio continuation. Never reopens a path, grants a URI, restores a queue or exports a binder. */
public final class BackgroundMediaService extends Service {
    private static final String CHANNEL = "background-playback";
    private static final String BEGIN = "dev.fastsearch.android.media.BEGIN";
    private static final String PLAY = "dev.fastsearch.android.media.PLAY";
    private static final String PAUSE = "dev.fastsearch.android.media.PAUSE";
    private static final String STOP = "dev.fastsearch.android.media.STOP";
    private static final String TOKEN = "singleUse";

    private static final int NOTIFICATION_ID = 29410;
    private static final long HANDOFF_TIMEOUT_MS = 8_000;
    private static final long PREPARE_TIMEOUT_MS = 20_000;
    private static final long PAUSED_TIMEOUT_MS = 120_000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Written and claimed on the main thread; never retained in a Bundle, file or grant. */
    private static Handoff pending;
    private static BackgroundMediaService running;

    /** Only a plain app-accessible file, pinned to the identity already validated by full preview. */
    static final class Source implements Closeable {
        private ParcelFileDescriptor descriptor;
        private final long size;
        private final String identity;

        private Source(ParcelFileDescriptor descriptor, long size, String identity) {
            this.descriptor = descriptor; this.size = size; this.identity = identity;
        }

        /** Worker API. Do not call for root, providers or archive staging. */
        static Source openLocal(Context context, String path, String previewIdentity) throws Exception {
            if (!BuildConfig.DEBUG || path == null || !path.startsWith("/") || previewIdentity == null)
                throw new IOException("Background playback needs a local file opened in Files.");
            // This entry point opens a regular file directly with Os.open(O_RDONLY).
            // It never accepts a provider descriptor or falls back to a root reader.
            ParcelFileDescriptor descriptor = SafeFileAccess.openLocal(path);
            try {
                FileDescriptor file = descriptor.getFileDescriptor();
                StructStat stat = Os.fstat(file);
                boolean readOnly = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                        || (Os.fcntlInt(file, OsConstants.F_GETFL, 0) & OsConstants.O_ACCMODE) == OsConstants.O_RDONLY;
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size <= 0
                        || !readOnly
                        || !previewIdentity.equals(RootFileProvider.identity(stat)))
                    throw new IOException("This file changed or is not available for background playback.");
                Os.lseek(file, 0, OsConstants.SEEK_CUR);
                Source source = new Source(descriptor, stat.st_size, previewIdentity);
                descriptor = null;
                return source;
            } finally { if (descriptor != null) descriptor.close(); }
        }

        synchronized ParcelFileDescriptor take() {
            ParcelFileDescriptor claimed = descriptor; descriptor = null; return claimed;
        }

        @Override public synchronized void close() throws IOException {
            ParcelFileDescriptor owned = take();
            if (owned != null) owned.close();
        }
    }

    private static final class Handoff {
        final String token = UUID.randomUUID().toString();
        final Source source;
        final int position;
        final float speed;
        final boolean video;
        Handoff(Source source, int position, float speed, boolean video) {
            this.source = source;
            this.position = Math.max(0, position);
            this.speed = speed >= .5f && speed <= 2f ? speed : 1f;
            this.video = video;
        }
    }

    /**
     * Main-thread, after a focused user tap. Consumes the Source even on failure.
     * A true return signals that the handoff was queued, not that the codec has started.
     */
    static boolean start(Activity owner, Source source, int positionMs, float speed, boolean video) {
        if (source == null) return false;
        if (!BuildConfig.DEBUG || Looper.myLooper() != Looper.getMainLooper()
                || owner.isFinishing() || owner.isDestroyed() || !owner.hasWindowFocus()) {
            closeQuietly(source);
            return false;
        }
        ParcelFileDescriptor claim = source.take();
        if (claim == null) return false;
        cancelPending();
        Handoff ticket = new Handoff(new Source(claim, source.size, source.identity), positionMs, speed, video);
        pending = ticket;
        MAIN.postDelayed(() -> {
            if (pending == ticket) {
                cancelPending();
                if (running != null && running.player == null) running.stopEmptyService();
            }
        }, HANDOFF_TIMEOUT_MS);
        try {
            if (owner.startForegroundService(new Intent(owner, BackgroundMediaService.class)
                    .setAction(BEGIN).putExtra(TOKEN, ticket.token)) != null) return true;
            cancelPending();
            return false;
        } catch (RuntimeException denied) {
            cancelPending();
            return false;
        }
    }

    static boolean isActive() {
        return Looper.myLooper() == Looper.getMainLooper() && (pending != null || running != null && running.player != null);
    }

    /** Call before an explicit Play in the foreground viewer to avoid two players fighting for focus. */
    static void stop(Context unused) {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
        cancelPending();
        if (running != null && running.player != null) running.endPlayback();
    }

    private static void cancelPending() {
        if (pending != null) {
            closeQuietly(pending.source);
            pending = null;
        }
    }

    private static void closeQuietly(Closeable source) {
        try { source.close(); } catch (IOException ignored) { }
    }

    private MediaPlayer player;
    private MediaSession session;
    private AudioAttributes attributes;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private String activeToken;
    private PendingIntent playCommand, pauseCommand, stopCommand;
    private boolean foreground, receiverRegistered, ready, seeking, wantsPlay, playing, video;
    private int position, duration, focusGeneration, latestStartId;
    private float speed;
    private final Runnable prepareTimeout = () -> fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_could_not_be_prepared_for_background));
    private final Runnable pausedTimeout = this::endPlayback;

    private final BroadcastReceiver noisy = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) pausePlayback();
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        audio = getSystemService(AudioManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.background_media_service_detail_description), NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        String action = intent == null ? null : intent.getAction();
        String token = intent == null ? null : intent.getStringExtra(TOKEN);
        if (BEGIN.equals(action) && BuildConfig.DEBUG) {
            Handoff ticket = pending;
            if (ticket == null || !ticket.token.equals(token)) {
                // A cancelled startForegroundService request still has to be acknowledged.
                if (player == null && !foreground && !promote(notification(false))) {
                    stopSelfResult(startId);
                } else if (player == null && pending == null) stopEmptyService();
                return START_NOT_STICKY;
            }
            pending = null;
            releaseSession();
            startPlayback(ticket);
        } else if (player != null && activeToken != null && activeToken.equals(token)) {
            if (PLAY.equals(action)) requestPlayback();
            else if (PAUSE.equals(action)) pausePlayback();
            else if (STOP.equals(action)) endPlayback();
        } else if (!foreground && player == null && pending == null) {
            stopSelfResult(startId);
        }
        return START_NOT_STICKY;
    }

    private void startPlayback(Handoff ticket) {
        try (Source owned = ticket.source; ParcelFileDescriptor file = owned.take()) {
            if (file == null) throw new IOException("No source");
            activeToken = ticket.token;
            position = ticket.position;
            speed = ticket.speed;
            video = ticket.video;
            wantsPlay = true;
            attributes = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(video ? AudioAttributes.CONTENT_TYPE_MOVIE : AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            createSession();
            if (!promote(notification(true))) throw new IOException("Foreground playback unavailable");
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(noisy, filter);
            receiverRegistered = true;

            MediaPlayer next = new MediaPlayer();
            player = next;
            next.setAudioAttributes(attributes);
            next.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            if (!owned.identity.equals(RootFileProvider.identity(Os.fstat(file.getFileDescriptor()))))
                throw new IOException("Source changed during handoff");
            // No display/surface is ever attached. For video sources we only expose the audible output.
            next.setDataSource(file.getFileDescriptor(), 0, owned.size);
            next.setOnPreparedListener(this::prepared);
            next.setOnSeekCompleteListener(this::seekFinished);
            next.setOnCompletionListener(finished -> { if (finished == player) endPlayback(); });
            next.setOnErrorListener((failed, what, extra) -> {
                if (failed == player) fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_cannot_play_in_the_background));
                return true;
            });
            next.prepareAsync();
            MAIN.postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS);
        } catch (Exception failure) {
            if (!foreground) promote(notification(false));
            fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_background_playback_is_unavailable_for_this_file));
        }
    }

    private void prepared(MediaPlayer current) {
        if (current != player) return;
        try {
            boolean hasAudio = false;
            for (MediaPlayer.TrackInfo track : current.getTrackInfo())
                if (track.getTrackType() == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) { hasAudio = true; break; }
            if (!hasAudio) { fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_does_not_have_a_playable_audio)); return; }
            duration = Math.max(0, current.getDuration());
            ready = true;
            session.setMetadata(mediaMetadata());
            if (position > 0 && duration > 0) {
                seeking = true;
                position = Math.min(position, duration - 1);
                current.seekTo(position, MediaPlayer.SEEK_CLOSEST);
            } else {
                MAIN.removeCallbacks(prepareTimeout);
                maybeStart();
            }
        } catch (RuntimeException invalid) { fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_could_not_be_prepared_for_background)); }
    }

    private void seekFinished(MediaPlayer current) {
        if (current != player) return;
        seeking = false;
        MAIN.removeCallbacks(prepareTimeout);
        snapshotPosition();
        if (wantsPlay && !playing) maybeStart();
        else updatePresentation();
    }

    private void requestPlayback() {
        if (player == null) return;
        wantsPlay = true;
        MAIN.removeCallbacks(pausedTimeout);
        maybeStart();
    }

    private void maybeStart() {
        if (!ready || seeking || player == null) return;
        if (!wantsPlay || playing) {
            if (!wantsPlay) updatePresentation();
            return;
        }
        if (!obtainFocus()) {
            pausePlayback();
            Toast.makeText(this, BackgroundMediaService.this.getString(R.string.background_media_service_audio_focus_is_unavailable_tap_play_to_try), Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            player.start();
            playing = true;
            if (speed != 1f) try { player.setPlaybackParams(player.getPlaybackParams().setSpeed(speed)); }
            catch (RuntimeException unsupported) { speed = 1f; }
            updatePresentation();
        } catch (RuntimeException invalid) { fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_cannot_play_in_the_background)); }
    }

    private boolean obtainFocus() {
        if (focus != null) return true;
        if (audio == null) return false;
        final int generation = ++focusGeneration;
        AudioFocusRequest request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
                .setOnAudioFocusChangeListener(change -> {
                    if (focus != null && focusGeneration == generation && change < 0) pausePlayback();
                }, MAIN).build();
        try {
            if (audio.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false;
        } catch (RuntimeException denied) { return false; }
        focus = request;
        return true;
    }

    private void abandonFocus() {
        focusGeneration++;
        AudioFocusRequest old = focus; focus = null;
        if (audio != null && old != null) try { audio.abandonAudioFocusRequest(old); }
        catch (RuntimeException ignored) { }
    }

    private void pausePlayback() {
        if (player == null) return;
        wantsPlay = false;
        if (playing) try { player.pause(); }
        catch (RuntimeException invalid) { endPlayback(); return; }
        playing = false;
        snapshotPosition();
        abandonFocus();
        MAIN.removeCallbacks(pausedTimeout);
        MAIN.postDelayed(pausedTimeout, PAUSED_TIMEOUT_MS);
        updatePresentation();
    }

    private void snapshotPosition() {
        if (player != null && ready) try { position = Math.max(0, player.getCurrentPosition()); }
        catch (RuntimeException ignored) { }
    }

    private void seek(long requestedMs) {
        if (player == null || !ready || duration <= 0) return;
        try {
            position = (int) Math.max(0, Math.min(requestedMs, (long) duration - 1));
            seeking = true;
            player.seekTo(position, MediaPlayer.SEEK_CLOSEST);
            MAIN.removeCallbacks(prepareTimeout);
            MAIN.postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS);
        } catch (RuntimeException invalid) { fail(BackgroundMediaService.this.getString(R.string.background_media_service_ui_this_file_could_not_seek_to_that_position)); }
    }

    private void createSession() {
        session = new MediaSession(this, "AnythingLocalPlayback");
        session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setPlaybackToLocal(attributes);
        session.setMetadata(mediaMetadata());
        MediaSession owner = session;
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (session == owner) requestPlayback(); }
            @Override public void onPause() { if (session == owner) pausePlayback(); }
            @Override public void onStop() { if (session == owner) endPlayback(); }
            @Override public void onSeekTo(long positionMs) { if (session == owner) seek(positionMs); }
            @Override public void onCustomAction(String action, android.os.Bundle params) {
                if (session == owner && STOP.equals(action)) endPlayback();
            }
        }, MAIN);
        playCommand = command(PLAY, 1);
        pauseCommand = command(PAUSE, 2);
        stopCommand = command(STOP, 3);
        updateSessionState();
        session.setActive(true);
    }

    private MediaMetadata mediaMetadata() {
        // OS media controls may show metadata on the lock screen; never include a private title or path.
        String title = video ? BackgroundMediaService.this.getString(R.string.background_media_service_detail_audio_from_a_video) : BackgroundMediaService.this.getString(R.string.background_media_service_detail_local_audio);
        return new MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Anything")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, duration).build();
    }

    private PendingIntent command(String action, int id) {
        Intent intent = new Intent(this, BackgroundMediaService.class).setAction(action)
                .setData(Uri.parse("anything-playback://session/" + activeToken)).putExtra(TOKEN, activeToken);
        return PendingIntent.getService(this, id, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT);
    }

    private void updateSessionState() {
        if (session == null) return;
        int state = playing ? PlaybackState.STATE_PLAYING
                : !ready && wantsPlay ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP;
        if (ready && duration > 0) actions |= PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(state, position, playing ? speed : 0f, SystemClock.elapsedRealtime())
                .addCustomAction(STOP, BackgroundMediaService.this.getString(R.string.background_media_service_detail_stop), R.drawable.ic_stop).build());
    }

    private Notification notification(boolean withSession) {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_audio).setContentTitle(getString(R.string.background_media_service_detail_description))
                .setContentText(!withSession ? BackgroundMediaService.this.getString(R.string.background_media_service_preparing_audio) : video ? BackgroundMediaService.this.getString(R.string.background_media_service_audio_from_a_video) : BackgroundMediaService.this.getString(R.string.background_media_service_local_audio))
                .setCategory(Notification.CATEGORY_TRANSPORT).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(playing);
        if (withSession && session != null) {
            boolean showPause = playing || !ready && wantsPlay;
            builder.addAction(new Notification.Action.Builder(
                    showPause ? R.drawable.ic_pause : R.drawable.ic_play, showPause ? BackgroundMediaService.this.getString(R.string.background_media_service_ui_pause) : BackgroundMediaService.this.getString(R.string.background_media_service_ui_play),
                    showPause ? pauseCommand : playCommand).build());
            builder.addAction(new Notification.Action.Builder(R.drawable.ic_stop, BackgroundMediaService.this.getString(R.string.background_media_service_ui_stop), stopCommand).build());
            builder.setDeleteIntent(stopCommand);
            builder.setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                    .setShowActionsInCompactView(0, 1));
        }
        return builder.build();
    }

    private boolean promote(Notification note) {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTIFICATION_ID, note);
            foreground = true;
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void updatePresentation() {
        updateSessionState();
        if (foreground) try { getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(true)); }
        catch (RuntimeException ignored) { }
    }

    private void fail(String detail) {
        Toast.makeText(this, detail, Toast.LENGTH_SHORT).show();
        endPlayback();
    }

    private void endPlayback() {
        releaseSession();
        if (pending == null) stopEmptyService();
    }

    private void stopEmptyService() {
        if (!stopSelfResult(latestStartId)) return;
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
    }

    private void releaseSession() {
        MAIN.removeCallbacks(prepareTimeout);
        MAIN.removeCallbacks(pausedTimeout);
        MediaPlayer old = player; player = null;
        if (old != null) {
            old.setOnPreparedListener(null);
            old.setOnSeekCompleteListener(null);
            old.setOnCompletionListener(null);
            old.setOnErrorListener(null);
            old.release();
        }
        abandonFocus();
        if (receiverRegistered) { unregisterReceiver(noisy); receiverRegistered = false; }
        if (session != null) { session.setCallback(null); session.setActive(false); session.release(); session = null; }
        if (playCommand != null) { playCommand.cancel(); playCommand = null; }
        if (pauseCommand != null) { pauseCommand.cancel(); pauseCommand = null; }
        if (stopCommand != null) { stopCommand.cancel(); stopCommand = null; }
        activeToken = null;
        ready = seeking = wantsPlay = playing = video = false;
        position = duration = 0;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        cancelPending();
        endPlayback();
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        releaseSession();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        if (running == this) running = null;
        super.onDestroy();
    }
}
