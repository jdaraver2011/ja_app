import { Check, Plus } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { useAuth } from "@/lib/AuthContext";
import { useWatchlist, useWatchlistActions } from "@/hooks/useCatalog";
import { cn } from "@/lib/utils";

export default function WatchlistButton({ title, className }) {
  const { isAuthenticated, navigateToLogin } = useAuth();
  const { data: items = [] } = useWatchlist(isAuthenticated);
  const { add, remove } = useWatchlistActions();

  const saved = items.find((item) => item.title_id === title.id);
  const busy = add.isPending || remove.isPending;

  const handleClick = () => {
    if (!isAuthenticated) {
      navigateToLogin();
      return;
    }
    if (saved) {
      remove.mutate(saved.id, {
        onSuccess: () => toast.success(`Removed ${title.name} from favorites`),
      });
    } else {
      add.mutate(title, {
        onSuccess: () => toast.success(`Added ${title.name} to favorites`),
      });
    }
  };

  return (
    <Button
      type="button"
      variant="outline"
      size="lg"
      disabled={busy}
      onClick={handleClick}
      className={cn(
        "h-12 rounded-full border-white/25 bg-white/10 px-6 font-semibold text-white backdrop-blur hover:bg-white/20 hover:text-white",
        className,
      )}
    >
      {saved ? <Check className="mr-2 h-4 w-4" /> : <Plus className="mr-2 h-4 w-4" />}
      {saved ? "Favorited" : "Favorite"}
    </Button>
  );
}
