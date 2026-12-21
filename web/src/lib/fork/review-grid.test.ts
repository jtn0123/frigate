import { describe, expect, it } from "vitest";
import type { ReviewSegment } from "@/types/review";
import {
  previewForReview,
  reviewedSummary,
  reviewPlaybackStart,
  visibleReviewSelection,
} from "./review-grid";

const item: ReviewSegment = {
  id: "alert",
  camera: "door",
  severity: "alert",
  start_time: 100,
  end_time: 140,
  thumb_path: "",
  has_been_reviewed: false,
  data: {
    detections: [],
    objects: [],
    audio: [],
    zones: [],
    significant_motion_areas: [],
  },
};

describe("review grid", () => {
  it("keeps only visible selections and uses their latest state", () => {
    const hidden = { ...item, id: "hidden" };
    const updated = { ...item, has_been_reviewed: true };
    expect(visibleReviewSelection([hidden, item], [updated])).toEqual([
      updated,
    ]);
    expect(visibleReviewSelection([item], null)).toEqual([]);
    expect(visibleReviewSelection([item], [hidden])).toEqual([]);
  });

  it("clamps padding for reviews spanning or just after midnight", () => {
    expect(reviewPlaybackStart(99, 100)).toBe(100);
    expect(reviewPlaybackStart(102, 100)).toBe(100);
    expect(reviewPlaybackStart(120, 100)).toBe(116);
  });

  it("ignores gaps, adjacent clips and previews from another camera", () => {
    const first = { camera: "door", src: "", type: "", start: 90, end: 100 };
    const clips = [
      first,
      { ...first, start: 140, end: 180 },
      { ...first, start: 180, end: 200 },
      { ...first, camera: "yard", start: 100, end: 140 },
    ];
    expect(previewForReview(clips, item, 200)).toBeUndefined();
    expect(previewForReview(undefined, item, 200)).toBeUndefined();
  });

  it("chooses the longest overlap and bounds an active review by now", () => {
    const first = { camera: "door", src: "", type: "", start: 90, end: 110 };
    const next = { ...first, start: 110, end: 170 };
    const { end_time: _end, ...ongoing } = item;
    expect(previewForReview([first, next], item, 200)).toBe(next);
    expect(previewForReview([next, first], ongoing, 112)).toBe(first);
  });
});

describe("review summary", () => {
  const now = Date.parse("2026-01-02T10:00:00Z") / 1000;
  const day = {
    day: "2026-01-01",
    total_alert: 3,
    reviewed_alert: 1,
    total_detection: 1,
    reviewed_detection: 0,
  };
  const counts = { [day.day]: day, last24Hours: day };
  it("updates both the configured day and rolling day for a recent prior-night alert", () => {
    const result = reviewedSummary(
      counts,
      { ...item, start_time: now - 4 * 3600 },
      "America/Los_Angeles",
      now,
    );
    expect(result?.[day.day]?.reviewed_alert).toBe(2);
    expect(result?.["last24Hours"]?.reviewed_alert).toBe(2);
    expect(day.reviewed_alert).toBe(1);
  });

  it("does not change rolling counts for a detection exactly 24 hours old", () => {
    const result = reviewedSummary(
      counts,
      { ...item, severity: "detection", start_time: now - 86400 },
      "UTC",
      now,
    );
    expect(result?.[day.day]?.reviewed_detection).toBe(1);
    expect(result?.["last24Hours"]).toBe(day);
  });

  it("ignores missing data and motion and never exceeds the total", () => {
    expect(reviewedSummary(undefined, item, "UTC")).toBeUndefined();
    expect(
      reviewedSummary(
        counts,
        { ...item, severity: "significant_motion" },
        "UTC",
      ),
    ).toBe(counts);
    const full = { last24Hours: { ...day, reviewed_alert: 3 } };
    expect(
      reviewedSummary(full, { ...item, start_time: now }, "UTC", now),
    ).toEqual(full);
  });
});
