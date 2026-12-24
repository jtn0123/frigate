import { describe, expect, it } from "vitest";
import type { CameraConfig } from "@/types/frigateConfig";
import {
  applyConfiguredToggles,
  getRuntimeOverride,
  resolveMessageKey,
} from "../runtimeOverrides";

const camera = (config: object) => config as CameraConfig;
const toggledOff = camera({
  audio: { enabled: false, enabled_in_config: true, listen: ["bark"] },
});

describe("runtime overrides", () => {
  it("reports a toggle that differs from the saved config", () => {
    expect(getRuntimeOverride(toggledOff, "audio", "enabled")).toEqual({
      configured: true,
      runtime: false,
    });
  });

  it("reads fields without a config copy from the pre-profile values", () => {
    const profile = camera({
      detect: { enabled: false },
      base_config: { detect: { enabled: true } },
    });

    expect(getRuntimeOverride(profile, "detect", "enabled")).toEqual({
      configured: true,
      runtime: false,
    });
  });

  it.each([
    ["no camera", undefined, "audio", "enabled"],
    ["no section", toggledOff, undefined, "enabled"],
    ["a field that cannot change at runtime", toggledOff, "audio", "listen"],
    [
      "an unknown saved value",
      camera({ detect: { enabled: false } }),
      "detect",
      "enabled",
    ],
    [
      "equal values",
      camera({ audio: { enabled: true, enabled_in_config: true } }),
      "audio",
      "enabled",
    ],
  ])("reports nothing for %s", (_name, config, section, field) => {
    expect(getRuntimeOverride(config, section, field)).toBeUndefined();
  });

  it("edits the saved value without changing the live config", () => {
    const section = toggledOff.audio;

    expect(applyConfiguredToggles(toggledOff, "audio", section)).toMatchObject({
      enabled: true,
      listen: ["bark"],
    });
    expect(section.enabled).toBe(false);
  });

  it("returns the same section when nothing differs", () => {
    const section = { enabled: true };
    const config = camera({
      audio: { enabled: true, enabled_in_config: true },
    });

    expect(applyConfiguredToggles(config, "audio", section)).toBe(section);
    expect(applyConfiguredToggles(config, "zones", section)).toBe(section);
    expect(applyConfiguredToggles(config, "audio", undefined)).toBeUndefined();
  });

  it("words a warning by why the section is off", () => {
    const message = {
      messageKey: "saved",
      runtimeOverride: { section: "audio", messageKey: "live" },
    };
    const context = (config: CameraConfig, level: "camera" | "global") =>
      ({ level, fullCameraConfig: config }) as never;
    const savedOff = camera({
      audio: { enabled: false, enabled_in_config: false },
    });

    expect(resolveMessageKey(message, context(toggledOff, "camera"))).toBe(
      "live",
    );
    expect(resolveMessageKey(message, context(savedOff, "camera"))).toBe(
      "saved",
    );
    expect(resolveMessageKey(message, context(toggledOff, "global"))).toBe(
      "saved",
    );
    expect(
      resolveMessageKey({ messageKey: "saved" }, context(toggledOff, "camera")),
    ).toBe("saved");
  });
});
