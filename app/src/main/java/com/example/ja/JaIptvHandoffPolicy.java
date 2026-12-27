package com.example.ja;

/** Shared policy for the explicitly opted-in DaddyLive and Phoenix handoffs. */
final class JaIptvHandoffPolicy {
    static final int MAX_HANDOFF_ATTEMPTS = 2;
    static final long LIVE_404_RETRY_MS = 500L;
    static final long FIRST_FRAME_TIMEOUT_MS = 30_000L;
    static boolean retryLive404(int errorCount) { return errorCount == 1; }
    private JaIptvHandoffPolicy() { }
}
