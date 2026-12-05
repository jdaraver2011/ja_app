package com.example.ja;

import java.util.Arrays;
import java.util.List;

public final class JaPlaybackSourceRulesTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        List<String> defaults = Arrays.asList("vidsrc", "vidfast-vc", "filmubox", "sweetfox", "movy", "7movies", "cinejoy");
        check(JaPlaybackSourceRules.defaultOrder().equals(defaults), "SweetFox is the default fourth source");
        check(JaPlaybackSourceRules.move(defaults, 2, -1).equals(
            Arrays.asList("vidsrc", "filmubox", "vidfast-vc", "sweetfox", "movy", "7movies", "cinejoy")), "Move source up");
        check(JaPlaybackSourceRules.move(defaults, 2, 1).equals(
            Arrays.asList("vidsrc", "vidfast-vc", "sweetfox", "filmubox", "movy", "7movies", "cinejoy")), "Move source down");
        check(JaPlaybackSourceRules.move(defaults, 0, -1).equals(defaults), "Do not move above first");
        check(JaPlaybackSourceRules.move(defaults, defaults.size() - 1, 1).equals(defaults), "Do not move below last");
        check(JaPlaybackSourceRules.normalize(Arrays.asList("movy", "movy", "removed")).equals(
            Arrays.asList("movy", "vidsrc", "vidfast-vc", "filmubox", "sweetfox", "7movies", "cinejoy")), "Normalize duplicates and insert new default choices in priority order");
        System.out.println("PASS: editable source order, safe boundaries and SweetFox default position");
    }
}
