package dev.fastsearch.android;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.app.PictureInPictureUiState;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.text.TextUtils;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.MediaController;
import android.widget.SeekBar;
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
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

@OptIn(markerClass = UnstableApi.class)
public final class BrowserPlaybackActivity extends Activity {
    private static final String EXTRA_PLAYLIST = "videoPlaylist";
    private static final String EXTRA_AUDIO = "audioPlaylist";
    private static final String EXTRA_AGENT = "playbackAgent";
    private static final String EXTRA_ORIGIN = "playbackOrigin";
    private static final String EXTRA_LABEL = "playbackLabel";
    private static final String EXTRA_FILE = "playbackFile";
    static final String EXTRA_UNSEEN = "playbackPrivate";

    private ExoPlayer player;
    private PlayerView video;
    private LinearLayout toolbar;
    private ImageButton pictureInPicture;
    private ImageButton backgroundAudio;
    private TextView message;
    private FrameLayout anchor;
    private PlaybackControls controls;
    private ImageView pulse;
    private boolean fullscreen, holding;
    private final Runnable hideChrome = this::hideChromeWhilePlaying;
    private URI playlist;
    private URI audioPlaylist;
    /** The type of a single video file, or null for a stream made of pieces. */
    private String direct;
    /** A private window leaves no trace of what was watched. */
    private boolean unseen, returned;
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

    /** A single file that the page itself plays. */
    static Intent file(Context context, URI address, String mime, BrowserDownloadProtocol.PlaybackContext playback, String label) {
        return new Intent(context, BrowserPlaybackActivity.class).putExtra(EXTRA_PLAYLIST, address.toASCIIString()).putExtra(EXTRA_FILE, mime == null ? "video/*" : mime)
                .putExtra(EXTRA_ORIGIN, playback.origin).putExtra(EXTRA_AGENT, playback.userAgent).putExtra(EXTRA_LABEL, label);
    }

    @Override public void onCreate(Bundle saved) {
        UiTheme theme = UiTheme.apply(this);
        super.onCreate(saved);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        theme.bars(this);
        direct = getIntent().getStringExtra(EXTRA_FILE);
        unseen = getIntent().getBooleanExtra(EXTRA_UNSEEN, false);
        playlist = direct == null ? entry(getIntent().getStringExtra(EXTRA_PLAYLIST)) : single(getIntent().getStringExtra(EXTRA_PLAYLIST));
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
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new PlayerView(this);
        video.setUseController(false);
        video.setResizeMode(resizeMode);
        video.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1));

        anchor = new FrameLayout(this);
        anchor.setContentDescription(getText(R.string.browser_player_controls));
        root.addView(anchor, new FrameLayout.LayoutParams(-1, -1));
        pulse = new ImageView(this);
        pulse.setScaleType(ImageView.ScaleType.CENTER);
        pulse.setVisibility(View.INVISIBLE);
        pulse.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        anchor.addView(pulse, new FrameLayout.LayoutParams(dp(128), dp(128), Gravity.CENTER));

        toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xCC000000, 0x80000000, 0}));
        key(theme, R.drawable.ic_back, getString(R.string.browser_workspace_back_to_browser), this::finish);
        TextView title = new TextView(this);
        String label = getIntent().getStringExtra(EXTRA_LABEL);
        title.setText(TextUtils.isEmpty(label) ? getString(R.string.browser_interface_video) : label);
        title.setTextColor(Color.WHITE);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        title.setTextSize(16);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPaddingRelative(dp(8), 0, dp(16), 0);
        toolbar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        backgroundAudio = key(theme, R.drawable.ic_audio, getString(R.string.browser_audio_listen_background), this::continueAsBackgroundAudio);
        backgroundAudio.setVisibility(View.GONE);
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            pictureInPicture = key(theme, R.drawable.ic_pip, getString(R.string.browser_interface_pip), this::enterVideoWindow);
            pictureInPicture.setEnabled(false);
        }
        root.addView(toolbar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        controls = new PlaybackControls(this, true, this::handleBack, null, this::chooseSpeed, this::nextShape,
                () -> { fullscreen = !fullscreen; showChrome(); }, this::chooseTracks, this::liftSubtitles);
        controls.setAnchorView(anchor);
        controls.setMediaPlayer(new Transport());
        controls.setEnabled(false);

        message = new TextView(this);
        message.setTextColor(theme.ink);
        message.setTypeface(getResources().getFont(R.font.inter));
        message.setTextSize(15);
        message.setBackground(AppSheet.shape(theme.container, dp(24)));
        message.setPadding(dp(20), dp(14), dp(20), dp(14));
        message.setVisibility(View.GONE);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(message, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left = insets.getSystemWindowInsetLeft(), top = insets.getSystemWindowInsetTop();
            int right = insets.getSystemWindowInsetRight(), bottom = insets.getSystemWindowInsetBottom();
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = safe.left; top = safe.top; right = safe.right; bottom = safe.bottom;
            }
            toolbar.setPadding(left + dp(8), top + dp(4), right + dp(8), dp(28));
            controls.safeInsets(left, right, bottom);
            return insets;
        });
        setContentView(root);
        controls.presentation(shape(), fullscreen);
        gestures(theme);
        if (Build.VERSION.SDK_INT >= 33) listenForBack();
        showChrome();
    }

    private ImageButton key(UiTheme theme, int icon, String label, Runnable work) {
        ImageButton key = new ImageButton(this);
        key.setImageResource(icon);
        key.setPadding(dp(11), dp(11), dp(11), dp(11));
        IconShape.tonal(key, theme, icon, true, 42);
        IconShape.springy(key);
        key.setContentDescription(label);
        key.setTooltipText(label);
        key.setOnClickListener(view -> { TouchFeedback.play(view, TouchFeedback.Cue.TAP); work.run(); });
        toolbar.addView(key, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return key;
    }

    /** Tap for the controls, double tap to jump or pause, hold for double speed: the same as for files. */
    private void gestures(UiTheme theme) {
        GestureDetector taps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent event) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent event) {
                if (controls.isShowing()) hideChrome(); else showChrome();
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent event) {
                if (player == null) return true;
                int side = VideoControlsPolicy.seekSide(event.getX(), anchor.getWidth());
                if (side == 0) {
                    boolean playing = player.isPlaying();
                    controls.toggleFromGesture();
                    pulse(theme, 0, playing ? R.drawable.ic_pause : R.drawable.ic_play);
                } else {
                    player.seekTo(VideoControlsPolicy.seekBy((int) player.getCurrentPosition(), duration(), side));
                    pulse(theme, side, side < 0 ? R.drawable.ic_viewer_replay10 : R.drawable.ic_viewer_forward10);
                    controls.playbackChanged();
                }
                TouchFeedback.play(anchor, TouchFeedback.Cue.TAP);
                return true;
            }
            @Override public void onLongPress(MotionEvent event) {
                if (player == null || !player.isPlaying()) return;
                holding = true;
                player.setPlaybackSpeed(2f);
                hideChrome();
                pulse(theme, 0, R.drawable.ic_media_speed);
                TouchFeedback.play(anchor, TouchFeedback.Cue.TAP);
            }
        });
        anchor.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (holding && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                holding = false;
                if (player != null) player.setPlaybackSpeed(speed);
            }
            return taps.onTouchEvent(event);
        });
        // A remote or keyboard reaches the controls without touching the picture.
        anchor.setOnClickListener(view -> showChrome());
    }

    private void pulse(UiTheme theme, int side, int icon) {
        FrameLayout.LayoutParams spot = (FrameLayout.LayoutParams) pulse.getLayoutParams();
        spot.gravity = Gravity.CENTER_VERTICAL | (side < 0 ? Gravity.LEFT : side > 0 ? Gravity.RIGHT : Gravity.CENTER_HORIZONTAL);
        spot.leftMargin = spot.rightMargin = side == 0 ? 0 : dp(24);
        pulse.setLayoutParams(spot);
        pulse.setImageDrawable(IconShape.of(this, theme, icon, 76));
        pulse.animate().cancel();
        pulse.setVisibility(View.VISIBLE);
        pulse.setAlpha(1f);
        pulse.animate().alpha(0f).setStartDelay(420).setDuration(200).withEndAction(() -> pulse.setVisibility(View.INVISIBLE)).start();
    }

    private void showChrome() {
        if (toolbar == null || isInPictureInPictureMode()) return;
        toolbar.setVisibility(View.VISIBLE);
        controls.presentation(shape(), fullscreen);
        controls.show();
        systemBars(fullscreen);
        keepChrome();
    }

    private boolean waiting;
    private void keepChrome() {
        waiting = true;
        anchor.removeCallbacks(hideChrome);
        anchor.postDelayed(hideChrome, anchor.isInTouchMode() ? 3500 : 5000);
    }
    /** Subtitles stand above the controls while those are there. */
    private void liftSubtitles() {
        View words = video.getSubtitleView();
        if (words != null) words.animate().translationY(controls.isShowing() ? -dp(132) : 0).setDuration(160).start();
    }

    private void hideChromeWhilePlaying() {
        android.view.accessibility.AccessibilityManager access = getSystemService(android.view.accessibility.AccessibilityManager.class);
        boolean reading = access != null && access.isTouchExplorationEnabled();
        // Every key press starts the wait again, so a resting remote clears the screen like a resting finger does.
        // Loading counts as playing: a slow connection must not hold the controls on the screen.
        waiting = false;
        boolean going = player != null && player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED && player.getPlaybackState() != Player.STATE_IDLE;
        if (going && player.isPlaying() && !controls.isScrubbing() && !reading) hideChrome();
        else if (going) keepChrome();
    }

    private void hideChrome() {
        waiting = false;
        anchor.removeCallbacks(hideChrome);
        toolbar.setVisibility(View.GONE);
        controls.hide();
        systemBars(true);
    }

    private void systemBars(boolean hidden) {
        int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController bars = getWindow().getInsetsController();
            if (bars == null) return;
            bars.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (hidden) bars.hide(WindowInsets.Type.systemBars()); else bars.show(WindowInsets.Type.systemBars());
        } else {
            getWindow().getDecorView().setSystemUiVisibility(hidden ? flags | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : flags);
        }
    }

    private void handleBack() {
        if (!fullscreen) { finish(); return; }
        fullscreen = false;
        showChrome();
    }

    @Override public void onBackPressed() { handleBack(); }

    /** Newer Android versions report "back" only to whoever asked for it. */
    @androidx.annotation.RequiresApi(33)
    private void listenForBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        int key = event.getKeyCode();
        boolean steer = key == android.view.KeyEvent.KEYCODE_DPAD_CENTER || key == android.view.KeyEvent.KEYCODE_ENTER
                || key >= android.view.KeyEvent.KEYCODE_DPAD_UP && key <= android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
        if (controls != null && (key == android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || key == android.view.KeyEvent.KEYCODE_MEDIA_REWIND || key == android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || key == android.view.KeyEvent.KEYCODE_MEDIA_PLAY || key == android.view.KeyEvent.KEYCODE_MEDIA_PAUSE || key == android.view.KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD || key == android.view.KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD)) {
            keepChrome();
            return controls.dispatchKeyEvent(event);
        }
        if (steer && controls != null) {
            if (controls.remote(event)) { showChrome(); return true; }
            if (!controls.isShowing()) {
                if (event.getAction() == android.view.KeyEvent.ACTION_UP) { showChrome(); controls.playTarget().requestFocus(); }
                return true;
            }
            keepChrome();
        }
        return super.dispatchKeyEvent(event);
    }

    private VideoControlsPolicy.Aspect shape() {
        return resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM ? VideoControlsPolicy.Aspect.FILL
                : resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FILL ? VideoControlsPolicy.Aspect.STRETCH : VideoControlsPolicy.Aspect.FIT;
    }

    private void nextShape() {
        VideoControlsPolicy.Aspect next = shape().next();
        resizeMode = next == VideoControlsPolicy.Aspect.FILL ? AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                : next == VideoControlsPolicy.Aspect.STRETCH ? AspectRatioFrameLayout.RESIZE_MODE_FILL : AspectRatioFrameLayout.RESIZE_MODE_FIT;
        video.setResizeMode(resizeMode);
        showChrome();
    }

    private void chooseSpeed() {
        AppSheet sheet = new AppSheet(this, getString(R.string.player_speed));
        PlaybackSheetUi ui = new PlaybackSheetUi(sheet);
        TextView amount = ui.readout(R.drawable.ic_media_speed, getString(R.string.viewer_playback_rate));
        SeekBar slider = new Controls.Slider(this);
        slider.setContentDescription(getString(R.string.viewer_playback_speed_half_to_twice_normal));
        slider.setMax((VideoControlsPolicy.MAX_SPEED - VideoControlsPolicy.MIN_SPEED) / VideoControlsPolicy.STEP);
        slider.setKeyProgressIncrement(1);
        int now = VideoControlsPolicy.rate(speed);
        slider.setProgress((now - VideoControlsPolicy.MIN_SPEED) / VideoControlsPolicy.STEP);
        amount.setText(VideoControlsPolicy.label(now));
        ui.slider(slider);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                int value = VideoControlsPolicy.MIN_SPEED + progress * VideoControlsPolicy.STEP;
                speed = value / 100f;
                amount.setText(VideoControlsPolicy.label(value));
                if (player != null) player.setPlaybackSpeed(speed);
                controls.speed(speed);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        android.widget.Button reset = ui.footer(getString(R.string.viewer_reset_to_1x), false, null);
        reset.setOnClickListener(view -> slider.setProgress((100 - VideoControlsPolicy.MIN_SPEED) / VideoControlsPolicy.STEP));
        sheet.show();
    }

    private int duration() {
        long length = player == null ? 0 : player.getDuration();
        return length == C.TIME_UNSET ? 0 : (int) Math.min(Integer.MAX_VALUE, Math.max(0, length));
    }

    /** The shared controls speak to the browser's own player. */
    private final class Transport implements MediaController.MediaPlayerControl, PlaybackControls.Scrubber {
        @Override public void scrub(boolean on) { if (player != null) player.setScrubbingModeEnabled(on); }
        @Override public void start() {
            if (player == null) return;
            if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
            player.play();
        }
        @Override public void pause() { if (player != null) player.pause(); }
        @Override public int getDuration() { return duration(); }
        @Override public int getCurrentPosition() { return player == null ? 0 : (int) player.getCurrentPosition(); }
        @Override public void seekTo(int target) { if (player != null) player.seekTo(target); keepChrome(); }
        @Override public boolean isPlaying() {
            // While it loads, the button still offers "pause", and pressing it does pause.
            int state = player == null ? Player.STATE_IDLE : player.getPlaybackState();
            return player != null && player.getPlayWhenReady() && (state == Player.STATE_READY || state == Player.STATE_BUFFERING);
        }
        @Override public int getBufferPercentage() { return player == null ? 0 : player.getBufferedPercentage(); }
        @Override public boolean canPause() { return true; }
        @Override public boolean canSeekBackward() { return true; }
        @Override public boolean canSeekForward() { return true; }
        @Override public int getAudioSessionId() { return 0; }
    }

    @Override protected void onStart() {
        super.onStart();
        if (playlist == null || isFinishing()) return;
        player = createHardwarePlayer(this, true, false);
        if (!returned && !unseen) {
            returned = true;
            if (position == 0) position = StreamTuning.resume(this, playlist);
        }
        player.addListener(new Player.Listener() {
            @Override public void onPlayerError(PlaybackException error) {
                if (mend(error)) return;
                message.setText(R.string.browser_interface_playback_failed);
                message.setVisibility(View.VISIBLE);
                showChrome();
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) { mends = 0; message.setVisibility(View.GONE); if (!controls.isEnabled() && !controls.isInTouchMode()) controls.post(() -> controls.playTarget().requestFocus()); controls.setEnabled(true); controls.speed(speed); }
                controls.playbackChanged();
            }
            @Override public void onIsPlayingChanged(boolean playing) {
                video.setKeepScreenOn(playing);
                updatePictureInPicture();
                controls.playbackChanged();
                if (playing) { if (!waiting && controls.isShowing()) keepChrome(); } else if (player != null && !player.getPlayWhenReady()) showChrome();
            }
            @Override public void onTracksChanged(Tracks tracks) {
                backgroundAudio.setVisibility(tracks.isTypeSelected(C.TRACK_TYPE_AUDIO) ? View.VISIBLE : View.GONE);
            }
            @Override public void onVideoSizeChanged(VideoSize size) { updatePictureInPicture(); }
        });
        video.setPlayer(player);
        player.setPlaybackSpeed(speed);
        player.setMediaSource(hlsSource(playlist, audioPlaylist, true), position);
        player.setPlayWhenReady(shouldPlay);
        player.prepare();
        showChrome();
    }

    /** @param keep false for sound in the background, which goes on after this screen took its storage with it */
    private MediaSource hlsSource(URI primary, URI alternateAudio, boolean keep) {
        BrowserDownloadProtocol.PlaybackContext authorized = playback;
        DataSource.Factory data = () -> new PublicHlsSource(authorized);
        if (direct != null) return new ProgressiveMediaSource.Factory(keep ? kept(data) : data).createMediaSource(MediaItem.fromUri(primary.toASCIIString()));
        // Lists of a live stream change all the time; only the pieces themselves are kept.
        DataSource.Factory pieces = keep ? kept(data) : data;
        HlsMediaSource.Factory hls = new HlsMediaSource.Factory(type -> (type == C.DATA_TYPE_MEDIA || type == C.DATA_TYPE_MEDIA_INITIALIZATION ? pieces : data).createDataSource())
                .setAllowChunklessPreparation(true);
        MediaSource source = hls.createMediaSource(hlsItem(primary));
        return alternateAudio == null ? source
                : new MergingMediaSource(true, true, source, hls.createMediaSource(hlsItem(alternateAudio)));
    }

    private DataSource.Factory pieces;
    private DataSource.Factory kept(DataSource.Factory network) {
        if (pieces == null) pieces = StreamTuning.open(this, network);
        return pieces;
    }

    /** Quality, language and subtitles, as far as the video has a choice. */
    private void chooseTracks() {
        if (player == null) return;
        AppSheet sheet = new AppSheet(this, getString(R.string.playback_controls_more_playback_options));
        ToolScreenStyle ui = new ToolScreenStyle(this, sheet.theme);
        androidx.media3.common.TrackSelectionParameters now = player.getTrackSelectionParameters();
        int[] kinds = {C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT};
        int[] names = {R.string.stream_quality, R.string.stream_language, R.string.stream_subtitles};
        int[] icons = {R.drawable.ic_type_video, R.drawable.ic_volume, R.drawable.ic_type_text};
        for (int k = 0; k < kinds.length; k++) {
            int kind = kinds[k];
            List<Tracks.Group> groups = new ArrayList<>();
            int count = 0;
            for (Tracks.Group group : player.getCurrentTracks().getGroups()) if (group.getType() == kind) { groups.add(group); count += group.length; }
            if (count < (kind == C.TRACK_TYPE_TEXT ? 1 : 2)) continue;
            boolean chosen = false;
            for (Tracks.Group group : groups) chosen |= now.overrides.containsKey(group.getMediaTrackGroup());
            boolean off = now.disabledTrackTypes.contains(kind) || kind == C.TRACK_TYPE_TEXT && !chosen;
            ui.add(sheet.content, ui.title(getString(names[k]), 14), sheet.content.getChildCount() == 0 ? 0 : 14);
            ui.add(sheet.content, option(ui, sheet, icons[k], getString(kind == C.TRACK_TYPE_TEXT ? R.string.stream_off : R.string.stream_auto), kind == C.TRACK_TYPE_TEXT ? off : !chosen,
                    () -> player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(kind).build())), 6);
            List<Object[]> tracks = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (Tracks.Group group : groups) for (int i = 0; i < group.length; i++) if (group.isTrackSupported(i)) tracks.add(new Object[]{group, i, group.getTrackFormat(i)});
            tracks.sort((a, b) -> { androidx.media3.common.Format x = (androidx.media3.common.Format) a[2], y = (androidx.media3.common.Format) b[2]; return y.height != x.height ? Integer.compare(y.height, x.height) : Integer.compare(y.bitrate, x.bitrate); });
            for (Object[] track : tracks) {
                androidx.media3.common.Format format = (androidx.media3.common.Format) track[2];
                String label = kind == C.TRACK_TYPE_VIDEO ? format.height > 0 ? format.height + "p" + (format.frameRate > 40 ? Math.round(format.frameRate) : "") : Math.round(format.bitrate / 100_000f) / 10f + " Mbit/s"
                        : format.label != null ? format.label : format.language == null ? getString(names[k]) + " " + (seen.size() + 1) : java.util.Locale.forLanguageTag(format.language).getDisplayLanguage();
                if (!seen.add(label)) continue;
                Tracks.Group group = (Tracks.Group) track[0];
                int index = (int) track[1];
                androidx.media3.common.TrackSelectionOverride active = now.overrides.get(group.getMediaTrackGroup());
                ui.add(sheet.content, option(ui, sheet, icons[k], label, active != null && active.trackIndices.contains(index), () -> player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .setTrackTypeDisabled(kind, false).setOverrideForType(new androidx.media3.common.TrackSelectionOverride(group.getMediaTrackGroup(), index)).build())), 6);
            }
        }
        if (sheet.content.getChildCount() == 0) sheet.content.addView(ui.text(getString(R.string.stream_one_quality), 14, sheet.theme.muted));
        sheet.show();
    }
    private View option(ToolScreenStyle ui, AppSheet sheet, int icon, String label, boolean on, Runnable action) {
        LinearLayout row = ui.row(IconShape.of(this, sheet.theme, on ? R.drawable.ic_check : icon, 38), label, null, null, () -> { action.run(); sheet.dismiss(); });
        row.setMinimumHeight(dp(56));
        if (on) row.setBackground(AppSheet.shape(IconShape.container(sheet.theme, IconShape.GREEN), dp(24)));
        return row;
    }

    private int mends;
    /** Short breaks in the network and formats that are too heavy are handled without asking. */
    private boolean mend(PlaybackException error) {
        if (player == null || mends >= 4) return false;
        int code = error.errorCode;
        if (code == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) player.seekToDefaultPosition();
        else if (code >= 4000 && code < 5000) {
            int height = player.getVideoSize().height, next = height > 1080 || height == 0 && mends == 0 ? 1080 : height > 720 || mends == 1 ? 720 : 480;
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO).setMaxVideoSize(Integer.MAX_VALUE, next).build());
        } else if (code < 2000 || code >= 3000) return false;
        ExoPlayer broken = player;
        anchor.postDelayed(() -> { if (player == broken) player.prepare(); }, 400L << mends++);
        return true;
    }

    private void continueAsBackgroundAudio() {
        if (player == null || isInPictureInPictureMode() || !player.getCurrentTracks().isTypeSelected(C.TRACK_TYPE_AUDIO)) return;
        URI source = audioPlaylist == null ? playlist : audioPlaylist;
        if (BrowserBackgroundPlaybackService.begin(this, hlsSource(source, null, false), player.getCurrentPosition(),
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
            anchor.removeCallbacks(hideChrome);
            controls.hide();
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
        if (!unseen && player.getPlaybackState() != Player.STATE_IDLE) StreamTuning.remember(this, playlist, player.getPlaybackState() == Player.STATE_ENDED ? 0 : position, player.getDuration());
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
        if(toolbar==null)return;
        if(inWindow){anchor.removeCallbacks(hideChrome);toolbar.setVisibility(View.GONE);controls.hide();}
        else showChrome();
    }

    private static MediaItem hlsItem(URI address) {
        return new MediaItem.Builder().setUri(address.toASCIIString()).setMimeType(MimeTypes.APPLICATION_M3U8).build();
    }

    static ExoPlayer createHardwarePlayer(Context context, boolean manageFocus, boolean synchronousCodecs) {
        ExoPlayer player = StreamTuning.player(context, hardwareRenderers(context, synchronousCodecs));
        player.setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), manageFocus);
        return player;
    }

    static DefaultRenderersFactory hardwareRenderers(Context context, boolean synchronousCodecs) {
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context).setEnableDecoderFallback(true);
        if (synchronousCodecs) renderers.forceDisableMediaCodecAsynchronousQueueing();
        return renderers;
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (pieces != null) { pieces = null; StreamTuning.close(this); }
    }

    private static URI entry(String raw) {
        if (raw == null) return null;
        try { return BrowserHlsPlan.entryAddress(URI.create(raw), true); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private static URI single(String raw) {
        try { return raw == null ? null : BrowserDownloadProtocol.capturedAddress(URI.create(raw)); }
        catch (IllegalArgumentException invalid) { return null; }
    }

    private int dp(int amount) {
        return Math.round(getResources().getDisplayMetrics().density * amount);
    }

    /** Uses the same anonymous public HTTPS transport as the browser's HLS inspection. */
    private static final class PublicHlsSource extends BaseDataSource {
        private BrowserHlsTransfer.Response reply;
        private InputStream stream;
        private Uri address;
        private long remaining;
        /** Whether nothing follows on the connection once the wanted bytes are read. */
        private boolean opened, whole;

        private final BrowserDownloadProtocol.PlaybackContext playback;

        PublicHlsSource(BrowserDownloadProtocol.PlaybackContext playback) {
            super(true);
            this.playback = playback;
        }

        @Override public long open(DataSpec spec) throws IOException {
            transferInitializing(spec);
            URI target;
            try { target = BrowserDownloadProtocol.capturedAddress(URI.create(spec.uri.toString())); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid stream address."); }
            if (target == null || spec.httpMethod != DataSpec.HTTP_METHOD_GET) throw new IOException("Unsupported stream request.");
            boolean part = spec.position > 0 || spec.length != C.LENGTH_UNSET;
            long last = spec.length == C.LENGTH_UNSET ? -1 : spec.position + spec.length - 1;
            reply = StreamLinks.open(target, playback, part ? spec.position : -1, last, PublicHlsSource::checkInterrupted);
            whole = false;
            try {
                if (part && reply.head.status == 416) throw new androidx.media3.datasource.DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE);
                long partial = part ? BrowserDownloadProtocol.streamPart(reply.head, spec.position) : -1;
                if (partial >= 0) {
                    remaining = partial;
                    stream = reply.body;
                    whole = true;
                    address = Uri.parse(reply.finalAddress.toASCIIString());
                    opened = true;
                    transferStarted(spec);
                    return remaining;
                }
                // Without parts, everything before the wanted place has to be read; that is only sensible for a little.
                if (part && spec.position > 4 << 20) throw new IOException("This server does not support jumping in a video.");
                if (reply.head.status != 200) throw new IOException("Stream server returned HTTP " + reply.head.status);
                if (reply.head.get("transfer-encoding") == null) {
                    remaining = BrowserDownloadProtocol.playbackLength(reply.head);
                    stream = reply.body;
                    whole = spec.length == C.LENGTH_UNSET;
                } else {
                    stream = BrowserDownloadProtocol.chunkedMediaBody(reply.head, reply.body, PublicHlsSource::checkInterrupted);
                    remaining = C.LENGTH_UNSET;
                }
                for (long skip = spec.position; skip > 0; skip--) {
                    if (stream.read() < 0) throw new EOFException("Incomplete stream response.");
                    if (remaining > 0) remaining--;
                }
                if (spec.length != C.LENGTH_UNSET) remaining = remaining < 0 ? spec.length : Math.min(remaining, spec.length);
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
                if (reply != null) {
                    if (whole && remaining == 0) reply.finish();
                    reply.close();
                }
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
