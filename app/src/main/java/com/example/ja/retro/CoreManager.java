package com.example.ja.retro;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Downloads prebuilt libretro cores from the official libretro buildbot on first use. */
public final class CoreManager {
    private CoreManager() {}

    private static final List<String> ABIS = Arrays.asList("arm64-v8a", "armeabi-v7a", "x86_64", "x86");

    public static String abi() {
        for (String a : Build.SUPPORTED_ABIS) if (ABIS.contains(a)) return a;
        return "arm64-v8a";
    }

    public static File coreFile(Context c, String core) {
        return new File(Paths.cores(c), core + "_libretro_android.so");
    }

    public static boolean isInstalled(Context c, String core) {
        return coreFile(c, core).length() > 0;
    }

    public static String url(String core) {
        return "https://buildbot.libretro.com/nightly/android/latest/" + abi() + "/" + core + "_libretro_android.so.zip";
    }

    public static File download(Context c, String core, Net.Progress progress) throws IOException {
        File dest = coreFile(c, core);
        File tmp = new File(dest.getPath() + ".part");
        HttpURLConnection conn = Net.open(url(core));
        try (InputStream raw = conn.getInputStream();
             ZipInputStream zin = new ZipInputStream(new Net.CountingStream(raw, conn.getContentLengthLong(), progress))) {
            ZipEntry e;
            boolean found = false;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory() || !e.getName().endsWith(".so")) continue;
                try (OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = zin.read(buf)) > 0) out.write(buf, 0, n);
                }
                found = true;
                break;
            }
            if (!found) throw new IOException("No .so inside " + url(core));
        } finally {
            conn.disconnect();
        }
        if (dest.exists()) {
            dest.setWritable(true);
            dest.delete();
        }
        if (!tmp.renameTo(dest)) throw new IOException("Could not install core " + core);
        dest.setReadOnly(); // Android 14+ expects dynamically loaded code to be read-only
        return dest;
    }
}
