import { formatUnixTimestampToDateTime } from "@/utils/dateUtil";
import type { Preview } from "@/types/preview";
import {
  REVIEW_PADDING,
  type ReviewSegment,
  type ReviewSummary,
} from "@/types/review";

// A recording outside the selected range would start at the end of the day.
export function reviewPlaybackStart(start: number, after: number) {
  return Math.max(after, start - REVIEW_PADDING);
}

// Resolve the latest rows before an action, preserving selection order.
export function visibleReviewSelection(
  selected: ReviewSegment[],
  visible: ReviewSegment[] | null,
): ReviewSegment[] {
  if (!selected.length || !visible) {
    return [];
  }
  const rows = new Map(visible.map((row) => [row.id, row]));
  return selected.flatMap((row) => rows.get(row.id) ?? []);
}

export function previewForReview(
  previews: Preview[] | undefined,
  review: ReviewSegment,
  before: number,
): Preview | undefined {
  const end = review.end_time ?? before;
  let best: Preview | undefined;
  let bestOverlap = 0;
  for (const preview of previews ?? []) {
    if (preview.camera !== review.camera) {
      continue;
    }
    const overlap =
      Math.min(end, preview.end) - Math.max(review.start_time, preview.start);
    if (overlap > bestOverlap) {
      bestOverlap = overlap;
      best = preview;
    }
  }
  return best;
}

export function reviewDayKey(timestamp: number, timezone?: string) {
  return formatUnixTimestampToDateTime(timestamp, {
    ...(timezone ? { timezone } : {}),
    date_format: "yyyy-MM-dd",
  });
}

// The summary API counts a recent review in both its local day and last24Hours.
export function reviewedSummary(
  summary: ReviewSummary | undefined,
  review: ReviewSegment,
  timezone: string | undefined,
  now = Date.now() / 1000,
) {
  if (!summary || review.severity === "significant_motion") return summary;
  const keys = [reviewDayKey(review.start_time, timezone)];
  if (review.start_time > now - 86400) keys.push("last24Hours");
  const updated = { ...summary };
  const count =
    review.severity === "alert" ? "reviewed_alert" : "reviewed_detection";
  const total = review.severity === "alert" ? "total_alert" : "total_detection";
  for (const key of keys) {
    const day = summary[key];
    if (day && day[count] < day[total]) {
      updated[key] = { ...day, [count]: day[count] + 1 };
    }
  }
  return updated;
}
