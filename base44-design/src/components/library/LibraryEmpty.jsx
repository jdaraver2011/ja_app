export default function LibraryEmpty({ icon: Icon, title, text, children }) {
  return (
    <div className="flex flex-col items-center justify-center rounded-3xl border border-dashed border-border/70 px-6 py-16 text-center">
      <div className="flex h-14 w-14 items-center justify-center rounded-2xl bg-primary/15">
        <Icon className="h-6 w-6 text-primary" />
      </div>
      <p className="mt-4 font-heading text-lg font-semibold">{title}</p>
      <p className="mt-1 max-w-xs text-sm text-muted-foreground">{text}</p>
      {children}
    </div>
  );
}
