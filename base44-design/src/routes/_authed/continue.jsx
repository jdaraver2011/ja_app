import { createFileRoute, Link, useSearch } from "@tanstack/react-router";
import { PlayCircle } from "lucide-react";
import { Button } from "@/components/ui/button";
import LibraryGrid from "@/components/library/LibraryGrid";
import LibraryEmpty from "@/components/library/LibraryEmpty";
import { useRecentlyViewed } from "@/hooks/useCatalog";

export const Route = createFileRoute("/_authed/continue")({
  head: () => ({
    meta: [{ title: "Continue — NOVA" }],
  }),
  component: ContinuePage,
});

function ContinuePage() {
  const { data: items = [], isLoading } = useRecentlyViewed(true);
  const search = useSearch({ strict: false });
  const sectionFilter = search?.section ?? null;
  const visible = sectionFilter
    ? items.filter((item) => item.section === sectionFilter)
    : items;

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          Continue
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Jump back into what you opened last.
        </p>
      </div>

      {!isLoading && visible.length === 0 ? (
        <LibraryEmpty
          icon={PlayCircle}
          title={sectionFilter ? "Nothing here yet" : "Nothing to continue yet"}
          text={
            sectionFilter
              ? "You haven't opened anything in this section yet."
              : "Titles you open show up here so you can pick them back up."
          }
        >
          <Button asChild className="mt-6 rounded-full px-6">
            <Link to="/">Browse the catalog</Link>
          </Button>
        </LibraryEmpty>
      ) : (
        <LibraryGrid items={visible} isLoading={isLoading} />
      )}
    </div>
  );
}
