import { fireEvent, render, screen } from "@testing-library/react";
import { enUS } from "date-fns/locale";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CalendarRangeFilterButton } from "@/components/filter/CalendarFilterButton";
import { DateRangePicker, type DateRangePickerProps } from "../calendar-range";

const language = vi.hoisted(() => ({ prefix: "" }));

vi.mock("react-i18next", async (importOriginal) => ({
  ...(await importOriginal<typeof import("react-i18next")>()),
  useTranslation: () => ({
    t: (key: string) => language.prefix + key,
  }),
}));
vi.mock("@/hooks/use-date-locale", () => ({ useDateLocale: () => enUS }));
vi.mock("@/hooks/use-date-utils", () => ({
  useFormattedRange: () => "Selected range",
  useTimezone: () => "UTC",
}));
vi.mock("@/hooks/use-user-persistence", () => ({
  useUserPersistence: () => [1],
}));
vi.mock("swr", () => ({ default: () => ({ data: { ui: {} } }) }));

describe("Explore date filters", () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(new Date("2024-03-31T12:00:00Z"));
    vi.stubGlobal("innerWidth", 1200);
    language.prefix = "";
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it("opens February and March on March 31 and applies all of leap February", () => {
    const onUpdate = vi.fn<NonNullable<DateRangePickerProps["onUpdate"]>>();
    render(
      <DateRangePicker
        timezone="Asia/Tokyo"
        showCompare={false}
        onUpdate={onUpdate}
      />,
    );
    expect(screen.getByText("February 2024")).toBeInTheDocument();
    expect(screen.getByText("March 2024")).toBeInTheDocument();
    fireEvent.click(screen.getByText("time.lastMonth"));
    fireEvent.click(screen.getByText("button.apply"));
    const range = onUpdate.mock.lastCall?.[0].range;
    expect(range?.from.getTime()).toBe(Date.parse("2024-02-01T00:00:00+09:00"));
    expect(range?.to?.getTime()).toBe(
      Date.parse("2024-02-29T23:59:59.999+09:00"),
    );
  });

  it("keeps the preset and calendar aligned to the selected week start", () => {
    const onUpdate = vi.fn<NonNullable<DateRangePickerProps["onUpdate"]>>();
    render(
      <DateRangePicker
        timezone="UTC"
        showCompare={false}
        weekStartsOn={1}
        onUpdate={onUpdate}
      />,
    );
    expect(
      screen.getAllByRole("columnheader", { hidden: true })[0],
    ).toHaveAttribute("aria-label", "Monday");
    fireEvent.click(screen.getByText("time.thisWeek"));
    fireEvent.click(screen.getByText("button.apply"));
    expect(onUpdate.mock.lastCall?.[0].range.from.getTime()).toBe(
      Date.parse("2024-03-25T00:00:00Z"),
    );
  });

  it("updates preset labels when the language changes", () => {
    const view = render(<DateRangePicker timezone="UTC" showCompare={false} />);
    expect(screen.getByText("time.yesterday")).toBeInTheDocument();
    language.prefix = "translated-";
    view.rerender(<DateRangePicker timezone="UTC" showCompare={false} />);
    expect(screen.getByText("translated-time.yesterday")).toBeInTheDocument();
  });

  it("opens on the configured month and clears the mobile preset on a custom range", () => {
    vi.stubGlobal("innerWidth", 430);
    vi.setSystemTime(new Date("2024-03-31T18:00:00Z"));
    render(<DateRangePicker timezone="Asia/Tokyo" showCompare={false} />);
    expect(screen.getByText("April 2024")).toBeInTheDocument();
    expect(screen.getByRole("combobox")).toHaveTextContent("time.today");
    fireEvent.click(screen.getByText("15"));
    expect(screen.getByRole("combobox")).toHaveTextContent(
      "dates.selectPreset",
    );
  });

  it("closes the range picker after reset so Apply cannot restore the old dates", () => {
    const updateSelectedRange = vi.fn();
    render(
      <CalendarRangeFilterButton
        range={{
          from: new Date("2024-03-01T00:00:00Z"),
          to: new Date("2024-03-02T23:59:59.999Z"),
        }}
        defaultText="All dates"
        updateSelectedRange={updateSelectedRange}
      />,
    );
    fireEvent.click(screen.getByText("Selected range"));
    fireEvent.click(screen.getByText("button.reset"));
    expect(updateSelectedRange).toHaveBeenCalledWith(undefined);
    expect(screen.queryByText("button.apply")).not.toBeInTheDocument();
  });
});
