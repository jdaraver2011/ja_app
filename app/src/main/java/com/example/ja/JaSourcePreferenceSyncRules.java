package com.example.ja;

/** Conflict rules for synchronized playback-source preference resets. */
public final class JaSourcePreferenceSyncRules {
    private JaSourcePreferenceSyncRules() {}

    public static final String RESET_EPOCH_KEY = "reset_epoch_ms";

    /** A newer explicit clear wins over older preference keys in the other snapshot. */
    public static boolean resetSnapshotWins(long resetEpochMs, long otherResetEpochMs) {
        return resetEpochMs > otherResetEpochMs;
    }
}
