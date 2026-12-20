import type { TimeRange } from "@/types/timeline";

/** Use elapsed hours even on days when the clocks change. */
export function lastHours(before: number, hours = 1): TimeRange {
  return { after: before - hours * 3600, before };
}

/** Exports send whole seconds, so validate the same interval the API gets. */
export function validExportRange({ after, before }: TimeRange): boolean {
  return (
    Number.isFinite(after) &&
    Number.isFinite(before) &&
    Math.round(before) > Math.round(after)
  );
}
