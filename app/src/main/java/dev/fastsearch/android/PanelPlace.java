package dev.fastsearch.android;

import android.animation.ValueAnimator;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;

/**
 * Panels open where the hand already is: near the top for a header button, above the tabs for
 * something low on the screen, otherwise in the middle. They grow from the spot that was tapped.
 */
final class PanelPlace {
    private static final long FRESH = 1500;
    private static float x, y;
    private static long at;

    private PanelPlace() {}

    static void touched(MotionEvent event) {
        if (event.getActionMasked() != MotionEvent.ACTION_DOWN && event.getActionMasked() != MotionEvent.ACTION_UP) return;
        x = event.getRawX(); y = event.getRawY(); at = SystemClock.uptimeMillis();
    }

    static void apply(Window window, int maxWidth) {
        android.util.DisplayMetrics screen = window.getContext().getResources().getDisplayMetrics();
        boolean known = SystemClock.uptimeMillis() - at < FRESH;
        float down = known ? y / Math.max(1, screen.heightPixels) : .5f;
        window.setLayout(Math.min(screen.widthPixels - dp(screen, 24), maxWidth), WindowManager.LayoutParams.WRAP_CONTENT);
        WindowManager.LayoutParams layout = window.getAttributes();
        // Anchored edges stay still, so a panel that fills in later grows away from the finger.
        layout.gravity = Gravity.CENTER_HORIZONTAL | (down < .38f ? Gravity.TOP : down > .7f ? Gravity.BOTTOM : Gravity.CENTER_VERTICAL);
        layout.y = down < .38f ? dp(screen, 52) : down > .7f ? dp(screen, 80) : 0;
        window.setAttributes(layout);
        window.setDimAmount(.26f);
        if (!ValueAnimator.areAnimatorsEnabled()) return;
        window.setWindowAnimations(0);
        View panel = window.getDecorView();
        panel.setAlpha(0);
        panel.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                panel.getViewTreeObserver().removeOnPreDrawListener(this);
                int[] place = new int[2];
                panel.getLocationOnScreen(place);
                panel.setPivotX(known ? clamp(x - place[0], panel.getWidth()) : panel.getWidth() / 2f);
                panel.setPivotY(known ? clamp(y - place[1], panel.getHeight()) : panel.getHeight() / 2f);
                panel.setScaleX(.9f); panel.setScaleY(.9f);
                panel.animate().alpha(1).scaleX(1).scaleY(1).setDuration(210)
                        .setInterpolator(new PathInterpolator(.2f, .9f, .25f, 1)).start();
                return true;
            }
        });
    }

    private static float clamp(float value, int size) { return Math.max(0, Math.min(size, value)); }
    private static int dp(android.util.DisplayMetrics screen, float value) { return Math.round(value * screen.density); }
}
