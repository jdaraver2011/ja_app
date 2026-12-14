import { useMemo } from "react";
import TitleRail from "@/components/catalog/TitleRail";
import { sortTitles } from "@/lib/catalog";
import { useTitles } from "@/hooks/useCatalog";

export default function GenreRows({ sectionKey, categories }) {
  const { data: all = [], isLoading } = useTitles();

  const rows = useMemo(() => {
    const sectionItems = all.filter((item) => item.section === sectionKey);
    return categories
      .map((category) => ({
        category,
        items: sortTitles(
          sectionItems.filter((item) => item.categories.includes(category)),
          "trending",
        ),
      }))
      .filter((row) => row.items.length > 0);
  }, [all, sectionKey, categories]);

  if (isLoading) {
    return (
      <div className="space-y-8">
        {[0, 1].map((row) => (
          <div key={row} className="space-y-3">
            <div className="h-5 w-32 animate-pulse rounded-md bg-secondary" />
            <div className="flex gap-3">
              {Array.from({ length: 6 }).map((_, index) => (
                <div
                  key={index}
                  className="aspect-[2/3] w-[130px] shrink-0 animate-pulse rounded-xl bg-secondary"
                />
              ))}
            </div>
          </div>
        ))}
      </div>
    );
  }

  if (rows.length === 0) {
    return (
      <p className="rounded-2xl border border-dashed border-border/70 px-6 py-12 text-center text-sm text-muted-foreground">
        No titles here yet.
      </p>
    );
  }

  return (
    <div className="space-y-8">
      {rows.map((row) => (
        <TitleRail key={row.category} title={row.category} items={row.items} />
      ))}
    </div>
  );
}
