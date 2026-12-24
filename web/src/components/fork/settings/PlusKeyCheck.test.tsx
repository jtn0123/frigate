import { fireEvent, render, screen } from "@testing-library/react";
import axios from "axios";
import { beforeEach, describe, expect, it, vi } from "vitest";
import PlusKeyCheck from "./PlusKeyCheck";

const role = vi.hoisted(() => ({ admin: true }));

vi.mock("axios");
vi.mock("@/hooks/use-is-admin", () => ({ useIsAdmin: () => role.admin }));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: (key: string) => key.split(".").pop() }),
}));

describe("PlusKeyCheck", () => {
  beforeEach(() => {
    role.admin = true;
    vi.mocked(axios.post).mockReset();
  });

  it.each([
    ["valid", "serverValid"],
    ["invalid", "serverInvalid"],
    ["not_set", "serverInvalid"],
    ["unreachable", "serverUnreachable"],
  ])("reports a %s key", async (status, label) => {
    vi.mocked(axios.post).mockResolvedValue({ data: { status } });
    render(<PlusKeyCheck />);
    fireEvent.click(screen.getByRole("button", { name: "validate" }));

    expect(await screen.findByText(label)).toBeVisible();
    expect(axios.post).toHaveBeenCalledWith("plus/validate");
  });

  it("does not call a key invalid when the request itself fails", async () => {
    vi.mocked(axios.post).mockRejectedValue(new Error("offline"));
    render(<PlusKeyCheck />);
    fireEvent.click(screen.getByRole("button", { name: "validate" }));

    expect(await screen.findByText("serverUnreachable")).toBeVisible();
  });

  it("is hidden from viewers", () => {
    role.admin = false;
    const { container } = render(<PlusKeyCheck />);

    expect(container).toBeEmptyDOMElement();
  });
});
