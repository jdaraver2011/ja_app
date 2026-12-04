package com.example.ja.retro;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class GameDb extends SQLiteOpenHelper {
    private static GameDb instance;
    private final Context context;

    public static synchronized GameDb get(Context c) {
        if (instance == null) instance = new GameDb(c.getApplicationContext());
        return instance;
    }

    private GameDb(Context c) {
        super(c, "library.db", null, 2);
        context = c;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE games (_id INTEGER PRIMARY KEY AUTOINCREMENT, system TEXT NOT NULL, "
                + "path TEXT NOT NULL UNIQUE, title TEXT, match_name TEXT, crc TEXT, size INTEGER, "
                + "last_played INTEGER DEFAULT 0, sha1 TEXT, commercial_verified INTEGER NOT NULL DEFAULT 0, "
                + "temporary_download INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX games_system ON games(system)");
        db.execSQL("CREATE TABLE dat (system TEXT NOT NULL, crc TEXT NOT NULL, name TEXT NOT NULL, "
                + "PRIMARY KEY(system, crc))");
        db.execSQL("CREATE TABLE dat_files (file TEXT PRIMARY KEY, header TEXT, system TEXT, entries INTEGER)");
        db.execSQL("CREATE TABLE release_check_cache (sha1 TEXT NOT NULL, size INTEGER NOT NULL, system TEXT NOT NULL, "
                + "verified INTEGER NOT NULL, title TEXT, checked_at INTEGER NOT NULL, PRIMARY KEY(sha1,size,system))");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV < 2) {
            db.execSQL("ALTER TABLE games ADD COLUMN sha1 TEXT");
            db.execSQL("ALTER TABLE games ADD COLUMN commercial_verified INTEGER NOT NULL DEFAULT 0");
            db.execSQL("ALTER TABLE games ADD COLUMN temporary_download INTEGER NOT NULL DEFAULT 0");
            db.execSQL("CREATE TABLE IF NOT EXISTS release_check_cache (sha1 TEXT NOT NULL, size INTEGER NOT NULL, "
                    + "system TEXT NOT NULL, verified INTEGER NOT NULL, title TEXT, checked_at INTEGER NOT NULL, "
                    + "PRIMARY KEY(sha1,size,system))");
        }
    }

    // ---------------- games ----------------

    private static Game read(Cursor c) {
        Game g = new Game();
        g.id = c.getLong(0);
        g.system = c.getString(1);
        g.path = c.getString(2);
        g.title = c.getString(3);
        g.matchName = c.getString(4);
        g.crc = c.getString(5);
        g.size = c.getLong(6);
        g.lastPlayed = c.getLong(7);
        g.sha1 = c.getString(8);
        g.commercialVerified = c.getInt(9) == 1;
        g.temporaryDownload = c.getInt(10) == 1;
        return g;
    }

    private static final String COLS = "_id, system, path, title, match_name, crc, size, last_played, sha1, commercial_verified, temporary_download";

    public List<Game> games(String system) {
        List<Game> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + COLS + " FROM games WHERE system=? AND commercial_verified=1 AND temporary_download=0 "
                + "ORDER BY title COLLATE NOCASE", new String[]{system})) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }

    public List<Game> recent(int limit) {
        List<Game> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + COLS + " FROM games WHERE last_played>0 AND commercial_verified=1 "
                + "ORDER BY last_played DESC LIMIT " + limit, null)) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }

    public Game game(long id) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + COLS + " FROM games WHERE _id=?",
                new String[]{String.valueOf(id)})) {
            return c.moveToFirst() ? read(c) : null;
        }
    }

    public Game gameByPath(String path) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + COLS + " FROM games WHERE path=?",
                new String[]{path})) {
            return c.moveToFirst() ? read(c) : null;
        }
    }

    public Map<String, Integer> counts() {
        Map<String, Integer> out = new HashMap<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT system, COUNT(*) FROM games GROUP BY system", null)) {
            while (c.moveToNext()) out.put(c.getString(0), c.getInt(1));
        }
        return out;
    }

    public List<String> paths(String system) {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT path FROM games WHERE system=?", new String[]{system})) {
            while (c.moveToNext()) out.add(c.getString(0));
        }
        return out;
    }

    public void insert(Game g) {
        ContentValues v = new ContentValues();
        v.put("system", g.system);
        v.put("path", g.path);
        v.put("title", g.title);
        v.put("match_name", g.matchName);
        v.put("crc", g.crc);
        v.put("size", g.size);
        v.put("sha1", g.sha1);
        v.put("commercial_verified", g.commercialVerified ? 1 : 0);
        v.put("temporary_download", g.temporaryDownload ? 1 : 0);
        g.id = getWritableDatabase().insertWithOnConflict("games", null, v, SQLiteDatabase.CONFLICT_IGNORE);
        if (g.id == -1) {
            try (Cursor c = getReadableDatabase().rawQuery("SELECT _id FROM games WHERE path=?", new String[]{g.path})) {
                if (c.moveToFirst()) g.id = c.getLong(0);
            }
        }
    }

    public void setCommercialVerification(long id, String sha1, boolean verified, String title) {
        ContentValues v = new ContentValues();
        v.put("sha1", sha1);
        v.put("commercial_verified", verified ? 1 : 0);
        if (verified && title != null && !title.trim().isEmpty()) v.put("title", title);
        getWritableDatabase().update("games", v, "_id=?", new String[]{String.valueOf(id)});
    }

    public void markTemporaryDownload(long id) {
        ContentValues v = new ContentValues();
        v.put("temporary_download", 1);
        getWritableDatabase().update("games", v, "_id=?", new String[]{String.valueOf(id)});
    }

    public Game cachedReleaseCheck(String sha1, long size, String system) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT verified,title,checked_at FROM release_check_cache WHERE sha1=? AND size=? AND system=?",
                new String[]{sha1, String.valueOf(size), system})) {
            if (!c.moveToFirst()) return null;
            if (System.currentTimeMillis() - c.getLong(2) > 30L * 24 * 60 * 60 * 1000) return null;
            Game result = new Game();
            result.commercialVerified = c.getInt(0) == 1;
            result.title = c.getString(1);
            result.sha1 = sha1;
            result.size = size;
            return result;
        }
    }

    public void cacheReleaseCheck(String sha1, long size, String system, boolean verified, String title) {
        ContentValues v = new ContentValues();
        v.put("sha1", sha1); v.put("size", size); v.put("system", system);
        v.put("verified", verified ? 1 : 0); v.put("title", title); v.put("checked_at", System.currentTimeMillis());
        getWritableDatabase().insertWithOnConflict("release_check_cache", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void updateMatch(long id, String crc, String matchName, String title) {
        ContentValues v = new ContentValues();
        v.put("crc", crc);
        v.put("match_name", matchName);
        v.put("title", title);
        getWritableDatabase().update("games", v, "_id=?", new String[]{String.valueOf(id)});
    }

    public void touch(long id) {
        ContentValues v = new ContentValues();
        v.put("last_played", System.currentTimeMillis());
        getWritableDatabase().update("games", v, "_id=?", new String[]{String.valueOf(id)});
    }

    public void deletePath(String path) {
        getWritableDatabase().delete("games", "path=?", new String[]{path});
    }

    public void deleteGame(long id) {
        getWritableDatabase().delete("games", "_id=?", new String[]{String.valueOf(id)});
    }

    public void cleanupTemporaryGames() {
        SQLiteDatabase db = getWritableDatabase();
        List<String> paths = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT _id,path FROM games WHERE temporary_download=1", null)) {
            while (c.moveToNext()) { ids.add(c.getLong(0)); paths.add(c.getString(1)); }
        }
        for (String path : paths) new java.io.File(path).delete();
        for (Long id : ids) db.delete("games", "_id=?", new String[]{String.valueOf(id)});
        for (Systems.GameSystem system : Systems.all()) {
            File[] files = Paths.roms(context, system.id).listFiles();
            if (files == null) continue;
            for (File file : files) if (file.isFile() && file.getName().startsWith(".ja-temp-")) file.delete();
        }
    }

    public List<Game> unmatched() {
        List<Game> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT " + COLS + " FROM games WHERE match_name IS NULL", null)) {
            while (c.moveToNext()) out.add(read(c));
        }
        return out;
    }

    // ---------------- DATs ----------------

    public int insertDat(String file, String header, String system, List<String[]> crcAndName) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        int n = 0;
        try {
            android.database.sqlite.SQLiteStatement st =
                    db.compileStatement("INSERT OR REPLACE INTO dat (system, crc, name) VALUES (?,?,?)");
            for (String[] e : crcAndName) {
                st.bindString(1, system);
                st.bindString(2, e[0].toLowerCase(java.util.Locale.US));
                st.bindString(3, e[1]);
                st.executeInsert();
                n++;
            }
            ContentValues v = new ContentValues();
            v.put("file", file);
            v.put("header", header);
            v.put("system", system);
            v.put("entries", n);
            db.insertWithOnConflict("dat_files", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return n;
    }

    public String lookup(String system, String crc) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT name FROM dat WHERE system=? AND crc=?",
                new String[]{system, crc.toLowerCase(java.util.Locale.US)})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    public List<String> datSummary() {
        List<String> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("SELECT header, system, entries FROM dat_files ORDER BY system", null)) {
            while (c.moveToNext()) {
                Systems.GameSystem s = Systems.byId(c.getString(1));
                out.add((s != null ? s.name : c.getString(1)) + " — " + c.getString(0) + " (" + c.getInt(2) + " entries)");
            }
        }
        return out;
    }
}
