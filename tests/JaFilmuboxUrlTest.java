package com.example.ja;

public final class JaFilmuboxUrlTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) {
        check("https://vidrack.created.app/api/sources/filmubox?id=550&type=movie".equals(
            JaFilmuboxUrl.build("movie", 550, 0, 0)), "Movie URL uses the TMDB ID");
        check("https://vidrack.created.app/api/sources/filmubox?id=259909&type=tv&season=1&episode=1".equals(
            JaFilmuboxUrl.build("tv", 259909, 1, 1)), "Episode URL includes season and episode");
        check(JaFilmuboxUrl.build("tv", 259909, 0, 1) == null, "Reject invalid TV season");
        check(JaFilmuboxUrl.build("movie", 0, 0, 0) == null, "Reject invalid TMDB ID");
        System.out.println("PASS: Filmubox movie and episode endpoints");
    }
}
