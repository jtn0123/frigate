import { TZDate } from "react-day-picker";

function zonedDate(timestamp: number, timezone?: string) {
  return timezone
    ? new TZDate(timestamp * 1000, timezone)
    : new Date(timestamp * 1000);
}

// The calendar reads local date fields, while the API expects real instants.
// Only the day displayed in the calendar should be a browser-local date.
export function rangeEndpoint(timestamp: number, timezone?: string) {
  const date = zonedDate(timestamp, timezone);
  const clock = [date.getHours(), date.getMinutes(), date.getSeconds()]
    .map((value) => String(value).padStart(2, "0"))
    .join(":");
  const day = new Date(date.getFullYear(), date.getMonth(), date.getDate(), 12);

  return {
    clock,
    day,
    withDay(selected: Date) {
      const updated = zonedDate(timestamp, timezone);
      updated.setFullYear(
        selected.getFullYear(),
        selected.getMonth(),
        selected.getDate(),
      );
      return updated.getTime() / 1000;
    },
  };
}

/** Interpret a complete clock on the selected day in the displayed zone. */
export function parseTimeInput(
  clock: string,
  timestamp: number,
  isIOS: boolean,
  timezone?: string,
): number | null {
  const match = /^(\d{2}):(\d{2})(?::(\d{2}))?$/.exec(clock);
  if (!match || !Number.isFinite(timestamp)) return null;
  const hour = Number(match[1]);
  const minute = Number(match[2]);
  const second = isIOS ? 0 : Number(match[3] ?? "0");
  if (hour > 23 || minute > 59 || Number(match[3] ?? "0") > 59) return null;
  const date = zonedDate(timestamp, timezone);
  // Preserve which occurrence of a repeated hour the user was editing.
  if (date.getHours() === hour) {
    const delta =
      (minute - date.getMinutes()) * 60 + second - date.getSeconds();
    const candidate = Math.floor(timestamp) + delta;
    const sameHour = zonedDate(candidate, timezone);
    if (sameHour.getHours() === hour && sameHour.getMinutes() === minute) {
      return candidate;
    }
  }
  date.setHours(hour, minute, second, 0);
  // Spring-forward gaps must not silently become a different hour.
  if (date.getHours() !== hour || date.getMinutes() !== minute) return null;
  return date.getTime() / 1000;
}
