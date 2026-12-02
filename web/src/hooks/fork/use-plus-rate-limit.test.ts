import { renderHook } from "@testing-library/react";
import { AxiosError, AxiosHeaders } from "axios";
import { describe, expect, it, vi } from "vitest";
import {
  formatPlusWait,
  getPlusRetryAfter,
  usePlusRateLimit,
} from "../use-plus-rate-limit";

// B57 (upstream #25075): a Frigate+ request refused by its rate limit tells
// the user how long to wait instead of showing a generic failure

vi.mock("react-i18next", () => ({
  useTranslation: () => ({
    t: (key: string, options?: { duration?: string }) =>
      options?.duration ? `${key} ${options.duration}` : key,
  }),
}));
vi.mock("@/hooks/use-date-locale", () => ({ useDateLocale: () => undefined }));

function plusError(status: number, data: unknown) {
  const config = { headers: new AxiosHeaders() };
  return new AxiosError("failed", "ERR_BAD_RESPONSE", config, null, {
    status,
    statusText: "",
    headers: {},
    config,
    data,
  });
}

describe("getPlusRetryAfter", () => {
  it("ignores errors that are not a rate limit", () => {
    expect(getPlusRetryAfter(new Error("offline"))).toBeUndefined();
    expect(getPlusRetryAfter(plusError(500, {}))).toBeUndefined();
  });

  it("returns the wait when Frigate+ gives one", () => {
    expect(getPlusRetryAfter(plusError(429, { retry_after: 90 }))).toBe(90);
  });

  it("returns null when the wait is missing or not a number", () => {
    expect(getPlusRetryAfter(plusError(429, null))).toBeNull();
    expect(getPlusRetryAfter(plusError(429, { retry_after: "soon" }))).toBe(
      null,
    );
  });
});

describe("formatPlusWait", () => {
  it("keeps days and rounds partial seconds up", () => {
    expect(formatPlusWait(90061)).toBe("1 day, 1 hour, 1 minute, 1 second");
    expect(formatPlusWait(59.2)).toBe("1 minute");
  });
});

describe("usePlusRateLimit", () => {
  it("describes a rate limit and leaves other errors to the caller", () => {
    const { result } = renderHook(() => usePlusRateLimit());
    const { getRateLimitMessage, formatRateLimit } = result.current;

    expect(getRateLimitMessage(new Error("offline"))).toBeUndefined();
    expect(getRateLimitMessage(plusError(429, { retry_after: 3600 }))).toBe(
      "plusRateLimited.retryIn 1 hour",
    );
    expect(getRateLimitMessage(plusError(429, {}))).toBe(
      "plusRateLimited.retryLater",
    );
    expect(formatRateLimit(0)).toBe("plusRateLimited.retryLater");
  });
});
