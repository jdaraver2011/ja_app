import { Link } from "@tanstack/react-router";
import { X } from "lucide-react";
import { SECTION_MAP } from "@/lib/sections";

const gridClass =
  "grid grid-cols-2 gap-x-3 gap-y-6 sm:grid-cols-3 sm:gap-x-4 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6";

export default function LibraryGrid({ items, isLoading, onRemove }) {
  if (isLoading) {
    return (
      <div className={gridClass}>
        {Array.from({ length: 6 }).map((_, index) => (
          <div key={index} className="aspect-[2/3] animate-pulse rounded-xl bg-secondary" />
        ))}
      </div>
    );
  }

  return (
    <div className={gridClass}>
      {items.map((item) => {
        const section = SECTION_MAP[item.section];
        return (
          <div key={item.id} className="group relative">
            <Link to="/title/$titleId" params={{ titleId: item.title_id }}>
              <div className="relative aspect-[2/3] overflow-hidden rounded-xl border border-white/10 bg-secondary">
                <div
                  className={`absolute inset-0 bg-gradient-to-br ${
                    section?.gradient ?? "from-slate-600 to-slate-900"
                  }`}
                />
                {item.poster_url ? (
                  <img
                    src={item.poster_url}
                    alt=""
                    loading="lazy"
                    className="absolute inset-0 h-full w-full object-cover"
                    onError={(event) => {
                      event.currentTarget.style.display = "none";
                    }}
                  />
                ) : null}
                <div className="absolute inset-0 bg-gradient-to-t from-black/85 to-transparent" />
                <p className="absolute inset-x-0 bottom-0 line-clamp-2 p-2.5 font-heading text-[13px] font-semibold text-white">
                  {item.name}
                </p>
              </div>
              <p className="mt-2 truncate text-xs font-medium text-foreground/90">
                {item.name}
              </p>
              <p className="truncate text-[11px] text-muted-foreground">
                {[item.year, section?.label].filter(Boolean).join(" · ")}
              </p>
            </Link>
            {onRemove ? (
              <button
                type="button"
                onClick={() => onRemove(item)}
                className="absolute right-2 top-2 rounded-full bg-black/70 p-1.5 text-white/80 opacity-0 backdrop-blur transition hover:bg-red-600 hover:text-white group-hover:opacity-100"
                aria-label={`Remove ${item.name}`}
              >
                <X className="h-3.5 w-3.5" />
              </button>
            ) : null}
          </div>
        );
      })}
    </div>
  );
}
