import { Check, Circle, ShieldAlert, X } from "lucide-react";

// What the app's password policy asks for, ticked off as the user types. Renders nothing without a policy.
export function PasswordRequirements({ id, rules }) {
  if (!rules.length) return null;
  return (
    <ul id={id} aria-label="Password requirements" className="space-y-1 pt-1 text-xs">
      {rules.map((rule) => (
        <li
          key={rule.code}
          className={`flex items-center gap-2 ${rule.met ? "text-foreground" : rule.exceeded ? "text-destructive" : "text-muted-foreground"}`}
        >
          {rule.met ? (
            <Check className="w-3.5 h-3.5 shrink-0 text-primary" aria-hidden="true" />
          ) : rule.exceeded ? (
            <X className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
          ) : (
            <Circle className="w-3.5 h-3.5 shrink-0" aria-hidden="true" />
          )}
          {rule.label}
          <span className="sr-only">{rule.met ? "(done)" : rule.exceeded ? "(too long)" : "(missing)"}</span>
        </li>
      ))}
    </ul>
  );
}

// The saved password appears in a known data breach. A suggestion only: it never blocks the user.
export function BreachedPasswordNote() {
  return (
    <div role="status" className="mb-4 flex gap-2 p-3 rounded-lg border border-border bg-muted text-sm text-foreground">
      <ShieldAlert className="w-4 h-4 mt-0.5 shrink-0 text-muted-foreground" aria-hidden="true" />
      <span>This password has appeared in a data breach. We recommend changing it to one you don't use anywhere else.</span>
    </div>
  );
}
