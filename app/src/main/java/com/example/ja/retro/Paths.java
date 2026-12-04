package com.example.ja.retro;

import android.content.Context;

import java.io.File;

/** Where everything lives. ROMs, BIOS and saves sit in the app's external files folder
 *  (Android/data/com.scottsmedia.retrohub/files) so they survive app updates and can be
 *  reached over USB; cores must live in internal storage because external storage is
 *  mounted noexec. */
public final class Paths {
    private Paths() {}

    public static File base(Context c) {
        File f = c.getExternalFilesDir(null);
        return f != null ? f : c.getFilesDir();
    }

    private static File dir(File f) {
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File roms(Context c, String systemId) { return dir(new File(base(c), "roms/" + systemId)); }
    public static File downloads(Context c) { return dir(new File(base(c), "downloads")); }
    public static File system(Context c) { return dir(new File(base(c), "system")); }
    public static File saves(Context c) { return dir(new File(base(c), "saves")); }
    public static File states(Context c, String systemId) { return dir(new File(base(c), "states/" + systemId)); }
    public static File cores(Context c) { return dir(new File(c.getFilesDir(), "cores")); }
    public static File art(Context c, String systemId) { return dir(new File(c.getCacheDir(), "art/" + systemId)); }

    public static String ext(String name) {
        int i = name.lastIndexOf('.');
        return i < 0 ? "" : name.substring(i + 1).toLowerCase(java.util.Locale.US);
    }

    public static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i <= 0 ? name : name.substring(0, i);
    }
}
