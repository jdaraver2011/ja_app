package com.example.ja;

import java.util.LinkedHashMap;
import java.util.Map;

/** Short-lived decisions from verified live playlist checks, for scoped IPTV only. */
final class JaHandoffEvidencePolicy {
    enum Decision { NORMAL, HOLD_SAME_SNAPSHOT, ALLOW_FRESH_CHILD }
    private static final long TTL_MS = 30_000L;
    private static final class Evidence {
        final String stable, child, result;
        final long at;
        Evidence(String stable, String child, String result, long at) {
            this.stable = stable; this.child = child; this.result = result; this.at = at;
        }
    }
    private final Map<String, Evidence> entries = new LinkedHashMap<>();

    synchronized void record(String route, String stable, String child, String result, long now) {
        if (route == null || stable == null || !("still-listed".equals(result) || "rolled-off".equals(result))) return;
        entries.put(route, new Evidence(stable, child, result, now));
        while (entries.size() > 32) entries.remove(entries.keySet().iterator().next());
    }

    synchronized Decision decide(String route, String stable, String child, long now) {
        Evidence previous = entries.get(route);
        if (previous == null) return Decision.NORMAL;
        if (now < previous.at || now - previous.at >= TTL_MS) {
            entries.remove(route);
            return Decision.NORMAL;
        }
        if (previous.stable.equals(stable)) return Decision.HOLD_SAME_SNAPSHOT;
        if ("rolled-off".equals(previous.result) && child != null && !child.isEmpty() &&
                previous.child != null && !previous.child.isEmpty() && !previous.child.equals(child)) {
            return Decision.ALLOW_FRESH_CHILD;
        }
        return Decision.NORMAL;
    }
}
