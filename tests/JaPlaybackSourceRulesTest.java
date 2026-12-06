package com.example.ja;

import java.util.Arrays;
import java.util.List;

public final class JaPlaybackSourceRulesTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        List<String> defaults = Arrays.asList("vidsrc", "vidfast-vc", "vidrock", "filmubox", "sweetfox", "movy", "7movies", "cinejoy");
        check(JaPlaybackSourceRules.defaultOrder().equals(defaults), "VidRock is the default third source");
        check(JaPlaybackSourceRules.move(defaults, 3, -1).equals(
            Arrays.asList("vidsrc", "vidfast-vc", "filmubox", "vidrock", "sweetfox", "movy", "7movies", "cinejoy")), "Move source up");
        check(JaPlaybackSourceRules.move(defaults, 3, 1).equals(
            Arrays.asList("vidsrc", "vidfast-vc", "vidrock", "sweetfox", "filmubox", "movy", "7movies", "cinejoy")), "Move source down");
        check(JaPlaybackSourceRules.move(defaults, 0, -1).equals(defaults), "Do not move above first");
        check(JaPlaybackSourceRules.move(defaults, defaults.size() - 1, 1).equals(defaults), "Do not move below last");
        check(JaPlaybackSourceRules.normalize(Arrays.asList("movy", "movy", "removed")).equals(
            defaults), "Normalize duplicates and insert new default choices in priority order");
        System.out.println("PASS: editable source order, safe boundaries and VidRock default position");
    }
}
