package com.example.ja;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Bounded, allocation-free stereo audio-thread capture. Never mutates the decoder's buffer. */
public final class JaMusicPcm {
    private static final int FINGERPRINT_RATE = 11025;
    private static final int FINGERPRINT_SECONDS = 20;
    private final int[] samples = new int[1024];
    private final int[] leftSamples = new int[1024];
    private final int[] rightSamples = new int[1024];
    private final short[] fingerprintSamples = new short[FINGERPRINT_RATE * FINGERPRINT_SECONDS];
    private int cursor, channels = 2;
    private int sampleRateHz = 44100, fingerprintCursor, fingerprintCount;
    private long resamplePhase, resampleSum;
    private int resampleFrames;
    private volatile boolean enabled;
    private volatile boolean fingerprintEnabled;
    private long updated;

    public JaMusicPcm() {
        Arrays.fill(samples, 128);
        Arrays.fill(leftSamples, 128);
        Arrays.fill(rightSamples, 128);
    }

    public synchronized void enable(boolean value) {
        enabled = value; cursor = 0; updated = 0;
        Arrays.fill(samples, 128); Arrays.fill(leftSamples, 128); Arrays.fill(rightSamples, 128);
    }

    /** Enables the separate, bounded music-recognition ring only when station metadata is absent. */
    public synchronized void enableFingerprintCapture(boolean value) {
        fingerprintEnabled = value;
        fingerprintCursor = 0;
        fingerprintCount = 0;
        resamplePhase = 0;
        resampleSum = 0;
        resampleFrames = 0;
    }

    public synchronized void format(int sampleRate, int channelCount) {
        sampleRateHz = Math.max(1, sampleRate);
        channels = Math.max(1, channelCount); cursor = 0; updated = 0;
        Arrays.fill(samples, 128); Arrays.fill(leftSamples, 128); Arrays.fill(rightSamples, 128);
        fingerprintCursor = 0; fingerprintCount = 0;
        resamplePhase = 0; resampleSum = 0; resampleFrames = 0;
    }

    /** Compatibility helper used by the visualizer's standalone PCM checks. */
    public synchronized void format(int channelCount) { format(44100, channelCount); }

    public void capture16(ByteBuffer buffer, long now) {
        if (!enabled && !fingerprintEnabled) return;
        synchronized (this) {
            boolean drawVisualizer = enabled;
            int step = channels * 2;
            for (int p = buffer.position(); p + step <= buffer.limit(); p += step) {
                int total = 0;
                int left = 0;
                int right = 0;
                for (int c = 0; c < channels; c++) {
                    int at = p + c * 2;
                    int value = (short) ((buffer.get(at) & 255) | (buffer.get(at + 1) << 8));
                    total += value;
                    if (c == 0) left = value;
                    if (c == 1) right = value;
                }
                if (channels == 1) right = left;
                int mono = total / channels;
                if (drawVisualizer) {
                    samples[cursor] = toByte(mono);
                    leftSamples[cursor] = toByte(left);
                    rightSamples[cursor] = toByte(right);
                    cursor = (cursor + 1) & 1023;
                }
                if (fingerprintEnabled) captureFingerprintSample(mono);
            }
            if (drawVisualizer) updated = now;
        }
    }

    private void captureFingerprintSample(int mono) {
        if (sampleRateHz <= FINGERPRINT_RATE) {
            appendFingerprintSample(mono);
            return;
        }
        // A small box filter performs the 48/44.1 kHz to 11.025 kHz conversion
        // on the existing PCM callback. Fingerprint encoding and network work
        // remain off this callback.
        resampleSum += mono;
        resampleFrames++;
        resamplePhase += FINGERPRINT_RATE;
        if (resamplePhase >= sampleRateHz) {
            resamplePhase -= sampleRateHz;
            appendFingerprintSample((int) (resampleSum / Math.max(1, resampleFrames)));
            resampleSum = 0;
            resampleFrames = 0;
        }
    }

    private void appendFingerprintSample(int sample) {
        fingerprintSamples[fingerprintCursor] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, sample));
        fingerprintCursor = (fingerprintCursor + 1) % fingerprintSamples.length;
        if (fingerprintCount < fingerprintSamples.length) fingerprintCount++;
    }

    /** Returns a chronological snapshot after at least twelve seconds are available. */
    public short[] fingerprintSnapshot() {
        int minimum = FINGERPRINT_RATE * 12;
        int count;
        int start;
        synchronized (this) {
            if (!fingerprintEnabled) return null;
            fingerprintEnabled = false;
            if (fingerprintCount < minimum) return null;
            count = fingerprintCount;
            start = (fingerprintCursor - count + fingerprintSamples.length) % fingerprintSamples.length;
        }
        // No copy/allocation is performed while holding the monitor shared with
        // the audio callback. The capture is frozen before copying the ring.
        return copyFingerprintRange(start, count);
    }

    private short[] copyFingerprintRange(int start, int count) {
        short[] copy = new short[count];
        int first = Math.min(count, fingerprintSamples.length - start);
        System.arraycopy(fingerprintSamples, start, copy, 0, first);
        if (first < count) System.arraycopy(fingerprintSamples, 0, copy, first, count - first);
        return copy;
    }

    private static int toByte(int sample) {
        return Math.max(0, Math.min(255, 128 + (sample >> 8)));
    }

    public synchronized String diagnostic(long now) {
        int peak = 0, peakLeft = 0, peakRight = 0;
        for (int i = 0; i < samples.length; i++) {
            peak = Math.max(peak, Math.abs(samples[i] - 128));
            peakLeft = Math.max(peakLeft, Math.abs(leftSamples[i] - 128));
            peakRight = Math.max(peakRight, Math.abs(rightSamples[i] - 128));
        }
        return "enabled=" + enabled + " channels=" + channels + " ageMs=" +
                (updated == 0 ? -1 : now - updated) + " peak=" + peak +
                " peakL=" + peakLeft + " peakR=" + peakRight;
    }

    public synchronized String snapshot(long now) {
        boolean fresh = enabled && updated != 0 && now - updated < 500;
        StringBuilder out = new StringBuilder(4200).append('[');
        appendArray(out, samples, fresh);
        return out.append(']').toString();
    }

    /** Butterchurn receives the real left/right PCM channels and a mono analysis buffer. */
    public synchronized String snapshotStereo(long now) {
        boolean fresh = enabled && updated != 0 && now - updated < 500;
        StringBuilder out = new StringBuilder(13000).append("{\"mix\":[");
        appendArray(out, samples, fresh);
        out.append("],\"left\":[");
        appendArray(out, leftSamples, fresh);
        out.append("],\"right\":[");
        appendArray(out, rightSamples, fresh);
        return out.append("]}").toString();
    }

    /** Planar 8-bit mix, left and right samples for the visualizer's compact bridge. */
    public synchronized byte[] snapshotStereoPacked(long now) {
        boolean fresh = enabled && updated != 0 && now - updated < 500;
        byte[] out = new byte[3072];
        for (int i = 0; i < 1024; i++) {
            int source = (cursor + i) & 1023;
            out[i] = (byte) (fresh ? samples[source] : 128);
            out[1024 + i] = (byte) (fresh ? leftSamples[source] : 128);
            out[2048 + i] = (byte) (fresh ? rightSamples[source] : 128);
        }
        return out;
    }

    private void appendArray(StringBuilder out, int[] source, boolean fresh) {
        for (int i = 0; i < 1024; i++) {
            if (i != 0) out.append(',');
            out.append(fresh ? source[(cursor + i) & 1023] : 128);
        }
    }
}
