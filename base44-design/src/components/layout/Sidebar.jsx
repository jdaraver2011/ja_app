import { Link, useRouterState } from "@tanstack/react-router";
import { Home, Settings, LogIn, LogOut, Heart, PlayCircle } from "lucide-react";
import { SECTIONS } from "@/lib/sections";
import { useAuth } from "@/lib/AuthContext";
import { cn } from "@/lib/utils";

export default function Sidebar() {
  const pathname = useRouterState({ select: (state) => state.location.pathname });
  const { user, isAuthenticated, isLoadingAuth, logout } = useAuth();

  const itemClass = (active) =>
    cn(
      "flex items-center gap-3 rounded-xl px-3 py-2.5 text-sm font-medium transition",
      active
        ? "bg-primary/15 text-foreground shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.35)]"
        : "text-muted-foreground hover:bg-secondary/70 hover:text-foreground",
    );

  return (
    <aside className="fixed inset-y-0 left-0 z-40 hidden w-[248px] flex-col border-r border-border/60 bg-sidebar/80 px-4 py-6 backdrop-blur-xl lg:flex">
      <Link to="/" className="mb-8 flex items-center gap-2 px-2">
        <div className="flex h-9 w-9 items-center justify-center rounded-xl bg-gradient-to-br from-violet-500 via-fuchsia-500 to-indigo-600 font-display text-sm font-extrabold text-white">
          N
        </div>
        <span className="font-display text-xl font-extrabold tracking-tight text-foreground">
          NOVA
        </span>
      </Link>

      <nav className="space-y-1">
        <Link to="/" className={itemClass(pathname === "/")}>
          <Home className="h-4 w-4" />
          Home
        </Link>
        {SECTIONS.map((section) => {
          const Icon = section.icon;
          return (
            <Link
              key={section.key}
              to={section.path}
              className={itemClass(pathname.startsWith(section.path))}
            >
              <Icon className="h-4 w-4" />
              {section.label}
            </Link>
          );
        })}
        <Link to="/favorites" className={itemClass(pathname.startsWith("/favorites"))}>
          <Heart className="h-4 w-4" />
          Favorites
        </Link>
        <Link to="/continue" className={itemClass(pathname.startsWith("/continue"))}>
          <PlayCircle className="h-4 w-4" />
          Continue
        </Link>
      </nav>

      <div className="mt-auto space-y-1 border-t border-border/50 pt-4">
        {user?.role === "admin" ? (
          <Link to="/admin" className={itemClass(pathname.startsWith("/admin"))}>
            <Settings className="h-4 w-4" />
            App Settings
          </Link>
        ) : null}

        {isLoadingAuth ? null : isAuthenticated ? (
          <div className="flex items-center gap-2 rounded-xl px-2 py-2">
            <div className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full bg-primary/20 text-xs font-bold text-primary">
              {(user?.full_name || user?.email || "U").charAt(0).toUpperCase()}
            </div>
            <div className="min-w-0 flex-1">
              <p className="truncate text-xs font-semibold">
                {user?.full_name || "Viewer"}
              </p>
              <p className="truncate text-[10px] text-muted-foreground">
                {user?.email}
              </p>
            </div>
            <button
              type="button"
              onClick={() => logout()}
              className="rounded-lg p-1.5 text-muted-foreground transition hover:bg-secondary hover:text-foreground"
              aria-label="Sign out"
            >
              <LogOut className="h-3.5 w-3.5" />
            </button>
          </div>
        ) : (
          <Link
            to="/login"
            className="flex items-center gap-3 rounded-xl px-3 py-2.5 text-sm font-medium text-muted-foreground transition hover:bg-secondary/70 hover:text-foreground"
          >
            <LogIn className="h-4 w-4" />
            Sign in
          </Link>
        )}
      </div>
    </aside>
  );
}
