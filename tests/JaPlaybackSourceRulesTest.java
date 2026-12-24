package com.example.ja;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class JaPlaybackSourceRulesTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        List<String> defaults = Arrays.asList("vidsrc", "cinejoy", "vidapi", "sweetfox", "vidfast-vc",
            "popcornmovies", "filmubox", "movy", "vidrock", "7movies");
        check(JaPlaybackSourceRules.defaultOrder().equals(defaults), "Default source priority");
        check(JaPlaybackSourceRules.move(defaults, 2, -1).get(1).equals("vidapi"), "Move source up");
        check(JaPlaybackSourceRules.move(defaults, 2, 1).get(3).equals("vidapi"), "Move source down");
        check(JaPlaybackSourceRules.move(defaults, 0, -1).equals(defaults), "Do not move above first");
        check(JaPlaybackSourceRules.move(defaults, defaults.size() - 1, 1).equals(defaults), "Do not move below last");
        check(JaPlaybackSourceRules.normalize(Arrays.asList("movy", "movy", "removed")).equals(
            defaults), "Normalize duplicates and insert new default choices in priority order");
        check(JaPlaybackSourceRules.normalize(Collections.emptyList()).equals(defaults), "Empty saved order uses defaults");
        System.out.println("PASS: editable source order, safe boundaries and default priorities");
    }
}
