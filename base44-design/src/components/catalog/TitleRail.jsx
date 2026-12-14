import { Link } from "@tanstack/react-router";
import { ArrowRight } from "lucide-react";
import PosterCard from "@/components/catalog/PosterCard";

export default function TitleRail({ title, subtitle, items, href, icon: Icon }) {
  if (!items?.length) return null;

  return (
    <section className="space-y-3">
      <div className="flex items-end justify-between gap-4">
        <div className="flex items-center gap-2">
          {Icon ? <Icon className="h-4 w-4 text-primary" /> : null}
          <div>
            <h2 className="font-heading text-base font-semibold tracking-tight sm:text-lg">
              {title}
            </h2>
            {subtitle ? (
              <p className="text-xs text-muted-foreground">{subtitle}</p>
            ) : null}
          </div>
        </div>
        {href ? (
          <Link
            to={href}
            className="flex shrink-0 items-center gap-1 text-xs font-medium text-muted-foreground transition hover:text-foreground"
          >
            See all
            <ArrowRight className="h-3.5 w-3.5" />
          </Link>
        ) : null}
      </div>

      <div className="no-scrollbar -mx-4 flex snap-x snap-mandatory gap-3 overflow-x-auto px-4 pb-1 sm:-mx-6 sm:px-6 lg:-mx-10 lg:px-10">
        {items.map((item) => (
          <PosterCard key={item.id} title={item} />
        ))}
      </div>
    </section>
  );
}
