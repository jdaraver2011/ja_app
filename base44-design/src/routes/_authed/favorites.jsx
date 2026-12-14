import { createFileRoute, Link, useSearch } from "@tanstack/react-router";
import { Heart } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import LibraryGrid from "@/components/library/LibraryGrid";
import LibraryEmpty from "@/components/library/LibraryEmpty";
import { useWatchlist, useWatchlistActions } from "@/hooks/useCatalog";

export const Route = createFileRoute("/_authed/favorites")({
  head: () => ({
    meta: [{ title: "Favorites — NOVA" }],
  }),
  component: FavoritesPage,
});

function FavoritesPage() {
  const { data: items = [], isLoading } = useWatchlist(true);
  const { remove } = useWatchlistActions();
  const search = useSearch({ strict: false });
  const sectionFilter = search?.section ?? null;
  const visible = sectionFilter
    ? items.filter((item) => item.section === sectionFilter)
    : items;

  const handleRemove = (item) => {
    remove.mutate(item.id, {
      onSuccess: () => toast.success(`Removed ${item.name} from favorites`),
    });
  };

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          Favorites
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Everything you saved for later.
        </p>
      </div>

      {!isLoading && visible.length === 0 ? (
        <LibraryEmpty
          icon={Heart}
          title={sectionFilter ? "Nothing here yet" : "No favorites yet"}
          text={
            sectionFilter
              ? "You haven't favorited anything in this section yet."
              : "Tap “Favorite” on any title to save it here."
          }
        >
          <Button asChild className="mt-6 rounded-full px-6">
            <Link to="/">Browse the catalog</Link>
          </Button>
        </LibraryEmpty>
      ) : (
        <LibraryGrid items={visible} isLoading={isLoading} onRemove={handleRemove} />
      )}
    </div>
  );
}
