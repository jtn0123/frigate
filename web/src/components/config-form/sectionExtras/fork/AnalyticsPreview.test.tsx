import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

import AnalyticsPreview from "../AnalyticsPreview";

const server = vi.hoisted(() => ({
  keys: [] as (string | null)[],
  reply: {} as { data?: unknown; error?: Error },
}));
vi.mock("swr", () => ({
  default: (key: string | null) => {
    server.keys.push(key);
    return key ? server.reply : {};
  },
}));

const open = () => fireEvent.click(screen.getByRole("button"));

beforeEach(() => {
  server.keys = [];
  server.reply = {};
});
afterEach(cleanup);

it("builds the report only once it is opened", () => {
  server.reply = { data: { install: { version: "0.19" } } };
  render(<AnalyticsPreview />);
  expect(server.keys).toEqual([null]);

  open();

  expect(server.keys.at(-1)).toBe("analytics/preview");
  expect(
    JSON.parse(screen.getByTestId("analytics-preview").textContent),
  ).toEqual({ install: { version: "0.19" } });
});

it("says when the report could not be built", () => {
  server.reply = { error: new Error("offline") };
  render(<AnalyticsPreview />);
  open();

  expect(screen.getByText("analyticsPreview.error")).toBeTruthy();
  expect(screen.queryByTestId("analytics-preview")).toBeNull();
});
