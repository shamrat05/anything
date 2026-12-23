package dev.fastsearch.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** Notes, settings, places in videos and open tabs, as they are now and as another device has them. */
final class SyncData {
    private static final long KEEP_REMOVED = 90L * 86_400_000;
    private static final String[] LOOK = {"theme", ExpressivePalette.PREFERENCE, UiTheme.ACTION_COLOR_PREFERENCE, AmbientPalette.PREFERENCE, "haptics", TouchFeedback.SOUNDS, "startToday", "showHidden", "livePreview", QuickPreviewCard.PREFERENCE, ViewerAutoHidePolicy.PREFERENCE, "readerSize"};
    private static final String[] BROWSER = {"blockAds", "blockPopups", "reviewScriptedRedirects", "blockAppLaunches", "keepBrowserToolbar", "captureMedia", "browserJavaScript", "adHostRules", "pinnedPages", "newTabPage", BrowserPageAppearance.PREFERENCE};

    private final Context context;
    private final SharedPreferences state;
    SyncData(Context context, SharedPreferences state) { this.context = context; this.state = state; }
    private JSONObject remembered(String name) { try { return new JSONObject(state.getString(name, "{}")); } catch (JSONException damaged) { return new JSONObject(); } }

    // ---- Settings

    private SharedPreferences store(String kind) { return context.getSharedPreferences(kind.equals("look") ? "ui" : BrowserActivity.settingsName(context), Context.MODE_PRIVATE); }
    JSONObject settings() throws JSONException {
        JSONObject known = remembered("settings");
        for (String kind : new String[]{"look", "browser"}) {
            Map<String, ?> all = store(kind).getAll();
            for (String key : kind.equals("look") ? LOOK : BROWSER) {
                Object value = all.get(key);
                if (!(value instanceof Boolean || value instanceof Integer || value instanceof String)) continue;
                String name = kind + ":" + key;
                JSONArray old = known.optJSONArray(name);
                // Something chosen before sync was set up counts less than any later choice on another device.
                if (old == null || !old.get(0).equals(value)) known.put(name, new JSONArray().put(value).put(old == null ? 1 : System.currentTimeMillis()));
            }
        }
        state.edit().putString("settings", known.toString()).apply();
        return known;
    }
    void settings(JSONObject other) throws JSONException {
        if (other == null) return;
        JSONObject known = settings();
        for (String kind : new String[]{"look", "browser"}) {
            SharedPreferences store = store(kind);
            SharedPreferences.Editor edit = store.edit();
            for (String key : kind.equals("look") ? LOOK : BROWSER) {
                String name = kind + ":" + key;
                JSONArray theirs = other.optJSONArray(name), mine = known.optJSONArray(name);
                if (theirs == null || theirs.length() != 2 || theirs.getLong(1) > System.currentTimeMillis() + 86_400_000 || mine != null && mine.getLong(1) >= theirs.getLong(1)) continue;
                Object value = theirs.get(0), now = store.getAll().get(key);
                if (now != null && now.getClass() != value.getClass()) continue;
                if (value instanceof Boolean) edit.putBoolean(key, (Boolean) value); else if (value instanceof Integer) edit.putInt(key, (Integer) value); else if (value instanceof String && ((String) value).length() < 1 << 20) edit.putString(key, (String) value); else continue;
                known.put(name, theirs);
            }
            edit.apply();
        }
        state.edit().putString("settings", known.toString()).apply();
    }

    // ---- Videos and tabs

    JSONObject places() throws JSONException {
        JSONObject all = new JSONObject();
        for (Map.Entry<String, ?> one : context.getSharedPreferences("watched", Context.MODE_PRIVATE).getAll().entrySet()) all.put(one.getKey(), one.getValue());
        return all;
    }
    void places(JSONObject other) {
        if (other == null) return;
        SharedPreferences places = context.getSharedPreferences("watched", Context.MODE_PRIVATE);
        SharedPreferences.Editor edit = places.edit();
        int count = 0;
        for (Iterator<String> keys = other.keys(); keys.hasNext() && count++ < 400; ) {
            String key = keys.next(), theirs = other.optString(key), mine = places.getString(key, "");
            if (key.matches("[0-9a-z]+-[0-9a-z]+") && theirs.matches("\\d{1,12},\\d{1,12},\\d{1,15}") && StreamTuning.time(theirs) > StreamTuning.time(mine)) edit.putString(key, theirs);
        }
        edit.apply();
    }
    JSONArray tabs() {
        JSONArray tabs = new JSONArray();
        for (String page : store("browser").getString("openTabs", "").split("\n")) if (!page.isEmpty() && tabs.length() < 100) tabs.put(page);
        return tabs;
    }

    // ---- Notes

    private static final class Mine { final File file; final String text; Mine(File file, String text) { this.file = file; this.text = text; } }
    private Map<String, Mine> here(NoteStore store) {
        Map<String, Mine> notes = new HashMap<>();
        for (NoteStore.Note note : store.list()) notes.put((note.notebook.isEmpty() ? "" : note.notebook + "/") + note.file.getName(), new Mine(note.file, note.text));
        return notes;
    }
    private static String print(String text) { return Integer.toHexString(text.hashCode()) + "-" + Integer.toHexString(new StringBuilder(text).reverse().toString().hashCode()) + "-" + text.length(); }
    /** What is known of every note: its text's print, when it changed, and whether it was deleted. */
    private JSONObject known(Map<String, Mine> here) throws JSONException {
        JSONObject known = remembered("notes");
        long now = System.currentTimeMillis();
        List<String> gone = new ArrayList<>();
        for (Iterator<String> names = known.keys(); names.hasNext(); ) {
            String name = names.next();
            JSONArray old = known.getJSONArray(name);
            if (old.getInt(2) == 0 && !here.containsKey(name)) known.put(name, new JSONArray().put("").put(now).put(1));
            else if (old.getInt(2) == 1 && old.getLong(1) < now - KEEP_REMOVED) gone.add(name);
        }
        for (String name : gone) known.remove(name);
        for (Map.Entry<String, Mine> one : here.entrySet()) {
            String print = print(one.getValue().text);
            JSONArray old = known.optJSONArray(one.getKey());
            if (old == null || old.getInt(2) == 1 || !old.getString(0).equals(print)) known.put(one.getKey(), new JSONArray().put(print).put(one.getValue().file.lastModified()).put(0));
        }
        return known;
    }
    /** A folder that is missing for a moment must never look like notes that were deleted. */
    private boolean readable() {
        if (!NoteStore.folder().isDirectory()) for (Iterator<String> names = remembered("notes").keys(); names.hasNext(); ) if (remembered("notes").optJSONArray(names.next()).optInt(2) == 0) return false;
        return allowed();
    }
    private boolean allowed() { return NoteStore.folder().getParentFile().canRead() && (android.os.Build.VERSION.SDK_INT < 30 || android.os.Environment.isExternalStorageManager()); }

    JSONObject notes() throws JSONException {
        if (!readable()) return new JSONObject();
        Map<String, Mine> here = here(new NoteStore(context));
        JSONObject known = known(here), all = new JSONObject();
        long room = 16L << 20;
        for (Iterator<String> names = known.keys(); names.hasNext(); ) {
            String name = names.next();
            JSONArray one = known.getJSONArray(name);
            Mine mine = here.get(name);
            if (mine != null && (room -= mine.text.length()) < 0) continue;
            all.put(name, new JSONArray().put(one.getLong(1)).put(one.getInt(2)).put(mine == null ? "" : mine.text));
        }
        JSONObject base = new JSONObject();
        for (Map.Entry<String, Mine> one : here.entrySet()) base.put(one.getKey(), print(one.getValue().text));
        state.edit().putString("notes", known.toString()).putString("notesBase", base.toString()).apply();
        return all;
    }
    void notes(JSONObject other, String device) throws JSONException, IOException {
        if (other == null || !readable()) return;
        NoteStore store = new NoteStore(context);
        // The texts that all devices had last; anything else was changed here since.
        JSONObject base = remembered("notesBase");
        Map<String, Mine> here = here(store);
        JSONObject known = known(here);
        long limit = System.currentTimeMillis() + 86_400_000;
        for (Iterator<String> names = other.keys(); names.hasNext(); ) {
            String name = names.next();
            JSONArray theirs = other.getJSONArray(name);
            long time = theirs.getLong(0);
            boolean gone = theirs.getInt(1) == 1;
            String text = theirs.getString(2);
            if (!proper(name) || time > limit || text.getBytes(StandardCharsets.UTF_8).length > NoteStore.MAX_BYTES) continue;
            JSONArray mine = known.optJSONArray(name);
            Mine note = here.get(name);
            if (!gone && note != null && note.text.equals(text)) { base.put(name, print(text)); continue; }
            boolean changedHere = note != null && !base.optString(name).equals(print(note.text));
            if (mine != null && mine.getLong(1) >= time) {
                // Changed on both, and this one is the newer: the other text is kept beside it instead of being lost.
                if (changedHere && !gone && !base.optString(name).equals(print(text))) { store.save(NoteStore.beside(note.file), text); base.put(name, print(text)); }
                continue;
            }
            if (mine == null && gone) continue;
            File file = note != null ? note.file : new File(NoteStore.folder(), name);
            if (gone) {
                // A note that was changed here stays, whatever happened to it elsewhere. Otherwise it goes to the deleted notes.
                if (note == null || changedHere) continue;
                store.delete(file);
            } else {
                // Changed on both: the newer one gets the name, the other stays beside it.
                if (changedHere) store.save(NoteStore.beside(file), note.text);
                store.save(file, text);
                file.setLastModified(time);
            }
            known.put(name, new JSONArray().put(gone ? "" : print(text)).put(time).put(gone ? 1 : 0));
            if (gone) base.remove(name); else base.put(name, print(text));
        }
        state.edit().putString("notes", known.toString()).putString("notesBase", base.toString()).apply();
    }
    private static boolean proper(String name) {
        String[] parts = name.split("/", -1);
        if (parts.length > 2) return false;
        for (String part : parts) if (!AnkiPackage.safe(part) || part.startsWith(".")) return false;
        String end = name.toLowerCase(java.util.Locale.ROOT);
        return end.endsWith(".md") || end.endsWith(".txt");
    }
}
