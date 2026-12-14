import { createFileRoute, Link } from "@tanstack/react-router";
import { useMemo, useState } from "react";
import { Pencil, Trash2, Plus } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { useAdminTitles } from "@/hooks/useCatalog";
import { useQueryClient } from "@tanstack/react-query";
import { base44 } from "@/api/base44Client";

export const Route = createFileRoute("/_authed/admin/titles/")({
  component: AdminTitles,
});

function AdminTitles() {
  const { data: titles = [], isLoading } = useAdminTitles();
  const [search, setSearch] = useState("");
  const queryClient = useQueryClient();

  const filtered = useMemo(() => {
    const term = search.trim().toLowerCase();
    if (!term) return titles;
    return titles.filter((title) =>
      [title.name, title.sectionLabel, ...title.categories]
        .filter(Boolean)
        .some((value) => String(value).toLowerCase().includes(term)),
    );
  }, [titles, search]);

  const handleDelete = async (title) => {
    if (!window.confirm(`Delete “${title.name}” from the catalog?`)) return;
    await base44.entities.Title.delete(title.id);
    await queryClient.invalidateQueries({ queryKey: ["admin-titles"] });
    await queryClient.invalidateQueries({ queryKey: ["titles"] });
    toast.success(`Deleted ${title.name}`);
  };

  return (
    <div className="space-y-4">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <input
          value={search}
          onChange={(event) => setSearch(event.target.value)}
          placeholder="Search titles…"
          className="h-10 w-full rounded-full border border-border/70 bg-secondary/60 px-4 text-sm outline-none placeholder:text-muted-foreground focus:border-primary/50 sm:max-w-xs"
        />
        <Button asChild className="rounded-full">
          <Link to="/admin/titles/new">
            <Plus className="mr-1.5 h-4 w-4" />
            New title
          </Link>
        </Button>
      </div>

      <div className="overflow-hidden rounded-2xl border border-border/60 bg-card/60">
        {isLoading ? (
          <div className="space-y-2 p-4">
            {Array.from({ length: 6 }).map((_, index) => (
              <div key={index} className="h-14 animate-pulse rounded-lg bg-secondary" />
            ))}
          </div>
        ) : filtered.length === 0 ? (
          <p className="px-5 py-12 text-center text-sm text-muted-foreground">
            {titles.length === 0
              ? "No titles yet — add your first one."
              : "No titles match that search."}
          </p>
        ) : (
          <ul className="divide-y divide-border/50">
            {filtered.map((title) => (
              <li key={title.id} className="flex items-center gap-3 px-4 py-3">
                <div className="h-14 w-10 shrink-0 overflow-hidden rounded-md bg-secondary">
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
                  <p className="truncate text-sm font-semibold">{title.name}</p>
                  <p className="truncate text-[11px] text-muted-foreground">
                    {[title.sectionLabel, title.year, ...title.categories.slice(0, 2)]
                      .filter(Boolean)
                      .join(" · ")}
                  </p>
                </div>

                <span
                  className={`hidden rounded-full px-2 py-0.5 text-[10px] font-semibold uppercase tracking-wide sm:inline ${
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
                  <Pencil className="h-4 w-4" />
                </Link>
                <button
                  type="button"
                  onClick={() => handleDelete(title)}
                  className="rounded-lg p-2 text-muted-foreground transition hover:bg-destructive/15 hover:text-destructive"
                  aria-label={`Delete ${title.name}`}
                >
                  <Trash2 className="h-4 w-4" />
                </button>
              </li>
            ))}
          </ul>
        )}
      </div>
    </div>
  );
}
