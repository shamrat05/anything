package dev.fastsearch.android;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Bounded newest-first bookmarks with no network, automatic history, or persistence side effects. */
final class BrowserBookmarks {
    static final int MAX_BOOKMARKS = 5_000;
    private static final int MAX_URL_LENGTH = 8192;
    private static final int MAX_SAVED_LENGTH = MAX_BOOKMARKS * (MAX_URL_LENGTH + 1);
    private static final int MAX_INPUT_ROWS = MAX_BOOKMARKS * 4;

    private BrowserBookmarks() {}

    static List<URI> decode(String saved) {
        if (saved == null || saved.isEmpty() || saved.length() > MAX_SAVED_LENGTH)
            return Collections.emptyList();
        List<URI> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int start = 0;
        for (int row = 0; start < saved.length() && row < MAX_INPUT_ROWS && result.size() < MAX_BOOKMARKS; row++) {
            int newline = saved.indexOf('\n', start);
            int end = newline == -1 ? saved.length() : newline;
            if (end > start && end - start <= MAX_URL_LENGTH)
                append(result, seen, accepted(saved.substring(start, end)), null);
            if (newline == -1) break;
            start = newline + 1;
        }
        return Collections.unmodifiableList(result);
    }

    static String encode(List<URI> pages) {
        StringBuilder saved = new StringBuilder();
        for (URI page : collect(pages, null, null)) {
            if (saved.length() != 0) saved.append('\n');
            saved.append(page.toString());
        }
        return saved.toString();
    }

    static List<URI> add(List<URI> pages, URI page) {
        return collect(pages, accepted(page), null);
    }

    static List<URI> remove(List<URI> pages, URI page) {
        URI checked = accepted(page);
        return collect(pages, null, checked == null ? null : identity(checked));
    }

    private static List<URI> collect(List<URI> pages, URI first, String removed) {
        List<URI> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        append(result, seen, first, removed);
        if (pages != null) {
            int rows = 0;
            for (URI item : pages) {
                if (result.size() == MAX_BOOKMARKS || rows++ == MAX_INPUT_ROWS) break;
                append(result, seen, accepted(item), removed);
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static void append(List<URI> result, Set<String> seen, URI page, String removed) {
        if (page == null) return;
        String key = identity(page);
        if (!key.equals(removed) && seen.add(key)) result.add(page);
    }

    private static URI accepted(URI page) {
        return page == null ? null : accepted(page.toString());
    }

    private static URI accepted(String raw) {
        URI checked = BrowserRules.browsingHttps(raw);
        if (checked == null) return null;
        // Keep preferences in a single bounded ASCII format, including international
        // path/query/fragment text. The actual WebView submission is ASCII too.
        String ascii = checked.toASCIIString();
        if (ascii.length() > MAX_URL_LENGTH) return null;
        return ascii.equals(raw) ? checked : BrowserRules.browsingHttps(ascii);
    }

    private static String identity(URI page) {
        // Origins are case insensitive; omitted port equals the HTTPS default.
        // An empty HTTP path requests "/", not a different resource. Preserve raw
        // path/query/fragment otherwise: no decoding, tracking removal or URL rewriting.
        int port = page.getPort();
        String path = page.getRawPath();
        String query = page.getRawQuery();
        String fragment = page.getRawFragment();
        return page.getHost().toLowerCase(Locale.ROOT) + (port == -1 || port == 443 ? "" : ":" + port)
                + (path.isEmpty() ? "/" : path)
                + (query == null ? "" : "?" + query) + (fragment == null ? "" : "#" + fragment);
    }
}
