import { createFileRoute } from "@tanstack/react-router";
import BrowseScreen from "@/components/browse/BrowseScreen";

export const Route = createFileRoute("/_site/tv")({
  head: () => ({
    meta: [
      { title: "TV Shows — NOVA" },
      { name: "description", content: "Browse series, miniseries and reality shows." },
    ],
  }),
  component: () => <BrowseScreen sectionKey="tv" />,
});
