package com.example.ja;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** Synthetic indexed GIFs; no network or third-party media required. */
public final class JaDaddyLiveGifDecoderTest {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }
    private static void u16(ByteArrayOutputStream b, int n) { b.write(n); b.write(n >> 8); }
    private static byte[] gif(byte[] pixels) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte b : new byte[]{'G','I','F','8','9','a'}) out.write(b);
        u16(out, pixels.length); u16(out, 1); out.write(0xf7); out.write(0); out.write(0);
        for (int i = 0; i < 256; i++) { out.write(i); out.write(i); out.write(i); }
        out.write(0x2c); u16(out, 0); u16(out, 0); u16(out, pixels.length); u16(out, 1); out.write(0);
        out.write(8);
        // Reset the dictionary before each literal, keeping the code width at 9 bits.
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        int bits = 0, nbits = 0;
        for (int i = 0; i <= pixels.length * 2; i++) {
            int code = i == pixels.length * 2 ? 257 : (i % 2 == 0 ? 256 : pixels[i / 2] & 255);
            bits |= code << nbits; nbits += 9;
            while (nbits >= 8) { packed.write(bits); bits >>>= 8; nbits -= 8; }
        }
        if (nbits > 0) packed.write(bits);
        byte[] data = packed.toByteArray();
        for (int i = 0; i < data.length;) {
            int n = Math.min(255, data.length - i); out.write(n); out.write(data, i, n); i += n;
        }
        out.write(0); out.write(0x3b); return out.toByteArray();
    }
    private static byte[] wrap(byte[] ts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (byte v : new byte[]{'T','I','K','T','I','K','G','F'}) b.write(v);
        b.write(ts.length >> 24); b.write(ts.length >> 16); b.write(ts.length >> 8); b.write(ts.length);
        for (byte v : ts) { if ((v & 255) == 255) { b.write(255); b.write(1); } else b.write(v); }
        return b.toByteArray();
    }
    public static void main(String[] args) {
        byte[] ts = new byte[188 * 8];
        for (int i = 0; i < ts.length; i++) ts[i] = (byte)(i * 31);
        for (int i = 0; i < ts.length; i += 188) ts[i] = 0x47;
        byte[] valid = gif(wrap(ts));
        check(Arrays.equals(ts, JaDaddyLiveGifDecoder.decode(valid)), "wrapped TS round trip");
        check(JaDaddyLiveGifDecoder.decode(Arrays.copyOf(valid, 790)) == null, "truncated GIF");
        check(JaDaddyLiveGifDecoder.decode(gif(new byte[1000])) == null, "ordinary GIF");
        check(JaDaddyLiveGifDecoder.decode(ts) == null, "ordinary TS is not GIF");
        ts[188] = 0;
        check(JaDaddyLiveGifDecoder.decode(gif(wrap(ts))) == null, "invalid TS sync");
        System.out.println("DaddyLive GIF decoder tests passed");
    }
}
