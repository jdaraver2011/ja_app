import { Film, Tv, Sparkles, Radio, Music2 } from "lucide-react";

export const SECTIONS = [
  {
    key: "movie",
    label: "Movies",
    singular: "Movie",
    path: "/movies",
    icon: Film,
    tagline: "Feature films across every genre",
    gradient: "from-violet-600 via-indigo-700 to-slate-900",
    subcategories: [
      "Action",
      "Adventure",
      "Comedy",
      "Drama",
      "Sci-Fi",
      "Horror",
      "Thriller",
      "Romance",
      "Crime",
      "Documentary",
      "Family",
      "Animation",
    ],
    column: [
      { items: [{ label: "Popular", value: null }] },
      {
        items: [
          { label: "Genres", to: "/movies/genres" },
          { label: "Other", to: "/movies/other" },
        ],
      },
    ],
  },
  {
    key: "tv",
    label: "TV Shows",
    singular: "TV Show",
    path: "/tv",
    icon: Tv,
    tagline: "Series, miniseries and reality",
    gradient: "from-sky-600 via-blue-700 to-slate-900",
    subcategories: [
      "Drama Series",
      "Comedy Series",
      "Reality",
      "Miniseries",
      "Crime & Mystery",
      "Documentary",
      "Kids & Family",
      "Talk & News",
    ],
  },
  {
    key: "anime",
    label: "Anime",
    singular: "Anime",
    path: "/anime",
    icon: Sparkles,
    tagline: "Subbed and dubbed from Japan",
    gradient: "from-fuchsia-600 via-purple-700 to-slate-900",
    subcategories: [
      "Shonen",
      "Seinen",
      "Shojo",
      "Isekai",
      "Slice of Life",
      "Mecha",
      "Fantasy",
      "Romance",
      "Sports",
      "Supernatural",
    ],
  },
  {
    key: "iptv",
    label: "Live TV",
    singular: "Channel",
    path: "/iptv",
    icon: Radio,
    tagline: "Always-on channels and streams",
    gradient: "from-emerald-600 via-teal-700 to-slate-900",
    subcategories: [
      "Sports",
      "News",
      "Entertainment",
      "Movies",
      "Kids",
      "Music",
      "International",
      "Documentaries",
    ],
  },
  {
    key: "music",
    label: "Music",
    singular: "Album",
    path: "/music",
    icon: Music2,
    tagline: "Albums, concerts and sessions",
    gradient: "from-amber-500 via-orange-600 to-slate-900",
    subcategories: [
      "Albums",
      "Live Concerts",
      "Music Videos",
      "Playlists",
      "Podcasts",
      "Hip-Hop",
      "Rock",
      "Pop",
      "Electronic",
      "Jazz",
    ],
  },
];

export const MOVIE_GENRES = [
  "Action",
  "Adventure",
  "Comedy",
  "Drama",
  "Sci-Fi",
  "Horror",
  "Thriller",
  "Romance",
  "Crime",
];

export const MOVIE_OTHER = ["Documentary", "Family", "Animation"];

const LIBRARY_SUBTABS = [
  { label: "All", value: null },
  { label: "Movies", value: "movie" },
  { label: "TV Shows", value: "tv" },
];

export const LIBRARY_COLUMNS = {
  favorites: {
    label: "Favorites",
    path: "/favorites",
    param: "section",
    subtitle: "Sections",
    column: [{ items: LIBRARY_SUBTABS }],
  },
  continue: {
    label: "Continue",
    path: "/continue",
    param: "section",
    subtitle: "Sections",
    column: [{ items: LIBRARY_SUBTABS }],
  },
};

export const SECTION_MAP = SECTIONS.reduce((acc, section) => {
  acc[section.key] = section;
  return acc;
}, {});

export const SECTION_KEYS = SECTIONS.map((s) => s.key);
