import { createFileRoute } from "@tanstack/react-router";
import BrowseScreen from "@/components/browse/BrowseScreen";

export const Route = createFileRoute("/_site/iptv")({
  head: () => ({
    meta: [
      { title: "Live TV — NOVA" },
      { name: "description", content: "Always-on channels for sports, news and more." },
    ],
  }),
  component: () => <BrowseScreen sectionKey="iptv" />,
});
