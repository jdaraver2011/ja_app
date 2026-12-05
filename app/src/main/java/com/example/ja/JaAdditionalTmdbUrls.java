package com.example.ja;

/** Page URLs supplied by the user; construction does not verify a playable stream. */
public final class JaAdditionalTmdbUrls {
    private JaAdditionalTmdbUrls() {}
    private static boolean valid(String type, int id, int season, int episode) {
        return id > 0 && ("movie".equals(type)
                || ("tv".equals(type) && season >= 0 && episode > 0));
    }
    public static String movy(String type, int id, int season, int episode) {
        if (!valid(type, id, season, episode)) return null;
        return "movie".equals(type)
                ? "https://www.movy.sx/movie/" + id
                : "https://www.movy.sx/tv/" + id + "/" + season + "/" + episode;
    }
    public static String sevenMovies(String type, int id, int season, int episode) {
        if (!valid(type, id, season, episode)) return null;
        return "movie".equals(type)
                ? "https://7movies.ac/movie/" + id + "/watch"
                : "https://7movies.ac/tv/" + id + "/watch?season=" + season + "&episode=" + episode;
    }
    public static String sweetFox(String type, int id, int season, int episode) {
        if (id <= 0) return null;
        if ("movie".equals(type)) return "https://sweetfox.st/#watch/movie/" + id;
        if ("tv".equals(type) && season >= 1 && episode >= 1) {
            return "https://sweetfox.st/#watch/tv/" + id + "?s=" + season + "&e=" + episode;
        }
        return null;
    }
}
