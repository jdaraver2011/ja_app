import { createFileRoute, Link } from "@tanstack/react-router";
import { useMemo } from "react";
import { Play, Star, ChevronRight, Flame, Clock, Radio, Plus } from "lucide-react";
import { Button } from "@/components/ui/button";
import TitleRail from "@/components/catalog/TitleRail";
import WatchlistButton from "@/components/catalog/WatchlistButton";
import { useTitles } from "@/hooks/useCatalog";
import { SECTIONS, SECTION_MAP } from "@/lib/sections";
import { metaLine, sortTitles } from "@/lib/catalog";
import { cn } from "@/lib/utils";

export const Route = createFileRoute("/_site/")({
  head: () => ({
    meta: [
      { title: "NOVA — Movies, TV, Anime, Live TV & Music" },
      {
        name: "description",
        content:
          "Browse a hand-curated catalog of movies, TV shows, anime, live channels and music.",
      },
    ],
  }),
  component: HomePage,
});

function HomePage() {
  const { data: titles = [], isLoading } = useTitles();

  const featured = useMemo(
    () => titles.find((item) => item.featured) ?? sortTitles(titles, "rating")[0],
    [titles],
  );
  const trending = useMemo(
    () => sortTitles(titles.filter((item) => item.trending), "rating").slice(0, 12),
    [titles],
  );
  const newest = useMemo(() => sortTitles(titles, "newest").slice(0, 12), [titles]);
  const ofSection = (key) => titles.filter((item) => item.section === key);

  if (isLoading) return <HomeSkeleton />;
  if (!titles.length) return <EmptyCatalog />;

  return (
    <div className="space-y-10">
      {featured ? <Spotlight title={featured} /> : null}

      <section className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">
        {SECTIONS.map((section) => {
          const Icon = section.icon;
          const count = ofSection(section.key).length;
          return (
            <Link
              key={section.key}
              to={section.path}
              className={cn(
                "group relative overflow-hidden rounded-2xl border border-white/10 bg-gradient-to-br p-4 transition hover:border-primary/40",
                section.gradient,
              )}
            >
              <div className="absolute -right-6 -top-6 h-20 w-20 rounded-full bg-white/10 blur-xl transition group-hover:bg-white/20" />
              <Icon className="relative h-5 w-5 text-white/90" />
              <p className="relative mt-6 font-heading text-sm font-semibold text-white">
                {section.label}
              </p>
              <p className="relative text-[11px] text-white/70">
                {count} {count === 1 ? "title" : "titles"}
              </p>
            </Link>
          );
        })}
      </section>

      {trending.length ? (
        <TitleRail
          title="Trending now"
          subtitle="What everyone is watching this week"
          icon={Flame}
          items={trending}
        />
      ) : null}

      <TitleRail
        title="New in Movies"
        icon={SECTION_MAP.movie.icon}
        href="/movies"
        items={sortTitles(ofSection("movie"), "rating")}
      />

      <TitleRail
        title="TV Shows"
        icon={SECTION_MAP.tv.icon}
        href="/tv"
        items={sortTitles(ofSection("tv"), "rating")}
      />

      <TitleRail
        title="Anime spotlight"
        icon={SECTION_MAP.anime.icon}
        href="/anime"
        items={sortTitles(ofSection("anime"), "rating")}
      />

      <TitleRail
        title="Live channels"
        icon={Radio}
        href="/iptv"
        items={ofSection("iptv")}
      />

      <TitleRail
        title="Music & concerts"
        icon={SECTION_MAP.music.icon}
        href="/music"
        items={sortTitles(ofSection("music"), "rating")}
      />

      <TitleRail title="Recently added" icon={Clock} items={newest} />
    </div>
  );
}

function Spotlight({ title }) {
  const meta = metaLine(title);

  return (
    <section className="relative -mx-4 -mt-4 overflow-hidden sm:-mx-6 lg:-mx-10 lg:rounded-b-[2rem]">
      <div className="absolute inset-0">
        <div className={cn("absolute inset-0 bg-gradient-to-br", title.gradient)} />
        {title.backdrop ? (
          <img
            src={title.backdrop}
            alt=""
            className="absolute inset-0 h-full w-full object-cover opacity-70"
            onError={(event) => {
              event.currentTarget.style.display = "none";
            }}
          />
        ) : null}
        <div className="absolute inset-0 scrim-bottom" />
        <div className="absolute inset-0 hidden scrim-left lg:block" />
      </div>

      <div className="relative px-4 pb-10 pt-24 sm:px-6 lg:px-12 lg:pb-16 lg:pt-32">
        <div className="max-w-xl">
          <span className="inline-flex items-center gap-1.5 rounded-full border border-white/20 bg-black/30 px-3 py-1 text-[11px] font-semibold uppercase tracking-wider text-white/90 backdrop-blur">
            <Flame className="h-3 w-3 text-amber-400" />
            Featured this week
          </span>

          <h1 className="mt-4 font-display text-4xl font-extrabold leading-[1.05] tracking-tight text-white sm:text-5xl lg:text-6xl">
            {title.name}
          </h1>

          <div className="mt-3 flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-white/80">
            {title.rating ? (
              <span className="flex items-center gap-1 font-semibold text-amber-400">
                <Star className="h-4 w-4 fill-amber-400" />
                {title.rating.toFixed(1)}
              </span>
            ) : null}
            {meta.map((item) => (
              <span key={item} className="flex items-center gap-3">
                <span className="h-1 w-1 rounded-full bg-white/40" />
                {item}
              </span>
            ))}
          </div>

          <p className="mt-4 line-clamp-3 text-sm leading-relaxed text-white/75 sm:text-base">
            {title.synopsis}
          </p>

          <div className="mt-6 flex flex-wrap items-center gap-3">
            {title.watchUrl ? (
              <Button
                asChild
                size="lg"
                className="h-12 rounded-full px-7 font-semibold shadow-lg shadow-primary/30"
              >
                <a href={title.watchUrl} target="_blank" rel="noreferrer">
                  <Play className="mr-2 h-4 w-4 fill-current" />
                  Play now
                </a>
              </Button>
            ) : (
              <Button
                asChild
                size="lg"
                className="h-12 rounded-full px-7 font-semibold shadow-lg shadow-primary/30"
              >
                <Link to="/title/$titleId" params={{ titleId: title.id }}>
                  <Play className="mr-2 h-4 w-4 fill-current" />
                  View title
                </Link>
              </Button>
            )}

            <WatchlistButton title={title} />

            <Link
              to="/title/$titleId"
              params={{ titleId: title.id }}
              className="flex items-center gap-1 text-sm font-medium text-white/80 transition hover:text-white"
            >
              More info
              <ChevronRight className="h-4 w-4" />
            </Link>
          </div>
        </div>
      </div>
    </section>
  );
}

function HomeSkeleton() {
  return (
    <div className="space-y-10">
      <div className="relative -mx-4 -mt-4 h-[380px] animate-pulse rounded-b-[2rem] bg-secondary sm:-mx-6 lg:-mx-10" />
      <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">
        {Array.from({ length: 5 }).map((_, index) => (
          <div key={index} className="h-28 animate-pulse rounded-2xl bg-secondary" />
        ))}
      </div>
      <div className="flex gap-3">
        {Array.from({ length: 6 }).map((_, index) => (
          <div
            key={index}
            className="aspect-[2/3] w-[132px] shrink-0 animate-pulse rounded-xl bg-secondary sm:w-[156px]"
          />
        ))}
      </div>
    </div>
  );
}

function EmptyCatalog() {
  return (
    <div className="flex min-h-[60vh] flex-col items-center justify-center rounded-3xl border border-dashed border-border/70 px-6 py-16 text-center">
      <div className="flex h-14 w-14 items-center justify-center rounded-2xl bg-primary/15">
        <Plus className="h-6 w-6 text-primary" />
      </div>
      <h1 className="mt-5 font-display text-2xl font-bold tracking-tight">
        Your catalog is empty
      </h1>
      <p className="mt-2 max-w-sm text-sm text-muted-foreground">
        Add your first movie, show, anime, channel or album and it will appear here
        for everyone.
      </p>
      <Button asChild className="mt-6 rounded-full px-6">
        <Link to="/admin/titles/new">Add your first title</Link>
      </Button>
    </div>
  );
}
