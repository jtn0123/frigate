// dismissing the setup wizard is per-device UI state, so it lives in the
// browser rather than in the config the wizard exists to write
const DISMISSED_KEY = "frigate-setup-dismissed";

export function isSetupDismissed(): boolean {
  try {
    return localStorage.getItem(DISMISSED_KEY) === "true";
  } catch {
    return false;
  }
}

export function dismissSetup(): void {
  try {
    localStorage.setItem(DISMISSED_KEY, "true");
  } catch {
    // storage can be unavailable; showing the wizard again beats failing here
  }
}

export const MAX_RETENTION_DAYS = 365;

/** The whole number of days a typed retention stands for, kept in range. */
export function clampRetentionDays(value: string): number {
  return Math.min(MAX_RETENTION_DAYS, Math.max(1, parseInt(value) || 1));
}

// rough estimate for one camera recording around the clock
const CAMERA_MBPS = 2;
const CAMERA_GB_PER_DAY = (CAMERA_MBPS * 0.125 * 86400) / 1024;

/** How many days of continuous recording the free space holds. */
export function estimateContinuousDays(
  freeGb: number,
  cameraCount: number,
): number {
  return Math.round(freeGb / CAMERA_GB_PER_DAY / cameraCount);
}
