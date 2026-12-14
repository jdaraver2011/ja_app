import { useMemo, useState } from "react";
import { useNavigate, useSearch } from "@tanstack/react-router";
import CategoryChips from "@/components/catalog/CategoryChips";
import TitleGrid from "@/components/catalog/TitleGrid";
import { SECTION_MAP } from "@/lib/sections";
import { sortTitles } from "@/lib/catalog";
import { useTitles } from "@/hooks/useCatalog";
import { cn } from "@/lib/utils";

const SORTS = [
  { value: "trending", label: "Trending" },
  { value: "newest", label: "Newest" },
  { value: "rating", label: "Top rated" },
  { value: "az", label: "A–Z" },
];

export default function BrowseScreen({ sectionKey, showChips = true }) {
  const section = SECTION_MAP[sectionKey];
  const { data: all = [], isLoading } = useTitles();
  const navigate = useNavigate();
  const search = useSearch({ strict: false });
  const category = search?.category ?? "All";
  const [sort, setSort] = useState("trending");

  const setCategory = (value) =>
    navigate({
      to: section.path,
      search: () => (value === "All" ? {} : { category: value }),
      replace: true,
    });

  const sectionItems = useMemo(
    () => all.filter((item) => item.section === sectionKey),
    [all, sectionKey],
  );

  const categories = useMemo(() => {
    const set = new Set(section.subcategories);
    sectionItems.forEach((item) =>
      item.categories.forEach((entry) => set.add(entry)),
    );
    return Array.from(set);
  }, [sectionItems, section]);

  const items = useMemo(() => {
    const filtered =
      category === "All"
        ? sectionItems
        : sectionItems.filter((item) => item.categories.includes(category));
    return sortTitles(filtered, sort);
  }, [sectionItems, category, sort]);

  return (
    <div className="space-y-6">
      <section
        className={cn(
          "relative overflow-hidden rounded-3xl border border-white/10 bg-gradient-to-br px-5 py-8 sm:px-8 sm:py-10",
          section.gradient,
        )}
      >
        <div className="absolute -right-10 -top-16 h-48 w-48 rounded-full bg-white/10 blur-3xl" />
        <div className="relative flex flex-wrap items-end justify-between gap-4">
          <div>
            <p className="text-[11px] font-semibold uppercase tracking-[0.2em] text-white/70">
              Catalog
            </p>
            <h1 className="mt-1 font-display text-3xl font-extrabold tracking-tight text-white sm:text-4xl">
              {section.label}
            </h1>
            <p className="mt-1 text-sm text-white/75">{section.tagline}</p>
          </div>
          <div className="rounded-xl border border-white/15 bg-black/25 px-3 py-2 text-right backdrop-blur">
            <p className="font-display text-xl font-bold leading-none text-white">
              {sectionItems.length}
            </p>
            <p className="text-[10px] uppercase tracking-wider text-white/60">titles</p>
          </div>
        </div>
      </section>

      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        {showChips ? (
          <CategoryChips categories={categories} value={category} onChange={setCategory} />
        ) : null}
        <select
          value={sort}
          onChange={(event) => setSort(event.target.value)}
          className="ml-auto h-9 shrink-0 rounded-full border border-border/70 bg-secondary/60 px-3 text-xs font-medium text-foreground outline-none focus:border-primary/50"
        >
          {SORTS.map((option) => (
            <option key={option.value} value={option.value}>
              {option.label}
            </option>
          ))}
        </select>
      </div>

      {isLoading ? (
        <div className="grid grid-cols-2 gap-x-3 gap-y-6 sm:grid-cols-3 sm:gap-x-4 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6">
          {Array.from({ length: 12 }).map((_, index) => (
            <div
              key={index}
              className="aspect-[2/3] animate-pulse rounded-xl bg-secondary"
            />
          ))}
        </div>
      ) : (
        <TitleGrid
          items={items}
          emptyLabel={
            category === "All"
              ? "No titles in this section yet."
              : `Nothing in ${category} yet.`
          }
        />
      )}
    </div>
  );
}
