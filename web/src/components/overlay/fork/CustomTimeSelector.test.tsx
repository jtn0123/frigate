import { fireEvent, render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import type { ReactNode } from "react";
import { CustomTimeSelector } from "../CustomTimeSelector";

vi.mock("swr", () => ({
  default: () => ({ data: { ui: { timezone: "Asia/Kathmandu" } } }),
}));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/hooks/use-date-utils", () => ({
  use24HourTime: () => true,
  useFormattedTimestamp: (time: number, _: string, zone: string) =>
    `${time} ${zone}`,
}));
vi.mock("@/components/ui/popover", () => {
  const visible = ({ children }: { children: ReactNode }) => <>{children}</>;
  return { Popover: visible, PopoverContent: visible, PopoverTrigger: visible };
});
vi.mock("@/components/ui/select", () => ({ SelectSeparator: () => null }));
vi.mock("../ReviewActivityCalendar", () => ({
  TimezoneAwareCalendar: ({ onSelect }: { onSelect: (day: Date) => void }) => (
    <button onClick={() => onSelect(new Date(2026, 1, 2))}>day</button>
  ),
}));

it("keeps the other endpoint unchanged when editing clocks or calendar days", () => {
  const after = Date.parse("2026-01-31T22:23:45Z") / 1000;
  const before = after + 3 * 86400;
  const setRange = vi.fn();
  render(
    <CustomTimeSelector
      latestTime={before}
      range={{ after, before }}
      setRange={setRange}
      startLabel="Start"
      endLabel="End"
    />,
  );
  expect(screen.getByRole("button", { name: "Start" }).textContent).toBe(
    `${after} Asia/Kathmandu`,
  );
  const start = screen.getByLabelText("Start", { selector: "input" });
  expect((start as HTMLInputElement).value).toBe("04:08:45");
  fireEvent.change(start, { target: { value: "04:18:45" } });
  expect(setRange).toHaveBeenLastCalledWith({ after: after + 600, before });
  fireEvent.change(screen.getByLabelText("End", { selector: "input" }), {
    target: { value: "04:07:45" },
  });
  expect(setRange).toHaveBeenLastCalledWith({ after, before: before - 60 });
  const days = screen.getAllByText("day");
  if (!days[0] || !days[1]) throw new Error("Both calendars must be available");
  fireEvent.click(days[0]);
  expect(setRange).toHaveBeenLastCalledWith({ after: after + 86400, before });
  fireEvent.click(days[1]);
  expect(setRange).toHaveBeenLastCalledWith({ after, before: after + 86400 });
});
