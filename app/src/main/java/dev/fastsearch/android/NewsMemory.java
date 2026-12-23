package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Remembers headlines that were on the screen, so the news shows each of them once. The same story of another paper counts as the same. */
final class NewsMemory {
    private static final int MOST = 400;
    private static final long VISIT = 10 * 60_000L;
    private static final class Known {
        final String title;
        final Set<String> words;
        long at;
        boolean read;
        Known(String title, long at, boolean read) { this.title = title; this.at = at; this.read = read; words = words(title); }
    }
    private final SharedPreferences prefs;
    private final List<Known> known = new ArrayList<>();
    NewsMemory(Context context) {
        prefs = context.getSharedPreferences("news", Context.MODE_PRIVATE);
        try {
            JSONArray saved = new JSONArray(prefs.getString("known", "[]"));
            for (int i = 0; i + 2 < saved.length(); i += 3) known.add(new Known(saved.getString(i), saved.getLong(i + 1), saved.getBoolean(i + 2)));
        } catch (JSONException damaged) { known.clear(); }
    }
    static Set<String> words(String title) {
        Set<String> words = new HashSet<>();
        for (String word : title.toLowerCase(Locale.getDefault()).split("[^\\p{L}\\p{M}\\p{N}]+")) if (word.length() > 2) words.add(word);
        return words;
    }
    static boolean same(Set<String> a, Set<String> b) {
        int least = Math.min(a.size(), b.size());
        if (least == 0) return false;
        int both = 0;
        for (String word : a) if (b.contains(word)) both++;
        return least < 4 ? both == a.size() && both == b.size() : both >= Math.ceil(least * .7);
    }
    private Known find(Set<String> words) { for (Known each : known) if (same(each.words, words)) return each; return null; }

    /** The stories not met before, in the order of the paper but with old ones last. again: what this visit showed may go as well. */
    synchronized List<NewsReader.Story> fresh(List<NewsReader.Story> stories, boolean again) {
        List<NewsReader.Story> fresh = new ArrayList<>(), old = new ArrayList<>();
        List<Set<String>> taken = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (NewsReader.Story story : stories) {
            Set<String> words = words(story.title);
            Known met = find(words);
            if (met != null && (met.read || again || now - met.at > VISIT)) continue;
            boolean twice = false;
            for (Set<String> other : taken) twice |= same(other, words);
            if (twice) continue;
            taken.add(words);
            (story.time != 0 && now - story.time > 36 * 3_600_000L ? old : fresh).add(story);
        }
        fresh.addAll(old);
        return fresh;
    }
    synchronized boolean read(String title) { Known met = find(words(title)); return met != null && met.read; }
    synchronized void saw(List<String> titles, boolean read) {
        boolean changed = false;
        for (String title : titles) {
            Known met = find(words(title));
            if (met == null) { known.add(new Known(title, System.currentTimeMillis(), read)); changed = true; }
            else if (read && !met.read) { met.read = true; changed = true; }
        }
        if (!changed) return;
        while (known.size() > MOST) known.remove(0);
        JSONArray all = new JSONArray();
        for (Known each : known) all.put(each.title).put(each.at).put(each.read);
        prefs.edit().putString("known", all.toString()).apply();
    }
}
