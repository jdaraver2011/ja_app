import { Link } from "@tanstack/react-router";
import { Star, Radio } from "lucide-react";
import { cn } from "@/lib/utils";

export default function PosterCard({ title, variant = "rail", className }) {
  const isLive = title.section === "iptv" || title.live;

  return (
    <Link
      to="/title/$titleId"
      params={{ titleId: title.id }}
      className={cn(
        "group block",
        variant === "grid"
          ? "w-full"
          : "w-[132px] shrink-0 snap-start sm:w-[156px] lg:w-[172px]",
        className,
      )}
    >
      <div className="relative aspect-[2/3] overflow-hidden rounded-xl border border-white/10 bg-secondary shadow-lg shadow-black/40 transition duration-300 group-hover:border-primary/50 group-hover:shadow-primary/20">
        <div className={cn("absolute inset-0 bg-gradient-to-br", title.gradient)} />
        {title.poster ? (
          <img
            src={title.poster}
            alt=""
            loading="lazy"
            className="absolute inset-0 h-full w-full object-cover opacity-90 transition duration-500 group-hover:scale-105 group-hover:opacity-100"
            onError={(event) => {
              event.currentTarget.style.display = "none";
            }}
          />
        ) : null}
        <div className="absolute inset-0 bg-gradient-to-t from-black/85 via-black/5 to-transparent" />

        {title.rating ? (
          <div className="absolute left-2 top-2 flex items-center gap-1 rounded-md bg-black/65 px-1.5 py-0.5 text-[11px] font-semibold text-white backdrop-blur">
            <Star className="h-3 w-3 fill-amber-400 text-amber-400" />
            {title.rating.toFixed(1)}
          </div>
        ) : null}

        {isLive ? (
          <div className="absolute right-2 top-2 flex items-center gap-1 rounded-md bg-red-600/90 px-1.5 py-0.5 text-[10px] font-bold uppercase tracking-wide text-white">
            <Radio className="h-3 w-3" />
            Live
          </div>
        ) : null}

        <div className="absolute inset-x-0 bottom-0 p-2.5">
          <p className="line-clamp-2 font-heading text-[13px] font-semibold leading-tight text-white drop-shadow">
            {title.name}
          </p>
        </div>
      </div>

      <div className="mt-2 space-y-0.5">
        <p className="truncate text-xs font-medium text-foreground/90">{title.name}</p>
        <p className="truncate text-[11px] text-muted-foreground">
          {[title.year, (title.categories || [])[0]].filter(Boolean).join(" · ")}
        </p>
      </div>
    </Link>
  );
}
