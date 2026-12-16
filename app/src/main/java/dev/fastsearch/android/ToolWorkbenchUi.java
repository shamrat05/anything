package dev.fastsearch.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.PersistableBundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Presentation only: the workbenches own every action and confirmation callback. */
final class ToolWorkbenchUi {
    private final Activity activity;
    private final UiTheme theme;
    ToolWorkbenchUi(Activity activity, UiTheme theme) {
        this.activity = activity;
        this.theme = theme;
    }

    int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout page(String title, String subtitle) {
        LinearLayout page = column();
        page.setBackgroundColor(theme.surface);
        page.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets.consumeSystemWindowInsets();
        });
        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPaddingRelative(dp(6), dp(4), dp(16), dp(4));
        bar.setBackgroundColor(theme.chrome);
        ImageButton back = new ImageButton(activity);
        back.setImageResource(R.drawable.ic_back);
        back.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        back.setContentDescription(ToolWorkbenchUi.this.activity.getString(R.string.tool_workbench_ui_back));
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(theme.highlight), null,
                AppSheet.shape(Color.WHITE, dp(14))));
        back.setPadding(dp(13), dp(13), dp(13), dp(13));
        back.setOnClickListener(v -> activity.finish());
        bar.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout captions = column();
        TextView heading = heading(title, 18);
        captions.addView(heading);
        captions.addView(text(subtitle, 12, theme.muted));
        LinearLayout.LayoutParams captionsLayout = new LinearLayout.LayoutParams(0, -2, 1);
        captionsLayout.setMarginStart(dp(6));
        bar.addView(captions, captionsLayout);
        AnythingNavigation.addHome(bar,activity,theme);
        page.addView(bar);
        View divider = new View(activity);
        divider.setBackgroundColor(theme.line);
        page.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        return page;
    }

    LinearLayout scrollingBody(LinearLayout page) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout body = column();
        body.setPaddingRelative(dp(16), dp(12), dp(16), dp(20));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        return body;
    }

    TextView text(String label, int size, int color) {
        TextView result = new TextView(activity);
        result.setTypeface(activity.getResources().getFont(R.font.inter));
        result.setText(label);
        result.setTextSize(size);
        result.setTextColor(color);
        return result;
    }

    TextView heading(String label, int size) {
        TextView result = text(label, size, theme.ink);
        result.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        if (Build.VERSION.SDK_INT >= 28) result.setAccessibilityHeading(true);
        return result;
    }

    private GradientDrawable outline(int fill, int stroke, int radius) {
        GradientDrawable result = AppSheet.shape(fill, dp(radius));
        result.setStroke(dp(1), stroke);
        return result;
    }

    LinearLayout section(LinearLayout parent) {
        LinearLayout section = column();
        section.setPaddingRelative(dp(12), dp(10), dp(12), dp(10));
        section.setBackground(outline(theme.chrome, theme.line, 16));
        add(parent, section, 0, 10);
        return section;
    }

    void add(LinearLayout parent, View item, int above, int below) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(above);
        layout.bottomMargin = dp(below);
        parent.addView(item, layout);
    }

    LinearLayout row() {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    void split(LinearLayout row, View button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 0) params.setMarginStart(dp(8));
        row.addView(button, params);
    }

    Button action(String label, boolean primary, Runnable listener) {
        Button result = new Button(activity);
        result.setTypeface(activity.getResources().getFont(R.font.inter_medium));
        result.setText(label);
        result.setTextSize(13);
        result.setAllCaps(false);
        result.setMinWidth(0);
        result.setMinimumWidth(0);
        result.setMinHeight(dp(48));
        result.setMinimumHeight(dp(48));
        result.setPaddingRelative(dp(8), dp(6), dp(8), dp(6));
        result.setGravity(Gravity.CENTER);
        result.setElevation(0);
        result.setStateListAnimator(null);
        styleAction(result, primary);
        result.setOnClickListener(v -> listener.run());
        return result;
    }

    private void styleAction(Button button, boolean primary) {
        int tint = primary ? theme.primaryFill() : Color.TRANSPARENT;
        int ink = primary ? theme.primaryInk() : theme.ink;
        GradientDrawable shape = outline(tint, primary ? tint : theme.line, 14);
        int[] disabled = {-android.R.attr.state_enabled};
        shape.setColor(new ColorStateList(new int[][]{disabled, new int[0]}, new int[]{theme.chrome, tint}));
        shape.setStroke(dp(1), new ColorStateList(
                new int[][]{disabled, new int[]{android.R.attr.state_focused}, new int[0]},
                new int[]{theme.line, theme.accent, primary ? tint : theme.line}));
        button.setBackgroundTintList(null);
        button.setTextColor(new ColorStateList(new int[][]{disabled, new int[0]},
                new int[]{theme.muted, ink}));
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(primary ? (theme.dark ? 0x28000000 : 0x36FFFFFF) : theme.highlight),
                shape, null));
    }

    void styleEditor(EditText editor) {
        editor.setTextSize(14);
        editor.setTypeface(Typeface.MONOSPACE);
        editor.setTextColor(theme.ink);
        editor.setHintTextColor(theme.muted);
        editor.setBackgroundTintList(null);
        editor.setBackground(theme.searchFieldBackground(dp(12), dp(1)));
        editor.setPaddingRelative(dp(11), dp(8), dp(11), dp(8));
        editor.setMinHeight(dp(48));
    }

    void styleTranscript(ScrollView container) {
        container.setBackground(outline(theme.chrome, theme.line, 16));
    }

    void reveal(View target) {
        target.post(()->{
            if(target.isShown()&&activity.hasWindowFocus()) {
                // Scroll only. Never move editor/IME focus or trigger a button.
                target.requestRectangleOnScreen(new Rect(0,0,target.getWidth(),target.getHeight()),false);
            }
        });
    }

    void copyOutput(TextView field, boolean foreground) {
        String displayed=WorkbenchOutputPolicy.copySnapshot(foreground&&!activity.isFinishing(),
                activity.hasWindowFocus(),field.isShown(),field.getText());
        if(displayed==null)return;
        ClipboardManager clipboard=activity.getSystemService(ClipboardManager.class);
        if(clipboard==null){copyMessage(ToolWorkbenchUi.this.activity.getString(R.string.tool_workbench_ui_detail_android_clipboard_is_unavailable));return;}
        ClipData clip=ClipData.newPlainText(ToolWorkbenchUi.this.activity.getString(R.string.tool_workbench_ui_ui_anything_output),displayed);
        PersistableBundle metadata=new PersistableBundle();
        // This documented key is harmless on older Android versions and honored by
        // clipboard implementations that support it, without linking a newer field.
        metadata.putBoolean("android.content.extra.IS_SENSITIVE",true);
        clip.getDescription().setExtras(metadata);
        try{
            clipboard.setPrimaryClip(clip);
            if(Build.VERSION.SDK_INT<33)copyMessage(ToolWorkbenchUi.this.activity.getString(R.string.tool_workbench_ui_detail_output_copied));
        }catch(RuntimeException denied){copyMessage(ToolWorkbenchUi.this.activity.getString(R.string.tool_workbench_ui_detail_android_could_not_copy_the_output));}
    }

    private void copyMessage(String text) {
        Toast.makeText(activity,text,Toast.LENGTH_SHORT).show();
    }

    /** Keep Android's confirmation title, Back/dismiss, and ordered button callbacks. */
    void showConfirmation(AlertDialog dialog) {
        dialog.show();
        for (int which : new int[]{AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE}) {
            Button b = dialog.getButton(which);
            if (b == null) continue;
            b.setTypeface(activity.getResources().getFont(R.font.inter_medium));
            b.setAllCaps(false);
            b.setMinHeight(dp(48));
            b.setMinimumHeight(dp(48));
            b.setTextColor(theme.accent);
        }
    }
}
