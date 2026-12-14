import { Link } from "@tanstack/react-router";
import { Search, User } from "lucide-react";
import { useAuth } from "@/lib/AuthContext";

export default function TopBar() {
  const { user, isAuthenticated, isLoadingAuth } = useAuth();

  return (
    <header className="sticky top-0 z-30 border-b border-border/40 bg-background/70 backdrop-blur-xl">
      <div className="mx-auto flex w-full max-w-[1600px] items-center gap-3 px-4 py-3 sm:px-6 lg:px-10">
        <Link to="/" className="flex items-center gap-2 lg:hidden">
          <div className="flex h-8 w-8 items-center justify-center rounded-lg bg-gradient-to-br from-violet-500 via-fuchsia-500 to-indigo-600 font-display text-xs font-extrabold text-white">
            N
          </div>
          <span className="font-display text-lg font-extrabold tracking-tight">NOVA</span>
        </Link>

        <Link
          to="/search"
          className="ml-auto flex h-10 min-w-0 flex-1 items-center gap-2 rounded-full border border-border/70 bg-secondary/60 px-4 text-sm text-muted-foreground transition hover:border-primary/40 hover:text-foreground sm:max-w-sm"
        >
          <Search className="h-4 w-4" />
          <span className="truncate">Search movies, shows, artists…</span>
        </Link>

        {isLoadingAuth ? null : isAuthenticated ? (
          <Link
            to="/favorites"
            className="flex h-10 w-10 shrink-0 items-center justify-center rounded-full border border-border/70 bg-secondary/60 text-sm font-bold text-primary transition hover:border-primary/40"
            aria-label="Favorites"
          >
            {(user?.full_name || user?.email || "U").charAt(0).toUpperCase()}
          </Link>
        ) : (
          <Link
            to="/login"
            className="flex shrink-0 items-center gap-1.5 rounded-full bg-primary px-4 py-2 text-sm font-semibold text-primary-foreground transition hover:bg-primary/90"
          >
            <User className="h-3.5 w-3.5" />
            Sign in
          </Link>
        )}
      </div>
    </header>
  );
}
