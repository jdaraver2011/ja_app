package com.example.ja.retro;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public final class Net {
    private Net() {}

    public interface Progress {
        void onProgress(long done, long total);
    }

    public static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "ScottsMedia-RetroHub/1.0 (Android)");
        int code = c.getResponseCode();
        if (code >= 400) {
            c.disconnect();
            throw new HttpException(code, url);
        }
        return c;
    }

    public static String getString(String url) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            c.disconnect();
        }
    }

    public static final class HttpException extends IOException {
        public final int code;

        HttpException(int code, String url) {
            super("HTTP " + code + " for " + url);
            this.code = code;
        }
    }

    /** InputStream wrapper that reports bytes read. */
    public static final class CountingStream extends FilterInputStream {
        private final long total;
        private final Progress progress;
        private long done;
        private long lastReport;

        public CountingStream(InputStream in, long total, Progress progress) {
            super(in);
            this.total = total;
            this.progress = progress;
        }

        private void report(long n) {
            if (n <= 0) return;
            done += n;
            if (progress != null && done - lastReport > 65536) {
                lastReport = done;
                progress.onProgress(done, total);
            }
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) report(1);
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len);
            report(n);
            return n;
        }
    }
}
