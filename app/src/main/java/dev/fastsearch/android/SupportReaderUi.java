package dev.fastsearch.android;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.core.graphics.ColorUtils;

/** Shared visual vocabulary for the Help and Support development readers. */
final class SupportReaderUi {
    static final int BLUE = 0xFF6FA7FF, TEAL = 0xFF59D4CA, VIOLET = 0xFFAB91FF;
    private final AppSheet sheet;

    SupportReaderUi(AppSheet sheet) { this.sheet = sheet; }

    void hero(LinearLayout parent, int icon, int color, int eyebrow, int title, int copy) {
        LinearLayout hero = card(parent, color, true);
        LinearLayout heading = new LinearLayout(sheet.getContext());
        heading.setGravity(Gravity.CENTER_VERTICAL);
        ImageView badge = glyph(icon, color);
        heading.addView(badge, new LinearLayout.LayoutParams(dp(40), dp(40)));
        TextView label = text(heading, sheet.getContext().getString(eyebrow), 12, tone(color), true, 0);
        label.setLetterSpacing(0.09f);
        LinearLayout.LayoutParams labelSize = new LinearLayout.LayoutParams(0, -2, 1);
        labelSize.setMarginStart(dp(10));
        label.setLayoutParams(labelSize);
        hero.addView(heading, new LinearLayout.LayoutParams(-1, -2));
        TextView headline = text(hero, sheet.getContext().getString(title), 25, sheet.theme.ink, true, 10);
        if (Build.VERSION.SDK_INT >= 28) headline.setAccessibilityHeading(true);
        text(hero, sheet.getContext().getString(copy), 14, sheet.theme.muted, false, 5);
    }

    LinearLayout card(LinearLayout parent, int color, boolean highlight) {
        LinearLayout box = new LinearLayout(sheet.getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPaddingRelative(dp(14), dp(13), dp(14), dp(13));
        box.setBackground(frame(color, highlight));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = dp(10);
        parent.addView(box, size);
        return box;
    }

    TextView section(LinearLayout parent, int title) {
        TextView label = text(parent, sheet.getContext().getString(title), 15, sheet.theme.ink, true, 6);
        if (Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
        return label;
    }

    TextView text(LinearLayout parent, String copy, int size, int color, boolean bold, int top) {
        TextView view = sheet.text(copy, size, color);
        if (bold) view.setTypeface(sheet.getContext().getResources().getFont(R.font.inter_semibold));
        view.setLineSpacing(dp(2), 1);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(top);
        parent.addView(view, layout);
        return view;
    }

    GradientDrawable frame(int color, boolean highlight) {
        int neutral = sheet.theme.dark ? 0xFF14151A : 0xFFF6F7FC;
        int top = ColorUtils.blendARGB(neutral, color, highlight ? 0.22f : 0.08f);
        GradientDrawable background = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                sheet.theme.decorativeGradient(top, neutral,
                        ColorUtils.blendARGB(neutral, color, highlight ? 0.12f : 0.03f)));
        background.setCornerRadius(dp(highlight ? 22 : 17));
        background.setStroke(dp(1), sheet.theme.decorativeColor(
                ColorUtils.blendARGB(neutral, tone(color), highlight ? 0.39f : 0.19f)));
        return background;
    }

    GradientDrawable field(int color) {
        GradientDrawable field = AppSheet.shape(sheet.theme.dark ? 0xFF101116 : Color.WHITE, dp(12));
        field.setStroke(dp(1), ColorUtils.blendARGB(sheet.theme.line, tone(color), 0.23f));
        return field;
    }

    RippleDrawable action(int color, boolean featured) {
        int fill = featured ? ColorUtils.blendARGB(sheet.theme.dark ? 0xFF1D2133 : 0xFFE8EFFF,
                color, 0.24f) : (sheet.theme.dark ? 0xFF1C1D24 : Color.WHITE);
        GradientDrawable shape = AppSheet.shape(fill, dp(12));
        shape.setStroke(dp(1), ColorUtils.blendARGB(fill, tone(color), featured ? 0.39f : 0.18f));
        return new RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(tone(color), 55)),
                shape, AppSheet.shape(Color.WHITE, dp(12)));
    }

    Drawable icon(int resource, int color, int size) {
        Drawable icon = sheet.getContext().getDrawable(resource).mutate();
        icon.setTint(color);
        icon.setBounds(0, 0, dp(size), dp(size));
        return icon;
    }

    int tone(int color) {
        return sheet.theme.dark ? ColorUtils.blendARGB(color, Color.WHITE, 0.16f)
                : ColorUtils.blendARGB(color, 0xFF15244A, 0.67f);
    }

    private ImageView glyph(int icon, int color) {
        ImageView view = new ImageView(sheet.getContext());
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setImageDrawable(icon(icon, tone(color), 22));
        view.setPadding(dp(9), dp(9), dp(9), dp(9));
        view.setBackground(field(color));
        return view;
    }

    private int dp(float size) { return sheet.dp(size); }
}
