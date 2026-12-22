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
    private static final String HOME = "https://callcraftstudio.com/anything/";
    private static final String SOURCE = "https://github.com/shamrat05/anything";
    private static final String ADDRESS = "TCURP3QhbasypbXJkb1ggTzQBYruYsuibv";

    static boolean available() { return true; }

    static void populate(Activity activity, AppSheet sheet, LinearLayout content) {
        ToolScreenStyle style = new ToolScreenStyle(activity, sheet.theme);
        SupportScene scene = new SupportScene(activity, sheet.theme);
        content.addView(scene, new LinearLayout.LayoutParams(-1, -2));
        TextView title = style.title(activity.getString(R.string.give_title), 28);
        title.setTypeface(activity.getResources().getFont(R.font.inter_semibold));
        title.setGravity(Gravity.CENTER);
        style.add(content, title, 4);
        TextView words = style.text(activity.getString(R.string.give_words), 16, sheet.theme.muted);
        words.setGravity(Gravity.CENTER);
        style.inset(words, 20, 0);
        style.add(content, words, 8);

        style.add(content, style.row(R.drawable.ic_support_heart, activity.getString(R.string.give_monthly), activity.getString(R.string.give_monthly_detail),
                () -> { scene.celebrate(); open(activity, PATREON); }), 24);
        LinearLayout once = style.column();
        once.setVisibility(View.GONE);
        style.add(content, style.row(R.drawable.ic_download, activity.getString(R.string.give_once), activity.getString(R.string.give_once_detail),
                () -> once.setVisibility(once.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE)), 6);
        once.setBackground(style.panel());
        once.setGravity(Gravity.CENTER_HORIZONTAL);
        style.inset(once, 18, 18);
        style.add(content, once, 6);
        ImageView qr = graphic(activity, "anything-usdt-tron-qr.svg", activity.getString(R.string.funding_support_ui_usdt_on_tron_trc20));
        if (qr != null) {
            qr.setPadding(sheet.dp(12), sheet.dp(12), sheet.dp(12), sheet.dp(12));
            qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
            qr.setBackground(AppSheet.shape(Color.WHITE, sheet.dp(24)));
            once.addView(qr, new LinearLayout.LayoutParams(sheet.dp(184), sheet.dp(184)));
        }
        TextView address = style.text(ADDRESS, 13, sheet.theme.ink);
        address.setTypeface(android.graphics.Typeface.MONOSPACE);
        address.setTextDirection(View.TEXT_DIRECTION_LTR);
        address.setTextIsSelectable(true);
        address.setGravity(Gravity.CENTER);
        style.add(once, address, 14);
        style.add(once, style.button(activity.getString(R.string.give_copy), true, () -> {
            ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
            if (clipboard == null) return;
            clipboard.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.funding_support_ui_usdt_on_tron_trc20), ADDRESS));
            Toast.makeText(activity, activity.getString(R.string.funding_support_usdt_address_copied), Toast.LENGTH_SHORT).show();
        }), 14);
        style.add(once, style.button(activity.getString(R.string.give_page), false, () -> open(activity, SUPPORT)), 8);

        TextView free = style.title(activity.getString(R.string.give_free), 14);
        free.setTextColor(sheet.theme.muted);
        style.inset(free, 6, 4);
        style.add(content, free, 18);
        style.add(content, style.row(R.drawable.ic_share, activity.getString(R.string.give_tell), activity.getString(R.string.give_tell_detail), () -> {
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, activity.getString(R.string.give_tell_text, HOME));
            activity.startActivity(Intent.createChooser(share, null));
        }), 4);
        style.add(content, style.row(R.drawable.ic_bookmark, activity.getString(R.string.give_star), activity.getString(R.string.give_star_detail), () -> open(activity, SOURCE)), 6);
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
