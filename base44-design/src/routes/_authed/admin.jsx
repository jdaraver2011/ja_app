import { createFileRoute, Link, Outlet, useRouterState } from "@tanstack/react-router";
import { LayoutDashboard, ListVideo, PlusCircle, ShieldAlert } from "lucide-react";
import { cn } from "@/lib/utils";

export const Route = createFileRoute("/_authed/admin")({
  head: () => ({
    meta: [{ title: "App Settings — NOVA" }],
  }),
  component: AdminLayout,
});

const tabs = [
  { label: "Overview", path: "/admin", icon: LayoutDashboard, exact: true },
  { label: "Titles", path: "/admin/titles", icon: ListVideo },
  { label: "New title", path: "/admin/titles/new", icon: PlusCircle },
];

function AdminLayout() {
  const { user } = Route.useRouteContext();
  const pathname = useRouterState({ select: (state) => state.location.pathname });

  if (user?.role !== "admin") {
    return (
      <div className="flex flex-col items-center justify-center rounded-3xl border border-dashed border-border/70 px-6 py-20 text-center">
        <div className="flex h-14 w-14 items-center justify-center rounded-2xl bg-destructive/15">
          <ShieldAlert className="h-6 w-6 text-destructive" />
        </div>
        <h1 className="mt-4 font-display text-xl font-bold">Admins only</h1>
        <p className="mt-1 max-w-sm text-sm text-muted-foreground">
          Only the app owner can open app settings.
        </p>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <div>
        <h1 className="font-display text-2xl font-extrabold tracking-tight sm:text-3xl">
          App Settings
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          Everything that powers your app: the catalog, what's published and what's featured.
        </p>
      </div>

      <div className="no-scrollbar -mx-4 flex gap-2 overflow-x-auto px-4 sm:mx-0 sm:px-0">
        {tabs.map((tab) => {
          const Icon = tab.icon;
          const active = tab.exact ? pathname === tab.path : pathname.startsWith(tab.path);
          return (
            <Link
              key={tab.path}
              to={tab.path}
              className={cn(
                "flex shrink-0 items-center gap-2 rounded-full border px-3.5 py-2 text-xs font-medium transition",
                active
                  ? "border-primary/60 bg-primary/15 text-foreground"
                  : "border-border/70 text-muted-foreground hover:text-foreground",
              )}
            >
              <Icon className="h-3.5 w-3.5" />
              {tab.label}
            </Link>
          );
        })}
      </div>

      <Outlet />
    </div>
  );
}
