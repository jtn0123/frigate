import { describe, expect, it } from "vitest";
import type { ReviewSegment } from "@/types/review";
import {
  previewForReview,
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
