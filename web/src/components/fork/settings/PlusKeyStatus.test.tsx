import { render, screen } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import locale from "../../../../public/locales/en/fork.json";
import PlusKeyStatus from "./PlusKeyStatus";

vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    t: (key: string) =>
      locale.plusKeyStatus[
        key.split(".")[1] as keyof typeof locale.plusKeyStatus
      ],
  }),
  Trans: () => "Setup instructions",
}));

it("reports local key configuration and shows setup help only for a missing or malformed key", () => {
  const { rerender } = render(<PlusKeyStatus configured />);
  expect(screen.getByText("API key configured")).toBeVisible();
  expect(screen.queryByTestId("plus-key-help")).toBeNull();
  rerender(<PlusKeyStatus configured={false} />);
  expect(screen.getByText("No usable API key configured")).toBeVisible();
  expect(screen.getByTestId("plus-key-help")).toBeVisible();
});
