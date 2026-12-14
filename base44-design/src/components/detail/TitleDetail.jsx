import { Link } from "@tanstack/react-router";
import { Play, Star, ArrowLeft, Radio, Film } from "lucide-react";
import { Button } from "@/components/ui/button";
import WatchlistButton from "@/components/catalog/WatchlistButton";
import { metaLine } from "@/lib/catalog";
import { cn } from "@/lib/utils";

export default function TitleDetail({ title }) {
  const meta = metaLine(title);

  return (
    <div className="space-y-10">
      <section className="relative -mx-4 -mt-4 overflow-hidden sm:-mx-6 lg:-mx-10 lg:rounded-b-[2rem]">
        <div className="absolute inset-0">
          <div className={cn("absolute inset-0 bg-gradient-to-br", title.gradient)} />
          {title.backdrop ? (
            <img
              src={title.backdrop}
              alt=""
              className="absolute inset-0 h-full w-full object-cover opacity-60"
              onError={(event) => {
                event.currentTarget.style.display = "none";
              }}
            />
          ) : null}
          <div className="absolute inset-0 scrim-bottom" />
          <div className="absolute inset-0 hidden scrim-left lg:block" />
        </div>

        <div className="relative px-4 pb-10 pt-20 sm:px-6 lg:px-12 lg:pb-14 lg:pt-28">
          <Link
            to="/"
            className="mb-6 inline-flex items-center gap-1.5 text-xs font-medium text-white/70 transition hover:text-white"
          >
            <ArrowLeft className="h-3.5 w-3.5" />
            Back to home
          </Link>

          <div className="flex flex-col gap-6 sm:flex-row sm:items-end">
            <div className="relative w-32 shrink-0 overflow-hidden rounded-2xl border border-white/15 bg-secondary shadow-2xl shadow-black/60 sm:w-40 lg:w-48">
              <div className={cn("aspect-[2/3] bg-gradient-to-br", title.gradient)}>
                {title.poster ? (
                  <img
                    src={title.poster}
                    alt={title.name}
                    className="h-full w-full object-cover"
                    onError={(event) => {
                      event.currentTarget.style.display = "none";
                    }}
                  />
                ) : (
                  <div className="flex h-full w-full items-center justify-center">
                    <Film className="h-8 w-8 text-white/40" />
                  </div>
                )}
              </div>
            </div>

            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-2">
                <span className="rounded-full border border-white/20 bg-black/30 px-2.5 py-1 text-[10px] font-semibold uppercase tracking-wider text-white/85 backdrop-blur">
                  {title.sectionLabel}
                </span>
                {title.live || title.section === "iptv" ? (
                  <span className="flex items-center gap-1 rounded-full bg-red-600/90 px-2.5 py-1 text-[10px] font-bold uppercase tracking-wide text-white">
                    <Radio className="h-3 w-3" />
                    Live
                  </span>
                ) : null}
              </div>

              <h1 className="mt-3 font-display text-3xl font-extrabold leading-tight tracking-tight text-white sm:text-4xl lg:text-5xl">
                {title.name}
              </h1>

              {title.artist ? (
                <p className="mt-1 text-sm font-medium text-white/70">{title.artist}</p>
              ) : null}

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

              <div className="mt-5 flex flex-wrap items-center gap-3">
                {title.watchUrl ? (
                  <Button
                    asChild
                    size="lg"
                    className="h-12 rounded-full px-7 font-semibold shadow-lg shadow-primary/30"
                  >
                    <a href={title.watchUrl} target="_blank" rel="noreferrer">
                      <Play className="mr-2 h-4 w-4 fill-current" />
                      {title.section === "music" ? "Listen now" : "Play now"}
                    </a>
                  </Button>
                ) : (
                  <span className="rounded-full border border-white/15 bg-black/30 px-4 py-3 text-xs text-white/60">
                    Stream link not added yet
                  </span>
                )}
                <WatchlistButton title={title} />
                {title.trailerUrl ? (
                  <Button
                    asChild
                    size="lg"
                    variant="ghost"
                    className="h-12 rounded-full px-5 font-semibold text-white/80 hover:bg-white/10 hover:text-white"
                  >
                    <a href={title.trailerUrl} target="_blank" rel="noreferrer">
                      Trailer
                    </a>
                  </Button>
                ) : null}
              </div>
            </div>
          </div>
        </div>
      </section>

      <div className="grid gap-8 lg:grid-cols-3">
        <div className="lg:col-span-2">
          <h2 className="font-heading text-base font-semibold tracking-tight">Synopsis</h2>
          <p className="mt-2 text-sm leading-relaxed text-muted-foreground">
            {title.synopsis || "No synopsis added yet."}
          </p>
        </div>

        <div className="space-y-4 rounded-2xl border border-border/60 bg-card/60 p-5">
          <h2 className="font-heading text-sm font-semibold tracking-tight">Details</h2>
          <dl className="space-y-2.5 text-sm">
            <Row label="Section" value={title.sectionLabel} />
            {title.year ? <Row label="Year" value={title.year} /> : null}
            {title.maturity ? <Row label="Rated" value={title.maturity} /> : null}
            {title.seasons ? <Row label="Seasons" value={title.seasons} /> : null}
            {title.episodes ? <Row label="Episodes" value={title.episodes} /> : null}
            {title.runtime ? (
              <Row
                label={title.section === "music" ? "Tracks" : "Runtime"}
                value={
                  title.section === "music" ? title.runtime : `${title.runtime} min`
                }
              />
            ) : null}
            {title.artist ? <Row label="Artist" value={title.artist} /> : null}
          </dl>
          {title.categories.length ? (
            <div className="flex flex-wrap gap-1.5 border-t border-border/60 pt-4">
              {title.categories.map((category) => (
                <span
                  key={category}
                  className="rounded-full border border-border/70 px-2.5 py-1 text-[11px] text-muted-foreground"
                >
                  {category}
                </span>
              ))}
            </div>
          ) : null}
        </div>
      </div>
    </div>
  );
}

function Row({ label, value }) {
  return (
    <div className="flex items-baseline justify-between gap-4">
      <dt className="text-xs uppercase tracking-wide text-muted-foreground">{label}</dt>
      <dd className="text-right text-sm font-medium text-foreground">{value}</dd>
    </div>
  );
}
