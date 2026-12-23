package dev.fastsearch.android;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Pages that were visited and pages that were bookmarked, with their titles and dates. Private windows never come here. */
final class BrowserLibrary extends SQLiteOpenHelper {
    static final int PAGES = 20_000, BOOKMARKS = 5_000;
    private static final int TITLE = 300, ADDRESS = 4096;
    private static final long KEEP_REMOVED = 90L * 86_400_000;
    static final class Page {
        final String address, title;
        final long time;
        final int visits;
        final boolean bookmark;
        Page(String address, String title, long time, int visits, boolean bookmark) { this.address = address; this.title = title == null ? "" : title; this.time = time; this.visits = visits; this.bookmark = bookmark; }
        URI uri() { return BrowserRules.browsingHttps(address); }
        String site() { URI uri = uri(); String host = uri == null || uri.getHost() == null ? address : uri.getHost(); return host.startsWith("www.") ? host.substring(4) : host; }
        String name() { return title.isEmpty() ? site() : title; }
    }

    private static BrowserLibrary shared;
    static synchronized BrowserLibrary get(Context context) {
        if (shared == null) shared = new BrowserLibrary(context.getApplicationContext(), "browsing.db");
        return shared;
    }
    BrowserLibrary(Context context, String name) { super(context, name, null, 1); setWriteAheadLoggingEnabled(true); }

    @Override public void onCreate(SQLiteDatabase db) {
        // A removed row stays for a while without its content, so another device learns that it was removed.
        db.execSQL("CREATE TABLE pages(url TEXT PRIMARY KEY,title TEXT NOT NULL DEFAULT '',visits INTEGER NOT NULL DEFAULT 1,last INTEGER NOT NULL,gone INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID");
        db.execSQL("CREATE INDEX pages_last ON pages(last)");
        db.execSQL("CREATE TABLE marks(url TEXT PRIMARY KEY,title TEXT NOT NULL DEFAULT '',added INTEGER NOT NULL,changed INTEGER NOT NULL,gone INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID");
        db.execSQL("CREATE TABLE erased(id INTEGER PRIMARY KEY CHECK(id=1),since INTEGER NOT NULL,until INTEGER NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int from, int to) { /* The first version. */ }

    /** Bookmarks and recent pages from before this library. They had no dates, so their order is kept instead. */
    void adopt(List<URI> bookmarks, List<URI> visited) {
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int i = 0;
            for (URI page : bookmarks) { ContentValues row = new ContentValues(); String url = page.toASCIIString(); row.put("url", url); row.put("added", now - i); row.put("changed", now - i++); db.insertWithOnConflict("marks", null, row, SQLiteDatabase.CONFLICT_IGNORE); }
            for (URI page : visited) { ContentValues row = new ContentValues(); row.put("url", page.toASCIIString()); row.put("last", now - 1000L * i++); db.insertWithOnConflict("pages", null, row, SQLiteDatabase.CONFLICT_IGNORE); }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private static String cut(String text, int most) { if (text == null) return ""; text = text.trim(); return text.length() <= most ? text : text.substring(0, Character.isHighSurrogate(text.charAt(most - 1)) ? most - 1 : most); }

    void visit(String url, String title) {
        if (url == null || url.length() > ADDRESS) return;
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        try (android.database.sqlite.SQLiteStatement change = db.compileStatement("UPDATE pages SET visits=CASE WHEN gone=1 THEN 1 WHEN last<? THEN visits+1 ELSE visits END,title=CASE WHEN ?='' AND gone=0 THEN title ELSE ? END,last=?,gone=0 WHERE url=?")) {
            change.bindLong(1, now - 30_000); change.bindString(2, cut(title, TITLE)); change.bindString(3, cut(title, TITLE)); change.bindLong(4, now); change.bindString(5, url);
            if (change.executeUpdateDelete() > 0) return;
        }
        ContentValues row = new ContentValues();
        row.put("url", url); row.put("title", cut(title, TITLE)); row.put("last", now);
        db.insert("pages", null, row);
        if ((now & 63) == 0) trim(db);
    }
    void title(String url, String title) {
        if (url == null || title == null || title.trim().isEmpty() || title.equals(url)) return;
        ContentValues row = new ContentValues();
        row.put("title", cut(title, TITLE));
        getWritableDatabase().update("pages", row, "url=? AND gone=0", new String[]{url});
        getWritableDatabase().update("marks", row, "url=? AND gone=0 AND title=''", new String[]{url});
    }
    private static void trim(SQLiteDatabase db) {
        db.delete("pages", "gone=1 AND last<?", new String[]{Long.toString(System.currentTimeMillis() - KEEP_REMOVED)});
        db.delete("marks", "gone=1 AND changed<?", new String[]{Long.toString(System.currentTimeMillis() - KEEP_REMOVED)});
        db.execSQL("DELETE FROM pages WHERE url IN (SELECT url FROM pages ORDER BY last DESC LIMIT -1 OFFSET " + PAGES + ")");
    }

    private static String like(String word) { return "%" + word.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"; }
    private static String matching(String query, List<String> args) {
        StringBuilder where = new StringBuilder();
        for (String word : query.trim().split("\\s+")) if (!word.isEmpty() && args.size() < 12) {
            where.append(" AND (url LIKE ? ESCAPE '\\' OR title LIKE ? ESCAPE '\\')"); args.add(like(word)); args.add(like(word));
        }
        return where.toString();
    }
    private List<Page> read(String sql, List<String> args) {
        List<Page> pages = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
            while (c.moveToNext()) pages.add(new Page(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3), c.getInt(4) == 1));
        }
        return pages;
    }
    /** @param before only pages visited earlier than this */
    List<Page> history(String query, long before, int most) {
        List<String> args = new ArrayList<>();
        String where = matching(query, args);
        return read("SELECT url,title,last,visits,0 FROM pages WHERE gone=0 AND last<" + before + where + " ORDER BY last DESC LIMIT " + most, args);
    }
    List<Page> bookmarks(String query) {
        List<String> args = new ArrayList<>();
        String where = matching(query, args);
        return read("SELECT url,title,added,0,1 FROM marks WHERE gone=0" + where + " ORDER BY added DESC LIMIT " + BOOKMARKS, args);
    }
    /** Bookmarks first, then what is opened often and what was opened lately. */
    List<Page> suggest(String query, int most) {
        List<String> args = new ArrayList<>(), more = new ArrayList<>();
        String marked = matching(query, args), seen = matching(query, more);
        args.addAll(more);
        long week = System.currentTimeMillis() - 7L * 86_400_000;
        return read("SELECT url,title,t,v,b FROM (SELECT url,title,added t,0 v,1 b,1e9 rank FROM marks WHERE gone=0" + marked
                + " UNION ALL SELECT url,title,last,visits,0,min(visits,50)+CASE WHEN last>" + week + " THEN 10 ELSE 0 END FROM pages WHERE gone=0 AND url NOT IN (SELECT url FROM marks WHERE gone=0)" + seen + ") ORDER BY rank DESC,t DESC LIMIT " + most, args);
    }
    boolean bookmarked(String url) { try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM marks WHERE url=? AND gone=0", new String[]{url})) { return c.moveToFirst(); } }
    boolean bookmark(String url, String title, boolean on) {
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        ContentValues row = new ContentValues();
        row.put("changed", now); row.put("gone", on ? 0 : 1);
        if (!on) { row.put("title", ""); return db.update("marks", row, "url=? AND gone=0", new String[]{url}) > 0; }
        if (url.length() > ADDRESS || android.database.DatabaseUtils.queryNumEntries(db, "marks", "gone=0") >= BOOKMARKS) return false;
        row.put("url", url); row.put("title", cut(title, TITLE)); row.put("added", now);
        db.replace("marks", null, row);
        return true;
    }
    void rename(String url, String title) {
        ContentValues row = new ContentValues();
        row.put("title", cut(title, TITLE)); row.put("changed", System.currentTimeMillis());
        getWritableDatabase().update("marks", row, "url=? AND gone=0", new String[]{url});
    }
    void forget(String url) {
        ContentValues row = new ContentValues();
        row.put("gone", 1); row.put("title", ""); row.put("visits", 0); row.put("last", System.currentTimeMillis());
        getWritableDatabase().update("pages", row, "url=?", new String[]{url});
    }
    /** Everything visited from this time until now. Nothing of the pages themselves is kept, only that a range was cleared. */
    void forgetSince(long since) {
        long now = System.currentTimeMillis();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("pages", "last>=?", new String[]{Long.toString(since)});
            if (since <= 0) db.delete("pages", null, null);
            try (Cursor c = db.rawQuery("SELECT since,until FROM erased", null)) { if (c.moveToFirst() && c.getLong(1) >= since) since = Math.min(since, c.getLong(0)); }
            db.execSQL("REPLACE INTO erased VALUES(1," + since + "," + now + ")");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    // ---- Sync

    JSONObject snapshot(int most) throws JSONException {
        SQLiteDatabase db = getReadableDatabase();
        JSONArray pages = new JSONArray(), marks = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT url,title,visits,last,gone FROM pages ORDER BY last DESC LIMIT " + most, null)) {
            while (c.moveToNext()) pages.put(new JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getInt(2)).put(c.getLong(3)).put(c.getInt(4)));
        }
        try (Cursor c = db.rawQuery("SELECT url,title,added,changed,gone FROM marks ORDER BY changed DESC", null)) {
            while (c.moveToNext()) marks.put(new JSONArray().put(c.getString(0)).put(c.getString(1)).put(c.getLong(2)).put(c.getLong(3)).put(c.getInt(4)));
        }
        JSONObject all = new JSONObject().put("pages", pages).put("marks", marks);
        try (Cursor c = db.rawQuery("SELECT since,until FROM erased", null)) { if (c.moveToFirst()) all.put("erased", new JSONArray().put(c.getLong(0)).put(c.getLong(1))); }
        return all;
    }
    /** The newer change wins, whichever device it was made on. Returns how many rows changed here. */
    int merge(JSONObject other) throws JSONException {
        int changed = 0;
        long limit = System.currentTimeMillis() + 86_400_000;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            JSONArray erased = other.optJSONArray("erased");
            long mineSince = Long.MAX_VALUE, mineUntil = 0;
            try (Cursor c = db.rawQuery("SELECT since,until FROM erased", null)) { if (c.moveToFirst()) { mineSince = c.getLong(0); mineUntil = c.getLong(1); } }
            if (erased != null) {
                long since = erased.getLong(0), until = Math.min(limit, erased.getLong(1));
                changed += db.delete("pages", "last>=? AND last<=?", new String[]{Long.toString(since), Long.toString(until)});
                if (until > mineUntil) { mineSince = mineUntil >= since ? Math.min(since, mineSince) : since; mineUntil = until; db.execSQL("REPLACE INTO erased VALUES(1," + mineSince + "," + mineUntil + ")"); }
            }
            JSONArray pages = other.getJSONArray("pages");
            for (int i = 0; i < pages.length() && i < PAGES; i++) {
                JSONArray row = pages.getJSONArray(i);
                String url = row.getString(0);
                long last = row.getLong(3);
                if (last > limit || last >= mineSince && last <= mineUntil || url.length() > ADDRESS || BrowserRules.browsingHttps(url) == null) continue;
                try (Cursor c = db.rawQuery("SELECT last,visits FROM pages WHERE url=?", new String[]{url})) {
                    boolean known = c.moveToFirst();
                    if (known && c.getLong(0) >= last) continue;
                    ContentValues next = new ContentValues();
                    next.put("url", url); next.put("title", cut(row.getString(1), TITLE)); next.put("last", last); next.put("gone", row.getInt(4) == 0 ? 0 : 1);
                    next.put("visits", Math.max(known ? c.getInt(1) : 0, Math.min(1_000_000, row.getInt(2))));
                    db.replace("pages", null, next);
                    changed++;
                }
            }
            JSONArray marks = other.getJSONArray("marks");
            for (int i = 0; i < marks.length() && i < BOOKMARKS * 2; i++) {
                JSONArray row = marks.getJSONArray(i);
                String url = row.getString(0);
                long when = row.getLong(3);
                if (when > limit || url.length() > ADDRESS || BrowserRules.browsingHttps(url) == null) continue;
                try (Cursor c = db.rawQuery("SELECT changed FROM marks WHERE url=?", new String[]{url})) { if (c.moveToFirst() && c.getLong(0) >= when) continue; }
                ContentValues next = new ContentValues();
                next.put("url", url); next.put("title", cut(row.getString(1), TITLE)); next.put("added", row.getLong(2)); next.put("changed", when); next.put("gone", row.getInt(4) == 0 ? 0 : 1);
                db.replace("marks", null, next);
                changed++;
            }
            trim(db);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return changed;
    }
}
