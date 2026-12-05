package dev.fastsearch.android;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.SystemClock;
import android.widget.ImageButton;
import android.widget.LinearLayout;

import java.util.UUID;

/** Switch between in-app workspaces without finishing the browser or an editing tool. */
final class AnythingNavigation {
    private static final String SEARCH_TOKEN = "anything_internal_search_token";
    private static final int MAX_QUERY_LENGTH = 256;
    private static String token, query;
    private static long expiry;

    static void home(Activity activity) {
        activity.startActivity(intent(activity));
    }

    static void search(Activity activity, String text) {
        String value = text.trim();
        if (value.length() > MAX_QUERY_LENGTH) return;
        String key = UUID.randomUUID().toString();
        synchronized (AnythingNavigation.class) {
            token = key;
            query = value;
            expiry = SystemClock.elapsedRealtime() + 5000;
        }
        activity.startActivity(intent(activity).putExtra(SEARCH_TOKEN, key));
    }

    // MainActivity is exported. Never accept a query or route supplied by another app.
    static synchronized String takeSearch(Intent intent) {
        if (intent == null || token == null) return null;
        if (SystemClock.elapsedRealtime() > expiry) {
            token = null;
            query = null;
            return null;
        }
        if (!token.equals(intent.getStringExtra(SEARCH_TOKEN))) return null;
        String value = query;
        token = null;
        query = null;
        intent.removeExtra(SEARCH_TOKEN);
        return value;
    }

    private static Intent intent(Activity activity) {
        return new Intent(activity, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
    }

    static ImageButton button(Activity activity, UiTheme theme) {
        ImageButton button = new ImageButton(activity);
        button.setImageResource(R.drawable.ic_all);
        button.setImageTintList(ColorStateList.valueOf(theme.glyphInk()));
        button.setBackground(DesignSystem.iconSurface(activity, theme, false));
        button.setContentDescription(activity.getText(R.string.navigation_back_to_anything));
        button.setTooltipText(button.getContentDescription());
        button.setOnClickListener(view -> home(activity));
        return button;
    }

    static void addHome(LinearLayout header, Activity activity, UiTheme theme) {
        int edge = Math.round(48 * activity.getResources().getDisplayMetrics().density);
        header.addView(button(activity, theme), new LinearLayout.LayoutParams(edge, edge));
    }
    private AnythingNavigation() {}
}
