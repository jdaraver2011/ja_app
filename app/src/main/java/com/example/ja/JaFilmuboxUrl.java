package com.example.ja;

/** Builds Filmubox API URLs from numeric TMDB identifiers. */
public final class JaFilmuboxUrl {
    private JaFilmuboxUrl() {}

    public static String build(String type, int id, int season, int episode) {
        if (id <= 0) return null;
        if ("movie".equals(type)) {
            return "https://vidrack.created.app/api/sources/filmubox?id=" + id + "&type=movie";
        }
        if ("tv".equals(type) && season >= 1 && episode >= 1) {
            return "https://vidrack.created.app/api/sources/filmubox?id=" + id +
                "&type=tv&season=" + season + "&episode=" + episode;
        }
        return null;
    }
}
