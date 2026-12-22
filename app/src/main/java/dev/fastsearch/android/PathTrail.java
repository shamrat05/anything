package dev.fastsearch.android;

import android.content.Context;
import android.view.Gravity;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

/** The current folder as tappable steps. The last step edits the path as text. */
final class PathTrail extends HorizontalScrollView {
    private final UiTheme theme;
    private final LinearLayout steps;
    private final Consumer<String> open;
    private final Runnable edit;
    private String shown = "";

    PathTrail(Context context, UiTheme theme, Consumer<String> open, Runnable edit) {
        super(context);
        this.theme = theme;
        this.open = open;
        this.edit = edit;
        setHorizontalScrollBarEnabled(false);
        setHorizontalFadingEdgeEnabled(true);
        setFadingEdgeLength(dp(18));
        steps = new LinearLayout(context);
        steps.setGravity(Gravity.CENTER_VERTICAL);
        addView(steps, new LayoutParams(-2, -1));
    }

    void show(String rootLabel, String root, String path) {
        String key = rootLabel + "\n" + root + "\n" + path;
        if (key.equals(shown)) return;
        shown = key;
        steps.removeAllViews();
        String rest = path.length() > root.length() ? path.substring(root.length()) : "";
        String[] names = rest.isEmpty() ? new String[0] : (rest.startsWith("/") ? rest.substring(1) : rest).split("/");
        StringBuilder at = new StringBuilder(root.equals("/") ? "" : root);
        add(rootLabel, root, names.length == 0);
        for (int i = 0; i < names.length; i++) {
            at.append('/').append(names[i]);
            TextView divider = text("›", theme.muted);
            divider.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            steps.addView(divider, new LinearLayout.LayoutParams(-2, -1));
            add(names[i], at.toString(), i == names.length - 1);
        }
        post(this::showLast);
    }

    private void showLast() {
        int end = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 0 : Math.max(0, steps.getWidth() - getWidth());
        scrollTo(end, 0);
    }
    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        post(this::showLast);
    }

    private void add(String label, String path, boolean last) {
        TextView step = text(label, last ? theme.ink : theme.muted);
        step.setPadding(dp(7), 0, dp(7), 0);
        step.setMaxWidth(dp(210));
        step.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(theme.line), null, AppSheet.shape(-1, dp(12))));
        step.setOnClickListener(view -> { if (last) edit.run(); else open.accept(path); });
        step.setOnLongClickListener(view -> { edit.run(); return true; });
        steps.addView(step, new LinearLayout.LayoutParams(-2, dp(40)));
    }

    private TextView text(String value, int color) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setTextSize(14);
        view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setSingleLine();
        view.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        return view;
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
}
