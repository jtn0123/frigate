import { expect, it } from "vitest";
import { lastHours, validExportRange } from "./recording-range";

it.each(["2026-03-08T03:15:00-04:00", "2026-11-01T01:15:00-05:00"])(
  "keeps full elapsed windows at %s",
  (instant) => {
    const before = Date.parse(instant) / 1000;
    expect(lastHours(before)).toEqual({ before, after: before - 3600 });
    expect(lastHours(before, 24)).toEqual({ before, after: before - 86400 });
  },
);

it.each([99, 100, 100.49, NaN, Infinity])(
  "rejects a bad export ending at %s",
  (before) => {
    expect(validExportRange({ after: 100, before })).toBe(false);
  },
);

it("allows a one second export", () => {
  expect(validExportRange({ after: 100.1, before: 100.9 })).toBe(true);
});
