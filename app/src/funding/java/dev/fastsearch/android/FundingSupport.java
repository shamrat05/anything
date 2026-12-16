package dev.fastsearch.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.PictureDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.caverock.androidsvg.SVG;
import com.caverock.androidsvg.SVGParseException;
import java.io.IOException;

/** Optional funding content. This source set is not included in the Play build. */
final class FundingSupport {
    private static final String PATREON = "https://www.patreon.com/cw/Shamrat05/membership";
    private static final String SUPPORT = "https://callcraftstudio.com/anything/support/#usdt-tron";
    private static final String ADDRESS = "TCURP3QhbasypbXJkb1ggTzQBYruYsuibv";

    static boolean available() { return true; }

    static void populate(Activity activity, AppSheet sheet, LinearLayout content) {
        SupportReaderUi ui = new SupportReaderUi(sheet);
        final int violet = SupportReaderUi.VIOLET;
        final int teal = SupportReaderUi.TEAL;
        ui.hero(content, R.drawable.ic_support_heart, violet, R.string.funding_surface_tag,
                R.string.funding_surface_hero, R.string.funding_surface_copy);
        LinearLayout monthly = ui.card(content, violet, false);
        ui.section(monthly, R.string.funding_surface_patreon);
        ui.text(monthly, activity.getString(R.string.funding_surface_patreon_copy), 14, sheet.theme.muted, false, 4);
        button(sheet, ui, monthly, R.string.funding_surface_patreon_action, R.drawable.ic_support_patron,
                violet, true, () -> open(activity, PATREON));

        LinearLayout single = ui.card(content, teal, false);
        TextView network = ui.text(single, activity.getString(R.string.funding_surface_usdt_network),
                12, ui.tone(teal), true, 1);
        network.setLetterSpacing(0.07f);
        ui.section(single, R.string.funding_surface_usdt);
        ui.text(single, activity.getString(R.string.funding_surface_usdt_copy), 14, sheet.theme.muted, false, 4);
        TextView address = ui.text(single, ADDRESS, 13, sheet.theme.ink, false, 10);
        address.setTypeface(android.graphics.Typeface.MONOSPACE);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setTextIsSelectable(true);
        address.setPaddingRelative(sheet.dp(8), sheet.dp(8), sheet.dp(8), sheet.dp(8));
        address.setBackground(ui.field(teal));
        button(sheet, ui, single, R.string.funding_surface_address, R.drawable.ic_copy, teal, true, () -> {
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.funding_support_ui_usdt_on_tron_trc20), ADDRESS));
            Toast.makeText(activity, activity.getString(R.string.funding_support_usdt_address_copied), Toast.LENGTH_SHORT).show();
        });
        ImageView qr = graphic(activity, "anything-usdt-tron-qr.svg", "USDT receiving address QR for Tron (TRC20)");
        if (qr != null) {
            int side = Math.min(sheet.dp(176), activity.getResources().getDisplayMetrics().widthPixels - sheet.dp(78));
            LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(side, side);
            layout.gravity = Gravity.CENTER_HORIZONTAL;
            layout.topMargin = sheet.dp(12);
            qr.setPadding(sheet.dp(10), sheet.dp(10), sheet.dp(10), sheet.dp(10));
            qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qr.setBackground(AppSheet.shape(Color.WHITE, sheet.dp(14)));
            single.addView(qr, layout);
        }
        button(sheet, ui, single, R.string.funding_surface_page, R.drawable.ic_browser_external,
                teal, false, () -> open(activity, SUPPORT));
    }

    private static void button(AppSheet sheet, SupportReaderUi ui, LinearLayout content, int label, int icon,
                               int color, boolean featured, Runnable action) {
        Button button = new Button(content.getContext());
        int ink = featured ? ui.tone(color) : sheet.theme.ink;
        button.setAllCaps(false);
        button.setText(label);
        button.setTextColor(ink);
        button.setTextSize(14);
        button.setTypeface(content.getResources().getFont(R.font.inter_medium));
        button.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        button.setMinHeight(sheet.dp(48));
        button.setPaddingRelative(sheet.dp(11), sheet.dp(7), sheet.dp(11), sheet.dp(7));
        button.setCompoundDrawablesRelative(ui.icon(icon, ink, 19), null, null, null);
        button.setCompoundDrawablePadding(sheet.dp(9));
        button.setStateListAnimator(null);
        button.setBackground(ui.action(color, featured));
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = sheet.dp(9);
        content.addView(button, size);
    }

    private static ImageView graphic(Activity activity, String asset, String description) {
        try {
            ImageView image = new ImageView(activity);
            image.setContentDescription(description);
            image.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            image.setImageDrawable(new PictureDrawable(SVG.getFromAsset(activity.getAssets(), asset).renderToPicture()));
            return image;
        } catch (IOException | SVGParseException invalid) {
            return null;
        }
    }

    private static void open(Activity activity, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(activity, activity.getString(R.string.funding_support_no_browser_found), Toast.LENGTH_SHORT).show();
        }
    }
}
