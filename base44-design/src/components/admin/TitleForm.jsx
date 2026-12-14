import { useState } from "react";
import { useNavigate } from "@tanstack/react-router";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { Loader2, Plus, Upload, X } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { base44 } from "@/api/base44Client";
import { SECTIONS, SECTION_MAP } from "@/lib/sections";
import { cn } from "@/lib/utils";

const EMPTY_FORM = {
  name: "",
  section: "movie",
  categories: [],
  synopsis: "",
  poster_url: "",
  backdrop_url: "",
  year: "",
  rating: "",
  runtime: "",
  seasons: "",
  episodes: "",
  artist: "",
  maturity: "",
  watch_url: "",
  trailer_url: "",
  is_live: false,
  featured: false,
  trending: false,
  status: "published",
};

function fromTitle(title) {
  if (!title) return EMPTY_FORM;
  return {
    name: title.name ?? "",
    section: title.section ?? "movie",
    categories: title.categories ?? [],
    synopsis: title.synopsis ?? "",
    poster_url: title.poster ?? "",
    backdrop_url: title.backdrop ?? "",
    year: title.year ?? "",
    rating: title.rating || "",
    runtime: title.runtime ?? "",
    seasons: title.seasons ?? "",
    episodes: title.episodes ?? "",
    artist: title.artist ?? "",
    maturity: title.maturity ?? "",
    watch_url: title.watchUrl ?? "",
    trailer_url: title.trailerUrl ?? "",
    is_live: title.live,
    featured: title.featured,
    trending: title.trending,
    status: title.status ?? "published",
  };
}

const toNumber = (value) =>
  value === "" || value === null || value === undefined ? null : Number(value);

export default function TitleForm({ titleId, initial }) {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [form, setForm] = useState(() => fromTitle(initial));
  const [customCategory, setCustomCategory] = useState("");
  const isEdit = Boolean(titleId);

  const section = SECTION_MAP[form.section] ?? SECTIONS[0];
  const categoryOptions = Array.from(
    new Set([...section.subcategories, ...form.categories]),
  );

  const set = (key, value) => setForm((current) => ({ ...current, [key]: value }));

  const toggleCategory = (category) =>
    setForm((current) => ({
      ...current,
      categories: current.categories.includes(category)
        ? current.categories.filter((entry) => entry !== category)
        : [...current.categories, category],
    }));

  const addCustomCategory = () => {
    const value = customCategory.trim();
    if (!value) return;
    if (!form.categories.includes(value)) toggleCategory(value);
    setCustomCategory("");
  };

  const save = useMutation({
    mutationFn: (payload) =>
      isEdit
        ? base44.entities.Title.update(titleId, payload)
        : base44.entities.Title.create(payload),
    onSuccess: async () => {
      await queryClient.invalidateQueries({ queryKey: ["admin-titles"] });
      await queryClient.invalidateQueries({ queryKey: ["titles"] });
      toast.success(isEdit ? "Title updated" : "Title added to the catalog");
      navigate({ to: "/admin/titles" });
    },
    onError: (error) => toast.error(error?.message ?? "Could not save the title"),
  });

  const handleSubmit = (event) => {
    event.preventDefault();
    if (!form.name.trim()) {
      toast.error("Give the title a name first");
      return;
    }
    save.mutate({
      name: form.name.trim(),
      section: form.section,
      categories: form.categories,
      synopsis: form.synopsis.trim(),
      poster_url: form.poster_url.trim(),
      backdrop_url: form.backdrop_url.trim(),
      year: toNumber(form.year),
      rating: toNumber(form.rating),
      runtime: toNumber(form.runtime),
      seasons: toNumber(form.seasons),
      episodes: toNumber(form.episodes),
      artist: form.artist.trim(),
      maturity: form.maturity.trim(),
      watch_url: form.watch_url.trim(),
      trailer_url: form.trailer_url.trim(),
      is_live: form.is_live,
      featured: form.featured,
      trending: form.trending,
      status: form.status,
    });
  };

  return (
    <form onSubmit={handleSubmit} className="space-y-6">
      <section className="space-y-4 rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">Basics</h2>

        <Field label="Title name">
          <input
            value={form.name}
            onChange={(event) => set("name", event.target.value)}
            placeholder="e.g. Deep Orbit"
            className={inputClass}
          />
        </Field>

        <div className="grid gap-4 sm:grid-cols-2">
          <Field label="Section">
            <select
              value={form.section}
              onChange={(event) => {
                set("section", event.target.value);
                set("categories", []);
              }}
              className={inputClass}
            >
              {SECTIONS.map((entry) => (
                <option key={entry.key} value={entry.key}>
                  {entry.label}
                </option>
              ))}
            </select>
          </Field>

          <Field label="Status">
            <select
              value={form.status}
              onChange={(event) => set("status", event.target.value)}
              className={inputClass}
            >
              <option value="published">Published</option>
              <option value="draft">Draft (hidden)</option>
            </select>
          </Field>
        </div>

        <Field label="Sub categories">
          <div className="flex flex-wrap gap-2">
            {categoryOptions.map((category) => {
              const active = form.categories.includes(category);
              return (
                <button
                  key={category}
                  type="button"
                  onClick={() => toggleCategory(category)}
                  className={cn(
                    "rounded-full border px-3 py-1.5 text-xs font-medium transition",
                    active
                      ? "border-primary/60 bg-primary/15 text-foreground"
                      : "border-border/70 text-muted-foreground hover:text-foreground",
                  )}
                >
                  {category}
                </button>
              );
            })}
          </div>
          <div className="mt-2 flex gap-2">
            <input
              value={customCategory}
              onChange={(event) => setCustomCategory(event.target.value)}
              onKeyDown={(event) => {
                if (event.key === "Enter") {
                  event.preventDefault();
                  addCustomCategory();
                }
              }}
              placeholder="Add your own category"
              className={cn(inputClass, "h-9 text-xs")}
            />
            <Button
              type="button"
              variant="outline"
              onClick={addCustomCategory}
              className="h-9 shrink-0 rounded-full px-3"
            >
              <Plus className="h-3.5 w-3.5" />
            </Button>
          </div>
        </Field>

        <Field label="Synopsis">
          <textarea
            value={form.synopsis}
            onChange={(event) => set("synopsis", event.target.value)}
            rows={4}
            placeholder="A short description shown on the title page"
            className={cn(inputClass, "h-auto py-2.5")}
          />
        </Field>
      </section>

      <section className="space-y-4 rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">Artwork</h2>
        <div className="grid gap-4 sm:grid-cols-2">
          <ImageField
            label="Poster (2:3)"
            value={form.poster_url}
            onChange={(value) => set("poster_url", value)}
          />
          <ImageField
            label="Backdrop (wide)"
            value={form.backdrop_url}
            onChange={(value) => set("backdrop_url", value)}
          />
        </div>
      </section>

      <section className="space-y-4 rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">Details</h2>
        <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          <Field label="Year">
            <input
              type="number"
              value={form.year}
              onChange={(event) => set("year", event.target.value)}
              placeholder="2025"
              className={inputClass}
            />
          </Field>
          <Field label="Rating (0–10)">
            <input
              type="number"
              step="0.1"
              value={form.rating}
              onChange={(event) => set("rating", event.target.value)}
              placeholder="8.4"
              className={inputClass}
            />
          </Field>
          <Field label="Maturity rating">
            <input
              value={form.maturity}
              onChange={(event) => set("maturity", event.target.value)}
              placeholder="PG-13"
              className={inputClass}
            />
          </Field>
          <Field label="Runtime (minutes)">
            <input
              type="number"
              value={form.runtime}
              onChange={(event) => set("runtime", event.target.value)}
              placeholder="120"
              className={inputClass}
            />
          </Field>
          <Field label="Seasons">
            <input
              type="number"
              value={form.seasons}
              onChange={(event) => set("seasons", event.target.value)}
              placeholder="2"
              className={inputClass}
            />
          </Field>
          <Field label="Episodes">
            <input
              type="number"
              value={form.episodes}
              onChange={(event) => set("episodes", event.target.value)}
              placeholder="24"
              className={inputClass}
            />
          </Field>
          <Field label="Artist (music)">
            <input
              value={form.artist}
              onChange={(event) => set("artist", event.target.value)}
              placeholder="Artist or label"
              className={inputClass}
            />
          </Field>
        </div>
      </section>

      <section className="space-y-4 rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">Playback</h2>
        <Field label="Watch link">
          <input
            value={form.watch_url}
            onChange={(event) => set("watch_url", event.target.value)}
            placeholder="https://…"
            className={inputClass}
          />
        </Field>
        <Field label="Trailer link">
          <input
            value={form.trailer_url}
            onChange={(event) => set("trailer_url", event.target.value)}
            placeholder="https://…"
            className={inputClass}
          />
        </Field>
      </section>

      <section className="space-y-3 rounded-2xl border border-border/60 bg-card/60 p-5">
        <h2 className="font-heading text-sm font-semibold tracking-tight">Placement</h2>
        <Toggle
          label="Live channel"
          hint="Shows a live badge on the card"
          checked={form.is_live}
          onChange={(value) => set("is_live", value)}
        />
        <Toggle
          label="Featured on home"
          hint="Becomes the big spotlight at the top of the home screen"
          checked={form.featured}
          onChange={(value) => set("featured", value)}
        />
        <Toggle
          label="Trending"
          hint="Appears in the Trending now row"
          checked={form.trending}
          onChange={(value) => set("trending", value)}
        />
      </section>

      <div className="flex flex-wrap items-center gap-3">
        <Button
          type="submit"
          disabled={save.isPending}
          className="h-11 rounded-full px-6 font-semibold"
        >
          {save.isPending ? <Loader2 className="mr-2 h-4 w-4 animate-spin" /> : null}
          {isEdit ? "Save changes" : "Add to catalog"}
        </Button>
        <Button
          type="button"
          variant="ghost"
          onClick={() => navigate({ to: "/admin/titles" })}
          className="h-11 rounded-full px-5"
        >
          Cancel
        </Button>
      </div>
    </form>
  );
}

const inputClass =
  "h-10 w-full rounded-xl border border-border/70 bg-secondary/60 px-3 text-sm text-foreground outline-none transition placeholder:text-muted-foreground focus:border-primary/50";

function Field({ label, children }) {
  return (
    <label className="block">
      <span className="mb-1.5 block text-[11px] font-semibold uppercase tracking-wide text-muted-foreground">
        {label}
      </span>
      {children}
    </label>
  );
}

function Toggle({ label, hint, checked, onChange }) {
  return (
    <button
      type="button"
      onClick={() => onChange(!checked)}
      className="flex w-full items-center justify-between gap-4 rounded-xl border border-border/60 px-3.5 py-2.5 text-left transition hover:border-primary/40"
    >
      <span>
        <span className="block text-sm font-medium">{label}</span>
        <span className="block text-[11px] text-muted-foreground">{hint}</span>
      </span>
      <span
        className={cn(
          "relative h-6 w-11 shrink-0 rounded-full transition",
          checked ? "bg-primary" : "bg-secondary",
        )}
      >
        <span
          className={cn(
            "absolute top-0.5 h-5 w-5 rounded-full bg-white transition",
            checked ? "left-[22px]" : "left-0.5",
          )}
        />
      </span>
    </button>
  );
}

function ImageField({ label, value, onChange }) {
  const [uploading, setUploading] = useState(false);

  const handleFile = async (event) => {
    const file = event.target.files?.[0];
    if (!file) return;
    setUploading(true);
    try {
      const { file_url } = await base44.integrations.Core.UploadPublicFile({ file });
      onChange(file_url);
      toast.success("Image uploaded");
    } catch (error) {
      toast.error(error?.message ?? "Upload failed");
    } finally {
      setUploading(false);
      event.target.value = "";
    }
  };

  return (
    <div>
      <span className="mb-1.5 block text-[11px] font-semibold uppercase tracking-wide text-muted-foreground">
        {label}
      </span>
      <div className="flex gap-3">
        <div className="relative h-24 w-16 shrink-0 overflow-hidden rounded-lg border border-border/60 bg-secondary">
          {value ? (
            <img
              src={value}
              alt=""
              className="h-full w-full object-cover"
              onError={(event) => {
                event.currentTarget.style.display = "none";
              }}
            />
          ) : null}
        </div>
        <div className="min-w-0 flex-1 space-y-2">
          <input
            value={value}
            onChange={(event) => onChange(event.target.value)}
            placeholder="Paste an image URL"
            className={inputClass}
          />
          <div className="flex items-center gap-2">
            <Button
              asChild
              type="button"
              variant="outline"
              size="sm"
              className="h-8 rounded-full px-3 text-xs"
            >
              <label className="cursor-pointer">
                {uploading ? (
                  <Loader2 className="mr-1.5 h-3 w-3 animate-spin" />
                ) : (
                  <Upload className="mr-1.5 h-3 w-3" />
                )}
                Upload
                <input
                  type="file"
                  accept="image/*"
                  onChange={handleFile}
                  className="hidden"
                />
              </label>
            </Button>
            {value ? (
              <button
                type="button"
                onClick={() => onChange("")}
                className="flex items-center gap-1 text-[11px] text-muted-foreground hover:text-foreground"
              >
                <X className="h-3 w-3" />
                Clear
              </button>
            ) : null}
          </div>
        </div>
      </div>
    </div>
  );
}
