package dev.fastsearch.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import dev.fastsearch.core.StudyHtml;
import dev.fastsearch.core.StudyMemory;
import dev.fastsearch.core.StudySchedule;
import dev.fastsearch.core.Zstd;

/**
 * Reads and writes Anki packages. Every version of .apkg and .colpkg can be read; written packages use the format
 * that all Anki versions open. Nothing in a package is run: it is a zip file with a database, pictures and sounds.
 */
final class AnkiPackage implements Closeable {
    private static final long MOST_DATABASE = 1L << 30, MOST_MEDIA = 2L << 30, DAY = 86_400_000L;
    static final class Deck { long id; String name; int cards, seen; }
    static final class Result { int added, skipped, media, updated; long deck; Set<String> wanted; File shelf; }

    private final Context app;
    private final File folder;
    private final ZipFile zip;
    private final SQLiteDatabase source;
    private final boolean modern;
    private final long created;
    private final Map<Long, StudyKind> kinds = new HashMap<>();
    final Map<Long, Deck> decks = new LinkedHashMap<>();
    int cards, seen, media;
    private final Map<String, String> files = new LinkedHashMap<>();

    static boolean named(String name) {
        String lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        return lower.endsWith(".apkg") || lower.endsWith(".colpkg");
    }
    static File mediaRoot(Context context) { return new File(context.getFilesDir(), "study-media"); }

    AnkiPackage(Context context, File file) throws IOException {
        app = context.getApplicationContext();
        folder = new File(app.getCacheDir(), "anki-" + Long.toString(System.nanoTime(), 36));
        if (!folder.mkdirs()) throw new IOException("There is no space to open this deck.");
        ZipFile opened = null;
        SQLiteDatabase database = null;
        boolean done = false;
        try {
            opened = zip = new ZipFile(file);
            ZipEntry newest = zip.getEntry("collection.anki21b"), middle = zip.getEntry("collection.anki21"), oldest = zip.getEntry("collection.anki2");
            ZipEntry chosen = newest != null ? newest : middle != null ? middle : oldest;
            if (chosen == null) throw new IOException("This is not an Anki deck.");
            File copy = new File(folder, "collection.db");
            try (InputStream in = zip.getInputStream(chosen); OutputStream out = new java.io.BufferedOutputStream(new FileOutputStream(copy))) {
                if (newest != null) Zstd.decode(new java.io.BufferedInputStream(in, 1 << 16), out, MOST_DATABASE);
                else copy(in, out, MOST_DATABASE);
            }
            database = source = SQLiteDatabase.openDatabase(copy.getPath(), null, SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.NO_LOCALIZED_COLLATORS, broken -> {});
            modern = there("notetypes");
            created = number("SELECT crt FROM col LIMIT 1") * 1000;
            if (modern) readModern(); else readClassic();
            readMediaNames(newest != null);
            count();
            done = true;
        } catch (SQLiteException | JSONException broken) { throw new IOException("This Anki deck could not be read.", broken); }
        finally { if (!done) { if (database != null) database.close(); if (opened != null) try { opened.close(); } catch (IOException ignored) {} delete(folder); } }
    }
    @Override public void close() {
        source.close();
        try { zip.close(); } catch (IOException ignored) { /* It was only read. */ }
        delete(folder);
    }

    private boolean there(String table) {
        try (Cursor c = source.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", new String[]{table})) { return c.moveToFirst(); }
    }
    private long number(String sql) { try (Cursor c = source.rawQuery(sql, null)) { return c.moveToFirst() ? c.getLong(0) : 0; } }

    private void readClassic() throws JSONException {
        String models, names;
        try (Cursor c = source.rawQuery("SELECT models,decks FROM col LIMIT 1", null)) {
            if (!c.moveToFirst()) throw new JSONException("empty");
            models = c.getString(0); names = c.getString(1);
        }
        JSONObject all = new JSONObject(models);
        for (Iterator<String> keys = all.keys(); keys.hasNext(); ) {
            String key = keys.next();
            JSONObject model = all.getJSONObject(key);
            JSONArray fields = model.getJSONArray("flds"), looks = model.getJSONArray("tmpls");
            String[] field = new String[fields.length()];
            StudyKind.Face[] face = new StudyKind.Face[looks.length()];
            for (int i = 0; i < field.length; i++) { JSONObject one = fields.getJSONObject(i); field[Math.min(field.length - 1, one.optInt("ord", i))] = one.getString("name"); }
            for (int i = 0; i < face.length; i++) { JSONObject one = looks.getJSONObject(i); face[Math.min(face.length - 1, one.optInt("ord", i))] = new StudyKind.Face(one.optString("name"), one.optString("qfmt"), one.optString("afmt")); }
            for (int i = 0; i < field.length; i++) if (field[i] == null) field[i] = "Field " + (i + 1);
            for (int i = 0; i < face.length; i++) if (face[i] == null) face[i] = new StudyKind.Face("", "", "");
            long id = Long.parseLong(key);
            kinds.put(id, new StudyKind(id, model.optString("name"), model.optString("css"), model.optInt("type") == 1, Arrays.asList(field), Arrays.asList(face)));
        }
        all = new JSONObject(names);
        for (Iterator<String> keys = all.keys(); keys.hasNext(); ) {
            String key = keys.next();
            Deck deck = new Deck();
            deck.id = Long.parseLong(key); deck.name = all.getJSONObject(key).optString("name", "Anki");
            decks.put(deck.id, deck);
        }
    }
    private void readModern() throws IOException {
        // These tables sort by a rule that only Anki knows, so they are read in the order they are stored.
        Map<Long, List<String>> fields = new HashMap<>();
        Map<Long, List<StudyKind.Face>> faces = new HashMap<>();
        try (Cursor c = source.rawQuery("SELECT ntid,ord,name FROM fields NOT INDEXED", null)) { while (c.moveToNext()) put(fields, c.getLong(0), c.getInt(1), c.getString(2), "Field"); }
        try (Cursor c = source.rawQuery("SELECT ntid,ord,name,config FROM templates NOT INDEXED", null)) {
            while (c.moveToNext()) {
                Wire config = new Wire(c.getBlob(3));
                String question = "", answer = "";
                while (config.next()) { if (config.field == 1) question = config.text(); else if (config.field == 2) answer = config.text(); }
                put(faces, c.getLong(0), c.getInt(1), new StudyKind.Face(c.getString(2), question, answer), new StudyKind.Face("", "", ""));
            }
        }
        try (Cursor c = source.rawQuery("SELECT id,name,config FROM notetypes NOT INDEXED", null)) {
            while (c.moveToNext()) {
                Wire config = new Wire(c.getBlob(2));
                boolean cloze = false; String css = "";
                while (config.next()) { if (config.field == 1) cloze = config.value == 1; else if (config.field == 3) css = config.text(); }
                long id = c.getLong(0);
                if (fields.containsKey(id) && faces.containsKey(id)) kinds.put(id, new StudyKind(id, c.getString(1), css, cloze, fields.get(id), faces.get(id)));
            }
        }
        try (Cursor c = source.rawQuery("SELECT id,name FROM decks NOT INDEXED", null)) {
            while (c.moveToNext()) { Deck deck = new Deck(); deck.id = c.getLong(0); deck.name = c.getString(1).replace("\u001f", "::"); decks.put(deck.id, deck); }
        }
    }
    private static <T> void put(Map<Long, List<T>> all, long id, int at, T value, T empty) throws IOException {
        if (at < 0 || at > 1000) throw new IOException("This Anki deck could not be read.");
        List<T> list = all.computeIfAbsent(id, key -> new ArrayList<>());
        while (list.size() <= at) list.add(empty);
        list.set(at, value);
    }
    /** Entries are numbered in the zip; "media" says which number is which file. */
    private void readMediaNames(boolean packed) throws IOException, JSONException {
        ZipEntry entry = zip.getEntry("media");
        if (entry == null) return;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = zip.getInputStream(entry)) { copy(in, bytes, 64L << 20); }
        byte[] list = bytes.toByteArray();
        if (packed || Zstd.marked(list)) {
            bytes = new ByteArrayOutputStream();
            Zstd.decode(new java.io.ByteArrayInputStream(list), bytes, 64L << 20);
            Wire all = new Wire(bytes.toByteArray());
            for (int at = 0; all.next(); ) if (all.field == 1) {
                Wire one = new Wire(all.bytes);
                String name = null, number = Integer.toString(at++);
                while (one.next()) { if (one.field == 1) name = one.text(); else if (one.field == 255) number = Long.toString(one.value); }
                if (name != null && zip.getEntry(number) != null) files.put(number, name);
            }
        } else if (list.length > 0) {
            JSONObject names = new JSONObject(new String(list, StandardCharsets.UTF_8));
            for (Iterator<String> keys = names.keys(); keys.hasNext(); ) { String key = keys.next(); if (zip.getEntry(key) != null) files.put(key, names.getString(key)); }
        }
        media = files.size();
    }
    private void count() {
        try (Cursor c = source.rawQuery("SELECT CASE WHEN odid<>0 THEN odid ELSE did END,COUNT(*),SUM(CASE WHEN reps>0 THEN 1 ELSE 0 END) FROM cards GROUP BY 1", null)) {
            while (c.moveToNext()) {
                Deck deck = decks.get(c.getLong(0));
                if (deck == null) { deck = new Deck(); deck.id = c.getLong(0); deck.name = "Anki"; decks.put(deck.id, deck); }
                deck.cards = c.getInt(1); deck.seen = c.getInt(2); cards += deck.cards; seen += deck.seen;
            }
        }
        decks.values().removeIf(deck -> deck.cards == 0);
    }

    /** Adds what is new. Cards that are already here stay as they are, with their own progress. */
    Result save(StudyStore store, boolean progress, long now) throws IOException { return save(store, progress, now, false); }
    /**
     * @param merge the package is another device's copy: cards that are here take the newer review and the newer text,
     *              what was deleted here stays deleted, and pictures come later
     */
    Result save(StudyStore store, boolean progress, long now, boolean merge) throws IOException {
        Result result = new Result();
        String place = Long.toString(now, 36);
        File shelf = new File(mediaRoot(app), place);
        boolean done = false;
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            Map<Long, Long> homes = new HashMap<>(), kept = new HashMap<>();
            Map<Long, StudyKind> types = new HashMap<>();
            Map<Long, Map<String, Long>> present = new HashMap<>();
            Set<String> used = new HashSet<>();
            long today = StudyStore.day(now, 0);
            Map<String, Long> notesHere = new HashMap<>();
            Map<String, Long> everywhere = new HashMap<>();
            Set<String> dropped = new HashSet<>(), edited = new HashSet<>();
            Map<String, Long> twins = new HashMap<>();
            String mine = "any" + install(app);
            if (merge) {
                try (Cursor old = db.rawQuery("SELECT n.guid,c.ord,c.id,n.id FROM cards c JOIN notes n ON n.id=c.note", null)) {
                    while (old.moveToNext()) { everywhere.put(old.getString(0) + '\n' + old.getInt(1), old.getLong(2)); notesHere.put(old.getString(0), old.getLong(3)); }
                }
                try (Cursor old = db.rawQuery("SELECT id FROM cards WHERE note IS NULL OR note=0", null)) { while (old.moveToNext()) everywhere.put(mine + Long.toString(old.getLong(0), 36) + "\n0", old.getLong(0)); }
                try (Cursor old = db.rawQuery("SELECT c.id,d.name,c.front,c.back FROM cards c JOIN decks d ON d.id=c.deck WHERE c.note IS NULL OR c.note=0 ORDER BY c.id DESC", null)) { while (old.moveToNext()) twins.put(old.getString(1) + '\n' + old.getString(2) + '\n' + old.getString(3), old.getLong(0)); }
                try (Cursor old = db.rawQuery("SELECT guid,ord FROM dropped", null)) { while (old.moveToNext()) dropped.add(old.getString(0) + '\n' + old.getInt(1)); }
            }
            try (Cursor c = source.rawQuery("SELECT c.id,c.nid,CASE WHEN c.odid<>0 THEN c.odid ELSE c.did END,c.ord,c.type,c.queue,CASE WHEN c.odue<>0 THEN c.odue ELSE c.due END,"
                    + "c.ivl,c.factor,c.reps,c.lapses,c.data,n.guid,n.mid,n.tags,n.flds,n.mod FROM cards c JOIN notes n ON n.id=c.nid ORDER BY c.nid,c.ord", null)) {
                long lastNote = -1, savedNote = -1;
                while (c.moveToNext()) {
                    StudyStore.checkCanceled();
                    StudyKind kind = kinds.get(c.getLong(13));
                    if (kind == null || kind.faces.isEmpty()) { result.skipped++; continue; }
                    if (merge) {
                        String card = c.getString(12) + '\n' + c.getInt(3);
                        Long here = everywhere.get(card);
                        // A plain card of this device that is gone from it was deleted here.
                        if (dropped.contains(card) || here == null && c.getString(12).startsWith(mine)) { result.skipped++; continue; }
                        if (here != null) {
                            if (newer(db, here, c, now, today)) { kept.put(c.getLong(0), here); result.updated++; }
                            Long note = notesHere.get(c.getString(12));
                            if (note != null && edited.add(c.getString(12)) && rewrite(db, note, kind, c, decks.containsKey(c.getLong(2)) ? decks.get(c.getLong(2)).name : "Anki", place)) { result.updated++; used.addAll(StudyHtml.files(c.getString(15))); }
                            result.skipped++;
                            continue;
                        }
                    }
                    long theirs = c.getLong(2);
                    Long home = homes.get(theirs);
                    String name = decks.containsKey(theirs) ? decks.get(theirs).name : "Anki";
                    if (home == null) {
                        home = store.deckNamed(db, name); homes.put(theirs, home);
                        Map<String, Long> have = new HashMap<>();
                        try (Cursor old = db.rawQuery("SELECT n.guid,c.ord,c.id FROM cards c JOIN notes n ON n.id=c.note WHERE c.deck=?", new String[]{Long.toString(home)})) {
                            while (old.moveToNext()) have.put(old.getString(0) + '\n' + old.getInt(1), old.getLong(2));
                        }
                        present.put(home, have);
                        if (result.deck == 0) result.deck = home;
                    }
                    String guid = c.getString(12);
                    int ord = c.getInt(3);
                    if (present.get(home).containsKey(guid + '\n' + ord)) { result.skipped++; continue; }
                    List<String> fields = Arrays.asList(c.getString(15).split("\u001f", -1));
                    String tags = c.getString(14) == null ? "" : c.getString(14).trim();
                    // The same card typed on two devices before they knew each other becomes one: both settle on the smaller name.
                    Long twin = null;
                    if (merge && !twins.isEmpty() && ord == 0 && kind.faces.size() == 1) {
                        String[] both = kind.words(fields, tags, name, 0);
                        twin = twins.remove(name + '\n' + both[0] + '\n' + both[1]);
                        if (twin != null && (mine + Long.toString(twin, 36)).compareTo(guid) < 0) { result.skipped++; continue; }
                    }
                    if (merge && notesHere.containsKey(guid)) { savedNote = notesHere.get(guid); lastNote = c.getLong(1); }
                    else if (c.getLong(1) != lastNote || savedNote < 0) {
                        StudyKind type = types.get(kind.id);
                        if (type == null) { type = own(db, kind); types.put(kind.id, type); used.addAll(StudyHtml.files(kind.css)); for (StudyKind.Face face : kind.faces) { used.addAll(StudyHtml.files(face.question)); used.addAll(StudyHtml.files(face.answer)); } }
                        ContentValues note = new ContentValues();
                        note.put("guid", guid); note.put("kind", type.id); note.put("fields", c.getString(15)); note.put("tags", tags); note.put("media", place); note.put("edited", merge && c.getLong(16) > UNEDITED ? c.getLong(16) * 1000 : 0);
                        savedNote = db.insertOrThrow("notes", null, note);
                        lastNote = c.getLong(1);
                        used.addAll(StudyHtml.files(c.getString(15)));
                    }
                    if (twin != null) {
                        ContentValues same = new ContentValues();
                        same.put("note", savedNote); same.put("ord", 0);
                        db.update("cards", same, "id=" + twin, null);
                        if (newer(db, twin, c, now, today)) kept.put(c.getLong(0), twin);
                        result.updated++; result.skipped++;
                        continue;
                    }
                    String[] sides = kind.words(fields, tags, name, ord);
                    ContentValues card = new ContentValues();
                    card.put("deck", home); card.put("note", savedNote); card.put("ord", ord); card.put("front", sides[0]); card.put("back", sides[1]);
                    card.put("rung", 0); card.put("due", now); card.put("asleep", c.getInt(5) == -1 ? 1 : 0);
                    if (progress) schedule(card, c, now, today);
                    long saved = StudyStore.insertCard(db, card);
                    if (!merge) db.delete("dropped", "guid=? AND ord=?", new String[]{guid, Integer.toString(ord)});
                    if (progress && c.getInt(9) > 0) kept.put(c.getLong(0), saved);
                    result.added++;
                }
            }
            int listed = 0;
            for (Deck deck : decks.values()) listed += deck.cards;
            if (listed > 0 && result.added + result.skipped == 0) throw new IOException("This Anki deck could not be read.");
            if (!kept.isEmpty()) history(db, kept);
            if (merge) { result.wanted = used; result.shelf = shelf; }
            else if (result.added > 0) result.media = unpack(shelf, used);
            StudyStore.checkCanceled();
            db.setTransactionSuccessful();
            done = true;
            return result;
        } catch (SQLiteException broken) { throw new IOException("This Anki deck could not be read.", broken); }
        finally { db.endTransaction(); if (!done || result.media == 0) delete(shelf); }
    }
    private static final long UNEDITED = 1_500_000_000L;
    private boolean newer(SQLiteDatabase db, long here, Cursor c, long now, long today) {
        if (c.getInt(9) == 0) return false;
        ContentValues card = new ContentValues();
        schedule(card, c, now, today);
        Long last = card.getAsLong("last");
        try (Cursor old = db.rawQuery("SELECT last FROM cards WHERE id=" + here, null)) { if (last == null || !old.moveToFirst() || last < old.getLong(0) + 1000) return false; }
        card.remove("begun");
        db.update("cards", card, "id=" + here, null);
        return true;
    }
    private boolean rewrite(SQLiteDatabase db, long here, StudyKind kind, Cursor c, String deck, String place) throws IOException {
        long mod = c.getLong(16);
        if (mod <= UNEDITED) return false;
        try (Cursor old = db.rawQuery("SELECT edited,kind FROM notes WHERE id=" + here, null)) { if (!old.moveToFirst() || old.getLong(0) / 1000 >= mod || old.getLong(1) != kind.id) return false; }
        String fields = c.getString(15), tags = c.getString(14) == null ? "" : c.getString(14).trim();
        List<String> texts = Arrays.asList(fields.split("\u001f", -1));
        ContentValues note = new ContentValues();
        note.put("fields", fields); note.put("tags", tags); note.put("edited", mod * 1000);
        if (!StudyHtml.files(fields).isEmpty()) note.put("media", place);
        db.update("notes", note, "id=" + here, null);
        List<long[]> cards = new ArrayList<>();
        try (Cursor old = db.rawQuery("SELECT id,ord FROM cards WHERE note=" + here, null)) { while (old.moveToNext()) cards.add(new long[]{old.getLong(0), old.getLong(1)}); }
        for (long[] card : cards) {
            String[] sides = kind.words(texts, tags, deck, (int) card[1]);
            ContentValues row = new ContentValues();
            row.put("front", sides[0]); row.put("back", sides[1]);
            StudyStore.update(db, row, card[0]);
        }
        return true;
    }
    /** The same type from an earlier import is used again; a changed one gets a number of its own. */
    private static StudyKind own(SQLiteDatabase db, StudyKind kind) throws IOException {
        long id = kind.id;
        for (int i = 0; i < 1000; i++, id++) {
            try (Cursor c = db.rawQuery("SELECT css,spec FROM kinds WHERE id=?", new String[]{Long.toString(id)})) {
                if (c.moveToFirst() && !(c.getString(0).equals(kind.css) && c.getString(1).equals(kind.spec()))) continue;
            }
            StudyKind mine = new StudyKind(id, kind.name, kind.css, kind.cloze, kind.fields, kind.faces);
            StudyStore.keep(db, mine);
            return mine;
        }
        throw new IOException("This card type could not be read.");
    }
    private void schedule(ContentValues card, Cursor c, long now, long today) {
        int type = c.getInt(4), days = Math.max(0, c.getInt(7)), ease = c.getInt(8);
        long due = c.getLong(6);
        if (type == 0) return;
        double stability = 0, difficulty = 0;
        long last = 0;
        String data = c.getString(11);
        if (data != null && data.startsWith("{")) try {
            JSONObject extra = new JSONObject(data);
            stability = extra.optDouble("s", 0); difficulty = extra.optDouble("d", 0); last = extra.optLong("lrt", 0) * 1000;
        } catch (JSONException old) { /* Older versions keep other things there. */ }
        long when;
        // Times of learning cards are seconds, or a day number when the step is longer than a day.
        if (type == 2 || due < 1_000_000_000L) when = StudyStore.day(created + due * DAY, 0); else when = due * 1000;
        if (last <= 0 || last > now) last = Math.min(now, type == 2 ? when - days * DAY : now);
        StudyMemory.State guess = StudyMemory.known(Math.max(1, days), ease, Math.max(0, last));
        if (!(stability > 0)) stability = type == 2 || type == 3 ? guess.stability : .4;
        if (!(difficulty >= 1 && difficulty <= 10)) difficulty = guess.difficulty;
        card.putAll(StudyStore.memory(new StudyMemory.State(type == 1 ? StudyMemory.LEARNING : type == 3 ? StudyMemory.RELEARNING : StudyMemory.REVIEW, 0, stability, difficulty, Math.max(0, last))));
        card.put("due", Math.max(0, when)); card.put("rung", type == 2 ? StudyStore.rung(days) : 0);
        card.put("reps", Math.max(1, c.getInt(9))); card.put("lapses", Math.max(0, c.getInt(10))); card.put("begun", Math.max(1, Math.min(last, today - 1)));
    }
    private void history(SQLiteDatabase db, Map<Long, Long> kept) throws IOException {
        StudySchedule.Choice[] choices = StudySchedule.Choice.values();
        try (Cursor c = source.rawQuery("SELECT id,cid,ease,ivl,lastIvl FROM revlog ORDER BY id", null)) {
            while (c.moveToNext()) {
                StudyStore.checkCanceled();
                Long card = kept.get(c.getLong(1));
                int ease = c.getInt(2);
                if (card == null || ease < 1 || ease > 4) continue;
                // Positive intervals are days, negative ones seconds.
                long time = c.getLong(0), after = c.getLong(3), before = c.getLong(4);
                if (android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM reviews WHERE card=" + card + " AND event_time=" + time, null) > 0) continue;
                ContentValues row = new ContentValues();
                row.put("card", card); row.put("event_time", time); row.put("rating", choices[ease - 1].name()); row.put("schedule_ver", StudyMemory.VERSION);
                row.put("rung_before", StudyStore.rung((int) Math.max(0, Math.min(40000, before)))); row.put("due_before", time);
                row.put("rung_after", StudyStore.rung((int) Math.max(0, Math.min(40000, after)))); row.put("due_after", time + (after > 0 ? after * DAY : -after * 1000));
                db.insertOrThrow("reviews", null, row);
            }
        }
    }
    private int unpack(File shelf, Set<String> used) throws IOException {
        int count = 0;
        long room = Math.min(MOST_MEDIA, app.getFilesDir().getUsableSpace() - (200L << 20)), size = 0;
        for (Map.Entry<String, String> file : files.entrySet()) {
            StudyStore.checkCanceled();
            String name = file.getValue();
            // Anki keeps files that start with a line for card styles; everything else is only taken when a card shows it.
            if (!safe(name) || !used.contains(name) && !used.contains(java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC)) && !name.startsWith("_")) continue;
            if (count == 0 && !shelf.isDirectory() && !shelf.mkdirs()) throw new IOException("There is no space for the pictures and sounds of this deck.");
            File target = new File(shelf, name);
            try (java.io.BufferedInputStream in = new java.io.BufferedInputStream(zip.getInputStream(zip.getEntry(file.getKey())), 1 << 16); OutputStream out = new java.io.BufferedOutputStream(new FileOutputStream(target))) {
                in.mark(8);
                byte[] start = new byte[4];
                int n = in.read(start);
                in.reset();
                size += n == 4 && Zstd.marked(start) ? Zstd.decode(in, out, Math.max(0, room - size)) : copy(in, out, Math.max(0, room - size));
            }
            count++;
        }
        return count;
    }
    static boolean safe(String name) {
        return !name.isEmpty() && name.length() < 200 && !name.equals(".") && !name.equals("..") && name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf('\0') < 0;
    }
    private static long copy(InputStream in, OutputStream out, long limit) throws IOException {
        byte[] part = new byte[1 << 16];
        long size = 0;
        for (int n; (n = in.read(part)) != -1; ) {
            StudyStore.checkCanceled();
            size += n;
            if (size > limit) throw new IOException("There is no space for the pictures and sounds of this deck.");
            out.write(part, 0, n);
        }
        return size;
    }
    static void delete(File folder) {
        File[] inside = folder.listFiles();
        if (inside != null) for (File file : inside) delete(file);
        folder.delete();
    }
    /** Pictures and sounds of decks that were deleted. */
    static void tidy(Context context, StudyStore store) {
        File[] shelves = mediaRoot(context).listFiles();
        if (shelves == null || shelves.length == 0) return;
        Set<String> used = store.mediaFolders();
        for (File shelf : shelves) if (!used.contains(shelf.getName()) && System.currentTimeMillis() - shelf.lastModified() > 3_600_000L) delete(shelf);
    }

    /** Reads the few parts of Anki's binary settings that matter here. */
    private static final class Wire {
        private final byte[] data;
        private int at;
        int field;
        long value;
        byte[] bytes;
        Wire(byte[] data) { this.data = data == null ? new byte[0] : data; }
        boolean next() throws IOException {
            if (at >= data.length) return false;
            long key = varint();
            field = (int) (key >>> 3); bytes = null; value = 0;
            switch ((int) key & 7) {
                case 0: value = varint(); return true;
                case 1: at += 8; break;
                case 5: at += 4; break;
                case 2:
                    long size = varint();
                    if (size < 0 || size > data.length - at) throw new IOException("This Anki deck could not be read.");
                    bytes = Arrays.copyOfRange(data, at, at + (int) size); at += (int) size; return true;
                default: throw new IOException("This Anki deck could not be read.");
            }
            if (at > data.length) throw new IOException("This Anki deck could not be read.");
            return true;
        }
        String text() { return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8); }
        private long varint() throws IOException {
            long result = 0;
            for (int shift = 0; shift < 64 && at < data.length; shift += 7) { byte b = data[at++]; result |= (long) (b & 127) << shift; if (b >= 0) return result; }
            throw new IOException("This Anki deck could not be read.");
        }
    }

    // ---- Writing

    /** Decks as one package with cards, looks, pictures, sounds, due dates and history. */
    static void write(Context context, StudyStore store, List<StudyStore.Deck> chosen, boolean progress, OutputStream output) throws Exception { write(context, store, chosen, progress, output, null); }
    /** @param apart when given, pictures and sounds are listed there by name and left out of the package */
    static void write(Context context, StudyStore store, List<StudyStore.Deck> chosen, boolean progress, OutputStream output, Map<String, File> apart) throws Exception {
        File folder = new File(context.getCacheDir(), "anki-out-" + Long.toString(System.nanoTime(), 36));
        if (!folder.mkdirs()) throw new IOException("There is no space to save this deck.");
        try {
            File file = new File(folder, "collection.anki2");
            Map<String, File> media = new LinkedHashMap<>();
            SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.CREATE_IF_NECESSARY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            try { db.rawQuery("PRAGMA journal_mode=MEMORY", null).close(); fill(context, store, chosen, progress, db, media); }
            finally { db.close(); }
            ZipOutputStream zip = new ZipOutputStream(output);
            put(zip, "collection.anki2", file);
            JSONObject names = new JSONObject();
            int at = 0;
            if (apart != null) apart.putAll(media);
            else for (Map.Entry<String, File> entry : media.entrySet()) {
                names.put(Integer.toString(at), entry.getKey());
                put(zip, Integer.toString(at++), entry.getValue());
            }
            zip.putNextEntry(new ZipEntry("media"));
            zip.write(names.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.finish();
        } finally { delete(folder); }
    }
    private static void put(ZipOutputStream zip, String name, File file) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream in = new FileInputStream(file)) { copy(in, zip, Long.MAX_VALUE); }
        zip.closeEntry();
    }
    private static void fill(Context context, StudyStore store, List<StudyStore.Deck> chosen, boolean progress, SQLiteDatabase db, Map<String, File> media) throws Exception {
        long now = System.currentTimeMillis(), mod = now / 1000;
        long start = StudyStore.day(now, -3000);
        db.beginTransaction();
        try {
            for (String sql : new String[]{
                    "CREATE TABLE col (id integer primary key,crt integer not null,mod integer not null,scm integer not null,ver integer not null,dty integer not null,usn integer not null,ls integer not null,conf text not null,models text not null,decks text not null,dconf text not null,tags text not null)",
                    "CREATE TABLE notes (id integer primary key,guid text not null,mid integer not null,mod integer not null,usn integer not null,tags text not null,flds text not null,sfld integer not null,csum integer not null,flags integer not null,data text not null)",
                    "CREATE TABLE cards (id integer primary key,nid integer not null,did integer not null,ord integer not null,mod integer not null,usn integer not null,type integer not null,queue integer not null,due integer not null,ivl integer not null,factor integer not null,reps integer not null,lapses integer not null,left integer not null,odue integer not null,odid integer not null,flags integer not null,data text not null)",
                    "CREATE TABLE revlog (id integer primary key,cid integer not null,usn integer not null,ease integer not null,ivl integer not null,lastIvl integer not null,factor integer not null,time integer not null,type integer not null)",
                    "CREATE TABLE graves (usn integer not null,oid integer not null,type integer not null)",
                    "CREATE INDEX ix_notes_usn on notes (usn)", "CREATE INDEX ix_cards_usn on cards (usn)", "CREATE INDEX ix_revlog_usn on revlog (usn)", "CREATE INDEX ix_cards_nid on cards (nid)",
                    "CREATE INDEX ix_cards_sched on cards (did,queue,due)", "CREATE INDEX ix_revlog_cid on revlog (cid)", "CREATE INDEX ix_notes_csum on notes (csum)"}) db.execSQL(sql);
            // Numbers in Anki are the time a thing was made; these stay the same for every export of a deck.
            JSONObject decks = new JSONObject().put("1", deck(1, "Default", mod));
            JSONObject models = new JSONObject();
            Map<Long, StudyStore.Note> notes = new HashMap<>();
            Map<Long, Long> cardIds = new HashMap<>();
            Set<Long> writtenNotes = new HashSet<>();
            Map<File, String> renamed = new HashMap<>();
            int place = 0;
            for (StudyStore.Deck deck : chosen) {
            long did = 1_600_000_000_000L + deck.id;
            decks.put(Long.toString(did), deck(did, deck.name, mod));
            for (int offset = 0; ; offset += StudyStore.LIST_LIMIT) {
                List<StudyStore.Card> page = store.cards(deck.id, offset);
                for (int i = 0; i < Math.min(page.size(), StudyStore.LIST_LIMIT); i++) {
                    StudyStore.checkCanceled();
                    StudyStore.Card card = page.get(i);
                    StudyStore.Note note = card.note <= 0 ? null : notes.get(card.note);
                    if (card.note > 0 && note == null) { note = store.note(card.note); notes.clear(); notes.put(card.note, note); }
                    StudyKind kind = note == null ? StudyKind.basic() : note.kind;
                    if (!models.has(Long.toString(kind.id))) {
                        models.put(Long.toString(kind.id), model(kind, did, mod));
                        if (note != null) { Set<String> look = StudyHtml.files(kind.css); for (StudyKind.Face face : kind.faces) { look.addAll(StudyHtml.files(face.question)); look.addAll(StudyHtml.files(face.answer)); } collect(context, note.media, look, media, renamed); }
                    }
                    long nid = card.note > 0 ? 1_500_000_000_000L + card.note : 1_400_000_000_000L + card.id;
                    if (writtenNotes.add(nid)) {
                        String fields = note == null ? StudyHtml.escape(card.text.front) + '\u001f' + StudyHtml.escape(card.text.back) : String.join("\u001f", note.fields);
                        if (note != null) fields = collect(context, note.media, StudyHtml.files(fields), media, renamed, fields);
                        String first = fields.substring(0, fields.indexOf('\u001f') < 0 ? fields.length() : fields.indexOf('\u001f'));
                        String sort = StudyHtml.text(first);
                        db.execSQL("INSERT INTO notes VALUES(?,?,?,?,-1,?,?,?,?,0,'')", new Object[]{nid, note == null ? "any" + install(context) + Long.toString(card.id, 36) : note.guid,
                                kind.id, note == null || note.edited == 0 ? UNEDITED : note.edited / 1000, note == null || note.tags.isEmpty() ? "" : " " + note.tags.trim() + " ", fields, sort, sum(sort)});
                    }
                    long cid = 1_450_000_000_000L + card.id;
                    cardIds.put(card.id, cid);
                    int phase = progress ? card.memory.phase : StudyMemory.NEW, type = phase == StudyMemory.NEW ? 0 : phase == StudyMemory.LEARNING ? 1 : phase == StudyMemory.RELEARNING ? 3 : 2;
                    int days = type == 2 ? (int) Math.max(1, Math.round((card.due - card.memory.last) / (double) DAY)) : type == 3 ? 1 : 0;
                    long due = type == 0 ? ++place : type == 2 ? Math.round((StudyStore.day(card.due, 0) - start) / (double) DAY) : card.due / 1000;
                    int queue = card.asleep ? -1 : type == 3 ? 1 : type;
                    String data = type == 0 ? "{}" : new JSONObject().put("s", round(card.memory.stability)).put("d", round(card.memory.difficulty)).put("dr", deck.goal).put("lrt", card.memory.last / 1000).toString();
                    db.execSQL("INSERT INTO cards VALUES(?,?,?,?,?,-1,?,?,?,?,?,?,?,?,0,0,0,?)", new Object[]{cid, nid, did, card.ord, mod, type, queue, due, days,
                            type == 0 ? 0 : (int) Math.max(1300, 1300 + (10 - card.memory.difficulty) * 240), progress ? card.reps : 0, progress ? card.lapses : 0, type == 1 || type == 3 ? 1001 : 0, data});
                }
                if (page.size() <= StudyStore.LIST_LIMIT) break;
            }
            }
            if (cardIds.isEmpty()) throw new IOException("This deck has no cards to export.");
            for (StudyStore.Deck deck : chosen) if (progress) store.eachReview(deck.id, (card, time, rating, before, after, rungBefore) -> {
                Long cid = cardIds.get(card);
                if (cid == null) return;
                long ivl = after - time >= DAY / 2 ? Math.max(1, Math.round((after - StudyStore.day(time, 0)) / (double) DAY)) : -Math.max(1, (after - time) / 1000);
                long id = time;
                while (android.database.DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM revlog WHERE id=" + id, null) > 0) id++;
                db.execSQL("INSERT INTO revlog VALUES(?,?,-1,?,?,?,2500,0,?)", new Object[]{id, cid, rating, ivl, 0, rungBefore == 0 ? 0 : 1});
            });

            JSONObject options = new JSONObject("{\"1\":{\"id\":1,\"mod\":0,\"name\":\"Default\",\"usn\":0,\"maxTaken\":60,\"autoplay\":true,\"timer\":0,\"replayq\":true,\"new\":{\"bury\":false,\"delays\":[1.0,10.0],\"initialFactor\":2500,\"ints\":[1,4,0],\"order\":1,\"perDay\":"
                    + chosen.get(0).perDay + "},\"rev\":{\"bury\":false,\"ease4\":1.3,\"ivlFct\":1.0,\"maxIvl\":36500,\"perDay\":200,\"hardFactor\":1.2},\"lapse\":{\"delays\":[10.0],\"leechAction\":1,\"leechFails\":8,\"minInt\":1,\"mult\":0.0},\"dyn\":false}}");
            JSONObject settings = new JSONObject("{\"nextPos\":" + (place + 1) + ",\"estTimes\":true,\"activeDecks\":[1],\"sortType\":\"noteFld\",\"timeLim\":0,\"sortBackwards\":false,\"addToCur\":true,\"curDeck\":1,\"newSpread\":0,\"dueCounts\":true,\"collapseTime\":1200}");
            db.execSQL("INSERT INTO col VALUES(1,?,?,?,11,0,0,0,?,?,?,?,'{}')", new Object[]{start / 1000 + 14400, now, now, settings.toString(), models.toString(), decks.toString(), options.toString()});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    private static double round(double value) { return Math.round(value * 10000) / 10000d; }
    private static String install(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("study", Context.MODE_PRIVATE);
        String id = prefs.getString("install", null);
        if (id == null) { id = StudyStore.guid().substring(0, 6); prefs.edit().putString("install", id).apply(); }
        return id;
    }
    private static JSONObject deck(long id, String name, long mod) throws JSONException {
        return new JSONObject().put("id", id).put("name", name).put("mod", mod).put("usn", -1).put("lrnToday", new JSONArray("[0,0]")).put("revToday", new JSONArray("[0,0]"))
                .put("newToday", new JSONArray("[0,0]")).put("timeToday", new JSONArray("[0,0]")).put("collapsed", false).put("browserCollapsed", false).put("desc", "").put("dyn", 0)
                .put("conf", 1).put("extendNew", 0).put("extendRev", 0);
    }
    private static JSONObject model(StudyKind kind, long deck, long mod) throws JSONException {
        JSONArray fields = new JSONArray(), looks = new JSONArray(), needed = new JSONArray();
        for (int i = 0; i < kind.fields.size(); i++)
            fields.put(new JSONObject().put("name", kind.fields.get(i)).put("ord", i).put("sticky", false).put("rtl", false).put("font", "Arial").put("size", 20).put("media", new JSONArray()));
        for (int i = 0; i < kind.faces.size(); i++) {
            StudyKind.Face face = kind.faces.get(i);
            looks.put(new JSONObject().put("name", face.name.isEmpty() ? "Card " + (i + 1) : face.name).put("ord", i).put("qfmt", face.question).put("afmt", face.answer).put("did", JSONObject.NULL).put("bqfmt", "").put("bafmt", ""));
            needed.put(new JSONArray().put(i).put("any").put(new JSONArray().put(0)));
        }
        return new JSONObject().put("id", kind.id).put("name", kind.name).put("type", kind.cloze ? 1 : 0).put("mod", mod).put("usn", -1).put("sortf", 0).put("did", deck).put("tmpls", looks).put("flds", fields)
                .put("css", kind.css).put("latexPre", "\\documentclass[12pt]{article}\n\\special{papersize=3in,5in}\n\\usepackage[utf8]{inputenc}\n\\usepackage{amssymb,amsmath}\n\\pagestyle{empty}\n\\setlength{\\parindent}{0in}\n\\begin{document}\n")
                .put("latexPost", "\\end{document}").put("latexsvg", false).put("req", needed).put("tags", new JSONArray()).put("vers", new JSONArray());
    }
    /** Anki's quick check for equal notes: the first 32 bits of the SHA-1 of the first field. */
    private static long sum(String text) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
        return (hash[0] & 255L) << 24 | (hash[1] & 255) << 16 | (hash[2] & 255) << 8 | hash[3] & 255;
    }
    private static void collect(Context context, String shelf, Set<String> names, Map<String, File> media, Map<File, String> renamed) { collect(context, shelf, names, media, renamed, ""); }
    /** Two imports can hold different pictures with one name; the second gets a new name in the copy. */
    private static String collect(Context context, String shelf, Set<String> names, Map<String, File> media, Map<File, String> renamed, String fields) {
        if (shelf.isEmpty()) return fields;
        for (String name : names) {
            if (!safe(name)) continue;
            File file = new File(new File(mediaRoot(context), shelf), name);
            if (!file.isFile()) continue;
            String known = renamed.get(file);
            if (known == null) {
                known = name;
                File taken = media.get(name);
                if (taken != null && taken.length() != file.length()) known = shelf + "-" + name;
                if (!media.containsKey(known)) media.put(known, file);
                renamed.put(file, known);
            }
            if (!known.equals(name)) fields = fields.replace(name, known);
        }
        return fields;
    }
}
