import { useState } from "react";
import { Input } from "@/components/ui/input";

type Props = {
  label: string;
  value: number;
  min: number;
  max: number;
  onChange: (value: number) => void;
};

export function FilterBoundInput({
  label,
  value,
  min,
  max,
  onChange,
}: Readonly<Props>) {
  // Keep incomplete edits local so they never reach the slider or search URL.
  const [draft, setDraft] = useState<string>();
  const valid = (text: string) =>
    /^\d+(?:\.\d+)?$/.test(text) && Number(text) >= min && Number(text) <= max;
  return (
    <Input
      className="aria-invalid:border-danger w-14 text-center"
      inputMode="decimal"
      aria-label={label}
      aria-invalid={draft !== undefined && !valid(draft)}
      value={draft ?? value}
      onBlur={() => setDraft(undefined)}
      onChange={(e) => {
        const text = e.target.value;
        setDraft(text);
        if (valid(text)) onChange(Number(text));
      }}
    />
  );
}
