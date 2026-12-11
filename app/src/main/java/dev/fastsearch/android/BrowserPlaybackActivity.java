package dev.fastsearch.android;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.app.PictureInPictureUiState;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.text.TextUtils;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.BaseDataSource;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;

@OptIn(markerClass = UnstableApi.class)
public final class BrowserPlaybackActivity extends Activity {
    private static final String EXTRA_PLAYLIST = "videoPlaylist";
    private static final String EXTRA_AUDIO = "audioPlaylist";
    private static final String EXTRA_AGENT = "playbackAgent";
    private static final String EXTRA_ORIGIN = "playbackOrigin";
    private static final String EXTRA_LABEL = "playbackLabel";

    private ExoPlayer player;
    private PlayerView video;
    private LinearLayout toolbar;
    private ImageButton pictureInPicture;
    private ImageButton backgroundAudio;
    private TextView message;
    private URI playlist;
    private URI audioPlaylist;
    private BrowserDownloadProtocol.PlaybackContext playback;
    private long position;
    private boolean shouldPlay = true;
    private float speed = 1f;
    private int resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT;

    static Intent intent(Context context, BrowserHlsPlan.Playlist plan,
            BrowserDownloadProtocol.PlaybackContext playback, String label) {
        Intent intent = new Intent(context, BrowserPlaybackActivity.class)
                .putExtra(EXTRA_PLAYLIST, plan.uri.toASCIIString())
                .putExtra(EXTRA_ORIGIN, playback.origin)
                .putExtra(EXTRA_AGENT, playback.userAgent)
                .putExtra(EXTRA_LABEL, label);
        if (plan.audio != null) intent.putExtra(EXTRA_AUDIO, plan.audio.uri.toASCIIString());
        return intent;
    }

    @Override public void onCreate(Bundle saved) {
        UiTheme theme = UiTheme.apply(this);
        super.onCreate(saved);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        theme.bars(this);
        playlist = entry(getIntent().getStringExtra(EXTRA_PLAYLIST));
        String audio = getIntent().getStringExtra(EXTRA_AUDIO);
        audioPlaylist = entry(audio);
        if (playlist == null || (audio != null && audioPlaylist == null)) {
            finish();
            return;
        }
        URI origin = BrowserRules.browsingHttps(getIntent().getStringExtra(EXTRA_ORIGIN));
        playback = new BrowserDownloadProtocol.PlaybackContext(origin, getIntent().getStringExtra(EXTRA_AGENT));
        if (saved == null) BrowserBackgroundPlaybackService.stopCurrent(this);
        if (saved != null) {
            position = saved.getLong("position");
            shouldPlay = saved.getBoolean("playing", true);
            speed = saved.getFloat("speed", 1f);
            resizeMode = saved.getInt("resizeMode", AspectRatioFrameLayout.RESIZE_MODE_FIT);
        }
        createView(theme);
    }

    private void createView(UiTheme theme) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(theme.surface);
        toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackgroundColor(theme.chrome);
        ImageButton back = new ImageButton(this);
        back.setImageResource(R.drawable.ic_back);
        back.setColorFilter(theme.ink);
        back.setBackgroundColor(theme.chrome);
        back.setContentDescription(getText(R.string.browser_workspace_back_to_browser));
        back.setOnClickListener(view -> finish());
        toolbar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView title = new TextView(this);
        String label = getIntent().getStringExtra(EXTRA_LABEL);
        title.setText(TextUtils.isEmpty(label) ? getString(R.string.browser_interface_video) : label);
        title.setTextColor(theme.ink);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        title.setTextSize(16);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPaddingRelative(dp(8), 0, dp(16), 0);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        backgroundAudio = new ImageButton(this);
        backgroundAudio.setImageResource(R.drawable.ic_audio);
        backgroundAudio.setColorFilter(theme.ink);
        backgroundAudio.setBackgroundColor(theme.chrome);
        backgroundAudio.setContentDescription(getText(R.string.browser_audio_listen_background));
        backgroundAudio.setVisibility(View.GONE);
        backgroundAudio.setOnClickListener(view -> continueAsBackgroundAudio());
        toolbar.addView(backgroundAudio, new LinearLayout.LayoutParams(dp(48), dp(48)));
        ImageButton controls=new ImageButton(this);
        controls.setImageResource(R.drawable.ic_options);
        controls.setColorFilter(theme.ink);
        controls.setBackgroundColor(theme.chrome);
        controls.setContentDescription(getString(R.string.browser_player_controls));
        controls.setOnClickListener(view->showPlayerControls(theme));
        toolbar.addView(controls,new LinearLayout.LayoutParams(dp(48),dp(48)));
        if(getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)){
            pictureInPicture=new ImageButton(this);
            pictureInPicture.setImageResource(R.drawable.ic_pip);
            pictureInPicture.setColorFilter(theme.ink);
            pictureInPicture.setBackgroundColor(theme.chrome);
            pictureInPicture.setContentDescription(getString(R.string.browser_interface_pip));
            pictureInPicture.setEnabled(false);
            pictureInPicture.setOnClickListener(view->enterVideoWindow());
            toolbar.addView(pictureInPicture,new LinearLayout.LayoutParams(dp(48),dp(48)));
        }
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(48)));

        FrameLayout content = new FrameLayout(this);
        video = new PlayerView(this);
        video.setResizeMode(resizeMode);
        video.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        content.addView(video, new FrameLayout.LayoutParams(-1, -1));
        message = new TextView(this);
        message.setTextColor(theme.ink);
        message.setBackgroundColor(theme.chrome);
        message.setPadding(dp(16), dp(12), dp(16), dp(12));
        message.setVisibility(View.GONE);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(message, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private void showPlayerControls(UiTheme theme){
        AppSheet sheet=new AppSheet(this,getString(R.string.browser_player_controls));
        float activeSpeed=player==null?speed:player.getPlaybackParameters().speed;
        int[] modes={AspectRatioFrameLayout.RESIZE_MODE_FIT,AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
                AspectRatioFrameLayout.RESIZE_MODE_FILL};
        int[] labels={R.string.browser_player_fit,R.string.browser_player_crop,R.string.browser_player_stretch};
        for(int i=0;i<modes.length;i++){
            int mode=modes[i];
            playerOption(sheet,theme,getString(labels[i]),mode==resizeMode,()->{
                resizeMode=mode;
                video.setResizeMode(mode);
            });
        }
        for(float option:new float[]{0.5f,0.75f,1f,1.25f,1.5f,2f}){
            String amount=java.text.NumberFormat.getNumberInstance().format(option);
            playerOption(sheet,theme,getString(R.string.browser_player_speed,amount),option==activeSpeed,()->{
                speed=option;
                if(player!=null)player.setPlaybackSpeed(option);
            });
        }
        sheet.action(getString(R.string.browser_workspace_done),false,false,null);
        sheet.show();
    }

    private void playerOption(AppSheet sheet,UiTheme theme,String title,boolean selected,Runnable apply){
        TextView row=sheet.text(title,14,theme.ink);
        row.setPaddingRelative(dp(16),0,dp(16),0);
        row.setSelected(selected);
        GroupedSurface.bind(row,theme,GroupedSurface.SINGLE,selected);
        sheet.content.addView(row,new LinearLayout.LayoutParams(-1,dp(44)));
        row.setOnClickListener(view->{apply.run();sheet.dismiss();});
    }

    @Override protected void onStart() {
        super.onStart();
        if (playlist == null || isFinishing()) return;
        player = createHardwarePlayer(this, true, false);
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException error) {
                message.setText(R.string.browser_interface_playback_failed);
                message.setVisibility(View.VISIBLE);
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) message.setVisibility(View.GONE);
            }
            @Override public void onIsPlayingChanged(boolean playing) {
                video.setKeepScreenOn(playing);
                updatePictureInPicture();
            }
            @Override public void onTracksChanged(Tracks tracks) {
                backgroundAudio.setVisibility(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) ? View.VISIBLE : View.GONE);
            }
            @Override public void onVideoSizeChanged(VideoSize size) { updatePictureInPicture(); }
        });
        video.setPlayer(player);
        player.setPlaybackSpeed(speed);
        player.setMediaSource(hlsSource(playlist, audioPlaylist), position);
        player.setPlayWhenReady(shouldPlay);
        player.prepare();
    }

    private MediaSource hlsSource(URI primary, URI alternateAudio) {
        BrowserDownloadProtocol.PlaybackContext authorized = playback;
        DataSource.Factory data = () -> new PublicHlsSource(authorized);
        HlsMediaSource.Factory hls = new HlsMediaSource.Factory(data);
        MediaSource source = hls.createMediaSource(hlsItem(primary));
        return alternateAudio == null ? source
                : new MergingMediaSource(true, true, source, hls.createMediaSource(hlsItem(alternateAudio)));
    }

    private void continueAsBackgroundAudio() {
        if (player == null || isInPictureInPictureMode() || !player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_AUDIO)) return;
        URI source = audioPlaylist == null ? playlist : audioPlaylist;
        if (BrowserBackgroundPlaybackService.begin(this, hlsSource(source, null), player.getCurrentPosition(),
                player.getPlaybackParameters())) {
            player.pause();
            finish();
        } else {
            android.widget.Toast.makeText(this, R.string.browser_audio_failed, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onSaveInstanceState(Bundle saved) {
        rememberPlayback();
        saved.putLong("position", position);
        saved.putBoolean("playing", shouldPlay);
        saved.putFloat("speed",speed);
        saved.putInt("resizeMode",resizeMode);
        super.onSaveInstanceState(saved);
    }

    @Override protected void onStop() {
        rememberPlayback();
        if (player != null) {
            video.setPlayer(null);
            video.setKeepScreenOn(false);
            player.release();
            player = null;
        }
        super.onStop();
    }

    private void rememberPlayback() {
        if (player == null) return;
        speed=player.getPlaybackParameters().speed;
        position = player.getCurrentPosition();
        shouldPlay = player.getPlayWhenReady();
    }

    private void updatePictureInPicture(){
        if(pictureInPicture!=null){
            boolean available=player!=null&&player.isPlaying()&&player.getVideoSize().width>0;
            pictureInPicture.setEnabled(available);
            pictureInPicture.setAlpha(available?1f:.45f);
        }
    }

    private void enterVideoWindow(){
        if(player==null||!player.isPlaying()||isInPictureInPictureMode())return;
        VideoSize size=player.getVideoSize();
        if(size.width==0||size.height==0)return;
        PictureInPictureParams.Builder params=new PictureInPictureParams.Builder();
        // PiP is an explicit user action, not an automatic response to leaving the app.
        if(Build.VERSION.SDK_INT>=31)params.setAutoEnterEnabled(false);
        float aspect=size.width*size.pixelWidthHeightRatio/size.height;
        params.setAspectRatio(new Rational(Math.round(Math.max(.42f,Math.min(2.38f,aspect))*1000),1000));
        Rect bounds=new Rect();
        View surface=video.getVideoSurfaceView();
        if(surface!=null&&surface.getGlobalVisibleRect(bounds))params.setSourceRectHint(bounds);
        try{
            if(enterPictureInPictureMode(params.build()))return;
        }catch(IllegalStateException|SecurityException unavailable){/* Android can disable the feature for this app. */}
        setVideoWindowUi(false);
        android.widget.Toast.makeText(this,R.string.browser_interface_pip_unavailable,android.widget.Toast.LENGTH_SHORT).show();
    }

    @androidx.annotation.RequiresApi(35)
    @Override public void onPictureInPictureUiStateChanged(PictureInPictureUiState state){
        super.onPictureInPictureUiStateChanged(state);
        if(state.isTransitioningToPip())setVideoWindowUi(true);
    }

    @Override public void onPictureInPictureModeChanged(boolean inWindow,Configuration configuration){
        super.onPictureInPictureModeChanged(inWindow,configuration);
        setVideoWindowUi(inWindow);
    }

    private void setVideoWindowUi(boolean inWindow){
        if(toolbar!=null)toolbar.setVisibility(inWindow?View.GONE:View.VISIBLE);
        if(video!=null){
            video.setUseController(!inWindow);
            if(!inWindow)video.showController();
        }
    }

    private static MediaItem hlsItem(URI address) {
        return new MediaItem.Builder().setUri(address.toASCIIString()).setMimeType(MimeTypes.APPLICATION_M3U8).build();
    }

    static ExoPlayer createHardwarePlayer(Context context, boolean manageFocus, boolean synchronousCodecs) {
        ExoPlayer player = new ExoPlayer.Builder(context, hardwareRenderers(context, synchronousCodecs)).build();
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), manageFocus);
        return player;
    }

    static DefaultRenderersFactory hardwareRenderers(Context context, boolean synchronousCodecs) {
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context).setEnableDecoderFallback(true);
        if (synchronousCodecs) renderers.forceDisableMediaCodecAsynchronousQueueing();
        return renderers;
    }

    private static URI entry(String raw) {
        if (raw == null) return null;
        try { return BrowserHlsPlan.entryAddress(URI.create(raw), true); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private int dp(int amount) {
        return Math.round(getResources().getDisplayMetrics().density * amount);
    }

    /** Uses the same anonymous public HTTPS transport as the browser's HLS inspection. */
    private static final class PublicHlsSource extends BaseDataSource {
        private final BrowserHlsTransfer.Client client;
        private BrowserHlsTransfer.Response reply;
        private InputStream stream;
        private Uri address;
        private long remaining;
        private boolean opened;

        PublicHlsSource(BrowserDownloadProtocol.PlaybackContext playback) {
            super(true);
            client = BrowserHlsTransfer.publicClient(socket -> {}, playback);
        }

        @Override public long open(DataSpec spec) throws IOException {
            transferInitializing(spec);
            URI target;
            try { target = BrowserDownloadProtocol.capturedAddress(URI.create(spec.uri.toString())); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid stream address."); }
            if (target == null || spec.httpMethod != DataSpec.HTTP_METHOD_GET || spec.position != 0
                    || spec.length != C.LENGTH_UNSET || !spec.httpRequestHeaders.isEmpty()) {
                throw new IOException("Unsupported stream request.");
            }
            reply = client.open(target, PublicHlsSource::checkInterrupted);
            try {
                if (reply.head.status != 200) throw new IOException("Stream server returned HTTP " + reply.head.status);
                if (reply.head.get("transfer-encoding") == null) {
                    remaining = BrowserDownloadProtocol.playbackLength(reply.head);
                    stream = reply.body;
                } else {
                    stream = BrowserDownloadProtocol.chunkedMediaBody(reply.head, reply.body, PublicHlsSource::checkInterrupted);
                    remaining = C.LENGTH_UNSET;
                }
                address = Uri.parse(reply.finalAddress.toASCIIString());
                opened = true;
                transferStarted(spec);
                return remaining;
            } catch (IOException failure) {
                close();
                throw failure;
            }
        }

        @Override public int read(byte[] target, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return C.RESULT_END_OF_INPUT;
            checkInterrupted();
            int count = stream.read(target, offset, remaining < 0 ? length : (int) Math.min(remaining, length));
            if (count == -1 && remaining > 0) throw new EOFException("Incomplete stream response.");
            if (count > 0) {
                if (remaining > 0) remaining -= count;
                bytesTransferred(count);
            }
            return count;
        }

        @Override public Uri getUri() { return address; }

        @Override public void close() throws IOException {
            try {
                if (reply != null) reply.close();
            } finally {
                reply = null;
                stream = null;
                address = null;
                if (opened) {
                    opened = false;
                    transferEnded();
                }
            }
        }

        private static void checkInterrupted() throws InterruptedIOException {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        }
    }
}
