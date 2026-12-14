import { createFileRoute } from "@tanstack/react-router";
import BrowseScreen from "@/components/browse/BrowseScreen";

export const Route = createFileRoute("/_site/movies")({
  head: () => ({
    meta: [
      { title: "Movies — NOVA" },
      { name: "description", content: "Browse the movie catalog by genre." },
    ],
  }),
  component: () => <BrowseScreen sectionKey="movie" showChips={false} />,
});
