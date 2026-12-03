package dev.fastsearch.android;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Local scripts are stored with an exact HTTPS origin and an explicit enabled state. */
final class BrowserUserscripts {
    static final int MAX_SCRIPTS = 12;
    static final int MAX_NAME = 80;
    static final int MAX_SOURCE = 24_000;
    static final String KEY = "browserUserscripts";

    static final class Entry {
        final String name, origin, source;
        final boolean enabled;

        private Entry(String name, String origin, String source, boolean enabled) {
            this.name = name;
            this.origin = origin;
            this.source = source;
            this.enabled = enabled;
        }

        Entry enable(boolean value) {
            return new Entry(name, origin, source, value);
        }

    }

    static Entry create(String name, String scope, String source, boolean enabled) {
        String origin = exactOrigin(scope.trim());
        String title = name.trim();
        if (origin == null || title.isEmpty() || title.length() > MAX_NAME
                || title.codePoints().anyMatch(Character::isISOControl)
                || source.trim().isEmpty() || source.length() > MAX_SOURCE) return null;
        return new Entry(title, origin, source, enabled);
    }

    private static String exactOrigin(String value) {
        URI uri = BrowserRules.browsingHttps(value);
        if (uri == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) return null;
        int port = uri.getPort();
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT) + (port == -1 || port == 443 ? "" : ":" + port);
    }

    static List<Entry> decode(String encoded) {
        List<Entry> entries = new ArrayList<>();
        if (encoded.length() > MAX_SCRIPTS * (MAX_SOURCE * 6 + 2048)) return entries;
        try {
            JSONArray values = new JSONArray(encoded);
            for (int i = 0; i < Math.min(values.length(), MAX_SCRIPTS); i++) {
                JSONObject item = values.optJSONObject(i);
                if (item == null) continue;
                Entry entry = create(item.optString("name"), item.optString("origin"), item.optString("source"),
                        item.optBoolean("enabled", false));
                if (entry != null) entries.add(entry);
            }
        } catch (JSONException invalid) {
            // An unreadable setting must never register a script.
        }
        return entries;
    }

    static String encode(List<Entry> entries) {
        JSONArray values = new JSONArray();
        for (Entry entry : entries) {
            JSONObject item = new JSONObject();
            try {
                item.put("name", entry.name).put("origin", entry.origin).put("source", entry.source)
                        .put("enabled", entry.enabled);
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
            values.put(item);
        }
        return values.toString();
    }

    private BrowserUserscripts() {}
}
