import { createFileRoute } from "@tanstack/react-router";
import BrowseScreen from "@/components/browse/BrowseScreen";

export const Route = createFileRoute("/_site/music")({
  head: () => ({
    meta: [
      { title: "Music — NOVA" },
      { name: "description", content: "Albums, live concerts, playlists and podcasts." },
    ],
  }),
  component: () => <BrowseScreen sectionKey="music" />,
});
