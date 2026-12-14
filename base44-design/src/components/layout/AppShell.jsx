import { useRouterState } from "@tanstack/react-router";
import Sidebar from "@/components/layout/Sidebar";
import CategoryColumn from "@/components/layout/CategoryColumn";
import TopBar from "@/components/layout/TopBar";
import MobileNav from "@/components/layout/MobileNav";
import { LIBRARY_COLUMNS, SECTIONS } from "@/lib/sections";
import { cn } from "@/lib/utils";

export default function AppShell({ children }) {
  const pathname = useRouterState({ select: (state) => state.location.pathname });

  const section = SECTIONS.find((item) => pathname.startsWith(item.path));
  const libraryKey = pathname.startsWith("/favorites")
    ? "favorites"
    : pathname.startsWith("/continue")
      ? "continue"
      : null;
  const nav = section ?? (libraryKey ? LIBRARY_COLUMNS[libraryKey] : null);

  return (
    <div className="min-h-screen bg-background">
      <Sidebar />
      {nav ? <CategoryColumn nav={nav} /> : null}
      <div className={cn("lg:pl-[248px]", nav && "lg:pl-[456px]")}>
        <TopBar />
        <main className="mx-auto w-full max-w-[1600px] px-4 pb-28 pt-4 sm:px-6 lg:px-10 lg:pb-16">
          {children}
        </main>
      </div>
      <MobileNav />
    </div>
  );
}
