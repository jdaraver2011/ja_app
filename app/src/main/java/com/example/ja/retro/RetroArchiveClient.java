package com.example.ja.retro;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Internet Archive search and one-file-at-a-time download for the Retro tab. */
public final class RetroArchiveClient {
    public static final String COLLECTION = "consolelivingroom";
    private RetroArchiveClient() {}

    public static final class Item {
        public final String id;
        public final String title;
        Item(String i, String t) { id = i; title = t; }
    }
    public static final class GameFile {
        public final String name;
        public final long size;
        GameFile(String n, long s) { name = n; size = s; }
    }

    public static List<Item> search(String text, int page) throws IOException {
        String query = "collection:(" + COLLECTION + ") AND mediatype:software";
        if (text != null && !text.trim().isEmpty()) query += " AND title:(" + text.trim().replaceAll("[()\\\"\\\\]", " ") + ")";
        String address = "https://archive.org/advancedsearch.php?q=" + enc(query)
                + "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=emulator&rows=40&page=" + page + "&output=json";
        JSONObject response;
        try {
            response = json(address).getJSONObject("response");
        } catch (org.json.JSONException e) {
            throw new IOException("Internet Archive returned an invalid search response", e);
        }
        JSONArray docs = response.optJSONArray("docs");
        List<Item> out = new ArrayList<>();
        if (docs != null) for (int i = 0; i < docs.length(); i++) {
            JSONObject d = docs.optJSONObject(i);
            if (d == null) continue;
            out.add(new Item(d.optString("identifier", ""), d.optString("title", d.optString("identifier", ""))));
        }
        return out;
    }

    public static List<GameFile> files(String itemId, Systems.GameSystem system) throws IOException {
        JSONObject root = json("https://archive.org/metadata/" + enc(itemId));
        JSONArray files = root.optJSONArray("files");
        List<GameFile> out = new ArrayList<>();
        if (files != null) for (int i = 0; i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f == null) continue;
            String name = f.optString("name", "");
            if (name.isEmpty() || !system.acceptsExt(Paths.ext(name)) || !TitleScreenVerifier.canVerifyFormat(system, new File(name))) continue;
            out.add(new GameFile(name, f.optLong("size", 0)));
        }
        return out;
    }

    public static File download(String itemId, GameFile file, File destination) throws IOException {
        if (file.size > 1024L * 1024 * 1024) throw new IOException("Selected file exceeds the 1 GB verification limit.");
        StringBuilder address = new StringBuilder("https://archive.org/download/").append(enc(itemId));
        for (String segment : file.name.split("/")) address.append('/').append(enc(segment).replace("+", "%20"));
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(address.toString()).openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(60000); c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "JA-Retro/1.0");
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024]; int n;
            long total = 0;
            while ((n = in.read(buffer)) > 0) {
                total += n;
                if (total > 1024L * 1024 * 1024) throw new IOException("Download exceeds the 1 GB verification limit.");
                out.write(buffer, 0, n);
            }
            out.getFD().sync();
            return destination;
        } catch (IOException e) {
            destination.delete();
            throw e;
        } finally { c.disconnect(); }
    }

    private static JSONObject json(String address) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(address).openConnection();
        c.setConnectTimeout(12000); c.setReadTimeout(20000); c.setRequestProperty("Accept", "application/json");
        try (InputStream in = c.getInputStream(); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] b = new byte[16 * 1024]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            throw new IOException("Internet Archive returned invalid metadata", e);
        } finally { c.disconnect(); }
    }

    private static String enc(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (java.io.UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }
}
