import { createFileRoute, Link, useNavigate } from "@tanstack/react-router";
import { useMemo } from "react";
import { Search, X } from "lucide-react";
import TitleGrid from "@/components/catalog/TitleGrid";
import { useTitles } from "@/hooks/useCatalog";
import { SECTIONS } from "@/lib/sections";

export const Route = createFileRoute("/_site/search")({
  validateSearch: (search) => ({
    q: typeof search.q === "string" ? search.q : undefined,
  }),
  head: () => ({
    meta: [{ title: "Search — NOVA" }],
  }),
  component: SearchPage,
});

function SearchPage() {
  const search = Route.useSearch();
  const navigate = useNavigate();
  const query = search.q ?? "";
  const { data: titles = [], isLoading } = useTitles();

  const results = useMemo(() => {
    const term = query.trim().toLowerCase();
    if (!term) return [];
    return titles.filter((title) =>
      [title.name, title.synopsis, title.artist, ...title.categories]
        .filter(Boolean)
        .some((value) => String(value).toLowerCase().includes(term)),
    );
  }, [titles, query]);

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          Search
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Titles, genres, artists and descriptions.
        </p>
      </div>

      <div className="relative">
        <Search className="pointer-events-none absolute left-4 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
        <input
          autoFocus
          value={query}
          onChange={(event) =>
            navigate({ to: "/search", search: { q: event.target.value }, replace: true })
          }
          placeholder="Search movies, shows, anime, channels, albums…"
          className="h-12 w-full rounded-full border border-border/70 bg-secondary/60 pl-11 pr-11 text-sm text-foreground outline-none transition placeholder:text-muted-foreground focus:border-primary/50"
        />
        {query ? (
          <button
            type="button"
            onClick={() => navigate({ to: "/search", search: { q: "" }, replace: true })}
            className="absolute right-3 top-1/2 -translate-y-1/2 rounded-full p-1.5 text-muted-foreground transition hover:bg-secondary hover:text-foreground"
            aria-label="Clear search"
          >
            <X className="h-4 w-4" />
          </button>
        ) : null}
      </div>

      {!query.trim() ? (
        <div className="space-y-3">
          <p className="text-xs font-semibold uppercase tracking-wider text-muted-foreground">
            Browse a section
          </p>
          <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">
            {SECTIONS.map((section) => {
              const Icon = section.icon;
              return (
                <Link
                  key={section.key}
                  to={section.path}
                  className={`group relative overflow-hidden rounded-2xl border border-white/10 bg-gradient-to-br p-4 ${section.gradient}`}
                >
                  <Icon className="h-5 w-5 text-white/90" />
                  <p className="mt-6 font-heading text-sm font-semibold text-white">
                    {section.label}
                  </p>
                </Link>
              );
            })}
          </div>
        </div>
      ) : isLoading ? (
        <div className="grid grid-cols-2 gap-x-3 gap-y-6 sm:grid-cols-3 sm:gap-x-4 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6">
          {Array.from({ length: 6 }).map((_, index) => (
            <div
              key={index}
              className="aspect-[2/3] animate-pulse rounded-xl bg-secondary"
            />
          ))}
        </div>
      ) : (
        <div className="space-y-4">
          <p className="text-sm text-muted-foreground">
            {results.length} {results.length === 1 ? "result" : "results"} for “
            {query.trim()}”
          </p>
          <TitleGrid items={results} emptyLabel="No titles match that search." />
        </div>
      )}
    </div>
  );
}
