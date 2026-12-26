package com.example.ja;
public final class JaWatchRulesTest {
    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    public static void main(String[] args) {
        check(!JaWatchRules.isWatched(89999, 100000));
        check(JaWatchRules.isWatched(90000, 100000));
        check(JaWatchRules.isWatched(100000, 100000));
        check(!JaWatchRules.isWatched("tv", 96999, 100000));
        check(JaWatchRules.isWatched("tv", 97000, 100000));
        check(JaWatchRules.isWatched("movie", 90000, 100000));
        check(JaWatchRules.isWatched("MOVIE", 90000, 100000));
        check(!JaWatchRules.isWatched(90000, 0));
        check(!JaWatchRules.isWatched(90000, -1));
        check(!JaWatchRules.isWatched(-1, 100000));
        check(!JaWatchRules.isWatched(150000, 100000));
        check(JaWatchRules.lastRowStart(20, 7) == 14);
        check(JaWatchRules.lastRowStart(20, 6) == 18);
        check(JaWatchRules.lastRowStart(20, 5) == 15);
        check(JaWatchRules.lastRowStart(1, 5) == 0);
        check(JaWatchRules.lastRowStart(0, 5) == -1);
        check(JaWatchRules.nextUnwatched(new int[]{3,1,2}, new boolean[]{false,true,true}) == 3);
        check(JaWatchRules.nextUnwatched(new int[]{1,2,3}, new boolean[]{false,true,false}) == 1);
        check(JaWatchRules.nextUnwatched(new int[]{1,2}, new boolean[]{true,true}) == -1);
        check(JaWatchRules.nextUnwatched(new int[]{}, new boolean[]{}) == -1);
        check(JaWatchRules.nextAfter(new int[]{1,2,3,4,5}, new boolean[]{false,false,true,false,false}, 3) == 4);
        check(JaWatchRules.nextAfter(new int[]{1,2,3}, new boolean[]{true,true,true}, 3) == -1);
        check(JaWatchRules.nextAfter(new int[]{3,1,2}, new boolean[]{false,false,true}, 1) == 3);
        check(JaWatchRules.preferredOrNext(3, new int[]{1,2,3}, new boolean[]{false,false,false}) == 3);
        check(JaWatchRules.preferredOrNext(3, new int[]{1,2,3}, new boolean[]{false,false,true}) == 1);
        check(JaWatchRules.preferredOrNext(9, new int[]{1,2,3}, new boolean[]{true,false,false}) == 2);
        check(JaWatchRules.preferredOrNext(-1, new int[]{1,2}, new boolean[]{true,true}) == -1);
        System.out.println("PASS: movie 90-percent and TV 97-percent thresholds, invalid/live durations, bad positions and incomplete rows");
    }
}
