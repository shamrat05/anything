package dev.fastsearch.android;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Native components for opt-in workflow migrations. UiTheme remains the source of color roles. */
final class DesignSystem {
    static final int TOUCH_MIN_DP = 48;
    static final int SPACE_SMALL_DP = 4;
    static final int SPACE_MEDIUM_DP = 8;
    static final int SPACE_LARGE_DP = 16;
    static final int ACTION_RADIUS_DP = 14;
    static final int COMPACT_GLASS_OPACITY = 218;
    private static final int BODY_SP = 14;
    private static final int CAPTION_SP = 13;

    private DesignSystem() {}

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static TextView body(Context context, UiTheme theme, boolean secondary) {
        TextView view = new TextView(context);
        view.setTextColor(secondary ? theme.muted : theme.ink);
        view.setTextSize(secondary ? CAPTION_SP : BODY_SP);
        // System fallback is needed for scripts not covered by the bundled Inter font.
        view.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        return view;
    }

    interface LegacyChromeOwner {}

    // Unknown owners retain the original chrome. Scanner surfaces and the picker it opens
    // intentionally stay on the old styling, even if their widgets use themed wrappers.
    static boolean allowsFloatingChrome(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false;
        for (int i = 0; i < 12 && context instanceof ContextWrapper; i++) {
            if (context instanceof Activity) {
                return !(context instanceof LegacyChromeOwner || context instanceof ToolInputPicker);
            }
            context = ((ContextWrapper) context).getBaseContext();
        }
        return false;
    }

    /** Tint only the drawable fill, leaving foreground, ripple and outer stroke intact. */
    static int chromeTint(Context context, int solid, int opacity255) {
        return allowsFloatingChrome(context)
                ? (solid & 0x00FFFFFF) | (Math.min(Color.alpha(solid), opacity255) << 24)
                : solid;
    }

    private static int iconChrome(Context context, UiTheme theme) {
        // Bare glyphs on the page; a capsule behind every icon made each toolbar look like a row of buttons.
        return theme.expressive ? Color.TRANSPARENT : chromeTint(context, theme.container, COMPACT_GLASS_OPACITY);
    }

    static android.graphics.drawable.Drawable iconSurface(Context context, UiTheme theme, boolean primary) {
        int radius=dp(context,24);
        int ink=primary?theme.keyActionInk():theme.glyphInk();
        int fill=primary?theme.keyActionFill():iconChrome(context,theme);
        GradientDrawable shape=AppSheet.shape(fill,radius);
        if(!primary&&!theme.expressive)shape.setStroke(dp(context,1),theme.line);
        RippleDrawable ripple=new RippleDrawable(ColorStateList.valueOf((ink&0x00FFFFFF)|0x2B000000),
                shape,AppSheet.shape(Color.WHITE,radius));
        // The visible capsule is smaller than its 48dp hit target.
        return new android.graphics.drawable.InsetDrawable(ripple,dp(context,2),dp(context,4),
                dp(context,2),dp(context,4));
    }

    static android.graphics.drawable.Drawable iconGroupSurface(Context context,UiTheme theme){
        GradientDrawable shell=AppSheet.shape(iconChrome(context,theme),dp(context,24));
        if(!theme.expressive)shell.setStroke(dp(context,1),theme.line);
        return new android.graphics.drawable.InsetDrawable(shell,dp(context,2),dp(context,4),
                dp(context,2),dp(context,4));
    }

    static void groupIcon(View icon,UiTheme theme){
        int start=icon.getPaddingStart(),top=icon.getPaddingTop(),end=icon.getPaddingEnd(),bottom=icon.getPaddingBottom();
        int radius=dp(icon.getContext(),24),glyph=theme.glyphInk()&0x00FFFFFF;
        android.graphics.drawable.StateListDrawable fill=new android.graphics.drawable.StateListDrawable();
        fill.addState(new int[]{android.R.attr.state_enabled,android.R.attr.state_activated},
                AppSheet.shape(glyph|(theme.dark?0x30000000:0x26000000),radius));
        fill.addState(new int[0],new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        icon.setBackground(new RippleDrawable(ColorStateList.valueOf(glyph|0x2B000000),
                fill,AppSheet.shape(Color.WHITE,radius)));
        icon.setPaddingRelative(start,top,end,bottom);
    }

    static Button action(Context context, UiTheme theme, boolean primary) {
        Button button = new Button(context);
        button.setAllCaps(false);
        button.setTextSize(BODY_SP);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setMinHeight(dp(context, TOUCH_MIN_DP));
        button.setMinimumHeight(dp(context, TOUCH_MIN_DP));
        button.setGravity(Gravity.CENTER);
        button.setPaddingRelative(dp(context, SPACE_LARGE_DP), dp(context, SPACE_MEDIUM_DP),
                dp(context, SPACE_LARGE_DP), dp(context, SPACE_MEDIUM_DP));
        button.setTextColor(new ColorStateList(
                new int[][] {new int[] {-android.R.attr.state_enabled}, new int[0]},
                new int[] {theme.muted, primary ? theme.keyActionInk() : theme.ink}));
        GradientDrawable fill = primary ? AppSheet.shape(theme.keyActionFill(),dp(context, ACTION_RADIUS_DP))
                : AppSheet.shape(theme.expressive ? theme.container : Color.TRANSPARENT, dp(context, ACTION_RADIUS_DP));
        GradientDrawable inactive = AppSheet.shape(theme.skeleton, dp(context, ACTION_RADIUS_DP));
        android.graphics.drawable.StateListDrawable state = new android.graphics.drawable.StateListDrawable();
        state.addState(new int[] {-android.R.attr.state_enabled}, inactive);
        state.addState(new int[0], fill);
        button.setStateListAnimator(null);
        int ink=primary?theme.keyActionInk():theme.glyphInk();
        button.setBackground(new RippleDrawable(ColorStateList.valueOf((ink&0x00FFFFFF)|0x2B000000), state, AppSheet.shape(Color.WHITE,dp(context,ACTION_RADIUS_DP))));
        return button;
    }

    /** A persistent, touch-friendly action and summary. Height follows text/font scaling. */
    // Required action and summary come from the caller, never a layout inflater.
    @android.annotation.SuppressLint("ViewConstructor")
    static final class ActionFooter extends LinearLayout {
        final TextView summary;
        final Button primary;

        ActionFooter(Context context, UiTheme theme) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(0, dp(context, SPACE_SMALL_DP), 0, dp(context, SPACE_SMALL_DP));
            View divider = new View(context);
            divider.setBackgroundColor(theme.line);
            divider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(divider, new LayoutParams(-1, dp(context, 1)));
            summary = body(context, theme, true);
            summary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            LayoutParams summaryLayout = new LayoutParams(-1, -2);
            summaryLayout.topMargin = dp(context, SPACE_MEDIUM_DP);
            addView(summary, summaryLayout);
            primary = action(context, theme, true);
            LayoutParams actionLayout = new LayoutParams(-1, -2);
            actionLayout.topMargin = dp(context, SPACE_MEDIUM_DP);
            addView(primary, actionLayout);
        }
    }
}
