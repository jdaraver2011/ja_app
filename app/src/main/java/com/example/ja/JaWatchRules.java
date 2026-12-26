package com.example.ja;

/** Pure rules shared by watch tracking and paged-grid focus. */
public final class JaWatchRules {
    private JaWatchRules() {}
    public static boolean isWatched(long positionMs, long durationMs) {
        return isWatched("movie", positionMs, durationMs);
    }
    public static boolean isWatched(String mediaType, long positionMs, long durationMs) {
        double threshold = "tv".equalsIgnoreCase(mediaType) ? 0.97 : 0.90;
        return durationMs > 0 && positionMs >= 0 && positionMs <= durationMs + 2000
            && (double) positionMs / durationMs >= threshold;
    }
    public static int nextUnwatched(int[] episodes, boolean[] watched) {
        if (episodes.length != watched.length) throw new IllegalArgumentException("Mismatched episode flags");
        int next = Integer.MAX_VALUE;
        for (int i = 0; i < episodes.length; i++) {
            if (episodes[i] > 0 && !watched[i]) next = Math.min(next, episodes[i]);
        }
        return next == Integer.MAX_VALUE ? -1 : next;
    }
    public static int nextAfter(int[] episodes, boolean[] watched, int after) {
        if (episodes.length != watched.length) throw new IllegalArgumentException("Mismatched episode flags");
        int next = Integer.MAX_VALUE;
        for (int i = 0; i < episodes.length; i++) {
            if (episodes[i] > Math.max(0, after) && !watched[i]) next = Math.min(next, episodes[i]);
        }
        return next == Integer.MAX_VALUE ? -1 : next;
    }
    public static int preferredOrNext(int preferred, int[] episodes, boolean[] watched) {
        if (episodes.length != watched.length) throw new IllegalArgumentException("Mismatched episode flags");
        for (int i = 0; i < episodes.length; i++) {
            if (preferred > 0 && episodes[i] == preferred && !watched[i]) return preferred;
        }
        return nextUnwatched(episodes, watched);
    }
    public static int lastRowStart(int count, int columns) {
        if (count <= 0) return -1;
        int width = Math.max(1, columns);
        return ((count - 1) / width) * width;
    }
}
