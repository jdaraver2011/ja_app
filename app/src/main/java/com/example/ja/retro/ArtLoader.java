package com.example.ja.retro;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Box art from the libretro-thumbnails project, which is named after the same No-Intro /
 * Redump titles that DAT-o-MATIC uses, so a DAT match gives an exact artwork hit.
 * Images are cached on disk; misses are remembered so we don't retry every scroll.
 */
public final class ArtLoader {
    private static ArtLoader instance;

    public static synchronized ArtLoader get(Context c) {
        if (instance == null) instance = new ArtLoader(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LruCache<String, Bitmap> mem = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getByteCount();
        }
    };

    private ArtLoader(Context c) {
        ctx = c;
    }

    public static String url(Systems.GameSystem s, String name) {
        // libretro-thumbnails replaces these characters with '_' in file names
        String safe = name.replaceAll("[&*/:`<>?\\\\|\"]", "_");
        return "https://thumbnails.libretro.com/" + enc(s.thumbFolder) + "/Named_Boxarts/" + enc(safe) + ".png";
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new RuntimeException(e);
        }
    }

    public void load(ImageView view, Game g) {
        final String key = g.system + "/" + g.artName();
        view.setTag(key);
        Bitmap cached = mem.get(key);
        if (cached != null) {
            view.setImageBitmap(cached);
            return;
        }
        view.setImageDrawable(null);
        pool.execute(() -> {
            Bitmap bmp = fetch(g);
            if (bmp == null) return;
            mem.put(key, bmp);
            main.post(() -> {
                if (key.equals(view.getTag())) view.setImageBitmap(bmp);
            });
        });
    }

    private Bitmap fetch(Game g) {
        Systems.GameSystem s = Systems.byId(g.system);
        if (s == null) return null;
        String fname = Integer.toHexString(g.artName().hashCode());
        File dir = Paths.art(ctx, s.id);
        File png = new File(dir, fname + ".png");
        File miss = new File(dir, fname + ".none");
        if (!png.exists()) {
            if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < 7L * 86400000) return null;
            try {
                HttpURLConnection c = Net.open(url(s, g.artName()));
                File tmp = new File(dir, fname + ".part");
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[32768];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally {
                    c.disconnect();
                }
                tmp.renameTo(png);
            } catch (Net.HttpException e) {
                if (e.code == 404) touch(miss);
                return null;
            } catch (IOException e) {
                return null;
            }
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(png.getPath(), o);
        int sample = 1;
        while (o.outWidth / (sample * 2) >= 320) sample *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = sample;
        return BitmapFactory.decodeFile(png.getPath(), o);
    }

    private static void touch(File f) {
        try {
            new FileOutputStream(f).close();
        } catch (IOException ignored) {
        }
    }
}
