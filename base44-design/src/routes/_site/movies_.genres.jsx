import { createFileRoute } from "@tanstack/react-router";
import GenreRows from "@/components/browse/GenreRows";
import { MOVIE_GENRES } from "@/lib/sections";

export const Route = createFileRoute("/_site/movies_/genres")({
  head: () => ({
    meta: [
      { title: "Movie Genres — NOVA" },
      { name: "description", content: "Browse movies by genre." },
    ],
  }),
  component: MovieGenresPage,
});

function MovieGenresPage() {
  return (
    <div className="space-y-8">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          Genres
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Movies grouped by genre.
        </p>
      </div>

      <GenreRows sectionKey="movie" categories={MOVIE_GENRES} />
    </div>
  );
}
