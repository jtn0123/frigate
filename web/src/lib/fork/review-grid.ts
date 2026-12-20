import type { Preview } from "@/types/preview";
import { REVIEW_PADDING, type ReviewSegment } from "@/types/review";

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
