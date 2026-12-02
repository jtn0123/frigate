import { renderHook } from "@testing-library/react";
import axios from "axios";
import type { TFunction } from "i18next";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { HealthProblem } from "@/types/health";
import { useHealthProblems } from "../use-health-problems";

// B59 (upstream #25142): muting and unhiding a browser-side check sends its ID
// in the request body, so path normalization cannot change which check it is

const CHECK_ID = "config:front/../back#detect";

const swr = vi.hoisted(() => ({
  mutedChecks: [] as { id: string; muted_at: number }[],
  mutateMuted: vi.fn(),
}));

vi.mock("swr", () => ({
  default: (key: string) =>
    key === "config"
      ? { data: { cameras: {} } }
      : { data: swr.mutedChecks, mutate: swr.mutateMuted },
}));
vi.mock("axios", () => ({ default: { post: vi.fn(), delete: vi.fn() } }));
vi.mock("sonner", () => ({ toast: { error: vi.fn() } }));
vi.mock("@/hooks/use-date-locale", () => ({ useDateLocale: () => undefined }));
vi.mock("@/hooks/use-date-utils", () => ({ useTimezone: () => "UTC" }));
vi.mock("@/hooks/use-health-checks", () => ({
  useHealthChecks: () => ({ stream: { results: undefined } }),
}));
vi.mock("@/hooks/use-notices", () => ({
  hiddenAt: () => 0,
  useNotices: () => ({
    notices: [],
    hidden: [],
    acknowledge: vi.fn(),
    mute: vi.fn(),
    unhide: vi.fn(),
    mutateHidden: vi.fn(),
  }),
}));
vi.mock("@/utils/configHealth", () => ({
  evaluateConfigHealth: (): HealthProblem[] => [
    { id: CHECK_ID, source: "config", severity: "warning", text: "check" },
  ],
}));
vi.mock("@/utils/streamHealth", () => ({
  streamHealth: () => ({ problems: [] }),
}));

const asT = (fn: unknown) => fn as TFunction;
const t = asT((key: string) => key);

describe("health check actions", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    swr.mutedChecks = [];
  });

  it("mutes a check with its ID in the body", async () => {
    const { result } = renderHook(() => useHealthProblems(t));
    const row = result.current.problems.find((p) => p.id === CHECK_ID);

    row?.onMute?.();

    await vi.waitFor(() => expect(swr.mutateMuted).toHaveBeenCalledOnce());
    expect(axios.post).toHaveBeenCalledWith("notices/mute", { id: CHECK_ID });
  });

  it("unhides a muted check with its ID in the body", async () => {
    swr.mutedChecks = [{ id: CHECK_ID, muted_at: 100 }];
    const { result } = renderHook(() => useHealthProblems(t, true));

    expect(result.current.problems.some((p) => p.id === CHECK_ID)).toBe(false);
    const row = result.current.hidden?.find((p) => p.id === CHECK_ID);
    expect(row?.hidden).toBe("muted");

    row?.onUnhide?.();

    await vi.waitFor(() => expect(swr.mutateMuted).toHaveBeenCalledOnce());
    expect(axios.post).toHaveBeenCalledWith("notices/unhide", {
      id: CHECK_ID,
    });
  });
});
