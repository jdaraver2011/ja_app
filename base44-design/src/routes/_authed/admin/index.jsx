import { createFileRoute, Link } from "@tanstack/react-router";
import { useMemo } from "react";
import { Film, Tv, Sparkles, Radio, Music2, Pencil, ArrowRight } from "lucide-react";
import { useAdminTitles } from "@/hooks/useCatalog";
import { SECTION_MAP } from "@/lib/sections";

export const Route = createFileRoute("/_authed/admin/")({
  component: AdminOverview,
});

const icons = {
  movie: Film,
  tv: Tv,
  anime: Sparkles,
  iptv: Radio,
  music: Music2,
};

function AdminOverview() {
  const { data: titles = [], isLoading } = useAdminTitles();

  const counts = useMemo(() => {
    const map = { movie: 0, tv: 0, anime: 0, iptv: 0, music: 0 };
    titles.forEach((title) => {
      map[title.section] = (map[title.section] ?? 0) + 1;
    });
    return map;
  }, [titles]);

  const drafts = titles.filter((title) => title.status === "draft").length;
  const featured = titles.find((title) => title.featured);
  const recent = titles.slice(0, 6);

  return (
    <div className="space-y-6">
      <div className="grid grid-cols-2 gap-3 lg:grid-cols-4">
        <Stat label="Total titles" value={titles.length} />
        <Stat label="Published" value={titles.length - drafts} />
        <Stat label="Drafts" value={drafts} />
        <Stat label="Featured" value={featured ? featured.name : "None"} small />
      </div>

      <section className="rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">By section</h2>
        <div className="mt-4 grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-5">
          {Object.keys(SECTION_MAP).map((key) => {
            const section = SECTION_MAP[key];
            const Icon = icons[key];
            return (
              <Link
                key={key}
                to={section.path}
                className="rounded-xl border border-border/60 bg-secondary/40 p-3 transition hover:border-primary/40"
              >
                <Icon className="h-4 w-4 text-primary" />
                <p className="mt-3 font-heading text-lg font-bold leading-none">
                  {counts[key] ?? 0}
                </p>
                <p className="mt-1 text-[11px] text-muted-foreground">{section.label}</p>
              </Link>
            );
          })}
        </div>
      </section>

      <section className="rounded-2xl border border-border/60 bg-card/60">
        <div className="flex items-center justify-between border-b border-border/60 px-5 py-3.5">
          <h2 className="font-heading text-sm font-semibold tracking-tight">
            Recently updated
          </h2>
          <Link
            to="/admin/titles"
            className="flex items-center gap-1 text-xs font-medium text-muted-foreground hover:text-foreground"
          >
            All titles
            <ArrowRight className="h-3.5 w-3.5" />
          </Link>
        </div>

        {isLoading ? (
          <div className="space-y-2 p-5">
            {Array.from({ length: 4 }).map((_, index) => (
              <div key={index} className="h-12 animate-pulse rounded-lg bg-secondary" />
            ))}
          </div>
        ) : recent.length === 0 ? (
          <div className="px-5 py-10 text-center">
            <p className="text-sm text-muted-foreground">
              Nothing in the catalog yet.
            </p>
            <Link
              to="/admin/titles/new"
              className="mt-3 inline-block rounded-full bg-primary px-5 py-2 text-xs font-semibold text-primary-foreground"
            >
              Add your first title
            </Link>
          </div>
        ) : (
          <ul className="divide-y divide-border/50">
            {recent.map((title) => (
              <li key={title.id} className="flex items-center gap-3 px-5 py-3">
                <div className="h-12 w-8 shrink-0 overflow-hidden rounded-md bg-secondary">
                  {title.poster ? (
                    <img
                      src={title.poster}
                      alt=""
                      className="h-full w-full object-cover"
                      onError={(event) => {
                        event.currentTarget.style.display = "none";
                      }}
                    />
                  ) : null}
                </div>
                <div className="min-w-0 flex-1">
                  <p className="truncate text-sm font-medium">{title.name}</p>
                  <p className="truncate text-[11px] text-muted-foreground">
                    {[title.sectionLabel, title.year, title.categories[0]]
                      .filter(Boolean)
                      .join(" · ")}
                  </p>
                </div>
                <span
                  className={`rounded-full px-2 py-0.5 text-[10px] font-semibold uppercase tracking-wide ${
                    title.status === "published"
                      ? "bg-emerald-500/15 text-emerald-400"
                      : "bg-muted text-muted-foreground"
                  }`}
                >
                  {title.status}
                </span>
                <Link
                  to="/admin/titles/$titleId"
                  params={{ titleId: title.id }}
                  className="rounded-lg p-2 text-muted-foreground transition hover:bg-secondary hover:text-foreground"
                  aria-label={`Edit ${title.name}`}
                >
                  <Pencil className="h-3.5 w-3.5" />
                </Link>
              </li>
            ))}
          </ul>
        )}
      </section>
    </div>
  );
}

function Stat({ label, value, small }) {
  return (
    <div className="rounded-2xl border border-border/60 bg-card/60 p-4">
      <p className="text-[11px] uppercase tracking-wide text-muted-foreground">{label}</p>
      <p
        className={`mt-1 truncate font-display font-bold leading-none ${
          small ? "text-base" : "text-2xl"
        }`}
      >
        {value}
      </p>
    </div>
  );
}
