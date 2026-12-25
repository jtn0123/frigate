import type { TFunction } from "i18next";
import { expect, it } from "vitest";

import { resolveConfigTranslation } from "../i18n";

/** Resolve against a set of known keys, answering with the key that won. */
function resolve(known: string[], path: string, prefix?: string, ns?: string) {
  const asT = (fn: unknown) => fn as TFunction;
  const seen: unknown[] = [];
  const label = resolveConfigTranslation(
    {
      exists: (key, options) => {
        seen.push(options);
        return known.includes(key);
      },
    },
    asT((key: string) => key),
    path,
    "label",
    prefix,
    ns,
  );
  return { label, seen };
}

const TYPED = "detectors.edgetpu.device.label";
const SHARED = "detectors.device.label";
const PLAIN = "edgetpu.device.label";

it.each([
  ["the type's own label", [PLAIN, SHARED, TYPED], TYPED],
  ["the label every type shares", [PLAIN, SHARED], SHARED],
  ["the label without the section", [PLAIN], PLAIN],
  ["nothing for an unknown field", [], undefined],
])("finds %s", (_name, known, expected) => {
  expect(resolve(known, "edgetpu.device", "detectors").label).toBe(expected);
});

it("does not repeat a section the path already starts with", () => {
  expect(resolve([TYPED], "detectors.edgetpu.device", "detectors").label).toBe(
    TYPED,
  );
});

it("looks in the given namespace", () => {
  expect(resolve([], "device", undefined, "config/global").seen).toEqual([
    { ns: "config/global" },
  ]);
});
