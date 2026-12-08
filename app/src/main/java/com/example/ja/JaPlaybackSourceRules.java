package com.example.ja;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Pure ordering rules for the user-configurable movie and TV source priority. */
public final class JaPlaybackSourceRules {
    private JaPlaybackSourceRules() {}

    private static final List<String> DEFAULT_ORDER = Arrays.asList(
        "vidsrc", "filmubox", "vidfast-vc", "cinejoy", "vidrock", "vidapi",
        "sweetfox", "movy", "7movies", "cno", "popcornmovies"
    );

    public static List<String> defaultOrder() { return new ArrayList<>(DEFAULT_ORDER); }

    public static List<String> normalize(List<String> requested) {
        List<String> result = new ArrayList<>();
        if (requested != null) {
            for (String id : requested) {
                if (id != null && DEFAULT_ORDER.contains(id) && !result.contains(id)) result.add(id);
            }
        }
        for (String id : DEFAULT_ORDER) {
            if (result.contains(id)) continue;
            int defaultIndex = DEFAULT_ORDER.indexOf(id);
            int insertionIndex = result.size();
            for (int index = 0; index < result.size(); index++) {
                if (DEFAULT_ORDER.indexOf(result.get(index)) > defaultIndex) {
                    insertionIndex = index;
                    break;
                }
            }
            result.add(insertionIndex, id);
        }
        return result;
    }

    public static List<String> move(List<String> current, int from, int delta) {
        List<String> result = normalize(current);
        int to = from + delta;
        if (from < 0 || from >= result.size() || to < 0 || to >= result.size()) return result;
        result.add(to, result.remove(from));
        return result;
    }

    public static String label(String id) {
        if ("vidsrc".equals(id)) return "VidSrc (vidsrc.sh)";
        if ("vidfast-vc".equals(id)) return "VidFast (vidfast.vc)";
        if ("vidrock".equals(id)) return "VidRock (vidrock.net)";
        if ("filmubox".equals(id)) return "Filmubox (HLS)";
        if ("sweetfox".equals(id)) return "SweetFox";
        if ("movy".equals(id)) return "Movy (movy.sx)";
        if ("7movies".equals(id)) return "7Movies (7movies.ac)";
        if ("cinejoy".equals(id)) return "CineJoy (cinejoy.pk)";
        if ("cno".equals(id)) return "CNO";
        if ("popcornmovies".equals(id)) return "PopcornMovies";
        if ("vidapi".equals(id)) return "VidAPI";
        return id;
    }
}
