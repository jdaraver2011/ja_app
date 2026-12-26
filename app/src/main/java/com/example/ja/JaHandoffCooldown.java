package com.example.ja;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded in-memory cooldown. The caller supplies a monotonic clock. */
final class JaHandoffCooldown {
    private final Map<String, Long> until = new LinkedHashMap<>();
    synchronized void record(String origin, long now) {
        until.put(origin, now + 30_000L);
        while (until.size() > 64) until.remove(until.keySet().iterator().next());
    }
    synchronized boolean active(String origin, long now) {
        Long expiry = until.get(origin);
        if (expiry == null) return false;
        if (now >= expiry) { until.remove(origin); return false; }
        return true;
    }
}
