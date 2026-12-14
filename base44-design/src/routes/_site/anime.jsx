  import { createFileRoute } from "@tanstack/react-router";
import BrowseScreen from "@/components/browse/BrowseScreen";

export const Route = createFileRoute("/_site/anime")({
  head: () => ({
    meta: [
      { title: "Anime — NOVA" },
      { name: "description", content: "Browse anime by genre and season." },
    ],
  }),
  component: () => <BrowseScreen sectionKey="anime" />,
});
