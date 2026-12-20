import { describe, expect, it } from "vitest";
import { parseTimeInput, rangeEndpoint } from "./time-input";

describe("time input parsing", () => {
  it.each([
    "",
    "09",
    "09:",
    "09:1",
    "09:18:",
    "24:00",
    "09:60",
    "09:18:60",
    "-1:00",
    "NaN:00",
    "09:18suffix",
  ])("rejects incomplete or invalid clocks: %s", (clock) => {
    expect(parseTimeInput(clock, 1234, false)).toBeNull();
  });
  it.each([NaN, Infinity, -Infinity, 1e20])(
    "rejects an invalid starting timestamp: %s",
    (timestamp) => {
      expect(parseTimeInput("09:18", timestamp, false)).toBeNull();
    },
  );
  it.each([false, true])(
    "accepts midnight and the last minute of the selected date (iOS: %s)",
    (ios) => {
      const timestamp = new Date(2026, 8, 12, 12).getTime() / 1000;
      expect(parseTimeInput("00:00", timestamp, ios)).toBe(
        new Date(2026, 8, 12).getTime() / 1000,
      );
      expect(parseTimeInput("23:59:59", timestamp, ios)).toBe(
        new Date(2026, 8, 12, 23, 59, ios ? 0 : 59).getTime() / 1000,
      );
    },
  );
});

describe("recording time zones", () => {
  it("edits the displayed day across midnight without changing the clock", () => {
    const time = Date.parse("2026-01-31T22:23:45Z") / 1000;
    const endpoint = rangeEndpoint(time, "Asia/Kathmandu");
    expect(endpoint.clock).toBe("04:08:45");
    expect(endpoint.day).toEqual(new Date(2026, 1, 1, 12));
    expect(endpoint.withDay(new Date(2026, 1, 3))).toBe(time + 2 * 86400);
    expect(parseTimeInput("00:10", time, false, "Asia/Kathmandu")).toBe(
      Date.parse("2026-01-31T18:25:00Z") / 1000,
    );
  });

  it("uses the offset on the chosen date across daylight saving", () => {
    const zone = "America/New_York";
    const time = Date.parse("2026-03-07T14:10:23Z") / 1000;
    const start = rangeEndpoint(time, zone);
    expect(start.clock).toBe("09:10:23");
    const next = start.withDay(new Date(2026, 2, 8));
    expect(next).toBe(time + 23 * 3600);
    expect(parseTimeInput("02:15", next, false, zone)).toBeNull();
    expect(parseTimeInput("01:15", next, false, zone)).toBe(
      Date.parse("2026-03-08T06:15:00Z") / 1000,
    );
  });

  it.each(["05", "06"])("keeps the selected occurrence at %s UTC", (hour) => {
    const time = Date.parse(`2026-11-01T${hour}:30:01Z`) / 1000;
    expect(parseTimeInput("01:31:01", time, false, "America/New_York")).toBe(
      time + 60,
    );
  });

  it("honors a zero UTC offset and the browser fallback", () => {
    expect(rangeEndpoint(0, "UTC").clock).toBe("00:00:00");
    expect(parseTimeInput("12:34:56", 0, true, "UTC")).toBe(45240);
    const local = new Date(2026, 6, 10, 23, 40, 11);
    expect(rangeEndpoint(local.getTime() / 1000).clock).toBe("23:40:11");
  });
});
