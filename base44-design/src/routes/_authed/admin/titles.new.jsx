import { createFileRoute } from "@tanstack/react-router";
import TitleForm from "@/components/admin/TitleForm";

export const Route = createFileRoute("/_authed/admin/titles/new")({
  component: NewTitlePage,
});

function NewTitlePage() {
  return <TitleForm />;
}
