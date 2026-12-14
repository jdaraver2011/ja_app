import { createFileRoute, Link } from "@tanstack/react-router";
import TitleForm from "@/components/admin/TitleForm";
import { useAdminTitles } from "@/hooks/useCatalog";

export const Route = createFileRoute("/_authed/admin/titles/$titleId")({
  component: EditTitlePage,
});

function EditTitlePage() {
  const { titleId } = Route.useParams();
  const { data: titles = [], isLoading } = useAdminTitles();
  const title = titles.find((item) => item.id === titleId);

  if (isLoading) {
    return <div className="h-96 animate-pulse rounded-2xl bg-secondary" />;
  }

  if (!title) {
    return (
      <div className="rounded-2xl border border-dashed border-border/70 px-6 py-16 text-center">
        <p className="text-sm text-muted-foreground">That title no longer exists.</p>
        <Link to="/admin/titles" className="mt-4 inline-block text-sm font-semibold text-primary">
          Back to titles
        </Link>
      </div>
    );
  }

  return <TitleForm titleId={title.id} initial={title} />;
}
