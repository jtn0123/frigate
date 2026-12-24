import { fireEvent, render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import RuntimeOverrideIndicator from "@/components/indicators/RuntimeOverrideIndicator";
import { TooltipProvider } from "@/components/ui/tooltip";

vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    t: (key: string, options?: { value?: string }) =>
      options?.value ? `${key}=${options.value}` : key,
  }),
}));

it.each([
  [false, "button.off"],
  [true, "button.on"],
  [["objects", "motion"], "objects, motion"],
  [30, "30"],
])("shows the running value %s", async (value, text) => {
  render(
    <TooltipProvider>
      <RuntimeOverrideIndicator runtimeValue={value} />
    </TooltipProvider>,
  );
  fireEvent.focus(screen.getByText("button.overriddenLive"));

  expect(
    (await screen.findAllByText(`button.overriddenLiveValue=${text}`)).length,
  ).toBeGreaterThan(0);
});
