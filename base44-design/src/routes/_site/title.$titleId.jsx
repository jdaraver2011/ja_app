import { createFileRoute, Link } from "@tanstack/react-router";
import { useEffect, useMemo, useRef } from "react";
import TitleDetail from "@/components/detail/TitleDetail";
import TitleRail from "@/components/catalog/TitleRail";
import { useRecordView, useTitles } from "@/hooks/useCatalog";
import { sortTitles } from "@/lib/catalog";
import { useAuth } from "@/lib/AuthContext";

export const Route = createFileRoute("/_site/title/$titleId")({
  head: () => ({
    meta: [{ title: "Title details — NOVA" }],
  }),
  component: TitlePage,
});

function TitlePage() {
  const { titleId } = Route.useParams();
  const { data: titles = [], isLoading } = useTitles();
  const { isAuthenticated } = useAuth();
  const { mutate: recordView } = useRecordView();
  const recordedId = useRef(null);

  const title = useMemo(
    () => titles.find((item) => item.id === titleId),
    [titles, titleId],
  );

  const related = useMemo(() => {
    if (!title) return [];
    const sameSection = titles.filter(
      (item) => item.section === title.section && item.id !== title.id,
    );
    const shared = sameSection.filter((item) =>
      item.categories.some((category) => title.categories.includes(category)),
    );
    const list = shared.length ? shared : sameSection;
    return sortTitles(list, "rating").slice(0, 12);
  }, [titles, title]);

  useEffect(() => {
    if (!title || !isAuthenticated || recordedId.current === title.id) return;
    recordedId.current = title.id;
    recordView(title);
  }, [title, isAuthenticated, recordView]);

  if (isLoading) {
    return (
      <div className="space-y-6">
        <div className="h-[360px] animate-pulse rounded-3xl bg-secondary" />
        <div className="h-24 animate-pulse rounded-2xl bg-secondary" />
      </div>
    );
  }

  if (!title) {
    return (
      <div className="flex min-h-[50vh] flex-col items-center justify-center rounded-3xl border border-dashed border-border/70 px-6 py-16 text-center">
        <h1 className="font-display text-2xl font-bold tracking-tight">Title not found</h1>
        <p className="mt-2 text-sm text-muted-foreground">
          It may have been removed from the catalog.
        </p>
        <Link to="/" className="mt-6 text-sm font-semibold text-primary hover:underline">
          Back to home
        </Link>
      </div>
    );
  }

  return (
    <div className="space-y-10">
      <TitleDetail title={title} />
      <TitleRail title="More like this" items={related} />
    </div>
  );
}
