import PosterCard from "@/components/catalog/PosterCard";

export default function TitleGrid({ items, emptyLabel }) {
  if (!items?.length) {
    return (
      <div className="rounded-2xl border border-dashed border-border/70 px-6 py-16 text-center text-sm text-muted-foreground">
        {emptyLabel ?? "Nothing here yet."}
      </div>
    );
  }

  return (
    <div className="grid grid-cols-2 gap-x-3 gap-y-6 sm:grid-cols-3 sm:gap-x-4 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6">
      {items.map((item) => (
        <PosterCard key={item.id} title={item} variant="grid" />
      ))}
    </div>
  );
}
