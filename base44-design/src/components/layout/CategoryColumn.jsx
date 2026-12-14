import { Link, useRouterState, useSearch } from "@tanstack/react-router";
import { cn } from "@/lib/utils";

export default function CategoryColumn({ nav }) {
  const search = useSearch({ strict: false });
  const pathname = useRouterState({ select: (state) => state.location.pathname });
  const param = nav.param ?? "category";
  const active = search?.[param] ?? null;

  const blocks = nav.column ?? [
    { items: [{ label: "All titles", value: null }] },
    { items: nav.subcategories.map((label) => ({ label })) },
  ];

  const itemClass = (isActive) =>
    cn(
      "block truncate rounded-lg px-3 py-2 text-[13px] font-medium transition",
      isActive
        ? "bg-primary/15 text-foreground shadow-[inset_0_0_0_1px_hsl(var(--primary)/0.35)]"
        : "text-muted-foreground hover:bg-secondary/70 hover:text-foreground",
    );

  const renderBlock = (block, index) => (
    <div key={block.label ?? `block-${index}`} className="space-y-0.5">
      {block.label ? (
        <p className="px-3 pb-1 text-[10px] font-semibold uppercase tracking-[0.18em] text-muted-foreground/60">
          {block.label}
        </p>
      ) : null}

      {block.items.map((item) => {
        if (item.to) {
          return (
            <Link
              key={item.label}
              to={item.to}
              className={itemClass(pathname.startsWith(item.to))}
            >
              {item.label}
            </Link>
          );
        }

        const isAll = item.value === null;
        const value = item.value ?? item.label;
        const isActive = isAll
          ? active === null && pathname === nav.path
          : active === value;
        return (
          <Link
            key={item.label}
            to={nav.path}
            search={() => (isAll ? {} : { [param]: value })}
            className={itemClass(isActive)}
          >
            {item.label}
          </Link>
        );
      })}
    </div>
  );

  const pinnedIndex = blocks.findIndex((block) => block.pinned);
  const topBlocks = pinnedIndex === -1 ? [] : blocks.slice(0, pinnedIndex);
  const pinnedBlock = pinnedIndex === -1 ? null : blocks[pinnedIndex];
  const scrollingBlocks = pinnedIndex === -1 ? blocks : blocks.slice(pinnedIndex + 1);

  return (
    <aside className="fixed inset-y-0 left-[248px] z-30 hidden w-[208px] flex-col border-r border-border/60 bg-sidebar/60 px-3 py-6 backdrop-blur-xl lg:flex">
      <div className="px-3 pb-3">
        <p className="truncate text-[10px] font-semibold uppercase tracking-[0.2em] text-muted-foreground">
          {nav.label}
        </p>
        <p className="mt-0.5 text-xs text-muted-foreground/70">
          {nav.subtitle ?? "Categories"}
        </p>
      </div>

      <nav className="flex min-h-0 flex-1 flex-col gap-3 overflow-hidden pb-2">
        {topBlocks.map(renderBlock)}
        {pinnedBlock ? renderBlock(pinnedBlock, pinnedIndex) : null}

        <div className="no-scrollbar min-h-0 flex-1 space-y-3 overflow-y-auto">
          {scrollingBlocks.map((block, index) =>
            renderBlock(block, index + pinnedIndex + 1),
          )}
        </div>
      </nav>
    </aside>
  );
}
