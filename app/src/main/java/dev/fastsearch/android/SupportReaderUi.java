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
        LinearLayout hero = new LinearLayout(sheet.getContext());
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPaddingRelative(dp(4), dp(4), dp(4), dp(16));
        ImageView badge = new ImageView(sheet.getContext());
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        badge.setImageDrawable(IconShape.of(sheet.getContext(), sheet.theme, icon, 64));
        hero.addView(badge, new LinearLayout.LayoutParams(dp(64), dp(64)));
        LinearLayout words = new LinearLayout(sheet.getContext());
        words.setOrientation(LinearLayout.VERTICAL);
        TextView headline = text(words, sheet.getContext().getString(title), 22, sheet.theme.ink, true, 0);
        if (Build.VERSION.SDK_INT >= 28) headline.setAccessibilityHeading(true);
        text(words, sheet.getContext().getString(copy), 14, sheet.theme.muted, false, 3);
        LinearLayout.LayoutParams room = new LinearLayout.LayoutParams(0, -2, 1);
        room.setMarginStart(dp(16));
        hero.addView(words, room);
        parent.addView(hero, new LinearLayout.LayoutParams(-1, -2));
    }

    LinearLayout card(LinearLayout parent, int color, boolean highlight) {
        LinearLayout box = new LinearLayout(sheet.getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPaddingRelative(dp(18), dp(14), dp(18), dp(14));
        box.setBackground(frame(color, highlight));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = dp(6);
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
        return AppSheet.shape(highlight ? IconShape.card(sheet.theme, IconShape.BLUE) : sheet.theme.card, dp(24));
    }

    GradientDrawable field(int color) {
        return AppSheet.shape(sheet.theme.expressive ? sheet.theme.container : sheet.theme.surface, dp(18));
    }

    RippleDrawable action(int color, boolean featured) {
        int fill = featured ? ColorUtils.blendARGB(sheet.theme.card, tone(color), 0.24f)
                : sheet.theme.expressive ? sheet.theme.container : sheet.theme.surface;
        return new RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(tone(color), 55)),
                AppSheet.shape(fill, dp(24)), AppSheet.shape(Color.WHITE, dp(24)));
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

    private int dp(float size) { return sheet.dp(size); }
}
