package dev.fastsearch.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;

import java.util.UUID;

/** Owns a single browser HLS audio session after an explicit action in the native player. */
@OptIn(markerClass = UnstableApi.class)
public final class BrowserBackgroundPlaybackService extends Service {
    private static final String CHANNEL = "browser-background-audio";
    private static final int NOTIFICATION_ID = 7203;
    private static final String START = "dev.fastsearch.android.browser.START_AUDIO";
    private static final String PLAY = "dev.fastsearch.android.browser.PLAY_AUDIO";
    private static final String PAUSE = "dev.fastsearch.android.browser.PAUSE_AUDIO";
    private static final String STOP = "dev.fastsearch.android.browser.STOP_AUDIO";
    private static final String TOKEN = "browser_audio_session";
    private static final long PAUSE_LIMIT_MS = 5 * 60_000L;
    private static final long BUFFER_LIMIT_MS = 45_000L;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    // The activity and service use the main thread. Approved sources never go into extras or notifications.
    private static Request pending;

    private static final class Request {
        final String token = UUID.randomUUID().toString();
        final MediaSource source;
        final long position;
        final PlaybackParameters parameters;
        final Runnable expire = () -> { if (pending == this) pending = null; };

        Request(MediaSource source, long position, PlaybackParameters parameters) {
            this.source = source;
            this.position = Math.max(0, position);
            this.parameters = parameters;
        }
    }

    static boolean begin(Context owner, MediaSource source, long position, PlaybackParameters parameters) {
        if (pending != null) return false;
        Request approved = new Request(source, position, parameters);
        pending = approved;
        try {
            if (owner.startForegroundService(command(owner, START, approved.token)) == null) {
                pending = null;
                return false;
            }
        } catch (RuntimeException unavailable) {
            pending = null;
            return false;
        }
        MAIN.postDelayed(approved.expire, 10_000);
        return true;
    }

    static void stopCurrent(Context owner) {
        Request old = pending;
        pending = null;
        if (old == null) owner.stopService(new Intent(owner, BrowserBackgroundPlaybackService.class));
        else MAIN.removeCallbacks(old.expire);
    }

    private static Intent command(Context context, String action, String token) {
        return new Intent(context, BrowserBackgroundPlaybackService.class).setAction(action).putExtra(TOKEN, token)
                .setData(Uri.fromParts("anything-browser-audio", token, null));
    }

    private NotificationManager notifications;
    private MediaSession session;
    private ExoPlayer player;
    private String token;
    private int serviceStartId;
    private boolean foreground;
    private final Runnable pauseTimeout = this::end;
    private final Runnable bufferTimeout = this::fail;

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, getText(R.string.browser_audio_channel),
                NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        notifications.createNotificationChannel(channel);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        serviceStartId = startId;
        String action = intent == null ? null : intent.getAction();
        String requested = intent == null ? null : intent.getStringExtra(TOKEN);
        if (START.equals(action)) {
            Request approved = pending;
            if (approved != null && approved.token.equals(requested)) {
                pending = null;
                MAIN.removeCallbacks(approved.expire);
                releasePlayback();
                launch(approved);
            } else if (player == null) {
                // Android expects a foreground acknowledgment even if the approved ticket expired.
                try { promote(notification()); } catch (RuntimeException unavailable) { /* Nothing started. */ }
                if (pending == null) end();
            }
        } else if (player != null && token.equals(requested)) {
            if (PLAY.equals(action)) player.play();
            else if (PAUSE.equals(action)) player.pause();
            else if (STOP.equals(action)) end();
        } else if (player == null && pending == null) stopSelfResult(startId);
        return START_NOT_STICKY;
    }

    private void launch(Request approved) {
        try {
            token = approved.token;
            createSession();
            promote(notification());

            ExoPlayer next = BrowserPlaybackActivity.createHardwarePlayer(this, true, false);
            player = next;
            next.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true);
            next.setHandleAudioBecomingNoisy(true);
            next.setWakeMode(C.WAKE_MODE_LOCAL);
            next.setTrackSelectionParameters(next.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
            next.setPlaybackParameters(approved.parameters);
            next.addListener(new Player.Listener() {
                @Override public void onPlayerError(PlaybackException error) { if (player == next) fail(); }

                @Override public void onEvents(Player source, Player.Events events) {
                    if (player != next) return;
                    int state = next.getPlaybackState();
                    if (state == Player.STATE_ENDED) { end(); return; }
                    if (state == Player.STATE_READY && !next.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_AUDIO)) {
                        fail();
                        return;
                    }
                    if (events.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                        MAIN.removeCallbacks(bufferTimeout);
                        if (state == Player.STATE_BUFFERING) MAIN.postDelayed(bufferTimeout, BUFFER_LIMIT_MS);
                    }
                    if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) {
                        MAIN.removeCallbacks(pauseTimeout);
                        if (!next.getPlayWhenReady()) MAIN.postDelayed(pauseTimeout, PAUSE_LIMIT_MS);
                    }
                    publish();
                }
            });
            next.setMediaSource(approved.source, approved.position);
            next.setPlayWhenReady(true);
            next.prepare();
        } catch (RuntimeException unavailable) {
            if (!foreground) try { promote(notification()); } catch (RuntimeException denied) { /* Start rejected. */ }
            fail();
        }
    }

    private void createSession() {
        MediaSession owner = new MediaSession(this, "AnythingBrowserAudio");
        session = owner;
        owner.setPlaybackToLocal(new android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC).build());
        owner.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { if (session == owner && player != null) player.play(); }
            @Override public void onPause() { if (session == owner && player != null) player.pause(); }
            @Override public void onStop() { if (session == owner) end(); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if (session == owner && STOP.equals(action)) end();
            }
            @Override public void onSeekTo(long position) {
                if (session == owner && player != null && player.isCurrentMediaItemSeekable())
                    player.seekTo(Math.max(0, Math.min(position, player.getDuration())));
            }
        }, MAIN);
        owner.setSessionActivity(openBrowser());
        updateSession();
        owner.setActive(true);
    }

    private PendingIntent openBrowser() {
        Intent open = new Intent(this, BrowserActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, NOTIFICATION_ID, open, PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent action(String action) {
        return PendingIntent.getService(this, NOTIFICATION_ID, command(this, action, token), PendingIntent.FLAG_IMMUTABLE);
    }

    private int mediaState() {
        if (player == null) return PlaybackState.STATE_BUFFERING;
        if (player.isPlaying()) return PlaybackState.STATE_PLAYING;
        return player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_BUFFERING
                ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED;
    }

    private void updateSession() {
        long duration = player == null ? C.TIME_UNSET : player.getDuration();
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, getString(R.string.browser_audio_title))
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name));
        if (duration >= 0) metadata.putLong(MediaMetadata.METADATA_KEY_DURATION, duration);
        session.setMetadata(metadata.build());

        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_STOP;
        if (player != null && player.isCurrentMediaItemSeekable()) actions |= PlaybackState.ACTION_SEEK_TO;
        session.setPlaybackState(new PlaybackState.Builder().setActions(actions)
                .setState(mediaState(), player == null ? 0 : player.getCurrentPosition(),
                        player != null && player.isPlaying() ? player.getPlaybackParameters().speed : 0,
                        SystemClock.elapsedRealtime())
                .addCustomAction(STOP, getString(R.string.browser_audio_stop), R.drawable.ic_stop).build());
    }

    private Notification notification() {
        Notification.Builder note = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_audio).setContentTitle(getText(R.string.browser_audio_title))
                .setCategory(Notification.CATEGORY_TRANSPORT).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true).setShowWhen(false).setContentIntent(openBrowser());
        if (session != null) {
            boolean playingOrWaiting = mediaState() != PlaybackState.STATE_PAUSED;
            PendingIntent stop = action(STOP);
            note.setOngoing(playingOrWaiting).setDeleteIntent(stop)
                    .addAction(new Notification.Action.Builder(playingOrWaiting ? R.drawable.ic_pause : R.drawable.ic_play,
                            getText(playingOrWaiting ? R.string.browser_download_pause : R.string.browser_audio_play),
                            action(playingOrWaiting ? PAUSE : PLAY)).build())
                    .addAction(new Notification.Action.Builder(R.drawable.ic_stop, getText(R.string.browser_audio_stop), stop).build())
                    .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                            .setShowActionsInCompactView(0, 1));
        }
        return note.build();
    }

    private void promote(Notification note) {
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NOTIFICATION_ID, note);
        foreground = true;
    }

    private void publish() {
        if (session != null) updateSession();
        if (foreground) notifications.notify(NOTIFICATION_ID, notification());
    }

    private void fail() {
        Toast.makeText(this, R.string.browser_audio_failed, Toast.LENGTH_SHORT).show();
        end();
    }

    private void end() {
        releasePlayback();
        if (pending == null && stopSelfResult(serviceStartId) && foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
    }

    private void releasePlayback() {
        MAIN.removeCallbacks(pauseTimeout);
        MAIN.removeCallbacks(bufferTimeout);
        ExoPlayer current = player;
        player = null;
        if (current != null) current.release();
        MediaSession owner = session;
        session = null;
        if (owner != null) owner.release();
        token = null;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        releasePlayback();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
