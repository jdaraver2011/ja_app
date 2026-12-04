package com.example.ja.retro;

import android.app.DownloadManager;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Scans the ROM folders, unpacks zips, identifies games by CRC32 against imported DATs. */
public final class Library {
    private Library() {}

    private static final long MAX_HASH_BYTES = 1024L * 1024 * 1024;
    private static final Object LOCK = new Object();

    public interface Listener {
        void onStatus(String text);
    }

    public static void scanAll(Context c, Listener l) {
        synchronized (LOCK) {
            collectDownloads(c);
            for (Systems.GameSystem s : Systems.all()) scan(c, s, l);
        }
    }

    public static void scan(Context c, Systems.GameSystem s, Listener l) {
        GameDb db = GameDb.get(c);
        File dir = Paths.roms(c, s.id);
        List<File> files = new ArrayList<>();
        listRoms(dir, s, files, 0);
        Set<String> onDisk = new HashSet<>();
        Set<String> known = new HashSet<>(db.paths(s.id));
        for (File f : files) {
            onDisk.add(f.getAbsolutePath());
            if (known.contains(f.getAbsolutePath())) {
                Game existing = db.gameByPath(f.getAbsolutePath());
                if (existing != null && !existing.commercialVerified) verifyCommercial(c, db, s, existing, l);
                continue;
            }
            if (l != null) l.onStatus(s.name + ": " + f.getName());
            Game g = new Game();
            g.system = s.id;
            g.path = f.getAbsolutePath();
            g.size = f.length();
            g.title = cleanTitle(Paths.stripExt(f.getName()));
            identify(db, s, g);
            db.insert(g);
            if (g.id > 0 && !g.commercialVerified) verifyCommercial(c, db, s, g, l);
        }
        for (String p : known) if (!onDisk.contains(p)) db.deletePath(p);
    }

    private static void verifyCommercial(Context context, GameDb db, Systems.GameSystem system, Game game, Listener listener) {
        try {
            if (listener != null) listener.onStatus("Verifying commercial release: " + new File(game.path).getName());
            TitleScreenVerifier.Result result = TitleScreenVerifier.verify(context, new File(game.path), system);
            game.sha1 = result.sha1;
            game.commercialVerified = result.commercial;
            db.setCommercialVerification(game.id, result.sha1, result.commercial, result.title);
        } catch (IOException e) {
            // Leave the game hidden until a later scan can verify it online.
            if (listener != null) listener.onStatus("Release check unavailable; game kept hidden: " + new File(game.path).getName());
        }
    }

    /** Re-checks unmatched games after new DATs were imported. Returns how many matched. */
    public static int rematch(Context c) {
        GameDb db = GameDb.get(c);
        int n = 0;
        for (Game g : db.unmatched()) {
            Systems.GameSystem s = Systems.byId(g.system);
            if (s == null) continue;
            if (identify(db, s, g)) {
                db.updateMatch(g.id, g.crc, g.matchName, g.title);
                n++;
            }
        }
        return n;
    }

    private static boolean identify(GameDb db, Systems.GameSystem s, Game g) {
        try {
            List<String> crcs = crcs(new File(g.path), s);
            if (!crcs.isEmpty()) g.crc = crcs.get(0);
            for (String crc : crcs) {
                String name = db.lookup(s.id, crc);
                if (name != null) {
                    g.matchName = name;
                    g.title = cleanTitle(name);
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    // ---------------- hashing ----------------

    private static final Pattern CUE_FILE = Pattern.compile("^\\s*FILE\\s+\"?(.+?)\"?\\s+\\w+\\s*$", Pattern.CASE_INSENSITIVE);

    static List<String> crcs(File f, Systems.GameSystem s) throws IOException {
        List<String> out = new ArrayList<>();
        String ext = Paths.ext(f.getName());
        if (ext.equals("cue")) {
            File track = firstCueTrack(f);
            if (track != null) f = track; else return out;
        } else if (ext.equals("chd") || ext.equals("m3u") || ext.equals("pbp") || s.keepZip) {
            return out; // compressed/container formats don't hash to DAT values; fall back to filename
        }
        if (f.length() > MAX_HASH_BYTES) return out;

        boolean headered = false;
        if (s.headerMagic != null) {
            byte[] head = new byte[s.headerMagic.length];
            try (InputStream in = new FileInputStream(f)) {
                headered = in.read(head) == head.length && java.util.Arrays.equals(head, s.headerMagic);
            }
        }
        out.add(crc(f, 0));
        if (headered) out.add(crc(f, s.headerSize));
        return out;
    }

    private static String crc(File f, long skip) throws IOException {
        CRC32 crc = new CRC32();
        try (InputStream in = new FileInputStream(f)) {
            long sk = skip;
            while (sk > 0) {
                long n = in.skip(sk);
                if (n <= 0) break;
                sk -= n;
            }
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) crc.update(buf, 0, n);
        }
        return String.format(Locale.US, "%08x", crc.getValue());
    }

    private static File firstCueTrack(File cue) {
        try (BufferedReader r = new BufferedReader(new FileReader(cue))) {
            String line;
            while ((line = r.readLine()) != null) {
                Matcher m = CUE_FILE.matcher(line);
                if (m.matches()) {
                    File t = new File(cue.getParentFile(), m.group(1));
                    return t.exists() ? t : null;
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    // ---------------- files ----------------

    private static void listRoms(File dir, Systems.GameSystem s, List<File> out, int depth) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        // If a folder holds an .m3u playlist, list only that (multi-disc games).
        boolean hasM3u = false;
        for (File k : kids) if (k.isFile() && Paths.ext(k.getName()).equals("m3u") && s.acceptsExt("m3u")) hasM3u = true;
        for (File k : kids) {
            if (k.isDirectory()) {
                if (depth < 2) listRoms(k, s, out, depth + 1);
                continue;
            }
            String ext = Paths.ext(k.getName());
            if (!s.acceptsExt(ext)) continue;
            if (hasM3u && !ext.equals("m3u")) continue;
            // A .bin next to a .cue of the same name is a track, not a game (Genesis .bin is fine).
            if (ext.equals("bin") && new File(k.getParentFile(), Paths.stripExt(k.getName()) + ".cue").exists()) continue;
            out.add(k);
        }
    }

    private static void unpackZips(File dir, Systems.GameSystem s, Listener l) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File z : kids) {
            if (!z.isFile() || !Paths.ext(z.getName()).equals("zip")) continue;
            if (l != null) l.onStatus("Unpacking " + z.getName());
            boolean any = false;
            try (ZipInputStream zin = new ZipInputStream(new FileInputStream(z))) {
                ZipEntry e;
                while ((e = zin.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    String name = new File(e.getName()).getName(); // flatten, and blocks "../" paths
                    String ext = Paths.ext(name);
                    if (!s.acceptsExt(ext) && !ext.equals("bin") && !ext.equals("img") && !ext.equals("sub")) continue;
                    File out = new File(dir, name);
                    try (OutputStream o = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = zin.read(buf)) > 0) o.write(buf, 0, n);
                    }
                    any = true;
                }
            } catch (IOException ignored) {
            }
            if (any) z.delete();
        }
    }

    /** Moves finished Internet Archive downloads from downloads/<system>/ into roms/<system>/. */
    public static void collectDownloads(Context c) {
        DownloadManager dm = (DownloadManager) c.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return;
        String base = Paths.downloads(c).getAbsolutePath();
        DownloadManager.Query q = new DownloadManager.Query().setFilterByStatus(DownloadManager.STATUS_SUCCESSFUL);
        List<Long> done = new ArrayList<>();
        try (Cursor cur = dm.query(q)) {
            if (cur == null) return;
            int idCol = cur.getColumnIndex(DownloadManager.COLUMN_ID);
            int uriCol = cur.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI);
            while (cur.moveToNext()) {
                String uri = cur.getString(uriCol);
                if (uri == null) continue;
                String path = Uri.parse(uri).getPath();
                if (path == null || !path.startsWith(base)) continue;
                File f = new File(path);
                String systemId = f.getParentFile().getName();
                if (Systems.byId(systemId) != null && f.exists()) {
                    File dest = new File(Paths.roms(c, systemId), f.getName());
                    if (!f.renameTo(dest)) continue;
                }
                done.add(cur.getLong(idCol));
            }
        }
        for (long id : done) dm.remove(id); // file already moved, so this only clears the record
    }

    /** "Super Mario Bros. (World) [!]" -> "Super Mario Bros." */
    public static String cleanTitle(String name) {
        String t = name.replaceAll("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]", "").replace('_', ' ').trim();
        return t.isEmpty() ? name : t;
    }

    public static String tags(String name) {
        if (name == null) return "";
        Matcher m = Pattern.compile("\\(([^)]*)\\)").matcher(name);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(m.group(1));
        }
        return sb.toString();
    }
}
