import { describe, expect, it } from "vitest";
import type { CameraConfig, FrigateConfig } from "@/types/frigateConfig";
import type { ConfigSectionData } from "@/types/configForm";
import detect from "../detect";
import type { MessageConditionContext } from "../types";

// B59 (upstream #25099): warn when the detect resolution fell back to the
// default because the stream was never probed and none was configured

const asCamera = (value: unknown) => value as CameraConfig;
const asConfig = (value: unknown) => value as FrigateConfig;

function ctx(
  source: string | undefined,
  overrides: Partial<MessageConditionContext> = {},
): MessageConditionContext {
  const front = asCamera({ detect_resolution_source: source });
  return {
    fullConfig: asConfig({ cameras: { front } }),
    fullCameraConfig: front,
    level: "camera",
    cameraName: "front",
    formData: { enabled: true } as ConfigSectionData,
    ...overrides,
  };
}

function notProbedMessage() {
  const found = detect.base?.messages?.find(
    (m) => m.key === "detect-resolution-not-probed",
  );
  expect(found).toBeDefined();
  return found!;
}

describe("detect resolution not probed message", () => {
  const message = notProbedMessage();

  it("is a health warning", () => {
    expect(message).toMatchObject({ health: true, severity: "warning" });
  });

  it("shows only for a camera using the default resolution", () => {
    expect(message.condition(ctx("default"))).toBe(true);
    expect(message.condition(ctx("probed"))).toBe(false);
    expect(message.condition(ctx("config"))).toBe(false);
    expect(message.condition(ctx(undefined))).toBe(false);
  });

  it("stays hidden at the global level and in a profile", () => {
    expect(message.condition(ctx("default", { level: "global" }))).toBe(false);
    expect(message.condition(ctx("default", { profileName: "night" }))).toBe(
      false,
    );
  });
});
