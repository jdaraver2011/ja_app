package com.example.ja;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/** Bounded decoder for the indexed GIF fragment format observed in DaddyLive. */
final class JaDaddyLiveGifDecoder {
    static final int MAX_INPUT = 16 * 1024 * 1024;
    private static final int MAX_PIXELS = 8 * 1024 * 1024;
    private static final byte[] MARKER = {'T','I','K','T','I','K','G','F'};

    private JaDaddyLiveGifDecoder() {}

    static boolean isGif(byte[] b, int n) {
        return n >= 6 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F' &&
                b[3] == '8' && (b[4] == '7' || b[4] == '9') && b[5] == 'a';
    }

    /** Returns null for unsupported, malformed, oversized or non-TS payloads. */
    static byte[] decode(byte[] gif) {
        if (gif.length > MAX_INPUT || !isGif(gif, gif.length) || gif.length < 13) return null;
        try {
            Cursor c = new Cursor(gif, 13);
            int packed = gif[10] & 255;
            byte[] global = (packed & 128) != 0 ? c.take(3 * (2 << (packed & 7))) : null;
            while (c.left() > 0) {
                int tag = c.u8();
                if (tag == 0x3b) return null;
                if (tag == 0x21) { c.u8(); c.blocks(); continue; }
                if (tag != 0x2c) return null;
                c.u16(); c.u16();
                int width = c.u16(), height = c.u16(), flags = c.u8();
                long pixels = (long) width * height;
                if (pixels <= 0 || pixels > MAX_PIXELS) return null;
                byte[] palette = (flags & 128) != 0 ? c.take(3 * (2 << (flags & 7))) : global;
                if (palette == null) return null;
                int codeSize = c.u8();
                byte[] indices = lzw(c.blocks(), codeSize, (int) pixels);
                if (indices == null) return null;
                byte[] red = new byte[(int) pixels];
                int src = 0;
                if ((flags & 64) != 0) {
                    int[] starts = {0,4,2,1}, steps = {8,8,4,2};
                    for (int pass = 0; pass < 4; pass++)
                        for (int y = starts[pass]; y < height; y += steps[pass])
                            for (int x = 0; x < width; x++) {
                                int p = (indices[src++] & 255) * 3;
                                if (p >= palette.length) return null;
                                red[y * width + x] = palette[p];
                            }
                } else {
                    for (int i = 0; i < red.length; i++) {
                        int p = (indices[i] & 255) * 3;
                        if (p >= palette.length) return null;
                        red[i] = palette[p];
                    }
                }
                return extract(red);
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
            return null;
        }
        return null;
    }

    private static byte[] extract(byte[] red) {
        byte[] data = new byte[red.length];
        int size = 0;
        for (int i = 0; i < red.length; i++) {
            int v = red[i] & 255;
            if (v == 255 && i + 1 < red.length) {
                v = red[++i] & 255;
                if (v == 1) v = 255;
                else if (v == 2) v = 49;
            }
            data[size++] = (byte) v;
        }
        outer: for (int i = 0; i + 12 <= size; i++) {
            for (int j = 0; j < MARKER.length; j++) if (data[i+j] != MARKER[j]) continue outer;
            long len = ((long)(data[i+8] & 255) << 24) | ((long)(data[i+9] & 255) << 16) |
                    ((long)(data[i+10] & 255) << 8) | (data[i+11] & 255);
            if (len < 5 * 188 || len > size - i - 12) continue;
            int start = i + 12;
            for (int p = 0; p < 5; p++) if (data[start + p * 188] != 0x47) continue outer;
            return Arrays.copyOfRange(data, start, start + (int) len);
        }
        return null;
    }

    private static byte[] lzw(byte[] input, int min, int count) {
        if (min < 2 || min > 8) return null;
        int clear = 1 << min, end = clear + 1, next = end + 1, bits = min + 1;
        int[] prefix = new int[4096];
        byte[] suffix = new byte[4096], stack = new byte[4097], out = new byte[count];
        for (int i = 0; i < clear; i++) suffix[i] = (byte)i;
        int bit = 0, prev = -1, first = 0, written = 0;
        while (written < count && bit + bits <= input.length * 8L) {
            int code = 0;
            for (int j = 0; j < bits; j++, bit++) code |= ((input[bit >> 3] >> (bit & 7)) & 1) << j;
            if (code == clear) { next = end + 1; bits = min + 1; prev = -1; continue; }
            if (code == end) break;
            int original = code, top = 0;
            if (code == next && prev >= 0) { stack[top++] = (byte) first; code = prev; }
            else if (code >= next) return null;
            while (code >= clear) {
                if (code >= next || top >= 4096) return null;
                stack[top++] = suffix[code]; code = prefix[code];
            }
            first = code; stack[top++] = (byte) code;
            while (top > 0 && written < count) out[written++] = stack[--top];
            if (prev >= 0 && next < 4096) {
                prefix[next] = prev; suffix[next++] = (byte) first;
                if (next == (1 << bits) && bits < 12) bits++;
            }
            prev = original;
        }
        return written == count ? out : null;
    }

    private static final class Cursor {
        final byte[] data; int pos;
        Cursor(byte[] data, int pos) { this.data = data; this.pos = pos; }
        int left() { return data.length - pos; }
        int u8() { if (left() < 1) throw new IllegalArgumentException(); return data[pos++] & 255; }
        int u16() { int a = u8(); return a | (u8() << 8); }
        byte[] take(int n) {
            if (n < 0 || n > left()) throw new IllegalArgumentException();
            byte[] b = Arrays.copyOfRange(data, pos, pos+n); pos += n; return b;
        }
        byte[] blocks() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int n; (n = u8()) != 0;) { byte[] b = take(n); out.write(b, 0, b.length); }
            return out.toByteArray();
        }
    }
}
