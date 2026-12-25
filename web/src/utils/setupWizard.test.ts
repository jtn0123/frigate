import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  clampRetentionDays,
  dismissSetup,
  estimateContinuousDays,
  isSetupDismissed,
} from "./setupWizard";

describe("setup wizard dismissal", () => {
  beforeEach(() => localStorage.clear());

  it("is remembered on this device", () => {
    expect(isSetupDismissed()).toBe(false);
    dismissSetup();
    expect(isSetupDismissed()).toBe(true);
  });

  it("shows the wizard again when storage is unavailable", () => {
    const get = vi
      .spyOn(Storage.prototype, "getItem")
      .mockImplementation(() => {
        throw new Error("blocked");
      });
    expect(isSetupDismissed()).toBe(false);
    get.mockRestore();
  });
});

describe("recording step numbers", () => {
  it("estimates days from about 21 GB per camera per day", () => {
    expect(estimateContinuousDays(1000, 1)).toBe(47);
    expect(estimateContinuousDays(1000, 4)).toBe(12);
  });

  it("keeps the retention within its limits", () => {
    expect(clampRetentionDays("30")).toBe(30);
    expect(clampRetentionDays("0")).toBe(1);
    expect(clampRetentionDays("")).toBe(1);
    expect(clampRetentionDays("9999")).toBe(365);
  });
});
