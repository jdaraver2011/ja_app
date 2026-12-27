package com.example.ja;

public final class JaHandoffEvidencePolicyTest {
    private static void expect(JaHandoffEvidencePolicy.Decision actual, JaHandoffEvidencePolicy.Decision expected) {
        if (actual != expected) throw new AssertionError(actual + " != " + expected);
    }
    public static void main(String[] args) {
        JaHandoffEvidencePolicy policy = new JaHandoffEvidencePolicy();
        expect(policy.decide("route", "a", "one", 100), JaHandoffEvidencePolicy.Decision.NORMAL);
        policy.record("route", "a", "one", "inconclusive", 100);
        expect(policy.decide("route", "a", "one", 101), JaHandoffEvidencePolicy.Decision.NORMAL);
        policy.record("route", "a", "one", "still-listed", 100);
        expect(policy.decide("route", "a", "one", 101), JaHandoffEvidencePolicy.Decision.HOLD_SAME_SNAPSHOT);
        expect(policy.decide("route", "b", "two", 101), JaHandoffEvidencePolicy.Decision.NORMAL);
        policy.record("route", "a", "one", "rolled-off", 100);
        expect(policy.decide("route", "b", "two", 101), JaHandoffEvidencePolicy.Decision.ALLOW_FRESH_CHILD);
        expect(policy.decide("route", "b", "", 101), JaHandoffEvidencePolicy.Decision.NORMAL);
        expect(policy.decide("other", "b", "two", 101), JaHandoffEvidencePolicy.Decision.NORMAL);
        expect(policy.decide("route", "b", "two", 30100), JaHandoffEvidencePolicy.Decision.NORMAL);
    }
}
