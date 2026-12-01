package dev.fastsearch.android;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Adapts the file viewer's controls to the player selected for this source. */
@OptIn(markerClass = UnstableApi.class)
final class FilePreviewPlayer {
    interface Events {
        void prepared(FilePreviewPlayer player);
        void seekComplete(FilePreviewPlayer player);
        void sizeChanged(FilePreviewPlayer player, int width, int height);
        void firstFrame(FilePreviewPlayer player);
        void completed(FilePreviewPlayer player);
        void failed(FilePreviewPlayer player);
    }

    static final class AudioTrack {
        final String language;
        final boolean selected;
        final Runnable select;

        AudioTrack(String language, boolean selected, Runnable select) {
            this.language = language;
            this.selected = selected;
            this.select = select;
        }
    }

    private final MediaPlayer platform;
    private final ExoPlayer hardware;
    private boolean ready;
    private boolean pendingSeek;

    FilePreviewPlayer(Context context, Uri download, AudioAttributes attributes, Events events) {
        if (download == null) {
            hardware = null;
            platform = new MediaPlayer();
            platform.setAudioAttributes(attributes);
            platform.setOnPreparedListener(media -> events.prepared(this));
            platform.setOnSeekCompleteListener(media -> events.seekComplete(this));
            platform.setOnVideoSizeChangedListener((media, width, height) -> events.sizeChanged(this, width, height));
            platform.setOnCompletionListener(media -> events.completed(this));
            platform.setOnErrorListener((media, what, extra) -> { events.failed(this); return true; });
            platform.setOnInfoListener((media, what, extra) -> {
                if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) events.firstFrame(this);
                return false;
            });
        } else {
            platform = null;
            hardware = BrowserPlaybackActivity.createHardwarePlayer(context, false, true);
            hardware.setMediaItem(MediaItem.fromUri(download));
            hardware.addListener(new Player.Listener() {
                @Override public void onEvents(Player player, Player.Events changes) {
                    if (BuildConfig.DEBUG && (changes.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
                            || changes.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED))) {
                        android.util.Log.d("AnythingPreview", "state=" + player.getPlaybackState()
                                + " play=" + player.getPlayWhenReady() + " buffered=" + player.getBufferedPosition()
                                + " suppression=" + player.getPlaybackSuppressionReason());
                    }
                    if (player.getPlaybackState() == Player.STATE_READY) {
                        if (!ready) {
                            notifyPrepared(events);
                        } else if (pendingSeek) {
                            pendingSeek = false;
                            events.seekComplete(FilePreviewPlayer.this);
                        }
                    }
                    if (changes.contains(Player.EVENT_PLAYBACK_STATE_CHANGED)
                            && player.getPlaybackState() == Player.STATE_ENDED) {
                        events.completed(FilePreviewPlayer.this);
                    }
                }
                @Override public void onRenderedFirstFrame() {
                    notifyPrepared(events);
                    events.firstFrame(FilePreviewPlayer.this);
                }
                @Override public void onVideoSizeChanged(VideoSize size) {
                    events.sizeChanged(FilePreviewPlayer.this, size.width, size.height);
                }
                @Override public void onPlayerError(PlaybackException error) { events.failed(FilePreviewPlayer.this); }
            });
        }
    }

    private void notifyPrepared(Events events) {
        if (ready) return;
        ready = true;
        events.prepared(this);
    }

    void setDataSource(FileDescriptor file) throws IOException {
        if (platform != null) platform.setDataSource(file);
    }
    void prepareAsync() { if (hardware != null) hardware.prepare(); else platform.prepareAsync(); }
    void setSurface(Surface surface) {
        if (hardware != null) hardware.setVideoSurface(surface); else platform.setSurface(surface);
    }
    void setDisplay(SurfaceHolder holder) {
        if (hardware != null) hardware.setVideoSurfaceHolder(holder); else platform.setDisplay(holder);
    }
    void start() { if (hardware != null) hardware.play(); else platform.start(); }
    void pause() { if (hardware != null) hardware.pause(); else if (platform.isPlaying()) platform.pause(); }
    boolean isPlaying() { return hardware != null ? hardware.isPlaying() : platform.isPlaying(); }
    int getCurrentPosition() { return hardware != null ? position(hardware.getCurrentPosition()) : platform.getCurrentPosition(); }
    int getDuration() { return hardware != null ? position(hardware.getDuration()) : platform.getDuration(); }
    int getVideoWidth() { return hardware != null ? hardware.getVideoSize().width : platform.getVideoWidth(); }
    int getVideoHeight() { return hardware != null ? hardware.getVideoSize().height : platform.getVideoHeight(); }
    int getAudioSessionId() { return hardware != null ? hardware.getAudioSessionId() : platform.getAudioSessionId(); }
    void setVolume(float value) { if (hardware != null) hardware.setVolume(value); else platform.setVolume(value, value); }
    void setSpeed(float speed) {
        if (hardware != null) hardware.setPlaybackSpeed(speed);
        else platform.setPlaybackParams(platform.getPlaybackParams().setSpeed(speed));
    }
    void seekTo(int position) {
        if (hardware != null) {
            pendingSeek = true;
            hardware.seekTo(position);
        } else platform.seekTo((long) position, MediaPlayer.SEEK_CLOSEST);
    }
    void release() { if (hardware != null) hardware.release(); else platform.release(); }

    List<AudioTrack> audioTracks() {
        List<AudioTrack> result = new ArrayList<>();
        if (hardware != null) {
            for (Tracks.Group group : hardware.getCurrentTracks().getGroups()) {
                if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSupported(i)) continue;
                    int track = i;
                    result.add(new AudioTrack(group.getTrackFormat(i).language, group.isTrackSelected(i),
                            () -> hardware.setTrackSelectionParameters(hardware.getTrackSelectionParameters()
                                    .buildUpon().setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), track)).build())));
                }
            }
        } else {
            int selected = platform.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
            MediaPlayer.TrackInfo[] tracks = platform.getTrackInfo();
            for (int i = 0; i < tracks.length; i++) {
                if (tracks[i].getTrackType() != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) continue;
                int track = i;
                result.add(new AudioTrack(tracks[i].getLanguage(), i == selected, () -> platform.selectTrack(track)));
            }
        }
        return result;
    }

    private static int position(long ms) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, ms));
    }
}
