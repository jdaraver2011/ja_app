package com.example.ja.retro;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Fails closed unless Title Screen identifies the canonical file as a commercial release. */
public final class TitleScreenVerifier {
    private static final String API = "https://titlescreen.org/api/v1";
    private TitleScreenVerifier() {}

    public static final class Result {
        public final boolean commercial;
        public final String title;
        public final String sha1;
        public final long canonicalSize;
        public final String reason;
        Result(boolean ok, String name, String hash, long size, String why) {
            commercial = ok; title = name; sha1 = hash; canonicalSize = size; reason = why;
        }
    }

    public static Result verify(Context context, File file, Systems.GameSystem system) throws IOException {
        if (!canVerifyFormat(system, file)) return new Result(false, null, null, 0, "format-not-supported-for-strict-verification");
        String platform = platformId(system.id);
        if (platform == null) return new Result(false, null, null, 0, "platform-not-covered");
        for (HashInput input : canonicalInputs(file, system)) {
            Game cached = GameDb.get(context).cachedReleaseCheck(input.sha1, input.size, system.id);
            if (cached != null) {
                if (cached.commercialVerified)
                    return new Result(true, cached.title, input.sha1, input.size, "cached-commercial-match");
                continue;
            }
            boolean commercial = false;
            String title = null;
            JSONObject response;
            try {
                response = getJson(API + "/lookup?sha1=" + enc(input.sha1) + "&size=" + input.size);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Title Screen response could not be read", e);
            }
            JSONArray matches = response.optJSONArray("matches");
            if (matches != null) {
                for (int i = 0; i < matches.length() && !commercial; i++) {
                    JSONObject match = matches.optJSONObject(i);
                    if (match == null || !"sha1".equalsIgnoreCase(match.optString("basis"))) continue;
                    JSONObject dump = match.optJSONObject("dump");
                    if (dump != null && !platform.equalsIgnoreCase(dump.optString("platform"))) continue;
                    JSONObject work = match.optJSONObject("work");
                    if (work != null) title = work.optString("title", null);
                    JSONArray releases = match.optJSONArray("releases");
                    if (releases == null) continue;
                    for (int j = 0; j < releases.length(); j++) {
                        JSONObject release = releases.optJSONObject(j);
                        if (release == null || !platform.equalsIgnoreCase(release.optString("platform"))) continue;
                        String releaseClass = release.optString("class", "");
                        if (releaseClass.isEmpty()) {
                            String id = release.optString("id", "");
                            if (!id.isEmpty()) releaseClass = getJson(API + "/releases/" + enc(id)).optString("class", "");
                        }
                        if ("commercial".equalsIgnoreCase(releaseClass)) {
                            commercial = true;
                            break;
                        }
                    }
                }
            }
            GameDb.get(context).cacheReleaseCheck(input.sha1, input.size, system.id, commercial, title);
            if (commercial) return new Result(true, title, input.sha1, input.size, "commercial-release-match");
        }
        return new Result(false, null, null, file.length(), "no-commercial-release-match");
    }

    public static boolean canVerifyFormat(Systems.GameSystem system, File file) {
        String ext = Paths.ext(file.getName());
        if (system == null || system.isDiscBased() || system.keepZip) return false;
        if (ext.equals("smd") || ext.equals("dms") || ext.equals("ipf") || ext.equals("hdf")
                || ext.equals("lha") || ext.equals("pbp") || ext.equals("m3u") || ext.equals("chd")
                || ext.equals("cue") || ext.equals("iso") || ext.equals("zip")) return false;
        if (system.id.equals("n64") && !ext.equals("z64")) return false;
        return true;
    }

    private static final class HashInput {
        final String sha1; final long size;
        HashInput(String hash, long bytes) { sha1 = hash; size = bytes; }
    }

    /** Only performs unambiguous, documented header normalization; unknown containers fail closed. */
    private static List<HashInput> canonicalInputs(File file, Systems.GameSystem system) throws IOException {
        if (file.length() > 1024L * 1024 * 1024) throw new IOException("File exceeds the 1 GB verification limit.");
        String ext = Paths.ext(file.getName());
        if (system.isDiscBased() || system.keepZip || ext.equals("smd") || ext.equals("dms")
                || ext.equals("ipf") || ext.equals("hdf") || ext.equals("lha") || ext.equals("pbp")
                || ext.equals("m3u") || ext.equals("chd") || ext.equals("cue") || ext.equals("iso")
                || ext.equals("bin") && (system.id.equals("psx") || system.id.equals("segacd") || system.id.equals("3do")))
            throw new IOException("This image format needs canonical disc/container hashing and is not yet eligible for strict verification.");

        List<Long> skips = new ArrayList<>();
        skips.add(0L);
        if (system.headerMagic != null && file.length() > system.headerSize && beginsWith(file, system.headerMagic))
            skips.add((long) system.headerSize);
        // SNES copier headers are 512 bytes; only try the canonical variant when size proves one is present.
        if (system.id.equals("snes") && file.length() % 1024 == 512) skips.add(512L);
        // PC Engine and Master System copier headers are also 512 bytes; the size rule keeps raw dumps intact.
        if ((system.id.equals("pce") || system.id.equals("sms")) && file.length() % 1024 == 512) skips.add(512L);

        List<HashInput> out = new ArrayList<>();
        for (Long skip : skips) if (file.length() > skip) out.add(new HashInput(sha1(file, skip), file.length() - skip));
        return out;
    }

    private static boolean beginsWith(File f, byte[] magic) throws IOException {
        byte[] b = new byte[magic.length];
        try (InputStream in = new FileInputStream(f)) {
            int n = in.read(b);
            return n == magic.length && java.util.Arrays.equals(b, magic);
        }
    }

    private static String sha1(File file, long skip) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            try (InputStream in = new FileInputStream(file)) {
                long left = skip;
                while (left > 0) {
                    long n = in.skip(left);
                    if (n <= 0) throw new IOException("Could not skip ROM header");
                    left -= n;
                }
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) digest.update(buf, 0, n);
            }
            StringBuilder out = new StringBuilder(40);
            for (byte b : digest.digest()) out.append(String.format(Locale.US, "%02x", b & 0xff));
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-1 is unavailable", e);
        }
    }

    private static JSONObject getJson(String address) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new java.net.URL(address).openConnection();
        c.setConnectTimeout(12000);
        c.setReadTimeout(20000);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "JA-Retro/1.0 (commercial-release verification)");
        try (InputStream in = c.getInputStream(); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new JSONObject(new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (org.json.JSONException e) {
            throw new IOException("Invalid Title Screen JSON", e);
        } finally {
            c.disconnect();
        }
    }

    private static String enc(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (java.io.UnsupportedEncodingException e) { throw new RuntimeException(e); }
    }

    private static String platformId(String system) {
        switch (system) {
            case "nes": return "nes"; case "snes": return "snes"; case "gb": return "gb";
            case "gbc": return "gbc"; case "gba": return "gba"; case "n64": return "n64";
            case "nds": return "nds"; case "vb": return "vb"; case "genesis": return "genesis";
            case "sms": return "sms"; case "gg": return "gg"; case "segacd": return "segacd";
            case "32x": return "32x"; case "saturn": return "saturn"; case "psx": return "ps1";
            case "a2600": return "atari2600"; case "a5200": return "atari5200"; case "a7800": return "atari7800";
            case "jaguar": return "jaguar"; case "lynx": return "lynx"; case "pce": return "pcengine";
            case "arcade": return "arcade"; case "coleco": return "col"; case "3do": return "3do";
            default: return null;
        }
    }
}
