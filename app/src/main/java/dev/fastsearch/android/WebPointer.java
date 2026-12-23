package dev.fastsearch.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

/**
 * Any web page with a remote control. A short press jumps to the next link or button in that direction, holding the key
 * moves freely and faster over time, and the middle key touches the page, so sites need no support for remotes.
 */
final class WebPointer extends View implements Choreographer.FrameCallback {
    interface Screen {
        /** The page that is shown, or null when something else has the focus. */
        WebView page();
        /** What a page shows in full screen, or null. */
        View fullscreen();
        /** The pointer left the page at the top. */
        void leaveTop();
        void menu();
    }
    private static final String NEAREST = "(function(dx,dy,px,py){var v=window.visualViewport||{offsetLeft:0,offsetTop:0,width:innerWidth,height:innerHeight},W=v.width,H=v.height,"
            + "x=px*W+v.offsetLeft,y=py*H+v.offsetTop,b=null,s=1e9,"
            + "l=document.querySelectorAll('a[href],button,input,select,textarea,summary,video,audio,[role=button],[role=link],[role=tab],[role=menuitem],[role=option],[onclick],[tabindex]:not([tabindex=\"-1\"])');"
            + "for(var i=0;i<l.length&&i<6000;i++){var r=l[i].getBoundingClientRect();if(r.width<4||r.height<4||r.bottom<v.offsetTop+2||r.top>v.offsetTop+H-2||r.right<v.offsetLeft+2||r.left>v.offsetLeft+W-2)continue;"
            + "var cx=Math.min(Math.max(r.left+r.width/2,v.offsetLeft+4),v.offsetLeft+W-4),cy=Math.min(Math.max(r.top+r.height/2,v.offsetTop+4),v.offsetTop+H-4),"
            + "a=(cx-x)*dx+(cy-y)*dy,c=dx?Math.max(0,Math.max(r.top-y,y-r.bottom)):Math.max(0,Math.max(r.left-x,x-r.right));"
            + "if(a<6||(dx?(r.left<=x&&r.right>=x):(r.top<=y&&r.bottom>=y)))continue;if(c>a*2.5+30)continue;var n=a+c*2.2+Math.abs(dx?cy-y:cx-x)*.25;"
            + "if(n<s){var t=document.elementFromPoint(cx,cy);if(t&&(l[i].contains(t)||t.contains(l[i]))){s=n;b=[(cx-v.offsetLeft)/W,(cy-v.offsetTop)/H]}}}"
            + "return b&&s<(dx?W*.8:H*.6)?b[0]+','+b[1]:''})";
    private static final String VIDEO = "(function(seek,mode){var f=document.fullscreenElement||document.webkitFullscreenElement,v=f&&(f.tagName=='VIDEO'?f:f.querySelector('video'));"
            + "if(!v){var a=[].slice.call(document.querySelectorAll('video')).filter(function(e){return e.readyState>0});a.sort(function(p,q){return q.clientWidth*q.clientHeight-p.clientWidth*p.clientHeight});v=a[0]}"
            + "if(!v)return '';if(seek){var e=isFinite(v.duration)?v.duration:1e9;v.currentTime=Math.max(0,Math.min(e-1,v.currentTime+seek))}"
            + "var go=mode==2||mode==0&&v.paused;if(!seek){if(go)v.play();else v.pause()}return (seek?v.paused:!go)+','+Math.floor(v.currentTime)+','+(isFinite(v.duration)?Math.floor(v.duration):0)})";

    private final Screen screen;
    private final TextView note;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int accent;
    private final float density;
    private float x = -1, y = -1, glideX = -1, glideY = -1;
    private int dx, dy;
    private long began, frame, pressed;
    private boolean running, moved, blind;
    private WebView asked;
    private final Runnable rest = () -> animate().alpha(0).setDuration(400);
    private final Runnable quiet;

    WebPointer(Context context, UiTheme theme, TextView note, Screen screen) {
        super(context);
        this.screen = screen; this.note = note;
        accent = theme.accent;
        density = getResources().getDisplayMetrics().density;
        quiet = () -> note.setVisibility(GONE);
        setFocusable(false); setClickable(false); setAlpha(0);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    /** A real keyboard moves pages with its arrows already; remotes and game pads get the pointer. */
    static boolean remote(Context context, KeyEvent event) {
        if (UiTheme.television(context)) return true;
        InputDevice device = event.getDevice();
        return device != null && !device.isVirtual() && device.getKeyboardType() != InputDevice.KEYBOARD_TYPE_ALPHABETIC && (event.getSource() & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
    }

    boolean key(KeyEvent event) {
        View full = screen.fullscreen();
        WebView page = screen.page();
        if (page == null) { stop(); return false; }
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_PLAY: case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (down && event.getRepeatCount() == 0) video(page, 0, code == KeyEvent.KEYCODE_MEDIA_PLAY ? 2 : code == KeyEvent.KEYCODE_MEDIA_PAUSE ? 1 : 0, false);
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: case KeyEvent.KEYCODE_MEDIA_REWIND: case KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD: case KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD:
                if (down && event.getRepeatCount() % 4 == 0) video(page, (code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || code == KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD ? 1 : -1) * step(event), 0, false);
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (!down && full == null) screen.menu();
                return full == null;
            case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_CHANNEL_DOWN: case KeyEvent.KEYCODE_PAGE_UP: case KeyEvent.KEYCODE_PAGE_DOWN:
                if (full != null) return false;
                boolean up = code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP;
                if (down) { if (up) page.pageUp(event.isLongPress()); else page.pageDown(event.isLongPress()); }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN: {
                int right = code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 0, below = code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 0;
                if (full != null && !blind) {
                    if (down && right != 0 && event.getRepeatCount() % 4 == 0) video(page, right * step(event), 0, true);
                    return true;
                }
                if (down) {
                    if (event.getRepeatCount() > 0 && running) return true;
                    if (below < 0 && full == null && y <= 2 * density && !page.canScrollVertically(-1)) { stop(); setAlpha(0); screen.leaveTop(); return true; }
                    dx = right; dy = below; moved = false; glideX = -1; began = frame = SystemClock.uptimeMillis(); running = true;
                    wake(); Choreographer.getInstance().removeFrameCallback(this); Choreographer.getInstance().postFrameCallback(this);
                } else if (running) {
                    boolean tapped = !moved;
                    running = false;
                    if (tapped) jump(page, full, right, below);
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: case KeyEvent.KEYCODE_BUTTON_A:
                if (full != null && !blind) { if (down && event.getRepeatCount() == 0) video(page, 0, 0, true); return true; }
                if (down && event.getRepeatCount() > 0) return true;
                wake();
                if (down) pressed = SystemClock.uptimeMillis(); else if (pressed == 0) return true;
                touch(full == null ? page : full, down ? MotionEvent.ACTION_DOWN : MotionEvent.ACTION_UP);
                if (!down) pressed = 0;
                invalidate();
                return true;
            default: return false;
        }
    }
    /** Holding the key goes further with every step, as on a video service. */
    private static int step(KeyEvent event) { return event.getRepeatCount() < 8 ? 10 : event.getRepeatCount() < 24 ? 30 : 60; }

    void stop() {
        if (pressed != 0) { View page = screen.fullscreen() != null ? screen.fullscreen() : screen.page(); if (page != null) touch(page, MotionEvent.ACTION_CANCEL); pressed = 0; }
        running = false; glideX = -1;
    }
    void fullscreenChanged() { blind = false; stop(); removeCallbacks(rest); setAlpha(0); }

    private void wake() {
        View around = getWidth() > 0 || !(getParent() instanceof View) ? this : (View) getParent();
        if (x < 0 || x > around.getWidth() || y > around.getHeight()) { x = around.getWidth() / 2f; y = around.getHeight() / 3f; }
        removeCallbacks(rest); animate().cancel(); setAlpha(1); postDelayed(rest, 5_000); invalidate();
    }

    @Override public void doFrame(long nanos) {
        if (!isAttachedToWindow()) { running = false; return; }
        long now = SystemClock.uptimeMillis();
        float passed = Math.min(50, now - frame) / 1000f;
        frame = now;
        if (glideX >= 0) {
            x += (glideX - x) * Math.min(1, passed * 22); y += (glideY - y) * Math.min(1, passed * 22);
            if (Math.abs(glideX - x) + Math.abs(glideY - y) < 1) { x = glideX; y = glideY; glideX = -1; hover(); }
            invalidate();
            if (glideX >= 0) Choreographer.getInstance().postFrameCallback(this);
            return;
        }
        if (!running) return;
        long held = now - began;
        if (held > 190) {
            moved = true;
            float speed = density * Math.min(1_250, 300 + (held - 190) * 1.1f) * passed;
            float margin = 1, toX = x + dx * speed, toY = y + dy * speed;
            float overX = toX < margin ? toX - margin : toX > getWidth() - margin ? toX - getWidth() + margin : 0, overY = toY < margin ? toY - margin : toY > getHeight() - margin ? toY - getHeight() + margin : 0;
            x = toX - overX; y = toY - overY;
            if (overX != 0 || overY != 0) scroll(-overX, -overY); else hover();
            wake();
        }
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void jump(WebView page, View full, int right, int below) {
        if (full != null) { glide(x + right * 40 * density, y + below * 40 * density); return; }
        asked = page;
        String call = NEAREST + "(" + right + "," + below + "," + x / Math.max(1, getWidth()) + "," + y / Math.max(1, getHeight()) + ")";
        boolean[] answered = {false};
        Runnable plain = () -> { if (!answered[0]) { answered[0] = true; nudge(right, below); } };
        if (!page.getSettings().getJavaScriptEnabled()) { plain.run(); return; }
        // A page that is still busy must not make the remote feel stuck.
        postDelayed(plain, 220);
        page.evaluateJavascript(call, found -> {
            if (answered[0] || asked != page) return;
            answered[0] = true; removeCallbacks(plain);
            String[] place = found == null ? new String[0] : found.replace("\"", "").split(",");
            try { if (place.length == 2) { glide(Float.parseFloat(place[0]) * getWidth(), Float.parseFloat(place[1]) * getHeight()); return; } } catch (NumberFormatException odd) { /* A page can change what numbers look like. */ }
            nudge(right, below);
        });
    }
    private void nudge(int right, int below) {
        if (below != 0) {
            // Nothing to press this way: show more of the page instead.
            float part = getHeight() * .42f; int steps = 9;
            for (int i = 0; i < steps; i++) postDelayed(() -> scroll(0, -below * part / steps), i * 16L);
            WebView page = screen.page();
            if (page != null && !page.canScrollVertically(below)) glide(x, y + below * 70 * density);
        } else glide(x + right * 70 * density, y);
    }
    private void glide(float toX, float toY) {
        glideX = Math.max(1, Math.min(getWidth() - 1, toX)); glideY = Math.max(1, Math.min(getHeight() - 1, toY));
        frame = SystemClock.uptimeMillis();
        wake(); Choreographer.getInstance().removeFrameCallback(this); Choreographer.getInstance().postFrameCallback(this);
    }

    private View target() { return screen.fullscreen() != null ? screen.fullscreen() : screen.page(); }
    private float[] inside(View view) {
        int[] here = new int[2], there = new int[2];
        getLocationInWindow(here); view.getLocationInWindow(there);
        return new float[]{Math.max(0, Math.min(view.getWidth() - 1, x + here[0] - there[0])), Math.max(0, Math.min(view.getHeight() - 1, y + here[1] - there[1]))};
    }
    private void touch(View view, int action) {
        float[] at = inside(view);
        MotionEvent event = MotionEvent.obtain(pressed, SystemClock.uptimeMillis(), action, at[0], at[1], 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        view.dispatchTouchEvent(event);
        event.recycle();
    }
    private void mouse(int action, float wheelX, float wheelY) {
        View view = target();
        if (view == null) return;
        float[] at = inside(view);
        MotionEvent.PointerProperties[] finger = {new MotionEvent.PointerProperties()};
        finger[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        MotionEvent.PointerCoords[] place = {new MotionEvent.PointerCoords()};
        place[0].x = at[0]; place[0].y = at[1];
        place[0].setAxisValue(MotionEvent.AXIS_HSCROLL, wheelX); place[0].setAxisValue(MotionEvent.AXIS_VSCROLL, wheelY);
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, 1, finger, place, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_MOUSE, 0);
        view.dispatchGenericMotionEvent(event);
        event.recycle();
    }
    private void hover() { if (pressed == 0) mouse(MotionEvent.ACTION_HOVER_MOVE, 0, 0); }
    /** As a mouse wheel, so lists and menus inside a page scroll as well as the page itself. */
    private void scroll(float right, float down) {
        float notch = android.view.ViewConfiguration.get(getContext()).getScaledVerticalScrollFactor();
        mouse(MotionEvent.ACTION_SCROLL, -right / notch, down / notch);
    }

    private void video(WebView page, int seek, int mode, boolean point) {
        if (!page.getSettings().getJavaScriptEnabled()) { if (point) aim(); return; }
        page.evaluateJavascript(VIDEO + "(" + seek + "," + mode + ")", answer -> {
            String[] state = answer == null ? new String[0] : answer.replace("\"", "").split(",");
            // Players from another site are closed to the page around them; there the pointer presses their own buttons.
            if (state.length != 3) { if (point) aim(); return; }
            try {
                long now = Long.parseLong(state[1]), all = Long.parseLong(state[2]);
                note.setText((state[0].equals("true") ? "\u275A\u275A   " : "\u25B6   ") + android.text.format.DateUtils.formatElapsedTime(now) + (all > 0 ? "  /  " + android.text.format.DateUtils.formatElapsedTime(all) : ""));
                note.setVisibility(VISIBLE); note.bringToFront();
                note.removeCallbacks(quiet); note.postDelayed(quiet, 1_800);
            } catch (NumberFormatException odd) { /* Nothing to show. */ }
        });
    }
    private void aim() { if (screen.fullscreen() != null) { blind = true; wake(); } }

    @Override protected void onDraw(Canvas canvas) {
        if (x < 0) return;
        float size = (pressed == 0 ? 11 : 8) * density;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x40000000); canvas.drawCircle(x, y + 1.5f * density, size + 3 * density, paint);
        paint.setColor(0xFFFFFFFF); canvas.drawCircle(x, y, size + 1.5f * density, paint);
        paint.setColor(accent); canvas.drawCircle(x, y, size - 1.5f * density, paint);
        paint.setColor(0xFFFFFFFF); canvas.drawCircle(x, y, 2.5f * density, paint);
    }
    /** Kept above the page, exactly over the area it covers. */
    void place(ViewGroup parent) { if (getParent() != parent) { if (getParent() != null) ((ViewGroup) getParent()).removeView(this); parent.addView(this, new ViewGroup.LayoutParams(-1, -1)); } bringToFront(); }
    @Override public boolean onTouchEvent(MotionEvent event) { return false; }
}
