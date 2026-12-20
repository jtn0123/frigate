import { renderHook } from "@testing-library/react";
import { beforeEach, expect, it, vi } from "vitest";
import { useHardwareHealth } from "../use-hardware-health";

const fixture = vi.hoisted(() => ({
  responses: new Map<string, { data?: unknown; error?: Error }>(),
  live: undefined as unknown,
}));

vi.mock("swr", () => ({
  default: (key: string) => fixture.responses.get(key) ?? {},
}));
vi.mock("@/api/fork/client", () => ({
  useApi: () => fixture.responses.get("stats") ?? {},
}));
vi.mock("@/api/ws", () => ({ useFrigateStats: () => fixture.live }));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("@/utils/health", () => ({
  cameraConnectionCells: () => [],
  detectionRows: ({ probeFailed }: { probeFailed: boolean }) => [probeFailed],
  enrichmentRows: () => [],
  hwaccelRows: ({ hwaccelFailed }: { hwaccelFailed: boolean }) => [
    hwaccelFailed,
  ],
  isStartupWindow: () => false,
}));

beforeEach(() => {
  fixture.responses.clear();
  fixture.live = undefined;
  for (const key of ["config", "stats", "hardware/probe", "hardware/hwaccel"]) {
    fixture.responses.set(key, { data: {} });
  }
});

it.each(["hardware/probe", "hardware/hwaccel", "stats"])(
  "waits for %s before evaluating hardware",
  (key) => {
    fixture.responses.delete(key);
    const { result, rerender } = renderHook(useHardwareHealth);
    expect(result.current.rows).toBeUndefined();
    fixture.responses.set(key, { data: {} });
    rerender();
    expect(result.current.rows?.detection).toEqual([false]);
    expect(result.current.statsLoaded).toBe(true);
  },
);

it("uses live stats while the initial HTTP request is pending", () => {
  fixture.responses.delete("stats");
  fixture.live = {};
  expect(renderHook(useHardwareHealth).result.current.rows).toBeDefined();
});

it("lets failed probes report their fallback without claiming camera health", () => {
  for (const key of ["hardware/probe", "hardware/hwaccel", "stats"]) {
    fixture.responses.set(key, { error: new Error("offline") });
  }
  const { result } = renderHook(useHardwareHealth);
  expect(result.current.rows?.detection).toEqual([true]);
  expect(result.current.rows?.hwaccel).toEqual([true]);
  expect(result.current.statsLoaded).toBe(false);
});
