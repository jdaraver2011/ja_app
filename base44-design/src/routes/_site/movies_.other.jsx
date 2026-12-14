import { createFileRoute } from "@tanstack/react-router";
import GenreRows from "@/components/browse/GenreRows";
import { MOVIE_OTHER } from "@/lib/sections";

export const Route = createFileRoute("/_site/movies_/other")({
  head: () => ({
    meta: [
      { title: "Other Movies — NOVA" },
      { name: "description", content: "Documentaries, family films and animation." },
    ],
  }),
  component: MovieOtherPage,
});

function MovieOtherPage() {
  return (
    <div className="space-y-8">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          Other
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Documentaries, family films and animation.
        </p>
      </div>

      <GenreRows sectionKey="movie" categories={MOVIE_OTHER} />
    </div>
  );
}
